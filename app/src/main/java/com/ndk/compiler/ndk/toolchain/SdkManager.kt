package com.ndk.compiler.ndk.toolchain

import com.ndk.compiler.data.model.SdkState

import android.content.Context
import com.ndk.compiler.util.PathUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Android SDK 管理器。
 *
 * 管理从 GitHub 下载 android-sdk-aarch64.tar.xz 并解压，
 * 该 SDK 包含：
 * - cmake 4.2.1、ninja 1.13.2（CMake 构建系统）
 * - build-tools 35.0.0、platform-tools 35.0.2
 * - platforms/android-XX/android.jar（JVM .class 格式核心类库，
 *   包含 java.lang.Object、java.lang.String 等核心类，
 *   供 ECJ 编译器作为 bootclasspath 使用）
 *
 * 下载链接：https://github.com/lzhiyong/termux-ndk/releases/download/android-sdk/android-sdk-aarch64.tar.xz
 * 文件大小：约 272MB，tar.xz 格式
 */
class SdkManager(private val context: Context) {

    private val _state = MutableStateFlow<SdkState>(SdkState.NotInstalled)
    val state: StateFlow<SdkState> = _state.asStateFlow()

    companion object {
        const val SDK_DOWNLOAD_URL =
            "https://github.com/lzhiyong/termux-ndk/releases/download/android-sdk/android-sdk-aarch64.tar.xz"
        const val SDK_ARCHIVE_FILENAME = "android-sdk-aarch64.tar.xz"
    }

    /**
     * 检测已安装的 SDK，查找 cmake 和 ninja 可执行文件。
     */
    fun detectInstalledSdk() {
        val sdkDir = PathUtils.sdkInstallDir
        if (!sdkDir.exists() || sdkDir.list()?.isEmpty() != false) {
            // 可能在根目录而非子目录
            if (!sdkDir.exists()) {
                _state.value = SdkState.NotInstalled
                return
            }
        }

        val cmakePath = findCmakeInDir(sdkDir)
        val ninjaPath = findNinjaInDir(sdkDir)

        if (cmakePath != null) {
            _state.value = SdkState.Installed(
                path = sdkDir,
                cmakePath = cmakePath,
                ninjaPath = ninjaPath
            )
        } else {
            _state.value = SdkState.NotInstalled
        }
    }

    /**
     * 在 SDK 目录中递归查找 cmake 可执行文件。
     */
    private fun findCmakeInDir(dir: File): File? {
        if (!dir.exists() || !dir.isDirectory) return null
        dir.walkTopDown().forEach { file ->
            if (file.isFile && file.name == "cmake" && file.canExecute()) {
                return file
            }
        }
        return null
    }

    /**
     * 在 SDK 目录中递归查找 ninja 可执行文件。
     */
    private fun findNinjaInDir(dir: File): File? {
        if (!dir.exists() || !dir.isDirectory) return null
        dir.walkTopDown().forEach { file ->
            if (file.isFile && file.name == "ninja" && file.canExecute()) {
                return file
            }
        }
        return null
    }

    /**
     * 获取已安装 SDK 中的 cmake 路径。
     */
    fun getCmakePath(): File? {
        val current = _state.value
        return if (current is SdkState.Installed) current.cmakePath else null
    }

    /**
     * 获取已安装 SDK 中的 ninja 路径。
     */
    fun getNinjaPath(): File? {
        val current = _state.value
        return if (current is SdkState.Installed) current.ninjaPath else null
    }

    /**
     * 获取已安装 SDK 中的 android.jar 路径（JVM .class 格式）。
     *
     * SDK 包含 platforms/android-XX/android.jar，其中 XX 为 API 级别。
     * 此 jar 包含 java.lang.Object、java.lang.String 等 Java 核心类，
     * 以及 android.app.Activity 等 Android 框架类，均为 JVM 字节码格式，
     * 可被 ECJ 编译器读取。
     *
     * @return android.jar 文件路径，如未安装或不存在则返回 null
     */
    fun getAndroidJarPath(): File? {
        val sdkDir = getInstalledSdkPath() ?: PathUtils.sdkInstallDir
        if (!sdkDir.exists()) return null

        // 搜索 platforms/android-XX/android.jar
        val platformsDir = File(sdkDir, "platforms")
        if (platformsDir.exists()) {
            val androidJar = platformsDir.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("android-") }
                ?.maxByOrNull { dir ->
                    dir.name.removePrefix("android-").substringBefore("-").toIntOrNull() ?: 0
                }
                ?.let { File(it, "android.jar") }
            if (androidJar != null && androidJar.exists() && androidJar.length() > 0) {
                return androidJar
            }
        }

        // 搜索 SDK 目录下任意位置的 android.jar
        sdkDir.walkTopDown().forEach { file ->
            if (file.name == "android.jar" && file.isFile && file.length() > 0) {
                return file
            }
        }
        return null
    }

    /**
     * SDK 是否已安装（cmake 可用）。
     */
    fun isInstalled(): Boolean = _state.value is SdkState.Installed

    /**
     * 获取 SDK 安装路径。
     */
    fun getInstalledSdkPath(): File? {
        val current = _state.value
        return if (current is SdkState.Installed) current.path else null
    }

    fun setState(state: SdkState) {
        _state.value = state
    }

    /**
     * 删除已安装的 SDK。
     */
    fun uninstall() {
        PathUtils.deleteRecursively(PathUtils.sdkInstallDir)
        PathUtils.deleteRecursively(PathUtils.sdkRootDir)
        PathUtils.sdkRootDir.mkdirs()
        _state.value = SdkState.NotInstalled
    }
}
