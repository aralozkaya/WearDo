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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
import org.aralozkaya.weardo.feature.sync.WatchWidgetRefresher
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncTrigger

data class WatchTaskDetailUiState(
    val task: TodoTask? = null,
    val subtasks: List<TodoTask> = emptyList(),
    val parentSummary: String? = null,
    val isLoading: Boolean = true,
    val deleted: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
class WatchTaskDetailViewModel(
    private val taskRepository: TaskRepository,
    private val settingsRepository: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    private val reminderScheduler: WatchReminderSchedulerContract,
    private val widgetRefresher: WatchWidgetRefresher,
    private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val taskIdFlow = MutableStateFlow<String?>(null)
    private val deletedFlow = MutableStateFlow(false)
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
                taskRepository.observeTasks(TaskFilter(includeCompleted = true)).map { all ->
                    all.firstOrNull { it.uid == parentUid }?.summary
                }
            }
        }

    val uiState: StateFlow<WatchTaskDetailUiState> = combine(
        taskIdFlow,
        taskFlow,
        subtasksFlow,
        parentSummaryFlow,
        deletedFlow,
    ) { requestedId, task, subtasks, parentSummary, deleted ->
        WatchTaskDetailUiState(
            task = task,
            subtasks = subtasks,
            parentSummary = parentSummary,
            isLoading = requestedId == null && !deleted,
            deleted = deleted,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = WatchTaskDetailUiState(),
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
                    if (PriorityStatusUtils.isDone(updated.status)) {
                        reminderScheduler.cancelTaskReminders(updated.id)
                    } else {
                        reminderScheduler.scheduleTaskReminders(updated)
                    }
                    widgetRefresher.refreshAll()
                    val config = settingsRepository.getSyncConfig()
                    if (config.mode != SyncMode.LOCAL_ONLY) {
                        try {
                            syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                        }
                        widgetRefresher.refreshAll()
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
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
                            try {
                                syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
                            } catch (t: Throwable) {
                                if (t is CancellationException) throw t
                            }
                            widgetRefresher.refreshAll()
                        }
                        synchronized(stateLock) {
                            if (activeDeleteToken == deleteToken && taskIdFlow.value == id) {
                                deletedFlow.value = true
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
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
}
