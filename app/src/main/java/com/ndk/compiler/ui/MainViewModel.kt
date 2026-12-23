package com.ndk.compiler.ui

import com.ndk.compiler.ndk.toolchain.NdkManager
import com.ndk.compiler.ndk.toolchain.HostToolsManager
import com.ndk.compiler.ndk.toolchain.NdkDownloader
import com.ndk.compiler.ndk.build.TaskScheduler

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ndk.compiler.NdkCompilerApp
import com.ndk.compiler.di.AppContainer
import com.ndk.compiler.data.model.Abi
import com.ndk.compiler.data.model.BuildLog
import com.ndk.compiler.data.model.BuildMethod
import com.ndk.compiler.data.model.CompileConfig
import com.ndk.compiler.data.model.CompileTask
import com.ndk.compiler.data.model.OptimizationLevel
import com.ndk.compiler.data.model.OutputType
import com.ndk.compiler.data.model.ProjectInfo
import com.ndk.compiler.data.model.ProjectTemplate
import com.ndk.compiler.data.model.SourceLanguage
import com.ndk.compiler.data.repository.ProjectBuildConfig
import com.ndk.compiler.ndk.project.BuildSystemDetector
import com.ndk.compiler.data.model.NdkState
import com.ndk.compiler.data.model.NdkVersion
import com.ndk.compiler.data.model.HostToolsState
import com.ndk.compiler.ndk.toolchain.PermissionHelper
import com.ndk.compiler.data.model.SdkState
import com.ndk.compiler.util.LogStore
import com.ndk.compiler.util.PathUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 主 ViewModel，管理编辑器、编译、NDK、设置等全部状态。
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val container: AppContainer = (application as NdkCompilerApp).container

    // ---------- NDK 状态 ----------
    val ndkState: StateFlow<NdkState> = container.ndkManager.state
    val availableNdkVersions: List<NdkVersion> = container.ndkManager.availableVersions

    private val _isDownloading = MutableStateFlow(false)
    val isDownloading: StateFlow<Boolean> = _isDownloading.asStateFlow()

    /** 已安装的 NDK 版本列表（支持多版本共存与切换） */
    private val _installedNdkVersions = MutableStateFlow<List<com.ndk.compiler.data.model.InstalledNdkInfo>>(emptyList())
    val installedNdkVersions: StateFlow<List<com.ndk.compiler.data.model.InstalledNdkInfo>> = _installedNdkVersions.asStateFlow()

    /** NDK 安装/工具链权限修复日志（下载解压、符号链接包装转换、权限设置） */
    private val _installLogs = MutableStateFlow<List<String>>(emptyList())
    val installLogs: StateFlow<List<String>> = _installLogs.asStateFlow()

    // ---------- 编译任务 ----------
    val tasks: StateFlow<List<CompileTask>> = container.taskScheduler.tasks
    val currentTask: StateFlow<CompileTask?> = container.taskScheduler.currentTask
    val liveLogs: StateFlow<List<BuildLog>> = container.taskScheduler.liveLogs

    // ---------- 设置 ----------
    val settings = container.settingsRepository.settings.stateIn(
        viewModelScope, SharingStarted.Eagerly, null
    )

    // ---------- 编辑器状态 ----------
    private val _currentFilePath = MutableStateFlow<String?>(null)
    val currentFilePath: StateFlow<String?> = _currentFilePath.asStateFlow()

    private val _fileList = MutableStateFlow<List<File>>(emptyList())
    val fileList: StateFlow<List<File>> = _fileList.asStateFlow()

    // ---------- SDK 状态 ----------
    val sdkState: StateFlow<SdkState> = container.sdkManager.state

    // ---------- Host Tools 状态 ----------
    val hostToolsState: StateFlow<HostToolsState> = container.hostToolsManager.state

    /** Host Tools 推荐安装的额外包列表（UI 展示用） */
    val hostToolsRecommendedPackages: List<String> = HostToolsManager.RECOMMENDED_PACKAGES

    // ---------- 编译配置 ----------
    private val _compileConfig = MutableStateFlow(CompileConfig())
    val compileConfig: StateFlow<CompileConfig> = _compileConfig.asStateFlow()

    // ---------- 选中的编译源文件 ----------
    private val _selectedSourceFiles = MutableStateFlow<Set<String>>(emptySet())
    val selectedSourceFiles: StateFlow<Set<String>> = _selectedSourceFiles.asStateFlow()

    // ---------- Snackbar 消息 ----------
    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _currentProjectDir = MutableStateFlow(com.ndk.compiler.util.PathUtils.projectsDir)
    val currentProjectDir: StateFlow<File> = _currentProjectDir.asStateFlow()

    /**
     * 项目根目录（用户通过「项目路径」对话框显式设置的路径）。
     *
     * 与 [currentProjectDir] 的区别：
     * - [projectRootDir] 是导航的上限，用户无法通过「返回上级」越过此目录。
     * - [currentProjectDir] 是当前所在目录，随用户进入/返回子目录而变化。
     *
     * 设置私有目录时根目录为 projectsDir；设置外部存储路径（如
     * /storage/emulated/0/NdkCompile/Projects）时根目录为该路径本身，
     * 不再允许回到 /storage/emulated/0 等上级目录。
     */
    private val _projectRootDir = MutableStateFlow(com.ndk.compiler.util.PathUtils.projectsDir)
    val projectRootDir: StateFlow<File> = _projectRootDir.asStateFlow()

    /** 标记项目目录是否已从持久化设置恢复，避免后续设置变更覆盖用户手动切换的目录 */
    private var projectDirRestored = false

    /** projectsDir 下的一级子目录，由 [refreshProjects] 重新扫描 */
    private val _projects = MutableStateFlow<List<ProjectInfo>>(emptyList())
    val projects: StateFlow<List<ProjectInfo>> = _projects.asStateFlow()

    /** 模板项目创建结果，供模板页判断成功/失败并决定是否返回 */
    data class TemplateCreateResult(
        val success: Boolean,
        val projectPath: String?
    )

    private val _templateCreateResult = MutableStateFlow<TemplateCreateResult?>(null)
    val templateCreateResult: StateFlow<TemplateCreateResult?> = _templateCreateResult.asStateFlow()

    fun clearTemplateCreateResult() {
        _templateCreateResult.value = null
    }

    init {
        refreshFileList()
        refreshProjects()
        refreshInstalledNdkVersions()

        // 从持久化存储恢复历史安装日志（退出 App 后重新打开不丢失）
        // 编译日志的恢复由 TaskScheduler 自身在 init 中完成（它持有 _liveLogs）
        val restoredInstallLogs = com.ndk.compiler.util.LogStore.loadInstallLogs(getApplication())
        if (restoredInstallLogs.isNotEmpty()) {
            _installLogs.value = restoredInstallLogs
        }

        // 同步设置到编译配置
        viewModelScope.launch {
            settings.collect { s ->
                if (s != null) {
                    // 全局默认配置只在首次加载时应用一次；之后以各项目自己的 .ndkcompiler.json 为准
                    if (!projectDirRestored) {
                        projectDirRestored = true
                        // 根据持久化的构建方式调整默认输出文件名
                        // 避免重启后 JAVAC 模式仍显示 libnative.so
                        val adjustedOutputName = when (s.defaultBuildMethod) {
                            BuildMethod.JAVAC -> "classes.dex"
                            BuildMethod.JNI -> "libnative.so"
                            else -> "libnative.so"
                        }
                        _compileConfig.value = _compileConfig.value.copy(
                            abi = s.defaultAbi,
                            minApi = s.defaultMinApi,
                            optimization = s.defaultOptimization,
                            fPIC = s.defaultFPic,
                            outputDirectory = s.outputDir,
                            includePaths = s.includePaths,
                            libraryPaths = s.libraryPaths,
                            linkLibraries = s.linkLibraries,
                            buildMethod = s.defaultBuildMethod,
                            outputType = s.defaultOutputType,
                            outputName = adjustedOutputName
                        )
                        // 从持久化设置恢复项目根目录与当前目录（支持 /sdcard/ 等外部路径）
                        val restored = if (s.projectDir.isNotBlank()) File(s.projectDir) else null
                        if (restored != null && restored.isDirectory) {
                            _projectRootDir.value = restored
                            _currentProjectDir.value = restored
                            refreshFileList()
                        }
                        restoreProjectConfig(_projectRootDir.value)
                    }
                    // 同步自定义 NDK 路径
                    container.ndkManager.customNdkPath = s.ndkCustomPath
                    container.ndkManager.detectInstalledNdk()
                }
            }
        }
        // 收集 NdkDownloader 的安装日志，统一暴露给 UI
        viewModelScope.launch {
            container.ndkDownloader.installLogs.collect { logs ->
                _installLogs.value = logs
            }
        }
    }

    // ==================== 文件操作 ====================

    fun refreshFileList() {
        viewModelScope.launch {
            _fileList.value = container.fileRepository.listSourceFiles(_currentProjectDir.value)
            // 验证当前打开的文件是否仍然存在
            val currentPath = _currentFilePath.value
            if (currentPath != null && !File(currentPath).exists()) {
                _currentFilePath.value = null
            }
            // 清理选中的源文件中不存在的
            _selectedSourceFiles.value = _selectedSourceFiles.value.filter {
                File(it).exists()
            }.toSet()
        }
    }

    /**
     * 切换当前项目目录（导航操作）。
     *
     * 仅更新当前所在目录，不改变项目根目录，也不持久化。
     * 用于用户进入子文件夹或返回上级目录的场景。
     *
     * 如需显式修改项目根目录（如通过「项目路径」对话框），请使用 [changeProjectRoot]。
     */
    fun setProjectDir(dir: File) {
        // 目录不存在时自动创建（支持 /sdcard/ 等外部路径）
        if (!dir.exists()) {
            if (!dir.mkdirs()) {
                _snackbarMessage.value = "无法创建目录: ${dir.absolutePath}，请检查路径和权限"
                return
            }
        }
        if (!dir.isDirectory) {
            _snackbarMessage.value = "路径不是目录: ${dir.absolutePath}"
            return
        }
        _currentProjectDir.value = dir
        refreshFileList()
    }

    /**
     * 修改项目根目录（显式设置项目路径）。
     *
     * 同时更新项目根目录与当前目录，并持久化到设置中，重启 App 后自动恢复。
     * 设置后导航上限即为此目录，用户无法通过「返回上级」越过它。
     *
     * @param dir 新的项目根目录
     */
    fun changeProjectRoot(dir: File) {
        // 目录不存在时自动创建（支持 /sdcard/ 等外部路径）
        if (!dir.exists()) {
            if (!dir.mkdirs()) {
                _snackbarMessage.value = "无法创建目录: ${dir.absolutePath}，请检查路径和权限"
                return
            }
        }
        if (!dir.isDirectory) {
            _snackbarMessage.value = "路径不是目录: ${dir.absolutePath}"
            return
        }
        _projectRootDir.value = dir
        _currentProjectDir.value = dir
        refreshFileList()
        restoreProjectConfig(dir)
        // 持久化项目根目录路径，重启 App 后自动恢复
        viewModelScope.launch {
            container.settingsRepository.updateProjectDir(dir.absolutePath)
        }
    }

    // ==================== 项目管理 ====================

    /**
     * 重新扫描 projectsDir 下的一级子目录，更新 [projects]。
     */
    fun refreshProjects() {
        viewModelScope.launch {
            _projects.value = withContext(Dispatchers.IO) { scanProjects() }
        }
    }

    private fun scanProjects(): List<ProjectInfo> {
        return PathUtils.projectsDir.listFiles()
            ?.filter { it.isDirectory }
            ?.map { dir ->
                var fileCount = 0
                var newest = dir.lastModified()
                dir.walkTopDown().forEach { f ->
                    if (f.isFile) {
                        fileCount++
                        if (f.lastModified() > newest) newest = f.lastModified()
                    }
                }
                ProjectInfo(
                    name = dir.name,
                    path = dir.absolutePath,
                    lastModified = newest,
                    fileCount = fileCount
                )
            }
            ?.sortedByDescending { it.lastModified }
            ?: emptyList()
    }

    /** 打开项目：项目目录即项目根目录，同时持久化。 */
    fun openProject(project: ProjectInfo) {
        changeProjectRoot(File(project.path))
    }

    /** 递归删除项目目录。 */
    fun deleteProject(project: ProjectInfo) {
        viewModelScope.launch {
            val target = File(project.path)
            val deleted = withContext(Dispatchers.IO) { PathUtils.deleteRecursively(target) }
            if (!deleted) {
                _snackbarMessage.value = "删除项目失败: ${project.name}"
                return@launch
            }
            if (isInsideDir(_projectRootDir.value, target)) {
                _projectRootDir.value = PathUtils.projectsDir
                container.settingsRepository.updateProjectDir(PathUtils.projectsDir.absolutePath)
            }
            if (isInsideDir(_currentProjectDir.value, target)) {
                _currentProjectDir.value = _projectRootDir.value
            }
            val opened = _currentFilePath.value
            if (opened != null && isInsideDir(File(opened), target)) {
                _currentFilePath.value = null
            }
            _selectedSourceFiles.value = _selectedSourceFiles.value
                .filterNot { isInsideDir(File(it), target) }
                .toSet()
            refreshFileList()
            refreshProjects()
            _snackbarMessage.value = "已删除项目: ${project.name}"
        }
    }

    /** 重命名项目目录，并同步当前已打开项目的路径。 */
    fun renameProject(project: ProjectInfo, newName: String) {
        val safeName = newName.trim()
        if (!safeName.matches(Regex("^\\p{L}[\\p{L}\\p{N}_]*$"))) {
            _snackbarMessage.value = "名称须以字母（含中文）开头，仅允许字母、数字、下划线"
            return
        }
        if (safeName == project.name) return
        viewModelScope.launch {
            val src = File(project.path)
            val dest = File(PathUtils.projectsDir, safeName)
            if (dest.exists()) {
                _snackbarMessage.value = "项目已存在: $safeName"
                return@launch
            }
            val renamed = withContext(Dispatchers.IO) { src.renameTo(dest) }
            if (!renamed) {
                _snackbarMessage.value = "重命名失败: ${project.name}"
                return@launch
            }
            val oldPrefix = src.absolutePath
            val newPrefix = dest.absolutePath
            fun remap(file: File): File {
                if (!isInsideDir(file, src)) return file
                return File(newPrefix + file.absolutePath.removePrefix(oldPrefix))
            }
            val newRoot = remap(_projectRootDir.value)
            if (newRoot != _projectRootDir.value) {
                _projectRootDir.value = newRoot
                container.settingsRepository.updateProjectDir(newRoot.absolutePath)
            }
            _currentProjectDir.value = remap(_currentProjectDir.value)
            val opened = _currentFilePath.value
            if (opened != null) {
                val remapped = remap(File(opened)).absolutePath
                if (remapped != opened) _currentFilePath.value = remapped
            }
            _selectedSourceFiles.value = _selectedSourceFiles.value
                .map { remap(File(it)).absolutePath }
                .toSet()
            refreshFileList()
            refreshProjects()
            _snackbarMessage.value = "已重命名为: $safeName"
        }
    }

    private fun isInsideDir(file: File, dir: File): Boolean {
        val dirPath = dir.absolutePath
        val filePath = file.absolutePath
        return filePath == dirPath || filePath.startsWith("$dirPath/")
    }

    // ==================== 项目导入 ====================

    private val _isImporting = MutableStateFlow(false)
    val isImporting: StateFlow<Boolean> = _isImporting.asStateFlow()

    fun importProjectFromDirectory(sourceDir: File) = importProject(null) {
        container.projectImporter.importDirectory(sourceDir, PathUtils.projectsDir)
    }

    fun importProjectFromArchive(archive: File) = importProject(archive) {
        container.projectImporter.importArchive(archive, PathUtils.projectsDir)
    }

    fun importProjectFromGit(url: String) = importProject(null) {
        container.projectImporter.importGit(url, PathUtils.projectsDir)
    }

    private fun importProject(tempFile: File?, block: suspend () -> Result<File>) {
        if (_isImporting.value) return
        _isImporting.value = true
        viewModelScope.launch {
            val result = try {
                block()
            } finally {
                tempFile?.delete()
                _isImporting.value = false
            }
            result.fold(
                onSuccess = { dir ->
                    refreshProjects()
                    // changeProjectRoot 会加载/推断项目级构建配置
                    changeProjectRoot(dir)
                    BuildSystemDetector.detect(dir)?.let {
                        _snackbarMessage.value = "已导入项目: ${dir.name}（${it.method.displayName}）"
                    } ?: run {
                        _snackbarMessage.value = "已导入项目: ${dir.name}"
                    }
                },
                onFailure = { _snackbarMessage.value = "导入失败: ${it.message}" }
            )
        }
    }

    fun showMessage(message: String) {
        _snackbarMessage.value = message
    }

    // ==================== 项目级构建配置 ====================

    /**
     * 载入项目级构建配置：存在 .ndkcompiler.json 时直接恢复，
     * 否则按目录结构识别一次并写入。
     */
    private fun restoreProjectConfig(dir: File) {
        val saved = container.projectConfigRepository.load(dir)
        if (saved != null) {
            applySavedProjectConfig(saved)
            ensureMakeForNdkBuild()
            return
        }
        if (dir == PathUtils.projectsDir) return
        val detected = BuildSystemDetector.detect(dir) ?: return
        _compileConfig.value = _compileConfig.value.copy(
            buildMethod = detected.method,
            buildFileDir = detected.buildFileDir,
            ndkBuildFileDir = detected.ndkBuildFileDir,
            outputName = defaultOutputName(detected.method)
        )
        persistProjectConfigAsync()
        ensureMakeForNdkBuild()
    }

    /**
     * ndk-build 依赖 make：NDK 自带的 prebuilt make 或 Host Tools 的 make 均可。
     */
    private fun hasMakeForNdkBuild(): Boolean {
        if (container.hostToolsManager.isInstalled() && container.hostToolsManager.hasTool("make")) return true
        val ndkPath = (container.ndkManager.state.value as? NdkState.Installed)?.ndkPath ?: return false
        val prebuilt = File(ndkPath, "prebuilt")
        return prebuilt.listFiles()?.any { File(it, "bin/make").exists() } == true
    }

    /**
     * 当前项目为 ndk-build 且缺少 make 时，提示并自动安装 Host Tools 的 make 包。
     */
    private fun ensureMakeForNdkBuild() {
        if (_compileConfig.value.buildMethod != BuildMethod.NDK_BUILD) return
        if (hasMakeForNdkBuild()) return
        if (!container.hostToolsManager.isInstalled()) {
            _snackbarMessage.value = "ndk-build 需要 make：请先在 设置 → Host Tools 管理 中安装 Host Tools"
            return
        }
        _snackbarMessage.value = "ndk-build 需要 make，正在自动安装..."
        installAdditionalPackages(listOf("make"))
    }

    private fun applySavedProjectConfig(saved: ProjectBuildConfig) {
        val current = _compileConfig.value
        val method = runCatching { BuildMethod.valueOf(saved.buildMethod) }.getOrNull()
        val abi = runCatching { Abi.valueOf(saved.abi) }.getOrNull()
        _compileConfig.value = current.copy(
            buildMethod = method ?: current.buildMethod,
            buildFileDir = saved.buildFileDir,
            ndkBuildFileDir = saved.ndkBuildFileDir,
            abi = abi ?: current.abi,
            minApi = if (saved.minApi > 0) saved.minApi else current.minApi,
            outputName = saved.outputName.ifBlank { current.outputName }
        )
    }

    private fun defaultOutputName(method: BuildMethod): String =
        if (method == BuildMethod.JAVAC) "classes.dex" else "libnative.so"

    private fun persistProjectConfigAsync() {
        // 配置属于项目根目录，当前目录可能已进入子文件夹
        val dir = _projectRootDir.value
        val config = _compileConfig.value
        viewModelScope.launch(Dispatchers.IO) {
            container.projectConfigRepository.save(
                dir,
                ProjectBuildConfig(
                    buildMethod = config.buildMethod.name,
                    buildFileDir = config.buildFileDir,
                    ndkBuildFileDir = config.ndkBuildFileDir,
                    abi = config.abi.name,
                    minApi = config.minApi,
                    outputName = config.outputName
                )
            )
        }
    }

    /**
     * 创建文件夹。
     */
    fun createFolder(folderName: String) {
        viewModelScope.launch {
            val dir = _currentProjectDir.value
            val folder = File(dir, folderName)
            if (folder.exists()) {
                _snackbarMessage.value = "文件夹已存在: ${folder.name}"
            } else if (folder.mkdirs()) {
                refreshFileList()
                _snackbarMessage.value = "已创建文件夹: ${folder.name}"
            } else {
                _snackbarMessage.value = "创建文件夹失败，请检查路径权限"
            }
        }
    }

    /** 记录当前选中的文件（提交编译时作为未选源文件时的后备）。 */
    fun openFile(path: String) {
        viewModelScope.launch {
            val file = File(path)
            if (!file.exists()) {
                _snackbarMessage.value = "文件不存在: ${file.name}"
                return@launch
            }
            _currentFilePath.value = path
        }
    }

    fun createNewFile(fileName: String, language: SourceLanguage) {
        viewModelScope.launch {
            val dir = _currentProjectDir.value
            val file = container.fileRepository.createUniqueFile(dir, fileName)
            // 按文件后缀 / 文件名选择 assets/snippets 下的代码骨架
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val snippetName = when (ext) {
                "h" -> "header.h"
                "hpp" -> "header.hpp"
                "c" -> "c.c"
                "cpp", "cc", "cxx", "c++" -> "cpp.cpp"
                else -> ""
            }
            val mkSnippet = when (fileName.lowercase()) {
                "android.mk" -> "android.mk"
                "application.mk" -> "application.mk"
                else -> ""
            }
            val finalSnippet = snippetName.ifEmpty { mkSnippet }
            val content = if (finalSnippet.isEmpty()) "" else container.templateManager.snippet(finalSnippet)
            container.fileRepository.writeText(file, content)
            refreshFileList()
            openFile(file.absolutePath)
            _snackbarMessage.value = "已创建: ${file.name}"
        }
    }

    fun deleteFile(file: File) {
        viewModelScope.launch {
            // 文件夹递归删除，普通文件直接删除
            val success = if (file.isDirectory) {
                com.ndk.compiler.util.PathUtils.deleteRecursively(file)
            } else {
                container.fileRepository.delete(file)
            }
            if (success) {
                // 检查当前打开的文件是否在被删除的文件/文件夹内
                val currentPath = _currentFilePath.value
                if (currentPath != null) {
                    val deletedPath = file.absolutePath
                    if (currentPath == deletedPath ||
                        currentPath.startsWith("$deletedPath/")) {
                        _currentFilePath.value = null
                    }
                }
                // 清理选中源文件中被删除的
                val deletedPath = file.absolutePath
                _selectedSourceFiles.value = _selectedSourceFiles.value.filterNot {
                    it == deletedPath || it.startsWith("$deletedPath/")
                }.toSet()
                refreshFileList()
                _snackbarMessage.value = "已删除: ${file.name}"
            } else {
                _snackbarMessage.value = "删除失败: ${file.name}"
            }
        }
    }

    fun importFile(uri: Uri) {
        viewModelScope.launch {
            val file = container.fileRepository.importFromUri(uri, _currentProjectDir.value)
            if (file != null) {
                refreshFileList()
                _snackbarMessage.value = "已导入: ${file.name}"
            } else {
                _snackbarMessage.value = "导入失败"
            }
        }
    }

    // ==================== 编译配置 ====================

    fun updateCompileConfig(config: CompileConfig) {
        _compileConfig.value = config
        persistProjectConfigAsync()
    }

    /**
     * 更新头文件搜索路径并持久化（重启 App 后不丢失）。
     */
    fun updateIncludePaths(paths: List<String>) {
        _compileConfig.value = _compileConfig.value.copy(includePaths = paths)
        viewModelScope.launch {
            container.settingsRepository.updateIncludePaths(paths)
        }
    }

    /**
     * 更新库搜索路径与链接库并持久化（重启 App 后不丢失）。
     */
    fun updateLibraryConfig(libPaths: List<String>, libs: List<String>) {
        _compileConfig.value = _compileConfig.value.copy(
            libraryPaths = libPaths,
            linkLibraries = libs
        )
        viewModelScope.launch {
            container.settingsRepository.updateLibraryPaths(libPaths)
            container.settingsRepository.updateLinkLibraries(libs)
        }
    }

    /**
     * 更新输出类型并持久化。
     */
    fun updateOutputType(type: OutputType) {
        _compileConfig.value = _compileConfig.value.copy(outputType = type)
        viewModelScope.launch {
            container.settingsRepository.updateDefaultOutputType(type)
        }
    }

    /**
     * 更新构建方式并持久化。
     * 选择 JAVAC 时自动切换输出类型为 DEX，输出名为 classes.dex。
     * 选择 JNI 时保持当前语言设置（混合编译需要 C/C++ 和 Java 文件）。
     */
    fun updateBuildMethod(method: BuildMethod) {
        val current = _compileConfig.value
        _compileConfig.value = when (method) {
            BuildMethod.JAVAC -> current.copy(
                buildMethod = method,
                outputType = OutputType.DEX,
                outputName = if (current.outputName.isBlank() ||
                    current.outputName.endsWith(".so") ||
                    current.outputName.endsWith(".a")) "classes.dex" else current.outputName,
                language = SourceLanguage.JAVA
            )
            BuildMethod.JNI -> current.copy(
                buildMethod = method,
                outputType = OutputType.SHARED_LIBRARY,
                outputName = if (current.outputName.isBlank() ||
                    current.outputName == "classes.dex") "libnative.so" else current.outputName
            )
            else -> current.copy(buildMethod = method)
        }
        viewModelScope.launch {
            container.settingsRepository.updateDefaultBuildMethod(method)
        }
        persistProjectConfigAsync()
    }

    /**
     * 更新静态库 (.a) 链接列表。
     */
    fun updateStaticLibraries(libs: List<String>) {
        _compileConfig.value = _compileConfig.value.copy(staticLibraries = libs)
    }

    // ---------- Java/Dex 专用配置 ----------

    /** 更新第三方 jar 包列表 */
    fun updateJarLibraries(jars: List<String>) {
        _compileConfig.value = _compileConfig.value.copy(jarLibraries = jars)
    }

    fun toggleSourceFile(path: String) {
        val current = _selectedSourceFiles.value.toMutableSet()
        if (path in current) current.remove(path) else current.add(path)
        _selectedSourceFiles.value = current
    }

    fun selectAllSourceFiles() {
        // 仅选择文件（排除文件夹），文件夹不可作为编译源
        _selectedSourceFiles.value = _fileList.value
            .filter { it.isFile }
            .map { it.absolutePath }
            .toSet()
    }

    fun clearSelectedSourceFiles() {
        _selectedSourceFiles.value = emptySet()
    }

    // ==================== 编译任务 ====================

    fun submitCompile() {
        val config = _compileConfig.value
        // ndk-build 依赖 make，缺失时先补装，避免任务必然失败
        if (config.buildMethod == BuildMethod.NDK_BUILD && !hasMakeForNdkBuild()) {
            ensureMakeForNdkBuild()
            return
        }
        var sourceFiles = _selectedSourceFiles.value.toList()

        // CMake / ndk-build / Autotools / Perl Configure / Meson / Make 方式由构建脚本管理源码，无需手动选择源文件
        val scriptDrivenMethods = setOf(
            BuildMethod.CMAKE, BuildMethod.NDK_BUILD,
            BuildMethod.AUTOTOOLS, BuildMethod.PERL_CONFIGURE,
            BuildMethod.MESON, BuildMethod.MAKE
        )
        if (config.buildMethod !in scriptDrivenMethods) {
            if (sourceFiles.isEmpty()) {
                _currentFilePath.value?.let { sourceFiles = sourceFiles + it }
            }
            if (sourceFiles.isEmpty()) {
                _snackbarMessage.value = "请先选择源文件"
                return
            }
        }

        val finalConfig = config.copy(
            projectDir = _currentProjectDir.value.absolutePath,
            buildFileDir = if (config.buildFileDir.isNotBlank()) config.buildFileDir
                          else _currentProjectDir.value.absolutePath,
            projectName = _projectRootDir.value.name
        )
        val taskName = when (config.buildMethod) {
            BuildMethod.CLANG -> sourceFiles.joinToString(", ") { File(it).name }
            BuildMethod.CMAKE -> "cmake (${File(finalConfig.buildFileDir).name})"
            BuildMethod.NDK_BUILD -> "ndk-build (${File(finalConfig.buildFileDir).name})"
            BuildMethod.AUTOTOOLS -> "autotools (${File(finalConfig.buildFileDir).name})"
            BuildMethod.PERL_CONFIGURE -> "perl-configure (${File(finalConfig.buildFileDir).name})"
            BuildMethod.MESON -> "meson (${File(finalConfig.buildFileDir).name})"
            BuildMethod.MAKE -> "make (${File(finalConfig.buildFileDir).name})"
            BuildMethod.JAVAC -> sourceFiles.joinToString(", ") { File(it).name }
            BuildMethod.JNI -> "jni (${sourceFiles.joinToString(", ") { File(it).name }})"
        }
        val task = CompileTask(
            name = taskName,
            sourceFiles = sourceFiles,
            config = finalConfig
        )
        container.taskScheduler.submit(task)
        _snackbarMessage.value = "编译任务已加入队列"
    }

    fun cancelTask(taskId: String) {
        container.taskScheduler.cancel(taskId)
    }

    // ==================== NDK 管理 ====================

    fun downloadNdk(version: NdkVersion) {
        if (_isDownloading.value) return
        _isDownloading.value = true
        viewModelScope.launch {
            val result = container.ndkDownloader.downloadAndExtract(version)
            _isDownloading.value = false
            // 下载完成后持久化 customNdkPath（NdkDownloader 已设置到内存）
            val activePath = (container.ndkManager.state.value as? NdkState.Installed)?.ndkPath
            if (activePath != null) {
                container.settingsRepository.updateNdkCustomPath(activePath.absolutePath)
            }
            refreshInstalledNdkVersions()
            result.fold(
                onSuccess = { _snackbarMessage.value = "NDK 安装成功" },
                onFailure = { _snackbarMessage.value = "NDK 安装失败: ${it.message}" }
            )
        }
    }

    fun cancelNdkDownload() {
        container.ndkDownloader.cancel()
    }

    // ==================== SDK 管理 ====================

    /**
     * 下载并解压 Android SDK（含 cmake + ninja）。
     */
    fun downloadSdk() {
        if (sdkState.value is SdkState.Downloading || sdkState.value is SdkState.Extracting) return
        viewModelScope.launch {
            val result = container.sdkDownloader.downloadAndExtract()
            // 下载完成后关联 SDK 路径到 NDK 管理器
            container.sdkManager.getInstalledSdkPath()?.let {
                container.ndkManager.setSdkInstallDir(it)
            }
            result.fold(
                onSuccess = { _snackbarMessage.value = "SDK 安装成功，cmake 已可用" },
                onFailure = { _snackbarMessage.value = "SDK 安装失败: ${it.message}" }
            )
        }
    }

    /**
     * 卸载 SDK。
     */
    fun uninstallSdk() {
        container.sdkManager.uninstall()
        container.ndkManager.setSdkInstallDir(null)
        _snackbarMessage.value = "SDK 已卸载"
    }

    // ==================== Host Tools 管理 ====================

    /**
     * 下载并安装 Host Tools（Git / Meson / Python）。
     *
     * 从 Termux 官方软件源下载预编译 .deb 包，解压到应用私有目录。
     * 安装后 CMake 构建过程中可直接调用 git clone、meson 等命令。
     */
    fun downloadHostTools() {
        if (hostToolsState.value is HostToolsState.Downloading ||
            hostToolsState.value is HostToolsState.Extracting ||
            hostToolsState.value is HostToolsState.Configuring) return
        viewModelScope.launch {
            val result = container.hostToolsDownloader.downloadAndExtract()
            result.fold(
                onSuccess = { _snackbarMessage.value = "Host Tools 安装成功，Git/Meson 已可用" },
                onFailure = { _snackbarMessage.value = "Host Tools 安装失败: ${it.message}" }
            )
        }
    }

    /**
     * 卸载 Host Tools。
     */
    fun uninstallHostTools() {
        container.hostToolsManager.uninstall()
        _snackbarMessage.value = "Host Tools 已卸载"
    }

    /**
     * 安装额外的 Termux 工具包。
     *
     * 在已有 Host Tools 安装基础上增量安装指定包及其依赖。
     * 适用于用户构建项目时发现需要额外工具（如 make、gawk、pkg-config）的场景。
     *
     * @param packageNames 要安装的包名列表
     */
    fun installAdditionalPackages(packageNames: List<String>) {
        if (hostToolsState.value is HostToolsState.Downloading ||
            hostToolsState.value is HostToolsState.Extracting ||
            hostToolsState.value is HostToolsState.Configuring) {
            _snackbarMessage.value = "正在处理中，请稍候..."
            return
        }
        if (!container.hostToolsManager.isInstalled()) {
            _snackbarMessage.value = "请先安装 Host Tools"
            return
        }
        viewModelScope.launch {
            val result = container.hostToolsDownloader.installAdditionalPackages(packageNames)
            result.fold(
                onSuccess = { installed ->
                    _snackbarMessage.value = if (installed.isEmpty()) {
                        "所有包已安装，无需重复安装"
                    } else {
                        "已安装: ${installed.joinToString()}"
                    }
                },
                onFailure = { _snackbarMessage.value = "安装失败: ${it.message}" }
            )
        }
    }

    /**
     * 清空控制台所有日志（安装日志 + 编译输出日志）。
     */
    fun clearAllLogs() {
        _installLogs.value = emptyList()
        LogStore.clearInstallLogs(getApplication())
        container.taskScheduler.clearLogs()
    }

    fun refreshNdkState() {
        container.ndkManager.detectInstalledNdk()
        refreshInstalledNdkVersions()
    }

    /**
     * 刷新已安装的 NDK 版本列表。
     */
    fun refreshInstalledNdkVersions() {
        _installedNdkVersions.value = container.ndkManager.scanInstalledNdkVersions()
    }

    /**
     * 切换到指定的 NDK 版本。
     *
     * 设置 customNdkPath 指向目标版本路径，持久化到设置，然后重新检测 NDK 状态。
     * 切换后编译器将使用新版本的工具链。
     */
    fun switchNdkVersion(ndkPath: java.io.File) {
        viewModelScope.launch {
            container.ndkManager.customNdkPath = ndkPath.absolutePath
            container.settingsRepository.updateNdkCustomPath(ndkPath.absolutePath)
            container.ndkManager.detectInstalledNdk()
            refreshInstalledNdkVersions()
            _snackbarMessage.value = "已切换到 NDK: ${ndkPath.name}"
        }
    }

    /**
     * 删除指定的 NDK 版本目录。
     */
    fun deleteNdkVersion(ndkPath: java.io.File) {
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                com.ndk.compiler.util.PathUtils.deleteRecursively(ndkPath)
            }
            if (deleted) {
                // 如果删除的是当前激活版本，清除 customNdkPath
                val activePath = (container.ndkManager.state.value as? NdkState.Installed)?.ndkPath
                if (activePath == ndkPath) {
                    container.ndkManager.customNdkPath = ""
                    container.settingsRepository.updateNdkCustomPath("")
                }
                container.ndkManager.detectInstalledNdk()
                refreshInstalledNdkVersions()
                _snackbarMessage.value = "已删除 NDK: ${ndkPath.name}"
            } else {
                _snackbarMessage.value = "删除失败: ${ndkPath.name}"
            }
        }
    }

    /**
     * 手动修复已安装 NDK 工具链的符号链接包装与可执行权限。
     *
     * 委托至 [com.ndk.compiler.ndk.toolchain.NdkManager.fixExecutablePermissions]，
     * 内部通过 [PermissionHelper] 将丢失的符号链接（文本包装文件）转换为带 `exec -a` 的
     * shell 包装脚本，并设置可执行权限。日志写入 [installLogs] 供 UI 实时展示。
     */
    fun fixToolchainPermissions() {
        viewModelScope.launch {
            _installLogs.value = emptyList()
            val success = withContext(Dispatchers.IO) {
                container.ndkManager.fixExecutablePermissions(
                    object : PermissionHelper.PermissionListener {
                        override fun onLog(message: String) {
                            _installLogs.update { it + "[权限配置] $message" }
                        }
                    }
                )
            }
            // 持久化安装/修复日志，退出 App 后重新打开仍可查看
            com.ndk.compiler.util.LogStore.saveInstallLogs(
                getApplication(), _installLogs.value
            )
            _snackbarMessage.value =
                if (success) "工具链权限修复完成" else "工具链权限修复完成（部分文件失败）"
            container.ndkManager.detectInstalledNdk()
        }
    }

    // ==================== 模板项目 ====================

    fun createTemplateProject(template: ProjectTemplate, name: String) {
        _snackbarMessage.value = null
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    // 模板项目统一平铺在项目容器目录下，不随当前所在目录变化
                    container.templateManager.createProject(template, name, PathUtils.projectsDir)
                }
            } catch (e: Exception) {
                _snackbarMessage.value = "创建项目失败: ${e.message}"
                _templateCreateResult.value = TemplateCreateResult(
                    success = false,
                    projectPath = null
                )
                return@launch
            }
            changeProjectRoot(File(result.rootPath))
            refreshProjects()
            _snackbarMessage.value = "已创建项目: ${result.name}"
            _templateCreateResult.value = TemplateCreateResult(
                success = true,
                projectPath = result.rootPath
            )
        }
    }

    // ==================== 设置 ====================

    fun updateOutputDir(path: String) {
        viewModelScope.launch {
            container.settingsRepository.updateOutputDir(path)
        }
    }

    fun updateDefaultAbi(abi: Abi) {
        viewModelScope.launch { container.settingsRepository.updateDefaultAbi(abi) }
    }

    fun updateDefaultMinApi(api: Int) {
        viewModelScope.launch { container.settingsRepository.updateDefaultMinApi(api) }
    }

    fun updateDefaultOptimization(opt: OptimizationLevel) {
        viewModelScope.launch { container.settingsRepository.updateDefaultOptimization(opt) }
    }

fun updateGithubProxyUrl(url: String) {
    viewModelScope.launch {
        container.settingsRepository.updateGithubProxyUrl(url)
    }
}

    fun updateHostToolsRepoUrl(url: String) {
        viewModelScope.launch {
            container.settingsRepository.updateHostToolsRepoUrl(url)
        }
    }

    fun updateDarkTheme(value: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateDarkTheme(value) }
    }

    fun updateDynamicColor(value: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateDynamicColor(value) }
    }

    fun updateNdkCustomPath(path: String) {
        viewModelScope.launch { container.settingsRepository.updateNdkCustomPath(path) }
    }

    // ==================== UI 辅助 ====================

    fun dismissSnackbar() {
        _snackbarMessage.value = null
    }

    fun updateDefaultFPic(value: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateDefaultFPic(value) }
    }

}
