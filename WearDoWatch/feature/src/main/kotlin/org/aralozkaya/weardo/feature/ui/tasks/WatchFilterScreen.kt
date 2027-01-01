package org.aralozkaya.weardo.feature.ui.tasks

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.testTag
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Text
import org.aralozkaya.weardo.shared.model.DisplayFormatters
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import androidx.compose.ui.Modifier
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.feature.ui.components.WatchOptionListScreen
import org.aralozkaya.weardo.feature.ui.components.WatchRadioOption

private val watchFilterOptions = listOf(
    WatchRadioOption(WatchQuickFilter.ALL, "All", WearDoWatchTestTags.WATCH_FILTER_ALL, WatchQuickFilter.ALL.name),
    WatchRadioOption(WatchQuickFilter.OPEN, "Open", WearDoWatchTestTags.WATCH_FILTER_OPEN, WatchQuickFilter.OPEN.name),
    WatchRadioOption(WatchQuickFilter.DUE_TODAY, "Today", WearDoWatchTestTags.WATCH_FILTER_TODAY, WatchQuickFilter.DUE_TODAY.name),
    WatchRadioOption(WatchQuickFilter.HIGH_PRIORITY, "High priority", WearDoWatchTestTags.WATCH_FILTER_HIGH, WatchQuickFilter.HIGH_PRIORITY.name),
)

fun watchQuickFilterLabel(filter: WatchQuickFilter): String = when (filter) {
    WatchQuickFilter.ALL -> "All"
    WatchQuickFilter.OPEN -> "Open"
    WatchQuickFilter.DUE_TODAY -> "Today"
    WatchQuickFilter.HIGH_PRIORITY -> "High"
}

@Composable
fun WatchFilterScreen(
    sortOrder: TaskSortOrder,
    onSelectSort: (TaskSortOrder) -> Unit,
    selectedFilter: WatchQuickFilter,
    onSelectFilter: (WatchQuickFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    var sorting by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = sorting) { sorting = false }
    if (sorting) {
        WatchOptionListScreen(
            title = "Sort order",
            options = TaskSortOrder.entries.map { order ->
                WatchRadioOption(order, DisplayFormatters.formatSortOrderLabel(order),
                    WearDoWatchTestTags.watchOption("sort_${order.name.lowercase()}"), order.name)
            },
            selectedValue = sortOrder,
            onSelect = { onSelectSort(it); sorting = false },
            screenTestTag = "watch_sort_screen",
            listTestTag = "watch_sort_list",
        )
        return
    }
    WatchOptionListScreen(
        title = "Sort & Filter",
        headerAction = { buttonModifier, transformation ->
            FilledTonalButton(
                onClick = { sorting = true },
                transformation = transformation,
                modifier = buttonModifier.testTag(WearDoWatchTestTags.WATCH_SETTING_SORT_ORDER),
            ) { Text("Sort: ${DisplayFormatters.formatSortOrderLabel(sortOrder)}") }
        },
        options = watchFilterOptions,
        selectedValue = selectedFilter,
        onSelect = onSelectFilter,
        screenTestTag = WearDoWatchTestTags.WATCH_FILTER_SCREEN,
        listTestTag = WearDoWatchTestTags.WATCH_FILTER_LIST,
        modifier = modifier,
    )
}
