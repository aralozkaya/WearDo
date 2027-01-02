package org.aralozkaya.weardocompanion.feature.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardocompanion.feature.di.LocalWearDoContainer
import org.aralozkaya.weardocompanion.feature.di.WearDoAppContainer
import org.aralozkaya.weardocompanion.feature.ui.editor.TaskEditorScreen
import org.aralozkaya.weardocompanion.feature.ui.editor.TaskEditorViewModel
import org.aralozkaya.weardocompanion.feature.ui.onboarding.OnboardingScreen
import org.aralozkaya.weardocompanion.feature.ui.onboarding.OnboardingViewModel
import org.aralozkaya.weardocompanion.feature.ui.settings.SettingsActivity
import org.aralozkaya.weardocompanion.feature.ui.setup.SyncSetupActivity
import org.aralozkaya.weardocompanion.feature.ui.tasks.TaskListScreen
import org.aralozkaya.weardocompanion.feature.ui.tasks.TaskListViewModel
import org.aralozkaya.weardocompanion.feature.ui.theme.WearDoTheme
import java.time.Instant

object WearDoRoutes {
    const val TASKS = "tasks"
    const val TASK_EDITOR = "task_editor"
    const val FAB_CREATE_SHARED_KEY = "fab_create_task"

    fun taskCardSharedKey(taskId: String): String = "task_card_$taskId"

    fun editorRoute(taskId: String? = null, parentUid: String? = null): String {
        val encodedTask = Uri.encode(taskId.orEmpty())
        val encodedParent = Uri.encode(parentUid.orEmpty())
        return "$TASK_EDITOR?taskId=$encodedTask&parentUid=$encodedParent"
    }
}

@OptIn(ExperimentalSharedTransitionApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun WearDoCompanionApp(
    container: WearDoAppContainer,
    initialTaskId: String? = null,
    initialTaskRequestId: Long = 0L,
    onInitialTaskConsumed: () -> Unit = {},
    createTask: Boolean = false,
    launchSequence: Int = 0,
    autoCheckWatchInstallOnStart: Boolean = true,
    showOnboardingIfNeeded: Boolean = false,
    nowProvider: () -> Instant = { Instant.now() },
    modifier: Modifier = Modifier,
) {
    val loadedSettings by container.settingsRepository.observeAppSettings()
        .collectAsStateWithLifecycle(initialValue = if (showOnboardingIfNeeded) null else AppSettings())
    val loadedSyncConfig by container.settingsRepository.observeSyncConfig()
        .collectAsStateWithLifecycle(initialValue = null)
    val appSettings = loadedSettings ?: AppSettings()
    val shouldShowOnboarding = showOnboardingIfNeeded && loadedSettings != null && !appSettings.onboardingCompleted

    val coroutineScope = rememberCoroutineScope()
    if (autoCheckWatchInstallOnStart && !shouldShowOnboarding) {
        LifecycleEventEffect(Lifecycle.Event.ON_START) {
            coroutineScope.launch(container.ioDispatcher) {
                container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = false)
            }
        }
    }

    CompositionLocalProvider(LocalWearDoContainer provides container) {
        WearDoTheme(
            themeMode = appSettings.themeMode,
            useDynamicColor = appSettings.useDynamicColor,
        ) {
            if (showOnboardingIfNeeded && loadedSettings == null) {
                return@WearDoTheme
            }
            if (shouldShowOnboarding) {
                val onboardingViewModel: OnboardingViewModel = viewModel(
                    factory = viewModelFactory {
                        initializer {
                            OnboardingViewModel(
                                settingsRepository = container.settingsRepository,
                                calDavClient = container.calDavClient,
                                dmfsTasksBridge = container.dmfsTasksBridge,
                                wearDataLayerClient = container.wearDataLayerClient,
                                syncCoordinator = container.syncCoordinator,
                                reminderScheduler = container.reminderScheduler,
                                watchInstallCoordinator = container.watchInstallCoordinator,
                                ioDispatcher = container.ioDispatcher,
                                taskRepository = container.taskRepository,
                            )
                        }
                    },
                )
                OnboardingScreen(
                    viewModel = onboardingViewModel,
                    onCompleted = {},
                    modifier = modifier,
                )
                return@WearDoTheme
            }

            val navController = rememberNavController()
            val context = LocalContext.current

            val taskListViewModel: TaskListViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        TaskListViewModel(
                            taskRepository = container.taskRepository,
                            settingsRepository = container.settingsRepository,
                            syncCoordinator = container.syncCoordinator,
                            icsFileService = container.icsFileService,
                            reminderScheduler = container.reminderScheduler,
                            watchInstallCoordinator = container.watchInstallCoordinator,
                            ioDispatcher = container.ioDispatcher,
                            nowProvider = nowProvider,
                            dmfsTasksBridge = container.dmfsTasksBridge,
                            wearDataLayerClient = container.wearDataLayerClient,
                        )
                    }
                },
            )

            var lastConsumedTaskId by rememberSaveable { mutableStateOf<String?>(null) }
            var lastConsumedCreateTask by rememberSaveable { mutableStateOf(false) }
            var lastConsumedRequestId by rememberSaveable { mutableLongStateOf(-1L) }
            var lastConsumedLaunchSequence by rememberSaveable { mutableStateOf(-1) }
            val editorViewModels = remember { mutableStateMapOf<String, TaskEditorViewModel>() }
            val currentBackStackEntry by navController.currentBackStackEntryAsState()
            var pendingEditorLaunch by rememberSaveable(
                stateSaver = Saver<Pair<Boolean, String?>?, ArrayList<String>>(
                    save = { pending ->
                        if (pending == null) {
                            arrayListOf()
                        } else {
                            arrayListOf(pending.first.toString(), pending.second.orEmpty())
                        }
                    },
                    restore = { saved ->
                        if (saved.size == 2) {
                            saved[0].toBoolean() to saved[1].takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                    },
                ),
            ) { mutableStateOf(null) }
            LaunchedEffect(loadedSyncConfig?.mode) {
                if (loadedSyncConfig?.mode?.isCompanionBridgeOnly() == true) {
                    pendingEditorLaunch = null
                }
            }
            LaunchedEffect(initialTaskId, createTask, initialTaskRequestId, launchSequence, loadedSyncConfig?.mode) {
                val resolvedMode = loadedSyncConfig?.mode ?: return@LaunchedEffect
                if (resolvedMode.isCompanionBridgeOnly()) {
                    pendingEditorLaunch = null
                }
                val targetTaskId = initialTaskId?.takeIf { it.isNotBlank() }
                if (targetTaskId == null && !createTask) {
                    return@LaunchedEffect
                }
                if (lastConsumedTaskId == targetTaskId &&
                    lastConsumedCreateTask == createTask &&
                    lastConsumedRequestId == initialTaskRequestId &&
                    lastConsumedLaunchSequence == launchSequence
                ) {
                    return@LaunchedEffect
                }
                lastConsumedTaskId = targetTaskId
                lastConsumedCreateTask = createTask
                lastConsumedRequestId = initialTaskRequestId
                lastConsumedLaunchSequence = launchSequence
                if (!resolvedMode.isCompanionBridgeOnly()) {
                    val currentEntry = navController.currentBackStackEntry
                    val isEditorOpen = currentEntry?.destination?.route?.startsWith(WearDoRoutes.TASK_EDITOR) == true
                    val currentTaskId = currentEntry?.arguments?.getString("taskId")?.takeIf { it.isNotBlank() }
                    val currentParentUid = currentEntry?.arguments?.getString("parentUid")?.takeIf { it.isNotBlank() }
                    val targetsOpenEditor = isEditorOpen && (
                        (targetTaskId != null && currentTaskId == targetTaskId) ||
                            (targetTaskId == null && createTask && currentTaskId == null && currentParentUid == null)
                        )
                    if (!targetsOpenEditor) {
                        val activeEditor = currentEntry?.id?.let { editorViewModels[it] }
                        val editorPendingOrDirty = activeEditor?.let { editor ->
                            val state = editor.uiState.value
                            editor.hasUnsavedChanges() ||
                                state.isSaving ||
                                state.isDeleting ||
                                state.savedSuccessfully ||
                                state.deletedSuccessfully
                        } == true
                        if (isEditorOpen && editorPendingOrDirty) {
                            pendingEditorLaunch = createTask to targetTaskId
                        } else {
                            navController.navigate(WearDoRoutes.editorRoute(taskId = targetTaskId)) {
                                launchSingleTop = true
                            }
                        }
                    }
                }
                onInitialTaskConsumed()
            }

            pendingEditorLaunch?.let { pending ->
                val activeEditor = currentBackStackEntry?.id?.let { editorViewModels[it] }
                val activeEditorState = activeEditor?.uiState?.collectAsStateWithLifecycle()?.value
                val isEditorBusy = activeEditorState != null && (
                    activeEditorState.isSaving ||
                        activeEditorState.isDeleting ||
                        activeEditorState.savedSuccessfully ||
                        activeEditorState.deletedSuccessfully
                    )
                AlertDialog(
                    onDismissRequest = { if (!isEditorBusy) pendingEditorLaunch = null },
                    title = {
                        Text(
                            when {
                                isEditorBusy -> if (activeEditorState.isDeleting) "Delete in progress" else "Save in progress"
                                activeEditor == null -> "Open task?"
                                else -> "Discard unsaved changes?"
                            },
                        )
                    },
                    text = {
                        Text(
                            when {
                                isEditorBusy -> "Wait for the current operation to finish before opening another task."
                                activeEditor == null -> if (pending.second == null) {
                                    "The previous editor closed. Open a new task?"
                                } else {
                                    "The previous editor closed. Open the requested task?"
                                }
                                pending.second == null -> "Opening a new task will discard your unsaved changes in the open editor."
                                else -> "Opening this task will discard your unsaved changes in the open editor."
                            },
                        )
                    },
                    modifier = Modifier.testTag("widget_discard_changes_dialog"),
                    confirmButton = {
                        TextButton(
                            enabled = !isEditorBusy,
                            onClick = {
                                val liveState = activeEditor?.uiState?.value
                                if (liveState != null && (
                                        liveState.isSaving ||
                                            liveState.isDeleting ||
                                            liveState.savedSuccessfully ||
                                            liveState.deletedSuccessfully
                                        )
                                ) {
                                    return@TextButton
                                }
                                pendingEditorLaunch = null
                                navController.navigate(WearDoRoutes.editorRoute(taskId = pending.second)) {
                                    launchSingleTop = true
                                }
                            },
                            modifier = Modifier.testTag("confirm_widget_discard"),
                        ) {
                            if (isEditorBusy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Text(if (activeEditor == null) "Open" else "Discard & open")
                            }
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = { pendingEditorLaunch = null },
                            modifier = Modifier.testTag("cancel_widget_discard"),
                        ) {
                            Text(if (activeEditor == null) "Cancel" else "Keep editing")
                        }
                    },
                )
            }

            SharedTransitionLayout {
                NavHost(
                    navController = navController,
                    startDestination = WearDoRoutes.TASKS,
                    modifier = modifier,
                ) {
                    composable(WearDoRoutes.TASKS) {
                        TaskListScreen(
                            viewModel = taskListViewModel,
                            onCreateTask = {
                                navController.navigate(WearDoRoutes.editorRoute())
                            },
                            onEditTask = { id ->
                                navController.navigate(WearDoRoutes.editorRoute(taskId = id))
                            },
                            onOpenSetup = {
                                context.startActivity(Intent(context, SyncSetupActivity::class.java))
                            },
                            onOpenSettings = {
                                context.startActivity(Intent(context, SettingsActivity::class.java))
                            },
                            sharedTransitionScope = this@SharedTransitionLayout,
                            animatedVisibilityScope = this@composable,
                        )
                    }

                    composable(
                        route = "${WearDoRoutes.TASK_EDITOR}?taskId={taskId}&parentUid={parentUid}",
                        arguments = listOf(
                            navArgument("taskId") {
                                type = NavType.StringType
                                defaultValue = ""
                            },
                            navArgument("parentUid") {
                                type = NavType.StringType
                                defaultValue = ""
                            },
                        ),
                    ) { backStackEntry ->
                        val taskId = backStackEntry.arguments?.getString("taskId")?.takeIf { it.isNotBlank() }
                        val parentUid = backStackEntry.arguments?.getString("parentUid")?.takeIf { it.isNotBlank() }
                        val editorViewModel: TaskEditorViewModel = viewModel(
                            viewModelStoreOwner = backStackEntry,
                            factory = viewModelFactory {
                                initializer {
                                    TaskEditorViewModel(
                                        taskRepository = container.taskRepository,
                                        settingsRepository = container.settingsRepository,
                                        syncCoordinator = container.syncCoordinator,
                                        reminderScheduler = container.reminderScheduler,
                                        ioDispatcher = container.ioDispatcher,
                                        nowProvider = nowProvider,
                                    )
                                }
                            },
                        )
                        LaunchedEffect(taskId, parentUid) {
                            editorViewModel.load(taskId = taskId, initialParentUid = parentUid)
                        }
                        DisposableEffect(backStackEntry.id, editorViewModel) {
                            editorViewModels[backStackEntry.id] = editorViewModel
                            onDispose {
                                if (editorViewModels[backStackEntry.id] === editorViewModel) {
                                    editorViewModels.remove(backStackEntry.id)
                                }
                            }
                        }
                        val openedFromTaskList = remember(backStackEntry) {
                            navController.previousBackStackEntry?.destination?.route == WearDoRoutes.TASKS
                        }
                        val sharedBoundsKey = when {
                            parentUid != null || !openedFromTaskList -> null
                            taskId == null -> WearDoRoutes.FAB_CREATE_SHARED_KEY
                            else -> WearDoRoutes.taskCardSharedKey(taskId)
                        }
                        val sharedBoundsClipShape = if (taskId == null) {
                            FloatingActionButtonDefaults.shape
                        } else {
                            MaterialTheme.shapes.large
                        }
                        TaskEditorScreen(
                            viewModel = editorViewModel,
                            onNavigateBack = { navController.popBackStack() },
                            onCreateSubtask = { uid ->
                                navController.navigate(WearDoRoutes.editorRoute(parentUid = uid))
                            },
                            onOpenSubtask = { id ->
                                navController.navigate(WearDoRoutes.editorRoute(taskId = id))
                            },
                            isFullScreenModal = taskId == null && parentUid == null,
                            sharedBoundsKey = sharedBoundsKey,
                            sharedBoundsClipShape = sharedBoundsClipShape,
                            sharedTransitionScope = this@SharedTransitionLayout,
                            animatedVisibilityScope = this@composable,
                        )
                    }
                }
            }
        }
    }
}
