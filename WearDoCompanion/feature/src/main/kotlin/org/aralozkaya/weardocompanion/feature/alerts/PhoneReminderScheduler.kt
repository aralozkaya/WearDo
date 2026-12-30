package org.aralozkaya.weardocompanion.feature.alerts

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
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator
import org.aralozkaya.weardocompanion.feature.di.WearDoReminderRuntime
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit

interface ReminderScheduler {
    suspend fun syncSchedules(tasks: List<TodoTask>)
    suspend fun scheduleTaskReminders(task: TodoTask)
    suspend fun cancelTaskReminders(taskId: String)
    suspend fun scheduleSnooze(task: TodoTask, snoozeMinutes: Int = ReminderTriggerCalculator.DEFAULT_SNOOZE_MINUTES)
    suspend fun markReminderDelivered(
        taskId: String,
        reminderId: String,
        triggerEpochMs: Long? = null,
        cancelWork: Boolean = true,
    ): Boolean = true
    fun canScheduleExactAlarms(): Boolean
    fun buildExactAlarmSettingsIntent(): Intent
}

class PhoneReminderScheduler(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowProvider: () -> Instant = { Instant.now() },
    private val alarmManagerProvider: () -> AlarmManager? = {
        context.applicationContext.getSystemService(AlarmManager::class.java)
    },
) : ReminderScheduler {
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

    override suspend fun markReminderDelivered(
        taskId: String,
        reminderId: String,
        triggerEpochMs: Long?,
        cancelWork: Boolean,
    ): Boolean = withContext(ioDispatcher) {
        scheduleMutex.withLock {
            if (reminderId.isBlank()) return@withLock true
            if (ReminderTriggerCalculator.isSnoozeReminderId(reminderId)) {
                val tracked = readSnoozeTriggerEpochMs(taskId)
                if (triggerEpochMs != null && tracked != triggerEpochMs) {
                    return@withLock false
                }
                cancelSnoozeInternal(taskId, cancelWork = cancelWork)
            } else {
                val tracked = readRegularTriggerEpochMs(taskId, reminderId)
                if (triggerEpochMs != null && tracked != triggerEpochMs) {
                    return@withLock false
                }
                removeTrackedRegularReminder(taskId, reminderId)
                cancelAlarmPendingIntent(appContext, taskId, reminderId, alarmManagerProvider())
                if (cancelWork) {
                    runCatching {
                        WorkManager.getInstance(appContext).cancelUniqueWork(uniqueWorkName(taskId, reminderId))
                    }
                }
            }
            pruneTrackedTaskIfEmpty(taskId)
            true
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
        if (!ReminderTriggerCalculator.isTaskEligibleForReminders(task)) {
            cancelTaskRemindersInternal(task.id)
            return
        }
        val now = nowProvider()
        val desiredById = task.reminders.mapNotNull { reminder ->
            ReminderTriggerCalculator.computeTriggerInstant(task, reminder)?.let { reminder.id to it }
        }.toMap()
        val prevTriggers = readScheduledRegularRemindersWithTriggers(task.id)

        for ((prevId, prevTriggerMs) in prevTriggers) {
            val desired = desiredById[prevId]
            when {
                desired == null -> {
                    cancelSingleRegularReminderInternal(task.id, prevId)
                }
                desired.isBefore(now) -> {
                    val isUndeliveredOverdue = prevTriggerMs != null && prevTriggerMs == desired.toEpochMilli()
                    if (isUndeliveredOverdue) {
                        if (!hasPendingAlarmOrWork(task.id, prevId)) {
                            scheduleAlarmOrFallback(
                                taskId = task.id,
                                reminderId = prevId,
                                triggerAt = desired,
                                now = now,
                                isHighPriority = ReminderTriggerCalculator.isHighPriority(task),
                            )
                        }
                    } else {
                        cancelSingleRegularReminderInternal(task.id, prevId)
                    }
                }
            }
        }

        val snoozeTriggerEpochMs = readSnoozeTriggerEpochMs(task.id)
        if (snoozeTriggerEpochMs != null) {
            val snoozeReminderId = ReminderTriggerCalculator.snoozeReminderId(task.id)
            if (snoozeTriggerEpochMs > now.toEpochMilli()) {
                scheduleAlarmOrFallback(
                    taskId = task.id,
                    reminderId = snoozeReminderId,
                    triggerAt = Instant.ofEpochMilli(snoozeTriggerEpochMs),
                    now = now,
                    isHighPriority = ReminderTriggerCalculator.isHighPriority(task),
                )
            } else {
                // Keep overdue snooze pending until delivery is resolved.
                if (!hasPendingAlarmOrWork(task.id, snoozeReminderId)) {
                    scheduleAlarmOrFallback(
                        taskId = task.id,
                        reminderId = snoozeReminderId,
                        triggerAt = Instant.ofEpochMilli(snoozeTriggerEpochMs),
                        now = now,
                        isHighPriority = ReminderTriggerCalculator.isHighPriority(task),
                    )
                }
            }
        }

        val upcoming = ReminderTriggerCalculator.computeUpcomingTriggers(
            task = task,
            now = now,
            includeGraceWindowSeconds = 0L,
        )
        for (trigger in upcoming) {
            recordScheduledRegularReminder(trigger.taskId, trigger.reminderId, trigger.triggerAt.toEpochMilli())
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

    private fun hasPendingAlarmOrWork(taskId: String, reminderId: String): Boolean {
        if (hasPendingAlarmIntent(appContext, taskId, reminderId)) return true
        val workInfos = runCatching {
            WorkManager.getInstance(appContext).getWorkInfosForUniqueWork(uniqueWorkName(taskId, reminderId)).get()
        }.getOrNull() ?: return false
        return workInfos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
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
            triggerEpochMs = triggerMillis,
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

        // Single fallback via WorkManager only when AlarmManager is unavailable.
        val delayMillis = (triggerMillis - now.toEpochMilli()).coerceAtLeast(0L)
        enqueueWorkFallback(
            taskId = taskId,
            reminderId = reminderId,
            isHighPriority = isHighPriority,
            triggerEpochMs = triggerMillis,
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

    private fun cancelSingleRegularReminderInternal(taskId: String, reminderId: String) {
        removeTrackedRegularReminder(taskId, reminderId)
        val alarmManager = alarmManagerProvider()
        cancelAlarmPendingIntent(appContext, taskId, reminderId, alarmManager)
        runCatching {
            WorkManager.getInstance(appContext).cancelUniqueWork(uniqueWorkName(taskId, reminderId))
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

    private fun cancelSnoozeInternal(taskId: String, cancelWork: Boolean = true) {
        synchronized(prefsLock) {
            prefs.edit()
                .remove(taskSnoozeTriggerKey(taskId))
                .commit()
        }
        val snoozeReminderId = ReminderTriggerCalculator.snoozeReminderId(taskId)
        cancelAlarmPendingIntent(appContext, taskId, snoozeReminderId, alarmManagerProvider())
        if (cancelWork) {
            runCatching {
                WorkManager.getInstance(appContext).cancelUniqueWork(uniqueWorkName(taskId, snoozeReminderId))
            }
        }
    }

    private fun readRegularTriggerEpochMs(taskId: String, reminderId: String): Long? = synchronized(prefsLock) {
        val key = regularTriggerKey(taskId, reminderId)
        if (prefs.contains(key)) prefs.getLong(key, 0L) else null
    }

    private fun readAllTrackedTaskIds(): List<String> = synchronized(prefsLock) {
        prefs.getStringSet(KEY_ALL_TASK_IDS, emptySet()).orEmpty().toList()
    }

    private fun readSnoozeTriggerEpochMs(taskId: String): Long? = synchronized(prefsLock) {
        val key = taskSnoozeTriggerKey(taskId)
        if (prefs.contains(key)) prefs.getLong(key, 0L) else null
    }

    private fun readScheduledRegularRemindersWithTriggers(taskId: String): Map<String, Long?> =
        synchronized(prefsLock) {
            val reminderIds = prefs.getStringSet(taskRemindersKey(taskId), emptySet()).orEmpty()
            reminderIds.associateWith { reminderId ->
                val triggerKey = regularTriggerKey(taskId, reminderId)
                if (prefs.contains(triggerKey)) prefs.getLong(triggerKey, 0L) else null
            }
        }

    private fun recordScheduledRegularReminder(taskId: String, reminderId: String, triggerEpochMs: Long) {
        synchronized(prefsLock) {
            val allTaskIds = prefs.getStringSet(KEY_ALL_TASK_IDS, emptySet()).orEmpty().toMutableSet()
            allTaskIds.add(taskId)
            val taskKey = taskRemindersKey(taskId)
            val reminderIds = prefs.getStringSet(taskKey, emptySet()).orEmpty().toMutableSet()
            reminderIds.add(reminderId)
            prefs.edit()
                .putStringSet(KEY_ALL_TASK_IDS, allTaskIds)
                .putStringSet(taskKey, reminderIds)
                .putLong(regularTriggerKey(taskId, reminderId), triggerEpochMs)
                .commit()
        }
    }

    private fun removeTrackedRegularReminder(taskId: String, reminderId: String) {
        synchronized(prefsLock) {
            val taskKey = taskRemindersKey(taskId)
            val reminderIds = prefs.getStringSet(taskKey, emptySet()).orEmpty().toMutableSet()
            reminderIds.remove(reminderId)
            val editor = prefs.edit().remove(regularTriggerKey(taskId, reminderId))
            if (reminderIds.isEmpty()) {
                editor.remove(taskKey)
            } else {
                editor.putStringSet(taskKey, reminderIds)
            }
            editor.commit()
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
        val editor = prefs.edit().remove(taskKey)
        for (reminderId in existing) {
            editor.remove(regularTriggerKey(taskId, reminderId))
        }
        editor.commit()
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
        triggerEpochMs: Long,
        delayMillis: Long,
    ) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<ReminderFallbackWorker>()
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .setInputData(
                    workDataOf(
                        ReminderAlarmReceiver.EXTRA_TASK_ID to taskId,
                        ReminderAlarmReceiver.EXTRA_REMINDER_ID to reminderId,
                        ReminderAlarmReceiver.EXTRA_IS_HIGH_PRIORITY to isHighPriority,
                        ReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS to triggerEpochMs,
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
        private const val PREFS_NAME = "weardo_scheduled_reminders"
        private const val KEY_ALL_TASK_IDS = "all_task_ids"
        const val SNOOZE_REMINDER_PREFIX = ReminderTriggerCalculator.SNOOZE_REMINDER_PREFIX

        private fun taskRemindersKey(taskId: String): String = "task_$taskId"
        private fun taskSnoozeTriggerKey(taskId: String): String = "snooze_at_$taskId"
        private fun regularTriggerKey(taskId: String, reminderId: String): String =
            "regular_at_${taskId}_$reminderId"

        fun hasPendingAlarmIntent(
            context: Context,
            taskId: String,
            reminderId: String,
        ): Boolean {
            val intent = Intent(context, ReminderAlarmReceiver::class.java).apply {
                data = alarmDataUri(taskId, reminderId)
            }
            return PendingIntent.getBroadcast(
                context,
                requestCodeFor(taskId, reminderId),
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            ) != null
        }

        fun alarmDataUri(taskId: String, reminderId: String): Uri =
            Uri.parse("weardo://reminder/${Uri.encode(taskId)}/${Uri.encode(reminderId)}")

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

        fun workTagForTask(taskId: String): String = "weardo_reminder_task_$taskId"

        fun uniqueWorkName(taskId: String, reminderId: String): String =
            "weardo_reminder_${taskId}_$reminderId"

        fun cancelAlarmPendingIntent(
            context: Context,
            taskId: String,
            reminderId: String,
            alarmManager: AlarmManager? = context.applicationContext.getSystemService(AlarmManager::class.java),
        ) {
            val intent = Intent(context, ReminderAlarmReceiver::class.java).apply {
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
            triggerEpochMs: Long? = null,
        ): PendingIntent {
            val intent = Intent(context, ReminderAlarmReceiver::class.java).apply {
                data = alarmDataUri(taskId, reminderId)
                putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, taskId)
                putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID, reminderId)
                putExtra(ReminderAlarmReceiver.EXTRA_IS_HIGH_PRIORITY, isHighPriority)
                if (triggerEpochMs != null) {
                    putExtra(ReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS, triggerEpochMs)
                }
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

class ReminderFallbackWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val taskId = inputData.getString(ReminderAlarmReceiver.EXTRA_TASK_ID) ?: return Result.failure()
        val reminderId = inputData.getString(ReminderAlarmReceiver.EXTRA_REMINDER_ID).orEmpty()
        val isHighPriority = inputData.getBoolean(ReminderAlarmReceiver.EXTRA_IS_HIGH_PRIORITY, false)
        val triggerEpochMs = inputData.getLong(ReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS, -1L).takeIf { it > 0L }
        val container = WearDoReminderRuntime.resolve(applicationContext)
        val task = if (container != null) {
            val accepted = container.reminderScheduler.markReminderDelivered(
                taskId = taskId,
                reminderId = reminderId,
                triggerEpochMs = triggerEpochMs,
                cancelWork = false,
            )
            if (!accepted) {
                return Result.success()
            }
            if (container.settingsRepository.getSyncConfig().mode.isCompanionBridgeOnly()) {
                return Result.success()
            }
            val resolved = container.taskRepository.getTask(taskId)
            if (resolved == null || !ReminderTriggerCalculator.isTaskEligibleForReminders(resolved)) {
                return Result.success()
            }
            val isSnooze = reminderId.startsWith(PhoneReminderScheduler.SNOOZE_REMINDER_PREFIX)
            if (reminderId.isNotEmpty() && !isSnooze && resolved.reminders.none { it.id == reminderId }) {
                return Result.success()
            }
            resolved
        } else {
            null
        }
        if (reminderId.isNotEmpty()) {
            PhoneReminderScheduler.cancelAlarmPendingIntent(applicationContext, taskId, reminderId)
        }
        ReminderNotificationPoster.postReminderNotification(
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
