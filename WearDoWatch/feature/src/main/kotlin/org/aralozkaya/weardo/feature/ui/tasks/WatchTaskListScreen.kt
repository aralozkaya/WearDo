package org.aralozkaya.weardo.feature.ui.tasks

import org.aralozkaya.weardo.feature.ui.WatchIcons

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.RevealState
import androidx.wear.compose.material3.RevealValue
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwipeToReveal
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.rememberRevealState
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.feature.ui.components.WearPullToRefreshBox
import org.aralozkaya.weardo.feature.ui.components.rememberWatchListContentPadding
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.DisplayFormatters

@Composable
fun WatchTaskListScreen(
    uiState: WatchTaskListUiState,
    onOpenFilter: () -> Unit,
    onToggleComplete: (String) -> Unit,
    onDeleteTask: (String) -> Unit,
    onTaskClick: (String) -> Unit,
    onAddClick: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onDismissError: () -> Unit = {},
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val haptics = LocalHapticFeedback.current
    val revealStates = remember { mutableMapOf<String, RevealState>() }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .collect { scrolling ->
                if (scrolling) {
                    revealStates.values.forEach { state ->
                        if (state.currentValue != RevealValue.Covered) {
                            state.animateTo(RevealValue.Covered)
                        }
                    }
                }
            }
    }

    ScreenScaffold(
        scrollState = listState,
        modifier = modifier
            .fillMaxSize()
            .testTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN),
        scrollIndicator = { ScrollIndicator(state = listState) },
        edgeButton = {
            EdgeButton(
                onClick = onAddClick,
                buttonSize = EdgeButtonSize.Small,
                modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON),
            ) {
                Icon(
                    imageVector = WatchIcons.Add,
                    contentDescription = "Add task",
                )
            }
        },
    ) { contentPadding ->
        WearPullToRefreshBox(
            isRefreshing = uiState.isSyncing,
            onRefresh = onSyncNow,
            isAtTop = { !listState.canScrollBackward },
            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_PULL_TO_REFRESH),
        ) {
            TransformingLazyColumn(
                state = listState,
                contentPadding = rememberWatchListContentPadding(contentPadding, hasEdgeButton = true),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .testTag(WearDoWatchTestTags.WATCH_TASK_LIST),
            ) {
                item(key = "filter_button", contentType = "filter_button") {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        CompactButton(
                            onClick = onOpenFilter,
                            colors = ButtonDefaults.filledTonalButtonColors(),
                            icon = {
                                Icon(
                                    imageVector = WatchIcons.FilterList,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            label = {
                                Text(
                                    text = "Filter: ${watchQuickFilterLabel(uiState.quickFilter)}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON),
                        )
                    }
                }

                if (uiState.needsCompanionSetup) {
                    item(key = "setup_guidance", contentType = "setup_guidance") {
                        Card(
                            onClick = onOpenSettings,
                            transformation = SurfaceTransformation(transformationSpec),
                            colors = CardDefaults.cardColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .transformedHeight(this, transformationSpec)
                                .testTag(WearDoWatchTestTags.WATCH_SETUP_GUIDANCE),
                        ) {
                            Text(
                                text = "Phone setup optional",
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "Set up DAVx5 or CalDAV in WearDoCompanion to sync.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                if (uiState.visibleRows.isEmpty()) {
                    if (uiState.isLoading) {
                        item(key = "loading_state", contentType = "loading_state") {
                            Card(
                                onClick = {},
                                enabled = false,
                                transformation = SurfaceTransformation(transformationSpec),
                                colors = CardDefaults.cardColors(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp)
                                    .transformedHeight(this, transformationSpec),
                            ) {
                                Text(
                                    text = "Loading tasks...",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    } else {
                        item(key = "empty_state", contentType = "empty_state") {
                            Card(
                                onClick = onAddClick,
                                transformation = SurfaceTransformation(transformationSpec),
                                colors = CardDefaults.cardColors(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_EMPTY_STATE),
                            ) {
                                Text(
                                    text = "No tasks",
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "Tap + below to add a task",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                } else {
                    items(
                        items = uiState.visibleRows,
                        key = { it.id },
                        contentType = { "task_card" },
                    ) { row ->
                        val isDone = row.isDone
                        val revealState = rememberRevealState()
                        revealStates[row.id] = revealState
                        DisposableEffect(row.id) {
                            onDispose { revealStates.remove(row.id) }
                        }

                        SwipeToReveal(
                            primaryAction = {
                                PrimaryActionButton(
                                    onClick = {
                                        if (uiState.hapticsEnabled) {
                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        }
                                        onToggleComplete(row.id)
                                    },
                                    icon = {
                                        Icon(
                                            imageVector = WatchIcons.Check,
                                            contentDescription = if (isDone) "Reopen" else "Complete",
                                        )
                                    },
                                    text = {
                                        Text(if (isDone) "Reopen" else "Complete")
                                    },
                                    modifier = Modifier.testTag(WearDoWatchTestTags.taskSwipeComplete(row.id)),
                                )
                            },
                            secondaryAction = {
                                SecondaryActionButton(
                                    onClick = { onDeleteTask(row.id) },
                                    icon = {
                                        Icon(
                                            imageVector = WatchIcons.Delete,
                                            contentDescription = "Delete",
                                        )
                                    },
                                    modifier = Modifier.testTag(WearDoWatchTestTags.taskSwipeDelete(row.id)),
                                )
                            },
                            onSwipePrimaryAction = {
                                if (uiState.hapticsEnabled) {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                                onToggleComplete(row.id)
                            },
                            revealState = revealState,
                            hasPartiallyRevealedState = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .transformedHeight(this, transformationSpec),
                        ) {
                            WatchTaskCard(
                                row = row,
                                compact = uiState.compactWatchCards,
                                transformation = SurfaceTransformation(transformationSpec),
                                onToggleComplete = {
                                    if (uiState.hapticsEnabled) {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    }
                                    onToggleComplete(row.id)
                                },
                                onClick = { onTaskClick(row.id) },
                            )
                        }
                    }
                }
                item(key = "settings_spacer", contentType = "spacer") {
                    Spacer(modifier = Modifier.height(10.dp))
                }
                item(key = "settings_action", contentType = "settings_action") {
                    OutlinedButton(
                        onClick = onOpenSettings,
                        transformation = SurfaceTransformation(transformationSpec),
                        icon = {
                            Icon(
                                imageVector = WatchIcons.Settings,
                                contentDescription = null,
                            )
                        },
                        label = {
                            Text(
                                text = "Settings",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .transformedHeight(this, transformationSpec)
                            .testTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON),
                    )
                }
                item(key = "sync_status_info", contentType = "sync_status_info") {
                    val lastSyncLabel = uiState.lastSyncedAt?.let {
                        "Synced ${DateTimeUtils.formatDisplayDateTime(it)}"
                    } ?: "Mode: ${DisplayFormatters.formatSyncModeLabel(uiState.syncConfig.mode)}"
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .testTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP),
                    ) {
                        Text(
                            text = lastSyncLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val nonErrorStatus = uiState.statusMessage?.takeIf { it != uiState.errorMessage }
                        nonErrorStatus?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }

    AlertDialog(
        visible = uiState.errorMessage != null,
        onDismissRequest = onDismissError,
        title = { Text("Sync error") },
        text = {
            Text(
                text = uiState.errorMessage.orEmpty(),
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

@Composable
private fun WatchTaskCard(
    row: WatchTaskRowUi,
    compact: Boolean,
    transformation: SurfaceTransformation,
    onToggleComplete: () -> Unit,
    onClick: () -> Unit,
) {
    val isDone = row.isDone
    val containerColor = if (isDone) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val titleColor = if (isDone) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Card(
        onClick = onClick,
        shape = RoundedCornerShape(28.dp),
        transformation = transformation,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        contentPadding = PaddingValues(start = 4.dp, end = 14.dp, top = 4.dp, bottom = 4.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .testTag(WearDoWatchTestTags.taskCard(row.id)),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            IconButton(
                onClick = onToggleComplete,
                modifier = Modifier
                    .size(48.dp)
                    .testTag(WearDoWatchTestTags.taskToggle(row.id)),
            ) {
                Icon(
                    imageVector = if (isDone) {
                        WatchIcons.CheckCircle
                    } else {
                        WatchIcons.RadioButtonUnchecked
                    },
                    contentDescription = if (isDone) "Mark open" else "Mark complete",
                )
            }
            Spacer(modifier = Modifier.width(2.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = row.summary,
                    style = MaterialTheme.typography.titleSmall,
                    color = titleColor,
                    textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
                    maxLines = if (compact) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!compact && row.metaText != null) {
                    Text(
                        text = row.metaText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
        }
    }
}
