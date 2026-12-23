package com.ndk.compiler.util

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * 应用统一的路径管理工具。
 *
 * 所有工作目录均位于应用私有目录下，无需申请存储权限。
 */
object PathUtils {

    internal lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
        ensureDirectories()
    }

    /** NDK 安装根目录 */
    val ndkRootDir: File
        get() = File(appContext.filesDir, "ndk")

    /** 当前 NDK 安装目录（解压后实际路径，动态探测） */
    val ndkInstallDir: File
        get() {
            // 默认路径
            val defaultDir = File(ndkRootDir, "android-ndk")
            if (defaultDir.exists()) return defaultDir
            // 动态探测：扫描 ndkRootDir 下的子目录，找到包含 source.properties 的
            ndkRootDir.listFiles()?.forEach { subDir ->
                if (subDir.isDirectory && File(subDir, "source.properties").exists()) {
                    return subDir
                }
            }
            // 兼容旧逻辑：查找 android-ndk-rXX 格式的目录
            ndkRootDir.listFiles()?.forEach { subDir ->
                if (subDir.isDirectory && subDir.name.startsWith("android-ndk")) {
                    return subDir
                }
            }
            return defaultDir
        }

    /** NDK 下载临时文件目录 */
    val ndkDownloadDir: File
        get() = File(appContext.cacheDir, "ndk_download")

    /** SDK 安装根目录 */
    val sdkRootDir: File
        get() = File(appContext.filesDir, "sdk")

    /** 当前 SDK 安装目录（解压后实际路径） */
    val sdkInstallDir: File
        get() = File(sdkRootDir, "android-sdk")

    /** SDK 下载临时文件目录 */
    val sdkDownloadDir: File
        get() = File(appContext.cacheDir, "sdk_download")

    /** Host Tools 安装根目录 */
    val hostToolsRootDir: File
        get() = File(appContext.filesDir, "host_tools")

    /** Host Tools prefix 目录（镜像 Termux 的 /data/data/com.termux/files/usr/） */
    val hostToolsPrefixDir: File
        get() = File(hostToolsRootDir, "prefix")

    /** Host Tools 下载临时文件目录 */
    val hostToolsDownloadDir: File
        get() = File(appContext.cacheDir, "host_tools_download")

    /** 默认源码工程目录 */
    val projectsDir: File
        get() = File(appContext.filesDir, "projects")

    /** 默认 .so 编译产物输出目录 */
    val outputDir: File
        get() = File(appContext.filesDir, "output")

    /** 编译临时工作目录 */
    val tempBuildDir: File
        get() = File(appContext.cacheDir, "build")

    /** 日志目录 */
    val logDir: File
        get() = File(appContext.filesDir, "logs")

    /**
     * 动态探测 NDK 的 host tag 目录。
     *
     * 不同 NDK 来源使用不同的 host tag：
     * - HomuHomu833/android-ndk-custom (r29): linux-arm64
     * - lzhiyong/termux-ndk (r29): linux-aarch64
     * - jzinferno2/termux-ndk (r24): linux-aarch64
     * - 官方 NDK: linux-x86_64 / darwin-x86_64 / windows-x86_64
     *
     * 此方法扫描 prebuilt 目录找到实际的 host tag。
     */
    fun detectHostTag(ndkPath: File): String? {
        val prebuiltDir = File(ndkPath, "toolchains/llvm/prebuilt")
        if (!prebuiltDir.exists() || !prebuiltDir.isDirectory) return null
        prebuiltDir.listFiles()?.forEach { subDir ->
            if (subDir.isDirectory && File(subDir, "bin").exists()) {
                return subDir.name
            }
        }
        return null
    }

    /**
     * 获取 NDK 工具链中 clang 所在的 bin 目录。
     * 自动探测 host tag，不硬编码。
     */
    fun ndkBinDir(ndkPath: File = ndkInstallDir): File {
        // 优先自动探测
        val hostTag = detectHostTag(ndkPath)
        if (hostTag != null) {
            return File(ndkPath, "toolchains/llvm/prebuilt/$hostTag/bin")
        }
        // 后备：依次尝试候选 host tag
        for (candidate in guessHostTagCandidates()) {
            val dir = File(ndkPath, "toolchains/llvm/prebuilt/$candidate/bin")
            if (dir.exists()) return dir
        }
        // 最终回退
        return File(ndkPath, "toolchains/llvm/prebuilt/${guessHostTag()}/bin")
    }

    /**
     * 推测主机标签（后备方案，当自动探测失败时使用）。
     */
    fun guessHostTag(): String {
        val arch = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        return when {
            arch.startsWith("arm64") -> "linux-aarch64"
            arch.startsWith("x86_64") -> "linux-x86_64"
            arch.startsWith("armeabi") -> "linux-arm"
            arch.startsWith("x86") -> "linux-x86"
            else -> "linux-aarch64"
        }
    }

    /**
     * 获取所有可能的 host tag 候选列表，用于多路径探测。
     *
     * 不同 NDK 来源对 arm64 设备使用不同的 host tag：
     * - lzhiyong/termux-ndk: linux-aarch64
     * - HomuHomu833/android-ndk-custom: linux-arm64
     *
     * 当 detectHostTag 失败时，可依次尝试这些候选。
     */
    fun guessHostTagCandidates(): List<String> {
        val arch = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        return when {
            arch.startsWith("arm64") -> listOf("linux-aarch64", "linux-arm64")
            arch.startsWith("x86_64") -> listOf("linux-x86_64")
            arch.startsWith("armeabi") -> listOf("linux-arm", "linux-armv7a")
            arch.startsWith("x86") -> listOf("linux-x86")
            else -> listOf("linux-aarch64", "linux-arm64")
        }
    }

    /**
     * 获取指定 NDK 路径下的 sysroot，用于头文件搜索。
     */
    fun ndkSysroot(ndkPath: File = ndkInstallDir): File {
        val hostTag = detectHostTag(ndkPath) ?: guessHostTag()
        return File(ndkPath, "toolchains/llvm/prebuilt/$hostTag/sysroot")
    }

    fun ensureDirectories() {
        listOf(
            ndkRootDir, ndkDownloadDir, sdkRootDir, sdkDownloadDir,
            hostToolsRootDir, hostToolsPrefixDir, hostToolsDownloadDir,
            projectsDir, outputDir, tempBuildDir, logDir
        ).forEach {
            if (!it.exists() && !it.mkdirs()) {
                android.util.Log.w("PathUtils", "Failed to create directory: ${it.absolutePath}")
            }
        }
    }

    /**
     * 计算文件或目录的可读大小描述。
     */
    fun formatSize(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB")
        var size = bytes.toDouble()
        var unitIndex = 0
        while (size >= 1024 && unitIndex < units.lastIndex) {
            size /= 1024
            unitIndex++
        }
        return String.format("%.1f %s", size, units[unitIndex])
    }

    /** 产物导出的下载目录根：Download/NdkCompiler */
    val downloadExportDir: File
        get() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "NdkCompiler")

    /** 指定项目的产物导出目录：Download/NdkCompiler/<项目名> */
    fun downloadOutputDir(projectName: String): File =
        File(downloadExportDir, projectName.ifBlank { "project" })

    /**
     * 递归删除目录。
     */
    fun deleteRecursively(file: File): Boolean {
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteRecursively(it) }
        }
        return file.delete()
    }
}
