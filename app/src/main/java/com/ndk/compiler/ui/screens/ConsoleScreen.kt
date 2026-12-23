package com.ndk.compiler.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ndk.compiler.data.model.BuildLog
import com.ndk.compiler.data.model.LogLevel
import com.ndk.compiler.ui.MainViewModel

/**
 * 控制台页面。
 *
 * 实时捕获并显示编译器控制台输出日志，
 * 支持按级别过滤、复制日志内容。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConsoleScreen(viewModel: MainViewModel) {
    val logs by viewModel.liveLogs.collectAsState()
    val currentTask by viewModel.currentTask.collectAsState()
    val installLogs by viewModel.installLogs.collectAsState()

    var filterLevel by remember { mutableStateOf<LogLevel?>(null) }
    var showFilterMenu by remember { mutableStateOf(false) }
    var showInstallSection by remember { mutableStateOf(true) }
    var showClearDialog by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // 合并显示：NDK 安装/权限修复日志 + 编译输出日志（始终全部展示）
    val hasInstallLogs = installLogs.isNotEmpty()
    val hasCompileLogs = logs.isNotEmpty()

    // 总条目数（用于滚动定位）
    val totalItems = if (hasInstallLogs && hasCompileLogs)
        installLogs.size + logs.size
    else if (hasInstallLogs) installLogs.size
    else logs.size

    // 仅当用户已在底部附近时才自动跟随滚动（避免打断用户查看历史日志）
    val isAtBottom by remember {
        derivedStateOf {
            val visibleItems = listState.layoutInfo.visibleItemsInfo
            // 列表尚未完成布局时视为在底部，确保首次加载能滚动到最新
            val ti = if (installLogs.isNotEmpty() && logs.isNotEmpty())
                installLogs.size + logs.size
            else if (installLogs.isNotEmpty()) installLogs.size
            else logs.size
            visibleItems.isEmpty() ||
                (listState.firstVisibleItemIndex + visibleItems.size >= ti - 2)
        }
    }

    // 智能自动滚动到底部
    LaunchedEffect(logs.size, installLogs.size) {
        if (isAtBottom && totalItems > 0) {
            listState.animateScrollToItem(totalItems - 1)
        }
    }

    val filteredLogs = remember(logs, filterLevel) {
        if (filterLevel == null) logs
        else logs.filter { it.level == filterLevel }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            buildString {
                                when {
                                    hasInstallLogs && hasCompileLogs -> append("完整日志 (安装+编译)")
                                    hasInstallLogs -> append("NDK 安装日志")
                                    hasCompileLogs -> append("控制台输出")
                                    else -> append("控制台输出")
                                }
                            }
                        )
                        if (hasInstallLogs && !hasCompileLogs) {
                            Text(
                                "符号链接包装修复 / 权限配置",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        } else if (currentTask != null && hasCompileLogs) {
                            Text(
                                currentTask!!.name,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
                },
                actions = {
                    // 折叠/展开安装日志按钮
                    if (hasInstallLogs && hasCompileLogs) {
                        IconButton(onClick = { showInstallSection = !showInstallSection }) {
                            Icon(
                                if (showInstallSection) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = if (showInstallSection) "收起安装日志" else "展开安装日志"
                            )
                        }
                    }
                    // 清空所有日志
                    if (hasInstallLogs || hasCompileLogs) {
                        IconButton(onClick = { showClearDialog = true }) {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = "清空所有日志",
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    // 复制全部
                    IconButton(onClick = {
                        val sb = StringBuilder()
                        if (hasInstallLogs) {
                            sb.appendLine("=== NDK 安装 / 符号链接修复日志 ===")
                            installLogs.forEach { sb.appendLine(it) }
                        }
                        if (hasCompileLogs) {
                            if (sb.isNotEmpty()) sb.appendLine()
                            sb.appendLine("=== 编译器输出 ===")
                            filteredLogs.forEach { log ->
                                sb.append("[${log.level.tag}] ${log.message}\n")
                            }
                        }
                        copyToClipboard(context, sb.toString())
                    }) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "复制全部")
                    }
                    // 过滤（仅对编译日志有效）
                    Box {
                        IconButton(onClick = { showFilterMenu = true }) {
                            Icon(Icons.Filled.FilterList, contentDescription = "过滤")
                        }
                        DropdownMenu(expanded = showFilterMenu, onDismissRequest = { showFilterMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("全部") },
                                onClick = { filterLevel = null; showFilterMenu = false }
                            )
                            LogLevel.entries.forEach { level ->
                                DropdownMenuItem(
                                    text = { Text("${level.tag} - ${level.name}") },
                                    onClick = { filterLevel = level; showFilterMenu = false }
                                )
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        if (!hasInstallLogs && !hasCompileLogs) {
            // 空状态
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Filled.Terminal,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                    )
                    Spacer(Modifier.height(16.dp))
                    Text("暂无输出", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    Text("下载 NDK 或提交编译任务后，日志将在此显示",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .background(MaterialTheme.colorScheme.surface),
                contentPadding = PaddingValues(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                // === 第一部分：NDK 安装 / 符号链接修复日志 ===
                if (hasInstallLogs && (showInstallSection || !hasCompileLogs)) {
                    // 分隔标题
                    item {
                        Text(
                            "━━ NDK 安装 / 符号链接修复 (${installLogs.size} 条) ━━",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                    itemsIndexed(installLogs) { index, line ->
                        InstallLogItem(line = line, onCopy = { copyToClipboard(context, line) })
                    }
                }

                // === 第二部分：编译器输出日志 ===
                if (hasCompileLogs) {
                    if (hasInstallLogs && showInstallSection) {
                        // 分隔标题
                        item {
                            Text(
                                "━━ 编译器输出 (${filteredLogs.size}/${logs.size} 条) ━━",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
                            )
                        }
                    }
                    itemsIndexed(filteredLogs) { index, log ->
                        LogItem(log = log, onCopy = { copyToClipboard(context, log.message) })
                    }
                }
            }
        }
    }

    // 清空日志确认弹窗
    if (showClearDialog) {
        ConfirmDialog(
            title = "清空所有日志",
            message = "确定要清空所有安装日志和编译输出吗？此操作不可撤销。",
            confirmText = "清空",
            dismissText = "取消",
            isDangerous = true,
            onConfirm = {
                viewModel.clearAllLogs()
                showClearDialog = false
            },
            onDismiss = { showClearDialog = false }
        )
    }
}

@Composable
private fun InstallLogItem(line: String, onCopy: () -> Unit) {
    val isError = line.contains("错误", true) || line.contains("Error", true) || line.contains("Failed", true)
    val textColor = if (isError) MaterialTheme.colorScheme.error
    else MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = "INFO",
            color = MaterialTheme.colorScheme.primary,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            modifier = Modifier
                .width(32.dp)
                .padding(top = 2.dp)
        )
        Text(
            text = line,
            color = textColor,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onCopy, modifier = Modifier.size(28.dp)) {
            Icon(
                Icons.Filled.ContentCopy,
                contentDescription = "复制",
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun LogItem(log: BuildLog, onCopy: () -> Unit) {
    val (textColor, bgAlpha) = when (log.level) {
        LogLevel.ERROR -> Pair(MaterialTheme.colorScheme.error, 0.1f)
        LogLevel.WARNING -> Pair(MaterialTheme.colorScheme.tertiary, 0.08f)
        LogLevel.COMMAND -> Pair(MaterialTheme.colorScheme.primary, 0.06f)
        LogLevel.INFO -> Pair(MaterialTheme.colorScheme.onSurface, 0f)
        else -> Pair(MaterialTheme.colorScheme.onSurfaceVariant, 0f)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = bgAlpha),
                RoundedCornerShape(4.dp)
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = log.level.tag,
            color = textColor,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            modifier = Modifier
                .width(32.dp)
                .padding(top = 2.dp)
        )
        Text(
            text = log.message,
            color = textColor,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            modifier = Modifier.weight(1f)
        )
        if (log.level == LogLevel.ERROR || log.level == LogLevel.WARNING) {
            IconButton(onClick = onCopy, modifier = Modifier.size(28.dp)) {
                Icon(
                    Icons.Filled.ContentCopy,
                    contentDescription = "复制",
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 复制文本到剪贴板，并显示 Toast 反馈。
 */
fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("ndk_compiler", text))
    android.widget.Toast.makeText(context, "已复制到剪贴板", android.widget.Toast.LENGTH_SHORT).show()
}
