package org.aralozkaya.weardo.feature.ui.tasks

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.aralozkaya.weardo.feature.alerts.WatchReminderNotificationPoster
import org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
import org.aralozkaya.weardo.feature.di.InMemoryWatchSyncStatusTracker
import org.aralozkaya.weardo.feature.di.WatchSyncStatusSnapshot
import org.aralozkaya.weardo.feature.sync.WatchWidgetRefresher
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

enum class WatchQuickFilter {
    ALL,
    OPEN,
    DUE_TODAY,
    HIGH_PRIORITY,
}

data class WatchTaskListUiState(
    val allTasks: List<TodoTask> = emptyList(),
    val visibleTasks: List<TodoTask> = emptyList(),
    val subtaskCountsByParentUid: Map<String, Int> = emptyMap(),
    val quickFilter: WatchQuickFilter = WatchQuickFilter.OPEN,
    val sortOrder: TaskSortOrder = TaskSortOrder.DUE_DATE,
    val showCompletedTasks: Boolean = true,
    val compactWatchCards: Boolean = false,
    val hapticsEnabled: Boolean = true,
    val syncConfig: SyncConfig = SyncConfig(),
    val isSyncing: Boolean = false,
    val lastSyncedAt: Instant? = null,
    val isPeriodicScheduled: Boolean = false,
    val pendingMutationCount: Int = 0,
    val conflictCount: Int = 0,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val needsCompanionSetup: Boolean = true,
)

class WatchTaskListViewModel(
    private val taskRepository: TaskRepository,
    private val settingsRepository: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    private val reminderScheduler: WatchReminderSchedulerContract,
    private val widgetRefresher: WatchWidgetRefresher,
    private val syncStatusTracker: InMemoryWatchSyncStatusTracker,
    private val ioDispatcher: CoroutineDispatcher,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    private val nowProvider: () -> Instant = { Instant.now() },
    private val onTaskCompleted: (String) -> Unit = {},
) : ViewModel() {

    private val quickFilterFlow = MutableStateFlow(WatchQuickFilter.OPEN)
    private val isSyncingFlow = MutableStateFlow(false)
    private val statusMessageFlow = MutableStateFlow<String?>(null)
    private val errorMessageFlow = MutableStateFlow<String?>(null)
    private val syncLock = Any()
    private var syncActive = false
    private var syncToken = 0L
    private var pendingManualSyncTrigger: SyncTrigger? = null
    private val mutationMutex = Mutex()

    private data class RepoData(
        val tasks: List<TodoTask> = emptyList(),
        val appSettings: AppSettings = AppSettings(),
        val syncConfig: SyncConfig = SyncConfig(),
    )

    private val repoDataFlow = combine(
        taskRepository.observeTasks(TaskFilter(includeCompleted = true)),
        settingsRepository.observeAppSettings(),
        settingsRepository.observeSyncConfig(),
    ) { tasks, appSettings, syncConfig ->
        RepoData(tasks, appSettings, syncConfig)
    }.onStart { emit(RepoData()) }

    val uiState: StateFlow<WatchTaskListUiState> = combine(
        repoDataFlow,
        syncStatusTracker.status,
        combine(quickFilterFlow, isSyncingFlow) { q, s -> q to s },
        combine(statusMessageFlow, errorMessageFlow) { m, e -> m to e },
    ) { repo, syncStatus, (quickFilter, isSyncing), (statusMessage, errorMessage) ->
        val includeCompleted = when (quickFilter) {
            WatchQuickFilter.ALL -> true
            else -> false
        }
        val baseFiltered = PriorityStatusUtils.filterAndSort(
            tasks = repo.tasks,
            filter = TaskFilter(
                includeCompleted = includeCompleted,
                sortOrder = repo.appSettings.sortOrder,
            ),
        )
        val now = nowProvider()
        val finalVisible = when (quickFilter) {
            WatchQuickFilter.ALL -> baseFiltered
            WatchQuickFilter.OPEN -> baseFiltered.filter { !PriorityStatusUtils.isDone(it.status) }
            WatchQuickFilter.DUE_TODAY -> baseFiltered.filter { DateTimeUtils.isDueToday(it, now, zoneId) }
            WatchQuickFilter.HIGH_PRIORITY -> baseFiltered.filter { ReminderTriggerCalculator.isHighPriority(it) }
        }
        val subtaskCounts = repo.tasks
            .mapNotNull { it.parentUid?.takeIf { p -> p.isNotBlank() } }
            .groupingBy { it }
            .eachCount()

        val needsSetup = when (repo.syncConfig.mode) {
            SyncMode.LOCAL_ONLY -> repo.syncConfig.serverUrl.isBlank()
            SyncMode.DIRECT_CALDAV -> repo.syncConfig.serverUrl.isBlank()
            SyncMode.COMPANION_RELAY,
            SyncMode.DAVX5_RELAY,
            SyncMode.DAVX5_PROVIDER -> false
        }

        WatchTaskListUiState(
            allTasks = repo.tasks,
            visibleTasks = finalVisible,
            subtaskCountsByParentUid = subtaskCounts,
            quickFilter = quickFilter,
            sortOrder = repo.appSettings.sortOrder,
            showCompletedTasks = repo.appSettings.showCompletedTasks,
            compactWatchCards = repo.appSettings.compactWatchCards,
            hapticsEnabled = repo.appSettings.hapticsEnabled,
            syncConfig = repo.syncConfig,
            isSyncing = isSyncing,
            lastSyncedAt = syncStatus.lastSyncedAt,
            isPeriodicScheduled = syncStatus.isPeriodicScheduled,
            pendingMutationCount = repo.tasks.count {
                it.syncState == SyncState.PENDING_CREATE ||
                    it.syncState == SyncState.PENDING_UPDATE ||
                    it.syncState == SyncState.PENDING_DELETE
            },
            conflictCount = repo.tasks.count { it.syncState == SyncState.CONFLICT },
            statusMessage = statusMessage ?: syncStatus.lastSyncMessage,
            errorMessage = errorMessage,
            needsCompanionSetup = needsSetup,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = run {
            val initialSyncStatus = syncStatusTracker.status.value
            WatchTaskListUiState(
                isSyncing = isSyncingFlow.value,
                lastSyncedAt = initialSyncStatus.lastSyncedAt,
                isPeriodicScheduled = initialSyncStatus.isPeriodicScheduled,
                statusMessage = statusMessageFlow.value ?: initialSyncStatus.lastSyncMessage,
                errorMessage = errorMessageFlow.value,
            )
        },
    )

    fun setQuickFilter(filter: WatchQuickFilter) {
        quickFilterFlow.value = filter
    }

    fun togglePendingFilter() {
        quickFilterFlow.value = if (quickFilterFlow.value == WatchQuickFilter.OPEN) {
            WatchQuickFilter.ALL
        } else {
            WatchQuickFilter.OPEN
        }
    }

    fun toggleComplete(taskId: String) {
        viewModelScope.launch(ioDispatcher) {
            try {
                mutationMutex.withLock {
                    val updated = taskRepository.toggleComplete(taskId) ?: return@withLock
                    statusMessageFlow.value = null
                    if (PriorityStatusUtils.isDone(updated.status)) {
                        reminderScheduler.cancelTaskReminders(updated.id)
                        onTaskCompleted(updated.id)
                    } else {
                        reminderScheduler.scheduleTaskReminders(updated)
                    }
                    widgetRefresher.refreshAll()
                    val config = settingsRepository.getSyncConfig()
                    if (config.mode != SyncMode.LOCAL_ONLY) {
                        val preSeq = syncStatusTracker.status.value.updateSeq
                        try {
                            syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            val err = t.message ?: "Sync failed"
                            statusMessageFlow.value = err
                            errorMessageFlow.value = err
                        }
                        if (syncStatusTracker.status.value.updateSeq == preSeq) {
                            widgetRefresher.refreshAll()
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val err = t.message ?: "Failed updating task"
                statusMessageFlow.value = err
                errorMessageFlow.value = err
            }
        }
    }

    fun deleteTask(taskId: String) {
        viewModelScope.launch(ioDispatcher) {
            try {
                mutationMutex.withLock {
                    reminderScheduler.cancelTaskReminders(taskId)
                    onTaskCompleted(taskId)
                    taskRepository.deleteLocalTask(taskId)
                    statusMessageFlow.value = null
                    widgetRefresher.refreshAll()
                    val config = settingsRepository.getSyncConfig()
                    if (config.mode != SyncMode.LOCAL_ONLY) {
                        val preSeq = syncStatusTracker.status.value.updateSeq
                        try {
                            syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            val err = t.message ?: "Sync failed"
                            statusMessageFlow.value = err
                            errorMessageFlow.value = err
                        }
                        if (syncStatusTracker.status.value.updateSeq == preSeq) {
                            widgetRefresher.refreshAll()
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val err = t.message ?: "Failed deleting task"
                statusMessageFlow.value = err
                errorMessageFlow.value = err
            }
        }
    }

    fun quickAdd(summary: String): Boolean {
        val trimmed = summary.trim()
        if (trimmed.isEmpty()) {
            val err = "Summary must not be blank."
            statusMessageFlow.value = err
            errorMessageFlow.value = err
            return false
        }
        viewModelScope.launch(ioDispatcher) {
            try {
                val settings = settingsRepository.getAppSettings()
                val config = settingsRepository.getSyncConfig()
                val id = UUID.randomUUID().toString()
                val collectionId = config.selectedCollectionUrls.firstOrNull() ?: "local"
                val created = TodoTask(
                    id = id,
                    uid = UUID.randomUUID().toString(),
                    collectionId = collectionId,
                    summary = trimmed,
                    priority = settings.defaultPriority,
                    syncState = SyncState.PENDING_CREATE,
                    updatedAt = nowProvider(),
                )
                val saved = taskRepository.upsertLocalTask(created)
                statusMessageFlow.value = null
                reminderScheduler.scheduleTaskReminders(saved)
                widgetRefresher.refreshAll()
                if (config.mode != SyncMode.LOCAL_ONLY) {
                    val preSeq = syncStatusTracker.status.value.updateSeq
                    try {
                        syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val err = t.message ?: "Sync failed"
                        statusMessageFlow.value = err
                        errorMessageFlow.value = err
                    }
                    if (syncStatusTracker.status.value.updateSeq == preSeq) {
                        widgetRefresher.refreshAll()
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val err = t.message ?: "Failed adding task"
                statusMessageFlow.value = err
                errorMessageFlow.value = err
            }
        }
        return true
    }

    fun syncNow(trigger: SyncTrigger = SyncTrigger.MANUAL_PULL_TO_REFRESH) {
        val activeToken = synchronized(syncLock) {
            if (syncActive) {
                if (trigger == SyncTrigger.MANUAL_PULL_TO_REFRESH) {
                    pendingManualSyncTrigger = trigger
                }
                return
            }
            syncActive = true
            isSyncingFlow.value = true
            ++syncToken
        }
        var launched = false
        try {
            val job = viewModelScope.launch(ioDispatcher) {
                var currentTrigger: SyncTrigger? = trigger
                var completedNormally = false
                try {
                    while (currentTrigger != null) {
                        statusMessageFlow.value = null
                        val config = settingsRepository.getSyncConfig()
                        if (config.mode == SyncMode.LOCAL_ONLY && config.serverUrl.isBlank()) {
                            val msg = "Sync not configured. Set up DAVx5 or CalDAV in WearDoCompanion."
                            statusMessageFlow.value = msg
                            syncStatusTracker.recordSyncResult(msg, nowProvider())
                        } else {
                            val preSeq = syncStatusTracker.status.value.updateSeq
                            when (val outcome = syncCoordinator.syncNow(currentTrigger)) {
                                is SyncOutcome.Success -> {
                                    val msg = "Synced: ${outcome.pulledTasks} pulled, ${outcome.pushedMutations} pushed"
                                    val hookHandled = syncStatusTracker.status.value.updateSeq != preSeq
                                    if (!hookHandled) {
                                        val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                                        reminderScheduler.syncSchedules(allTasks)
                                        widgetRefresher.refreshAll()
                                        syncStatusTracker.recordSyncResult(msg, nowProvider())
                                    }
                                    statusMessageFlow.value = msg
                                }
                                is SyncOutcome.PartialConflict -> {
                                    val hookHandled = syncStatusTracker.status.value.updateSeq != preSeq
                                    if (!hookHandled) {
                                        val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                                        reminderScheduler.syncSchedules(allTasks)
                                        widgetRefresher.refreshAll()
                                        syncStatusTracker.recordSyncResult(outcome.message, nowProvider())
                                    }
                                    statusMessageFlow.value = outcome.message
                                }
                                is SyncOutcome.Failure -> {
                                    statusMessageFlow.value = outcome.reason
                                    errorMessageFlow.value = outcome.reason
                                }
                            }
                        }
                        currentTrigger = synchronized(syncLock) {
                            val next = pendingManualSyncTrigger
                            pendingManualSyncTrigger = null
                            if (next == null) {
                                if (syncToken == activeToken) {
                                    syncActive = false
                                    isSyncingFlow.value = false
                                }
                                completedNormally = true
                            }
                            next
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    val err = t.message ?: "Sync failed"
                    statusMessageFlow.value = err
                    errorMessageFlow.value = err
                } finally {
                    if (!completedNormally) {
                        synchronized(syncLock) {
                            if (syncToken == activeToken) {
                                pendingManualSyncTrigger = null
                                syncActive = false
                                isSyncingFlow.value = false
                            }
                        }
                    }
                }
            }
            launched = true
            if (job.isCancelled) {
                synchronized(syncLock) {
                    if (syncToken == activeToken && syncActive) {
                        pendingManualSyncTrigger = null
                        syncActive = false
                        isSyncingFlow.value = false
                    }
                }
            }
            job.invokeOnCompletion {
                synchronized(syncLock) {
                    if (syncToken == activeToken && syncActive) {
                        pendingManualSyncTrigger = null
                        syncActive = false
                        isSyncingFlow.value = false
                    }
                }
            }
        } finally {
            if (!launched) {
                synchronized(syncLock) {
                    if (syncToken == activeToken) {
                        pendingManualSyncTrigger = null
                        syncActive = false
                        isSyncingFlow.value = false
                    }
                }
            }
        }
    }

    fun clearStatusMessage() {
        statusMessageFlow.value = null
    }

    fun clearErrorMessage() {
        val currentError = errorMessageFlow.value
        if (currentError != null && statusMessageFlow.value == currentError) {
            statusMessageFlow.value = null
        }
        errorMessageFlow.value = null
    }
}
