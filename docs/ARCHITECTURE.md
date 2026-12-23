# NdkCompiler 架构说明

本文说明项目分层、包结构、依赖规则与关键数据流。

## 1. 分层总览

```
ui.screens (Compose)
     │  观察 StateFlow / 调用 ViewModel 方法
     ▼
ui.MainViewModel
     ▼
di.AppContainer（唯一组合根，允许依赖所有层）
     ├── ndk.toolchain ─┐
     ├── ndk.build ─────┼─→ data.model / util
     ├── ndk.project ───┘
     └── data.repository ─→ data.model
```

依赖规则（由本次整理确立）：

| 层 | 允许依赖 | 禁止 |
|---|---|---|
| `data.model` | 仅标准库 | 任何内部包 |
| `data.repository` | `data.model` | `ndk.*`、`ui.*` |
| `ndk.*` | `data.model`、`util` | `data.repository`、`ui.*` |
| `ui.screens` | `data.model`、`ui.*`（ViewModel / theme）、`util` | `ndk.*` 实现类 |
| `di.AppContainer` | 所有层（组合根） | — |

## 2. 包结构

```
com.ndk.compiler/
├─ NdkCompilerApp.kt / MainActivity.kt  应用入口、Compose 导航
├─ navigation/Screen.kt                 路由定义（projects / project_detail / console / settings /
│                                        ndk_manager / sdk_manager / host_tools_manager /
│                                        templates / diagnostics/{taskId}）
├─ di/AppContainer.kt                   依赖注入容器（组合根）
├─ data/
│  ├─ model/                            纯数据模型与状态类型
│  │  ├─ Abi.kt CompileConfig.kt CompileTask.kt OutputType.kt TaskStatus.kt
│  │  ├─ BuildLog.kt (LogLevel / DiagnosticInfo / DiagnosticSeverity)
│  │  ├─ ProjectInfo.kt ProjectTemplate.kt
│  │  ├─ DownloadSettings.kt            下载配置快照（GitHub 代理 / Host Tools 源）
│  │  └─ NdkState.kt SdkState.kt HostToolsState.kt（含 NdkVersion / InstalledNdkInfo）
│  └─ repository/
│     ├─ SettingsRepository.kt          DataStore 设置持久化
│     ├─ FileRepository.kt              文件列表 / 新建 / 导入（SAF）
│     └─ ProjectConfigRepository.kt     项目级配置 <项目>/.ndkcompiler.json
├─ ndk/
│  ├─ toolchain/                        NdkManager / NdkDownloader / SdkManager / SdkDownloader /
│  │                                    HostToolsManager / HostToolsDownloader / PermissionHelper
│  ├─ build/                            CompilerEngine(+CompileResult) / JavaDexCompiler /
│  │                                    TaskScheduler / DependencyManager / LinkDependencyResolver /
│  │                                    IncrementalBuildManager / ClasspathUtils
│  └─ project/                          BuildSystemDetector / ProjectImporter / TemplateManager
├─ ui/
│  ├─ MainViewModel.kt                  唯一 ViewModel（暴露 StateFlow + 动作）
│  ├─ theme/                            Material 3 主题
│  └─ screens/                          Compose 页面与组件
└─ util/                                PathUtils / LogStore / StoragePermissionHelper
```

## 3. 各层职责

- **data.model**：不可变数据与状态。`CompileConfig`（构建方式/ABI/参数/输出等）、`CompileTask`
  （任务 + outputFiles/logs/diagnostics）、`BuildLog`+`DiagnosticInfo`、`ProjectInfo`、`DownloadSettings`，
  以及工具链状态 `NdkState` / `SdkState` / `HostToolsState`（UI 与引擎共用，放本层避免 UI 依赖引擎）。
- **data.repository**：持久化。`SettingsRepository`（DataStore：输出目录/代理/Host Tools 源/默认编译参数等）、
  `FileRepository`（目录枚举、建文件、SAF 导入）、`ProjectConfigRepository`（项目级构建配置）。
- **di.AppContainer**：组合根。构造所有单例；`init` 里 `PathUtils.init` + 一次工具链状态探测；
  通过 `downloadSettings()` 把设置层快照注入下载器，切断 `ndk → data.repository` 依赖。
- **ndk.toolchain**：工具链生命周期。NDK/SDK 的检测、下载、解压（tar.xz / zip）；Host Tools（Termux .deb +
  pip meson）；`PermissionHelper` 修复 NDK 符号链接 / wrapper。
- **ndk.build**：编译内核。`CompilerEngine` 按 `BuildMethod` 分发（Clang / CMake / ndk-build / Autotools /
  Perl Configure / Meson / Make）、`JavaDexCompiler`（ECJ + D8）；`TaskScheduler` 单任务模型（一次只保留
  一个任务，至多一个排队）；`DependencyManager`（pkg-config）、`LinkDependencyResolver`（DT_NEEDED）、
  `IncrementalBuildManager`（增量编译）。
- **ndk.project**：项目维度。`BuildSystemDetector`（按目录结构识别构建方式）、`ProjectImporter`
  （目录 / 压缩包 / git 导入）、`TemplateManager`（模板工程生成）。
- **ui**：`MainViewModel` 汇总各引擎 StateFlow 并暴露动作；`screens/` 只做渲染与转发。
- **util**：`PathUtils`（全部应用路径，含 `downloadExportDir = Download/NdkCompiler`）、`LogStore`
  （编译 / 安装日志持久化）、`StoragePermissionHelper`（存储权限检查 / 引导）。

## 4. 关键数据流

**编译**
`ProjectDetailScreen`「编译」→ `MainViewModel.submitCompile()` 组装 `CompileConfig`
（`projectDir / buildFileDir / projectName`）→ `CompileTask` → `TaskScheduler.submit()`（单任务：清掉排队中
的旧任务与已结束的旧结果）→ `CompilerEngine` / `JavaDexCompiler` → `task.outputFiles`；
成功时 `TaskScheduler.exportOutputsToDownload()` 复制到 `Download/NdkCompiler/<项目名>/`；
`tasks / currentTask / liveLogs` 三个 StateFlow 驱动「编译状态条」「控制台」「诊断页」。

**项目打开与导入**
`ProjectsScreen` → `openProject` / `importProjectFromDirectory|Archive|Git` → `ProjectImporter`
或 `TemplateManager` → `changeProjectRoot()` → `restoreProjectConfig()`（读 `<项目>/.ndkcompiler.json`，
没有则 `BuildSystemDetector.detect` 推断一次并落盘）→ 配置变化时 `persistProjectConfigAsync()` 回写。

**工具链下载**
`NdkDownloader` / `SdkDownloader` 用注入的 `DownloadSettings.githubProxyUrl` 拼 GitHub 代理镜像；
`HostToolsDownloader` 用 `DownloadSettings.hostToolsRepoUrl`（默认清华 TUNA，失败回退官方）下载 Termux
`.deb` 与 Packages 索引，meson 走 pip。

**导出目录跳转**
`ProjectDetailScreen` 状态条点击 → `openFolderInFileManager()` 依次尝试 DocumentsUI document / tree URI、
FileProvider URI、`file://`+`resource/folder`、`*/*`、`ACTION_VIEW_DOWNLOADS`；全部无匹配则弹框显示路径并
可复制。

## 5. 状态（StateFlow）一览（MainViewModel）

`settings`、`ndkState` / `installedNdkVersions` / `installLogs`、`sdkState`、`hostToolsState`、
`tasks` / `currentTask` / `liveLogs`、`compileConfig` / `selectedSourceFiles`、
`currentProjectDir` / `projectRootDir` / `fileList` / `projects`、
`snackbarMessage`、`isImporting`、`templateCreateResult`。

## 6. 扩展约定

- 新增构建方式：`BuildMethod` 枚举 → `CompilerEngine` 分支 → `CompileComponents` 配置面板。
- 新增设置项：`SettingsRepository`（key + `AppSettings` 字段 + update 方法）→
  `MainViewModel.updateXxx` → `SettingsScreen`。
- 新增页面：`Screen` 路由 → `MainActivity` 的 `composable` → `screens/XxxScreen.kt`（只接 ViewModel
  与 `data.model` 状态类型）。
- 引擎层需要读设置：经 `AppContainer` 注入 lambda（参考 `downloadSettings()`），不要在 `ndk.*` 里
  直接 `SettingsRepository(context)`。
- 全局单例工具（`PathUtils` / `LogStore` / `StoragePermissionHelper`）由 `AppContainer.init` 保证初始化。

## 7. 本次整理摘要

- 新增 `di/`：`AppContainer` 从 `data/` 移到 `di/`，`data` 包成为纯数据层。
- `ndk/` 拆成 `toolchain/`、`build/`、`project/` 三个子包。
- 状态类型下沉：`NdkState`/`NdkVersion`/`InstalledNdkInfo`/`SdkState`/`HostToolsState` 移到 `data.model`，
  `ui.screens` 不再 import `ndk.*`。
- 依赖倒置：新增 `data.model.DownloadSettings`，`NdkDownloader`/`SdkDownloader`/`HostToolsDownloader`
  不再 import `SettingsRepository`，改由 `AppContainer` 注入 `suspend () -> DownloadSettings`。
- 清理死代码：`BinaryInspector`；编辑器遗留（`fileContent`/`isModified`/`saveCurrentFile`/`updateContent` 等）；
  未调用的 ViewModel 方法；`FileRepository` 未用方法；未使用的依赖与版本目录条目；未使用字符串资源。
