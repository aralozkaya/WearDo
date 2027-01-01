package org.aralozkaya.weardocompanion.feature

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.data.db.WearDoDatabase
import org.aralozkaya.weardo.shared.data.repository.DataStoreSettingsRepository
import org.aralozkaya.weardo.shared.data.repository.InMemoryCredentialStore
import org.aralozkaya.weardo.shared.data.repository.RoomTaskRepository
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.DmfsAvailability
import org.aralozkaya.weardo.shared.sync.DmfsFetchResult
import org.aralozkaya.weardo.shared.sync.DmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.SyncWorkScheduler
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardo.shared.sync.WearNodeInfo
import org.aralozkaya.weardo.shared.sync.WearSyncRequestPayload
import org.aralozkaya.weardo.shared.sync.WearTaskMutationPayload
import org.aralozkaya.weardo.shared.sync.WearTasksSnapshotPayload
import org.aralozkaya.weardocompanion.feature.alerts.PhoneReminderScheduler
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler
import org.aralozkaya.weardocompanion.feature.di.WearDoAppContainer
import org.aralozkaya.weardocompanion.feature.di.createPhonePostSyncHook
import org.aralozkaya.weardocompanion.feature.ics.IcsFileService
import org.aralozkaya.weardocompanion.feature.sync.CompanionDataLayerSyncHandler
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallClient
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallCoordinator
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchNode
import java.io.File
import java.time.Instant

class FakeWearDataLayerClient : WearDataLayerClient {
    var watchInstalled: Boolean = false
    var connectedNodes: List<WearNodeInfo> = listOf(WearNodeInfo("watch-1", "Pixel Watch", true))
    var pushedConfigs = mutableListOf<SyncConfig>()
    var publishedSnapshots = mutableListOf<WearTasksSnapshotPayload>()

    override suspend fun isWatchAppInstalled(): Boolean = watchInstalled
    override suspend fun getConnectedNodes(): List<WearNodeInfo> = connectedNodes
    override suspend fun pushSyncConfig(config: SyncConfig): Boolean {
        pushedConfigs += config
        return true
    }

    override suspend fun readLatestSyncConfig(): SyncConfig? = pushedConfigs.lastOrNull()

    override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean {
        publishedSnapshots += snapshot
        return true
    }

    override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? = publishedSnapshots.lastOrNull()
    override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int = connectedNodes.size
    override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int = connectedNodes.size
}

class FakeWatchInstallClient : WatchInstallClient {
    var connectedNodes: List<WatchNode> = emptyList()
    var installedNodeIds: Set<String> = emptySet()
    var throwOnLaunch: Throwable? = null
    val launchedPackages = mutableListOf<Pair<String, String>>()
    val capabilityCheckCount = java.util.concurrent.atomic.AtomicInteger(0)
    val pingCheckCount = java.util.concurrent.atomic.AtomicInteger(0)

    override suspend fun getConnectedWatchNodes(): List<WatchNode> = connectedNodes
    override suspend fun getNodesWithCapability(capability: String): Set<String> {
        capabilityCheckCount.incrementAndGet()
        return installedNodeIds
    }
    override suspend fun respondsToPing(nodeId: String): Boolean {
        pingCheckCount.incrementAndGet()
        return false
    }
    override suspend fun launchWatchPlayStore(nodeId: String, packageName: String) {
        throwOnLaunch?.let { throw it }
        launchedPackages += nodeId to packageName
    }
}

class FakeDmfsBridge : DmfsTasksBridge {
    var availability: DmfsAvailability = DmfsAvailability.ProviderMissing
    var fetchResult: DmfsFetchResult = DmfsFetchResult(emptyList(), emptyMap())

    override suspend fun checkAvailability(): DmfsAvailability = availability
    override suspend fun fetchAllTasks(): DmfsFetchResult = fetchResult
    override suspend fun upsertTask(task: TodoTask): String? = task.uid
    override suspend fun deleteTask(taskUid: String, collectionId: String): Boolean = true
}

class RecordingSyncWorkScheduler : SyncWorkScheduler {
    val scheduledIntervals = mutableListOf<Int>()
    var cancelledCount = 0
    val immediateTriggers = mutableListOf<SyncTrigger>()

    override fun schedulePeriodicSync(intervalMinutes: Int) {
        scheduledIntervals += intervalMinutes
    }

    override fun cancelPeriodicSync() {
        cancelledCount++
    }

    override fun enqueueImmediateSync(trigger: SyncTrigger) {
        immediateTriggers += trigger
    }
}

class TestWearDoAppContainer(
    context: Context,
    tempDir: File,
    override val ioDispatcher: CoroutineDispatcher,
    override val mainDispatcher: CoroutineDispatcher = ioDispatcher,
    nowProvider: () -> Instant = { Instant.now() },
    customSyncCoordinator: SyncCoordinator? = null,
) : WearDoAppContainer {
    val database: WearDoDatabase = Room.inMemoryDatabaseBuilder(context, WearDoDatabase::class.java)
        .allowMainThreadQueries()
        .build()

    val credentialStore = InMemoryCredentialStore()
    val fakeWearDataLayerClient = FakeWearDataLayerClient()
    val fakeWatchInstallClient = FakeWatchInstallClient()
    val fakeDmfsBridge = FakeDmfsBridge()
    val recordingWorkScheduler = RecordingSyncWorkScheduler()

    private val dataStoreJob = SupervisorJob()
    private val dataStoreScope = CoroutineScope(dataStoreJob + Dispatchers.IO)
    private val receiverJob = SupervisorJob()
    override val receiverScope: CoroutineScope = CoroutineScope(receiverJob + ioDispatcher)

    override val taskRepository: TaskRepository = RoomTaskRepository(database, ioDispatcher, nowProvider)
    override val settingsRepository: SettingsRepository = DataStoreSettingsRepository(
        preferencesDataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { File(tempDir, "test_prefs_${System.nanoTime()}.preferences_pb") },
        ),
        credentialStore = credentialStore,
        directoryDao = database.directoryDao(),
        ioDispatcher = ioDispatcher,
    )
    override val calDavClient: CalDavClient = CalDavClient(
        ioDispatcher = ioDispatcher,
        allowInsecureHttp = true,
    )
    override val dmfsTasksBridge: DmfsTasksBridge = fakeDmfsBridge
    override val wearDataLayerClient: WearDataLayerClient = fakeWearDataLayerClient
    override val workScheduler: SyncWorkScheduler = recordingWorkScheduler
    override val reminderScheduler: ReminderScheduler = PhoneReminderScheduler(
        context = context,
        ioDispatcher = ioDispatcher,
        nowProvider = nowProvider,
    )
    override val syncCoordinator: SyncCoordinator = customSyncCoordinator ?: DefaultSyncCoordinator(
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
    override val icsFileService: IcsFileService = IcsFileService(
        contentResolver = context.contentResolver,
        taskRepository = taskRepository,
        ioDispatcher = ioDispatcher,
    )
    override val watchInstallClient: WatchInstallClient = fakeWatchInstallClient
    override val watchInstallCoordinator: WatchInstallCoordinator = WatchInstallCoordinator(
        client = fakeWatchInstallClient,
        ioDispatcher = ioDispatcher,
    )
    override val dataLayerSyncHandler: CompanionDataLayerSyncHandler = CompanionDataLayerSyncHandler(
        taskRepository = taskRepository,
        settingsRepository = settingsRepository,
        syncCoordinator = syncCoordinator,
        reminderScheduler = reminderScheduler,
        dmfsTasksBridge = dmfsTasksBridge,
    )

    fun awaitIdleReceivers() {
        runBlocking {
            while (true) {
                val children = receiverJob.children.toList()
                if (children.isEmpty()) break
                children.forEach { it.join() }
            }
        }
    }

    fun close() {
        awaitIdleReceivers()
        runBlocking {
            receiverJob.cancelAndJoin()
            dataStoreJob.cancelAndJoin()
        }
        database.close()
    }
}

class RecordingSyncCoordinator(
    private val outcome: SyncOutcome = SyncOutcome.Success(1, 0, 0),
) : SyncCoordinator {
    val syncTriggers = mutableListOf<SyncTrigger>()
    val scheduledIntervals = mutableListOf<Int>()
    var cancelled = false

    override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
        syncTriggers += trigger
        return outcome
    }

    override fun schedulePeriodicSync(intervalMinutes: Int) {
        scheduledIntervals += intervalMinutes
    }

    override fun cancelPeriodicSync() {
        cancelled = true
    }
}
