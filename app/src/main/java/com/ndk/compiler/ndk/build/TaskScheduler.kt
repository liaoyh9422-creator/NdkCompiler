package com.ndk.compiler.ndk.build

import android.content.Context
import com.ndk.compiler.data.model.BuildLog
import com.ndk.compiler.data.model.CompileTask
import com.ndk.compiler.data.model.DiagnosticInfo
import com.ndk.compiler.data.model.DiagnosticSeverity
import com.ndk.compiler.data.model.LogLevel
import com.ndk.compiler.data.model.TaskStatus
import com.ndk.compiler.util.LogStore
import com.ndk.compiler.util.PathUtils
import com.ndk.compiler.util.StoragePermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 编译任务调度器。
 *
 * 单任务模型：一次只保留一个编译任务（可有一个正在编译 + 一个排队），
 * 新提交会丢弃排队中的旧任务与已结束的旧结果。
 * 通过 StateFlow 暴露任务与当前任务状态供 UI 实时观察。
 *
 * 日志通过 [LogStore] 持久化到文件，退出 App 后重新打开仍可查看历史日志。
 */
class TaskScheduler(
    private val compilerEngine: CompilerEngine,
    private val javaDexCompiler: JavaDexCompiler,
    private val scope: CoroutineScope,
    private val appContext: Context? = null  // 仅用于持久化日志；可为 null（向后兼容）
) {
    /** 全部任务列表（含历史） */
    private val _tasks = MutableStateFlow<List<CompileTask>>(emptyList())
    val tasks: StateFlow<List<CompileTask>> = _tasks.asStateFlow()

    /** 当前正在执行的任务 */
    private val _currentTask = MutableStateFlow<CompileTask?>(null)
    val currentTask: StateFlow<CompileTask?> = _currentTask.asStateFlow()

    /** 当前任务的实时日志流 */
    private val _liveLogs = MutableStateFlow<List<BuildLog>>(emptyList())
    val liveLogs: StateFlow<List<BuildLog>> = _liveLogs.asStateFlow()

    /** 等待队列 */
    private val queue = ConcurrentLinkedQueue<CompileTask>()
    private val mutex = Mutex()
    private var workerJob: Job? = null

    init {
        // 从持久化存储恢复历史编译日志（退出 App 后重新打开不丢失）
        if (appContext != null) {
            val restored = LogStore.loadCompileLogs(appContext)
            if (restored.isNotEmpty()) {
                _liveLogs.value = restored
            }
        }
    }

    /**
     * 提交编译任务。
     *
     * 单任务模型：丢弃排队中的旧任务与已结束的旧结果，只保留正在编译的任务。
     */
    fun submit(task: CompileTask) {
        queue.clear()
        _tasks.value = _tasks.value.filter { it.status == TaskStatus.COMPILING }
        task.status = TaskStatus.QUEUED
        queue.add(task)
        _tasks.value = _tasks.value + task
        startWorkerIfNeeded()
    }

    /**
     * 取消排队中的任务：直接移出队列并标记为已取消。
     */
    fun cancel(taskId: String) {
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().id == taskId) {
                iterator.remove()
                updateTask(taskId) { it.status = TaskStatus.CANCELED }
                return
            }
        }
    }

    private fun startWorkerIfNeeded() {
        if (workerJob?.isActive == true) return
        workerJob = scope.launch(Dispatchers.IO) {
            processQueue()
        }
    }

    private suspend fun processQueue() {
        while (true) {
            val task = queue.poll() ?: break
            if (task.status == TaskStatus.CANCELED) continue

            mutex.withLock {
                executeTask(task)
            }
        }
        _currentTask.value = null
        // 不再自动清空 _liveLogs：保留历史日志供用户在控制台查看。
        // 仅通过 LogStore 持久化到文件，下次启动时恢复。
    }

    private suspend fun executeTask(task: CompileTask) {
        task.status = TaskStatus.COMPILING
        task.startedAt = System.currentTimeMillis()
        _currentTask.value = task
        // 不再清空日志——改为追加，保留跨任务的历史记录
        // 单任务模型：列表中只保留本次任务
        _tasks.value = listOf(task)

        val result = try {
            // 根据 BuildMethod 分发到对应的编译器
            when (task.config.buildMethod) {
                com.ndk.compiler.data.model.BuildMethod.JAVAC -> {
                    // Java → DEX 编译
                    val javaResult = javaDexCompiler.compile(task) { log ->
                        _liveLogs.value = _liveLogs.value + log
                    }
                    task.diagnostics.clear()
                    task.diagnostics.addAll(javaResult.diagnostics)
                    if (javaResult.success && javaResult.outputFile != null) {
                        task.outputFiles.clear()
                        task.outputFiles.add(javaResult.outputFile.absolutePath)
                        // 自动检测主类并记录到日志
                        val javaFiles = task.sourceFiles
                            .map { File(it) }
                            .filter { it.extension.equals("java", ignoreCase = true) }
                        val mainClass = JavaDexCompiler.detectMainClassFromSource(javaFiles)
                        if (mainClass != null) {
                            _liveLogs.value = _liveLogs.value + BuildLog(
                                LogLevel.INFO, "检测到主类: $mainClass（运行时可在主类名输入框中填写）"
                            )
                        } else {
                            _liveLogs.value = _liveLogs.value + BuildLog(
                                LogLevel.WARNING, "未检测到包含 main 方法的类，运行时需手动指定主类"
                            )
                        }
                    }
                    CompileResult(
                        success = javaResult.success,
                        exitCode = javaResult.exitCode,
                        outputFiles = listOfNotNull(javaResult.outputFile),
                        diagnostics = javaResult.diagnostics
                    )
                }
                com.ndk.compiler.data.model.BuildMethod.JNI -> {
                    // JNI 混合编译：先编译 C/C++ → .so，再编译 Java → .dex
                    _liveLogs.value = _liveLogs.value + BuildLog(LogLevel.INFO, "=== JNI 混合编译开始 ===")

                    // Step 1: 编译 C/C++ 源码（使用 CLANG + SHARED_LIBRARY）
                    _liveLogs.value = _liveLogs.value + BuildLog(LogLevel.INFO, "--- Step 1: 编译 C/C++ 原生库 (.so) ---")
                    // 只传 C/C++ 源文件给 clang，过滤掉 .java 文件
                    val nativeSourceFiles = task.sourceFiles.filter { path ->
                        val ext = path.substringAfterLast('.', "").lowercase()
                        ext in listOf("c", "cpp", "cc", "cxx", "c++", "h", "hpp")
                    }
                    _liveLogs.value = _liveLogs.value + BuildLog(LogLevel.INFO, "C/C++ 源文件: ${nativeSourceFiles.size} 个")
                    val nativeConfig = task.config.copy(
                        buildMethod = com.ndk.compiler.data.model.BuildMethod.CLANG,
                        outputType = com.ndk.compiler.data.model.OutputType.SHARED_LIBRARY
                    )
                    val nativeTask = task.copy(config = nativeConfig, sourceFiles = nativeSourceFiles)
                    val nativeResult = compilerEngine.compile(nativeTask) { log ->
                        _liveLogs.value = _liveLogs.value + log
                    }

                    if (!nativeResult.success) {
                        _liveLogs.value = _liveLogs.value + BuildLog(LogLevel.ERROR, "C/C++ 编译失败，中止 JNI 编译")
                        CompileResult(false, -1, emptyList(), nativeResult.diagnostics)
                    } else {
                        _liveLogs.value = _liveLogs.value + BuildLog(LogLevel.INFO, "C/C++ 编译成功: ${nativeResult.outputFiles.map { it.name }}")

                        // Step 2: 编译 Java 源码（仅当存在 .java 文件时）
                        val javaFiles = task.sourceFiles.filter {
                            it.endsWith(".java", ignoreCase = true)
                        }
                        if (javaFiles.isNotEmpty()) {
                            _liveLogs.value = _liveLogs.value + BuildLog(LogLevel.INFO, "--- Step 2: 编译 Java → DEX ---")
                            val javaConfig = task.config.copy(
                                buildMethod = com.ndk.compiler.data.model.BuildMethod.JAVAC,
                                outputType = com.ndk.compiler.data.model.OutputType.DEX,
                                outputName = "classes.dex"
                            )
                            val javaTask = task.copy(config = javaConfig, sourceFiles = javaFiles)
                            val javaResult = javaDexCompiler.compile(javaTask) { log ->
                                _liveLogs.value = _liveLogs.value + log
                            }
                            task.diagnostics.clear()
                            task.diagnostics.addAll(nativeResult.diagnostics)
                            task.diagnostics.addAll(javaResult.diagnostics)

                            // 合并输出文件：.so + .dex
                            task.outputFiles.clear()
                            task.outputFiles.addAll(nativeResult.outputFiles.map { it.absolutePath })
                            if (javaResult.success && javaResult.outputFile != null) {
                                task.outputFiles.add(javaResult.outputFile.absolutePath)
                            }

                            val allSuccess = nativeResult.success && javaResult.success
                            _liveLogs.value = _liveLogs.value + BuildLog(
                                if (allSuccess) LogLevel.INFO else LogLevel.ERROR,
                                "=== JNI 编译${if (allSuccess) "成功" else "失败"}: ${task.outputFiles.size} 个输出文件 ==="
                            )
                            CompileResult(
                                success = allSuccess,
                                exitCode = if (allSuccess) 0 else 1,
                                outputFiles = nativeResult.outputFiles + listOfNotNull(javaResult.outputFile),
                                diagnostics = task.diagnostics.toList()
                            )
                        } else {
                            // 没有 Java 文件，只输出 .so
                            _liveLogs.value = _liveLogs.value + BuildLog(LogLevel.INFO, "无 Java 源文件，仅输出 .so")
                            task.outputFiles.clear()
                            task.outputFiles.addAll(nativeResult.outputFiles.map { it.absolutePath })
                            task.diagnostics.clear()
                            task.diagnostics.addAll(nativeResult.diagnostics)
                            CompileResult(true, 0, nativeResult.outputFiles, nativeResult.diagnostics)
                        }
                    }
                }
                else -> {
                    // C/C++ 编译（CLANG / CMAKE / AUTOTOOLS / PERL_CONFIGURE / MESON / MAKE）
                    compilerEngine.compile(task) { log ->
                        _liveLogs.value = _liveLogs.value + log
                    }
                }
            }
        } catch (e: Throwable) {
            // 捕获所有异常（包括 NoClassDefFoundError 等 Error），
            // 防止编译失败导致 app 崩溃
            val errorMsg = "${e.javaClass.simpleName}: ${e.message}"
            _liveLogs.value = _liveLogs.value + BuildLog(
                LogLevel.ERROR, "编译过程中发生异常: $errorMsg"
            )
            val stackTrace = StringWriter().also { e.printStackTrace(PrintWriter(it)) }.toString()
            _liveLogs.value = _liveLogs.value + BuildLog(LogLevel.ERROR, stackTrace)
            task.diagnostics.clear()
            task.diagnostics.add(DiagnosticInfo(
                severity = DiagnosticSeverity.ERROR,
                file = "",
                line = 0,
                column = 0,
                message = errorMsg,
                rawLine = ""
            ))
            CompileResult(false, -1, emptyList(), task.diagnostics.toList())
        }

        // 将诊断信息同步到 task
        if (result.diagnostics.isNotEmpty() && task.diagnostics.isEmpty()) {
            task.diagnostics.clear()
            task.diagnostics.addAll(result.diagnostics)
        }

        task.finishedAt = System.currentTimeMillis()
        task.status = if (result.success) TaskStatus.SUCCESS else TaskStatus.FAILED
        if (result.success) {
            exportOutputsToDownload(task)
        }
        if (!result.success && task.errorMessage.isBlank()) {
            task.errorMessage = task.diagnostics
                .filter { it.severity == DiagnosticSeverity.ERROR }
                .joinToString("\n") { it.message }
                .ifBlank { "编译失败" }
        }

        // 持久化编译日志（不阻塞主流程）
        appContext?.let { LogStore.saveCompileLogs(it, _liveLogs.value) }

        // 更新任务列表中的对应任务
        _tasks.value = _tasks.value.map { existing ->
            if (existing.id == task.id) task else existing
        }
    }

    /**
     * 把编译产物复制到下载目录：Download/NdkCompiler/<项目名>/。
     *
     * 需要存储权限；无权限或复制失败时仅记录日志，不影响编译结果。
     */
    private fun exportOutputsToDownload(task: CompileTask) {
        val context = appContext ?: return
        if (task.outputFiles.isEmpty()) return
        if (!StoragePermissionHelper.isGranted(context)) {
            task.addLog(LogLevel.WARNING, "未授予存储权限，产物未导出到下载目录")
            return
        }
        val projectName = task.config.projectName.ifBlank { File(task.config.projectDir).name }
        val dir = PathUtils.downloadOutputDir(projectName)
        try {
            dir.mkdirs()
            task.outputFiles.forEach { path ->
                val src = File(path)
                if (src.isFile) src.copyTo(File(dir, src.name), overwrite = true)
            }
            task.addLog(LogLevel.INFO, "产物已导出到: ${dir.absolutePath}")
        } catch (e: Exception) {
            task.addLog(LogLevel.WARNING, "导出产物到下载目录失败: ${e.message}")
        }
    }

    private fun updateTask(taskId: String, block: (CompileTask) -> Unit) {
        _tasks.value = _tasks.value.map { existing ->
            if (existing.id == taskId) {
                block(existing)
                existing
            } else {
                existing
            }
        }
    }

    /**
     * 清空所有编译输出日志（内存 + 持久化存储）。
     */
    fun clearLogs() {
        _liveLogs.value = emptyList()
        appContext?.let { LogStore.saveCompileLogs(it, emptyList()) }
    }
}
