package org.aralozkaya.weardocompanion.feature.ui.settings

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TaskValidation
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler
import org.aralozkaya.weardocompanion.feature.ics.IcsExportResult
import org.aralozkaya.weardocompanion.feature.ics.IcsFileService
import org.aralozkaya.weardocompanion.feature.ics.IcsImportResult
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallCoordinator
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallState

data class SettingsUiState(
    val appSettings: AppSettings = AppSettings(),
    val watchInstallState: WatchInstallState = WatchInstallState.Idle,
    val canScheduleExactAlarms: Boolean = true,
    val statusMessage: String? = null,
    val statusMessageEpoch: Long = 0L,
    val isImporting: Boolean = false,
    val isExporting: Boolean = false,
    val syncMode: SyncMode = SyncMode.LOCAL_ONLY,
)

class SettingsViewModel(
    private val settingsRepository: SettingsRepository,
    private val taskRepository: TaskRepository,
    private val icsFileService: IcsFileService,
    private val reminderScheduler: ReminderScheduler,
    private val watchInstallCoordinator: WatchInstallCoordinator,
    private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val settingsMutex = Mutex()
    private val exactAlarmAllowedFlow = MutableStateFlow(reminderScheduler.canScheduleExactAlarms())
    private val statusMessageFlow = MutableStateFlow<Pair<Long, String?>>(0L to null)
    private val isImportingFlow = MutableStateFlow(false)
    private val isExportingFlow = MutableStateFlow(false)
    private val statusLock = Any()
    private var statusEpoch = 0L

    val uiState: StateFlow<SettingsUiState> = combine(
        combine(
            settingsRepository.observeAppSettings(),
            watchInstallCoordinator.state,
            exactAlarmAllowedFlow,
            settingsRepository.observeSyncConfig(),
        ) { appSettings, watchState, exactAllowed, syncConfig ->
            SettingsBase(appSettings, watchState, exactAllowed, syncConfig.mode)
        },
        combine(
            statusMessageFlow,
            isImportingFlow,
            isExportingFlow,
        ) { statusEntry, isImporting, isExporting ->
            Triple(statusEntry, isImporting, isExporting)
        },
    ) { base, (statusEntry, isImporting, isExporting) ->
        SettingsUiState(
            appSettings = base.appSettings,
            watchInstallState = base.watchState,
            canScheduleExactAlarms = base.exactAllowed,
            statusMessage = statusEntry.second,
            statusMessageEpoch = statusEntry.first,
            isImporting = isImporting,
            isExporting = isExporting,
            syncMode = base.syncMode,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState(
            watchInstallState = watchInstallCoordinator.state.value,
            canScheduleExactAlarms = exactAlarmAllowedFlow.value,
            statusMessage = statusMessageFlow.value.second,
            statusMessageEpoch = statusMessageFlow.value.first,
            isImporting = isImportingFlow.value,
            isExporting = isExportingFlow.value,
        ),
    )

    private data class SettingsBase(
        val appSettings: AppSettings,
        val watchState: WatchInstallState,
        val exactAllowed: Boolean,
        val syncMode: SyncMode,
    )

    fun refreshExactAlarmCapability() {
        exactAlarmAllowedFlow.value = reminderScheduler.canScheduleExactAlarms()
    }

    fun setThemeMode(mode: ThemeMode) {
        updateSettings { it.copy(themeMode = mode) }
    }

    fun setUseDynamicColor(enabled: Boolean) {
        updateSettings { it.copy(useDynamicColor = enabled) }
    }

    fun setShowCompletedTasks(show: Boolean) {
        updateSettings { it.copy(showCompletedTasks = show) }
    }

    fun setSortOrder(sortOrder: TaskSortOrder) {
        updateSettings { it.copy(sortOrder = sortOrder) }
    }

    fun setDefaultPriority(priority: Int) {
        updateSettings { it.copy(defaultPriority = TaskValidation.clampPriority(priority)) }
    }

    fun setDefaultReminderMinutes(minutes: Int) {
        updateSettings { it.copy(defaultReminderMinutes = minutes.coerceAtLeast(0)) }
    }

    fun setHapticsEnabled(enabled: Boolean) {
        updateSettings { it.copy(hapticsEnabled = enabled) }
    }

    private fun publishStatus(message: String?) {
        synchronized(statusLock) {
            val nextEpoch = ++statusEpoch
            statusMessageFlow.value = nextEpoch to message
        }
    }

    private fun clearStatusIfUnchanged(epochAtStart: Long) {
        synchronized(statusLock) {
            if (statusEpoch == epochAtStart) {
                val nextEpoch = ++statusEpoch
                statusMessageFlow.value = nextEpoch to null
            }
        }
    }

    private fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val epochAtStart = synchronized(statusLock) { statusEpoch }
        viewModelScope.launch(ioDispatcher) {
            settingsMutex.withLock {
                try {
                    settingsRepository.updateAppSettings(transform)
                    clearStatusIfUnchanged(epochAtStart)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    publishStatus(t.message ?: "Failed to update settings")
                }
            }
        }
    }

    fun checkWatchInstall() {
        viewModelScope.launch(ioDispatcher) {
            try {
                watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = true)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                publishStatus(t.message ?: "Failed to check watch installation")
            }
        }
    }

    fun dismissWatchInstall() {
        watchInstallCoordinator.dismissPrompt()
    }

    fun openExactAlarmSettings(context: Context) {
        runCatching {
            context.startActivity(reminderScheduler.buildExactAlarmSettingsIntent())
        }
    }

    fun importIcs(uri: Uri) {
        viewModelScope.launch(ioDispatcher) {
            isImportingFlow.value = true
            try {
                settingsRepository.withAccountScope {
                    val config = settingsRepository.getSyncConfig()
                    if (config.mode.isCompanionBridgeOnly()) {
                        publishStatus("Import failed: disabled in DAVx⁵ companion bridge mode.")
                        return@withAccountScope
                    }
                    val collectionId = if (config.mode == SyncMode.LOCAL_ONLY) {
                        "local"
                    } else {
                        config.selectedCollectionUrls.firstOrNull() ?: "local"
                    }
                    when (val result = icsFileService.importFromUri(uri, collectionId)) {
                        is IcsImportResult.Imported -> {
                            if (settingsRepository.getSyncConfig().mode.isCompanionBridgeOnly()) {
                                reminderScheduler.syncSchedules(emptyList())
                            } else {
                                val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                                reminderScheduler.syncSchedules(allTasks)
                            }
                            publishStatus("Imported ${result.count} task(s) from .ics file.")
                        }
                        IcsImportResult.NoTasksFound ->
                            publishStatus("No VTODO tasks found in the selected .ics file.")
                        is IcsImportResult.Failed ->
                            publishStatus("Import failed: ${result.message}")
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                publishStatus("Import failed: ${t.message ?: "Unknown error"}")
            } finally {
                isImportingFlow.value = false
            }
        }
    }

    fun exportIcs(uri: Uri) {
        viewModelScope.launch(ioDispatcher) {
            isExportingFlow.value = true
            try {
                val tasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                when (val result = icsFileService.exportToUri(uri, tasks)) {
                    is IcsExportResult.Exported ->
                        publishStatus("Exported ${result.count} task(s) to .ics file.")
                    is IcsExportResult.Failed ->
                        publishStatus("Export failed: ${result.message}")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                publishStatus("Export failed: ${t.message ?: "Unknown error"}")
            } finally {
                isExportingFlow.value = false
            }
        }
    }

    fun clearStatusMessage() {
        publishStatus(null)
    }

    fun clearStatusMessage(epoch: Long) {
        clearStatusIfUnchanged(epoch)
    }
}
