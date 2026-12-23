package com.ndk.compiler.data.model

import java.io.File

/**
 * NDK 安装状态。
 */
sealed class NdkState {
    /** 未安装 */
    data object NotInstalled : NdkState()
    /** 正在下载 */
    data class Downloading(val progress: Int, val receivedBytes: Long, val totalBytes: Long) : NdkState()
    /** 正在解压 */
    data class Extracting(val progress: Int) : NdkState()
    /** 已安装就绪 */
    data class Installed(val ndkPath: File, val version: String) : NdkState()
    /** 安装失败 */
    data class Failed(val reason: String) : NdkState()
}

/**
 * 可下载的 NDK 版本信息。
 *
 * @param archiveFormat 压缩格式：zip / tar.xz
 * @param stripComponents 解压时去除的路径层级（tar.xz 通常为 1）
 */
data class NdkVersion(
    val name: String,
    val displayName: String,
    val downloadUrl: String,
    val archiveFormat: String = "zip",
    val stripComponents: Int = 0,
    val isRecommended: Boolean = false
)

/**
 * 已安装的 NDK 版本信息。
 *
 * @param dirName ndkRootDir 下的子目录名（版本标识）
 * @param ndkPath NDK 根目录（包含 source.properties）
 * @param version 从 source.properties 解析的版本号
 * @param isActive 是否为当前激活的版本
 */
data class InstalledNdkInfo(
    val dirName: String,
    val ndkPath: File,
    val version: String,
    val isActive: Boolean
)
