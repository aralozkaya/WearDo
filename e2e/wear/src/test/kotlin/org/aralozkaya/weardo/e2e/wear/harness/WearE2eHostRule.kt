package org.aralozkaya.weardo.e2e.wear.harness

import android.app.AlarmManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.harness.FakeWearDataLayerHarness
import org.aralozkaya.weardo.e2e.harness.InMemoryE2eStorageRule
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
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
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncWorkScheduler
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardo.shared.sync.WearDoSyncRuntime
import org.aralozkaya.weardo.shared.sync.WorkManagerSyncScheduler
import org.junit.rules.ExternalResource
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

class RecordingWatchComplicationUpdateRequester : WatchComplicationUpdateRequester {
    private val counter = AtomicInteger(0)
    val requestCount: Int get() = counter.get()

    override fun requestUpdateAll() {
        counter.incrementAndGet()
    }

    fun reset() {
        counter.set(0)
    }
}

class RecordingWatchWidgetRefresher(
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

/**
 * Isolated `:e2e:wear` test host rule provisioning a real [WearDoWatchContainer] wired to:
 * - [InMemoryE2eStorageRule] (in-memory Room + isolated DataStore + InMemoryCredentialStore)
 * - [CalDavClient] (for `FakeCalDavServer` / `MockWebServer` endpoints)
 * - [FakeWearDataLayerHarness]
 * - [WorkManagerSyncScheduler] + [WatchReminderScheduler] with deterministic [nowInstant]
 * - [RecordingWatchComplicationUpdateRequester] & [RecordingWatchWidgetRefresher]
 */
class WearE2eHostRule(
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
) : ExternalResource() {

    @Volatile
    var nowInstant: Instant = VTodoFixtureFactory.DEFAULT_NOW

    @Volatile
    var alarmManagerOverride: (() -> AlarmManager?)? = null

    val storage = InMemoryE2eStorageRule(
        dispatcher = ioDispatcher,
        clockNow = { nowInstant },
    )
    val dataLayer = FakeWearDataLayerHarness()
    val complicationUpdateRequester = RecordingWatchComplicationUpdateRequester()
    val widgetRefresher = RecordingWatchWidgetRefresher(complicationUpdateRequester)

    lateinit var context: Context
        private set
    lateinit var container: WearDoWatchContainer
        private set

    private lateinit var receiverJob: CompletableJob

    override fun before() {
        nowInstant = VTodoFixtureFactory.DEFAULT_NOW
        alarmManagerOverride = null
        dataLayer.reset()
        complicationUpdateRequester.reset()
        widgetRefresher.reset()

        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().build(),
        )
        storage.start()
        receiverJob = SupervisorJob()

        val receiverScope = CoroutineScope(receiverJob + ioDispatcher)
        val calDavClient = CalDavClient(ioDispatcher = ioDispatcher, allowInsecureHttp = true)
        val wearDataLayerClient = dataLayer.asWearDataLayerClient()
        val workScheduler = WorkManagerSyncScheduler(context)
        val reminderScheduler = WatchReminderScheduler(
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
        val syncStatusTracker = InMemoryWatchSyncStatusTracker()
        val syncCoordinator = DefaultSyncCoordinator(
            taskRepository = storage.taskRepository,
            settingsRepository = storage.settingsRepository,
            calDavClient = calDavClient,
            dmfsTasksBridge = null,
            wearDataLayerClient = wearDataLayerClient,
            workScheduler = workScheduler,
            ioDispatcher = ioDispatcher,
            postSyncHook = createWatchPostSyncHook(
                taskRepository = storage.taskRepository,
                settingsRepository = storage.settingsRepository,
                reminderScheduler = reminderScheduler,
                widgetRefresher = widgetRefresher,
                syncStatusTracker = syncStatusTracker,
                nowProvider = { nowInstant },
            ),
        )
        val dataLayerSyncHandler = WatchDataLayerSyncHandler(
            taskRepository = storage.taskRepository,
            settingsRepository = storage.settingsRepository,
            syncCoordinator = syncCoordinator,
            reminderScheduler = reminderScheduler,
            widgetRefresher = widgetRefresher,
            syncStatusTracker = syncStatusTracker,
            nowProvider = { nowInstant },
        )

        container = object : WearDoWatchContainer {
            override val taskRepository: TaskRepository = storage.taskRepository
            override val settingsRepository: SettingsRepository = storage.settingsRepository
            override val calDavClient: CalDavClient = calDavClient
            override val wearDataLayerClient: WearDataLayerClient = wearDataLayerClient
            override val workScheduler: SyncWorkScheduler = workScheduler
            override val syncCoordinator: SyncCoordinator = syncCoordinator
            override val reminderScheduler: WatchReminderSchedulerContract = reminderScheduler
            override val complicationUpdateRequester: WatchComplicationUpdateRequester =
                this@WearE2eHostRule.complicationUpdateRequester
            override val widgetRefresher: WatchWidgetRefresher =
                this@WearE2eHostRule.widgetRefresher
            override val syncStatusTracker: InMemoryWatchSyncStatusTracker = syncStatusTracker
            override val dataLayerSyncHandler: WatchDataLayerSyncHandler = dataLayerSyncHandler
            override val ioDispatcher: CoroutineDispatcher = this@WearE2eHostRule.ioDispatcher
            override val mainDispatcher: CoroutineDispatcher = this@WearE2eHostRule.mainDispatcher
            override val receiverScope: CoroutineScope = receiverScope
        }

        WearDoWatchRuntime.containerProvider = { container }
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
        WearDoWatchRuntime.containerProvider = null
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
