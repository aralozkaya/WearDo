package org.aralozkaya.weardo.feature.di

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import androidx.wear.tiles.TileService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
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
import java.util.concurrent.atomic.AtomicLong

private val Context.wearDoWatchDataStore: DataStore<Preferences> by preferencesDataStore(name = "weardo_watch_prefs")

data class WatchSyncStatusSnapshot(
    val lastSyncedAt: Instant? = null,
    val lastSyncMessage: String? = null,
    val isPeriodicScheduled: Boolean = false,
    val updateSeq: Long = 0L,
)

class InMemoryWatchSyncStatusTracker : WatchSyncStatusTracker {
    private val nextSeq = AtomicLong(0L)
    private val _status = MutableStateFlow(WatchSyncStatusSnapshot())
    val status: StateFlow<WatchSyncStatusSnapshot> = _status.asStateFlow()

    override fun recordSyncResult(message: String, at: Instant) {
        _status.value = _status.value.copy(
            lastSyncedAt = at,
            lastSyncMessage = message,
            updateSeq = nextSeq.incrementAndGet(),
        )
    }

    override fun recordPeriodicScheduled(scheduled: Boolean) {
        _status.value = _status.value.copy(isPeriodicScheduled = scheduled)
    }

    override fun lastSyncedAt(): Instant? = _status.value.lastSyncedAt
    override fun lastSyncMessage(): String? = _status.value.lastSyncMessage
    override fun isPeriodicScheduled(): Boolean = _status.value.isPeriodicScheduled
}

class PlatformWatchWidgetRefresher(
    context: Context,
    private val complicationUpdateRequester: WatchComplicationUpdateRequester,
) : WatchWidgetRefresher {
    private val appContext = context.applicationContext

    override fun refreshAll() {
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
                val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                reminderScheduler.syncSchedules(allTasks)
                widgetRefresher.refreshAll()
                syncStatusTracker.recordSyncResult(
                    message = "Synced: ${outcome.pulledTasks} pulled, ${outcome.pushedMutations} pushed",
                    at = nowProvider(),
                )
            }
        }
        is SyncOutcome.PartialConflict -> {
            val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            reminderScheduler.syncSchedules(allTasks)
            widgetRefresher.refreshAll()
            syncStatusTracker.recordSyncResult(
                message = outcome.message,
                at = nowProvider(),
            )
        }
        is SyncOutcome.Failure -> Unit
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
        )
    }

    override val receiverScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + ioDispatcher)
    }
}
