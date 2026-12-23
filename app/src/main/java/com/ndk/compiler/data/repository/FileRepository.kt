package com.ndk.compiler.data.repository

import android.content.Context
import android.net.Uri
import java.io.File

/**
 * 源码文件读写管理仓库。
 *
 * 负责本地文件系统的源码读写、SAF 导入导出、目录扫描等操作。
 */
class FileRepository(private val context: Context) {

    fun writeText(file: File, content: String) {
        file.parentFile?.mkdirs()
        file.writeText(content)
    }

    /**
     * 创建新文件，若已存在则追加序号。
     */
    fun createUniqueFile(dir: File, fileName: String): File {
        if (!dir.exists()) dir.mkdirs()
        val nameWithoutExt = fileName.substringBeforeLast('.')
        val ext = if (fileName.contains('.')) ".${fileName.substringAfterLast('.')}" else ""
        var counter = 0
        var target = File(dir, fileName)
        while (target.exists()) {
            counter++
            target = File(dir, "$nameWithoutExt($counter)$ext")
        }
        target.createNewFile()
        return target
    }

    /**
     * 列出目录下的所有文件及子文件夹（不限制扩展名）。
     *
     * 仅列出当前目录的直接子项（非递归），文件夹排在前面便于浏览。
     */
    fun listSourceFiles(dir: File): List<File> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isDirectory || it.isFile }
            ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            ?: emptyList()
    }

    /**
     * 通过 SAF 导入文件到指定本地目录。
     */
    fun importFromUri(sourceUri: Uri, destDir: File, fileName: String? = null): File? {
        return try {
            val resolver = context.contentResolver
            val name = fileName ?: queryFileName(sourceUri) ?: "imported.c"
            if (!destDir.exists()) destDir.mkdirs()
            val dest = File(destDir, name)
            resolver.openInputStream(sourceUri)?.use { input ->
                dest.outputStream().use { input.copyTo(it) }
            }
            dest
        } catch (e: Exception) {
            null
        }
    }

    private fun queryFileName(uri: Uri): String? {
        return try {
            val cursor = context.contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && it.moveToFirst()) it.getString(nameIndex) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 删除文件。
     */
    fun delete(file: File): Boolean = file.delete()

}
