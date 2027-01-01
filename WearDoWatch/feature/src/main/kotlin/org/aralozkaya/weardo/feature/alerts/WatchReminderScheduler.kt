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
    suspend fun markReminderDelivered(
        taskId: String,
        reminderId: String,
        triggerEpochMs: Long? = null,
        cancelWork: Boolean = true,
        isSnooze: Boolean? = null,
    ): Boolean = true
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

    private data class PendingWorkFallback(
        val taskId: String,
        val reminderId: String,
        val isHighPriority: Boolean,
        val triggerEpochMs: Long,
        val delayMillis: Long,
        val isSnooze: Boolean,
        val policy: ExistingWorkPolicy,
    )

    override suspend fun syncSchedules(tasks: List<TodoTask>) {
        val pendingWork = mutableListOf<PendingWorkFallback>()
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
                    scheduleTaskRemindersInternal(task, pendingWork)
                }
            }
            flushPendingWorkFallbacks(pendingWork)
        }
    }

    override suspend fun scheduleTaskReminders(task: TodoTask) {
        val pendingWork = mutableListOf<PendingWorkFallback>()
        withContext(ioDispatcher) {
            scheduleMutex.withLock {
                scheduleTaskRemindersInternal(task, pendingWork)
            }
            flushPendingWorkFallbacks(pendingWork)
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
        isSnooze: Boolean?,
    ): Boolean = withContext(ioDispatcher) {
        scheduleMutex.withLock {
            if (reminderId.isBlank()) return@withLock true
            val resolvedIsSnooze = isSnooze ?: ReminderTriggerCalculator.isSnoozeReminderIdForTask(taskId, reminderId)
            if (resolvedIsSnooze) {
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
                cancelAlarmPendingIntent(appContext, taskId, reminderId, alarmManagerProvider(), isSnooze = false)
                if (cancelWork) {
                    runCatching {
                        WorkManager.getInstance(appContext)
                            .cancelUniqueWork(uniqueWorkName(taskId, reminderId, isSnooze = false))
                    }
                }
            }
            pruneTrackedTaskIfEmpty(taskId)
            true
        }
    }

    override suspend fun scheduleSnooze(task: TodoTask, snoozeMinutes: Int) {
        val pendingWork = mutableListOf<PendingWorkFallback>()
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
                    isSnooze = true,
                    pendingWork = pendingWork,
                )
            }
            flushPendingWorkFallbacks(pendingWork)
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

    private fun scheduleTaskRemindersInternal(
        task: TodoTask,
        pendingWork: MutableList<PendingWorkFallback>,
    ) {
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
                        // Do not rely on PendingIntent token presence: platform revocation can drop the alarm
                        // while keeping its token. Recovery work uses KEEP + markReminderDelivered's trigger claim.
                        pendingWork += PendingWorkFallback(
                            taskId = task.id,
                            reminderId = prevId,
                            isHighPriority = ReminderTriggerCalculator.isHighPriority(task),
                            triggerEpochMs = desired.toEpochMilli(),
                            delayMillis = 0L,
                            isSnooze = false,
                            policy = ExistingWorkPolicy.KEEP,
                        )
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
                    isSnooze = true,
                    pendingWork = pendingWork,
                )
            } else {
                // Keep overdue snooze recovery independent of PendingIntent token presence.
                pendingWork += PendingWorkFallback(
                    taskId = task.id,
                    reminderId = snoozeReminderId,
                    isHighPriority = ReminderTriggerCalculator.isHighPriority(task),
                    triggerEpochMs = snoozeTriggerEpochMs,
                    delayMillis = 0L,
                    isSnooze = true,
                    policy = ExistingWorkPolicy.KEEP,
                )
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
                isSnooze = false,
                pendingWork = pendingWork,
            )
        }
        pruneTrackedTaskIfEmpty(task.id)
    }

    private fun flushPendingWorkFallbacks(pendingWork: List<PendingWorkFallback>) {
        for (item in pendingWork) {
            enqueueWorkFallback(
                taskId = item.taskId,
                reminderId = item.reminderId,
                isHighPriority = item.isHighPriority,
                triggerEpochMs = item.triggerEpochMs,
                delayMillis = item.delayMillis,
                isSnooze = item.isSnooze,
                policy = item.policy,
            )
        }
    }

    private fun scheduleAlarmOrFallback(
        taskId: String,
        reminderId: String,
        triggerAt: Instant,
        now: Instant,
        isHighPriority: Boolean,
        isSnooze: Boolean = false,
        pendingWork: MutableList<PendingWorkFallback>,
    ) {
        val triggerMillis = triggerAt.toEpochMilli()
        val requestCode = requestCodeFor(taskId, reminderId, isSnooze = isSnooze)
        val pendingIntent = buildAlarmPendingIntent(
            context = appContext,
            taskId = taskId,
            reminderId = reminderId,
            isHighPriority = isHighPriority,
            requestCode = requestCode,
            triggerEpochMs = triggerMillis,
            isSnooze = isSnooze,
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
        pendingWork += PendingWorkFallback(
            taskId = taskId,
            reminderId = reminderId,
            isHighPriority = isHighPriority,
            triggerEpochMs = triggerMillis,
            delayMillis = delayMillis,
            isSnooze = isSnooze,
            policy = ExistingWorkPolicy.REPLACE,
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
        cancelAlarmPendingIntent(appContext, taskId, reminderId, alarmManager, isSnooze = false)
        runCatching {
            WorkManager.getInstance(appContext)
                .cancelUniqueWork(uniqueWorkName(taskId, reminderId, isSnooze = false))
        }
    }

    private fun cancelRegularTaskRemindersInternal(taskId: String) {
        val reminderIds = consumeScheduledRegularReminders(taskId)
        val alarmManager = alarmManagerProvider()
        val workManager = runCatching { WorkManager.getInstance(appContext) }.getOrNull()
        for (reminderId in reminderIds) {
            cancelAlarmPendingIntent(appContext, taskId, reminderId, alarmManager, isSnooze = false)
            workManager?.cancelUniqueWork(uniqueWorkName(taskId, reminderId, isSnooze = false))
        }
    }

    private fun cancelSnoozeInternal(taskId: String, cancelWork: Boolean = true) {
        synchronized(prefsLock) {
            prefs.edit()
                .remove(taskSnoozeTriggerKey(taskId))
                .commit()
        }
        val snoozeReminderId = ReminderTriggerCalculator.snoozeReminderId(taskId)
        cancelAlarmPendingIntent(appContext, taskId, snoozeReminderId, alarmManagerProvider(), isSnooze = true)
        if (cancelWork) {
            runCatching {
                WorkManager.getInstance(appContext)
                    .cancelUniqueWork(uniqueWorkName(taskId, snoozeReminderId, isSnooze = true))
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
        isSnooze: Boolean = false,
        policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE,
    ) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<WatchReminderFallbackWorker>()
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .setInputData(
                    workDataOf(
                        WatchReminderAlarmReceiver.EXTRA_TASK_ID to taskId,
                        WatchReminderAlarmReceiver.EXTRA_REMINDER_ID to reminderId,
                        WatchReminderAlarmReceiver.EXTRA_IS_HIGH_PRIORITY to isHighPriority,
                        WatchReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS to triggerEpochMs,
                        WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE to isSnooze,
                    ),
                )
                .addTag(workTagForTask(taskId))
                .build()

            WorkManager.getInstance(appContext).enqueueUniqueWork(
                uniqueWorkName(taskId, reminderId, isSnooze = isSnooze),
                policy,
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
        private fun regularTriggerKey(taskId: String, reminderId: String): String =
            "regular_at_${taskId}_$reminderId"

        fun hasPendingAlarmIntent(
            context: Context,
            taskId: String,
            reminderId: String,
            isSnooze: Boolean = false,
        ): Boolean {
            val intent = Intent(context, WatchReminderAlarmReceiver::class.java).apply {
                data = alarmDataUri(taskId, reminderId, isSnooze = isSnooze)
            }
            return PendingIntent.getBroadcast(
                context,
                requestCodeFor(taskId, reminderId, isSnooze = isSnooze),
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            ) != null
        }

        fun alarmDataUri(taskId: String, reminderId: String, isSnooze: Boolean = false): Uri =
            if (isSnooze) {
                Uri.parse("weardo://watch_reminder/${Uri.encode(taskId)}/snooze/${Uri.encode(reminderId)}")
            } else {
                Uri.parse("weardo://watch_reminder/${Uri.encode(taskId)}/${Uri.encode(reminderId)}")
            }

        internal fun stablePositiveHash(input: String): Int {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            val raw = ((digest[0].toInt() and 0x7F) shl 24) or
                ((digest[1].toInt() and 0xFF) shl 16) or
                ((digest[2].toInt() and 0xFF) shl 8) or
                (digest[3].toInt() and 0xFF)
            return raw.coerceAtLeast(1)
        }

        fun requestCodeFor(taskId: String, reminderId: String, isSnooze: Boolean = false): Int =
            if (isSnooze) {
                stablePositiveHash("snooze\u0000$taskId\u0000$reminderId")
            } else {
                stablePositiveHash("$taskId\u0000$reminderId")
            }

        fun workTagForTask(taskId: String): String = "weardo_watch_reminder_task_$taskId"

        fun uniqueWorkName(taskId: String, reminderId: String, isSnooze: Boolean = false): String =
            if (isSnooze) {
                "weardo_watch_reminder_snooze_${taskId}_$reminderId"
            } else {
                "weardo_watch_reminder_${taskId}_$reminderId"
            }

        fun cancelAlarmPendingIntent(
            context: Context,
            taskId: String,
            reminderId: String,
            alarmManager: AlarmManager? = context.applicationContext.getSystemService(AlarmManager::class.java),
            isSnooze: Boolean = false,
        ) {
            val intent = Intent(context, WatchReminderAlarmReceiver::class.java).apply {
                data = alarmDataUri(taskId, reminderId, isSnooze = isSnooze)
            }
            val existing = PendingIntent.getBroadcast(
                context,
                requestCodeFor(taskId, reminderId, isSnooze = isSnooze),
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
            requestCode: Int = -1,
            triggerEpochMs: Long? = null,
            isSnooze: Boolean = false,
        ): PendingIntent {
            val resolvedRequestCode = if (requestCode >= 0) {
                requestCode
            } else {
                requestCodeFor(taskId, reminderId, isSnooze = isSnooze)
            }
            val intent = Intent(context, WatchReminderAlarmReceiver::class.java).apply {
                data = alarmDataUri(taskId, reminderId, isSnooze = isSnooze)
                putExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID, taskId)
                putExtra(WatchReminderAlarmReceiver.EXTRA_REMINDER_ID, reminderId)
                putExtra(WatchReminderAlarmReceiver.EXTRA_IS_HIGH_PRIORITY, isHighPriority)
                putExtra(WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE, isSnooze)
                if (triggerEpochMs != null) {
                    putExtra(WatchReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS, triggerEpochMs)
                }
            }
            return PendingIntent.getBroadcast(
                context,
                resolvedRequestCode,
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
        val triggerEpochMs = inputData.getLong(WatchReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS, -1L)
            .takeIf { it > 0L }
        val explicitIsSnooze = if (inputData.keyValueMap.containsKey(WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE)) {
            inputData.getBoolean(WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE, false)
        } else {
            null
        }
        val isSnooze = explicitIsSnooze ?: ReminderTriggerCalculator.isSnoozeReminderIdForTask(taskId, reminderId)
        val container = WearDoWatchRuntime.resolve(applicationContext)
        val task = if (container != null) {
            val resolved = container.taskRepository.getTask(taskId)
            if (resolved == null || !ReminderTriggerCalculator.isTaskEligibleForReminders(resolved)) {
                container.reminderScheduler.markReminderDelivered(
                    taskId = taskId,
                    reminderId = reminderId,
                    triggerEpochMs = triggerEpochMs,
                    cancelWork = false,
                    isSnooze = isSnooze,
                )
                return Result.success()
            }
            if (reminderId.isNotEmpty() && !isSnooze) {
                val matchingReminder = resolved.reminders.firstOrNull { it.id == reminderId }
                if (matchingReminder == null) {
                    container.reminderScheduler.markReminderDelivered(
                        taskId = taskId,
                        reminderId = reminderId,
                        triggerEpochMs = triggerEpochMs,
                        cancelWork = false,
                        isSnooze = false,
                    )
                    return Result.success()
                }
                val currentTriggerMs = ReminderTriggerCalculator.computeTriggerInstant(resolved, matchingReminder)
                    ?.toEpochMilli()
                if (triggerEpochMs != null && currentTriggerMs != triggerEpochMs) {
                    container.reminderScheduler.markReminderDelivered(
                        taskId = taskId,
                        reminderId = reminderId,
                        triggerEpochMs = triggerEpochMs,
                        cancelWork = false,
                        isSnooze = false,
                    )
                    return Result.success()
                }
            }
            val accepted = container.reminderScheduler.markReminderDelivered(
                taskId = taskId,
                reminderId = reminderId,
                triggerEpochMs = triggerEpochMs,
                cancelWork = false,
                isSnooze = isSnooze,
            )
            if (!accepted) {
                return Result.success()
            }
            resolved
        } else {
            null
        }
        if (reminderId.isNotEmpty()) {
            WatchReminderScheduler.cancelAlarmPendingIntent(
                applicationContext,
                taskId,
                reminderId,
                isSnooze = isSnooze,
            )
        }
        WatchReminderNotificationPoster.postReminderNotification(
            context = applicationContext,
            taskId = taskId,
            taskSummary = task?.summary ?: "Task reminder",
            taskDescription = task?.description,
            reminderId = reminderId,
            isHighPriority = task?.let(ReminderTriggerCalculator::isHighPriority) ?: isHighPriority,
            isSnooze = isSnooze,
        )
        return Result.success()
    }
}
