package com.ndk.compiler.data.model

import java.io.File

/**
 * Android SDK 安装状态。
 */
sealed class SdkState {
    /** 未安装 */
    data object NotInstalled : SdkState()
    /** 下载中（进度 0-100） */
    data class Downloading(val progress: Int, val downloadedBytes: Long, val totalBytes: Long) : SdkState()
    /** 解压中（进度 0-100） */
    data class Extracting(val progress: Int, val currentFile: String) : SdkState()
    /** 已安装 */
    data class Installed(val path: File, val cmakePath: File?, val ninjaPath: File?) : SdkState()
    /** 安装失败 */
    data class Failed(val message: String) : SdkState()
}
