package org.aralozkaya.weardocompanion.feature.ui.tasks

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskAction
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.WidgetTaskFilter
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardo.shared.sync.DmfsAvailability
import org.aralozkaya.weardo.shared.sync.DmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler
import org.aralozkaya.weardocompanion.feature.di.PhoneSyncStatusTracker
import org.aralozkaya.weardocompanion.feature.di.PhoneSyncStatusTrackerRegistry
import org.aralozkaya.weardocompanion.feature.ics.IcsExportResult
import org.aralozkaya.weardocompanion.feature.ics.IcsFileService
import org.aralozkaya.weardocompanion.feature.ics.IcsImportResult
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallCoordinator
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallState
import java.time.Instant
import java.time.ZoneId

enum class QuickTaskFilter {
    ALL,
    OPEN,
    DUE_TODAY,
    HIGH_PRIORITY,
}

data class StatusMessageEvent(
    val id: Long,
    val message: String,
    val isError: Boolean = false,
)

data class TaskListUiState(
    val allTasks: List<TodoTask> = emptyList(),
    val visibleTasks: List<TodoTask> = emptyList(),
    val subtaskCountsByParentUid: Map<String, Int> = emptyMap(),
    val quickFilter: QuickTaskFilter = QuickTaskFilter.ALL,
    val searchQuery: String = "",
    val selectedCategory: String? = null,
    val availableCategories: List<String> = emptyList(),
    val sortOrder: TaskSortOrder = TaskSortOrder.DUE_DATE,
    val showCompletedTasks: Boolean = true,
    val syncMode: SyncMode = SyncMode.LOCAL_ONLY,
    val isSyncing: Boolean = false,
    val pendingMutationCount: Int = 0,
    val conflictCount: Int = 0,
    val statusMessage: String? = null,
    val statusMessageEvent: StatusMessageEvent? = null,
    val watchInstallState: WatchInstallState = WatchInstallState.Idle,
    val hapticsEnabled: Boolean = true,
    val dmfsAvailability: DmfsAvailability? = null,
    val dmfsTaskListCount: Int = 0,
    val isPushingToWatch: Boolean = false,
)

class TaskListViewModel(
    private val taskRepository: TaskRepository,
    private val settingsRepository: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    private val icsFileService: IcsFileService,
    private val reminderScheduler: ReminderScheduler,
    private val watchInstallCoordinator: WatchInstallCoordinator,
    private val ioDispatcher: CoroutineDispatcher,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    private val nowProvider: () -> Instant = { Instant.now() },
    private val dmfsTasksBridge: DmfsTasksBridge? = null,
    private val wearDataLayerClient: WearDataLayerClient? = null,
    private val syncStatusTracker: PhoneSyncStatusTracker = PhoneSyncStatusTrackerRegistry.forCoordinator(syncCoordinator),
) : ViewModel() {

    private val searchQueryFlow = MutableStateFlow("")
    private val isSyncingFlow = MutableStateFlow(false)
    private val statusEventFlow = syncStatusTracker.latestEvent.map { event ->
        event?.let { StatusMessageEvent(id = it.id, message = it.message, isError = it.isError) }
    }
    private val dmfsStatusFlow = MutableStateFlow<Pair<DmfsAvailability?, Int>>(null to 0)
    private val isPushingToWatchFlow = MutableStateFlow(false)
    private val syncLock = Any()
    private var syncActive = false
    private var syncToken = 0L
    private var pendingManualSyncTrigger: SyncTrigger? = null
    private val pendingConflictActions = ArrayDeque<PendingConflictAction>()
    private val mutationMutex = Mutex()

    private sealed interface PendingConflictAction {
        val task: TodoTask
        data class Retry(override val task: TodoTask) : PendingConflictAction
        data class AcceptServer(override val task: TodoTask) : PendingConflictAction
    }

    private sealed interface QueuedSyncWork {
        data class Sync(val trigger: SyncTrigger) : QueuedSyncWork
        data class RetryConflict(val task: TodoTask) : QueuedSyncWork
        data class AcceptServerConflict(val task: TodoTask) : QueuedSyncWork
    }

    private data class FilterParams(
        val searchQuery: String,
        val isSyncing: Boolean,
        val statusEvent: StatusMessageEvent?,
    )

    private val filterParamsFlow = combine(
        searchQueryFlow, isSyncingFlow, statusEventFlow,
    ) { search, syncing, event -> FilterParams(search, syncing, event) }

    private data class RepoSnapshot(
        val tasks: List<TodoTask>,
        val appSettings: AppSettings,
        val syncConfig: SyncConfig,
        val watchInstallState: WatchInstallState,
    )

    private val repoSnapshotFlow = combine(
        taskRepository.observeTasks(TaskFilter(includeCompleted = true)),
        settingsRepository.observeAppSettings(),
        settingsRepository.observeSyncConfig(),
        watchInstallCoordinator.state,
    ) { tasks, appSettings, syncConfig, watchState ->
        RepoSnapshot(
            tasks = tasks,
            appSettings = appSettings,
            syncConfig = syncConfig,
            watchInstallState = watchState,
        )
    }

    val uiState: StateFlow<TaskListUiState> = combine(
        repoSnapshotFlow,
        filterParamsFlow,
        dmfsStatusFlow,
        isPushingToWatchFlow,
    ) { snapshot, params, dmfsStatus, isPushingToWatch ->
        val effectiveSortOrder = snapshot.appSettings.sortOrder
        val quickFilter = snapshot.appSettings.listFilter?.let { QuickTaskFilter.valueOf(it.name) } ?: QuickTaskFilter.ALL
        val includeCompleted = when (quickFilter) {
            QuickTaskFilter.OPEN -> false
            else -> snapshot.appSettings.showCompletedTasks
        }
        val categories = snapshot.tasks
            .flatMap { it.categories }
            .distinct()
            .sortedBy { it.lowercase() }
        val effectiveSelectedCategory = snapshot.appSettings.listCategory?.takeIf { selected ->
            categories.any { it.equals(selected, ignoreCase = true) }
        }
        val baseFiltered = PriorityStatusUtils.filterAndSort(
            tasks = snapshot.tasks,
            filter = TaskFilter(
                includeCompleted = includeCompleted,
                category = effectiveSelectedCategory,
                searchQuery = params.searchQuery,
                sortOrder = effectiveSortOrder,
            ),
        )
        val now = nowProvider()
        val finalVisible = when (quickFilter) {
            QuickTaskFilter.ALL -> baseFiltered
            QuickTaskFilter.OPEN -> baseFiltered.filter { !PriorityStatusUtils.isDone(it.status) }
            QuickTaskFilter.DUE_TODAY -> baseFiltered.filter { DateTimeUtils.isDueToday(it, now, zoneId) }
            QuickTaskFilter.HIGH_PRIORITY -> baseFiltered.filter { ReminderTriggerCalculator.isHighPriority(it) }
        }
        val subtaskCounts = snapshot.tasks
            .mapNotNull { it.parentUid?.takeIf { p -> p.isNotBlank() } }
            .groupingBy { it }
            .eachCount()

        TaskListUiState(
            allTasks = snapshot.tasks,
            visibleTasks = finalVisible,
            subtaskCountsByParentUid = subtaskCounts,
            quickFilter = quickFilter,
            searchQuery = params.searchQuery,
            selectedCategory = effectiveSelectedCategory,
            availableCategories = categories,
            sortOrder = effectiveSortOrder,
            showCompletedTasks = snapshot.appSettings.showCompletedTasks,
            syncMode = snapshot.syncConfig.mode,
            isSyncing = params.isSyncing,
            pendingMutationCount = snapshot.tasks.count {
                it.syncState == SyncState.PENDING_CREATE ||
                    it.syncState == SyncState.PENDING_UPDATE ||
                    it.syncState == SyncState.PENDING_DELETE
            },
            conflictCount = snapshot.tasks.count { it.syncState == SyncState.CONFLICT },
            statusMessage = params.statusEvent?.message,
            statusMessageEvent = params.statusEvent,
            watchInstallState = snapshot.watchInstallState,
            hapticsEnabled = snapshot.appSettings.hapticsEnabled,
            dmfsAvailability = dmfsStatus.first,
            dmfsTaskListCount = dmfsStatus.second,
            isPushingToWatch = isPushingToWatch,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TaskListUiState(
            isSyncing = isSyncingFlow.value,
            statusMessage = syncStatusTracker.latestEvent.value?.message,
            statusMessageEvent = syncStatusTracker.latestEvent.value?.let {
                StatusMessageEvent(id = it.id, message = it.message, isError = it.isError)
            },
            watchInstallState = watchInstallCoordinator.state.value,
        ),
    )

    fun setQuickFilter(filter: QuickTaskFilter) {
        updateListPrefs { it.copy(listFilter = WidgetTaskFilter.valueOf(filter.name)) }
    }

    fun setSearchQuery(query: String) {
        searchQueryFlow.value = query
    }

    fun selectCategory(category: String?) {
        updateListPrefs { it.copy(listCategory = category?.takeUnless { name -> name == it.listCategory }) }
    }

    fun setSortOrder(sortOrder: TaskSortOrder) {
        updateListPrefs { it.copy(sortOrder = sortOrder) }
    }

    private fun updateListPrefs(change: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            try {
                settingsRepository.updateAppSettings(change)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emitThrowableError(e, "Could not save task list preferences.")
            }
        }
    }

    private val _activeAction = MutableStateFlow<TaskAction?>(null)
    val activeAction: StateFlow<TaskAction?> = _activeAction

    fun applyAction(ids: Set<String>, action: TaskAction): kotlinx.coroutines.Deferred<Boolean>? {
        if (ids.isEmpty() || !_activeAction.compareAndSet(null, action)) return null
        return viewModelScope.async(ioDispatcher) {
            try {
                mutationMutex.withLock {
                    settingsRepository.withAccountScope {
                        val config = settingsRepository.getSyncConfig()
                        if (config.mode.isCompanionBridgeOnly()) return@withAccountScope false
                        taskRepository.applyTaskAction(ids, action)
                        scheduleRemindersAsync()
                        if (config.mode != SyncMode.LOCAL_ONLY) syncNow(SyncTrigger.LOCAL_MUTATION)
                        true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emitThrowableError(e, "Failed updating selected tasks.")
                false
            } finally {
                _activeAction.value = null
            }
        }
    }

    fun toggleComplete(taskId: String) {
        viewModelScope.launch(ioDispatcher) {
            try {
                mutationMutex.withLock {
                    val updated = taskRepository.toggleComplete(taskId)
                    if (updated != null) {
                        if (PriorityStatusUtils.isDone(updated.status)) {
                            reminderScheduler.cancelTaskReminders(updated.id)
                        } else {
                            reminderScheduler.scheduleTaskReminders(updated)
                        }
                        val config = settingsRepository.getSyncConfig()
                        if (config.mode != SyncMode.LOCAL_ONLY) {
                            try {
                                when (val outcome = syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)) {
                                    is SyncOutcome.Success -> Unit
                                    is SyncOutcome.PartialConflict -> {
                                        emitErrorMessage(
                                            rawMessage = outcome.message,
                                            fallback = "Sync completed with task conflicts.",
                                        )
                                        scheduleRemindersAsync()
                                    }
                                    is SyncOutcome.Failure -> {
                                        emitErrorMessage(
                                            rawMessage = outcome.reason,
                                            fallback = "Failed syncing task changes.",
                                        )
                                        scheduleRemindersAsync()
                                    }
                                }
                            } catch (t: Throwable) {
                                if (t is CancellationException) throw t
                                emitThrowableError(t, "Failed syncing task changes.")
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                emitThrowableError(t, "Failed updating task.")
            }
        }
    }

    private fun emitStatusMessage(message: String) {
        syncStatusTracker.recordStatus(message)
    }

    private fun emitErrorMessage(rawMessage: String?, fallback: String) {
        syncStatusTracker.recordError(rawMessage = rawMessage, fallback = fallback)
    }

    private fun emitThrowableError(throwable: Throwable, fallback: String) {
        syncStatusTracker.recordThrowable(throwable = throwable, fallback = fallback)
    }

    private fun scheduleRemindersAsync() {
        viewModelScope.launch(ioDispatcher) {
            try {
                mutationMutex.withLock {
                    if (settingsRepository.getSyncConfig().mode.isCompanionBridgeOnly()) {
                        reminderScheduler.syncSchedules(emptyList())
                    } else {
                        val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                        reminderScheduler.syncSchedules(allTasks)
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                emitThrowableError(t, "Failed updating reminders.")
            }
        }
    }

    fun syncNow(trigger: SyncTrigger = SyncTrigger.MANUAL_PULL_TO_REFRESH) {
        val activeToken = synchronized(syncLock) {
            if (syncActive) {
                if (trigger == SyncTrigger.MANUAL_PULL_TO_REFRESH) {
                    pendingManualSyncTrigger = trigger
                } else if (
                    trigger == SyncTrigger.LOCAL_MUTATION &&
                    pendingManualSyncTrigger != SyncTrigger.MANUAL_PULL_TO_REFRESH
                ) {
                    pendingManualSyncTrigger = trigger
                }
                return
            }
            syncActive = true
            isSyncingFlow.value = true
            ++syncToken
        }
        launchSyncWorker(QueuedSyncWork.Sync(trigger), activeToken)
    }

    fun retryConflictTask(task: TodoTask) {
        val activeToken = synchronized(syncLock) {
            if (syncActive) {
                enqueueConflictActionLocked(PendingConflictAction.Retry(task))
                return
            }
            syncActive = true
            isSyncingFlow.value = true
            ++syncToken
        }
        launchSyncWorker(QueuedSyncWork.RetryConflict(task), activeToken)
    }

    fun acceptServerConflictTask(task: TodoTask) {
        val activeToken = synchronized(syncLock) {
            if (syncActive) {
                enqueueConflictActionLocked(PendingConflictAction.AcceptServer(task))
                return
            }
            syncActive = true
            isSyncingFlow.value = true
            ++syncToken
        }
        launchSyncWorker(QueuedSyncWork.AcceptServerConflict(task), activeToken)
    }

    private fun enqueueConflictActionLocked(action: PendingConflictAction) {
        pendingConflictActions.removeAll { it.task.id == action.task.id }
        pendingConflictActions.addLast(action)
    }

    private fun launchSyncWorker(initialWork: QueuedSyncWork, activeToken: Long) {
        var launched = false
        try {
            val job = viewModelScope.launch(ioDispatcher) {
                var currentWork: QueuedSyncWork? = initialWork
                var completedNormally = false
                try {
                    while (currentWork != null) {
                        when (val work = currentWork) {
                            is QueuedSyncWork.Sync -> {
                                when (val outcome = syncCoordinator.syncNow(work.trigger)) {
                                    is SyncOutcome.Success -> {
                                        emitStatusMessage(
                                            "Synced ${outcome.syncedCollections} collection(s): " +
                                                "${outcome.pulledTasks} pulled, ${outcome.pushedMutations} pushed.",
                                        )
                                        scheduleRemindersAsync()
                                    }
                                    is SyncOutcome.PartialConflict -> {
                                        emitErrorMessage(
                                            rawMessage = outcome.message,
                                            fallback = "Sync completed with task conflicts.",
                                        )
                                        scheduleRemindersAsync()
                                    }
                                    is SyncOutcome.Failure -> {
                                        emitErrorMessage(
                                            rawMessage = outcome.reason,
                                            fallback = "Sync failed.",
                                        )
                                        scheduleRemindersAsync()
                                    }
                                }
                            }
                            is QueuedSyncWork.RetryConflict -> {
                                when (val outcome = syncCoordinator.resolveConflictKeepLocal(work.task.id)) {
                                    is SyncOutcome.Success -> {
                                        emitStatusMessage("Resolved conflict by keeping local changes.")
                                        scheduleRemindersAsync()
                                    }
                                    is SyncOutcome.PartialConflict -> {
                                        emitErrorMessage(
                                            rawMessage = outcome.message,
                                            fallback = "Conflict resolution completed with conflicts.",
                                        )
                                        scheduleRemindersAsync()
                                    }
                                    is SyncOutcome.Failure -> {
                                        emitErrorMessage(
                                            rawMessage = outcome.reason,
                                            fallback = "Failed resolving conflict.",
                                        )
                                        scheduleRemindersAsync()
                                    }
                                }
                            }
                            is QueuedSyncWork.AcceptServerConflict -> {
                                when (val outcome = syncCoordinator.resolveConflictAcceptServer(work.task.id)) {
                                    is SyncOutcome.Success -> {
                                        emitStatusMessage("Accepted server version for \"${work.task.summary}\".")
                                        scheduleRemindersAsync()
                                    }
                                    is SyncOutcome.PartialConflict -> {
                                        emitErrorMessage(
                                            rawMessage = outcome.message,
                                            fallback = "Conflict resolution completed with conflicts.",
                                        )
                                        scheduleRemindersAsync()
                                    }
                                    is SyncOutcome.Failure -> {
                                        emitErrorMessage(
                                            rawMessage = outcome.reason,
                                            fallback = "Failed accepting server task.",
                                        )
                                        scheduleRemindersAsync()
                                    }
                                }
                            }
                        }
                        currentWork = synchronized(syncLock) {
                            val nextConflict = pendingConflictActions.removeFirstOrNull()
                            if (nextConflict != null) {
                                when (nextConflict) {
                                    is PendingConflictAction.Retry -> QueuedSyncWork.RetryConflict(nextConflict.task)
                                    is PendingConflictAction.AcceptServer -> QueuedSyncWork.AcceptServerConflict(nextConflict.task)
                                }
                            } else {
                                val nextTrigger = pendingManualSyncTrigger
                                pendingManualSyncTrigger = null
                                if (nextTrigger != null) {
                                    QueuedSyncWork.Sync(nextTrigger)
                                } else {
                                    if (syncToken == activeToken) {
                                        syncActive = false
                                        isSyncingFlow.value = false
                                    }
                                    completedNormally = true
                                    null
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    emitThrowableError(t, "Sync failed.")
                } finally {
                    if (!completedNormally) {
                        synchronized(syncLock) {
                            if (syncToken == activeToken) {
                                pendingConflictActions.clear()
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
                        pendingConflictActions.clear()
                        pendingManualSyncTrigger = null
                        syncActive = false
                        isSyncingFlow.value = false
                    }
                }
            }
            job.invokeOnCompletion {
                synchronized(syncLock) {
                    if (syncToken == activeToken && syncActive) {
                        pendingConflictActions.clear()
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
                        pendingConflictActions.clear()
                        pendingManualSyncTrigger = null
                        syncActive = false
                        isSyncingFlow.value = false
                    }
                }
            }
        }
    }

    fun importIcs(uri: Uri) {
        viewModelScope.launch(ioDispatcher) {
            try {
                settingsRepository.withAccountScope {
                    val config = settingsRepository.getSyncConfig()
                    if (config.mode.isCompanionBridgeOnly()) {
                        emitErrorMessage(
                            rawMessage = "Importing .ics files is disabled in DAVx⁵ companion bridge mode.",
                            fallback = "Import failed.",
                        )
                        return@withAccountScope
                    }
                    val targetCollection = if (config.mode == SyncMode.LOCAL_ONLY) {
                        "local"
                    } else {
                        config.selectedCollectionUrls.firstOrNull() ?: "local"
                    }
                    when (val result = icsFileService.importFromUri(uri, targetCollection)) {
                        is IcsImportResult.Imported -> {
                            if (settingsRepository.getSyncConfig().mode.isCompanionBridgeOnly()) {
                                reminderScheduler.syncSchedules(emptyList())
                            } else {
                                val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                                reminderScheduler.syncSchedules(allTasks)
                            }
                            emitStatusMessage("Imported ${result.count} task(s) from .ics file.")
                        }
                        IcsImportResult.NoTasksFound -> {
                            emitStatusMessage("No VTODO tasks found in the selected .ics file.")
                        }
                        is IcsImportResult.Failed -> {
                            val detail = ErrorMessageFormatter.normalizeUserError(
                                rawMessage = result.message,
                                fallback = "Unable to import .ics file.",
                            )
                            emitErrorMessage("Import failed: $detail", "Import failed.")
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val detail = ErrorMessageFormatter.fromThrowable(t, "Unable to import .ics file.")
                emitErrorMessage("Import failed: $detail", "Import failed.")
            }
        }
    }

    fun exportIcs(uri: Uri) {
        viewModelScope.launch(ioDispatcher) {
            try {
                val tasksToExport = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                when (val result = icsFileService.exportToUri(uri, tasksToExport)) {
                    is IcsExportResult.Exported -> {
                        emitStatusMessage("Exported ${result.count} task(s) to .ics file.")
                    }
                    is IcsExportResult.Failed -> {
                        val detail = ErrorMessageFormatter.normalizeUserError(
                            rawMessage = result.message,
                            fallback = "Unable to export .ics file.",
                        )
                        emitErrorMessage("Export failed: $detail", "Export failed.")
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val detail = ErrorMessageFormatter.fromThrowable(t, "Unable to export .ics file.")
                emitErrorMessage("Export failed: $detail", "Export failed.")
            }
        }
    }

    fun checkWatchInstall(forcePrompt: Boolean = true) {
        viewModelScope.launch(ioDispatcher) {
            try {
                watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = forcePrompt)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
            }
        }
    }

    fun dismissWatchInstallBanner() {
        watchInstallCoordinator.dismissPrompt()
    }

    fun clearStatusMessage() {
        syncStatusTracker.clearAll()
    }

    fun clearStatusMessage(eventId: Long) {
        syncStatusTracker.clearEvent(eventId)
    }

    fun refreshDmfsStatus() {
        val bridge = dmfsTasksBridge ?: return
        viewModelScope.launch(ioDispatcher) {
            try {
                val availability = bridge.checkAvailability()
                val count = if (availability == DmfsAvailability.Available) {
                    try {
                        bridge.fetchAllTasks().taskLists.size
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        0
                    }
                } else {
                    0
                }
                dmfsStatusFlow.value = availability to count
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                dmfsStatusFlow.value = DmfsAvailability.ProviderMissing to 0
            }
        }
    }

    fun pushSnapshotToWatch() {
        if (isPushingToWatchFlow.value) return
        isPushingToWatchFlow.value = true
        viewModelScope.launch(ioDispatcher) {
            try {
                when (val outcome = syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)) {
                    is SyncOutcome.Success -> {
                        val config = settingsRepository.getSyncConfig()
                        val tasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                        val dirs = settingsRepository.observeDirectories().first()
                        val dataLayer = wearDataLayerClient
                        val pushed = if (dataLayer != null) {
                            val remote = tasks.filter { it.collectionId != "local" }
                            dataLayer.pushSyncConfig(config.copy(password = "")) &&
                                dataLayer.publishTasksSnapshot(remote, dirs, emptySet())
                        } else {
                            true
                        }
                        if (pushed) {
                            emitStatusMessage("Bridged ${tasks.size} task(s) from DAVx⁵ to WearDoWatch.")
                        } else {
                            emitErrorMessage(
                                rawMessage = "Synced locally, but paired watch is currently unreachable.",
                                fallback = "Paired watch is unreachable.",
                            )
                        }
                    }
                    is SyncOutcome.PartialConflict -> {
                        emitErrorMessage(
                            rawMessage = outcome.message,
                            fallback = "Sync completed with task conflicts.",
                        )
                    }
                    is SyncOutcome.Failure -> {
                        emitErrorMessage(
                            rawMessage = outcome.reason,
                            fallback = "Failed syncing tasks before pushing to watch.",
                        )
                    }
                }
                if (settingsRepository.getSyncConfig().mode.isCompanionBridgeOnly()) {
                    refreshDmfsStatus()
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                emitThrowableError(t, "Failed pushing snapshot to watch.")
            } finally {
                isPushingToWatchFlow.value = false
            }
        }
    }
}
