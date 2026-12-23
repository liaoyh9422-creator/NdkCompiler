package com.ndk.compiler.navigation

/**
 * 应用导航路由定义。
 */
sealed class Screen(val route: String) {
    data object Console : Screen("console")
    data object Settings : Screen("settings")
    data object NdkManager : Screen("ndk_manager")
    data object SdkManager : Screen("sdk_manager")
    data object HostToolsManager : Screen("host_tools_manager")
    data object Templates : Screen("templates")
    data object Projects : Screen("projects")
    data object ProjectDetail : Screen("project_detail")
    data object Diagnostics : Screen("diagnostics/{taskId}") {
        fun createRoute(taskId: String) = "diagnostics/$taskId"
    }
}
