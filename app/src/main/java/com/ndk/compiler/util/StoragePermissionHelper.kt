package com.ndk.compiler.util

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * 外部存储 / 所有文件管理权限工具。
 *
 * 统一封装 Android 各版本的存储权限检查与引导授权逻辑：
 * - Android 11+ (API 30+)：使用 [MANAGE_EXTERNAL_STORAGE]，通过系统设置页引导授权。
 * - Android 10 及以下：使用 [READ/WRITE_EXTERNAL_STORAGE] 运行时权限。
 *
 * 说明：
 * - 本应用 NDK 安装与编译默认在应用私有目录进行，无需该权限。
 * - 仅当用户希望将编译产物（.so）输出到外部存储（如 /sdcard/Download）时才需要授予。
 * - [MANAGE_EXTERNAL_STORAGE] 是敏感权限，Google Play 对其有审核限制，
 *   但侧载安装的应用可正常使用。
 */
object StoragePermissionHelper {

    /**
     * 当前是否已获得所有文件访问权限（Android 11+）
     * 或存储读写权限（Android 10 及以下）。
     */
    fun isGranted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            val read = ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            val write = ContextCompat.checkSelfPermission(
                context, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            read && write
        }
    }

    /**
     * 是否为 Android 11+ 的"所有文件访问权限"模式。
     */
    fun isManageExternalStorageMode(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /**
     * 跳转到系统授权页：
     * - Android 11+：跳转到本应用的"所有文件访问权限"设置页；
     *   若系统不支持精确跳转，回退到全局"所有文件访问权限"列表页。
     * - Android 10 及以下：返回 false，调用方应使用运行时权限请求
     *   （[androidx.core.app.ActivityCompat.requestPermissions]）。
     *
     * @return true 表示已发起跳转；false 表示需要运行时权限请求（低版本）。
     */
    fun requestAllFilesAccess(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false

        return try {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:${context.packageName}")
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            // 部分系统不支持精确跳转，回退到全局列表
            try {
                val fallback = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallback)
                true
            } catch (ex: Exception) {
                false
            }
        }
    }

    /**
     * 低版本（Android 10 及以下）运行时权限请求所需的权限数组。
     */
    fun legacyRuntimePermissions(): Array<String> = arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE
    )

    /**
     * 获取权限状态的可读描述（用于 UI 显示）。
     */
    fun statusText(context: Context): String = when {
        isGranted(context) -> "已授权"
        isManageExternalStorageMode() -> "未授权（需所有文件访问权限）"
        else -> "未授权（需存储读写权限）"
    }
}
