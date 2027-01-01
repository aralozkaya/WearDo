package org.aralozkaya.weardo.feature.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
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
import org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
import org.aralozkaya.weardo.feature.di.InMemoryWatchSyncStatusTracker
import org.aralozkaya.weardo.feature.di.WatchSyncStatusSnapshot
import org.aralozkaya.weardo.feature.sync.WatchWidgetRefresher
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.ComplicationOption
import org.aralozkaya.weardo.shared.model.DisplayFormatters
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TaskValidation
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.aralozkaya.weardo.shared.model.TileLayoutOption
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WearSyncWorkConstants
import java.time.Instant

data class WatchSettingsUiState(
    val appSettings: AppSettings = AppSettings(),
    val syncConfig: SyncConfig = SyncConfig(),
    val syncStatus: WatchSyncStatusSnapshot = WatchSyncStatusSnapshot(),
    val canScheduleExactAlarms: Boolean = true,
    val isLoading: Boolean = true,
    val isSyncing: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

class WatchSettingsViewModel(
    private val settingsRepository: SettingsRepository,
    private val taskRepository: TaskRepository,
    private val syncCoordinator: SyncCoordinator,
    private val reminderScheduler: WatchReminderSchedulerContract,
    private val widgetRefresher: WatchWidgetRefresher,
    private val syncStatusTracker: InMemoryWatchSyncStatusTracker,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowProvider: () -> Instant = { Instant.now() },
) : ViewModel() {

    private sealed interface PeriodicSyncCommand {
        data class Enable(val intervalMinutes: Int) : PeriodicSyncCommand
        data object Disable : PeriodicSyncCommand
    }

    private val settingsMutex = Mutex()
    private val periodicSyncCommands = Channel<PeriodicSyncCommand>(Channel.UNLIMITED)
    private val exactAlarmAllowedFlow = MutableStateFlow(reminderScheduler.canScheduleExactAlarms())
    private val isSyncingFlow = MutableStateFlow(false)
    private val statusMessageFlow = MutableStateFlow<String?>(null)
    private val errorMessageFlow = MutableStateFlow<String?>(null)
    private val statusLock = Any()
    private var statusEpoch = 0L
    private val syncLock = Any()
    private var syncActive = false
    private var syncToken = 0L
    private var pendingManualSyncTrigger: SyncTrigger? = null

    init {
        viewModelScope.launch(ioDispatcher) {
            for (command in periodicSyncCommands) {
                try {
                    when (command) {
                        is PeriodicSyncCommand.Enable -> {
                            val safeInterval = command.intervalMinutes
                            settingsRepository.updateSyncConfig {
                                it.copy(
                                    periodicSyncEnabled = true,
                                    periodicIntervalMinutes = safeInterval,
                                )
                            }
                            syncCoordinator.schedulePeriodicSync(safeInterval)
                            syncStatusTracker.recordPeriodicScheduled(true)
                            publishStatus("Auto sync every ${DisplayFormatters.formatSyncIntervalLabel(safeInterval)}")
                        }
                        PeriodicSyncCommand.Disable -> {
                            settingsRepository.updateSyncConfig { it.copy(periodicSyncEnabled = false) }
                            syncCoordinator.cancelPeriodicSync()
                            syncStatusTracker.recordPeriodicScheduled(false)
                            publishStatus("Auto sync off")
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    val fallback = if (command is PeriodicSyncCommand.Enable) {
                        "Failed to schedule periodic sync."
                    } else {
                        "Failed to cancel periodic sync."
                    }
                    val err = ErrorMessageFormatter.fromThrowable(t, fallback)
                    publishStatus(err)
                    errorMessageFlow.value = err
                }
            }
        }
    }

    private data class SettingsRepoData(
        val appSettings: AppSettings,
        val syncConfig: SyncConfig,
    )

    private val repoFlow: Flow<SettingsRepoData?> = combine(
        settingsRepository.observeAppSettings().distinctUntilChanged(),
        settingsRepository.observeSyncConfig().distinctUntilChanged(),
    ) { appSettings, syncConfig ->
        SettingsRepoData(appSettings, syncConfig)
    }
        .distinctUntilChanged()
        .flowOn(ioDispatcher)
        .map<SettingsRepoData, SettingsRepoData?> { it }
        .onStart { emit(null) }

    val uiState: StateFlow<WatchSettingsUiState> = combine(
        repoFlow,
        syncStatusTracker.status,
        exactAlarmAllowedFlow,
        isSyncingFlow,
        combine(statusMessageFlow, errorMessageFlow) { m, e -> m to e },
    ) { repoData, syncStatus, exactAllowed, isSyncing, (status, error) ->
        WatchSettingsUiState(
            appSettings = repoData?.appSettings ?: AppSettings(),
            syncConfig = repoData?.syncConfig ?: SyncConfig(),
            syncStatus = syncStatus,
            canScheduleExactAlarms = exactAllowed,
            isLoading = repoData == null,
            isSyncing = isSyncing,
            statusMessage = status ?: syncStatus.lastSyncMessage,
            errorMessage = error ?: syncStatus.lastErrorMessage,
        )
    }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = run {
                val initialSyncStatus = syncStatusTracker.status.value
                WatchSettingsUiState(
                    syncStatus = initialSyncStatus,
                    canScheduleExactAlarms = exactAlarmAllowedFlow.value,
                    isLoading = true,
                    isSyncing = isSyncingFlow.value,
                    statusMessage = statusMessageFlow.value ?: initialSyncStatus.lastSyncMessage,
                    errorMessage = errorMessageFlow.value ?: initialSyncStatus.lastErrorMessage,
                )
            },
        )

    fun refreshExactAlarmCapability() {
        exactAlarmAllowedFlow.value = reminderScheduler.canScheduleExactAlarms()
    }

    fun setCompactWatchCards(compact: Boolean) {
        updateSettings { it.copy(compactWatchCards = compact) }
    }

    fun setHapticsEnabled(enabled: Boolean) {
        updateSettings { it.copy(hapticsEnabled = enabled) }
    }

    fun setShowCompletedTasks(show: Boolean) {
        updateSettings { it.copy(showCompletedTasks = show) }
    }

    fun setUseDynamicColor(enabled: Boolean) {
        updateSettings { it.copy(useDynamicColor = enabled) }
    }

    fun cycleSortOrder() {
        val values = TaskSortOrder.entries
        updateSettings { current ->
            val next = values[(current.sortOrder.ordinal + 1) % values.size]
            current.copy(sortOrder = next)
        }
    }

    fun setSortOrder(sortOrder: TaskSortOrder) {
        updateSettings { it.copy(sortOrder = sortOrder) }
    }

    fun cycleThemeMode() {
        val values = ThemeMode.entries
        updateSettings { current ->
            val next = values[(current.themeMode.ordinal + 1) % values.size]
            current.copy(themeMode = next)
        }
    }

    fun setThemeMode(themeMode: ThemeMode) {
        updateSettings { it.copy(themeMode = themeMode) }
    }

    fun setDefaultPriority(priority: Int) {
        updateSettings { it.copy(defaultPriority = TaskValidation.clampPriority(priority)) }
    }

    fun setDefaultReminderMinutes(minutes: Int) {
        updateSettings { it.copy(defaultReminderMinutes = minutes.coerceAtLeast(0)) }
    }

    fun setDefaultTileLayout(layout: TileLayoutOption) {
        updateSettings { it.copy(defaultTileLayout = layout) }
    }

    fun cycleDefaultTileLayout() {
        val values = TileLayoutOption.entries
        updateSettings { current ->
            val next = values[(current.defaultTileLayout.ordinal + 1) % values.size]
            current.copy(defaultTileLayout = next)
        }
    }

    fun setDefaultComplicationOption(option: ComplicationOption) {
        updateSettings { it.copy(defaultComplicationOption = option) }
    }

    fun cycleDefaultComplicationOption() {
        val values = ComplicationOption.entries
        updateSettings { current ->
            val next = values[(current.defaultComplicationOption.ordinal + 1) % values.size]
            current.copy(defaultComplicationOption = next)
        }
    }

    private fun publishStatus(message: String?) {
        synchronized(statusLock) {
            statusEpoch++
            statusMessageFlow.value = message
        }
    }

    private fun clearStatusIfUnchanged(epochAtStart: Long) {
        synchronized(statusLock) {
            if (statusEpoch == epochAtStart) {
                statusMessageFlow.value = null
            }
        }
    }

    private fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val epochAtStart = synchronized(statusLock) { statusEpoch }
        viewModelScope.launch(ioDispatcher) {
            try {
                var succeeded = false
                settingsMutex.withLock {
                    try {
                        settingsRepository.updateAppSettings(transform)
                        clearStatusIfUnchanged(epochAtStart)
                        succeeded = true
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val err = ErrorMessageFormatter.fromThrowable(t, "Failed to update settings.")
                        publishStatus(err)
                        errorMessageFlow.value = err
                    }
                }
                if (succeeded) {
                    widgetRefresher.refreshAll()
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val err = ErrorMessageFormatter.fromThrowable(t, "Failed to update settings.")
                publishStatus(err)
                errorMessageFlow.value = err
            }
        }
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
                        publishStatus(null)
                        val config = settingsRepository.getSyncConfig()
                        if (config.mode == SyncMode.LOCAL_ONLY && config.serverUrl.isBlank()) {
                            val msg = "Set up sync in WearDoCompanion first."
                            publishStatus(msg)
                            syncStatusTracker.recordSyncResult(msg, nowProvider())
                        } else {
                            val preSeq = syncStatusTracker.status.value.updateSeq
                            when (val outcome = syncCoordinator.syncNow(currentTrigger)) {
                                is SyncOutcome.Success -> {
                                    val msg = "Synced ${outcome.pulledTasks} pulled, ${outcome.pushedMutations} pushed"
                                    val hookHandled = syncStatusTracker.status.value.updateSeq != preSeq
                                    if (!hookHandled) {
                                        reminderScheduler.syncSchedulesFromSource {
                                            taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                                        }
                                        widgetRefresher.refreshAll()
                                        syncStatusTracker.recordSyncResult(msg, nowProvider())
                                    }
                                    errorMessageFlow.value = null
                                    publishStatus(msg)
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
                                    publishStatus(msg)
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

    fun schedulePeriodicSync(intervalMinutes: Int) {
        val safeInterval = intervalMinutes.coerceAtLeast(WearSyncWorkConstants.MIN_PERIODIC_INTERVAL_MINUTES.toInt())
        periodicSyncCommands.trySend(PeriodicSyncCommand.Enable(safeInterval))
    }

    fun cancelPeriodicSync() {
        periodicSyncCommands.trySend(PeriodicSyncCommand.Disable)
    }

    fun openExactAlarmSettings(context: Context) {
        runCatching {
            context.startActivity(reminderScheduler.buildExactAlarmSettingsIntent())
        }
    }

    fun clearStatusMessage() {
        publishStatus(null)
    }

    fun clearErrorMessage() {
        val currentLocal = errorMessageFlow.value
        val currentTracker = syncStatusTracker.status.value.lastErrorMessage
        val activeError = currentLocal ?: currentTracker
        if (activeError != null && statusMessageFlow.value == activeError) {
            publishStatus(null)
        }
        errorMessageFlow.value = null
        syncStatusTracker.clearSyncError()
    }
}
