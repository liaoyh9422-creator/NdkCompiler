package com.ndk.compiler

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.ndk.compiler.navigation.Screen
import com.ndk.compiler.ui.MainViewModel
import com.ndk.compiler.ui.screens.ConsoleScreen
import com.ndk.compiler.ui.screens.DiagnosticsScreen
import com.ndk.compiler.ui.screens.NdkManagerScreen
import com.ndk.compiler.ui.screens.ProjectDetailScreen
import com.ndk.compiler.ui.screens.ProjectsScreen
import com.ndk.compiler.ui.screens.SdkManagerScreen
import com.ndk.compiler.ui.screens.HostToolsScreen
import com.ndk.compiler.ui.screens.SettingsScreen
import com.ndk.compiler.ui.screens.TemplateScreen
import com.ndk.compiler.ui.theme.NdkCompilerTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val settings by viewModel.settings.collectAsState()
            val darkTheme = settings?.darkTheme ?: true
            val dynamicColor = settings?.dynamicColor ?: true

            NdkCompilerTheme(darkTheme = darkTheme, dynamicColor = dynamicColor) {
                NdkCompilerApp(viewModel)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@androidx.compose.runtime.Composable
private fun NdkCompilerApp(viewModel: MainViewModel) {
    val navController = rememberNavController()
    val snackbarMessage by viewModel.snackbarMessage.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(snackbarMessage) {
        snackbarMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.dismissSnackbar()
        }
    }

    val items = listOf(
        Triple(Screen.Projects, Icons.Filled.Folder, "项目"),
        Triple(Screen.Console, Icons.Filled.Terminal, "控制台"),
        Triple(Screen.Settings, Icons.Filled.Settings, "设置")
    )

    Scaffold(
        modifier = Modifier.imePadding(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            // 键盘弹出时收起底部导航栏，配合外层 imePadding，
            // 避免导航栏高度与键盘留白叠加产生中间空白
            AnimatedVisibility(
                visible = !WindowInsets.isImeVisible,
                enter = expandVertically(),
                exit = shrinkVertically()
            ) {
                NavigationBar {
                    val currentBackStackEntry by navController.currentBackStackEntryAsState()
                    val currentRoute = currentBackStackEntry?.destination?.route
                    items.forEach { (screen, icon, label) ->
                        NavigationBarItem(
                            icon = { Icon(icon, contentDescription = label) },
                            label = { Text(label) },
                            selected = currentRoute == screen.route,
                            onClick = {
                                if (currentRoute != screen.route) {
                                    navController.navigate(screen.route) {
                                        popUpTo(navController.graph.startDestinationId) {
                                            saveState = true
                                        }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Screen.Projects.route,
            modifier = Modifier.padding(innerPadding)
        ) {
            composable(Screen.Console.route) {
                ConsoleScreen(viewModel = viewModel)
            }
            composable(Screen.Settings.route) {
                SettingsScreen(
                    viewModel = viewModel,
                    onNavigateToNdkManager = { navController.navigate(Screen.NdkManager.route) },
                    onNavigateToSdkManager = { navController.navigate(Screen.SdkManager.route) },
                    onNavigateToHostTools = { navController.navigate(Screen.HostToolsManager.route) }
                )
            }
            composable(Screen.NdkManager.route) {
                NdkManagerScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(Screen.SdkManager.route) {
                SdkManagerScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(Screen.HostToolsManager.route) {
                HostToolsScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(Screen.Templates.route) {
                TemplateScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(Screen.Projects.route) {
                ProjectsScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() },
                    onNavigateToTemplates = { navController.navigate(Screen.Templates.route) },
                    onOpenProject = { navController.navigate(Screen.ProjectDetail.route) }
                )
            }
            composable(Screen.ProjectDetail.route) {
                ProjectDetailScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() },
                    onNavigateToDiagnostics = { taskId ->
                        navController.navigate(Screen.Diagnostics.createRoute(taskId))
                    }
                )
            }
            composable(Screen.Diagnostics.route) { backStackEntry ->
                val taskId = backStackEntry.arguments?.getString("taskId") ?: ""
                DiagnosticsScreen(
                    viewModel = viewModel,
                    taskId = taskId,
                    onBack = { navController.popBackStack() }
                )
            }
        }
    }
}
