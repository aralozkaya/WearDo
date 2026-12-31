package org.aralozkaya.weardocompanion.feature.alerts

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.WorkManager
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardocompanion.feature.di.WearDoReminderRuntime

class ReminderActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val taskId = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_TASK_ID) ?: return
        val notificationId = intent.getIntExtra(
            EXTRA_NOTIFICATION_ID,
            ReminderNotificationPoster.notificationIdForTask(taskId),
        )
        context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)

        val container = WearDoReminderRuntime.resolve(context) ?: return
        val pendingResult = goAsync()
        container.receiverScope.launch(container.ioDispatcher) {
            try {
                when (intent.action) {
                    ACTION_COMPLETE_TASK -> {
                        container.taskRepository.completeIfOpen(taskId)
                        container.reminderScheduler.cancelTaskReminders(taskId)
                        val mode = container.settingsRepository.getSyncConfig().mode
                        if (mode != SyncMode.LOCAL_ONLY) {
                            runCatching { container.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION) }
                        }
                    }
                    ACTION_SNOOZE_TASK -> {
                        val originalReminderId = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID).orEmpty()
                        val originalIsSnooze = if (intent.hasExtra(ReminderAlarmReceiver.EXTRA_IS_SNOOZE)) {
                            intent.getBooleanExtra(ReminderAlarmReceiver.EXTRA_IS_SNOOZE, false)
                        } else {
                            ReminderTriggerCalculator.isSnoozeReminderIdForTask(taskId, originalReminderId)
                        }
                        if (originalReminderId.isNotEmpty()) {
                            runCatching {
                                WorkManager.getInstance(context)
                                    .cancelUniqueWork(
                                        PhoneReminderScheduler.uniqueWorkName(
                                            taskId,
                                            originalReminderId,
                                            isSnooze = originalIsSnooze,
                                        ),
                                    )
                            }
                            PhoneReminderScheduler.cancelAlarmPendingIntent(
                                context,
                                taskId,
                                originalReminderId,
                                isSnooze = originalIsSnooze,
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
        const val ACTION_COMPLETE_TASK = "org.aralozkaya.weardocompanion.action.COMPLETE_TASK"
        const val ACTION_SNOOZE_TASK = "org.aralozkaya.weardocompanion.action.SNOOZE_TASK"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
    }
}
