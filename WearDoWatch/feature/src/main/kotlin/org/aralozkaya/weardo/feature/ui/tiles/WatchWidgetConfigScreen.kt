package org.aralozkaya.weardo.feature.ui.tiles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.feature.ui.components.rememberWatchListContentPadding
import org.aralozkaya.weardo.feature.ui.components.watchSectionHeader
import org.aralozkaya.weardo.shared.model.DisplayFormatters
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.WidgetTaskFilter

@Composable
fun WatchWidgetConfigScreen(
    selectedFilter: WidgetTaskFilter,
    selectedSortOrder: TaskSortOrder,
    onSelectFilter: (WidgetTaskFilter) -> Unit,
    onSelectSortOrder: (TaskSortOrder) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    isSaving: Boolean = false,
    errorMessage: String? = null,
    onDismissError: () -> Unit = {},
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    ScreenScaffold(
        scrollState = listState,
        scrollIndicator = { ScrollIndicator(state = listState) },
        edgeButton = {
            EdgeButton(
                onClick = onDone,
                enabled = !isSaving,
                buttonSize = EdgeButtonSize.Small,
                modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_WIDGET_CONFIG_DONE),
            ) {
                if (isSaving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text("Done")
                }
            }
        },
        modifier = modifier
            .fillMaxSize()
            .testTag(WearDoWatchTestTags.WATCH_WIDGET_CONFIG_SCREEN),
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = rememberWatchListContentPadding(
                scaffoldPadding = contentPadding,
                hasEdgeButton = true,
            ),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            watchSectionHeader(
                key = "filter_header",
                title = "Filter",
                transformationSpec = transformationSpec,
                isFirst = true,
            )
            items(
                items = WidgetTaskFilter.entries,
                key = { "wf_${it.name}" },
                contentType = { "widget_filter_option" },
            ) { filter ->
                RadioButton(
                    selected = filter == selectedFilter,
                    onSelect = { onSelectFilter(filter) },
                    transformation = SurfaceTransformation(transformationSpec),
                    label = {
                        Text(
                            text = DisplayFormatters.formatWidgetFilterLabel(filter),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .transformedHeight(this, transformationSpec)
                        .testTag(WearDoWatchTestTags.widgetFilterOption(filter.name.lowercase())),
                )
            }

            watchSectionHeader(
                key = "sort_header",
                title = "Sort by",
                transformationSpec = transformationSpec,
            )
            items(
                items = TaskSortOrder.entries,
                key = { "ws_${it.name}" },
                contentType = { "widget_sort_option" },
            ) { order ->
                RadioButton(
                    selected = order == selectedSortOrder,
                    onSelect = { onSelectSortOrder(order) },
                    transformation = SurfaceTransformation(transformationSpec),
                    label = {
                        Text(
                            text = DisplayFormatters.formatSortOrderLabel(order),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .transformedHeight(this, transformationSpec)
                        .testTag(WearDoWatchTestTags.widgetSortOption(order.name.lowercase())),
                )
            }
        }
    }

    AlertDialog(
        visible = errorMessage != null,
        onDismissRequest = onDismissError,
        title = { Text("Error") },
        text = {
            Text(
                text = errorMessage.orEmpty(),
                softWrap = true,
                maxLines = Int.MAX_VALUE,
                overflow = TextOverflow.Clip,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        edgeButton = {
            EdgeButton(
                onClick = onDismissError,
                buttonSize = EdgeButtonSize.Small,
                modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_ERROR_DIALOG_OK),
            ) {
                Text("OK")
            }
        },
        modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_ERROR_DIALOG),
    )
}
