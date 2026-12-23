package com.ndk.compiler.ndk.toolchain

import com.ndk.compiler.data.model.DownloadSettings
import com.ndk.compiler.data.model.HostToolsState

import com.ndk.compiler.util.PathUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Host Tools 下载与安装器。
 *
 * 从 Termux 官方软件源下载预编译 .deb 包，解压到应用私有目录。
 *
 * 安装流程：
 * 1. 下载 Termux Packages 索引 (Packages.xz)
 * 2. 解析索引并解析 git/python/meson 的完整依赖链
 * 3. 下载所有 .deb 包
 * 4. 逐个解压 .deb (ar 归档 → data.tar.xz → tar 归档)
 * 5. 修复脚本 shebang（将 Termux 路径替换为本应用路径）
 * 6. 设置可执行权限
 * 7. 若 meson 未通过 .deb 安装，使用 pip 安装
 */
class HostToolsDownloader(
    private val manager: HostToolsManager,
    private val downloadSettings: suspend () -> DownloadSettings
) {

    companion object {
        private const val TAG = "HostToolsDownloader"
        /** 连接超时（毫秒） */
        private const val CONNECT_TIMEOUT = 30000
        /** 读取超时（毫秒） */
        private const val READ_TIMEOUT = 120000
        /** 下载缓冲区大小 */
        private const val BUFFER_SIZE = 64 * 1024
        /** 单个文件下载失败后的重试次数 */
        private const val RETRY_COUNT = 3
        /** 重试退避基数（毫秒，按尝试次数线性递增） */
        private const val RETRY_DELAY_MS = 800L
    }

    /** 包信息 */
    data class PackageInfo(
        val name: String,
        val version: String,
        val filename: String,
        val depends: List<String>,
        val provides: List<String>,
        val size: Long
    )

    /** 待处理的符号链接 */
    private data class SymlinkInfo(
        val linkPath: File,
        val target: String,
        val isAbsolute: Boolean
    )

    /**
     * 下载并安装 Host Tools。
     */
    suspend fun downloadAndExtract(): Result<File> = withContext(Dispatchers.IO) {
        try {
            manager.setState(HostToolsState.Downloading(0, "正在获取软件包索引..."))

            val arch = HostToolsManager.getTermuxArch()
            val prefixDir = PathUtils.hostToolsPrefixDir

            // 清理旧安装
            PathUtils.deleteRecursively(prefixDir)
            PathUtils.deleteRecursively(PathUtils.hostToolsDownloadDir)
            prefixDir.mkdirs()
            PathUtils.hostToolsDownloadDir.mkdirs()

            // 1. 下载并解析 Packages 索引
            val packagesIndex = downloadAndParsePackagesIndex(arch)

            // 2. 解析依赖
            val requiredPackages = resolveDependencies(packagesIndex, HostToolsManager.REQUIRED_PACKAGES)

            val totalSize = requiredPackages.sumOf { it.size }
            val sizeStr = PathUtils.formatSize(totalSize)
            manager.setState(HostToolsState.Downloading(0, "需下载 ${requiredPackages.size} 个包 ($sizeStr)"))

            // 3. 下载所有 .deb 包
            val debFiles = mutableListOf<File>()
            var downloadedSize = 0L
            for ((index, pkg) in requiredPackages.withIndex()) {
                val progress = (index * 100 / requiredPackages.size)
                manager.setState(HostToolsState.Downloading(
                    progress,
                    "下载 ${pkg.name} (${index + 1}/${requiredPackages.size})"
                ))
                val debFile = downloadDebPackage(pkg)
                debFiles.add(debFile)
                downloadedSize += pkg.size
            }

            // 4. 解压所有 .deb 包
            manager.setState(HostToolsState.Extracting(0, "正在解压软件包..."))
            for ((index, debFile) in debFiles.withIndex()) {
                val progress = (index * 100 / debFiles.size)
                manager.setState(HostToolsState.Extracting(
                    progress,
                    "解压: ${debFile.nameWithoutExtension} (${index + 1}/${debFiles.size})"
                ))
                extractDeb(debFile, prefixDir)
            }

            // 5. 修复 shebang
            manager.setState(HostToolsState.Configuring(0, "修复脚本路径..."))
            fixShebangs(prefixDir)

            // 6. 设置可执行权限
            manager.setState(HostToolsState.Configuring(40, "设置可执行权限..."))
            setExecutablePermissions(prefixDir)

            // 7. 创建系统工具符号链接（sh, env, cat 等 → /system/bin/）
            // 这一步必须在 fixShebangs 之后执行，因为 fixShebangs 会将 shebang
            // 从 Termux 路径替换为 <prefix>/bin/sh，需要确保 <prefix>/bin/sh 存在
            manager.setState(HostToolsState.Configuring(50, "创建系统工具链接..."))
            createSystemSymlinks(prefixDir)

            // 8. 创建 python3 符号链接
            manager.setState(HostToolsState.Configuring(60, "配置 Python 环境..."))
            ensurePythonSymlink(prefixDir)

            // 9. 通过 pip 安装 meson（meson 不是 Termux .deb 包）
            val mesonBin = File(prefixDir, "bin/meson")
            if (!mesonBin.exists()) {
                manager.setState(HostToolsState.Configuring(75, "通过 pip 安装 meson..."))
                val mesonOk = installMesonViaPip(prefixDir)
                if (!mesonOk) {
                    // meson 安装失败不影响 git 使用，但需要告知用户
                    manager.setState(HostToolsState.Configuring(80, "警告: meson 安装失败"))
                }
            }

            // 10. 再次修复 shebang（pip 安装 meson 后可能引入新的 Termux shebang）
            fixShebangs(prefixDir)

            // 11. 确保 perl 可执行（git-submodule 依赖 perl）
            val perlBin = File(prefixDir, "bin/perl")
            if (perlBin.exists() && !perlBin.canExecute()) {
                perlBin.setExecutable(true, false)
            }

            // 12. 检测安装结果
            manager.setState(HostToolsState.Configuring(95, "验证安装..."))
            manager.detectInstalled()

            // 清理下载文件
            PathUtils.deleteRecursively(PathUtils.hostToolsDownloadDir)

            val state = manager.state.value
            if (state is HostToolsState.Installed) {
                Result.success(state.prefixDir)
            } else {
                Result.failure(Exception("Host Tools 安装完成但未找到 git 可执行文件"))
            }
        } catch (e: Exception) {
            manager.setState(HostToolsState.Failed(e.message ?: "未知错误"))
            Result.failure(e)
        }
    }

    /**
     * 在已有安装基础上安装额外的 Termux 包。
     *
     * 此方法不会清理现有安装，而是增量下载并解压指定的包及其依赖。
     * 安装完成后会执行与主安装相同的后处理（fixShebangs、权限设置、系统链接）。
     *
     * 适用场景：
     * - 用户构建某个项目时发现需要额外的工具（如 make、gawk、pkg-config）
     * - 通过 Host Tools 管理页面的 "额外工具包" 功能按需安装
     *
     * @param packageNames 要安装的包名列表（如 ["make", "gawk"]）
     * @return 成功安装的包名列表
     */
    suspend fun installAdditionalPackages(packageNames: List<String>): Result<List<String>> = withContext(Dispatchers.IO) {
        try {
            val arch = HostToolsManager.getTermuxArch()
            val prefixDir = PathUtils.hostToolsPrefixDir
            PathUtils.hostToolsDownloadDir.mkdirs()

            manager.setState(HostToolsState.Configuring(0, "正在获取软件包索引..."))

            // 1. 下载并解析 Packages 索引
            val packagesIndex = downloadAndParsePackagesIndex(arch)

            // 2. 解析依赖（排除已安装的默认包，避免重复下载）
            val alreadyInstalled = HostToolsManager.REQUIRED_PACKAGES.toMutableSet()
            alreadyInstalled.addAll(manager.getInstalledAdditionalPackages())

            // 过滤掉已安装的包
            val toInstall = packageNames.filter { it !in alreadyInstalled }
            if (toInstall.isEmpty()) {
                manager.setState(HostToolsState.Configuring(100, "所有包已安装"))
                manager.detectInstalled()
                return@withContext Result.success(emptyList())
            }

            manager.setState(HostToolsState.Configuring(10, "解析依赖: ${toInstall.joinToString()}"))
            val requiredPackages = resolveDependencies(packagesIndex, toInstall)

            // 过滤掉已经安装的包（依赖中可能包含已安装的包）
            val newPackages = requiredPackages.filter { it.name !in alreadyInstalled }

            if (newPackages.isEmpty()) {
                manager.setState(HostToolsState.Configuring(100, "所有依赖包已安装"))
                manager.detectInstalled()
                return@withContext Result.success(emptyList())
            }

            val totalSize = newPackages.sumOf { it.size }
            val sizeStr = PathUtils.formatSize(totalSize)
            manager.setState(HostToolsState.Downloading(0, "下载 ${newPackages.size} 个包 ($sizeStr)"))

            // 3. 下载所有 .deb 包
            val debFiles = mutableListOf<File>()
            for ((index, pkg) in newPackages.withIndex()) {
                val progress = (index * 100 / newPackages.size)
                manager.setState(HostToolsState.Downloading(
                    progress,
                    "下载 ${pkg.name} (${index + 1}/${newPackages.size})"
                ))
                val debFile = downloadDebPackage(pkg)
                debFiles.add(debFile)
            }

            // 4. 解压所有 .deb 包（增量解压，不清理现有文件）
            manager.setState(HostToolsState.Extracting(0, "解压软件包..."))
            for ((index, debFile) in debFiles.withIndex()) {
                val progress = (index * 100 / debFiles.size)
                manager.setState(HostToolsState.Extracting(
                    progress,
                    "解压: ${debFile.nameWithoutExtension} (${index + 1}/${debFiles.size})"
                ))
                extractDeb(debFile, prefixDir)
            }

            // 5. 后处理（与主安装相同）
            manager.setState(HostToolsState.Configuring(0, "修复脚本路径..."))
            fixShebangs(prefixDir)
            setExecutablePermissions(prefixDir)
            createSystemSymlinks(prefixDir)

            // 6. 记录已安装的额外包
            for (pkgName in toInstall) {
                manager.addAdditionalPackage(pkgName)
            }

            // 7. 清理下载文件
            PathUtils.deleteRecursively(PathUtils.hostToolsDownloadDir)

            // 8. 重新检测安装状态
            manager.setState(HostToolsState.Configuring(95, "验证安装..."))
            manager.detectInstalled()

            Result.success(toInstall)
        } catch (e: Exception) {
            manager.setState(HostToolsState.Failed(e.message ?: "未知错误"))
            Result.failure(e)
        }
    }

    // ==================== Packages 索引 ====================

    /** 本次安装实际使用的仓库地址（镜像不可用时回退到官方源） */
    private var activeRepoBase: String = HostToolsManager.OFFICIAL_REPO_BASE

    /**
     * 下载到文件并校验完整性。
     *
     * 连接可能被系统或网络中途掐断（如 "Software caused connection abort"），
     * 因此同一 URL 最多重试 [RETRY_COUNT] 次，每次使用全新连接，
     * 并要求实际写入字节数与 Content-Length、[expectedSize] 一致。
     */
    private fun downloadFileTo(url: String, targetFile: File, label: String, expectedSize: Long = -1L) {
        var lastError: Exception? = null
        for (attempt in 1..RETRY_COUNT) {
            if (targetFile.exists()) targetFile.delete()
            try {
                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT
                    readTimeout = READ_TIMEOUT
                    useCaches = false
                    setRequestProperty("Connection", "close")
                    setRequestProperty("Accept-Encoding", "identity")
                }
                try {
                    connection.connect()
                    val code = connection.responseCode
                    if (code != 200) throw IOException("HTTP $code")
                    val declared = connection.contentLengthLong
                    var written = 0L
                    connection.inputStream.use { input ->
                        FileOutputStream(targetFile).use { output ->
                            val buffer = ByteArray(BUFFER_SIZE)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                output.write(buffer, 0, n)
                                written += n
                            }
                        }
                    }
                    if (declared > 0 && written != declared) {
                        throw IOException("下载不完整: 期望 $declared 字节，实际 $written 字节")
                    }
                } finally {
                    connection.disconnect()
                }
                if (!targetFile.exists() || targetFile.length() == 0L) {
                    throw IOException("下载的文件为空")
                }
                if (expectedSize > 0 && targetFile.length() != expectedSize) {
                    throw IOException("文件大小不符: 期望 $expectedSize 字节，实际 ${targetFile.length()} 字节")
                }
                return
            } catch (e: Exception) {
                lastError = e
                if (targetFile.exists()) targetFile.delete()
                if (attempt < RETRY_COUNT) {
                    try {
                        Thread.sleep(RETRY_DELAY_MS * attempt)
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }
        throw Exception("下载 $label 失败（已重试 $RETRY_COUNT 次）: ${lastError?.message}")
    }

    /**
     * 下载并解析 Termux Packages 索引。
     *
     * 依次尝试用户配置的源（默认清华 TUNA 镜像）与官方源，失败换下一个；
     * 成功的源记为 [activeRepoBase]，后续 .deb 下载沿用它。
     */
    private suspend fun downloadAndParsePackagesIndex(arch: String): Map<String, PackageInfo> {
        val configured = runCatching {
            downloadSettings().hostToolsRepoUrl.trim().trimEnd('/')
        }.getOrNull().orEmpty()
        val candidates = listOf(configured, HostToolsManager.OFFICIAL_REPO_BASE)
            .filter { it.isNotBlank() }
            .distinct()

        var lastError: Exception? = null
        for (base in candidates) {
            try {
                val index = downloadAndParsePackagesIndexFrom(base, arch)
                activeRepoBase = base
                return index
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: Exception("下载 Packages 索引失败")
    }

    private fun downloadAndParsePackagesIndexFrom(repoBase: String, arch: String): Map<String, PackageInfo> {
        val url = HostToolsManager.getPackagesIndexUrl(arch, repoBase)
        val downloadDir = PathUtils.hostToolsDownloadDir
        downloadDir.mkdirs()
        val indexFile = File(downloadDir, "Packages.gz")

        // 下载 Packages.gz（Termux 仓库不提供 .xz 格式，只有 .gz 和 .bz2）
        downloadFileTo(url, indexFile, "Packages 索引")

        // 解压并解析（gzip 格式）
        val packages = mutableMapOf<String, PackageInfo>()
        val providesMap = mutableMapOf<String, String>()

        GZIPInputStream(FileInputStream(indexFile)).use { gzStream ->
            val text = gzStream.bufferedReader().readText()
            // 按空行分割 stanza
            for (stanza in text.split("\n\n")) {
                if (stanza.isBlank()) continue
                val pkg = parsePackageStanza(stanza) ?: continue
                packages[pkg.name] = pkg
                for (prov in pkg.provides) {
                    providesMap[prov] = pkg.name
                }
            }
        }

        // 将 providesMap 存入 packages 的 metadata 中以便后续解析
        // （通过在 PackageInfo 中添加 provides 字段已经处理）

        indexFile.delete()

        if (packages.isEmpty()) {
            throw Exception("Packages 索引为空或解析失败")
        }

        return packages
    }

    /**
     * 解析单个包 stanza。
     */
    private fun parsePackageStanza(stanza: String): PackageInfo? {
        val fields = mutableMapOf<String, String>()
        var currentKey: String? = null

        for (line in stanza.split("\n")) {
            if (line.isBlank()) continue
            if (line.startsWith(" ") && currentKey != null) {
                // 多行字段续行
                fields[currentKey!!] = fields[currentKey!!] + "\n" + line.trim()
            } else if (line.contains(":")) {
                val idx = line.indexOf(":")
                val key = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim()
                fields[key] = value
                currentKey = key
            }
        }

        val name = fields["Package"] ?: return null
        val version = fields["Version"] ?: ""
        val filename = fields["Filename"] ?: return null

        // 解析 Depends（逗号分隔，可能包含 | 替代依赖）
        val depends = fields["Depends"]?.split(",")?.mapNotNull { dep ->
            val depName = dep.trim().split("|")[0].trim().split("(")[0].trim()
            if (depName.isNotBlank()) depName else null
        } ?: emptyList()

        // 解析 Provides
        val provides = fields["Provides"]?.split(",")?.mapNotNull { prov ->
            val provName = prov.trim().split("(")[0].trim()
            if (provName.isNotBlank()) provName else null
        } ?: emptyList()

        val size = fields["Size"]?.toLongOrNull() ?: 0L

        return PackageInfo(name, version, filename, depends, provides, size)
    }

    // ==================== 依赖解析 ====================

    /**
     * 递归解析所有依赖。
     *
     * @param packagesIndex Packages 索引
     * @param rootPackages 根包名列表 (git, python, meson)
     * @return 所有需要下载的包信息列表（已去重）
     */
    private fun resolveDependencies(
        packagesIndex: Map<String, PackageInfo>,
        rootPackages: List<String>
    ): List<PackageInfo> {
        val resolved = mutableMapOf<String, PackageInfo>()
        val queue = ArrayDeque<String>()
        val providesMap = mutableMapOf<String, String>()

        // 构建 provides 映射
        for (pkg in packagesIndex.values) {
            for (prov in pkg.provides) {
                providesMap[prov] = pkg.name
            }
        }

        // 添加根包
        for (pkgName in rootPackages) {
            queue.add(pkgName)
        }

        while (queue.isNotEmpty()) {
            val name = queue.removeFirst()
            if (resolved.containsKey(name)) continue

            // 直接查找
            var pkg = packagesIndex[name]
            // 如果没找到，尝试通过 provides 查找
            if (pkg == null) {
                val providerName = providesMap[name]
                if (providerName != null) {
                    pkg = packagesIndex[providerName]
                }
            }

            if (pkg == null) {
                // 包不存在，跳过（可能是虚拟包或系统提供的依赖）
                continue
            }

            resolved[name] = pkg

            // 添加依赖到队列
            for (dep in pkg.depends) {
                if (!resolved.containsKey(dep)) {
                    queue.add(dep)
                }
            }
        }

        return resolved.values.toList()
    }

    // ==================== .deb 下载 ====================

    /**
     * 下载单个 .deb 包。
     *
     * 当前源重试仍失败时，换下一个候选源（官方源）再试。
     */
    private fun downloadDebPackage(pkg: PackageInfo): File {
        val targetFile = File(PathUtils.hostToolsDownloadDir, File(pkg.filename).name)
        val bases = listOf(activeRepoBase, HostToolsManager.OFFICIAL_REPO_BASE).distinct()
        var lastError: Exception? = null
        for (base in bases) {
            try {
                downloadFileTo("$base/${pkg.filename}", targetFile, pkg.name, pkg.size)
                return targetFile
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: Exception("下载 ${pkg.name} 失败")
    }

    // ==================== .deb 解压 ====================

    /**
     * 解压单个 .deb 包到 prefix 目录。
     *
     * .deb 文件是 ar 归档，包含：
     * - debian-binary: 格式版本
     * - control.tar.*: 包元数据
     * - data.tar.*: 实际文件
     *
     * 解压步骤：
     * 1. 从 ar 归档中提取 data.tar.* 到临时文件
     * 2. 根据 .xz/.gz 后缀解压
     * 3. 解压 tar 归档，剥离 Termux 前缀路径
     */
    private fun extractDeb(debFile: File, prefixDir: File) {
        val tempDir = File(prefixDir, ".tmp_${debFile.nameWithoutExtension}")
        tempDir.mkdirs()
        val pendingSymlinks = mutableListOf<SymlinkInfo>()

        try {
            // Step 1: 从 ar 归档提取 data.tar.*
            var dataTarName: String? = null
            val dataTarFile = File(tempDir, "data.tar")

            ArArchiveInputStream(FileInputStream(debFile)).use { arStream ->
                var entry = arStream.nextEntry
                while (entry != null) {
                    if (entry.name.startsWith("data.tar")) {
                        dataTarName = entry.name
                        FileOutputStream(dataTarFile).use { out ->
                            val buf = ByteArray(BUFFER_SIZE)
                            var n: Int
                            while (arStream.read(buf).also { n = it } != -1) {
                                out.write(buf, 0, n)
                            }
                        }
                        break
                    }
                    entry = arStream.nextEntry
                }
            }

            if (dataTarName == null) {
                throw Exception("在 ${debFile.name} 中未找到 data.tar")
            }

            // Step 2: 创建解压流
            val fis = FileInputStream(dataTarFile)
            val decompressed = when {
                dataTarName!!.endsWith(".xz") -> XZInputStream(fis)
                dataTarName!!.endsWith(".gz") -> GZIPInputStream(fis)
                dataTarName!!.endsWith(".zst") -> {
                    // Zstd 需要额外依赖，暂不支持
                    fis.close()
                    throw Exception("不支持的压缩格式: $dataTarName (zstd)")
                }
                else -> fis
            }

            // Step 3: 解压 tar 归档
            TarArchiveInputStream(decompressed).use { tarStream ->
                var tarEntry: TarArchiveEntry? = tarStream.nextTarEntry
                while (tarEntry != null) {
                    processTarEntry(tarEntry, tarStream, prefixDir, pendingSymlinks)
                    tarEntry = tarStream.nextTarEntry
                }
            }

            // Step 4: 处理符号链接（在所有文件解压完成后）
            for (symlink in pendingSymlinks) {
                createSymlink(symlink, prefixDir)
            }

        } finally {
            tempDir.deleteRecursively()
        }
    }

    /**
     * 处理单个 tar 条目。
     */
    private fun processTarEntry(
        tarEntry: TarArchiveEntry,
        tarStream: TarArchiveInputStream,
        prefixDir: File,
        pendingSymlinks: MutableList<SymlinkInfo>
    ) {
        val entryName = tarEntry.name.removePrefix("./")
        // 剥离 Termux 前缀路径
        val termuxPrefix = HostToolsManager.TERMUX_PREFIX
        val relativePath = when {
            entryName.startsWith(termuxPrefix + "/") -> entryName.substringAfter(termuxPrefix + "/")
            entryName == termuxPrefix -> ""
            entryName.startsWith("data/data/com.termux/files/") -> {
                // 可能是 usr 以外的路径（如 etc）
                entryName.removePrefix("data/data/com.termux/files/")
            }
            else -> entryName
        }

        if (relativePath.isBlank() || relativePath.startsWith("..")) {
            return
        }

        val outFile = File(prefixDir, relativePath)

        // 安全检查：防止路径穿越
        val canonicalTarget = prefixDir.canonicalFile
        val canonicalOut = outFile.canonicalFile
        if (!canonicalOut.path.startsWith(canonicalTarget.path)) {
            return
        }

        when {
            tarEntry.isSymbolicLink -> {
                // 延迟到所有文件解压后再创建符号链接
                val isAbs = tarEntry.linkName.startsWith("/")
                pendingSymlinks.add(SymlinkInfo(outFile, tarEntry.linkName, isAbs))
            }
            tarEntry.isDirectory -> {
                outFile.mkdirs()
            }
            tarEntry.isLink -> {
                // 硬链接：复制目标文件
                val targetName = tarEntry.linkName.removePrefix("./")
                    .removePrefix(termuxPrefix + "/")
                val targetFile = File(prefixDir, targetName)
                if (targetFile.exists()) {
                    outFile.parentFile?.mkdirs()
                    targetFile.copyTo(outFile, overwrite = true)
                    setExecIfBinary(relativePath, outFile)
                }
            }
            else -> {
                // 普通文件
                outFile.parentFile?.mkdirs()
                FileOutputStream(outFile).use { out ->
                    val buf = ByteArray(BUFFER_SIZE)
                    var n: Int
                    while (tarStream.read(buf).also { n = it } != -1) {
                        out.write(buf, 0, n)
                    }
                }
                setExecIfBinary(relativePath, outFile)
            }
        }
    }

    /**
     * 如果文件在 bin/ 或 libexec/ 目录下，设置可执行权限。
     */
    private fun setExecIfBinary(relativePath: String, file: File) {
        if (relativePath.startsWith("bin/") || relativePath.startsWith("libexec/")) {
            file.setExecutable(true, false)
        }
    }

    /**
     * 创建符号链接，失败时回退为复制文件。
     */
    private fun createSymlink(symlink: SymlinkInfo, prefixDir: File) {
        val linkPath = symlink.linkPath
        val target = symlink.target

        // 修复绝对路径中的 Termux 前缀
        val fixedTarget = if (target.startsWith("/data/data/com.termux/files/usr/")) {
            File(prefixDir, target.removePrefix("/data/data/com.termux/files/usr/")).absolutePath
        } else if (target.startsWith("/data/data/com.termux/files/")) {
            File(PathUtils.hostToolsRootDir, target.removePrefix("/data/data/com.termux/files/")).absolutePath
        } else {
            target
        }

        try {
            if (linkPath.exists()) linkPath.delete()
            linkPath.parentFile?.mkdirs()
            android.system.Os.symlink(fixedTarget, linkPath.absolutePath)
        } catch (e: Exception) {
            // 回退：复制目标文件
            val targetFile = if (target.startsWith("/")) {
                File(fixedTarget)
            } else {
                File(linkPath.parentFile, target)
            }
            // 修复相对路径目标中的 Termux 前缀
            val actualTarget = if (targetFile.absolutePath.contains("com.termux")) {
                File(prefixDir, targetFile.absolutePath.substringAfter("usr/"))
            } else {
                targetFile
            }
            if (actualTarget.exists() && actualTarget.isFile) {
                try {
                    actualTarget.copyTo(linkPath, overwrite = true)
                    if (linkPath.absolutePath.contains("/bin/")) {
                        linkPath.setExecutable(true, false)
                    }
                } catch (_: Exception) {
                    // 忽略复制失败
                }
            }
        }
    }

    // ==================== 后处理 ====================

    /**
     * 修复所有脚本中的 shebang。
     *
     * 将 #!/data/data/com.termux/files/usr/ 替换为实际 prefix 路径。
     *
     * 需要处理的目录：
     * - bin/: pip, meson 等用户可执行脚本
     * - libexec/git-core/: git-submodule, git-request-pull 等 git 子命令脚本
     *   （这些是 perl/shell 脚本，shebang 指向 Termux 的 perl/sh）
     *
     * 不修复 shebang 会导致：
     * - git submodule 报 "unable to execute"（找不到 perl）
     * - meson 无法启动（找不到 python3）
     */
    private fun fixShebangs(prefixDir: File) {
        val termuxPrefix = "/data/data/com.termux/files/usr"
        val actualPrefix = prefixDir.absolutePath

        // 需要修复 shebang 的目录列表
        val scriptDirs = listOf(
            File(prefixDir, "bin"),
            File(prefixDir, "libexec/git-core")
        )

        for (dir in scriptDirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            dir.listFiles()?.forEach { file ->
                if (!file.isFile) return@forEach
                fixShebangInFile(file, termuxPrefix, actualPrefix)
            }
        }
    }

    /**
     * 修复单个文件的 shebang。
     */
    private fun fixShebangInFile(file: File, termuxPrefix: String, actualPrefix: String) {
        try {
            val firstLine = file.bufferedReader().use { it.readLine() } ?: return
            if (firstLine.startsWith("#!$termuxPrefix")) {
                val newShebang = firstLine.replace(termuxPrefix, actualPrefix)
                val content = file.readText()
                file.writeText(newShebang + "\n" + content.substringAfter("\n"))
                file.setExecutable(true, false)
            }
        } catch (_: Exception) {
            // 忽略二进制文件等无法读取的文件
        }
    }

    /**
     * 设置所有 bin/ 和 libexec/ 目录下文件的可执行权限。
     */
    private fun setExecutablePermissions(prefixDir: File) {
        val binDir = File(prefixDir, "bin")
        if (binDir.exists()) {
            binDir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    file.setExecutable(true, false)
                }
            }
        }

        val libexecDir = File(prefixDir, "libexec")
        if (libexecDir.exists()) {
            libexecDir.walkTopDown().forEach { file ->
                if (file.isFile) {
                    file.setExecutable(true, false)
                }
            }
        }
    }

    /**
     * 创建系统工具的符号链接。
     *
     * Termux 包中的脚本 shebang 指向 /data/data/com.termux/files/usr/bin/sh，
     * fixShebangs 会将其替换为 <prefix>/bin/sh。
     *
     * 但 sh 不在 git/perl/python 的 .deb 包中（它由 Termux 的 dash 包提供），
     * 需要创建符号链接指向 Android 系统的 /system/bin/sh。
     *
     * 同理，其他系统工具（env, rm, cat 等）也需要链接到 /system/bin/。
     *
     * 不创建这些链接会导致：
     * - git submodule 报 "unable to execute"（git-submodule 脚本的 shebang 失效）
     * - 其他依赖 sh 的脚本无法运行
     */
    private fun createSystemSymlinks(prefixDir: File) {
        val binDir = File(prefixDir, "bin")
        if (!binDir.exists()) binDir.mkdirs()

        // 需要链接到 Android 系统的系统工具
        // 这些工具在 Termux 中由 dash/coreutils 等包提供，
        // 但我们只安装了 git/perl/python，所以需要链接到 /system/bin/
        val systemTools = listOf(
            "sh", "env", "cat", "cp", "mv", "rm", "mkdir", "rmdir",
            "ls", "ln", "chmod", "chown", "tr", "sed", "grep",
            "sort", "find", "wc", "head", "tail", "cut", "uname",
            "basename", "dirname", "test", "echo", "printf",
            "dd", "stat", "touch", "sleep"
        )

        for (tool in systemTools) {
            val link = File(binDir, tool)
            if (link.exists()) continue  // 已有（可能是 .deb 包自带的）

            val systemPath = "/system/bin/$tool"
            val systemFile = File(systemPath)
            if (systemFile.exists()) {
                try {
                    android.system.Os.symlink(systemPath, link.absolutePath)
                } catch (_: Exception) {
                    // 符号链接失败时尝试创建包装脚本
                    try {
                        link.writeText("#!/system/bin/sh\nexec $systemPath \"\$@\"\n")
                        link.setExecutable(true, false)
                    } catch (_: Exception) {
                        // 忽略
                    }
                }
            }
        }
    }

    /**
     * 确保 python3 符号链接存在。
     *
     * 如果只有 python3.X 而没有 python3，创建符号链接或复制。
     */
    private fun ensurePythonSymlink(prefixDir: File) {
        val binDir = File(prefixDir, "bin")
        val python3 = File(binDir, "python3")

        if (python3.exists()) return

        // 查找 python3.X
        var pythonVersioned: File? = null
        binDir.listFiles()?.forEach { file ->
            if (file.name.matches(Regex("python3\\.\\d+")) && file.canExecute()) {
                pythonVersioned = file
            }
        }

        if (pythonVersioned != null) {
            try {
                android.system.Os.symlink(pythonVersioned.name, python3.absolutePath)
            } catch (_: Exception) {
                // 回退：复制
                pythonVersioned.copyTo(python3, overwrite = true)
                python3.setExecutable(true, false)
            }
        }
    }

    // ==================== Meson via pip ====================

    /**
     * 通过 pip 安装 meson。
     *
     * meson 不是 Termux .deb 包，必须通过 pip install meson 安装。
     * 依赖 python-pip 包提供 pip 模块。
     *
     * 安装步骤：
     * 1. 查找 python3 解释器
     * 2. 设置 Python 运行环境（PYTHONHOME, LD_LIBRARY_PATH 等）
     * 3. 先运行 ensurepip 确保 pip 可用
     * 4. pip install meson
     * 5. 修复 meson 脚本的 shebang
     *
     * @return 是否安装成功
     */
    private fun installMesonViaPip(prefixDir: File): Boolean {
        val binDir = File(prefixDir, "bin")
        val libDir = File(prefixDir, "lib")

        // 查找 Python 解释器
        var pythonBin: File? = null
        binDir.listFiles()?.forEach { file ->
            if (file.name.matches(Regex("python3\\.\\d+")) && file.isFile) {
                if (!file.canExecute()) file.setExecutable(true, false)
                if (file.canExecute()) pythonBin = file
            }
        }
        if (pythonBin == null) {
            pythonBin = File(binDir, "python3")
            if (!pythonBin.exists() || !pythonBin.isFile) return false
            if (!pythonBin.canExecute()) pythonBin.setExecutable(true, false)
            if (!pythonBin.canExecute()) return false
        }

        // 设置环境变量
        val env = mutableMapOf<String, String>()
        env["PYTHONHOME"] = prefixDir.absolutePath
        env["LD_LIBRARY_PATH"] = libDir.absolutePath
        env["PATH"] = binDir.absolutePath + ":" + (System.getenv("PATH") ?: "/system/bin:/vendor/bin")
        env["HOME"] = PathUtils.appContext.filesDir.absolutePath

        // 查找 site-packages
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

        // 确保 TMPDIR 存在
        val tmpDir = File(PathUtils.appContext.filesDir, "tmp")
        if (!tmpDir.exists()) tmpDir.mkdirs()
        env["TMPDIR"] = tmpDir.absolutePath

        return try {
            // Step 1: 先运行 ensurepip 确保 pip 可用
            // python-pip 包可能已提供 pip，但 ensurepip 作为后备
            val ensurePb = ProcessBuilder(
                pythonBin!!.absolutePath, "-m", "ensurepip", "--upgrade"
            ).apply {
                redirectErrorStream(true)
                environment().putAll(env)
            }
            val ensureProc = ensurePb.start()
            ensureProc.inputStream.bufferedReader().readText()
            ensureProc.waitFor()

            // Step 2: pip install meson
            // --no-warn-script-location: 不警告脚本安装位置
            // --no-build-isolation: 使用已安装的 setuptools（避免联网下载隔离环境）
            val installPb = ProcessBuilder(
                pythonBin.absolutePath, "-m", "pip", "install",
                "meson", "--no-warn-script-location", "--no-build-isolation"
            ).apply {
                redirectErrorStream(true)
                environment().putAll(env)
            }
            val installProc = installPb.start()
            val installOutput = installProc.inputStream.bufferedReader().readText()
            val exitCode = installProc.waitFor()

            if (exitCode != 0) {
                // 重试：不加 --no-build-isolation（允许 pip 下载隔离依赖）
                val retryPb = ProcessBuilder(
                    pythonBin.absolutePath, "-m", "pip", "install",
                    "meson", "--no-warn-script-location"
                ).apply {
                    redirectErrorStream(true)
                    environment().putAll(env)
                }
                val retryProc = retryPb.start()
                retryProc.inputStream.bufferedReader().readText()
                val retryExit = retryProc.waitFor()
                if (retryExit != 0) return false
            }

            // Step 3: 修复 meson 脚本的 shebang
            // pip 安装的 meson 可执行脚本可能使用 #!/data/data/com.termux/... shebang
            fixShebangs(prefixDir)

            // 验证 meson 是否安装成功
            val mesonBin = File(binDir, "meson")
            if (mesonBin.exists()) {
                if (!mesonBin.canExecute()) mesonBin.setExecutable(true, false)
                true
            } else {
                // 可能安装到 site-packages/bin/ 或其他位置
                // 搜索 meson 可执行文件
                false
            }
        } catch (_: Exception) {
            false
        }
    }
}
