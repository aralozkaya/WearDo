package org.aralozkaya.weardocompanion.feature.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.shared.data.repository.ConditionalUpdateResult
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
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
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler
import org.aralozkaya.weardocompanion.feature.di.PhoneSyncStatusTracker
import org.aralozkaya.weardocompanion.feature.di.PhoneSyncStatusTrackerRegistry
import java.time.Instant
import java.util.UUID

data class TaskEditorUiState(
    val isEditingExisting: Boolean = false,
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
    val exDates: List<Instant> = emptyList(),
    val rDates: List<Instant> = emptyList(),
    val parentUid: String? = null,
    val reminders: List<TaskReminder> = emptyList(),
    val subtasks: List<TodoTask> = emptyList(),
    val availableParents: List<TodoTask> = emptyList(),
    val extraProperties: Map<String, String> = emptyMap(),
    val dtStamp: Instant? = null,
    val recurrenceId: String? = null,
    val temporalMetadata: Map<String, String> = emptyMap(),
    val etag: String? = null,
    val remoteHref: String? = null,
    val sequence: Int = 0,
    val syncState: SyncState = SyncState.PENDING_CREATE,
    val validationErrors: List<String> = emptyList(),
    val validationErrorEventId: Long = 0L,
    val isLoaded: Boolean = false,
    val isInitialized: Boolean = false,
    val loadFailed: Boolean = false,
    val isSaving: Boolean = false,
    val isDeleting: Boolean = false,
    val savedSuccessfully: Boolean = false,
    val deletedSuccessfully: Boolean = false,
)

class TaskEditorViewModel(
    private val taskRepository: TaskRepository,
    private val settingsRepository: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    private val reminderScheduler: ReminderScheduler,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowProvider: () -> Instant = { Instant.now() },
    private val syncStatusTracker: PhoneSyncStatusTracker = PhoneSyncStatusTrackerRegistry.forCoordinator(syncCoordinator),
) : ViewModel() {

    private val _uiState = MutableStateFlow(TaskEditorUiState())
    val uiState: StateFlow<TaskEditorUiState> = _uiState.asStateFlow()

    val relatedTasksFlow: Flow<List<TodoTask>> =
        taskRepository.observeTasks(TaskFilter(includeCompleted = true))

    @Volatile
    private var parentUidByTaskUid: Map<String, String?> = emptyMap()
    @Volatile
    private var loadedBaseline: TodoTask? = null
    @Volatile
    private var loadedDraftSnapshot: EditorDraftSnapshot? = null
    private val loadLock = Any()
    private var loadedKey: Pair<String?, String?>? = null
    private var isLoading = false
    private var loadToken = 0L

    private val saveLock = Any()
    private var inFlightSave = false
    private var saveToken = 0L

    fun load(taskId: String?, initialParentUid: String?) {
        val normalizedKey = taskId?.takeIf { it.isNotBlank() } to initialParentUid?.takeIf { it.isNotBlank() }
        val shouldRefreshRelated: Boolean
        val activeToken = synchronized(loadLock) {
            if (loadedKey == normalizedKey && (_uiState.value.isInitialized || isLoading)) {
                shouldRefreshRelated = _uiState.value.isInitialized && !isLoading
                -1L
            } else {
                shouldRefreshRelated = false
                loadedKey = normalizedKey
                isLoading = true
                loadedBaseline = null
                loadedDraftSnapshot = null
                val nextToken = ++loadToken
                _uiState.update {
                    it.copy(
                        isLoaded = false,
                        isInitialized = false,
                        loadFailed = false,
                        validationErrors = emptyList(),
                        savedSuccessfully = false,
                        deletedSuccessfully = false,
                    )
                }
                nextToken
            }
        }
        if (activeToken < 0L) {
            if (shouldRefreshRelated) {
                refreshRelatedTasks()
            }
            return
        }
        var launched = false
        try {
            val job = viewModelScope.launch(ioDispatcher) {
                var completedSuccessfully = false
                try {
                    val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                    val parentMap = allTasks.associate { it.uid to it.parentUid }

                    val requestedExistingId = normalizedKey.first
                    val existing = requestedExistingId?.let { taskRepository.getTask(it) }
                    if (requestedExistingId != null && existing == null) {
                        synchronized(loadLock) {
                            if (activeToken == loadToken) {
                                _uiState.update {
                                    it.copy(
                                        isLoaded = true,
                                        isInitialized = false,
                                        loadFailed = true,
                                        validationErrors = listOf("Task could not be found."),
                                        validationErrorEventId = it.validationErrorEventId + 1,
                                    )
                                }
                            }
                        }
                        return@launch
                    }
                    val appSettings = settingsRepository.getAppSettings()
                    val syncConfig = settingsRepository.getSyncConfig()
                    val defaultCollectionId = if (syncConfig.mode == SyncMode.LOCAL_ONLY) {
                        "local"
                    } else {
                        syncConfig.selectedCollectionUrls.firstOrNull() ?: "local"
                    }

                    val nextState = if (existing != null) {
                        val parsedRrule = RecurrenceRuleCodec.parse(existing.recurrenceRule)
                        val subtasks = allTasks.filter { it.parentUid == existing.uid }
                        val eligibleParents = eligibleParentCandidates(existing.uid, allTasks, parentMap)
                        TaskEditorUiState(
                            isEditingExisting = true,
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
                            subtasks = subtasks,
                            availableParents = eligibleParents,
                            extraProperties = existing.extraProperties,
                            dtStamp = existing.dtStamp,
                            recurrenceId = existing.recurrenceId,
                            temporalMetadata = existing.temporalMetadata,
                            etag = existing.etag,
                            remoteHref = existing.remoteHref,
                            sequence = existing.sequence,
                            syncState = existing.syncState,
                            isLoaded = true,
                            isInitialized = true,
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
                        TaskEditorUiState(
                            isEditingExisting = false,
                            taskId = newId,
                            taskUid = newUid,
                            collectionId = defaultCollectionId,
                            priority = appSettings.defaultPriority,
                            parentUid = TaskValidation.sanitizeParentUid(newUid, normalizedKey.second),
                            reminders = defaultReminders,
                            availableParents = eligibleParents,
                            isLoaded = true,
                            isInitialized = true,
                            loadFailed = false,
                        )
                    }
                    synchronized(loadLock) {
                        if (activeToken == loadToken) {
                            parentUidByTaskUid = parentMap
                            loadedBaseline = existing
                            loadedDraftSnapshot = nextState.toDraftSnapshot()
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
                                    isLoaded = true,
                                    isInitialized = false,
                                    loadFailed = true,
                                    validationErrors = listOf(
                                        ErrorMessageFormatter.fromThrowable(t, "Failed loading task."),
                                    ),
                                    validationErrorEventId = it.validationErrorEventId + 1,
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

    fun refreshRelatedTasks() {
        viewModelScope.launch(ioDispatcher) {
            try {
                val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                applyRelatedTasksSnapshot(allTasks)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
            }
        }
    }

    fun applyRelatedTasksSnapshot(allTasks: List<TodoTask>) {
        val parentMap = allTasks.associate { it.uid to it.parentUid }
        synchronized(loadLock) {
            val current = _uiState.value
            if (!current.isInitialized) return
            parentUidByTaskUid = parentMap
            val updatedSubtasks = if (current.isEditingExisting) {
                allTasks.filter { it.parentUid == current.taskUid }
            } else {
                current.subtasks
            }
            val updatedParents = eligibleParentCandidates(current.taskUid, allTasks, parentMap)
            _uiState.update { state ->
                if (!state.isInitialized || state.taskUid != current.taskUid) {
                    state
                } else {
                    state.copy(
                        subtasks = updatedSubtasks,
                        availableParents = updatedParents,
                    )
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
        _uiState.update { if (!it.isInitialized) it else it.copy(summary = value, validationErrors = emptyList()) }
    }

    fun updateDescription(value: String) {
        _uiState.update { if (!it.isInitialized) it else it.copy(description = value) }
    }

    fun updateStatus(status: TaskStatus) {
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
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

    fun updatePercentComplete(percent: Int) {
        val clamped = TaskValidation.clampPercentComplete(percent)
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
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

    fun updatePriority(priority: Int) {
        _uiState.update { if (!it.isInitialized) it else it.copy(priority = TaskValidation.clampPriority(priority)) }
    }

    fun updateDtStart(instant: Instant?) {
        _uiState.update { if (!it.isInitialized) it else it.copy(dtStart = instant, validationErrors = emptyList()) }
    }

    fun updateDue(instant: Instant?) {
        _uiState.update { if (!it.isInitialized) it else it.copy(due = instant, validationErrors = emptyList()) }
    }

    fun updateCategoryInput(input: String) {
        _uiState.update { if (!it.isInitialized) it else it.copy(categoryInput = input) }
    }

    fun addCategory(raw: String = _uiState.value.categoryInput) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
            state.copy(
                categories = TaskValidation.sanitizeCategories(state.categories + trimmed),
                categoryInput = "",
            )
        }
    }

    fun removeCategory(category: String) {
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
            state.copy(categories = state.categories.filterNot { it == category })
        }
    }

    fun updateRecurrenceFrequency(frequency: RecurrenceFrequency?) {
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
            if (frequency == null) {
                state.copy(
                    recurrenceFrequency = null,
                    recurrenceByDay = emptyList(),
                    recurrenceCount = null,
                    recurrenceUntil = null,
                    recurrenceByMonthDay = emptyList(),
                    recurrenceByMonth = emptyList(),
                    recurrenceExtraParts = emptyMap(),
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
                )
            }
        }
    }

    fun updateRecurrenceInterval(interval: Int) {
        _uiState.update { if (!it.isInitialized) it else it.copy(recurrenceInterval = interval.coerceAtLeast(1)) }
    }

    fun toggleRecurrenceWeekday(dayCode: String) {
        val normalized = dayCode.trim().uppercase()
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
            val next = if (normalized in state.recurrenceByDay) {
                state.recurrenceByDay - normalized
            } else {
                state.recurrenceByDay + normalized
            }
            state.copy(recurrenceByDay = next)
        }
    }

    fun updateRecurrenceCount(count: Int?) {
        _uiState.update { if (!it.isInitialized) it else it.copy(recurrenceCount = count?.takeIf { c -> c > 0 }) }
    }

    fun addExDate(instant: Instant) {
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
            if (instant in state.exDates) state else state.copy(exDates = state.exDates + instant)
        }
    }

    fun removeExDate(instant: Instant) {
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
            state.copy(exDates = state.exDates - instant)
        }
    }

    fun addRDate(instant: Instant) {
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
            if (instant in state.rDates) state else state.copy(rDates = state.rDates + instant)
        }
    }

    fun removeRDate(instant: Instant) {
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
            state.copy(rDates = state.rDates - instant)
        }
    }

    fun selectParent(parentUid: String?) {
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
            val sanitized = TaskValidation.sanitizeParentUid(state.taskUid, parentUid)
            if (sanitized != null &&
                TaskValidation.wouldCreateParentCycle(state.taskUid, sanitized, parentUidByTaskUid)
            ) {
                state.copy(
                    validationErrors = listOf("Selecting this parent would create a cyclic subtask loop."),
                    validationErrorEventId = state.validationErrorEventId + 1,
                )
            } else {
                state.copy(parentUid = sanitized, validationErrors = emptyList())
            }
        }
    }

    fun addReminder(
        offsetMinutes: Int = -15,
        relation: ReminderRelation = ReminderRelation.START,
        action: ReminderAction = ReminderAction.DISPLAY,
    ) {
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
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

    fun updateReminder(index: Int, transform: (TaskReminder) -> TaskReminder) {
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
            if (index !in state.reminders.indices) return@update state
            val updated = state.reminders.toMutableList()
            updated[index] = transform(updated[index])
            state.copy(reminders = updated)
        }
    }

    fun setReminderRelativeOffset(index: Int, offsetMinutes: Int) {
        updateReminder(index) { it.copy(offsetMinutes = offsetMinutes, offsetSeconds = null, triggerAt = null) }
    }

    fun setReminderRelation(index: Int, relation: ReminderRelation) {
        updateReminder(index) { it.copy(relation = relation, triggerAt = null) }
    }

    fun removeReminder(reminderId: String) {
        _uiState.update { state ->
            if (!state.isInitialized) return@update state
            state.copy(reminders = state.reminders.filterNot { it.id == reminderId })
        }
    }

    fun saveTask() {
        val candidate: TodoTask
        val baselineSnapshot: TodoTask?
        val savedDraftSnapshot: EditorDraftSnapshot
        val activeSaveToken: Long
        synchronized(saveLock) {
            val state = _uiState.value
            if (!state.isInitialized || inFlightSave || state.isSaving || state.deletedSuccessfully) return
            inFlightSave = true
            _uiState.update { it.copy(isSaving = true, validationErrors = emptyList()) }
            try {
                val rruleString = state.recurrenceFrequency?.let { freq ->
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
                val built = TodoTask(
                    id = state.taskId.ifBlank { UUID.randomUUID().toString() },
                    uid = state.taskUid.ifBlank { UUID.randomUUID().toString() },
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
                    dtStamp = state.dtStamp,
                    recurrenceId = state.recurrenceId,
                    temporalMetadata = state.temporalMetadata,
                )

                val errors = TaskValidation.validate(built).toMutableList()
                if (built.parentUid != null &&
                    TaskValidation.wouldCreateParentCycle(built.uid, built.parentUid, parentUidByTaskUid)
                ) {
                    errors += "Selecting this parent would create a cyclic subtask loop."
                }

                if (errors.isNotEmpty()) {
                    inFlightSave = false
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            validationErrors = errors,
                            validationErrorEventId = it.validationErrorEventId + 1,
                        )
                    }
                    return
                }
                candidate = built
                baselineSnapshot = if (state.isEditingExisting) loadedBaseline else null
                savedDraftSnapshot = state.toDraftSnapshot()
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
                    val saved = if (baselineSnapshot != null) {
                        when (val updateResult = taskRepository.updateLocalTaskIfUnchanged(baselineSnapshot, candidate)) {
                            is ConditionalUpdateResult.Updated -> updateResult.task
                            ConditionalUpdateResult.StaleOrDeleted -> {
                                synchronized(saveLock) {
                                    if (activeSaveToken == saveToken) {
                                        _uiState.update {
                                            it.copy(
                                                validationErrors = listOf(
                                                    "Task changed while you were editing. Reopen it to avoid overwriting newer changes.",
                                                ),
                                                validationErrorEventId = it.validationErrorEventId + 1,
                                            )
                                        }
                                    }
                                }
                                return@launch
                            }
                        }
                    } else {
                        taskRepository.upsertLocalTask(candidate)
                    }
                    synchronized(loadLock) {
                        loadedBaseline = saved
                        loadedDraftSnapshot = savedDraftSnapshot
                    }
                    reminderScheduler.scheduleTaskReminders(saved)
                    val syncConfig = settingsRepository.getSyncConfig()
                    if (syncConfig.mode != SyncMode.LOCAL_ONLY) {
                        try {
                            when (val outcome = syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)) {
                                is SyncOutcome.Success -> Unit
                                is SyncOutcome.PartialConflict -> {
                                    syncStatusTracker.recordError(
                                        rawMessage = outcome.message,
                                        fallback = "Task saved locally, but sync reported conflicts.",
                                    )
                                }
                                is SyncOutcome.Failure -> {
                                    syncStatusTracker.recordError(
                                        rawMessage = outcome.reason,
                                        fallback = "Task saved locally, but sync failed.",
                                    )
                                }
                            }
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            syncStatusTracker.recordThrowable(
                                throwable = t,
                                fallback = "Task saved locally, but sync failed.",
                            )
                        }
                    }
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
                                    validationErrorEventId = it.validationErrorEventId + 1,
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
            if (!state.isEditingExisting || state.taskId.isBlank() || state.deletedSuccessfully) return
            inFlightSave = true
            targetTaskId = state.taskId
            activeSaveToken = ++saveToken
            _uiState.update { it.copy(isSaving = true, isDeleting = true, validationErrors = emptyList()) }
        }

        var launched = false
        try {
            val job = viewModelScope.launch(ioDispatcher) {
                try {
                    reminderScheduler.cancelTaskReminders(targetTaskId)
                    taskRepository.deleteLocalTask(targetTaskId)
                    val syncConfig = settingsRepository.getSyncConfig()
                    if (syncConfig.mode != SyncMode.LOCAL_ONLY) {
                        try {
                            when (val outcome = syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)) {
                                is SyncOutcome.Success -> Unit
                                is SyncOutcome.PartialConflict -> {
                                    syncStatusTracker.recordError(
                                        rawMessage = outcome.message,
                                        fallback = "Task deleted locally, but sync reported conflicts.",
                                    )
                                }
                                is SyncOutcome.Failure -> {
                                    syncStatusTracker.recordError(
                                        rawMessage = outcome.reason,
                                        fallback = "Task deleted locally, but sync failed.",
                                    )
                                }
                            }
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            syncStatusTracker.recordThrowable(
                                throwable = t,
                                fallback = "Task deleted locally, but sync failed.",
                            )
                        }
                    }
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
                                    validationErrorEventId = it.validationErrorEventId + 1,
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

    fun clearValidationErrors() {
        _uiState.update { it.copy(validationErrors = emptyList()) }
    }

    fun hasUnsavedChanges(): Boolean {
        val state = _uiState.value
        val baseline = loadedDraftSnapshot ?: return false
        if (!state.isInitialized || state.savedSuccessfully || state.deletedSuccessfully) return false
        return state.toDraftSnapshot() != baseline
    }

    private data class EditorDraftSnapshot(
        val summary: String,
        val description: String,
        val status: TaskStatus,
        val completedAt: Instant?,
        val percentComplete: Int,
        val priority: Int,
        val dtStart: Instant?,
        val due: Instant?,
        val categories: List<String>,
        val categoryInput: String,
        val recurrenceFrequency: RecurrenceFrequency?,
        val recurrenceInterval: Int,
        val recurrenceByDay: List<String>,
        val recurrenceCount: Int?,
        val recurrenceUntil: Instant?,
        val recurrenceByMonthDay: List<Int>,
        val recurrenceByMonth: List<Int>,
        val recurrenceExtraParts: Map<String, String>,
        val exDates: List<Instant>,
        val rDates: List<Instant>,
        val parentUid: String?,
        val reminders: List<TaskReminder>,
    )

    private fun TaskEditorUiState.toDraftSnapshot(): EditorDraftSnapshot = EditorDraftSnapshot(
        summary = summary,
        description = description,
        status = status,
        completedAt = completedAt,
        percentComplete = percentComplete,
        priority = priority,
        dtStart = dtStart,
        due = due,
        categories = categories,
        categoryInput = categoryInput,
        recurrenceFrequency = recurrenceFrequency,
        recurrenceInterval = recurrenceInterval,
        recurrenceByDay = recurrenceByDay,
        recurrenceCount = recurrenceCount,
        recurrenceUntil = recurrenceUntil,
        recurrenceByMonthDay = recurrenceByMonthDay,
        recurrenceByMonth = recurrenceByMonth,
        recurrenceExtraParts = recurrenceExtraParts,
        exDates = exDates,
        rDates = rDates,
        parentUid = parentUid,
        reminders = reminders,
    )
}
