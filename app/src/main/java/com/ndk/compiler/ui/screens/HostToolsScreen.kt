package com.ndk.compiler.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import com.ndk.compiler.data.model.HostToolsState
import com.ndk.compiler.ui.MainViewModel

/**
 * Host Tools 管理页面。
 *
 * 从 Termux 官方软件源下载预编译 Git / Meson / Python，
 * 解压到应用私有目录，使 CMake 构建过程中可直接调用：
 * - git clone：拉取依赖源码（如 libavif 构建 dav1d）
 * - meson：构建使用 Meson 构建系统的项目
 * - python3：Meson 的运行时依赖
 *
 * 额外工具包功能允许用户按需安装其他 Termux 包（如 make、gawk、pkg-config 等），
 * 以应对不同项目的构建需求。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostToolsScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit
) {
    val hostToolsState by viewModel.hostToolsState.collectAsState()

    var showUninstallDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Host Tools 管理") },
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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 状态卡片
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = when (hostToolsState) {
                        is HostToolsState.Installed -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                        is HostToolsState.Failed -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f)
                        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                    }
                )
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val (icon, color) = when (hostToolsState) {
                            is HostToolsState.Installed -> Icons.Filled.CheckCircle to MaterialTheme.colorScheme.primary
                            is HostToolsState.Downloading -> Icons.Filled.Download to MaterialTheme.colorScheme.tertiary
                            is HostToolsState.Extracting -> Icons.Filled.Archive to MaterialTheme.colorScheme.tertiary
                            is HostToolsState.Configuring -> Icons.Filled.Build to MaterialTheme.colorScheme.tertiary
                            is HostToolsState.Failed -> Icons.Filled.Error to MaterialTheme.colorScheme.error
                            HostToolsState.NotInstalled -> Icons.Filled.CloudDownload to MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(28.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = when (hostToolsState) {
                                is HostToolsState.Installed -> "Host Tools 已安装"
                                is HostToolsState.Downloading -> "下载中..."
                                is HostToolsState.Extracting -> "解压中..."
                                is HostToolsState.Configuring -> "配置中..."
                                is HostToolsState.Failed -> "安装失败"
                                HostToolsState.NotInstalled -> "Host Tools 未安装"
                            },
                            style = MaterialTheme.typography.titleMedium
                        )
                    }

                    when (val s = hostToolsState) {
                        is HostToolsState.Installed -> {
                            Text("安装路径: ${s.prefixDir.absolutePath}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            s.gitPath?.let {
                                Text("git: ${it.absolutePath}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            s.mesonPath?.let {
                                Text("meson: ${it.absolutePath}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            s.pythonPath?.let {
                                Text("python: ${it.absolutePath}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            s.perlPath?.let {
                                Text("perl: ${it.absolutePath}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            Text("架构: ${s.arch}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        is HostToolsState.Downloading -> {
                            val progress = s.progress
                            Text(s.message,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            if (progress >= 0) {
                                LinearProgressIndicator(
                                    progress = { progress / 100f },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text("$progress%", style = MaterialTheme.typography.bodySmall)
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }
                        is HostToolsState.Extracting -> {
                            val progress = s.progress
                            Text(s.message,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            LinearProgressIndicator(
                                progress = { progress / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text("$progress%", style = MaterialTheme.typography.bodySmall)
                        }
                        is HostToolsState.Configuring -> {
                            val progress = s.progress
                            Text(s.message,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            LinearProgressIndicator(
                                progress = { progress / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text("$progress%", style = MaterialTheme.typography.bodySmall)
                        }
                        is HostToolsState.Failed -> {
                            Text("错误: ${s.message}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error)
                        }
                        HostToolsState.NotInstalled -> {
                            Text("需要安装 Host Tools 以启用 git clone 和 meson 构建功能。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            // 工具信息
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
                )
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("默认安装的工具", style = MaterialTheme.typography.titleSmall)
                    InfoRow("来源", "Termux 官方软件源")
                    InfoRow("git", "版本控制 (.deb)")
                    InfoRow("perl", "git submodule + OpenSSL Configure 依赖")
                    InfoRow("python", "meson 运行时 (.deb)")
                    InfoRow("python-pip", "安装 meson (.deb)")
                    InfoRow("meson", "pip install meson")
                }
            }

            // 额外工具包管理（仅在已安装时显示）
            if (hostToolsState is HostToolsState.Installed) {
                AdditionalPackagesSection(viewModel, hostToolsState, hostToolsState as HostToolsState.Installed)
            }

            // 操作按钮
            when (hostToolsState) {
                is HostToolsState.NotInstalled, is HostToolsState.Failed -> {
                    Button(
                        onClick = { viewModel.downloadHostTools() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("下载并安装 Host Tools")
                    }
                }
                is HostToolsState.Downloading,
                is HostToolsState.Extracting,
                is HostToolsState.Configuring -> {
                    Button(
                        onClick = {},
                        enabled = false,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.HourglassEmpty, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("处理中，请稍候...")
                    }
                }
                is HostToolsState.Installed -> {
                    OutlinedButton(
                        onClick = { showUninstallDialog = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.Delete, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("卸载 Host Tools")
                    }
                }
            }

            // 使用说明
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
                )
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("使用说明", style = MaterialTheme.typography.titleSmall)
                    Text("1. 安装后 CMake 构建时可直接 git clone 拉取依赖源码",
                        style = MaterialTheme.typography.bodySmall)
                    Text("2. git submodule 可正常使用（已集成 perl）",
                        style = MaterialTheme.typography.bodySmall)
                    Text("3. meson 用于构建 dav1d 等 Meson 项目（通过 pip 安装）",
                        style = MaterialTheme.typography.bodySmall)
                    Text("4. python3 作为 meson 运行时自动安装",
                        style = MaterialTheme.typography.bodySmall)
                    Text("5. 如需其他工具（make/gawk 等），使用「额外工具包」功能按需安装",
                        style = MaterialTheme.typography.bodySmall)
                    Text("6. 工具安装在应用私有目录，卸载 App 后自动清除",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    // 卸载 Host Tools 确认
    if (showUninstallDialog) {
        ConfirmDialog(
            title = "卸载 Host Tools",
            message = "确定要卸载 Host Tools 吗？git clone 和 meson 构建功能将不可用，已安装的额外工具包也会被清除。",
            confirmText = "卸载",
            isDangerous = true,
            onConfirm = { viewModel.uninstallHostTools() },
            onDismiss = { showUninstallDialog = false }
        )
    }
}

/**
 * 额外工具包管理区域。
 *
 * 提供两种安装方式：
 * 1. 快速安装推荐包（一键安装 make、gawk、pkg-config 等常用工具）
 * 2. 手动输入包名安装（支持任意 Termux 包名）
 *
 * 同时显示已安装的额外包列表。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AdditionalPackagesSection(
    viewModel: MainViewModel,
    hostToolsState: HostToolsState,
    installedState: HostToolsState.Installed
) {
    var customPackageName by remember { mutableStateOf("") }

    val isProcessing = hostToolsState.let {
        it is HostToolsState.Downloading || it is HostToolsState.Extracting || it is HostToolsState.Configuring
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Extension, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("额外工具包", style = MaterialTheme.typography.titleSmall)
            }

            Text(
                "构建不同项目时可能需要额外工具。点击下方按钮快速安装，" +
                "或在输入框中输入 Termux 包名手动安装。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // 推荐包快速安装按钮
            Text("常用工具", style = MaterialTheme.typography.labelMedium)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                for (pkg in viewModel.hostToolsRecommendedPackages) {
                    val isAlreadyInstalled = pkg in installedState.additionalPackages
                    AssistChip(
                        onClick = {
                            if (!isProcessing) {
                                viewModel.installAdditionalPackages(listOf(pkg))
                            }
                        },
                        label = { Text(pkg, style = MaterialTheme.typography.labelSmall) },
                        leadingIcon = {
                            Icon(
                                if (isAlreadyInstalled) Icons.Filled.Check
                                else Icons.Filled.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        enabled = !isProcessing && !isAlreadyInstalled
                    )
                }
            }

            // 手动输入包名
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            Text("自定义包名", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = customPackageName,
                    onValueChange = { customPackageName = it.trim() },
                    label = { Text("Termux 包名") },
                    placeholder = { Text("如: cmake, valgrind...") },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    enabled = !isProcessing
                )
                Button(
                    onClick = {
                        if (customPackageName.isNotBlank()) {
                            viewModel.installAdditionalPackages(listOf(customPackageName))
                            customPackageName = ""
                        }
                    },
                    enabled = !isProcessing && customPackageName.isNotBlank()
                ) {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("安装")
                }
            }

            // 已安装的额外包列表
            if (installedState.additionalPackages.isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text("已安装的额外包", style = MaterialTheme.typography.labelMedium)
                installedState.additionalPackages.forEach { pkg ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.CheckCircle, contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(pkg, style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis)
    }
}
