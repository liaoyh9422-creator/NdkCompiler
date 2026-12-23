package com.ndk.compiler.data.model

import java.io.File

/**
 * Host Tools (Git / Meson / Python) 安装状态。
 */
sealed class HostToolsState {
    /** 未安装 */
    data object NotInstalled : HostToolsState()
    /** 下载中（进度 0-100） */
    data class Downloading(val progress: Int, val message: String) : HostToolsState()
    /** 解压中（进度 0-100） */
    data class Extracting(val progress: Int, val message: String) : HostToolsState()
    /** 配置中（修复 shebang、设置权限等） */
    data class Configuring(val progress: Int, val message: String) : HostToolsState()
    /** 已安装 */
    data class Installed(
        val prefixDir: File,
        val gitPath: File?,
        val mesonPath: File?,
        val pythonPath: File?,
        val perlPath: File? = null,
        val arch: String,
        /** 额外安装的工具包列表（如 nasm, yasm, make 等） */
        val additionalPackages: List<String> = emptyList()
    ) : HostToolsState()
    /** 安装失败 */
    data class Failed(val message: String) : HostToolsState()
}
