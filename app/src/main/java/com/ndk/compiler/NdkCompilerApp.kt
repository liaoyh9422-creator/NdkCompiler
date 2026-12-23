package com.ndk.compiler

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.ndk.compiler.di.AppContainer

/**
 * 应用入口，负责初始化依赖容器与通知渠道。
 */
class NdkCompilerApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        container = AppContainer(this)
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)

            val downloadChannel = NotificationChannel(
                CHANNEL_DOWNLOAD,
                "NDK 下载",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Android NDK 下载进度通知"
            }

            val buildChannel = NotificationChannel(
                CHANNEL_BUILD,
                "编译任务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "编译构建任务进度通知"
            }

            manager.createNotificationChannels(listOf(downloadChannel, buildChannel))
        }
    }

    companion object {
        const val CHANNEL_DOWNLOAD = "ndk_download"
        const val CHANNEL_BUILD = "build_task"

        lateinit var instance: NdkCompilerApp
            private set
    }
}
