package com.ndk.compiler.ndk.toolchain

import com.ndk.compiler.data.model.HostToolsState

import android.content.Context
import android.os.Build
import com.ndk.compiler.util.PathUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Host Tools 管理器。
 *
 * 管理 Git、Meson、Python、Perl、NASM 等构建工具的安装与状态。
 * 从 Termux 官方软件源下载预编译 .deb 包，解压到应用私有目录。
 *
 * Termux 已完成上述工具在 Android 平台的全架构交叉编译，
 * 直接提取二进制打包即可使用。
 *
 * meson 不是 Termux .deb 包，通过 pip install meson 安装。
 *
 * 安装目录结构（镜像 Termux 的 /data/data/com.termux/files/usr/）：
 * - prefix/bin/     — git, python3, perl, meson, nasm 等可执行文件
 * - prefix/lib/     — 共享库 (.so)
 * - prefix/libexec/ — git-core 子命令 (git-submodule 等)
 * - prefix/share/   — 数据文件 (git-core/templates 等)
 * - prefix/etc/     — 配置文件 (SSL 证书等)
 */
class HostToolsManager(private val context: Context) {

    private val _state = MutableStateFlow<HostToolsState>(HostToolsState.NotInstalled)
    val state: StateFlow<HostToolsState> = _state.asStateFlow()

    companion object {
        /** Termux 官方软件源基础 URL（镜像不可用时的回退源） */
        const val OFFICIAL_REPO_BASE = "https://packages.termux.dev/apt/termux-main"

        /** Termux 安装前缀（.deb 包内文件的根路径） */
        const val TERMUX_PREFIX = "data/data/com.termux/files/usr"

        /**
         * 默认安装的 .deb 包列表。
         *
         * - git: 版本控制（git clone / submodule）
         * - perl: git-submodule 等子命令的运行时依赖
         * - python: meson 的运行时依赖
         * - python-pip: 用于 pip install meson
         *
         * 注意：meson 不是 Termux .deb 包，通过 pip 安装。
         * ninja 已由 SDK 提供，无需重复安装。
         *
         * 如需其他工具（如 make、gawk、pkg-config 等），
         * 可通过 HostToolsDownloader.installAdditionalPackages() 按需安装。
         */
        val REQUIRED_PACKAGES = listOf("git", "perl", "python", "python-pip")

        /**
         * 常用额外工具包推荐列表（供 UI 快速安装使用）。
         *
         * 用户构建不同项目时可能需要这些工具：
         * - make: Makefile 构建系统
         * - gawk: GNU awk（configure 脚本依赖）
         * - pkg-config: 包配置工具
         * - autoconf: 自动生成 configure 脚本
         * - automake: 自动生成 Makefile.in
         * - libtool: 共享库构建工具
         * - sed: 流编辑器（configure 脚本依赖）
         * - grep: 文本搜索（configure 脚本依赖）
         * - tar: 归档工具
         * - coreutils: GNU 核心工具
         */
        val RECOMMENDED_PACKAGES = listOf(
            "make", "gawk", "pkg-config", "autoconf", "automake",
            "libtool", "sed", "grep", "tar", "coreutils"
        )

        /**
         * 获取设备架构对应的 Termux 架构名。
         *
         * Termux 架构映射：
         * - arm64-v8a  → aarch64
         * - armeabi-v7a → arm
         * - x86_64     → x86_64
         * - x86        → i686
         */
        fun getTermuxArch(): String {
            val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
            return when {
                abi.startsWith("arm64") -> "aarch64"
                abi.startsWith("arm") -> "arm"
                abi.startsWith("x86_64") -> "x86_64"
                abi.startsWith("x86") -> "i686"
                else -> "aarch64"
            }
        }

        /**
         * 获取 Packages 索引文件 URL（gzip 压缩）。
         *
         * Termux 仓库提供三种格式的索引：
         * - Packages（未压缩，约 1.8MB）
         * - Packages.gz（gzip 压缩，约 699KB）← 使用此格式
         * - Packages.bz2（bzip2 压缩，约 561KB）
         *
         * 不存在 Packages.xz 文件。
         */
        fun getPackagesIndexUrl(arch: String, repoBase: String = OFFICIAL_REPO_BASE): String {
            return "$repoBase/dists/stable/main/binary-$arch/Packages.gz"
        }
    }

    /**
     * 检测已安装的 Host Tools。
     *
     * 在 prefix/bin/ 目录中查找 git、python3、meson、perl 可执行文件。
     * git 是必须的；meson 和 perl 是可选的（影响部分功能）。
     */
    fun detectInstalled() {
        val prefixDir = PathUtils.hostToolsPrefixDir
        if (!prefixDir.exists() || prefixDir.list()?.isEmpty() != false) {
            _state.value = HostToolsState.NotInstalled
            return
        }

        val binDir = File(prefixDir, "bin")
        if (!binDir.exists()) {
            _state.value = HostToolsState.NotInstalled
            return
        }

        val gitPath = findExecutable(binDir, "git")
        val mesonPath = findExecutable(binDir, "meson")
        val pythonPath = findPython(binDir)
        val perlPath = findExecutable(binDir, "perl")

        // git 是必须的，没有 git 视为未安装
        if (gitPath == null) {
            _state.value = HostToolsState.NotInstalled
            return
        }

        val arch = getTermuxArch()
        val additionalPackages = getInstalledAdditionalPackages()
        _state.value = HostToolsState.Installed(
            prefixDir = prefixDir,
            gitPath = gitPath,
            mesonPath = mesonPath,
            pythonPath = pythonPath,
            perlPath = perlPath,
            arch = arch,
            additionalPackages = additionalPackages
        )
    }

    /**
     * 在目录中查找指定名称的可执行文件。
     *
     * 如果文件存在但不可执行，尝试设置可执行权限后返回。
     * 某些文件系统或解压方式可能丢失可执行位。
     */
    private fun findExecutable(dir: File, name: String): File? {
        if (!dir.exists() || !dir.isDirectory) return null
        val file = File(dir, name)
        if (file.exists() && file.isFile) {
            if (!file.canExecute()) {
                file.setExecutable(true, false)
            }
            return file
        }
        return null
    }

    /**
     * 查找 Python 解释器（python3.X 或 python3）。
     */
    private fun findPython(binDir: File): File? {
        if (!binDir.exists()) return null
        // 优先查找 python3.X（具体版本）
        binDir.listFiles()?.forEach { file ->
            if (file.name.matches(Regex("python3\\.\\d+")) && file.isFile) {
                if (!file.canExecute()) {
                    file.setExecutable(true, false)
                }
                return file
            }
        }
        // 后备：查找 python3
        return findExecutable(binDir, "python3")
    }

    /**
     * 获取 prefix 目录。
     */
    fun getPrefixDir(): File = PathUtils.hostToolsPrefixDir

    /**
     * 检查 Host Tools 的 bin 目录中是否存在指定工具（如 make、pkg-config）。
     */
    fun hasTool(name: String): Boolean {
        if (!isInstalled()) return false
        return findExecutable(File(PathUtils.hostToolsPrefixDir, "bin"), name) != null
    }

    /**
     * 获取 git 可执行文件路径。
     */
    fun getGitPath(): File? {
        val current = _state.value
        return if (current is HostToolsState.Installed) current.gitPath else null
    }

    /**
     * 获取 meson 可执行文件路径。
     */
    fun getMesonPath(): File? {
        val current = _state.value
        return if (current is HostToolsState.Installed) current.mesonPath else null
    }

    /**
     * 获取 python3 可执行文件路径。
     */
    fun getPythonPath(): File? {
        val current = _state.value
        return if (current is HostToolsState.Installed) current.pythonPath else null
    }

    /**
     * 获取 perl 可执行文件路径。
     *
     * 用于 OpenSSL 等基于 perl Configure 的项目构建。
     * 若 Host Tools 未安装或未检测到 perl，则返回 null。
     */
    fun getPerlPath(): File? {
        val current = _state.value
        return if (current is HostToolsState.Installed) current.perlPath else null
    }

    /**
     * Host Tools 是否已安装。
     */
    fun isInstalled(): Boolean = _state.value is HostToolsState.Installed

    /**
     * 获取额外安装包清单文件。
     *
     * 该文件记录用户通过 installAdditionalPackages 安装的额外包名列表，
     * 每行一个包名。用于在 detectInstalled 时恢复 additionalPackages 状态。
     */
    fun getAdditionalPackagesFile(): File {
        return File(PathUtils.hostToolsPrefixDir, ".additional_packages")
    }

    /**
     * 读取已安装的额外包列表。
     */
    fun getInstalledAdditionalPackages(): List<String> {
        val file = getAdditionalPackagesFile()
        if (!file.exists()) return emptyList()
        return try {
            file.readLines().map { it.trim() }.filter { it.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 追加记录一个额外安装的包名到清单文件。
     */
    fun addAdditionalPackage(packageName: String) {
        val current = getInstalledAdditionalPackages().toMutableList()
        if (packageName !in current) {
            current.add(packageName)
            getAdditionalPackagesFile().writeText(current.joinToString("\n"))
        }
    }

    /**
     * 获取环境变量配置，用于注入到子进程。
     *
     * 返回一个 Map，包含需要设置的环境变量：
     * - HOST_TOOLS_BIN: prefix/bin（用于构建 PATH）
     * - HOST_TOOLS_LIB: prefix/lib（用于构建 LD_LIBRARY_PATH）
     * - GIT_EXEC_PATH: prefix/libexec/git-core（git 子命令查找路径）
     * - GIT_TEMPLATE_DIR: prefix/share/git-core/templates（git init/clone 模板）
     * - SSL_CERT_FILE / GIT_SSL_CAINFO: SSL 证书路径
     * - PYTHONHOME: prefix（Python 迁移后需告知标准库位置）
     * - PYTHONPATH: prefix/lib/python3.X/site-packages
     *
     * 关键：Termux 的 git 编译时 prefix 硬编码为 /data/data/com.termux/files/usr，
     * 迁移到应用私有目录后，必须通过环境变量告知 git 新的路径。
     */
    fun getEnvironment(): Map<String, String> {
        val prefixDir = PathUtils.hostToolsPrefixDir
        val binDir = File(prefixDir, "bin")
        val libDir = File(prefixDir, "lib")
        val gitCoreDir = File(prefixDir, "libexec/git-core")
        val templateDir = File(prefixDir, "share/git-core/templates")
        val certFile = File(prefixDir, "etc/tls/cert.pem")

        val env = mutableMapOf<String, String>()

        // PATH
        env["HOST_TOOLS_BIN"] = binDir.absolutePath

        // LD_LIBRARY_PATH
        env["HOST_TOOLS_LIB"] = libDir.absolutePath

        // GIT_EXEC_PATH: git 查找 git-submodule 等子命令的目录
        // 没有这个变量，git submodule 会报 "unable to execute"
        if (gitCoreDir.exists()) {
            env["GIT_EXEC_PATH"] = gitCoreDir.absolutePath
        }

        // GIT_TEMPLATE_DIR: git init / clone 复制模板的来源
        // 没有这个变量，git clone 会报 "templates not found"
        if (templateDir.exists()) {
            env["GIT_TEMPLATE_DIR"] = templateDir.absolutePath
        }

        // SSL 证书
        if (certFile.exists()) {
            env["SSL_CERT_FILE"] = certFile.absolutePath
            env["GIT_SSL_CAINFO"] = certFile.absolutePath
        }

        // PYTHONHOME 和 PYTHONPATH
        // Python 编译时 --prefix 指向 Termux 路径，迁移后需要 PYTHONHOME 告知新位置
        val pythonPath = getPythonPath()
        if (pythonPath != null) {
            env["PYTHONHOME"] = prefixDir.absolutePath
            // 查找 site-packages 目录
            val libPythonDir = File(libDir, "python3")
            if (libPythonDir.exists()) {
                libPythonDir.listFiles()?.forEach { verDir ->
                    if (verDir.name.matches(Regex("3\\.\\d+"))) {
                        val sitePackages = File(verDir, "site-packages")
                        if (sitePackages.exists()) {
                            env["PYTHONPATH"] = sitePackages.absolutePath
                        }
                    }
                }
            }
        }

        // PERL5LIB
        // Perl 编译时 @INC 硬编码为 Termux 路径 (/data/data/com.termux/files/usr/lib/perl5/...)，
        // 迁移到应用私有目录后需通过 PERL5LIB 重新指向正确位置。
        // PERL5LIB 的路径会前置到 @INC，使 Perl 能找到 strict.pm 等核心模块。
        // 这对 OpenSSL 等基于 perl Configure 的项目至关重要。
        val perlPath = getPerlPath()
        if (perlPath != null) {
            val perl5LibPaths = findPerlLibPaths(libDir)
            if (perl5LibPaths.isNotEmpty()) {
                env["PERL5LIB"] = perl5LibPaths.joinToString(":")
            }
        }

        return env
    }

    /**
     * 扫描 prefix/lib/perl5 目录，构建 PERL5LIB 路径列表。
     *
     * Perl 的 @INC 通常包含以下 4 条路径（版本号和架构名因安装而异）：
     * - lib/perl5/site_perl/<version>/<arch>   （第三方模块，架构相关）
     * - lib/perl5/site_perl/<version>          （第三方模块，纯 Perl）
     * - lib/perl5/<version>/<arch>             （核心模块，架构相关，如 strict.pm）
     * - lib/perl5/<version>                    （核心模块，纯 Perl）
     *
     * <arch> 是架构相关子目录（如 aarch64-android），可通过其中的 Config.pm 识别。
     * 其他子目录（如 File/、IO/、warnings/）是 Perl 模块的包目录，不属于 @INC。
     *
     * 此方法动态扫描目录结构，不硬编码版本号或架构名，
     * 确保对不同版本的 Perl 安装均能正确工作。
     *
     * @param libDir prefix/lib 目录
     * @return PERL5LIB 路径列表（已按 @INC 优先级排序），空列表表示未找到
     */
    private fun findPerlLibPaths(libDir: File): List<String> {
        val perl5Dir = File(libDir, "perl5")
        if (!perl5Dir.exists() || !perl5Dir.isDirectory) return emptyList()

        val paths = mutableListOf<String>()

        // 收集版本目录（如 5.42.0），按名称降序（最新版本优先）
        val versionDirs = perl5Dir.listFiles()
            ?.filter { it.isDirectory && it.name.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
            ?.sortedByDescending { it.name }
            ?: return emptyList()

        for (verDir in versionDirs) {
            val verName = verDir.name

            // site_perl/<version>/<arch> 和 site_perl/<version>
            val sitePerlVerDir = File(perl5Dir, "site_perl/$verName")
            if (sitePerlVerDir.isDirectory) {
                findArchDir(sitePerlVerDir)?.let { paths.add(it.absolutePath) }
                paths.add(sitePerlVerDir.absolutePath)
            }

            // <version>/<arch> 和 <version>（核心模块，如 strict.pm 所在目录）
            findArchDir(verDir)?.let { paths.add(it.absolutePath) }
            paths.add(verDir.absolutePath)
        }

        return paths
    }

    /**
     * 在版本目录下查找架构相关子目录（如 aarch64-android）。
     *
     * 架构目录的判断依据：同时包含 Config.pm 和 Config_heavy.pl。
     * - Config.pm：架构配置入口模块（但 Net/Config.pm 等模块包也含同名文件，不可单独使用）
     * - Config_heavy.pl：Perl 编译时生成的重量级配置文件，仅存在于 arch lib 目录中
     *
     * 仅检查 Config.pm 会误判：Net/ 目录含 Net::Config (Config.pm)，
     * 导致 Net 被误认为架构目录，而真正的 aarch64-android 被漏掉。
     *
     * @param versionDir 版本目录（如 lib/perl5/5.42.0）
     * @return 架构子目录，或 null（未找到时）
     */
    private fun findArchDir(versionDir: File): File? {
        if (!versionDir.isDirectory) return null
        versionDir.listFiles()?.forEach { subDir ->
            if (subDir.isDirectory &&
                File(subDir, "Config.pm").exists() &&
                File(subDir, "Config_heavy.pl").exists()
            ) {
                return subDir
            }
        }
        return null
    }

    fun setState(state: HostToolsState) {
        _state.value = state
    }

    /**
     * 卸载 Host Tools。
     */
    fun uninstall() {
        PathUtils.deleteRecursively(PathUtils.hostToolsPrefixDir)
        PathUtils.deleteRecursively(PathUtils.hostToolsRootDir)
        PathUtils.deleteRecursively(PathUtils.hostToolsDownloadDir)
        PathUtils.hostToolsRootDir.mkdirs()
        PathUtils.hostToolsPrefixDir.mkdirs()
        _state.value = HostToolsState.NotInstalled
    }
}
