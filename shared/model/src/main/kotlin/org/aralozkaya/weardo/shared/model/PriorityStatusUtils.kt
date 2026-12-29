package org.aralozkaya.weardo.shared.model

import java.time.Instant

/**
 * Shared task status transitions, priority helpers, filtering, and sorting utilities.
 */
object PriorityStatusUtils {
    fun isDone(status: TaskStatus): Boolean =
        status == TaskStatus.COMPLETED || status == TaskStatus.CANCELLED

    fun nextStatusOnToggle(current: TaskStatus): TaskStatus =
        if (current == TaskStatus.COMPLETED) TaskStatus.NEEDS_ACTION else TaskStatus.COMPLETED

    fun toggleCompletion(task: TodoTask, now: Instant = Instant.now()): TodoTask {
        val nextStatus = nextStatusOnToggle(task.status)
        return if (nextStatus == TaskStatus.COMPLETED) {
            task.copy(
                status = TaskStatus.COMPLETED,
                completedAt = now,
                percentComplete = 100,
                updatedAt = now,
            )
        } else {
            task.copy(
                status = TaskStatus.NEEDS_ACTION,
                completedAt = null,
                percentComplete = if (task.percentComplete == 100) 0 else task.percentComplete,
                updatedAt = now,
            )
        }
    }

    fun effectiveProgress(task: TodoTask): Int = when (task.status) {
        TaskStatus.COMPLETED -> 100
        else -> task.percentComplete.coerceIn(0, 100)
    }

    /**
     * Converts RFC 5545 priority (0=undefined, 1=highest..9=lowest) to a sort key where
     * 1 comes first and 0 (undefined) sorts after 9.
     */
    fun prioritySortKey(priority: Int): Int {
        val clamped = TaskValidation.clampPriority(priority)
        return if (clamped == 0) 10 else clamped
    }

    fun filterAndSort(tasks: List<TodoTask>, filter: TaskFilter): List<TodoTask> {
        val query = filter.searchQuery?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val categoryFilter = filter.category?.trim()?.takeIf { it.isNotEmpty() }
        val filtered = tasks.asSequence()
            .filter { it.syncState != SyncState.PENDING_DELETE }
            .filter { filter.collectionId == null || it.collectionId == filter.collectionId }
            .filter { filter.includeCompleted || !isDone(it.status) }
            .filter { filter.parentUid == null || it.parentUid == filter.parentUid }
            .filter { categoryFilter == null || it.categories.any { c -> c.equals(categoryFilter, ignoreCase = true) } }
            .filter {
                query == null ||
                    it.summary.lowercase().contains(query) ||
                    (it.description?.lowercase()?.contains(query) == true) ||
                    it.categories.any { c -> c.lowercase().contains(query) }
            }
            .toList()

        return sortTasks(filtered, filter.sortOrder)
    }

    fun sortTasks(tasks: List<TodoTask>, sortOrder: TaskSortOrder): List<TodoTask> {
        val comparator: Comparator<TodoTask> = when (sortOrder) {
            TaskSortOrder.DUE_DATE -> compareBy<TodoTask>(
                { isDone(it.status) },
                { it.due ?: Instant.MAX },
                { prioritySortKey(it.priority) },
                { it.summary.lowercase() },
            )
            TaskSortOrder.PRIORITY -> compareBy<TodoTask>(
                { isDone(it.status) },
                { prioritySortKey(it.priority) },
                { it.due ?: Instant.MAX },
                { it.summary.lowercase() },
            )
            TaskSortOrder.SUMMARY -> compareBy<TodoTask>(
                { isDone(it.status) },
                { it.summary.lowercase() },
                { it.due ?: Instant.MAX },
            )
            TaskSortOrder.UPDATED_AT -> compareByDescending<TodoTask> { it.updatedAt }
                .thenBy { it.summary.lowercase() }
            TaskSortOrder.STATUS -> compareBy<TodoTask>(
                { it.status.ordinal },
                { it.due ?: Instant.MAX },
                { prioritySortKey(it.priority) },
            )
        }
        return tasks.sortedWith(comparator)
    }
}
