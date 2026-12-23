package com.ndk.compiler.ndk.toolchain

import com.ndk.compiler.data.model.DownloadSettings
import com.ndk.compiler.data.model.SdkState

import com.ndk.compiler.util.PathUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * SDK 下载与 7z 解压器。
 *
 * 从 GitHub 下载 android-sdk-aarch64.tar.xz（约 272MB），
 * 使用 Apache Commons Compress 流式解压（XZ + Tar）。
 *
 * 支持 GitHub 代理镜像（如 ghproxy.com）。
 */
class SdkDownloader(
    private val sdkManager: SdkManager,
    private val downloadSettings: suspend () -> DownloadSettings
) {

    /**
     * 下载并解压 SDK。
     *
     * 两阶段：
     * 1. 下载 7z 文件到缓存目录
     * 2. 解压到 SDK 安装目录
     */
    suspend fun downloadAndExtract(): Result<File> = withContext(Dispatchers.IO) {
        try {
            sdkManager.setState(SdkState.Downloading(0, 0, 0))

            // 清理旧安装
            PathUtils.deleteRecursively(PathUtils.sdkInstallDir)
            PathUtils.sdkInstallDir.mkdirs()

            // 阶段 1：下载
            val archiveFile = downloadFile()

            // 阶段 2：解压
            sdkManager.setState(SdkState.Extracting(0, ""))
            extractTarXz(archiveFile)

            // 清理下载文件
            archiveFile.delete()

            // 检测安装结果
            sdkManager.detectInstalledSdk()

            val state = sdkManager.state.value
            if (state is SdkState.Installed) {
                Result.success(state.path)
            } else {
                Result.failure(Exception("SDK 解压完成但未找到 cmake 可执行文件"))
            }
        } catch (e: Exception) {
            sdkManager.setState(SdkState.Failed(e.message ?: "未知错误"))
            Result.failure(e)
        }
    }

    /**
     * 下载 7z 文件，带进度回调。
     *
     * 支持 GitHub 代理镜像。
     */
    private suspend fun downloadFile(): File = withContext(Dispatchers.IO) {
        val downloadDir = PathUtils.sdkDownloadDir
        downloadDir.mkdirs()
        val targetFile = File(downloadDir, SdkManager.SDK_ARCHIVE_FILENAME)

        if (targetFile.exists()) {
            targetFile.delete()
        }

        // ==================== GitHub 代理 ====================
        val proxy = downloadSettings().githubProxyUrl
            .trim()
            .takeIf { it.isNotBlank() }

        val finalDownloadUrl = if (!proxy.isNullOrEmpty()) {
            proxy.trimEnd('/') + "/" + SdkManager.SDK_DOWNLOAD_URL.removePrefix("https://")
        } else {
            SdkManager.SDK_DOWNLOAD_URL
        }

        val url = URL(finalDownloadUrl)
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        connection.connect()

        val responseCode = connection.responseCode
        if (responseCode != 200) {
            connection.disconnect()
            throw Exception("下载失败：HTTP $responseCode")
        }

        val totalBytes = connection.contentLengthLong
        var downloadedBytes = 0L

        connection.inputStream.use { input ->
            FileOutputStream(targetFile).use { output ->
                val buffer = ByteArray(64 * 1024)
                var bytesRead: Int
                var lastProgress = -1
                while (input.read(buffer).also { bytesRead = it } != -1) {
                    output.write(buffer, 0, bytesRead)
                    downloadedBytes += bytesRead
                    val progress = if (totalBytes > 0) {
                        ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
                    } else {
                        -1
                    }
                    if (progress != lastProgress) {
                        sdkManager.setState(
                            SdkState.Downloading(progress, downloadedBytes, totalBytes)
                        )
                        lastProgress = progress
                    }
                }
            }
        }
        connection.disconnect()

        if (!targetFile.exists() || targetFile.length() == 0L) {
            throw Exception("下载的文件为空或不存在")
        }

        targetFile
    }

    /**
     * 使用 Apache Commons Compress 流式解压 tar.xz 文件。
     *
     * tar.xz 无法随机访问，只能单遍顺序解压，进度按已读取的压缩字节估算。
     */
    private suspend fun extractTarXz(archiveFile: File): Unit = withContext(Dispatchers.IO) {
        val targetDir = PathUtils.sdkInstallDir
        targetDir.mkdirs()
        val canonicalTarget = targetDir.canonicalFile.path
        val totalBytes = archiveFile.length().coerceAtLeast(1L)
        var lastProgress = -1
        var currentName = ""

        archiveFile.inputStream().buffered().use { raw ->
            val counting = CountingInputStream(raw) { read ->
                val progress = ((read * 100) / totalBytes).toInt().coerceIn(0, 100)
                if (progress != lastProgress) {
                    lastProgress = progress
                    sdkManager.setState(SdkState.Extracting(progress, currentName))
                }
            }
            XZCompressorInputStream(counting).use { xz ->
                TarArchiveInputStream(xz).use { tis ->
                    var entry = tis.nextEntry as? TarArchiveEntry
                    while (entry != null) {
                        currentName = entry.name
                        val outFile = File(targetDir, entry.name)

                        // 安全检查：防止路径穿越
                        if (!outFile.canonicalFile.path.startsWith(canonicalTarget)) {
                            entry = tis.nextEntry as? TarArchiveEntry
                            continue
                        }

                        when {
                            entry.isSymbolicLink -> {
                                outFile.parentFile?.mkdirs()
                                if (outFile.exists()) outFile.delete()
                                createSymlinkOrWrapper(outFile, entry.linkName)
                            }
                            entry.isLink -> { /* 硬链接目标已单独解出，跳过 */ }
                            entry.isDirectory -> outFile.mkdirs()
                            else -> {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { out -> tis.copyTo(out) }
                                val isExecutableName = EXECUTABLE_NAMES.any { entry.name.endsWith(it) }
                                if (entry.name.contains("/bin/") || isExecutableName) {
                                    outFile.setExecutable(true, false)
                                }
                            }
                        }
                        entry = tis.nextEntry as? TarArchiveEntry
                    }
                }
            }
        }
        sdkManager.setState(SdkState.Extracting(100, currentName))
    }

    /**
     * 创建符号链接；失败时写成 shell 包装脚本，用 exec -a 恢复 argv[0]。
     */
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

    /**
     * 读取字节计数包装流，用于估算解压进度。
     */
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

    companion object {
        private val EXECUTABLE_NAMES = listOf(
            "cmake", "ninja", "aapt", "aapt2", "aidl", "zipalign",
            "adb", "fastboot", "sqlite3", "make"
        )
    }
}
