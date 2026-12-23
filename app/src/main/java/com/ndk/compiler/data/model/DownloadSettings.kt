package com.ndk.compiler.data.model

/**
 * 下载相关配置快照。
 *
 * 由设置层（AppContainer）提供，下载器本身不直接依赖 SettingsRepository。
 */
data class DownloadSettings(
    val githubProxyUrl: String = "",
    val hostToolsRepoUrl: String = ""
)
