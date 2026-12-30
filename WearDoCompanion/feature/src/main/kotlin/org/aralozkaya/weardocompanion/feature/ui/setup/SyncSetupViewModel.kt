package org.aralozkaya.weardocompanion.feature.ui.setup

import android.content.Context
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler
import org.aralozkaya.weardo.shared.sync.Davx5SetupHelper
import org.aralozkaya.weardo.shared.sync.DmfsAvailability
import org.aralozkaya.weardo.shared.sync.DmfsTaskList
import org.aralozkaya.weardo.shared.sync.DmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardo.shared.sync.WearSyncWorkConstants

data class SyncSetupUiState(
    val mode: SyncMode = SyncMode.LOCAL_ONLY,
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val discoveredDirectories: List<CalDavDirectory> = emptyList(),
    val selectedCollectionUrls: Set<String> = emptySet(),
    val periodicIntervalMinutes: Int = 30,
    val relayFallbackEnabled: Boolean = false,
    val dmfsAvailability: DmfsAvailability? = null,
    val dmfsTaskLists: List<DmfsTaskList> = emptyList(),
    val isDiscovering: Boolean = false,
    val isCheckingDmfs: Boolean = false,
    val isSavingAndSyncing: Boolean = false,
    val isPushingToWatch: Boolean = false,
    val isLoaded: Boolean = false,
    val isInitialized: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

class SyncSetupViewModel(
    private val settingsRepository: SettingsRepository,
    private val taskRepository: TaskRepository,
    private val calDavClient: CalDavClient,
    private val dmfsTasksBridge: DmfsTasksBridge,
    private val wearDataLayerClient: WearDataLayerClient,
    private val syncCoordinator: SyncCoordinator,
    private val ioDispatcher: CoroutineDispatcher,
    private val reminderScheduler: ReminderScheduler? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SyncSetupUiState())
    val uiState: StateFlow<SyncSetupUiState> = _uiState.asStateFlow()

    private val dmfsRefreshToken = AtomicLong(0L)
    private val dmfsLock = Any()

    private val discoverMutex = Mutex()
    private val discoverLock = Any()
    private var activeDiscoverCount = 0
    private var discoverToken = 0L
    private var cachedDiscoveredForAccount: Pair<Pair<String, String>, List<CalDavDirectory>>? = null

    private fun accountKey(serverUrl: String, username: String): Pair<String, String> =
        serverUrl.trim() to username

    private val saveSyncMutex = Mutex()
    private val saveSyncLock = Any()
    private var activeSaveSyncCount = 0
    private var saveSyncToken = 0L

    private val pushMutex = Mutex()
    private val pushLock = Any()
    private var activePushCount = 0
    private var pushToken = 0L

    @Volatile
    private var userModifiedMode = false

    @Volatile
    private var userModifiedServerUrl = false

    @Volatile
    private var userModifiedUsername = false

    @Volatile
    private var userModifiedPassword = false

    @Volatile
    private var userModifiedCollections = false

    @Volatile
    private var userModifiedInterval = false

    @Volatile
    private var userModifiedRelayFallback = false

    init {
        loadCurrentConfig()
    }

    fun loadCurrentConfig() {
        viewModelScope.launch(ioDispatcher) {
            try {
                val config = settingsRepository.getSyncConfig()
                val directories = settingsRepository.observeDirectories().first()
                val normalizedMode = if (config.mode == SyncMode.DAVX5_RELAY) {
                    SyncMode.DAVX5_PROVIDER
                } else {
                    config.mode
                }
                _uiState.update { current ->
                    val effectiveServerUrl = if (userModifiedServerUrl) current.serverUrl else config.serverUrl
                    val effectiveUsername = if (userModifiedUsername) current.username else config.username
                    val accountMatchesLoaded =
                        accountKey(effectiveServerUrl, effectiveUsername) == accountKey(config.serverUrl, config.username)
                    current.copy(
                        mode = if (userModifiedMode) current.mode else normalizedMode,
                        serverUrl = effectiveServerUrl,
                        username = effectiveUsername,
                        password = if (userModifiedPassword) current.password else config.password,
                        discoveredDirectories = when {
                            current.discoveredDirectories.isNotEmpty() -> current.discoveredDirectories
                            accountMatchesLoaded -> directories
                            else -> emptyList()
                        },
                        selectedCollectionUrls = when {
                            userModifiedCollections -> current.selectedCollectionUrls
                            accountMatchesLoaded -> config.selectedCollectionUrls.toSet()
                            else -> emptySet()
                        },
                        periodicIntervalMinutes = if (userModifiedInterval) {
                            current.periodicIntervalMinutes
                        } else {
                            config.periodicIntervalMinutes.coerceAtLeast(15)
                        },
                        relayFallbackEnabled = if (userModifiedRelayFallback) {
                            current.relayFallbackEnabled
                        } else {
                            config.relayFallbackEnabled
                        },
                        isLoaded = true,
                        isInitialized = true,
                    )
                }
                refreshDmfsStatus()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _uiState.update {
                    it.copy(
                        isLoaded = true,
                        isInitialized = false,
                        errorMessage = ErrorMessageFormatter.fromThrowable(t, "Failed loading sync configuration."),
                    )
                }
            }
        }
    }

    fun selectMode(mode: SyncMode) {
        userModifiedMode = true
        val normalized = if (mode == SyncMode.DAVX5_RELAY) SyncMode.DAVX5_PROVIDER else mode
        _uiState.update { it.copy(mode = normalized, errorMessage = null, statusMessage = null) }
        if (normalized == SyncMode.DAVX5_PROVIDER) {
            refreshDmfsStatus()
        }
    }

    fun updateServerUrl(url: String) {
        userModifiedServerUrl = true
        synchronized(discoverLock) {
            _uiState.update { current ->
                val accountChanged = accountKey(current.serverUrl, current.username) != accountKey(url, current.username)
                if (accountChanged) {
                    discoverToken++
                    cachedDiscoveredForAccount = null
                    userModifiedCollections = true
                }
                current.copy(
                    serverUrl = url,
                    discoveredDirectories = if (accountChanged) emptyList() else current.discoveredDirectories,
                    selectedCollectionUrls = if (accountChanged) emptySet() else current.selectedCollectionUrls,
                    errorMessage = null,
                )
            }
        }
    }

    fun updateUsername(username: String) {
        userModifiedUsername = true
        synchronized(discoverLock) {
            _uiState.update { current ->
                val accountChanged = accountKey(current.serverUrl, current.username) != accountKey(current.serverUrl, username)
                if (accountChanged) {
                    discoverToken++
                    cachedDiscoveredForAccount = null
                    userModifiedCollections = true
                }
                current.copy(
                    username = username,
                    discoveredDirectories = if (accountChanged) emptyList() else current.discoveredDirectories,
                    selectedCollectionUrls = if (accountChanged) emptySet() else current.selectedCollectionUrls,
                    errorMessage = null,
                )
            }
        }
    }

    fun updatePassword(password: String) {
        userModifiedPassword = true
        _uiState.update { it.copy(password = password, errorMessage = null) }
    }

    fun toggleDirectorySelection(url: String) {
        userModifiedCollections = true
        _uiState.update { state ->
            val next = if (url in state.selectedCollectionUrls) {
                state.selectedCollectionUrls - url
            } else {
                state.selectedCollectionUrls + url
            }
            state.copy(selectedCollectionUrls = next)
        }
    }

    fun updateIntervalMinutes(minutes: Int) {
        userModifiedInterval = true
        val clamped = minutes.coerceAtLeast(WearSyncWorkConstants.MIN_PERIODIC_INTERVAL_MINUTES.toInt())
        _uiState.update { it.copy(periodicIntervalMinutes = clamped) }
    }

    fun updateRelayFallbackEnabled(enabled: Boolean) {
        userModifiedRelayFallback = true
        _uiState.update { it.copy(relayFallbackEnabled = enabled) }
    }

    fun discoverDirectories() {
        val activeToken: Long
        synchronized(discoverLock) {
            val initialUrl = _uiState.value.serverUrl.trim()
            if (initialUrl.isEmpty()) {
                _uiState.update { it.copy(errorMessage = "Enter a CalDAV server URL before discovering directories.") }
                return
            }
            activeDiscoverCount++
            activeToken = ++discoverToken
            _uiState.update { it.copy(isDiscovering = true, errorMessage = null, statusMessage = null) }
        }
        var cleanedUp = false
        fun finishDiscover(
            capturedAccount: Pair<String, String>? = null,
            discoveredResult: List<CalDavDirectory>? = null,
            pendingStatus: String? = null,
            pendingError: String? = null,
        ) {
            synchronized(discoverLock) {
                if (cleanedUp) return
                cleanedUp = true
                activeDiscoverCount = (activeDiscoverCount - 1).coerceAtLeast(0)
                val stillActive = activeDiscoverCount > 0
                val isLatest = activeToken == discoverToken
                _uiState.update { current ->
                    val accountStillMatches = capturedAccount == null ||
                        accountKey(current.serverUrl, current.username) == capturedAccount
                    val acceptResult = isLatest && accountStillMatches
                    val discovered = if (acceptResult) discoveredResult else null
                    if (discovered != null && capturedAccount != null) {
                        userModifiedCollections = true
                        cachedDiscoveredForAccount = capturedAccount to discovered
                    }
                    val nextSelected = if (discovered != null) {
                        if (current.selectedCollectionUrls.isEmpty()) {
                            discovered.map { it.url }.toSet()
                        } else {
                            current.selectedCollectionUrls.intersect(discovered.map { it.url }.toSet())
                        }
                    } else {
                        current.selectedCollectionUrls
                    }
                    current.copy(
                        discoveredDirectories = discovered ?: current.discoveredDirectories,
                        selectedCollectionUrls = nextSelected,
                        isDiscovering = stillActive,
                        statusMessage = if (acceptResult) {
                            when {
                                pendingStatus != null -> pendingStatus
                                pendingError != null -> null
                                else -> current.statusMessage
                            }
                        } else {
                            current.statusMessage
                        },
                        errorMessage = if (acceptResult) {
                            when {
                                pendingError != null -> pendingError
                                pendingStatus != null -> null
                                else -> current.errorMessage
                            }
                        } else {
                            current.errorMessage
                        },
                    )
                }
            }
        }
        var launched = false
        try {
            val job = viewModelScope.launch(ioDispatcher) {
                var capturedAccount: Pair<String, String>? = null
                var pendingStatus: String? = null
                var pendingError: String? = null
                var discoveredResult: List<CalDavDirectory>? = null
                try {
                    discoverMutex.withLock {
                        val state = _uiState.value
                        val url = state.serverUrl.trim()
                        if (url.isEmpty()) {
                            pendingError = "Enter a CalDAV server URL before discovering directories."
                            return@withLock
                        }
                        capturedAccount = accountKey(url, state.username)
                        val discovered = calDavClient.discoverVTodoDirectories(
                            principalOrHomeUrl = url,
                            credentials = CalDavCredentials(state.username, state.password),
                        )
                        discoveredResult = discovered
                        pendingStatus = if (discovered.isEmpty()) {
                            "No VTODO-capable directories found on server."
                        } else {
                            "Found ${discovered.size} VTODO-capable task directory(ies)."
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    pendingError = ErrorMessageFormatter.fromThrowable(t, "Failed discovering CalDAV directories.")
                } finally {
                    finishDiscover(
                        capturedAccount = capturedAccount,
                        discoveredResult = discoveredResult,
                        pendingStatus = pendingStatus,
                        pendingError = pendingError,
                    )
                }
            }
            launched = true
            if (job.isCancelled) {
                finishDiscover()
            }
        } finally {
            if (!launched) {
                finishDiscover()
            }
        }
    }

    fun refreshDmfsStatus() {
        val token = synchronized(dmfsLock) { dmfsRefreshToken.incrementAndGet() }
        _uiState.update { it.copy(isCheckingDmfs = true) }
        viewModelScope.launch(ioDispatcher) {
            try {
                val availability = dmfsTasksBridge.checkAvailability()
                val lists = if (availability == DmfsAvailability.Available) {
                    try {
                        dmfsTasksBridge.fetchAllTasks().taskLists
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        emptyList()
                    }
                } else {
                    emptyList()
                }
                synchronized(dmfsLock) {
                    if (dmfsRefreshToken.get() == token) {
                        _uiState.update {
                            it.copy(
                                dmfsAvailability = availability,
                                dmfsTaskLists = lists,
                                isCheckingDmfs = false,
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                synchronized(dmfsLock) {
                    if (dmfsRefreshToken.get() == token) {
                        _uiState.update { current ->
                            val isDavx5Mode = current.mode == SyncMode.DAVX5_PROVIDER ||
                                current.mode == SyncMode.DAVX5_RELAY
                            current.copy(
                                dmfsAvailability = DmfsAvailability.ProviderMissing,
                                dmfsTaskLists = emptyList(),
                                isCheckingDmfs = false,
                                errorMessage = if (isDavx5Mode) {
                                    ErrorMessageFormatter.fromThrowable(t, "Failed checking DAVx⁵ task provider availability.")
                                } else {
                                    current.errorMessage
                                },
                            )
                        }
                    }
                }
            } finally {
                synchronized(dmfsLock) {
                    if (dmfsRefreshToken.get() == token) {
                        _uiState.update { it.copy(isCheckingDmfs = false) }
                    }
                }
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
                it.copy(statusMessage = "Opened DAVx⁵ account setup.", errorMessage = null)
            } else {
                it.copy(errorMessage = "DAVx⁵ is not installed or setup screen could not be opened.")
            }
        }
    }

    fun saveAndSync() {
        val activeToken: Long
        synchronized(saveSyncLock) {
            val snapshot = _uiState.value
            if (!snapshot.isInitialized) {
                return
            }
            val clampedInterval = snapshot.periodicIntervalMinutes
                .coerceAtLeast(WearSyncWorkConstants.MIN_PERIODIC_INTERVAL_MINUTES.toInt())

            if (snapshot.mode == SyncMode.DIRECT_CALDAV && snapshot.serverUrl.trim().isEmpty()) {
                _uiState.update { it.copy(errorMessage = "Server URL is required for Direct CalDAV sync.") }
                return
            }

            activeSaveSyncCount++
            activeToken = ++saveSyncToken
            _uiState.update {
                it.copy(
                    isSavingAndSyncing = true,
                    periodicIntervalMinutes = clampedInterval,
                    errorMessage = null,
                    statusMessage = null,
                )
            }
        }
        var cleanedUp = false
        fun finishSaveSync(
            pendingStatus: String? = null,
            pendingError: String? = null,
        ) {
            synchronized(saveSyncLock) {
                if (cleanedUp) return
                cleanedUp = true
                activeSaveSyncCount = (activeSaveSyncCount - 1).coerceAtLeast(0)
                val stillActive = activeSaveSyncCount > 0
                val isLatest = activeToken == saveSyncToken
                _uiState.update { current ->
                    current.copy(
                        isSavingAndSyncing = stillActive,
                        statusMessage = if (isLatest) {
                            when {
                                pendingStatus != null -> pendingStatus
                                pendingError != null -> null
                                else -> current.statusMessage
                            }
                        } else {
                            current.statusMessage
                        },
                        errorMessage = if (isLatest) {
                            when {
                                pendingError != null -> pendingError
                                pendingStatus != null -> null
                                else -> current.errorMessage
                            }
                        } else {
                            current.errorMessage
                        },
                    )
                }
            }
        }

        var launched = false
        try {
            val job = viewModelScope.launch(ioDispatcher) {
                var pendingStatus: String? = null
                var pendingError: String? = null
                try {
                    saveSyncMutex.withLock {
                        val state = _uiState.value
                        if (!state.isInitialized) return@withLock
                        val interval = state.periodicIntervalMinutes
                            .coerceAtLeast(WearSyncWorkConstants.MIN_PERIODIC_INTERVAL_MINUTES.toInt())
                        if (state.mode == SyncMode.DIRECT_CALDAV && state.serverUrl.trim().isEmpty()) {
                            pendingError = "Server URL is required for Direct CalDAV sync."
                            return@withLock
                        }
                        val newConfig = SyncConfig(
                            mode = state.mode,
                            serverUrl = state.serverUrl.trim(),
                            username = state.username,
                            password = state.password,
                            selectedCollectionUrls = state.selectedCollectionUrls.toList().sorted(),
                            periodicIntervalMinutes = interval,
                            relayFallbackEnabled = state.relayFallbackEnabled,
                        )
                        settingsRepository.updateSyncConfig { newConfig }
                        if (newConfig.mode == SyncMode.DIRECT_CALDAV) {
                            val dirsToPersist = synchronized(discoverLock) {
                                val cached = cachedDiscoveredForAccount
                                if (cached != null && cached.first == accountKey(newConfig.serverUrl, newConfig.username)) {
                                    cached.second
                                } else {
                                    null
                                }
                            }
                            if (dirsToPersist != null) {
                                settingsRepository.saveDirectoriesFor(newConfig, dirsToPersist)
                            }
                        }

                        if (newConfig.mode == SyncMode.DIRECT_CALDAV || newConfig.mode == SyncMode.LOCAL_ONLY ||
                            !newConfig.relayFallbackEnabled
                        ) {
                            val withdrawal = settingsRepository.pendingRelayWithdrawal()
                            val configCleared = wearDataLayerClient.clearSyncConfig()
                            val tasksCleared = wearDataLayerClient.clearTasksSnapshot()
                            if (!configCleared || !tasksCleared) {
                                pendingError = "Could not confirm removal of previously shared watch data."
                            } else if (withdrawal != null) {
                                settingsRepository.confirmRelayWithdrawal(withdrawal)
                            }
                        }
                        if (newConfig.mode.isCompanionBridgeOnly()) {
                            runCatching { reminderScheduler?.syncSchedules(emptyList()) }
                        } else {
                            reminderScheduler?.syncSchedules(
                                taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first(),
                            )
                        }
                        if (newConfig.mode == SyncMode.LOCAL_ONLY) {
                            syncCoordinator.cancelPeriodicSync()
                            pendingStatus = "Saved offline-only mode. Periodic sync disabled."
                            return@withLock
                        }

                        syncCoordinator.schedulePeriodicSync(interval)
                        val outcome = syncCoordinator.syncNow(SyncTrigger.CONFIG_PUSH)
                        try {
                            if (newConfig.mode != SyncMode.DIRECT_CALDAV && newConfig.relayFallbackEnabled) {
                                wearDataLayerClient.pushSyncConfig(newConfig.copy(password = ""))
                            }
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                        }

                        when (outcome) {
                            is SyncOutcome.Success -> {
                                pendingStatus =
                                    "Sync saved (${interval}m). Pulled ${outcome.pulledTasks}, pushed ${outcome.pushedMutations}."
                            }
                            is SyncOutcome.PartialConflict -> {
                                pendingStatus = ErrorMessageFormatter.normalizeUserError(
                                    rawMessage = outcome.message,
                                    fallback = "Sync saved with task conflicts.",
                                )
                            }
                            is SyncOutcome.Failure -> {
                                pendingError = ErrorMessageFormatter.normalizeUserError(
                                    rawMessage = outcome.reason,
                                    fallback = "Failed syncing with CalDAV server.",
                                )
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    pendingError = ErrorMessageFormatter.fromThrowable(t, "Failed saving sync configuration.")
                } finally {
                    finishSaveSync(pendingStatus = pendingStatus, pendingError = pendingError)
                }
            }
            launched = true
            if (job.isCancelled) {
                finishSaveSync()
            }
        } finally {
            if (!launched) {
                finishSaveSync()
            }
        }
    }

    fun pushConfigToWatch() {
        val activeToken: Long
        synchronized(pushLock) {
            if (!_uiState.value.isInitialized) return
            activePushCount++
            activeToken = ++pushToken
            _uiState.update { it.copy(isPushingToWatch = true, errorMessage = null, statusMessage = null) }
        }
        var cleanedUp = false
        fun finishPush(
            pendingStatus: String? = null,
            pendingError: String? = null,
        ) {
            synchronized(pushLock) {
                if (cleanedUp) return
                cleanedUp = true
                activePushCount = (activePushCount - 1).coerceAtLeast(0)
                val stillActive = activePushCount > 0
                val isLatest = activeToken == pushToken
                _uiState.update { current ->
                    current.copy(
                        isPushingToWatch = stillActive,
                        statusMessage = if (isLatest) {
                            when {
                                pendingStatus != null -> pendingStatus
                                pendingError != null -> null
                                else -> current.statusMessage
                            }
                        } else {
                            current.statusMessage
                        },
                        errorMessage = if (isLatest) {
                            when {
                                pendingError != null -> pendingError
                                pendingStatus != null -> null
                                else -> current.errorMessage
                            }
                        } else {
                            current.errorMessage
                        },
                    )
                }
            }
        }
        var launched = false
        try {
            val job = viewModelScope.launch(ioDispatcher) {
                var pendingStatus: String? = null
                var pendingError: String? = null
                try {
                    pushMutex.withLock {
                        val state = _uiState.value
                        if (!state.isInitialized) return@withLock
                        val config = SyncConfig(
                            mode = state.mode,
                            serverUrl = state.serverUrl.trim(),
                            username = state.username,
                            password = state.password,
                            selectedCollectionUrls = state.selectedCollectionUrls.toList().sorted(),
                            periodicIntervalMinutes = state.periodicIntervalMinutes.coerceAtLeast(15),
                            relayFallbackEnabled = state.relayFallbackEnabled,
                        )
                        val pushedConfig = wearDataLayerClient.pushSyncConfig(config.copy(password = ""))
                        val tasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                        val localOnly = config.mode == SyncMode.LOCAL_ONLY
                        val scopedTasks = tasks.filter { (it.collectionId == "local") == localOnly }
                        val dirs = if (localOnly) emptyList() else settingsRepository.observeDirectories().first()
                        // Manual publication reads the cache, not an authoritative server response.
                        val complete = if (localOnly) setOf("local") else emptySet()
                        val pushedSnapshot = wearDataLayerClient.publishTasksSnapshot(scopedTasks, dirs, complete)
                        if (pushedConfig) {
                            pendingStatus = if (pushedSnapshot) {
                                "Pushed sync configuration and ${scopedTasks.size} task(s) to paired watch."
                            } else {
                                "Pushed sync configuration to paired watch."
                            }
                        } else {
                            pendingError = "Paired watch unreachable via Wearable Data Layer."
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    pendingError = ErrorMessageFormatter.fromThrowable(t, "Failed pushing sync configuration to watch.")
                } finally {
                    finishPush(pendingStatus = pendingStatus, pendingError = pendingError)
                }
            }
            launched = true
            if (job.isCancelled) {
                finishPush()
            }
        } finally {
            if (!launched) {
                finishPush()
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
