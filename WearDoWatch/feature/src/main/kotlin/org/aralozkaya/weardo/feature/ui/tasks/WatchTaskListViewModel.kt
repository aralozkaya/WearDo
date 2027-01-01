package org.aralozkaya.weardo.feature.ui.tasks

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
import org.aralozkaya.weardo.feature.di.InMemoryWatchSyncStatusTracker
import org.aralozkaya.weardo.feature.sync.WatchWidgetRefresher
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.WidgetTaskFilter
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

enum class WatchQuickFilter {
    ALL,
    OPEN,
    DUE_TODAY,
    HIGH_PRIORITY,
}

@Immutable
data class WatchTaskRowUi(
    val id: String,
    val summary: String,
    val isDone: Boolean,
    val metaText: String? = null,
)

data class WatchTaskListUiState(
    val visibleRows: List<WatchTaskRowUi> = emptyList(),
    val quickFilter: WatchQuickFilter = WatchQuickFilter.OPEN,
    val sortOrder: TaskSortOrder = TaskSortOrder.DUE_DATE,
    val showCompletedTasks: Boolean = true,
    val compactWatchCards: Boolean = false,
    val hapticsEnabled: Boolean = true,
    val syncConfig: SyncConfig = SyncConfig(),
    val isLoading: Boolean = true,
    val isSyncing: Boolean = false,
    val lastSyncedAt: Instant? = null,
    val isPeriodicScheduled: Boolean = false,
    val pendingMutationCount: Int = 0,
    val conflictCount: Int = 0,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val needsCompanionSetup: Boolean = false,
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

    private val listPrefsCommands = Channel<(AppSettings) -> AppSettings>(Channel.UNLIMITED)
    private val isSyncingFlow = MutableStateFlow(false)
    private val statusMessageFlow = MutableStateFlow<String?>(null)
    private val errorMessageFlow = MutableStateFlow<String?>(null)
    private val dateRefreshTrigger = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val syncLock = Any()
    private var syncActive = false
    private var syncToken = 0L
    private var pendingManualSyncTrigger: SyncTrigger? = null
    private val mutationMutex = Mutex()

    init {
        viewModelScope.launch(ioDispatcher) {
            for (change in listPrefsCommands) {
                try {
                    settingsRepository.updateAppSettings(change)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errorMessageFlow.value = "Could not save task list preferences."
                }
            }
        }
    }

    private val currentDateFlow: Flow<LocalDate> = channelFlow {
        val refreshSignals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val collector = launch {
            dateRefreshTrigger.collect { refreshSignals.tryEmit(Unit) }
        }
        try {
            while (true) {
                val now = nowProvider()
                val currentDate = now.atZone(zoneId).toLocalDate()
                send(currentDate)
                val nextMidnight = currentDate.plusDays(1).atStartOfDay(zoneId).toInstant()
                val delayMs = Duration.between(now, nextMidnight).toMillis().coerceAtLeast(1_000L)
                withTimeoutOrNull(delayMs) {
                    refreshSignals.first()
                }
            }
        } finally {
            collector.cancel()
        }
    }.distinctUntilChanged()

    fun refreshCurrentDate() {
        dateRefreshTrigger.tryEmit(Unit)
    }

    private data class ListUiPrefs(
        val sortOrder: TaskSortOrder = TaskSortOrder.DUE_DATE,
        val quickFilter: WatchQuickFilter = WatchQuickFilter.OPEN,
        val showCompletedTasks: Boolean = true,
        val compactWatchCards: Boolean = false,
        val hapticsEnabled: Boolean = true,
    )

    private data class ProcessedTaskList(
        val visibleRows: List<WatchTaskRowUi>,
        val quickFilter: WatchQuickFilter,
        val pendingMutationCount: Int,
        val conflictCount: Int,
    )

    private data class RepoMeta(
        val prefs: ListUiPrefs,
        val syncConfig: SyncConfig,
        val needsCompanionSetup: Boolean,
    )

    private val listPrefsFlow: Flow<ListUiPrefs> = settingsRepository.observeAppSettings()
        .map { settings ->
            ListUiPrefs(
                sortOrder = settings.sortOrder,
                quickFilter = settings.listFilter?.let { WatchQuickFilter.valueOf(it.name) } ?: WatchQuickFilter.OPEN,
                showCompletedTasks = settings.showCompletedTasks,
                compactWatchCards = settings.compactWatchCards,
                hapticsEnabled = settings.hapticsEnabled,
            )
        }
        .distinctUntilChanged()

    // Decoupled from syncStatusTracker.status so sync ticks never re-sort or re-group tasks.
    private val processedTasksFlow: Flow<ProcessedTaskList?> = combine(
        taskRepository.observeTasks(TaskFilter(includeCompleted = true)),
        listPrefsFlow.map { it.sortOrder to it.quickFilter }.distinctUntilChanged(),
        currentDateFlow,
    ) { tasks, (sortOrder, quickFilter), currentDate ->
        val includeCompleted = quickFilter == WatchQuickFilter.ALL
        val baseFiltered = PriorityStatusUtils.filterAndSort(
            tasks = tasks,
            filter = TaskFilter(
                includeCompleted = includeCompleted,
                sortOrder = sortOrder,
            ),
        )
        val now = currentDate.atStartOfDay(zoneId).toInstant()
        val finalVisible = when (quickFilter) {
            WatchQuickFilter.ALL -> baseFiltered
            WatchQuickFilter.OPEN -> baseFiltered.filter { !PriorityStatusUtils.isDone(it.status) }
            WatchQuickFilter.DUE_TODAY -> baseFiltered.filter { DateTimeUtils.isDueToday(it, now, zoneId) }
            WatchQuickFilter.HIGH_PRIORITY -> baseFiltered.filter { ReminderTriggerCalculator.isHighPriority(it) }
        }
        val subtaskCounts = tasks
            .mapNotNull { it.parentUid?.takeIf { p -> p.isNotBlank() } }
            .groupingBy { it }
            .eachCount()

        val rows = finalVisible.map { task ->
            val isDone = PriorityStatusUtils.isDone(task.status)
            val subtaskCount = subtaskCounts[task.uid] ?: 0
            val metaParts = buildList {
                if (task.priority > 0) add("P${task.priority}")
                task.due?.let { add(DateTimeUtils.formatDisplayDate(it, zoneId)) }
                if (task.percentComplete in 1..99) add("${task.percentComplete}%")
                if (subtaskCount > 0) add("$subtaskCount sub")
            }
            WatchTaskRowUi(
                id = task.id,
                summary = task.summary,
                isDone = isDone,
                metaText = metaParts.takeIf { it.isNotEmpty() }?.joinToString(" · "),
            )
        }
        ProcessedTaskList(
            visibleRows = rows,
            quickFilter = quickFilter,
            pendingMutationCount = tasks.count {
                it.syncState == SyncState.PENDING_CREATE ||
                    it.syncState == SyncState.PENDING_UPDATE ||
                    it.syncState == SyncState.PENDING_DELETE
            },
            conflictCount = tasks.count { it.syncState == SyncState.CONFLICT },
        )
    }
        .distinctUntilChanged()
        .flowOn(ioDispatcher)
        .map<ProcessedTaskList, ProcessedTaskList?> { it }
        .onStart { emit(null) }

    private val repoMetaFlow: Flow<RepoMeta?> = combine(
        listPrefsFlow,
        settingsRepository.observeSyncConfig().distinctUntilChanged(),
    ) { prefs, syncConfig ->
        val needsSetup = when (syncConfig.mode) {
            SyncMode.LOCAL_ONLY -> syncConfig.serverUrl.isBlank()
            SyncMode.DIRECT_CALDAV -> syncConfig.serverUrl.isBlank()
            SyncMode.COMPANION_RELAY,
            SyncMode.DAVX5_RELAY,
            SyncMode.DAVX5_PROVIDER -> false
        }
        RepoMeta(
            prefs = prefs,
            syncConfig = syncConfig,
            needsCompanionSetup = needsSetup,
        )
    }
        .distinctUntilChanged()
        .flowOn(ioDispatcher)
        .map<RepoMeta, RepoMeta?> { it }
        .onStart { emit(null) }

    val uiState: StateFlow<WatchTaskListUiState> = combine(
        processedTasksFlow,
        repoMetaFlow,
        syncStatusTracker.status,
        isSyncingFlow,
        combine(statusMessageFlow, errorMessageFlow) { m, e -> m to e },
    ) { processed, meta, syncStatus, isSyncing, (statusMessage, errorMessage) ->
        val activeError = errorMessage ?: syncStatus.lastErrorMessage
        WatchTaskListUiState(
            visibleRows = processed?.visibleRows ?: emptyList(),
            quickFilter = processed?.quickFilter ?: meta?.prefs?.quickFilter ?: WatchQuickFilter.OPEN,
            sortOrder = meta?.prefs?.sortOrder ?: TaskSortOrder.DUE_DATE,
            showCompletedTasks = meta?.prefs?.showCompletedTasks ?: true,
            compactWatchCards = meta?.prefs?.compactWatchCards ?: false,
            hapticsEnabled = meta?.prefs?.hapticsEnabled ?: true,
            syncConfig = meta?.syncConfig ?: SyncConfig(),
            isLoading = processed == null || meta == null,
            isSyncing = isSyncing,
            lastSyncedAt = syncStatus.lastSyncedAt,
            isPeriodicScheduled = syncStatus.isPeriodicScheduled,
            pendingMutationCount = processed?.pendingMutationCount ?: 0,
            conflictCount = processed?.conflictCount ?: 0,
            statusMessage = statusMessage ?: syncStatus.lastSyncMessage,
            errorMessage = activeError,
            needsCompanionSetup = meta?.needsCompanionSetup ?: false,
        )
    }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = run {
                val initialSyncStatus = syncStatusTracker.status.value
                WatchTaskListUiState(
                    isLoading = true,
                    isSyncing = isSyncingFlow.value,
                    lastSyncedAt = initialSyncStatus.lastSyncedAt,
                    isPeriodicScheduled = initialSyncStatus.isPeriodicScheduled,
                    statusMessage = statusMessageFlow.value ?: initialSyncStatus.lastSyncMessage,
                    errorMessage = errorMessageFlow.value ?: initialSyncStatus.lastErrorMessage,
                    needsCompanionSetup = false,
                )
            },
        )

    fun setQuickFilter(filter: WatchQuickFilter) {
        updateListPrefs { it.copy(listFilter = WidgetTaskFilter.valueOf(filter.name)) }
    }

    fun setSortOrder(order: TaskSortOrder) {
        updateListPrefs { it.copy(sortOrder = order) }
    }

    fun togglePendingFilter() {
        updateListPrefs {
            it.copy(listFilter = if ((it.listFilter ?: WidgetTaskFilter.OPEN) == WidgetTaskFilter.OPEN) {
                WidgetTaskFilter.ALL
            } else WidgetTaskFilter.OPEN)
        }
    }

    private fun updateListPrefs(change: (AppSettings) -> AppSettings) {
        listPrefsCommands.trySend(change)
    }

    private suspend fun runMutationSync() {
        val preSeq = syncStatusTracker.status.value.updateSeq
        try {
            when (val outcome = syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)) {
                is SyncOutcome.Failure -> {
                    val err = ErrorMessageFormatter.normalizeUserError(outcome.reason, "Sync failed.")
                    if (syncStatusTracker.status.value.updateSeq == preSeq) {
                        syncStatusTracker.recordSyncError(err)
                    }
                }
                is SyncOutcome.PartialConflict -> {
                    val msg = ErrorMessageFormatter.normalizeUserError(
                        outcome.message,
                        "Sync conflict detected.",
                    )
                    if (syncStatusTracker.status.value.updateSeq == preSeq) {
                        syncStatusTracker.recordSyncResult(msg, nowProvider())
                    }
                }
                is SyncOutcome.Success -> {
                    errorMessageFlow.value = null
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            val err = ErrorMessageFormatter.fromThrowable(t, "Sync failed.")
            syncStatusTracker.recordSyncError(err)
        }
        if (syncStatusTracker.status.value.updateSeq == preSeq) {
            widgetRefresher.refreshAll()
        }
    }

    fun toggleComplete(taskId: String) {
        viewModelScope.launch(ioDispatcher) {
            try {
                val shouldSync = mutationMutex.withLock {
                    val updated = taskRepository.toggleComplete(taskId) ?: return@withLock false
                    statusMessageFlow.value = null
                    if (PriorityStatusUtils.isDone(updated.status)) {
                        reminderScheduler.cancelTaskReminders(updated.id)
                        onTaskCompleted(updated.id)
                    } else {
                        reminderScheduler.scheduleTaskReminders(updated)
                    }
                    widgetRefresher.refreshAll()
                    settingsRepository.getSyncConfig().mode != SyncMode.LOCAL_ONLY
                }
                if (shouldSync) {
                    runMutationSync()
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val err = ErrorMessageFormatter.fromThrowable(t, "Failed updating task.")
                statusMessageFlow.value = err
                errorMessageFlow.value = err
            }
        }
    }

    fun deleteTask(taskId: String) {
        viewModelScope.launch(ioDispatcher) {
            try {
                val shouldSync = mutationMutex.withLock {
                    taskRepository.deleteLocalTask(taskId)
                    reminderScheduler.cancelTaskReminders(taskId)
                    onTaskCompleted(taskId)
                    statusMessageFlow.value = null
                    widgetRefresher.refreshAll()
                    settingsRepository.getSyncConfig().mode != SyncMode.LOCAL_ONLY
                }
                if (shouldSync) {
                    runMutationSync()
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val err = ErrorMessageFormatter.fromThrowable(t, "Failed deleting task.")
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
                    runMutationSync()
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val err = ErrorMessageFormatter.fromThrowable(t, "Failed adding task.")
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
                                        reminderScheduler.syncSchedulesFromSource {
                                            taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                                        }
                                        widgetRefresher.refreshAll()
                                        syncStatusTracker.recordSyncResult(msg, nowProvider())
                                    }
                                    errorMessageFlow.value = null
                                    statusMessageFlow.value = msg
                                }
                                is SyncOutcome.PartialConflict -> {
                                    val msg = ErrorMessageFormatter.normalizeUserError(
                                        outcome.message,
                                        "Sync conflict detected.",
                                    )
                                    val hookHandled = syncStatusTracker.status.value.updateSeq != preSeq
                                    if (!hookHandled) {
                                        reminderScheduler.syncSchedulesFromSource {
                                            taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                                        }
                                        widgetRefresher.refreshAll()
                                        syncStatusTracker.recordSyncResult(msg, nowProvider())
                                    }
                                    statusMessageFlow.value = msg
                                }
                                is SyncOutcome.Failure -> {
                                    val err = ErrorMessageFormatter.normalizeUserError(outcome.reason, "Sync failed.")
                                    if (syncStatusTracker.status.value.updateSeq == preSeq) {
                                        syncStatusTracker.recordSyncError(err)
                                    }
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
                    val err = ErrorMessageFormatter.fromThrowable(t, "Sync failed.")
                    syncStatusTracker.recordSyncError(err)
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
        val currentLocal = errorMessageFlow.value
        val currentTracker = syncStatusTracker.status.value.lastErrorMessage
        val activeError = currentLocal ?: currentTracker
        if (activeError != null && statusMessageFlow.value == activeError) {
            statusMessageFlow.value = null
        }
        errorMessageFlow.value = null
        syncStatusTracker.clearSyncError()
    }
}
