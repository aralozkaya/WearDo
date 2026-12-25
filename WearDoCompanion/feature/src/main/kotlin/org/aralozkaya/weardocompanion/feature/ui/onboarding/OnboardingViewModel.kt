package org.aralozkaya.weardocompanion.feature.ui.onboarding

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardo.shared.sync.Davx5SetupHelper
import org.aralozkaya.weardo.shared.sync.DmfsAvailability
import org.aralozkaya.weardo.shared.sync.DmfsTaskList
import org.aralozkaya.weardo.shared.sync.DmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallCoordinator
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallState

enum class OnboardingStep {
    SYNC_MODE,
    PERMISSIONS,
    WATCH_FINISH,
}

data class OnboardingUiState(
    val step: OnboardingStep = OnboardingStep.SYNC_MODE,
    val mode: SyncMode = SyncMode.LOCAL_ONLY,
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val discoveredDirectories: List<CalDavDirectory> = emptyList(),
    val selectedCollectionUrls: Set<String> = emptySet(),
    val dmfsAvailability: DmfsAvailability? = null,
    val dmfsTaskLists: List<DmfsTaskList> = emptyList(),
    val isDiscovering: Boolean = false,
    val isCheckingDmfs: Boolean = false,
    val isSavingSync: Boolean = false,
    val relayFallbackEnabled: Boolean = false,
    val isFinishing: Boolean = false,
    val canScheduleExactAlarms: Boolean = true,
    val watchInstallState: WatchInstallState = WatchInstallState.Idle,
    val errorMessage: String? = null,
    val statusMessage: String? = null,
    val completed: Boolean = false,
)

class OnboardingViewModel(
    private val settingsRepository: SettingsRepository,
    private val calDavClient: CalDavClient,
    private val dmfsTasksBridge: DmfsTasksBridge,
    private val wearDataLayerClient: WearDataLayerClient,
    private val syncCoordinator: SyncCoordinator,
    private val reminderScheduler: ReminderScheduler,
    private val watchInstallCoordinator: WatchInstallCoordinator,
    private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        OnboardingUiState(
            canScheduleExactAlarms = reminderScheduler.canScheduleExactAlarms(),
            watchInstallState = watchInstallCoordinator.state.value,
        ),
    )
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            watchInstallCoordinator.state.collect { watchState ->
                _uiState.update { it.copy(watchInstallState = watchState) }
            }
        }
    }

    fun selectMode(mode: SyncMode) {
        val normalized = if (mode == SyncMode.DAVX5_RELAY) SyncMode.DAVX5_PROVIDER else mode
        _uiState.update { it.copy(mode = normalized, errorMessage = null, statusMessage = null) }
        if (normalized == SyncMode.DAVX5_PROVIDER) {
            refreshDmfsStatus()
        }
    }

    fun updateRelayFallbackEnabled(enabled: Boolean) {
        _uiState.update { it.copy(relayFallbackEnabled = enabled) }
    }

    fun updateServerUrl(url: String) {
        _uiState.update { it.copy(serverUrl = url, errorMessage = null) }
    }

    fun updateUsername(username: String) {
        _uiState.update { it.copy(username = username, errorMessage = null) }
    }

    fun updatePassword(password: String) {
        _uiState.update { it.copy(password = password, errorMessage = null) }
    }

    fun toggleDirectorySelection(url: String) {
        _uiState.update { state ->
            val next = if (url in state.selectedCollectionUrls) {
                state.selectedCollectionUrls - url
            } else {
                state.selectedCollectionUrls + url
            }
            state.copy(selectedCollectionUrls = next)
        }
    }

    fun discoverDirectories() {
        val state = _uiState.value
        val url = state.serverUrl.trim()
        if (url.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "Enter a CalDAV server URL before discovering directories.") }
            return
        }
        _uiState.update { it.copy(isDiscovering = true, errorMessage = null, statusMessage = null) }
        viewModelScope.launch(ioDispatcher) {
            try {
                val discovered = calDavClient.discoverVTodoDirectories(
                    principalOrHomeUrl = url,
                    credentials = CalDavCredentials(state.username, state.password),
                )
                settingsRepository.saveDirectoriesFor(
                    settingsRepository.getSyncConfig().copy(
                        mode = SyncMode.DIRECT_CALDAV, serverUrl = url,
                        username = state.username, password = state.password,
                    ),
                    discovered,
                )
                _uiState.update { current ->
                    val nextSelected = if (current.selectedCollectionUrls.isEmpty()) {
                        discovered.map { it.url }.toSet()
                    } else {
                        current.selectedCollectionUrls.intersect(discovered.map { it.url }.toSet())
                    }
                    current.copy(
                        discoveredDirectories = discovered,
                        selectedCollectionUrls = nextSelected,
                        statusMessage = if (discovered.isEmpty()) {
                            "No task-capable directories found on server."
                        } else {
                            "Found ${discovered.size} task directory(ies)."
                        },
                    )
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _uiState.update {
                    it.copy(
                        errorMessage = ErrorMessageFormatter.fromThrowable(t, "Failed discovering CalDAV directories."),
                    )
                }
            } finally {
                _uiState.update { it.copy(isDiscovering = false) }
            }
        }
    }

    fun refreshDmfsStatus() {
        _uiState.update { it.copy(isCheckingDmfs = true) }
        viewModelScope.launch(ioDispatcher) {
            try {
                val availability = dmfsTasksBridge.checkAvailability()
                val lists = if (availability == DmfsAvailability.Available) {
                    runCatching { dmfsTasksBridge.fetchAllTasks().taskLists }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                _uiState.update {
                    it.copy(dmfsAvailability = availability, dmfsTaskLists = lists)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _uiState.update {
                    it.copy(
                        dmfsAvailability = DmfsAvailability.ProviderMissing,
                        dmfsTaskLists = emptyList(),
                        errorMessage = ErrorMessageFormatter.fromThrowable(t, "Failed checking DAVx⁵ task provider."),
                    )
                }
            } finally {
                _uiState.update { it.copy(isCheckingDmfs = false) }
            }
        }
    }

    fun launchDavx5Setup(context: Context) {
        val state = _uiState.value
        val launched = Davx5SetupHelper.launchDavx5Login(
            context = context,
            serverUrl = state.serverUrl,
            username = state.username,
            password = state.password,
        )
        _uiState.update {
            if (launched) {
                it.copy(statusMessage = "Opened DAVx⁵ setup.", errorMessage = null)
            } else {
                it.copy(errorMessage = "DAVx⁵ is not installed or setup screen could not be opened.")
            }
        }
    }

    fun saveSyncAndAdvance() {
        val state = _uiState.value
        if (state.isSavingSync) return
        if (state.mode == SyncMode.DIRECT_CALDAV && state.serverUrl.trim().isEmpty()) {
            _uiState.update { it.copy(errorMessage = "Enter a CalDAV server URL or choose another mode.") }
            return
        }
        _uiState.update { it.copy(isSavingSync = true, errorMessage = null, statusMessage = null) }
        viewModelScope.launch(ioDispatcher) {
            try {
                val newConfig = SyncConfig(
                    mode = state.mode,
                    serverUrl = state.serverUrl.trim(),
                    username = state.username,
                    password = state.password,
                    selectedCollectionUrls = state.selectedCollectionUrls.toList().sorted(),
                    periodicIntervalMinutes = 30,
                    relayFallbackEnabled = state.mode.isCompanionBridgeOnly() && state.relayFallbackEnabled,
                )
                settingsRepository.updateSyncConfig { newConfig }
                if (!newConfig.relayFallbackEnabled) {
                    val withdrawal = settingsRepository.pendingRelayWithdrawal()
                    val configCleared = wearDataLayerClient.clearSyncConfig()
                    val tasksCleared = wearDataLayerClient.clearTasksSnapshot()
                    if (!configCleared || !tasksCleared) {
                        _uiState.update { it.copy(errorMessage = "Sharing is off. Could not confirm removal of previous watch data.") }
                    } else if (withdrawal != null) {
                        settingsRepository.confirmRelayWithdrawal(withdrawal)
                    }
                }
                if (newConfig.mode.isCompanionBridgeOnly()) {
                    runCatching { reminderScheduler.syncSchedules(emptyList()) }
                }
                if (newConfig.mode == SyncMode.LOCAL_ONLY) {
                    syncCoordinator.cancelPeriodicSync()
                } else {
                    syncCoordinator.schedulePeriodicSync(newConfig.periodicIntervalMinutes)
                    if (newConfig.relayFallbackEnabled) {
                        runCatching { wearDataLayerClient.pushSyncConfig(newConfig.copy(password = "")) }
                    }
                    when (val outcome = syncCoordinator.syncNow(SyncTrigger.CONFIG_PUSH)) {
                        is SyncOutcome.Failure -> {
                            val normalized = ErrorMessageFormatter.normalizeUserError(
                                rawMessage = outcome.reason,
                                fallback = "Initial sync failed.",
                            )
                            _uiState.update {
                                it.copy(errorMessage = "Saved configuration, but initial sync failed: $normalized")
                            }
                        }
                        is SyncOutcome.PartialConflict -> {
                            val normalized = ErrorMessageFormatter.normalizeUserError(
                                rawMessage = outcome.message,
                                fallback = "Sync conflicts detected.",
                            )
                            _uiState.update {
                                it.copy(statusMessage = "Saved. Initial sync reported conflicts: $normalized")
                            }
                        }
                        is SyncOutcome.Success -> Unit
                    }
                }
                _uiState.update { it.copy(step = OnboardingStep.PERMISSIONS) }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _uiState.update {
                    it.copy(
                        errorMessage = ErrorMessageFormatter.fromThrowable(t, "Failed saving sync configuration."),
                    )
                }
            } finally {
                _uiState.update { it.copy(isSavingSync = false) }
            }
        }
    }

    fun goToStep(step: OnboardingStep) {
        _uiState.update { it.copy(step = step, errorMessage = null) }
        if (step == OnboardingStep.PERMISSIONS) {
            refreshExactAlarmCapability()
            if (_uiState.value.mode.isCompanionBridgeOnly()) {
                refreshDmfsStatus()
            }
        }
    }

    fun refreshExactAlarmCapability() {
        _uiState.update { it.copy(canScheduleExactAlarms = reminderScheduler.canScheduleExactAlarms()) }
    }

    fun openExactAlarmSettings(context: Context) {
        runCatching {
            context.startActivity(reminderScheduler.buildExactAlarmSettingsIntent())
        }
    }

    fun checkWatchInstall() {
        viewModelScope.launch(ioDispatcher) {
            try {
                watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = true)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _uiState.update {
                    it.copy(
                        errorMessage = ErrorMessageFormatter.fromThrowable(t, "Failed checking watch installation."),
                    )
                }
            }
        }
    }

    fun dismissWatchInstall() {
        watchInstallCoordinator.dismissPrompt()
    }

    fun skipOnboarding() {
        if (_uiState.value.isFinishing) return
        _uiState.update { it.copy(isFinishing = true, errorMessage = null) }
        viewModelScope.launch(ioDispatcher) {
            try {
                settingsRepository.updateAppSettings { it.copy(onboardingCompleted = true) }
                _uiState.update { it.copy(completed = true) }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _uiState.update {
                    it.copy(errorMessage = ErrorMessageFormatter.fromThrowable(t, "Failed finishing setup."))
                }
            } finally {
                _uiState.update { it.copy(isFinishing = false) }
            }
        }
    }

    fun finishOnboarding() {
        if (_uiState.value.isFinishing) return
        _uiState.update { it.copy(isFinishing = true, errorMessage = null) }
        viewModelScope.launch(ioDispatcher) {
            try {
                val config = settingsRepository.getSyncConfig()
                if (config.mode != SyncMode.LOCAL_ONLY) {
                    syncCoordinator.schedulePeriodicSync(config.periodicIntervalMinutes)
                }
                settingsRepository.updateAppSettings { it.copy(onboardingCompleted = true) }
                _uiState.update { it.copy(completed = true) }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _uiState.update {
                    it.copy(errorMessage = ErrorMessageFormatter.fromThrowable(t, "Failed completing onboarding."))
                }
            } finally {
                _uiState.update { it.copy(isFinishing = false) }
            }
        }
    }

    fun clearErrorMessage() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }
}
