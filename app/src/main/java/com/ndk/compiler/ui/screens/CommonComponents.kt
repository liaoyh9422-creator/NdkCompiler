package com.ndk.compiler.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File

/**
 * 通用确认对话框。
 *
 * 用于危险操作前的二次确认（删除、卸载、清空、取消等），
 * 避免用户误触导致不可恢复的数据丢失。
 *
 * @param title 对话框标题
 * @param message 确认提示信息
 * @param confirmText 确认按钮文案
 * @param dismissText 取消按钮文案
 * @param isDangerous 是否为危险操作（true 时确认按钮使用 error 颜色）
 * @param onConfirm 点击确认回调
 * @param onDismiss 点击取消 / 外部 dismiss 回调
 */
@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmText: String = "确认",
    dismissText: String = "取消",
    isDangerous: Boolean = true,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (isDangerous) {
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        message,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            } else {
                Text(message, style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm()
                    onDismiss()
                },
                colors = if (isDangerous) ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error
                ) else ButtonDefaults.textButtonColors()
            ) {
                Text(confirmText)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(dismissText)
            }
        }
    )
}

/**
 * 格式化耗时为人类可读字符串。
 *
 * - < 1000ms → "123ms"
 * - < 60000ms → "1.2s"
 * - >= 60000ms → "1m 5s"
 */
fun formatDuration(ms: Long): String {
    return when {
        ms < 1000 -> "${ms}ms"
        ms < 60000 -> String.format("%.1fs", ms / 1000.0)
        else -> {
            val minutes = ms / 60000
            val seconds = (ms % 60000) / 1000
            "${minutes}m ${seconds}s"
        }
    }
}

/**
 * 显示 Toast 反馈（用于复制等轻量操作的成功提示）。
 */
@Composable
fun rememberToast(): (String) -> Unit {
    val context = LocalContext.current
    return { message ->
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}

/**
 * 将 OpenDocumentTree 返回的 tree URI 转换为文件系统路径。
 *
 * 常见格式：
 * - primary:MyFolder → /storage/emulated/0/MyFolder
 * - <volume-id>:Path → /storage/<volume-id>/Path
 */
fun treeUriToPath(uri: Uri): String? {
    return try {
        val docId = DocumentsContract.getTreeDocumentId(uri)
        val split = docId.split(":")
        val type = split[0]
        val relativePath = if (split.size > 1) split[1] else ""

        when (type) {
            "primary" -> {
                val basePath = android.os.Environment.getExternalStorageDirectory().absolutePath
                if (relativePath.isEmpty()) basePath else "$basePath/$relativePath"
            }
            else -> {
                // 外置 SD 卡或 USB 存储设备
                val basePath = "/storage/$type"
                if (relativePath.isEmpty()) basePath else "$basePath/$relativePath"
            }
        }
    } catch (e: Exception) {
        null
    }
}

/**
 * 用文件管理器打开指定目录。
 *
 * 不同设备/文件管理器支持的 Intent 形态不同，按候选依次尝试，
 * 每个候选先用 resolveActivity 校验再启动：
 * 1. DocumentsUI document URI + vnd.android.document/directory
 * 2. DocumentsUI tree URI + vnd.android.document/directory
 * 3. FileProvider content URI（directory / resource/folder）
 * 4. file:// URI + resource/folder（第三方文件管理器约定）
 * 5. file:// URI + 通配 MIME（* / *）
 * 6. 系统“下载”页（ACTION_VIEW_DOWNLOADS）
 *
 * @return null 表示已成功发起跳转；否则返回各候选的失败原因摘要
 */
fun openFolderInFileManager(context: Context, dir: File): String? {
    val pm = context.packageManager
    val failures = mutableListOf<String>()

    val docId = try {
        val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
        val rel = dir.absolutePath.removePrefix(base).trimStart('/')
        if (rel.isBlank()) "primary:Download" else "primary:Download/$rel"
    } catch (e: Exception) {
        "primary:Download"
    }

    val candidates = mutableListOf<Pair<String, Intent>>()

    // 1) DocumentsUI document URI
    runCatching {
        val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", docId)
        candidates += "DocumentsUI(document)" to Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }.onFailure { failures += "DocumentsUI(document): ${it.javaClass.simpleName} ${it.message}" }

    // 2) DocumentsUI tree URI
    runCatching {
        val uri = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", docId)
        candidates += "DocumentsUI(tree)" to Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        }
    }.onFailure { failures += "DocumentsUI(tree): ${it.javaClass.simpleName} ${it.message}" }

    // 3) FileProvider content URI
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", dir)
        candidates += "FileProvider(directory)" to Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        }
        candidates += "FileProvider(resource/folder)" to Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "resource/folder")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        }
    }.onFailure { failures += "FileProvider: ${it.javaClass.simpleName} ${it.message}" }

    // 4)/5) file:// URI（部分第三方文件管理器只认这种）
    runCatching {
        val uri = Uri.fromFile(dir)
        candidates += "file(resource/folder)" to Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "resource/folder")
        }
        candidates += "file(*/*)" to Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "*/*")
        }
    }

    // 6) 系统“下载”页
    candidates += "VIEW_DOWNLOADS" to Intent("android.intent.action.VIEW_DOWNLOADS")

    for ((label, intent) in candidates) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolver = intent.resolveActivity(pm)
        if (resolver == null) {
            failures += "$label: 无匹配 Activity"
            continue
        }
        try {
            context.startActivity(intent)
            return null
        } catch (e: Exception) {
            failures += "$label: ${e.javaClass.simpleName} ${e.message}"
        }
    }
    return failures.joinToString("; ")
}
