package com.ndk.compiler.ndk.build

import com.ndk.compiler.ndk.toolchain.NdkManager
import com.ndk.compiler.ndk.toolchain.HostToolsManager

import com.ndk.compiler.data.model.Abi
import com.ndk.compiler.data.model.BuildLog
import com.ndk.compiler.data.model.CompileConfig
import com.ndk.compiler.data.model.LogLevel
import com.ndk.compiler.data.model.CompileTask
import java.io.File

/**
 * 依赖管理器。
 *
 * 提供完整的依赖管理功能：
 * 1. pkg-config 自动解析：通过 pkg-config 工具自动获取头文件路径 (-I) 和链接库 (-l/-L)
 * 2. 头文件自动发现：扫描配置的 include 路径，自动发现头文件依赖
 * 3. 库文件自动定位：在配置的库搜索路径中查找 .so/.a 文件
 * 4. 依赖声明管理：支持用户声明 pkg-config 包名列表，自动解析
 *
 * 解析结果注入到编译配置中，无需用户手动填写 -I/-L/-l 参数。
 */
class DependencyManager(
    private val ndkManager: NdkManager,
    private val hostToolsManager: HostToolsManager?
) {

    /**
     * 依赖解析结果。
     *
     * @param cflags 编译标志（-I 头文件路径、-D 宏定义等）
     * @param libs 链接标志（-L 库路径、-l 库名、直接 .a/.so 路径）
     * @param resolvedPackages 成功解析的包名列表
     * @param failedPackages 解析失败的包名列表
     */
    data class DependencyResolution(
        val cflags: List<String>,
        val libs: List<String>,
        val resolvedPackages: List<String>,
        val failedPackages: List<String>
    )

    /**
     * 解析 pkg-config 依赖。
     *
     * 对每个声明的包名执行 pkg-config --cflags 和 pkg-config --libs，
     * 收集结果中的 -I、-L、-l 参数。
     *
     * @param packages pkg-config 包名列表（如 ["libcurl", "openssl"]）
     * @param abi 目标 ABI（用于设置 PKG_CONFIG_LIBDIR）
     * @param sysroot NDK sysroot 路径
     * @param task 编译任务（用于日志）
     * @param onLog 日志回调
     * @return 解析结果
     */
    fun resolvePkgConfigDependencies(
        packages: List<String>,
        abi: Abi,
        sysroot: File,
        task: CompileTask,
        onLog: (BuildLog) -> Unit
    ): DependencyResolution {
        if (packages.isEmpty()) {
            return DependencyResolution(emptyList(), emptyList(), emptyList(), emptyList())
        }

        val pkgConfig = findPkgConfig()
        if (pkgConfig == null) {
            task.addLog(LogLevel.WARNING, "pkg-config 未安装，无法自动解析依赖。请在 Host Tools 中安装 pkg-config 包")
            onLog(BuildLog(LogLevel.WARNING, "pkg-config 未安装，无法自动解析依赖。请在 Host Tools 中安装 pkg-config 包"))
            return DependencyResolution(emptyList(), emptyList(), emptyList(), packages)
        }

        val pkgLibDir = "${sysroot.absolutePath}/usr/lib/${abi.sysrootArchDir}/pkgconfig"
        val envMap = buildMap {
            put("PKG_CONFIG", pkgConfig.absolutePath)
            put("PKG_CONFIG_LIBDIR", pkgLibDir)
            put("PKG_CONFIG_SYSROOT_DIR", sysroot.absolutePath)
            // 注入 PATH 让 pkg-config 能找到辅助工具
            val binDir = ndkManager.getBinDir()?.absolutePath
            val systemPath = System.getenv("PATH") ?: "/system/bin:/vendor/bin"
            put("PATH", (binDir ?: "") + ":$systemPath")
        }

        task.addLog(LogLevel.INFO, "=== 依赖管理：pkg-config 解析 ===")
        onLog(BuildLog(LogLevel.INFO, "=== 依赖管理：pkg-config 解析 ==="))
        task.addLog(LogLevel.INFO, "pkg-config: ${pkgConfig.absolutePath}")
        onLog(BuildLog(LogLevel.INFO, "pkg-config: ${pkgConfig.absolutePath}"))
        task.addLog(LogLevel.INFO, "PKG_CONFIG_LIBDIR: $pkgLibDir")
        onLog(BuildLog(LogLevel.INFO, "PKG_CONFIG_LIBDIR: $pkgLibDir"))
        task.addLog(LogLevel.INFO, "待解析包: ${packages.joinToString(", ")}")
        onLog(BuildLog(LogLevel.INFO, "待解析包: ${packages.joinToString(", ")}"))

        val cflags = mutableListOf<String>()
        val libs = mutableListOf<String>()
        val resolved = mutableListOf<String>()
        val failed = mutableListOf<String>()

        for (pkg in packages) {
            val pkgTrim = pkg.trim()
            if (pkgTrim.isEmpty()) continue

            // 解析 cflags（头文件路径、宏定义）
            val cflagsResult = runPkgConfig(pkgConfig, pkgTrim, "--cflags", envMap)
            if (cflagsResult.success) {
                cflagsResult.output.split(Regex("\\s+"))
                    .filter { it.isNotBlank() }
                    .forEach { cflags.add(it) }
            }

            // 解析 libs（库路径、库名）
            val libsResult = runPkgConfig(pkgConfig, pkgTrim, "--libs", envMap)
            if (cflagsResult.success || libsResult.success) {
                libsResult.output.split(Regex("\\s+"))
                    .filter { it.isNotBlank() }
                    .forEach { libs.add(it) }
                resolved.add(pkgTrim)
                task.addLog(LogLevel.INFO, "  ✓ $pkgTrim: cflags=${cflagsResult.output.trim()}, libs=${libsResult.output.trim()}")
                onLog(BuildLog(LogLevel.INFO, "  ✓ $pkgTrim: cflags=${cflagsResult.output.trim()}, libs=${libsResult.output.trim()}"))
            } else {
                failed.add(pkgTrim)
                task.addLog(LogLevel.WARNING, "  ✗ $pkgTrim: 未找到（PKG_CONFIG_LIBDIR 中无对应 .pc 文件）")
                onLog(BuildLog(LogLevel.WARNING, "  ✗ $pkgTrim: 未找到（PKG_CONFIG_LIBDIR 中无对应 .pc 文件）"))
            }
        }

        task.addLog(LogLevel.INFO, "依赖解析完成: ${resolved.size} 个成功, ${failed.size} 个失败")
        onLog(BuildLog(LogLevel.INFO, "依赖解析完成: ${resolved.size} 个成功, ${failed.size} 个失败"))

        return DependencyResolution(cflags, libs, resolved, failed)
    }

    /**
     * 自动发现头文件路径。
     *
     * 扫描配置的 include 路径及其子目录，自动发现 .h/.hpp 头文件，
     * 将包含头文件的目录添加到编译搜索路径中。
     *
     * @param includePaths 用户配置的头文件搜索路径
     * @param maxDepth 最大递归深度（默认 2 层，避免扫描过深）
     * @return 发现的头文件目录列表
     */
    fun discoverHeaderDirectories(
        includePaths: List<String>,
        maxDepth: Int = 2
    ): List<String> {
        val discovered = mutableSetOf<String>()
        for (path in includePaths) {
            val dir = File(path)
            if (!dir.exists() || !dir.isDirectory) continue
            // 用户显式配置的路径始终加入
            discovered.add(dir.absolutePath)
            // 递归发现子目录中的头文件
            discoverHeadersRecursive(dir, discovered, currentDepth = 0, maxDepth)
        }
        return discovered.toList()
    }

    /**
     * 自动定位库文件。
     *
     * 在配置的库搜索路径中查找指定的库文件（.so / .a）。
     * 支持不带前缀和后缀的库名（如 "curl" → "libcurl.so" 或 "libcurl.a"）。
     *
     * @param libNames 库名列表（不带 lib 前缀和扩展名）
     * @param libraryPaths 库搜索路径
     * @param preferStatic 是否优先查找静态库 (.a)
     * @return 找到的库文件路径列表（绝对路径）
     */
    fun locateLibraries(
        libNames: List<String>,
        libraryPaths: List<String>,
        preferStatic: Boolean = false
    ): List<String> {
        val located = mutableListOf<String>()
        for (libName in libNames) {
            val name = libName.trim().removePrefix("lib")
            val candidates = if (preferStatic) {
                listOf("lib$name.a", "lib$name.so")
            } else {
                listOf("lib$name.so", "lib$name.a")
            }
            var found = false
            for (path in libraryPaths) {
                val dir = File(path)
                if (!dir.exists() || !dir.isDirectory) continue
                for (candidate in candidates) {
                    val libFile = File(dir, candidate)
                    if (libFile.exists() && libFile.isFile) {
                        located.add(libFile.absolutePath)
                        found = true
                        break
                    }
                }
                if (found) break
            }
        }
        return located
    }

    /**
     * 将依赖解析结果合并到编译配置中。
     *
     * @param config 原始编译配置
     * @param resolution 依赖解析结果
     * @return 合并后的编译配置
     */
    fun mergeDependencies(
        config: CompileConfig,
        resolution: DependencyResolution
    ): CompileConfig {
        val newIncludePaths = config.includePaths.toMutableList()
        val newLibraryPaths = config.libraryPaths.toMutableList()
        val newLinkLibraries = config.linkLibraries.toMutableList()
        val newPrebuiltLibraries = config.prebuiltLibraries.toMutableList()

        for (flag in resolution.cflags) {
            when {
                flag.startsWith("-I") -> {
                    val path = flag.substring(2)
                    if (path.isNotBlank() && path !in newIncludePaths) {
                        newIncludePaths.add(path)
                    }
                }
                // 其他 cflags（如 -D 宏定义、-fPIC 等）合并到 extraFlags 末尾
                else -> {
                    // 由 buildClangCommand / generateCrossCompileEnv 通过 extraCflags 单独处理，
                    // 这里不直接改 extraFlags 以避免重复注入；extraCflags 由 extractExtraCflags 提供。
                }
            }
        }

        for (flag in resolution.libs) {
            when {
                flag.startsWith("-L") -> {
                    val path = flag.substring(2)
                    if (path.isNotBlank() && path !in newLibraryPaths) {
                        newLibraryPaths.add(path)
                    }
                }
                flag.startsWith("-l") -> {
                    val lib = flag.substring(2)
                    if (lib.isNotBlank() && lib !in newLinkLibraries) {
                        newLinkLibraries.add(lib)
                    }
                }
                // 直接路径（.a / .so 文件）添加到 prebuiltLibraries（链接器按路径直接链接）
                flag.endsWith(".a") || flag.endsWith(".so") -> {
                    if (flag !in newPrebuiltLibraries) {
                        newPrebuiltLibraries.add(flag)
                    }
                }
            }
        }

        return config.copy(
            includePaths = newIncludePaths,
            libraryPaths = newLibraryPaths,
            linkLibraries = newLinkLibraries,
            prebuiltLibraries = newPrebuiltLibraries
        )
    }

    /**
     * 获取从解析结果中提取的额外编译标志（非 -I 的 cflags，如 -D 宏定义）。
     */
    fun extractExtraCflags(resolution: DependencyResolution): List<String> {
        return resolution.cflags.filter { !it.startsWith("-I") }
    }

    // ==================== 内部方法 ====================

    private fun findPkgConfig(): File? {
        // 优先从 Host Tools 查找
        hostToolsManager?.getPrefixDir()?.let { prefixDir ->
            val pkgConfig = File(prefixDir, "bin/pkg-config")
            if (pkgConfig.exists() && pkgConfig.canExecute()) return pkgConfig
        }
        return null
    }

    private fun discoverHeadersRecursive(
        dir: File,
        discovered: MutableSet<String>,
        currentDepth: Int,
        maxDepth: Int
    ) {
        if (currentDepth >= maxDepth) return
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                // 检查目录中是否包含头文件
                val hasHeaders = child.listFiles()?.any { file ->
                    val ext = file.extension.lowercase()
                    ext == "h" || ext == "hpp" || ext == "hh" || ext == "hxx"
                } ?: false
                if (hasHeaders) {
                    discovered.add(child.absolutePath)
                }
                discoverHeadersRecursive(child, discovered, currentDepth + 1, maxDepth)
            }
        }
    }

    /**
     * 执行 pkg-config 命令。
     */
    private data class PkgConfigResult(
        val success: Boolean,
        val output: String
    )

    private fun runPkgConfig(
        pkgConfig: File,
        pkg: String,
        args: String,
        envMap: Map<String, String>
    ): PkgConfigResult {
        return try {
            val command = mutableListOf(pkgConfig.absolutePath, args, pkg)
            val processBuilder = ProcessBuilder(command).apply {
                redirectErrorStream(true)
                environment().clear()
                envMap.forEach { (k, v) -> environment()[k] = v }
            }
            val process = processBuilder.start()
            val output = process.inputStream.bufferedReader().readText().trim()
            val exitCode = process.waitFor()
            PkgConfigResult(exitCode == 0, output)
        } catch (e: Exception) {
            PkgConfigResult(false, "")
        }
    }
}
