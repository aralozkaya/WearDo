package org.aralozkaya.weardo.e2e.crossapp.harness

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.harness.FakeCalDavServer
import org.aralozkaya.weardo.e2e.harness.FakeDmfsTasksProvider
import org.aralozkaya.weardo.e2e.harness.FakeWearDataLayerHarness
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.feature.alerts.WatchNotificationChannels
import org.aralozkaya.weardo.feature.alerts.WatchReminderNotificationPoster
import org.aralozkaya.weardo.feature.alerts.WatchReminderScheduler
import org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
import org.aralozkaya.weardo.feature.complications.WatchComplicationUpdateRequester
import org.aralozkaya.weardo.feature.di.InMemoryWatchSyncStatusTracker
import org.aralozkaya.weardo.feature.di.WearDoWatchContainer
import org.aralozkaya.weardo.feature.di.WearDoWatchRuntime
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
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.ContentResolverDmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.DmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.DmfsTasksContract
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.SyncWorkScheduler
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import org.aralozkaya.weardo.shared.sync.WearDoSyncRuntime
import org.aralozkaya.weardo.shared.sync.WearDoSyncWorker
import org.aralozkaya.weardo.shared.sync.WearDoWorkerFactory
import org.aralozkaya.weardo.shared.sync.WearNodeInfo
import org.aralozkaya.weardo.shared.sync.WearSyncRequestPayload
import org.aralozkaya.weardo.shared.sync.WearSyncWorkConstants
import org.aralozkaya.weardo.shared.sync.WearTaskMutationPayload
import org.aralozkaya.weardo.shared.sync.WearTasksSnapshotPayload
import org.aralozkaya.weardo.shared.sync.WorkManagerSyncScheduler
import org.aralozkaya.weardocompanion.feature.alerts.NotificationChannels
import org.aralozkaya.weardocompanion.feature.alerts.PhoneReminderScheduler
import org.aralozkaya.weardocompanion.feature.alerts.ReminderNotificationPoster
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler
import org.aralozkaya.weardocompanion.feature.di.WearDoAppContainer
import org.aralozkaya.weardocompanion.feature.di.WearDoReminderRuntime
import org.aralozkaya.weardocompanion.feature.ics.IcsFileService
import org.aralozkaya.weardocompanion.feature.sync.CompanionDataLayerSyncHandler
import org.aralozkaya.weardocompanion.feature.watchinstall.PlayServicesWatchInstallClient
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallClient
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallCoordinator
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchNode
import org.junit.rules.ExternalResource
import org.junit.rules.TemporaryFolder
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RecordingCrossAppComplicationRequester : WatchComplicationUpdateRequester {
    private val counter = AtomicInteger(0)
    val requestCount: Int get() = counter.get()

    override fun requestUpdateAll() {
        counter.incrementAndGet()
    }

    fun reset() {
        counter.set(0)
    }
}

class RecordingCrossAppWidgetRefresher(
    private val complicationUpdateRequester: WatchComplicationUpdateRequester,
) : WatchWidgetRefresher {
    private val counter = AtomicInteger(0)
    val refreshCount: Int get() = counter.get()

    override fun refreshAll() {
        counter.incrementAndGet()
        complicationUpdateRequester.requestUpdateAll()
    }

    fun reset() {
        counter.set(0)
    }
}

class DeviceStorageStack(
    private val context: Context,
    private val tempDir: File,
    private val fileName: String,
    private val dispatcher: CoroutineDispatcher,
    private val clockNow: () -> Instant,
) {
    val database: WearDoDatabase = Room.inMemoryDatabaseBuilder(context, WearDoDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    val credentialStore = InMemoryCredentialStore()
    private val dataStoreFile = File(tempDir, fileName)
    private var dataStoreJob: Job = SupervisorJob()
    private var dataStoreScope: CoroutineScope = CoroutineScope(dispatcher + dataStoreJob)
    var dataStore: DataStore<Preferences> = openDataStore()
        private set

    val taskRepository: TaskRepository = RoomTaskRepository(
        database = database,
        ioDispatcher = dispatcher,
        clockNow = clockNow,
    )
    var settingsRepository: SettingsRepository = newSettingsRepository()
        private set

    fun newSettingsRepository(): SettingsRepository = DataStoreSettingsRepository(
        preferencesDataStore = dataStore,
        credentialStore = credentialStore,
        directoryDao = database.directoryDao(),
        ioDispatcher = dispatcher,
    )

    suspend fun recreateSettingsRepositoryAcrossRestart(): SettingsRepository {
        dataStoreJob.cancelAndJoin()
        dataStoreJob = SupervisorJob()
        dataStoreScope = CoroutineScope(dispatcher + dataStoreJob)
        dataStore = openDataStore()
        settingsRepository = newSettingsRepository()
        return settingsRepository
    }

    private fun openDataStore(): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { dataStoreFile },
        )

    fun close() {
        runCatching { runBlocking { dataStoreJob.cancelAndJoin() } }
        runCatching { database.close() }
    }
}

/**
 * Isolated cross-app E2E test harness hosting distinct Phone (`WearDoAppContainer`) and
 * Watch (`WearDoWatchContainer`) databases, DataStores, credential stores, schedulers, and
 * sync coordinators bridged through [FakeCalDavServer], [FakeDmfsTasksProvider], and
 * [FakeWearDataLayerHarness].
 */
class CrossAppTestHarness(
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
) : ExternalResource() {

    @Volatile
    var nowInstant: Instant = VTodoFixtureFactory.DEFAULT_NOW

    @Volatile
    var phoneAlarmManagerOverride: (() -> AlarmManager?)? = null

    @Volatile
    var watchAlarmManagerOverride: (() -> AlarmManager?)? = null

    @Volatile
    var phoneCanReachWatch: Boolean = true

    @Volatile
    var watchCanReachPhone: Boolean = true

    val tempFolder = TemporaryFolder()
    val server = FakeCalDavServer()
    val dataLayer = FakeWearDataLayerHarness()

    lateinit var context: Context
        private set
    lateinit var dmfsProvider: FakeDmfsTasksProvider
        private set
    lateinit var phoneStorage: DeviceStorageStack
        private set
    lateinit var watchStorage: DeviceStorageStack
        private set
    lateinit var phoneContainer: WearDoAppContainer
        private set
    lateinit var watchContainer: WearDoWatchContainer
        private set

    val complicationRequester = RecordingCrossAppComplicationRequester()
    val widgetRefresher = RecordingCrossAppWidgetRefresher(complicationRequester)

    private lateinit var phoneReceiverJob: CompletableJob
    private lateinit var watchReceiverJob: CompletableJob
    private var activeActivityController: ActivityController<ComponentActivity>? = null
    private var relayListener: ((FakeWearDataLayerHarness.TransmittedPayload) -> Unit)? = null

    override fun before() {
        nowInstant = VTodoFixtureFactory.DEFAULT_NOW
        phoneAlarmManagerOverride = null
        watchAlarmManagerOverride = null
        phoneCanReachWatch = true
        watchCanReachPhone = true
        tempFolder.create()
        dataLayer.reset()
        complicationRequester.reset()
        widgetRefresher.reset()

        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().build(),
        )
        dmfsProvider = Robolectric.setupContentProvider(
            FakeDmfsTasksProvider::class.java,
            DmfsTasksContract.AUTHORITY,
        )
        dmfsProvider.resetState()
        server.start()

        phoneStorage = DeviceStorageStack(
            context = context,
            tempDir = tempFolder.newFolder("phone_ds"),
            fileName = "phone_prefs.preferences_pb",
            dispatcher = ioDispatcher,
            clockNow = { nowInstant },
        )
        watchStorage = DeviceStorageStack(
            context = context,
            tempDir = tempFolder.newFolder("watch_ds"),
            fileName = "watch_prefs.preferences_pb",
            dispatcher = ioDispatcher,
            clockNow = { nowInstant },
        )

        phoneReceiverJob = SupervisorJob()
        watchReceiverJob = SupervisorJob()

        val phoneCalDav = CalDavClient(ioDispatcher = ioDispatcher, allowInsecureHttp = true)
        val watchCalDav = CalDavClient(ioDispatcher = ioDispatcher, allowInsecureHttp = true)
        val dmfsBridge = ContentResolverDmfsTasksBridge(context, ioDispatcher)
        val baseDataLayerClient = dataLayer.asWearDataLayerClient()
        val phoneDataLayerClient = DirectionalWearDataLayerClient(
            delegate = baseDataLayerClient,
            canReachPeer = { phoneCanReachWatch },
        )
        val watchDataLayerClient = DirectionalWearDataLayerClient(
            delegate = baseDataLayerClient,
            canReachPeer = { watchCanReachPhone },
        )
        val workScheduler = WorkManagerSyncScheduler(context)

        val phoneCoordinator = DefaultSyncCoordinator(
            taskRepository = phoneStorage.taskRepository,
            settingsRepository = phoneStorage.settingsRepository,
            calDavClient = phoneCalDav,
            dmfsTasksBridge = dmfsBridge,
            wearDataLayerClient = phoneDataLayerClient,
            workScheduler = workScheduler,
            ioDispatcher = ioDispatcher,
        )
        val icsFileService = IcsFileService(
            contentResolver = context.contentResolver,
            taskRepository = phoneStorage.taskRepository,
            ioDispatcher = ioDispatcher,
        )
        val phoneReminderScheduler = PhoneReminderScheduler(
            context = context,
            ioDispatcher = ioDispatcher,
            nowProvider = { nowInstant },
            alarmManagerProvider = {
                val override = phoneAlarmManagerOverride
                if (override != null) override() else context.getSystemService(AlarmManager::class.java)
            },
        )
        val watchInstallClient = object : WatchInstallClient {
            override suspend fun getConnectedWatchNodes(): List<WatchNode> =
                if (phoneCanReachWatch) {
                    dataLayer.connectedNodes().map { WatchNode(it.id, it.displayName, it.isNearby) }
                } else {
                    emptyList()
                }

            override suspend fun getNodesWithCapability(capability: String): Set<String> =
                if (phoneCanReachWatch) {
                    dataLayer.nodesWithCapability(capability).map { it.id }.toSet()
                } else {
                    emptySet()
                }

            override suspend fun launchWatchPlayStore(nodeId: String, packageName: String) {
                dataLayer.startRemoteActivity(
                    targetNodeId = nodeId,
                    intent = PlayServicesWatchInstallClient.buildPlayStoreIntent(packageName),
                )
            }
        }
        val watchInstallCoordinator = WatchInstallCoordinator(
            client = watchInstallClient,
            ioDispatcher = ioDispatcher,
        )
        val phoneDataLayerSyncHandler = CompanionDataLayerSyncHandler(
            taskRepository = phoneStorage.taskRepository,
            settingsRepository = phoneStorage.settingsRepository,
            syncCoordinator = phoneCoordinator,
            reminderScheduler = phoneReminderScheduler,
        )
        val phoneReceiverScope = CoroutineScope(phoneReceiverJob + ioDispatcher)

        phoneContainer = object : WearDoAppContainer {
            override val taskRepository: TaskRepository get() = phoneStorage.taskRepository
            override val settingsRepository: SettingsRepository get() = phoneStorage.settingsRepository
            override val calDavClient: CalDavClient = phoneCalDav
            override val dmfsTasksBridge: DmfsTasksBridge = dmfsBridge
            override val wearDataLayerClient: WearDataLayerClient = phoneDataLayerClient
            override val workScheduler: SyncWorkScheduler = workScheduler
            override val syncCoordinator: SyncCoordinator = phoneCoordinator
            override val icsFileService: IcsFileService = icsFileService
            override val reminderScheduler: ReminderScheduler = phoneReminderScheduler
            override val watchInstallClient: WatchInstallClient = watchInstallClient
            override val watchInstallCoordinator: WatchInstallCoordinator = watchInstallCoordinator
            override val dataLayerSyncHandler: CompanionDataLayerSyncHandler = phoneDataLayerSyncHandler
            override val ioDispatcher: CoroutineDispatcher = this@CrossAppTestHarness.ioDispatcher
            override val mainDispatcher: CoroutineDispatcher = this@CrossAppTestHarness.mainDispatcher
            override val receiverScope: CoroutineScope = phoneReceiverScope
        }

        val watchReminderScheduler = WatchReminderScheduler(
            context = context,
            ioDispatcher = ioDispatcher,
            nowProvider = { nowInstant },
            alarmManagerProvider = {
                val override = watchAlarmManagerOverride
                if (override != null) override() else context.getSystemService(AlarmManager::class.java)
            },
        )
        val watchSyncStatusTracker = InMemoryWatchSyncStatusTracker()
        val watchCoordinator = DefaultSyncCoordinator(
            taskRepository = watchStorage.taskRepository,
            settingsRepository = watchStorage.settingsRepository,
            calDavClient = watchCalDav,
            dmfsTasksBridge = null,
            wearDataLayerClient = watchDataLayerClient,
            workScheduler = workScheduler,
            ioDispatcher = ioDispatcher,
            enableOutboundRelay = false,
            postSyncHook = createWatchPostSyncHook(
                taskRepository = watchStorage.taskRepository,
                settingsRepository = watchStorage.settingsRepository,
                reminderScheduler = watchReminderScheduler,
                widgetRefresher = widgetRefresher,
                syncStatusTracker = watchSyncStatusTracker,
                nowProvider = { nowInstant },
            ),
        )
        val dataLayerSyncHandler = WatchDataLayerSyncHandler(
            taskRepository = watchStorage.taskRepository,
            settingsRepository = watchStorage.settingsRepository,
            syncCoordinator = watchCoordinator,
            reminderScheduler = watchReminderScheduler,
            widgetRefresher = widgetRefresher,
            syncStatusTracker = watchSyncStatusTracker,
            nowProvider = { nowInstant },
        )
        val watchReceiverScope = CoroutineScope(watchReceiverJob + ioDispatcher)

        watchContainer = object : WearDoWatchContainer {
            override val taskRepository: TaskRepository get() = watchStorage.taskRepository
            override val settingsRepository: SettingsRepository get() = watchStorage.settingsRepository
            override val calDavClient: CalDavClient = watchCalDav
            override val wearDataLayerClient: WearDataLayerClient = watchDataLayerClient
            override val workScheduler: SyncWorkScheduler = workScheduler
            override val syncCoordinator: SyncCoordinator = watchCoordinator
            override val reminderScheduler: WatchReminderSchedulerContract = watchReminderScheduler
            override val complicationUpdateRequester: WatchComplicationUpdateRequester = complicationRequester
            override val widgetRefresher: WatchWidgetRefresher = this@CrossAppTestHarness.widgetRefresher
            override val syncStatusTracker: InMemoryWatchSyncStatusTracker = watchSyncStatusTracker
            override val dataLayerSyncHandler: WatchDataLayerSyncHandler = dataLayerSyncHandler
            override val ioDispatcher: CoroutineDispatcher = this@CrossAppTestHarness.ioDispatcher
            override val mainDispatcher: CoroutineDispatcher = this@CrossAppTestHarness.mainDispatcher
            override val receiverScope: CoroutineScope = watchReceiverScope
        }

        WearDoReminderRuntime.containerProvider = { phoneContainer }
        WearDoWatchRuntime.containerProvider = { watchContainer }
        // Do not bind process-global WearDoSyncRuntime.coordinatorProvider to a single device;
        // cross-app tests must use explicit phoneWorkerFactory() / watchWorkerFactory().
        WearDoSyncRuntime.coordinatorProvider = null
    }

    /**
     * Installs a deterministic Data Layer bridge between Phone and Watch so config pushes,
     * task mutations, sync requests, and snapshots flow end-to-end across both devices.
     */
    fun enableDataLayerRelayBridge() {
        relayListener?.let { dataLayer.removeMessageListener(it) }
        dataLayer.deleteReceiver = phoneContainer.dataLayerSyncHandler::onTaskMutationReceived
        val inRelaySync = AtomicBoolean(false)
        val listener: (FakeWearDataLayerHarness.TransmittedPayload) -> Unit = { packet ->
            val rawJson = packet.payload.toString(StandardCharsets.UTF_8)
            when (packet.path) {
                WearDataLayerContract.PATH_SYNC_CONFIG -> {
                    runBlocking { watchContainer.dataLayerSyncHandler.onSyncConfigReceived(rawJson) }
                }
                WearDataLayerContract.PATH_TASKS_SNAPSHOT -> {
                    if (!inRelaySync.get()) {
                        runBlocking { watchContainer.dataLayerSyncHandler.onTasksSnapshotReceived(rawJson) }
                    }
                }
                WearDataLayerContract.PATH_TASK_MUTATION -> {
                    runBlocking { phoneContainer.dataLayerSyncHandler.onTaskMutationReceived(rawJson) }
                }
                WearDataLayerContract.PATH_SYNC_REQUEST -> {
                    if (inRelaySync.compareAndSet(false, true)) {
                        try {
                            runBlocking { phoneContainer.dataLayerSyncHandler.onSyncRequestReceived(rawJson) }
                        } finally {
                            inRelaySync.set(false)
                        }
                    }
                }
            }
        }
        relayListener = listener
        dataLayer.addMessageListener(listener)
    }

    fun renderPhoneUi(
        composeRule: ComposeTestRule,
        qualifiers: String = "w412dp-h915dp",
        fontScale: Float = 1.0f,
        content: @Composable () -> Unit,
    ) {
        renderDeviceUi(composeRule, qualifiers, fontScale, content)
    }

    fun renderWatchUi(
        composeRule: ComposeTestRule,
        qualifiers: String = "w227dp-h227dp-round",
        fontScale: Float = 1.0f,
        content: @Composable () -> Unit,
    ) {
        renderDeviceUi(composeRule, qualifiers, fontScale, content)
    }

    private fun renderDeviceUi(
        composeRule: ComposeTestRule,
        qualifiers: String,
        fontScale: Float,
        content: @Composable () -> Unit,
    ) {
        destroyActiveUi()
        RuntimeEnvironment.setQualifiers(qualifiers)
        RuntimeEnvironment.setFontScale(fontScale)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        activeActivityController = controller
        composeRule.runOnUiThread {
            controller.get().setContent(content = content)
        }
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.waitForIdle()
    }

    fun destroyActiveUi() {
        val controller = activeActivityController ?: return
        activeActivityController = null
        runCatching {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    fun phoneWorkerFactory(): WearDoWorkerFactory =
        WearDoWorkerFactory { phoneContainer.syncCoordinator }

    fun watchWorkerFactory(): WearDoWorkerFactory =
        WearDoWorkerFactory { watchContainer.syncCoordinator }

    fun buildPhoneSyncWorker(trigger: SyncTrigger = SyncTrigger.PERIODIC): WearDoSyncWorker =
        TestListenableWorkerBuilder<WearDoSyncWorker>(context)
            .setWorkerFactory(phoneWorkerFactory())
            .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to trigger.name))
            .build()

    fun buildWatchSyncWorker(trigger: SyncTrigger = SyncTrigger.PERIODIC): WearDoSyncWorker =
        TestListenableWorkerBuilder<WearDoSyncWorker>(context)
            .setWorkerFactory(watchWorkerFactory())
            .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to trigger.name))
            .build()

    fun setDirectionalConnectivity(phoneToWatch: Boolean, watchToPhone: Boolean) {
        phoneCanReachWatch = phoneToWatch
        watchCanReachPhone = watchToPhone
    }

    fun phoneNotifications(): List<Notification> {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return emptyList()
        return shadowOf(manager).allNotifications.filter { it.channelId in PHONE_CHANNEL_IDS }
    }

    fun watchNotifications(): List<Notification> {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return emptyList()
        return shadowOf(manager).allNotifications.filter { it.channelId in WATCH_CHANNEL_IDS }
    }

    fun phoneNotificationForTask(taskId: String): Notification? {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        return shadowOf(manager)
            .getNotification(ReminderNotificationPoster.notificationIdForTask(taskId))
            ?.takeIf { it.channelId in PHONE_CHANNEL_IDS }
    }

    fun watchNotificationForTask(taskId: String): Notification? {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        return shadowOf(manager)
            .getNotification(WatchReminderNotificationPoster.notificationIdForTask(taskId))
            ?.takeIf { it.channelId in WATCH_CHANNEL_IDS }
    }

    fun awaitIdleReceivers() {
        runBlocking {
            while (true) {
                val jobs = phoneReceiverJob.children.toList() + watchReceiverJob.children.toList()
                if (jobs.isEmpty()) break
                jobs.forEach { it.join() }
            }
        }
    }

    override fun after() {
        destroyActiveUi()
        runCatching { awaitIdleReceivers() }
        relayListener?.let { dataLayer.removeMessageListener(it) }
        relayListener = null
        WearDoReminderRuntime.containerProvider = null
        WearDoWatchRuntime.containerProvider = null
        WearDoSyncRuntime.coordinatorProvider = null
        runCatching { phoneContainer.receiverScope.cancel() }
        runCatching { watchContainer.receiverScope.cancel() }
        runCatching { phoneStorage.close() }
        runCatching { watchStorage.close() }
        runCatching { server.close() }
        dataLayer.reset()
        runCatching { tempFolder.delete() }
    }

    private class DirectionalWearDataLayerClient(
        private val delegate: WearDataLayerClient,
        private val canReachPeer: () -> Boolean,
    ) : WearDataLayerClient {
        override suspend fun isWatchAppInstalled(): Boolean =
            canReachPeer() && delegate.isWatchAppInstalled()

        override suspend fun getConnectedNodes(): List<WearNodeInfo> =
            if (canReachPeer()) delegate.getConnectedNodes() else emptyList()

        override suspend fun pushSyncConfig(config: SyncConfig): Boolean =
            canReachPeer() && delegate.pushSyncConfig(config)

        override suspend fun readLatestSyncConfig(): SyncConfig? =
            delegate.readLatestSyncConfig()

        override suspend fun publishTasksSnapshot(
            tasks: List<TodoTask>,
            directories: List<CalDavDirectory>,
            completeCollectionIds: Set<String>,
            requestId: String?,
            fullDavx5Inventory: Boolean,
        ): Boolean = canReachPeer() && delegate.publishTasksSnapshot(
            tasks, directories, completeCollectionIds, requestId, fullDavx5Inventory,
        )

        override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? =
            delegate.readLatestTasksSnapshot(nodeId)

        override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int =
            if (canReachPeer()) delegate.sendSyncRequest(nodeId, request) else 0

        override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int =
            if (canReachPeer()) delegate.sendTaskMutation(nodeId, mutation) else 0
    }

    companion object {
        val PHONE_CHANNEL_IDS = setOf(
            NotificationChannels.CHANNEL_PRIORITY_ALERTS,
            NotificationChannels.CHANNEL_TASK_REMINDERS,
        )
        val WATCH_CHANNEL_IDS = setOf(
            WatchNotificationChannels.CHANNEL_PRIORITY_ALERTS,
            WatchNotificationChannels.CHANNEL_TASK_REMINDERS,
        )
    }
}
