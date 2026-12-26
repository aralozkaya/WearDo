package org.aralozkaya.weardo.feature.ui.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
import org.aralozkaya.weardo.feature.di.InMemoryWatchSyncStatusTracker
import org.aralozkaya.weardo.feature.di.WatchSyncStatusSnapshot
import org.aralozkaya.weardo.feature.sync.WatchWidgetRefresher
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger

data class WatchTaskDetailUiState(
    val task: TodoTask? = null,
    val subtasks: List<TodoTask> = emptyList(),
    val parentSummary: String? = null,
    val isLoading: Boolean = true,
    val deleted: Boolean = false,
    val errorMessage: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class WatchTaskDetailViewModel(
    private val taskRepository: TaskRepository,
    private val settingsRepository: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    private val reminderScheduler: WatchReminderSchedulerContract,
    private val widgetRefresher: WatchWidgetRefresher,
    private val ioDispatcher: CoroutineDispatcher,
    private val syncStatusTracker: InMemoryWatchSyncStatusTracker? = null,
) : ViewModel() {

    private val taskIdFlow = MutableStateFlow<String?>(null)
    private val deletedFlow = MutableStateFlow(false)
    private val errorMessageFlow = MutableStateFlow<String?>(null)
    private val stateLock = Any()
    private var inFlightDelete = false
    private var deleteToken = 0L
    private val mutationMutex = Mutex()

    private val taskFlow = taskIdFlow.flatMapLatest { id ->
        if (id.isNullOrBlank()) flowOf(null) else taskRepository.observeTask(id)
    }

    private val subtasksFlow = taskFlow
        .map { it?.uid }
        .distinctUntilChanged()
        .flatMapLatest { uid ->
            if (uid.isNullOrBlank()) flowOf(emptyList()) else taskRepository.observeSubtasks(uid)
        }

    private val parentSummaryFlow = taskFlow
        .map { it?.parentUid }
        .distinctUntilChanged()
        .flatMapLatest { parentUid ->
            if (parentUid.isNullOrBlank()) {
                flowOf(null)
            } else {
                taskRepository.observeTaskSummaryByUid(parentUid)
            }
        }

    private val syncErrorFlow = syncStatusTracker?.status
        ?.map { it.lastErrorMessage }
        ?.distinctUntilChanged()
        ?: flowOf(null)

    val uiState: StateFlow<WatchTaskDetailUiState> = combine(
        combine(taskIdFlow, taskFlow, subtasksFlow, parentSummaryFlow) { id, task, subtasks, parentSummary ->
            DetailContent(id, task, subtasks, parentSummary)
        }
            .distinctUntilChanged()
            .flowOn(ioDispatcher),
        deletedFlow,
        errorMessageFlow,
        syncErrorFlow,
    ) { content, deleted, localError, trackerError ->
        WatchTaskDetailUiState(
            task = content.task,
            subtasks = content.subtasks,
            parentSummary = content.parentSummary,
            isLoading = content.requestedId == null && !deleted,
            deleted = deleted,
            errorMessage = if (deleted) null else (localError ?: trackerError),
        )
    }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = WatchTaskDetailUiState(),
        )

    private data class DetailContent(
        val requestedId: String?,
        val task: TodoTask?,
        val subtasks: List<TodoTask>,
        val parentSummary: String?,
    )

    fun load(taskId: String) {
        synchronized(stateLock) {
            if (taskIdFlow.value != taskId) {
                ++deleteToken
                inFlightDelete = false
                deletedFlow.value = false
                taskIdFlow.value = taskId
            }
        }
    }

    fun toggleComplete(targetTaskId: String? = null) {
        val resolvedId = synchronized(stateLock) {
            val activeId = taskIdFlow.value
            val id = targetTaskId ?: activeId ?: return
            if (deletedFlow.value || (inFlightDelete && (targetTaskId == null || id == activeId))) return
            id
        }
        viewModelScope.launch(ioDispatcher) {
            try {
                mutationMutex.withLock {
                    val shouldAbort = synchronized(stateLock) {
                        val activeId = taskIdFlow.value
                        deletedFlow.value || (inFlightDelete && (targetTaskId == null || resolvedId == activeId))
                    }
                    if (shouldAbort) return@withLock
                    val updated = taskRepository.toggleComplete(resolvedId) ?: return@withLock
                    errorMessageFlow.value = null
                    if (PriorityStatusUtils.isDone(updated.status)) {
                        reminderScheduler.cancelTaskReminders(updated.id)
                    } else {
                        reminderScheduler.scheduleTaskReminders(updated)
                    }
                    widgetRefresher.refreshAll()
                    val config = settingsRepository.getSyncConfig()
                    if (config.mode != SyncMode.LOCAL_ONLY) {
                        val preSeq = syncStatusTracker?.status?.value?.updateSeq
                        try {
                            when (val outcome = syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)) {
                                is SyncOutcome.Failure -> {
                                    val err = ErrorMessageFormatter.normalizeUserError(outcome.reason, "Sync failed.")
                                    errorMessageFlow.value = err
                                    if (syncStatusTracker != null && syncStatusTracker.status.value.updateSeq == preSeq) {
                                        syncStatusTracker.recordSyncError(err)
                                    }
                                }
                                is SyncOutcome.PartialConflict -> {
                                    val msg = ErrorMessageFormatter.normalizeUserError(
                                        outcome.message,
                                        "Sync conflict detected.",
                                    )
                                    errorMessageFlow.value = msg
                                    if (syncStatusTracker != null && syncStatusTracker.status.value.updateSeq == preSeq) {
                                        syncStatusTracker.recordSyncResult(msg)
                                    }
                                }
                                is SyncOutcome.Success -> {
                                    errorMessageFlow.value = null
                                }
                            }
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            val err = ErrorMessageFormatter.fromThrowable(t, "Sync failed.")
                            errorMessageFlow.value = err
                            syncStatusTracker?.recordSyncError(err)
                        }
                        if (syncStatusTracker == null || syncStatusTracker.status.value.updateSeq == preSeq) {
                            widgetRefresher.refreshAll()
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                errorMessageFlow.value = ErrorMessageFormatter.fromThrowable(t, "Failed updating task.")
            }
        }
    }

    fun deleteTask() {
        val id: String
        val activeDeleteToken: Long
        synchronized(stateLock) {
            if (inFlightDelete || deletedFlow.value) return
            val currentId = taskIdFlow.value ?: return
            inFlightDelete = true
            id = currentId
            activeDeleteToken = ++deleteToken
        }
        var launched = false
        try {
            val job = viewModelScope.launch(ioDispatcher) {
                try {
                    mutationMutex.withLock {
                        val shouldAbort = synchronized(stateLock) {
                            activeDeleteToken != deleteToken || deletedFlow.value
                        }
                        if (shouldAbort) return@withLock
                        reminderScheduler.cancelTaskReminders(id)
                        taskRepository.deleteLocalTask(id)
                        widgetRefresher.refreshAll()
                        val config = settingsRepository.getSyncConfig()
                        if (config.mode != SyncMode.LOCAL_ONLY) {
                            val preSeq = syncStatusTracker?.status?.value?.updateSeq
                            try {
                                when (val outcome = syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)) {
                                    is SyncOutcome.Failure -> {
                                        val err = ErrorMessageFormatter.normalizeUserError(
                                            outcome.reason,
                                            "Sync failed.",
                                        )
                                        errorMessageFlow.value = err
                                        if (syncStatusTracker != null && syncStatusTracker.status.value.updateSeq == preSeq) {
                                            syncStatusTracker.recordSyncError(err)
                                        }
                                    }
                                    is SyncOutcome.PartialConflict -> {
                                        val msg = ErrorMessageFormatter.normalizeUserError(
                                            outcome.message,
                                            "Sync conflict detected.",
                                        )
                                        errorMessageFlow.value = msg
                                        if (syncStatusTracker != null && syncStatusTracker.status.value.updateSeq == preSeq) {
                                            syncStatusTracker.recordSyncResult(msg)
                                        }
                                    }
                                    is SyncOutcome.Success -> {
                                        errorMessageFlow.value = null
                                    }
                                }
                            } catch (t: Throwable) {
                                if (t is CancellationException) throw t
                                val err = ErrorMessageFormatter.fromThrowable(t, "Sync failed.")
                                errorMessageFlow.value = err
                                syncStatusTracker?.recordSyncError(err)
                            }
                            if (syncStatusTracker == null || syncStatusTracker.status.value.updateSeq == preSeq) {
                                widgetRefresher.refreshAll()
                            }
                        }
                        synchronized(stateLock) {
                            if (activeDeleteToken == deleteToken && taskIdFlow.value == id) {
                                deletedFlow.value = true
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    errorMessageFlow.value = ErrorMessageFormatter.fromThrowable(t, "Failed deleting task.")
                } finally {
                    synchronized(stateLock) {
                        if (activeDeleteToken == deleteToken) {
                            inFlightDelete = false
                        }
                    }
                }
            }
            launched = true
            if (job.isCancelled) {
                synchronized(stateLock) {
                    if (activeDeleteToken == deleteToken) {
                        inFlightDelete = false
                    }
                }
            }
        } finally {
            if (!launched) {
                synchronized(stateLock) {
                    if (activeDeleteToken == deleteToken) {
                        inFlightDelete = false
                    }
                }
            }
        }
    }

    fun clearErrorMessage() {
        errorMessageFlow.value = null
        syncStatusTracker?.clearSyncError()
    }
}
