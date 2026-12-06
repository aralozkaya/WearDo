package org.aralozkaya.weardo.feature.alerts

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.aralozkaya.weardo.feature.di.WearDoWatchRuntime
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit

interface WatchReminderSchedulerContract {
    suspend fun syncSchedules(tasks: List<TodoTask>)
    suspend fun scheduleTaskReminders(task: TodoTask)
    suspend fun cancelTaskReminders(taskId: String)
    suspend fun scheduleSnooze(
        task: TodoTask,
        snoozeMinutes: Int = ReminderTriggerCalculator.DEFAULT_SNOOZE_MINUTES,
    )
    fun canScheduleExactAlarms(): Boolean
    fun buildExactAlarmSettingsIntent(): Intent
}

class WatchReminderScheduler(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowProvider: () -> Instant = { Instant.now() },
    private val alarmManagerProvider: () -> AlarmManager? = {
        context.applicationContext.getSystemService(AlarmManager::class.java)
    },
) : WatchReminderSchedulerContract {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val prefsLock = Any()
    private val scheduleMutex = Mutex()

    override suspend fun syncSchedules(tasks: List<TodoTask>) {
        withContext(ioDispatcher) {
            scheduleMutex.withLock {
                val activeIds = tasks.map { it.id }.toSet()
                val previouslyScheduled = readAllTrackedTaskIds()
                for (oldTaskId in previouslyScheduled) {
                    if (oldTaskId !in activeIds) {
                        cancelTaskRemindersInternal(oldTaskId)
                    }
                }
                for (task in tasks) {
                    scheduleTaskRemindersInternal(task)
                }
            }
        }
    }

    override suspend fun scheduleTaskReminders(task: TodoTask) {
        withContext(ioDispatcher) {
            scheduleMutex.withLock {
                scheduleTaskRemindersInternal(task)
            }
        }
    }

    override suspend fun cancelTaskReminders(taskId: String) {
        withContext(ioDispatcher) {
            scheduleMutex.withLock {
                cancelTaskRemindersInternal(taskId)
            }
        }
    }

    override suspend fun scheduleSnooze(task: TodoTask, snoozeMinutes: Int) {
        withContext(ioDispatcher) {
            scheduleMutex.withLock {
                if (!ReminderTriggerCalculator.isTaskEligibleForReminders(task)) {
                    cancelSnoozeInternal(task.id)
                    pruneTrackedTaskIfEmpty(task.id)
                    return@withLock
                }
                val now = nowProvider()
                val snoozeAt = ReminderTriggerCalculator.computeSnoozeTrigger(now, snoozeMinutes)
                val isHighPriority = ReminderTriggerCalculator.isHighPriority(task)
                val snoozeReminderId = ReminderTriggerCalculator.snoozeReminderId(task.id)
                recordScheduledSnooze(task.id, snoozeAt.toEpochMilli())
                scheduleAlarmOrFallback(
                    taskId = task.id,
                    reminderId = snoozeReminderId,
                    triggerAt = snoozeAt,
                    now = now,
                    isHighPriority = isHighPriority,
                )
            }
        }
    }

    override fun canScheduleExactAlarms(): Boolean {
        val alarmManager = alarmManagerProvider() ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }
    }

    override fun buildExactAlarmSettingsIntent(): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${appContext.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${appContext.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

    private fun scheduleTaskRemindersInternal(task: TodoTask) {
        cancelRegularTaskRemindersInternal(task.id)
        val now = nowProvider()
        val snoozeTriggerEpochMs = readSnoozeTriggerEpochMs(task.id)
        if (snoozeTriggerEpochMs != null) {
            if (ReminderTriggerCalculator.isActiveFutureSnooze(task, snoozeTriggerEpochMs, now)) {
                scheduleAlarmOrFallback(
                    taskId = task.id,
                    reminderId = ReminderTriggerCalculator.snoozeReminderId(task.id),
                    triggerAt = Instant.ofEpochMilli(snoozeTriggerEpochMs),
                    now = now,
                    isHighPriority = ReminderTriggerCalculator.isHighPriority(task),
                )
            } else {
                cancelSnoozeInternal(task.id)
            }
        }
        val upcoming = ReminderTriggerCalculator.computeUpcomingTriggers(
            task = task,
            now = now,
            includeGraceWindowSeconds = 0L,
        )
        for (trigger in upcoming) {
            recordScheduledRegularReminder(trigger.taskId, trigger.reminderId)
            scheduleAlarmOrFallback(
                taskId = trigger.taskId,
                reminderId = trigger.reminderId,
                triggerAt = trigger.triggerAt,
                now = now,
                isHighPriority = trigger.isHighPriority,
            )
        }
        pruneTrackedTaskIfEmpty(task.id)
    }

    private fun scheduleAlarmOrFallback(
        taskId: String,
        reminderId: String,
        triggerAt: Instant,
        now: Instant,
        isHighPriority: Boolean,
    ) {
        val triggerMillis = triggerAt.toEpochMilli()
        val requestCode = requestCodeFor(taskId, reminderId)
        val pendingIntent = buildAlarmPendingIntent(
            context = appContext,
            taskId = taskId,
            reminderId = reminderId,
            isHighPriority = isHighPriority,
            requestCode = requestCode,
        )

        val alarmManager = alarmManagerProvider()
        val exactAllowed = canScheduleExactAlarms()
        if (alarmManager != null) {
            if (exactAllowed) {
                try {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerMillis,
                        pendingIntent,
                    )
                    return
                } catch (_: SecurityException) {
                    // Fall through to inexact AlarmManager scheduling without duplicating WorkManager.
                }
            }
            try {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerMillis,
                    pendingIntent,
                )
                return
            } catch (_: SecurityException) {
                // Fall back to WorkManager if AlarmManager rejects scheduling.
            }
        }

        val delayMillis = (triggerMillis - now.toEpochMilli()).coerceAtLeast(0L)
        enqueueWorkFallback(
            taskId = taskId,
            reminderId = reminderId,
            isHighPriority = isHighPriority,
            delayMillis = delayMillis,
        )
    }

    private fun cancelTaskRemindersInternal(taskId: String) {
        cancelRegularTaskRemindersInternal(taskId)
        cancelSnoozeInternal(taskId)
        synchronized(prefsLock) {
            val allTaskIds = prefs.getStringSet(KEY_ALL_TASK_IDS, emptySet()).orEmpty().toMutableSet()
            allTaskIds.remove(taskId)
            prefs.edit()
                .putStringSet(KEY_ALL_TASK_IDS, allTaskIds)
                .commit()
        }
        runCatching {
            WorkManager.getInstance(appContext).cancelAllWorkByTag(workTagForTask(taskId))
        }
    }

    private fun cancelRegularTaskRemindersInternal(taskId: String) {
        val reminderIds = consumeScheduledRegularReminders(taskId)
        val alarmManager = alarmManagerProvider()
        val workManager = runCatching { WorkManager.getInstance(appContext) }.getOrNull()
        for (reminderId in reminderIds) {
            cancelAlarmPendingIntent(appContext, taskId, reminderId, alarmManager)
            workManager?.cancelUniqueWork(uniqueWorkName(taskId, reminderId))
        }
    }

    private fun cancelSnoozeInternal(taskId: String) {
        synchronized(prefsLock) {
            prefs.edit()
                .remove(taskSnoozeTriggerKey(taskId))
                .commit()
        }
        val snoozeReminderId = ReminderTriggerCalculator.snoozeReminderId(taskId)
        cancelAlarmPendingIntent(appContext, taskId, snoozeReminderId, alarmManagerProvider())
        runCatching {
            WorkManager.getInstance(appContext).cancelUniqueWork(uniqueWorkName(taskId, snoozeReminderId))
        }
    }

    private fun readAllTrackedTaskIds(): List<String> = synchronized(prefsLock) {
        prefs.getStringSet(KEY_ALL_TASK_IDS, emptySet()).orEmpty().toList()
    }

    private fun readSnoozeTriggerEpochMs(taskId: String): Long? = synchronized(prefsLock) {
        val key = taskSnoozeTriggerKey(taskId)
        if (prefs.contains(key)) prefs.getLong(key, 0L) else null
    }

    private fun recordScheduledRegularReminder(taskId: String, reminderId: String) {
        synchronized(prefsLock) {
            val allTaskIds = prefs.getStringSet(KEY_ALL_TASK_IDS, emptySet()).orEmpty().toMutableSet()
            allTaskIds.add(taskId)
            val taskKey = taskRemindersKey(taskId)
            val reminderIds = prefs.getStringSet(taskKey, emptySet()).orEmpty().toMutableSet()
            reminderIds.add(reminderId)
            prefs.edit()
                .putStringSet(KEY_ALL_TASK_IDS, allTaskIds)
                .putStringSet(taskKey, reminderIds)
                .commit()
        }
    }

    private fun recordScheduledSnooze(taskId: String, triggerEpochMs: Long) {
        synchronized(prefsLock) {
            val allTaskIds = prefs.getStringSet(KEY_ALL_TASK_IDS, emptySet()).orEmpty().toMutableSet()
            allTaskIds.add(taskId)
            prefs.edit()
                .putStringSet(KEY_ALL_TASK_IDS, allTaskIds)
                .putLong(taskSnoozeTriggerKey(taskId), triggerEpochMs)
                .commit()
        }
    }

    private fun consumeScheduledRegularReminders(taskId: String): Set<String> = synchronized(prefsLock) {
        val taskKey = taskRemindersKey(taskId)
        val existing = prefs.getStringSet(taskKey, emptySet()).orEmpty().toSet()
        prefs.edit()
            .remove(taskKey)
            .commit()
        existing
    }

    private fun pruneTrackedTaskIfEmpty(taskId: String) {
        synchronized(prefsLock) {
            val hasRegular = !prefs.getStringSet(taskRemindersKey(taskId), emptySet()).isNullOrEmpty()
            val hasSnooze = prefs.contains(taskSnoozeTriggerKey(taskId))
            if (!hasRegular && !hasSnooze) {
                val allTaskIds = prefs.getStringSet(KEY_ALL_TASK_IDS, emptySet()).orEmpty().toMutableSet()
                if (allTaskIds.remove(taskId)) {
                    prefs.edit()
                        .putStringSet(KEY_ALL_TASK_IDS, allTaskIds)
                        .commit()
                }
            }
        }
    }

    private fun enqueueWorkFallback(
        taskId: String,
        reminderId: String,
        isHighPriority: Boolean,
        delayMillis: Long,
    ) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<WatchReminderFallbackWorker>()
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .setInputData(
                    workDataOf(
                        WatchReminderAlarmReceiver.EXTRA_TASK_ID to taskId,
                        WatchReminderAlarmReceiver.EXTRA_REMINDER_ID to reminderId,
                        WatchReminderAlarmReceiver.EXTRA_IS_HIGH_PRIORITY to isHighPriority,
                    ),
                )
                .addTag(workTagForTask(taskId))
                .build()

            WorkManager.getInstance(appContext).enqueueUniqueWork(
                uniqueWorkName(taskId, reminderId),
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }
    }

    companion object {
        private const val PREFS_NAME = "weardo_watch_scheduled_reminders"
        private const val KEY_ALL_TASK_IDS = "all_task_ids"
        const val SNOOZE_REMINDER_PREFIX = ReminderTriggerCalculator.SNOOZE_REMINDER_PREFIX

        private fun taskRemindersKey(taskId: String): String = "task_$taskId"
        private fun taskSnoozeTriggerKey(taskId: String): String = "snooze_at_$taskId"

        fun alarmDataUri(taskId: String, reminderId: String): Uri =
            Uri.parse("weardo://watch_reminder/${Uri.encode(taskId)}/${Uri.encode(reminderId)}")

        internal fun stablePositiveHash(input: String): Int {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            val raw = ((digest[0].toInt() and 0x7F) shl 24) or
                ((digest[1].toInt() and 0xFF) shl 16) or
                ((digest[2].toInt() and 0xFF) shl 8) or
                (digest[3].toInt() and 0xFF)
            return raw.coerceAtLeast(1)
        }

        fun requestCodeFor(taskId: String, reminderId: String): Int =
            stablePositiveHash("$taskId\u0000$reminderId")

        fun workTagForTask(taskId: String): String = "weardo_watch_reminder_task_$taskId"

        fun uniqueWorkName(taskId: String, reminderId: String): String =
            "weardo_watch_reminder_${taskId}_$reminderId"

        fun cancelAlarmPendingIntent(
            context: Context,
            taskId: String,
            reminderId: String,
            alarmManager: AlarmManager? = context.applicationContext.getSystemService(AlarmManager::class.java),
        ) {
            val intent = Intent(context, WatchReminderAlarmReceiver::class.java).apply {
                data = alarmDataUri(taskId, reminderId)
            }
            val existing = PendingIntent.getBroadcast(
                context,
                requestCodeFor(taskId, reminderId),
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )
            if (existing != null) {
                alarmManager?.cancel(existing)
                existing.cancel()
            }
        }

        fun buildAlarmPendingIntent(
            context: Context,
            taskId: String,
            reminderId: String,
            isHighPriority: Boolean,
            requestCode: Int = requestCodeFor(taskId, reminderId),
        ): PendingIntent {
            val intent = Intent(context, WatchReminderAlarmReceiver::class.java).apply {
                data = alarmDataUri(taskId, reminderId)
                putExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID, taskId)
                putExtra(WatchReminderAlarmReceiver.EXTRA_REMINDER_ID, reminderId)
                putExtra(WatchReminderAlarmReceiver.EXTRA_IS_HIGH_PRIORITY, isHighPriority)
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}

class WatchReminderFallbackWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val taskId = inputData.getString(WatchReminderAlarmReceiver.EXTRA_TASK_ID) ?: return Result.failure()
        val reminderId = inputData.getString(WatchReminderAlarmReceiver.EXTRA_REMINDER_ID).orEmpty()
        val isHighPriority = inputData.getBoolean(WatchReminderAlarmReceiver.EXTRA_IS_HIGH_PRIORITY, false)
        val container = WearDoWatchRuntime.resolve(applicationContext)
        val task = if (container != null) {
            val resolved = container.taskRepository.getTask(taskId)
            if (resolved == null || !ReminderTriggerCalculator.isTaskEligibleForReminders(resolved)) {
                return Result.success()
            }
            val isSnooze = reminderId.startsWith(WatchReminderScheduler.SNOOZE_REMINDER_PREFIX)
            if (reminderId.isNotEmpty() && !isSnooze && resolved.reminders.none { it.id == reminderId }) {
                return Result.success()
            }
            resolved
        } else {
            null
        }
        if (reminderId.isNotEmpty()) {
            WatchReminderScheduler.cancelAlarmPendingIntent(applicationContext, taskId, reminderId)
        }
        WatchReminderNotificationPoster.postReminderNotification(
            context = applicationContext,
            taskId = taskId,
            taskSummary = task?.summary ?: "Task reminder",
            taskDescription = task?.description,
            reminderId = reminderId,
            isHighPriority = task?.let(ReminderTriggerCalculator::isHighPriority) ?: isHighPriority,
        )
        return Result.success()
    }
}
