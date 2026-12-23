package com.ndk.compiler.ndk.toolchain

import com.ndk.compiler.util.PathUtils
import java.io.File

/**
 * NDK 工具链权限与符号链接包装修复器。
 *
 * 背景：
 * 官方 LLVM/NDK 中大量工具依赖符号链接，通过程序名（argv[0]）决定自身工作模式，例如：
 *   ld.lld       -> lld
 *   llvm-ranlib  -> llvm-ar
 *   lld-link     -> lld
 *   wasm-ld      -> lld
 *   clang        -> clang-21
 *   clang++      -> clang-21
 *
 * 但 NDK 打包进 APK 再解压到应用私有目录后，Linux 符号链接全部丢失。
 * 丢失后的表现有两种：
 *
 * 1. **文本包装文件**：符号链接变成只含一行目标程序名的普通文本文件，例如：
 *    ld.lld      内容：lld
 *    llvm-ranlib 内容：llvm-ar
 *
 * 2. **空文件**（tar.xz 流式解压时常见）：符号链接变成 0 字节空文件，
 *    没有任何内容可用于推断目标。clang、clang++、ld.lld、ld 等均可能出现此情况。
 *
 * 解决方案：
 * - 对文本包装文件：直接读取内容作为目标。
 * - 对空文件：使用 [KNOWN_SYMLINK_TARGETS] 已知映射表确定目标；
 *   对 clang/clang++ 动态查找同目录下的 clang-XX ELF 二进制。
 *
 * 然后将包装文件转换为 shell 包装脚本，使用 `exec -a <文件名>` 恢复 argv[0]：
 *   #!/system/bin/sh
 *   DIR=$(cd "$(dirname "$0")" && pwd)
 *   exec -a ld.lld "$DIR/lld" "$@"
 *
 * `exec -a` 可正确恢复 argv[0]，使依赖程序名的 LLVM 工具在 Android 环境下正常工作。
 */
object PermissionHelper {

    interface PermissionListener {
        fun onLog(message: String)
    }

    /**
     * NDK 已知符号链接映射表。
     *
     * 某些解压方式（如 tar.xz 流式解压在 Android 上）会将符号链接变成空文件（0 字节），
     * 而非包含目标名的文本文件。此表记录 NDK 工具链中已知的符号链接关系，
     * 用于在文件为空时恢复正确的包装脚本。
     */
    private val KNOWN_SYMLINK_TARGETS = mapOf(
        // 链接器：均指向 lld（真实 ELF 二进制）
        "ld.lld" to "lld",
        "ld" to "lld",
        "lld-link" to "lld",
        "wasm-ld" to "lld",
        "ld64.lld" to "lld",
        // LLVM 工具
        "llvm-ranlib" to "llvm-ar",
        "llvm-lib" to "llvm-dlltool",
        "llvm-strip" to "llvm-objcopy",
        "llvm-addr2line" to "llvm-symbolizer"
    )

    /**
     * 需要动态探测目标的工具（clang → clang-XX，版本号随 NDK 版本变化）。
     * clang-21 对应 NDK r29（LLVM 21），clang-17 对应 NDK r26 等。
     */
    private val DYNAMIC_SYMLINK_TOOLS = setOf("clang", "clang++")

    /**
     * 修复 NDK 工具链：
     * 1. 扫描 bin 目录，将"伪符号链接"文本文件和空文件转换为带 `exec -a` 的 shell 包装脚本。
     * 2. 遍历 prebuilt 目录，为 bin/libexec 下的文件及无扩展名文件设置可执行权限。
     *
     * 与硬编码 `android-ndk-r24/.../linux-aarch64` 不同，此处通过 [PathUtils.detectHostTag]
     * 动态探测 host tag，兼容 r29(linux-arm64)/r24(linux-aarch64) 等多种 NDK 来源。
     *
     * @param ndkPath NDK 根目录（包含 source.properties 与 toolchains/ 目录）
     * @param listener 日志回调，可为 null
     * @return true 表示权限设置全部成功
     */
    fun makeToolchainExecutable(ndkPath: File, listener: PermissionListener?): Boolean {
        // 动态探测 host tag，兼容不同 NDK 来源
        val hostTag = PathUtils.detectHostTag(ndkPath) ?: PathUtils.guessHostTag()
        // Path: ndkPath/toolchains/llvm/prebuilt/<host-tag>
        val llvmDir = File(ndkPath, "toolchains/llvm/prebuilt/$hostTag")
        if (!llvmDir.exists()) {
            listener?.onLog("LLVM prebuilt directory not found at: ${llvmDir.absolutePath}")
            return false
        }

        var wrapperFailed = 0

        val binDir = File(llvmDir, "bin")
        if (binDir.exists() && binDir.isDirectory) {
            listener?.onLog("Fixing LLVM wrapper files in bin directory: ${binDir.absolutePath}")
            listener?.onLog("Total files in bin: ${(binDir.listFiles()?.size ?: 0)}")

            var fixedCount = 0
            var fixedEmptyCount = 0
            var skippedElf = 0
            var skippedScript = 0
            var skippedLarge = 0
            var scanDetailCount = 0

            binDir.listFiles()?.sortedBy { it.name }?.forEach { file ->
                if (file.isFile) {
                    try {
                        // 先用 4 字节 ELF 魔数检查，避免对大文件整体 readBytes 导致 OOM
                        if (isElfFile(file)) {
                            skippedElf++
                            return@forEach // ELF 文件跳过
                        }

                        val fileSize = file.length().toInt()

                        // 非 ELF 文件：检查是否是伪符号链接文本或已有 shell 脚本
                        if (fileSize > 2048) {
                            skippedLarge++
                            return@forEach // 过大的文件跳过
                        }

                        val rawContent = file.readText()
                        // 取第一行非空行作为内容（兼容尾部换行符）
                        val content = rawContent.lines().firstOrNull { it.trim().isNotEmpty() }?.trim() ?: ""

                        // 已有的 shell 脚本（以 #! 开头）跳过
                        if (rawContent.trimStart().startsWith("#!")) {
                            skippedScript++
                            return@forEach
                        }

                        // 详细诊断：前 20 个非 ELF 文件输出详细信息便于排查
                        if (scanDetailCount < 20) {
                            scanDetailCount++
                            val preview = if (content.isEmpty()) "<empty>" 
                                else if (content.length > 60) content.take(60) + "..." 
                                else content
                            listener?.onLog("[SCAN] ${file.name} size=$fileSize content=\"$preview\"")
                        }

                        // 判定是否为伪符号链接目标：
                        // - 内容不为空
                        // - 不是注释/标记
                        // - 是合法的文件名字符（字母数字、下划线、连字符、点、斜杠）
                        // - 内容不含空格和特殊控制字符
                        val isValidTarget = content.isNotEmpty() &&
                                !content.startsWith("#") &&
                                !content.startsWith("<") &&
                                !content.contains("\u0000") &&
                                content.all { ch ->
                                    ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.' || ch == '/'
                                }
                                // 目标不能是自身（避免循环）
                                && content != file.name

                        if (isValidTarget) {
                            // 情况 1：文本包装文件 —— 内容即为目标名
                            val fileName = file.name
                            val scriptContent = buildWrapperScript(fileName, content)
                            file.writeText(scriptContent, Charsets.UTF_8)
                            file.setExecutable(true, false)
                            fixedCount++
                            listener?.onLog("[FIXED] Converted symlink wrapper: $fileName -> $content")
                        } else if (content.isEmpty()) {
                            // 情况 2：空文件 —— 使用已知映射表恢复符号链接
                            val resolvedTarget = resolveKnownTarget(file.name, binDir)
                            if (resolvedTarget != null) {
                                val scriptContent = buildWrapperScript(file.name, resolvedTarget)
                                file.writeText(scriptContent, Charsets.UTF_8)
                                file.setExecutable(true, false)
                                fixedCount++
                                fixedEmptyCount++
                                listener?.onLog("[FIXED] Empty file restored as symlink wrapper: ${file.name} -> $resolvedTarget")
                            } else {
                                listener?.onLog("[WARN] Empty file with unknown target: ${file.name} (cannot auto-fix)")
                            }
                        }
                    } catch (e: Exception) {
                        wrapperFailed++
                        listener?.onLog("[ERROR] Wrapping file ${file.name} failed: ${e.localizedMessage}")
                    }
                }
            }

            // 汇总诊断信息
            listener?.onLog("--- Scan Summary ---")
            listener?.onLog("ELF binaries skipped: $skippedElf")
            listener?.onLog("Existing shell scripts skipped: $skippedScript")
            listener?.onLog("Large files skipped (>2048B): $skippedLarge")
            listener?.onLog("Symlink wrappers converted (FIXED): $fixedCount")
            listener?.onLog("  - from text content: ${fixedCount - fixedEmptyCount}")
            listener?.onLog("  - from empty files (mapping table): $fixedEmptyCount")
            if (wrapperFailed > 0) {
                listener?.onLog("Wrapper conversion failures: $wrapperFailed")
            }
            listener?.onLog("-------------------")
        }

        listener?.onLog("Scanning and setting executable permissions for toolchain files...")
        var updatedCount = 0
        var failedCount = 0

        // 遍历 prebuilt 目录下所有文件，为 bin/libexec 目录或无扩展名文件设置可执行权限
        llvmDir.walkTopDown().forEach { file ->
            if (file.isFile) {
                val parentName = file.parentFile?.name
                // bin / libexec 目录下的文件，或无扩展名的 unix 二进制
                if (parentName == "bin" || parentName == "libexec" || !file.name.contains(".")) {
                    val success = file.setExecutable(true, false)
                    if (success && file.canExecute()) {
                        updatedCount++
                        if (updatedCount <= 15) { // 仅打印前 15 个，保持日志简洁
                            listener?.onLog("Successfully set permissions: ${file.name}")
                        }
                    } else {
                        failedCount++
                        listener?.onLog("Failed to set executable on: ${file.name}")
                    }
                }
            }
        }

        listener?.onLog("Permission process completed. Set executable on $updatedCount files. Failures: $failedCount")
        return failedCount == 0 && wrapperFailed == 0
    }

    /**
     * 为空文件解析符号链接目标。
     *
     * 1. 检查固定映射表（ld.lld → lld 等），并验证目标文件存在
     * 2. 对 clang/clang++ 动态查找同目录下的 clang-XX / clang++-XX ELF 二进制
     *
     * @param fileName 空文件的名称（如 "clang"、"ld.lld"）
     * @param binDir NDK bin 目录
     * @return 目标文件名，或 null（无法确定）
     */
    private fun resolveKnownTarget(fileName: String, binDir: File): String? {
        // 1. 固定映射表查找
        KNOWN_SYMLINK_TARGETS[fileName]?.let { target ->
            val targetFile = File(binDir, target)
            if (targetFile.exists() && targetFile.length() > 0) {
                return target
            }
            // 目标可能也是空文件或不存在，继续尝试其他方式
        }

        // 2. 动态探测 clang/clang++ → clang-XX（版本号随 NDK 版本变化）
        if (fileName in DYNAMIC_SYMLINK_TOOLS) {
            // clang++ 可能指向 clang++-XX 或直接指向 clang-XX
            val searchPrefixes = if (fileName == "clang++") {
                listOf("clang++-", "clang-")
            } else {
                listOf("clang-")
            }

            for (prefix in searchPrefixes) {
                binDir.listFiles()
                    ?.filter { it.isFile && it.name.startsWith(prefix) }
                    ?.filter { isElfFile(it) }
                    ?.maxByOrNull { 
                        // 提取版本号进行数值比较，避免字符串字典序导致 clang-9 > clang-21
                        it.name.substringAfterLast("-").toIntOrNull() ?: 0
                    }
                    ?.let { return it.name }
            }
        }

        return null
    }

    /**
     * 检查文件是否为 ELF 可执行文件。
     */
    private fun isElfFile(file: File): Boolean {
        if (!file.exists() || file.length() < 4) return false
        return try {
            val header = ByteArray(4)
            file.inputStream().use { it.read(header) }
            // ELF magic: 0x7F 'E' 'L' 'F'
            header[0] == 0x7f.toByte() &&
            header[1] == 0x45.toByte() &&  // 'E'
            header[2] == 0x4c.toByte() &&  // 'L'
            header[3] == 0x46.toByte()      // 'F'
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 构建带 `exec -a` 的 shell 包装脚本。
     *
     * 使用 `exec -a <fileName>` 恢复 argv[0]，使 LLVM 工具能识别自身工作模式。
     */
    private fun buildWrapperScript(fileName: String, target: String): String {
        // 如果目标是绝对路径，不拼接 $DIR/ 前缀
        val targetPath = if (target.startsWith("/")) {
            "\"$target\""
        } else {
            "\"\$DIR/$target\""
        }
        return "#!/system/bin/sh\n" +
                "DIR=\$(cd \"\$(dirname \"\$0\")\" && pwd)\n" +
                "exec -a $fileName $targetPath \"\$@\"\n"
    }
}
