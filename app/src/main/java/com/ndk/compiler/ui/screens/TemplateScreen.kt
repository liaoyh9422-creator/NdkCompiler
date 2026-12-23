package com.ndk.compiler.ui.screens


import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ndk.compiler.data.model.ProjectTemplate
import com.ndk.compiler.ui.MainViewModel

/**
 * 模板项目创建页面。
 *
 * 一键创建源文件基础工程结构，使用 clang 直接编译，
 * 无需 CMakeLists.txt / Android.mk / Application.mk 等构建文件。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TemplateScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit
) {
    var selectedTemplate by remember { mutableStateOf(ProjectTemplate.SHARED_LIBRARY) }
    var projectName by remember { mutableStateOf("NativeProject") }
    var isCreating by remember { mutableStateOf(false) }

    // 上次遗留的结果会在进入页面时立刻触发返回，先丢弃
    LaunchedEffect(Unit) { viewModel.clearTemplateCreateResult() }

    // 监听创建结果事件：成功后返回上一页，失败时仅恢复按钮可用
    val createResult by viewModel.templateCreateResult.collectAsState()
    LaunchedEffect(createResult) {
        val result = createResult ?: return@LaunchedEffect
        isCreating = false
        viewModel.clearTemplateCreateResult()
        if (result.success) onBack()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("创建模板项目") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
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
            Text(
                "选择模板类型",
                style = MaterialTheme.typography.titleMedium
            )

            // 模板选择
            ProjectTemplate.entries.forEach { template ->
                TemplateOptionCard(
                    template = template,
                    selected = selectedTemplate == template,
                    onClick = { selectedTemplate = template }
                )
            }

            // 项目名称实时校验
            val nameRegex = Regex("^[a-zA-Z][a-zA-Z0-9_]*$")
            val isNameValid = projectName.isNotBlank() && nameRegex.matches(projectName)

            // 项目名称
            OutlinedTextField(
                value = projectName,
                onValueChange = { projectName = it },
                label = { Text("项目名称") },
                isError = !isNameValid,
                supportingText = {
                    Text(
                        if (isNameValid) "仅允许字母、数字、下划线，首字符须为字母"
                        else "名称不合法",
                        color = if (isNameValid) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error
                    )
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            // 将创建的文件预览
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                )
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("将创建的文件", style = MaterialTheme.typography.titleSmall)
                    when (selectedTemplate) {
                        ProjectTemplate.SHARED_LIBRARY -> listOf("native.c", "README.md")
                        ProjectTemplate.STATIC_LIBRARY -> listOf("native.c", "README.md")
                        ProjectTemplate.EXECUTABLE -> listOf("main.c", "README.md")
                        ProjectTemplate.CPP_EXECUTABLE -> listOf("main.cpp", "README.md")
                        ProjectTemplate.CMAKE_SHARED_LIBRARY -> listOf("CMakeLists.txt", "native.c", "native.h", "README.md")
                        ProjectTemplate.CMAKE_STATIC_LIBRARY -> listOf("CMakeLists.txt", "native.c", "native.h", "README.md")
                        ProjectTemplate.CMAKE_EXECUTABLE -> listOf("CMakeLists.txt", "main.c", "README.md")
                        ProjectTemplate.CMAKE_CPP_PROJECT -> listOf("CMakeLists.txt", "include/calculator.h", "src/calculator.cpp", "src/main.cpp", "README.md")
                        ProjectTemplate.CMAKE_MATH_LIBRARY -> listOf("CMakeLists.txt", "include/math_utils.h", "src/math_utils.c", "test/test_main.c", "README.md")
                        ProjectTemplate.JNI_TEMPLATE -> listOf("CMakeLists.txt", "include/native.h", "src/native.c", "NativeLib.java", "README.md")
                        ProjectTemplate.FILE_IO_TEMPLATE -> listOf("CMakeLists.txt", "main.c", "README.md")
                        ProjectTemplate.THREADING_TEMPLATE -> listOf("CMakeLists.txt", "main.c", "README.md")
                        ProjectTemplate.NDK_BUILD_SHARED_LIBRARY -> listOf("jni/Android.mk", "jni/Application.mk", "jni/native.c", "README.md")
                        ProjectTemplate.JAVA_BASIC -> listOf("HelloWorld.java", "README.md")
                        ProjectTemplate.JAVA_CONSOLE -> listOf("ConsoleApp.java", "README.md")
                    }.forEach { fileName ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Description, contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                fileName,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                            )
                        }
                    }
                }
            }

            // 创建按钮
            Button(
                onClick = {
                    isCreating = true
                    viewModel.createTemplateProject(selectedTemplate, projectName)
                },
                enabled = !isCreating && isNameValid,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isCreating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("创建中...")
                } else {
                    Icon(Icons.Filled.CreateNewFolder, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("创建项目")
                }
            }
        }
    }
}

@Composable
private fun TemplateOptionCard(
    template: ProjectTemplate,
    selected: Boolean,
    onClick: () -> Unit
) {
    val icon = when (template) {
        ProjectTemplate.SHARED_LIBRARY -> Icons.AutoMirrored.Filled.LibraryBooks
        ProjectTemplate.STATIC_LIBRARY -> Icons.Filled.Archive
        ProjectTemplate.EXECUTABLE -> Icons.Filled.PlayCircle
        ProjectTemplate.CPP_EXECUTABLE -> Icons.Filled.Code
        ProjectTemplate.CMAKE_SHARED_LIBRARY -> Icons.Filled.FolderZip
        ProjectTemplate.CMAKE_STATIC_LIBRARY -> Icons.Filled.FolderZip
        ProjectTemplate.CMAKE_EXECUTABLE -> Icons.Filled.FolderZip
        ProjectTemplate.CMAKE_CPP_PROJECT -> Icons.Filled.Code
        ProjectTemplate.CMAKE_MATH_LIBRARY -> Icons.Filled.Calculate
        ProjectTemplate.JNI_TEMPLATE -> Icons.Filled.Extension
        ProjectTemplate.FILE_IO_TEMPLATE -> Icons.Filled.Folder
        ProjectTemplate.THREADING_TEMPLATE -> Icons.Filled.Layers
        ProjectTemplate.NDK_BUILD_SHARED_LIBRARY -> Icons.Filled.Build
        ProjectTemplate.JAVA_BASIC -> Icons.Filled.Coffee
        ProjectTemplate.JAVA_CONSOLE -> Icons.Filled.Terminal
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (selected)
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
            else MaterialTheme.colorScheme.surface
        ),
        border = if (selected) CardDefaults.outlinedCardBorder() else null
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(32.dp)
            )
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(template.displayName, style = MaterialTheme.typography.titleSmall)
                Text(
                    template.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (selected) {
                Icon(Icons.Filled.CheckCircle, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}
