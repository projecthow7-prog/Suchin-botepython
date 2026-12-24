package com.keepalive.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.keepalive.app.data.db.AppDatabase
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader

class KeepAliveApplication : Application() {

    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        val processName = currentProcessName()
        if (!processName.endsWith(":browser_daemon")) {
            PDFBoxResourceLoader.init(applicationContext)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return

            val browserChannel = NotificationChannel(
                CHANNEL_BROWSER_KEEP_ALIVE,
                getString(R.string.notif_channel_browser_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_browser_desc)
                setShowBadge(false)
            }

            val extractorChannel = NotificationChannel(
                CHANNEL_EXTRACTOR_WATCHER,
                getString(R.string.notif_channel_extractor_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_extractor_desc)
                setShowBadge(false)
            }

            manager.createNotificationChannel(browserChannel)
            manager.createNotificationChannel(extractorChannel)
        }
    }

    private fun currentProcessName(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            packageName
        }
    }

    companion object {
        const val CHANNEL_BROWSER_KEEP_ALIVE = "channel_browser_keep_alive"
        const val CHANNEL_EXTRACTOR_WATCHER = "channel_extractor_watcher"
    }
}
