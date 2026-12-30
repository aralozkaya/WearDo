package org.aralozkaya.weardocompanion.feature.ui.editor

import org.aralozkaya.weardocompanion.feature.ui.CompanionIcons

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.RecurrenceFrequency
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.aralozkaya.weardocompanion.feature.ui.rememberContainerTransformBounds
import org.aralozkaya.weardocompanion.feature.ui.tasks.WearDoSnackbar
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.roundToInt

private enum class DatePickerTarget {
    START,
    DUE,
    EXDATE,
    RDATE,
}

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalLayoutApi::class,
    ExperimentalSharedTransitionApi::class,
)
@Composable
fun TaskEditorScreen(
    viewModel: TaskEditorViewModel,
    onNavigateBack: () -> Unit,
    onCreateSubtask: (String) -> Unit,
    onOpenSubtask: (String) -> Unit,
    modifier: Modifier = Modifier,
    isFullScreenModal: Boolean = false,
    sharedBoundsKey: String? = null,
    sharedBoundsClipShape: Shape = MaterialTheme.shapes.large,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val canEdit = uiState.isInitialized && !uiState.isSaving
    val useModalTopBar = isFullScreenModal && !uiState.isEditingExisting
    val scrollBehavior = if (useModalTopBar) {
        TopAppBarDefaults.pinnedScrollBehavior()
    } else {
        TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    }
    var activeDateTarget by remember { mutableStateOf<DatePickerTarget?>(null) }
    var pendingTimeTarget by remember { mutableStateOf<Pair<DatePickerTarget, LocalDate>?>(null) }
    var showParentDialog by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.isInitialized, uiState.taskUid) {
        if (!uiState.isInitialized) return@LaunchedEffect
        viewModel.relatedTasksFlow.collect { allTasks ->
            viewModel.applyRelatedTasksSnapshot(allTasks)
        }
    }

    LaunchedEffect(uiState.validationErrorEventId) {
        if (uiState.validationErrors.isEmpty()) return@LaunchedEffect
        snackbarHostState.currentSnackbarData?.dismiss()
        try {
            snackbarHostState.showSnackbar(
                message = uiState.validationErrors.joinToString("\n"),
                withDismissAction = true,
                duration = SnackbarDuration.Long,
            )
        } finally {
            viewModel.clearValidationErrors()
        }
    }

    LaunchedEffect(uiState.savedSuccessfully, uiState.deletedSuccessfully) {
        if (uiState.savedSuccessfully || uiState.deletedSuccessfully) {
            onNavigateBack()
        }
    }

    val containerSharedModifier = if (
        sharedBoundsKey != null &&
        sharedTransitionScope != null &&
        animatedVisibilityScope != null
    ) {
        with(sharedTransitionScope) {
            Modifier.sharedBounds(
                sharedContentState = rememberSharedContentState(key = sharedBoundsKey),
                animatedVisibilityScope = animatedVisibilityScope,
                clipInOverlayDuringTransition = OverlayClip(sharedBoundsClipShape),
                boundsTransform = rememberContainerTransformBounds(),
            )
        }
    } else {
        Modifier
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .then(containerSharedModifier)
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .testTag(WearDoTestTags.EDITOR_SCREEN),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.imePadding(),
            ) { data ->
                WearDoSnackbar(
                    data = data,
                    isError = true,
                    modifier = Modifier.testTag(WearDoTestTags.EDITOR_ERROR_BANNER),
                )
            }
        },
        topBar = {
            if (useModalTopBar) {
                TopAppBar(
                    title = { Text("New Task") },
                    navigationIcon = {
                        IconButton(
                            onClick = onNavigateBack,
                            modifier = Modifier.testTag(WearDoTestTags.BTN_EDITOR_BACK),
                        ) {
                            Icon(CompanionIcons.Close, contentDescription = "Close")
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = viewModel::saveTask,
                            enabled = canEdit,
                            modifier = Modifier.testTag(WearDoTestTags.BTN_SAVE_TASK),
                        ) {
                            if (uiState.isSaving && !uiState.isDeleting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            Text("Save")
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            } else {
                MediumFlexibleTopAppBar(
                    title = { Text(if (uiState.isEditingExisting) "Edit Task" else "New Task") },
                    navigationIcon = {
                        IconButton(
                            onClick = onNavigateBack,
                            modifier = Modifier.testTag(WearDoTestTags.BTN_EDITOR_BACK),
                        ) {
                            Icon(CompanionIcons.ArrowBack, contentDescription = "Back")
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = viewModel::saveTask,
                            enabled = canEdit,
                            modifier = Modifier.testTag(WearDoTestTags.BTN_SAVE_TASK),
                        ) {
                            if (uiState.isSaving && !uiState.isDeleting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            Text("Save")
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            }
        },
    ) { padding ->
        val layoutDirection = LocalLayoutDirection.current
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = padding.calculateStartPadding(layoutDirection),
                    end = padding.calculateEndPadding(layoutDirection),
                    top = padding.calculateTopPadding(),
                )
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    top = 16.dp,
                    bottom = padding.calculateBottomPadding() + 24.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            OutlinedTextField(
                value = uiState.summary,
                onValueChange = viewModel::updateSummary,
                label = { Text("Summary *") },
                enabled = canEdit,
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(WearDoTestTags.INPUT_SUMMARY),
            )

            OutlinedTextField(
                value = uiState.description,
                onValueChange = viewModel::updateDescription,
                label = { Text("Description") },
                enabled = canEdit,
                minLines = 3,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(WearDoTestTags.INPUT_DESCRIPTION),
            )

            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("Status & Progress", style = MaterialTheme.typography.titleMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    ) {
                        val statuses = listOf(
                            TaskStatus.NEEDS_ACTION to "Todo",
                            TaskStatus.IN_PROCESS to "Active",
                            TaskStatus.COMPLETED to "Done",
                            TaskStatus.CANCELLED to "Skip",
                        )
                        statuses.forEachIndexed { index, (status, label) ->
                            val shape = when (index) {
                                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                statuses.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                            }
                            ToggleButton(
                                checked = uiState.status == status,
                                onCheckedChange = { if (it) viewModel.updateStatus(status) },
                                enabled = canEdit,
                                shapes = shape,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag(WearDoTestTags.editorStatusOption(status.name.lowercase())),
                            ) {
                                Text(label, maxLines = 1)
                            }
                        }
                    }

                    Text(
                        text = "Completion: ${uiState.percentComplete}%",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = uiState.percentComplete.toFloat(),
                        onValueChange = { viewModel.updatePercentComplete(it.roundToInt()) },
                        enabled = canEdit,
                        valueRange = 0f..100f,
                        steps = 19,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(WearDoTestTags.SLIDER_PERCENT),
                    )
                }
            }

            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Priority (${uiState.priority})", style = MaterialTheme.typography.titleMedium)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        listOf(0 to "None (0)", 9 to "Low (9)", 5 to "Med (5)", 1 to "High (1)").forEach { (prio, label) ->
                            FilterChip(
                                selected = uiState.priority == prio,
                                onClick = { viewModel.updatePriority(prio) },
                                enabled = canEdit,
                                label = { Text(label) },
                                modifier = Modifier.testTag(WearDoTestTags.editorPriorityOption(prio)),
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Priority level (0–9):", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(
                            onClick = { viewModel.updatePriority((uiState.priority - 1).coerceAtLeast(0)) },
                            enabled = canEdit,
                            modifier = Modifier
                                .testTag(WearDoTestTags.BTN_PRIORITY_DECREASE)
                                .semantics { contentDescription = "Decrease priority" },
                        ) { Text("-") }
                        Text("${uiState.priority}", style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(
                            onClick = { viewModel.updatePriority((uiState.priority + 1).coerceAtMost(9)) },
                            enabled = canEdit,
                            modifier = Modifier
                                .testTag(WearDoTestTags.BTN_PRIORITY_INCREASE)
                                .semantics { contentDescription = "Increase priority" },
                        ) { Text("+") }
                    }
                }
            }

            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Schedule", style = MaterialTheme.typography.titleMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Start", style = MaterialTheme.typography.labelLarge)
                            Text(
                                text = uiState.dtStart?.let { DateTimeUtils.formatDisplayDateTime(it) } ?: "Not set",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            FilledTonalButton(
                                onClick = { activeDateTarget = DatePickerTarget.START },
                                enabled = canEdit,
                                modifier = Modifier.testTag(WearDoTestTags.BTN_PICK_START_DATE),
                            ) {
                                Icon(CompanionIcons.Schedule, null)
                                Spacer(Modifier.width(4.dp))
                                Text("Set")
                            }
                            if (uiState.dtStart != null) {
                                IconButton(
                                    onClick = { viewModel.updateDtStart(null) },
                                    enabled = canEdit,
                                    modifier = Modifier.testTag(WearDoTestTags.BTN_CLEAR_START_DATE),
                                ) {
                                    Icon(CompanionIcons.Close, contentDescription = "Clear start date")
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Due", style = MaterialTheme.typography.labelLarge)
                            Text(
                                text = uiState.due?.let { DateTimeUtils.formatDisplayDateTime(it) } ?: "Not set",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            FilledTonalButton(
                                onClick = { activeDateTarget = DatePickerTarget.DUE },
                                enabled = canEdit,
                                modifier = Modifier.testTag(WearDoTestTags.BTN_PICK_DUE_DATE),
                            ) {
                                Icon(CompanionIcons.Schedule, null)
                                Spacer(Modifier.width(4.dp))
                                Text("Set")
                            }
                            if (uiState.due != null) {
                                IconButton(
                                    onClick = { viewModel.updateDue(null) },
                                    enabled = canEdit,
                                    modifier = Modifier.testTag(WearDoTestTags.BTN_CLEAR_DUE_DATE),
                                ) {
                                    Icon(CompanionIcons.Close, contentDescription = "Clear due date")
                                }
                            }
                        }
                    }
                }
            }

            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Categories", style = MaterialTheme.typography.titleMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = uiState.categoryInput,
                            onValueChange = viewModel::updateCategoryInput,
                            label = { Text("Add category") },
                            enabled = canEdit,
                            singleLine = true,
                            modifier = Modifier
                                .weight(1f)
                                .testTag(WearDoTestTags.INPUT_CATEGORY),
                        )
                        FilledTonalButton(
                            onClick = { viewModel.addCategory() },
                            enabled = canEdit,
                            modifier = Modifier.testTag(WearDoTestTags.BTN_ADD_CATEGORY),
                        ) {
                            Text("Add")
                        }
                    }
                    if (uiState.categories.isNotEmpty()) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            uiState.categories.forEach { cat ->
                                InputChip(
                                    selected = true,
                                    onClick = { viewModel.removeCategory(cat) },
                                    enabled = canEdit,
                                    shape = MaterialShapes.Pill.toShape(),
                                    label = { Text(cat) },
                                    trailingIcon = { Icon(CompanionIcons.Close, contentDescription = "Remove") },
                                    modifier = Modifier.testTag(WearDoTestTags.editorCategoryChip(cat)),
                                )
                            }
                        }
                    }
                }
            }

            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Recurrence", style = MaterialTheme.typography.titleMedium)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .testTag(WearDoTestTags.RECURRENCE_FREQ_SELECTOR),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val options = listOf<Pair<RecurrenceFrequency?, String>>(
                            null to "None",
                            RecurrenceFrequency.DAILY to "Daily",
                            RecurrenceFrequency.WEEKLY to "Weekly",
                            RecurrenceFrequency.MONTHLY to "Monthly",
                            RecurrenceFrequency.YEARLY to "Yearly",
                        )
                        options.forEach { (freq, label) ->
                            FilterChip(
                                selected = uiState.recurrenceFrequency == freq,
                                onClick = { viewModel.updateRecurrenceFrequency(freq) },
                                enabled = canEdit,
                                label = { Text(label) },
                                modifier = Modifier.testTag(
                                    WearDoTestTags.recurrenceFreqOption(freq?.name?.lowercase() ?: "none"),
                                ),
                            )
                        }
                    }

                    AnimatedVisibility(visible = uiState.recurrenceFrequency != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text("Every ${uiState.recurrenceInterval} cycle(s)", style = MaterialTheme.typography.bodyMedium)
                                OutlinedButton(
                                    onClick = { viewModel.updateRecurrenceInterval((uiState.recurrenceInterval - 1).coerceAtLeast(1)) },
                                    enabled = canEdit,
                                    modifier = Modifier
                                        .testTag(WearDoTestTags.BTN_RECURRENCE_INTERVAL_DECREASE)
                                        .semantics { contentDescription = "Decrease recurrence interval" },
                                ) { Text("-") }
                                OutlinedButton(
                                    onClick = { viewModel.updateRecurrenceInterval(uiState.recurrenceInterval + 1) },
                                    enabled = canEdit,
                                    modifier = Modifier
                                        .testTag(WearDoTestTags.BTN_RECURRENCE_INTERVAL_INCREASE)
                                        .semantics { contentDescription = "Increase recurrence interval" },
                                ) { Text("+") }
                            }

                            AnimatedVisibility(visible = uiState.recurrenceFrequency == RecurrenceFrequency.WEEKLY) {
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU").forEach { day ->
                                        FilterChip(
                                            selected = day in uiState.recurrenceByDay,
                                            onClick = { viewModel.toggleRecurrenceWeekday(day) },
                                            enabled = canEdit,
                                            label = { Text(day) },
                                            modifier = Modifier.testTag(WearDoTestTags.recurrenceWeekdayOption(day)),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { activeDateTarget = DatePickerTarget.EXDATE },
                            enabled = canEdit,
                            modifier = Modifier.testTag(WearDoTestTags.BTN_ADD_EXDATE),
                        ) { Text("+ Skip date (${uiState.exDates.size})") }
                        OutlinedButton(
                            onClick = { activeDateTarget = DatePickerTarget.RDATE },
                            enabled = canEdit,
                            modifier = Modifier.testTag(WearDoTestTags.BTN_ADD_RDATE),
                        ) { Text("+ Extra date (${uiState.rDates.size})") }
                    }
                    if (uiState.exDates.isNotEmpty()) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            uiState.exDates.forEachIndexed { index, inst ->
                                InputChip(
                                    selected = false,
                                    onClick = { viewModel.removeExDate(inst) },
                                    enabled = canEdit,
                                    label = { Text("Skip ${DateTimeUtils.formatDisplayDate(inst)}") },
                                    trailingIcon = { Icon(CompanionIcons.Close, null) },
                                    modifier = Modifier.testTag(WearDoTestTags.exDateChip(index)),
                                )
                            }
                        }
                    }
                    if (uiState.rDates.isNotEmpty()) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            uiState.rDates.forEachIndexed { index, inst ->
                                InputChip(
                                    selected = false,
                                    onClick = { viewModel.removeRDate(inst) },
                                    enabled = canEdit,
                                    label = { Text("Extra ${DateTimeUtils.formatDisplayDate(inst)}") },
                                    trailingIcon = { Icon(CompanionIcons.Close, null) },
                                    modifier = Modifier.testTag(WearDoTestTags.rDateChip(index)),
                                )
                            }
                        }
                    }
                }
            }

            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Parent & Subtasks", style = MaterialTheme.typography.titleMedium)
                    val parentSummary = uiState.availableParents
                        .firstOrNull { it.uid == uiState.parentUid }
                        ?.summary ?: uiState.parentUid ?: "None (Top-level task)"
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Parent: $parentSummary",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        FilledTonalButton(
                            onClick = { showParentDialog = true },
                            enabled = canEdit,
                            modifier = Modifier.testTag(WearDoTestTags.BTN_SELECT_PARENT),
                        ) {
                            Text("Choose")
                        }
                    }

                    if (uiState.subtasks.isNotEmpty()) {
                        Text("Subtasks (${uiState.subtasks.size})", style = MaterialTheme.typography.labelLarge)
                        uiState.subtasks.forEach { sub ->
                            OutlinedButton(
                                onClick = { onOpenSubtask(sub.id) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(WearDoTestTags.subtaskItemButton(sub.id)),
                            ) {
                                Icon(CompanionIcons.SubdirectoryArrowRight, null)
                                Spacer(Modifier.width(6.dp))
                                Text(sub.summary, modifier = Modifier.weight(1f))
                            }
                        }
                    }

                    if (uiState.isEditingExisting) {
                        OutlinedButton(
                            onClick = { onCreateSubtask(uiState.taskUid) },
                            enabled = canEdit,
                            modifier = Modifier.testTag(WearDoTestTags.BTN_ADD_SUBTASK),
                        ) {
                            Icon(CompanionIcons.Add, null)
                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                            Text("Add Subtask")
                        }
                    }
                }
            }

            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Reminders", style = MaterialTheme.typography.titleMedium)
                        FilledTonalButton(
                            onClick = { viewModel.addReminder() },
                            enabled = canEdit,
                            modifier = Modifier.testTag(WearDoTestTags.BTN_ADD_REMINDER),
                        ) {
                            Icon(CompanionIcons.NotificationsActive, null)
                            Spacer(Modifier.width(4.dp))
                            Text("Add")
                        }
                    }

                    uiState.reminders.forEachIndexed { index, reminder ->
                        Card(
                            shape = MaterialTheme.shapes.medium,
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(WearDoTestTags.reminderCard(reminder.id)),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val reminderLabel = if (reminder.triggerAt != null) {
                                        "At ${DateTimeUtils.formatDisplayDateTime(reminder.triggerAt!!)}"
                                    } else {
                                        val relationLabel = if (reminder.relation == ReminderRelation.START) {
                                            "from start"
                                        } else {
                                            "from due"
                                        }
                                        val effectiveSecs = reminder.effectiveOffsetSeconds
                                        val offsetLabel = when {
                                            effectiveSecs == 0L -> "At time"
                                            effectiveSecs % 60L == 0L && effectiveSecs < 0L -> "${-(effectiveSecs / 60L)}m before"
                                            effectiveSecs % 60L == 0L -> "${effectiveSecs / 60L}m after"
                                            effectiveSecs < 0L -> "${-effectiveSecs}s before"
                                            else -> "${effectiveSecs}s after"
                                        }
                                        "$offsetLabel ($relationLabel)"
                                    }
                                    Text(
                                        text = reminderLabel,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    IconButton(
                                        onClick = { viewModel.removeReminder(reminder.id) },
                                        enabled = canEdit,
                                        modifier = Modifier.testTag(WearDoTestTags.btnRemoveReminder(reminder.id)),
                                    ) {
                                        Icon(CompanionIcons.Close, contentDescription = "Remove reminder")
                                    }
                                }
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(0 to "At time", -15 to "-15m", -30 to "-30m", -60 to "-1h", -1440 to "-1d").forEach { (off, label) ->
                                        FilterChip(
                                            selected = reminder.triggerAt == null && reminder.effectiveOffsetSeconds == off * 60L,
                                            onClick = {
                                                viewModel.setReminderRelativeOffset(index, off)
                                            },
                                            enabled = canEdit,
                                            label = { Text(label) },
                                            modifier = Modifier.testTag(
                                                WearDoTestTags.reminderOffsetOption(reminder.id, off),
                                            ),
                                        )
                                    }
                                }
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    FilterChip(
                                        selected = reminder.triggerAt == null && reminder.relation == ReminderRelation.START,
                                        onClick = {
                                            viewModel.setReminderRelation(index, ReminderRelation.START)
                                        },
                                        enabled = canEdit,
                                        label = { Text("From Start") },
                                        modifier = Modifier.testTag(
                                            WearDoTestTags.reminderRelationOption(reminder.id, "start"),
                                        ),
                                    )
                                    FilterChip(
                                        selected = reminder.triggerAt == null && reminder.relation == ReminderRelation.END,
                                        onClick = {
                                            viewModel.setReminderRelation(index, ReminderRelation.END)
                                        },
                                        enabled = canEdit,
                                        label = { Text("From Due") },
                                        modifier = Modifier.testTag(
                                            WearDoTestTags.reminderRelationOption(reminder.id, "end"),
                                        ),
                                    )
                                    FilterChip(
                                        selected = reminder.action == ReminderAction.AUDIO,
                                        onClick = {
                                            val nextAction = if (reminder.action == ReminderAction.AUDIO) {
                                                ReminderAction.DISPLAY
                                            } else {
                                                ReminderAction.AUDIO
                                            }
                                            viewModel.updateReminder(index) { it.copy(action = nextAction) }
                                        },
                                        enabled = canEdit,
                                        label = {
                                            Text(
                                                if (reminder.action == ReminderAction.AUDIO) "Sound" else "Notification",
                                            )
                                        },
                                        modifier = Modifier.testTag(WearDoTestTags.reminderActionToggle(reminder.id)),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (uiState.isEditingExisting) {
                Button(
                    onClick = viewModel::deleteTask,
                    enabled = canEdit,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(WearDoTestTags.BTN_DELETE_TASK),
                ) {
                    if (uiState.isDeleting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onError,
                        )
                    } else {
                        Icon(CompanionIcons.Delete, contentDescription = null)
                    }
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("Delete Task")
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }

    activeDateTarget?.let { target ->
        val datePickerState = rememberDatePickerState()
        DatePickerDialog(
            onDismissRequest = { activeDateTarget = null },
            modifier = Modifier.testTag(WearDoTestTags.DATE_PICKER_DIALOG),
            confirmButton = {
                TextButton(
                    onClick = {
                        val millis = datePickerState.selectedDateMillis
                        if (millis != null) {
                            val localDate = Instant.ofEpochMilli(millis)
                                .atZone(ZoneId.of("UTC"))
                                .toLocalDate()
                            when (target) {
                                DatePickerTarget.EXDATE -> {
                                    viewModel.addExDate(
                                        localDate.atStartOfDay(ZoneId.systemDefault()).toInstant(),
                                    )
                                }
                                DatePickerTarget.RDATE -> {
                                    viewModel.addRDate(
                                        localDate.atStartOfDay(ZoneId.systemDefault()).toInstant(),
                                    )
                                }
                                DatePickerTarget.START, DatePickerTarget.DUE -> {
                                    pendingTimeTarget = target to localDate
                                }
                            }
                        }
                        activeDateTarget = null
                    },
                    modifier = Modifier.testTag(WearDoTestTags.BTN_DATE_PICKER_CONFIRM),
                ) { Text("OK") }
            },
            dismissButton = {
                TextButton(
                    onClick = { activeDateTarget = null },
                    modifier = Modifier.testTag(WearDoTestTags.BTN_DATE_PICKER_CANCEL),
                ) { Text("Cancel") }
            },
        ) {
            DatePicker(state = datePickerState)
        }
    }

    pendingTimeTarget?.let { (target, localDate) ->
        val timeState = rememberTimePickerState(initialHour = 9, initialMinute = 0, is24Hour = true)
        AlertDialog(
            onDismissRequest = { pendingTimeTarget = null },
            modifier = Modifier.testTag(WearDoTestTags.TIME_PICKER_DIALOG),
            title = { Text("Select Time") },
            text = { TimePicker(state = timeState) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val instant = localDate
                            .atTime(LocalTime.of(timeState.hour, timeState.minute))
                            .atZone(ZoneId.systemDefault())
                            .toInstant()
                        when (target) {
                            DatePickerTarget.START -> viewModel.updateDtStart(instant)
                            DatePickerTarget.DUE -> viewModel.updateDue(instant)
                            else -> Unit
                        }
                        pendingTimeTarget = null
                    },
                    modifier = Modifier.testTag(WearDoTestTags.BTN_TIME_PICKER_CONFIRM),
                ) { Text("Confirm") }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingTimeTarget = null },
                    modifier = Modifier.testTag(WearDoTestTags.BTN_TIME_PICKER_CANCEL),
                ) { Text("Cancel") }
            },
        )
    }

    if (showParentDialog) {
        ModalBottomSheet(
            onDismissRequest = { showParentDialog = false },
            shape = MaterialTheme.shapes.extraLarge,
            modifier = Modifier.testTag(WearDoTestTags.PARENT_PICKER_SHEET),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Select Parent Task", style = MaterialTheme.typography.titleLarge)
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    item(key = "parent_none") {
                        TextButton(
                            onClick = {
                                viewModel.selectParent(null)
                                showParentDialog = false
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(WearDoTestTags.BTN_PARENT_OPTION_NONE),
                        ) { Text("None (Top-level)") }
                    }
                    items(uiState.availableParents, key = { "parent_task_${it.id}" }) { candidate ->
                        TextButton(
                            onClick = {
                                viewModel.selectParent(candidate.uid)
                                showParentDialog = false
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(WearDoTestTags.btnParentOption(candidate.id)),
                        ) { Text(candidate.summary) }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = { showParentDialog = false },
                        modifier = Modifier.testTag(WearDoTestTags.BTN_PARENT_PICKER_CLOSE),
                    ) { Text("Close") }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}
