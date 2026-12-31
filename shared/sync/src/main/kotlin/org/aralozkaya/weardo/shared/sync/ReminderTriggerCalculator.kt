package org.aralozkaya.weardo.shared.sync

import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.model.ReminderRelation
import java.time.Instant

data class ScheduledReminderTrigger(
    val taskId: String,
    val taskUid: String,
    val reminderId: String,
    val triggerAt: Instant,
    val isHighPriority: Boolean,
)

/**
 * Pure-Kotlin VALARM trigger resolver shared across Companion and Watch alert schedulers.
 */
object ReminderTriggerCalculator {
    const val HIGH_PRIORITY_MAX_NUMERIC = 4
    const val DEFAULT_SNOOZE_MINUTES = 15
    const val SNOOZE_REMINDER_PREFIX = "snooze_"

    fun snoozeReminderId(taskId: String): String = "$SNOOZE_REMINDER_PREFIX$taskId"

    fun isSnoozeReminderId(reminderId: String): Boolean =
        reminderId.startsWith(SNOOZE_REMINDER_PREFIX)

    fun isSnoozeReminderIdForTask(taskId: String, reminderId: String): Boolean =
        reminderId == snoozeReminderId(taskId)

    fun isActiveFutureSnooze(
        task: TodoTask,
        snoozeTriggerEpochMs: Long?,
        now: Instant = Instant.now(),
    ): Boolean = snoozeTriggerEpochMs != null &&
        snoozeTriggerEpochMs > now.toEpochMilli() &&
        isTaskEligibleForReminders(task)

    fun isHighPriority(task: TodoTask): Boolean =
        task.priority in 1..HIGH_PRIORITY_MAX_NUMERIC

    fun isTaskEligibleForReminders(task: TodoTask): Boolean =
        task.status != TaskStatus.COMPLETED &&
            task.status != TaskStatus.CANCELLED &&
            task.syncState != SyncState.PENDING_DELETE

    fun computeTriggerInstant(
        task: TodoTask,
        reminder: TaskReminder,
    ): Instant? {
        if (!isTaskEligibleForReminders(task)) return null
        if (reminder.triggerAt != null) {
            return reminder.triggerAt
        }
        val anchor = when (reminder.relation) {
            ReminderRelation.START -> task.dtStart ?: task.due
            ReminderRelation.END -> task.due ?: task.dtStart
        } ?: return null

        return anchor.plusSeconds(reminder.effectiveOffsetSeconds)
    }

    fun computeUpcomingTriggers(
        task: TodoTask,
        now: Instant = Instant.now(),
        includeGraceWindowSeconds: Long = 0L,
    ): List<ScheduledReminderTrigger> {
        if (!isTaskEligibleForReminders(task)) return emptyList()
        val threshold = now.minusSeconds(includeGraceWindowSeconds.coerceAtLeast(0L))
        val highPriority = isHighPriority(task)
        return task.reminders.mapNotNull { reminder ->
            val trigger = computeTriggerInstant(task, reminder) ?: return@mapNotNull null
            if (trigger.isBefore(threshold)) return@mapNotNull null
            ScheduledReminderTrigger(
                taskId = task.id,
                taskUid = task.uid,
                reminderId = reminder.id,
                triggerAt = trigger,
                isHighPriority = highPriority,
            )
        }.sortedBy { it.triggerAt }
    }

    fun computeSnoozeTrigger(
        now: Instant = Instant.now(),
        snoozeMinutes: Int = DEFAULT_SNOOZE_MINUTES,
    ): Instant = now.plusSeconds(snoozeMinutes.coerceAtLeast(1).toLong() * 60L)
}
