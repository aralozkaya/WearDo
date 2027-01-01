package org.aralozkaya.weardo.feature.di

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import androidx.wear.tiles.TileService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.feature.alerts.WatchReminderScheduler
import org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
import org.aralozkaya.weardo.feature.complications.PlayServicesWatchComplicationUpdateRequester
import org.aralozkaya.weardo.feature.complications.WatchComplicationUpdateRequester
import org.aralozkaya.weardo.feature.sync.WatchDataLayerSyncHandler
import org.aralozkaya.weardo.feature.sync.WatchSyncStatusTracker
import org.aralozkaya.weardo.feature.sync.WatchWidgetRefresher
import org.aralozkaya.weardo.feature.tiles.CompactSummaryTileService
import org.aralozkaya.weardo.feature.tiles.FullPageTaskListTileService
import org.aralozkaya.weardo.feature.tiles.SimpleTaskListTileService
import org.aralozkaya.weardo.feature.tiles.SplitNextTasksTileService
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.data.db.WearDoDatabase
import org.aralozkaya.weardo.shared.data.repository.CredentialStore
import org.aralozkaya.weardo.shared.data.repository.DataStoreSettingsRepository
import org.aralozkaya.weardo.shared.data.repository.InMemoryCredentialStore
import org.aralozkaya.weardo.shared.data.repository.RoomTaskRepository
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.data.repository.TinkCredentialStore
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.PlayServicesWearDataLayerClient
import org.aralozkaya.weardo.shared.sync.PostSyncHook
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncWorkScheduler
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardo.shared.sync.WorkManagerSyncScheduler
import java.time.Instant

private val Context.wearDoWatchDataStore: DataStore<Preferences> by preferencesDataStore(name = "weardo_watch_prefs")

data class WatchSyncStatusSnapshot(
    val lastSyncedAt: Instant? = null,
    val lastSyncMessage: String? = null,
    val lastErrorMessage: String? = null,
    val isPeriodicScheduled: Boolean = false,
    val updateSeq: Long = 0L,
)

class InMemoryWatchSyncStatusTracker : WatchSyncStatusTracker {
    private val _status = MutableStateFlow(WatchSyncStatusSnapshot())
    val status: StateFlow<WatchSyncStatusSnapshot> = _status.asStateFlow()

    override fun recordSyncResult(message: String, at: Instant) {
        _status.update { current ->
            current.copy(
                lastSyncedAt = at,
                lastSyncMessage = message,
                lastErrorMessage = null,
                updateSeq = current.updateSeq + 1L,
            )
        }
    }

    fun recordSyncError(message: String) {
        val normalized = ErrorMessageFormatter.normalizeUserError(message, "Sync failed.")
        _status.update { current ->
            current.copy(
                lastSyncMessage = normalized,
                lastErrorMessage = normalized,
                updateSeq = current.updateSeq + 1L,
            )
        }
    }

    fun clearSyncError() {
        _status.update { current ->
            val activeError = current.lastErrorMessage ?: return@update current
            current.copy(
                lastSyncMessage = if (current.lastSyncMessage == activeError) null else current.lastSyncMessage,
                lastErrorMessage = null,
            )
        }
    }

    override fun recordPeriodicScheduled(scheduled: Boolean) {
        _status.update { current ->
            current.copy(isPeriodicScheduled = scheduled)
        }
    }

    override fun lastSyncedAt(): Instant? = _status.value.lastSyncedAt
    override fun lastSyncMessage(): String? = _status.value.lastSyncMessage
    override fun isPeriodicScheduled(): Boolean = _status.value.isPeriodicScheduled
}

class PlatformWatchWidgetRefresher(
    context: Context,
    private val complicationUpdateRequester: WatchComplicationUpdateRequester,
    private val scope: CoroutineScope? = null,
    private val coalesceWindowMs: Long = 250L,
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
) : WatchWidgetRefresher {
    private val appContext = context.applicationContext
    private val lock = Any()
    private var lastDispatchElapsedMs: Long = Long.MIN_VALUE
    private var isDispatching: Boolean = false
    private var trailingPending: Boolean = false
    private var trailingJob: Job? = null
    private val refreshScope: CoroutineScope by lazy {
        scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    override fun refreshAll() {
        val nowMs = elapsedRealtimeMs()
        val delayMs: Long? = synchronized(lock) {
            val elapsed = if (lastDispatchElapsedMs == Long.MIN_VALUE) {
                coalesceWindowMs
            } else {
                nowMs - lastDispatchElapsedMs
            }
            if (!isDispatching && elapsed >= coalesceWindowMs) {
                isDispatching = true
                trailingPending = false
                lastDispatchElapsedMs = nowMs
                null
            } else {
                trailingPending = true
                if (trailingJob?.isActive != true) {
                    (coalesceWindowMs - elapsed).coerceAtLeast(16L)
                } else {
                    -1L
                }
            }
        }
        if (delayMs == null) {
            try {
                dispatchPlatformUpdates()
            } finally {
                val shouldFlushTrailing = synchronized(lock) {
                    isDispatching = false
                    trailingPending && trailingJob?.isActive != true
                }
                if (shouldFlushTrailing) {
                    scheduleTrailingFlush(coalesceWindowMs)
                }
            }
        } else if (delayMs >= 0L) {
            scheduleTrailingFlush(delayMs)
        }
    }

    private fun scheduleTrailingFlush(waitMs: Long) {
        synchronized(lock) {
            if (trailingJob?.isActive == true) return
            trailingJob = refreshScope.launch {
                delay(waitMs)
                val shouldRun = synchronized(lock) {
                    trailingJob = null
                    if (trailingPending && !isDispatching) {
                        trailingPending = false
                        isDispatching = true
                        lastDispatchElapsedMs = elapsedRealtimeMs()
                        true
                    } else {
                        false
                    }
                }
                if (shouldRun) {
                    try {
                        dispatchPlatformUpdates()
                    } finally {
                        val reschedule = synchronized(lock) {
                            isDispatching = false
                            trailingPending
                        }
                        if (reschedule) {
                            scheduleTrailingFlush(coalesceWindowMs)
                        }
                    }
                }
            }
        }
    }

    private fun dispatchPlatformUpdates() {
        val tileServices = listOf(
            CompactSummaryTileService::class.java,
            SplitNextTasksTileService::class.java,
            FullPageTaskListTileService::class.java,
            SimpleTaskListTileService::class.java,
        )
        for (tileService in tileServices) {
            runCatching {
                TileService.getUpdater(appContext).requestUpdate(tileService)
            }
        }
        runCatching {
            complicationUpdateRequester.requestUpdateAll()
        }
    }
}

class WatchWidgetConfigUpdateQueue(
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
) {
    private class QueuedUpdate(
        val block: suspend () -> Unit,
        val result: CompletableDeferred<Throwable?>,
    )

    private val channel = Channel<QueuedUpdate>(Channel.UNLIMITED)

    init {
        scope.launch(ioDispatcher) {
            for (item in channel) {
                try {
                    item.block()
                    item.result.complete(null)
                } catch (ce: CancellationException) {
                    item.result.cancel(ce)
                    throw ce
                } catch (t: Throwable) {
                    item.result.complete(t)
                }
            }
        }
    }

    fun enqueue(block: suspend () -> Unit): Deferred<Throwable?> {
        val result = CompletableDeferred<Throwable?>()
        val sendResult = channel.trySend(QueuedUpdate(block, result))
        if (!sendResult.isSuccess) {
            result.complete(IllegalStateException("Widget configuration queue is unavailable."))
        }
        return result
    }
}

interface WearDoWatchContainer {
    val taskRepository: TaskRepository
    val settingsRepository: SettingsRepository
    val calDavClient: CalDavClient
    val wearDataLayerClient: WearDataLayerClient
    val workScheduler: SyncWorkScheduler
    val syncCoordinator: SyncCoordinator
    val reminderScheduler: WatchReminderSchedulerContract
    val complicationUpdateRequester: WatchComplicationUpdateRequester
    val widgetRefresher: WatchWidgetRefresher
    val syncStatusTracker: InMemoryWatchSyncStatusTracker
    val dataLayerSyncHandler: WatchDataLayerSyncHandler
    val widgetConfigUpdateQueue: WatchWidgetConfigUpdateQueue
        get() = error("widgetConfigUpdateQueue not provided")
    val ioDispatcher: CoroutineDispatcher
    val mainDispatcher: CoroutineDispatcher
    val receiverScope: CoroutineScope
}

interface WearDoWatchContainerProvider {
    val wearDoWatchContainer: WearDoWatchContainer
}

object WearDoWatchRuntime {
    @Volatile
    var containerProvider: ((Context) -> WearDoWatchContainer)? = null

    fun resolve(context: Context): WearDoWatchContainer? {
        val app = context.applicationContext
        if (app is WearDoWatchContainerProvider) {
            return app.wearDoWatchContainer
        }
        return containerProvider?.invoke(app)
    }
}

val LocalWearDoWatchContainer = staticCompositionLocalOf<WearDoWatchContainer> {
    error("LocalWearDoWatchContainer is not provided.")
}

fun createWatchPostSyncHook(
    taskRepository: TaskRepository,
    settingsRepository: SettingsRepository,
    reminderScheduler: WatchReminderSchedulerContract,
    widgetRefresher: WatchWidgetRefresher,
    syncStatusTracker: WatchSyncStatusTracker,
    nowProvider: () -> Instant = { Instant.now() },
): PostSyncHook = PostSyncHook { _, outcome ->
    when (outcome) {
        is SyncOutcome.Success -> {
            val config = settingsRepository.getSyncConfig()
            if (config.mode != SyncMode.LOCAL_ONLY || outcome.pulledTasks > 0 || outcome.pushedMutations > 0) {
                reminderScheduler.syncSchedulesFromSource {
                    taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                }
                widgetRefresher.refreshAll()
                syncStatusTracker.recordSyncResult(
                    message = "Synced: ${outcome.pulledTasks} pulled, ${outcome.pushedMutations} pushed",
                    at = nowProvider(),
                )
            }
        }
        is SyncOutcome.PartialConflict -> {
            reminderScheduler.syncSchedulesFromSource {
                taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            }
            widgetRefresher.refreshAll()
            syncStatusTracker.recordSyncResult(
                message = outcome.message,
                at = nowProvider(),
            )
        }
        is SyncOutcome.Failure -> {
            val normalizedReason = ErrorMessageFormatter.normalizeUserError(outcome.reason, "Sync failed.")
            if (syncStatusTracker is InMemoryWatchSyncStatusTracker) {
                syncStatusTracker.recordSyncError(normalizedReason)
            } else {
                syncStatusTracker.recordSyncResult(
                    message = normalizedReason,
                    at = nowProvider(),
                )
            }
        }
    }
}

class DefaultWearDoWatchContainer(
    context: Context,
    override val ioDispatcher: CoroutineDispatcher,
    override val mainDispatcher: CoroutineDispatcher,
) : WearDoWatchContainer {
    private val appContext = context.applicationContext

    private val database: WearDoDatabase by lazy {
        Room.databaseBuilder(appContext, WearDoDatabase::class.java, "weardo_watch.db")
            .fallbackToDestructiveMigration(dropAllTables = false)
            .build()
    }

    private val credentialStore: CredentialStore by lazy {
        runCatching { TinkCredentialStore.create(appContext, ioDispatcher) }
            .getOrElse { InMemoryCredentialStore() }
    }

    override val taskRepository: TaskRepository by lazy {
        RoomTaskRepository(database, ioDispatcher)
    }

    override val settingsRepository: SettingsRepository by lazy {
        DataStoreSettingsRepository(
            preferencesDataStore = appContext.wearDoWatchDataStore,
            credentialStore = credentialStore,
            directoryDao = database.directoryDao(),
            ioDispatcher = ioDispatcher,
        )
    }

    override val calDavClient: CalDavClient by lazy {
        CalDavClient(ioDispatcher = ioDispatcher)
    }

    override val wearDataLayerClient: WearDataLayerClient by lazy {
        PlayServicesWearDataLayerClient(appContext, ioDispatcher)
    }

    override val workScheduler: SyncWorkScheduler by lazy {
        WorkManagerSyncScheduler(appContext)
    }

    override val syncCoordinator: SyncCoordinator by lazy {
        DefaultSyncCoordinator(
            taskRepository = taskRepository,
            settingsRepository = settingsRepository,
            calDavClient = calDavClient,
            dmfsTasksBridge = null,
            wearDataLayerClient = wearDataLayerClient,
            workScheduler = workScheduler,
            ioDispatcher = ioDispatcher,
            postSyncHook = createWatchPostSyncHook(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                reminderScheduler = reminderScheduler,
                widgetRefresher = widgetRefresher,
                syncStatusTracker = syncStatusTracker,
            ),
            enableOutboundRelay = false,
        )
    }

    override val reminderScheduler: WatchReminderSchedulerContract by lazy {
        WatchReminderScheduler(
            context = appContext,
            ioDispatcher = ioDispatcher,
        )
    }

    override val complicationUpdateRequester: WatchComplicationUpdateRequester by lazy {
        PlayServicesWatchComplicationUpdateRequester(appContext)
    }

    override val widgetRefresher: WatchWidgetRefresher by lazy {
        PlatformWatchWidgetRefresher(
            context = appContext,
            complicationUpdateRequester = complicationUpdateRequester,
            scope = receiverScope,
        )
    }

    override val syncStatusTracker: InMemoryWatchSyncStatusTracker by lazy {
        InMemoryWatchSyncStatusTracker()
    }

    override val dataLayerSyncHandler: WatchDataLayerSyncHandler by lazy {
        WatchDataLayerSyncHandler(
            taskRepository = taskRepository,
            settingsRepository = settingsRepository,
            syncCoordinator = syncCoordinator,
            reminderScheduler = reminderScheduler,
            widgetRefresher = widgetRefresher,
            syncStatusTracker = syncStatusTracker,
            runWithSyncLock = { block -> syncCoordinator.withSyncLock { block() } },
            wearDataLayerClient = wearDataLayerClient,
            workScheduler = workScheduler,
        )
    }

    override val widgetConfigUpdateQueue: WatchWidgetConfigUpdateQueue by lazy {
        WatchWidgetConfigUpdateQueue(
            scope = receiverScope,
            ioDispatcher = ioDispatcher,
        )
    }

    override val receiverScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + ioDispatcher)
    }
}
