package com.ndk.compiler.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ndk.compiler.data.model.DiagnosticInfo
import com.ndk.compiler.data.model.DiagnosticSeverity
import com.ndk.compiler.ui.MainViewModel

/**
 * 错误诊断页面。
 *
 * 集成式错误诊断界面，按严重级别分类展示编译器输出的
 * 错误与警告信息，支持复制报错内容以便快速定位。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    viewModel: MainViewModel,
    taskId: String,
    onBack: () -> Unit
) {
    val tasks by viewModel.tasks.collectAsState()
    val task = tasks.find { it.id == taskId }
    val context = LocalContext.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("错误诊断") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (task != null && task.diagnostics.isNotEmpty()) {
                        IconButton(onClick = {
                            val text = task.diagnostics.joinToString("\n\n") { diag ->
                                buildString {
                                    append("[${diag.severity.displayName}] ")
                                    if (diag.locationString.isNotBlank()) {
                                        append("${diag.locationString}: ")
                                    }
                                    append(diag.message)
                                }
                            }
                            copyToClipboard(context, text)
                        }) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = "复制全部")
                        }
                    }
                }
            )
        }
    ) { padding ->
        if (task == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Filled.Error,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
                    )
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "任务不存在或已被删除",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("返回")
                    }
                }
            }
            return@Scaffold
        }

        // 同一条诊断可能由多个编译单元重复输出，去重后再展示
        val errors = task.diagnostics.filter { it.severity == DiagnosticSeverity.ERROR }.distinct()
        val warnings = task.diagnostics.filter { it.severity == DiagnosticSeverity.WARNING }.distinct()
        val infos = task.diagnostics.filter { it.severity == DiagnosticSeverity.INFO }.distinct()

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 统计摘要
            item {
                DiagnosticSummary(
                    errorCount = errors.size,
                    warningCount = warnings.size,
                    infoCount = infos.size,
                    isSuccess = task.status == com.ndk.compiler.data.model.TaskStatus.SUCCESS
                )
            }

            if (task.diagnostics.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.3f)
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                Icons.Filled.CheckCircle,
                                contentDescription = null,
                                modifier = Modifier.size(48.dp),
                                tint = MaterialTheme.colorScheme.tertiary
                            )
                            Spacer(Modifier.height(12.dp))
                            Text("没有诊断信息", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "编译过程未产生错误或警告",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // 错误列表
            if (errors.isNotEmpty()) {
                item {
                    SectionHeader("错误 (${errors.size})", MaterialTheme.colorScheme.error)
                }
                itemsIndexed(errors, key = { index, diag -> "${diag.severity.ordinal}-$index" }) { _, diag ->
                    DiagnosticCard(diag, onCopy = { copyToClipboard(context, diag.rawLine) })
                }
            }

            // 警告列表
            if (warnings.isNotEmpty()) {
                item {
                    SectionHeader("警告 (${warnings.size})", MaterialTheme.colorScheme.tertiary)
                }
                itemsIndexed(warnings, key = { index, diag -> "${diag.severity.ordinal}-$index" }) { _, diag ->
                    DiagnosticCard(diag, onCopy = { copyToClipboard(context, diag.rawLine) })
                }
            }

            // 提示列表
            if (infos.isNotEmpty()) {
                item {
                    SectionHeader("提示 (${infos.size})", MaterialTheme.colorScheme.primary)
                }
                itemsIndexed(infos, key = { index, diag -> "${diag.severity.ordinal}-$index" }) { _, diag ->
                    DiagnosticCard(diag, onCopy = { copyToClipboard(context, diag.rawLine) })
                }
            }
        }
    }
}

@Composable
private fun DiagnosticSummary(
    errorCount: Int,
    warningCount: Int,
    infoCount: Int,
    isSuccess: Boolean
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (errorCount > 0)
                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f)
            else MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.3f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            StatItem("错误", errorCount, MaterialTheme.colorScheme.error)
            StatItem("警告", warningCount, MaterialTheme.colorScheme.tertiary)
            StatItem("提示", infoCount, MaterialTheme.colorScheme.primary)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    if (isSuccess) "成功" else "失败",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    if (isSuccess) "✓" else "✗",
                    style = MaterialTheme.typography.headlineMedium,
                    color = if (isSuccess) MaterialTheme.colorScheme.tertiary
                    else MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun StatItem(label: String, count: Int, color: androidx.compose.ui.graphics.Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            count.toString(),
            style = MaterialTheme.typography.headlineMedium,
            color = if (count > 0) color else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        )
    }
}

@Composable
private fun SectionHeader(title: String, color: androidx.compose.ui.graphics.Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(4.dp, 16.dp)
                .background(color, RoundedCornerShape(2.dp))
        )
        Spacer(Modifier.width(8.dp))
        Text(title, style = MaterialTheme.typography.titleSmall, color = color)
    }
}

@Composable
private fun DiagnosticCard(
    diag: DiagnosticInfo,
    onCopy: () -> Unit
) {
    val containerColor = when (diag.severity) {
        DiagnosticSeverity.ERROR -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f)
        DiagnosticSeverity.WARNING -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.3f)
        DiagnosticSeverity.INFO -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
    }
    val iconColor = when (diag.severity) {
        DiagnosticSeverity.ERROR -> MaterialTheme.colorScheme.error
        DiagnosticSeverity.WARNING -> MaterialTheme.colorScheme.tertiary
        DiagnosticSeverity.INFO -> MaterialTheme.colorScheme.primary
    }
    val icon = when (diag.severity) {
        DiagnosticSeverity.ERROR -> Icons.Filled.Error
        DiagnosticSeverity.WARNING -> Icons.Filled.Warning
        DiagnosticSeverity.INFO -> Icons.Filled.Info
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(icon, contentDescription = null, tint = iconColor, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                if (diag.locationString.isNotBlank()) {
                    Text(
                        diag.locationString,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp
                    )
                    Spacer(Modifier.height(2.dp))
                }
                Text(
                    diag.message,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
            }
            IconButton(onClick = onCopy, modifier = Modifier.size(32.dp)) {
                Icon(
                    Icons.Filled.ContentCopy,
                    contentDescription = "复制",
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
