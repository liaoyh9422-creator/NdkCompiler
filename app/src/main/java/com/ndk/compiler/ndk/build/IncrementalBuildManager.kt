package com.ndk.compiler.ndk.build

import com.ndk.compiler.data.model.Abi
import com.ndk.compiler.data.model.BuildLog
import com.ndk.compiler.data.model.CompileConfig
import com.ndk.compiler.data.model.LogLevel
import com.ndk.compiler.data.model.CompileTask
import com.ndk.compiler.util.PathUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 增量构建管理器。
 *
 * 实现 Clang 直接编译模式下的增量构建，避免每次全量重编译所有源文件。
 *
 * 核心机制：
 * 1. 文件指纹追踪：记录每个源文件的 SHA-256 哈希和最后修改时间
 * 2. 头文件依赖追踪：通过 clang -M 生成依赖关系（.d 文件），追踪 #include 依赖
 * 3. 增量判定：源文件未变更且其依赖的头文件未变更时，跳过重新编译
 * 4. .o 文件缓存：将编译产物 .o 文件缓存在持久化目录中，跨构建复用
 * 5. 构建清单：以 JSON 格式持久化构建状态，应用重启后仍可复用缓存
 *
 * 适用范围：仅 Clang 直接编译模式（SHARED_LIBRARY / STATIC_LIBRARY / EXECUTABLE）
 *
 * 构建流程：
 * 1. 加载上次的构建清单（build-manifest.json）
 * 2. 对每个源文件，用 clang -M 生成头文件依赖
 * 3. 比较源文件和头文件的哈希/时间戳
 * 4. 仅重新编译变更的源文件（及其依赖者）
 * 5. 链接所有 .o 文件（含缓存的未变更 .o）生成最终产物
 * 6. 保存新的构建清单
 */
class IncrementalBuildManager {

    /**
     * 单个源文件的构建状态。
     *
     * @param sourcePath 源文件绝对路径
     * @param sourceHash 源文件内容 SHA-256
     * @param lastModified 源文件最后修改时间戳
     * @param headerDeps 头文件依赖列表（绝对路径）
     * @param headerHashes 头文件路径 → SHA-256 的映射
     * @param objFile 对应的 .o 文件路径
     * @param objHash .o 文件内容 SHA-256（用于验证缓存完整性）
     * @param compileFlagsHash 编译参数哈希（参数变更时强制重编译）
     */
    data class FileBuildState(
        val sourcePath: String,
        val sourceHash: String,
        val lastModified: Long,
        val headerDeps: List<String>,
        val headerHashes: Map<String, String>,
        val objFile: String,
        val objHash: String,
        val compileFlagsHash: String
    )

    /**
     * 构建清单（整个项目的构建状态）。
     *
     * @param configHash 编译配置哈希（ABI/优化级别等变更时全量重编译）
     * @param files 每个源文件的构建状态
     */
    data class BuildManifest(
        val configHash: String,
        val files: Map<String, FileBuildState>
    )

    /**
     * 增量分析结果。
     *
     * @param needRecompile 需要重新编译的源文件列表
     * @param canReuse 可复用缓存的源文件列表（及其 .o 路径）
     * @param allObjFiles 所有 .o 文件路径（含新编译和缓存的）
     * @param isFullRebuild 是否需要全量重编译（配置变更或首次构建）
     */
    data class IncrementalAnalysis(
        val needRecompile: List<File>,
        val canReuse: List<Pair<File, File>>, // (sourceFile, objFile)
        val allObjFiles: List<File>,
        val isFullRebuild: Boolean
    )

    /**
     * 获取增量构建的缓存目录。
     *
     * 每个 ABI 有独立的缓存目录，避免不同架构的 .o 文件混淆。
     */
    fun getIncrementalCacheDir(abi: Abi): File {
        val cacheDir = File(PathUtils.appContext.cacheDir, "incremental/${abi.displayName}")
        if (!cacheDir.exists()) cacheDir.mkdirs()
        return cacheDir
    }

    /**
     * 为源文件生成稳定的 .o 缓存文件名。
     *
     * 使用源文件绝对路径的 SHA-256 短哈希 + 基名，保证：
     * - 同一源文件无论在列表中的顺序如何，始终映射到同一个 .o（重排序不致缓存失效）
     * - 不同目录下同名源文件不会碰撞
     */
    fun objFileFor(sourceFile: File, cacheDir: File): File {
        val pathHash = sha256(sourceFile.absolutePath).take(16)
        val baseName = sourceFile.nameWithoutExtension.take(48)
        return File(cacheDir, "${baseName}_${pathHash}.o")
    }

    /**
     * 分析哪些源文件需要重新编译。
     *
     * @param sourceFiles 源文件列表
     * @param config 当前编译配置
     * @param compiler clang 编译器路径
     * @param ndkPath NDK 路径
     * @param task 编译任务
     * @param onLog 日志回调
     * @return 增量分析结果
     */
    fun analyzeIncremental(
        sourceFiles: List<File>,
        config: CompileConfig,
        compiler: File,
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ): IncrementalAnalysis {
        val cacheDir = getIncrementalCacheDir(config.abi)
        val manifestFile = File(cacheDir, "build-manifest.json")
        val manifest = loadManifest(manifestFile)

        val configHash = computeConfigHash(config)

        // 配置变更或首次构建 → 全量重编译
        if (manifest == null) {
            task.addLog(LogLevel.INFO, "=== 增量构建：首次构建，全量编译 ===")
            onLog(BuildLog(LogLevel.INFO, "=== 增量构建：首次构建，全量编译 ==="))
        } else if (manifest.configHash != configHash) {
            task.addLog(LogLevel.INFO, "=== 增量构建：编译配置已变更，全量重编译 ===")
            onLog(BuildLog(LogLevel.INFO, "=== 增量构建：编译配置已变更，全量重编译 ==="))
        }

        if (manifest == null || manifest.configHash != configHash) {
            // 清理旧缓存
            cacheDir.listFiles()?.forEach { if (it.name != manifestFile.name) it.delete() }
            return IncrementalAnalysis(
                needRecompile = sourceFiles,
                canReuse = emptyList(),
                allObjFiles = sourceFiles.map { src -> objFileFor(src, cacheDir) },
                isFullRebuild = true
            )
        }

        task.addLog(LogLevel.INFO, "=== 增量构建分析 ===")
        onLog(BuildLog(LogLevel.INFO, "=== 增量构建分析 ==="))

        val needRecompile = mutableListOf<File>()
        val canReuse = mutableListOf<Pair<File, File>>()
        val allObjFiles = mutableListOf<File>()
        val flagsHash = computeFlagsHash(config)

        for ((index, sourceFile) in sourceFiles.withIndex()) {
            val objFile = objFileFor(sourceFile, cacheDir)
            allObjFiles.add(objFile)

            val previousState = manifest.files[sourceFile.absolutePath]

            if (previousState == null) {
                // 新文件，需要编译
                needRecompile.add(sourceFile)
                task.addLog(LogLevel.INFO, "  [新增] ${sourceFile.name}")
                onLog(BuildLog(LogLevel.INFO, "  [新增] ${sourceFile.name}"))
                continue
            }

            // 检查源文件是否变更
            val currentHash = computeFileHash(sourceFile)
            val currentModified = sourceFile.lastModified()

            if (currentHash != previousState.sourceHash) {
                needRecompile.add(sourceFile)
                task.addLog(LogLevel.INFO, "  [变更] ${sourceFile.name}")
                onLog(BuildLog(LogLevel.INFO, "  [变更] ${sourceFile.name}"))
                continue
            }

            // 检查编译参数是否变更
            if (flagsHash != previousState.compileFlagsHash) {
                needRecompile.add(sourceFile)
                task.addLog(LogLevel.INFO, "  [参数变更] ${sourceFile.name}")
                onLog(BuildLog(LogLevel.INFO, "  [参数变更] ${sourceFile.name}"))
                continue
            }

            // 检查头文件依赖是否变更
            val headerChanged = checkHeaderDependenciesChanged(previousState, sourceFile)
            if (headerChanged) {
                needRecompile.add(sourceFile)
                task.addLog(LogLevel.INFO, "  [头文件变更] ${sourceFile.name}")
                onLog(BuildLog(LogLevel.INFO, "  [头文件变更] ${sourceFile.name}"))
                continue
            }

            // 检查缓存的 .o 文件是否存在且完整
            if (!objFile.exists() || objFile.length() == 0L) {
                needRecompile.add(sourceFile)
                task.addLog(LogLevel.INFO, "  [缓存丢失] ${sourceFile.name}")
                onLog(BuildLog(LogLevel.INFO, "  [缓存丢失] ${sourceFile.name}"))
                continue
            }

            // 可以复用缓存的 .o 文件
            canReuse.add(Pair(sourceFile, objFile))
        }

        val reusedCount = canReuse.size
        val recompileCount = needRecompile.size
        task.addLog(LogLevel.INFO, "增量分析完成: $recompileCount 个需重编译, $reusedCount 个可复用缓存")
        onLog(BuildLog(LogLevel.INFO, "增量分析完成: $recompileCount 个需重编译, $reusedCount 个可复用缓存"))

        if (reusedCount > 0) {
            val savedTime = "节省 ${reusedCount} 个文件的编译时间"
            task.addLog(LogLevel.INFO, savedTime)
            onLog(BuildLog(LogLevel.INFO, savedTime))
        }

        return IncrementalAnalysis(
            needRecompile = needRecompile,
            canReuse = canReuse,
            allObjFiles = allObjFiles,
            isFullRebuild = false
        )
    }

    /**
     * 生成头文件依赖关系（通过 clang -M -MM）。
     *
     * @param compiler clang 编译器
     * @param sourceFile 源文件
     * @param config 编译配置
     * @param ndkPath NDK 路径
     * @return 头文件依赖列表（绝对路径）
     */
    fun generateHeaderDependencies(
        compiler: File,
        sourceFile: File,
        config: CompileConfig,
        ndkPath: File
    ): List<String> {
        return try {
            val cmd = mutableListOf<String>()
            cmd.add(compiler.absolutePath)
            cmd.add("--target=${config.abi.triple}${config.minApi}")
            cmd.add("-M") // 生成依赖关系
            cmd.add("-MF") // 输出到 stdout（使用 - 后）
            cmd.add("-")

            // sysroot
            val sysroot = PathUtils.ndkSysroot(ndkPath)
            if (sysroot.exists()) {
                cmd.add("--sysroot=${sysroot.absolutePath}")
            }

            // include 路径
            config.includePaths.forEach { cmd.add("-I$it") }

            // 额外参数
            if (config.extraFlags.isNotBlank()) {
                splitArgumentsSafe(config.extraFlags).forEach { cmd.add(it) }
            }

            // C++ 模式
            val isCpp = config.language == com.ndk.compiler.data.model.SourceLanguage.CPP ||
                    com.ndk.compiler.data.model.SourceLanguage.fromFileName(sourceFile.name) ==
                    com.ndk.compiler.data.model.SourceLanguage.CPP
            if (isCpp) {
                cmd.add("-x")
                cmd.add("c++")
                if (config.cppStl.cxxFlags.isNotBlank()) {
                    splitArgumentsSafe(config.cppStl.cxxFlags).forEach { cmd.add(it) }
                }
            }

            // 源文件
            cmd.add(sourceFile.absolutePath)

            val process = ProcessBuilder(cmd).apply {
                redirectErrorStream(true)
            }.start()
            val output = process.inputStream.bufferedReader().readText()
            process.waitFor()

            // 解析 Makefile 依赖格式
            // 格式: target.o: source.c header1.h header2.h ...
            parseMakefileDependencies(output, sourceFile)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * 保存构建状态到清单文件。
     *
     * 在编译完成后调用，记录每个源文件的最终状态。
     *
     * @param analysis 增量分析结果
     * @param sourceFiles 源文件列表
     * @param config 编译配置
     * @param compiler clang 编译器
     * @param ndkPath NDK 路径
     */
    fun saveBuildManifest(
        analysis: IncrementalAnalysis,
        sourceFiles: List<File>,
        config: CompileConfig,
        compiler: File,
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ) {
        val cacheDir = getIncrementalCacheDir(config.abi)
        val manifestFile = File(cacheDir, "build-manifest.json")
        val configHash = computeConfigHash(config)
        val flagsHash = computeFlagsHash(config)
        val oldManifest = loadManifest(manifestFile)

        val fileStates = mutableMapOf<String, FileBuildState>()

        // 保留可复用的旧状态
        analysis.canReuse.forEach { (source, objFile) ->
            val oldState = oldManifest?.files?.get(source.absolutePath)
            if (oldState != null) {
                fileStates[source.absolutePath] = oldState
            }
        }

        // 更新新编译的文件状态
        for (sourceFile in analysis.needRecompile) {
            val index = sourceFiles.indexOf(sourceFile)
            if (index < 0) continue
            val objFile = analysis.allObjFiles.getOrNull(index) ?: continue

            if (!objFile.exists()) continue

            val sourceHash = computeFileHash(sourceFile)
            val headerDeps = generateHeaderDependencies(compiler, sourceFile, config, ndkPath)
            val headerHashes = mutableMapOf<String, String>()
            for (header in headerDeps) {
                val hFile = File(header)
                if (hFile.exists()) {
                    headerHashes[header] = computeFileHash(hFile)
                }
            }
            val objHash = computeFileHash(objFile)

            fileStates[sourceFile.absolutePath] = FileBuildState(
                sourcePath = sourceFile.absolutePath,
                sourceHash = sourceHash,
                lastModified = sourceFile.lastModified(),
                headerDeps = headerDeps,
                headerHashes = headerHashes,
                objFile = objFile.absolutePath,
                objHash = objHash,
                compileFlagsHash = flagsHash
            )
        }

        val manifest = BuildManifest(configHash, fileStates)
        saveManifest(manifest, manifestFile)

        task.addLog(LogLevel.INFO, "增量构建清单已保存 (${fileStates.size} 个文件)")
        onLog(BuildLog(LogLevel.INFO, "增量构建清单已保存 (${fileStates.size} 个文件)"))
    }

    /**
     * 清理指定 ABI 的增量构建缓存。
     */
    fun clearCache(abi: Abi) {
        val cacheDir = getIncrementalCacheDir(abi)
        cacheDir.deleteRecursively()
        cacheDir.mkdirs()
    }

    /**
     * 清理所有 ABI 的增量构建缓存。
     */
    fun clearAllCaches() {
        val baseDir = File(PathUtils.appContext.cacheDir, "incremental")
        baseDir.deleteRecursively()
        baseDir.mkdirs()
    }

    // ==================== 内部方法 ====================

    /**
     * 检查头文件依赖是否变更。
     */
    private fun checkHeaderDependenciesChanged(
        previousState: FileBuildState,
        sourceFile: File
    ): Boolean {
        for (headerPath in previousState.headerDeps) {
            val headerFile = File(headerPath)
            if (!headerFile.exists()) {
                // 头文件被删除 → 变更
                return true
            }
            val oldHash = previousState.headerHashes[headerPath]
            if (oldHash == null) {
                // 新发现的头文件 → 变更
                return true
            }
            val currentHash = computeFileHash(headerFile)
            if (currentHash != oldHash) {
                // 头文件内容变更
                return true
            }
        }
        return false
    }

    /**
     * 计算编译配置的哈希（影响整体构建的参数）。
     *
     * 配置变更时全量重编译。
     */
    private fun computeConfigHash(config: CompileConfig): String {
        val sb = StringBuilder()
        sb.append(config.abi.name)
        sb.append(config.minApi)
        sb.append(config.optimization.name)
        sb.append(config.cStandard.name)
        sb.append(config.cppStandard.name)
        sb.append(config.warningLevel.name)
        sb.append(config.sanitizer.name)
        sb.append(config.fPIC)
        sb.append(config.shared)
        sb.append(config.debugSymbols)
        sb.append(config.enableLto)
        sb.append(config.cppStl.name)
        sb.append(config.visibility)
        sb.append(config.language.name)
        sb.append(config.outputType.name)
        sb.append(config.pchHeader)
        return sha256(sb.toString())
    }

    /**
     * 计算编译参数的哈希（影响单文件编译的参数）。
     *
     * 参数变更时仅重编译受影响的文件。
     */
    private fun computeFlagsHash(config: CompileConfig): String {
        val sb = StringBuilder()
        sb.append(config.extraFlags)
        sb.append("|")
        sb.append(config.includePaths.sorted().joinToString(";"))
        sb.append("|")
        sb.append(config.cStandard.flag)
        sb.append("|")
        sb.append(config.cppStandard.flag)
        sb.append("|")
        sb.append(config.warningLevel.flags)
        sb.append("|")
        sb.append(config.sanitizer.cflags)
        sb.append("|")
        sb.append(config.pchHeader)
        return sha256(sb.toString())
    }

    /**
     * 计算文件 SHA-256 哈希。
     */
    private fun computeFileHash(file: File): String {
        return try {
            val bytes = file.readBytes()
            sha256(bytes)
        } catch (e: Exception) {
            ""
        }
    }

    private fun sha256(input: String): String = sha256(input.toByteArray())

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    /**
     * 解析 Makefile 依赖格式。
     *
     * 输入格式：
     * target.o: source.c \
     *   /path/to/header1.h \
     *   /path/to/header2.h
     */
    private fun parseMakefileDependencies(output: String, sourceFile: File): List<String> {
        val deps = mutableListOf<String>()
        // 找到冒号后的内容
        val colonIndex = output.indexOf(':')
        if (colonIndex < 0) return deps

        val depsPart = output.substring(colonIndex + 1)
        // 按空白分割（处理换行续行符 \）
        val tokens = depsPart.replace("\\", " ").split(Regex("\\s+"))
        for (token in tokens) {
            val trimmed = token.trim()
            if (trimmed.isEmpty()) continue
            // 排除源文件自身
            val absPath = File(trimmed).absolutePath
            if (absPath != sourceFile.absolutePath) {
                deps.add(absPath)
            }
        }
        return deps
    }

    /**
     * 安全的参数分割（不依赖 CompilerEngine 的 private 方法）。
     */
    private fun splitArgumentsSafe(args: String): List<String> {
        val result = mutableListOf<String>()
        val regex = Regex("""[^\s"']+|"([^"]*)"|'([^']*)'""")
        for (match in regex.findAll(args)) {
            val token = match.groupValues[1].ifEmpty {
                match.groupValues[2].ifEmpty { match.value }
            }
            if (token.isNotBlank()) result.add(token)
        }
        return result
    }

    // ==================== 清单持久化 ====================

    private fun loadManifest(file: File): BuildManifest? {
        if (!file.exists()) return null
        return try {
            val json = JSONObject(file.readText())
            val configHash = json.getString("configHash")
            val filesArray = json.getJSONArray("files")
            val files = mutableMapOf<String, FileBuildState>()

            for (i in 0 until filesArray.length()) {
                val fileJson = filesArray.getJSONObject(i)
                val sourcePath = fileJson.getString("sourcePath")
                val headerDepsArray = fileJson.getJSONArray("headerDeps")
                val headerDeps = (0 until headerDepsArray.length()).map { headerDepsArray.getString(it) }
                val headerHashesJson = fileJson.getJSONObject("headerHashes")
                val headerHashes = mutableMapOf<String, String>()
                headerHashesJson.keys().forEach { key ->
                    headerHashes[key] = headerHashesJson.getString(key)
                }

                files[sourcePath] = FileBuildState(
                    sourcePath = sourcePath,
                    sourceHash = fileJson.getString("sourceHash"),
                    lastModified = fileJson.getLong("lastModified"),
                    headerDeps = headerDeps,
                    headerHashes = headerHashes,
                    objFile = fileJson.getString("objFile"),
                    objHash = fileJson.getString("objHash"),
                    compileFlagsHash = fileJson.getString("compileFlagsHash")
                )
            }

            BuildManifest(configHash, files)
        } catch (e: Exception) {
            null
        }
    }

    private fun saveManifest(manifest: BuildManifest, file: File) {
        try {
            val json = JSONObject()
            json.put("configHash", manifest.configHash)
            val filesArray = JSONArray()
            for ((_, state) in manifest.files) {
                val fileJson = JSONObject()
                fileJson.put("sourcePath", state.sourcePath)
                fileJson.put("sourceHash", state.sourceHash)
                fileJson.put("lastModified", state.lastModified)
                val headerDepsArray = JSONArray()
                state.headerDeps.forEach { headerDepsArray.put(it) }
                fileJson.put("headerDeps", headerDepsArray)
                val headerHashesJson = JSONObject()
                state.headerHashes.forEach { (k, v) -> headerHashesJson.put(k, v) }
                fileJson.put("headerHashes", headerHashesJson)
                fileJson.put("objFile", state.objFile)
                fileJson.put("objHash", state.objHash)
                fileJson.put("compileFlagsHash", state.compileFlagsHash)
                filesArray.put(fileJson)
            }
            json.put("files", filesArray)
            file.writeText(json.toString(2))
        } catch (e: Exception) {
            // 保存失败不影响构建
        }
    }
}
