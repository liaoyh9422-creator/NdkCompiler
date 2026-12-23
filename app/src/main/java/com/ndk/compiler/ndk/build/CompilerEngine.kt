package com.ndk.compiler.ndk.build

import com.ndk.compiler.ndk.toolchain.NdkManager
import com.ndk.compiler.ndk.toolchain.HostToolsManager

import android.system.Os
import com.ndk.compiler.data.model.Abi
import com.ndk.compiler.data.model.BuildLog
import com.ndk.compiler.data.model.BuildMethod
import com.ndk.compiler.data.model.CompileConfig
import com.ndk.compiler.data.model.CompileTask
import com.ndk.compiler.data.model.CppStl
import com.ndk.compiler.data.model.DiagnosticInfo
import com.ndk.compiler.data.model.DiagnosticSeverity
import com.ndk.compiler.data.model.LogLevel
import com.ndk.compiler.data.model.OutputType
import com.ndk.compiler.data.model.Sanitizer
import com.ndk.compiler.data.model.SourceLanguage
import com.ndk.compiler.util.PathUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/**
 * 编译结果。
 */
data class CompileResult(
    val success: Boolean,
    val exitCode: Int,
    val outputFiles: List<File>,
    val diagnostics: List<DiagnosticInfo>
)

/**
 * 编译引擎。
 *
 * 使用 clang/clang++ 直接编译，支持三种输出类型：
 * - 共享库 (.so)
 * - 静态库 (.a，通过 llvm-ar 归档)
 * - 可执行文件
 *
 * 核心策略：始终使用真实 ELF 编译器 (clang-XX) + --target 参数，
 * 不依赖 NDK wrapper 脚本（其 shebang `#!/usr/bin/env sh` 在 Android 上不可用）。
 */
class CompilerEngine(
    private val ndkManager: NdkManager,
    private val hostToolsManager: HostToolsManager? = null,
    private val dependencyManager: DependencyManager? = null,
    private val linkDependencyResolver: LinkDependencyResolver? = null,
    private val incrementalBuildManager: IncrementalBuildManager? = null
) {

    companion object {
        /**
         * 无缓冲头文件内容。
         *
         * 通过构造函数属性 __attribute__((constructor)) 在 main 之前执行，
         * 将 stdout/stderr 设为无缓冲模式 (_IONBF)。
         *
         * 原因：当 stdout 连接到管道（非终端）时，C 运行时默认完全缓冲，
         * printf("提示：") 不带 \n 的输出会滞留在内部缓冲区，
         * 直到缓冲区满或程序退出才写入管道 —— 导致交互式程序
         * （scanf 等待输入时）的提示文字永远不显示。
         *
         * 设为无缓冲后，每次 printf 立即写入管道，实现实时交互。
         */
        private const val NOBUF_HEADER = """#ifndef NOBUF_H
#define NOBUF_H
#include <stdio.h>
static void _nobuf_init_(void) __attribute__((constructor));
static void _nobuf_init_(void) {
    setvbuf(stdout, (char *)0, _IONBF, 0);
    setvbuf(stderr, (char *)0, _IONBF, 0);
}
#endif
"""
    }

    /**
     * 获取无缓冲头文件路径，首次调用时写入 filesDir。
     * 通过 -include 参数注入到每个可执行文件的编译中。
     */
    private val nobufHeader: File by lazy {
        val file = File(PathUtils.appContext.filesDir, "nobuf.h")
        if (!file.exists()) {
            file.writeText(NOBUF_HEADER)
        }
        file
    }

    /**
     * 执行一次编译任务。
     */
    suspend fun compile(
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ): CompileResult = withContext(Dispatchers.IO) {
        val config = task.config

        // Java 编译和 JNI 混合编译由 TaskScheduler 处理，不应到达这里
        if (config.buildMethod == BuildMethod.JAVAC || config.buildMethod == BuildMethod.JNI) {
            val msg = if (config.buildMethod == BuildMethod.JNI) {
                "JNI 混合编译应由 TaskScheduler 处理"
            } else {
                "Java 编译应由 JavaDexCompiler 处理"
            }
            onLog(BuildLog(LogLevel.ERROR, msg))
            return@withContext CompileResult(false, -1, emptyList(), emptyList())
        }

        // 1. 验证 NDK 安装
        val ndkPath = ndkManager.getInstalledNdkPath()
        if (ndkPath == null) {
            val msg = "NDK 未安装，请先下载 NDK"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return@withContext CompileResult(false, -1, emptyList(), emptyList())
        }

        // 2. 通用前置步骤：修复 NDK host tag 符号链接和 wrapper shebang
        // 此前仅在 CMake 路径触发，现在提升为所有 C/C++ 构建方式的通用前置步骤
        fixNdkHostTagSymlink(ndkPath, task, onLog)
        fixNdkWrapperShebangs(ndkPath, task, onLog)

        // 2.5 构建前清理所有构建缓存（用户可选）
        if (config.cleanBeforeBuild) {
            cleanAllBuildCaches(task, onLog)
        }

        // 3. 根据构建方式分发
        when (config.buildMethod) {
            BuildMethod.CLANG -> compileWithClang(task, config, ndkPath, onLog)
            BuildMethod.CMAKE -> compileWithCMake(task, config, ndkPath, onLog)
            BuildMethod.NDK_BUILD -> compileWithNdkBuild(task, config, ndkPath, onLog)
            BuildMethod.AUTOTOOLS -> compileWithAutotools(task, config, ndkPath, onLog)
            BuildMethod.PERL_CONFIGURE -> compileWithPerlConfigure(task, config, ndkPath, onLog)
            BuildMethod.MESON -> compileWithMeson(task, config, ndkPath, onLog)
            BuildMethod.MAKE -> compileWithMake(task, config, ndkPath, onLog)
            BuildMethod.JAVAC -> CompileResult(false, -1, emptyList(), emptyList())
            BuildMethod.JNI -> CompileResult(false, -1, emptyList(), emptyList())
        }
    }

    // ==================== 通用依赖解析（pkg-config + 链接依赖） ====================

    /**
     * 统一的依赖解析入口，供所有 C/C++ 构建方式调用。
     *
     * 1. pkg-config 自动解析：将 -I 合并到 includePaths，-L 合并到 libraryPaths，
     *    -l 合并到 linkLibraries，.a/.so 合并到 prebuiltLibraries，
     *    其余 cflags（如 -D 宏定义）作为 extraCflags 返回。
     * 2. 链接时依赖自动解析：读取 ELF DT_NEEDED，自动添加传递依赖。
     *
     * @return (effectiveConfig, extraCflags) —— 合并依赖后的配置 + 非 -I 的额外编译标志
     */
    private suspend fun resolveDependencies(
        config: CompileConfig,
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ): Pair<CompileConfig, String> {
        var effectiveConfig = config
        var extraCflags = ""

        // ===== pkg-config 自动解析 =====
        if (dependencyManager != null && config.pkgConfigPackages.isNotEmpty()) {
            val sysroot = PathUtils.ndkSysroot(ndkPath)
            val resolution = dependencyManager.resolvePkgConfigDependencies(
                config.pkgConfigPackages, config.abi, sysroot, task, onLog
            )
            effectiveConfig = dependencyManager.mergeDependencies(effectiveConfig, resolution)
            val extraFlagsList = dependencyManager.extractExtraCflags(resolution)
            if (extraFlagsList.isNotEmpty()) {
                extraCflags = extraFlagsList.joinToString(" ")
                task.addLog(LogLevel.INFO, "额外编译标志 (pkg-config): $extraCflags")
                onLog(BuildLog(LogLevel.INFO, "额外编译标志 (pkg-config): $extraCflags"))
            }
        }

        // ===== 链接时依赖解析：自动发现传递依赖 =====
        if (linkDependencyResolver != null && config.enableLinkDependencyResolution) {
            val staticLibFiles = effectiveConfig.staticLibraries.map { File(it) }.filter { it.exists() }
            if (staticLibFiles.isNotEmpty()) {
                val linkResolution = linkDependencyResolver.resolveLinkDependenciesBatch(
                    staticLibFiles, effectiveConfig.libraryPaths,
                    effectiveConfig.linkLibraries, task, onLog
                )
                val newLinkFlags = linkDependencyResolver.generateLinkFlags(linkResolution)
                if (newLinkFlags.isNotEmpty()) {
                    val existingLibs = effectiveConfig.linkLibraries.toMutableSet()
                    val updatedLibs = effectiveConfig.linkLibraries.toMutableList()
                    for (flag in newLinkFlags) {
                        val libName = flag.removePrefix("-l")
                        if (libName !in existingLibs) {
                            updatedLibs.add(libName)
                            existingLibs.add(libName)
                        }
                    }
                    effectiveConfig = effectiveConfig.copy(linkLibraries = updatedLibs)
                }
            }
        }

        return Pair(effectiveConfig, extraCflags)
    }

    // ==================== Clang 直接编译 ====================

    private suspend fun compileWithClang(
        task: CompileTask,
        config: CompileConfig,
        ndkPath: File,
        onLog: (BuildLog) -> Unit
    ): CompileResult {
        val diagnostics = mutableListOf<DiagnosticInfo>()

        // 验证源文件
        val sourceFiles = task.sourceFiles.map { File(it) }.filter { it.exists() }
        if (sourceFiles.isEmpty()) {
            val msg = "没有有效的源文件"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // 确定是否使用 C++ 编译器
        val isCpp = config.language == SourceLanguage.CPP ||
                sourceFiles.any { SourceLanguage.fromFileName(it.name) == SourceLanguage.CPP }

        // 选择编译器
        val binDir = ndkManager.getBinDir()
        val compilerName = if (isCpp) "clang++" else "clang"
        val compilerFromBinDir: File? = binDir?.let { File(it, compilerName) }

        val compiler: File = when {
            compilerFromBinDir != null && compilerFromBinDir.exists() && compilerFromBinDir.canExecute() -> {
                compilerFromBinDir
            }
            else -> {
                ndkManager.findRealCompiler(isCpp) ?: run {
                    val msg = buildString {
                        append("找不到有效的编译器！\n")
                        append("尝试了 ${binDir?.absolutePath ?: "?"}/$compilerName 和 clang-XX 均未找到。\n")
                        append("请先下载安装 NDK 工具链。")
                    }
                    task.addLog(LogLevel.ERROR, msg)
                    onLog(BuildLog(LogLevel.ERROR, msg))
                    return CompileResult(false, -1, emptyList(), diagnostics)
                }
            }
        }

        // 日志：显示编译器信息
        val targetTriple = "${config.abi.triple}${config.minApi}"
        val compilerType = if (compiler == compilerFromBinDir) "wrapper(已修复)" else "real-ELF"
        val compilerInfo = "编译器 [$compilerType]: ${compiler.absolutePath} --target=$targetTriple"
        task.addLog(LogLevel.INFO, compilerInfo)
        onLog(BuildLog(LogLevel.INFO, compilerInfo))
        task.addLog(LogLevel.INFO, "输出类型: ${config.outputType.displayName}")
        onLog(BuildLog(LogLevel.INFO, "输出类型: ${config.outputType.displayName}"))

        // ===== 依赖解析：pkg-config + 链接时依赖（通用入口） =====
        val (effectiveConfig, extraCflags) = resolveDependencies(config, ndkPath, task, onLog)

        // 根据输出类型选择编译策略（DEX 已从 Clang 模式中移除，由 JavaDexCompiler 处理）
        return when (effectiveConfig.outputType) {
            OutputType.STATIC_LIBRARY -> compileStaticLibrary(
                compiler, sourceFiles, effectiveConfig, ndkPath, task, onLog, diagnostics, extraCflags
            )
            OutputType.EXECUTABLE -> compileExecutable(
                compiler, sourceFiles, effectiveConfig, ndkPath, task, onLog, diagnostics, extraCflags
            )
            OutputType.SHARED_LIBRARY -> compileSharedLibrary(
                compiler, sourceFiles, effectiveConfig, ndkPath, task, onLog, diagnostics, isCpp, extraCflags
            )
            OutputType.DEX -> {
                // DEX 输出由 JavaDexCompiler 处理，Clang 模式不应到达此处
                val msg = "DEX 输出类型请使用 Java 编译 (ECJ+D8) 构建方式"
                task.addLog(LogLevel.ERROR, msg)
                onLog(BuildLog(LogLevel.ERROR, msg))
                CompileResult(false, -1, emptyList(), emptyList())
            }
        }
    }

    /**
     * 编译为共享库 (.so)
     *
     * 支持增量构建：启用后仅编译变更的源文件为 .o，再链接所有 .o 生成 .so
     */
    private suspend fun compileSharedLibrary(
        compiler: File,
        sourceFiles: List<File>,
        config: CompileConfig,
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit,
        diagnostics: MutableList<DiagnosticInfo>,
        isCpp: Boolean,
        extraCflags: String = ""
    ): CompileResult {
        val outputDir = getOutputDir(config)
        val abiOutputDir = File(outputDir, config.abi.displayName)
        abiOutputDir.mkdirs()

        val outputFile = File(abiOutputDir, ensureLibName(config.outputName, "so"))
        task.outputFiles.clear()
        task.outputFiles.add(outputFile.absolutePath)

        val workingDir = if (config.projectDir.isNotBlank()) File(config.projectDir) else abiOutputDir
        workingDir.mkdirs()

        // ===== 预编译头（PCH） =====
        val pchFile = preparePch(compiler, config, ndkPath, task, onLog)

        // ===== 增量构建 =====
        val exitCode: Int
        if (incrementalBuildManager != null && config.enableIncrementalBuild && sourceFiles.isNotEmpty()) {
            exitCode = compileIncremental(
                compiler, sourceFiles, config, ndkPath, task, onLog, diagnostics,
                outputFile, isCpp, extraCflags, shared = true, pchFile = pchFile
            )
        } else {
            val command = buildClangCommand(compiler, sourceFiles, config, ndkPath, isCpp, shared = true, extraCflags, pchFile)
            logCommand(command, task, onLog)
            exitCode = executeProcess(command, workingDir, task, onLog, diagnostics)
        }

        val success = exitCode == 0 && outputFile.exists()

        // 编译后 strip 调试符号（用户可配置）
        if (success && config.enableStrip) {
            stripFile(outputFile, task, onLog)
        }

        // C++ 动态链接 STL 时，输出 libc++_shared.so
        val extraOutputs = mutableListOf<File>()
        if (success && isCpp && config.cppStl != CppStl.NONE && config.cppStl != CppStl.CXX_STATIC) {
            copyLibcxxShared(config, abiOutputDir, task, onLog)?.let { extraOutputs.add(it) }
        }

        finishCompile(success, exitCode, outputFile, task, onLog)
        val outputFiles = if (success) listOf(outputFile) + extraOutputs else emptyList()
        return CompileResult(success, exitCode, outputFiles, diagnostics)
    }

    /**
     * 编译为静态库 (.a)
     *
     * 步骤：
     * 1. 将每个源文件编译为 .o 目标文件（使用 -c 参数）
     * 2. 使用 llvm-ar 将所有 .o 归档为 .a
     * 3. 使用 llvm-ranlib 生成索引（可选）
     */
    private suspend fun compileStaticLibrary(
        compiler: File,
        sourceFiles: List<File>,
        config: CompileConfig,
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit,
        diagnostics: MutableList<DiagnosticInfo>,
        extraCflags: String = ""
    ): CompileResult {
        val outputDir = getOutputDir(config)
        val abiOutputDir = File(outputDir, config.abi.displayName)
        abiOutputDir.mkdirs()

        val outputFile = File(abiOutputDir, ensureLibName(config.outputName, "a"))
        val workingDir = if (config.projectDir.isNotBlank()) File(config.projectDir) else abiOutputDir
        workingDir.mkdirs()

        // 临时目录存放 .o 文件
        val objDir = File(abiOutputDir, "obj_${System.currentTimeMillis()}")
        objDir.mkdirs()

        task.addLog(LogLevel.INFO, "开始编译静态库 (.a)，共 ${sourceFiles.size} 个源文件")
        onLog(BuildLog(LogLevel.INFO, "开始编译静态库 (.a)，共 ${sourceFiles.size} 个源文件"))

        // 预编译头（PCH）
        val pchFile = preparePch(compiler, config, ndkPath, task, onLog)

        val objectFiles = mutableListOf<File>()
        var hasError = false

        // 1. 编译每个源文件为 .o
        for ((index, sourceFile) in sourceFiles.withIndex()) {
            val objFile = File(objDir, "${sourceFile.nameWithoutExtension}_$index.o")
            val cmd = buildClangCompileCommand(compiler, sourceFile, objFile, config, ndkPath, extraCflags, pchFile)
            logCommand(cmd, task, onLog)

            val exitCode = executeProcess(cmd, workingDir, task, onLog, diagnostics)
            if (exitCode != 0 || !objFile.exists()) {
                task.addLog(LogLevel.ERROR, "编译失败: ${sourceFile.name} (exit code: $exitCode)")
                onLog(BuildLog(LogLevel.ERROR, "编译失败: ${sourceFile.name} (exit code: $exitCode)"))
                hasError = true
                break
            }
            objectFiles.add(objFile)
        }

        if (hasError) {
            objDir.deleteRecursively()
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // 2. 使用 llvm-ar 归档
        val llvmAr = ndkManager.findLlvmAr()
        if (llvmAr == null) {
            val msg = "找不到 llvm-ar 工具，无法创建静态库。请确保 NDK 工具链完整。"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            objDir.deleteRecursively()
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        val arCmd = mutableListOf<String>()
        arCmd.add(llvmAr.absolutePath)
        arCmd.add("rcs")  // r=插入, c=创建, s=写入索引
        arCmd.add(outputFile.absolutePath)
        objectFiles.forEach { arCmd.add(it.absolutePath) }

        logCommand(arCmd, task, onLog)
        val arExitCode = executeProcess(arCmd, workingDir, task, onLog, diagnostics)

        // 3. 可选：运行 llvm-ranlib 生成索引
        if (arExitCode == 0 && outputFile.exists()) {
            ndkManager.findLlvmRanlib()?.let { ranlib ->
                val ranlibCmd = listOf(ranlib.absolutePath, outputFile.absolutePath)
                executeProcess(ranlibCmd, workingDir, task, onLog, diagnostics)
            }
        }

        // 清理临时 .o 文件
        objDir.deleteRecursively()

        val success = arExitCode == 0 && outputFile.exists()
        task.outputFiles.clear()
        task.outputFiles.add(outputFile.absolutePath)

        finishCompile(success, arExitCode, outputFile, task, onLog)
        return CompileResult(success, arExitCode, if (success) listOf(outputFile) else emptyList(), diagnostics)
    }

    /**
     * 编译为可执行文件
     */
    private suspend fun compileExecutable(
        compiler: File,
        sourceFiles: List<File>,
        config: CompileConfig,
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit,
        diagnostics: MutableList<DiagnosticInfo>,
        extraCflags: String = ""
    ): CompileResult {
        val isCpp = config.language == SourceLanguage.CPP ||
                sourceFiles.any { SourceLanguage.fromFileName(it.name) == SourceLanguage.CPP }

        val outputDir = getOutputDir(config)
        val abiOutputDir = File(outputDir, config.abi.displayName)
        abiOutputDir.mkdirs()

        // 可执行文件不加 lib 前缀和扩展名
        val outputName = config.outputName.let {
            var name = it.trim()
            if (name.startsWith("lib")) name = name.substring(3)
            name = name.substringBeforeLast(".")
            if (name.isBlank()) "native" else name
        }
        val outputFile = File(abiOutputDir, outputName)
        task.outputFiles.clear()
        task.outputFiles.add(outputFile.absolutePath)

        val workingDir = if (config.projectDir.isNotBlank()) File(config.projectDir) else abiOutputDir
        workingDir.mkdirs()

        // ===== 预编译头（PCH） =====
        val pchFile = preparePch(compiler, config, ndkPath, task, onLog)

        // ===== 增量构建 =====
        val exitCode: Int
        if (incrementalBuildManager != null && config.enableIncrementalBuild && sourceFiles.isNotEmpty()) {
            exitCode = compileIncremental(
                compiler, sourceFiles, config, ndkPath, task, onLog, diagnostics,
                outputFile, isCpp, extraCflags, shared = false, pchFile = pchFile
            )
        } else {
            val command = buildClangCommand(compiler, sourceFiles, config, ndkPath, isCpp, shared = false, extraCflags, pchFile)
            // 覆盖命令中的输出路径（buildClangCommand 默认用 .so 名，这里需要修正）
            val adjustedCommand = command.toMutableList()
            val oIndex = adjustedCommand.indexOfLast { it == "-o" }
            if (oIndex >= 0 && oIndex + 1 < adjustedCommand.size) {
                adjustedCommand[oIndex + 1] = outputFile.absolutePath
            }
            logCommand(adjustedCommand, task, onLog)
            exitCode = executeProcess(adjustedCommand, workingDir, task, onLog, diagnostics)
        }

        val success = exitCode == 0 && outputFile.exists()

        // 编译后 strip 调试符号（用户可配置）
        if (success && config.enableStrip) {
            stripFile(outputFile, task, onLog)
        }

        // 设置可执行权限
        if (success) {
            outputFile.setExecutable(true, false)
        }

        finishCompile(success, exitCode, outputFile, task, onLog)
        return CompileResult(success, exitCode, if (success) listOf(outputFile) else emptyList(), diagnostics)
    }

    // ==================== 增量构建 ====================

    /**
     * 增量构建：仅编译变更的源文件，复用缓存的 .o 文件，再链接生成最终产物。
     *
     * 流程：
     * 1. 调用 IncrementalBuildManager.analyzeIncremental 分析哪些文件需要重编译
     * 2. 仅对需要重编译的源文件执行 clang -c（编译为 .o）
     * 3. 链接所有 .o 文件（含缓存的和新编译的）生成最终产物
     * 4. 保存构建清单
     *
     * @param outputFile 最终输出文件路径
     * @param shared 是否为共享库（影响链接参数 -shared/-fPIC）
     * @return 链接步骤的退出码
     */
    private suspend fun compileIncremental(
        compiler: File,
        sourceFiles: List<File>,
        config: CompileConfig,
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit,
        diagnostics: MutableList<DiagnosticInfo>,
        outputFile: File,
        isCpp: Boolean,
        extraCflags: String,
        shared: Boolean,
        pchFile: File? = null
    ): Int {
        val workingDir = if (config.projectDir.isNotBlank()) File(config.projectDir) else outputFile.parentFile
        workingDir.mkdirs()

        // 1. 增量分析
        val analysis = incrementalBuildManager!!.analyzeIncremental(
            sourceFiles, config, compiler, ndkPath, task, onLog
        )

        // 2. 编译需要重编译的源文件
        for (sourceFile in analysis.needRecompile) {
            val index = sourceFiles.indexOf(sourceFile)
            if (index < 0) continue
            val objFile = analysis.allObjFiles[index]

            task.addLog(LogLevel.INFO, "编译: ${sourceFile.name} → ${objFile.name}")
            onLog(BuildLog(LogLevel.INFO, "编译: ${sourceFile.name} → ${objFile.name}"))

            val cmd = buildIncrementalCompileCommand(
                compiler, sourceFile, objFile, config, ndkPath, isCpp, extraCflags, pchFile
            )
            logCommand(cmd, task, onLog)

            val exitCode = executeProcess(cmd, workingDir, task, onLog, diagnostics)
            if (exitCode != 0 || !objFile.exists()) {
                task.addLog(LogLevel.ERROR, "编译失败: ${sourceFile.name}")
                onLog(BuildLog(LogLevel.ERROR, "编译失败: ${sourceFile.name}"))
                return exitCode
            }
        }

        if (analysis.needRecompile.isEmpty() && analysis.canReuse.isNotEmpty()) {
            task.addLog(LogLevel.INFO, "所有源文件均未变更，复用缓存 .o 文件，仅重新链接")
            onLog(BuildLog(LogLevel.INFO, "所有源文件均未变更，复用缓存 .o 文件，仅重新链接"))
        }

        // 3. 链接所有 .o 文件生成最终产物
        task.addLog(LogLevel.INFO, "=== 链接阶段 ===")
        onLog(BuildLog(LogLevel.INFO, "=== 链接阶段 ==="))

        val linkCmd = buildIncrementalLinkCommand(
            compiler, analysis.allObjFiles, config, ndkPath, outputFile, isCpp, shared, extraCflags
        )
        logCommand(linkCmd, task, onLog)
        val linkExitCode = executeProcess(linkCmd, workingDir, task, onLog, diagnostics)

        // 4. 保存构建清单（即使链接失败也保存已编译的 .o 状态）
        if (linkExitCode == 0) {
            incrementalBuildManager.saveBuildManifest(
                analysis, sourceFiles, config, compiler, ndkPath, task, onLog
            )
        }

        return linkExitCode
    }

    /**
     * 构建增量编译的单文件编译命令（clang -c 模式）。
     */
    private fun buildIncrementalCompileCommand(
        compiler: File,
        sourceFile: File,
        objFile: File,
        config: CompileConfig,
        ndkPath: File,
        isCpp: Boolean,
        extraCflags: String,
        pchFile: File? = null
    ): MutableList<String> {
        val cmd = mutableListOf<String>()
        cmd.add(compiler.absolutePath)
        cmd.add("--target=${config.abi.triple}${config.minApi}")

        // C++ 模式（汇编文件不强加 -x）
        val fileIsCpp = isCpp || SourceLanguage.fromFileName(sourceFile.name) == SourceLanguage.CPP
        if (fileIsCpp) {
            cmd.add("-x")
            cmd.add("c++")
        }

        // 位置无关代码
        if (config.fPIC) cmd.add("-fPIC")

        // 仅编译，不链接
        cmd.add("-c")

        // 优化级别
        cmd.add(config.optimization.flag)

        // 调试符号
        if (config.debugSymbols) cmd.add("-g")

        // LTO
        if (config.enableLto) cmd.add("-flto=thin")

        // 符号可见性
        if (config.visibility.isNotBlank()) cmd.add("-fvisibility=${config.visibility}")

        // sysroot
        val sysroot = PathUtils.ndkSysroot(ndkPath)
        if (sysroot.exists()) {
            cmd.add("--sysroot=${sysroot.absolutePath}")
        }

        // 头文件搜索路径
        config.includePaths.forEach { cmd.add("-I$it") }

        // 额外编译参数
        if (config.extraFlags.isNotBlank()) {
            splitArguments(config.extraFlags).forEach { cmd.add(it) }
        }

        // pkg-config 额外标志
        if (extraCflags.isNotBlank()) {
            splitArguments(extraCflags).forEach { cmd.add(it) }
        }

        // 通用编译标志：语言标准 / 警告级别 / Sanitizer
        appendCommonCompileFlags(cmd, config, fileIsCpp)

        // 预编译头（PCH）
        if (pchFile != null && pchFile.exists()) {
            cmd.add("-include-pch")
            cmd.add(pchFile.absolutePath)
        }

        // C++ STL
        if (fileIsCpp && config.cppStl.cxxFlags.isNotBlank()) {
            splitArguments(config.cppStl.cxxFlags).forEach { cmd.add(it) }
        }

        // 源文件
        cmd.add(sourceFile.absolutePath)

        // 输出 .o 文件
        cmd.add("-o")
        cmd.add(objFile.absolutePath)

        return cmd
    }

    /**
     * 构建增量构建的链接命令。
     *
     * 使用 clang 作为链接器驱动，传入所有 .o 文件和链接参数。
     */
    private fun buildIncrementalLinkCommand(
        compiler: File,
        objFiles: List<File>,
        config: CompileConfig,
        ndkPath: File,
        outputFile: File,
        isCpp: Boolean,
        shared: Boolean,
        extraCflags: String
    ): MutableList<String> {
        val cmd = mutableListOf<String>()
        cmd.add(compiler.absolutePath)
        cmd.add("--target=${config.abi.triple}${config.minApi}")

        // 共享库标志
        if (shared) {
            if (config.shared) cmd.add("-shared")
        } else {
            cmd.add("-fPIE")
        }

        // sysroot
        val sysroot = PathUtils.ndkSysroot(ndkPath)
        if (sysroot.exists()) {
            cmd.add("--sysroot=${sysroot.absolutePath}")
        }

        // C++ STL
        if (isCpp && config.cppStl.cxxFlags.isNotBlank()) {
            splitArguments(config.cppStl.cxxFlags).forEach { cmd.add(it) }
        }

        // pkg-config 额外标志
        if (extraCflags.isNotBlank()) {
            splitArguments(extraCflags).forEach { cmd.add(it) }
        }

        // 所有 .o 目标文件
        objFiles.filter { it.exists() }.forEach { cmd.add(it.absolutePath) }

        // 库搜索路径
        config.libraryPaths.forEach { cmd.add("-L$it") }
        if (sysroot.exists()) {
            cmd.add("-L${sysroot.absolutePath}/usr/lib/${config.abi.sysrootArchDir}/${config.minApi}")
        }

        // 链接库
        config.linkLibraries.forEach { cmd.add("-l$it") }

        // 静态库 / 预构建库路径
        appendPrebuiltLibraries(cmd, config)

        // Sanitizer 链接标志
        appendSanitizerLinkFlags(cmd, config)

        // soname
        if (shared && config.soname.isNotBlank()) {
            cmd.add("-Wl,-soname,${config.soname}")
        }

        // 版本脚本
        if (shared && config.versionScriptPath.isNotBlank()) {
            val scriptFile = File(config.versionScriptPath)
            val resolved = if (scriptFile.isAbsolute) scriptFile
                           else File(config.projectDir.ifBlank { "." }, config.versionScriptPath)
            if (resolved.exists()) {
                cmd.add("-Wl,--version-script=${resolved.absolutePath}")
            }
        }

        // 输出文件
        cmd.add("-o")
        cmd.add(outputFile.absolutePath)

        return cmd
    }

    // ==================== CMake 编译 ====================

    /**
     * 使用 CMake 构建系统编译。
     *
     * 需要从 SDK 中获取 cmake 和 ninja 可执行文件。
     * 使用 NDK 的 android.toolchain.cmake 作为工具链文件。
     *
     * 步骤：
     * 1. 创建构建目录
     * 2. 运行 cmake 生成构建文件（-G Ninja）
     * 3. 运行 ninja 编译
     * 4. 收集输出文件
     */
    private suspend fun compileWithCMake(
        task: CompileTask,
        config: CompileConfig,
        ndkPath: File,
        onLog: (BuildLog) -> Unit
    ): CompileResult {
        val diagnostics = mutableListOf<DiagnosticInfo>()

        // 查找 cmake
        val cmake = ndkManager.findCmake()
        if (cmake == null) {
            val msg = buildString {
                append("找不到 cmake 可执行文件。\n")
                append("CMake 构建需要从 SDK 管理中下载安装 android-sdk。\n")
                append("SDK 包含 cmake 4.2.1 和 ninja 1.13.2。")
            }
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // 查找 ninja
        val ninja = ndkManager.findNinja()
        if (ninja == null) {
            val msg = buildString {
                append("找不到 ninja 构建工具。\n")
                append("请从 SDK 管理中下载安装 android-sdk。")
            }
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // 查找 CMake 工具链文件
        val toolchainFile = ndkManager.findCmakeToolchain()
        if (toolchainFile == null) {
            val msg = "找不到 CMake 工具链文件 (android.toolchain.cmake)。\n路径: ${ndkPath.absolutePath}/build/cmake/android.toolchain.cmake"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // 确定源码目录（包含 CMakeLists.txt）
        val sourceDir = if (config.buildFileDir.isNotBlank()) {
            File(config.buildFileDir)
        } else if (config.projectDir.isNotBlank()) {
            File(config.projectDir)
        } else {
            PathUtils.projectsDir
        }

        // 验证 CMakeLists.txt 存在
        val cmakeLists = File(sourceDir, "CMakeLists.txt")
        if (!cmakeLists.exists()) {
            val msg = "在 ${sourceDir.absolutePath} 中未找到 CMakeLists.txt 文件。"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // ===== 依赖解析：pkg-config + 链接时依赖（通用入口） =====
        val (effectiveConfig, extraCflags) = resolveDependencies(config, ndkPath, task, onLog)

        task.addLog(LogLevel.INFO, "构建方式: CMake")
        onLog(BuildLog(LogLevel.INFO, "构建方式: CMake"))
        task.addLog(LogLevel.INFO, "cmake: ${cmake.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "cmake: ${cmake.absolutePath}"))
        task.addLog(LogLevel.INFO, "ninja: ${ninja.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "ninja: ${ninja.absolutePath}"))
        task.addLog(LogLevel.INFO, "源码目录: ${sourceDir.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "源码目录: ${sourceDir.absolutePath}"))
        task.addLog(LogLevel.INFO, "工具链: ${toolchainFile.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "工具链: ${toolchainFile.absolutePath}"))

        // host tag 符号链接和 wrapper shebang 修复已在 compile() 中统一执行

        // 准备构建目录
        // 重要：构建目录必须使用 APP 私有目录（ext4 文件系统），
        // 不能用 /storage/emulated/0/（FAT 文件系统）。
        // FAT 文件系统时间戳精度只有 2 秒，导致 Ninja 误判 build.ninja
        // 始终过时，陷入 "Re-running CMake" 死循环（100 次后报错：
        // "manifest 'build.ninja' still dirty after 100 tries"）。
        // 输出产物在构建完成后复制到用户指定的输出目录。
        val outputDir = getOutputDir(config)
        outputDir.mkdirs()

        // 清理上次构建的残留目录（避免 APP 私有目录空间浪费）
        PathUtils.tempBuildDir.mkdirs()
        PathUtils.tempBuildDir.listFiles()?.forEach { oldDir ->
            if (oldDir.isDirectory && oldDir.name.startsWith("cmake-")) {
                oldDir.deleteRecursively()
            }
        }

        // 构建目录：APP 私有目录下的 cache/build/<abi>_<timestamp>
        // 每次构建使用独立目录，避免 ABI 切换时缓存冲突
        val buildDir = File(PathUtils.tempBuildDir, "cmake-${config.abi.displayName}-${System.currentTimeMillis()}")
        buildDir.mkdirs()

        // 始终清理 _deps 目录（FetchContent 下载目录）
        // 避免上次构建残留影响本次配置，必须在每次构建前彻底清理 _deps
        val depsDir = File(buildDir, "_deps")
        if (depsDir.exists()) {
            depsDir.deleteRecursively()
            task.addLog(LogLevel.INFO, "已清理 FetchContent _deps 目录")
            onLog(BuildLog(LogLevel.INFO, "已清理 FetchContent _deps 目录"))
        }

        // 清理旧的 CMake 缓存，避免上次失败时缓存的变量影响本次配置
        val cmakeCache = File(buildDir, "CMakeCache.txt")
        if (cmakeCache.exists()) {
            cmakeCache.delete()
            File(buildDir, "CMakeFiles").deleteRecursively()
            task.addLog(LogLevel.INFO, "已清理旧的 CMake 缓存")
            onLog(BuildLog(LogLevel.INFO, "已清理旧的 CMake 缓存"))
        }

        // 构建 cmake 配置命令
        val cmakeCmd = mutableListOf<String>()
        cmakeCmd.add(cmake.absolutePath)
        cmakeCmd.add("-G")
        cmakeCmd.add("Ninja")

        // 工具链文件
        cmakeCmd.add("-DCMAKE_TOOLCHAIN_FILE=${toolchainFile.absolutePath}")

        // 目标 ABI 和平台
        cmakeCmd.add("-DANDROID_ABI=${config.abi.displayName}")
        cmakeCmd.add("-DANDROID_PLATFORM=android-${config.minApi}")

        // C++ STL
        cmakeCmd.add("-DANDROID_STL=${config.cppStl.cmakeValue}")

        // 构建类型
        val buildType = if (config.optimization.flag.contains("O0")) "Debug"
                       else if (config.debugSymbols) "RelWithDebInfo"
                       else "Release"
        cmakeCmd.add("-DCMAKE_BUILD_TYPE=$buildType")

        // ninja 路径
        cmakeCmd.add("-DCMAKE_MAKE_PROGRAM=${ninja.absolutePath}")

        // 输出目录
        cmakeCmd.add("-DCMAKE_LIBRARY_OUTPUT_DIRECTORY=${buildDir.absolutePath}")
        cmakeCmd.add("-DCMAKE_ARCHIVE_OUTPUT_DIRECTORY=${buildDir.absolutePath}")
        cmakeCmd.add("-DCMAKE_RUNTIME_OUTPUT_DIRECTORY=${buildDir.absolutePath}")

        // 注入编译/链接标志（include 路径 / pkg-config 额外标志 / 用户自定义）
        // 项目级偏好（C/C++ 标准 / 警告 / Sanitizer）不注入：CMakeLists.txt 应自行声明，
        // 通过 CMAKE_BUILD_TYPE / ANDROID_STL 等原生机制控制，避免覆盖项目设置。
        val cFlagsInit = mutableListOf<String>()
        val cxxFlagsInit = mutableListOf<String>()

        // 条件注入无缓冲头文件（仅当 enableNobufHeader 为 true 时）
        if (config.enableNobufHeader) {
            val nobufInclude = "-include ${nobufHeader.absolutePath}"
            cFlagsInit.add(nobufInclude)
            cxxFlagsInit.add(nobufInclude)
        }

        // pkg-config 额外编译标志（如 -D 宏定义）
        if (extraCflags.isNotBlank()) {
            cFlagsInit.add(extraCflags)
            cxxFlagsInit.add(extraCflags)
        }

        // include 路径（合并依赖解析后的路径）
        effectiveConfig.includePaths.forEach {
            cFlagsInit.add("-I$it")
            cxxFlagsInit.add("-I$it")
        }

        // 额外编译参数（用户自定义）
        if (config.extraFlags.isNotBlank()) {
            cFlagsInit.add(config.extraFlags)
            cxxFlagsInit.add(config.extraFlags)
        }

        if (cFlagsInit.isNotEmpty()) {
            cmakeCmd.add("-DCMAKE_C_FLAGS_INIT=${cFlagsInit.joinToString(" ")}")
        }
        if (cxxFlagsInit.isNotEmpty()) {
            cmakeCmd.add("-DCMAKE_CXX_FLAGS_INIT=${cxxFlagsInit.joinToString(" ")}")
        }

        // 链接器标志（库路径 / 链接库 / 预构建库）
        val linkerFlags = mutableListOf<String>()
        effectiveConfig.libraryPaths.forEach { linkerFlags.add("-L$it") }
        effectiveConfig.linkLibraries.forEach { linkerFlags.add("-l$it") }
        // 预构建库（staticLibraries + prebuiltLibraries）
        effectiveConfig.staticLibraries.forEach { linkerFlags.add(resolveLibPath(it, effectiveConfig)) }
        effectiveConfig.prebuiltLibraries.forEach { linkerFlags.add(resolveLibPath(it, effectiveConfig)) }
        if (linkerFlags.isNotEmpty()) {
            val ldFlags = linkerFlags.joinToString(" ")
            cmakeCmd.add("-DCMAKE_EXE_LINKER_FLAGS=$ldFlags")
            cmakeCmd.add("-DCMAKE_SHARED_LINKER_FLAGS=$ldFlags")
        }

        // 注入 Host Tools（Git / Meson / Python）的显式路径
        // 某些项目（如 libavif 构建 dav1d）在 CMake 配置阶段通过 find_program
        // 查找 meson 和 git，仅靠 PATH 环境变量可能无法找到（尤其当
        // Host Tools 刚安装、CMake 缓存了旧结果、或 find_program 搜索路径
        // 不完整时）。显式传递 -D 变量是最可靠的方式。
        injectHostToolsCmakeDefines(cmakeCmd, task, onLog)

        // CMake install 前缀（用户启用 install 时设置安装目录）
        if (config.enableCmakeInstall) {
            cmakeCmd.add("-DCMAKE_INSTALL_PREFIX=${buildDir.absolutePath}/install")
        }

        // 额外 CMake 参数
        if (config.cmakeArguments.isNotBlank()) {
            splitArguments(config.cmakeArguments).forEach { cmakeCmd.add(it) }
        }

        // 源码目录（最后）
        cmakeCmd.add(sourceDir.absolutePath)

        // 设置环境变量
        val binDir = ndkManager.getBinDir()
        val ninjaDir = ninja.parentFile?.absolutePath ?: ""
        val systemPath = System.getenv("PATH") ?: "/system/bin:/vendor/bin"
        val envPath = buildString {
            if (binDir != null) append(binDir.absolutePath).append(":")
            if (ninjaDir.isNotBlank()) append(ninjaDir).append(":")
            append(systemPath)
        }

        // Step 1: cmake 配置
        task.addLog(LogLevel.INFO, "=== CMake 配置阶段 ===")
        onLog(BuildLog(LogLevel.INFO, "=== CMake 配置阶段 ==="))
        logCommand(cmakeCmd, task, onLog)

        val configResult = runProcess(cmakeCmd, buildDir, envPath, ndkPath, task, onLog, diagnostics)
        if (configResult != 0) {
            task.addLog(LogLevel.ERROR, "CMake 配置失败 (exit code: $configResult)")
            onLog(BuildLog(LogLevel.ERROR, "CMake 配置失败 (exit code: $configResult)"))
            return CompileResult(false, configResult, emptyList(), diagnostics)
        }

        // Step 2: ninja 编译（支持指定 target）
        task.addLog(LogLevel.INFO, "=== Ninja 编译阶段 ===")
        onLog(BuildLog(LogLevel.INFO, "=== Ninja 编译阶段 ==="))

        val ninjaCmd = mutableListOf<String>()
        ninjaCmd.add(ninja.absolutePath)
        // 指定构建目标（为空时构建默认 all 目标）
        if (config.cmakeTarget.isNotBlank()) {
            ninjaCmd.add(config.cmakeTarget)
            task.addLog(LogLevel.INFO, "构建目标: ${config.cmakeTarget}")
            onLog(BuildLog(LogLevel.INFO, "构建目标: ${config.cmakeTarget}"))
        }

        logCommand(ninjaCmd, task, onLog)

        val buildResult = runProcess(ninjaCmd, buildDir, envPath, ndkPath, task, onLog, diagnostics)

        // Step 2.5: ninja install（用户可选，安装到 --prefix 指定目录便于收集产物）
        if (buildResult == 0 && config.enableCmakeInstall) {
            task.addLog(LogLevel.INFO, "=== Ninja install 阶段 ===")
            onLog(BuildLog(LogLevel.INFO, "=== Ninja install 阶段 ==="))
            val installCmd = mutableListOf(ninja.absolutePath, "install")
            logCommand(installCmd, task, onLog)
            runProcess(installCmd, buildDir, envPath, ndkPath, task, onLog, diagnostics)
        }

        // 收集输出文件（install 目录优先，其次构建目录）
        val rawOutputs = mutableListOf<File>()
        if (config.enableCmakeInstall) {
            val installDir = File(buildDir, "install")
            if (installDir.exists()) {
                installDir.walkTopDown().forEach { file ->
                    if (!file.isFile) return@forEach
                    if (isCmakeIntermediateOutput(file)) return@forEach
                    val ext = file.extension.lowercase()
                    if (ext == "so" || ext == "a") {
                        rawOutputs.add(file)
                    } else if (isElfExecutable(file) && file.length() > 100) {
                        rawOutputs.add(file)
                    }
                }
            }
        }
        // 也从构建目录收集
        if (rawOutputs.isEmpty()) {
            rawOutputs.addAll(collectBuildOutputs(buildDir, task, onLog))
        }
        // ninja exit code 为 0 即视为成功，即使没有找到产物文件（可能是 "no work to do"）
        val success = buildResult == 0

        // strip 调试符号（用户可选）
        if (success && config.enableStrip) {
            rawOutputs.forEach { stripFile(it, task, onLog) }
        }

        // 将输出产物从 APP 私有构建目录复制到用户指定的输出目录
        // （用户输出目录可能在 /storage/emulated/0/ 等外部存储上）
        val finalOutputs = if (success) {
            copyOutputsToDir(rawOutputs, outputDir, config.abi.displayName, task, onLog)
        } else {
            emptyList()
        }

        if (success) {
            if (finalOutputs.isNotEmpty()) {
                task.addLog(LogLevel.INFO, "CMake 编译成功，输出 ${finalOutputs.size} 个文件")
                onLog(BuildLog(LogLevel.INFO, "CMake 编译成功，输出 ${finalOutputs.size} 个文件"))
            } else {
                task.addLog(LogLevel.INFO, "CMake 编译成功（ninja: no work to do，产物可能已是最新的）")
                onLog(BuildLog(LogLevel.INFO, "CMake 编译成功（ninja: no work to do，产物可能已是最新的）"))
            }
        } else {
            task.addLog(LogLevel.ERROR, "CMake 编译失败 (exit code: $buildResult)")
            onLog(BuildLog(LogLevel.ERROR, "CMake 编译失败 (exit code: $buildResult)"))
        }

        // 清理私有目录中的构建中间文件（释放空间）
        // 无论成功失败都清理，避免残留缓存影响下次构建
        cleanupCmakeIntermediateFiles(buildDir, emptyList(), task, onLog)

        // 更新 task 的输出文件列表为最终路径（在用户输出目录中）
        task.outputFiles.clear()
        finalOutputs.forEach { task.outputFiles.add(it.absolutePath) }

        return CompileResult(success, buildResult, finalOutputs, diagnostics)
    }

    // ==================== 辅助方法 ====================

    /**
     * 交叉编译环境变量集合。
     *
     * Autotools / Meson / Make 构建系统通过环境变量感知交叉编译工具链。
     * 此数据类统一生成并管理这些变量，确保所有构建方式使用一致的配置。
     *
     * @param hostTriplet GNU 配置三元组（如 aarch64-linux-android）
     * @param envMap 完整的环境变量 Map（CC/CXX/AR/NM/STRIP/LD/CFLAGS/CXXFLAGS/LDFLAGS/PATH 等）
     */
    data class CrossCompileEnv(
        val hostTriplet: String,
        val envMap: Map<String, String>
    )

    /**
     * 生成交叉编译环境变量。
     *
     * 为 Autotools / Meson / Make 构建系统生成完整的交叉编译环境，
     * 包含编译器路径、工具链路径、编译/链接参数等。
     *
     * 生成的环境变量：
     * - CC / CXX: 编译器 wrapper 脚本路径（带 --target）
     * - AR / NM / STRIP / LD / RANLIB / OBJCOPY / OBJDUMP: LLVM 工具路径
     * - CFLAGS / CXXFLAGS: --target / --sysroot / -fPIC / 调试符号 / -I 路径 / C++ STL
     *   （不注入优化/警告/标准/Sanitizer/LTO/可见性等项目级偏好，交由项目构建文件决定）
     * - LDFLAGS: -L 路径 / -l 库 / soname / 版本脚本 等
     * - PATH: 前置 NDK bin 目录和 Host Tools bin 目录
     * - PKG_CONFIG_PATH / PKG_CONFIG_LIBDIR: pkg-config 查找路径
     *
     * @param config 编译配置
     * @param ndkPath NDK 根目录
     * @param task 编译任务
     * @param onLog 日志回调
     * @return 交叉编译环境，或 null（NDK 不可用时）
     */
    private fun generateCrossCompileEnv(
        config: CompileConfig,
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit,
        extraCflags: String = ""
    ): CrossCompileEnv? {
        val binDir = ndkManager.getBinDir() ?: run {
            task.addLog(LogLevel.ERROR, "无法获取 NDK bin 目录")
            onLog(BuildLog(LogLevel.ERROR, "无法获取 NDK bin 目录"))
            return null
        }

        val abi = config.abi
        val minApi = config.minApi
        val hostTriplet = abi.triple

        // 编译器路径：使用 bin 目录中的 clang/clang++（已被 fixNdkWrapperShebangs 修复为可用的 wrapper）
        val clangPath = File(binDir, "clang")
        val clangxxPath = File(binDir, "clang++")
        val compiler = if (clangPath.exists() && clangPath.canExecute()) clangPath
                       else ndkManager.findRealCompiler(false)
        val compilerxx = if (clangxxPath.exists() && clangxxPath.canExecute()) clangxxPath
                         else ndkManager.findRealCompiler(true)

        if (compiler == null || compilerxx == null) {
            task.addLog(LogLevel.ERROR, "找不到 clang/clang++ 编译器")
            onLog(BuildLog(LogLevel.ERROR, "找不到 clang/clang++ 编译器"))
            return null
        }

        // 构建 --target 参数
        val targetFlag = "--target=${abi.triple}${minApi}"

        // sysroot
        val sysroot = PathUtils.ndkSysroot(ndkPath)

        // 构建 CFLAGS / CXXFLAGS
        // 仅注入交叉编译基础设施：--target / --sysroot / -fPIC / -I / 用户自定义 / pkg-config。
        // 项目级构建偏好（优化级别 / 警告 / C/C++ 标准 / Sanitizer / LTO / 符号可见性）
        // 不再注入——这些应由项目自身的构建文件（Makefile / meson.build / configure）决定，
        // 避免对第三方项目（zlib/libcurl 等）造成 -Werror 等破坏性覆盖。
        val cflagsBuilder = mutableListOf<String>()
        cflagsBuilder.add(targetFlag)
        if (sysroot.exists()) cflagsBuilder.add("--sysroot=${sysroot.absolutePath}")
        if (config.fPIC) cflagsBuilder.add("-fPIC")
        if (config.debugSymbols) cflagsBuilder.add("-g")
        config.includePaths.forEach { cflagsBuilder.add("-I$it") }
        if (config.extraFlags.isNotBlank()) {
            splitArguments(config.extraFlags).forEach { cflagsBuilder.add(it) }
        }
        // pkg-config 解析的额外编译标志（如 -D 宏定义、非 -I 的 cflags）
        if (extraCflags.isNotBlank()) {
            splitArguments(extraCflags).forEach { cflagsBuilder.add(it) }
        }

        val cflags = cflagsBuilder.joinToString(" ")

        // CXXFLAGS = CFLAGS + C++ STL（libc++ 是 Android 交叉编译必需的基础设施）
        val cxxflagsBuilder = mutableListOf(cflags)
        if (config.cppStl.cxxFlags.isNotBlank()) {
            cxxflagsBuilder.add(config.cppStl.cxxFlags)
        }
        val cxxflags = cxxflagsBuilder.joinToString(" ")

        // LDFLAGS
        val ldflagsBuilder = mutableListOf<String>()
        config.libraryPaths.forEach { ldflagsBuilder.add("-L$it") }
        if (sysroot.exists()) {
            ldflagsBuilder.add("-L${sysroot.absolutePath}/usr/lib/${abi.sysrootArchDir}/$minApi")
        }
        config.linkLibraries.forEach { ldflagsBuilder.add("-l$it") }
        config.staticLibraries.forEach { libPath ->
            val libFile = File(libPath)
            if (libFile.isAbsolute) {
                ldflagsBuilder.add(libFile.absolutePath)
            } else {
                val baseDir = if (config.projectDir.isNotBlank()) File(config.projectDir) else File(".")
                ldflagsBuilder.add(File(baseDir, libPath).absolutePath)
            }
        }
        // 预构建库（跨构建方式工作流：先构建依赖库再加入此处链接）
        config.prebuiltLibraries.forEach { libPath ->
            val libFile = File(libPath)
            if (libFile.isAbsolute) {
                ldflagsBuilder.add(libFile.absolutePath)
            } else {
                val baseDir = if (config.projectDir.isNotBlank()) File(config.projectDir) else File(".")
                ldflagsBuilder.add(File(baseDir, libPath).absolutePath)
            }
        }
        if (config.soname.isNotBlank()) {
            ldflagsBuilder.add("-Wl,-soname,${config.soname}")
        }
        if (config.versionScriptPath.isNotBlank()) {
            val scriptFile = File(config.versionScriptPath)
            val resolved = if (scriptFile.isAbsolute) scriptFile
                           else File(config.projectDir.ifBlank { "." }, config.versionScriptPath)
            if (resolved.exists()) {
                ldflagsBuilder.add("-Wl,--version-script=${resolved.absolutePath}")
            }
        }
        val ldflags = ldflagsBuilder.joinToString(" ")

        // 构建 PATH
        val systemPath = System.getenv("PATH") ?: "/system/bin:/vendor/bin"
        val pathBuilder = mutableListOf<String>()
        pathBuilder.add(binDir.absolutePath)
        // 注入 Host Tools
        val hostEnv = hostToolsManager?.takeIf { it.isInstalled() }?.getEnvironment()
        hostEnv?.get("HOST_TOOLS_BIN")?.let { pathBuilder.add(it) }
        hostEnv?.get("GIT_EXEC_PATH")?.let { pathBuilder.add(it) }
        pathBuilder.add(systemPath)
        val envPath = pathBuilder.joinToString(":")

        // LD_LIBRARY_PATH
        val ldLibPath = mutableListOf<String>()
        hostEnv?.get("HOST_TOOLS_LIB")?.let { ldLibPath.add(it) }
        val existingLd = System.getenv("LD_LIBRARY_PATH") ?: ""
        if (existingLd.isNotBlank()) ldLibPath.add(existingLd)
        val ldLibraryPath = ldLibPath.joinToString(":")

        // 构建环境变量 Map
        val envMap = mutableMapOf<String, String>()
        envMap["CC"] = compiler.absolutePath
        envMap["CXX"] = compilerxx.absolutePath
        // AR / NM / STRIP / LD / RANLIB / OBJCOPY / OBJDUMP
        File(binDir, "llvm-ar").takeIf { it.exists() }?.let { envMap["AR"] = it.absolutePath }
        File(binDir, "llvm-nm").takeIf { it.exists() }?.let { envMap["NM"] = it.absolutePath }
        File(binDir, "llvm-strip").takeIf { it.exists() }?.let { envMap["STRIP"] = it.absolutePath }
        File(binDir, "ld.lld").takeIf { it.exists() }?.let { envMap["LD"] = it.absolutePath }
        File(binDir, "llvm-ranlib").takeIf { it.exists() }?.let { envMap["RANLIB"] = it.absolutePath }
        File(binDir, "llvm-objcopy").takeIf { it.exists() }?.let { envMap["OBJCOPY"] = it.absolutePath }
        File(binDir, "llvm-objdump").takeIf { it.exists() }?.let { envMap["OBJDUMP"] = it.absolutePath }
        File(binDir, "llvm-readelf").takeIf { it.exists() }?.let { envMap["READELF"] = it.absolutePath }

        envMap["CFLAGS"] = cflags
        envMap["CXXFLAGS"] = cxxflags
        envMap["LDFLAGS"] = ldflags
        envMap["PATH"] = envPath
        envMap["LD_LIBRARY_PATH"] = ldLibraryPath
        envMap["ANDROID_NDK_HOME"] = ndkPath.absolutePath
        envMap["ANDROID_NDK_ROOT"] = ndkPath.absolutePath

        // HOME / TMPDIR（Android 系统默认不设置）
        if (System.getenv("HOME").isNullOrBlank()) {
            envMap["HOME"] = PathUtils.appContext.filesDir.absolutePath
        }
        // 统一使用 PathUtils.tempBuildDir 作为临时目录，避免临时文件散落不同位置
        if (!PathUtils.tempBuildDir.exists()) PathUtils.tempBuildDir.mkdirs()
        envMap["TMPDIR"] = PathUtils.tempBuildDir.absolutePath

        // SHELL：Android 上 /bin/sh 不存在，必须指定 /system/bin/sh。
        // 许多 Makefile（尤其是从 Termux 环境拷贝来的）硬编码了
        // SHELL := /data/data/com.termux/files/usr/bin/sh，导致 make 找不到 shell。
        // 通过环境变量 + 命令行参数双重覆盖确保使用正确的 shell。
        envMap["SHELL"] = "/system/bin/sh"
        envMap["SH"] = "/system/bin/sh"

        // Host Tools 环境变量
        hostEnv?.forEach { (k, v) ->
            if (k !in envMap) envMap[k] = v
        }

        // pkg-config 支持
        if (config.enablePkgConfig) {
            val pkgConfigPath = hostEnv?.get("HOST_TOOLS_BIN")?.let { File(it, "pkg-config") }
            if (pkgConfigPath != null && pkgConfigPath.exists()) {
                envMap["PKG_CONFIG"] = pkgConfigPath.absolutePath
                // 设置 PKG_CONFIG_LIBDIR 指向 NDK sysroot 的 pkgconfig 目录
                val pkgLibDir = "${sysroot.absolutePath}/usr/lib/${abi.sysrootArchDir}/pkgconfig"
                envMap["PKG_CONFIG_LIBDIR"] = pkgLibDir
                envMap["PKG_CONFIG_SYSROOT_DIR"] = sysroot.absolutePath
                task.addLog(LogLevel.INFO, "pkg-config 已启用: ${pkgConfigPath.absolutePath}")
                onLog(BuildLog(LogLevel.INFO, "pkg-config 已启用: ${pkgConfigPath.absolutePath}"))
            } else {
                task.addLog(LogLevel.WARNING, "pkg-config 未安装，请在 Host Tools 中安装 pkg-config 包")
                onLog(BuildLog(LogLevel.WARNING, "pkg-config 未安装，请在 Host Tools 中安装 pkg-config 包"))
            }
        }

        // 日志输出交叉编译环境
        task.addLog(LogLevel.INFO, "=== 交叉编译环境 ===")
        onLog(BuildLog(LogLevel.INFO, "=== 交叉编译环境 ==="))
        task.addLog(LogLevel.INFO, "host-triplet: $hostTriplet")
        onLog(BuildLog(LogLevel.INFO, "host-triplet: $hostTriplet"))
        task.addLog(LogLevel.INFO, "CC=${compiler.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "CC=${compiler.absolutePath}"))
        task.addLog(LogLevel.INFO, "CXX=${compilerxx.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "CXX=${compilerxx.absolutePath}"))
        task.addLog(LogLevel.INFO, "CFLAGS=$cflags")
        onLog(BuildLog(LogLevel.INFO, "CFLAGS=$cflags"))
        task.addLog(LogLevel.INFO, "LDFLAGS=$ldflags")
        onLog(BuildLog(LogLevel.INFO, "LDFLAGS=$ldflags"))

        return CrossCompileEnv(hostTriplet, envMap)
    }

    // ==================== ndk-build 构建 ====================

    /**
     * 使用 ndk-build 构建。
     *
     * 基于 Android.mk / Application.mk 构建系统。
     * ndk-build 是 NDK 自带的构建脚本，位于 NDK 根目录。
     *
     * 支持功能：
     * - 自动生成 Application.mk（当缺失时，从配置注入 ABI / 平台 / STL）
     * - 并行构建（-jN）
     * - 依赖解析（pkg-config + 链接时依赖）
     * - C/C++ 标准 / 警告 / Sanitizer 通过 APP_CFLAGS / APP_CPPFLAGS / APP_LDFLAGS 注入
     * - 产物自动收集（从 libs/ 目录）
     */
    private suspend fun compileWithNdkBuild(
        task: CompileTask,
        config: CompileConfig,
        ndkPath: File,
        onLog: (BuildLog) -> Unit
    ): CompileResult {
        val diagnostics = mutableListOf<DiagnosticInfo>()

        // 查找 ndk-build 脚本
        val ndkBuildScript = File(ndkPath, "ndk-build")
        if (!ndkBuildScript.exists()) {
            val msg = "找不到 ndk-build 脚本: ${ndkBuildScript.absolutePath}\n" +
                    "请确保 NDK 安装完整。"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // 修复执行权限：ndk-build 是 shell 包装脚本，内部会调用 build/ndk-build
        // 从 tar/zip 解压后这些脚本可能没有执行权限（exit code 126）
        ensureNdkBuildExecutable(ndkPath, task, onLog)

        // 确定源码目录（包含 Android.mk）
        // 用户可能在"构建文件目录"中填入项目根目录或 jni/ 子目录，需要智能识别
        val rawDir = if (config.ndkBuildFileDir.isNotBlank()) {
            File(config.ndkBuildFileDir)
        } else if (config.buildFileDir.isNotBlank()) {
            File(config.buildFileDir)
        } else if (config.projectDir.isNotBlank()) {
            File(config.projectDir)
        } else {
            PathUtils.projectsDir
        }

        // 如果 rawDir 本身就是 jni/ 目录（其中直接有 Android.mk），则项目根目录为其父目录
        val (sourceDir, projectDir) = if (File(rawDir, "Android.mk").exists()) {
            // Android.mk 直接在此目录下 → 此目录是 jni/ 目录
            rawDir to (rawDir.parentFile ?: rawDir)
        } else if (File(rawDir, "jni/Android.mk").exists()) {
            // Android.mk 在 jni/ 子目录下 → 此目录是项目根目录
            File(rawDir, "jni") to rawDir
        } else {
            rawDir to rawDir
        }

        // 验证 Android.mk 存在
        val androidMkFile = File(sourceDir, "Android.mk")
        if (!androidMkFile.exists()) {
            val msg = "在 ${sourceDir.absolutePath} 中未找到 Android.mk 文件。\n" +
                    "ndk-build 构建需要 Android.mk。\n" +
                    "如果项目使用标准 ndk-build 结构，请将构建文件目录指向包含 jni/ 子目录的项目根目录。\n" +
                    "如果 Android.mk 在项目根目录，请将构建文件目录指向 Android.mk 所在的目录。"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // ===== 依赖解析：pkg-config + 链接时依赖（通用入口） =====
        val (effectiveConfig, extraCflags) = resolveDependencies(config, ndkPath, task, onLog)

        task.addLog(LogLevel.INFO, "构建方式: ndk-build")
        onLog(BuildLog(LogLevel.INFO, "构建方式: ndk-build"))
        task.addLog(LogLevel.INFO, "源码目录: ${sourceDir.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "源码目录: ${sourceDir.absolutePath}"))
        task.addLog(LogLevel.INFO, "ndk-build: ${ndkBuildScript.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "ndk-build: ${ndkBuildScript.absolutePath}"))

        // 准备构建目录和输出目录
        val outputDir = getOutputDir(effectiveConfig)
        outputDir.mkdirs()
        PathUtils.tempBuildDir.mkdirs()
        // 清理上次构建残留
        PathUtils.tempBuildDir.listFiles()?.forEach { oldDir ->
            if (oldDir.isDirectory && oldDir.name.startsWith("ndk-build-")) {
                oldDir.deleteRecursively()
            }
        }
        val buildDir = File(PathUtils.tempBuildDir, "ndk-build-${effectiveConfig.abi.displayName}-${System.currentTimeMillis()}")
        buildDir.mkdirs()
        val libsOutDir = File(buildDir, "libs")

        // 构建 ndk-build 命令
        val ndkBuildCmd = mutableListOf<String>()
        ndkBuildCmd.add("/system/bin/sh")
        ndkBuildCmd.add(ndkBuildScript.absolutePath)

        // 项目路径：ndk-build 的 NDK_PROJECT_PATH 应指向包含 jni/ 子目录的项目根目录
        ndkBuildCmd.add("NDK_PROJECT_PATH=${projectDir.absolutePath}")
        // Android.mk 路径：ndk-build 默认查找 <NDK_PROJECT_PATH>/jni/Android.mk
        // 若 Android.mk 不在 jni/ 子目录（用户直接指向了含 Android.mk 的目录），需显式指定
        if (sourceDir.name != "jni" || sourceDir.parentFile != projectDir) {
            ndkBuildCmd.add("APP_BUILD_SCRIPT=${androidMkFile.absolutePath}")
        }
        // Application.mk 路径：同理，默认查找 jni/Application.mk
        val appMkFile = File(sourceDir, "Application.mk")
        if (appMkFile.exists() && (sourceDir.name != "jni" || sourceDir.parentFile != projectDir)) {
            ndkBuildCmd.add("NDK_APPLICATION_MK=${appMkFile.absolutePath}")
        }
        // ABI
        ndkBuildCmd.add("APP_ABI=${effectiveConfig.abi.displayName}")
        // 平台
        ndkBuildCmd.add("APP_PLATFORM=android-${effectiveConfig.minApi}")
        // APP_STL 不自动传：让 Application.mk 中的 APP_STL 决定 C++ STL 类型
        // 输出目录
        ndkBuildCmd.add("NDK_OUT=${buildDir.absolutePath}")
        ndkBuildCmd.add("NDK_LIBS_OUT=${libsOutDir.absolutePath}")

        // 并行构建
        val jobs = resolveMakeJobs(effectiveConfig)
        ndkBuildCmd.add("-j$jobs")
        // 覆盖 Termux make 硬编码的 SHELL 路径（/data/data/com.termux/files/usr/bin/sh）
        // ndk-build 内部调用 make，make 执行 recipe 时用 SHELL 变量
        ndkBuildCmd.add("SHELL=/system/bin/sh")

        // 注入 include 路径 / 用户自定义参数
        // 项目级偏好（C/C++ 标准 / 警告 / Sanitizer）不注入：Android.mk 的 LOCAL_CFLAGS
        // 和 Application.mk 应自行声明，与 ndk-build 不自动传 APP_STL 的理念保持一致。
        val appCflags = mutableListOf<String>()
        val appCppflags = mutableListOf<String>()
        val appLdflags = mutableListOf<String>()

        if (extraCflags.isNotBlank()) {
            appCflags.add(extraCflags)
            appCppflags.add(extraCflags)
        }
        effectiveConfig.includePaths.forEach {
            appCflags.add("-I$it")
            appCppflags.add("-I$it")
        }
        if (effectiveConfig.extraFlags.isNotBlank()) {
            appCflags.add(effectiveConfig.extraFlags)
            appCppflags.add(effectiveConfig.extraFlags)
        }

        // 注入无缓冲头文件（与 CMake / Clang 路径保持一致）
        if (effectiveConfig.enableNobufHeader) {
            val nobufInclude = "-include ${nobufHeader.absolutePath}"
            appCflags.add(nobufInclude)
            appCppflags.add(nobufInclude)
        }

        // 链接器标志
        effectiveConfig.libraryPaths.forEach { appLdflags.add("-L$it") }
        effectiveConfig.linkLibraries.forEach { appLdflags.add("-l$it") }
        effectiveConfig.staticLibraries.forEach { appLdflags.add(resolveLibPath(it, effectiveConfig)) }
        effectiveConfig.prebuiltLibraries.forEach { appLdflags.add(resolveLibPath(it, effectiveConfig)) }

        if (appCflags.isNotEmpty()) {
            ndkBuildCmd.add("APP_CFLAGS=${appCflags.joinToString(" ")}")
        }
        if (appCppflags.isNotEmpty()) {
            ndkBuildCmd.add("APP_CPPFLAGS=${appCppflags.joinToString(" ")}")
        }
        if (appLdflags.isNotEmpty()) {
            ndkBuildCmd.add("APP_LDFLAGS=${appLdflags.joinToString(" ")}")
        }

        // 额外参数
        if (effectiveConfig.ndkBuildArguments.isNotBlank()) {
            splitArguments(effectiveConfig.ndkBuildArguments).forEach { ndkBuildCmd.add(it) }
        }

        // 设置环境变量
        val binDir = ndkManager.getBinDir()
        val systemPath = System.getenv("PATH") ?: "/system/bin:/vendor/bin"
        val envPath = buildString {
            if (binDir != null) append(binDir.absolutePath).append(":")
            append(systemPath)
        }
        val envMap = mutableMapOf(
            "PATH" to envPath,
            "ANDROID_NDK_HOME" to ndkPath.absolutePath,
            "ANDROID_NDK_ROOT" to ndkPath.absolutePath,
            "SHELL" to "/system/bin/sh",
            // Termux make 硬编码 TMPDIR 指向 /data/data/com.termux/files/usr/tmp/（不存在）
            // 重定向到应用可写缓存目录
            "TMPDIR" to PathUtils.tempBuildDir.absolutePath
        )
        // Host Tools 环境
        val hostEnv = hostToolsManager?.takeIf { it.isInstalled() }?.getEnvironment()
        hostEnv?.forEach { (k, v) -> if (k !in envMap) envMap[k] = v }
        // ndk-build 脚本内部会查找 make：优先 prebuilt/<host>/bin/make，
        // 找不到时用 which make。设置 GNUMAKE 指向 Host Tools 的 make 确保可用。
        val hostMake = findHostTool("make")
        if (hostMake != null) {
            envMap["GNUMAKE"] = hostMake.absolutePath
        }
        // pkg-config 支持
        if (effectiveConfig.enablePkgConfig) {
            val pkgConfigPath = hostEnv?.get("HOST_TOOLS_BIN")?.let { File(it, "pkg-config") }
            if (pkgConfigPath != null && pkgConfigPath.exists()) {
                val sysroot = PathUtils.ndkSysroot(ndkPath)
                envMap["PKG_CONFIG"] = pkgConfigPath.absolutePath
                envMap["PKG_CONFIG_LIBDIR"] = "${sysroot.absolutePath}/usr/lib/${effectiveConfig.abi.sysrootArchDir}/pkgconfig"
                envMap["PKG_CONFIG_SYSROOT_DIR"] = sysroot.absolutePath
            }
        }

        // Step: 运行 ndk-build
        task.addLog(LogLevel.INFO, "=== ndk-build 阶段 ===")
        onLog(BuildLog(LogLevel.INFO, "=== ndk-build 阶段 ==="))
        logCommand(ndkBuildCmd, task, onLog)

        val buildResult = runProcessWithEnv(ndkBuildCmd, sourceDir, envMap, task, onLog, diagnostics)
        val success = buildResult == 0

        // 收集输出文件（从 libs/ 目录）
        val rawOutputs = mutableListOf<File>()
        if (libsOutDir.exists()) {
            libsOutDir.walkTopDown().forEach { file ->
                if (!file.isFile) return@forEach
                val ext = file.extension.lowercase()
                if (ext == "so" || ext == "a") {
                    rawOutputs.add(file)
                } else if (isElfExecutable(file) && file.length() > 100) {
                    rawOutputs.add(file)
                }
            }
        }
        // 也从源码目录的 libs/ 收集
        if (rawOutputs.isEmpty()) {
            val srcLibsDir = File(sourceDir, "libs")
            if (srcLibsDir.exists()) {
                srcLibsDir.walkTopDown().forEach { file ->
                    if (!file.isFile) return@forEach
                    val ext = file.extension.lowercase()
                    if (ext == "so" || ext == "a") {
                        rawOutputs.add(file)
                    } else if (isElfExecutable(file) && file.length() > 100) {
                        rawOutputs.add(file)
                    }
                }
            }
        }

        // strip
        if (success && effectiveConfig.enableStrip) {
            rawOutputs.forEach { stripFile(it, task, onLog) }
        }

        // 复制到输出目录
        val finalOutputs = if (success && rawOutputs.isNotEmpty()) {
            copyOutputsToDir(rawOutputs, outputDir, effectiveConfig.abi.displayName, task, onLog)
        } else emptyList()

        if (success) {
            task.addLog(LogLevel.INFO, "ndk-build 构建成功，输出 ${finalOutputs.size} 个文件")
            onLog(BuildLog(LogLevel.INFO, "ndk-build 构建成功，输出 ${finalOutputs.size} 个文件"))
        } else {
            task.addLog(LogLevel.ERROR, "ndk-build 构建失败 (exit code: $buildResult)")
            onLog(BuildLog(LogLevel.ERROR, "ndk-build 构建失败 (exit code: $buildResult)"))
        }

        // 清理
        cleanupBuildDir(buildDir, task, onLog)

        task.outputFiles.clear()
        finalOutputs.forEach { task.outputFiles.add(it.absolutePath) }
        return CompileResult(success, buildResult, finalOutputs, diagnostics)
    }

    /**
     * 确保 ndk-build 相关脚本可执行且 shebang 正确。
     *
     * NDK 从压缩包解压后存在两个问题：
     * 1. 脚本可能没有 +x 权限 → "Permission denied" (exit 126)
     * 2. 脚本 shebang 指向 Android 不存在的路径（如 #!/usr/bin/env sh、
     *    #!/bin/bash）→ "No such file or directory" (exit 126)
     *
     * 修复范围：
     * - ndkPath/ndk-build（外层包装脚本）
     * - ndkPath/build/ 目录下所有脚本（递归，含 build/tools/）
     * - ndkPath/prebuilt/<host-tag>/bin/ 下的 make 等二进制
     */
    private fun ensureNdkBuildExecutable(
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ) {
        var fixedShebang = 0
        var fixedPerm = 0

        // 需要修复 shebang 的文件列表：外层 ndk-build + build/ 目录递归
        val scriptFiles = mutableListOf<File>()

        // 外层 ndk-build 脚本
        val ndkBuildScript = File(ndkPath, "ndk-build")
        if (ndkBuildScript.exists()) scriptFiles.add(ndkBuildScript)

        // build/ 目录递归收集所有脚本文件
        val buildDir = File(ndkPath, "build")
        if (buildDir.exists() && buildDir.isDirectory) {
            buildDir.walkTopDown().forEach { file ->
                if (file.isFile) scriptFiles.add(file)
            }
        }

        // 修复每个脚本的 shebang 和权限
        for (file in scriptFiles) {
            try {
                // 先用 4 字节 ELF 魔数检查，避免对大文件 readText 导致 OOM
                val header = ByteArray(4)
                file.inputStream().use { stream ->
                    val read = stream.read(header)
                    if (read < 4) continue
                }
                // ELF 魔数: 0x7F 'E' 'L' 'F' — 跳过真实二进制文件
                if (header[0] == 0x7f.toByte() &&
                    header[1] == 0x45.toByte() &&
                    header[2] == 0x4c.toByte() &&
                    header[3] == 0x46.toByte()
                ) continue

                val content = file.readText()
                val fixedContent = fixShebang(content)
                if (fixedContent != content) {
                    file.writeText(fixedContent)
                    fixedShebang++
                    onLog(BuildLog(LogLevel.INFO, "[FIX] shebang: ${file.name}"))
                }
                if (!file.canExecute()) {
                    file.setExecutable(true, false)
                    fixedPerm++
                }
            } catch (e: Exception) {
                // 二进制文件等无法读取，跳过
            }
        }

        // 确保 prebuilt/<host-tag>/bin/make 可执行
        val hostTag = PathUtils.detectHostTag(ndkPath) ?: PathUtils.guessHostTag()
        val prebuiltMake = File(ndkPath, "prebuilt/$hostTag/bin/make")
        if (prebuiltMake.exists() && !prebuiltMake.canExecute()) {
            prebuiltMake.setExecutable(true, false)
            fixedPerm++
            onLog(BuildLog(LogLevel.INFO, "[FIX] make 可执行权限"))
        }

        if (fixedShebang > 0 || fixedPerm > 0) {
            onLog(BuildLog(LogLevel.INFO,
                "ndk-build 脚本修复完成: shebang 修复 $fixedShebang 个, 权限修复 $fixedPerm 个"))
        }
    }

    /**
     * 修复 shell 脚本的 shebang 行，使其兼容 Android 环境。
     *
     * Android 上没有 /usr/bin/env、/bin/sh、/bin/bash，
     * 统一替换为 /system/bin/sh。
     * Python 脚本不修改（由 Host Tools 提供 python 解释器）。
     */
    private fun fixShebang(content: String): String {
        val firstLine = content.lineSequence().firstOrNull() ?: return content
        if (!firstLine.startsWith("#!")) return content

        val shebang = firstLine.trim()
        // 只修复 shell 脚本的 shebang，不修改 python 脚本
        // 精确匹配常见的 shell shebang，避免误判（如 fish 含 sh 子串）
        val isSh = shebang.contains("/sh") || shebang.contains("env sh") || shebang.contains("env dash")
        val isBash = shebang.contains("/bash") || shebang.contains("env bash")
        val needsFix = isSh || isBash

        if (!needsFix) return content

        // 保留 shebang 参数（如 -e、-u），只替换解释器路径部分
        // 例如: #!/bin/sh -e → #!/system/bin/sh -e
        //       #!/usr/bin/env bash → #!/system/bin/sh
        val fixedShebang = "#!/system/bin/sh"
        // 提取 shebang 行中解释器路径之后的部分（参数）
        val interpreterPart = shebang.substring(2).trim() // 去掉 #! 和空格
        val parts = interpreterPart.split(Regex("\\s+"), limit = 2)
        val args = if (parts.size > 1) " " + parts[1] else ""

        return content.replaceFirst(firstLine, fixedShebang + args)
    }

    // ==================== Autotools 构建 ====================

    /**
     * 使用 Autotools (configure + make) 构建。
     *
     * 支持 OpenSSL、zlib、libcurl、libpng 等使用 ./configure 脚本的经典 C 库。
     *
     * 步骤：
     * 1. 生成交叉编译环境变量（CC/CXX/AR/NM/STRIP/CFLAGS/CXXFLAGS/LDFLAGS）
     * 2. 运行 ./configure --host=<triple> [额外参数]
     * 3. 运行 make [目标]
     * 4. 收集输出文件（.so / .a / 可执行文件）
     */
    private suspend fun compileWithAutotools(
        task: CompileTask,
        config: CompileConfig,
        ndkPath: File,
        onLog: (BuildLog) -> Unit
    ): CompileResult {
        val diagnostics = mutableListOf<DiagnosticInfo>()

        // 确定源码目录
        val sourceDir = if (config.buildFileDir.isNotBlank()) {
            File(config.buildFileDir)
        } else if (config.projectDir.isNotBlank()) {
            File(config.projectDir)
        } else {
            PathUtils.projectsDir
        }

        // 验证 configure 脚本存在
        val configureScript = File(sourceDir, "configure")
        if (!configureScript.exists()) {
            // 尝试 autoreconf 生成 configure
            val configureAc = File(sourceDir, "configure.ac")
            if (configureAc.exists()) {
                task.addLog(LogLevel.INFO, "找到 configure.ac，尝试 autoreconf 生成 configure 脚本...")
                onLog(BuildLog(LogLevel.INFO, "找到 configure.ac，尝试 autoreconf 生成 configure 脚本..."))
                val crossEnv = generateCrossCompileEnv(config, ndkPath, task, onLog)
                    ?: return CompileResult(false, -1, emptyList(), diagnostics)
                val autoreconfCmd = listOf("autoreconf", "-fi")
                val autoreconfResult = runProcessWithEnv(autoreconfCmd, sourceDir, crossEnv.envMap, task, onLog, diagnostics)
                if (autoreconfResult != 0 || !configureScript.exists()) {
                    val msg = "autoreconf 失败 (exit code: $autoreconfResult)，请确保已安装 autoconf/automake/libtool"
                    task.addLog(LogLevel.ERROR, msg)
                    onLog(BuildLog(LogLevel.ERROR, msg))
                    return CompileResult(false, autoreconfResult, emptyList(), diagnostics)
                }
            } else {
                val msg = "在 ${sourceDir.absolutePath} 中未找到 configure 脚本或 configure.ac 文件。\n" +
                        "Autotools 构建需要 ./configure 脚本（或 configure.ac 以自动生成）。"
                task.addLog(LogLevel.ERROR, msg)
                onLog(BuildLog(LogLevel.ERROR, msg))
                return CompileResult(false, -1, emptyList(), diagnostics)
            }
        }

        // ===== 依赖解析：pkg-config + 链接时依赖（通用入口） =====
        val (effectiveConfig, extraCflags) = resolveDependencies(config, ndkPath, task, onLog)

        // 生成交叉编译环境（传入 pkg-config 额外编译标志）
        val crossEnv = generateCrossCompileEnv(effectiveConfig, ndkPath, task, onLog, extraCflags)
            ?: return CompileResult(false, -1, emptyList(), diagnostics)

        task.addLog(LogLevel.INFO, "构建方式: Autotools (configure + make)")
        onLog(BuildLog(LogLevel.INFO, "构建方式: Autotools (configure + make)"))
        task.addLog(LogLevel.INFO, "源码目录: ${sourceDir.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "源码目录: ${sourceDir.absolutePath}"))

        // 构建目录：APP 私有目录（ext4，避免 FAT 时间戳问题）
        val outputDir = getOutputDir(config)
        outputDir.mkdirs()
        PathUtils.tempBuildDir.mkdirs()
        // 清理上次构建残留
        PathUtils.tempBuildDir.listFiles()?.forEach { oldDir ->
            if (oldDir.isDirectory && oldDir.name.startsWith("autotools-")) {
                oldDir.deleteRecursively()
            }
        }
        val buildDir = File(PathUtils.tempBuildDir, "autotools-${config.abi.displayName}-${System.currentTimeMillis()}")
        buildDir.mkdirs()

        // Step 1: 运行 ./configure
        task.addLog(LogLevel.INFO, "=== configure 阶段 ===")
        onLog(BuildLog(LogLevel.INFO, "=== configure 阶段 ==="))

        val configureCmd = mutableListOf<String>()
        configureCmd.add("/system/bin/sh")
        configureCmd.add(configureScript.absolutePath)
        configureCmd.add("--host=${crossEnv.hostTriplet}")
        configureCmd.add("--prefix=${buildDir.absolutePath}/install")

        // 额外 configure 参数
        if (config.configureArguments.isNotBlank()) {
            splitArguments(config.configureArguments).forEach { configureCmd.add(it) }
        }

        logCommand(configureCmd, task, onLog)
        val configureResult = runProcessWithEnv(configureCmd, sourceDir, crossEnv.envMap, task, onLog, diagnostics)
        if (configureResult != 0) {
            task.addLog(LogLevel.ERROR, "configure 失败 (exit code: $configureResult)")
            onLog(BuildLog(LogLevel.ERROR, "configure 失败 (exit code: $configureResult)"))
            return CompileResult(false, configureResult, emptyList(), diagnostics)
        }

        // Step 2: 运行 make
        task.addLog(LogLevel.INFO, "=== make 阶段 ===")
        onLog(BuildLog(LogLevel.INFO, "=== make 阶段 ==="))

        // 查找 make
        val makePath = findHostTool("make")
        if (makePath == null) {
            val msg = "找不到 make 工具，请在 Host Tools 中安装 make 包"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        val makeCmd = mutableListOf<String>()
        makeCmd.add(makePath.absolutePath)
        // 并行构建（-jN）
        val jobs = resolveMakeJobs(effectiveConfig)
        makeCmd.add("-j$jobs")
        // 覆盖 Makefile 中可能硬编码的 SHELL
        makeCmd.add("SHELL=/system/bin/sh")
        // 额外 make 参数
        if (effectiveConfig.makeArguments.isNotBlank()) {
            splitArguments(effectiveConfig.makeArguments).forEach { makeCmd.add(it) }
        }
        // make 目标
        if (effectiveConfig.makeTarget.isNotBlank()) {
            makeCmd.add(effectiveConfig.makeTarget)
        }

        logCommand(makeCmd, task, onLog)
        val makeResult = runProcessWithEnv(makeCmd, sourceDir, crossEnv.envMap, task, onLog, diagnostics)

        // 尝试 make install（如果目标不是 install）
        if (makeResult == 0 && effectiveConfig.makeTarget != "install") {
            task.addLog(LogLevel.INFO, "=== make install 阶段 ===")
            onLog(BuildLog(LogLevel.INFO, "=== make install 阶段 ==="))
            val installCmd = mutableListOf<String>()
            installCmd.add(makePath.absolutePath)
            installCmd.add("-j$jobs")
            installCmd.add("SHELL=/system/bin/sh")
            installCmd.add("install")
            if (effectiveConfig.makeArguments.isNotBlank()) {
                splitArguments(effectiveConfig.makeArguments).forEach { installCmd.add(it) }
            }
            logCommand(installCmd, task, onLog)
            runProcessWithEnv(installCmd, sourceDir, crossEnv.envMap, task, onLog, diagnostics)
        }

        val success = makeResult == 0

        // 收集输出文件
        val installDir = File(buildDir, "install")
        val rawOutputs = mutableListOf<File>()
        if (installDir.exists()) {
            // 从 install 目录收集 .so / .a / 可执行文件
            installDir.walkTopDown().forEach { file ->
                if (!file.isFile) return@forEach
                val ext = file.extension.lowercase()
                if (ext == "so" || ext == "a") {
                    rawOutputs.add(file)
                } else if (isElfExecutable(file) && file.length() > 100) {
                    rawOutputs.add(file)
                }
            }
        }
        // 也从源码目录收集（某些项目不使用 --prefix/install）
        if (rawOutputs.isEmpty()) {
            sourceDir.walkTopDown().forEach { file ->
                if (!file.isFile) return@forEach
                val ext = file.extension.lowercase()
                // 仅收集构建产物目录中的文件（.libs / src / build），避免收集源码中预存在的库
                val path = file.absolutePath
                val isBuildArtifact = path.contains("/.libs/") || path.contains("/src/") ||
                    path.contains("/build/") || file.parentFile?.name == sourceDir.name
                if ((ext == "so" || ext == "a") && file.length() > 100 && isBuildArtifact) {
                    rawOutputs.add(file)
                } else if (isElfExecutable(file) && file.length() > 100 && isBuildArtifact) {
                    rawOutputs.add(file)
                }
            }
        }

        // strip
        if (success && config.enableStrip) {
            rawOutputs.forEach { stripFile(it, task, onLog) }
        }

        // 复制到输出目录
        val finalOutputs = if (success && rawOutputs.isNotEmpty()) {
            copyOutputsToDir(rawOutputs, outputDir, config.abi.displayName, task, onLog)
        } else emptyList()

        if (success) {
            task.addLog(LogLevel.INFO, "Autotools 构建成功，输出 ${finalOutputs.size} 个文件")
            onLog(BuildLog(LogLevel.INFO, "Autotools 构建成功，输出 ${finalOutputs.size} 个文件"))
        } else {
            task.addLog(LogLevel.ERROR, "Autotools 构建失败 (exit code: $makeResult)")
            onLog(BuildLog(LogLevel.ERROR, "Autotools 构建失败 (exit code: $makeResult)"))
        }

        // 清理
        cleanupBuildDir(buildDir, task, onLog)

        task.outputFiles.clear()
        finalOutputs.forEach { task.outputFiles.add(it.absolutePath) }
        return CompileResult(success, makeResult, finalOutputs, diagnostics)
    }

    // ==================== Perl Configure 构建 ====================

    /**
     * 使用 Perl Configure + make 构建。
     *
     * 通用设计：支持所有基于 `perl Configure <target>` 构建系统的项目。
     * 这类项目的 Configure 脚本由 Perl 编写（非 shell），无法用 autotools 的
     * `./configure --host` 方式构建。
     *
     * 构建流程：
     * 1. 设置 ANDROID_NDK_ROOT、CC/CXX/AR 等交叉编译环境
     * 2. 运行 `perl Configure <target> --prefix=... [额外参数]`
     * 3. 运行 `make`
     * 4. 运行 `make install`（安装到 --prefix 指定目录）
     * 5. 收集输出文件（.so / .a / 可执行文件）
     *
     * 通用性设计（不绑定特定项目）：
     * - 自动检测 Configure 脚本（大写 C，Perl 脚本）
     * - ABI → 目标名自动映射（android-arm64 / android-arm）
     * - 支持通过 [CompileConfig.perlConfigureTarget] 自定义目标名
     * - 仅注入 --prefix 参数，项目专属参数由用户通过 [CompileConfig.configureArguments] 提供
     * - 复用 [generateCrossCompileEnv] 生成的完整交叉编译环境
     * - 使用标准 `make install` 目标，不使用项目专属的 install 变体
     */
    private suspend fun compileWithPerlConfigure(
        task: CompileTask,
        config: CompileConfig,
        ndkPath: File,
        onLog: (BuildLog) -> Unit
    ): CompileResult {
        val diagnostics = mutableListOf<DiagnosticInfo>()

        // 确定源码目录
        val sourceDir = if (config.buildFileDir.isNotBlank()) {
            File(config.buildFileDir)
        } else if (config.projectDir.isNotBlank()) {
            File(config.projectDir)
        } else {
            PathUtils.projectsDir
        }

        // 验证 Configure 脚本存在（大写 C，Perl 脚本）
        val configureScript = File(sourceDir, "Configure")
        if (!configureScript.exists() || !configureScript.isFile) {
            // 尝试小写 config（部分项目使用 ./config 自动检测，但交叉编译需指定 target）
            val configScript = File(sourceDir, "config")
            val msg = if (configScript.exists()) {
                "在 ${sourceDir.absolutePath} 中未找到 Configure 脚本（大写 C）。\n" +
                        "检测到 config 脚本，但 Perl Configure 构建方式需要 Configure 脚本以显式指定交叉编译目标。\n" +
                        "请确保源码包含 Configure 文件（Perl 编写的配置脚本，位于项目源码根目录）。"
            } else {
                "在 ${sourceDir.absolutePath} 中未找到 Configure 脚本。\n" +
                        "Perl Configure 构建需要 Configure 文件（Perl 编写的配置脚本）。"
            }
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // 查找 perl（Host Tools 中的 perl）
        val perlPath = findHostTool("perl") ?: hostToolsManager?.getPerlPath()
        if (perlPath == null) {
            val msg = "找不到 perl 工具，请在 Host Tools 中安装 perl（通常随 git 包一起安装）"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // 查找 make
        val makePath = findHostTool("make")
        if (makePath == null) {
            val msg = "找不到 make 工具，请在 Host Tools 中安装 make 包"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // ===== 依赖解析：pkg-config + 链接时依赖（通用入口） =====
        val (effectiveConfig, extraCflags) = resolveDependencies(config, ndkPath, task, onLog)

        // 生成交叉编译环境（传入 pkg-config 额外编译标志）
        val crossEnv = generateCrossCompileEnv(effectiveConfig, ndkPath, task, onLog, extraCflags)
            ?: return CompileResult(false, -1, emptyList(), diagnostics)

        // 确定 Perl Configure 目标名
        val configureTarget = if (effectiveConfig.perlConfigureTarget.isNotBlank()) {
            effectiveConfig.perlConfigureTarget
        } else {
            mapAbiToPerlConfigureTarget(effectiveConfig.abi)
        }

        task.addLog(LogLevel.INFO, "构建方式: Perl Configure (perl Configure + make)")
        onLog(BuildLog(LogLevel.INFO, "构建方式: Perl Configure (perl Configure + make)"))
        task.addLog(LogLevel.INFO, "源码目录: ${sourceDir.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "源码目录: ${sourceDir.absolutePath}"))
        task.addLog(LogLevel.INFO, "Configure 目标: $configureTarget")
        onLog(BuildLog(LogLevel.INFO, "Configure 目标: $configureTarget"))
        task.addLog(LogLevel.INFO, "Perl: ${perlPath.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "Perl: ${perlPath.absolutePath}"))

        // 显示 PERL5LIB（由 Host Tools 迁移后自动设置，用于 Perl 标准库路径重定向）
        crossEnv.envMap["PERL5LIB"]?.let { perl5lib ->
            task.addLog(LogLevel.INFO, "PERL5LIB: $perl5lib")
            onLog(BuildLog(LogLevel.INFO, "PERL5LIB: $perl5lib"))
        }

        // 构建目录：APP 私有目录（ext4，避免 FAT 时间戳问题）
        val outputDir = getOutputDir(config)
        outputDir.mkdirs()
        PathUtils.tempBuildDir.mkdirs()
        // 清理上次构建残留
        PathUtils.tempBuildDir.listFiles()?.forEach { oldDir ->
            if (oldDir.isDirectory && oldDir.name.startsWith("perl-configure-")) {
                oldDir.deleteRecursively()
            }
        }
        val buildDir = File(PathUtils.tempBuildDir, "perl-configure-${config.abi.displayName}-${System.currentTimeMillis()}")
        buildDir.mkdirs()
        val installDir = File(buildDir, "install")

        // Step 1: 运行 perl Configure
        task.addLog(LogLevel.INFO, "=== perl Configure 阶段 ===")
        onLog(BuildLog(LogLevel.INFO, "=== perl Configure 阶段 ==="))

        val configureCmd = mutableListOf<String>()
        configureCmd.add(perlPath.absolutePath)
        configureCmd.add(configureScript.absolutePath)
        configureCmd.add(configureTarget)
        // 安装前缀（通用参数，所有 Perl Configure 项目都支持）
        configureCmd.add("--prefix=${installDir.absolutePath}")

        // 额外 configure 参数（由用户提供，如 -D__ANDROID_API__=N / no-tests / no-shared 等）
        if (config.configureArguments.isNotBlank()) {
            splitArguments(config.configureArguments).forEach { configureCmd.add(it) }
        }

        logCommand(configureCmd, task, onLog)
        val configureResult = runProcessWithEnv(configureCmd, sourceDir, crossEnv.envMap, task, onLog, diagnostics)
        if (configureResult != 0) {
            task.addLog(LogLevel.ERROR, "perl Configure 失败 (exit code: $configureResult)")
            onLog(BuildLog(LogLevel.ERROR, "perl Configure 失败 (exit code: $configureResult)"))
            cleanupBuildDir(buildDir, task, onLog)
            return CompileResult(false, configureResult, emptyList(), diagnostics)
        }

        // Step 2: 运行 make
        task.addLog(LogLevel.INFO, "=== make 阶段 ===")
        onLog(BuildLog(LogLevel.INFO, "=== make 阶段 ==="))

        val makeCmd = mutableListOf<String>()
        makeCmd.add(makePath.absolutePath)
        // 并行构建（-jN）
        val jobs = resolveMakeJobs(effectiveConfig)
        makeCmd.add("-j$jobs")
        // 覆盖 Makefile 中可能硬编码的 SHELL
        makeCmd.add("SHELL=/system/bin/sh")
        // 额外 make 参数
        if (effectiveConfig.makeArguments.isNotBlank()) {
            splitArguments(effectiveConfig.makeArguments).forEach { makeCmd.add(it) }
        }
        // make 目标（如用户指定了 install/install_sw 则直接执行）
        if (effectiveConfig.makeTarget.isNotBlank()) {
            makeCmd.add(effectiveConfig.makeTarget)
        }

        logCommand(makeCmd, task, onLog)
        val makeResult = runProcessWithEnv(makeCmd, sourceDir, crossEnv.envMap, task, onLog, diagnostics)

        val success = makeResult == 0

        // Step 3: 运行 make install（仅当用户未指定 install 类目标时自动安装）
        if (success && effectiveConfig.makeTarget !in listOf("install", "install_sw", "install_ssldirs")) {
            task.addLog(LogLevel.INFO, "=== make install 阶段 ===")
            onLog(BuildLog(LogLevel.INFO, "=== make install 阶段 ==="))

            // 使用标准 install 目标（通用，所有 Perl Configure 项目都支持）
            val installCmd = mutableListOf<String>()
            installCmd.add(makePath.absolutePath)
            installCmd.add("-j$jobs")
            installCmd.add("SHELL=/system/bin/sh")
            if (effectiveConfig.makeArguments.isNotBlank()) {
                splitArguments(effectiveConfig.makeArguments).forEach { installCmd.add(it) }
            }
            installCmd.add("install")

            logCommand(installCmd, task, onLog)
            runProcessWithEnv(installCmd, sourceDir, crossEnv.envMap, task, onLog, diagnostics)
        }

        // 收集输出文件
        val rawOutputs = mutableListOf<File>()

        // 1. 从 install 目录收集（优先）
        if (installDir.exists()) {
            installDir.walkTopDown().forEach { file ->
                if (!file.isFile) return@forEach
                val ext = file.extension.lowercase()
                if (ext == "so" || (ext == "a" && file.length() > 100)) {
                    rawOutputs.add(file)
                } else if (isElfExecutable(file) && file.length() > 100) {
                    rawOutputs.add(file)
                }
            }
        }

        // 2. 从源码目录收集（某些项目不使用 --prefix/install）
        if (rawOutputs.isEmpty()) {
            sourceDir.walkTopDown().forEach { file ->
                if (!file.isFile) return@forEach
                val ext = file.extension.lowercase()
                if (ext == "so" || (ext == "a" && file.length() > 100)) {
                    // 仅收集构建产物目录中的文件
                    val path = file.absolutePath
                    if (path.contains("/build/") || path.contains("/.libs/") ||
                        file.parentFile?.name == sourceDir.name) {
                        rawOutputs.add(file)
                    }
                } else if (isElfExecutable(file) && file.length() > 100) {
                    val path = file.absolutePath
                    if (path.contains("/build/") || path.contains("/.libs/") ||
                        file.parentFile?.name == sourceDir.name) {
                        rawOutputs.add(file)
                    }
                }
            }
        }

        if (rawOutputs.isNotEmpty()) {
            task.addLog(LogLevel.INFO, "找到 ${rawOutputs.size} 个构建产物")
            onLog(BuildLog(LogLevel.INFO, "找到 ${rawOutputs.size} 个构建产物"))
        }

        // strip
        if (success && config.enableStrip) {
            rawOutputs.forEach { stripFile(it, task, onLog) }
        }

        // 复制到输出目录
        val finalOutputs = if (success && rawOutputs.isNotEmpty()) {
            copyOutputsToDir(rawOutputs, outputDir, config.abi.displayName, task, onLog)
        } else emptyList()

        if (success) {
            task.addLog(LogLevel.INFO, "Perl Configure 构建成功，输出 ${finalOutputs.size} 个文件")
            onLog(BuildLog(LogLevel.INFO, "Perl Configure 构建成功，输出 ${finalOutputs.size} 个文件"))
        } else {
            task.addLog(LogLevel.ERROR, "Perl Configure 构建失败 (exit code: $makeResult)")
            onLog(BuildLog(LogLevel.ERROR, "Perl Configure 构建失败 (exit code: $makeResult)"))
        }

        // 清理
        cleanupBuildDir(buildDir, task, onLog)

        task.outputFiles.clear()
        finalOutputs.forEach { task.outputFiles.add(it.absolutePath) }
        return CompileResult(success, makeResult, finalOutputs, diagnostics)
    }

    /**
     * 将 Android ABI 映射为 Perl Configure 目标名。
     *
     * 常见的 Perl Configure 项目使用以下目标名格式：
     * - arm64-v8a  → android-arm64
     * - armeabi-v7a → android-arm
     *
     * 注意：目标名格式因项目而异，用户可通过 [CompileConfig.perlConfigureTarget]
     * 自定义目标名以适配不同项目。
     */
    private fun mapAbiToPerlConfigureTarget(abi: Abi): String {
        return when (abi) {
            Abi.ARM64_V8A -> "android-arm64"
            Abi.ARMEABI_V7A -> "android-arm"
        }
    }

    // ==================== Meson 构建 ====================

    /**
     * 使用 Meson + Ninja 构建。
     *
     * 自动生成 meson 交叉编译配置文件（cross-file.txt），包含 NDK 编译器和 sysroot 路径。
     *
     * 步骤：
     * 1. 生成 meson cross-file.txt
     * 2. 运行 meson setup build --cross-file cross-file.txt [额外参数]
     * 3. 运行 ninja -C build
     * 4. 收集输出文件
     */
    private suspend fun compileWithMeson(
        task: CompileTask,
        config: CompileConfig,
        ndkPath: File,
        onLog: (BuildLog) -> Unit
    ): CompileResult {
        val diagnostics = mutableListOf<DiagnosticInfo>()

        // 查找 meson 和 ninja
        val mesonPath = findHostTool("meson") ?: hostToolsManager?.getMesonPath()
        if (mesonPath == null) {
            val msg = "找不到 meson 工具，请在 Host Tools 中安装 meson"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }
        val ninjaPath = ndkManager.findNinja() ?: findHostTool("ninja")
        if (ninjaPath == null) {
            val msg = "找不到 ninja 工具，请安装 SDK 或在 Host Tools 中安装 ninja"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // 确定源码目录
        val sourceDir = if (config.buildFileDir.isNotBlank()) {
            File(config.buildFileDir)
        } else if (config.projectDir.isNotBlank()) {
            File(config.projectDir)
        } else {
            PathUtils.projectsDir
        }

        // 验证 meson.build 存在
        val mesonBuild = File(sourceDir, "meson.build")
        if (!mesonBuild.exists()) {
            val msg = "在 ${sourceDir.absolutePath} 中未找到 meson.build 文件。"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // ===== 依赖解析：pkg-config + 链接时依赖（通用入口） =====
        val (effectiveConfig, extraCflags) = resolveDependencies(config, ndkPath, task, onLog)

        // 生成交叉编译环境（传入 pkg-config 额外编译标志）
        val crossEnv = generateCrossCompileEnv(effectiveConfig, ndkPath, task, onLog, extraCflags)
            ?: return CompileResult(false, -1, emptyList(), diagnostics)

        task.addLog(LogLevel.INFO, "构建方式: Meson + Ninja")
        onLog(BuildLog(LogLevel.INFO, "构建方式: Meson + Ninja"))
        task.addLog(LogLevel.INFO, "源码目录: ${sourceDir.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "源码目录: ${sourceDir.absolutePath}"))

        // 构建目录
        val outputDir = getOutputDir(effectiveConfig)
        outputDir.mkdirs()
        PathUtils.tempBuildDir.mkdirs()
        PathUtils.tempBuildDir.listFiles()?.forEach { oldDir ->
            if (oldDir.isDirectory && oldDir.name.startsWith("meson-")) {
                oldDir.deleteRecursively()
            }
        }
        val buildDir = File(PathUtils.tempBuildDir, "meson-${effectiveConfig.abi.displayName}-${System.currentTimeMillis()}")
        buildDir.mkdirs()

        // 生成 meson cross-file.txt
        val crossFile = File(buildDir, "android-cross-file.txt")
        val binDir = ndkManager.getBinDir()!!
        val clangPath = crossEnv.envMap["CC"] ?: File(binDir, "clang").absolutePath
        val clangxxPath = crossEnv.envMap["CXX"] ?: File(binDir, "clang++").absolutePath
        val arPath = crossEnv.envMap["AR"] ?: File(binDir, "llvm-ar").absolutePath
        val stripPath = crossEnv.envMap["STRIP"] ?: File(binDir, "llvm-strip").absolutePath
        val nmPath = crossEnv.envMap["NM"] ?: File(binDir, "llvm-nm").absolutePath
        val sysroot = PathUtils.ndkSysroot(ndkPath)

        val crossFileContent = buildString {
            append("[binaries]\n")
            append("c = '$clangPath'\n")
            append("cpp = '$clangxxPath'\n")
            append("ar = '$arPath'\n")
            append("strip = '$stripPath'\n")
            append("nm = '$nmPath'\n")
            append("pkgconfig = '${findHostTool("pkg-config")?.absolutePath ?: "pkg-config"}'\n")
            append("\n")
            append("[built-in options]\n")
            // c_args（仅交叉编译基础设施；项目级偏好由 meson.build / buildtype 决定）
            append("c_args = ['--target=${effectiveConfig.abi.triple}${effectiveConfig.minApi}', '--sysroot=${sysroot.absolutePath}'")
            if (effectiveConfig.fPIC) append(", '-fPIC'")
            if (effectiveConfig.debugSymbols) append(", '-g'")
            effectiveConfig.includePaths.forEach { append(", '-I$it'") }
            if (effectiveConfig.extraFlags.isNotBlank()) {
                splitArguments(effectiveConfig.extraFlags).forEach { append(", '$it'") }
            }
            if (extraCflags.isNotBlank()) {
                splitArguments(extraCflags).forEach { append(", '$it'") }
            }
            append("]\n")
            // cpp_args
            append("cpp_args = ['--target=${effectiveConfig.abi.triple}${effectiveConfig.minApi}', '--sysroot=${sysroot.absolutePath}'")
            if (effectiveConfig.fPIC) append(", '-fPIC'")
            if (effectiveConfig.debugSymbols) append(", '-g'")
            effectiveConfig.includePaths.forEach { append(", '-I$it'") }
            if (effectiveConfig.extraFlags.isNotBlank()) {
                splitArguments(effectiveConfig.extraFlags).forEach { append(", '$it'") }
            }
            if (extraCflags.isNotBlank()) {
                splitArguments(extraCflags).forEach { append(", '$it'") }
            }
            if (effectiveConfig.cppStl.cxxFlags.isNotBlank()) {
                splitArguments(effectiveConfig.cppStl.cxxFlags).forEach { append(", '$it'") }
            }
            append("]\n")
            // c_link_args
            append("c_link_args = ['--target=${effectiveConfig.abi.triple}${effectiveConfig.minApi}'")
            if (sysroot.exists()) append(", '--sysroot=${sysroot.absolutePath}'")
            effectiveConfig.libraryPaths.forEach { append(", '-L$it'") }
            effectiveConfig.linkLibraries.forEach { append(", '-l$it'") }
            val linkBaseDir = if (effectiveConfig.projectDir.isNotBlank()) File(effectiveConfig.projectDir) else sourceDir
            effectiveConfig.staticLibraries.forEach { libPath ->
                val libFile = File(libPath)
                val resolved = if (libFile.isAbsolute) libFile else File(linkBaseDir, libPath)
                append(", '${resolved.absolutePath}'")
            }
            effectiveConfig.prebuiltLibraries.forEach { libPath ->
                val libFile = File(libPath)
                val resolved = if (libFile.isAbsolute) libFile else File(linkBaseDir, libPath)
                append(", '${resolved.absolutePath}'")
            }
            if (effectiveConfig.soname.isNotBlank()) append(", '-Wl,-soname,${effectiveConfig.soname}'")
            if (effectiveConfig.versionScriptPath.isNotBlank()) {
                val scriptFile = File(effectiveConfig.versionScriptPath)
                val resolvedScript = if (scriptFile.isAbsolute) scriptFile else File(linkBaseDir, effectiveConfig.versionScriptPath)
                if (resolvedScript.exists()) {
                    append(", '-Wl,--version-script,${resolvedScript.absolutePath}'")
                }
            }
            append("]\n")
            // cpp_link_args
            append("cpp_link_args = ['--target=${effectiveConfig.abi.triple}${effectiveConfig.minApi}'")
            if (sysroot.exists()) append(", '--sysroot=${sysroot.absolutePath}'")
            effectiveConfig.libraryPaths.forEach { append(", '-L$it'") }
            effectiveConfig.linkLibraries.forEach { append(", '-l$it'") }
            effectiveConfig.staticLibraries.forEach { libPath ->
                val libFile = File(libPath)
                val resolved = if (libFile.isAbsolute) libFile else File(linkBaseDir, libPath)
                append(", '${resolved.absolutePath}'")
            }
            effectiveConfig.prebuiltLibraries.forEach { libPath ->
                val libFile = File(libPath)
                val resolved = if (libFile.isAbsolute) libFile else File(linkBaseDir, libPath)
                append(", '${resolved.absolutePath}'")
            }
            if (effectiveConfig.soname.isNotBlank()) append(", '-Wl,-soname,${effectiveConfig.soname}'")
            if (effectiveConfig.versionScriptPath.isNotBlank()) {
                val scriptFile = File(effectiveConfig.versionScriptPath)
                val resolvedScript = if (scriptFile.isAbsolute) scriptFile else File(linkBaseDir, effectiveConfig.versionScriptPath)
                if (resolvedScript.exists()) {
                    append(", '-Wl,--version-script,${resolvedScript.absolutePath}'")
                }
            }
            append("]\n")
            append("\n")
            append("[host_machine]\n")
            append("system = 'android'\n")
            append("cpu_family = '${if (effectiveConfig.abi == com.ndk.compiler.data.model.Abi.ARM64_V8A) "aarch64" else "arm"}'\n")
            append("cpu = '${if (effectiveConfig.abi == com.ndk.compiler.data.model.Abi.ARM64_V8A) "aarch64" else "armv7"}'\n")
            append("endian = 'little'\n")
        }
        crossFile.writeText(crossFileContent)
        task.addLog(LogLevel.INFO, "已生成 meson 交叉编译配置: ${crossFile.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "已生成 meson 交叉编译配置: ${crossFile.absolutePath}"))

        // Step 1: meson setup
        task.addLog(LogLevel.INFO, "=== meson setup 阶段 ===")
        onLog(BuildLog(LogLevel.INFO, "=== meson setup 阶段 ==="))

        // 生成 native-file（指定构建机器的工具路径）
        // native-file 用于告诉 meson 构建机上 ninja 等工具的位置，
        // 不能复用 cross-file（那会把交叉编译器当作本机编译器，导致 meson 内部检测失败）
        val nativeFile = File(buildDir, "android-native-file.txt")
        nativeFile.writeText(buildString {
            append("[binaries]\n")
            append("ninja = '${ninjaPath.absolutePath}'\n")
            val cmakePath = findHostTool("cmake")
            if (cmakePath != null) {
                append("cmake = '${cmakePath.absolutePath}'\n")
            }
            val pkgConfigPath = findHostTool("pkg-config")
            if (pkgConfigPath != null) {
                append("pkgconfig = '${pkgConfigPath.absolutePath}'\n")
            }
        })

        val mesonSetupCmd = mutableListOf<String>()
        mesonSetupCmd.add(mesonPath.absolutePath)
        mesonSetupCmd.add("setup")
        mesonSetupCmd.add(buildDir.absolutePath)
        mesonSetupCmd.add(sourceDir.absolutePath)
        mesonSetupCmd.add("--cross-file")
        mesonSetupCmd.add(crossFile.absolutePath)
        mesonSetupCmd.add("--native-file")
        mesonSetupCmd.add(nativeFile.absolutePath)
        // 构建类型
        val buildType = if (effectiveConfig.optimization.flag.contains("O0")) "debug"
                       else if (effectiveConfig.debugSymbols) "debugoptimized"
                       else "release"
        mesonSetupCmd.add("-Dbuildtype=$buildType")
        // 额外参数
        if (effectiveConfig.mesonArguments.isNotBlank()) {
            splitArguments(effectiveConfig.mesonArguments).forEach { mesonSetupCmd.add(it) }
        }

        // 将 ninja 所在目录追加到 PATH，确保 meson 能通过 PATH 找到 ninja
        val ninjaDir = ninjaPath.parentFile?.absolutePath
        val mesonEnv = crossEnv.envMap.toMutableMap()
        if (ninjaDir != null) {
            val currentPath = mesonEnv["PATH"] ?: ""
            if (!currentPath.contains(ninjaDir)) {
                mesonEnv["PATH"] = "$ninjaDir:$currentPath"
            }
        }

        logCommand(mesonSetupCmd, task, onLog)
        val setupResult = runProcessWithEnv(mesonSetupCmd, buildDir, mesonEnv, task, onLog, diagnostics)
        if (setupResult != 0) {
            task.addLog(LogLevel.ERROR, "meson setup 失败 (exit code: $setupResult)")
            onLog(BuildLog(LogLevel.ERROR, "meson setup 失败 (exit code: $setupResult)"))
            return CompileResult(false, setupResult, emptyList(), diagnostics)
        }

        // Step 2: ninja
        task.addLog(LogLevel.INFO, "=== ninja 编译阶段 ===")
        onLog(BuildLog(LogLevel.INFO, "=== ninja 编译阶段 ==="))

        val ninjaCmd = mutableListOf<String>()
        ninjaCmd.add(ninjaPath.absolutePath)
        ninjaCmd.add("-C")
        ninjaCmd.add(buildDir.absolutePath)
        // make 目标映射到 ninja
        if (effectiveConfig.makeTarget.isNotBlank() && effectiveConfig.makeTarget != "install") {
            ninjaCmd.add(effectiveConfig.makeTarget)
        }

        logCommand(ninjaCmd, task, onLog)
        val ninjaResult = runProcessWithEnv(ninjaCmd, buildDir, mesonEnv, task, onLog, diagnostics)

        // ninja install
        if (ninjaResult == 0 && effectiveConfig.makeTarget == "install") {
            val installCmd = mutableListOf<String>()
            installCmd.add(ninjaPath.absolutePath)
            installCmd.add("-C")
            installCmd.add(buildDir.absolutePath)
            installCmd.add("install")
            logCommand(installCmd, task, onLog)
            runProcessWithEnv(installCmd, buildDir, mesonEnv, task, onLog, diagnostics)
        }

        val success = ninjaResult == 0

        // 收集输出文件
        val rawOutputs = collectBuildOutputs(buildDir, task, onLog)

        // strip
        if (success && effectiveConfig.enableStrip) {
            rawOutputs.forEach { stripFile(it, task, onLog) }
        }

        // 复制到输出目录
        val finalOutputs = if (success && rawOutputs.isNotEmpty()) {
            copyOutputsToDir(rawOutputs, outputDir, effectiveConfig.abi.displayName, task, onLog)
        } else emptyList()

        if (success) {
            task.addLog(LogLevel.INFO, "Meson 构建成功，输出 ${finalOutputs.size} 个文件")
            onLog(BuildLog(LogLevel.INFO, "Meson 构建成功，输出 ${finalOutputs.size} 个文件"))
        } else {
            task.addLog(LogLevel.ERROR, "Meson 构建失败 (exit code: $ninjaResult)")
            onLog(BuildLog(LogLevel.ERROR, "Meson 构建失败 (exit code: $ninjaResult)"))
        }

        cleanupBuildDir(buildDir, task, onLog)

        task.outputFiles.clear()
        finalOutputs.forEach { task.outputFiles.add(it.absolutePath) }
        return CompileResult(success, ninjaResult, finalOutputs, diagnostics)
    }

    // ==================== Makefile 构建 ====================

    /**
     * 使用 Makefile 构建。
     *
     * 注入交叉编译环境变量后直接调用 make。
     * 适用于不使用 Autotools 但有 Makefile 的纯 C/C++ 工程。
     */
    private suspend fun compileWithMake(
        task: CompileTask,
        config: CompileConfig,
        ndkPath: File,
        onLog: (BuildLog) -> Unit
    ): CompileResult {
        val diagnostics = mutableListOf<DiagnosticInfo>()

        // 确定源码目录
        val sourceDir = if (config.buildFileDir.isNotBlank()) {
            File(config.buildFileDir)
        } else if (config.projectDir.isNotBlank()) {
            File(config.projectDir)
        } else {
            PathUtils.projectsDir
        }

        // 验证 Makefile 存在
        val makefile = File(sourceDir, "Makefile").takeIf { it.exists() }
            ?: File(sourceDir, "makefile").takeIf { it.exists() }
            ?: File(sourceDir, "GNUmakefile").takeIf { it.exists() }
        if (makefile == null) {
            val msg = "在 ${sourceDir.absolutePath} 中未找到 Makefile 文件。"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // 查找 make
        val makePath = findHostTool("make")
        if (makePath == null) {
            val msg = "找不到 make 工具，请在 Host Tools 中安装 make 包"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return CompileResult(false, -1, emptyList(), diagnostics)
        }

        // 记录构建开始时间，用于区分构建产物与源码中预存在的文件
        val buildStartTime = System.currentTimeMillis()

        // ===== 依赖解析：pkg-config + 链接时依赖（通用入口） =====
        val (effectiveConfig, extraCflags) = resolveDependencies(config, ndkPath, task, onLog)

        // 生成交叉编译环境（传入 pkg-config 额外编译标志）
        val crossEnv = generateCrossCompileEnv(effectiveConfig, ndkPath, task, onLog, extraCflags)
            ?: return CompileResult(false, -1, emptyList(), diagnostics)

        task.addLog(LogLevel.INFO, "构建方式: Makefile")
        onLog(BuildLog(LogLevel.INFO, "构建方式: Makefile"))
        task.addLog(LogLevel.INFO, "源码目录: ${sourceDir.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "源码目录: ${sourceDir.absolutePath}"))
        task.addLog(LogLevel.INFO, "Makefile: ${makefile.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "Makefile: ${makefile.absolutePath}"))

        val outputDir = getOutputDir(effectiveConfig)
        outputDir.mkdirs()

        // 并行构建（-jN）
        val jobs = resolveMakeJobs(effectiveConfig)

        // 构建 make 命令
        val makeCmd = mutableListOf<String>()
        makeCmd.add(makePath.absolutePath)
        makeCmd.add("-j$jobs")
        makeCmd.add("-f")
        makeCmd.add(makefile.absolutePath)
        // 覆盖 Makefile 中可能硬编码的 SHELL（如 Termux 的 /data/data/com.termux/...）
        // 命令行变量赋值优先级高于 Makefile 中的 := 和 = 赋值
        makeCmd.add("SHELL=/system/bin/sh")
        // 额外 make 参数
        if (effectiveConfig.makeArguments.isNotBlank()) {
            splitArguments(effectiveConfig.makeArguments).forEach { makeCmd.add(it) }
        }
        // make 目标（为空时构建默认目标）
        if (effectiveConfig.makeTarget.isNotBlank()) {
            makeCmd.add(effectiveConfig.makeTarget)
        }

        logCommand(makeCmd, task, onLog)
        val makeResult = runProcessWithEnv(makeCmd, sourceDir, crossEnv.envMap, task, onLog, diagnostics)
        val success = makeResult == 0

        // make install（用户指定 install 目标或自动安装）
        if (success && effectiveConfig.makeTarget != "install") {
            task.addLog(LogLevel.INFO, "=== make install 阶段 ===")
            onLog(BuildLog(LogLevel.INFO, "=== make install 阶段 ==="))
            val installCmd = mutableListOf<String>()
            installCmd.add(makePath.absolutePath)
            installCmd.add("-j$jobs")
            installCmd.add("-f")
            installCmd.add(makefile.absolutePath)
            installCmd.add("SHELL=/system/bin/sh")
            if (effectiveConfig.makeArguments.isNotBlank()) {
                splitArguments(effectiveConfig.makeArguments).forEach { installCmd.add(it) }
            }
            installCmd.add("install")
            logCommand(installCmd, task, onLog)
            runProcessWithEnv(installCmd, sourceDir, crossEnv.envMap, task, onLog, diagnostics)
        }

        // 收集输出文件（从源码目录及其子目录扫描，仅收集构建后新产生或修改的文件）
        val rawOutputs = mutableListOf<File>()
        sourceDir.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            val ext = file.extension.lowercase()
            // 跳过构建开始前已存在的文件（避免收集源码中预存在的库）
            if (file.lastModified() < buildStartTime && effectiveConfig.makeTarget != "install") {
                // 但仍检查构建产物目录
                val path = file.absolutePath
                val isInBuildDir = path.contains("/build/") || path.contains("/output/") ||
                    path.contains("/.libs/") || path.contains("/out/")
                if (!isInBuildDir) return@forEach
            }
            if (ext == "so" || (ext == "a" && file.length() > 100)) {
                rawOutputs.add(file)
            } else if (isElfExecutable(file) && file.length() > 100) {
                rawOutputs.add(file)
            }
        }

        // strip
        if (success && effectiveConfig.enableStrip) {
            rawOutputs.forEach { stripFile(it, task, onLog) }
        }

        // 复制到输出目录
        val finalOutputs = if (success && rawOutputs.isNotEmpty()) {
            copyOutputsToDir(rawOutputs, outputDir, effectiveConfig.abi.displayName, task, onLog)
        } else emptyList()

        if (success) {
            task.addLog(LogLevel.INFO, "Makefile 构建成功，输出 ${finalOutputs.size} 个文件")
            onLog(BuildLog(LogLevel.INFO, "Makefile 构建成功，输出 ${finalOutputs.size} 个文件"))
        } else {
            task.addLog(LogLevel.ERROR, "Makefile 构建失败 (exit code: $makeResult)")
            onLog(BuildLog(LogLevel.ERROR, "Makefile 构建失败 (exit code: $makeResult)"))
        }

        task.outputFiles.clear()
        finalOutputs.forEach { task.outputFiles.add(it.absolutePath) }
        return CompileResult(success, makeResult, finalOutputs, diagnostics)
    }

    // ==================== 通用编译/链接标志辅助 ====================

    /**
     * 向命令追加通用编译标志：语言标准、警告级别、Sanitizer。
     * 这些标志在所有调用 clang 的编译命令中保持一致。
     *
     * @param isCpp 是否为 C++ 编译（决定使用 cStandard 还是 cppStandard）
     */
    private fun appendCommonCompileFlags(
        cmd: MutableList<String>,
        config: CompileConfig,
        isCpp: Boolean
    ) {
        // 语言标准
        if (isCpp) {
            if (config.cppStandard.flag.isNotBlank()) cmd.add(config.cppStandard.flag)
        } else {
            if (config.cStandard.flag.isNotBlank()) cmd.add(config.cStandard.flag)
        }
        // 警告级别
        if (config.warningLevel.flags.isNotBlank()) {
            splitArguments(config.warningLevel.flags).forEach { cmd.add(it) }
        }
        // Sanitizer（编译期）
        if (config.sanitizer.cflags.isNotBlank()) {
            splitArguments(config.sanitizer.cflags).forEach { cmd.add(it) }
        }
    }

    /**
     * 向命令追加 Sanitizer 链接标志（-fsanitize=xxx 必须同时出现在编译和链接阶段）。
     * 排除 -fno-omit-frame-pointer 等纯编译期标志。
     */
    private fun appendSanitizerLinkFlags(cmd: MutableList<String>, config: CompileConfig) {
        if (config.sanitizer == Sanitizer.NONE) return
        // 仅传递 -fsanitize=xxx 部分
        val sanitizeFlag = when (config.sanitizer) {
            Sanitizer.ADDRESS -> "-fsanitize=address"
            Sanitizer.UNDEFINED -> "-fsanitize=undefined"
            Sanitizer.THREAD -> "-fsanitize=thread"
            Sanitizer.MEMORY -> "-fsanitize=memory"
            Sanitizer.NONE -> return
        }
        cmd.add(sanitizeFlag)
    }

    /**
     * 解析库文件路径（相对路径基于 projectDir 解析为绝对路径）。
     * 用于 [CompileConfig.staticLibraries] 和 [CompileConfig.prebuiltLibraries]。
     */
    private fun resolveLibPath(libPath: String, config: CompileConfig): String {
        val libFile = File(libPath)
        return if (libFile.isAbsolute) {
            libFile.absolutePath
        } else {
            val baseDir = if (config.projectDir.isNotBlank()) File(config.projectDir) else File(".")
            File(baseDir, libPath).absolutePath
        }
    }

    /**
     * 向命令追加预构建库（staticLibraries + prebuiltLibraries），作为直接链接器输入。
     */
    private fun appendPrebuiltLibraries(cmd: MutableList<String>, config: CompileConfig) {
        config.staticLibraries.forEach { libPath -> cmd.add(resolveLibPath(libPath, config)) }
        config.prebuiltLibraries.forEach { libPath -> cmd.add(resolveLibPath(libPath, config)) }
    }

    /**
     * 准备预编译头（PCH）。
     *
     * 用与源文件相同的 --target / --sysroot / 标准库配置编译头文件为 .pch，
     * 供后续 `-include-pch` 使用，加速大型项目重复编译。
     *
     * @return 生成的 .pch 文件，或 null（未启用 / 生成失败）
     */
    private fun preparePch(
        compiler: File,
        config: CompileConfig,
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ): File? {
        if (config.pchHeader.isBlank()) return null
        val headerFile = File(config.pchHeader.let {
            val f = File(it); if (f.isAbsolute) it else File(config.projectDir.ifBlank { "." }, it).absolutePath
        })
        if (!headerFile.exists()) {
            task.addLog(LogLevel.WARNING, "PCH 头文件不存在: ${headerFile.absolutePath}，已跳过 PCH")
            onLog(BuildLog(LogLevel.WARNING, "PCH 头文件不存在: ${headerFile.absolutePath}，已跳过 PCH"))
            return null
        }
        val isCpp = config.language == SourceLanguage.CPP ||
                headerFile.extension.lowercase() in listOf("hpp", "hh", "hxx")
        val pchFile = File(PathUtils.appContext.cacheDir, "pch/${config.abi.displayName}/${headerFile.name}.pch")
        pchFile.parentFile?.mkdirs()

        val cmd = mutableListOf<String>()
        cmd.add(compiler.absolutePath)
        cmd.add("--target=${config.abi.triple}${config.minApi}")
        if (isCpp) { cmd.add("-x"); cmd.add("c++-header") } else { cmd.add("-x"); cmd.add("c-header") }
        if (config.fPIC) cmd.add("-fPIC")
        cmd.add(config.optimization.flag)
        val sysroot = PathUtils.ndkSysroot(ndkPath)
        if (sysroot.exists()) cmd.add("--sysroot=${sysroot.absolutePath}")
        config.includePaths.forEach { cmd.add("-I$it") }
        appendCommonCompileFlags(cmd, config, isCpp)
        if (isCpp && config.cppStl.cxxFlags.isNotBlank()) {
            splitArguments(config.cppStl.cxxFlags).forEach { cmd.add(it) }
        }
        cmd.add(headerFile.absolutePath)
        cmd.add("-o"); cmd.add(pchFile.absolutePath)

        task.addLog(LogLevel.INFO, "生成预编译头: ${pchFile.name}")
        onLog(BuildLog(LogLevel.INFO, "生成预编译头: ${pchFile.name}"))
        val exitCode = executeProcess(cmd, headerFile.parentFile ?: File("."), task, onLog, mutableListOf())
        if (exitCode != 0 || !pchFile.exists()) {
            task.addLog(LogLevel.WARNING, "PCH 生成失败 (exit $exitCode)，回退为无 PCH 编译")
            onLog(BuildLog(LogLevel.WARNING, "PCH 生成失败 (exit $exitCode)，回退为无 PCH 编译"))
            return null
        }
        return pchFile
    }

    /**
     * 计算建议的 make 并行任务数。
     * makeJobs <= 0 时按设备可用处理器数。
     */
    private fun resolveMakeJobs(config: CompileConfig): Int {
        if (config.makeJobs > 0) return config.makeJobs
        return Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
    }

    // ==================== 辅助方法 ====================

    /**
     * 构建 clang 编译命令（共享库和可执行文件共用）。
     *
     * @param shared true 输出 .so，false 输出可执行文件
     */
    private fun buildClangCommand(
        clang: File,
        sourceFiles: List<File>,
        config: CompileConfig,
        ndkPath: File,
        isCpp: Boolean,
        shared: Boolean,
        extraCflags: String = "",
        pchFile: File? = null
    ): MutableList<String> {
        val cmd = mutableListOf<String>()
        cmd.add(clang.absolutePath)

        // --target 参数
        cmd.add("--target=${config.abi.triple}${config.minApi}")

        // 可执行文件：注入无缓冲头文件，确保 printf 提示即时显示（交互式 I/O）
        // 原因：stdout 连接管道时默认完全缓冲，printf 不带 \n 的提示不会到达管道
        if (!shared && config.enableNobufHeader) {
            cmd.add("-include")
            cmd.add(nobufHeader.absolutePath)
        }

        // C++ 模式
        if (config.language == SourceLanguage.CPP) {
            cmd.add("-x")
            cmd.add("c++")
        }

        // 共享库与位置无关代码
        if (shared) {
            if (config.shared) cmd.add("-shared")
            if (config.fPIC) cmd.add("-fPIC")
        } else {
            // 可执行文件：默认位置无关（PIE）
            cmd.add("-fPIE")
        }

        // 优化级别
        cmd.add(config.optimization.flag)

        // 调试符号
        if (config.debugSymbols) cmd.add("-g")

        // LTO（链接时优化）
        if (config.enableLto) cmd.add("-flto=thin")

        // 符号可见性
        if (config.visibility.isNotBlank()) cmd.add("-fvisibility=${config.visibility}")

        // sysroot（clang 会自动设置正确的头文件搜索路径，包括 C/C++ 标准库）
        val sysroot = PathUtils.ndkSysroot(ndkPath)
        if (sysroot.exists()) {
            cmd.add("--sysroot=${sysroot.absolutePath}")
        }

        // 自定义头文件搜索路径
        config.includePaths.forEach { path -> cmd.add("-I$path") }

        // 额外编译参数
        if (config.extraFlags.isNotBlank()) {
            splitArguments(config.extraFlags).forEach { cmd.add(it) }
        }

        // pkg-config 解析的额外编译标志（如 -D 宏定义）
        if (extraCflags.isNotBlank()) {
            splitArguments(extraCflags).forEach { cmd.add(it) }
        }

        // 通用编译标志：语言标准 / 警告级别 / Sanitizer
        appendCommonCompileFlags(cmd, config, isCpp)

        // 预编译头（PCH）
        if (pchFile != null && pchFile.exists()) {
            cmd.add("-include-pch")
            cmd.add(pchFile.absolutePath)
        }

        // C++ STL
        if (config.language == SourceLanguage.CPP || isCpp) {
            if (config.cppStl.cxxFlags.isNotBlank()) {
                splitArguments(config.cppStl.cxxFlags).forEach { cmd.add(it) }
            }
        }

        // 源文件
        sourceFiles.forEach { cmd.add(it.absolutePath) }

        // 库搜索路径（用户自定义）
        config.libraryPaths.forEach { path -> cmd.add("-L$path") }

        // sysroot 系统库搜索路径
        if (sysroot.exists()) {
            cmd.add("-L${sysroot.absolutePath}/usr/lib/${config.abi.sysrootArchDir}/${config.minApi}")
        }

        // 链接库（-l 方式）
        config.linkLibraries.forEach { lib -> cmd.add("-l$lib") }

        // 链接静态库 / 预构建库（.a / .so 直接传递路径）
        appendPrebuiltLibraries(cmd, config)

        // Sanitizer 链接标志（-fsanitize=xxx 必须同时出现在编译和链接阶段）
        appendSanitizerLinkFlags(cmd, config)

        // soname（共享库的 DT_SONAME）
        if (shared && config.soname.isNotBlank()) {
            cmd.add("-Wl,-soname,${config.soname}")
        }

        // 版本脚本（控制导出符号）
        if (shared && config.versionScriptPath.isNotBlank()) {
            val scriptFile = File(config.versionScriptPath)
            val resolved = if (scriptFile.isAbsolute) scriptFile
                           else File(config.projectDir.ifBlank { "." }, config.versionScriptPath)
            if (resolved.exists()) {
                cmd.add("-Wl,--version-script=${resolved.absolutePath}")
            }
        }

        // 输出文件
        cmd.add("-o")
        val outputDir = getOutputDir(config)
        val outputName = if (shared) ensureLibName(config.outputName, "so") else config.outputName
        cmd.add(File(outputDir, "${config.abi.displayName}/$outputName").absolutePath)

        return cmd
    }

    /**
     * 构建单个源文件的编译命令（-c 模式，仅编译不链接）。
     * 用于编译 .o 目标文件，后续用 llvm-ar 归档为 .a。
     */
    private fun buildClangCompileCommand(
        clang: File,
        sourceFile: File,
        objFile: File,
        config: CompileConfig,
        ndkPath: File,
        extraCflags: String = "",
        pchFile: File? = null
    ): MutableList<String> {
        val cmd = mutableListOf<String>()
        cmd.add(clang.absolutePath)

        // --target 参数
        cmd.add("--target=${config.abi.triple}${config.minApi}")

        // C++ 模式（汇编文件不强加 -x，clang 按扩展名自动识别 .S/.s）
        val isCpp = SourceLanguage.fromFileName(sourceFile.name) == SourceLanguage.CPP
        if (isCpp) {
            cmd.add("-x")
            cmd.add("c++")
        }

        // 位置无关代码
        if (config.fPIC) cmd.add("-fPIC")

        // 仅编译，不链接
        cmd.add("-c")

        // 优化级别
        cmd.add(config.optimization.flag)

        // 调试符号
        if (config.debugSymbols) cmd.add("-g")

        // LTO
        if (config.enableLto) cmd.add("-flto=thin")

        // 符号可见性
        if (config.visibility.isNotBlank()) cmd.add("-fvisibility=${config.visibility}")

        // sysroot（clang 会自动设置正确的头文件搜索路径）
        val sysroot = PathUtils.ndkSysroot(ndkPath)
        if (sysroot.exists()) {
            cmd.add("--sysroot=${sysroot.absolutePath}")
        }

        // 自定义头文件搜索路径
        config.includePaths.forEach { path -> cmd.add("-I$path") }

        // 额外编译参数
        if (config.extraFlags.isNotBlank()) {
            splitArguments(config.extraFlags).forEach { cmd.add(it) }
        }

        // pkg-config 额外标志
        if (extraCflags.isNotBlank()) {
            splitArguments(extraCflags).forEach { cmd.add(it) }
        }

        // 通用编译标志：语言标准 / 警告级别 / Sanitizer
        appendCommonCompileFlags(cmd, config, isCpp)

        // 预编译头（PCH）
        if (pchFile != null && pchFile.exists()) {
            cmd.add("-include-pch")
            cmd.add(pchFile.absolutePath)
        }

        // C++ STL
        if (isCpp && config.cppStl.cxxFlags.isNotBlank()) {
            splitArguments(config.cppStl.cxxFlags).forEach { cmd.add(it) }
        }

        // 源文件
        cmd.add(sourceFile.absolutePath)

        // 输出 .o 文件
        cmd.add("-o")
        cmd.add(objFile.absolutePath)

        return cmd
    }

    /**
     * 执行进程并实时读取输出。
     */
    private fun executeProcess(
        command: List<String>,
        workingDir: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit,
        diagnostics: MutableList<DiagnosticInfo>
    ): Int {
        val binDir = ndkManager.getBinDir()?.absolutePath
        val systemPath = System.getenv("PATH") ?: "/system/bin:/vendor/bin"
        val envPath = (binDir ?: "") + ":$systemPath"

        val processBuilder = ProcessBuilder(command).apply {
            redirectErrorStream(true)
            directory(workingDir)
            val env = environment()
            env["PATH"] = envPath
            val ndkPath = ndkManager.getInstalledNdkPath()
            if (ndkPath != null) {
                env["ANDROID_NDK_HOME"] = ndkPath.absolutePath
                env["ANDROID_NDK_ROOT"] = ndkPath.absolutePath
            }
            // 注入基础运行环境（HOME、TMPDIR）
            setupRuntimeEnv(env)
        }

        val process = try {
            processBuilder.start()
        } catch (e: Exception) {
            val msg = "启动进程失败: ${e.message}"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return -1
        }

        readProcessOutput(process, task, onLog, diagnostics)
        return process.waitFor()
    }

    /**
     * 实时读取进程输出并记录日志和诊断信息。
     */
    private fun readProcessOutput(
        process: Process,
        task: CompileTask,
        onLog: (BuildLog) -> Unit,
        diagnostics: MutableList<DiagnosticInfo>
    ) {
        val reader = BufferedReader(InputStreamReader(process.inputStream))
        var line: String?
        while (reader.readLine().also { line = it } != null) {
            line?.let { outputLine ->
                val level = classifyOutput(outputLine)
                task.addLog(level, outputLine)
                onLog(BuildLog(level, outputLine))

                val diag = parseDiagnostic(outputLine)
                // 同一错误会被多个编译单元重复输出，去重后只保留一条
                if (diag != null && diag !in task.diagnostics) {
                    task.diagnostics.add(diag)
                    diagnostics.add(diag)
                }
            }
        }
    }

    /**
     * 将对应架构的 libc++_shared.so 复制到编译产物目录。
     */
    private fun copyLibcxxShared(
        config: CompileConfig,
        abiOutputDir: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ): File? {
        val source = ndkManager.findLibcxxShared(config.abi)
        if (source == null) {
            val msg = "警告: 未找到 ${config.abi.displayName} 架构的 libc++_shared.so，" +
                    "运行时需手动提供该库，否则可能抛出 UnsatisfiedLinkError"
            task.addLog(LogLevel.WARNING, msg)
            onLog(BuildLog(LogLevel.WARNING, msg))
            return null
        }

        val target = File(abiOutputDir, "libc++_shared.so")
        return try {
            source.copyTo(target, overwrite = true)
            val originalSize = target.length()
            stripFile(target, task, onLog)
            val strippedSize = target.length()

            task.outputFiles.add(target.absolutePath)
            val msg = "已输出运行时依赖库 libc++_shared.so (${config.abi.displayName}): ${target.absolutePath}"
            task.addLog(LogLevel.INFO, msg)
            onLog(BuildLog(LogLevel.INFO, msg))
            if (originalSize > strippedSize) {
                val stripMsg = "libc++_shared.so 已 strip 调试符号: " +
                        "${PathUtils.formatSize(originalSize)} → ${PathUtils.formatSize(strippedSize)}"
                task.addLog(LogLevel.INFO, stripMsg)
                onLog(BuildLog(LogLevel.INFO, stripMsg))
            }
            target
        } catch (e: Exception) {
            val msg = "复制 libc++_shared.so 失败: ${e.message}"
            task.addLog(LogLevel.WARNING, msg)
            onLog(BuildLog(LogLevel.WARNING, msg))
            null
        }
    }

    /**
     * 调用 llvm-strip 去除调试符号。
     */
    private fun stripFile(file: File, task: CompileTask, onLog: (BuildLog) -> Unit) {
        val binDir = ndkManager.getBinDir() ?: return
        val strip = File(binDir, "llvm-strip")
        if (!strip.exists() || !strip.canExecute()) return

        try {
            val process = ProcessBuilder(
                strip.absolutePath,
                "--strip-debug",
                file.absolutePath
            ).redirectErrorStream(true).start()

            val output = process.inputStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                val msg = "llvm-strip 返回非零退出码 ($exitCode): $output"
                task.addLog(LogLevel.WARNING, msg)
                onLog(BuildLog(LogLevel.WARNING, msg))
            }
        } catch (e: Exception) {
            val msg = "llvm-strip 执行失败（已跳过）: ${e.message}"
            task.addLog(LogLevel.WARNING, msg)
            onLog(BuildLog(LogLevel.WARNING, msg))
        }
    }

    // ==================== 工具方法 ====================

    /**
     * 设置基础运行环境变量到进程环境（HOME、TMPDIR、Host Tools）。
     *
     * CMake、ninja、git、meson 等子进程需要 HOME 和 TMPDIR 才能正常运行
     *（Android 系统默认不设置这些变量）。
     *
     * 当 Host Tools（Git/Meson/Python）已安装时，将其 bin/lib 路径注入到
     * PATH 和 LD_LIBRARY_PATH，使 CMake 构建过程中可以直接调用 git clone、
     * meson 等命令（如 libavif 构建时拉取 dav1d 源码）。
     *
     * @param env 进程环境变量 Map（ProcessBuilder.environment()）
     */
    private fun setupRuntimeEnv(env: MutableMap<String, String>) {
        if (env["HOME"].isNullOrBlank()) {
            env["HOME"] = PathUtils.appContext.filesDir.absolutePath
        }
        if (env["TMPDIR"].isNullOrBlank()) {
            // 统一使用 PathUtils.tempBuildDir 作为临时目录
            if (!PathUtils.tempBuildDir.exists()) PathUtils.tempBuildDir.mkdirs()
            env["TMPDIR"] = PathUtils.tempBuildDir.absolutePath
        }

        // 注入 Host Tools 环境变量
        injectHostToolsEnv(env)
    }

    /**
     * 将 Host Tools 的路径注入到环境变量中。
     *
     * - PATH: 前置 prefix/bin（使 git/meson/python3 可被直接调用）
     * - LD_LIBRARY_PATH: 前置 prefix/lib（解决 Termux 二进制的 RUNPATH 问题）
     * - GIT_EXEC_PATH: prefix/libexec/git-core
     * - PYTHONHOME: prefix（Python 迁移后需告知标准库位置）
     * - SSL_CERT_FILE / GIT_SSL_CAINFO: SSL 证书路径
     */
    private fun injectHostToolsEnv(env: MutableMap<String, String>) {
        val hostTools = hostToolsManager ?: return
        if (!hostTools.isInstalled()) return

        val hostEnv = hostTools.getEnvironment()
        val binDir = hostEnv["HOST_TOOLS_BIN"] ?: return
        val libDir = hostEnv["HOST_TOOLS_LIB"] ?: return

        // PATH: 前置 host tools bin 和 git-core
        // git-core 目录包含 git-submodule 等子命令脚本
        val gitExecPath = hostEnv["GIT_EXEC_PATH"]
        val currentPath = env["PATH"] ?: System.getenv("PATH") ?: "/system/bin:/vendor/bin"
        env["PATH"] = if (gitExecPath != null) {
            "$binDir:$gitExecPath:$currentPath"
        } else {
            "$binDir:$currentPath"
        }

        // LD_LIBRARY_PATH: 前置 host tools lib
        val currentLd = env["LD_LIBRARY_PATH"] ?: ""
        env["LD_LIBRARY_PATH"] = if (currentLd.isNotBlank()) "$libDir:$currentLd" else libDir

        // GIT_EXEC_PATH: git 查找子命令的目录
        hostEnv["GIT_EXEC_PATH"]?.let { env["GIT_EXEC_PATH"] = it }

        // GIT_TEMPLATE_DIR: git init / clone 的模板目录
        hostEnv["GIT_TEMPLATE_DIR"]?.let { env["GIT_TEMPLATE_DIR"] = it }

        // PYTHONHOME
        hostEnv["PYTHONHOME"]?.let { env["PYTHONHOME"] = it }

        // PYTHONPATH
        hostEnv["PYTHONPATH"]?.let { env["PYTHONPATH"] = it }

        // SSL 证书
        hostEnv["SSL_CERT_FILE"]?.let { env["SSL_CERT_FILE"] = it }
        hostEnv["GIT_SSL_CAINFO"]?.let { env["GIT_SSL_CAINFO"] = it }
    }

    /**
     * 将 Host Tools 的可执行文件路径作为 CMake -D 变量显式注入。
     *
     * CMake 的 find_program(MESON_EXECUTABLE meson) 在某些情况下仅靠 PATH
     * 无法找到可执行文件（例如 CMake 缓存了旧的负结果、find_program 搜索
     * 路径不完整、或子进程未继承完整环境变量）。
     *
     * 显式传递以下变量可确保 libavif 等项目的 CMake 配置阶段能找到 meson 和 git：
     * - DMESON_EXECUTABLE: meson 可执行文件路径
     * - DGIT_EXECUTABLE: git 可执行文件路径
     * - DPYTHON_EXECUTABLE: python3 可执行文件路径（部分项目用它查找 Python）
     * - DPkgConfig_EXECUTABLE: pkg-config 路径（如果已安装）
     *
     * 如果 Host Tools 未安装，输出警告日志提示用户安装。
     *
     * @param cmakeCmd CMake 命令参数列表（可变，直接追加）
     * @param task 编译任务（用于日志）
     * @param onLog 日志回调
     */
    private fun injectHostToolsCmakeDefines(
        cmakeCmd: MutableList<String>,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ) {
        val hostTools = hostToolsManager
        if (hostTools == null || !hostTools.isInstalled()) {
            val msg = "提示: Host Tools (Git/Meson/Python) 未安装。\n" +
                    "如构建项目需要 git clone 或 meson（如 libavif 构建 dav1d），\n" +
                    "请在 设置 → Host Tools 管理 中安装。"
            task.addLog(LogLevel.WARNING, msg)
            onLog(BuildLog(LogLevel.WARNING, msg))
            return
        }

        val gitPath = hostTools.getGitPath()
        val mesonPath = hostTools.getMesonPath()
        val pythonPath = hostTools.getPythonPath()

        if (gitPath != null) {
            cmakeCmd.add("-DGIT_EXECUTABLE=${gitPath.absolutePath}")
            task.addLog(LogLevel.INFO, "git: ${gitPath.absolutePath}")
            onLog(BuildLog(LogLevel.INFO, "git: ${gitPath.absolutePath}"))
        }

        if (mesonPath != null) {
            cmakeCmd.add("-DMESON_EXECUTABLE=${mesonPath.absolutePath}")
            task.addLog(LogLevel.INFO, "meson: ${mesonPath.absolutePath}")
            onLog(BuildLog(LogLevel.INFO, "meson: ${mesonPath.absolutePath}"))
        }

        if (pythonPath != null) {
            cmakeCmd.add("-DPYTHON_EXECUTABLE=${pythonPath.absolutePath}")
            cmakeCmd.add("-DPython3_EXECUTABLE=${pythonPath.absolutePath}")
        }

        // pkg-config（如果存在）
        val prefixDir = hostTools.getPrefixDir()
        val pkgConfig = java.io.File(prefixDir, "bin/pkg-config")
        if (pkgConfig.exists() && pkgConfig.canExecute()) {
            cmakeCmd.add("-DPkgConfig_EXECUTABLE=${pkgConfig.absolutePath}")
        }
    }

    /**
     * 修复 NDK host tag 符号链接。
     *
     * 问题：
     * NDK r24 及更早版本的 android.toolchain.cmake 将 host tag 硬编码为
     * linux-x86_64（Linux 主机），因为官方 NDK 只提供 x86_64 主机预编译包。
     * 在 ARM64 设备上，Termux 编译的 NDK 使用 linux-aarch64 作为实际目录名，
     * 导致 CMake 无法找到 sysroot：
     *   "The specified CMAKE_SYSROOT: .../linux-x86_64/sysroot is not an existing directory"
     *
     * NDK r29 已正确检测 ARM64 主机（使用 linux-arm64），无需此修复。
     *
     * 解决方案：
     * 如果 linux-x86_64 目录不存在，创建符号链接指向实际的主机目录
     * （如 linux-aarch64 或 linux-arm64）。
     *
     * 此方法在每次 CMake 构建前调用，是幂等的。
     */
    private fun fixNdkHostTagSymlink(
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ) {
        val prebuiltDir = File(ndkPath, "toolchains/llvm/prebuilt")
        if (!prebuiltDir.exists() || !prebuiltDir.isDirectory) return

        val x86Link = File(prebuiltDir, "linux-x86_64")
        if (x86Link.exists()) return  // 已存在（真实目录或符号链接），无需处理

        // 查找实际的主机目录（包含 bin 子目录的那个）
        val actualDir = prebuiltDir.listFiles()?.firstOrNull { subDir ->
            subDir.isDirectory && File(subDir, "bin").exists() &&
            subDir.name != "linux-x86_64"
        }

        if (actualDir == null) return

        // 创建符号链接: linux-x86_64 → 实际目录
        try {
            Os.symlink(actualDir.name, x86Link.absolutePath)
            val msg = "创建 host tag 符号链接: linux-x86_64 → ${actualDir.name}"
            task.addLog(LogLevel.INFO, msg)
            onLog(BuildLog(LogLevel.INFO, msg))
        } catch (e: Exception) {
            // 符号链接创建失败不影响后续构建（可能 NDK 已正确处理 host tag）
            val msg = "警告: 无法创建 host tag 符号链接: ${e.message}"
            task.addLog(LogLevel.WARNING, msg)
            onLog(BuildLog(LogLevel.WARNING, msg))
        }
    }

    /**
     * 修复并补全 NDK 工具链 wrapper 脚本。
     *
     * 问题：
     * NDK 的 wrapper 脚本（如 aarch64-linux-android21-clang）使用
     * #!/bin/sh 或 #!/usr/bin/env sh 作为 shebang。
     * Android 系统没有 /bin/sh 和 /usr/bin/env，导致这些脚本无法执行。
     *
     * 当 meson 在交叉编译配置阶段调用 aarch64-linux-android21-clang --version 时，
     * 内核找不到 shebang 解释器，返回 ENOENT，Python 报：
     * "[Errno 2] No such file or directory: 'aarch64-linux-android21-clang'"
     *
     * 此外，部分 NDK 版本（r25+）移除了 API-level-specific wrapper 脚本，
     * 但 meson 的交叉编译配置文件（如 dav1d 的 aarch64-android.meson）仍引用它们。
     *
     * 解决方案：
     * 1. 修复现有 wrapper 脚本的 shebang（#!/bin/sh → #!/system/bin/sh）
     * 2. 为缺失的编译器 wrapper 创建脚本（调用真实 clang + --target）
     *
     * 此方法在每次 CMake 构建前调用，是幂等的。
     */
    private fun fixNdkWrapperShebangs(
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ) {
        val binDir = ndkManager.getBinDir() ?: return
        if (!binDir.exists()) return

        // 确认 clang 真实二进制存在
        val clang = File(binDir, "clang")
        if (!clang.exists() || !clang.canExecute()) return

        var fixedCount = 0
        var createdCount = 0

        // ===== 1. 修复现有 wrapper 脚本的 shebang =====
        // 扫描 bin 目录中所有文件，将不可用的 shebang 替换为 #!/system/bin/sh
        binDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            try {
                // 读取前 4 字节判断是否为 ELF 二进制（\x7fELF）
                val header = ByteArray(4)
                file.inputStream().use { stream ->
                    val read = stream.read(header)
                    if (read < 4) return@forEach
                }
                // ELF 魔数: 0x7f 'E' 'L' 'F' — 跳过真实二进制文件
                if (header[0] == 0x7f.toByte() &&
                    header[1] == 'E'.code.toByte() &&
                    header[2] == 'L'.code.toByte() &&
                    header[3] == 'F'.code.toByte()
                ) return@forEach

                // 读取脚本内容并检查 shebang
                val content = file.readText()
                val newContent = when {
                    content.startsWith("#!/bin/sh") ->
                        content.replaceFirst("#!/bin/sh", "#!/system/bin/sh")
                    content.startsWith("#!/usr/bin/env sh") ->
                        content.replaceFirst("#!/usr/bin/env sh", "#!/system/bin/sh")
                    content.startsWith("#!/usr/bin/env bash") ->
                        content.replaceFirst("#!/usr/bin/env bash", "#!/system/bin/sh")
                    content.startsWith("#!/bin/bash") ->
                        content.replaceFirst("#!/bin/bash", "#!/system/bin/sh")
                    else -> return@forEach  // shebang 无需修复
                }
                file.writeText(newContent)
                file.setExecutable(true, false)
                fixedCount++
            } catch (_: Exception) {
                // 忽略单个文件的处理错误
            }
        }

        // ===== 2. 确保 clang++ 可用 =====
        // clang++ 可能是符号链接、wrapper 脚本或不存在
        // 如果不存在，创建一个调用 clang --driver-mode=g++ 的 wrapper
        val clangxx = File(binDir, "clang++")
        if (!clangxx.exists() || !clangxx.canExecute()) {
            if (clangxx.exists()) clangxx.delete()
            clangxx.writeText(
                "#!/system/bin/sh\n" +
                "exec \"${clang.absolutePath}\" --driver-mode=g++ \"\$@\"\n"
            )
            clangxx.setExecutable(true, false)
            createdCount++
        }
        val clangxxPath = clangxx.absolutePath

        // ===== 3. 创建缺失的 API-level-specific 编译器 wrapper =====
        // meson 交叉编译配置文件（如 dav1d 的 aarch64-android.meson）引用
        // 带架构和 API level 前缀的编译器名，如 aarch64-linux-android21-clang。
        // 如果 NDK 未提供这些 wrapper（r25+ 已移除），需要手动创建。
        //
        // 覆盖 API level 21~35
        // 仅覆盖 ARM 架构: aarch64 (arm64-v8a), arm (armeabi-v7a)
        val apiLevels = (21..35).toList()
        val archTargets = mapOf(
            "aarch64" to "aarch64-linux-android",
            "arm" to "arm-linux-androideabi"
        )

        for (apiLevel in apiLevels) {
            for ((_, targetPrefix) in archTargets) {
                val target = "$targetPrefix$apiLevel"

                // C 编译器 wrapper
                val cWrapper = File(binDir, "$target-clang")
                if (!cWrapper.exists()) {
                    cWrapper.writeText(
                        "#!/system/bin/sh\n" +
                        "exec \"${clang.absolutePath}\" --target=$target \"\$@\"\n"
                    )
                    cWrapper.setExecutable(true, false)
                    createdCount++
                }

                // C++ 编译器 wrapper
                val cxxWrapper = File(binDir, "$target-clang++")
                if (!cxxWrapper.exists()) {
                    cxxWrapper.writeText(
                        "#!/system/bin/sh\n" +
                        "exec \"${clangxxPath}\" --target=$target \"\$@\"\n"
                    )
                    cxxWrapper.setExecutable(true, false)
                    createdCount++
                }
            }
        }

        if (fixedCount > 0 || createdCount > 0) {
            val parts = mutableListOf<String>()
            if (fixedCount > 0) parts.add("修复 $fixedCount 个 wrapper shebang")
            if (createdCount > 0) parts.add("创建 $createdCount 个编译器 wrapper")
            val msg = parts.joinToString(", ")
            task.addLog(LogLevel.INFO, msg)
            onLog(BuildLog(LogLevel.INFO, msg))
        }
    }

    /**
     * 运行进程（带自定义环境变量），返回退出码。
     */
    private fun runProcess(
        command: List<String>,
        workingDir: File,
        envPath: String,
        ndkPath: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit,
        diagnostics: MutableList<DiagnosticInfo>
    ): Int {
        val processBuilder = ProcessBuilder(command).apply {
            redirectErrorStream(true)
            directory(workingDir)
            val env = environment()
            env["PATH"] = envPath
            env["ANDROID_NDK_HOME"] = ndkPath.absolutePath
            env["ANDROID_NDK_ROOT"] = ndkPath.absolutePath
            // 注入基础运行环境（HOME、TMPDIR）
            setupRuntimeEnv(env)
        }

        val process = try {
            processBuilder.start()
        } catch (e: Exception) {
            val msg = "启动进程失败: ${e.message}"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return -1
        }

        readProcessOutput(process, task, onLog, diagnostics)
        return process.waitFor()
    }

    /**
     * 运行进程（带完整的自定义环境变量 Map），返回退出码。
     *
     * 用于 Autotools / Meson / Make 构建方式，需要注入 CC/CXX/CFLAGS/LDFLAGS 等
     * 交叉编译环境变量。
     *
     * @param command 命令列表
     * @param workingDir 工作目录
     * @param envMap 完整的环境变量 Map（来自 [generateCrossCompileEnv]）
     * @param task 编译任务
     * @param onLog 日志回调
     * @param diagnostics 诊断信息列表
     * @return 进程退出码
     */
    private fun runProcessWithEnv(
        command: List<String>,
        workingDir: File,
        envMap: Map<String, String>,
        task: CompileTask,
        onLog: (BuildLog) -> Unit,
        diagnostics: MutableList<DiagnosticInfo>
    ): Int {
        val processBuilder = ProcessBuilder(command).apply {
            redirectErrorStream(true)
            directory(workingDir)
            val env = environment()
            // 清除可能干扰的环境变量
            env.clear()
            // 注入交叉编译环境
            envMap.forEach { (k, v) -> env[k] = v }
        }

        val process = try {
            processBuilder.start()
        } catch (e: Exception) {
            val msg = "启动进程失败: ${e.message}"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
            return -1
        }

        readProcessOutput(process, task, onLog, diagnostics)
        return process.waitFor()
    }

    /**
     * 在 Host Tools 中查找指定名称的可执行文件。
     *
     * @param name 工具名（如 "make"、"meson"、"ninja"、"pkg-config"）
     * @return 可执行文件，或 null
     */
    private fun findHostTool(name: String): File? {
        val hostTools = hostToolsManager ?: return null
        if (!hostTools.isInstalled()) return null
        val prefixDir = hostTools.getPrefixDir()
        val binDir = File(prefixDir, "bin")
        val tool = File(binDir, name)
        if (tool.exists() && tool.isFile) {
            if (!tool.canExecute()) {
                tool.setExecutable(true, false)
            }
            return tool
        }
        return null
    }

    /**
     * 清理所有构建缓存。
     *
     * 在构建前执行，彻底清理：
     * 1. 临时构建目录中的所有构建缓存（cmake-* / autotools-* / perl-configure-* / meson-* 等）
     * 2. 源码目录中的构建产物（config.status / config.log / .o / .lo / .la / .libs/ 等）
     *
     * 注意：根据构建方式智能判断哪些文件是构建产物、哪些是源码文件：
     * - MAKE 方式的 Makefile 是源码文件，不清理
     * - 其他方式生成的 Makefile 是构建产物，清理
     * - configure / libtool 可能是源码自带的，不清理（由 autoreconf 管理生命周期）
     *
     * 确保每次构建从干净状态开始，避免上次构建残留影响本次结果。
     */
    private fun cleanAllBuildCaches(
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ) {
        task.addLog(LogLevel.INFO, "=== 构建前清理所有缓存 ===")
        onLog(BuildLog(LogLevel.INFO, "=== 构建前清理所有缓存 ==="))

        var totalCleaned = 0
        var totalFreed = 0L

        // 1. 清理临时构建目录中的所有构建缓存
        val tempDir = PathUtils.tempBuildDir
        if (tempDir.exists() && tempDir.isDirectory) {
            tempDir.listFiles()?.forEach { dir ->
                if (dir.isDirectory) {
                    val size = dir.walkTopDown().map { it.length() }.sum()
                    if (dir.deleteRecursively()) {
                        totalCleaned++
                        totalFreed += size
                    }
                }
            }
        }

        // 2. 清理源码目录中的构建产物
        val sourceDir = if (task.config.buildFileDir.isNotBlank()) {
            File(task.config.buildFileDir)
        } else if (task.config.projectDir.isNotBlank()) {
            File(task.config.projectDir)
        } else {
            null
        }

        if (sourceDir != null && sourceDir.exists() && sourceDir.isDirectory) {
            // MAKE 构建方式的 Makefile 是源码文件，不应清理
            val isMakeMethod = task.config.buildMethod == BuildMethod.MAKE

            // 已知的构建产物文件名（生成的、非源码仓库文件）
            val buildArtifactFiles = mutableSetOf(
                "config.status", "config.log", "config.cache",
                "CMakeCache.txt", "cmake_install.cmake",
                "build.ninja", ".ninja_deps", ".ninja_log",
                "pod2htmp.dir", ".rustc_info.json"
            )
            // 非 MAKE 方式下，Makefile 是 configure 生成的构建产物
            if (!isMakeMethod) {
                buildArtifactFiles.addAll(listOf("Makefile", "makefile", "GNUmakefile"))
            }

            // 已知的构建产物目录名
            val buildArtifactDirs = setOf(
                "CMakeFiles", "_deps", "fetchcontent-pre",
                ".libs", ".deps", "cmake-build-debug",
                "cmake-build-release", "meson-private", "meson-info",
                "meson-logs", "blib"
            )

            sourceDir.walkTopDown().forEach { file ->
                if (file == sourceDir) return@forEach

                // 清理构建产物文件
                if (file.isFile) {
                    val ext = file.extension.lowercase()
                    if (file.name in buildArtifactFiles ||
                        ext == "o" || ext == "lo" || ext == "la" || ext == "obj") {
                        totalFreed += file.length()
                        file.delete()
                        totalCleaned++
                    }
                }

                // 清理构建产物目录
                if (file.isDirectory && file.name in buildArtifactDirs) {
                    val size = file.walkTopDown().map { it.length() }.sum()
                    if (file.deleteRecursively()) {
                        totalCleaned++
                        totalFreed += size
                    }
                }
            }
        }

        // 输出清理结果
        val sizeStr = PathUtils.formatSize(totalFreed)
        task.addLog(LogLevel.INFO, "清理完成: $totalCleaned 项, 释放 $sizeStr")
        onLog(BuildLog(LogLevel.INFO, "清理完成: $totalCleaned 项, 释放 $sizeStr"))
    }

    /**
     * 清理构建目录（释放空间）。
     *
     * 保留输出产物，仅清理中间文件。
     */
    private fun cleanupBuildDir(
        buildDir: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ) {
        if (!buildDir.exists()) return
        var freedBytes = 0L
        var cleanedCount = 0

        // 清理已知的中间目录
        val intermediatePaths = listOf(
            File(buildDir, "CMakeFiles"),
            File(buildDir, "CMakeCache.txt"),
            File(buildDir, ".ninja_deps"),
            File(buildDir, ".ninja_log"),
            File(buildDir, "build.ninja"),
            File(buildDir, "meson-private"),
            File(buildDir, "meson-info"),
            File(buildDir, "meson-logs"),
        )

        for (path in intermediatePaths) {
            if (path.exists()) {
                val size = if (path.isDirectory) path.walkTopDown().map { it.length() }.sum() else path.length()
                if (path.deleteRecursively()) {
                    cleanedCount++
                    freedBytes += size
                }
            }
        }

        // 清理 .o 目标文件
        buildDir.walkTopDown().forEach { file ->
            if (file.isFile && file.extension == "o") {
                freedBytes += file.length()
                file.delete()
                cleanedCount++
            }
        }

        if (cleanedCount > 0) {
            val sizeStr = if (freedBytes > 1024 * 1024) {
                "%.1f MB".format(freedBytes / (1024.0 * 1024.0))
            } else if (freedBytes > 1024) {
                "%.1f KB".format(freedBytes / 1024.0)
            } else {
                "$freedBytes B"
            }
            task.addLog(LogLevel.INFO, "已清理中间文件 ($cleanedCount 项, 释放 $sizeStr)")
            onLog(BuildLog(LogLevel.INFO, "已清理中间文件 ($cleanedCount 项, 释放 $sizeStr)"))
        }
    }

    /**
     * 收集构建目录中的输出文件（.so / .a / 可执行文件）。
     */
    /**
     * 检测文件是否为 ELF 可执行文件（通过读取魔数，不依赖文件系统权限位）。
     * 接受 ET_EXEC(2) 和 ET_DYN(3)，因为 Android PIE 可执行文件使用 ET_DYN。
     * 排除 ET_REL(1) 即 .o 目标文件。
     */
    private fun isElfExecutable(file: File): Boolean {
        return try {
            val bytes = ByteArray(18)
            file.inputStream().use { it.read(bytes) }
            if (bytes.size < 18) return false
            // ELF magic: 0x7f 'E' 'L' 'F'
            if (bytes[0] != 0x7f.toByte() ||
                bytes[1] != 'E'.code.toByte() ||
                bytes[2] != 'L'.code.toByte() ||
                bytes[3] != 'F'.code.toByte()
            ) return false
            // e_type at offset 16 (2 bytes, little-endian); 2=ET_EXEC, 3=ET_DYN(PIE)
            val etype = (bytes[17].toInt() and 0xff shl 8) or (bytes[16].toInt() and 0xff)
            etype == 2 || etype == 3
        } catch (e: Exception) {
            false
        }
    }

    /**
     * CMake 的探测/中间产物（CMakeDetermineCompilerABI_C.bin、CMakeFiles/ 下的 a.out 等）
     * 不算构建产物。
     */
    private fun isCmakeIntermediateOutput(file: File): Boolean {
        if (file.name.startsWith("CMakeDetermineCompilerABI")) return true
        val path = file.absolutePath
        if (path.contains("/CMakeFiles/") || path.contains("/CMakeTmp/")) {
            return !file.name.endsWith(".so") && !file.name.endsWith(".a")
        }
        return false
    }

    private fun collectBuildOutputs(
        buildDir: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ): List<File> {
        val outputs = mutableListOf<File>()
        if (!buildDir.exists()) return outputs

        buildDir.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            if (isCmakeIntermediateOutput(file)) return@forEach
            val ext = file.extension.lowercase()
            if (ext == "so" || ext == "a") {
                outputs.add(file)
                task.addLog(LogLevel.INFO, "输出文件: ${file.absolutePath}")
                onLog(BuildLog(LogLevel.INFO, "输出文件: ${file.absolutePath}"))
            } else if (isElfExecutable(file) && file.length() > 100) {
                outputs.add(file)
                task.addLog(LogLevel.INFO, "输出文件: ${file.absolutePath}")
                onLog(BuildLog(LogLevel.INFO, "输出文件: ${file.absolutePath}"))
            }
        }

        task.outputFiles.clear()
        outputs.forEach { task.outputFiles.add(it.absolutePath) }
        return outputs
    }

    /**
     * 将构建产物从私有构建目录复制到用户指定的输出目录。
     *
     * 构建在 APP 私有目录（ext4）进行以避免 FAT 文件系统时间戳问题，
     * 构建完成后将产物复制到用户输出目录（可能在 /storage/emulated/0/）。
     *
     * 文件复制到 outputDir/<abi>/ 子目录下，保持 ABI 分离。
     *
     * @param rawOutputs 构建目录中的原始输出文件
     * @param outputDir 用户指定的输出目录
     * @param abiName ABI 名称（如 arm64-v8a）
     * @return 复制后的输出文件列表（在用户输出目录中）
     */
    private fun copyOutputsToDir(
        rawOutputs: List<File>,
        outputDir: File,
        abiName: String,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ): List<File> {
        if (rawOutputs.isEmpty()) return emptyList()

        val abiOutputDir = File(outputDir, abiName)
        abiOutputDir.mkdirs()

        val copied = mutableListOf<File>()
        for (srcFile in rawOutputs) {
            val destFile = File(abiOutputDir, srcFile.name)
            try {
                srcFile.copyTo(destFile, overwrite = true)
                copied.add(destFile)
                task.addLog(LogLevel.INFO, "输出文件: ${destFile.absolutePath}")
                onLog(BuildLog(LogLevel.INFO, "输出文件: ${destFile.absolutePath}"))
            } catch (e: Exception) {
                task.addLog(LogLevel.WARNING, "复制输出文件失败: ${srcFile.name} -> ${e.message}")
                onLog(BuildLog(LogLevel.WARNING, "复制输出文件失败: ${srcFile.name} -> ${e.message}"))
                // 复制失败时仍引用原始文件（在私有目录中）
                copied.add(srcFile)
            }
        }
        return copied
    }

    /**
     * 记录执行的命令到任务日志。
     */
    private fun logCommand(command: List<String>, task: CompileTask, onLog: (BuildLog) -> Unit) {
        val cmdString = command.joinToString(" ") { arg ->
            if (arg.contains(' ')) "\"$arg\"" else arg
        }
        task.addLog(LogLevel.COMMAND, cmdString)
        onLog(BuildLog(LogLevel.COMMAND, cmdString))
    }

    private fun finishCompile(
        success: Boolean,
        exitCode: Int,
        outputFile: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ) {
        if (success) {
            val msg = "编译成功: ${outputFile.absolutePath}"
            task.addLog(LogLevel.INFO, msg)
            onLog(BuildLog(LogLevel.INFO, msg))
        } else {
            val msg = "编译失败 (exit code: $exitCode)"
            task.addLog(LogLevel.ERROR, msg)
            onLog(BuildLog(LogLevel.ERROR, msg))
        }
    }

    private fun getOutputDir(config: CompileConfig): File {
        return if (config.outputDirectory.isNotBlank()) {
            File(config.outputDirectory)
        } else {
            PathUtils.outputDir
        }
    }

    /**
     * 确保输出文件名符合 lib<name>.<ext> 格式。
     * 如 native.so → libnative.so，test.a → libtest.a
     */
    private fun ensureLibName(name: String, ext: String): String {
        var result = name.trim()
        if (!result.startsWith("lib")) result = "lib$result"
        if (!result.endsWith(".$ext")) result = "$result.$ext"
        return result
    }

    private fun classifyOutput(line: String): LogLevel {
        return when {
            line.contains("error:") || line.contains("fatal error") -> LogLevel.ERROR
            line.contains("warning:") -> LogLevel.WARNING
            else -> LogLevel.STDOUT
        }
    }

    private fun parseDiagnostic(line: String): DiagnosticInfo? {
        val regexFull = Regex("""^(.+?):(\d+):(\d+):\s*(error|warning|note|fatal error):\s*(.+)$""")
        val regexLine = Regex("""^(.+?):(\d+):\s*(error|warning|note|fatal error):\s*(.+)$""")

        regexFull.find(line)?.let { match ->
            val (file, lineNum, col, severity, message) = match.destructured
            return DiagnosticInfo(
                severity = mapSeverity(severity),
                file = file, line = lineNum.toIntOrNull() ?: 0,
                column = col.toIntOrNull() ?: 0,
                message = message, rawLine = line
            )
        }

        regexLine.find(line)?.let { match ->
            val (file, lineNum, severity, message) = match.destructured
            return DiagnosticInfo(
                severity = mapSeverity(severity),
                file = file, line = lineNum.toIntOrNull() ?: 0,
                message = message, rawLine = line
            )
        }

        if (line.contains("undefined reference") || line.contains("ld: error")) {
            return DiagnosticInfo(severity = DiagnosticSeverity.ERROR, file = "", message = line, rawLine = line)
        }

        return null
    }

    private fun mapSeverity(s: String): DiagnosticSeverity = when (s.lowercase()) {
        "error", "fatal error" -> DiagnosticSeverity.ERROR
        "warning" -> DiagnosticSeverity.WARNING
        else -> DiagnosticSeverity.INFO
    }

    private fun splitArguments(args: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var quoteChar: Char? = null  // null=未在引号内, '"'或'\''=当前引号类型
        for (char in args.trim()) {
            when {
                quoteChar != null -> {
                    if (char == quoteChar) {
                        quoteChar = null  // 闭合引号（引号内容保留，不加入 current）
                    } else {
                        current.append(char)
                    }
                }
                char == '"' || char == '\'' -> quoteChar = char
                char.isWhitespace() -> {
                    if (current.isNotEmpty()) { result.add(current.toString()); current.clear() }
                }
                else -> current.append(char)
            }
        }
        if (current.isNotEmpty()) result.add(current.toString())
        return result
    }

    // ==================== CMake 中间文件清理 ====================

    /**
     * 清理 CMake 构建产生的中间文件，只保留输出产物（.so / .a / 可执行文件）。
     *
     * 清理内容：
     * - fetchcontent-pre/：预下载的 tarball 源码（可能很大）
     * - _deps/：FetchContent 下载目录
     * - CMakeFiles/：CMake 内部文件
     * - CMakeCache.txt：CMake 缓存
     * - .ninja_deps / .ninja_log / build.ninja：Ninja 构建文件
     * - *.o：目标文件
     */
    private fun cleanupCmakeIntermediateFiles(
        buildDir: File,
        outputFiles: List<File>,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ) {
        val outputPaths = outputFiles.map { it.absolutePath }.toSet()
        var cleanedCount = 0
        var freedBytes = 0L

        // 清理已知中间目录和文件
        val intermediatePaths = listOf(
            File(buildDir, "fetchcontent-pre"),
            File(buildDir, "_deps"),
            File(buildDir, "CMakeFiles"),
            File(buildDir, "CMakeCache.txt"),
            File(buildDir, ".ninja_deps"),
            File(buildDir, ".ninja_log"),
            File(buildDir, "build.ninja"),
            File(buildDir, "cmake_install.cmake"),
            File(buildDir, "Makefile"),
        )

        for (path in intermediatePaths) {
            if (path.exists()) {
                val size = if (path.isDirectory) path.walkTopDown().map { it.length() }.sum() else path.length()
                if (path.deleteRecursively()) {
                    cleanedCount++
                    freedBytes += size
                }
            }
        }

        // 清理 .o 目标文件（不在输出列表中的）
        buildDir.walkTopDown().forEach { file ->
            if (file.isFile && file.extension == "o" && file.absolutePath !in outputPaths) {
                freedBytes += file.length()
                file.delete()
                cleanedCount++
            }
        }

        if (cleanedCount > 0) {
            val sizeStr = if (freedBytes > 1024 * 1024) {
                "%.1f MB".format(freedBytes / (1024.0 * 1024.0))
            } else if (freedBytes > 1024) {
                "%.1f KB".format(freedBytes / 1024.0)
            } else {
                "$freedBytes B"
            }
            task.addLog(LogLevel.INFO, "已清理中间文件 ($cleanedCount 项, 释放 $sizeStr)")
            onLog(BuildLog(LogLevel.INFO, "已清理中间文件 ($cleanedCount 项, 释放 $sizeStr)"))
        }
    }
}
