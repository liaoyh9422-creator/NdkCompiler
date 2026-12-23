package com.ndk.compiler.data.model

/**
 * 编译日志条目级别。
 */
enum class LogLevel(val tag: String) {
    INFO("I"),
    COMMAND("CMD"),
    STDOUT("O"),
    STDERR("E"),
    WARNING("W"),
    ERROR("F")
}

/**
 * 单条编译日志。
 */
data class BuildLog(
    val level: LogLevel,
    val message: String,
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * 编译错误/警告诊断信息。
 *
 * 从编译器输出中解析，用于在诊断界面中快速定位。
 */
data class DiagnosticInfo(
    val severity: DiagnosticSeverity,
    val file: String,
    val line: Int = 0,
    val column: Int = 0,
    val message: String,
    val rawLine: String = ""
) {
    val isLinkable: Boolean
        get() = file.isNotBlank() && line > 0

    val locationString: String
        get() = buildString {
            if (file.isNotBlank()) append(file)
            if (line > 0) {
                append(':').append(line)
                if (column > 0) append(':').append(column)
            }
        }
}

enum class DiagnosticSeverity(val displayName: String) {
    ERROR("错误"),
    WARNING("警告"),
    INFO("提示");
}
