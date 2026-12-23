package com.ndk.compiler.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ndk.compiler.data.model.Abi
import com.ndk.compiler.data.model.BuildMethod
import com.ndk.compiler.data.model.CStandard
import com.ndk.compiler.data.model.CompileConfig
import com.ndk.compiler.data.model.CppStandard
import com.ndk.compiler.data.model.CppStl
import com.ndk.compiler.data.model.OptimizationLevel
import com.ndk.compiler.data.model.OutputType
import com.ndk.compiler.data.model.Sanitizer
import com.ndk.compiler.data.model.SourceLanguage
import com.ndk.compiler.data.model.WarningLevel
import java.io.File

// ==================== 可复用组件 ====================

/**
 * 配置分区卡片：带图标标题的视觉容器，让每种构建方式的配置区域有明确边界。
 */
@Composable
private fun SectionCard(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(6.dp))
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            }
            content()
        }
    }
}

/**
 * 带标签和占位符的文本输入框，减少重复模板代码。
 */
@Composable
private fun ConfigTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String = "",
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = if (placeholder.isNotBlank()) { { Text(placeholder) } } else null,
        singleLine = true,
        modifier = modifier.fillMaxWidth()
    )
}

/**
 * 带勾选图标的开关芯片。
 */
@Composable
private fun ToggleChip(
    label: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    AssistChip(
        onClick = onClick,
        label = { Text(label) },
        leadingIcon = {
            Icon(
                if (checked) Icons.Filled.Check else Icons.Filled.Close,
                contentDescription = null, modifier = Modifier.size(16.dp)
            )
        },
        modifier = modifier
    )
}

/**
 * 编译配置面板。
 *
 * 根据选择的构建方式展示差异化的配置界面：
 * - CLANG：输出类型、源文件选择、编译开关、链接控制
 * - CMake：构建目录、CMake 参数
 * - Autotools：configure/make 参数、链接控制
 * - Meson：meson 参数、构建目标
 * - Makefile：make 参数、目标
 * - Java/JNI：Java 专属配置
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CompileConfigPanel(
    config: CompileConfig,
    selectedFiles: Set<String>,
    fileList: List<File>,
    ndkReady: Boolean,
    sdkReady: Boolean,
    onConfigChange: (CompileConfig) -> Unit,
    onBuildMethodChange: (BuildMethod) -> Unit,
    onOutputTypeChange: (OutputType) -> Unit,
    onToggleFile: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onCompile: () -> Unit,
    onConfigureIncludes: () -> Unit,
    onConfigureLibs: () -> Unit,
    onConfigureStaticLibs: () -> Unit,
    onConfigureJars: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showSourceSelector by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // ==================== 构建方式选择 ====================
        Text("构建方式", style = MaterialTheme.typography.titleSmall)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            BuildMethod.entries.forEach { method ->
                FilterChip(
                    selected = config.buildMethod == method,
                    onClick = { onBuildMethodChange(method) },
                    label = { Text(method.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                )
            }
        }
        Text(
            config.buildMethod.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // ==================== ABI + API 等级（C/C++ 通用） ====================
        if (config.buildMethod != BuildMethod.JAVAC) {
            SectionCard(title = "目标架构", icon = Icons.Filled.Memory) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Abi.entries.forEach { abi ->
                        FilterChip(
                            selected = config.abi == abi,
                            onClick = { onConfigChange(config.copy(abi = abi)) },
                            label = { Text(abi.displayName) }
                        )
                    }
                }
                Text(
                    "最小 API 等级: ${config.minApi} (Android ${apiToVersion(config.minApi)})",
                    style = MaterialTheme.typography.bodySmall
                )
                Slider(
                    value = config.minApi.toFloat(),
                    onValueChange = { onConfigChange(config.copy(minApi = it.toInt())) },
                    valueRange = 21f..35f,
                    steps = 13,
                    modifier = Modifier.fillMaxWidth()
                )
                if (config.buildMethod == BuildMethod.NDK_BUILD) {
                    Text(
                        "注：此处选择的 ABI 和 API 等级会通过命令行覆盖 Application.mk 中的 APP_ABI 和 APP_PLATFORM",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // ==================== 编译选项（按构建方式过滤适用项） ====================
        if (config.buildMethod !in setOf(BuildMethod.JAVAC, BuildMethod.JNI)) {
            // C/C++ 编译相关构建方式（CLANG / CMake / ndk-build / Autotools / Perl / Meson / Make）
            val cppBuildMethods = setOf(
                BuildMethod.CLANG, BuildMethod.CMAKE, BuildMethod.NDK_BUILD,
                BuildMethod.AUTOTOOLS, BuildMethod.PERL_CONFIGURE,
                BuildMethod.MESON, BuildMethod.MAKE
            )
            // 项目级构建偏好（C/C++ 标准 / 警告 / Sanitizer）仅对 CLANG 直接编译生效；
            // 其余构建方式交由项目自身的构建文件（CMakeLists.txt / Android.mk / meson.build / Makefile）决定。
            // ndk-build 连 STL 也由 Application.mk 决定，故不显示此卡片。
            if (config.buildMethod in cppBuildMethods && config.buildMethod != BuildMethod.NDK_BUILD) {
                SectionCard(title = "编译选项", icon = Icons.Filled.Tune) {
                    // C/C++ 标准、警告级别、Sanitizer 仅 CLANG 直接编译时注入，其余构建方式不注入
                    if (config.buildMethod == BuildMethod.CLANG) {
                        // C 标准
                        Text("C 语言标准", style = MaterialTheme.typography.bodySmall)
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            CStandard.entries.forEach { std ->
                                FilterChip(
                                    selected = config.cStandard == std,
                                    onClick = { onConfigChange(config.copy(cStandard = std)) },
                                    label = { Text(std.displayName, maxLines = 1) }
                                )
                            }
                        }

                        // C++ 标准
                        Text("C++ 标准", style = MaterialTheme.typography.bodySmall)
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            CppStandard.entries.forEach { std ->
                                FilterChip(
                                    selected = config.cppStandard == std,
                                    onClick = { onConfigChange(config.copy(cppStandard = std)) },
                                    label = { Text(std.displayName, maxLines = 1) }
                                )
                            }
                        }

                        // 警告级别
                        Text("警告级别", style = MaterialTheme.typography.bodySmall)
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            WarningLevel.entries.forEach { level ->
                                FilterChip(
                                    selected = config.warningLevel == level,
                                    onClick = { onConfigChange(config.copy(warningLevel = level)) },
                                    label = { Text(level.displayName, maxLines = 1) }
                                )
                            }
                        }

                        // Sanitizer
                        Text("Sanitizer（运行时检测）", style = MaterialTheme.typography.bodySmall)
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Sanitizer.entries.forEach { san ->
                                FilterChip(
                                    selected = config.sanitizer == san,
                                    onClick = { onConfigChange(config.copy(sanitizer = san)) },
                                    label = { Text(san.displayName, maxLines = 1) }
                                )
                            }
                        }
                    }

                    // C++ STL：libc++ 是 Android 交叉编译必需的基础设施。
                    // CLANG / CMake / Autotools / Perl / Meson / Make 均注入，ndk-build 由 Application.mk 决定。
                    Text("C++ STL", style = MaterialTheme.typography.bodySmall)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        CppStl.entries.forEach { stl ->
                            FilterChip(
                                selected = config.cppStl == stl,
                                onClick = { onConfigChange(config.copy(cppStl = stl)) },
                                label = { Text(stl.displayName, maxLines = 1) }
                            )
                        }
                    }

                    // 预编译头：仅 CLANG 方式有完整实现（preparePch），
                    // 其他构建方式的 PCH 由各自构建系统本身管理，此处不暴露
                    if (config.buildMethod == BuildMethod.CLANG) {
                        ConfigTextField(
                            value = config.pchHeader,
                            onValueChange = { onConfigChange(config.copy(pchHeader = it)) },
                            label = "预编译头文件路径（可选）",
                            placeholder = "留空=不使用 PCH"
                        )
                    }
                }
            }
        }

        // ==================== NDK_BUILD 专属配置 ====================
        if (config.buildMethod == BuildMethod.NDK_BUILD) {
            SectionCard(title = "ndk-build 构建配置", icon = Icons.Filled.Build) {
                ConfigTextField(
                    value = config.ndkBuildFileDir,
                    onValueChange = { onConfigChange(config.copy(ndkBuildFileDir = it)) },
                    label = "构建文件目录（含 jni/Android.mk）",
                    placeholder = "留空则使用项目目录"
                )
                ConfigTextField(
                    value = config.ndkBuildArguments,
                    onValueChange = { onConfigChange(config.copy(ndkBuildArguments = it)) },
                    label = "ndk-build 额外参数",
                    placeholder = "NDK_DEBUG=1 NDK_TOOLCHAIN_VERSION=clang"
                )
                Text(
                    "ndk-build 构建：运行 ndk-build NDK_PROJECT_PATH=...\n" +
                    "ABI 和 API 等级通过命令行参数注入，覆盖 Application.mk。\n" +
                    "APP_STL 不自动传，由 Application.mk 中的 APP_STL 决定。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                BuildCleanToggle(config, onConfigChange)
            }
        }

        // ==================== CLANG 专属配置 ====================
        if (config.buildMethod == BuildMethod.CLANG) {
            // --- 输出类型 ---
            SectionCard(title = "输出类型", icon = Icons.Filled.Output) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutputType.CLANG_OUTPUTS.forEach { type ->
                        FilterChip(
                            selected = config.outputType == type,
                            onClick = { onOutputTypeChange(type) },
                            label = { Text(type.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Text(
                    config.outputType.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // --- 源文件选择 ---
            SectionCard(title = "源文件 (${selectedFiles.size})", icon = Icons.Filled.Code) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = { showSourceSelector = !showSourceSelector }) {
                        Text(if (showSourceSelector) "收起" else "展开选择")
                    }
                }
                if (showSourceSelector) {
                    val sourceFileList = fileList.filter { it.isFile }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        sourceFileList.forEach { file ->
                            val isSelected = file.absolutePath in selectedFiles
                            FilterChip(
                                selected = isSelected,
                                onClick = { onToggleFile(file.absolutePath) },
                                label = { Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.padding(horizontal = 2.dp)
                            )
                        }
                    }
                    if (sourceFileList.size > 8) {
                        Text(
                            "…共 ${sourceFileList.size} 个文件",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = onSelectAll) { Text("全选") }
                        TextButton(onClick = onClearSelection) { Text("清除") }
                    }
                }
            }

            // --- 编译选项 ---
            SectionCard(title = "编译选项", icon = Icons.Filled.Tune) {
                // 优化级别 & 源码语言
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("优化级别", style = MaterialTheme.typography.labelMedium)
                        var optExpanded by remember { mutableStateOf(false) }
                        ExposedDropdownMenuBox(
                            expanded = optExpanded,
                            onExpandedChange = { optExpanded = it }
                        ) {
                            OutlinedTextField(
                                value = config.optimization.displayName,
                                onValueChange = {},
                                readOnly = true,
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(optExpanded) },
                                modifier = Modifier.fillMaxWidth().menuAnchor()
                            )
                            ExposedDropdownMenu(
                                expanded = optExpanded,
                                onDismissRequest = { optExpanded = false }
                            ) {
                                OptimizationLevel.entries.forEach { opt ->
                                    DropdownMenuItem(
                                        text = { Text(opt.displayName) },
                                        onClick = {
                                            onConfigChange(config.copy(optimization = opt))
                                            optExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text("源码语言", style = MaterialTheme.typography.labelMedium)
                        Row {
                            FilterChip(
                                selected = config.language == SourceLanguage.C,
                                onClick = { onConfigChange(config.copy(language = SourceLanguage.C)) },
                                label = { Text("C") }
                            )
                            Spacer(Modifier.width(4.dp))
                            FilterChip(
                                selected = config.language == SourceLanguage.CPP,
                                onClick = { onConfigChange(config.copy(language = SourceLanguage.CPP)) },
                                label = { Text("C++") }
                            )
                        }
                    }
                }
                // 开关
                if (config.outputType != OutputType.STATIC_LIBRARY) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ToggleChip("-fPIC", config.fPIC) { onConfigChange(config.copy(fPIC = !config.fPIC)) }
                        if (config.outputType == OutputType.SHARED_LIBRARY) {
                            ToggleChip("-shared", config.shared) { onConfigChange(config.copy(shared = !config.shared)) }
                        }
                        ToggleChip("-g (调试)", config.debugSymbols) { onConfigChange(config.copy(debugSymbols = !config.debugSymbols)) }
                    }
                }
                ConfigTextField(config.outputName, { onConfigChange(config.copy(outputName = it)) }, "输出文件名", "libnative.so")
                ConfigTextField(config.extraFlags, { onConfigChange(config.copy(extraFlags = it)) }, "额外编译参数", "-DDEBUG -Wall")
            }

            // --- 头文件与库依赖 ---
            SectionCard(title = "头文件与库依赖", icon = Icons.Filled.Folder) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = onConfigureIncludes, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("头文件路径 (${config.includePaths.size})")
                    }
                    OutlinedButton(onClick = onConfigureLibs, modifier = Modifier.weight(1f)) {
                        Icon(Icons.AutoMirrored.Filled.LibraryBooks, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("库依赖 (${config.linkLibraries.size})")
                    }
                }
                OutlinedButton(onClick = onConfigureStaticLibs, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Archive, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("静态库链接 (.a) (${config.staticLibraries.size})")
                }
            }

            // --- 依赖管理与增量构建 ---
            SectionCard(title = "依赖管理与增量构建", icon = Icons.Filled.Extension) {
                // pkg-config 包名输入
                ConfigTextField(
                    config.pkgConfigPackages.joinToString(" "),
                    { value ->
                        val packages = value.split(Regex("\\s+")).filter { it.isNotBlank() }
                        onConfigChange(config.copy(pkgConfigPackages = packages))
                    },
                    "pkg-config 包名 (空格分隔)",
                    "libcurl openssl zlib"
                )
                Text(
                    "输入 pkg-config 包名，自动解析头文件路径和链接库。\n" +
                    "需要安装 Host Tools 中的 pkg-config。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                // 链接时依赖解析开关
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = config.enableLinkDependencyResolution,
                        onClick = { onConfigChange(config.copy(enableLinkDependencyResolution = !config.enableLinkDependencyResolution)) },
                        label = { Text("链接依赖解析") }
                    )
                    FilterChip(
                        selected = config.enableIncrementalBuild,
                        onClick = { onConfigChange(config.copy(enableIncrementalBuild = !config.enableIncrementalBuild)) },
                        label = { Text("增量构建") }
                    )
                }
                Text(
                    "链接依赖解析：自动读取 .so 的 DT_NEEDED，发现传递依赖并添加 -l 链接。\n" +
                    "增量构建：仅编译变更的源文件，复用缓存的 .o，加速重复构建。\n" +
                    "两个功能仅对 Clang 直接编译方式生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // --- 链接控制 ---
            LinkControlSection(config, onConfigChange, BuildMethod.CLANG)
        }

        // ==================== CMake 专属配置 ====================
        if (config.buildMethod == BuildMethod.CMAKE) {
            SectionCard(title = "CMake 构建配置", icon = Icons.Filled.Build) {
                ConfigTextField(config.buildFileDir, { onConfigChange(config.copy(buildFileDir = it)) }, "构建文件目录 (含 CMakeLists.txt)", "留空则使用项目目录")
                ConfigTextField(config.cmakeArguments, { onConfigChange(config.copy(cmakeArguments = it)) }, "CMake 额外参数 (-D)", "-DBUILD_SHARED_LIBS=ON")
                Text(
                    "CMake 构建：运行 cmake -G Ninja + ninja。\n" +
                    "ABI 和 API 等级通过 CMake 工具链文件自动注入。\n" +
                    "需要安装 SDK 获取 ninja。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                BuildCleanToggle(config, onConfigChange)
            }
        }

        // ==================== Autotools 专属配置 ====================
        if (config.buildMethod == BuildMethod.AUTOTOOLS) {
            SectionCard(title = "Autotools 构建配置", icon = Icons.Filled.Settings) {
                ConfigTextField(config.buildFileDir, { onConfigChange(config.copy(buildFileDir = it)) }, "源码目录 (含 configure 或 configure.ac)", "留空则使用项目目录")
                ConfigTextField(config.configureArguments, { onConfigChange(config.copy(configureArguments = it)) }, "configure 额外参数", "--enable-shared --disable-static")
                ConfigTextField(config.makeArguments, { onConfigChange(config.copy(makeArguments = it)) }, "make 额外参数", "-j4 V=1")
                ConfigTextField(config.makeTarget, { onConfigChange(config.copy(makeTarget = it)) }, "make 目标", "留空=默认, install=安装")
                Text(
                    "运行 ./configure --host=${config.abi.triple} && make\n" +
                    "支持 zlib/libcurl/libpng 等经典 C 库。\n" +
                    "需要 Host Tools 中的 make/autoconf/automake/libtool。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // 额外编译参数 & 链接控制（优化级别交由项目 configure/Makefile 决定）
            SectionCard(title = "额外编译参数", icon = Icons.Filled.Tune) {
                ConfigTextField(config.extraFlags, { onConfigChange(config.copy(extraFlags = it)) }, "额外 CFLAGS/CXXFLAGS", "-DDEBUG -Wall")
            }
            LinkControlSection(config, onConfigChange, BuildMethod.AUTOTOOLS)
        }

        // ==================== Perl Configure 专属配置 ====================
        if (config.buildMethod == BuildMethod.PERL_CONFIGURE) {
            SectionCard(title = "Perl Configure 构建配置", icon = Icons.Filled.Settings) {
                ConfigTextField(config.buildFileDir, { onConfigChange(config.copy(buildFileDir = it)) }, "源码目录 (含 Configure)", "留空则使用项目目录")
                val autoTarget = if (config.perlConfigureTarget.isBlank()) {
                    when (config.abi) {
                        com.ndk.compiler.data.model.Abi.ARM64_V8A -> "android-arm64"
                        com.ndk.compiler.data.model.Abi.ARMEABI_V7A -> "android-arm"
                    }
                } else config.perlConfigureTarget
                ConfigTextField(config.perlConfigureTarget, { onConfigChange(config.copy(perlConfigureTarget = it)) }, "Configure 目标 (留空自动推断)", "当前: $autoTarget")
                ConfigTextField(config.configureArguments, { onConfigChange(config.copy(configureArguments = it)) }, "Configure 额外参数", "no-tests no-shared")
                ConfigTextField(config.makeArguments, { onConfigChange(config.copy(makeArguments = it)) }, "make 额外参数", "-j4")
                ConfigTextField(config.makeTarget, { onConfigChange(config.copy(makeTarget = it)) }, "make 目标", "留空=默认(构建+install)")
                Text(
                    "运行 perl Configure $autoTarget --prefix=... && make && make install\n" +
                    "通用设计：支持所有基于 Perl Configure 脚本的项目。\n" +
                    "自动注入交叉编译环境 (CC/CXX/AR/ANDROID_NDK_ROOT)。\n" +
                    "需要 Host Tools 中的 perl 和 make。\n" +
                    "项目专属参数请在 Configure 额外参数中填写（如 -D__ANDROID_API__=24 / no-shared 等）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // 额外编译参数 & 链接控制（优化级别交由项目 Configure/Makefile 决定）
            SectionCard(title = "额外编译参数", icon = Icons.Filled.Tune) {
                ConfigTextField(config.extraFlags, { onConfigChange(config.copy(extraFlags = it)) }, "额外 CFLAGS/CXXFLAGS", "-DDEBUG -Wall")
            }
            LinkControlSection(config, onConfigChange, BuildMethod.PERL_CONFIGURE)
        }

        // ==================== Meson 专属配置 ====================
        if (config.buildMethod == BuildMethod.MESON) {
            SectionCard(title = "Meson 构建配置", icon = Icons.Filled.Speed) {
                ConfigTextField(config.buildFileDir, { onConfigChange(config.copy(buildFileDir = it)) }, "源码目录 (含 meson.build)", "留空则使用项目目录")
                ConfigTextField(config.mesonArguments, { onConfigChange(config.copy(mesonArguments = it)) }, "meson 额外参数", "-Ddefault_library=shared")
                ConfigTextField(config.makeTarget, { onConfigChange(config.copy(makeTarget = it)) }, "构建目标", "留空=默认, install=安装")
                Text(
                    "自动生成交叉编译文件 (cross-file.txt)，运行 meson setup && ninja\n" +
                    "需要 Host Tools 中的 meson，SDK 中的 ninja。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            SectionCard(title = "编译与链接选项", icon = Icons.Filled.Tune) {
                OptimizationLevelSection(config, onConfigChange)
                ConfigTextField(config.extraFlags, { onConfigChange(config.copy(extraFlags = it)) }, "额外 CFLAGS/CXXFLAGS", "-DDEBUG -Wall")
            }
            LinkControlSection(config, onConfigChange, BuildMethod.MESON)
        }

        // ==================== Makefile 专属配置 ====================
        if (config.buildMethod == BuildMethod.MAKE) {
            SectionCard(title = "Makefile 构建配置", icon = Icons.Filled.List) {
                ConfigTextField(config.buildFileDir, { onConfigChange(config.copy(buildFileDir = it)) }, "源码目录 (含 Makefile)", "留空则使用项目目录")
                ConfigTextField(config.makeArguments, { onConfigChange(config.copy(makeArguments = it)) }, "make 额外参数", "-j4 V=1")
                ConfigTextField(config.makeTarget, { onConfigChange(config.copy(makeTarget = it)) }, "make 目标", "留空=默认目标")
                Text(
                    "注入交叉编译环境变量 (CC/CXX/CFLAGS/LDFLAGS) 后调用 make\n" +
                    "需要 Host Tools 中的 make。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            SectionCard(title = "额外编译参数", icon = Icons.Filled.Tune) {
                ConfigTextField(config.extraFlags, { onConfigChange(config.copy(extraFlags = it)) }, "额外 CFLAGS/CXXFLAGS", "-DDEBUG -Wall")
            }
            LinkControlSection(config, onConfigChange, BuildMethod.MAKE)
        }

        if (config.buildMethod == BuildMethod.JNI) {
            // --- 源文件选择（C/C++ + Java） ---
            SectionCard(title = "源文件 (${selectedFiles.size})", icon = Icons.Filled.Code) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = { showSourceSelector = !showSourceSelector }) {
                        Text(if (showSourceSelector) "收起" else "展开选择")
                    }
                }
                if (showSourceSelector) {
                    val sourceFileList = fileList.filter {
                        it.isFile && run {
                            val ext = it.extension.lowercase()
                            ext in listOf("c", "cpp", "cc", "cxx", "c++", "java")
                        }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        sourceFileList.forEach { file ->
                            val isSelected = file.absolutePath in selectedFiles
                            FilterChip(
                                selected = isSelected,
                                onClick = { onToggleFile(file.absolutePath) },
                                label = { Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.padding(horizontal = 2.dp)
                            )
                        }
                    }
                    if (sourceFileList.isEmpty()) {
                        Text(
                            "未找到源文件，请先创建 .c/.cpp 和 .java 源文件",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    val cFiles = selectedFiles.count { it.endsWith(".c", true) || it.endsWith(".cpp", true) || it.endsWith(".cc", true) || it.endsWith(".cxx", true) }
                    val javaFiles = selectedFiles.count { it.endsWith(".java", true) }
                    if (cFiles > 0 || javaFiles > 0) {
                        Text(
                            "已选: $cFiles 个 C/C++ 文件, $javaFiles 个 Java 文件",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = onSelectAll) { Text("全选") }
                        TextButton(onClick = onClearSelection) { Text("清除") }
                    }
                }
            }

            // --- C/C++ 编译选项 ---
            SectionCard(title = "C/C++ 编译选项", icon = Icons.Filled.Tune) {
                ClangOptimizationRow(config, onConfigChange)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ToggleChip("-fPIC", config.fPIC) { onConfigChange(config.copy(fPIC = !config.fPIC)) }
                    ToggleChip("-g (调试)", config.debugSymbols) { onConfigChange(config.copy(debugSymbols = !config.debugSymbols)) }
                }
                ConfigTextField(config.outputName, { onConfigChange(config.copy(outputName = it)) }, "原生库文件名 (.so)", "libnative.so")
                ConfigTextField(config.extraFlags, { onConfigChange(config.copy(extraFlags = it)) }, "额外编译参数", "-DDEBUG -Wall")
            }

            // --- 头文件与库依赖 ---
            SectionCard(title = "头文件与库依赖", icon = Icons.Filled.Folder) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = onConfigureIncludes, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("头文件路径 (${config.includePaths.size})")
                    }
                    OutlinedButton(onClick = onConfigureLibs, modifier = Modifier.weight(1f)) {
                        Icon(Icons.AutoMirrored.Filled.LibraryBooks, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("库依赖 (${config.linkLibraries.size})")
                    }
                }
                OutlinedButton(onClick = onConfigureStaticLibs, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Archive, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("静态库链接 (.a) (${config.staticLibraries.size})")
                }
            }

            // --- Java 编译配置 ---
            SectionCard(title = "Java 编译配置", icon = Icons.Filled.Coffee) {
                // Java 源码版本
                var jniJavaVerExpanded by remember { mutableStateOf(false) }
                ExposedDropdownMenuBox(
                    expanded = jniJavaVerExpanded,
                    onExpandedChange = { jniJavaVerExpanded = it }
                ) {
                    OutlinedTextField(
                        value = "Java ${config.javaSourceVersion}",
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Java 源码兼容版本") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(jniJavaVerExpanded) },
                        modifier = Modifier.fillMaxWidth().menuAnchor()
                    )
                    ExposedDropdownMenu(
                        expanded = jniJavaVerExpanded,
                        onDismissRequest = { jniJavaVerExpanded = false }
                    ) {
                        listOf("7", "8", "11", "17", "21").forEach { ver ->
                            DropdownMenuItem(
                                text = { Text("Java $ver") },
                                onClick = {
                                    onConfigChange(config.copy(javaSourceVersion = ver))
                                    jniJavaVerExpanded = false
                                }
                            )
                        }
                    }
                }
                OutlinedButton(onClick = onConfigureJars, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Archive, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("第三方 jar 包 (${config.jarLibraries.size})")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("打包 jar 类到 dex", style = MaterialTheme.typography.bodySmall)
                        Text(
                            if (config.includeJarClasses) "dex 自包含，运行时不缺类" else "dex 较小，运行时需自行确保依赖",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = config.includeJarClasses,
                        onCheckedChange = { onConfigChange(config.copy(includeJarClasses = it)) }
                    )
                }
            }

        }

        if (config.buildMethod == BuildMethod.JAVAC) {
            // --- Java 源文件选择 ---
            SectionCard(title = "Java 源文件 (${selectedFiles.size})", icon = Icons.Filled.Code) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = { showSourceSelector = !showSourceSelector }) {
                        Text(if (showSourceSelector) "收起" else "展开选择")
                    }
                }
                if (showSourceSelector) {
                    val sourceFileList = fileList.filter { it.isFile && it.extension.equals("java", ignoreCase = true) }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        sourceFileList.forEach { file ->
                            val isSelected = file.absolutePath in selectedFiles
                            FilterChip(
                                selected = isSelected,
                                onClick = { onToggleFile(file.absolutePath) },
                                label = { Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.padding(horizontal = 2.dp)
                            )
                        }
                    }
                    if (sourceFileList.isEmpty()) {
                        Text(
                            "未找到 .java 文件，请先创建 Java 源文件",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = onSelectAll) { Text("全选") }
                        TextButton(onClick = onClearSelection) { Text("清除") }
                    }
                }
            }

            // --- Java 编译选项 ---
            SectionCard(title = "Java 编译选项", icon = Icons.Filled.Coffee) {
                // Java 源码版本
                var javaVerExpanded by remember { mutableStateOf(false) }
                ExposedDropdownMenuBox(
                    expanded = javaVerExpanded,
                    onExpandedChange = { javaVerExpanded = it }
                ) {
                    OutlinedTextField(
                        value = "Java ${config.javaSourceVersion}",
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("源码兼容版本") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(javaVerExpanded) },
                        modifier = Modifier.fillMaxWidth().menuAnchor()
                    )
                    ExposedDropdownMenu(
                        expanded = javaVerExpanded,
                        onDismissRequest = { javaVerExpanded = false }
                    ) {
                        listOf("7", "8", "11", "17", "21").forEach { ver ->
                            DropdownMenuItem(
                                text = { Text("Java $ver") },
                                onClick = {
                                    onConfigChange(config.copy(javaSourceVersion = ver))
                                    javaVerExpanded = false
                                }
                            )
                        }
                    }
                }
                ConfigTextField(config.outputName, { onConfigChange(config.copy(outputName = it)) }, "输出 DEX 文件名", "classes.dex")
                OutlinedButton(onClick = onConfigureJars, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Archive, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("第三方 jar 包 (${config.jarLibraries.size})")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("打包 jar 类到 dex", style = MaterialTheme.typography.bodySmall)
                        Text(
                            if (config.includeJarClasses) "dex 自包含，运行时不缺类" else "dex 较小，运行时需自行确保依赖",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = config.includeJarClasses,
                        onCheckedChange = { onConfigChange(config.copy(includeJarClasses = it)) }
                    )
                }
            }
        }

        // ==================== 编译按钮 ====================
        val compileButtonText = when (config.buildMethod) {
            BuildMethod.CMAKE -> "CMake 构建"
            BuildMethod.NDK_BUILD -> "ndk-build 构建"
            BuildMethod.AUTOTOOLS -> "Autotools 构建"
            BuildMethod.PERL_CONFIGURE -> "Perl Configure 构建"
            BuildMethod.MESON -> "Meson 构建"
            BuildMethod.MAKE -> "Makefile 构建"
            BuildMethod.JAVAC -> "编译为 DEX"
            BuildMethod.JNI -> "编译 .so + DEX"
            BuildMethod.CLANG -> when (config.outputType) {
                OutputType.STATIC_LIBRARY -> "编译为 .a"
                OutputType.EXECUTABLE -> "编译为可执行文件"
                OutputType.SHARED_LIBRARY -> "编译为 .so"
                OutputType.DEX -> "编译为 .so"  // DEX 在 CLANG 模式下不可选，此分支不会触发
            }
        }
        val canCompile = when (config.buildMethod) {
            BuildMethod.CMAKE -> ndkReady
            BuildMethod.NDK_BUILD -> ndkReady
            BuildMethod.AUTOTOOLS -> ndkReady
            BuildMethod.PERL_CONFIGURE -> ndkReady
            BuildMethod.MESON -> ndkReady
            BuildMethod.MAKE -> ndkReady
            BuildMethod.JAVAC -> sdkReady && selectedFiles.isNotEmpty()
            BuildMethod.JNI -> ndkReady && sdkReady && selectedFiles.isNotEmpty()
            BuildMethod.CLANG -> ndkReady && selectedFiles.isNotEmpty()
        }
        Button(
            onClick = onCompile,
            enabled = canCompile,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Filled.Build, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(compileButtonText)
        }
        if (!ndkReady && config.buildMethod != BuildMethod.JAVAC) {
            Text(
                "⚠ NDK 未安装，请先在 NDK 管理中下载",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (!sdkReady && (config.buildMethod == BuildMethod.JAVAC || config.buildMethod == BuildMethod.JNI)) {
            Text(
                "⚠ SDK 未安装，Java 编译需要 SDK 中的 android.jar（JVM 格式核心类库）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (config.buildMethod == BuildMethod.JNI) {
            Text(
                "JNI 混合编译：先编译 C/C++ 源码为 .so，再编译 Java 源码为 .dex。\n" +
                "请同时选择 .c/.cpp 和 .java 源文件。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/**
 * 构建前清理开关：用于 CMake 等不使用 LinkControlSection 的构建方式。
 */
@Composable
private fun BuildCleanToggle(
    config: CompileConfig,
    onConfigChange: (CompileConfig) -> Unit
) {
    FilterChip(
        selected = config.cleanBeforeBuild,
        onClick = { onConfigChange(config.copy(cleanBeforeBuild = !config.cleanBeforeBuild)) },
        label = { Text("构建前清理缓存") }
    )
}

/**
 * 链接控制分区：根据构建方式只显示相关选项。
 *
 * 功能适用性矩阵：
 * - 构建前清理 (cleanBeforeBuild)：所有方式均有效（全局清理在 compile() 中执行）
 * - Strip 符号 (enableStrip)：CLANG / Autotools / Perl / Meson / Make 均有效
 * - LTO (enableLto)：仅 CLANG 直接编译有效（直接传给 clang）
 *   其余构建方式不再注入，如需启用请在对应构建文件中配置（如 meson -Db_lto=true）
 * - pkg-config 环境变量 (enablePkgConfig)：仅 Autotools / Perl / Meson / Make 有效
 *   通过 generateCrossCompileEnv 设置 PKG_CONFIG/PKG_CONFIG_LIBDIR 环境变量。
 *   CLANG 方式不调用 generateCrossCompileEnv，此开关无效，故不显示。
 *   CLANG 的 pkg-config 功能由「依赖管理与增量构建」中的 pkgConfigPackages 控制。
 * - soname / 版本脚本：CLANG / Autotools / Perl / Meson / Make 均有效
 *   CLANG 直接传给链接器；Autotools/Perl/Make 通过 LDFLAGS 注入；Meson 写入 cross-file
 * - 符号可见性 (visibility)：仅 CLANG 直接编译有效
 * - CMake 不显示此分区（CMake 有自己的工具链和缓存管理）
 *
 * @param buildMethod 当前构建方式，用于决定是否显示 pkg-config 开关
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LinkControlSection(
    config: CompileConfig,
    onConfigChange: (CompileConfig) -> Unit,
    buildMethod: BuildMethod = BuildMethod.CLANG
) {
    val showPkgConfigToggle = buildMethod != BuildMethod.CLANG

    SectionCard(title = "链接控制", icon = Icons.Filled.Link) {
        // 构建前清理 / Strip 开关（所有非 CMake 方式通用）；LTO 仅 CLANG
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            FilterChip(
                selected = config.cleanBeforeBuild,
                onClick = { onConfigChange(config.copy(cleanBeforeBuild = !config.cleanBeforeBuild)) },
                label = { Text("构建前清理") }
            )
            FilterChip(
                selected = config.enableStrip,
                onClick = { onConfigChange(config.copy(enableStrip = !config.enableStrip)) },
                label = { Text("Strip 符号") }
            )
            // LTO 仅 CLANG 直接编译注入；其余构建方式请在构建文件中配置
            if (buildMethod == BuildMethod.CLANG) {
                FilterChip(
                    selected = config.enableLto,
                    onClick = { onConfigChange(config.copy(enableLto = !config.enableLto)) },
                    label = { Text("LTO") }
                )
            }
            // pkg-config 环境变量开关：仅 Autotools/Perl/Meson/Make 有效
            if (showPkgConfigToggle) {
                FilterChip(
                    selected = config.enablePkgConfig,
                    onClick = { onConfigChange(config.copy(enablePkgConfig = !config.enablePkgConfig)) },
                    label = { Text("pkg-config") }
                )
            }
        }
        ConfigTextField(config.soname, { onConfigChange(config.copy(soname = it)) }, "soname (可选)", "libtest.so.1")
        ConfigTextField(config.versionScriptPath, { onConfigChange(config.copy(versionScriptPath = it)) }, "版本脚本文件路径 (可选)", "version.map")
        // 符号可见性：仅 CLANG 直接编译注入
        if (buildMethod == BuildMethod.CLANG) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = config.visibility.isEmpty(),
                    onClick = { onConfigChange(config.copy(visibility = "")) },
                    label = { Text("默认可见") }
                )
                FilterChip(
                    selected = config.visibility == "hidden",
                    onClick = { onConfigChange(config.copy(visibility = "hidden")) },
                    label = { Text("隐藏符号") }
                )
            }
        }
    }
}

/**
 * 仅优化级别选择（Autotools / Meson / Make 专用）。
 *
 * 这三种构建方式的源码语言由项目自身的构建脚本决定
 * （Makefile 用 CC/CXX、configure 自动检测、meson.build 显式声明），
 * 用户在 UI 中选择 C/C++ 没有任何效果，因此不显示源码语言选择器。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OptimizationLevelSection(
    config: CompileConfig,
    onConfigChange: (CompileConfig) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text("优化级别", style = MaterialTheme.typography.labelMedium)
        var optExpanded by remember { mutableStateOf(false) }
        ExposedDropdownMenuBox(
            expanded = optExpanded,
            onExpandedChange = { optExpanded = it }
        ) {
            OutlinedTextField(
                value = config.optimization.displayName,
                onValueChange = {},
                readOnly = true,
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(optExpanded) },
                modifier = Modifier.fillMaxWidth().menuAnchor()
            )
            ExposedDropdownMenu(
                expanded = optExpanded,
                onDismissRequest = { optExpanded = false }
            ) {
                OptimizationLevel.entries.forEach { opt ->
                    DropdownMenuItem(
                        text = { Text(opt.displayName) },
                        onClick = {
                            onConfigChange(config.copy(optimization = opt))
                            optExpanded = false
                        }
                    )
                }
            }
        }
    }
}

/**
 * 优化级别 + 源码语言选择行（仅 CLANG / JNI 使用）。
 *
 * CLANG 直接编译时需要根据源码语言选择使用 clang 或 clang++；
 * JNI 混合编译同理。Autotools/Meson/Make 使用 OptimizationLevelSection。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClangOptimizationRow(
    config: CompileConfig,
    onConfigChange: (CompileConfig) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("优化级别", style = MaterialTheme.typography.labelMedium)
            var optExpanded by remember { mutableStateOf(false) }
            ExposedDropdownMenuBox(
                expanded = optExpanded,
                onExpandedChange = { optExpanded = it }
            ) {
                OutlinedTextField(
                    value = config.optimization.displayName,
                    onValueChange = {},
                    readOnly = true,
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(optExpanded) },
                    modifier = Modifier.fillMaxWidth().menuAnchor()
                )
                ExposedDropdownMenu(
                    expanded = optExpanded,
                    onDismissRequest = { optExpanded = false }
                ) {
                    OptimizationLevel.entries.forEach { opt ->
                        DropdownMenuItem(
                            text = { Text(opt.displayName) },
                            onClick = {
                                onConfigChange(config.copy(optimization = opt))
                                optExpanded = false
                            }
                        )
                    }
                }
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text("源码语言", style = MaterialTheme.typography.labelMedium)
            Row {
                FilterChip(
                    selected = config.language == SourceLanguage.C,
                    onClick = { onConfigChange(config.copy(language = SourceLanguage.C)) },
                    label = { Text("C") }
                )
                Spacer(Modifier.width(4.dp))
                FilterChip(
                    selected = config.language == SourceLanguage.CPP,
                    onClick = { onConfigChange(config.copy(language = SourceLanguage.CPP)) },
                    label = { Text("C++") }
                )
            }
        }
    }
}

private fun apiToVersion(api: Int): String {
    return when (api) {
        21 -> "5.0"
        22 -> "5.1"
        23 -> "6.0"
        24 -> "7.0"
        25 -> "7.1"
        26 -> "8.0"
        27 -> "8.1"
        28 -> "9.0"
        29 -> "10"
        30 -> "11"
        31 -> "12"
        32 -> "12L"
        33 -> "13"
        34 -> "14"
        35 -> "15"
        else -> "API $api"
    }
}

/**
 * 新建文件对话框。
 *
 * 支持多种文件类型：
 * - C 源文件 (.c)
 * - C++ 源文件 (.cpp/.cc/.cxx)
 * - C 头文件 (.h)
 * - C++ 头文件 (.hpp)
 * - 自定义后缀
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NewFileDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, SourceLanguage) -> Unit
) {
    // 文件名默认空，用户只需输入名称（不含后缀）
    var fileName by remember { mutableStateOf("") }
    // 选中的类型索引，-1 表示未选中
    var selectedTypeIndex by remember { mutableStateOf(-1) }

    // 文件类型选项
    data class FileTypeOption(val label: String, val ext: String, val language: SourceLanguage)
    val fileTypes = remember {
        listOf(
            FileTypeOption("C (.c)", "c", SourceLanguage.C),
            FileTypeOption("C++ (.cpp)", "cpp", SourceLanguage.CPP),
            FileTypeOption("C++ (.cc)", "cc", SourceLanguage.CPP),
            FileTypeOption("C++ (.cxx)", "cxx", SourceLanguage.CPP),
            FileTypeOption("头文件 (.h)", "h", SourceLanguage.C),
            FileTypeOption("头文件 (.hpp)", "hpp", SourceLanguage.CPP),
            FileTypeOption("Java (.java)", "java", SourceLanguage.JAVA),
            FileTypeOption("Android.mk", "mk", SourceLanguage.C),
            FileTypeOption("Application.mk", "mk", SourceLanguage.C),
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建文件") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = fileName,
                    onValueChange = { fileName = it },
                    label = { Text("文件名") },
                    singleLine = true,
                    supportingText = {
                        Text(
                            if (selectedTypeIndex >= 0)
                                "只需输入文件名，后缀将自动添加为 .${fileTypes[selectedTypeIndex].ext}"
                            else "输入文件名，并选择文件类型"
                        )
                    }
                )
                Text("快速选择类型", style = MaterialTheme.typography.titleSmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    fileTypes.forEachIndexed { index, fileType ->
                        FilterChip(
                            selected = selectedTypeIndex == index,
                            onClick = {
                                // 切换选中状态：再次点击取消选中
                                selectedTypeIndex = if (selectedTypeIndex == index) -1 else index
                            },
                            label = { Text(fileType.label) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val baseName = fileName.trim()
                    // 如果选中了类型，自动添加后缀（用户已输入同名后缀则不重复添加）
                    val finalName = if (selectedTypeIndex >= 0) {
                        val ext = fileTypes[selectedTypeIndex].ext
                        val currentExt = baseName.substringAfterLast('.', "").lowercase()
                        if (currentExt == ext) baseName else "$baseName.$ext"
                    } else {
                        baseName
                    }
                    val language = SourceLanguage.fromFileName(finalName)
                    onConfirm(finalName, language)
                },
                enabled = fileName.isNotBlank()
            ) { Text("创建") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/**
 * 头文件搜索路径配置对话框。
 */
@Composable
fun IncludePathDialog(
    currentPaths: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit
) {
    var paths by remember { mutableStateOf(currentPaths.toList()) }
    var newPath by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("头文件搜索路径 (-I)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (paths.isEmpty()) {
                    Text(
                        "支持绝对路径和相对路径。相对路径以项目目录为基准。\n" +
                        "例如：. 代表项目目录，Lua53 代表项目目录下的 Lua53 文件夹",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                paths.forEachIndexed { index, path ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            path,
                            modifier = Modifier.weight(1f),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall
                        )
                        IconButton(onClick = { paths = paths.filterIndexed { i, _ -> i != index } }) {
                            Icon(Icons.Filled.Delete, contentDescription = "删除")
                        }
                    }
                }
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newPath,
                        onValueChange = { newPath = it },
                        label = { Text("添加路径") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = {
                        if (newPath.isNotBlank()) {
                            paths = paths + newPath.trim()
                            newPath = ""
                        }
                    }) {
                        Icon(Icons.Filled.Add, contentDescription = "添加")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(paths) }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/**
 * 库依赖配置对话框。
 */
@Composable
fun LibraryConfigDialog(
    libraryPaths: List<String>,
    linkLibraries: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>, List<String>) -> Unit
) {
    var libPaths by remember { mutableStateOf(libraryPaths.toList()) }
    var libs by remember { mutableStateOf(linkLibraries.toList()) }
    var newLibPath by remember { mutableStateOf("") }
    var newLib by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("库依赖配置") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("库搜索路径 (-L)", style = MaterialTheme.typography.titleSmall)
                if (libPaths.isEmpty()) {
                    Text(
                        "支持绝对路径和相对路径。. 代表项目目录",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                libPaths.forEachIndexed { index, path ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            path,
                            modifier = Modifier.weight(1f),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall
                        )
                        IconButton(onClick = { libPaths = libPaths.filterIndexed { i, _ -> i != index } }) {
                            Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(20.dp))
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newLibPath,
                        onValueChange = { newLibPath = it },
                        label = { Text("路径") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = {
                        if (newLibPath.isNotBlank()) {
                            libPaths = libPaths + newLibPath.trim()
                            newLibPath = ""
                        }
                    }) {
                        Icon(Icons.Filled.Add, contentDescription = null)
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                Text("链接库 (-l)", style = MaterialTheme.typography.titleSmall)
                if (libs.isEmpty()) {
                    Text(
                        "输入库名（不含 lib 前缀和 .so 后缀）。如 luajava 会生成 -lluajava",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                libs.forEachIndexed { index, lib ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "-l$lib",
                            modifier = Modifier.weight(1f),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall
                        )
                        IconButton(onClick = { libs = libs.filterIndexed { i, _ -> i != index } }) {
                            Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(20.dp))
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newLib,
                        onValueChange = { newLib = it },
                        label = { Text("库名") },
                        placeholder = { Text("log") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = {
                        if (newLib.isNotBlank()) {
                            libs = libs + newLib.trim()
                            newLib = ""
                        }
                    }) {
                        Icon(Icons.Filled.Add, contentDescription = null)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(libPaths, libs) }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/**
 * 静态库 (.a) 链接配置对话框。
 *
 * 允许用户添加 .a 文件路径，编译时直接传递给链接器。
 */
@Composable
fun StaticLibraryDialog(
    staticLibs: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit
) {
    var libs by remember { mutableStateOf(staticLibs.toList()) }
    var newLib by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("静态库链接 (.a)") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (libs.isEmpty()) {
                    Text(
                        "添加 .a 静态库文件路径，编译时直接传递给链接器。\n" +
                        "支持绝对路径和相对路径（以项目目录为基准）。\n" +
                        "例如：/path/to/libfoo.a 或 libs/libfoo.a",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                libs.forEachIndexed { index, lib ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            lib,
                            modifier = Modifier.weight(1f),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        IconButton(onClick = { libs = libs.filterIndexed { i, _ -> i != index } }) {
                            Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(20.dp))
                        }
                    }
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newLib,
                        onValueChange = { newLib = it },
                        label = { Text(".a 文件路径") },
                        placeholder = { Text("libs/libfoo.a") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = {
                        if (newLib.isNotBlank()) {
                            libs = libs + newLib.trim()
                            newLib = ""
                        }
                    }) {
                        Icon(Icons.Filled.Add, contentDescription = null)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(libs) }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/**
 * 第三方 jar 包配置弹窗（Java 编译专用）。
 *
 * 用于配置 ECJ 编译时的 classpath jar 包和 D8 打包时合并进 dex 的 jar 包。
 */
@Composable
fun JarLibraryDialog(
    jarLibs: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit
) {
    var libs by remember { mutableStateOf(jarLibs) }
    var newLib by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("第三方 jar 包") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (libs.isEmpty()) {
                    Text(
                        "添加 .jar 文件路径，编译时作为 classpath 供 ECJ 使用，\n" +
                        "D8 会将 jar 中的 class 一并打入 dex。\n" +
                        "支持绝对路径和相对路径（以项目目录为基准）。\n" +
                        "例如：/path/to/library.jar 或 libs/library.jar",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                libs.forEachIndexed { index, lib ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        tonalElevation = 1.dp,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = File(lib).name,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = lib,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(2f)
                            )
                            IconButton(
                                onClick = { libs = libs.toMutableList().also { it.removeAt(index) } },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(Icons.Filled.Close, contentDescription = "删除", modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = newLib,
                        onValueChange = { newLib = it },
                        label = { Text(".jar 文件路径") },
                        placeholder = { Text("libs/library.jar") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = {
                            if (newLib.isNotBlank()) {
                                libs = libs + newLib.trim()
                                newLib = ""
                            }
                        }
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = "添加")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(libs) }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/**
 * 新建文件夹对话框。
 */
@Composable
fun NewFolderDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var folderName by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建文件夹") },
        text = {
            OutlinedTextField(
                value = folderName,
                onValueChange = { folderName = it },
                label = { Text("文件夹名称") },
                placeholder = { Text("my_folder") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(folderName.trim()) },
                enabled = folderName.isNotBlank()
            ) { Text("创建") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
