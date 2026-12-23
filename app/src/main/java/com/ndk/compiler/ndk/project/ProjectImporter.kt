package com.ndk.compiler.ndk.project

import com.ndk.compiler.ndk.toolchain.HostToolsManager

import com.ndk.compiler.util.PathUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

/**
 * 第三方项目导入：本地目录、压缩包、git 仓库。
 *
 * 导入结果落在 projectsDir 下的新目录，重名时追加序号；
 * 目录导入时跳过 .git，压缩包解压带路径穿越校验。
 */
class ProjectImporter(private val hostToolsManager: HostToolsManager) {

    suspend fun importDirectory(source: File, projectsDir: File): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(source.isDirectory) { "不是目录: ${source.absolutePath}" }
                val dest = uniqueDir(projectsDir, sanitizeName(source.name))
                copyDirectory(source, dest)
                dest
            }
        }

    suspend fun importArchive(archive: File, projectsDir: File): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val tmp = File(projectsDir, ".import_${System.currentTimeMillis()}")
                tmp.mkdirs()
                try {
                    extractArchive(archive, tmp)
                    val children = tmp.listFiles()?.filter { it.name != "__MACOSX" } ?: emptyList()
                    val single = children.singleOrNull()
                    val source = if (single != null && single.isDirectory) single else tmp
                    val dest = uniqueDir(projectsDir, sanitizeName(archive.name))
                    if (!source.renameTo(dest)) copyDirectory(source, dest)
                    dest
                } finally {
                    tmp.deleteRecursively()
                }
            }
        }

    suspend fun importGit(url: String, projectsDir: File): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val git = hostToolsManager.getGitPath()
                    ?: throw IllegalStateException("未安装 Host Tools（需要 git），请先在设置中安装")
                val repoName = url.trim().trimEnd('/').substringAfterLast('/').removeSuffix(".git")
                val dest = uniqueDir(projectsDir, sanitizeName(repoName.ifBlank { "repo" }))
                val processBuilder = ProcessBuilder(
                    git.absolutePath, "clone", "--depth", "1", url.trim(), dest.absolutePath
                ).apply {
                    redirectErrorStream(true)
                    directory(projectsDir)
                }
                applyProcessEnv(processBuilder.environment())
                val process = processBuilder.start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val code = process.waitFor()
                if (code != 0) {
                    dest.deleteRecursively()
                    throw IllegalStateException("git clone 失败(exit=$code): ${output.takeLast(300)}")
                }
                dest
            }
        }

    /** 与编译流程一致：注入 HOME / TMPDIR / Host Tools 的 PATH 与 lib。 */
    private fun applyProcessEnv(env: MutableMap<String, String>) {
        if (env["HOME"].isNullOrBlank()) env["HOME"] = PathUtils.appContext.filesDir.absolutePath
        if (env["TMPDIR"].isNullOrBlank()) {
            PathUtils.tempBuildDir.mkdirs()
            env["TMPDIR"] = PathUtils.tempBuildDir.absolutePath
        }
        if (!hostToolsManager.isInstalled()) return
        val hostEnv = hostToolsManager.getEnvironment()
        val binDir = hostEnv["HOST_TOOLS_BIN"] ?: return
        val libDir = hostEnv["HOST_TOOLS_LIB"] ?: return
        val currentPath = env["PATH"] ?: System.getenv("PATH") ?: "/system/bin:/vendor/bin"
        env["PATH"] = "$binDir:$currentPath"
        val currentLd = env["LD_LIBRARY_PATH"] ?: ""
        env["LD_LIBRARY_PATH"] = if (currentLd.isBlank()) libDir else "$libDir:$currentLd"
        hostEnv.forEach { (k, v) -> if (k != "HOST_TOOLS_BIN" && k != "HOST_TOOLS_LIB") env[k] = v }
    }

    // ==================== 解压 ====================

    private fun extractArchive(archive: File, targetDir: File) {
        val name = archive.name.lowercase()
        when {
            name.endsWith(".zip") ->
                archive.inputStream().buffered().use { ZipInputStream(it).use { z -> extractZip(z, targetDir) } }
            name.endsWith(".tar.gz") || name.endsWith(".tgz") ->
                GzipCompressorInputStream(archive.inputStream().buffered()).use { gz ->
                    TarArchiveInputStream(gz).use { extractTar(it, targetDir) }
                }
            name.endsWith(".tar.xz") || name.endsWith(".txz") ->
                XZCompressorInputStream(archive.inputStream().buffered()).use { xz ->
                    TarArchiveInputStream(xz).use { extractTar(it, targetDir) }
                }
            name.endsWith(".tar") ->
                archive.inputStream().buffered().use { TarArchiveInputStream(it).use { t -> extractTar(t, targetDir) } }
            name.endsWith(".7z") -> extract7z(archive, targetDir)
            else -> throw IllegalArgumentException("不支持的压缩格式: ${archive.name}")
        }
    }

    private fun extractZip(zis: ZipInputStream, targetDir: File) {
        val targetPath = targetDir.canonicalFile.path
        var entry = zis.nextEntry
        while (entry != null) {
            val out = File(targetDir, entry.name)
            if (out.canonicalPath.startsWith(targetPath)) {
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { zis.copyTo(it) }
                }
            }
            zis.closeEntry()
            entry = zis.nextEntry
        }
    }

    private fun extractTar(tis: TarArchiveInputStream, targetDir: File) {
        val targetPath = targetDir.canonicalFile.path
        var entry = tis.nextEntry as? TarArchiveEntry
        while (entry != null) {
            if (!entry.isSymbolicLink && !entry.isLink) {
                val out = File(targetDir, entry.name)
                if (out.canonicalPath.startsWith(targetPath)) {
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { tis.copyTo(it) }
                    }
                }
            }
            entry = tis.nextEntry as? TarArchiveEntry
        }
    }

    private fun extract7z(archive: File, targetDir: File) {
        val targetPath = targetDir.canonicalFile.path
        @Suppress("DEPRECATION")
        SevenZFile(archive).use { sevenZFile ->
            var entry = sevenZFile.nextEntry
            while (entry != null) {
                val out = File(targetDir, entry.name)
                if (out.canonicalPath.startsWith(targetPath)) {
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var read = sevenZFile.read(buffer)
                            while (read > 0) {
                                output.write(buffer, 0, read)
                                read = sevenZFile.read(buffer)
                            }
                        }
                    }
                }
                entry = sevenZFile.nextEntry
            }
        }
    }

    // ==================== 目录复制 ====================

    private fun copyDirectory(src: File, dest: File, depth: Int = 0) {
        if (depth > 32) return
        dest.mkdirs()
        src.listFiles()?.forEach { child ->
            if (child.name == ".git") return@forEach
            val out = File(dest, child.name)
            when {
                child.isDirectory -> copyDirectory(child, out, depth + 1)
                child.isFile -> {
                    out.parentFile?.mkdirs()
                    child.inputStream().use { input -> out.outputStream().use { input.copyTo(it) } }
                }
            }
        }
    }

    private fun uniqueDir(parent: File, name: String): File {
        parent.mkdirs()
        var candidate = File(parent, name)
        var counter = 1
        while (candidate.exists()) {
            candidate = File(parent, "${name}_$counter")
            counter++
        }
        return candidate
    }

    private fun sanitizeName(raw: String): String {
        var name = raw.trim()
        for (suffix in listOf(".tar.gz", ".tar.xz", ".tar.bz2", ".tgz", ".txz", ".zip", ".7z", ".tar")) {
            if (name.endsWith(suffix, ignoreCase = true)) {
                name = name.dropLast(suffix.length)
                break
            }
        }
        // 保留中文等 Unicode 字母与数字，只把路径分隔符等非法字符替换成下划线
        val cleaned = name
            .replace(Regex("[^\\p{L}\\p{N}_.-]"), "_")
            .trim('.')
        return cleaned.ifBlank { "project" }
    }
}
