package com.ndk.compiler.ndk.project

import com.ndk.compiler.data.model.BuildMethod
import java.io.File

/**
 * 根据项目目录结构推断构建方式（用于导入第三方项目、切换项目时自动选择）。
 */
object BuildSystemDetector {

    data class Detected(
        val method: BuildMethod,
        val buildFileDir: String,
        val ndkBuildFileDir: String
    )

    private val SKIP_DIRS = setOf(".git", ".gradle", ".idea", "build", "out", "node_modules")

    fun detect(projectDir: File): Detected? {
        if (!projectDir.isDirectory) return null
        val root = projectDir.absolutePath

        if (File(projectDir, "jni/Android.mk").exists() || File(projectDir, "Android.mk").exists()) {
            return Detected(BuildMethod.NDK_BUILD, root, root)
        }
        findFile(projectDir, "CMakeLists.txt")?.let {
            return Detected(BuildMethod.CMAKE, it.parentFile?.absolutePath ?: root, root)
        }
        findFile(projectDir, "meson.build")?.let {
            return Detected(BuildMethod.MESON, it.parentFile?.absolutePath ?: root, root)
        }
        if (File(projectDir, "Configure").isFile) return Detected(BuildMethod.PERL_CONFIGURE, root, root)
        if (File(projectDir, "configure").isFile) return Detected(BuildMethod.AUTOTOOLS, root, root)
        if (File(projectDir, "Makefile").isFile || File(projectDir, "makefile").isFile) {
            return Detected(BuildMethod.MAKE, root, root)
        }
        if (findSourceFile(projectDir) != null) return Detected(BuildMethod.CLANG, root, root)
        return null
    }

    private fun findFile(root: File, name: String): File? =
        root.walkTopDown()
            .maxDepth(6)
            .onEnter { it == root || it.name !in SKIP_DIRS }
            .firstOrNull { it.isFile && it.name == name }

    private fun findSourceFile(root: File): File? =
        root.walkTopDown()
            .maxDepth(6)
            .onEnter { it == root || it.name !in SKIP_DIRS }
            .firstOrNull { it.isFile && it.extension.lowercase() in setOf("c", "cpp", "cc", "cxx") }
}
