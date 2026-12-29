package org.aralozkaya.weardo.shared.model

/**
 * Pure-Kotlin human-readable display formatters shared across Phone Companion,
 * Wear OS Watch, Tiles, and Complications.
 */
object DisplayFormatters {

    fun formatSyncModeLabel(mode: SyncMode): String = when (mode) {
        SyncMode.LOCAL_ONLY -> "Offline local"
        SyncMode.DIRECT_CALDAV -> "Direct CalDAV"
        SyncMode.DAVX5_PROVIDER, SyncMode.DAVX5_RELAY -> "DAVx⁵"
        SyncMode.COMPANION_RELAY -> "Companion relay"
    }

    fun formatTaskStatusLabel(status: TaskStatus): String = when (status) {
        TaskStatus.NEEDS_ACTION -> "To do"
        TaskStatus.IN_PROCESS -> "In progress"
        TaskStatus.COMPLETED -> "Completed"
        TaskStatus.CANCELLED -> "Cancelled"
    }

    fun formatSortOrderLabel(order: TaskSortOrder): String = when (order) {
        TaskSortOrder.DUE_DATE -> "Due date"
        TaskSortOrder.PRIORITY -> "Priority"
        TaskSortOrder.SUMMARY -> "Title"
        TaskSortOrder.UPDATED_AT -> "Recently modified"
        TaskSortOrder.STATUS -> "Status"
    }

    fun formatCompactSortOrderLabel(order: TaskSortOrder): String = when (order) {
        TaskSortOrder.DUE_DATE -> "Due"
        TaskSortOrder.PRIORITY -> "Prio"
        TaskSortOrder.SUMMARY -> "A–Z"
        TaskSortOrder.UPDATED_AT -> "Recent"
        TaskSortOrder.STATUS -> "Status"
    }

    fun nextWidgetSortOrder(current: TaskSortOrder): TaskSortOrder {
        val entries = TaskSortOrder.entries
        return entries[(current.ordinal + 1) % entries.size]
    }

    fun formatSyncIntervalLabel(minutes: Int): String = when {
        minutes == 60 -> "1 hr"
        minutes == 120 -> "2 hrs"
        minutes > 60 && minutes % 60 == 0 -> "${minutes / 60} hrs"
        minutes > 60 -> "${minutes / 60}h ${minutes % 60}m"
        else -> "$minutes min"
    }

    fun formatThemeModeLabel(mode: ThemeMode): String = when (mode) {
        ThemeMode.SYSTEM -> "System"
        ThemeMode.LIGHT -> "Light"
        ThemeMode.DARK -> "Dark"
    }

    fun formatTileLayoutLabel(layout: TileLayoutOption): String = when (layout) {
        TileLayoutOption.COMPACT_SUMMARY -> "Compact"
        TileLayoutOption.SPLIT_NEXT_TASKS -> "Split"
        TileLayoutOption.FULL_PAGE_TASK_LIST -> "Full page"
        TileLayoutOption.SIMPLE_TASK_LIST -> "Simple list"
    }

    fun formatWidgetFilterLabel(filter: WidgetTaskFilter): String = when (filter) {
        WidgetTaskFilter.OPEN -> "Open"
        WidgetTaskFilter.ALL -> "All"
        WidgetTaskFilter.DUE_TODAY -> "Today"
        WidgetTaskFilter.HIGH_PRIORITY -> "High"
    }

    fun nextWidgetFilter(current: WidgetTaskFilter): WidgetTaskFilter = when (current) {
        WidgetTaskFilter.OPEN -> WidgetTaskFilter.ALL
        WidgetTaskFilter.ALL -> WidgetTaskFilter.DUE_TODAY
        WidgetTaskFilter.DUE_TODAY -> WidgetTaskFilter.HIGH_PRIORITY
        WidgetTaskFilter.HIGH_PRIORITY -> WidgetTaskFilter.OPEN
    }

    fun formatComplicationOptionLabel(option: ComplicationOption): String = when (option) {
        ComplicationOption.NEXT_DUE_TASK -> "Next due"
        ComplicationOption.OPEN_COUNT -> "Open count"
        ComplicationOption.COMPLETION_PROGRESS -> "Progress"
        ComplicationOption.HIGH_PRIORITY_COUNT -> "High priority"
    }

    fun formatRecurrenceFrequencyLabel(freq: RecurrenceFrequency?): String = when (freq) {
        null -> "None"
        RecurrenceFrequency.SECONDLY -> "Secondly"
        RecurrenceFrequency.MINUTELY -> "Minutely"
        RecurrenceFrequency.HOURLY -> "Hourly"
        RecurrenceFrequency.DAILY -> "Daily"
        RecurrenceFrequency.WEEKLY -> "Weekly"
        RecurrenceFrequency.MONTHLY -> "Monthly"
        RecurrenceFrequency.YEARLY -> "Yearly"
    }

    fun ellipsizeText(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text else text.take((maxChars - 1).coerceAtLeast(1)) + "…"
}
