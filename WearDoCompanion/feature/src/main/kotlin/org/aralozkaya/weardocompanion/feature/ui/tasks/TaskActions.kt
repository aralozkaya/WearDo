package org.aralozkaya.weardocompanion.feature.ui.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardocompanion.feature.ui.CompanionIcons
import org.aralozkaya.weardo.shared.data.repository.TaskAction

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskSelectionBar(
    count: Int,
    busy: TaskAction?,
    clear: () -> Unit,
    selectAll: () -> Unit,
    apply: (TaskAction) -> Unit,
) {
    TopAppBar(
        title = { Text("$count selected", maxLines = 1, style = MaterialTheme.typography.titleMedium) },
        navigationIcon = {
            IconButton(clear, enabled = busy == null, modifier = Modifier.testTag("selection_close")) {
                Icon(CompanionIcons.Close, "Exit selection")
            }
        },
        actions = {
            TextButton(selectAll, enabled = busy == null, modifier = Modifier.testTag("selection_all")) { Text("All") }
            for (action in TaskAction.entries) {
                IconButton(
                    onClick = { apply(action) },
                    enabled = busy == null,
                    modifier = Modifier.testTag("selection_${action.name.lowercase()}"),
                ) {
                    if (busy == action) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else when (action) {
                        TaskAction.COMPLETE -> Icon(CompanionIcons.CheckCircle, "Complete selected")
                        TaskAction.REOPEN -> Icon(CompanionIcons.Refresh, "Reopen selected")
                        TaskAction.DELETE -> Icon(CompanionIcons.Delete, "Delete selected", tint = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SwipeTask(
    task: TodoTask,
    enabled: Boolean,
    modifier: Modifier,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    content: @Composable () -> Unit,
) {
    val positionalThreshold = SwipeToDismissBoxDefaults.positionalThreshold
    // Use plain remember (not saveable) so a row disposed mid-reset under a filtered list
    // starts settled if re-added when switching filters.
    val state = remember {
        SwipeToDismissBoxState(
            initialValue = SwipeToDismissBoxValue.Settled,
            positionalThreshold = positionalThreshold,
        )
    }
    val toggle by rememberUpdatedState(onToggle)
    val deleteTask by rememberUpdatedState(onDelete)
    // Key the action only to the settled position. A Room emission can replace
    // the callbacks while the card is returning to its starting position.
    LaunchedEffect(state, state.settledValue) {
        when (state.settledValue) {
            SwipeToDismissBoxValue.StartToEnd -> if (enabled) toggle()
            SwipeToDismissBoxValue.EndToStart -> if (enabled) deleteTask()
            SwipeToDismissBoxValue.Settled -> return@LaunchedEffect
        }
        state.reset()
    }
    SwipeToDismissBox(
        state = state,
        modifier = modifier,
        gesturesEnabled = enabled,
        backgroundContent = {
            val delete = state.dismissDirection == SwipeToDismissBoxValue.EndToStart
            val colors = MaterialTheme.colorScheme
            val done = PriorityStatusUtils.isDone(task.status)
            Box(
                Modifier.fillMaxSize().background(
                    if (delete) colors.errorContainer else colors.primaryContainer, MaterialTheme.shapes.large,
                ).padding(horizontal = 20.dp),
                contentAlignment = if (delete) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                if (state.dismissDirection != SwipeToDismissBoxValue.Settled) {
                    Icon(
                        if (delete) CompanionIcons.Delete else if (done) CompanionIcons.Refresh else CompanionIcons.Check,
                        if (delete) "Delete" else if (done) "Reopen" else "Complete",
                        tint = if (delete) colors.onErrorContainer else colors.onPrimaryContainer,
                    )
                }
            }
        },
    ) { content() }
}

// Observe the hold before Card handles a tap. Leave swipes and vertical scrolling to their owners.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Modifier.selectOnHold(onSelect: () -> Unit): Modifier {
    val select by rememberUpdatedState(onSelect)
    return semantics { onLongClick("Select task") { select(); true } }.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val cancelled = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                    if (change.id != down.id || !change.pressed ||
                        (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                    ) break
                }
                true
            }
            if (cancelled == null) {
                select()
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        }
    }
}
