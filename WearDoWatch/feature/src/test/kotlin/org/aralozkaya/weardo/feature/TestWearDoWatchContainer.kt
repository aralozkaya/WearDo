package org.aralozkaya.weardo.feature

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.feature.alerts.WatchReminderScheduler
import org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
import org.aralozkaya.weardo.feature.complications.WatchComplicationUpdateRequester
import org.aralozkaya.weardo.feature.di.InMemoryWatchSyncStatusTracker
import org.aralozkaya.weardo.feature.di.WatchWidgetConfigUpdateQueue
import org.aralozkaya.weardo.feature.di.WearDoWatchContainer
import org.aralozkaya.weardo.feature.di.createWatchPostSyncHook
import org.aralozkaya.weardo.feature.sync.WatchDataLayerSyncHandler
import org.aralozkaya.weardo.feature.sync.WatchWidgetRefresher
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.data.db.WearDoDatabase
import org.aralozkaya.weardo.shared.data.repository.DataStoreSettingsRepository
import org.aralozkaya.weardo.shared.data.repository.InMemoryCredentialStore
import org.aralozkaya.weardo.shared.data.repository.RoomTaskRepository
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.PostSyncHook
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.SyncWorkScheduler
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardo.shared.sync.WearNodeInfo
import org.aralozkaya.weardo.shared.sync.WearSyncRequestPayload
import org.aralozkaya.weardo.shared.sync.WearTaskMutationPayload
import org.aralozkaya.weardo.shared.sync.WearTasksSnapshotPayload
import java.io.File
import java.time.Instant

class FakeWatchWearDataLayerClient : WearDataLayerClient {
    var watchInstalled: Boolean = true
    var connectedNodes: List<WearNodeInfo> = emptyList()
    var pushedConfigs = mutableListOf<SyncConfig>()
    var publishedSnapshots = mutableListOf<WearTasksSnapshotPayload>()
    val sentSyncRequests = mutableListOf<WearSyncRequestPayload>()
    val sentMutations = mutableListOf<WearTaskMutationPayload>()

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

    override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? = publishedSnapshots.lastOrNull()?.copy(requestId = sentSyncRequests.lastOrNull()?.requestId)

    override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int {
        sentSyncRequests += request
        return connectedNodes.size
    }

    override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int {
        sentMutations += mutation
        return connectedNodes.size
    }
}

class RecordingWatchComplicationUpdateRequester : WatchComplicationUpdateRequester {
    var requestCount: Int = 0
    override fun requestUpdateAll() {
        requestCount++
    }
}

class RecordingWatchWidgetRefresher(
    private val complicationUpdateRequester: WatchComplicationUpdateRequester,
) : WatchWidgetRefresher {
    var refreshCount: Int = 0
    override fun refreshAll() {
        refreshCount++
        complicationUpdateRequester.requestUpdateAll()
    }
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

class TestWearDoWatchContainer(
    context: Context,
    tempDir: File,
    override val ioDispatcher: CoroutineDispatcher,
    override val mainDispatcher: CoroutineDispatcher = ioDispatcher,
    nowProvider: () -> Instant = { Instant.now() },
    customSyncCoordinator: SyncCoordinator? = null,
    useRecordingWorkScheduler: Boolean = true,
) : WearDoWatchContainer {
    val database: WearDoDatabase = Room.inMemoryDatabaseBuilder(context, WearDoDatabase::class.java)
        .allowMainThreadQueries()
        .build()

    val credentialStore = InMemoryCredentialStore()
    val fakeWearDataLayerClient = FakeWatchWearDataLayerClient()
    val recordingWorkScheduler = RecordingSyncWorkScheduler()
    val recordingComplicationRequester = RecordingWatchComplicationUpdateRequester()
    val recordingWidgetRefresher = RecordingWatchWidgetRefresher(recordingComplicationRequester)

    private val dataStoreJob = SupervisorJob()
    private val dataStoreScope = CoroutineScope(dataStoreJob + Dispatchers.IO)
    private val widgetConfigJob = SupervisorJob()
    private val widgetConfigScope = CoroutineScope(widgetConfigJob + ioDispatcher)
    private val receiverJob = SupervisorJob()
    override val receiverScope: CoroutineScope = CoroutineScope(receiverJob + ioDispatcher)

    override val taskRepository: TaskRepository = RoomTaskRepository(database, ioDispatcher, nowProvider)
    override val settingsRepository: SettingsRepository = DataStoreSettingsRepository(
        preferencesDataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { File(tempDir, "watch_test_prefs_${System.nanoTime()}.preferences_pb") },
        ),
        credentialStore = credentialStore,
        directoryDao = database.directoryDao(),
        ioDispatcher = ioDispatcher,
    )
    override val calDavClient: CalDavClient = CalDavClient(
        ioDispatcher = ioDispatcher,
        allowInsecureHttp = true,
    )
    override val wearDataLayerClient: WearDataLayerClient = fakeWearDataLayerClient
    override val workScheduler: SyncWorkScheduler = if (useRecordingWorkScheduler) {
        recordingWorkScheduler
    } else {
        org.aralozkaya.weardo.shared.sync.WorkManagerSyncScheduler(context)
    }
    override val reminderScheduler: WatchReminderSchedulerContract = WatchReminderScheduler(
        context = context,
        ioDispatcher = ioDispatcher,
        nowProvider = nowProvider,
    )
    override val complicationUpdateRequester: WatchComplicationUpdateRequester = recordingComplicationRequester
    override val widgetRefresher: WatchWidgetRefresher = recordingWidgetRefresher
    override val syncStatusTracker: InMemoryWatchSyncStatusTracker = InMemoryWatchSyncStatusTracker()
    override val syncCoordinator: SyncCoordinator = customSyncCoordinator ?: DefaultSyncCoordinator(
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
            nowProvider = nowProvider,
        ),
    )
    override val dataLayerSyncHandler: WatchDataLayerSyncHandler = WatchDataLayerSyncHandler(
        taskRepository = taskRepository,
        settingsRepository = settingsRepository,
        syncCoordinator = syncCoordinator,
        reminderScheduler = reminderScheduler,
        widgetRefresher = widgetRefresher,
        syncStatusTracker = syncStatusTracker,
        nowProvider = nowProvider,
        wearDataLayerClient = wearDataLayerClient,
        workScheduler = workScheduler,
    )

    override val widgetConfigUpdateQueue: WatchWidgetConfigUpdateQueue = WatchWidgetConfigUpdateQueue(
        scope = widgetConfigScope,
        ioDispatcher = ioDispatcher,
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
        runBlocking {
            receiverJob.cancelAndJoin()
            widgetConfigJob.cancelAndJoin()
            dataStoreJob.cancelAndJoin()
        }
        database.close()
    }
}
