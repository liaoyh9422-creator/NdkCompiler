# NDK 编译器 (NdkCompiler)

Android 平台本地 C/C++ 编译工具（Kotlin + Jetpack Compose）。在设备上配好 NDK / SDK / Host Tools 后，
可把 C/C++ 工程一键编译为 `.so` 动态库、`.a` 静态库、可执行文件或 `classes.dex`。

## 功能

| 功能 | 说明 |
|------|------|
| 项目管理 | 模板新建、导入第三方项目（目录 / 压缩包 / git）、重命名、删除、重名自动编号；项目级配置存 `<项目>/.ndkcompiler.json` |
| 构建系统自动识别 | 打开 / 导入项目时按目录结构判定：ndk-build / CMake / Meson / Autotools / Perl Configure / Make / Clang |
| 多构建系统支持 | Clang 直接编译、CMake、ndk-build、Autotools、Perl Configure (OpenSSL)、Meson、Makefile、Java (ECJ+D8)、JNI 混合 |
| 编译配置 | ABI、最小 API、优化级别、include/lib/静态库/jar、CMake / ndk-build 参数、strip、LTO、pkg-config 等 |
| 编译状态 | 单任务模型：状态条显示编译中 / 成功 / 失败 / 耗时 / 错误数；「查看诊断」进入诊断页 |
| 实时日志 | 控制台页面展示编译与安装日志，按级别过滤、可复制，`LogStore` 持久化 |
| 工具链管理 | NDK（GitHub 代理镜像）、SDK（cmake/ninja/build-tools/platforms）、Host Tools（Termux .deb + pip meson，默认清华源、失败回退官方） |
| 产物导出 | 编译成功后复制到 `Download/NdkCompiler/<项目名>/`，状态条里可点击跳转文件管理器 |
| 依赖管理 | pkg-config 自动解析、链接时依赖解析（ELF DT_NEEDED）、增量构建（文件指纹 + 头文件依赖） |

## 支持的 ABI

- arm64-v8a
- armeabi-v7a

## 技术栈

- Kotlin 2.2.0 / Jetpack Compose + Material 3 (BOM 2024.09.02) / Navigation Compose
- 架构：分层 + 组合根（见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)）
- 持久化：DataStore Preferences（设置）、JSON 文件（项目级配置）
- 解压：Apache Commons Compress + tukaani xz；Java 编译：ECJ 3.36.0 + R8(D8) 8.3.37
- compileSdk 34，minSdk 24，targetSdk 28

## 项目结构（摘要）

```
app/src/main/java/com/ndk/compiler/
├─ NdkCompilerApp.kt / MainActivity.kt   应用入口与 Compose 导航
├─ di/AppContainer.kt                    组合根（依赖注入容器）
├─ navigation/Screen.kt                  路由定义
├─ data/model/                           纯数据模型 / 状态类型
├─ data/repository/                      SettingsRepository、FileRepository、ProjectConfigRepository
├─ ndk/toolchain/                        NDK / SDK / Host Tools 管理与下载
├─ ndk/build/                            编译引擎、任务调度、依赖解析、增量构建
├─ ndk/project/                          模板、构建系统识别、项目导入
├─ ui/MainViewModel.kt + ui/screens/     ViewModel 与各页面
└─ util/                                 PathUtils、LogStore、StoragePermissionHelper
```

详细分层、依赖规则与数据流见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 构建

需要 JDK 17 与 Android SDK（compileSdk 34）。

```bash
./gradlew assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease   # 正式签名需配置 keystore（见 signing/README.md）
```

发布：推送 `v*` 标签或手动触发 GitHub Actions 的 `Release` 工作流，会自动构建签名 APK
并创建 GitHub Release。签名配置说明见 [signing/README.md](signing/README.md)。

## 使用流程

1. 设置 → NDK 管理：下载 NDK。
2. 设置 → SDK 管理：下载 SDK（cmake / ninja 等）。
3. 设置 → Host Tools 管理：安装 Host Tools（git / python / meson；ndk-build 需要的 make 可在同一页面额外安装）。
4. 「项目」页：从模板新建、导入第三方项目，或打开已有项目。
5. 项目详情页：浏览 / 新建 / 导入文件，展开「编译配置」选择构建方式与参数，点「编译」。
6. 编译状态条查看结果：成功后产物已导出到 `Download/NdkCompiler/<项目名>/`（点击可打开目录）；
   失败可点「查看诊断」；实时日志在「控制台」。
7. 写 `/storage/emulated/0/Download` 需要「所有文件访问权限」（设置页可授予）。

## 下载源

- NDK / SDK：GitHub Releases，可配置 GitHub 代理镜像（默认 `https://ghproxy.imciel.com/`）。
- Host Tools：Termux APT 源（默认清华 TUNA 镜像 `https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main`，
  失败自动回退官方 `https://packages.termux.dev/apt/termux-main`）；meson 通过 pip 安装。

## License

见仓库内 License 说明（如有）。
