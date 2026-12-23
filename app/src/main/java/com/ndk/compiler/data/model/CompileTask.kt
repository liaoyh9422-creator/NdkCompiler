package com.ndk.compiler.data.model

import java.util.UUID

/**
 * 一次完整的编译任务。
 *
 * 包含输入源文件、编译配置、执行状态、输出产物及日志。
 */
data class CompileTask(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    /** 源文件绝对路径列表 */
    val sourceFiles: List<String>,
    val config: CompileConfig = CompileConfig(),
    var status: TaskStatus = TaskStatus.PENDING,
    /** 编译产物 .so 文件路径列表 */
    val outputFiles: MutableList<String> = mutableListOf(),
    /** 编译日志 */
    val logs: MutableList<BuildLog> = mutableListOf(),
    /** 诊断信息 */
    val diagnostics: MutableList<DiagnosticInfo> = mutableListOf(),
    val createdAt: Long = System.currentTimeMillis(),
    var startedAt: Long = 0,
    var finishedAt: Long = 0,
    var errorMessage: String = ""
) {
    val durationMs: Long
        get() = when {
            startedAt == 0L -> 0
            finishedAt == 0L -> System.currentTimeMillis() - startedAt
            else -> finishedAt - startedAt
        }

    val errorCount: Int
        get() = diagnostics.count { it.severity == DiagnosticSeverity.ERROR }

    val warningCount: Int
        get() = diagnostics.count { it.severity == DiagnosticSeverity.WARNING }

    fun addLog(level: LogLevel, message: String) {
        logs.add(BuildLog(level, message))
    }
}
