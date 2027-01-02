package org.aralozkaya.weardo.e2e.mobile.harness

import android.app.AlarmManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.harness.FakeDmfsTasksProvider
import org.aralozkaya.weardo.e2e.harness.FakeWearDataLayerHarness
import org.aralozkaya.weardo.e2e.harness.InMemoryE2eStorageRule
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.sync.ContentResolverDmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.DmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.DmfsTasksContract
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncWorkScheduler
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardo.shared.sync.WearDoSyncRuntime
import org.aralozkaya.weardo.shared.sync.WorkManagerSyncScheduler
import org.aralozkaya.weardocompanion.feature.alerts.PhoneReminderScheduler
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
import org.robolectric.Robolectric
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * Isolated `:e2e:mobile` test host rule provisioning a real [WearDoAppContainer] wired to:
 * - [InMemoryE2eStorageRule] (in-memory Room + isolated DataStore + InMemoryCredentialStore)
 * - [CalDavClient] (for `FakeCalDavServer` / `MockWebServer` endpoints)
 * - [FakeDmfsTasksProvider] + [ContentResolverDmfsTasksBridge]
 * - [FakeWearDataLayerHarness] + [WatchInstallCoordinator]
 * - [WorkManagerSyncScheduler] + [PhoneReminderScheduler] with deterministic [nowInstant]
 */
class E2eMobileHostRule(
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
) : ExternalResource() {

    @Volatile
    var nowInstant: Instant = VTodoFixtureFactory.DEFAULT_NOW

    val watchInstallCapabilityChecks = AtomicInteger(0)
    val watchInstallPingChecks = AtomicInteger(0)

    @Volatile
    var alarmManagerOverride: (() -> AlarmManager?)? = null

    val storage = InMemoryE2eStorageRule(
        dispatcher = ioDispatcher,
        clockNow = { nowInstant },
    )
    val dataLayer = FakeWearDataLayerHarness()

    lateinit var context: Context
        private set
    lateinit var dmfsProvider: FakeDmfsTasksProvider
        private set
    lateinit var container: WearDoAppContainer
        private set

    private lateinit var receiverJob: kotlinx.coroutines.CompletableJob

    override fun before() {
        nowInstant = VTodoFixtureFactory.DEFAULT_NOW
        alarmManagerOverride = null
        dataLayer.reset()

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

        storage.start()
        receiverJob = SupervisorJob()

        val receiverScope = CoroutineScope(receiverJob + ioDispatcher)
        val calDavClient = CalDavClient(ioDispatcher = ioDispatcher, allowInsecureHttp = true)
        val dmfsBridge = ContentResolverDmfsTasksBridge(context, ioDispatcher)
        val wearDataLayerClient = dataLayer.asWearDataLayerClient()
        val workScheduler = WorkManagerSyncScheduler(context)
        val syncCoordinator = DefaultSyncCoordinator(
            taskRepository = storage.taskRepository,
            settingsRepository = storage.settingsRepository,
            calDavClient = calDavClient,
            dmfsTasksBridge = dmfsBridge,
            wearDataLayerClient = wearDataLayerClient,
            workScheduler = workScheduler,
            ioDispatcher = ioDispatcher,
        )
        val icsFileService = IcsFileService(
            contentResolver = context.contentResolver,
            taskRepository = storage.taskRepository,
            ioDispatcher = ioDispatcher,
        )
        val reminderScheduler = PhoneReminderScheduler(
            context = context,
            ioDispatcher = ioDispatcher,
            nowProvider = { nowInstant },
            alarmManagerProvider = {
                val override = alarmManagerOverride
                if (override != null) {
                    override()
                } else {
                    context.applicationContext.getSystemService(AlarmManager::class.java)
                }
            },
        )
        val watchInstallClient = object : WatchInstallClient {
            override suspend fun getConnectedWatchNodes(): List<WatchNode> =
                dataLayer.connectedNodes().map { node ->
                    WatchNode(
                        id = node.id,
                        displayName = node.displayName,
                        isNearby = node.isNearby,
                    )
                }

            override suspend fun getNodesWithCapability(capability: String): Set<String> {
                watchInstallCapabilityChecks.incrementAndGet()
                return dataLayer.nodesWithCapability(capability).map { it.id }.toSet()
            }

            override suspend fun respondsToPing(nodeId: String): Boolean {
                watchInstallPingChecks.incrementAndGet()
                return false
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
        val dataLayerSyncHandler = CompanionDataLayerSyncHandler(
            taskRepository = storage.taskRepository,
            settingsRepository = storage.settingsRepository,
            syncCoordinator = syncCoordinator,
            reminderScheduler = reminderScheduler,
        )

        container = object : WearDoAppContainer {
            override val taskRepository: TaskRepository = storage.taskRepository
            override val settingsRepository: SettingsRepository = storage.settingsRepository
            override val calDavClient: CalDavClient = calDavClient
            override val dmfsTasksBridge: DmfsTasksBridge = dmfsBridge
            override val wearDataLayerClient: WearDataLayerClient = wearDataLayerClient
            override val workScheduler: SyncWorkScheduler = workScheduler
            override val syncCoordinator: SyncCoordinator = syncCoordinator
            override val icsFileService: IcsFileService = icsFileService
            override val reminderScheduler: ReminderScheduler = reminderScheduler
            override val watchInstallClient: WatchInstallClient = watchInstallClient
            override val watchInstallCoordinator: WatchInstallCoordinator = watchInstallCoordinator
            override val dataLayerSyncHandler: CompanionDataLayerSyncHandler = dataLayerSyncHandler
            override val ioDispatcher: CoroutineDispatcher = this@E2eMobileHostRule.ioDispatcher
            override val mainDispatcher: CoroutineDispatcher = this@E2eMobileHostRule.mainDispatcher
            override val receiverScope: CoroutineScope = receiverScope
        }

        WearDoReminderRuntime.containerProvider = { container }
        WearDoSyncRuntime.coordinatorProvider = { container.syncCoordinator }
    }

    fun awaitIdleReceivers() {
        runBlocking {
            while (true) {
                val children = receiverJob.children.toList()
                if (children.isEmpty()) break
                children.forEach { it.join() }
            }
        }
    }

    override fun after() {
        runCatching { awaitIdleReceivers() }
        WearDoReminderRuntime.containerProvider = null
        WearDoSyncRuntime.coordinatorProvider = null
        runCatching {
            if (::container.isInitialized) {
                container.receiverScope.cancel()
            }
        }
        storage.stop()
        dataLayer.reset()
    }
}
