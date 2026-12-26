package org.aralozkaya.weardo.shared.sync

import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TodoTask
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Pure-Kotlin comparison helpers for matching local/pending tasks against Companion snapshots.
 */
object TaskSnapshotMatcher {

    /**
     * @param absoluteRemindersVerified false when the snapshot marks [remoteTask]'s absolute reminders as
     * missing evidence (inactive task or unreadable alarms). Only relative reminders are compared then.
     */
    fun isTaskReflectedInSnapshot(
        localOrPayload: TodoTask?,
        remoteTask: TodoTask,
        absoluteRemindersVerified: Boolean = true,
    ): Boolean {
        if (localOrPayload == null) return true
        val davx5 = remoteTask.collectionId.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX)
        fun comparable(task: TodoTask): List<TaskReminder> {
            val reminders = if (absoluteRemindersVerified) task.reminders else task.reminders.filter { it.triggerAt == null }
            // The DAVx5 bridge substitutes the task summary for a missing alarm description.
            return if (davx5) reminders.map { it.copy(description = it.description ?: task.summary) } else reminders
        }
        return remoteTask.summary == localOrPayload.summary &&
            remoteTask.description == localOrPayload.description &&
            remoteTask.status == localOrPayload.status &&
            remoteTask.priority == localOrPayload.priority &&
            remoteTask.due.truncateToSeconds() == localOrPayload.due.truncateToSeconds() &&
            remoteTask.dtStart.truncateToSeconds() == localOrPayload.dtStart.truncateToSeconds() &&
            remoteTask.completedAt.truncateToSeconds() == localOrPayload.completedAt.truncateToSeconds() &&
            remoteTask.percentComplete == localOrPayload.percentComplete &&
            // Providers may retain unchanged category rows and append new ones in a different order.
            remoteTask.categories.toSet() == localOrPayload.categories.toSet() &&
            remoteTask.recurrenceRule == localOrPayload.recurrenceRule &&
            remoteTask.exDates.map { it.truncatedTo(ChronoUnit.SECONDS) } ==
            localOrPayload.exDates.map { it.truncatedTo(ChronoUnit.SECONDS) } &&
            remoteTask.rDates.map { it.truncatedTo(ChronoUnit.SECONDS) } ==
            localOrPayload.rDates.map { it.truncatedTo(ChronoUnit.SECONDS) } &&
            remoteTask.parentUid == localOrPayload.parentUid &&
            normalizedReminderKeys(comparable(remoteTask)) ==
            normalizedReminderKeys(comparable(localOrPayload))
    }

    private fun Instant?.truncateToSeconds(): Instant? = this?.truncatedTo(ChronoUnit.SECONDS)

    private fun normalizedReminderKeys(reminders: List<TaskReminder>): List<String> =
        reminders.map {
            listOf(
                it.effectiveOffsetSeconds.toString(),
                it.relation.name,
                it.action.name,
                it.triggerAt.truncateToSeconds()?.toEpochMilli()?.toString().orEmpty(),
                it.description?.trim().orEmpty(),
                it.repeatCount.toString(),
                it.snoozeDurationMinutes?.toString().orEmpty(),
            ).joinToString("|")
        }.sorted()
}

// Provider row IDs can change. Consume one occurrence per match, including identical VALARMs.
internal fun TodoTask.missingAbsoluteReminders(cached: TodoTask): List<TaskReminder> {
    fun TaskReminder.key(title: String) = Triple(triggerAt, action, description ?: title)
    val available = reminders.filter { it.triggerAt != null }.groupingBy { it.key(summary) }.eachCount().toMutableMap()
    return cached.reminders.filter { reminder ->
        if (reminder.triggerAt == null) return@filter false
        val key = reminder.key(cached.summary)
        val count = available[key] ?: 0
        if (count > 0) available[key] = count - 1
        count == 0
    }
}
