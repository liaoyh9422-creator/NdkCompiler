package com.ndk.compiler.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ndk.compiler.data.model.CompileTask
import com.ndk.compiler.data.model.DiagnosticSeverity
import com.ndk.compiler.data.model.TaskStatus
import com.ndk.compiler.data.model.NdkState
import com.ndk.compiler.data.model.SdkState
import com.ndk.compiler.ui.MainViewModel
import com.ndk.compiler.util.PathUtils
import java.io.File

/**
 * 项目详情页（不含代码编辑器）。
 *
 * 负责文件浏览与增删、文件导入、编译配置面板和编译提交。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectDetailScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
    onNavigateToDiagnostics: (String) -> Unit
) {
    val currentProjectDir by viewModel.currentProjectDir.collectAsState()
    val projectRootDir by viewModel.projectRootDir.collectAsState()
    val fileList by viewModel.fileList.collectAsState()
    val config by viewModel.compileConfig.collectAsState()
    val selectedFiles by viewModel.selectedSourceFiles.collectAsState()
    val ndkState by viewModel.ndkState.collectAsState()
    val sdkState by viewModel.sdkState.collectAsState()
    val tasks by viewModel.tasks.collectAsState()
    val currentTask by viewModel.currentTask.collectAsState()
    val compileTask = currentTask ?: tasks.lastOrNull()

    var showConfigPanel by remember { mutableStateOf(false) }
    var showNewFileDialog by remember { mutableStateOf(false) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var showIncludeDialog by remember { mutableStateOf(false) }
    var showLibDialog by remember { mutableStateOf(false) }
    var showStaticLibDialog by remember { mutableStateOf(false) }
    var showJarDialog by remember { mutableStateOf(false) }
    var pendingDeleteFile by remember { mutableStateOf<File?>(null) }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { viewModel.importFile(it) } }

    val canNavigateUp = currentProjectDir != projectRootDir && currentProjectDir.parentFile != null

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            projectRootDir.name.ifBlank { "项目" },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            currentProjectDir.absolutePath,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { showNewFileDialog = true }) {
                        Icon(Icons.Filled.Add, contentDescription = "新建文件")
                    }
                    IconButton(onClick = { showNewFolderDialog = true }) {
                        Icon(Icons.Filled.CreateNewFolder, contentDescription = "新建文件夹")
                    }
                    IconButton(onClick = { importLauncher.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Filled.Upload, contentDescription = "导入文件")
                    }
                }
            )
        },
        bottomBar = {
            Column {
                AnimatedVisibility(
                    visible = showConfigPanel,
                    enter = expandVertically(),
                    exit = shrinkVertically()
                ) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 380.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                    ) {
                        CompileConfigPanel(
                            config = config,
                            selectedFiles = selectedFiles,
                            fileList = fileList,
                            ndkReady = ndkState is NdkState.Installed,
                            sdkReady = sdkState is SdkState.Installed,
                            onConfigChange = { viewModel.updateCompileConfig(it) },
                            onBuildMethodChange = { viewModel.updateBuildMethod(it) },
                            onOutputTypeChange = { viewModel.updateOutputType(it) },
                            onToggleFile = { path -> viewModel.toggleSourceFile(path) },
                            onSelectAll = { viewModel.selectAllSourceFiles() },
                            onClearSelection = { viewModel.clearSelectedSourceFiles() },
                            onCompile = { viewModel.submitCompile() },
                            onConfigureIncludes = { showIncludeDialog = true },
                            onConfigureLibs = { showLibDialog = true },
                            onConfigureStaticLibs = { showStaticLibDialog = true },
                            onConfigureJars = { showJarDialog = true },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                compileTask?.let { task ->
                    CompileStatusBar(
                        task = task,
                        projectName = projectRootDir.name,
                        onCancel = { viewModel.cancelTask(task.id) },
                        onDiagnostics = { onNavigateToDiagnostics(task.id) }
                    )
                }
                Surface(tonalElevation = 3.dp) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = { showConfigPanel = !showConfigPanel },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                if (showConfigPanel) Icons.Filled.KeyboardArrowDown
                                else Icons.Filled.KeyboardArrowUp,
                                contentDescription = null
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("编译配置")
                        }
                        Button(
                            onClick = { viewModel.submitCompile() },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                Icons.Filled.Build,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("编译")
                        }
                    }
                }
            }
        }
    ) { padding ->
        if (fileList.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Filled.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                    )
                    Spacer(Modifier.height(16.dp))
                    Text("目录为空", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { importLauncher.launch(arrayOf("*/*")) }) {
                        Text("导入文件")
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                if (canNavigateUp) {
                    item {
                        ListItem(
                            headlineContent = { Text("..") },
                            leadingContent = {
                                Icon(Icons.Filled.ArrowUpward, contentDescription = null)
                            },
                            modifier = Modifier.clickable {
                                currentProjectDir.parentFile?.let { viewModel.setProjectDir(it) }
                            }
                        )
                    }
                }
                items(fileList, key = { it.absolutePath }) { file ->
                    val isDir = file.isDirectory
                    val isSelected = !isDir && file.absolutePath in selectedFiles
                    ListItem(
                        headlineContent = {
                            Text(
                                file.name,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        leadingContent = {
                            Icon(
                                when {
                                    isDir -> Icons.Filled.Folder
                                    isSelected -> Icons.Filled.CheckCircle
                                    else -> Icons.Filled.Description
                                },
                                contentDescription = null,
                                tint = when {
                                    isDir -> MaterialTheme.colorScheme.tertiary
                                    isSelected -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        },
                        trailingContent = {
                            IconButton(
                                onClick = { pendingDeleteFile = file },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = "删除",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        },
                        modifier = Modifier.clickable {
                            if (isDir) {
                                viewModel.setProjectDir(file)
                            } else {
                                viewModel.toggleSourceFile(file.absolutePath)
                            }
                        }
                    )
                }
            }
        }
    }

    if (showNewFileDialog) {
        NewFileDialog(
            onDismiss = { showNewFileDialog = false },
            onConfirm = { name, lang ->
                viewModel.createNewFile(name, lang)
                showNewFileDialog = false
            }
        )
    }

    if (showNewFolderDialog) {
        NewFolderDialog(
            onDismiss = { showNewFolderDialog = false },
            onConfirm = { name ->
                viewModel.createFolder(name)
                showNewFolderDialog = false
            }
        )
    }

    if (showIncludeDialog) {
        IncludePathDialog(
            currentPaths = config.includePaths,
            onDismiss = { showIncludeDialog = false },
            onConfirm = { paths ->
                viewModel.updateIncludePaths(paths)
                showIncludeDialog = false
            }
        )
    }

    if (showLibDialog) {
        LibraryConfigDialog(
            libraryPaths = config.libraryPaths,
            linkLibraries = config.linkLibraries,
            onDismiss = { showLibDialog = false },
            onConfirm = { libPaths, libs ->
                viewModel.updateLibraryConfig(libPaths, libs)
                showLibDialog = false
            }
        )
    }

    if (showStaticLibDialog) {
        StaticLibraryDialog(
            staticLibs = config.staticLibraries,
            onDismiss = { showStaticLibDialog = false },
            onConfirm = { libs ->
                viewModel.updateStaticLibraries(libs)
                showStaticLibDialog = false
            }
        )
    }

    if (showJarDialog) {
        JarLibraryDialog(
            jarLibs = config.jarLibraries,
            onDismiss = { showJarDialog = false },
            onConfirm = { libs ->
                viewModel.updateJarLibraries(libs)
                showJarDialog = false
            }
        )
    }

    pendingDeleteFile?.let { file ->
        ConfirmDialog(
            title = if (file.isDirectory) "删除文件夹" else "删除文件",
            message = if (file.isDirectory) {
                "将递归删除文件夹「${file.name}」及其中所有内容，不可恢复。"
            } else {
                "将删除文件「${file.name}」，不可恢复。"
            },
            onConfirm = {
                viewModel.deleteFile(file)
                pendingDeleteFile = null
            },
            onDismiss = { pendingDeleteFile = null }
        )
    }
}

/**
 * 编译状态条：编译中 / 成功 / 失败 / 已取消，带诊断入口与产物/错误摘要。
 */
@Composable
private fun CompileStatusBar(
    task: CompileTask,
    projectName: String,
    onCancel: () -> Unit,
    onDiagnostics: () -> Unit
) {
    val context = LocalContext.current
    val toast = rememberToast()
    var fallbackPath by remember { mutableStateOf<String?>(null) }
    // 任务所属项目名（切换项目后状态条仍显示该任务的导出目录）
    val exportProjectName = task.config.projectName.ifBlank { projectName }
    val running = task.status == TaskStatus.COMPILING
    val queued = task.status == TaskStatus.QUEUED || task.status == TaskStatus.PENDING
    val errorCount = task.diagnostics.count { it.severity == DiagnosticSeverity.ERROR }
    val warningCount = task.diagnostics.count { it.severity == DiagnosticSeverity.WARNING }

    Surface(
        color = when (task.status) {
            TaskStatus.FAILED -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f)
            TaskStatus.SUCCESS -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.3f)
            else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
        },
        tonalElevation = 2.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    running -> CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp
                    )
                    task.status == TaskStatus.SUCCESS -> Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(16.dp)
                    )
                    task.status == TaskStatus.FAILED -> Icon(
                        Icons.Filled.Error,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    else -> Icon(
                        Icons.Filled.Cancel,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = buildString {
                        when {
                            running -> append("编译中")
                            queued -> append("排队中")
                            task.status == TaskStatus.SUCCESS -> append("编译成功")
                            task.status == TaskStatus.FAILED -> append("编译失败")
                            else -> append("已取消")
                        }
                        if (!running && !queued && task.durationMs > 0) {
                            append(" · 耗时 ").append(formatDuration(task.durationMs))
                        }
                        if (errorCount > 0) append(" · ").append(errorCount).append(" 错误")
                        if (warningCount > 0) append(" · ").append(warningCount).append(" 警告")
                    },
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (queued) {
                    TextButton(
                        onClick = onCancel,
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) { Text("取消") }
                }
                if (!running && !queued && task.diagnostics.isNotEmpty()) {
                    TextButton(
                        onClick = onDiagnostics,
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) { Text("查看诊断") }
                }
            }

            if (task.status == TaskStatus.SUCCESS && task.outputFiles.isNotEmpty()) {
                Text(
                    "产物: " + task.outputFiles.joinToString(", ") { it.substringAfterLast('/') },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (task.status == TaskStatus.SUCCESS) {
                val exportDir = PathUtils.downloadOutputDir(exportProjectName)
                if (exportDir.isDirectory) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val error = openFolderInFileManager(context, exportDir)
                                if (error != null) {
                                    android.util.Log.w("ProjectDetail", "打开导出目录失败: $error")
                                    fallbackPath = exportDir.absolutePath
                                }
                            },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Filled.FolderOpen,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            "已导出到 下载/NdkCompiler/$exportProjectName，点击打开",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            if (task.status == TaskStatus.FAILED && task.errorMessage.isNotBlank()) {
                Text(
                    task.errorMessage.lineSequence().first(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }

    fallbackPath?.let { path ->
        AlertDialog(
            onDismissRequest = { fallbackPath = null },
            title = { Text("无法打开文件管理器") },
            text = {
                Text("产物已导出到：\n$path\n\n可复制路径后到文件管理器中打开。")
            },
            confirmButton = {
                TextButton(onClick = {
                    copyToClipboard(context, path)
                    toast("路径已复制")
                    fallbackPath = null
                }) { Text("复制路径") }
            },
            dismissButton = {
                TextButton(onClick = { fallbackPath = null }) { Text("关闭") }
            }
        )
    }
}
