package com.ndk.compiler.ndk.build

import com.ndk.compiler.ndk.toolchain.NdkManager

import com.ndk.compiler.data.model.BuildLog
import com.ndk.compiler.data.model.LogLevel
import com.ndk.compiler.data.model.CompileTask
import java.io.File

/**
 * 链接时依赖解析器。
 *
 * 通过分析 ELF 文件的 DT_NEEDED 条目，自动发现共享库的传递依赖关系，
 * 避免用户手动指定所有依赖库。
 *
 * 核心功能：
 * 1. 读取 .so 文件的 DT_NEEDED 条目（使用 llvm-readelf）
 * 2. 递归解析传递依赖（A → B → C）
 * 3. 在库搜索路径中自动定位依赖库文件
 * 4. 自动生成缺失的 -l 链接标志
 * 5. 检测循环依赖
 *
 * 典型场景：编译 OpenSSL 时，libssl.so 依赖 libcrypto.so，
 * 用户只需指定 libssl，解析器会自动发现并添加 libcrypto 的链接。
 */
class LinkDependencyResolver(
    private val ndkManager: NdkManager
) {

    /**
     * 链接依赖解析结果。
     *
     * @param directDependencies 直接依赖（DT_NEEDED 第一层）
     * @param transitiveDependencies 传递依赖（递归解析所有层级）
     * @param missingLibraries 未在搜索路径中找到的依赖库
     * @param resolvedLibPaths 已定位的依赖库文件路径
     * @param hasCycle 是否检测到循环依赖
     */
    data class LinkResolution(
        val directDependencies: List<String>,
        val transitiveDependencies: List<String>,
        val missingLibraries: List<String>,
        val resolvedLibPaths: List<String>,
        val hasCycle: Boolean
    )

    /**
     * 解析指定库文件的链接依赖。
     *
     * 读取库文件的 DT_NEEDED 条目，递归解析所有传递依赖，
     * 在库搜索路径中定位依赖库文件路径。
     *
     * @param libraryFile 要分析的库文件（.so 或 .a）
     * @param libraryPaths 库搜索路径列表
     * @param alreadyLinked 已链接的库名列表（避免重复解析）
     * @param task 编译任务（用于日志）
     * @param onLog 日志回调
     * @return 链接依赖解析结果
     */
    fun resolveLinkDependencies(
        libraryFile: File,
        libraryPaths: List<String>,
        alreadyLinked: List<String> = emptyList(),
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ): LinkResolution {
        task.addLog(LogLevel.INFO, "=== 链接依赖解析 ===")
        onLog(BuildLog(LogLevel.INFO, "=== 链接依赖解析 ==="))
        task.addLog(LogLevel.INFO, "分析目标: ${libraryFile.name}")
        onLog(BuildLog(LogLevel.INFO, "分析目标: ${libraryFile.name}"))

        val directDeps = readDtNeeded(libraryFile)
        if (directDeps.isEmpty()) {
            task.addLog(LogLevel.INFO, "未发现 DT_NEEDED 依赖（可能是静态库或无依赖）")
            onLog(BuildLog(LogLevel.INFO, "未发现 DT_NEEDED 依赖（可能是静态库或无依赖）"))
            return LinkResolution(emptyList(), emptyList(), emptyList(), emptyList(), false)
        }

        task.addLog(LogLevel.INFO, "直接依赖 (DT_NEEDED): ${directDeps.joinToString(", ")}")
        onLog(BuildLog(LogLevel.INFO, "直接依赖 (DT_NEEDED): ${directDeps.joinToString(", ")}"))

        // 递归解析传递依赖
        val visited = mutableSetOf<String>()
        val transitive = mutableListOf<String>()
        val resolvedPaths = mutableListOf<String>()
        val missing = mutableListOf<String>()
        val inProgress = mutableSetOf<String>() // 用于检测循环依赖
        var hasCycle = false

        val alreadyLinkedSet = alreadyLinked.map { normalizeLibName(it) }.toMutableSet()

        for (dep in directDeps) {
            val cycleDetected = resolveTransitiveRecursive(
                dep, libraryPaths, visited, transitive, resolvedPaths,
                missing, inProgress, alreadyLinkedSet, task, onLog
            )
            if (cycleDetected) hasCycle = true
        }

        // 过滤掉已经链接的库
        val newTransitive = transitive.filter { normalizeLibName(it) !in alreadyLinkedSet }

        if (newTransitive.isNotEmpty()) {
            task.addLog(LogLevel.INFO, "传递依赖 (自动添加): ${newTransitive.joinToString(", ")}")
            onLog(BuildLog(LogLevel.INFO, "传递依赖 (自动添加): ${newTransitive.joinToString(", ")}"))
        }
        if (resolvedPaths.isNotEmpty()) {
            task.addLog(LogLevel.INFO, "已定位依赖库: ${resolvedPaths.size} 个")
            onLog(BuildLog(LogLevel.INFO, "已定位依赖库: ${resolvedPaths.size} 个"))
            resolvedPaths.forEach { path ->
                task.addLog(LogLevel.INFO, "  → ${File(path).name}")
                onLog(BuildLog(LogLevel.INFO, "  → ${File(path).name}"))
            }
        }
        if (missing.isNotEmpty()) {
            task.addLog(LogLevel.WARNING, "未定位的依赖: ${missing.joinToString(", ")}")
            onLog(BuildLog(LogLevel.WARNING, "未定位的依赖: ${missing.joinToString(", ")}"))
        }
        if (hasCycle) {
            task.addLog(LogLevel.WARNING, "检测到循环依赖，已截断递归解析")
            onLog(BuildLog(LogLevel.WARNING, "检测到循环依赖，已截断递归解析"))
        }

        return LinkResolution(
            directDependencies = directDeps,
            transitiveDependencies = newTransitive,
            missingLibraries = missing,
            resolvedLibPaths = resolvedPaths,
            hasCycle = hasCycle
        )
    }

    /**
     * 批量解析多个库文件的链接依赖。
     *
     * @param libraryFiles 库文件列表
     * @param libraryPaths 库搜索路径
     * @param alreadyLinked 已链接的库名列表
     * @param task 编译任务
     * @param onLog 日志回调
     * @return 合并后的链接解析结果
     */
    fun resolveLinkDependenciesBatch(
        libraryFiles: List<File>,
        libraryPaths: List<String>,
        alreadyLinked: List<String> = emptyList(),
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ): LinkResolution {
        if (libraryFiles.isEmpty()) {
            return LinkResolution(emptyList(), emptyList(), emptyList(), emptyList(), false)
        }

        val allDirect = mutableListOf<String>()
        val allTransitive = mutableListOf<String>()
        val allMissing = mutableListOf<String>()
        val allResolved = mutableListOf<String>()
        var anyCycle = false
        val accumulatedLinked = alreadyLinked.toMutableList()

        for (libFile in libraryFiles) {
            val result = resolveLinkDependencies(
                libFile, libraryPaths, accumulatedLinked, task, onLog
            )
            allDirect.addAll(result.directDependencies)
            allTransitive.addAll(result.transitiveDependencies)
            allMissing.addAll(result.missingLibraries)
            allResolved.addAll(result.resolvedLibPaths)
            if (result.hasCycle) anyCycle = true
            // 累积已链接的库，避免重复解析
            accumulatedLinked.addAll(result.transitiveDependencies)
        }

        return LinkResolution(
            directDependencies = allDirect.distinct(),
            transitiveDependencies = allTransitive.distinct(),
            missingLibraries = allMissing.distinct(),
            resolvedLibPaths = allResolved.distinct(),
            hasCycle = anyCycle
        )
    }

    /**
     * 从链接解析结果生成需要添加的 -l 链接标志。
     *
     * 将传递依赖库名转换为 -l<name> 格式。
     */
    fun generateLinkFlags(resolution: LinkResolution): List<String> {
        return resolution.transitiveDependencies.map { dep ->
            val name = normalizeLibName(dep)
            "-l$name"
        }.distinct() // 防御性去重
    }

    // ==================== 内部方法 ====================

    /**
     * 读取 ELF 文件的 DT_NEEDED 条目。
     *
     * 使用 NDK 工具链中的 llvm-readelf 解析动态段。
     * 静态库 (.a) 无动态段，返回空列表。
     */
    private fun readDtNeeded(libraryFile: File): List<String> {
        // 静态库无 DT_NEEDED（处理带版本号的扩展名，如 libfoo.a.1.2.3）
        val name = libraryFile.name
        val isStaticLib = name.endsWith(".a") || name.contains(".a.")
        if (isStaticLib) return emptyList()

        val readelf = ndkManager.findLlvmReadelf() ?: return emptyList()

        return try {
            val command = listOf(
                readelf.absolutePath,
                "-d", // 显示动态段
                libraryFile.absolutePath
            )
            val processBuilder = ProcessBuilder(command).apply {
                redirectErrorStream(true)
            }
            val process = processBuilder.start()
            try {
                val output = process.inputStream.bufferedReader().readText()
                process.waitFor()

                // 解析输出中的 NEEDED 条目
                // 格式: 0x0000000000000001 (NEEDED) Shared library: [libcrypto.so]
                val neededRegex = Regex("""\(NEEDED\)\s+Shared library:\s*\[([^\]]+)\]""")
                neededRegex.findAll(output)
                    .map { it.groupValues[1] }
                    .toList()
            } finally {
                process.destroyForcibly()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * 递归解析传递依赖。
     *
     * @return 是否检测到循环依赖
     */
    private fun resolveTransitiveRecursive(
        depName: String,
        libraryPaths: List<String>,
        visited: MutableSet<String>,
        transitive: MutableList<String>,
        resolvedPaths: MutableList<String>,
        missing: MutableList<String>,
        inProgress: MutableSet<String>,
        alreadyLinked: MutableSet<String>,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ): Boolean {
        val normalizedName = normalizeLibName(depName)
        if (normalizedName in visited) return false
        if (normalizedName in alreadyLinked) return false

        // 循环依赖检测
        if (normalizedName in inProgress) {
            task.addLog(LogLevel.WARNING, "  循环依赖: $normalizedName")
            onLog(BuildLog(LogLevel.WARNING, "  循环依赖: $normalizedName"))
            return true
        }

        inProgress.add(normalizedName)

        // 在库搜索路径中定位依赖库文件
        val depFile = locateLibrary(depName, libraryPaths)
        var cycleDetected = false
        if (depFile != null) {
            resolvedPaths.add(depFile.absolutePath)
            transitive.add(depName)

            // 递归解析该依赖的依赖
            val subDeps = readDtNeeded(depFile)
            for (subDep in subDeps) {
                // 累积递归返回值，向上传播循环依赖检测结果
                if (resolveTransitiveRecursive(
                        subDep, libraryPaths, visited, transitive, resolvedPaths,
                        missing, inProgress, alreadyLinked, task, onLog
                    )) {
                    cycleDetected = true
                }
            }
        } else {
            // 库文件未找到，记录到 missing（使用 depName 一致去重）
            if (depName !in missing) {
                missing.add(depName)
            }
            // 即使未找到文件，仍记录为传递依赖（用户可能通过 -l 方式链接）
            transitive.add(depName)
        }

        visited.add(normalizedName)
        inProgress.remove(normalizedName)
        return cycleDetected
    }

    /**
     * 在库搜索路径中定位库文件。
     *
     * 支持版本化 .so 文件（如 libfoo.so.1.2.3）：
     * - 先尝试原始文件名精确匹配
     * - 再尝试剥离版本号后的基础名（libfoo.so）
     * - 最后尝试 .a 静态库
     */
    private fun locateLibrary(libName: String, libraryPaths: List<String>): File? {
        // libName 可能是 "libcrypto.so"、"libfoo.so.1.2.3" 或 "crypto"
        val fileName = if (libName.startsWith("lib")) libName else "lib$libName"

        // 剥离版本号后的基础文件名（libfoo.so.1.2.3 → libfoo.so）
        val baseFileName = stripVersionSuffix(fileName)

        for (path in libraryPaths) {
            val dir = File(path)
            if (!dir.exists() || !dir.isDirectory) continue

            // 1. 优先精确匹配原始文件名
            if (fileName != baseFileName) {
                val exactFile = File(dir, fileName)
                if (exactFile.exists() && exactFile.isFile) return exactFile
            }

            // 2. 匹配基础 .so 文件
            val soName = if (baseFileName.endsWith(".so")) baseFileName else "$baseFileName.so"
            val soFile = File(dir, soName)
            if (soFile.exists() && soFile.isFile) return soFile

            // 3. 匹配 .a 静态库
            val aName = if (baseFileName.endsWith(".a")) baseFileName else "$baseFileName.a"
            val aFile = File(dir, aName)
            if (aFile.exists() && aFile.isFile) return aFile
        }
        return null
    }

    /**
     * 剥离 .so 文件的版本号后缀。
     * "libfoo.so.1.2.3" → "libfoo.so"
     * "libfoo.so" → "libfoo.so"
     * "libfoo.a.1" → "libfoo.a"
     */
    private fun stripVersionSuffix(fileName: String): String {
        // 如果包含 .so，取到 .so 为止
        val soIndex = fileName.indexOf(".so")
        if (soIndex >= 0) {
            return fileName.substring(0, soIndex + 3) // 包含 ".so"
        }
        // 如果包含 .a，取到 .a 为止
        val aIndex = fileName.indexOf(".a")
        if (aIndex >= 0) {
            return fileName.substring(0, aIndex + 2) // 包含 ".a"
        }
        return fileName
    }

    /**
     * 规范化库名，去除 lib 前缀和文件扩展名（含版本号）。
     * "libcrypto.so" → "crypto"
     * "libfoo.so.1.2.3" → "foo"
     * "libcrypto" → "crypto"
     * "crypto" → "crypto"
     */
    private fun normalizeLibName(name: String): String {
        var result = name.trim()
        if (result.startsWith("lib")) result = result.substring(3)
        // 去除 .so 及其版本号后缀（如 .so.1.2.3）
        val soIndex = result.indexOf(".so")
        if (soIndex >= 0) {
            result = result.substring(0, soIndex)
        } else {
            // 去除 .a 及其版本号后缀
            val aIndex = result.indexOf(".a")
            if (aIndex >= 0) {
                result = result.substring(0, aIndex)
            } else {
                // 无已知扩展名，取最后一个点之前的部分
                result = result.substringBeforeLast(".")
            }
        }
        return result
    }
}
