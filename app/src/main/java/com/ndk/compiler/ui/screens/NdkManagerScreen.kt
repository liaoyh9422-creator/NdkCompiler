package com.ndk.compiler.ui.screens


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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ndk.compiler.data.model.NdkState
import com.ndk.compiler.data.model.NdkVersion
import com.ndk.compiler.ui.MainViewModel
import com.ndk.compiler.util.PathUtils

/**
 * NDK 管理页面。
 *
 * 管理 Android NDK 的下载、安装与状态检测。
 * 支持自动下载 termux-ndk 到应用私有目录并自动解压。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NdkManagerScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit
) {
    val ndkState by viewModel.ndkState.collectAsState()
    val isDownloading by viewModel.isDownloading.collectAsState()
    val versions = viewModel.availableNdkVersions
    val installedVersions by viewModel.installedNdkVersions.collectAsState()

    var pendingDelete by remember { mutableStateOf<java.io.File?>(null) }
    // 推荐版本，用于失败重试
    val recommendedVersion = versions.firstOrNull { it.isRecommended } ?: versions.firstOrNull()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("NDK 管理") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.refreshNdkState() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "刷新")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 当前安装状态
            item {
                NdkStatusCard(
                    ndkState = ndkState,
                    onRetry = { recommendedVersion?.let { viewModel.downloadNdk(it) } }
                )
            }

            // 修复工具链权限（仅当 NDK 已安装时显示）
            if (ndkState is NdkState.Installed) {
                item {
                    FixToolchainCard(onFix = { viewModel.fixToolchainPermissions() })
                }
            }

            // 已安装的 NDK 版本列表（支持多版本切换）
            if (installedVersions.isNotEmpty()) {
                item {
                    Text(
                        "已安装的 NDK 版本",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                    Text(
                        "点击切换按钮可快速切换到对应版本",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                items(installedVersions, key = { it.ndkPath.absolutePath }) { info ->
                    InstalledNdkCard(
                        info = info,
                        onSwitch = { viewModel.switchNdkVersion(info.ndkPath) },
                        onDelete = { pendingDelete = info.ndkPath }
                    )
                }
            } else {
                item {
                    Text(
                        "尚未安装任何 NDK 版本，请从下方选择版本下载",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                }
            }

            // 下载进度
            if (isDownloading || ndkState is NdkState.Downloading || ndkState is NdkState.Extracting) {
                item {
                    DownloadProgressCard(ndkState = ndkState, onCancel = { viewModel.cancelNdkDownload() })
                }
            }

            // 可下载版本
            item {
                Text(
                    "可下载的 NDK 版本",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 8.dp)
                )
                Text(
                    "点击下载将自动下载并解压到应用私有目录",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            items(versions, key = { it.name }) { version ->
                val isInstalled = installedVersions.any { it.dirName == version.name }
                NdkVersionCard(
                    version = version,
                    isDownloading = isDownloading,
                    isInstalled = isInstalled,
                    onDownload = { viewModel.downloadNdk(version) }
                )
            }

            // 说明
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Info, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("说明", style = MaterialTheme.typography.titleSmall)
                        }
                        Text(
                            "• NDK 下载到应用私有目录，无需存储权限\n" +
                            "• 使用 termux-ndk 构建版本，可在 Android 设备上本地运行\n" +
                            "• 下载后自动解压并设置可执行权限\n" +
                            "• 支持多版本共存，可在已安装版本间快速切换\n" +
                            "• 支持 arm64-v8a 与 armeabi-v7a 架构编译",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    // 删除 NDK 确认
    if (pendingDelete != null) {
        ConfirmDialog(
            title = "删除 NDK",
            message = "确定要删除 NDK「${pendingDelete?.name}」吗？此操作不可撤销，将释放数百MB存储空间。",
            confirmText = "删除",
            isDangerous = true,
            onConfirm = { pendingDelete?.let { viewModel.deleteNdkVersion(it) } },
            onDismiss = { pendingDelete = null }
        )
    }
}

@Composable
private fun NdkStatusCard(ndkState: NdkState, onRetry: (() -> Unit)? = null) {
    val (icon, title, subtitle, color) = when (ndkState) {
        is NdkState.Installed -> Quad(
            Icons.Filled.CheckCircle,
            "NDK 已安装",
            "版本: ${ndkState.version}\n路径: ${ndkState.ndkPath.absolutePath}",
            MaterialTheme.colorScheme.tertiary
        )
        is NdkState.Downloading -> Quad(
            Icons.Filled.Downloading,
            "正在下载",
            "进度: ${ndkState.progress}%",
            MaterialTheme.colorScheme.primary
        )
        is NdkState.Extracting -> Quad(
            Icons.Filled.Unarchive,
            "正在解压",
            "进度: ${ndkState.progress}%",
            MaterialTheme.colorScheme.primary
        )
        is NdkState.Failed -> Quad(
            Icons.Filled.Error,
            "安装失败",
            ndkState.reason,
            MaterialTheme.colorScheme.error
        )
        NdkState.NotInstalled -> Quad(
            Icons.Filled.CloudDownload,
            "NDK 未安装",
            "请从下方选择版本下载",
            MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = color.copy(alpha = 0.1f)
        )
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(40.dp))
                Spacer(Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, color = color)
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            if (ndkState is NdkState.Failed && onRetry != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    Button(onClick = onRetry) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("重试")
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadProgressCard(
    ndkState: NdkState,
    onCancel: () -> Unit
) {
    val progress = when (ndkState) {
        is NdkState.Downloading -> ndkState.progress
        is NdkState.Extracting -> ndkState.progress
        else -> 0
    }
    val totalBytes = (ndkState as? NdkState.Downloading)?.totalBytes ?: -1L
    val receivedBytes = (ndkState as? NdkState.Downloading)?.receivedBytes ?: 0L
    val phase = when (ndkState) {
        is NdkState.Downloading -> "下载中"
        is NdkState.Extracting -> "解压中"
        else -> ""
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.2f)
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("$phase... $progress%", style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = onCancel) {
                    Text("取消")
                }
            }
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier.fillMaxWidth()
            )
            if (totalBytes > 0) {
                Text(
                    "${PathUtils.formatSize(receivedBytes)} / ${PathUtils.formatSize(totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun NdkVersionCard(
    version: NdkVersion,
    isDownloading: Boolean,
    isInstalled: Boolean,
    onDownload: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                if (isInstalled) Icons.Filled.CheckCircle else Icons.Filled.Archive,
                contentDescription = null,
                tint = if (isInstalled) MaterialTheme.colorScheme.tertiary
                else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(32.dp)
            )
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(version.displayName, style = MaterialTheme.typography.titleSmall)
                    if (version.isRecommended) {
                        Spacer(Modifier.width(8.dp))
                        AssistChip(
                            onClick = {},
                            label = { Text("推荐", style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
                Text(
                    version.downloadUrl,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontFamily = FontFamily.Monospace
                )
            }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = onDownload,
                enabled = !isDownloading && !isInstalled
            ) {
                if (isInstalled) {
                    Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("已安装")
                } else {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("下载")
                }
            }
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

/**
 * 已安装 NDK 版本卡片。
 *
 * 显示版本号、路径，并提供"切换到此版本"按钮和删除按钮。
 * 当前激活版本以高亮标识。
 */
@Composable
private fun InstalledNdkCard(
    info: com.ndk.compiler.data.model.InstalledNdkInfo,
    onSwitch: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (info.isActive)
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
            else MaterialTheme.colorScheme.surface
        ),
        border = if (info.isActive) androidx.compose.foundation.BorderStroke(
            2.dp, MaterialTheme.colorScheme.primary
        ) else null
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                if (info.isActive) Icons.Filled.CheckCircle else Icons.Filled.Folder,
                contentDescription = null,
                tint = if (info.isActive) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(32.dp)
            )
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(info.dirName, style = MaterialTheme.typography.titleSmall)
                    if (info.isActive) {
                        Spacer(Modifier.width(8.dp))
                        AssistChip(
                            onClick = {},
                            label = { Text("当前", style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
                Text(
                    "版本: ${info.version}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    info.ndkPath.absolutePath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontFamily = FontFamily.Monospace
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (!info.isActive) {
                    FilledTonalButton(onClick = onSwitch) {
                        Icon(Icons.Filled.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("切换")
                    }
                    Spacer(Modifier.height(4.dp))
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.Filled.Delete,
                        contentDescription = "删除",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

/**
 * 修复工具链权限卡片。
 *
 * 手动触发 [com.ndk.compiler.ndk.toolchain.PermissionHelper]：
 * 将解压后丢失的符号链接（文本包装文件）转换为带 `exec -a` 的 shell 包装脚本，
 * 恢复 argv[0]，并设置可执行权限。修复日志会输出到控制台页面。
 */
@Composable
private fun FixToolchainCard(onFix: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.3f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Filled.Build,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(32.dp)
            )
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("修复工具链符号链接与权限", style = MaterialTheme.typography.titleSmall)
                Text(
                    "将丢失的符号链接还原为 exec -a 包装脚本（恢复 argv[0]），\n" +
                    "支持空文件修复（clang/clang++/ld.lld/ld 等变空时自动重建）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(onClick = onFix) {
                Icon(Icons.Filled.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("修复")
            }
        }
    }
}
