package org.aralozkaya.weardo.feature.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
import org.aralozkaya.weardo.feature.di.InMemoryWatchSyncStatusTracker
import org.aralozkaya.weardo.feature.sync.WatchWidgetRefresher
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.RecurrenceFrequency
import org.aralozkaya.weardo.shared.model.RecurrenceRule
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TaskValidation
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.RecurrenceRuleCodec
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import java.time.Instant
import java.util.UUID

data class WatchTaskEditorUiState(
    val isEditingExisting: Boolean = false,
    val baselineTask: TodoTask? = null,
    val taskId: String = "",
    val taskUid: String = "",
    val collectionId: String = "local",
    val summary: String = "",
    val description: String = "",
    val status: TaskStatus = TaskStatus.NEEDS_ACTION,
    val completedAt: Instant? = null,
    val percentComplete: Int = 0,
    val priority: Int = 0,
    val dtStart: Instant? = null,
    val due: Instant? = null,
    val categories: List<String> = emptyList(),
    val categoryInput: String = "",
    val recurrenceFrequency: RecurrenceFrequency? = null,
    val recurrenceInterval: Int = 1,
    val recurrenceByDay: List<String> = emptyList(),
    val recurrenceCount: Int? = null,
    val recurrenceUntil: Instant? = null,
    val recurrenceByMonthDay: List<Int> = emptyList(),
    val recurrenceByMonth: List<Int> = emptyList(),
    val recurrenceExtraParts: Map<String, String> = emptyMap(),
    val recurrenceModified: Boolean = false,
    val exDates: List<Instant> = emptyList(),
    val rDates: List<Instant> = emptyList(),
    val parentUid: String? = null,
    val reminders: List<TaskReminder> = emptyList(),
    val availableParents: List<TodoTask> = emptyList(),
    val extraProperties: Map<String, String> = emptyMap(),
    val etag: String? = null,
    val remoteHref: String? = null,
    val sequence: Int = 0,
    val syncState: SyncState = SyncState.PENDING_CREATE,
    val validationErrors: List<String> = emptyList(),
    val isLoaded: Boolean = false,
    val loadFailed: Boolean = false,
    val isSaving: Boolean = false,
    val isDeleting: Boolean = false,
    val savedSuccessfully: Boolean = false,
    val deletedSuccessfully: Boolean = false,
) {
    val canSave: Boolean
        get() = isLoaded &&
            !loadFailed &&
            !isSaving &&
            !deletedSuccessfully &&
            taskId.isNotBlank() &&
            taskUid.isNotBlank()
}

class WatchTaskEditorViewModel(
    private val taskRepository: TaskRepository,
    private val settingsRepository: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    private val reminderScheduler: WatchReminderSchedulerContract,
    private val widgetRefresher: WatchWidgetRefresher,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowProvider: () -> Instant = { Instant.now() },
    private val syncStatusTracker: InMemoryWatchSyncStatusTracker? = null,
    private val onTaskCompleted: (String) -> Unit = {},
) : ViewModel() {

    private val _uiState = MutableStateFlow(WatchTaskEditorUiState())
    val uiState: StateFlow<WatchTaskEditorUiState> = _uiState.asStateFlow()

    @Volatile
    private var parentUidByTaskUid: Map<String, String?> = emptyMap()
    private val loadLock = Any()
    private var loadedKey: Pair<String?, String?>? = null
    private var isLoading = false
    private var loadToken = 0L

    private val saveLock = Any()
    private var inFlightSave = false
    private var saveToken = 0L

    fun load(taskId: String?, initialParentUid: String?) {
        val normalizedKey = taskId?.takeIf { it.isNotBlank() } to initialParentUid?.takeIf { it.isNotBlank() }
        val activeToken = synchronized(loadLock) {
            if (loadedKey == normalizedKey && (_uiState.value.isLoaded || isLoading)) {
                return
            }
            loadedKey = normalizedKey
            isLoading = true
            val nextToken = ++loadToken
            _uiState.update {
                it.copy(
                    baselineTask = null,
                    isLoaded = false,
                    loadFailed = false,
                    validationErrors = emptyList(),
                    savedSuccessfully = false,
                    deletedSuccessfully = false,
                )
            }
            nextToken
        }
        var launched = false
        try {
            val job = viewModelScope.launch(ioDispatcher) {
                var completedSuccessfully = false
                try {
                    val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                    val parentMap = allTasks.associate { it.uid to it.parentUid }

                    val requestedTaskId = normalizedKey.first
                    val existing = requestedTaskId?.let { taskRepository.getTask(it) }
                    if (requestedTaskId != null && existing == null) {
                        synchronized(loadLock) {
                            if (activeToken == loadToken) {
                                _uiState.update {
                                    it.copy(
                                        isEditingExisting = true,
                                        baselineTask = null,
                                        taskId = "",
                                        taskUid = "",
                                        isLoaded = false,
                                        loadFailed = true,
                                        validationErrors = listOf("Task is no longer available."),
                                    )
                                }
                            }
                        }
                        return@launch
                    }

                    val appSettings = settingsRepository.getAppSettings()
                    val syncConfig = settingsRepository.getSyncConfig()
                    val defaultCollectionId = syncConfig.selectedCollectionUrls.firstOrNull() ?: "local"

                    val nextState = if (existing != null) {
                        val parsedRrule = RecurrenceRuleCodec.parse(existing.recurrenceRule)
                        val eligibleParents = eligibleParentCandidates(existing.uid, allTasks, parentMap)
                        WatchTaskEditorUiState(
                            isEditingExisting = true,
                            baselineTask = existing,
                            taskId = existing.id,
                            taskUid = existing.uid,
                            collectionId = existing.collectionId,
                            summary = existing.summary,
                            description = existing.description.orEmpty(),
                            status = existing.status,
                            completedAt = existing.completedAt,
                            percentComplete = existing.percentComplete,
                            priority = existing.priority,
                            dtStart = existing.dtStart,
                            due = existing.due,
                            categories = existing.categories,
                            recurrenceFrequency = parsedRrule?.frequency,
                            recurrenceInterval = parsedRrule?.interval ?: 1,
                            recurrenceByDay = parsedRrule?.byDay.orEmpty(),
                            recurrenceCount = parsedRrule?.count,
                            recurrenceUntil = parsedRrule?.until,
                            recurrenceByMonthDay = parsedRrule?.byMonthDay.orEmpty(),
                            recurrenceByMonth = parsedRrule?.byMonth.orEmpty(),
                            recurrenceExtraParts = parsedRrule?.extraParts.orEmpty(),
                            exDates = existing.exDates,
                            rDates = existing.rDates,
                            parentUid = existing.parentUid,
                            reminders = existing.reminders,
                            availableParents = eligibleParents,
                            extraProperties = existing.extraProperties,
                            etag = existing.etag,
                            remoteHref = existing.remoteHref,
                            sequence = existing.sequence,
                            syncState = existing.syncState,
                            isLoaded = true,
                            loadFailed = false,
                        )
                    } else {
                        val newId = UUID.randomUUID().toString()
                        val newUid = UUID.randomUUID().toString()
                        val eligibleParents = eligibleParentCandidates(newUid, allTasks, parentMap)
                        val defaultReminders = if (appSettings.defaultReminderMinutes > 0) {
                            listOf(
                                TaskReminder(
                                    id = "$newId-default-alarm",
                                    offsetMinutes = -appSettings.defaultReminderMinutes,
                                    relation = ReminderRelation.START,
                                    action = ReminderAction.DISPLAY,
                                ),
                            )
                        } else {
                            emptyList()
                        }
                        WatchTaskEditorUiState(
                            isEditingExisting = false,
                            baselineTask = null,
                            taskId = newId,
                            taskUid = newUid,
                            collectionId = defaultCollectionId,
                            priority = appSettings.defaultPriority,
                            parentUid = TaskValidation.sanitizeParentUid(newUid, normalizedKey.second),
                            reminders = defaultReminders,
                            availableParents = eligibleParents,
                            isLoaded = true,
                            loadFailed = false,
                        )
                    }
                    synchronized(loadLock) {
                        if (activeToken == loadToken) {
                            parentUidByTaskUid = parentMap
                            _uiState.update { current ->
                                nextState.copy(
                                    isSaving = current.isSaving,
                                    savedSuccessfully = current.savedSuccessfully,
                                    deletedSuccessfully = current.deletedSuccessfully,
                                )
                            }
                            completedSuccessfully = true
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    synchronized(loadLock) {
                        if (activeToken == loadToken) {
                            _uiState.update {
                                it.copy(
                                    isLoaded = false,
                                    loadFailed = true,
                                    validationErrors = listOf(
                                        ErrorMessageFormatter.fromThrowable(t, "Failed loading task."),
                                    ),
                                )
                            }
                        }
                    }
                } finally {
                    synchronized(loadLock) {
                        if (activeToken == loadToken) {
                            isLoading = false
                            if (!completedSuccessfully) {
                                loadedKey = null
                            }
                        }
                    }
                }
            }
            launched = true
            if (job.isCancelled) {
                synchronized(loadLock) {
                    if (activeToken == loadToken) {
                        isLoading = false
                        loadedKey = null
                    }
                }
            }
        } finally {
            if (!launched) {
                synchronized(loadLock) {
                    if (activeToken == loadToken) {
                        isLoading = false
                        loadedKey = null
                    }
                }
            }
        }
    }

    private fun eligibleParentCandidates(
        currentUid: String,
        allTasks: List<TodoTask>,
        parentMap: Map<String, String?> = parentUidByTaskUid,
    ): List<TodoTask> =
        allTasks.filter { candidate ->
            candidate.uid != currentUid &&
                !TaskValidation.wouldCreateParentCycle(
                    taskUid = currentUid,
                    candidateParentUid = candidate.uid,
                    parentUidByTaskUid = parentMap,
                )
        }

    fun updateSummary(value: String) {
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            state.copy(summary = value, validationErrors = emptyList())
        }
    }

    fun updateDescription(value: String) {
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            state.copy(description = value)
        }
    }

    fun updateStatus(status: TaskStatus) {
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            val now = nowProvider()
            val nextPercent = when (status) {
                TaskStatus.COMPLETED -> 100
                TaskStatus.NEEDS_ACTION -> if (state.percentComplete == 100) 0 else state.percentComplete
                else -> state.percentComplete
            }
            val nextCompletedAt = if (status == TaskStatus.COMPLETED) state.completedAt ?: now else null
            state.copy(
                status = status,
                percentComplete = nextPercent,
                completedAt = nextCompletedAt,
            )
        }
    }

    fun updatePriority(priority: Int) {
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            state.copy(priority = TaskValidation.clampPriority(priority))
        }
    }

    fun updatePercentComplete(percent: Int) {
        val clamped = TaskValidation.clampPercentComplete(percent)
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            val nextStatus = when {
                clamped == 100 -> TaskStatus.COMPLETED
                state.status == TaskStatus.COMPLETED && clamped < 100 -> TaskStatus.IN_PROCESS
                else -> state.status
            }
            state.copy(
                percentComplete = clamped,
                status = nextStatus,
                completedAt = if (nextStatus == TaskStatus.COMPLETED) state.completedAt ?: nowProvider() else null,
            )
        }
    }

    fun updateDtStart(instant: Instant?) {
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            state.copy(dtStart = instant, validationErrors = emptyList())
        }
    }

    fun updateDue(instant: Instant?) {
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            state.copy(due = instant, validationErrors = emptyList())
        }
    }

    fun updateCategoryInput(input: String) {
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            state.copy(categoryInput = input)
        }
    }

    fun addCategory(raw: String = _uiState.value.categoryInput) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            state.copy(
                categories = TaskValidation.sanitizeCategories(state.categories + trimmed),
                categoryInput = "",
            )
        }
    }

    fun removeCategory(category: String) {
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            state.copy(categories = state.categories.filterNot { it == category })
        }
    }

    fun updateRecurrenceFrequency(frequency: RecurrenceFrequency?) {
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            if (frequency == state.recurrenceFrequency) return@update state
            if (frequency == null) {
                state.copy(
                    recurrenceFrequency = null,
                    recurrenceByDay = emptyList(),
                    recurrenceCount = null,
                    recurrenceUntil = null,
                    recurrenceByMonthDay = emptyList(),
                    recurrenceByMonth = emptyList(),
                    recurrenceExtraParts = emptyMap(),
                    recurrenceModified = true,
                )
            } else {
                val transitioned = RecurrenceRuleCodec.transitionFrequency(
                    rule = RecurrenceRule(
                        frequency = state.recurrenceFrequency ?: frequency,
                        interval = state.recurrenceInterval,
                        count = state.recurrenceCount,
                        until = state.recurrenceUntil,
                        byDay = state.recurrenceByDay,
                        byMonthDay = state.recurrenceByMonthDay,
                        byMonth = state.recurrenceByMonth,
                        extraParts = state.recurrenceExtraParts,
                    ),
                    targetFrequency = frequency,
                )
                state.copy(
                    recurrenceFrequency = transitioned.frequency,
                    recurrenceByDay = transitioned.byDay,
                    recurrenceByMonthDay = transitioned.byMonthDay,
                    recurrenceByMonth = transitioned.byMonth,
                    recurrenceExtraParts = transitioned.extraParts,
                    recurrenceModified = true,
                )
            }
        }
    }

    fun selectParent(parentUid: String?) {
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            val sanitized = TaskValidation.sanitizeParentUid(state.taskUid, parentUid)
            if (sanitized != null &&
                TaskValidation.wouldCreateParentCycle(state.taskUid, sanitized, parentUidByTaskUid)
            ) {
                state.copy(validationErrors = listOf("Selecting this parent would create a cyclic subtask loop."))
            } else {
                state.copy(parentUid = sanitized, validationErrors = emptyList())
            }
        }
    }

    fun addReminder(
        offsetMinutes: Int = -15,
        relation: ReminderRelation = ReminderRelation.END,
        action: ReminderAction = ReminderAction.DISPLAY,
    ) {
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            val reminder = TaskReminder(
                id = UUID.randomUUID().toString(),
                offsetMinutes = offsetMinutes,
                relation = relation,
                action = action,
                description = state.summary.takeIf { it.isNotBlank() },
            )
            state.copy(reminders = state.reminders + reminder)
        }
    }

    fun removeReminder(reminderId: String) {
        _uiState.update { state ->
            if (!state.isLoaded || state.loadFailed) return@update state
            state.copy(reminders = state.reminders.filterNot { it.id == reminderId })
        }
    }

    fun saveTask() {
        val candidate: TodoTask
        val activeSaveToken: Long
        synchronized(saveLock) {
            val state = _uiState.value
            if (inFlightSave || !state.canSave) return
            inFlightSave = true
            _uiState.update { it.copy(isSaving = true, validationErrors = emptyList()) }
            try {
                val baseline = state.baselineTask
                val rruleString = if (!state.recurrenceModified && baseline != null) {
                    baseline.recurrenceRule
                } else {
                    state.recurrenceFrequency?.let { freq ->
                        RecurrenceRuleCodec.format(
                            RecurrenceRule(
                                frequency = freq,
                                interval = state.recurrenceInterval.coerceAtLeast(1),
                                count = state.recurrenceCount,
                                until = state.recurrenceUntil,
                                byDay = state.recurrenceByDay,
                                byMonthDay = state.recurrenceByMonthDay,
                                byMonth = state.recurrenceByMonth,
                                extraParts = state.recurrenceExtraParts,
                            ),
                        )
                    }
                }
                val built = (baseline ?: TodoTask(
                    id = state.taskId,
                    uid = state.taskUid,
                    collectionId = state.collectionId.ifBlank { "local" },
                    summary = state.summary.trim(),
                )).copy(
                    id = state.taskId,
                    uid = state.taskUid,
                    collectionId = state.collectionId.ifBlank { "local" },
                    summary = state.summary.trim(),
                    description = state.description.takeIf { it.isNotBlank() },
                    status = state.status,
                    completedAt = state.completedAt,
                    priority = TaskValidation.clampPriority(state.priority),
                    dtStart = state.dtStart,
                    due = state.due,
                    percentComplete = TaskValidation.clampPercentComplete(state.percentComplete),
                    categories = TaskValidation.sanitizeCategories(state.categories),
                    recurrenceRule = rruleString,
                    exDates = state.exDates,
                    rDates = state.rDates,
                    parentUid = TaskValidation.sanitizeParentUid(state.taskUid, state.parentUid),
                    reminders = state.reminders,
                    etag = state.etag,
                    syncState = state.syncState,
                    updatedAt = nowProvider(),
                    extraProperties = state.extraProperties,
                    sequence = state.sequence,
                    remoteHref = state.remoteHref,
                )

                val errors = TaskValidation.validate(built).toMutableList()
                if (built.parentUid != null &&
                    TaskValidation.wouldCreateParentCycle(built.uid, built.parentUid, parentUidByTaskUid)
                ) {
                    errors += "Selecting this parent would create a cyclic subtask loop."
                }
                if (errors.isNotEmpty()) {
                    inFlightSave = false
                    _uiState.update { it.copy(isSaving = false, validationErrors = errors) }
                    return
                }
                candidate = built
                activeSaveToken = ++saveToken
            } catch (t: Throwable) {
                inFlightSave = false
                _uiState.update { it.copy(isSaving = false) }
                throw t
            }
        }

        var launched = false
        try {
            val job = viewModelScope.launch(ioDispatcher) {
                try {
                    val saved = taskRepository.upsertLocalTask(candidate)
                    if (PriorityStatusUtils.isDone(saved.status)) {
                        reminderScheduler.cancelTaskReminders(saved.id)
                        onTaskCompleted(saved.id)
                    } else {
                        reminderScheduler.scheduleTaskReminders(saved)
                    }
                    widgetRefresher.refreshAll()
                    runMutationSync()
                    synchronized(saveLock) {
                        if (activeSaveToken == saveToken) {
                            _uiState.update { it.copy(savedSuccessfully = true) }
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    synchronized(saveLock) {
                        if (activeSaveToken == saveToken) {
                            _uiState.update {
                                it.copy(
                                    validationErrors = listOf(
                                        ErrorMessageFormatter.fromThrowable(t, "Failed saving task."),
                                    ),
                                )
                            }
                        }
                    }
                } finally {
                    synchronized(saveLock) {
                        if (activeSaveToken == saveToken) {
                            inFlightSave = false
                            _uiState.update { it.copy(isSaving = false) }
                        }
                    }
                }
            }
            launched = true
            if (job.isCancelled) {
                synchronized(saveLock) {
                    if (activeSaveToken == saveToken) {
                        inFlightSave = false
                        _uiState.update { it.copy(isSaving = false) }
                    }
                }
            }
        } finally {
            if (!launched) {
                synchronized(saveLock) {
                    if (activeSaveToken == saveToken) {
                        inFlightSave = false
                        _uiState.update { it.copy(isSaving = false) }
                    }
                }
            }
        }
    }

    fun deleteTask() {
        val targetTaskId: String
        val activeSaveToken: Long
        synchronized(saveLock) {
            if (inFlightSave || _uiState.value.isSaving) return
            val state = _uiState.value
            if (!state.isLoaded || state.loadFailed || !state.isEditingExisting || state.taskId.isBlank() || state.deletedSuccessfully) {
                return
            }
            inFlightSave = true
            targetTaskId = state.taskId
            activeSaveToken = ++saveToken
            _uiState.update { it.copy(isSaving = true, isDeleting = true, validationErrors = emptyList()) }
        }

        var launched = false
        try {
            val job = viewModelScope.launch(ioDispatcher) {
                try {
                    taskRepository.deleteLocalTask(targetTaskId)
                    reminderScheduler.cancelTaskReminders(targetTaskId)
                    onTaskCompleted(targetTaskId)
                    widgetRefresher.refreshAll()
                    runMutationSync()
                    synchronized(saveLock) {
                        if (activeSaveToken == saveToken) {
                            _uiState.update { it.copy(deletedSuccessfully = true) }
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    synchronized(saveLock) {
                        if (activeSaveToken == saveToken) {
                            _uiState.update {
                                it.copy(
                                    validationErrors = listOf(
                                        ErrorMessageFormatter.fromThrowable(t, "Failed deleting task."),
                                    ),
                                )
                            }
                        }
                    }
                } finally {
                    synchronized(saveLock) {
                        if (activeSaveToken == saveToken) {
                            inFlightSave = false
                            _uiState.update { it.copy(isSaving = false, isDeleting = false) }
                        }
                    }
                }
            }
            launched = true
            if (job.isCancelled) {
                synchronized(saveLock) {
                    if (activeSaveToken == saveToken) {
                        inFlightSave = false
                        _uiState.update { it.copy(isSaving = false, isDeleting = false) }
                    }
                }
            }
        } finally {
            if (!launched) {
                synchronized(saveLock) {
                    if (activeSaveToken == saveToken) {
                        inFlightSave = false
                        _uiState.update { it.copy(isSaving = false, isDeleting = false) }
                    }
                }
            }
        }
    }

    private suspend fun runMutationSync() {
        val syncConfig = settingsRepository.getSyncConfig()
        if (syncConfig.mode == SyncMode.LOCAL_ONLY) return
        val preSeq = syncStatusTracker?.status?.value?.updateSeq
        try {
            when (val outcome = syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)) {
                is SyncOutcome.Failure -> {
                    val err = ErrorMessageFormatter.normalizeUserError(outcome.reason, "Sync failed.")
                    if (syncStatusTracker != null && syncStatusTracker.status.value.updateSeq == preSeq) {
                        syncStatusTracker.recordSyncError(err)
                    }
                }
                is SyncOutcome.PartialConflict -> {
                    val msg = ErrorMessageFormatter.normalizeUserError(
                        outcome.message,
                        "Sync conflict detected.",
                    )
                    if (syncStatusTracker != null && syncStatusTracker.status.value.updateSeq == preSeq) {
                        syncStatusTracker.recordSyncResult(msg, nowProvider())
                    }
                }
                is SyncOutcome.Success -> Unit
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            val err = ErrorMessageFormatter.fromThrowable(t, "Sync failed.")
            syncStatusTracker?.recordSyncError(err)
        }
        if (syncStatusTracker == null || syncStatusTracker.status.value.updateSeq == preSeq) {
            widgetRefresher.refreshAll()
        }
    }

    fun clearValidationErrors() {
        _uiState.update { it.copy(validationErrors = emptyList()) }
    }
}
