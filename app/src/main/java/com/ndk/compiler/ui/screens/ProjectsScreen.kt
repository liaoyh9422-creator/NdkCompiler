package com.ndk.compiler.ui.screens

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.documentfile.provider.DocumentFile
import com.ndk.compiler.data.model.ProjectInfo
import com.ndk.compiler.ui.MainViewModel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 项目管理页面。
 *
 * 列出 projectsDir 下的全部项目，支持打开、重命名、删除，
 * 以及从模板新建项目、导入第三方项目（压缩包 / 本地目录 / git 仓库）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectsScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
    onNavigateToTemplates: () -> Unit,
    onOpenProject: () -> Unit
) {
    val context = LocalContext.current
    val projects by viewModel.projects.collectAsState()
    val currentProjectDir by viewModel.currentProjectDir.collectAsState()
    val isImporting by viewModel.isImporting.collectAsState()
    var pendingRename by remember { mutableStateOf<ProjectInfo?>(null) }
    var pendingDelete by remember { mutableStateOf<ProjectInfo?>(null) }
    var showImportDialog by remember { mutableStateOf(false) }
    var showGitDialog by remember { mutableStateOf(false) }

    // 压缩包导入：复制到 cache 后交给导入器解压（导入结束由 ViewModel 删除临时文件）
    val archivePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val file = copyUriToCache(context, uri)
            if (file != null) {
                viewModel.importProjectFromArchive(file)
            } else {
                viewModel.showMessage("导入失败: 无法读取所选文件")
            }
        }
    }

    // 目录导入：SAF 目录树转文件系统路径后递归复制
    val directoryPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val path = treeUriToPath(uri)
            if (path != null) {
                viewModel.importProjectFromDirectory(File(path))
            } else {
                viewModel.showMessage("导入失败: 无法解析所选目录路径")
            }
        }
    }

    LaunchedEffect(Unit) { viewModel.refreshProjects() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("项目管理") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { showImportDialog = true }) {
                        Icon(Icons.Filled.Download, contentDescription = "导入项目")
                    }
                    IconButton(onClick = onNavigateToTemplates) {
                        Icon(Icons.Filled.CreateNewFolder, contentDescription = "从模板新建项目")
                    }
                }
            )
        }
    ) { padding ->
        if (projects.isEmpty()) {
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
                    Text("暂无项目", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = onNavigateToTemplates) { Text("从模板新建") }
                        OutlinedButton(onClick = { showImportDialog = true }) { Text("导入项目") }
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(projects, key = { it.path }) { project ->
                    ProjectCard(
                        project = project,
                        isCurrent = project.path == currentProjectDir.absolutePath,
                        onOpen = {
                            viewModel.openProject(project)
                            onOpenProject()
                        },
                        onRename = { pendingRename = project },
                        onDelete = { pendingDelete = project }
                    )
                }
            }
        }
    }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text("导入第三方项目") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ListItem(
                        headlineContent = { Text("压缩包") },
                        supportingContent = { Text("zip / tar.gz / tar.xz / 7z") },
                        leadingContent = { Icon(Icons.Filled.FolderZip, contentDescription = null) },
                        modifier = Modifier.clickable {
                            showImportDialog = false
                            archivePicker.launch(arrayOf("*/*"))
                        }
                    )
                    ListItem(
                        headlineContent = { Text("本地目录") },
                        supportingContent = { Text("选择含 Android.mk / CMakeLists.txt 的目录") },
                        leadingContent = { Icon(Icons.Filled.FolderOpen, contentDescription = null) },
                        modifier = Modifier.clickable {
                            showImportDialog = false
                            directoryPicker.launch(null)
                        }
                    )
                    ListItem(
                        headlineContent = { Text("Git 仓库") },
                        supportingContent = { Text("git clone 到项目目录（需已安装 Host Tools）") },
                        leadingContent = { Icon(Icons.Filled.CloudDownload, contentDescription = null) },
                        modifier = Modifier.clickable {
                            showImportDialog = false
                            showGitDialog = true
                        }
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showImportDialog = false }) { Text("取消") }
            }
        )
    }

    if (showGitDialog) {
        GitImportDialog(
            onDismiss = { showGitDialog = false },
            onConfirm = { url ->
                viewModel.importProjectFromGit(url)
                showGitDialog = false
            }
        )
    }

    if (isImporting) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("正在导入项目") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text("解压 / 复制中，请稍候...")
                }
            },
            confirmButton = {}
        )
    }

    pendingRename?.let { project ->
        RenameProjectDialog(
            project = project,
            onDismiss = { pendingRename = null },
            onConfirm = { newName ->
                viewModel.renameProject(project, newName)
                pendingRename = null
            }
        )
    }

    pendingDelete?.let { project ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除项目") },
            text = {
                Text("将递归删除「${project.name}」及其下 ${project.fileCount} 个文件，不可恢复。")
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteProject(project)
                    pendingDelete = null
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            }
        )
    }
}

/** 把 SAF 选中的文件复制到 cache/import，供压缩包导入使用。 */
private fun copyUriToCache(context: Context, uri: Uri): File? {
    return try {
        val name = DocumentFile.fromSingleUri(context, uri)?.name
            ?: "import_${System.currentTimeMillis()}.zip"
        val dir = File(context.cacheDir, "import").apply { mkdirs() }
        val dest = File(dir, name)
        val input = context.contentResolver.openInputStream(uri) ?: return null
        input.use { i -> dest.outputStream().use { o -> i.copyTo(o) } }
        dest
    } catch (e: Exception) {
        null
    }
}

@Composable
private fun GitImportDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var url by remember { mutableStateOf("") }
    val valid = url.trim().startsWith("http://") ||
        url.trim().startsWith("https://") ||
        url.trim().startsWith("git@")

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("从 Git 仓库导入") },
        text = {
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("仓库地址") },
                placeholder = { Text("https://github.com/user/repo.git") },
                singleLine = true,
                isError = url.isNotBlank() && !valid,
                supportingText = { Text("仅支持 http(s):// 或 git@ 地址，浅克隆（--depth 1）") },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(url.trim()) }, enabled = valid) { Text("克隆") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun ProjectCard(
    project: ProjectInfo,
    isCurrent: Boolean,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    val timeText = remember(project.lastModified) {
        if (project.lastModified > 0) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(project.lastModified))
        } else {
            ""
        }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen),
        colors = CardDefaults.cardColors(
            containerColor = if (isCurrent) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Filled.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        project.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (isCurrent) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "当前",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Text(
                    "${project.fileCount} 个文件 · $timeText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    project.path,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onRename) {
                Icon(Icons.Filled.Edit, contentDescription = "重命名")
            }
            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = "删除",
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun RenameProjectDialog(
    project: ProjectInfo,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var name by remember { mutableStateOf(project.name) }
    val nameRegex = remember { Regex("^\\p{L}[\\p{L}\\p{N}_]*$") }
    val valid = name.isNotBlank() && nameRegex.matches(name.trim())

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("重命名项目") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("项目名称") },
                isError = !valid,
                supportingText = {
                    Text(if (valid) "支持中文等字母、数字、下划线，首字符须为字母" else "名称不合法")
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name.trim()) },
                enabled = valid && name.trim() != project.name
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
