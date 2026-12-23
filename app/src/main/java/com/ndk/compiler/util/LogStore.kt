package com.ndk.compiler.util

import android.content.Context
import com.ndk.compiler.data.model.BuildLog
import com.ndk.compiler.data.model.LogLevel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 持久化日志存储器。
 *
 * 将编译日志和安装日志持久化到 JSON 文件，
 * 解决退出 App 后重新打开日志丢失的问题。
 *
 * 使用 Android 内置 org.json，无外部依赖。
 * 日志文件存储位置：应用私有 files 目录 /logs/
 * 保留最近 N 条（默认 500），超出后自动裁剪最早的条目。
 */
object LogStore {

    private const val MAX_LOGS = 500
    private const val LOG_DIR_NAME = "logs"
    private const val COMPILE_LOG_FILE = "compile_logs.json"
    private const val INSTALL_LOG_FILE = "install_logs.json"

    // ==================== 编译日志 ====================

    /**
     * 保存编译日志到持久化存储。
     * 调用方传入完整日志列表（含已恢复的历史日志），直接覆盖写入，
     * 自动裁剪至 MAX_LOGS 条防止文件无限增长。
     */
    fun saveCompileLogs(context: Context, logs: List<BuildLog>) {
        try {
            val dir = getOrCreateDir(context) ?: return
            val file = File(dir, COMPILE_LOG_FILE)

            val arr = JSONArray()
            logs.takeLast(MAX_LOGS).forEach { log ->
                arr.put(JSONObject().apply {
                    put("level", log.level.name)
                    put("message", log.message)
                })
            }

            val container = JSONObject().apply {
                put("logs", arr)
                put("lastUpdated", System.currentTimeMillis())
            }

            file.writeText(container.toString())
        } catch (_: Exception) {}
    }

    /**
     * 加载已保存的编译日志，转换为 BuildLog 列表。
     */
    fun loadCompileLogs(context: Context): List<BuildLog> {
        try {
            val dir = File(context.filesDir, LOG_DIR_NAME)
            if (!dir.exists()) return emptyList()
            val file = File(dir, COMPILE_LOG_FILE)
            if (!file.exists() || file.length() == 0L) return emptyList()

            val container = JSONObject(file.readText())
            val arr = container.optJSONArray("logs") ?: return emptyList()
            val result = mutableListOf<BuildLog>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val levelName = obj.optString("level", "INFO")
                val message = obj.optString("message", "")
                val level = try { LogLevel.valueOf(levelName) } catch (_: Exception) { LogLevel.INFO }
                result.add(BuildLog(level = level, message = message))
            }
            return result
        } catch (_: Exception) {
            return emptyList()
        }
    }

    /**
     * 清除编译日志。
     */
    fun clearCompileLogs(context: Context) {
        try {
            File(File(context.filesDir, LOG_DIR_NAME), COMPILE_LOG_FILE).delete()
        } catch (_: Exception) {}
    }

    // ==================== 安装日志 ====================

    /**
     * 保存 NDK 安装/权限修复日志。
     * 调用方传入完整日志列表（含已恢复的历史日志），直接覆盖写入。
     */
    fun saveInstallLogs(context: Context, logs: List<String>) {
        try {
            val dir = getOrCreateDir(context) ?: return
            val file = File(dir, INSTALL_LOG_FILE)

            val arr = JSONArray()
            logs.takeLast(MAX_LOGS).forEach { line ->
                arr.put(JSONObject().apply {
                    put("level", "INFO")
                    put("message", line)
                })
            }

            val container = JSONObject().apply {
                put("logs", arr)
                put("lastUpdated", System.currentTimeMillis())
            }

            file.writeText(container.toString())
        } catch (_: Exception) {}
    }

    /**
     * 加载已保存的安装日志。
     */
    fun loadInstallLogs(context: Context): List<String> {
        try {
            val dir = File(context.filesDir, LOG_DIR_NAME)
            if (!dir.exists()) return emptyList()
            val file = File(dir, INSTALL_LOG_FILE)
            if (!file.exists() || file.length() == 0L) return emptyList()

            val container = JSONObject(file.readText())
            val arr = container.optJSONArray("logs") ?: return emptyList()
            val result = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                result.add(arr.getJSONObject(i).optString("message", ""))
            }
            return result
        } catch (_: Exception) {
            return emptyList()
        }
    }

    /**
     * 清除安装日志。
     */
    fun clearInstallLogs(context: Context) {
        try {
            File(File(context.filesDir, LOG_DIR_NAME), INSTALL_LOG_FILE).delete()
        } catch (_: Exception) {}
    }

    /**
     * 清除全部日志（编译 + 安装）。
     */
    fun clearAll(context: Context) {
        clearCompileLogs(context)
        clearInstallLogs(context)
    }

    // ==================== 内部工具 ====================

    private fun getOrCreateDir(context: Context): File? {
        val dir = File(context.filesDir, LOG_DIR_NAME)
        return if (dir.mkdirs() || dir.exists()) dir else null
    }
}
