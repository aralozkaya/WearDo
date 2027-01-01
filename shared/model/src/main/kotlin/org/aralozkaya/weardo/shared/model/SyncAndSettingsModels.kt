package org.aralozkaya.weardo.shared.model

import kotlinx.serialization.Serializable

/**
 * CalDAV calendar collection discovered via PROPFIND Depth:1.
 */
@Serializable
data class CalDavDirectory(
    val url: String,
    val displayName: String,
    val supportedComponents: Set<String>,
    val ctag: String? = null,
    val syncToken: String? = null,
    val supportsVTodo: Boolean = false,
)

@Serializable
data class CalDavCredentials(
    val username: String,
    val password: String,
    val serverUrl: String? = null,
)

@Serializable
enum class SyncMode {
    LOCAL_ONLY,
    DIRECT_CALDAV,
    DAVX5_RELAY,
    DAVX5_PROVIDER,
    COMPANION_RELAY,
}

/**
 * True when the phone app operates solely as a DAVx⁵ bridge for WearDoWatch,
 * disabling phone To-Do UI, .ics import/export, and phone reminders.
 */
fun SyncMode.isCompanionBridgeOnly(): Boolean =
    this == SyncMode.DAVX5_PROVIDER || this == SyncMode.DAVX5_RELAY

@Serializable
data class SyncConfig(
    val mode: SyncMode = SyncMode.LOCAL_ONLY,
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val selectedCollectionUrls: List<String> = emptyList(),
    val periodicIntervalMinutes: Int = 30,
    val periodicSyncEnabled: Boolean = true,
    val relayFallbackEnabled: Boolean = false,
)

@Serializable
enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
}

@Serializable
enum class TaskSortOrder {
    DUE_DATE,
    PRIORITY,
    SUMMARY,
    UPDATED_AT,
    STATUS,
}

@Serializable
enum class ComplicationOption {
    NEXT_DUE_TASK,
    OPEN_COUNT,
    COMPLETION_PROGRESS,
    HIGH_PRIORITY_COUNT,
}

@Serializable
enum class TileLayoutOption {
    COMPACT_SUMMARY,
    SPLIT_NEXT_TASKS,
    FULL_PAGE_TASK_LIST,
    SIMPLE_TASK_LIST,
}

@Serializable
enum class WidgetTaskFilter {
    OPEN,
    ALL,
    DUE_TODAY,
    HIGH_PRIORITY,
}

@Serializable
data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val useDynamicColor: Boolean = true,
    val showCompletedTasks: Boolean = true,
    val sortOrder: TaskSortOrder = TaskSortOrder.DUE_DATE,
    val defaultPriority: Int = 0,
    val defaultReminderMinutes: Int = 15,
    val compactWatchCards: Boolean = false,
    val hapticsEnabled: Boolean = true,
    val defaultTileLayout: TileLayoutOption = TileLayoutOption.COMPACT_SUMMARY,
    val defaultComplicationOption: ComplicationOption = ComplicationOption.NEXT_DUE_TASK,
    val compactTileFilter: WidgetTaskFilter = WidgetTaskFilter.OPEN,
    val splitTileFilter: WidgetTaskFilter = WidgetTaskFilter.OPEN,
    val fullTileFilter: WidgetTaskFilter = WidgetTaskFilter.OPEN,
    val simpleListTileFilter: WidgetTaskFilter = WidgetTaskFilter.OPEN,
    val compactTilePage: Int = 0,
    val splitTilePage: Int = 0,
    val fullTilePage: Int = 0,
    val simpleListTilePage: Int = 0,
    val compactTileSortOrder: TaskSortOrder? = null,
    val splitTileSortOrder: TaskSortOrder? = null,
    val fullTileSortOrder: TaskSortOrder? = null,
    val simpleListTileSortOrder: TaskSortOrder? = null,
    val onboardingCompleted: Boolean = false,
    val listFilter: WidgetTaskFilter? = null,
    val listCategory: String? = null,
) {
    fun widgetFilterFor(layout: TileLayoutOption): WidgetTaskFilter = when (layout) {
        TileLayoutOption.COMPACT_SUMMARY -> compactTileFilter
        TileLayoutOption.SPLIT_NEXT_TASKS -> splitTileFilter
        TileLayoutOption.FULL_PAGE_TASK_LIST -> fullTileFilter
        TileLayoutOption.SIMPLE_TASK_LIST -> simpleListTileFilter
    }

    fun withWidgetFilter(layout: TileLayoutOption, filter: WidgetTaskFilter): AppSettings = when (layout) {
        TileLayoutOption.COMPACT_SUMMARY -> copy(compactTileFilter = filter, compactTilePage = 0)
        TileLayoutOption.SPLIT_NEXT_TASKS -> copy(splitTileFilter = filter, splitTilePage = 0)
        TileLayoutOption.FULL_PAGE_TASK_LIST -> copy(fullTileFilter = filter, fullTilePage = 0)
        TileLayoutOption.SIMPLE_TASK_LIST -> copy(simpleListTileFilter = filter, simpleListTilePage = 0)
    }

    fun widgetPageFor(layout: TileLayoutOption): Int = when (layout) {
        TileLayoutOption.COMPACT_SUMMARY -> compactTilePage
        TileLayoutOption.SPLIT_NEXT_TASKS -> splitTilePage
        TileLayoutOption.FULL_PAGE_TASK_LIST -> fullTilePage
        TileLayoutOption.SIMPLE_TASK_LIST -> simpleListTilePage
    }

    fun withWidgetPage(layout: TileLayoutOption, page: Int): AppSettings = when (layout) {
        TileLayoutOption.COMPACT_SUMMARY -> copy(compactTilePage = page.coerceAtLeast(0))
        TileLayoutOption.SPLIT_NEXT_TASKS -> copy(splitTilePage = page.coerceAtLeast(0))
        TileLayoutOption.FULL_PAGE_TASK_LIST -> copy(fullTilePage = page.coerceAtLeast(0))
        TileLayoutOption.SIMPLE_TASK_LIST -> copy(simpleListTilePage = page.coerceAtLeast(0))
    }

    fun widgetSortOrderFor(layout: TileLayoutOption): TaskSortOrder = when (layout) {
        TileLayoutOption.COMPACT_SUMMARY -> compactTileSortOrder ?: sortOrder
        TileLayoutOption.SPLIT_NEXT_TASKS -> splitTileSortOrder ?: sortOrder
        TileLayoutOption.FULL_PAGE_TASK_LIST -> fullTileSortOrder ?: sortOrder
        TileLayoutOption.SIMPLE_TASK_LIST -> simpleListTileSortOrder ?: sortOrder
    }

    fun withWidgetSortOrder(layout: TileLayoutOption, order: TaskSortOrder): AppSettings = when (layout) {
        TileLayoutOption.COMPACT_SUMMARY -> copy(compactTileSortOrder = order, compactTilePage = 0)
        TileLayoutOption.SPLIT_NEXT_TASKS -> copy(splitTileSortOrder = order, splitTilePage = 0)
        TileLayoutOption.FULL_PAGE_TASK_LIST -> copy(fullTileSortOrder = order, fullTilePage = 0)
        TileLayoutOption.SIMPLE_TASK_LIST -> copy(simpleListTileSortOrder = order, simpleListTilePage = 0)
    }
}

@Serializable
data class TaskFilter(
    val collectionId: String? = null,
    val includeCompleted: Boolean = true,
    val parentUid: String? = null,
    val category: String? = null,
    val searchQuery: String? = null,
    val sortOrder: TaskSortOrder = TaskSortOrder.DUE_DATE,
)
