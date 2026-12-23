package com.ndk.compiler.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ndk.compiler.data.model.Abi
import com.ndk.compiler.data.model.BuildMethod
import com.ndk.compiler.data.model.OptimizationLevel
import com.ndk.compiler.data.model.OutputType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "ndk_compiler_settings")

/**
 * 应用设置持久化仓库（基于 DataStore）。
 *
 * 存储编译默认参数、输出路径、编辑器偏好等用户配置。
 */
class SettingsRepository(private val context: Context) {

    companion object {
        val KEY_OUTPUT_DIR = stringPreferencesKey("output_dir")
        val KEY_DEFAULT_ABI = stringPreferencesKey("default_abi")
        val KEY_DEFAULT_MIN_API = intPreferencesKey("default_min_api")
        val KEY_DEFAULT_OPT = stringPreferencesKey("default_optimization")
        val KEY_DEFAULT_FPIC = booleanPreferencesKey("default_fpic")
        val KEY_DARK_THEME = booleanPreferencesKey("dark_theme")
        val KEY_DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val KEY_NDK_CUSTOM_PATH = stringPreferencesKey("ndk_custom_path")
        val KEY_PROJECT_DIR = stringPreferencesKey("project_dir")
        val KEY_INCLUDE_PATHS = stringPreferencesKey("include_paths")
        val KEY_LIBRARY_PATHS = stringPreferencesKey("library_paths")
        val KEY_LINK_LIBRARIES = stringPreferencesKey("link_libraries")
        val KEY_DEFAULT_BUILD_METHOD = stringPreferencesKey("default_build_method")
        val KEY_DEFAULT_OUTPUT_TYPE = stringPreferencesKey("default_output_type")

        // ✅ 1. GitHub 代理 Key（新增）
        val KEY_GITHUB_PROXY_URL = stringPreferencesKey("github_proxy_url")

        // Host Tools 源（Termux APT 仓库）Key
        val KEY_HOST_TOOLS_REPO_URL = stringPreferencesKey("host_tools_repo_url")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        AppSettings(
            outputDir = prefs[KEY_OUTPUT_DIR] ?: "",
            defaultAbi = runCatching { Abi.valueOf(prefs[KEY_DEFAULT_ABI] ?: Abi.DEFAULT.name) }
                .getOrDefault(Abi.DEFAULT),
            defaultMinApi = prefs[KEY_DEFAULT_MIN_API] ?: 24,
            defaultOptimization = runCatching {
                OptimizationLevel.valueOf(prefs[KEY_DEFAULT_OPT] ?: OptimizationLevel.DEFAULT.name)
            }.getOrDefault(OptimizationLevel.DEFAULT),
            defaultFPic = prefs[KEY_DEFAULT_FPIC] ?: true,
            darkTheme = prefs[KEY_DARK_THEME] ?: true,
            dynamicColor = prefs[KEY_DYNAMIC_COLOR] ?: true,
            ndkCustomPath = prefs[KEY_NDK_CUSTOM_PATH] ?: "",
            projectDir = prefs[KEY_PROJECT_DIR] ?: "",
            includePaths = (prefs[KEY_INCLUDE_PATHS] ?: "").split("\n").filter { it.isNotBlank() },
            libraryPaths = (prefs[KEY_LIBRARY_PATHS] ?: "").split("\n").filter { it.isNotBlank() },
            linkLibraries = (prefs[KEY_LINK_LIBRARIES] ?: "").split("\n").filter { it.isNotBlank() },
            defaultBuildMethod = runCatching {
                BuildMethod.valueOf(prefs[KEY_DEFAULT_BUILD_METHOD] ?: BuildMethod.DEFAULT.name)
            }.getOrDefault(BuildMethod.DEFAULT),
            defaultOutputType = runCatching {
                OutputType.valueOf(prefs[KEY_DEFAULT_OUTPUT_TYPE] ?: OutputType.DEFAULT.name)
            }.getOrDefault(OutputType.DEFAULT),

            // ✅ 2. 读取 GitHub 代理（新增）
            githubProxyUrl = prefs[KEY_GITHUB_PROXY_URL] ?: DEFAULT_GITHUB_PROXY_URL,
            hostToolsRepoUrl = prefs[KEY_HOST_TOOLS_REPO_URL] ?: DEFAULT_HOST_TOOLS_REPO_URL
        )
    }

    suspend fun updateOutputDir(path: String) {
        context.dataStore.edit { it[KEY_OUTPUT_DIR] = path }
    }

    suspend fun updateDefaultAbi(abi: Abi) {
        context.dataStore.edit { it[KEY_DEFAULT_ABI] = abi.name }
    }

    suspend fun updateDefaultMinApi(api: Int) {
        context.dataStore.edit { it[KEY_DEFAULT_MIN_API] = api }
    }

    suspend fun updateDefaultOptimization(opt: OptimizationLevel) {
        context.dataStore.edit { it[KEY_DEFAULT_OPT] = opt.name }
    }

    suspend fun updateDefaultFPic(value: Boolean) {
        context.dataStore.edit { it[KEY_DEFAULT_FPIC] = value }
    }

    suspend fun updateDarkTheme(value: Boolean) {
        context.dataStore.edit { it[KEY_DARK_THEME] = value }
    }

    suspend fun updateDynamicColor(value: Boolean) {
        context.dataStore.edit { it[KEY_DYNAMIC_COLOR] = value }
    }

    suspend fun updateNdkCustomPath(path: String) {
        context.dataStore.edit { it[KEY_NDK_CUSTOM_PATH] = path }
    }

    suspend fun updateProjectDir(path: String) {
        context.dataStore.edit { it[KEY_PROJECT_DIR] = path }
    }

    suspend fun updateIncludePaths(paths: List<String>) {
        context.dataStore.edit { it[KEY_INCLUDE_PATHS] = paths.joinToString("\n") }
    }

    suspend fun updateLibraryPaths(paths: List<String>) {
        context.dataStore.edit { it[KEY_LIBRARY_PATHS] = paths.joinToString("\n") }
    }

    suspend fun updateLinkLibraries(libs: List<String>) {
        context.dataStore.edit { it[KEY_LINK_LIBRARIES] = libs.joinToString("\n") }
    }

    suspend fun updateDefaultBuildMethod(method: BuildMethod) {
        context.dataStore.edit { it[KEY_DEFAULT_BUILD_METHOD] = method.name }
    }

    suspend fun updateDefaultOutputType(type: OutputType) {
        context.dataStore.edit { it[KEY_DEFAULT_OUTPUT_TYPE] = type.name }
    }

    // ✅ 3. 保存 GitHub 代理（新增）
    suspend fun updateGithubProxyUrl(url: String) {
        context.dataStore.edit { it[KEY_GITHUB_PROXY_URL] = url.trim() }
    }

    suspend fun updateHostToolsRepoUrl(url: String) {
        context.dataStore.edit { it[KEY_HOST_TOOLS_REPO_URL] = url.trim() }
    }
}

/** 默认 GitHub 代理镜像 */
const val DEFAULT_GITHUB_PROXY_URL = "https://ghproxy.imciel.com/"

/** 默认 Host Tools 源：清华 TUNA 的 Termux 镜像（目录结构与官方 packages.termux.dev 一致） */
const val DEFAULT_HOST_TOOLS_REPO_URL = "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main"

/**
 * 应用全部用户设置。
 */
data class AppSettings(
    val outputDir: String,
    val defaultAbi: Abi,
    val defaultMinApi: Int,
    val defaultOptimization: OptimizationLevel,
    val defaultFPic: Boolean,
    val darkTheme: Boolean,
    val dynamicColor: Boolean,
    val ndkCustomPath: String,
    val projectDir: String,
    val githubProxyUrl: String = DEFAULT_GITHUB_PROXY_URL,
    val hostToolsRepoUrl: String = DEFAULT_HOST_TOOLS_REPO_URL,
    val includePaths: List<String>,
    val libraryPaths: List<String>,
    val linkLibraries: List<String>,
    val defaultBuildMethod: BuildMethod = BuildMethod.DEFAULT,
    val defaultOutputType: OutputType = OutputType.DEFAULT
)
