package com.ndk.compiler.data.model

/**
 * 项目列表条目，对应 projectsDir 下的一个一级子目录。
 */
data class ProjectInfo(
    val name: String,
    val path: String,
    val lastModified: Long,
    val fileCount: Int
)
