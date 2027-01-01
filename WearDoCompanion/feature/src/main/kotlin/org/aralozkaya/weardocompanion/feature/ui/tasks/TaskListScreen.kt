package org.aralozkaya.weardocompanion.feature.ui.tasks

import org.aralozkaya.weardocompanion.feature.ui.CompanionIcons

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.material3.AlertDialog
import org.aralozkaya.weardo.shared.data.repository.TaskAction
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.ExpandedFullScreenSearchBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SearchBar
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.SearchBarValue
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.rememberSearchBarState
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.DisplayFormatters
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskPriority
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardo.shared.sync.Davx5SetupHelper
import org.aralozkaya.weardo.shared.sync.DmfsAvailability
import org.aralozkaya.weardo.shared.sync.DmfsTasksContract
import org.aralozkaya.weardocompanion.feature.ui.WearDoRoutes
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.aralozkaya.weardocompanion.feature.ui.rememberContainerTransformBounds
import org.aralozkaya.weardocompanion.feature.ui.components.NotificationPermissionBannerCard
import org.aralozkaya.weardocompanion.feature.ui.components.WatchInstallBannerCard
import org.aralozkaya.weardocompanion.feature.ui.components.rememberNotificationPermissionState

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalSharedTransitionApi::class,
)
@Composable
fun TaskListScreen(
    viewModel: TaskListViewModel,
    onCreateTask: () -> Unit,
    onEditTask: (String) -> Unit,
    onOpenSetup: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val pullRefreshState = rememberPullToRefreshState()
    val lazyListState = rememberLazyListState()
    val searchBarState = rememberSearchBarState()
    val searchTextFieldState = rememberTextFieldState(initialText = uiState.searchQuery)
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val fallbackThresholdPx = remember(density) { with(density) { 80.dp.toPx() } }
    val m3MinDragForRefreshPx = remember(density) { with(density) { 160.dp.toPx() } }
    val currentIsRefreshing by rememberUpdatedState(uiState.isSyncing)
    val currentOnRefresh by rememberUpdatedState { viewModel.syncNow() }
    val isAppBarFullyExpanded by remember(scrollBehavior) {
        derivedStateOf { scrollBehavior.state.collapsedFraction < 0.01f }
    }
    var m3HandledCurrentGesture by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    var sortMenuExpanded by remember { mutableStateOf(false) }
    val notificationPermission = rememberNotificationPermissionState()

    LaunchedEffect(searchTextFieldState) {
        snapshotFlow { searchTextFieldState.text.toString() }
            .distinctUntilChanged()
            .collect { viewModel.setSearchQuery(it) }
    }

    val searchInputField: @Composable (Boolean) -> Unit = { isExpandedOverlay ->
        SearchBarDefaults.InputField(
            textFieldState = searchTextFieldState,
            searchBarState = searchBarState,
            onSearch = { scope.launch { searchBarState.animateToCollapsed() } },
            placeholder = { Text("Search tasks, notes, categories…") },
            leadingIcon = {
                if (isExpandedOverlay || searchBarState.currentValue == SearchBarValue.Expanded) {
                    IconButton(
                        onClick = { scope.launch { searchBarState.animateToCollapsed() } },
                        modifier = Modifier.testTag(
                            if (isExpandedOverlay) {
                                WearDoTestTags.BTN_CLOSE_SEARCH
                            } else {
                                WearDoTestTags.BTN_CLOSE_SEARCH_COLLAPSED
                            },
                        ),
                    ) {
                        Icon(
                            CompanionIcons.ArrowBack,
                            contentDescription = "Close search",
                        )
                    }
                } else {
                    Icon(CompanionIcons.Search, contentDescription = "Search")
                }
            },
            trailingIcon = {
                if (searchTextFieldState.text.isNotEmpty()) {
                    IconButton(
                        onClick = {
                            searchTextFieldState.clearText()
                            viewModel.setSearchQuery("")
                        },
                        modifier = Modifier.testTag(
                            if (isExpandedOverlay) {
                                WearDoTestTags.BTN_CLEAR_SEARCH
                            } else {
                                WearDoTestTags.BTN_CLEAR_SEARCH_COLLAPSED
                            },
                        ),
                    ) {
                        Icon(CompanionIcons.Close, contentDescription = "Clear search")
                    }
                }
            },
            modifier = Modifier.testTag(
                if (isExpandedOverlay) {
                    WearDoTestTags.INPUT_SEARCH
                } else {
                    WearDoTestTags.INPUT_SEARCH_COLLAPSED
                },
            ),
        )
    }

    LaunchedEffect(uiState.statusMessageEvent?.id) {
        val event = uiState.statusMessageEvent ?: return@LaunchedEffect
        snackbarHostState.currentSnackbarData?.dismiss()
        try {
            snackbarHostState.showSnackbar(
                message = event.message,
                withDismissAction = event.isError,
                duration = if (event.isError) SnackbarDuration.Long else SnackbarDuration.Short,
            )
        } finally {
            viewModel.clearStatusMessage(event.id)
        }
    }

    val isCompanionMode = uiState.syncMode.isCompanionBridgeOnly()
    val busy by viewModel.activeAction.collectAsStateWithLifecycle()
    var selection by remember(isCompanionMode) { mutableStateOf(emptySet<String>()) }
    var deleteIds by remember(isCompanionMode) { mutableStateOf(emptySet<String>()) }
    val visibleIds = remember(uiState.visibleTasks) { uiState.visibleTasks.mapTo(mutableSetOf()) { it.id } }
    val selected = selection.intersect(visibleIds)
    val selecting = selected.isNotEmpty()
    LaunchedEffect(visibleIds) { selection = selection.intersect(visibleIds) }
    BackHandler(enabled = selecting) { if (busy == null) selection = emptySet() }
    fun applySelection(ids: Set<String>, action: TaskAction) {
        val result = viewModel.applyAction(ids, action) ?: return
        scope.launch {
            if (result.await()) {
                selection = emptySet()
                deleteIds = emptySet()
            }
        }
    }
    fun toggleSelection(id: String) {
        if (busy != null) return
        selection = if (id in selected) selected - id else selected + id
    }
    if (deleteIds.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { if (busy == null) deleteIds = emptySet() },
            title = { Text(if (deleteIds.size == 1) "Delete task?" else "Delete ${deleteIds.size} tasks?") },
            text = { Text("This action cannot be undone.") },
            modifier = Modifier.testTag("task_delete_confirmation"),
            confirmButton = {
                TextButton(
                    enabled = busy == null,
                    modifier = Modifier.testTag("confirm_task_delete"),
                    onClick = { applySelection(deleteIds, TaskAction.DELETE) },
                ) {
                    if (busy == TaskAction.DELETE) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(enabled = busy == null, onClick = { deleteIds = emptySet() }, modifier = Modifier.testTag("cancel_task_delete")) {
                    Text("Cancel")
                }
            },
        )
    }
    val context = LocalContext.current
    val dmfsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        viewModel.refreshDmfsStatus()
    }

    LaunchedEffect(isCompanionMode) {
        if (isCompanionMode) {
            viewModel.refreshDmfsStatus()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (isCompanionMode) {
            viewModel.refreshDmfsStatus()
        }
    }

    val syncSubtitle = if (isCompanionMode) {
        "DAVx⁵ Watch Bridge"
    } else {
        buildString {
            append(DisplayFormatters.formatSyncModeLabel(uiState.syncMode))
            if (uiState.pendingMutationCount > 0) {
                append(" • ${uiState.pendingMutationCount} pending")
            }
            if (uiState.conflictCount > 0) {
                append(" • ${uiState.conflictCount} conflict")
            }
        }
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag(WearDoTestTags.TASK_LIST_SCREEN),
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                WearDoSnackbar(
                    data = data,
                    isError = data.visuals.withDismissAction,
                )
            }
        },
        topBar = {
            if (selecting) {
                TaskSelectionBar(selected.size, busy, clear = { selection = emptySet() },
                    selectAll = { selection = visibleIds },
                    apply = { action ->
                        if (action == TaskAction.DELETE) deleteIds = selected
                        else applySelection(selected, action)
                    },
                )
            } else MediumFlexibleTopAppBar(
                title = { Text(if (isCompanionMode) "WearDo Companion" else "WearDo") },
                subtitle = { Text(syncSubtitle) },
                scrollBehavior = scrollBehavior,
                actions = {
                    IconButton(
                        onClick = onOpenSetup,
                        modifier = Modifier.testTag(WearDoTestTags.BTN_OPEN_SETUP),
                    ) {
                        Icon(CompanionIcons.CloudSync, contentDescription = "Sync setup")
                    }
                    IconButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.testTag(WearDoTestTags.BTN_OPEN_SETTINGS),
                    ) {
                        Icon(CompanionIcons.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
        floatingActionButton = {
            if (!isCompanionMode && !selecting) {
                val fabSharedModifier = if (sharedTransitionScope != null && animatedVisibilityScope != null) {
                    with(sharedTransitionScope) {
                        Modifier.sharedBounds(
                            sharedContentState = rememberSharedContentState(key = WearDoRoutes.FAB_CREATE_SHARED_KEY),
                            animatedVisibilityScope = animatedVisibilityScope,
                            clipInOverlayDuringTransition = OverlayClip(FloatingActionButtonDefaults.shape),
                            boundsTransform = rememberContainerTransformBounds(),
                        )
                    }
                } else {
                    Modifier
                }
                FloatingActionButton(
                    onClick = onCreateTask,
                    modifier = fabSharedModifier.testTag(WearDoTestTags.FAB_CREATE_TASK),
                ) {
                    Icon(CompanionIcons.Add, contentDescription = "New task")
                }
            }
        },
    ) { padding ->
        val layoutDirection = LocalLayoutDirection.current
        PullToRefreshBox(
            isRefreshing = uiState.isSyncing,
            enabled = isAppBarFullyExpanded,
            onRefresh = {
                m3HandledCurrentGesture = true
                currentOnRefresh()
            },
            state = pullRefreshState,
            indicator = {
                PullToRefreshDefaults.LoadingIndicator(
                    state = pullRefreshState,
                    isRefreshing = uiState.isSyncing,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .then(
                            if (uiState.isSyncing) {
                                Modifier.testTag(WearDoTestTags.TASK_LIST_LOADING)
                            } else {
                                Modifier
                            },
                        ),
                )
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = padding.calculateStartPadding(layoutDirection),
                    end = padding.calculateEndPadding(layoutDirection),
                    top = padding.calculateTopPadding(),
                )
                .testTag(WearDoTestTags.TASK_LIST_PULL_REFRESH)
                .pointerInput(fallbackThresholdPx, m3MinDragForRefreshPx, lazyListState, pullRefreshState, scrollBehavior) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
                        m3HandledCurrentGesture = false
                        val wasExpandedOnDown = scrollBehavior.state.collapsedFraction < 0.01f
                        val isAtTopOnDown = lazyListState.firstVisibleItemIndex == 0 &&
                            lazyListState.firstVisibleItemScrollOffset == 0
                        val startY = down.position.y
                        var lastY = startY
                        var netDown = 0f
                        var unblockedDownPx = 0f
                        var sawBlockedState = currentIsRefreshing || pullRefreshState.isAnimating
                        while (true) {
                            val event = awaitPointerEvent(pass = PointerEventPass.Final)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            val deltaY = change.position.y - lastY
                            lastY = change.position.y
                            netDown = change.position.y - startY
                            if (currentIsRefreshing || pullRefreshState.isAnimating) {
                                sawBlockedState = true
                            } else {
                                unblockedDownPx = (unblockedDownPx + deltaY).coerceAtLeast(0f)
                            }
                            if (!change.pressed) {
                                val isAtTopNow = lazyListState.firstVisibleItemIndex == 0 &&
                                    lazyListState.firstVisibleItemScrollOffset == 0
                                val isExpandedNow = scrollBehavior.state.collapsedFraction < 0.01f
                                val m3WillHandle = m3HandledCurrentGesture ||
                                    (!currentIsRefreshing &&
                                        !pullRefreshState.isAnimating &&
                                        unblockedDownPx > m3MinDragForRefreshPx)
                                if (wasExpandedOnDown &&
                                    isExpandedNow &&
                                    sawBlockedState &&
                                    !m3WillHandle &&
                                    isAtTopOnDown &&
                                    isAtTopNow &&
                                    netDown >= fallbackThresholdPx
                                ) {
                                    currentOnRefresh()
                                }
                                break
                            }
                        }
                    }
                },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
            ) {
                LazyColumn(
                    state = lazyListState,
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 8.dp,
                        bottom = padding.calculateBottomPadding() + 96.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "watch_install_banner") {
                        WatchInstallBannerCard(
                            state = uiState.watchInstallState,
                            onPromptInstall = { viewModel.checkWatchInstall(forcePrompt = true) },
                            onDismiss = viewModel::dismissWatchInstallBanner,
                        )
                    }

                if (isCompanionMode) {
                    item(key = "companion_bridge_overview") {
                        Card(
                            shape = MaterialTheme.shapes.large,
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(WearDoTestTags.COMPANION_BRIDGE_VIEW),
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        imageVector = CompanionIcons.CloudSync,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        text = "DAVx⁵ Companion Mode Active",
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                }
                                Text(
                                    text = "Phone to-do editing, search, .ics import/export, and phone reminders are disabled while DAVx⁵ is selected. This app bridges your DAVx⁵ task app to WearDoWatch.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    item(key = "companion_bridge_status") {
                        Card(
                            shape = MaterialTheme.shapes.large,
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = "DAVx⁵ Bridge Status",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                val bridgeStatusText = when (uiState.dmfsAvailability) {
                                    DmfsAvailability.Available ->
                                        "Connected to task provider (${uiState.dmfsTaskListCount} list(s), ${uiState.allTasks.size} bridged task(s))."
                                    DmfsAvailability.PermissionDenied ->
                                        "Task provider permission is required to read and bridge DAVx⁵ tasks to your watch."
                                    DmfsAvailability.ProviderMissing, null ->
                                        "No DAVx⁵ task provider detected yet. Install DAVx⁵ and a compatible task app (OpenTasks, Tasks.org, or jtx Board)."
                                }
                                Text(
                                    text = bridgeStatusText,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                when (uiState.dmfsAvailability) {
                                    DmfsAvailability.PermissionDenied -> {
                                        FilledTonalButton(
                                            onClick = {
                                                dmfsPermissionLauncher.launch(
                                                    arrayOf(
                                                        DmfsTasksContract.PERMISSION_READ_TASKS,
                                                        DmfsTasksContract.PERMISSION_WRITE_TASKS,
                                                    ),
                                                )
                                            },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag(WearDoTestTags.BTN_BRIDGE_GRANT_DMFS),
                                        ) {
                                            Text("Grant Task Provider Permission")
                                        }
                                    }
                                    DmfsAvailability.ProviderMissing -> {
                                        FilledTonalButton(
                                            onClick = {
                                                Davx5SetupHelper.launchDavx5Login(
                                                    context = context,
                                                    serverUrl = "",
                                                    username = "",
                                                    password = "",
                                                )
                                            },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag(WearDoTestTags.BTN_BRIDGE_LAUNCH_DAVX5),
                                        ) {
                                            Text("Open DAVx⁵ Setup")
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                        }
                    }

                    item(key = "companion_bridge_actions") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = viewModel::pushSnapshotToWatch,
                                enabled = !uiState.isPushingToWatch,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(WearDoTestTags.BTN_BRIDGE_PUSH_WATCH),
                            ) {
                                if (uiState.isPushingToWatch) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = LocalContentColor.current,
                                    )
                                } else {
                                    Icon(CompanionIcons.Watch, contentDescription = null)
                                }
                                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                Text("Push Snapshot to Watch")
                            }
                            OutlinedButton(
                                onClick = onOpenSetup,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(WearDoTestTags.BTN_BRIDGE_OPEN_SETUP),
                            ) {
                                Icon(CompanionIcons.CloudSync, contentDescription = null)
                                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                Text("Change Sync Mode")
                            }
                        }
                    }
                } else {
                item(key = "search_and_filters") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SearchBar(
                            state = searchBarState,
                            inputField = { searchInputField(false) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(WearDoTestTags.SEARCH_BAR),
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                        ) {
                            ToggleButton(
                                checked = uiState.quickFilter == QuickTaskFilter.ALL,
                                onCheckedChange = { if (it) viewModel.setQuickFilter(QuickTaskFilter.ALL) },
                                shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag(WearDoTestTags.FILTER_ALL),
                            ) { Text("All") }
                            ToggleButton(
                                checked = uiState.quickFilter == QuickTaskFilter.OPEN,
                                onCheckedChange = { if (it) viewModel.setQuickFilter(QuickTaskFilter.OPEN) },
                                shapes = ButtonGroupDefaults.connectedMiddleButtonShapes(),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag(WearDoTestTags.FILTER_OPEN),
                            ) { Text("Open") }
                            ToggleButton(
                                checked = uiState.quickFilter == QuickTaskFilter.DUE_TODAY,
                                onCheckedChange = { if (it) viewModel.setQuickFilter(QuickTaskFilter.DUE_TODAY) },
                                shapes = ButtonGroupDefaults.connectedMiddleButtonShapes(),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag(WearDoTestTags.FILTER_TODAY),
                            ) { Text("Today") }
                            ToggleButton(
                                checked = uiState.quickFilter == QuickTaskFilter.HIGH_PRIORITY,
                                onCheckedChange = { if (it) viewModel.setQuickFilter(QuickTaskFilter.HIGH_PRIORITY) },
                                shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag(WearDoTestTags.FILTER_HIGH),
                            ) { Text("High") }
                        }

                        val sortOptions = listOf(
                            TaskSortOrder.DUE_DATE to "Due",
                            TaskSortOrder.PRIORITY to "Priority",
                            TaskSortOrder.SUMMARY to "Name",
                            TaskSortOrder.UPDATED_AT to "Recent",
                        )
                        val currentSortLabel = sortOptions.firstOrNull { it.first == uiState.sortOrder }?.second ?: "Due"
                        val taskCountLabel = "${uiState.visibleTasks.size} ${if (uiState.visibleTasks.size == 1) "task" else "tasks"}"

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = taskCountLabel,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Box {
                                TextButton(
                                    onClick = { sortMenuExpanded = true },
                                    modifier = Modifier.testTag(WearDoTestTags.BTN_SORT_MENU),
                                ) {
                                    Icon(
                                        CompanionIcons.Sort,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text("Sort: $currentSortLabel")
                                    Icon(
                                        CompanionIcons.ArrowDropDown,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                DropdownMenuPopup(
                                    expanded = sortMenuExpanded,
                                    onDismissRequest = { sortMenuExpanded = false },
                                ) {
                                    DropdownMenuGroup(
                                        shapes = MenuDefaults.groupShape(index = 0, count = 1),
                                    ) {
                                        sortOptions.forEachIndexed { index, (order, label) ->
                                            SelectableDropdownMenuItem(
                                                selected = uiState.sortOrder == order,
                                                onClick = {
                                                    sortMenuExpanded = false
                                                    viewModel.setSortOrder(order)
                                                },
                                                text = { Text(label) },
                                                shapes = MenuDefaults.itemShape(
                                                    index = index,
                                                    count = sortOptions.size,
                                                ),
                                                selectedLeadingIcon = {
                                                    Icon(CompanionIcons.Check, contentDescription = null)
                                                },
                                                modifier = Modifier.testTag(
                                                    WearDoTestTags.sortOption(order.name.lowercase()),
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (uiState.availableCategories.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                uiState.availableCategories.forEach { cat ->
                                    FilterChip(
                                        selected = uiState.selectedCategory == cat,
                                        onClick = { viewModel.selectCategory(cat) },
                                        shape = MaterialShapes.Pill.toShape(),
                                        label = { Text(cat) },
                                        modifier = Modifier.testTag(WearDoTestTags.categoryFilterChip(cat)),
                                    )
                                }
                            }
                        }
                    }
                }

                if (uiState.visibleTasks.isEmpty()) {
                    item(key = "empty_state") {
                        Card(
                            shape = MaterialTheme.shapes.large,
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .animateItem()
                                .testTag(WearDoTestTags.TASK_LIST_EMPTY),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text("No tasks match this view", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "Tap + to create a task, import an .ics file, or connect DAVx⁵ / CalDAV.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                } else {
                    items(uiState.visibleTasks, key = { it.id }) { task ->
                        TaskCardItem(
                            task = task,
                            selected = task.id in selected,
                            selecting = selecting,
                            onSelect = { toggleSelection(task.id) },
                            onDelete = { deleteIds = setOf(task.id) },
                            subtaskCount = uiState.subtaskCountsByParentUid[task.uid] ?: 0,
                            onToggleComplete = {
                                if (uiState.hapticsEnabled) {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                                viewModel.toggleComplete(task.id)
                            },
                            onClick = { onEditTask(task.id) },
                            onRetryConflict = { viewModel.retryConflictTask(task) },
                            onAcceptServerConflict = { viewModel.acceptServerConflictTask(task) },
                            sharedBoundsKey = WearDoRoutes.taskCardSharedKey(task.id),
                            sharedTransitionScope = sharedTransitionScope,
                            animatedVisibilityScope = animatedVisibilityScope,
                            modifier = Modifier.animateItem(),
                        )
                    }
                }

                if (!notificationPermission.isGranted) {
                    item(key = "notification_permission_banner") {
                        NotificationPermissionBannerCard(
                            onRequestPermission = notificationPermission.requestOrOpenSettings,
                            onOpenSettings = notificationPermission.openNotificationSettings,
                        )
                    }
                }
                }
                }
            }
        }
    }

    if (!isCompanionMode) {
        CompositionLocalProvider(
            LocalContentColor provides MaterialTheme.colorScheme.onSurface,
        ) {
        ExpandedFullScreenSearchBar(
        state = searchBarState,
        inputField = { searchInputField(true) },
        modifier = Modifier.testTag(WearDoTestTags.FULL_SCREEN_SEARCH_BAR),
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .imePadding(),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 16.dp,
                bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 16.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (uiState.availableCategories.isNotEmpty()) {
                item(key = "search_categories") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        uiState.availableCategories.forEach { cat ->
                            FilterChip(
                                selected = uiState.selectedCategory == cat,
                                onClick = { viewModel.selectCategory(cat) },
                                shape = MaterialShapes.Pill.toShape(),
                                label = { Text(cat) },
                                modifier = Modifier.testTag(WearDoTestTags.searchCategoryFilterChip(cat)),
                            )
                        }
                    }
                }
            }
            if (uiState.visibleTasks.isEmpty()) {
                item(key = "search_empty") {
                    Text(
                        text = "No matching tasks",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp),
                    )
                }
            } else {
                items(uiState.visibleTasks, key = { "search_${it.id}" }) { task ->
                    TaskCardItem(
                        task = task,
                        selected = task.id in selected,
                        selecting = selecting,
                        onSelect = {
                            toggleSelection(task.id)
                            scope.launch { searchBarState.animateToCollapsed() }
                        },
                        onDelete = { deleteIds = setOf(task.id) },
                        subtaskCount = uiState.subtaskCountsByParentUid[task.uid] ?: 0,
                        onToggleComplete = {
                            if (uiState.hapticsEnabled) {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                            viewModel.toggleComplete(task.id)
                        },
                        onClick = {
                            scope.launch { searchBarState.animateToCollapsed() }
                            onEditTask(task.id)
                        },
                        onRetryConflict = { viewModel.retryConflictTask(task) },
                        onAcceptServerConflict = { viewModel.acceptServerConflictTask(task) },
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }
    }
        }
    }
}

@OptIn(
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalSharedTransitionApi::class,
)
@Composable
private fun TaskCardItem(
    task: TodoTask,
    selected: Boolean,
    selecting: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
    subtaskCount: Int,
    onToggleComplete: () -> Unit,
    onClick: () -> Unit,
    onRetryConflict: () -> Unit,
    onAcceptServerConflict: () -> Unit,
    modifier: Modifier = Modifier,
    sharedBoundsKey: String? = null,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null,
) {
    val isDone = PriorityStatusUtils.isDone(task.status)
    val progress = PriorityStatusUtils.effectiveProgress(task)
    val priorityTier = TaskPriority.fromNumeric(task.priority)
    val isOverdue = DateTimeUtils.isOverdue(task)
    val containerColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else if (isDone) {
            MaterialTheme.colorScheme.surfaceContainerLow
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        label = "taskCardContainerColor",
    )
    val titleColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else if (isDone) {
            MaterialTheme.colorScheme.onSurfaceVariant
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        label = "taskCardTitleColor",
    )

    val cardSharedModifier = if (
        sharedBoundsKey != null &&
        sharedTransitionScope != null &&
        animatedVisibilityScope != null
    ) {
        with(sharedTransitionScope) {
            Modifier.sharedBounds(
                sharedContentState = rememberSharedContentState(key = sharedBoundsKey),
                animatedVisibilityScope = animatedVisibilityScope,
                clipInOverlayDuringTransition = OverlayClip(MaterialTheme.shapes.large),
                boundsTransform = rememberContainerTransformBounds(),
            )
        }
    } else {
        Modifier
    }

    SwipeTask(task, !selecting, modifier, onToggleComplete, onDelete) {
        Card(
            onClick = if (selecting) onSelect else onClick,
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = containerColor),
            modifier = Modifier.selectOnHold(onSelect)
                .then(cardSharedModifier)
                .fillMaxWidth()
                .animateContentSize()
                .testTag(WearDoTestTags.taskItem(task.id)),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Checkbox(
                        checked = if (selecting) selected else isDone,
                        onCheckedChange = { if (selecting) onSelect() else onToggleComplete() },
                        modifier = Modifier.testTag(WearDoTestTags.taskCheckbox(task.id)),
                    )

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = task.summary,
                            style = MaterialTheme.typography.titleMedium,
                            color = titleColor,
                            textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag(WearDoTestTags.taskTitle(task.id)),
                        )
                        if (!task.description.isNullOrBlank()) {
                            Text(
                                text = task.description!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (priorityTier == TaskPriority.HIGH) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(MaterialShapes.SoftBurst.toShape())
                                .background(MaterialTheme.colorScheme.errorContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "P${task.priority}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    } else if (priorityTier != TaskPriority.UNDEFINED) {
                        Badge(containerColor = MaterialTheme.colorScheme.secondaryContainer) {
                            Text("P${task.priority}")
                        }
                    }

                    if (progress > 0 && !isDone) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.testTag(WearDoTestTags.taskProgress(task.id)),
                        ) {
                            CircularWavyProgressIndicator(
                                progress = { progress / 100f },
                                modifier = Modifier.size(26.dp),
                            )
                            Text(
                                text = "$progress%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (task.due != null) {
                        Text(
                            text = "Due ${DateTimeUtils.formatDisplayDateTime(task.due!!)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isOverdue) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        )
                    }
                    if (!task.recurrenceRule.isNullOrBlank()) {
                        Icon(
                            CompanionIcons.Repeat,
                            contentDescription = "Recurring",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    if (task.reminders.isNotEmpty()) {
                        Icon(
                            CompanionIcons.Notifications,
                            contentDescription = "Has reminders",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.secondary,
                        )
                        Text(
                            text = "${task.reminders.size}",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    if (subtaskCount > 0) {
                        Icon(
                            CompanionIcons.SubdirectoryArrowRight,
                            contentDescription = "Subtasks",
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "$subtaskCount subtask(s)",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }

                if (task.categories.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        task.categories.forEach { category ->
                            Surface(
                                shape = MaterialShapes.Pill.toShape(),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                            ) {
                                Text(
                                    text = category,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }

                if (!selecting && task.syncState == SyncState.CONFLICT) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(WearDoTestTags.taskConflictBadge(task.id)),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        AssistChip(
                            onClick = onRetryConflict,
                            leadingIcon = {
                                Icon(
                                    CompanionIcons.Warning,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            },
                            label = { Text("Sync conflict (HTTP 412)") },
                            modifier = Modifier.testTag(WearDoTestTags.taskConflictChip(task.id)),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                onClick = onRetryConflict,
                                modifier = Modifier.testTag("conflict_keep_local_${task.id}"),
                            ) {
                                Text("Keep Local & Retry")
                            }
                            TextButton(
                                onClick = onAcceptServerConflict,
                                modifier = Modifier.testTag("conflict_accept_server_${task.id}"),
                            ) {
                                Text("Accept Server")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun WearDoSnackbar(
    data: SnackbarData,
    isError: Boolean,
    modifier: Modifier = Modifier,
) {
    val containerColor = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.inverseSurface
    }
    val contentColor = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.inverseOnSurface
    }
    val actionColor = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.inversePrimary
    }
    val actionLabel = data.visuals.actionLabel
    Snackbar(
        modifier = modifier.padding(12.dp),
        action = if (actionLabel != null) {
            {
                TextButton(
                    colors = ButtonDefaults.textButtonColors(contentColor = actionColor),
                    onClick = { data.performAction() },
                    modifier = Modifier.testTag(WearDoTestTags.SNACKBAR_ACTION),
                ) {
                    Text(actionLabel)
                }
            }
        } else {
            null
        },
        dismissAction = if (data.visuals.withDismissAction) {
            {
                IconButton(
                    onClick = { data.dismiss() },
                    modifier = Modifier.testTag(WearDoTestTags.SNACKBAR_DISMISS),
                ) {
                    Icon(
                        imageVector = CompanionIcons.Close,
                        contentDescription = "Dismiss",
                    )
                }
            }
        } else {
            null
        },
        containerColor = containerColor,
        contentColor = contentColor,
        actionContentColor = actionColor,
        dismissActionContentColor = contentColor,
    ) {
        Text(
            text = data.visuals.message,
            maxLines = Int.MAX_VALUE,
            softWrap = true,
            overflow = TextOverflow.Clip,
        )
    }
}
