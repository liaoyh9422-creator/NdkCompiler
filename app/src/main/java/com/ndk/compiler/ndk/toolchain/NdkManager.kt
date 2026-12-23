package com.ndk.compiler.ndk.toolchain

import com.ndk.compiler.data.model.NdkState
import com.ndk.compiler.data.model.NdkVersion
import com.ndk.compiler.data.model.InstalledNdkInfo

import android.content.Context
import com.ndk.compiler.util.PathUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * NDK 管理器。
 *
 * 负责检测 NDK 安装状态、管理 NDK 路径、提供工具链可执行文件路径。
 * 支持自动下载 termux-ndk 到应用私有目录。
 */
class NdkManager(private val context: Context) {

    private val _state = MutableStateFlow<NdkState>(NdkState.NotInstalled)
    val state: StateFlow<NdkState> = _state.asStateFlow()

    /** 用户自定义 NDK 路径（通过设置指定） */
    var customNdkPath: String = ""

    /**
     * 可下载的 NDK 版本列表。
     * 包含多个来源，均为可在 Android arm64 设备上本地运行的版本。
     */
    val availableVersions: List<NdkVersion> = listOf(
        NdkVersion(
            name = "r29-homu-aarch64",
            displayName = "Android NDK r29",
            downloadUrl = "https://github.com/HomuHomu833/android-ndk-custom/releases/download/r29/android-ndk-r29-aarch64-linux-android.tar.xz",
            archiveFormat = "tar.xz",
            stripComponents = 0,
            isRecommended = true
        )
    )

    /**
     * 扫描 ndkRootDir 下所有已安装的 NDK 版本。
     *
     * 每个版本位于 ndkRootDir/<dirName>/ 子目录中，
     * 内部可能还有一层归档顶层目录（因 stripComponents=0）。
     *
     * @return 已安装版本列表，按目录名排序
     */
    fun scanInstalledNdkVersions(): List<InstalledNdkInfo> {
        val result = mutableListOf<InstalledNdkInfo>()
        val activePath = (_state.value as? NdkState.Installed)?.ndkPath?.absolutePath

        if (!PathUtils.ndkRootDir.exists()) return result

        PathUtils.ndkRootDir.listFiles()?.forEach { subDir ->
            if (!subDir.isDirectory) return@forEach

            // 检查子目录本身是否是 NDK 根（source.properties 直接在此层）
            val directProps = File(subDir, "source.properties")
            if (directProps.exists()) {
                val binDir = PathUtils.ndkBinDir(subDir)
                if (binDir.exists()) {
                    val version = parseNdkVersion(directProps) ?: subDir.name
                    result.add(InstalledNdkInfo(
                        dirName = subDir.name,
                        ndkPath = subDir,
                        version = version,
                        isActive = subDir.absolutePath == activePath
                    ))
                    return@forEach
                }
            }

            // 检查子目录内是否有一层归档顶层目录
            subDir.listFiles()?.forEach { innerDir ->
                if (!innerDir.isDirectory) return@forEach
                val props = File(innerDir, "source.properties")
                if (props.exists()) {
                    val binDir = PathUtils.ndkBinDir(innerDir)
                    if (binDir.exists()) {
                        val version = parseNdkVersion(props) ?: innerDir.name
                        result.add(InstalledNdkInfo(
                            dirName = subDir.name,
                            ndkPath = innerDir,
                            version = version,
                            isActive = innerDir.absolutePath == activePath
                        ))
                        return@forEach
                    }
                }
            }
        }

        return result.sortedBy { it.dirName }
    }

    /**
     * 检测 NDK 安装状态并更新 StateFlow。
     * 按优先级：自定义路径 → ndkInstallDir → ndkRootDir 及其子目录
     */
    fun detectInstalledNdk() {
        // 1. 优先使用自定义路径
        if (customNdkPath.isNotBlank()) {
            val customDir = File(customNdkPath)
            val detected = detectNdkInDir(customDir)
            if (detected != null) {
                _state.value = NdkState.Installed(detected.first, detected.second)
                return
            }
        }

        // 2. 检查默认安装目录 ndkRootDir/android-ndk/
        val detected = detectNdkInDir(PathUtils.ndkInstallDir)
        if (detected != null) {
            _state.value = NdkState.Installed(detected.first, detected.second)
            return
        }

        // 3. 检查 ndkRootDir 本身（tar.xz --strip-components=1 后 NDK 直接在此）
        if (PathUtils.ndkRootDir.exists()) {
            // 先检查 ndkRootDir 自身
            val rootDetected = detectNdkInDir(PathUtils.ndkRootDir)
            if (rootDetected != null) {
                _state.value = NdkState.Installed(rootDetected.first, rootDetected.second)
                return
            }
            // 再检查子目录
            PathUtils.ndkRootDir.listFiles()?.forEach { subDir ->
                if (subDir.isDirectory) {
                    val result = detectNdkInDir(subDir)
                    if (result != null) {
                        _state.value = NdkState.Installed(result.first, result.second)
                        return
                    }
                }
            }
        }

        _state.value = NdkState.NotInstalled
    }

    /**
     * 在指定目录中检测是否存在有效的 NDK 安装。
     * @return (ndkPath, version) 或 null
     */
    private fun detectNdkInDir(dir: File): Pair<File, String>? {
        if (!dir.exists() || !dir.isDirectory) return null

        // 检测 source.properties 文件以确认是 NDK 目录
        val sourceProps = File(dir, "source.properties")
        if (sourceProps.exists()) {
            val version = parseNdkVersion(sourceProps) ?: dir.name
            // 验证工具链存在（自动探测 host tag）
            val binDir = PathUtils.ndkBinDir(dir)
            if (binDir.exists()) {
                return Pair(dir, version)
            }
        }

        // 可能解压后多了一层目录，递归查找一层
        dir.listFiles()?.forEach { subDir ->
            if (subDir.isDirectory) {
                val props = File(subDir, "source.properties")
                if (props.exists()) {
                    val version = parseNdkVersion(props) ?: subDir.name
                    val binDir = PathUtils.ndkBinDir(subDir)
                    if (binDir.exists()) {
                        return Pair(subDir, version)
                    }
                }
            }
        }

        return null
    }

    private fun parseNdkVersion(sourceProps: File): String? {
        return try {
            sourceProps.readLines().firstOrNull { it.startsWith("Pkg.Revision") }
                ?.substringAfter('=')?.trim()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 获取当前已安装 NDK 的根目录。
     */
    fun getInstalledNdkPath(): File? {
        return (_state.value as? NdkState.Installed)?.ndkPath
    }

    /**
     * 获取工具链 bin 目录。
     */
    fun getBinDir(): File? {
        val ndkPath = getInstalledNdkPath() ?: return null
        return PathUtils.ndkBinDir(ndkPath)
    }

    /**
     * 获取指定 ABI 和 API 等级的 clang wrapper 脚本路径。
     * 如 aarch64-linux-android21-clang 或 armv7a-linux-androideabi21-clang。
     * 这些是 shell wrapper 脚本，内部调用 `clang --target=...`。
     */
    fun getClangExecutable(abi: com.ndk.compiler.data.model.Abi, minApi: Int, isCpp: Boolean): File? {
        val binDir = getBinDir() ?: return null
        val exeName = if (isCpp) abi.clangPlusPlusExecutable(minApi)
        else abi.clangExecutable(minApi)
        return File(binDir, exeName)
    }

    /**
     * 查找 bin 目录中真正的 clang 编译器 ELF 二进制文件。
     *
     * NDK bin 目录中 clang 是符号链接→clang-21（真实 ELF 二进制）。
     * 此方法按优先级查找：
     * 1. clang-XX / clang++-XX（真实 ELF 二进制）
     * 2. clang / clang++（跟随符号链接验证 ELF）
     * 3. 任意 clang* 开头的 ELF 文件
     *
     * @param isCpp true 查找 clang++ 系列，false 查找 clang 系列
     * @return 真实的编译器文件，或 null
     */
    fun findRealCompiler(isCpp: Boolean): File? {
        val binDir = getBinDir() ?: return null
        val allFiles = binDir.listFiles() ?: return null

        // 1. 查找 clang-XX 或 clang++-XX（带版本号的真实 ELF 二进制）
        //    排除 clang-tidy / clang-format 等工具（它们的 dash 后面不是数字）
        val prefix = if (isCpp) "clang++-" else "clang-"
        val versionSuffix = prefix.length  // prefix 后第一个字符的索引
        allFiles
            .filter { it.isFile && it.name.startsWith(prefix) }
            .filter { f ->
                // dash 后面必须是数字（版本号），排除 clang-tidy / clang-format 等
                f.name.length > versionSuffix && f.name[versionSuffix].isDigit()
            }
            .filter { isElfFile(resolveSymlink(it)) }
            .maxByOrNull { it.name }
            ?.let { return it }

        // 2. 尝试 clang / clang++（符号链接，跟随验证 ELF）
        val fallbackName = if (isCpp) "clang++" else "clang"
        val fallback = File(binDir, fallbackName)
        if (fallback.exists() && isElfFile(resolveSymlink(fallback))) {
            return fallback
        }

        // 3. 最后的兜底：找任意 clang 开头的 ELF 文件
        //    用于处理文件名不标准的情况
        allFiles
            .filter { it.isFile && it.name.startsWith("clang") && !it.name.endsWith(".sh") }
            .filter { isElfFile(resolveSymlink(it)) }
            .sortedByDescending { it.length() }  // 最大的优先（通常是真正的编译器）
            .firstOrNull()
            ?.let { return it }

        return null
    }

    /**
     * 跟随符号链接获取真实文件。
     * 如果不是符号链接，返回原文件。
     */
    private fun resolveSymlink(file: File): File {
        return try {
            if (java.nio.file.Files.isSymbolicLink(file.toPath())) {
                file.canonicalFile
            } else {
                file
            }
        } catch (e: Exception) {
            file
        }
    }

    /**
     * 检查文件是否为 ELF 可执行文件。
     */
    private fun isElfFile(file: File): Boolean {
        if (!file.exists() || file.length() < 4) return false
        return try {
            val header = ByteArray(4)
            file.inputStream().use { it.read(header) }
            // ELF magic: 0x7F 'E' 'L' 'F'
            header[0] == 0x7f.toByte() &&
            header[1] == 0x45.toByte() &&  // 'E'
            header[2] == 0x4c.toByte() &&  // 'L'
            header[3] == 0x46.toByte()      // 'F'
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 获取 NDK sysroot 路径（用于头文件搜索）。
     */
    fun getSysroot(): File? {
        val ndkPath = getInstalledNdkPath() ?: return null
        return PathUtils.ndkSysroot(ndkPath)
    }

    /**
     * 查找指定 ABI 的 libc++_shared.so 预编译库。
     *
     * C++ 动态链接 STL（-stdlib=libc++，非 -static-libc++）时，产物运行时依赖
     * libc++_shared.so，需随 .so 一同输出。
     *
     * NDK 中 libc++_shared.so 标准路径：
     *   <ndk>/sources/cxx-stl/llvm-libc++/libs/<abi>/libc++_shared.so
     *
     * 不同 NDK 来源可能路径略有差异，按以下优先级查找：
     * 1. sources/cxx-stl/llvm-libc++/libs/<abi>/libc++_shared.so（标准）
     * 2. sysroot/usr/lib/<arch>/libc++_shared.so（部分 NDK）
     * 3. sources/cxx-stl 下递归搜索（优先匹配 ABI 目录名）
     *
     * @param abi 目标 ABI
     * @return libc++_shared.so 文件，或 null（未找到）
     */
    fun findLibcxxShared(abi: com.ndk.compiler.data.model.Abi): File? {
        val ndkPath = getInstalledNdkPath() ?: return null

        // 1. 标准路径
        val standardPath = File(
            ndkPath,
            "sources/cxx-stl/llvm-libc++/libs/${abi.displayName}/libc++_shared.so"
        )
        if (standardPath.exists() && standardPath.isFile) return standardPath

        // 2. sysroot 库目录
        val sysrootLib = File(
            PathUtils.ndkSysroot(ndkPath),
            "usr/lib/${abi.sysrootArchDir}/libc++_shared.so"
        )
        if (sysrootLib.exists() && sysrootLib.isFile) return sysrootLib

        // 3. 递归搜索 sources/cxx-stl，优先返回 ABI 目录匹配的
        val sourcesDir = File(ndkPath, "sources/cxx-stl")
        if (sourcesDir.exists()) {
            val allMatches = mutableListOf<File>()
            collectFilesByName(sourcesDir, "libc++_shared.so", allMatches)
            // 优先匹配 ABI 目录名的结果
            return allMatches.firstOrNull { it.parentFile?.name == abi.displayName }
                ?: allMatches.firstOrNull()
        }

        return null
    }

    /**
     * 递归收集指定名称的文件。
     */
    private fun collectFilesByName(dir: File, name: String, result: MutableList<File>) {
        dir.listFiles()?.forEach { f ->
            when {
                f.isDirectory -> collectFilesByName(f, name, result)
                f.name == name -> result.add(f)
            }
        }
    }

    /**
     * 修复 NDK 工具链：将解压后丢失的符号链接（仅含一行目标程序名的文本包装文件）
     * 转换为带 `exec -a` 的 shell 包装脚本以恢复 argv[0]，并设置可执行权限。
     *
     * 委托至 [PermissionHelper.makeToolchainExecutable]，与下载安装后的处理逻辑保持一致，
     * 可在"修复权限"入口复用。
     *
     * @param listener 日志回调，可为 null
     * @return true 表示权限设置全部成功；若 NDK 未安装返回 false
     */
    fun fixExecutablePermissions(listener: PermissionHelper.PermissionListener? = null): Boolean {
        val ndkPath = getInstalledNdkPath() ?: return false
        return PermissionHelper.makeToolchainExecutable(ndkPath, listener)
    }

    /**
     * 查找 llvm-ar 工具（用于创建 .a 静态库）。
     *
     * llvm-ar 位于 NDK bin 目录，与 clang 同级。
     * 可能是 ELF 二进制或符号链接（已被 PermissionHelper 修复为 shell 包装脚本）。
     *
     * @return llvm-ar 可执行文件，或 null
     */
    fun findLlvmAr(): File? {
        val binDir = getBinDir() ?: return null
        val llvmAr = File(binDir, "llvm-ar")
        if (llvmAr.exists()) return llvmAr
        // 某些 NDK 版本可能名为 ar
        val ar = File(binDir, "ar")
        if (ar.exists()) return ar
        return null
    }

    /**
     * 查找 llvm-ranlib 工具（生成 .a 索引）。
     *
     * @return llvm-ranlib 可执行文件，或 null
     */
    fun findLlvmRanlib(): File? {
        val binDir = getBinDir() ?: return null
        val ranlib = File(binDir, "llvm-ranlib")
        if (ranlib.exists()) return ranlib
        val ar = File(binDir, "ranlib")
        if (ar.exists()) return ar
        return null
    }

    /**
     * 查找 llvm-readelf 工具（读取 ELF 文件信息，用于链接依赖解析）。
     *
     * @return llvm-readelf 可执行文件，或 null
     */
    fun findLlvmReadelf(): File? {
        val binDir = getBinDir() ?: return null
        val readelf = File(binDir, "llvm-readelf")
        if (readelf.exists()) return readelf
        // 某些 NDK 版本可能名为 readelf
        val altReadelf = File(binDir, "readelf")
        if (altReadelf.exists()) return altReadelf
        return null
    }

    // ==================== CMake / Ninja 查找（从 SDK 目录） ====================

    /**
     * 设置 SDK 安装目录，用于查找 cmake/ninja。
     */
    private var sdkInstallDir: File? = null

    fun setSdkInstallDir(dir: File?) {
        sdkInstallDir = dir
    }

    /**
     * 查找 cmake 可执行文件。
     *
     * 优先从已安装的 SDK 目录中查找。
     *
     * @return cmake 可执行文件，或 null
     */
    fun findCmake(): File? {
        val sdkDir = sdkInstallDir ?: return null
        if (!sdkDir.exists()) return null
        sdkDir.walkTopDown().forEach { file ->
            if (file.isFile && file.name == "cmake" && file.canExecute()) {
                return file
            }
        }
        return null
    }

    /**
     * 查找 ninja 可执行文件。
     *
     * 优先从已安装的 SDK 目录中查找。
     *
     * @return ninja 可执行文件，或 null
     */
    fun findNinja(): File? {
        val sdkDir = sdkInstallDir ?: return null
        if (!sdkDir.exists()) return null
        sdkDir.walkTopDown().forEach { file ->
            if (file.isFile && file.name == "ninja" && file.canExecute()) {
                return file
            }
        }
        return null
    }

    /**
     * 查找 CMake 工具链文件（android.toolchain.cmake）。
     *
     * 标准路径：<ndk>/build/cmake/android.toolchain.cmake
     *
     * @return 工具链文件，或 null
     */
    fun findCmakeToolchain(): File? {
        val ndkPath = getInstalledNdkPath() ?: return null
        val toolchain = File(ndkPath, "build/cmake/android.toolchain.cmake")
        return if (toolchain.exists()) toolchain else null
    }

    fun setState(state: NdkState) {
        _state.value = state
    }
}
