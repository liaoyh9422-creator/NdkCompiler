package com.ndk.compiler.ndk.project

import android.content.Context
import com.ndk.compiler.data.model.ProjectTemplate
import com.ndk.compiler.data.model.TemplateFile
import com.ndk.compiler.data.model.TemplateProject
import com.ndk.compiler.util.PathUtils
import java.io.File

/**
 * 模板项目管理器。
 *
 * 模板内容资源化放在 `assets/templates/<模板枚举名小写>/` 下，
 * 文本中的 `{{NAME}}` / `{{LIB_NAME}}` 在创建项目时替换为实际项目名 / 库名。
 * 新建文件用的代码骨架位于 `assets/snippets/`，通过 [snippet] 读取。
 */
class TemplateManager(private val context: Context) {

    /**
     * 创建模板项目。
     */
    fun createProject(
        template: ProjectTemplate,
        projectName: String,
        parentDir: File = PathUtils.projectsDir
    ): TemplateProject {
        val safeName = projectName.ifBlank { "NativeProject" }.replace(Regex("[^a-zA-Z0-9_]"), "_")
        var projectDir = File(parentDir, safeName)
        if (projectDir.exists()) {
            var counter = 1
            while (File(parentDir, "${safeName}_$counter").exists()) {
                counter++
            }
            projectDir = File(parentDir, "${safeName}_$counter")
        }
        projectDir.mkdirs()

        val files = loadTemplateFiles(template, safeName)

        files.forEach { templateFile ->
            val file = File(projectDir, templateFile.relativePath)
            file.parentFile?.mkdirs()
            file.writeText(templateFile.content)
        }

        return TemplateProject(
            name = projectDir.name,
            rootPath = projectDir.absolutePath,
            files = files
        )
    }

    /**
     * 新建文件用的代码骨架（`assets/snippets/<fileName>`），不存在时返回空串。
     */
    fun snippet(fileName: String): String = runCatching {
        context.assets.open("snippets/$fileName").bufferedReader().use { it.readText() }
    }.getOrDefault("")

    /**
     * 读取某个模板目录下的全部资源文件并替换占位符。
     */
    private fun loadTemplateFiles(template: ProjectTemplate, name: String): List<TemplateFile> {
        val libName = name.lowercase().replace("_", "")
        val root = "templates/" + template.name.lowercase()
        return listAssetFiles(root)
            .map { path ->
                val text = context.assets.open(path).bufferedReader().use { it.readText() }
                TemplateFile(
                    relativePath = path.removePrefix("$root/"),
                    content = text
                        .replace("{{NAME}}", name)
                        .replace("{{LIB_NAME}}", libName)
                )
            }
            .sortedBy { it.relativePath }
    }

    /**
     * 递归列出 assets 下指定目录的所有文件路径。
     */
    private fun listAssetFiles(path: String): List<String> {
        val children = context.assets.list(path) ?: return emptyList()
        if (children.isEmpty()) return listOf(path)
        return children.flatMap { listAssetFiles("$path/$it") }
    }
}
