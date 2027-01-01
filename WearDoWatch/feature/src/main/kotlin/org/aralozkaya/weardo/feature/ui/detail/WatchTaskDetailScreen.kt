package org.aralozkaya.weardo.feature.ui.detail

import org.aralozkaya.weardo.feature.ui.WatchIcons

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.CheckboxButton
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.feature.ui.components.WatchFieldLabel
import org.aralozkaya.weardo.feature.ui.components.rememberWatchListContentPadding
import org.aralozkaya.weardo.feature.ui.components.watchSectionHeader
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.DisplayFormatters
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils

@Composable
fun WatchTaskDetailScreen(
    uiState: WatchTaskDetailUiState,
    onToggleComplete: () -> Unit,
    onToggleSubtask: (String) -> Unit,
    onEditClick: (String) -> Unit,
    onAddSubtaskClick: (String) -> Unit,
    onDeleteConfirm: () -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    onDismissError: () -> Unit = {},
) {
    LaunchedEffect(uiState.deleted) {
        if (uiState.deleted) {
            onNavigateBack()
        }
    }

    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    var showDeleteDialog by remember { mutableStateOf(false) }
    LaunchedEffect(uiState.errorMessage, uiState.isDeleting, uiState.deleted) {
        if ((uiState.errorMessage != null && !uiState.isDeleting) || uiState.deleted) {
            showDeleteDialog = false
        }
    }
    val task = uiState.task
    val isDone = task != null && PriorityStatusUtils.isDone(task.status)

    ScreenScaffold(
        scrollState = listState,
        scrollIndicator = { ScrollIndicator(state = listState) },
        edgeButton = {
            if (task != null) {
                EdgeButton(
                    onClick = onToggleComplete,
                    enabled = !uiState.isTogglingComplete && !uiState.isDeleting,
                    buttonSize = EdgeButtonSize.Small,
                    modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_DETAIL_TOGGLE_COMPLETE),
                ) {
                    if (uiState.isTogglingComplete) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            imageVector = if (isDone) WatchIcons.Replay else WatchIcons.Check,
                            contentDescription = if (isDone) "Reopen task" else "Complete task",
                        )
                    }
                }
            }
        },
        modifier = modifier
            .fillMaxSize()
            .testTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN),
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = rememberWatchListContentPadding(
                scaffoldPadding = contentPadding,
                hasEdgeButton = task != null,
            ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .fillMaxSize()
                .testTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_LIST),
        ) {
            if (task == null) {
                item(key = "missing_task", contentType = "missing_task") {
                    Card(
                        onClick = onNavigateBack,
                        transformation = SurfaceTransformation(transformationSpec),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .transformedHeight(this, transformationSpec)
                            .testTag(WearDoWatchTestTags.WATCH_DETAIL_UNAVAILABLE_CARD),
                    ) {
                        Text(
                            text = if (uiState.isLoading) "Loading..." else "Task unavailable",
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                }
            } else {
                item(key = "summary_header", contentType = "summary_header") {
                    val titleColor = if (isDone) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                    Card(
                        onClick = { onEditClick(task.id) },
                        transformation = SurfaceTransformation(transformationSpec),
                        colors = CardDefaults.cardColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .transformedHeight(this, transformationSpec)
                            .testTag(WearDoWatchTestTags.WATCH_DETAIL_EDIT_BUTTON),
                    ) {
                        Text(
                            text = task.summary,
                            style = MaterialTheme.typography.titleMedium,
                            color = titleColor,
                            textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
                        )
                        val meta = buildList {
                            add(DisplayFormatters.formatTaskStatusLabel(task.status))
                            if (task.priority > 0) add("Priority ${task.priority}")
                            if (task.percentComplete > 0) add("${task.percentComplete}%")
                        }.joinToString(" · ")
                        Text(
                            text = meta,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                task.description?.takeIf { it.isNotBlank() }?.let { desc ->
                    item(key = "description", contentType = "info_card") {
                        DetailInfoCard(
                            label = "Description",
                            value = desc,
                        )
                    }
                }

                task.dtStart?.let { start ->
                    item(key = "dtStart", contentType = "info_card") {
                        DetailInfoCard(
                            label = "Start",
                            value = DateTimeUtils.formatDisplayDateTime(start),
                        )
                    }
                }

                task.due?.let { due ->
                    item(key = "due", contentType = "info_card") {
                        DetailInfoCard(
                            label = "Due",
                            value = DateTimeUtils.formatDisplayDateTime(due),
                        )
                    }
                }

                if (task.categories.isNotEmpty()) {
                    item(key = "categories", contentType = "info_card") {
                        DetailInfoCard(
                            label = "Categories",
                            value = task.categories.joinToString(", "),
                        )
                    }
                }

                task.recurrenceRule?.takeIf { it.isNotBlank() }?.let { rrule ->
                    item(key = "rrule", contentType = "info_card") {
                        DetailInfoCard(
                            label = "Recurrence",
                            value = rrule,
                        )
                    }
                }

                if (task.reminders.isNotEmpty()) {
                    item(key = "reminders", contentType = "info_card") {
                        val reminderSummary = task.reminders.joinToString(", ") {
                            DateTimeUtils.formatOffsetMinutes(it.offsetMinutes)
                        }
                        DetailInfoCard(
                            label = "Reminders",
                            value = reminderSummary,
                        )
                    }
                }

                task.parentUid?.takeIf { it.isNotBlank() }?.let { parentUid ->
                    item(key = "parent", contentType = "info_card") {
                        DetailInfoCard(
                            label = "Parent",
                            value = uiState.parentSummary ?: parentUid,
                        )
                    }
                }

                if (uiState.subtasks.isNotEmpty()) {
                    watchSectionHeader(
                        key = "subtasks_header",
                        title = "Subtasks (${uiState.subtasks.size})",
                        transformationSpec = transformationSpec,
                    )
                    items(
                        items = uiState.subtasks,
                        key = { "sub_${it.id}" },
                        contentType = { "subtask_checkbox" },
                    ) { subtask ->
                        val subDone = PriorityStatusUtils.isDone(subtask.status)
                        CheckboxButton(
                            checked = subDone,
                            onCheckedChange = { onToggleSubtask(subtask.id) },
                            transformation = SurfaceTransformation(transformationSpec),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .transformedHeight(this, transformationSpec)
                                .testTag(WearDoWatchTestTags.detailSubtaskRow(subtask.id)),
                        ) {
                            Text(
                                text = subtask.summary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                item(key = "add_subtask_action", contentType = "action_button") {
                    FilledTonalButton(
                        onClick = { onAddSubtaskClick(task.uid) },
                        transformation = SurfaceTransformation(transformationSpec),
                        icon = {
                            Icon(imageVector = WatchIcons.Add, contentDescription = null)
                        },
                        label = {
                            Text(
                                text = "Add subtask",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .transformedHeight(this, transformationSpec)
                            .testTag(WearDoWatchTestTags.WATCH_DETAIL_ADD_SUBTASK_BUTTON),
                    )
                }

                item(key = "delete_action", contentType = "delete_button") {
                    Button(
                        onClick = { showDeleteDialog = true },
                        transformation = SurfaceTransformation(transformationSpec),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                        icon = {
                            Icon(imageVector = WatchIcons.Delete, tint = MaterialTheme.colorScheme.error, contentDescription = null)
                        },
                        label = {
                            Text(
                                text = "Delete",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .transformedHeight(this, transformationSpec)
                            .testTag(WearDoWatchTestTags.WATCH_DETAIL_DELETE_BUTTON),
                    )
                }
            }
        }

        AlertDialog(
            visible = showDeleteDialog,
            onDismissRequest = {
                if (!uiState.isDeleting) {
                    showDeleteDialog = false
                }
            },
            confirmButton = {
                Button(
                    onClick = onDeleteConfirm,
                    enabled = !uiState.isDeleting,
                    modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_DETAIL_CONFIRM_DELETE),
                ) {
                    if (uiState.isDeleting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Text("Delete")
                    }
                }
            },
            dismissButton = {
                FilledTonalButton(
                    onClick = { showDeleteDialog = false },
                    enabled = !uiState.isDeleting,
                    modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_DETAIL_CANCEL_DELETE),
                ) {
                    Text("Cancel")
                }
            },
            title = { Text("Delete task?") },
            text = { Text("This will remove the task from watch and sync deletion.") },
            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_DETAIL_DELETE_DIALOG),
        )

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
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(WearDoWatchTestTags.WATCH_DETAIL_ERROR_TEXT),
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
}

@Composable
private fun DetailInfoCard(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        WatchFieldLabel(
            text = label,
            modifier = Modifier.padding(start = 0.dp, top = 0.dp, bottom = 2.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
