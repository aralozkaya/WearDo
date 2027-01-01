package org.aralozkaya.weardo.feature.ui.editor

import org.aralozkaya.weardo.feature.ui.WatchIcons

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.DatePicker
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Picker
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.Slider
import androidx.wear.compose.material3.SliderDefaults
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimePicker
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.rememberPickerState
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.feature.ui.components.WatchFieldLabel
import org.aralozkaya.weardo.feature.ui.components.WatchOptionListScreen
import org.aralozkaya.weardo.feature.ui.components.WatchRadioOption
import org.aralozkaya.weardo.feature.ui.components.rememberWatchListContentPadding
import org.aralozkaya.weardo.feature.ui.components.watchSectionHeader
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.DisplayFormatters
import org.aralozkaya.weardo.shared.model.RecurrenceFrequency
import org.aralozkaya.weardo.shared.model.TaskStatus
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

private enum class EditorSubPicker {
    NONE,
    START_DATE,
    START_TIME,
    DUE_DATE,
    DUE_TIME,
    RECURRENCE,
    STATUS,
    PARENT,
    CATEGORIES,
    REMINDERS,
}

@Composable
fun WatchTaskEditorScreen(
    uiState: WatchTaskEditorUiState,
    onSummaryChange: (String) -> Unit,
    onDescriptionChange: (String) -> Unit,
    onPriorityChange: (Int) -> Unit,
    onPercentChange: (Int) -> Unit,
    onStatusChange: (TaskStatus) -> Unit,
    onDtStartChange: (Instant?) -> Unit,
    onDueChange: (Instant?) -> Unit,
    onCategoryInputChange: (String) -> Unit,
    onAddCategory: () -> Unit,
    onRemoveCategory: (String) -> Unit,
    onRecurrenceChange: (RecurrenceFrequency?) -> Unit,
    onAddReminder: (Int) -> Unit,
    onRemoveReminder: (String) -> Unit,
    onSelectParent: (String?) -> Unit,
    onSaveClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    onDismissValidationErrors: () -> Unit = {},
) {
    LaunchedEffect(uiState.savedSuccessfully, uiState.deletedSuccessfully) {
        if (uiState.savedSuccessfully || uiState.deletedSuccessfully) {
            onNavigateBack()
        }
    }

    var activePicker by remember { mutableStateOf(EditorSubPicker.NONE) }
    var pendingStartDate by remember { mutableStateOf<LocalDate?>(null) }
    var pendingDueDate by remember { mutableStateOf<LocalDate?>(null) }
    BackHandler(enabled = activePicker != EditorSubPicker.NONE) {
        pendingStartDate = null
        pendingDueDate = null
        activePicker = EditorSubPicker.NONE
    }
    val zoneId = remember { ZoneId.systemDefault() }
    val minDate = remember { LocalDate.of(2020, 1, 1) }
    val maxDate = remember { LocalDate.of(2035, 12, 31) }

    val transformationSpec = rememberTransformationSpec()

    AnimatedContent(
        targetState = activePicker,
        label = "watch_editor_picker",
        modifier = modifier.fillMaxSize(),
    ) { picker ->
        when (picker) {
            EditorSubPicker.START_DATE -> {
                val rawDate = uiState.dtStart?.atZone(zoneId)?.toLocalDate() ?: LocalDate.now(zoneId)
                val safeDate = clampDate(rawDate, minDate, maxDate)
                DatePicker(
                    initialDate = safeDate,
                    minValidDate = minDate,
                    maxValidDate = maxDate,
                    onDatePicked = { picked ->
                        val time = uiState.dtStart?.atZone(zoneId)?.toLocalTime() ?: LocalTime.of(9, 0)
                        onDtStartChange(picked.atTime(time).atZone(zoneId).toInstant())
                        pendingStartDate = picked
                        activePicker = EditorSubPicker.START_TIME
                    },
                    modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_DATE_PICKER),
                )
            }
            EditorSubPicker.START_TIME -> {
                val initialTime = uiState.dtStart?.atZone(zoneId)?.toLocalTime() ?: LocalTime.of(9, 0)
                TimePicker(
                    initialTime = initialTime,
                    onTimePicked = { pickedTime ->
                        val date = pendingStartDate
                            ?: uiState.dtStart?.atZone(zoneId)?.toLocalDate()
                            ?: LocalDate.now(zoneId)
                        onDtStartChange(date.atTime(pickedTime).atZone(zoneId).toInstant())
                        pendingStartDate = null
                        activePicker = EditorSubPicker.NONE
                    },
                    modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_TIME_PICKER),
                )
            }
            EditorSubPicker.DUE_DATE -> {
                val rawDate = uiState.due?.atZone(zoneId)?.toLocalDate() ?: LocalDate.now(zoneId)
                val safeDate = clampDate(rawDate, minDate, maxDate)
                DatePicker(
                    initialDate = safeDate,
                    minValidDate = minDate,
                    maxValidDate = maxDate,
                    onDatePicked = { picked ->
                        val time = uiState.due?.atZone(zoneId)?.toLocalTime() ?: LocalTime.of(17, 0)
                        onDueChange(picked.atTime(time).atZone(zoneId).toInstant())
                        pendingDueDate = picked
                        activePicker = EditorSubPicker.DUE_TIME
                    },
                    modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_DATE_PICKER),
                )
            }
            EditorSubPicker.DUE_TIME -> {
                val initialTime = uiState.due?.atZone(zoneId)?.toLocalTime() ?: LocalTime.of(17, 0)
                TimePicker(
                    initialTime = initialTime,
                    onTimePicked = { pickedTime ->
                        val date = pendingDueDate
                            ?: uiState.due?.atZone(zoneId)?.toLocalDate()
                            ?: LocalDate.now(zoneId)
                        onDueChange(date.atTime(pickedTime).atZone(zoneId).toInstant())
                        pendingDueDate = null
                        activePicker = EditorSubPicker.NONE
                    },
                    modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_TIME_PICKER),
                )
            }
            EditorSubPicker.RECURRENCE -> {
                val options = remember { listOf<RecurrenceFrequency?>(null) + RecurrenceFrequency.entries }
                val initialIdx = options.indexOf(uiState.recurrenceFrequency).coerceAtLeast(0)
                val pickerState = rememberPickerState(
                    initialNumberOfOptions = options.size,
                    initiallySelectedIndex = initialIdx,
                    shouldRepeatOptions = false,
                )
                ScreenScaffold(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(WearDoWatchTestTags.WATCH_RECURRENCE_PICKER),
                ) { contentPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(contentPadding)
                            .padding(horizontal = 16.dp),
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(bottom = 52.dp),
                        ) {
                            Text("Recurrence", style = MaterialTheme.typography.titleSmall)
                            Picker(
                                state = pickerState,
                                contentDescription = { "Recurrence frequency" },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(100.dp),
                            ) { idx ->
                                val label = DisplayFormatters.formatRecurrenceFrequencyLabel(options[idx])
                                Text(label, style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                        EdgeButton(
                            onClick = {
                                onRecurrenceChange(options[pickerState.selectedOptionIndex])
                                activePicker = EditorSubPicker.NONE
                            },
                            buttonSize = EdgeButtonSize.Small,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .heightIn(min = 48.dp)
                                .testTag(WearDoWatchTestTags.WATCH_EDITOR_RECURRENCE_APPLY),
                        ) {
                            Text("Apply")
                        }
                    }
                }
            }
            EditorSubPicker.STATUS -> {
                val options = remember {
                    TaskStatus.entries.map { status ->
                        WatchRadioOption(
                            value = status,
                            label = DisplayFormatters.formatTaskStatusLabel(status),
                            testTag = WearDoWatchTestTags.watchOption("status_${status.name.lowercase()}"),
                            key = status.name,
                        )
                    }
                }
                WatchOptionListScreen(
                    title = "Status",
                    options = options,
                    selectedValue = uiState.status,
                    onSelect = { selected ->
                        onStatusChange(selected)
                        activePicker = EditorSubPicker.NONE
                    },
                    screenTestTag = WearDoWatchTestTags.WATCH_EDITOR_SUBSCREEN,
                )
            }
            EditorSubPicker.PARENT -> {
                val options = remember(uiState.availableParents) {
                    listOf(
                        WatchRadioOption<String?>(
                            value = null,
                            label = "None",
                            testTag = WearDoWatchTestTags.watchOption("parent_none"),
                            key = "parent_none",
                        ),
                    ) + uiState.availableParents.map { parent ->
                        WatchRadioOption<String?>(
                            value = parent.uid,
                            label = parent.summary,
                            testTag = WearDoWatchTestTags.watchOption("parent_${parent.uid}"),
                            key = "parent_task_${parent.id}",
                        )
                    }
                }
                WatchOptionListScreen(
                    title = "Parent task",
                    options = options,
                    selectedValue = uiState.parentUid,
                    onSelect = { selected ->
                        onSelectParent(selected)
                        activePicker = EditorSubPicker.NONE
                    },
                    screenTestTag = WearDoWatchTestTags.WATCH_EDITOR_SUBSCREEN,
                )
            }
            EditorSubPicker.CATEGORIES -> {
                val catListState = rememberTransformingLazyColumnState()
                ScreenScaffold(
                    scrollState = catListState,
                    scrollIndicator = { ScrollIndicator(state = catListState) },
                    edgeButton = {
                        EdgeButton(
                            onClick = { activePicker = EditorSubPicker.NONE },
                            buttonSize = EdgeButtonSize.Small,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag(WearDoWatchTestTags.WATCH_EDITOR_CATEGORIES_DONE),
                        ) {
                            Text("Done")
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(WearDoWatchTestTags.WATCH_EDITOR_SUBSCREEN),
                ) { contentPadding ->
                    TransformingLazyColumn(
                        state = catListState,
                        contentPadding = rememberWatchListContentPadding(
                            scaffoldPadding = contentPadding,
                            hasEdgeButton = true,
                        ),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        item(key = "categories_header", contentType = "header") {
                            ListHeader(
                                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier.transformedHeight(this, transformationSpec),
                            ) {
                                Text("Categories")
                            }
                        }
                        item(key = "category_input_row", contentType = "category_input") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Box(
                                    contentAlignment = Alignment.CenterStart,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .background(
                                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                            shape = MaterialTheme.shapes.medium,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                ) {
                                    if (uiState.categoryInput.isEmpty()) {
                                        Text(
                                            text = "Category name",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    BasicTextField(
                                        value = uiState.categoryInput,
                                        onValueChange = onCategoryInputChange,
                                        singleLine = true,
                                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                                            color = MaterialTheme.colorScheme.onSurface,
                                        ),
                                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag(WearDoWatchTestTags.WATCH_EDITOR_CATEGORY_INPUT),
                                    )
                                }
                                FilledIconButton(
                                    onClick = onAddCategory,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag(WearDoWatchTestTags.WATCH_EDITOR_ADD_CATEGORY),
                                ) {
                                    Icon(
                                        imageVector = WatchIcons.Add,
                                        contentDescription = "Add category",
                                    )
                                }
                            }
                        }
                        items(uiState.categories, key = { it }, contentType = { "category_item" }) { cat ->
                            FilledTonalButton(
                                onClick = { onRemoveCategory(cat) },
                                transformation = SurfaceTransformation(transformationSpec),
                                icon = {
                                    Icon(imageVector = WatchIcons.Delete, tint = MaterialTheme.colorScheme.error, contentDescription = "Remove $cat")
                                },
                                label = {
                                    Text(
                                        text = cat,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.editorRemoveCategory(cat)),
                            )
                        }
                    }
                }
            }
            EditorSubPicker.REMINDERS -> {
                val remListState = rememberTransformingLazyColumnState()
                val presets = remember {
                    listOf(
                        -15 to "15m before",
                        0 to "At due time",
                        -30 to "30m before",
                        -60 to "1h before",
                    )
                }
                ScreenScaffold(
                    scrollState = remListState,
                    scrollIndicator = { ScrollIndicator(state = remListState) },
                    edgeButton = {
                        EdgeButton(
                            onClick = { activePicker = EditorSubPicker.NONE },
                            buttonSize = EdgeButtonSize.Small,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag(WearDoWatchTestTags.WATCH_EDITOR_REMINDERS_DONE),
                        ) {
                            Text("Done")
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(WearDoWatchTestTags.WATCH_EDITOR_SUBSCREEN),
                ) { contentPadding ->
                    TransformingLazyColumn(
                        state = remListState,
                        contentPadding = rememberWatchListContentPadding(
                            scaffoldPadding = contentPadding,
                            hasEdgeButton = true,
                        ),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        item(key = "reminders_header", contentType = "header") {
                            ListHeader(
                                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier.transformedHeight(this, transformationSpec),
                            ) {
                                Text("Reminders")
                            }
                        }
                        items(presets, key = { "preset_${it.first}" }, contentType = { "reminder_preset" }) { (offsetMinutes, label) ->
                            FilledTonalButton(
                                onClick = { onAddReminder(offsetMinutes) },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(
                                        if (offsetMinutes == -15) {
                                            WearDoWatchTestTags.WATCH_EDITOR_ADD_REMINDER_BUTTON
                                        } else {
                                            WearDoWatchTestTags.editorReminderPreset(offsetMinutes)
                                        },
                                    ),
                            ) {
                                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        items(uiState.reminders, key = { it.id }, contentType = { "reminder_item" }) { reminder ->
                            val remLabel = when {
                                reminder.offsetMinutes == 0 -> "At due time"
                                reminder.offsetMinutes < 0 -> "${-reminder.offsetMinutes}m before"
                                else -> "${reminder.offsetMinutes}m"
                            }
                            FilledTonalButton(
                                onClick = { onRemoveReminder(reminder.id) },
                                transformation = SurfaceTransformation(transformationSpec),
                                icon = {
                                    Icon(imageVector = WatchIcons.Delete, tint = MaterialTheme.colorScheme.error, contentDescription = "Remove reminder")
                                },
                                label = {
                                    Text(remLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.editorRemoveReminder(reminder.id)),
                            )
                        }
                    }
                }
            }
            EditorSubPicker.NONE -> {
                val listState = rememberTransformingLazyColumnState()
                ScreenScaffold(
                    scrollState = listState,
                    scrollIndicator = { ScrollIndicator(state = listState) },
                    edgeButton = {
                        EdgeButton(
                            onClick = onSaveClick,
                            enabled = uiState.canSave,
                            buttonSize = EdgeButtonSize.Small,
                            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON),
                        ) {
                            if (uiState.isSaving && !uiState.isDeleting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(imageVector = WatchIcons.Check, contentDescription = "Save task")
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN),
                ) { contentPadding ->
                    TransformingLazyColumn(
                        state = listState,
                        contentPadding = rememberWatchListContentPadding(
                            scaffoldPadding = contentPadding,
                            hasEdgeButton = true,
                        ),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (!uiState.isLoaded || uiState.loadFailed) {
                            item(key = "editor_unavailable", contentType = "status_card") {
                                FilledTonalButton(
                                    onClick = onNavigateBack,
                                    transformation = SurfaceTransformation(transformationSpec),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .transformedHeight(this, transformationSpec)
                                        .testTag(WearDoWatchTestTags.WATCH_EDITOR_UNAVAILABLE_BUTTON),
                                ) {
                                    Text(
                                        text = if (uiState.loadFailed) "Task unavailable" else "Loading...",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        } else {
                        item(key = "title", contentType = "header") {
                            ListHeader(
                                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier.transformedHeight(this, transformationSpec),
                            ) {
                                Text(if (uiState.isEditingExisting) "Edit Task" else "New Task")
                            }
                        }

                        item(key = "summary_field", contentType = "text_input") {
                            WearTextInputBox(
                                label = "Summary",
                                value = uiState.summary,
                                placeholder = "Task summary...",
                                onValueChange = onSummaryChange,
                                modifier = Modifier.fillMaxWidth(),
                                inputTag = WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT,
                            )
                        }

                        item(key = "description_field", contentType = "text_input") {
                            WearTextInputBox(
                                label = "Description",
                                value = uiState.description,
                                placeholder = "Description (Optional)",
                                onValueChange = onDescriptionChange,
                                modifier = Modifier.fillMaxWidth(),
                                inputTag = WearDoWatchTestTags.WATCH_EDITOR_DESCRIPTION_INPUT,
                            )
                        }

                        item(key = "priority_controls", contentType = "slider") {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                WatchFieldLabel(text = "Priority: ${uiState.priority}")
                                Slider(
                                    value = uiState.priority.coerceIn(0, 9),
                                    onValueChange = onPriorityChange,
                                    valueProgression = 0..9,
                                    segmented = true,
                                    decreaseIcon = {
                                        SliderDefaults.DecreaseIcon(
                                            contentDescription = "Decrease priority",
                                            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_EDITOR_PRIORITY_DOWN),
                                        )
                                    },
                                    increaseIcon = {
                                        SliderDefaults.IncreaseIcon(
                                            contentDescription = "Increase priority",
                                            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_EDITOR_PRIORITY_UP),
                                        )
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag(WearDoWatchTestTags.WATCH_EDITOR_PRIORITY_SLIDER),
                                )
                            }
                        }

                        item(key = "percent_controls", contentType = "slider") {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                WatchFieldLabel(text = "Progress: ${uiState.percentComplete}%")
                                val snappedPercent = ((uiState.percentComplete + 12) / 25 * 25).coerceIn(0, 100)
                                Slider(
                                    value = snappedPercent,
                                    onValueChange = onPercentChange,
                                    valueProgression = 0..100 step 25,
                                    segmented = true,
                                    decreaseIcon = {
                                        SliderDefaults.DecreaseIcon(
                                            contentDescription = "Decrease progress",
                                            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_EDITOR_PERCENT_DOWN),
                                        )
                                    },
                                    increaseIcon = {
                                        SliderDefaults.IncreaseIcon(
                                            contentDescription = "Increase progress",
                                            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_EDITOR_PERCENT_UP),
                                        )
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag(WearDoWatchTestTags.WATCH_EDITOR_PERCENT_SLIDER),
                                )
                            }
                        }

                        watchSectionHeader(
                            key = "schedule_header",
                            title = "Schedule",
                            transformationSpec = transformationSpec,
                        )

                        item(key = "status_cycle", contentType = "picker_button") {
                            FilledTonalButton(
                                onClick = { activePicker = EditorSubPicker.STATUS },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_EDITOR_STATUS_BUTTON),
                            ) {
                                Text(
                                    "Status: ${DisplayFormatters.formatTaskStatusLabel(uiState.status)}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        item(key = "start_date_button", contentType = "picker_button") {
                            FilledTonalButton(
                                onClick = { activePicker = EditorSubPicker.START_DATE },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_START_DATE),
                            ) {
                                val label = uiState.dtStart?.let { DateTimeUtils.formatDisplayDateTime(it, zoneId) } ?: "Set"
                                Text("Start: $label", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }

                        if (uiState.dtStart != null) {
                            item(key = "clear_start", contentType = "picker_button") {
                                FilledTonalButton(
                                    onClick = { onDtStartChange(null) },
                                    transformation = SurfaceTransformation(transformationSpec),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .transformedHeight(this, transformationSpec)
                                        .testTag(WearDoWatchTestTags.WATCH_EDITOR_CLEAR_START),
                                ) {
                                    Text("Clear Start", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }

                        item(key = "due_date_button", contentType = "picker_button") {
                            FilledTonalButton(
                                onClick = { activePicker = EditorSubPicker.DUE_DATE },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_DUE_DATE),
                            ) {
                                val label = uiState.due?.let { DateTimeUtils.formatDisplayDateTime(it, zoneId) } ?: "Set"
                                Text("Due: $label", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }

                        if (uiState.due != null) {
                            item(key = "clear_due", contentType = "picker_button") {
                                FilledTonalButton(
                                    onClick = { onDueChange(null) },
                                    transformation = SurfaceTransformation(transformationSpec),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .transformedHeight(this, transformationSpec)
                                        .testTag(WearDoWatchTestTags.WATCH_EDITOR_CLEAR_DUE),
                                ) {
                                    Text("Clear Due Date", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }

                        item(key = "recurrence_button", contentType = "picker_button") {
                            FilledTonalButton(
                                onClick = { activePicker = EditorSubPicker.RECURRENCE },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_EDITOR_RECURRENCE_BUTTON),
                            ) {
                                Text(
                                    text = "Repeat: ${DisplayFormatters.formatRecurrenceFrequencyLabel(uiState.recurrenceFrequency)}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        watchSectionHeader(
                            key = "details_header",
                            title = "Details",
                            transformationSpec = transformationSpec,
                        )

                        item(key = "categories_button", contentType = "picker_button") {
                            FilledTonalButton(
                                onClick = { activePicker = EditorSubPicker.CATEGORIES },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_EDITOR_CATEGORIES_BUTTON),
                            ) {
                                val countSuffix = if (uiState.categories.isEmpty()) "" else " (${uiState.categories.size})"
                                Text("Categories$countSuffix", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }

                        item(key = "reminders_button", contentType = "picker_button") {
                            FilledTonalButton(
                                onClick = { activePicker = EditorSubPicker.REMINDERS },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_EDITOR_REMINDERS_BUTTON),
                            ) {
                                val countSuffix = if (uiState.reminders.isEmpty()) "" else " (${uiState.reminders.size})"
                                Text("Reminders$countSuffix", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }

                        if (uiState.availableParents.isNotEmpty()) {
                            item(key = "parent_selector", contentType = "picker_button") {
                                val currentParentName = uiState.availableParents
                                    .firstOrNull { it.uid == uiState.parentUid }
                                    ?.summary ?: "None"
                                FilledTonalButton(
                                    onClick = { activePicker = EditorSubPicker.PARENT },
                                    transformation = SurfaceTransformation(transformationSpec),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .transformedHeight(this, transformationSpec)
                                        .testTag(WearDoWatchTestTags.WATCH_EDITOR_PARENT_BUTTON),
                                ) {
                                    Text("Parent: $currentParentName", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }

                        if (uiState.isEditingExisting) {
                            item(key = "delete_button", contentType = "delete_button") {
                                Button(
                                    onClick = onDeleteClick,
                                    enabled = !uiState.isSaving,
                                    transformation = SurfaceTransformation(transformationSpec),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.errorContainer,
                                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    ),
                                    icon = {
                                        if (uiState.isDeleting) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(18.dp),
                                                strokeWidth = 2.dp,
                                            )
                                        } else {
                                            Icon(imageVector = WatchIcons.Delete, tint = MaterialTheme.colorScheme.error, contentDescription = null)
                                        }
                                    },
                                    label = {
                                        Text("Delete", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .transformedHeight(this, transformationSpec)
                                        .testTag(WearDoWatchTestTags.WATCH_EDITOR_DELETE_BUTTON),
                                )
                            }
                        }
                        }
                    }
                }
            }
        }
    }

    AlertDialog(
        visible = uiState.validationErrors.isNotEmpty(),
        onDismissRequest = onDismissValidationErrors,
        title = { Text("Cannot save task") },
        text = {
            Text(
                text = uiState.validationErrors.joinToString("\n"),
                softWrap = true,
                maxLines = Int.MAX_VALUE,
                overflow = TextOverflow.Clip,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(WearDoWatchTestTags.WATCH_EDITOR_VALIDATION_ERROR),
            )
        },
        edgeButton = {
            EdgeButton(
                onClick = onDismissValidationErrors,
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
private fun WearTextInputBox(
    label: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    inputTag: String,
) {
    Column(modifier = modifier) {
        WatchFieldLabel(text = label)
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .background(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.medium,
                )
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(inputTag),
            )
        }
    }
}

private fun clampDate(candidate: LocalDate, minDate: LocalDate, maxDate: LocalDate): LocalDate = when {
    candidate.isBefore(minDate) -> minDate
    candidate.isAfter(maxDate) -> maxDate
    else -> candidate
}
