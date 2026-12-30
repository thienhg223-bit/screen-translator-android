package com.screentranslator.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class ScreenTranslatorApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createServiceNotificationChannel()
    }

    private fun createServiceNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(channel)
    }

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "screen_translator_foreground_channel"
        const val NOTIFICATION_ID = 1001
    }
}
