package org.aralozkaya.weardo.feature.ui.tasks

import androidx.compose.runtime.Composable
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
    selectedFilter: WatchQuickFilter,
    onSelectFilter: (WatchQuickFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    WatchOptionListScreen(
        title = "Filter tasks",
        options = watchFilterOptions,
        selectedValue = selectedFilter,
        onSelect = onSelectFilter,
        screenTestTag = WearDoWatchTestTags.WATCH_FILTER_SCREEN,
        listTestTag = WearDoWatchTestTags.WATCH_FILTER_LIST,
        modifier = modifier,
    )
}
