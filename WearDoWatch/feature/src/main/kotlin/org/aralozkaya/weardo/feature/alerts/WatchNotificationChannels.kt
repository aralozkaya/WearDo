package org.aralozkaya.weardo.feature.alerts

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Color

object WatchNotificationChannels {
    const val CHANNEL_PRIORITY_ALERTS = "weardo_watch_priority_alerts"
    const val CHANNEL_TASK_REMINDERS = "weardo_watch_reminders"

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val priorityChannel = NotificationChannel(
            CHANNEL_PRIORITY_ALERTS,
            "High-Priority Task Alerts",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Urgent watch alerts for high-priority tasks and imminent deadlines."
            enableLights(true)
            lightColor = Color.RED
            enableVibration(true)
        }

        val standardChannel = NotificationChannel(
            CHANNEL_TASK_REMINDERS,
            "Task Reminders",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Standard watch reminders for scheduled tasks."
            enableVibration(true)
        }

        manager.createNotificationChannel(priorityChannel)
        manager.createNotificationChannel(standardChannel)
    }

    fun channelIdForPriority(isHighPriority: Boolean): String =
        if (isHighPriority) CHANNEL_PRIORITY_ALERTS else CHANNEL_TASK_REMINDERS
}
