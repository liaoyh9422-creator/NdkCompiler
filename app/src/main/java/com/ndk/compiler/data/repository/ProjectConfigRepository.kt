package com.ndk.compiler.data.repository

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 项目级编译配置，跟随项目目录保存（.ndkcompiler.json），
 * 切换项目时互不影响。
 */
@Serializable
data class ProjectBuildConfig(
    val buildMethod: String = "",
    val buildFileDir: String = "",
    val ndkBuildFileDir: String = "",
    val abi: String = "",
    val minApi: Int = 0,
    val outputName: String = ""
)

class ProjectConfigRepository {

    private val json = Json { ignoreUnknownKeys = true }

    private fun configFile(projectDir: File) = File(projectDir, CONFIG_FILE_NAME)

    fun load(projectDir: File): ProjectBuildConfig? = runCatching {
        val file = configFile(projectDir)
        if (!file.isFile) null else json.decodeFromString(ProjectBuildConfig.serializer(), file.readText())
    }.getOrNull()

    fun save(projectDir: File, config: ProjectBuildConfig) {
        runCatching {
            configFile(projectDir).writeText(json.encodeToString(ProjectBuildConfig.serializer(), config))
        }
    }

    companion object {
        const val CONFIG_FILE_NAME = ".ndkcompiler.json"
    }
}
