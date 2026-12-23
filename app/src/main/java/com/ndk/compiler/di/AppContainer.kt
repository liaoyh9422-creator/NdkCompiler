package com.ndk.compiler.di

import android.content.Context
import com.ndk.compiler.data.repository.FileRepository
import com.ndk.compiler.data.repository.ProjectConfigRepository
import com.ndk.compiler.data.repository.SettingsRepository
import com.ndk.compiler.ndk.build.CompilerEngine
import com.ndk.compiler.ndk.build.DependencyManager
import com.ndk.compiler.ndk.toolchain.HostToolsDownloader
import com.ndk.compiler.ndk.toolchain.HostToolsManager
import com.ndk.compiler.ndk.build.IncrementalBuildManager
import com.ndk.compiler.ndk.build.JavaDexCompiler
import com.ndk.compiler.ndk.build.LinkDependencyResolver
import com.ndk.compiler.ndk.toolchain.NdkDownloader
import com.ndk.compiler.ndk.toolchain.NdkManager
import com.ndk.compiler.ndk.project.ProjectImporter
import com.ndk.compiler.ndk.toolchain.SdkDownloader
import com.ndk.compiler.ndk.toolchain.SdkManager
import com.ndk.compiler.ndk.build.TaskScheduler
import com.ndk.compiler.ndk.project.TemplateManager
import com.ndk.compiler.util.PathUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import com.ndk.compiler.data.model.DownloadSettings

/**
 * 应用依赖容器。
 *
 * 集中管理所有核心组件的实例化与生命周期，
 * 供 ViewModel 与 UI 层统一访问。
 */
class AppContainer(private val context: Context) {

    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val fileRepository = FileRepository(context)
    val settingsRepository = SettingsRepository(context)

    /** 下载相关配置快照（每次下载时实时读取设置） */
    private suspend fun downloadSettings(): DownloadSettings {
        val s = settingsRepository.settings.first()
        return DownloadSettings(
            githubProxyUrl = s.githubProxyUrl,
            hostToolsRepoUrl = s.hostToolsRepoUrl
        )
    }

    val ndkManager = NdkManager(context)
    val ndkDownloader = NdkDownloader(context, ndkManager) { downloadSettings() }
    val sdkManager = SdkManager(context)
    val sdkDownloader = SdkDownloader(sdkManager) { downloadSettings() }
    val hostToolsManager = HostToolsManager(context)
    val hostToolsDownloader = HostToolsDownloader(hostToolsManager) { downloadSettings() }
    val dependencyManager = DependencyManager(ndkManager, hostToolsManager)
    val linkDependencyResolver = LinkDependencyResolver(ndkManager)
    val incrementalBuildManager = IncrementalBuildManager()
    val compilerEngine = CompilerEngine(ndkManager, hostToolsManager, dependencyManager, linkDependencyResolver, incrementalBuildManager)
    val javaDexCompiler = JavaDexCompiler(sdkManager)
    val taskScheduler = TaskScheduler(compilerEngine, javaDexCompiler, applicationScope, context)
    val templateManager = TemplateManager(context)
    val projectConfigRepository = ProjectConfigRepository()
    val projectImporter = ProjectImporter(hostToolsManager)

    init {
        PathUtils.init(context)
        // 初始化时检测 NDK、SDK 和 Host Tools 安装状态
        ndkManager.detectInstalledNdk()
        sdkManager.detectInstalledSdk()
        hostToolsManager.detectInstalled()
        // 将 SDK 路径关联到 NDK 管理器，使其能查找 cmake/ninja
        sdkManager.getInstalledSdkPath()?.let { ndkManager.setSdkInstallDir(it) }
    }
}
