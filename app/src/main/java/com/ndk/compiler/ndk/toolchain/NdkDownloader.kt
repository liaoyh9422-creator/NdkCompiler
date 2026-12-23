package com.ndk.compiler.ndk.toolchain

import com.ndk.compiler.data.model.DownloadSettings
import com.ndk.compiler.data.model.NdkState
import com.ndk.compiler.data.model.NdkVersion

import android.content.Context
import android.system.Os
import com.ndk.compiler.util.LogStore
import com.ndk.compiler.util.PathUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * NDK 自动下载与解压器。
 *
 * 采用**两阶段处理**：
 * 1. 下载阶段：将压缩包完整下载到本地临时文件。
 * 2. 解压阶段：流式解压，按读取字节数驱动进度。
 *
 * 支持 GitHub 代理镜像（如 ghproxy.com）。
 */
class NdkDownloader(
    private val context: Context,
    private val ndkManager: NdkManager,
    private val downloadSettings: suspend () -> DownloadSettings
) {

    private val _downloadProgress = MutableStateFlow(0)
    val downloadProgress = _downloadProgress.asStateFlow()

    private val _extractProgress = MutableStateFlow(0)
    val extractProgress = _extractProgress.asStateFlow()

    private val _installLogs = MutableStateFlow<List<String>>(
        LogStore.loadInstallLogs(context)
    )
    val installLogs: StateFlow<List<String>> = _installLogs.asStateFlow()

    private var isCancelled = false

    suspend fun downloadAndExtract(version: NdkVersion): Result<File> =
        withContext(Dispatchers.IO) {
            isCancelled = false
            _downloadProgress.value = 0
            _extractProgress.value = 0

            var versionDir: File? = null
            var archiveFile: File? = null

            try {
                versionDir = File(PathUtils.ndkRootDir, version.name)
                if (versionDir.exists()) {
                    PathUtils.deleteRecursively(versionDir)
                }
                versionDir.mkdirs()

                archiveFile = File(PathUtils.ndkRootDir, "${version.name}.download")

                // ==================== GitHub 代理 ====================
                val proxy = downloadSettings().githubProxyUrl
                    .trim()
                    .takeIf { it.isNotBlank() }

                val finalDownloadUrl = if (!proxy.isNullOrEmpty()) {
                    proxy.trimEnd('/') + "/" + version.downloadUrl.removePrefix("https://")
                } else {
                    version.downloadUrl
                }

                // ==================== 阶段一：下载 ====================
                appendInstallLog("[下载] 连接服务器: $finalDownloadUrl")
                ndkManager.setState(NdkState.Downloading(0, 0, -1))

                val connection = followRedirects(URL(finalDownloadUrl), maxRedirects = 5)
                connection.connect()

                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    throw RuntimeException("下载失败，HTTP $responseCode")
                }

                val totalBytes = connection.contentLengthLong
                appendInstallLog(
                    "[下载] 开始下载到本地文件" +
                    (if (totalBytes > 0) "，大小: ${PathUtils.formatSize(totalBytes)}" else "")
                )

                if (isCancelled) {
                    throw RuntimeException("下载已取消")
                }

                connection.inputStream.use { input ->
                    FileOutputStream(archiveFile).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var received = 0L
                        while (true) {
                            if (isCancelled) throw RuntimeException("下载已取消")
                            val n = input.read(buffer)
                            if (n <= 0) break
                            output.write(buffer, 0, n)
                            received += n

                            val progress = if (totalBytes > 0) {
                                (received * 100 / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                _downloadProgress.value
                            }
                            _downloadProgress.value = progress
                            ndkManager.setState(
                                NdkState.Downloading(progress, received, totalBytes)
                            )
                        }
                    }
                }

                _downloadProgress.value = 100
                appendInstallLog("[下载] 下载完成: ${PathUtils.formatSize(archiveFile.length())}")

                if (isCancelled) {
                    throw RuntimeException("下载已取消")
                }

                // ==================== 阶段二：解压 ====================
                appendInstallLog("[解压] 从本地文件流式解压，格式: ${version.archiveFormat}")
                ndkManager.setState(NdkState.Extracting(0))

                val archiveSize = archiveFile.length().coerceAtLeast(1L)
                val extractedDir = FileInputStream(archiveFile).use { fis ->
                    val countingStream = CountingInputStream(fis) { read ->
                        if (isCancelled) return@CountingInputStream
                        val progress = (read * 100 / archiveSize).toInt().coerceIn(0, 100)
                        _extractProgress.value = progress
                        ndkManager.setState(NdkState.Extracting(progress))
                    }

                    when (version.archiveFormat) {
                        "zip" -> extractZipStream(countingStream, versionDir)
                        "tar.xz" -> extractTarXzStream(
                            countingStream,
                            version.stripComponents,
                            versionDir
                        )
                        else -> throw RuntimeException("不支持的格式: ${version.archiveFormat}")
                    }
                }

                _extractProgress.value = 100
                appendInstallLog("[解压] 流式解压完成")

                archiveFile.delete()
                archiveFile = null

                appendInstallLog("[权限配置] 解压完成，开始配置可执行文件及符号链接包装权限...")
                PermissionHelper.makeToolchainExecutable(
                    extractedDir,
                    object : PermissionHelper.PermissionListener {
                        override fun onLog(message: String) {
                            appendInstallLog("[权限配置] $message")
                        }
                    }
                )

                ndkManager.customNdkPath = extractedDir.absolutePath
                ndkManager.detectInstalledNdk()

                LogStore.saveInstallLogs(context, _installLogs.value)

                Result.success(extractedDir)
            } catch (e: Exception) {
                archiveFile?.let { if (it.exists()) try { it.delete() } catch (_: Exception) {} }
                versionDir?.let { dir ->
                    if (dir.exists()) {
                        try { PathUtils.deleteRecursively(dir) } catch (_: Exception) {}
                    }
                }
                if (isCancelled) {
                    ndkManager.setState(NdkState.NotInstalled)
                } else {
                    ndkManager.setState(NdkState.Failed(e.message ?: "下载失败"))
                }
                Result.failure(e)
            }
        }

    private fun appendInstallLog(message: String) {
        _installLogs.value = _installLogs.value + message
    }

    fun cancel() {
        isCancelled = true
    }

    private fun followRedirects(url: URL, maxRedirects: Int): HttpURLConnection {
        var currentUrl = url
        var redirects = 0
        while (redirects < maxRedirects) {
            val conn = currentUrl.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("User-Agent", "NdkCompiler/1.0")
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw RuntimeException("重定向位置为空")
                currentUrl = URL(currentUrl, location)
                redirects++
                continue
            }
            return conn
        }
        throw RuntimeException("重定向次数过多")
    }

    private suspend fun extractZipStream(input: InputStream, targetDir: File): File =
        withContext(Dispatchers.IO) {
            targetDir.mkdirs()
            appendInstallLog("[解压] 使用 ZipInputStream 流式解压 zip...")

            var processedEntries = 0
            ZipInputStream(input).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (isCancelled) throw RuntimeException("解压已取消")

                    val outputFile = File(targetDir, entry.name)
                    if (!outputFile.canonicalPath.startsWith(targetDir.canonicalPath)) {
                        zis.closeEntry()
                        entry = zis.nextEntry
                        continue
                    }

                    if (entry.isDirectory) {
                        outputFile.mkdirs()
                    } else {
                        outputFile.parentFile?.mkdirs()
                        FileOutputStream(outputFile).use { zis.copyTo(it) }
                        if (entry.name.contains("/bin/") || entry.name.endsWith(".sh")) {
                            outputFile.setExecutable(true, false)
                        }
                    }

                    processedEntries++
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            appendInstallLog("[解压] zip 流式解压完成，共处理 $processedEntries 个条目")
            findNdkRoot(targetDir) ?: targetDir
        }

    private suspend fun extractTarXzStream(
        input: InputStream,
        stripComponents: Int,
        targetDir: File
    ): File = withContext(Dispatchers.IO) {
        targetDir.mkdirs()
        appendInstallLog("[解压] 使用 Apache Commons Compress 流式解压 tar.xz（单遍）...")

        var processedEntries = 0

        XZCompressorInputStream(input).use { xzis ->
            TarArchiveInputStream(xzis).use { tis ->
                var entry = tis.nextEntry as? TarArchiveEntry
                while (entry != null) {
                    if (isCancelled) throw RuntimeException("解压已取消")

                    val entryName = stripPathComponents(entry.name, stripComponents)
                    if (entryName.isNotEmpty()) {
                        val outputFile = File(targetDir, entryName)
                        if (!outputFile.canonicalPath.startsWith(targetDir.canonicalPath)) {
                            entry = tis.nextEntry as? TarArchiveEntry
                            continue
                        }

                        when {
                            entry.isSymbolicLink -> {
                                outputFile.parentFile?.mkdirs()
                                if (outputFile.exists()) outputFile.delete()
                                createSymlinkOrWrapper(outputFile, entry.linkName)
                            }
                            entry.isLink -> { /* skip */ }
                            entry.isDirectory -> outputFile.mkdirs()
                            else -> {
                                outputFile.parentFile?.mkdirs()
                                FileOutputStream(outputFile).use { out ->
                                    tis.copyTo(out)
                                }
                                if (entryName.contains("/bin/") || entryName.endsWith(".sh")) {
                                    outputFile.setExecutable(true, false)
                                }
                            }
                        }
                    }

                    processedEntries++
                    entry = tis.nextEntry as? TarArchiveEntry
                }
            }
        }

        appendInstallLog("[解压] tar.xz 流式解压完成，共处理 $processedEntries 个条目")
        findNdkRoot(targetDir) ?: targetDir
    }

    private fun stripPathComponents(path: String, count: Int): String {
        if (count <= 0) return path
        val parts = path.split("/")
        return if (parts.size > count) {
            parts.drop(count).joinToString("/")
        } else {
            ""
        }
    }

    private fun createSymlinkOrWrapper(linkFile: File, target: String) {
        try {
            Os.symlink(target, linkFile.absolutePath)
        } catch (_: Exception) {
            linkFile.writeText(
                "#!/system/bin/sh\n" +
                "DIR=\$(cd \"\$(dirname \"\$0\")\" && pwd)\n" +
                "exec -a ${linkFile.name} \"\$DIR/$target\" \"\$@\"\n"
            )
            linkFile.setExecutable(true, false)
        }
    }

    private class CountingInputStream(
        private val source: InputStream,
        private val onRead: (Long) -> Unit
    ) : InputStream() {
        private var totalRead = 0L

        override fun read(): Int {
            val b = source.read()
            if (b != -1) {
                totalRead++
                onRead(totalRead)
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = source.read(b, off, len)
            if (n > 0) {
                totalRead += n
                onRead(totalRead)
            }
            return n
        }

        override fun available(): Int = try { source.available() } catch (_: Exception) { 0 }
        override fun close() = source.close()
    }

    private fun findNdkRoot(baseDir: File): File? {
        if (File(baseDir, "source.properties").exists()) return baseDir
        baseDir.listFiles()?.forEach { sub ->
            if (sub.isDirectory && File(sub, "source.properties").exists()) return sub
        }
        return null
    }

    companion object {
        private const val BUFFER_SIZE = 8192
    }
}
