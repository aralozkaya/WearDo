package org.aralozkaya.weardo.feature.alerts

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.WorkManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.feature.di.WearDoWatchRuntime
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator
import org.aralozkaya.weardo.shared.sync.SyncTrigger

object WatchReminderNotificationPoster {
    fun notificationIdForTask(taskId: String): Int =
        WatchReminderScheduler.stablePositiveHash("watch\u0000$taskId")

    fun cancelNotificationForTask(context: Context, taskId: String) {
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(notificationIdForTask(taskId))
    }

    fun buildLaunchAppIntent(context: Context, taskId: String? = null): Intent {
        val packageLaunch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val intent = packageLaunch ?: Intent().apply {
            component = ComponentName(context.packageName, "org.aralozkaya.weardo.MainActivity")
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        return intent.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (taskId != null) {
                data = WatchReminderScheduler.alarmDataUri(taskId, "open")
                putExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID, taskId)
            }
        }
    }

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

        WatchNotificationChannels.ensureChannels(context)
        val channelId = WatchNotificationChannels.channelIdForPriority(isHighPriority)
        val notificationId = notificationIdForTask(taskId)

        val contentPendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            buildLaunchAppIntent(context, taskId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val completeIntent = Intent(context, WatchReminderActionReceiver::class.java).apply {
            action = WatchReminderActionReceiver.ACTION_COMPLETE_TASK
            data = WatchReminderScheduler.alarmDataUri(taskId, "complete")
            putExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID, taskId)
            putExtra(WatchReminderActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val completePendingIntent = PendingIntent.getBroadcast(
            context,
            WatchReminderScheduler.requestCodeFor(taskId, "complete"),
            completeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val snoozeIntent = Intent(context, WatchReminderActionReceiver::class.java).apply {
            action = WatchReminderActionReceiver.ACTION_SNOOZE_TASK
            data = WatchReminderScheduler.alarmDataUri(taskId, "snooze:$reminderId")
            putExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID, taskId)
            putExtra(WatchReminderAlarmReceiver.EXTRA_REMINDER_ID, reminderId)
            putExtra(WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE, isSnooze)
            putExtra(WatchReminderActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val snoozePendingIntent = PendingIntent.getBroadcast(
            context,
            WatchReminderScheduler.requestCodeFor(taskId, "snooze:$reminderId"),
            snoozeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val completeAction = NotificationCompat.Action.Builder(
            android.R.drawable.checkbox_on_background,
            "Complete",
            completePendingIntent,
        ).build()

        val snoozeAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_recent_history,
            "Snooze 15m",
            snoozePendingIntent,
        ).build()

        val wearableExtender = NotificationCompat.WearableExtender()
            .addAction(completeAction)
            .addAction(snoozeAction)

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
            .setContentIntent(contentPendingIntent)
            .addAction(completeAction)
            .addAction(snoozeAction)
            .extend(wearableExtender)

        context.getSystemService(NotificationManager::class.java)
            ?.notify(notificationId, builder.build())
    }
}

class WatchReminderAlarmReceiver : BroadcastReceiver() {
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

        val container = WearDoWatchRuntime.resolve(context)
        if (container == null) {
            if (reminderId.isNotEmpty()) {
                runCatching {
                    WorkManager.getInstance(context)
                        .cancelUniqueWork(
                            WatchReminderScheduler.uniqueWorkName(taskId, reminderId, isSnooze = isSnooze),
                        )
                }
            }
            WatchReminderNotificationPoster.postReminderNotification(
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
                val task = container.taskRepository.getTask(taskId)
                if (task == null || !ReminderTriggerCalculator.isTaskEligibleForReminders(task)) {
                    container.reminderScheduler.markReminderDelivered(
                        taskId = taskId,
                        reminderId = reminderId,
                        triggerEpochMs = triggerEpochMs,
                        cancelWork = true,
                        isSnooze = isSnooze,
                    )
                    return@launch
                }
                if (reminderId.isNotEmpty() && !isSnooze) {
                    val matchingReminder = task.reminders.firstOrNull { it.id == reminderId }
                    if (matchingReminder == null) {
                        container.reminderScheduler.markReminderDelivered(
                            taskId = taskId,
                            reminderId = reminderId,
                            triggerEpochMs = triggerEpochMs,
                            cancelWork = true,
                            isSnooze = false,
                        )
                        return@launch
                    }
                    val currentTriggerMs = ReminderTriggerCalculator.computeTriggerInstant(task, matchingReminder)
                        ?.toEpochMilli()
                    if (triggerEpochMs != null && currentTriggerMs != triggerEpochMs) {
                        container.reminderScheduler.markReminderDelivered(
                            taskId = taskId,
                            reminderId = reminderId,
                            triggerEpochMs = triggerEpochMs,
                            cancelWork = true,
                            isSnooze = false,
                        )
                        return@launch
                    }
                }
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
                WatchReminderNotificationPoster.postReminderNotification(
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

class WatchReminderActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val taskId = intent.getStringExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID) ?: return
        val notificationId = intent.getIntExtra(
            EXTRA_NOTIFICATION_ID,
            WatchReminderNotificationPoster.notificationIdForTask(taskId),
        )
        context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)

        val container = WearDoWatchRuntime.resolve(context) ?: return
        val pendingResult = goAsync()
        container.receiverScope.launch(container.ioDispatcher) {
            try {
                when (intent.action) {
                    ACTION_COMPLETE_TASK -> {
                        container.taskRepository.completeIfOpen(taskId)
                        container.reminderScheduler.cancelTaskReminders(taskId)
                        container.widgetRefresher.refreshAll()
                        val mode = container.settingsRepository.getSyncConfig().mode
                        if (mode != SyncMode.LOCAL_ONLY) {
                            runCatching { container.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION) }
                            container.widgetRefresher.refreshAll()
                        }
                    }
                    ACTION_SNOOZE_TASK -> {
                        val originalReminderId = intent.getStringExtra(WatchReminderAlarmReceiver.EXTRA_REMINDER_ID).orEmpty()
                        val explicitIsSnooze = if (intent.hasExtra(WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE)) {
                            intent.getBooleanExtra(WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE, false)
                        } else {
                            null
                        }
                        val isSnooze = explicitIsSnooze
                            ?: ReminderTriggerCalculator.isSnoozeReminderIdForTask(taskId, originalReminderId)
                        if (originalReminderId.isNotEmpty()) {
                            container.reminderScheduler.markReminderDelivered(
                                taskId = taskId,
                                reminderId = originalReminderId,
                                cancelWork = true,
                                isSnooze = isSnooze,
                            )
                            runCatching {
                                WorkManager.getInstance(context).cancelUniqueWork(
                                    WatchReminderScheduler.uniqueWorkName(
                                        taskId,
                                        originalReminderId,
                                        isSnooze = isSnooze,
                                    ),
                                )
                            }
                            WatchReminderScheduler.cancelAlarmPendingIntent(
                                context,
                                taskId,
                                originalReminderId,
                                isSnooze = isSnooze,
                            )
                        }
                        val task = container.taskRepository.getTask(taskId)
                        if (task != null && ReminderTriggerCalculator.isTaskEligibleForReminders(task)) {
                            container.reminderScheduler.scheduleSnooze(
                                task = task,
                                snoozeMinutes = ReminderTriggerCalculator.DEFAULT_SNOOZE_MINUTES,
                            )
                        }
                    }
                }
            } finally {
                pendingResult?.finish()
            }
        }
    }

    companion object {
        const val ACTION_COMPLETE_TASK = "org.aralozkaya.weardo.action.COMPLETE_TASK"
        const val ACTION_SNOOZE_TASK = "org.aralozkaya.weardo.action.SNOOZE_TASK"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
    }
}

class WatchBootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        val container = WearDoWatchRuntime.resolve(context) ?: return
        val pendingResult = goAsync()
        container.receiverScope.launch(container.ioDispatcher) {
            try {
                WatchNotificationChannels.ensureChannels(context)
                container.reminderScheduler.syncSchedulesFromSource {
                    container.taskRepository
                        .observeTasks(TaskFilter(includeCompleted = false))
                        .first()
                }
            } finally {
                pendingResult?.finish()
            }
        }
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
        )
    }
}
