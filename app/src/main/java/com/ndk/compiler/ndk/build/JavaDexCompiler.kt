package com.ndk.compiler.ndk.build

import com.ndk.compiler.ndk.toolchain.SdkManager

import com.android.tools.r8.CompilationMode
import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.OutputMode
import com.ndk.compiler.data.model.BuildLog
import com.ndk.compiler.data.model.CompileConfig
import com.ndk.compiler.data.model.CompileTask
import com.ndk.compiler.data.model.DiagnosticInfo
import com.ndk.compiler.data.model.DiagnosticSeverity
import com.ndk.compiler.data.model.LogLevel
import com.ndk.compiler.util.PathUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.jdt.internal.compiler.batch.Main
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files

/**
 * Java → DEX 编译器。
 *
 * 在 Android 设备上将 Java 源码编译为 Dalvik 字节码 (.dex)：
 *
 * 1. **ECJ (Eclipse Compiler for Java)** 将 `.java` 编译为 `.class`
 *    - 纯 Java 实现，无需 JDK
 *    - 支持 classpath（含第三方 jar 包）
 *    - 生成标准 JVM 字节码
 *
 * 2. **D8 (R8 dexer)** 将 `.class` 转换为 `.dex`
 *    - Google 官方 dexer
 *    - 支持将第三方 jar 中的 class 一并打入 dex
 *    - 生成 Android 运行时可加载的 Dalvik 字节码
 *
 * 支持的功能：
 * - 多个 Java 源文件批量编译
 * - 第三方 jar 包作为 classpath 和 dex 输入
 * - Java 源码版本兼容性（-source/-target）
 * - 编译诊断信息解析（错误行号、列号、消息）
 * - 编译耗时统计（分阶段计时）
 * - 智能错误恢复（-proceedOnError 尽力生成 .class）
 * - 主类自动检测（扫描 main 方法）
 */
class JavaDexCompiler(
    private val sdkManager: SdkManager? = null
) {

    /**
     * 编译结果。
     */
    data class JavaCompileResult(
        val success: Boolean,
        val exitCode: Int,
        val outputFile: File?,
        val diagnostics: List<DiagnosticInfo>
    )

    /**
     * 执行 Java → DEX 编译。
     *
     * @param task 编译任务（包含源文件列表和配置）
     * @param onLog 日志回调
     * @return 编译结果
     */
    suspend fun compile(
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ): JavaCompileResult = withContext(Dispatchers.IO) {

        val config = task.config
        val sourceFiles = task.sourceFiles.map { File(it) }.filter { it.exists() }

        onLog(BuildLog(LogLevel.INFO, "=== Java/Dex 编译开始 ==="))
        onLog(BuildLog(LogLevel.INFO, "源文件数量: ${sourceFiles.size}"))
        onLog(BuildLog(LogLevel.INFO, "Java 版本: ${config.javaSourceVersion}"))
        if (config.jarLibraries.isNotEmpty()) {
            onLog(BuildLog(LogLevel.INFO, "第三方 jar 包: ${config.jarLibraries.size} 个"))
            config.jarLibraries.forEach { onLog(BuildLog(LogLevel.INFO, "  - $it")) }
        }

        val totalTimeStart = System.currentTimeMillis()

        // 验证源文件
        val javaFiles = sourceFiles.filter { it.extension.equals("java", ignoreCase = true) }
        if (javaFiles.isEmpty()) {
            onLog(BuildLog(LogLevel.ERROR, "没有找到 .java 源文件"))
            return@withContext JavaCompileResult(false, 1, null, emptyList())
        }

        // 准备工作目录
        val workDir = File(PathUtils.tempBuildDir, "java-${task.id}")
        if (workDir.exists()) PathUtils.deleteRecursively(workDir)
        workDir.mkdirs()

        val classesDir = File(workDir, "classes").apply { mkdirs() }
        val dexOutputDir = getOutputDir(config).apply { mkdirs() }
        val outputName = if (config.outputName.endsWith(".dex")) {
            config.outputName
        } else if (config.outputName.isNotBlank()) {
            "${config.outputName.substringBeforeLast('.')}.dex"
        } else {
            "output.dex"
        }
        val dexFile = File(dexOutputDir, outputName)

        val diagnostics = mutableListOf<DiagnosticInfo>()

        // ========== Step 1: ECJ 编译 Java → .class ==========
        onLog(BuildLog(LogLevel.INFO, "--- Step 1: ECJ 编译 Java 源码 ---"))
        val ecjStartTime = System.currentTimeMillis()

        val ecjResult = compileWithEcj(
            javaFiles = javaFiles,
            outputDir = classesDir,
            classpath = config.jarLibraries,
            sourceVersion = config.javaSourceVersion,
            projectDir = if (config.projectDir.isNotBlank()) File(config.projectDir) else null,
            onLog = onLog,
            onDiagnostic = { diagnostics.add(it) }
        )

        if (!ecjResult) {
            onLog(BuildLog(LogLevel.ERROR, "ECJ 编译失败"))
            PathUtils.deleteRecursively(workDir)
            return@withContext JavaCompileResult(false, 1, null, diagnostics)
        }

        onLog(BuildLog(LogLevel.INFO, "ECJ 编译成功，.class 文件已生成"))
        val ecjTime = System.currentTimeMillis() - ecjStartTime
        onLog(BuildLog(LogLevel.INFO, "ECJ 编译耗时: ${ecjTime}ms"))

        // 收集所有 .class 文件
        val classFiles = collectClassFiles(classesDir)
        onLog(BuildLog(LogLevel.INFO, "生成 .class 文件: ${classFiles.size} 个"))

        if (classFiles.isEmpty()) {
            onLog(BuildLog(LogLevel.ERROR, "未生成任何 .class 文件"))
            PathUtils.deleteRecursively(workDir)
            return@withContext JavaCompileResult(false, 1, null, diagnostics)
        }

        // ========== Step 2: D8 转换 .class → .dex ==========
        onLog(BuildLog(LogLevel.INFO, "--- Step 2: D8 转换为 Dalvik 字节码 ---"))
        val d8StartTime = System.currentTimeMillis()

        val d8Result = compileWithD8(
            classFiles = classFiles,
            jarFiles = config.jarLibraries.map { File(it) }.filter { it.exists() },
            outputFile = dexFile,
            minApi = config.minApi,
            includeJarClasses = config.includeJarClasses,
            onLog = onLog,
            onDiagnostic = { diagnostics.add(it) }
        )

        if (!d8Result) {
            onLog(BuildLog(LogLevel.ERROR, "D8 转换失败"))
            PathUtils.deleteRecursively(workDir)
            return@withContext JavaCompileResult(false, 1, null, diagnostics)
        }

        onLog(BuildLog(LogLevel.INFO, "D8 转换成功"))
        val d8Time = System.currentTimeMillis() - d8StartTime
        onLog(BuildLog(LogLevel.INFO, "D8 转换耗时: ${d8Time}ms"))
        onLog(BuildLog(LogLevel.INFO, "输出文件: ${dexFile.absolutePath}"))
        onLog(BuildLog(LogLevel.INFO, "文件大小: ${PathUtils.formatSize(dexFile.length())}"))
        val totalTime = System.currentTimeMillis() - totalTimeStart
        onLog(BuildLog(LogLevel.INFO, "=== Java/Dex 编译完成（总耗时: ${totalTime}ms）==="))

        // 清理临时目录
        PathUtils.deleteRecursively(workDir)

        JavaCompileResult(true, 0, dexFile, diagnostics)
    }

    /**
     * 使用 ECJ (Eclipse Compiler for Java) 编译 Java 源码。
     *
     * ECJ 是纯 Java 实现的编译器，通过 org.eclipse.jdt:ecj 依赖引入，
     * 无需设备上安装 JDK。
     *
     * 关键配置：
     * - Java 8 及以下：使用 `-bootclasspath` 指定 Android framework.jar 作为引导类路径，
     *   避免 ECJ 尝试自动探测 JDK 平台库（在 Android 上会导致崩溃）；
     *   同时使用 `-extdirs` 设为空目录
     * - Java 9 及以上：ECJ 不支持 `-bootclasspath`/`-extdirs` 选项，
     *   改用 `-classpath` 提供 android.jar（包含 java.lang.Object 等核心类）
     * - `-proc:none`：禁用注解处理器（Android 上不可用）
     * - `-source`/`-target`：指定 Java 源码兼容版本（自动降级到 ECJ 支持的最高版本）
     *
     * 注意：javax.lang.model.SourceVersion 桩类已在项目中提供，
     * 解决了 ECJ FileSystem 静态初始化器的 NoClassDefFoundError。
     */
    private fun compileWithEcj(
        javaFiles: List<File>,
        outputDir: File,
        classpath: List<String>,
        sourceVersion: String,
        projectDir: File?,
        onLog: (BuildLog) -> Unit,
        onDiagnostic: (DiagnosticInfo) -> Unit
    ): Boolean {
        // 构建 ECJ 命令行参数
        val args = mutableListOf<String>()

        // 解析源码版本号（支持 "8"、"1.8"、"11"、"17"、"21" 等格式）
        val versionNum = parseJavaVersion(sourceVersion)

        // ECJ 支持的最高源码版本（3.36.0 支持 Java 21）
        val maxSupportedVersion = 21
        val effectiveVersion = if (versionNum > maxSupportedVersion) {
            onLog(BuildLog(LogLevel.WARNING,
                "ECJ 最高支持 Java $maxSupportedVersion，已将源码版本从 $sourceVersion 降级为 $maxSupportedVersion"))
            maxSupportedVersion.toString()
        } else {
            sourceVersion
        }

        // 源码兼容版本
        args.add("-source")
        args.add(effectiveVersion)
        args.add("-target")
        args.add(effectiveVersion)

        // 编码
        args.add("-encoding")
        args.add("UTF-8")

        // 输出目录
        args.add("-d")
        args.add(outputDir.absolutePath)

        // 获取 android.jar 路径（JVM 格式，包含 java.lang.Object 等核心类）
        val androidJarPath = getAndroidJarPath()
        if (androidJarPath == null) {
            onLog(BuildLog(LogLevel.ERROR, "未找到 JVM 格式的 android.jar！"))
            onLog(BuildLog(LogLevel.ERROR, "请先安装 Android SDK（SDK 管理页面下载），"))
            onLog(BuildLog(LogLevel.ERROR, "SDK 中包含 platforms/android-XX/android.jar（JVM .class 格式）。"))
            onLog(BuildLog(LogLevel.ERROR, "设备 /system/framework/framework.jar 是 dex 格式，ECJ 无法读取。"))
            onDiagnostic(DiagnosticInfo(
                severity = DiagnosticSeverity.ERROR,
                file = "",
                line = 0,
                column = 0,
                message = "未找到 JVM 格式的 android.jar，请先安装 Android SDK",
                rawLine = ""
            ))
            return false
        }
        onLog(BuildLog(LogLevel.INFO, "使用 android.jar: $androidJarPath"))

        // 准备 JDK 桩类（StringConcatFactory 等）
        // android.jar 中的类可能引用 JDK 9+ 类型（如 StringConcatFactory），
        // Android 运行时没有这些类，ECJ 会报 "indirectly referenced" 错误。
        // 预编译桩类并加入 classpath 可消除此错误。
        val stubsClassDir = prepareJdkStubs(outputDir, androidJarPath, versionNum, onLog)

        // 引导类路径与扩展目录：
        // - Java 8 及以下：显式指定 -bootclasspath 避免 ECJ 自动探测 JDK（Android 上无 JDK 会崩溃）
        // - Java 9 及以上：ECJ 不支持 -bootclasspath/-extdirs 选项（会报错），
        //   改用 -classpath 提供 android.jar（已在下方 classpath 中包含）
        val useBootClasspath = versionNum <= 8
        var tempExtDir: File? = null

        if (useBootClasspath) {
            // 关键：显式指定 -bootclasspath，避免 ECJ 调用 collectVMBootclasspath
            // collectVMBootclasspath → collectPlatformLibraries → FileSystem.<clinit>
            // 在 Android 上会因缺少 JDK 而失败/崩溃
            args.add("-bootclasspath")
            args.add(androidJarPath)

            // 禁用扩展目录探测（Android 上没有 JDK ext 目录）
            // 关键：不能使用空字符串 ""，否则 ECJ 的 FileSystem 初始化会异常
            // 导致 compile() 返回 true 但不生成任何 .class 文件
            tempExtDir = File(outputDir.parentFile, "ext_empty").apply { mkdirs() }
            args.add("-extdirs")
            args.add(tempExtDir.absolutePath)
        } else {
            // Java 9+：-bootclasspath/-extdirs 不被支持，android.jar 已通过 -classpath 提供
            // ECJ 会从 classpath 中解析 java.lang.Object 等核心类
            onLog(BuildLog(LogLevel.INFO, "Java $effectiveVersion 模式：使用 classpath 替代 bootclasspath"))
        }

        // 禁用注解处理器（Android 上不可用）
        args.add("-proc:none")

        // 遇到错误时继续编译，生成 .class 文件（尽力而为）
        // 没有 -proceedOnError 时 ECJ 遇到任何错误都不会生成 .class 文件
        args.add("-proceedOnError")

        // classpath：Android 框架 + JDK 桩类 + 第三方 jar
        val classpathEntries = mutableListOf<String>()
        classpathEntries.add(androidJarPath)
        // 加入 JDK 桩类目录（StringConcatFactory 等）
        stubsClassDir?.let { classpathEntries.add(it.absolutePath) }
        classpathEntries.addAll(classpath)
        if (classpathEntries.isNotEmpty()) {
            args.add("-classpath")
            args.add(classpathEntries.joinToString(File.pathSeparator))
        }

        // 源文件
        javaFiles.forEach { args.add(it.absolutePath) }

        // 记录编译命令（截断过长的 classpath）
        val logCmd = args.joinToString(" ") { arg ->
            if (arg.length > 200) arg.substring(0, 200) + "..." else arg
        }
        onLog(BuildLog(LogLevel.COMMAND, "ecj $logCmd"))

        // 捕获 ECJ 输出
        val outputWriter = StringWriter()
        val errorWriter = StringWriter()
        val outPrinter = PrintWriter(outputWriter)
        val errPrinter = PrintWriter(errorWriter)

        return try {
            // 创建 ECJ Main 实例
            // Main(out, err, systemExit, options, compilationProgress)
            val ecjMain = Main(
                outPrinter,
                errPrinter,
                false, // systemExit — false 表示不调用 System.exit
                null,  // options — null 使用默认
                null   // compilationProgress
            )

            // 捕获 ECJ 可能直接输出到 System.out/System.err 的内容
            // ECJ 在某些情况下会绕过提供的 PrintWriter 直接写 System.out
            // 注意：System.setOut/setErr 需要 PrintStream（不是 PrintWriter）
            val oldOut = System.out
            val oldErr = System.err
            // 关键：清除所有 classpath 相关系统属性（根本性修复）
            // Android 上 sun.boot.class.path / java.class.path / java.ext.dirs 等
            // 属性包含 /apex/com.android.art/lib/ 下的 .so 等文件路径，ECJ 的 FileSystem
            // 会尝试将这些 .so 当作 jar 打开，导致 "zip END header not found" 错误。
            // 清除后 ECJ 回退到扫描 java.home/lib 目录下的 .jar 文件（而非 .so）。
            val savedClasspathProps = ClasspathUtils.clearClasspathSystemProperties()
            val systemOutBaos = java.io.ByteArrayOutputStream()
            val systemErrBaos = java.io.ByteArrayOutputStream()
            System.setOut(java.io.PrintStream(systemOutBaos, true, "UTF-8"))
            System.setErr(java.io.PrintStream(systemErrBaos, true, "UTF-8"))

            val success = try {
                ecjMain.compile(args.toTypedArray())
            } finally {
                System.setOut(oldOut)
                System.setErr(oldErr)
                ClasspathUtils.restoreClasspathSystemProperties(savedClasspathProps)
            }

            // 合并所有输出
            val stdout = outputWriter.toString().trim()
            val stderr = errorWriter.toString().trim()
            val sysOut = systemOutBaos.toString("UTF-8").trim()
            val sysErr = systemErrBaos.toString("UTF-8").trim()

            // 过滤 ART .so 文件扫描错误
            // ECJ 的 FileSystem 初始化时会尝试将 /apex/com.android.art/lib/ 下的 .so 当作 jar 打开，
            // 导致大量 "zip END header not found" 错误和 Java 堆栈跟踪。
            // 这些错误是非致命的（不影响编译结果），但会严重干扰日志可读性。
            val filteredStdout = filterArtSoErrors(stdout)
            val filteredStderr = filterArtSoErrors(stderr)
            val filteredSysOut = filterArtSoErrors(sysOut)
            val filteredSysErr = filterArtSoErrors(sysErr)

            // 统计被过滤的错误数（仅在 sysErr 中统计，避免重复）
            val filteredCount = countArtSoErrorBlocks(stderr) + countArtSoErrorBlocks(sysErr)
            if (filteredCount > 0) {
                onLog(BuildLog(LogLevel.INFO,
                    "已过滤 $filteredCount 个 ART .so 文件扫描错误（非致命，不影响编译）"))
            }

            // 输出 ECJ 日志（过滤后）
            if (filteredStdout.isNotEmpty()) {
                filteredStdout.lines().forEach { line ->
                    if (line.isNotBlank()) onLog(BuildLog(LogLevel.STDOUT, line))
                }
            }
            if (filteredStderr.isNotEmpty()) {
                filteredStderr.lines().forEach { line ->
                    if (line.isNotBlank()) onLog(BuildLog(LogLevel.STDERR, line))
                }
            }
            if (filteredSysOut.isNotEmpty()) {
                filteredSysOut.lines().forEach { line ->
                    if (line.isNotBlank()) onLog(BuildLog(LogLevel.STDOUT, "[System.out] $line"))
                }
            }
            if (filteredSysErr.isNotEmpty()) {
                filteredSysErr.lines().forEach { line ->
                    if (line.isNotBlank()) onLog(BuildLog(LogLevel.STDERR, "[System.err] $line"))
                }
            }

            // 合并所有输出用于诊断解析（使用过滤后的输出）
            val allOutput = buildString {
                if (filteredStdout.isNotEmpty()) append(filteredStdout).append("\n")
                if (filteredStderr.isNotEmpty()) append(filteredStderr).append("\n")
                if (filteredSysOut.isNotEmpty()) append(filteredSysOut).append("\n")
                if (filteredSysErr.isNotEmpty()) append(filteredSysErr)
            }.trim()

            // 解析诊断信息
            parseEcjDiagnostics(allOutput, javaFiles, onDiagnostic)

            // 释放 ECJ 资源
            outPrinter.flush()
            errPrinter.flush()

            // 即使 compile() 返回 true，也检查输出中是否有 ERROR
            // ECJ 在某些情况下返回 true 但实际有编译错误
            val hasErrorsInOutput = allOutput.contains(Regex("""\d+\.\s+ERROR\s+in"""))
            if (success && hasErrorsInOutput) {
                onLog(BuildLog(LogLevel.WARNING, "ECJ 返回成功但输出中包含错误，可能未生成所有 .class 文件"))
            }

            // 列出输出目录内容（用于调试）
            val classFilesInDir = outputDir.walkTopDown()
                .filter { it.isFile && it.extension == "class" }
                .toList()
            onLog(BuildLog(LogLevel.INFO, "输出目录中有 ${classFilesInDir.size} 个 .class 文件"))
            if (classFilesInDir.isEmpty() && outputDir.exists()) {
                val contents = outputDir.listFiles()?.map { it.name }?.joinToString(", ") ?: "(空)"
                onLog(BuildLog(LogLevel.INFO, "输出目录内容: $contents"))
            }

            // 成功判定：即使 ECJ 报告了非致命错误（如 StringConcatFactory 间接引用），
            // 只要 -proceedOnError 生成了 .class 文件，就继续 D8 转换。
            // 仅当没有任何 .class 文件生成时才视为失败。
            if (classFilesInDir.isNotEmpty()) {
                if (hasErrorsInOutput) {
                    onLog(BuildLog(LogLevel.WARNING,
                        "ECJ 输出中包含错误，但已生成 ${classFilesInDir.size} 个 .class 文件，继续 D8 转换"))
                }
                true
            } else {
                false
            }
        } catch (e: NoClassDefFoundError) {
            onLog(BuildLog(LogLevel.ERROR, "ECJ 缺少类: ${e.message}"))
            onLog(BuildLog(LogLevel.ERROR, "这可能是因为 Android 运行时缺少 JDK 类。" +
                    "已提供 SourceVersion 桩类，如仍有问题请报告缺失的类名。"))
            onDiagnostic(DiagnosticInfo(
                severity = DiagnosticSeverity.ERROR,
                file = "",
                line = 0,
                column = 0,
                message = "ECJ 初始化失败: ${e.message}",
                rawLine = ""
            ))
            false
        } catch (e: ExceptionInInitializerError) {
            onLog(BuildLog(LogLevel.ERROR, "ECJ 初始化失败: ${e.cause?.message ?: e.message}"))
            val stackTrace = StringWriter().also { e.printStackTrace(PrintWriter(it)) }.toString()
            onLog(BuildLog(LogLevel.ERROR, stackTrace))
            onDiagnostic(DiagnosticInfo(
                severity = DiagnosticSeverity.ERROR,
                file = "",
                line = 0,
                column = 0,
                message = "ECJ 初始化失败: ${e.cause?.message ?: e.message}",
                rawLine = ""
            ))
            false
        } catch (e: Throwable) {
            onLog(BuildLog(LogLevel.ERROR, "ECJ 异常: ${e.message}"))
            val stackTrace = StringWriter().also { e.printStackTrace(PrintWriter(it)) }.toString()
            onLog(BuildLog(LogLevel.ERROR, stackTrace))
            onDiagnostic(DiagnosticInfo(
                severity = DiagnosticSeverity.ERROR,
                file = "",
                line = 0,
                column = 0,
                message = "ECJ 编译异常: ${e.message}",
                rawLine = ""
            ))
            false
        } finally {
            // 清理临时 extdirs 目录
            tempExtDir?.let { PathUtils.deleteRecursively(it) }
            // 清理 JDK 桩类临时目录
            stubsClassDir?.parentFile?.let { PathUtils.deleteRecursively(it) }
        }
    }

    /**
     * 准备 JDK 桩类（stub classes）。
     *
     * Android 运行时缺少部分 JDK 9+ 类（如 java.lang.invoke.StringConcatFactory），
     * 但 android.jar 中的类可能间接引用这些类型（因为 Android SDK 35 的 android.jar
     * 使用了 Java 9+ 的 invokedynamic 字符串拼接，引用了 StringConcatFactory）。
     *
     * ECJ 在编译时会尝试解析这些间接引用，找不到类型会报错：
     * "The type X cannot be resolved. It is indirectly referenced from required .class files"
     *
     * 此方法创建桩类源码并预编译为 .class 文件，供主编译的 classpath 使用。
     *
     * @param outputDir 主编译输出目录（桩类临时目录创建在其同级）
     * @param androidJarPath android.jar 路径（桩类编译的 bootclasspath）
     * @param versionNum Java 源码版本号（决定桩类编译使用的 -source/-target）
     * @return 桩类 .class 输出目录，失败返回 null
     */
    private fun prepareJdkStubs(
        outputDir: File,
        androidJarPath: String,
        versionNum: Int,
        onLog: (BuildLog) -> Unit
    ): File? {
        // 桩类目录（与主编译输出同级，编译完成后在 finally 中清理）
        val stubsDir = File(outputDir.parentFile, "jdk_stubs_${System.currentTimeMillis()}")
        val stubsSrcDir = File(stubsDir, "src")
        val stubsClassesDir = File(stubsDir, "classes")
        val stubsExtDir = File(stubsDir, "ext")
        stubsSrcDir.mkdirs()
        stubsClassesDir.mkdirs()
        stubsExtDir.mkdirs()

        // ===== StringConcatFactory 桩类 =====
        // JDK 9+ 的 java.lang.invoke.StringConcatFactory 用于 invokedynamic 字符串拼接。
        // android.jar 中的类（如 java.util.Scanner）间接引用了此类型。
        val stringConcatFactorySrc = """
            package java.lang.invoke;

            /**
             * 桩类：仅用于 ECJ 编译时类型解析，不会在运行时使用。
             */
            public class StringConcatFactory {
                public static java.lang.invoke.CallSite makeConcat(
                        java.lang.invoke.MethodHandles.Lookup lookup,
                        String name,
                        java.lang.invoke.MethodType concatType) {
                    return null;
                }

                public static java.lang.invoke.CallSite makeConcatWithConstants(
                        java.lang.invoke.MethodHandles.Lookup lookup,
                        String name,
                        java.lang.invoke.MethodType concatType,
                        String recipe,
                        Object... constants) {
                    return null;
                }
            }
        """.trimIndent()

        val stubFile = File(stubsSrcDir, "java/lang/invoke/StringConcatFactory.java")
        stubFile.parentFile.mkdirs()
        stubFile.writeText(stringConcatFactorySrc)

        // 预编译桩类（使用 Java 8 级别，最简单可靠）
        val stubArgs = mutableListOf(
            "-source", "8",
            "-target", "8",
            "-encoding", "UTF-8",
            "-d", stubsClassesDir.absolutePath,
            "-proc:none",
            "-proceedOnError",
            "-bootclasspath", androidJarPath,
            "-extdirs", stubsExtDir.absolutePath,
            "-classpath", androidJarPath,
            stubFile.absolutePath
        )

        val stubOutWriter = StringWriter()
        val stubErrWriter = StringWriter()
        val stubEcj = Main(PrintWriter(stubOutWriter), PrintWriter(stubErrWriter), false, null, null)

        return try {
            // 同样需要清除所有 classpath 系统属性防止 .so 扫描
            val oldOut = System.out
            val oldErr = System.err
            val savedClasspathProps = ClasspathUtils.clearClasspathSystemProperties()
            val sysOutBaos = java.io.ByteArrayOutputStream()
            val sysErrBaos = java.io.ByteArrayOutputStream()
            System.setOut(java.io.PrintStream(sysOutBaos, true, "UTF-8"))
            System.setErr(java.io.PrintStream(sysErrBaos, true, "UTF-8"))

            try {
                stubEcj.compile(stubArgs.toTypedArray())
            } finally {
                System.setOut(oldOut)
                System.setErr(oldErr)
                ClasspathUtils.restoreClasspathSystemProperties(savedClasspathProps)
            }

            // 检查桩类是否编译成功
            val stubClassFile = File(stubsClassesDir, "java/lang/invoke/StringConcatFactory.class")
            if (stubClassFile.exists()) {
                onLog(BuildLog(LogLevel.INFO, "JDK 桩类已准备: StringConcatFactory"))
                stubsClassesDir
            } else {
                val stubErr = filterArtSoErrors(stubErrWriter.toString().trim())
                val sysErr = filterArtSoErrors(sysErrBaos.toString("UTF-8").trim())
                onLog(BuildLog(LogLevel.WARNING,
                    "JDK 桩类编译失败，编译时可能出现类型解析错误"))
                if (stubErr.isNotEmpty()) onLog(BuildLog(LogLevel.WARNING, stubErr))
                if (sysErr.isNotEmpty()) onLog(BuildLog(LogLevel.WARNING, sysErr))
                null
            }
        } catch (e: Exception) {
            onLog(BuildLog(LogLevel.WARNING, "JDK 桩类准备异常: ${e.message}"))
            null
        }
    }

    /**
     * 解析 Java 源码版本号为整数。
     *
     * 支持以下格式：
     * - "8"、"11"、"17"、"21"（现代格式）
     * - "1.8"（旧格式，返回 8）
     * - "1.7"（旧格式，返回 7）
     *
     * @param version 源码版本字符串
     * @return 版本号整数，解析失败时返回 8（安全默认值）
     */
    private fun parseJavaVersion(version: String): Int {
        return version.removePrefix("1.")
            .substringBefore("-")
            .substringBefore(".")
            .toIntOrNull() ?: 8
    }

    /**
     * 过滤 ART .so 文件扫描错误块。
     *
     * ECJ 的 FileSystem 初始化时会尝试将 /apex/com.android.art/lib/ 下的 .so 当作 jar 打开，
     * 每个 .so 文件会产生一个完整的错误块：
     *   Failed to init Classpath for jar file /apex/com.android.art/lib/libXXX.so
     *   java.util.zip.ZipException: zip END header not found
     *       at java.util.zip.ZipFile$Source.findEND(...)
     *       ...（大量堆栈跟踪行）
     *
     * 此方法移除整个错误块（错误头 + 异常类型 + 堆栈跟踪），保留其他输出。
     *
     * @param text 原始输出文本
     * @return 过滤后的文本（不包含 ART .so 错误块）
     */
    private fun filterArtSoErrors(text: String): String {
        if (text.isBlank()) return text

        val lines = text.lines()
        val result = mutableListOf<String>()
        var skippingStackTrace = false

        for (line in lines) {
            // 检测 ART .so 错误块的开始
            if (line.contains("Failed to init Classpath for jar file") &&
                line.contains(Regex("/apex/com\\.android\\.art/lib/.+\\.so"))) {
                skippingStackTrace = true
                continue
            }

            if (skippingStackTrace) {
                // 跳过空行（错误块内的空行）
                if (line.isBlank()) continue
                // 跳过异常类型行（如 "java.util.zip.ZipException: ..."）
                if (line.matches(Regex("""^\s*[\w.]+Exception.*"""))) continue
                // 跳过堆栈跟踪行（以 \t at 或 \t ... 开头）
                if (line.matches(Regex("""^\s+at\s.+"""))) continue
                if (line.matches(Regex("""^\s+\.\.\..*"""))) continue
                // 非堆栈跟踪行，结束跳过
                skippingStackTrace = false
            }

            if (line.isNotBlank()) {
                result.add(line)
            }
        }

        return result.joinToString("\n")
    }

    /**
     * 统计 ART .so 文件扫描错误块的数量。
     *
     * @param text 原始输出文本
     * @return 错误块数量
     */
    private fun countArtSoErrorBlocks(text: String): Int {
        if (text.isBlank()) return 0
        return Regex(
            """Failed to init Classpath for jar file /apex/com\.android\.art/lib/.+\.so"""
        ).findAll(text).count()
    }

    /**
     * 解析 ECJ 编译器输出的诊断信息。
     *
     * ECJ 输出格式示例：
     *   ----------
     *   1. ERROR in /path/to/File.java (at line 5)
     *      System.out.printlnx("hello");
     *                    ^^^^^^^^
     *   The method printlnx(String) is undefined for the type PrintStream
     *   ----------
     */
    private fun parseEcjDiagnostics(
        output: String,
        sourceFiles: List<File>,
        onDiagnostic: (DiagnosticInfo) -> Unit
    ) {
        val lines = output.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            // 匹配 "N. ERROR/WARNING in /path/to/File.java (at line M)"
            val match = Regex("""^\d+\.\s+(ERROR|WARNING)\s+in\s+(.+?)\s+\(at line\s+(\d+)\)""").find(line)
            if (match != null) {
                val severity = if (match.groupValues[1] == "ERROR")
                    DiagnosticSeverity.ERROR else DiagnosticSeverity.WARNING
                val filePath = match.groupValues[2].trim()
                val lineNum = match.groupValues[3].toIntOrNull() ?: 0

                // 收集消息（跳过源码行和 ^^^ 标记行，取最后的描述）
                var msgStart = i + 1
                // 跳过源代码行和 ^^^ 行
                while (msgStart < lines.size && lines[msgStart].isNotBlank() &&
                       !lines[msgStart].matches(Regex("""^\s*\^+.*"""))) {
                    msgStart++
                }
                // 跳过 ^^^ 行
                while (msgStart < lines.size && lines[msgStart].matches(Regex("""^\s*\^+.*"""))) {
                    msgStart++
                }
                // 取消息行
                val message = if (msgStart < lines.size) lines[msgStart].trim() else ""

                val fileName = File(filePath).name
                onDiagnostic(DiagnosticInfo(
                    severity = severity,
                    file = fileName,
                    line = lineNum,
                    column = 0,
                    message = message,
                    rawLine = line
                ))
                i = msgStart + 1
            } else {
                i++
            }
        }
    }

    /**
     * 使用 D8 将 .class 文件转换为 .dex 文节码。
     *
     * D8 是 Google 官方的 dexer，随 R8 库一起发布。
     *
     * 关键设计：
     * - 用户的 .class 文件作为 **program** 输入（会被打入 dex）
     * - 第三方 .jar 文件作为 **library** 输入（仅用于类型解析，不会打入 dex）
     *   这样 dex 中只包含用户自己编译的类，而不是整个 jar 的所有类
     *
     * 输出策略：
     * D8 的 OutputMode.DexIndexed 要求输出路径是「已存在的目录」或「.zip/.jar 文件」，
     * 不能直接指定 .dex 文件名。因此先输出到临时目录（D8 会生成 classes.dex），
     * 然后将 classes.dex 重命名为目标文件名。
     */
    private fun compileWithD8(
        classFiles: List<File>,
        jarFiles: List<File>,
        outputFile: File,
        minApi: Int,
        includeJarClasses: Boolean = true,
        onLog: (BuildLog) -> Unit,
        onDiagnostic: (DiagnosticInfo) -> Unit
    ): Boolean {
        // D8 输出目录（临时），D8 会在此目录生成 classes.dex
        val d8OutputDir = File(outputFile.parentFile, "d8_tmp_${System.currentTimeMillis()}")
        return try {
            d8OutputDir.mkdirs()

            val modeDesc = if (includeJarClasses) "program（打入 dex）" else "library（仅类型解析）"
            onLog(BuildLog(LogLevel.COMMAND, "d8 --min-api $minApi --output ${outputFile.absolutePath} " +
                    "[${classFiles.size} class files (program) + ${jarFiles.size} jars ($modeDesc)]"))

            // 构建 D8 命令
            val commandBuilder = D8Command.builder()

            // 添加程序输入：用户的 .class 文件（会被打入 dex）
            val origin = com.android.tools.r8.origin.Origin.root()
            classFiles.forEach { classFile ->
                val bytes = Files.readAllBytes(classFile.toPath())
                commandBuilder.addClassProgramData(bytes, origin)
            }
            onLog(BuildLog(LogLevel.INFO, "已添加 ${classFiles.size} 个 .class 文件作为 program 输入"))

            // android.jar 始终作为 library（Android 设备运行时已有这些类，不需要打入 dex）
            val androidJarPath = getAndroidJarPath()

            if (includeJarClasses) {
                // 模式1：第三方 jar 包的类打包到 dex（默认）
                // 这样 dex 自包含，运行时不缺类，但 dex 较大
                onLog(BuildLog(LogLevel.INFO, "将第三方 jar 包中的类打包到 dex（运行时自包含）"))

                jarFiles.forEach { jarFile ->
                    try {
                        var jarClassCount = 0
                        java.util.jar.JarFile(jarFile).use { jar ->
                            val entries = jar.entries()
                            while (entries.hasMoreElements()) {
                                val entry = entries.nextElement()
                                if (entry.name.endsWith(".class") && !entry.isDirectory) {
                                    jar.getInputStream(entry).use { input ->
                                        val bytes = input.readBytes()
                                        commandBuilder.addClassProgramData(bytes, origin)
                                        jarClassCount++
                                    }
                                }
                            }
                        }
                        onLog(BuildLog(LogLevel.INFO, "  jar ${jarFile.name}: $jarClassCount 个类已加入 dex"))
                    } catch (e: Exception) {
                        onLog(BuildLog(LogLevel.WARNING, "读取 jar ${jarFile.name} 失败: ${e.message}"))
                    }
                }

                // android.jar 仅作为 library（用于 D8 类型解析，不打入 dex）
                if (androidJarPath != null) {
                    commandBuilder.addLibraryFiles(listOf(File(androidJarPath).toPath()))
                    onLog(BuildLog(LogLevel.INFO, "android.jar 作为 library（仅类型解析）"))
                }
            } else {
                // 模式2：第三方 jar 包仅作为 library（不打入 dex）
                // dex 较小，但运行时需自行确保依赖可用
                onLog(BuildLog(LogLevel.INFO, "第三方 jar 包仅作为 library（不打入 dex，运行时需确保依赖可用）"))

                val libraryFiles = mutableListOf<File>()
                if (androidJarPath != null) {
                    libraryFiles.add(File(androidJarPath))
                }
                libraryFiles.addAll(jarFiles)

                if (libraryFiles.isNotEmpty()) {
                    commandBuilder.addLibraryFiles(libraryFiles.map { it.toPath() })
                    libraryFiles.forEach { lib ->
                        onLog(BuildLog(LogLevel.INFO, "  library: ${lib.name} (${PathUtils.formatSize(lib.length())})"))
                    }
                }
            }

            // 设置输出 — D8 DexIndexed 模式要求输出是目录或 zip/jar
            commandBuilder.setOutput(d8OutputDir.toPath(), OutputMode.DexIndexed)

            // 设置最小 API 级别
            commandBuilder.setMinApiLevel(minApi)

            // 设置编译模式
            commandBuilder.setMode(CompilationMode.RELEASE)

            // 执行 D8
            D8.run(commandBuilder.build())

            // D8 在输出目录中生成 classes.dex，将其移动到目标文件
            val generatedDex = File(d8OutputDir, "classes.dex")
            if (generatedDex.exists() && generatedDex.length() > 0) {
                // 确保输出目录存在
                outputFile.parentFile?.mkdirs()
                // 如果目标文件已存在则删除
                if (outputFile.exists()) outputFile.delete()
                // 移动 dex 文件到目标路径
                generatedDex.copyTo(outputFile, overwrite = true)
                onLog(BuildLog(LogLevel.INFO, "D8 成功生成 dex 文件"))
                true
            } else {
                onLog(BuildLog(LogLevel.ERROR, "D8 未生成输出文件"))
                false
            }
        } catch (e: Throwable) {
            onLog(BuildLog(LogLevel.ERROR, "D8 异常: ${e.message}"))
            val stackTrace = StringWriter().also { e.printStackTrace(PrintWriter(it)) }.toString()
            onLog(BuildLog(LogLevel.ERROR, stackTrace))

            onDiagnostic(DiagnosticInfo(
                severity = DiagnosticSeverity.ERROR,
                file = "",
                line = 0,
                column = 0,
                message = "D8 错误: ${e.message}",
                rawLine = ""
            ))
            false
        } finally {
            // 清理临时输出目录
            PathUtils.deleteRecursively(d8OutputDir)
        }
    }

    /**
     * 递归收集目录下所有 .class 文件。
     */
    private fun collectClassFiles(dir: File): List<File> {
        val result = mutableListOf<File>()
        dir.walkTopDown().forEach { file ->
            if (file.isFile && file.extension == "class") {
                result.add(file)
            }
        }
        return result
    }

    /**
     * 获取包含 JVM 格式 Java 核心类的 android.jar 路径。
     *
     * ECJ 编译器需要 JVM .class 格式的 jar 包作为 bootclasspath，
     * 其中必须包含 java.lang.Object、java.lang.String 等核心类。
     *
     * 查找优先级：
     * 1. 已安装的 Android SDK 中的 android.jar（JVM 格式，最可靠）
     *    - 路径: <sdkInstallDir>/platforms/android-XX/android.jar
     * 2. 应用缓存目录中手动下载的 android.jar
     * 3. 设备 /system/framework/ 下的 jar（dex 格式，ECJ 无法读取，仅作 fallback）
     *
     * 注意：/system/framework/framework.jar 是 dex 格式，ECJ 无法解析。
     * 必须使用 SDK 中的 android.jar（JVM .class 格式）。
     */
    private fun getAndroidJarPath(): String? {
        // 方法1：通过 SdkManager 查找已安装 SDK 中的 android.jar（JVM 格式，首选）
        sdkManager?.getAndroidJarPath()?.let { return it.absolutePath }

        // 方法2：直接搜索 SDK 安装目录
        val sdkInstallDir = PathUtils.sdkInstallDir
        if (sdkInstallDir.exists()) {
            // 搜索 platforms/android-XX/android.jar
            val platformsDir = File(sdkInstallDir, "platforms")
            if (platformsDir.exists()) {
                // 查找所有 android-XX 目录，取版本号最高的
                val androidJar = platformsDir.listFiles()
                    ?.filter { it.isDirectory && it.name.startsWith("android-") }
                    ?.maxByOrNull { dir ->
                        dir.name.removePrefix("android-").substringBefore("-").toIntOrNull() ?: 0
                    }
                    ?.let { File(it, "android.jar") }
                if (androidJar != null && androidJar.exists() && androidJar.length() > 0) {
                    return androidJar.absolutePath
                }
            }

            // 搜索 SDK 目录下任意位置的 android.jar
            sdkInstallDir.walkTopDown().forEach { file ->
                if (file.name == "android.jar" && file.isFile && file.length() > 0) {
                    return file.absolutePath
                }
            }
        }

        // 方法3：应用缓存目录中下载的 android.jar
        val cachedAndroidJar = File(PathUtils.appContext.filesDir, "android.jar")
        if (cachedAndroidJar.exists() && cachedAndroidJar.length() > 0) {
            return cachedAndroidJar.absolutePath
        }

        // 方法4：设备 framework jar（dex 格式，ECJ 无法读取，仅作最后 fallback）
        // 注意：这通常会导致 "java.lang.Object cannot be resolved" 错误
        val frameworkJar = File("/system/framework/framework.jar")
        if (frameworkJar.exists()) return frameworkJar.absolutePath

        val coreOj = File("/system/framework/core-oj.jar")
        if (coreOj.exists()) return coreOj.absolutePath

        return null
    }

    /**
     * 获取输出目录。
     */
    private fun getOutputDir(config: CompileConfig): File {
        return if (config.outputDirectory.isNotBlank()) {
            File(config.outputDirectory)
        } else {
            PathUtils.outputDir
        }
    }

    /**
     * 从 Java 源文件中检测包含 main 方法的类。
     *
     * 通过正则表达式扫描源代码，查找 `public static void main(String[]` 模式。
     * 同时提取该文件中的类名和包名，组装为全限定名。
     *
     * @param javaFiles Java 源文件列表
     * @return 第一个包含 main 方法的类全限定名，未找到则返回 null
     */
    companion object {
        /**
         * 从 Java 源文件中检测包含 main 方法的类全限定名。
         *
         * @param javaFiles Java 源文件列表
         * @return 第一个包含 main 方法的类全限定名，未找到则返回 null
         */
        fun detectMainClassFromSource(javaFiles: List<File>): String? {
            for (file in javaFiles) {
                try {
                    val content = file.readText()
                    // 检测 main 方法签名（兼容各种写法）
                    val hasMain = Regex(
                        """public\s+static\s+void\s+main\s*\(\s*String\s*\[\s*\]\s+\w+"""
                    ).containsMatchIn(content)

                    if (hasMain) {
                        // 提取包名
                        val packageMatch = Regex(
                            """package\s+([\w.]+)\s*;"""
                        ).find(content)
                        val packageName = packageMatch?.groupValues?.get(1) ?: ""

                        // 提取包含 main 的公共类名
                        // 优先匹配 public class
                        val classMatch = Regex(
                            """public\s+(?:final\s+|abstract\s+)?class\s+(\w+)"""
                        ).find(content)
                        val className = classMatch?.groupValues?.get(1) ?: file.nameWithoutExtension

                        return if (packageName.isNotEmpty()) {
                            "$packageName.$className"
                        } else {
                            className
                        }
                    }
                } catch (e: Exception) {
                    // 读取失败，跳过
                }
            }
            return null
        }
    }
}
