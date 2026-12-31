package org.aralozkaya.weardocompanion.feature.alerts

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.WorkManager
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator
import org.aralozkaya.weardocompanion.feature.di.WearDoReminderRuntime

object ReminderNotificationPoster {
    fun notificationIdForTask(taskId: String): Int =
        PhoneReminderScheduler.stablePositiveHash(taskId)

    fun postReminderNotification(
        context: Context,
        taskId: String,
        taskSummary: String,
        taskDescription: String?,
        reminderId: String,
        isHighPriority: Boolean,
        isSnooze: Boolean = false,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        NotificationChannels.ensureChannels(context)
        val channelId = NotificationChannels.channelIdForPriority(isHighPriority)
        val notificationId = notificationIdForTask(taskId)

        val contentIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            data = PhoneReminderScheduler.alarmDataUri(taskId, "open")
            putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, taskId)
        }
        val contentPendingIntent = contentIntent?.let {
            PendingIntent.getActivity(
                context,
                notificationId,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val completeIntent = Intent(context, ReminderActionReceiver::class.java).apply {
            action = ReminderActionReceiver.ACTION_COMPLETE_TASK
            data = PhoneReminderScheduler.alarmDataUri(taskId, "complete")
            putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, taskId)
            putExtra(ReminderActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val completePendingIntent = PendingIntent.getBroadcast(
            context,
            PhoneReminderScheduler.requestCodeFor(taskId, "complete"),
            completeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val snoozeIntent = Intent(context, ReminderActionReceiver::class.java).apply {
            action = ReminderActionReceiver.ACTION_SNOOZE_TASK
            data = PhoneReminderScheduler.alarmDataUri(taskId, "snooze:$reminderId")
            putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, taskId)
            putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID, reminderId)
            putExtra(ReminderAlarmReceiver.EXTRA_IS_SNOOZE, isSnooze)
            putExtra(ReminderActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val snoozePendingIntent = PendingIntent.getBroadcast(
            context,
            PhoneReminderScheduler.requestCodeFor(taskId, "snooze:$reminderId"),
            snoozeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(taskSummary.ifBlank { "Task reminder" })
            .setContentText(
                taskDescription?.takeIf { it.isNotBlank() }
                    ?: if (isHighPriority) "High-priority task alert" else "Scheduled task reminder",
            )
            .setPriority(
                if (isHighPriority) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT,
            )
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .addAction(0, "Complete", completePendingIntent)
            .addAction(0, "Snooze 15m", snoozePendingIntent)

        if (contentPendingIntent != null) {
            builder.setContentIntent(contentPendingIntent)
        }

        context.getSystemService(NotificationManager::class.java)
            ?.notify(notificationId, builder.build())
    }
}

class ReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val taskId = intent.getStringExtra(EXTRA_TASK_ID) ?: return
        val reminderId = intent.getStringExtra(EXTRA_REMINDER_ID).orEmpty()
        val fallbackHighPriority = intent.getBooleanExtra(EXTRA_IS_HIGH_PRIORITY, false)
        val triggerEpochMs = intent.getLongExtra(EXTRA_TRIGGER_EPOCH_MS, -1L).takeIf { it > 0L }
        val explicitIsSnooze = if (intent.hasExtra(EXTRA_IS_SNOOZE)) {
            intent.getBooleanExtra(EXTRA_IS_SNOOZE, false)
        } else {
            null
        }
        val isSnooze = explicitIsSnooze ?: ReminderTriggerCalculator.isSnoozeReminderIdForTask(taskId, reminderId)

        val container = WearDoReminderRuntime.resolve(context)
        if (container == null) {
            if (reminderId.isNotEmpty()) {
                runCatching {
                    WorkManager.getInstance(context)
                        .cancelUniqueWork(PhoneReminderScheduler.uniqueWorkName(taskId, reminderId, isSnooze = isSnooze))
                }
            }
            ReminderNotificationPoster.postReminderNotification(
                context = context,
                taskId = taskId,
                taskSummary = "Task reminder",
                taskDescription = null,
                reminderId = reminderId,
                isHighPriority = fallbackHighPriority,
                isSnooze = isSnooze,
            )
            return
        }

        val pendingResult = goAsync()
        container.receiverScope.launch(container.ioDispatcher) {
            try {
                val accepted = container.reminderScheduler.markReminderDelivered(
                    taskId = taskId,
                    reminderId = reminderId,
                    triggerEpochMs = triggerEpochMs,
                    cancelWork = true,
                    isSnooze = isSnooze,
                )
                if (!accepted) {
                    return@launch
                }
                if (container.settingsRepository.getSyncConfig().mode.isCompanionBridgeOnly()) {
                    return@launch
                }
                val task = container.taskRepository.getTask(taskId)
                if (task == null || !ReminderTriggerCalculator.isTaskEligibleForReminders(task)) {
                    return@launch
                }
                if (reminderId.isNotEmpty() && !isSnooze && task.reminders.none { it.id == reminderId }) {
                    return@launch
                }
                ReminderNotificationPoster.postReminderNotification(
                    context = context,
                    taskId = taskId,
                    taskSummary = task.summary,
                    taskDescription = task.description,
                    reminderId = reminderId,
                    isHighPriority = ReminderTriggerCalculator.isHighPriority(task),
                    isSnooze = isSnooze,
                )
            } finally {
                pendingResult?.finish()
            }
        }
    }

    companion object {
        const val EXTRA_TASK_ID = "extra_task_id"
        const val EXTRA_REMINDER_ID = "extra_reminder_id"
        const val EXTRA_IS_HIGH_PRIORITY = "extra_is_high_priority"
        const val EXTRA_TRIGGER_EPOCH_MS = "extra_trigger_epoch_ms"
        const val EXTRA_IS_SNOOZE = "extra_is_snooze"
    }
}
