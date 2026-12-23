package com.ndk.compiler.ui.screens

import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ndk.compiler.data.model.Abi
import com.ndk.compiler.data.model.OptimizationLevel
import com.ndk.compiler.data.model.HostToolsState
import com.ndk.compiler.data.model.NdkState
import com.ndk.compiler.data.model.SdkState
import com.ndk.compiler.ui.MainViewModel
import com.ndk.compiler.util.PathUtils
import com.ndk.compiler.util.StoragePermissionHelper

/**
 * 设置页面。
 *
 * 管理编辑器偏好、主题、编译默认参数、输出路径等配置。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: MainViewModel,
    onNavigateToNdkManager: () -> Unit,
    onNavigateToSdkManager: () -> Unit = {},
    onNavigateToHostTools: () -> Unit = {}
) {
    val settings by viewModel.settings.collectAsState()
    val s = settings ?: return
    val context = LocalContext.current

    // 工具链安装状态，用于在入口处展示安装情况
    val ndkState by viewModel.ndkState.collectAsState()
    val sdkState by viewModel.sdkState.collectAsState()
    val hostToolsState by viewModel.hostToolsState.collectAsState()

    // 保存操作反馈
    val showToast = rememberToast()

    // 权限状态：每次进入页面 / 从系统设置返回时刷新
    var permissionGranted by remember {
        mutableStateOf(StoragePermissionHelper.isGranted(context))
    }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                permissionGranted = StoragePermissionHelper.isGranted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Android 10 及以下：运行时权限请求
    val runtimePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        permissionGranted = result.values.all { it }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("设置") })
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // ---------- 主题设置 ----------
            item {
                SettingsSection("主题") {
                    SwitchSetting(
                        title = "暗色主题",
                        checked = s.darkTheme,
                        onCheckedChange = { viewModel.updateDarkTheme(it) }
                    )
                    SwitchSetting(
                        title = "动态取色",
                        subtitle = "跟随系统壁纸色彩 (Android 12+)",
                        checked = s.dynamicColor,
                        onCheckedChange = { viewModel.updateDynamicColor(it) }
                    )
                }
            }

            // ---------- 编译默认设置 ----------
            item {
                SettingsSection("编译默认参数") {
                    // 默认 ABI
                    Text("默认目标架构", style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Abi.entries.forEach { abi ->
                            FilterChip(
                                selected = s.defaultAbi == abi,
                                onClick = { viewModel.updateDefaultAbi(abi) },
                                label = { Text(abi.displayName) }
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))

                    // 默认最小 API
                    var minApi by remember(s.defaultMinApi) { mutableStateOf(s.defaultMinApi) }
                    Text("默认最小 API: ${minApi}", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = minApi.toFloat(),
                        onValueChange = { minApi = it.toInt() },
                        onValueChangeFinished = { viewModel.updateDefaultMinApi(minApi) },
                        valueRange = 21f..35f,
                        steps = 13
                    )

                    // 默认优化级别
                    Text("默认优化级别", style = MaterialTheme.typography.bodyMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        OptimizationLevel.entries.forEach { opt ->
                            FilterChip(
                                selected = s.defaultOptimization == opt,
                                onClick = { viewModel.updateDefaultOptimization(opt) },
                                label = { Text(opt.flag) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))

                    // -fPIC 默认
                    SwitchSetting(
                        title = "默认 -fPIC",
                        subtitle = "位置无关代码（动态库必需）",
                        checked = s.defaultFPic,
                        onCheckedChange = { viewModel.updateDefaultFPic(it) }
                    )
                }
            }

            // ---------- 输出路径 ----------
            item {
                SettingsSection("编译产物输出") {
                    var outputDir by remember(s.outputDir) { mutableStateOf(s.outputDir) }
                    Text("输出目录", style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(
                        value = outputDir,
                        onValueChange = { outputDir = it },
                        placeholder = {
                            Text(
                                PathUtils.outputDir.absolutePath,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = { outputDir = PathUtils.outputDir.absolutePath }) {
                            Text("重置为默认")
                        }
                        TextButton(onClick = { viewModel.updateOutputDir(outputDir); showToast("已保存") }) {
                            Text("保存")
                        }
                    }
                    if (s.outputDir.isNotBlank()) {
                        Text(
                            "当前: ${s.outputDir}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // ---------- 存储权限（授权后隐藏） ----------
            if (!permissionGranted) {
                item {
                    SettingsSection("存储权限") {
                        val isManageMode = StoragePermissionHelper.isManageExternalStorageMode()
                        val statusText = if (permissionGranted) "已授权"
                        else if (isManageMode) "未授权"
                        else "未授权"

                        val statusColor = if (permissionGranted)
                            MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.error

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (permissionGranted) Icons.Filled.Lock else Icons.Filled.LockOpen,
                                contentDescription = null,
                                tint = statusColor,
                                modifier = Modifier.size(28.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    if (isManageMode) "所有文件访问权限" else "存储读写权限",
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    "状态: $statusText",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = statusColor
                                )
                            }
                        }

                        Spacer(Modifier.height(4.dp))

                        // 说明
                        Text(
                            if (isManageMode) {
                                "Android 11+ 使用 MANAGE_EXTERNAL_STORAGE。\n" +
                                "授予后可将编译产物输出到外部存储（如 /sdcard/Download）。\n" +
                                "NDK 默认安装在应用私有目录，不依赖此权限。"
                            } else {
                                "Android 10 及以下使用运行时存储权限。\n" +
                                "授予后可将编译产物输出到外部存储。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(Modifier.height(8.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            Button(onClick = {
                                if (isManageMode) {
                                    // Android 11+：跳转系统设置页
                                    StoragePermissionHelper.requestAllFilesAccess(context)
                                } else {
                                    // Android 10 及以下：运行时权限请求
                                    runtimePermissionLauncher.launch(
                                        StoragePermissionHelper.legacyRuntimePermissions()
                                    )
                                }
                            }) {
                                Icon(Icons.Filled.Security, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (isManageMode) "授予所有文件访问权限" else "授予存储权限")
                            }
                        }
                    }
                }
            }
item {
    SettingsSection("GitHub 代理镜像") {
        var proxyUrl by remember(s.githubProxyUrl) {
            mutableStateOf(s.githubProxyUrl)
        }

        OutlinedTextField(
            value = proxyUrl,
            onValueChange = { proxyUrl = it },
            label = { Text("代理地址") },
            placeholder = { Text("https://ghproxy.imciel.com/") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            Button(
                onClick = {
                    viewModel.updateGithubProxyUrl(proxyUrl.trim())
                    showToast("已保存")
                }
            ) {
                Text("确认")
            }
        }

        Spacer(Modifier.height(4.dp))

        Text(
            text = "用于加速 GitHub Release、raw、archive 下载\n默认：https://ghproxy.imciel.com/",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
            item {
                SettingsSection("Host Tools 源") {
                    var repoUrl by remember(s.hostToolsRepoUrl) {
                        mutableStateOf(s.hostToolsRepoUrl)
                    }

                    OutlinedTextField(
                        value = repoUrl,
                        onValueChange = { repoUrl = it },
                        label = { Text("Termux 仓库地址") },
                        placeholder = { Text("https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = { repoUrl = "" }) { Text("恢复官方源") }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                viewModel.updateHostToolsRepoUrl(repoUrl.trim())
                                showToast("已保存")
                            }
                        ) {
                            Text("确认")
                        }
                    }

                    Spacer(Modifier.height(4.dp))

                    Text(
                        text = "Host Tools 的 .deb 包与 Packages 索引下载源。\n" +
                            "默认清华 TUNA 镜像；留空或镜像不可用时自动回退官方源\n" +
                            "https://packages.termux.dev/apt/termux-main",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            // ---------- NDK 管理 ----------
            item {
                SettingsSection("工具链") {
                    ListItem(
                        headlineContent = { Text("NDK 管理") },
                        supportingContent = {
                            val st = ndkState
                            Text(
                                when (st) {
                                    is NdkState.Installed -> "已安装 · ${st.version}"
                                    is NdkState.Downloading -> "下载中 ${st.progress}%"
                                    is NdkState.Extracting -> "解压中 ${st.progress}%"
                                    is NdkState.Failed -> "未安装"
                                    NdkState.NotInstalled -> "未安装"
                                },
                                style = MaterialTheme.typography.bodySmall
                            )
                        },
                        leadingContent = { Icon(Icons.Filled.Download, contentDescription = null) },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    if (ndkState is NdkState.Installed) Icons.Filled.CheckCircle
                                    else Icons.Filled.Error,
                                    contentDescription = null,
                                    tint = if (ndkState is NdkState.Installed) Color(0xFF4CAF50)
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                                Icon(Icons.Filled.ChevronRight, contentDescription = null)
                            }
                        },
                        modifier = Modifier.clickable { onNavigateToNdkManager() }
                    )
                    ListItem(
                        headlineContent = { Text("SDK 管理") },
                        supportingContent = {
                            val st = sdkState
                            Text(
                                when (st) {
                                    is SdkState.Installed -> "已安装"
                                    is SdkState.Downloading -> "下载中 ${st.progress}%"
                                    is SdkState.Extracting -> "解压中 ${st.progress}%"
                                    is SdkState.Failed -> "未安装"
                                    SdkState.NotInstalled -> "未安装"
                                },
                                style = MaterialTheme.typography.bodySmall
                            )
                        },
                        leadingContent = { Icon(Icons.Filled.Archive, contentDescription = null) },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    if (sdkState is SdkState.Installed) Icons.Filled.CheckCircle
                                    else Icons.Filled.Error,
                                    contentDescription = null,
                                    tint = if (sdkState is SdkState.Installed) Color(0xFF4CAF50)
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                                Icon(Icons.Filled.ChevronRight, contentDescription = null)
                            }
                        },
                        modifier = Modifier.clickable { onNavigateToSdkManager() }
                    )
                    ListItem(
                        headlineContent = { Text("Host Tools 管理") },
                        supportingContent = {
                            val st = hostToolsState
                            Text(
                                when (st) {
                                    is HostToolsState.Installed -> "已安装"
                                    is HostToolsState.Downloading -> "下载中 ${st.progress}%"
                                    is HostToolsState.Extracting -> "解压中 ${st.progress}%"
                                    is HostToolsState.Configuring -> "配置中 ${st.progress}%"
                                    is HostToolsState.Failed -> "未安装"
                                    HostToolsState.NotInstalled -> "未安装"
                                },
                                style = MaterialTheme.typography.bodySmall
                            )
                        },
                        leadingContent = { Icon(Icons.Filled.Terminal, contentDescription = null) },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    if (hostToolsState is HostToolsState.Installed) Icons.Filled.CheckCircle
                                    else Icons.Filled.Error,
                                    contentDescription = null,
                                    tint = if (hostToolsState is HostToolsState.Installed) Color(0xFF4CAF50)
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                                Icon(Icons.Filled.ChevronRight, contentDescription = null)
                            }
                        },
                        modifier = Modifier.clickable { onNavigateToHostTools() }
                    )
                }
            }

            // ---------- 关于 ----------
            item {
                SettingsSection("关于") {
                    ListItem(
                        headlineContent = { Text("NDK 编译器") },
                        supportingContent = { Text("版本 1.0.0\nC/C++ → Android .so 本地编译工具") },
                        leadingContent = { Icon(Icons.Filled.Build, contentDescription = null) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            HorizontalDivider()
            content()
        }
    }
}

@Composable
private fun SwitchSetting(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
