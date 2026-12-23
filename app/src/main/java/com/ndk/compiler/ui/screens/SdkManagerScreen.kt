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
import com.ndk.compiler.data.model.SdkState
import com.ndk.compiler.ui.MainViewModel

/**
 * Android SDK 管理页面。
 *
 * 下载 android-sdk-aarch64.tar.xz（约 272MB），包含：
 * - cmake 4.2.1
 * - ninja 1.13.2
 * - build-tools 35.0.0
 * - platform-tools 35.0.2
 *
 * 解压后 cmake/ninja 可用于 CMake 构建方式。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SdkManagerScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit
) {
    val sdkState by viewModel.sdkState.collectAsState()

    var showUninstallDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("SDK 管理") },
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
            // SDK 状态卡片
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = when (sdkState) {
                        is SdkState.Installed -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                        is SdkState.Failed -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f)
                        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                    }
                )
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val (icon, color) = when (sdkState) {
                            is SdkState.Installed -> Icons.Filled.CheckCircle to MaterialTheme.colorScheme.primary
                            is SdkState.Downloading -> Icons.Filled.Download to MaterialTheme.colorScheme.tertiary
                            is SdkState.Extracting -> Icons.Filled.Archive to MaterialTheme.colorScheme.tertiary
                            is SdkState.Failed -> Icons.Filled.Error to MaterialTheme.colorScheme.error
                            SdkState.NotInstalled -> Icons.Filled.CloudDownload to MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(28.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = when (sdkState) {
                                is SdkState.Installed -> "SDK 已安装"
                                is SdkState.Downloading -> "下载中..."
                                is SdkState.Extracting -> "解压中..."
                                is SdkState.Failed -> "安装失败"
                                SdkState.NotInstalled -> "SDK 未安装"
                            },
                            style = MaterialTheme.typography.titleMedium
                        )
                    }

                    when (val s = sdkState) {
                        is SdkState.Installed -> {
                            Text("安装路径: ${s.path.absolutePath}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            s.cmakePath?.let {
                                Text("cmake: ${it.absolutePath}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            s.ninjaPath?.let {
                                Text("ninja: ${it.absolutePath}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                        }
                        is SdkState.Downloading -> {
                            val progress = s.progress
                            val downloadedMB = s.downloadedBytes / (1024 * 1024)
                            val totalMB = if (s.totalBytes > 0) s.totalBytes / (1024 * 1024) else 0
                            Text(
                                if (totalMB > 0) "已下载: ${downloadedMB}MB / ${totalMB}MB"
                                else "已下载: ${downloadedMB}MB",
                                style = MaterialTheme.typography.bodySmall
                            )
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
                        is SdkState.Extracting -> {
                            val progress = s.progress
                            Text("正在解压: ${s.currentFile}",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                            LinearProgressIndicator(
                                progress = { progress / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text("$progress%", style = MaterialTheme.typography.bodySmall)
                        }
                        is SdkState.Failed -> {
                            Text("错误: ${s.message}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error)
                        }
                        SdkState.NotInstalled -> {
                            Text("需要下载 Android SDK 以启用 CMake 构建功能。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            // SDK 包信息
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
                    Text("SDK 包信息", style = MaterialTheme.typography.titleSmall)
                    InfoRow("来源", "lzhiyong/termux-ndk")
                    InfoRow("架构", "aarch64 (arm64-v8a)")
                    InfoRow("大小", "约 291MB (7z 格式)")
                    InfoRow("cmake", "4.2.1")
                    InfoRow("ninja", "1.13.2")
                    InfoRow("build-tools", "35.0.0")
                    InfoRow("platform-tools", "35.0.2")
                    InfoRow("下载地址", "GitHub Releases")
                }
            }

            // 操作按钮
            when (sdkState) {
                is SdkState.NotInstalled, is SdkState.Failed -> {
                    Button(
                        onClick = { viewModel.downloadSdk() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("下载并安装 SDK (约 291MB)")
                    }
                }
                is SdkState.Downloading, is SdkState.Extracting -> {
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
                is SdkState.Installed -> {
                    OutlinedButton(
                        onClick = { showUninstallDialog = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.Delete, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("卸载 SDK")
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
                    Text("1. 下载安装 SDK 后，CMake 构建方式将自动可用",
                        style = MaterialTheme.typography.bodySmall)
                    Text("2. 在编译配置中选择「CMake 构建」",
                        style = MaterialTheme.typography.bodySmall)
                    Text("3. 指定包含 CMakeLists.txt 的项目目录",
                        style = MaterialTheme.typography.bodySmall)
                    Text("4. 点击编译，App 将自动调用 cmake + ninja 构建",
                        style = MaterialTheme.typography.bodySmall)
                    Text("5. SDK 仅支持 arm64 设备（aarch64）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

        }
    }

    // 卸载 SDK 确认
    if (showUninstallDialog) {
        ConfirmDialog(
            title = "卸载 SDK",
            message = "确定要卸载 Android SDK 吗？将释放约 291MB 存储空间，CMake 构建功能将不可用。",
            confirmText = "卸载",
            isDangerous = true,
            onConfirm = { viewModel.uninstallSdk() },
            onDismiss = { showUninstallDialog = false }
        )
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
