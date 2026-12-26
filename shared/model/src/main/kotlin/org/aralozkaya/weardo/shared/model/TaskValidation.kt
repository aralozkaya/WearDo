package org.aralozkaya.weardo.shared.model

/**
 * Shared validation & normalization rules for VTODO tasks.
 */
object TaskValidation {
    const val MIN_PRIORITY = 0
    const val MAX_PRIORITY = 9
    const val MIN_PERCENT_COMPLETE = 0
    const val MAX_PERCENT_COMPLETE = 100

    fun clampPriority(priority: Int): Int = priority.coerceIn(MIN_PRIORITY, MAX_PRIORITY)

    fun clampPercentComplete(percentComplete: Int): Int =
        percentComplete.coerceIn(MIN_PERCENT_COMPLETE, MAX_PERCENT_COMPLETE)

    fun normalizeCategories(categories: List<String>): List<String> =
        categories.asSequence()
            .flatMap { it.split(',').asSequence() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()

    /**
     * Trims, filters blanks, and deduplicates already-split category tokens without
     * splitting on internal commas (preserving RFC 5545 escaped commas `\,`).
     */
    fun sanitizeCategories(categories: List<String>): List<String> =
        categories.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()

    fun sanitizeParentUid(taskUid: String, candidateParentUid: String?): String? {
        val trimmed = candidateParentUid?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (trimmed == taskUid.trim()) null else trimmed
    }

    /**
     * Detects whether setting [candidateParentUid] on [taskUid] would introduce a cycle.
     */
    fun wouldCreateParentCycle(
        taskUid: String,
        candidateParentUid: String?,
        parentUidByTaskUid: Map<String, String?>,
    ): Boolean {
        val normalizedTaskUid = taskUid.trim()
        val initial = candidateParentUid?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (initial == normalizedTaskUid) return true
        val visited = mutableSetOf(normalizedTaskUid)
        var current: String? = initial
        while (current != null) {
            if (!visited.add(current)) return true
            current = parentUidByTaskUid[current]?.trim()?.takeIf { it.isNotEmpty() }
        }
        return false
    }

    fun validate(task: TodoTask): List<String> {
        val errors = mutableListOf<String>()
        if (task.uid.isBlank()) {
            errors += "Task UID must not be blank."
        }
        if (task.summary.isBlank()) {
            errors += "Task summary must not be blank."
        }
        if (task.priority !in MIN_PRIORITY..MAX_PRIORITY) {
            errors += "Priority must be between $MIN_PRIORITY and $MAX_PRIORITY."
        }
        if (task.percentComplete !in MIN_PERCENT_COMPLETE..MAX_PERCENT_COMPLETE) {
            errors += "Percent complete must be between $MIN_PERCENT_COMPLETE and $MAX_PERCENT_COMPLETE."
        }
        if (!task.parentUid.isNullOrBlank() && task.parentUid.trim() == task.uid.trim()) {
            errors += "Task cannot reference itself as parent."
        }
        if (task.dtStart != null && task.due != null && task.due.isBefore(task.dtStart)) {
            errors += "Due date cannot be earlier than start date."
        }
        return errors
    }
}
