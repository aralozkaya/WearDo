package org.aralozkaya.weardocompanion.feature.di

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.data.db.WearDoDatabase
import org.aralozkaya.weardo.shared.data.repository.CredentialStore
import org.aralozkaya.weardo.shared.data.repository.DataStoreSettingsRepository
import org.aralozkaya.weardo.shared.data.repository.RoomTaskRepository
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.data.repository.TinkCredentialStore
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardo.shared.sync.ContentResolverDmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.DmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.PlayServicesWearDataLayerClient
import org.aralozkaya.weardo.shared.sync.PostSyncHook
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncWorkScheduler
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardo.shared.sync.WorkManagerSyncScheduler
import org.aralozkaya.weardocompanion.feature.alerts.PhoneReminderScheduler
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler
import org.aralozkaya.weardocompanion.feature.ics.IcsFileService
import org.aralozkaya.weardocompanion.feature.sync.CompanionDataLayerSyncHandler
import org.aralozkaya.weardocompanion.feature.sync.SharedPreferencesRelayReceiptStore
import org.aralozkaya.weardocompanion.feature.watchinstall.PlayServicesWatchInstallClient
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallClient
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallCoordinator

private val Context.wearDoDataStore: DataStore<Preferences> by preferencesDataStore(name = "weardo_companion_prefs")

interface WearDoAppContainer {
    val taskRepository: TaskRepository
    val settingsRepository: SettingsRepository
    val calDavClient: CalDavClient
    val dmfsTasksBridge: DmfsTasksBridge
    val wearDataLayerClient: WearDataLayerClient
    val workScheduler: SyncWorkScheduler
    val syncCoordinator: SyncCoordinator
    val icsFileService: IcsFileService
    val reminderScheduler: ReminderScheduler
    val watchInstallClient: WatchInstallClient
    val watchInstallCoordinator: WatchInstallCoordinator
    val dataLayerSyncHandler: CompanionDataLayerSyncHandler
    val syncStatusTracker: PhoneSyncStatusTracker
        get() = PhoneSyncStatusTrackerRegistry.forCoordinator(syncCoordinator)
    val ioDispatcher: CoroutineDispatcher
    val mainDispatcher: CoroutineDispatcher
    val receiverScope: CoroutineScope
}

interface WearDoContainerProvider {
    val wearDoContainer: WearDoAppContainer
}

object WearDoReminderRuntime {
    @Volatile
    var containerProvider: ((Context) -> WearDoAppContainer)? = null

    fun resolve(context: Context): WearDoAppContainer? {
        val app = context.applicationContext
        if (app is WearDoContainerProvider) {
            return app.wearDoContainer
        }
        return containerProvider?.invoke(app)
    }
}

val LocalWearDoContainer = staticCompositionLocalOf<WearDoAppContainer> {
    error("LocalWearDoContainer is not provided.")
}

internal class UnavailableCredentialStore(
    private val cause: Throwable,
) : CredentialStore {
    override suspend fun getCredentials(): CalDavCredentials? = null

    override suspend fun saveCredentials(credentials: CalDavCredentials) {
        throw IllegalStateException("Secure credential storage is unavailable on this device.", cause)
    }

    override suspend fun clearCredentials() = Unit

    override fun observeCredentials(): Flow<CalDavCredentials?> = flowOf(null)
}

fun createPhonePostSyncHook(
    taskRepository: TaskRepository,
    settingsRepository: SettingsRepository,
    reminderScheduler: ReminderScheduler,
): PostSyncHook {
    val hookMutex = Mutex()
    return PostSyncHook { _, outcome ->
        hookMutex.withLock {
            when (outcome) {
                is SyncOutcome.Success -> {
                    val config = settingsRepository.getSyncConfig()
                    if (config.mode.isCompanionBridgeOnly()) {
                        reminderScheduler.syncSchedules(emptyList())
                    } else if (config.mode != SyncMode.LOCAL_ONLY || outcome.pulledTasks > 0 || outcome.pushedMutations > 0) {
                        val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                        reminderScheduler.syncSchedules(allTasks)
                    }
                }
                is SyncOutcome.PartialConflict -> {
                    val config = settingsRepository.getSyncConfig()
                    if (config.mode.isCompanionBridgeOnly()) {
                        reminderScheduler.syncSchedules(emptyList())
                    } else {
                        val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                        reminderScheduler.syncSchedules(allTasks)
                    }
                }
                is SyncOutcome.Failure -> {
                    val config = settingsRepository.getSyncConfig()
                    if (config.mode.isCompanionBridgeOnly()) {
                        reminderScheduler.syncSchedules(emptyList())
                    } else if (config.mode != SyncMode.LOCAL_ONLY) {
                        val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                        reminderScheduler.syncSchedules(allTasks)
                    }
                }
            }
        }
    }
}

class DefaultWearDoAppContainer(
    context: Context,
    override val ioDispatcher: CoroutineDispatcher,
    override val mainDispatcher: CoroutineDispatcher,
    private val calDavClientOverride: CalDavClient? = null,
    private val credentialStoreOverride: CredentialStore? = null,
) : WearDoAppContainer {
    private val appContext = context.applicationContext

    private val database: WearDoDatabase by lazy {
        Room.databaseBuilder(appContext, WearDoDatabase::class.java, "weardo_companion.db")
            .fallbackToDestructiveMigration(dropAllTables = false)
            .build()
    }

    private val credentialStore: CredentialStore by lazy {
        credentialStoreOverride
            ?: runCatching { TinkCredentialStore.create(appContext, ioDispatcher) }
                .getOrElse { UnavailableCredentialStore(it) }
    }

    override val taskRepository: TaskRepository by lazy {
        RoomTaskRepository(database, ioDispatcher)
    }

    override val settingsRepository: SettingsRepository by lazy {
        DataStoreSettingsRepository(
            preferencesDataStore = appContext.wearDoDataStore,
            credentialStore = credentialStore,
            directoryDao = database.directoryDao(),
            ioDispatcher = ioDispatcher,
        )
    }

    override val calDavClient: CalDavClient by lazy {
        calDavClientOverride ?: CalDavClient(ioDispatcher = ioDispatcher)
    }

    override val dmfsTasksBridge: DmfsTasksBridge by lazy {
        ContentResolverDmfsTasksBridge(appContext, ioDispatcher)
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
            dmfsTasksBridge = dmfsTasksBridge,
            wearDataLayerClient = wearDataLayerClient,
            workScheduler = workScheduler,
            ioDispatcher = ioDispatcher,
            postSyncHook = createPhonePostSyncHook(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                reminderScheduler = reminderScheduler,
            ),
        )
    }

    override val icsFileService: IcsFileService by lazy {
        IcsFileService(
            contentResolver = appContext.contentResolver,
            taskRepository = taskRepository,
            ioDispatcher = ioDispatcher,
        )
    }

    override val reminderScheduler: ReminderScheduler by lazy {
        PhoneReminderScheduler(
            context = appContext,
            ioDispatcher = ioDispatcher,
        )
    }

    override val watchInstallClient: WatchInstallClient by lazy {
        PlayServicesWatchInstallClient(appContext, ioDispatcher)
    }

    override val watchInstallCoordinator: WatchInstallCoordinator by lazy {
        WatchInstallCoordinator(
            client = watchInstallClient,
            ioDispatcher = ioDispatcher,
        )
    }

    override val dataLayerSyncHandler: CompanionDataLayerSyncHandler by lazy {
        CompanionDataLayerSyncHandler(
            taskRepository = taskRepository,
            settingsRepository = settingsRepository,
            syncCoordinator = syncCoordinator,
            reminderScheduler = reminderScheduler,
            dmfsTasksBridge = dmfsTasksBridge,
            receiptStore = SharedPreferencesRelayReceiptStore(appContext),
        )
    }

    override val syncStatusTracker: PhoneSyncStatusTracker by lazy {
        PhoneSyncStatusTrackerRegistry.forCoordinator(syncCoordinator)
    }

    override val receiverScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + ioDispatcher)
    }
}
