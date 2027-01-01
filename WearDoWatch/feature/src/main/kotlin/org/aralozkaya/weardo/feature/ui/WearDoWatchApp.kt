package org.aralozkaya.weardo.feature.ui

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.navArgument
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import org.aralozkaya.weardo.feature.alerts.WatchReminderNotificationPoster
import org.aralozkaya.weardo.feature.di.LocalWearDoWatchContainer
import org.aralozkaya.weardo.feature.di.WearDoWatchContainer
import org.aralozkaya.weardo.feature.ui.detail.WatchTaskDetailScreen
import org.aralozkaya.weardo.feature.ui.detail.WatchTaskDetailViewModel
import org.aralozkaya.weardo.feature.ui.editor.WatchTaskEditorScreen
import org.aralozkaya.weardo.feature.ui.editor.WatchTaskEditorViewModel
import org.aralozkaya.weardo.feature.ui.settings.WatchSettingsScreen
import org.aralozkaya.weardo.feature.ui.settings.WatchSettingsViewModel
import org.aralozkaya.weardo.feature.ui.tasks.WatchFilterScreen
import org.aralozkaya.weardo.feature.ui.tasks.WatchTaskListScreen
import org.aralozkaya.weardo.feature.ui.tasks.WatchTaskListViewModel
import org.aralozkaya.weardo.feature.ui.theme.WearDoWatchTheme
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.ThemeMode

private data class WatchThemeSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val useDynamicColor: Boolean = true,
)

object WatchRoutes {
    const val TASK_LIST = "watch_tasks"
    const val FILTER = "watch_filter"
    const val SETTINGS = "watch_settings"
    const val DETAIL = "watch_detail/{taskId}"
    const val EDITOR = "watch_editor?taskId={taskId}&parentUid={parentUid}"

    fun detailRoute(taskId: String): String = "watch_detail/${Uri.encode(taskId)}"

    fun editorRoute(taskId: String? = null, parentUid: String? = null): String {
        val params = buildList {
            if (!taskId.isNullOrBlank()) add("taskId=${Uri.encode(taskId)}")
            if (!parentUid.isNullOrBlank()) add("parentUid=${Uri.encode(parentUid)}")
        }
        return if (params.isEmpty()) "watch_editor" else "watch_editor?${params.joinToString("&")}"
    }
}

@Composable
fun WearDoWatchApp(
    container: WearDoWatchContainer,
    initialTaskId: String? = null,
    initialTaskRequestId: Long = 0L,
    initialCreateTaskRequestId: Long = 0L,
) {
    val themeSettingsFlow = remember(container) {
        container.settingsRepository.observeAppSettings()
            .map { settings ->
                WatchThemeSettings(
                    themeMode = settings.themeMode,
                    useDynamicColor = settings.useDynamicColor,
                )
            }
            .distinctUntilChanged()
    }
    val themeSettings by themeSettingsFlow.collectAsStateWithLifecycle(initialValue = WatchThemeSettings())
    val context = LocalContext.current

    CompositionLocalProvider(LocalWearDoWatchContainer provides container) {
        WearDoWatchTheme(
            themeMode = themeSettings.themeMode,
            useDynamicColor = themeSettings.useDynamicColor,
        ) {
            val navController = rememberSwipeDismissableNavController()
            val factory = remember(container, context) {
                WearDoWatchViewModelFactory(container, context.applicationContext)
            }
            val taskListViewModel: WatchTaskListViewModel = viewModel(factory = factory)

            LaunchedEffect(initialTaskId, initialTaskRequestId) {
                if (!initialTaskId.isNullOrBlank()) {
                    val currentEntry = navController.currentBackStackEntry
                    val currentRoute = currentEntry?.destination?.route
                    val currentTaskId = currentEntry?.arguments?.getString("taskId")
                    if (currentRoute != WatchRoutes.DETAIL || currentTaskId != initialTaskId) {
                        navController.navigate(WatchRoutes.detailRoute(initialTaskId))
                    }
                }
            }

            LaunchedEffect(initialCreateTaskRequestId) {
                if (initialCreateTaskRequestId > 0L) {
                    navController.navigate(WatchRoutes.editorRoute()) {
                        launchSingleTop = true
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag(WearDoWatchTestTags.WATCH_APP_ROOT),
            ) {
                AppScaffold(
                    timeText = { TimeText() },
                ) {
                    SwipeDismissableNavHost(
                        navController = navController,
                        startDestination = WatchRoutes.TASK_LIST,
                    ) {
                        composable(WatchRoutes.TASK_LIST) {
                            val lifecycleOwner = LocalLifecycleOwner.current
                            DisposableEffect(lifecycleOwner, taskListViewModel) {
                                val observer = LifecycleEventObserver { _, event ->
                                    if (event == Lifecycle.Event.ON_RESUME) {
                                        taskListViewModel.refreshCurrentDate()
                                    }
                                }
                                lifecycleOwner.lifecycle.addObserver(observer)
                                onDispose {
                                    lifecycleOwner.lifecycle.removeObserver(observer)
                                }
                            }
                            val uiState by taskListViewModel.uiState.collectAsStateWithLifecycle()
                            WatchTaskListScreen(
                                uiState = uiState,
                                onOpenFilter = {
                                    navController.navigate(WatchRoutes.FILTER)
                                },
                                onToggleComplete = taskListViewModel::toggleComplete,
                                onTaskClick = { taskId ->
                                    navController.navigate(WatchRoutes.detailRoute(taskId))
                                },
                                onAddClick = {
                                    navController.navigate(WatchRoutes.editorRoute())
                                },
                                onSyncNow = { taskListViewModel.syncNow() },
                                onOpenSettings = {
                                    navController.navigate(WatchRoutes.SETTINGS)
                                },
                                onDismissError = taskListViewModel::clearErrorMessage,
                            )
                        }

                        composable(WatchRoutes.FILTER) {
                            val uiState by taskListViewModel.uiState.collectAsStateWithLifecycle()
                            WatchFilterScreen(
                                sortOrder = uiState.sortOrder,
                                onSelectSort = taskListViewModel::setSortOrder,
                                selectedFilter = uiState.quickFilter,
                                onSelectFilter = { filter ->
                                    taskListViewModel.setQuickFilter(filter)
                                    navController.popBackStack()
                                },
                            )
                        }

                        composable(
                            route = WatchRoutes.DETAIL,
                            arguments = listOf(
                                navArgument("taskId") { type = NavType.StringType },
                            ),
                        ) { backStackEntry ->
                            val taskId = backStackEntry.arguments?.getString("taskId").orEmpty()
                            val vm: WatchTaskDetailViewModel = viewModel(
                                key = "detail_$taskId",
                                factory = factory,
                            )
                            LaunchedEffect(taskId) {
                                vm.load(taskId)
                            }
                            val uiState by vm.uiState.collectAsStateWithLifecycle()
                            WatchTaskDetailScreen(
                                uiState = uiState,
                                onToggleComplete = { vm.toggleComplete(null) },
                                onToggleSubtask = { subId -> vm.toggleComplete(subId) },
                                onEditClick = { id ->
                                    navController.navigate(WatchRoutes.editorRoute(taskId = id))
                                },
                                onAddSubtaskClick = { parentUid ->
                                    navController.navigate(WatchRoutes.editorRoute(parentUid = parentUid))
                                },
                                onDeleteConfirm = vm::deleteTask,
                                onNavigateBack = { navController.popBackStack() },
                                onDismissError = vm::clearErrorMessage,
                            )
                        }

                        composable(
                            route = WatchRoutes.EDITOR,
                            arguments = listOf(
                                navArgument("taskId") {
                                    type = NavType.StringType
                                    nullable = true
                                    defaultValue = null
                                },
                                navArgument("parentUid") {
                                    type = NavType.StringType
                                    nullable = true
                                    defaultValue = null
                                },
                            ),
                        ) { backStackEntry ->
                            val taskId = backStackEntry.arguments?.getString("taskId")
                            val parentUid = backStackEntry.arguments?.getString("parentUid")
                            val vm: WatchTaskEditorViewModel = viewModel(
                                key = "editor_${taskId.orEmpty()}_${parentUid.orEmpty()}",
                                factory = factory,
                            )
                            LaunchedEffect(taskId, parentUid) {
                                vm.load(taskId, parentUid)
                            }
                            val uiState by vm.uiState.collectAsStateWithLifecycle()
                            WatchTaskEditorScreen(
                                uiState = uiState,
                                onSummaryChange = vm::updateSummary,
                                onDescriptionChange = vm::updateDescription,
                                onPriorityChange = vm::updatePriority,
                                onPercentChange = vm::updatePercentComplete,
                                onStatusChange = vm::updateStatus,
                                onDtStartChange = vm::updateDtStart,
                                onDueChange = vm::updateDue,
                                onCategoryInputChange = vm::updateCategoryInput,
                                onAddCategory = { vm.addCategory() },
                                onRemoveCategory = vm::removeCategory,
                                onRecurrenceChange = vm::updateRecurrenceFrequency,
                                onAddReminder = { offsetMinutes ->
                                    vm.addReminder(
                                        offsetMinutes = offsetMinutes,
                                        relation = ReminderRelation.END,
                                    )
                                },
                                onRemoveReminder = vm::removeReminder,
                                onSelectParent = vm::selectParent,
                                onSaveClick = vm::saveTask,
                                onDeleteClick = vm::deleteTask,
                                onNavigateBack = { navController.popBackStack() },
                                onDismissValidationErrors = vm::clearValidationErrors,
                            )
                        }

                        composable(WatchRoutes.SETTINGS) {
                            val vm: WatchSettingsViewModel = viewModel(factory = factory)
                            val lifecycleOwner = LocalLifecycleOwner.current
                            DisposableEffect(lifecycleOwner, vm) {
                                val observer = LifecycleEventObserver { _, event ->
                                    if (event == Lifecycle.Event.ON_RESUME) {
                                        vm.refreshExactAlarmCapability()
                                    }
                                }
                                lifecycleOwner.lifecycle.addObserver(observer)
                                onDispose {
                                    lifecycleOwner.lifecycle.removeObserver(observer)
                                }
                            }
                            val uiState by vm.uiState.collectAsStateWithLifecycle()
                            WatchSettingsScreen(
                                uiState = uiState,
                                onToggleCompactCards = vm::setCompactWatchCards,
                                onToggleHaptics = vm::setHapticsEnabled,
                                onToggleDynamicColor = vm::setUseDynamicColor,
                                onSelectThemeMode = vm::setThemeMode,
                                onChangeDefaultPriority = vm::setDefaultPriority,
                                onChangeDefaultReminderMinutes = vm::setDefaultReminderMinutes,
                                onSchedulePeriodicSync = vm::schedulePeriodicSync,
                                onCancelPeriodicSync = vm::cancelPeriodicSync,
                                onOpenExactAlarmSettings = vm::openExactAlarmSettings,
                                onClearStatusMessage = vm::clearStatusMessage,
                                onDismissError = vm::clearErrorMessage,
                            )
                        }
                    }
                }
            }
        }
    }
}

private class WearDoWatchViewModelFactory(
    private val container: WearDoWatchContainer,
    private val appContext: android.content.Context,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return when (modelClass) {
            WatchTaskListViewModel::class.java -> WatchTaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.widgetRefresher,
                syncStatusTracker = container.syncStatusTracker,
                ioDispatcher = container.ioDispatcher,
                onTaskCompleted = { taskId ->
                    WatchReminderNotificationPoster.cancelNotificationForTask(appContext, taskId)
                },
            ) as T
            WatchTaskDetailViewModel::class.java -> WatchTaskDetailViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.widgetRefresher,
                ioDispatcher = container.ioDispatcher,
                syncStatusTracker = container.syncStatusTracker,
                onTaskCompleted = { taskId ->
                    WatchReminderNotificationPoster.cancelNotificationForTask(appContext, taskId)
                },
            ) as T
            WatchTaskEditorViewModel::class.java -> WatchTaskEditorViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.widgetRefresher,
                ioDispatcher = container.ioDispatcher,
                syncStatusTracker = container.syncStatusTracker,
                onTaskCompleted = { taskId ->
                    WatchReminderNotificationPoster.cancelNotificationForTask(appContext, taskId)
                },
            ) as T
            WatchSettingsViewModel::class.java -> WatchSettingsViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.widgetRefresher,
                syncStatusTracker = container.syncStatusTracker,
                ioDispatcher = container.ioDispatcher,
            ) as T
            else -> error("Unsupported ViewModel class: ${modelClass.name}")
        }
    }
}
