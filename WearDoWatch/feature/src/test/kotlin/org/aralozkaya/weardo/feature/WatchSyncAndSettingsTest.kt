package org.aralozkaya.weardo.feature

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.google.android.gms.wearable.MessageEvent
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
import org.aralozkaya.weardo.feature.di.DefaultWearDoWatchContainer
import org.aralozkaya.weardo.feature.di.PlatformWatchWidgetRefresher
import org.aralozkaya.weardo.feature.di.WearDoWatchContainer
import org.aralozkaya.weardo.feature.di.WearDoWatchRuntime
import org.aralozkaya.weardo.feature.di.createWatchPostSyncHook
import org.aralozkaya.weardo.feature.sync.WatchDataLayerSyncHandler
import org.aralozkaya.weardo.feature.sync.WatchWearableListenerService
import org.aralozkaya.weardo.feature.ui.detail.WatchTaskDetailViewModel
import org.aralozkaya.weardo.feature.ui.editor.WatchTaskEditorViewModel
import org.aralozkaya.weardo.feature.ui.settings.WatchSettingsViewModel
import org.aralozkaya.weardo.feature.ui.tasks.WatchTaskListViewModel
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.ComplicationOption
import org.aralozkaya.weardo.shared.model.RecurrenceFrequency
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.aralozkaya.weardo.shared.model.TileLayoutOption
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardo.shared.sync.WearDataLayerCodec
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import org.aralozkaya.weardo.shared.sync.WearDoSyncWorker
import org.aralozkaya.weardo.shared.sync.WearDoWorkerFactory
import org.aralozkaya.weardo.shared.sync.WearNodeInfo
import org.aralozkaya.weardo.shared.sync.WearSyncConfigPayload
import org.aralozkaya.weardo.shared.sync.WearSyncRequestPayload
import org.aralozkaya.weardo.shared.sync.WearSyncWorkConstants
import org.aralozkaya.weardo.shared.sync.WearTaskMutationPayload
import org.aralozkaya.weardo.shared.sync.WearTasksSnapshotPayload
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class WatchSyncAndSettingsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var container: TestWearDoWatchContainer
    private lateinit var server: MockWebServer
    private val trackedViewModelStores = mutableListOf<ViewModelStore>()
    private val trackedViewModelJobs = mutableListOf<Job>()

    private inline fun <reified T : ViewModel> createTrackedViewModel(
        crossinline create: () -> T,
    ): T {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <VM : ViewModel> create(modelClass: Class<VM>): VM = create() as VM
        }
        val vm = ViewModelProvider(store, factory)[T::class.java]
        trackedViewModelStores += store
        trackedViewModelJobs += vm.viewModelScope.coroutineContext.job
        return vm
    }

    private fun clearAndJoinTrackedViewModels(drainScheduler: (() -> Unit)? = null) {
        val stores = trackedViewModelStores.toList()
        val jobs = trackedViewModelJobs.toList()
        trackedViewModelStores.clear()
        trackedViewModelJobs.clear()
        stores.forEach { it.clear() }
        runBlocking {
            withTimeout(5_000) {
                // An IO continuation can return to the test dispatcher after the initial cancellation.
                while (drainScheduler != null && jobs.any { !it.isCompleted }) {
                    drainScheduler()
                    kotlinx.coroutines.delay(10)
                }
                jobs.forEach { it.join() }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Before
    fun setUp() {
        trackedViewModelStores.clear()
        trackedViewModelJobs.clear()
        Dispatchers.setMain(Dispatchers.Unconfined)
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().build(),
        )
        container = TestWearDoWatchContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            useRecordingWorkScheduler = false,
        )
        server = MockWebServer()
        server.start()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After
    fun tearDown() {
        try {
            clearAndJoinTrackedViewModels()
            if (::server.isInitialized) {
                server.close()
            }
            if (::container.isInitialized) {
                container.close()
            }
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            Dispatchers.resetMain()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun standaloneDirectCalDavSync_succeedsWithZeroConnectedNodes_andUploadsOfflineTask(): Unit = runBlocking {
        container.fakeWearDataLayerClient.connectedNodes = emptyList()
        val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()

        container.settingsRepository.updateSyncConfig {
            SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/.well-known/caldav").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(collectionUrl),
                relayFallbackEnabled = false,
            )
        }

        // Enqueue offline-created task
        val localTask = TodoTask(
            id = "watch-local-1",
            uid = "watch-uid-1",
            collectionId = collectionUrl,
            summary = "Buy Coffee",
            priority = 2,
            syncState = SyncState.PENDING_CREATE,
            updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
        )
        container.taskRepository.upsertLocalTask(localTask)

        // 1) PUT response for offline task
        server.enqueue(
            MockResponse.Builder()
                .code(201)
                .addHeader("ETag", "\"e1\"")
                .build(),
        )
        // 2) REPORT response returning both the uploaded task and a server task
        val reportBody = """<?xml version="1.0" encoding="utf-8" ?>
<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
  <D:response>
    <D:href>/dav/calendars/alice/tasks/watch-uid-1.ics</D:href>
    <D:propstat>
      <D:prop>
        <D:getetag>"e1"</D:getetag>
        <C:calendar-data>BEGIN:VCALENDAR
VERSION:2.0
PRODID:-//Test//EN
BEGIN:VTODO
UID:watch-uid-1
DTSTAMP:20261203T100000Z
SUMMARY:Buy Coffee
PRIORITY:2
STATUS:NEEDS-ACTION
END:VTODO
END:VCALENDAR</C:calendar-data>
      </D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
  <D:response>
    <D:href>/dav/calendars/alice/tasks/server-uid-2.ics</D:href>
    <D:propstat>
      <D:prop>
        <D:getetag>"e2"</D:getetag>
        <C:calendar-data>BEGIN:VCALENDAR
VERSION:2.0
PRODID:-//Test//EN
BEGIN:VTODO
UID:server-uid-2
DTSTAMP:20261203T100000Z
SUMMARY:Server Watch Task
PRIORITY:1
STATUS:NEEDS-ACTION
END:VTODO
END:VCALENDAR</C:calendar-data>
      </D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
</D:multistatus>"""
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .addHeader("Content-Type", "application/xml; charset=utf-8")
                .body(reportBody)
                .build(),
        )

        val outcome = container.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        val success = outcome as SyncOutcome.Success
        assertThat(success.pushedMutations).isEqualTo(1)
        assertThat(success.pulledTasks).isEqualTo(2)
        assertThat(container.taskRepository.getPendingOperations()).isEmpty()

        val stored = container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(stored.map { it.summary }).containsExactly("Buy Coffee", "Server Watch Task")
        val uploaded = stored.first { it.uid == "watch-uid-1" }
        assertThat(uploaded.etag).isEqualTo("\"e1\"")
        assertThat(uploaded.syncState).isEqualTo(SyncState.SYNCED)
    }

    @Test
    fun syncConflict412_marksConflictWithoutInfiniteRetry_andResolveKeepLocalSucceeds(): Unit = runBlocking {
        val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
        container.settingsRepository.updateSyncConfig {
            SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/.well-known/caldav").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(collectionUrl),
                relayFallbackEnabled = false,
            )
        }
        container.taskRepository.applyRemoteSyncResult(
            collectionId = collectionUrl,
            remoteTasks = listOf(
                TodoTask(
                    id = "c1",
                    uid = "uid-c1",
                    collectionId = collectionUrl,
                    summary = "Brief",
                    etag = "v1",
                    remoteHref = "/dav/calendars/alice/tasks/uid-c1.ics",
                    syncState = SyncState.SYNCED,
                ),
            ),
            deleteMissingSyncedTasks = false,
        )
        val existing = container.taskRepository.observeTasks().first().first()
        container.taskRepository.upsertLocalTask(existing.copy(summary = "Brief Local Edit"))

        // PUT gets 412
        server.enqueue(MockResponse.Builder().code(412).build())
        // REPORT returns server v2
        val reportV2 = """<?xml version="1.0" encoding="utf-8" ?>
<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
  <D:response>
    <D:href>/dav/calendars/alice/tasks/uid-c1.ics</D:href>
    <D:propstat>
      <D:prop>
        <D:getetag>"v2"</D:getetag>
        <C:calendar-data>BEGIN:VCALENDAR
VERSION:2.0
PRODID:-//Test//EN
BEGIN:VTODO
UID:uid-c1
DTSTAMP:20261203T100000Z
SUMMARY:Brief Server v2
STATUS:NEEDS-ACTION
END:VTODO
END:VCALENDAR</C:calendar-data>
      </D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
</D:multistatus>"""
        server.enqueue(MockResponse.Builder().code(207).body(reportV2).build())

        val conflictOutcome = container.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(conflictOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
        val afterConflict = container.taskRepository.getTask(existing.id)!!
        assertThat(afterConflict.syncState).isEqualTo(SyncState.CONFLICT)
        assertThat(afterConflict.summary).isEqualTo("Brief Local Edit")

        // Now resolve keeping local: fetches v2, PUTs with v2 -> 204 v3, REPORT v3
        server.enqueue(MockResponse.Builder().code(207).body(reportV2).build())
        server.enqueue(MockResponse.Builder().code(204).addHeader("ETag", "\"v3\"").build())
        server.enqueue(MockResponse.Builder().code(207).body(reportV2.replace("\"v2\"", "\"v3\"").replace("Brief Server v2", "Brief Local Edit")).build())

        val resolved = container.syncCoordinator.resolveConflictKeepLocal(existing.id)
        assertThat(resolved).isInstanceOf(SyncOutcome.Success::class.java)
        val finalTask = container.taskRepository.getTask(existing.id)!!
        assertThat(finalTask.syncState).isEqualTo(SyncState.SYNCED)
        assertThat(finalTask.etag).isEqualTo("\"v3\"")
    }

    @Test
    fun companionRelaySync_handlesZeroNodesFailure_andConnectedSnapshotIngestion(): Unit = runBlocking {
        container.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.COMPANION_RELAY, relayFallbackEnabled = true)
        }
        container.taskRepository.upsertLocalTask(
            TodoTask(id = "r1", uid = "uid-r1", collectionId = "local", summary = "Watch Edit"),
        )

        // 0 nodes -> retryable failure, outbox preserved
        container.fakeWearDataLayerClient.connectedNodes = emptyList()
        val failOutcome = container.syncCoordinator.syncNow(SyncTrigger.COMPANION_RELAY)
        assertThat(failOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((failOutcome as SyncOutcome.Failure).retryable).isTrue()
        assertThat(container.taskRepository.getPendingOperations()).isNotEmpty()

        // Connect phone node & provide snapshot
        container.fakeWearDataLayerClient.connectedNodes = listOf(WearNodeInfo("phone-1", "Pixel", true))
        val remoteSnapshotTask = TodoTask(
            id = "s1",
            uid = "uid-s1",
            collectionId = "dmfs://list/1",
            summary = "Phone Relayed Task",
            status = TaskStatus.NEEDS_ACTION,
            syncState = SyncState.SYNCED,
        )
        container.fakeWearDataLayerClient.publishedSnapshots += WearTasksSnapshotPayload(
            tasks = listOf(remoteSnapshotTask),
            directories = listOf(CalDavDirectory(url = "dmfs://list/1", displayName = "Tasks", supportedComponents = setOf("VTODO"), supportsVTodo = true)),
            generatedAtEpochMs = System.currentTimeMillis(),
        )
        val okOutcome = container.syncCoordinator.syncNow(SyncTrigger.COMPANION_RELAY)
        assertThat(okOutcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(container.fakeWearDataLayerClient.sentSyncRequests).hasSize(1)
        val tasks = container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(tasks.map { it.summary }).contains("Phone Relayed Task")
    }

    @Test
    fun queuedWatchSnapshotCannotCrossAccountSwitch(): Unit = runBlocking {
        container.settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY, username = "alice") }
        val handler = WatchDataLayerSyncHandler(
            taskRepository = container.taskRepository,
            settingsRepository = container.settingsRepository,
            syncCoordinator = container.syncCoordinator,
            reminderScheduler = container.reminderScheduler,
            widgetRefresher = container.recordingWidgetRefresher,
            runWithSyncLock = { block ->
                container.settingsRepository.updateSyncConfig { it.copy(username = "bob") }
                block()
            },
        )
        val payload = WearTasksSnapshotPayload(
            tasks = listOf(TodoTask("previous", "previous", "dmfs:1", "Alice")),
            generatedAtEpochMs = 1L,
        )
        val result = runCatching { handler.onTasksSnapshotReceived(WearDataLayerCodec.encodeTasksSnapshot(payload)) }
        assertThat(result.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
        assertThat(container.taskRepository.getTask("previous")).isNull()
    }

    @Test
    fun dataLayerSyncHandler_normalizesDavx5ConfigToCompanionRelay_andIngestsTasksSnapshot(): Unit = runBlocking {
        val davx5Config = WearSyncConfigPayload(
            mode = SyncMode.DAVX5_PROVIDER,
            serverUrl = "https://cloud.example.com/remote.php/dav",
            username = "alice",
            password = "secret",
            selectedCollectionUrls = listOf("https://cloud.example.com/tasks"),
            periodicIntervalMinutes = 30,
            relayFallbackEnabled = true,
            pushedAtEpochMs = 1_700_000_000_000L,
        )
        val normalized = container.dataLayerSyncHandler.onSyncConfigReceived(
            WearDataLayerCodec.encodeSyncConfig(davx5Config),
        )
        assertThat(normalized).isNotNull()
        assertThat(normalized!!.mode).isEqualTo(SyncMode.COMPANION_RELAY)
        assertThat(container.settingsRepository.getSyncConfig().mode).isEqualTo(SyncMode.COMPANION_RELAY)
        assertThat(container.recordingComplicationRequester.requestCount).isGreaterThan(0)

        // Direct CalDAV config preserved as DIRECT_CALDAV
        val directConfig = davx5Config.copy(mode = SyncMode.DIRECT_CALDAV)
        val preserved = container.dataLayerSyncHandler.onSyncConfigReceived(
            WearDataLayerCodec.encodeSyncConfig(directConfig),
        )
        assertThat(preserved!!.mode).isEqualTo(SyncMode.DIRECT_CALDAV)
        container.settingsRepository.updateSyncConfig { it.copy(password = "watch-only") }
        container.dataLayerSyncHandler.onSyncConfigReceived(
            WearDataLayerCodec.encodeSyncConfig(directConfig.copy(password = "")),
        )
        assertThat(container.settingsRepository.getSyncConfig().password).isEqualTo("watch-only")

        // Tasks snapshot ingestion
        val snapshotPayload = WearTasksSnapshotPayload(
            tasks = listOf(
                TodoTask(
                    id = "snap-1",
                    uid = "snap-uid-1",
                    collectionId = "https://cloud.example.com/tasks",
                    summary = "Snapshot Task",
                    syncState = SyncState.SYNCED,
                ),
            ),
            directories = listOf(
                CalDavDirectory(
                    url = "https://cloud.example.com/tasks",
                    displayName = "Tasks",
                    supportedComponents = setOf("VTODO"),
                    supportsVTodo = true,
                ),
            ),
            generatedAtEpochMs = 1_700_000_000_100L,
        )
        val count = container.dataLayerSyncHandler.onTasksSnapshotReceived(
            WearDataLayerCodec.encodeTasksSnapshot(snapshotPayload),
        )
        assertThat(count).isEqualTo(1)
        val tasks = container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(tasks.map { it.summary }).containsExactly("Snapshot Task")

        val reply = snapshotPayload.copy(
            tasks = listOf(snapshotPayload.tasks.single().copy(summary = "Unmatched reply")),
            generatedAtEpochMs = Long.MAX_VALUE,
            requestId = "different-request",
        )
        assertThat(container.dataLayerSyncHandler.onTasksSnapshotReceived(WearDataLayerCodec.encodeTasksSnapshot(reply))).isEqualTo(0)
        assertThat(container.taskRepository.getTask("snap-1")?.summary).isEqualTo("Snapshot Task")
        val empty = snapshotPayload.copy(tasks = emptyList(), generatedAtEpochMs = snapshotPayload.generatedAtEpochMs + 1)
        container.dataLayerSyncHandler.onTasksSnapshotReceived(WearDataLayerCodec.encodeTasksSnapshot(empty))
        assertThat(container.taskRepository.getTask("snap-1")).isNotNull()
        val complete = empty.copy(
            completeCollectionIds = setOf(snapshotPayload.tasks.single().collectionId),
            generatedAtEpochMs = empty.generatedAtEpochMs + 1,
        )
        container.dataLayerSyncHandler.onTasksSnapshotReceived(WearDataLayerCodec.encodeTasksSnapshot(complete))
        assertThat(container.taskRepository.getTask("snap-1")).isNotNull()
        val older = snapshotPayload.copy(tasks = listOf(snapshotPayload.tasks.single().copy(summary = "Older clock")))
        val olderJson = WearDataLayerCodec.encodeTasksSnapshot(older)
        container.dataLayerSyncHandler.onTasksSnapshotReceived(olderJson)
        assertThat(container.taskRepository.getTask("snap-1")?.summary).isEqualTo("Snapshot Task")
        container.dataLayerSyncHandler.onTasksSnapshotReceived(olderJson, sourceNodeId = "replacement")
        assertThat(container.taskRepository.getTask("snap-1")?.summary).isEqualTo("Older clock")
    }

    @Test
    fun periodicWorkScheduler_clampsBelow15Minutes_andCancelUpdatesWorkManager() {
        val wm = WorkManager.getInstance(context)
        container.syncCoordinator.schedulePeriodicSync(0)
        container.syncCoordinator.schedulePeriodicSync(-10)
        val infos = wm.getWorkInfosForUniqueWork(WearSyncWorkConstants.WORK_NAME_PERIODIC_SYNC).get()
        assertThat(infos).isNotEmpty()
        assertThat(infos.first().state).isEqualTo(WorkInfo.State.ENQUEUED)

        container.syncCoordinator.cancelPeriodicSync()
        val afterCancel = wm.getWorkInfosForUniqueWork(WearSyncWorkConstants.WORK_NAME_PERIODIC_SYNC).get()
        assertThat(afterCancel.first().state).isEqualTo(WorkInfo.State.CANCELLED)
    }

    @Test
    fun watchSettingsViewModel_persistsNonSyncPreferencesWithoutMutatingSyncConfig(): Unit = runBlocking {
        container.settingsRepository.updateSyncConfig {
            SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = "https://nextcloud.example.com",
                username = "alice",
                password = "pw",
            )
        }
        val vm = createTrackedViewModel {
            WatchSettingsViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.widgetRefresher,
                syncStatusTracker = container.syncStatusTracker,
                ioDispatcher = Dispatchers.Unconfined,
            )
        }
        vm.setCompactWatchCards(true)
        vm.setHapticsEnabled(false)
        vm.setShowCompletedTasks(false)
        vm.setSortOrder(TaskSortOrder.PRIORITY)
        vm.setThemeMode(ThemeMode.DARK)
        vm.setDefaultPriority(2)
        vm.setDefaultReminderMinutes(45)
        vm.cycleDefaultTileLayout()
        vm.cycleDefaultComplicationOption()

        val deadline = System.currentTimeMillis() + 5_000L
        var savedSettings = container.settingsRepository.getAppSettings()
        while (savedSettings.defaultComplicationOption != ComplicationOption.OPEN_COUNT &&
            System.currentTimeMillis() < deadline
        ) {
            kotlinx.coroutines.delay(25)
            savedSettings = container.settingsRepository.getAppSettings()
        }
        assertThat(savedSettings.compactWatchCards).isTrue()
        assertThat(savedSettings.hapticsEnabled).isFalse()
        assertThat(savedSettings.showCompletedTasks).isFalse()
        assertThat(savedSettings.sortOrder).isEqualTo(TaskSortOrder.PRIORITY)
        assertThat(savedSettings.themeMode).isEqualTo(ThemeMode.DARK)
        assertThat(savedSettings.defaultPriority).isEqualTo(2)
        assertThat(savedSettings.defaultReminderMinutes).isEqualTo(45)
        assertThat(savedSettings.defaultTileLayout).isEqualTo(TileLayoutOption.SPLIT_NEXT_TASKS)
        assertThat(savedSettings.defaultComplicationOption).isEqualTo(ComplicationOption.OPEN_COUNT)

        // SyncConfig untouched
        val syncConfig = container.settingsRepository.getSyncConfig()
        assertThat(syncConfig.mode).isEqualTo(SyncMode.DIRECT_CALDAV)
        assertThat(syncConfig.serverUrl).isEqualTo("https://nextcloud.example.com")
    }

    @Test
    fun watchWearableListenerService_onMessageReceived_ingestsConfigAndSnapshot(): Unit = runBlocking {
        val previousProvider = WearDoWatchRuntime.containerProvider
        WearDoWatchRuntime.containerProvider = { container }
        try {
            val service = Robolectric.buildService(WatchWearableListenerService::class.java).create().get()
            val configPayload = WearSyncConfigPayload(
                mode = SyncMode.DAVX5_RELAY,
                serverUrl = "https://relay.example.com/dav",
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf("https://relay.example.com/dav/tasks/"),
                periodicIntervalMinutes = 30,
                relayFallbackEnabled = true,
                pushedAtEpochMs = 1_700_000_000_500L,
            )
            service.onMessageReceived(
                fakeMessageEvent(
                    path = WearDataLayerContract.PATH_SYNC_CONFIG,
                    data = WearDataLayerCodec.encodeSyncConfig(configPayload).toByteArray(StandardCharsets.UTF_8),
                ),
            )
            val snapshotPayload = WearTasksSnapshotPayload(
                tasks = listOf(
                    TodoTask(
                        id = "msg-task-1",
                        uid = "msg-uid-1",
                        collectionId = "https://relay.example.com/dav/tasks/",
                        summary = "Message Synced Task",
                        syncState = SyncState.SYNCED,
                    ),
                ),
                directories = emptyList(),
                generatedAtEpochMs = 1_700_000_000_600L,
            )
            service.onMessageReceived(
                fakeMessageEvent(
                    path = WearDataLayerContract.PATH_TASKS_SNAPSHOT,
                    data = WearDataLayerCodec.encodeTasksSnapshot(snapshotPayload).toByteArray(StandardCharsets.UTF_8),
                ),
            )
            container.awaitIdleReceivers()

            val storedConfig = container.settingsRepository.getSyncConfig()
            assertThat(storedConfig.mode).isEqualTo(SyncMode.COMPANION_RELAY)
            val storedTasks = container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(storedTasks.map { it.summary }).containsExactly("Message Synced Task")
        } finally {
            WearDoWatchRuntime.containerProvider = previousProvider
        }
    }

    @Test
    fun backgroundWorkerSync_triggersPostSyncHooks_refreshingWidgetsRemindersAndStatus(): Unit = runBlocking {
        val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
        container.settingsRepository.updateSyncConfig {
            SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/.well-known/caldav").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(collectionUrl),
                relayFallbackEnabled = false,
            )
        }
        val futureDue = Instant.now().plusSeconds(7200)
        val dueIcs = futureDue.toString().replace("-", "").replace(":", "").replace(Regex("\\.\\d+Z$"), "Z")
        val reportBody = """<?xml version="1.0" encoding="utf-8" ?>
<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
  <D:response>
    <D:href>/dav/calendars/alice/tasks/worker-uid-1.ics</D:href>
    <D:propstat>
      <D:prop>
        <D:getetag>"w1"</D:getetag>
        <C:calendar-data>BEGIN:VCALENDAR
VERSION:2.0
PRODID:-//Test//EN
BEGIN:VTODO
UID:worker-uid-1
DTSTAMP:20261203T100000Z
DUE:$dueIcs
SUMMARY:Worker Pulled Task
PRIORITY:1
STATUS:NEEDS-ACTION
BEGIN:VALARM
ACTION:DISPLAY
DESCRIPTION:Worker reminder
TRIGGER:-PT15M
END:VALARM
END:VTODO
END:VCALENDAR</C:calendar-data>
      </D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
</D:multistatus>"""
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .addHeader("Content-Type", "application/xml; charset=utf-8")
                .body(reportBody)
                .build(),
        )

        val worker = TestListenableWorkerBuilder<WearDoSyncWorker>(context)
            .setWorkerFactory(WearDoWorkerFactory { container.syncCoordinator })
            .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to SyncTrigger.PERIODIC.name))
            .build()

        val result = worker.doWork()
        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(container.recordingWidgetRefresher.refreshCount).isEqualTo(1)
        assertThat(container.recordingComplicationRequester.requestCount).isEqualTo(1)
        assertThat(container.syncStatusTracker.lastSyncedAt()).isNotNull()
        assertThat(container.syncStatusTracker.lastSyncMessage()).contains("1 pulled")

        val alarmManager = context.getSystemService(AlarmManager::class.java)!!
        assertThat(shadowOf(alarmManager).scheduledAlarms).isNotEmpty()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchTaskListViewModel_serializesConcurrentSyncs_coalescesManualPull_andDeduplicatesPostSyncHook(): Unit =
        runBlocking {
            // Part 1: Concurrency & in-flight pull coalescing (PROBE_1A / PROBE_1B)
            val testDispatcher = StandardTestDispatcher()
            val firstSyncStarted = CompletableDeferred<Unit>()
            val releaseFirstSync = CompletableDeferred<Unit>()
            val recordedTriggers = mutableListOf<SyncTrigger>()
            var syncIndex = 0
            val gatedCoordinator = object : SyncCoordinator {
                override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                    syncIndex++
                    val idx = syncIndex
                    recordedTriggers += trigger
                    return if (idx == 1) {
                        firstSyncStarted.complete(Unit)
                        releaseFirstSync.await()
                        SyncOutcome.Success(1, 1, 0)
                    } else {
                        SyncOutcome.Success(1, 2, 0)
                    }
                }

                override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
                override fun cancelPeriodicSync() = Unit
            }
            val gatedContainer = TestWearDoWatchContainer(
                context = context,
                tempDir = tempFolder.newFolder(),
                ioDispatcher = Dispatchers.IO,
                customSyncCoordinator = gatedCoordinator,
            )
            try {
                gatedContainer.settingsRepository.updateSyncConfig {
                    SyncConfig(mode = SyncMode.COMPANION_RELAY)
                }
                val vm = createTrackedViewModel {
                    WatchTaskListViewModel(
                        taskRepository = gatedContainer.taskRepository,
                        settingsRepository = gatedContainer.settingsRepository,
                        syncCoordinator = gatedCoordinator,
                        reminderScheduler = gatedContainer.reminderScheduler,
                        widgetRefresher = gatedContainer.widgetRefresher,
                        syncStatusTracker = gatedContainer.syncStatusTracker,
                        ioDispatcher = testDispatcher,
                    )
                }
                val collectorJob = launch { vm.uiState.collect { } }
                try {
                    withTimeout(5_000) {
                        while (vm.uiState.value.isLoading || vm.uiState.value.needsCompanionSetup) {
                            testDispatcher.scheduler.runCurrent()
                            kotlinx.coroutines.delay(10)
                        }
                    }

                    // Two rapid PERIODIC/manual calls before dispatcher advances -> only 1 initial sync launched
                    vm.syncNow(SyncTrigger.PERIODIC)
                    vm.syncNow(SyncTrigger.PERIODIC)
                    withTimeout(5_000) {
                        while (!firstSyncStarted.isCompleted) {
                            testDispatcher.scheduler.runCurrent()
                            kotlinx.coroutines.delay(10)
                        }
                    }
                    assertThat(recordedTriggers).containsExactly(SyncTrigger.PERIODIC)
                    withTimeout(5_000) { vm.uiState.first { it.isSyncing } }

                    // In-flight MANUAL_PULL_TO_REFRESH is coalesced (not dropped) and runs right after #1
                    vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                    vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                    releaseFirstSync.complete(Unit)
                    withTimeout(5_000) {
                        while (recordedTriggers.size < 2 || vm.uiState.value.isSyncing) {
                            testDispatcher.scheduler.runCurrent()
                            kotlinx.coroutines.delay(10)
                        }
                    }

                    assertThat(recordedTriggers).containsExactly(
                        SyncTrigger.PERIODIC,
                        SyncTrigger.MANUAL_PULL_TO_REFRESH,
                    ).inOrder()
                    withTimeout(5_000) { vm.uiState.first { !it.isSyncing } }
                } finally {
                    collectorJob.cancel()
                }
            } finally {
                clearAndJoinTrackedViewModels(
                    drainScheduler = { testDispatcher.scheduler.advanceUntilIdle() },
                )
                gatedContainer.close()
            }

            // Part 2: Non-duplication when DefaultSyncCoordinator's postSyncHook is active
            val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
            container.settingsRepository.updateSyncConfig {
                SyncConfig(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/.well-known/caldav").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(collectionUrl),
                    relayFallbackEnabled = false,
                )
            }
            server.enqueue(
                MockResponse.Builder()
                    .code(207)
                    .body("""<D:multistatus xmlns:D="DAV:"/>""")
                    .build(),
            )
            val prodVm = createTrackedViewModel {
                WatchTaskListViewModel(
                    taskRepository = container.taskRepository,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    syncStatusTracker = container.syncStatusTracker,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            val prodCollector = launch { prodVm.uiState.collect { } }
            try {
                prodVm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                withTimeout(5_000) {
                    prodVm.uiState.first { !it.isSyncing && it.lastSyncedAt != null }
                }
                // postSyncHook refreshed once; ViewModel must NOT duplicate widgetRefresher or recordSyncResult
                assertThat(container.recordingWidgetRefresher.refreshCount).isEqualTo(1)
                assertThat(container.recordingComplicationRequester.requestCount).isEqualTo(1)
                assertThat(container.syncStatusTracker.status.value.updateSeq).isEqualTo(1L)
            } finally {
                prodCollector.cancel()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchSettingsViewModel_serializesConcurrentSyncs_coalescesManualPull_andDeduplicatesPostSyncHook(): Unit =
        runBlocking {
                // Part 1: Concurrency & in-flight pull coalescing
                val testDispatcher = StandardTestDispatcher()
                val firstSyncStarted = CompletableDeferred<Unit>()
                val releaseFirstSync = CompletableDeferred<Unit>()
                val recordedTriggers = mutableListOf<SyncTrigger>()
                var syncIndex = 0
                val gatedCoordinator = object : SyncCoordinator {
                    override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                        syncIndex++
                        val idx = syncIndex
                        recordedTriggers += trigger
                        return if (idx == 1) {
                            firstSyncStarted.complete(Unit)
                            releaseFirstSync.await()
                            SyncOutcome.Success(1, 1, 0)
                        } else {
                            SyncOutcome.Success(1, 2, 0)
                        }
                    }

                    override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
                    override fun cancelPeriodicSync() = Unit
                }
                val gatedContainer = TestWearDoWatchContainer(
                    context = context,
                    tempDir = tempFolder.newFolder(),
                    ioDispatcher = Dispatchers.IO,
                    customSyncCoordinator = gatedCoordinator,
                )
                try {
                    gatedContainer.settingsRepository.updateSyncConfig {
                        SyncConfig(mode = SyncMode.COMPANION_RELAY)
                    }
                    val vm = createTrackedViewModel {
                        WatchSettingsViewModel(
                            settingsRepository = gatedContainer.settingsRepository,
                            taskRepository = gatedContainer.taskRepository,
                            syncCoordinator = gatedCoordinator,
                            reminderScheduler = gatedContainer.reminderScheduler,
                            widgetRefresher = gatedContainer.widgetRefresher,
                            syncStatusTracker = gatedContainer.syncStatusTracker,
                            ioDispatcher = testDispatcher,
                        )
                    }
                    val collectorJob = launch { vm.uiState.collect { } }
                    try {
                        withTimeout(5_000) {
                            while (vm.uiState.value.isLoading ||
                                vm.uiState.value.syncConfig.mode != SyncMode.COMPANION_RELAY
                            ) {
                                testDispatcher.scheduler.runCurrent()
                                kotlinx.coroutines.delay(10)
                            }
                        }

                        // Two rapid calls before dispatcher advances -> only 1 initial sync launched
                        vm.syncNow(SyncTrigger.PERIODIC)
                        vm.syncNow(SyncTrigger.PERIODIC)
                        withTimeout(5_000) {
                            while (!firstSyncStarted.isCompleted) {
                                testDispatcher.scheduler.runCurrent()
                                kotlinx.coroutines.delay(10)
                            }
                        }
                        assertThat(recordedTriggers).containsExactly(SyncTrigger.PERIODIC)
                        withTimeout(5_000) { vm.uiState.first { it.isSyncing } }

                        // In-flight MANUAL_PULL_TO_REFRESH is coalesced (not dropped) and runs right after #1
                        vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                        vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                        releaseFirstSync.complete(Unit)
                        withTimeout(5_000) {
                            while (recordedTriggers.size < 2 || vm.uiState.value.isSyncing) {
                                testDispatcher.scheduler.runCurrent()
                                kotlinx.coroutines.delay(10)
                            }
                        }

                        assertThat(recordedTriggers).containsExactly(
                            SyncTrigger.PERIODIC,
                            SyncTrigger.MANUAL_PULL_TO_REFRESH,
                        ).inOrder()
                        withTimeout(5_000) { vm.uiState.first { !it.isSyncing } }
                    } finally {
                        collectorJob.cancel()
                    }
                } finally {
                    clearAndJoinTrackedViewModels(
                        drainScheduler = { testDispatcher.scheduler.advanceUntilIdle() },
                    )
                    gatedContainer.close()
                }

                // Part 2: Non-duplication when DefaultSyncCoordinator's postSyncHook is active
                val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
                container.settingsRepository.updateSyncConfig {
                    SyncConfig(
                        mode = SyncMode.DIRECT_CALDAV,
                        serverUrl = server.url("/.well-known/caldav").toString(),
                        username = "alice",
                        password = "secret",
                        selectedCollectionUrls = listOf(collectionUrl),
                        relayFallbackEnabled = false,
                    )
                }
                server.enqueue(
                    MockResponse.Builder()
                        .code(207)
                        .body("""<D:multistatus xmlns:D="DAV:"/>""")
                        .build(),
                )
                var syncSchedulesCount = 0
                val countingReminderScheduler = object : WatchReminderSchedulerContract {
                    override suspend fun syncSchedules(tasks: List<TodoTask>) {
                        syncSchedulesCount++
                        container.reminderScheduler.syncSchedules(tasks)
                    }

                    override suspend fun scheduleTaskReminders(task: TodoTask) =
                        container.reminderScheduler.scheduleTaskReminders(task)

                    override suspend fun cancelTaskReminders(taskId: String) =
                        container.reminderScheduler.cancelTaskReminders(taskId)

                    override suspend fun scheduleSnooze(task: TodoTask, snoozeMinutes: Int) =
                        container.reminderScheduler.scheduleSnooze(task, snoozeMinutes)

                    override fun canScheduleExactAlarms(): Boolean =
                        container.reminderScheduler.canScheduleExactAlarms()

                    override fun buildExactAlarmSettingsIntent(): Intent =
                        container.reminderScheduler.buildExactAlarmSettingsIntent()
                }
                val hookBackedCoordinator = DefaultSyncCoordinator(
                    taskRepository = container.taskRepository,
                    settingsRepository = container.settingsRepository,
                    calDavClient = container.calDavClient,
                    dmfsTasksBridge = null,
                    wearDataLayerClient = container.wearDataLayerClient,
                    workScheduler = container.workScheduler,
                    ioDispatcher = Dispatchers.IO,
                    postSyncHook = createWatchPostSyncHook(
                        taskRepository = container.taskRepository,
                        settingsRepository = container.settingsRepository,
                        reminderScheduler = countingReminderScheduler,
                        widgetRefresher = container.recordingWidgetRefresher,
                        syncStatusTracker = container.syncStatusTracker,
                    ),
                )
                val prodVm = createTrackedViewModel {
                    WatchSettingsViewModel(
                        settingsRepository = container.settingsRepository,
                        taskRepository = container.taskRepository,
                        syncCoordinator = hookBackedCoordinator,
                        reminderScheduler = countingReminderScheduler,
                        widgetRefresher = container.recordingWidgetRefresher,
                        syncStatusTracker = container.syncStatusTracker,
                        ioDispatcher = Dispatchers.IO,
                    )
                }
                val prodCollector = launch { prodVm.uiState.collect { } }
                try {
                    prodVm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                    withTimeout(5_000) {
                        prodVm.uiState.first { !it.isSyncing && it.syncStatus.lastSyncedAt != null }
                    }
                    // postSyncHook ran once; ViewModel must NOT duplicate reminderScheduler, widgetRefresher, or recordSyncResult
                    assertThat(syncSchedulesCount).isEqualTo(1)
                    assertThat(container.recordingWidgetRefresher.refreshCount).isEqualTo(1)
                    assertThat(container.recordingComplicationRequester.requestCount).isEqualTo(1)
                    assertThat(container.syncStatusTracker.status.value.updateSeq).isEqualTo(1L)
                } finally {
                    prodCollector.cancel()
                }
        }

    @Test
    fun watchSettingsViewModel_surfacesStorageFailureWithoutCrashingScope() = runBlocking {
            var shouldFailNextWrite = true
            val failingSettingsRepo = object : SettingsRepository by container.settingsRepository {
                override suspend fun updateAppSettings(transform: (AppSettings) -> AppSettings) {
                    if (shouldFailNextWrite) {
                        shouldFailNextWrite = false
                        throw java.io.IOException("Simulated DataStore write failure")
                    }
                    container.settingsRepository.updateAppSettings(transform)
                }
            }
            val vm = createTrackedViewModel {
                WatchSettingsViewModel(
                    settingsRepository = failingSettingsRepo,
                    taskRepository = container.taskRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    syncStatusTracker = container.syncStatusTracker,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            val collectorJob = launch { vm.uiState.collect { } }
            try {
                vm.setCompactWatchCards(true)
                withTimeout(5_000) {
                    vm.uiState.first { it.statusMessage == "Simulated DataStore write failure" }
                }

                // viewModelScope remains alive and processes subsequent updates cleanly
                vm.clearStatusMessage()
                vm.setHapticsEnabled(false)
                withTimeout(5_000) {
                    vm.uiState.first { !it.appSettings.hapticsEnabled }
                }
                assertThat(vm.uiState.value.appSettings.hapticsEnabled).isFalse()
            } finally {
                collectorJob.cancel()
            }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchSettingsViewModel_clearsErrorStatusMessage_onSubsequentSuccessfulUpdateSettings_andPreservesSyncStatus(): Unit =
        runBlocking {
                container.syncStatusTracker.recordSyncResult("Last sync ok", Instant.parse("2026-12-03T10:00:00Z"))
                var failFirstWrite = true
                val flakySettingsRepo = object : SettingsRepository by container.settingsRepository {
                    override suspend fun updateAppSettings(transform: (AppSettings) -> AppSettings) {
                        if (failFirstWrite) {
                            failFirstWrite = false
                            throw java.io.IOException("Watch settings write boom")
                        }
                        container.settingsRepository.updateAppSettings(transform)
                    }
                }
                val vm = createTrackedViewModel {
                    WatchSettingsViewModel(
                        settingsRepository = flakySettingsRepo,
                        taskRepository = container.taskRepository,
                        syncCoordinator = container.syncCoordinator,
                        reminderScheduler = container.reminderScheduler,
                        widgetRefresher = container.recordingWidgetRefresher,
                        syncStatusTracker = container.syncStatusTracker,
                        ioDispatcher = Dispatchers.IO,
                    )
                }
                val collectorJob = launch { vm.uiState.collect { } }
                try {
                    vm.setCompactWatchCards(true)
                    withTimeout(5_000) {
                        vm.uiState.first { it.statusMessage == "Watch settings write boom" }
                    }

                    // Subsequent successful update clears stale error and unshadows syncStatus.lastSyncMessage
                    vm.setHapticsEnabled(false)
                    withTimeout(5_000) {
                        vm.uiState.first { !it.appSettings.hapticsEnabled && it.statusMessage == "Last sync ok" }
                    }
                    assertThat(vm.uiState.value.statusMessage).isEqualTo("Last sync ok")
                } finally {
                    collectorJob.cancel()
                }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchTaskListViewModel_surfacesSyncAndMutationErrorsWithoutCrashingScope(): Unit = runBlocking {
            container.settingsRepository.updateSyncConfig {
                SyncConfig(mode = SyncMode.COMPANION_RELAY)
            }
            var failNextToggle = true
            val flakyTaskRepo = object : TaskRepository by container.taskRepository {
                override suspend fun toggleComplete(id: String): TodoTask? {
                    if (failNextToggle) {
                        failNextToggle = false
                        throw java.io.IOException("Watch toggle DB error")
                    }
                    return container.taskRepository.toggleComplete(id)
                }
            }
            val throwingCoordinator = object : SyncCoordinator {
                override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                    throw java.io.IOException("Watch sync explosion")
                }

                override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
                override fun cancelPeriodicSync() = Unit
            }

            val vm = createTrackedViewModel {
                WatchTaskListViewModel(
                    taskRepository = flakyTaskRepo,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = throwingCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    syncStatusTracker = container.syncStatusTracker,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            val collectorJob = launch { vm.uiState.collect { } }
            try {
                vm.toggleComplete("any-id")
                withTimeout(5_000) {
                    vm.uiState.first { it.statusMessage == "Watch toggle DB error" }
                }

                vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                val afterSyncErr = withTimeout(5_000) {
                    vm.uiState.first { !it.isSyncing && it.statusMessage == "Watch sync explosion" }
                }
                assertThat(afterSyncErr.isSyncing).isFalse()

                // Scope remains alive: quickAdd succeeds and clears prior error
                assertThat(vm.quickAdd("Surviving watch task")).isTrue()
                withTimeout(5_000) {
                    vm.uiState.first { it.visibleRows.any { r -> r.summary == "Surviving watch task" } }
                }
            } finally {
                collectorJob.cancel()
            }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchTaskEditorViewModel_resetsIsSavingOnFailure_andRecoversOnRetry(): Unit = runBlocking {
            var failSave = true
            val flakyTaskRepo = object : TaskRepository by container.taskRepository {
                override suspend fun upsertLocalTask(task: TodoTask): TodoTask {
                    if (failSave) {
                        failSave = false
                        throw java.io.IOException("Watch editor DB error")
                    }
                    return container.taskRepository.upsertLocalTask(task)
                }
            }
            val editor = createTrackedViewModel {
                WatchTaskEditorViewModel(
                    taskRepository = flakyTaskRepo,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            editor.load(taskId = null, initialParentUid = null)
            withTimeout(5_000) { editor.uiState.first { it.isLoaded } }

            editor.updateSummary("Watch retry task")
            editor.saveTask()
            val afterFailure = withTimeout(5_000) {
                editor.uiState.first { !it.isSaving && it.validationErrors.isNotEmpty() }
            }
            assertThat(afterFailure.savedSuccessfully).isFalse()
            assertThat(afterFailure.validationErrors).contains("Watch editor DB error")

            editor.saveTask()
            val afterSuccess = withTimeout(5_000) {
                editor.uiState.first { it.savedSuccessfully && !it.isSaving }
            }
            assertThat(afterSuccess.savedSuccessfully).isTrue()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchTaskEditorViewModel_loadRetryAfterCancellationAndTransientFailure_reloadsExistingTask(): Unit =
        runBlocking {
                val existing = container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "watch-retry-load-1",
                        uid = "uid-watch-retry-load-1",
                        collectionId = "local",
                        summary = "Watch Recovered Task",
                        description = "Watch notes",
                        priority = 3,
                    ),
                )
                val attempts = AtomicInteger(0)
                val flakyTaskRepo = object : TaskRepository by container.taskRepository {
                    override suspend fun getTask(id: String): TodoTask? {
                        return when (attempts.incrementAndGet()) {
                            1 -> throw kotlinx.coroutines.CancellationException("Simulated watch load cancel")
                            2 -> throw java.io.IOException("Watch transient load error")
                            else -> container.taskRepository.getTask(id)
                        }
                    }
                }
                val editor = createTrackedViewModel {
                    WatchTaskEditorViewModel(
                        taskRepository = flakyTaskRepo,
                        settingsRepository = container.settingsRepository,
                        syncCoordinator = container.syncCoordinator,
                        reminderScheduler = container.reminderScheduler,
                        widgetRefresher = container.recordingWidgetRefresher,
                        ioDispatcher = Dispatchers.IO,
                    )
                }

                // Attempt 1: cancelled mid-load -> must NOT wedge loadedKey
                editor.load(taskId = existing.id, initialParentUid = null)
                withTimeout(5_000) {
                    while (attempts.get() < 1) {
                        kotlinx.coroutines.delay(10)
                    }
                    kotlinx.coroutines.delay(50)
                }
                assertThat(editor.uiState.value.isEditingExisting).isFalse()
                assertThat(editor.uiState.value.validationErrors).isEmpty()

                // Attempt 2: transient IOException -> surfaces error in non-saveable loadFailed state, must NOT wedge loadedKey
                editor.load(taskId = existing.id, initialParentUid = null)
                val afterFailure = withTimeout(5_000) {
                    editor.uiState.first { it.loadFailed && it.validationErrors.contains("Watch transient load error") }
                }
                assertThat(afterFailure.isLoaded).isFalse()
                assertThat(afterFailure.canSave).isFalse()
                assertThat(afterFailure.isEditingExisting).isFalse()
                assertThat(afterFailure.taskId).isEmpty()

                // Attempt 3: retry succeeds -> reloads existing task and clears stale error
                editor.load(taskId = existing.id, initialParentUid = null)
                val reloaded = withTimeout(5_000) {
                    editor.uiState.first { it.isLoaded && it.isEditingExisting }
                }
                assertThat(reloaded.taskId).isEqualTo(existing.id)
                assertThat(reloaded.summary).isEqualTo("Watch Recovered Task")
                assertThat(reloaded.description).isEqualTo("Watch notes")
                assertThat(reloaded.priority).isEqualTo(3)
                assertThat(reloaded.validationErrors).isEmpty()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchTaskEditorViewModel_concurrentOffMainSaveTask_launchesSingleUpsertAndResetsIsSaving(): Unit =
        runBlocking {
                val upsertStarted = CompletableDeferred<Unit>()
                val releaseUpsert = CompletableDeferred<Unit>()
                val upsertCount = AtomicInteger(0)
                val gatedRepo = object : TaskRepository by container.taskRepository {
                    override suspend fun upsertLocalTask(task: TodoTask): TodoTask {
                        upsertCount.incrementAndGet()
                        upsertStarted.complete(Unit)
                        releaseUpsert.await()
                        return container.taskRepository.upsertLocalTask(task)
                    }
                }
                val editor = createTrackedViewModel {
                    WatchTaskEditorViewModel(
                        taskRepository = gatedRepo,
                        settingsRepository = container.settingsRepository,
                        syncCoordinator = container.syncCoordinator,
                        reminderScheduler = container.reminderScheduler,
                        widgetRefresher = container.recordingWidgetRefresher,
                        ioDispatcher = Dispatchers.IO,
                    )
                }
                editor.load(taskId = null, initialParentUid = null)
                withTimeout(5_000) { editor.uiState.first { it.isLoaded } }

                // Early validation failure must release isSaving/inFlightSave cleanly
                editor.updateSummary("   ")
                editor.saveTask()
                assertThat(editor.uiState.value.isSaving).isFalse()
                assertThat(editor.uiState.value.validationErrors).isNotEmpty()

                editor.updateSummary("Watch concurrent off-Main save")

                val startGate = CompletableDeferred<Unit>()
                val callers = (1..8).map {
                    async(Dispatchers.Default) {
                        startGate.await()
                        editor.saveTask()
                    }
                }
                startGate.complete(Unit)
                callers.awaitAll()

                withTimeout(5_000) { upsertStarted.await() }
                assertThat(editor.uiState.value.isSaving).isTrue()
                assertThat(upsertCount.get()).isEqualTo(1)

                releaseUpsert.complete(Unit)
                val afterSave = withTimeout(5_000) {
                    editor.uiState.first { it.savedSuccessfully && !it.isSaving }
                }
                assertThat(upsertCount.get()).isEqualTo(1)
                assertThat(afterSave.isSaving).isFalse()
                assertThat(afterSave.validationErrors).isEmpty()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchTaskEditorViewModel_concurrentOffMainLoadStorm_neverClobbersIsLoaded(): Unit = runBlocking {
            val taskA = TodoTask(
                id = "watch-storm-a",
                uid = "uid-watch-storm-a",
                collectionId = "local",
                summary = "Watch Alpha",
            )
            val taskB = TodoTask(
                id = "watch-storm-b",
                uid = "uid-watch-storm-b",
                collectionId = "local",
                summary = "Watch Beta",
            )
            val tasks = listOf(taskA, taskB)
            val fastTaskRepo = object : TaskRepository by container.taskRepository {
                override fun observeTasks(filter: TaskFilter) = flowOf(tasks)
                override suspend fun getTask(id: String): TodoTask? = when (id) {
                    taskA.id -> taskA
                    taskB.id -> taskB
                    else -> null
                }
            }
            val fastSettingsRepo = object : SettingsRepository by container.settingsRepository {
                override suspend fun getAppSettings(): AppSettings = AppSettings()
                override suspend fun getSyncConfig(): SyncConfig = SyncConfig()
            }
            val editor = createTrackedViewModel {
                WatchTaskEditorViewModel(
                    taskRepository = fastTaskRepo,
                    settingsRepository = fastSettingsRepo,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    ioDispatcher = Dispatchers.Default,
                )
            }

            var wedgedRounds = 0
            for (round in 1..2_000) {
                val gate = CompletableDeferred<Unit>()
                val callers = (0 until 4).map { idx ->
                    val targetId = if ((round + idx) % 2 == 0) taskA.id else taskB.id
                    async(Dispatchers.Default) {
                        gate.await()
                        editor.load(taskId = targetId, initialParentUid = null)
                    }
                }
                gate.complete(Unit)
                callers.awaitAll()
                while (true) {
                    val children = editor.viewModelScope.coroutineContext.job.children.toList()
                    if (children.isEmpty()) break
                    children.forEach { it.join() }
                }
                if (!editor.uiState.value.isLoaded) {
                    wedgedRounds++
                }
            }
            assertThat(wedgedRounds).isEqualTo(0)
            assertThat(editor.uiState.value.isLoaded).isTrue()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchTaskEditorViewModel_deleteTask_serializesWithSaveAndDoubleDelete_andResetsIsSavingOnCancelAndFailure(): Unit =
        runBlocking {
                val existing = container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "watch-del-1",
                        uid = "uid-watch-del-1",
                        collectionId = "local",
                        summary = "Watch Task to Delete",
                    ),
                )

                // 1. New-task deleteTask() is a no-op
                val newEditor = createTrackedViewModel {
                    WatchTaskEditorViewModel(
                        taskRepository = container.taskRepository,
                        settingsRepository = container.settingsRepository,
                        syncCoordinator = container.syncCoordinator,
                        reminderScheduler = container.reminderScheduler,
                        widgetRefresher = container.recordingWidgetRefresher,
                        ioDispatcher = Dispatchers.IO,
                    )
                }
                newEditor.load(taskId = null, initialParentUid = null)
                withTimeout(5_000) { newEditor.uiState.first { it.isLoaded } }
                newEditor.deleteTask()
                assertThat(newEditor.uiState.value.isSaving).isFalse()
                assertThat(newEditor.uiState.value.deletedSuccessfully).isFalse()
                assertThat(container.recordingWidgetRefresher.refreshCount).isEqualTo(0)

                // 2. Gated deleteLocalTask: 8 concurrent deleteTask() + concurrent saveTask() -> single delete, single widget refresh
                val deleteStarted = CompletableDeferred<Unit>()
                val releaseDelete = CompletableDeferred<Unit>()
                val deleteCount = AtomicInteger(0)
                val upsertCount = AtomicInteger(0)
                val cancelCount = AtomicInteger(0)
                val gatedRepo = object : TaskRepository by container.taskRepository {
                    override suspend fun deleteLocalTask(id: String) {
                        deleteCount.incrementAndGet()
                        deleteStarted.complete(Unit)
                        releaseDelete.await()
                        container.taskRepository.deleteLocalTask(id)
                    }

                    override suspend fun upsertLocalTask(task: TodoTask): TodoTask {
                        upsertCount.incrementAndGet()
                        return container.taskRepository.upsertLocalTask(task)
                    }
                }
                val countingScheduler = object : WatchReminderSchedulerContract by container.reminderScheduler {
                    override suspend fun cancelTaskReminders(taskId: String) {
                        cancelCount.incrementAndGet()
                        container.reminderScheduler.cancelTaskReminders(taskId)
                    }
                }

                val editor = createTrackedViewModel {
                    WatchTaskEditorViewModel(
                        taskRepository = gatedRepo,
                        settingsRepository = container.settingsRepository,
                        syncCoordinator = container.syncCoordinator,
                        reminderScheduler = countingScheduler,
                        widgetRefresher = container.recordingWidgetRefresher,
                        ioDispatcher = Dispatchers.IO,
                    )
                }
                editor.load(taskId = existing.id, initialParentUid = null)
                withTimeout(5_000) { editor.uiState.first { it.isLoaded && it.isEditingExisting } }
                editor.updateSummary("Watch edited before delete")

                val startGate = CompletableDeferred<Unit>()
                val deleteCallers = (1..8).map {
                    async(Dispatchers.Default) {
                        startGate.await()
                        editor.deleteTask()
                    }
                }
                startGate.complete(Unit)
                deleteCallers.awaitAll()

                withTimeout(5_000) { deleteStarted.await() }
                assertThat(editor.uiState.value.isSaving).isTrue()
                assertThat(deleteCount.get()).isEqualTo(1)
                // Reminders must NOT be cancelled until local deletion commits.
                assertThat(cancelCount.get()).isEqualTo(0)

                // Concurrent saveTask() bursts while deleteTask() is in flight must execute 0 upserts
                val saveCallers = (1..4).map {
                    async(Dispatchers.Default) {
                        editor.saveTask()
                    }
                }
                saveCallers.awaitAll()
                assertThat(upsertCount.get()).isEqualTo(0)

                releaseDelete.complete(Unit)
                val afterDelete = withTimeout(5_000) {
                    editor.uiState.first { it.deletedSuccessfully && !it.isSaving }
                }
                assertThat(afterDelete.deletedSuccessfully).isTrue()
                assertThat(deleteCount.get()).isEqualTo(1)
                assertThat(cancelCount.get()).isEqualTo(1)
                assertThat(upsertCount.get()).isEqualTo(0)
                assertThat(container.recordingWidgetRefresher.refreshCount).isEqualTo(1)

                // Post-delete saveTask() must NOT resurrect the deleted task
                editor.saveTask()
                while (true) {
                    val children = editor.viewModelScope.coroutineContext.job.children.toList()
                    if (children.isEmpty()) break
                    children.forEach { it.join() }
                }
                assertThat(upsertCount.get()).isEqualTo(0)
                assertThat(container.taskRepository.getTask(existing.id)).isNull()

                // 3. CancellationException & IOException reset isSaving and allow retry
                val existing2 = container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "watch-del-retry-2",
                        uid = "uid-watch-del-retry-2",
                        collectionId = "local",
                        summary = "Watch Retry Delete",
                    ),
                )
                val deleteAttempts = AtomicInteger(0)
                val flakyRepo = object : TaskRepository by container.taskRepository {
                    override suspend fun deleteLocalTask(id: String) {
                        when (deleteAttempts.incrementAndGet()) {
                            1 -> throw CancellationException("Simulated watch delete cancel")
                            2 -> throw java.io.IOException("Simulated watch delete IO error")
                            else -> container.taskRepository.deleteLocalTask(id)
                        }
                    }
                }
                val retryEditor = createTrackedViewModel {
                    WatchTaskEditorViewModel(
                        taskRepository = flakyRepo,
                        settingsRepository = container.settingsRepository,
                        syncCoordinator = container.syncCoordinator,
                        reminderScheduler = container.reminderScheduler,
                        widgetRefresher = container.recordingWidgetRefresher,
                        ioDispatcher = Dispatchers.IO,
                    )
                }
                retryEditor.load(taskId = existing2.id, initialParentUid = null)
                withTimeout(5_000) { retryEditor.uiState.first { it.isLoaded && it.isEditingExisting } }

                retryEditor.deleteTask()
                while (true) {
                    val children = retryEditor.viewModelScope.coroutineContext.job.children.toList()
                    if (children.isEmpty()) break
                    children.forEach { it.join() }
                }
                assertThat(retryEditor.uiState.value.isSaving).isFalse()
                assertThat(retryEditor.uiState.value.deletedSuccessfully).isFalse()
                assertThat(retryEditor.uiState.value.validationErrors).isEmpty()

                retryEditor.deleteTask()
                val afterIoFail = withTimeout(5_000) {
                    retryEditor.uiState.first { !it.isSaving && it.validationErrors.isNotEmpty() }
                }
                assertThat(afterIoFail.deletedSuccessfully).isFalse()
                assertThat(afterIoFail.validationErrors).contains("Simulated watch delete IO error")

                retryEditor.deleteTask()
                val afterRetry = withTimeout(5_000) {
                    retryEditor.uiState.first { it.deletedSuccessfully && !it.isSaving }
                }
                assertThat(afterRetry.deletedSuccessfully).isTrue()
                assertThat(afterRetry.validationErrors).isEmpty()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchTaskDetailViewModel_deleteTask_serializesWithToggleCompleteAndDoubleDelete(): Unit = runBlocking {
            // 1. Gated deleteLocalTask: 8 concurrent deleteTask() + concurrent toggleComplete() -> single delete, 0 toggles
            val t1 = container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "detail-del-1",
                    uid = "uid-detail-del-1",
                    collectionId = "local",
                    summary = "Detail Task 1",
                ),
            )
            val deleteStarted = CompletableDeferred<Unit>()
            val releaseDelete = CompletableDeferred<Unit>()
            val deleteCount = AtomicInteger(0)
            val toggleCount = AtomicInteger(0)
            val scheduleCount = AtomicInteger(0)
            val cancelCount = AtomicInteger(0)
            val gatedRepo = object : TaskRepository by container.taskRepository {
                override suspend fun deleteLocalTask(id: String) {
                    deleteCount.incrementAndGet()
                    deleteStarted.complete(Unit)
                    releaseDelete.await()
                    container.taskRepository.deleteLocalTask(id)
                }

                override suspend fun toggleComplete(id: String): TodoTask? {
                    toggleCount.incrementAndGet()
                    return container.taskRepository.toggleComplete(id)
                }
            }
            val countingScheduler = object : WatchReminderSchedulerContract by container.reminderScheduler {
                override suspend fun scheduleTaskReminders(task: TodoTask) {
                    scheduleCount.incrementAndGet()
                    container.reminderScheduler.scheduleTaskReminders(task)
                }

                override suspend fun cancelTaskReminders(taskId: String) {
                    cancelCount.incrementAndGet()
                    container.reminderScheduler.cancelTaskReminders(taskId)
                }
            }

            val detailVm = createTrackedViewModel {
                WatchTaskDetailViewModel(
                    taskRepository = gatedRepo,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = countingScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            val baseline1 = detailVm.viewModelScope.coroutineContext.job.children.toSet()
            val collector = launch { detailVm.uiState.collect { } }
            try {
                detailVm.load(t1.id)
                withTimeout(5_000) { detailVm.uiState.first { it.task?.id == t1.id } }

                val gate = CompletableDeferred<Unit>()
                val deleteCallers = (1..8).map {
                    async(Dispatchers.Default) {
                        gate.await()
                        detailVm.deleteTask()
                    }
                }
                gate.complete(Unit)
                deleteCallers.awaitAll()

                withTimeout(5_000) { deleteStarted.await() }
                assertThat(deleteCount.get()).isEqualTo(1)
                // Reminders must NOT be cancelled until local deletion commits.
                assertThat(cancelCount.get()).isEqualTo(0)

                // Concurrent toggleComplete() while deleteTask() is in flight must be ignored
                val toggleCallers = (1..4).map {
                    async(Dispatchers.Default) {
                        detailVm.toggleComplete()
                    }
                }
                toggleCallers.awaitAll()
                assertThat(toggleCount.get()).isEqualTo(0)

                releaseDelete.complete(Unit)
                withTimeout(5_000) { detailVm.uiState.first { it.deleted } }

                // Post-delete toggleComplete must be ignored
                detailVm.toggleComplete()
                withTimeout(5_000) {
                    while (true) {
                        val children = detailVm.viewModelScope.coroutineContext.job.children
                            .filter { it !in baseline1 }
                            .toList()
                        if (children.isEmpty()) break
                        children.forEach { it.join() }
                    }
                }
                assertThat(deleteCount.get()).isEqualTo(1)
                assertThat(cancelCount.get()).isEqualTo(1)
                assertThat(toggleCount.get()).isEqualTo(0)
                assertThat(scheduleCount.get()).isEqualTo(0)
                assertThat(container.taskRepository.getTask(t1.id)).isNull()
            } finally {
                collector.cancel()
            }

            // 2. Gated toggleComplete + concurrent deleteTask -> serialized via mutationMutex, final state is deleted
            val t2 = container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "detail-del-2",
                    uid = "uid-detail-del-2",
                    collectionId = "local",
                    summary = "Detail Task 2",
                ),
            )
            val toggleStarted = CompletableDeferred<Unit>()
            val releaseToggle = CompletableDeferred<Unit>()
            val toggleCount2 = AtomicInteger(0)
            val deleteCount2 = AtomicInteger(0)
            val toggleFirstRepo = object : TaskRepository by container.taskRepository {
                override suspend fun toggleComplete(id: String): TodoTask? {
                    toggleCount2.incrementAndGet()
                    toggleStarted.complete(Unit)
                    releaseToggle.await()
                    return container.taskRepository.toggleComplete(id)
                }

                override suspend fun deleteLocalTask(id: String) {
                    deleteCount2.incrementAndGet()
                    container.taskRepository.deleteLocalTask(id)
                }
            }
            val detailVm2 = createTrackedViewModel {
                WatchTaskDetailViewModel(
                    taskRepository = toggleFirstRepo,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            val baseline2 = detailVm2.viewModelScope.coroutineContext.job.children.toSet()
            val collector2 = launch { detailVm2.uiState.collect { } }
            try {
                detailVm2.load(t2.id)
                withTimeout(5_000) { detailVm2.uiState.first { it.task?.id == t2.id } }

                detailVm2.toggleComplete()
                withTimeout(5_000) { toggleStarted.await() }
                detailVm2.deleteTask()

                releaseToggle.complete(Unit)
                withTimeout(5_000) { detailVm2.uiState.first { it.deleted } }
                withTimeout(5_000) {
                    while (true) {
                        val children = detailVm2.viewModelScope.coroutineContext.job.children
                            .filter { it !in baseline2 }
                            .toList()
                        if (children.isEmpty()) break
                        children.forEach { it.join() }
                    }
                }
                assertThat(toggleCount2.get()).isEqualTo(1)
                assertThat(deleteCount2.get()).isEqualTo(1)
                assertThat(container.taskRepository.getTask(t2.id)).isNull()
            } finally {
                collector2.cancel()
            }

            // 3. Cancellation / IOException resets inFlightDelete cleanly so retry delete succeeds
            val t3 = container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "detail-del-3",
                    uid = "uid-detail-del-3",
                    collectionId = "local",
                    summary = "Detail Task 3",
                ),
            )
            val deleteAttempts3 = AtomicInteger(0)
            val flakyDetailRepo = object : TaskRepository by container.taskRepository {
                override suspend fun deleteLocalTask(id: String) {
                    when (deleteAttempts3.incrementAndGet()) {
                        1 -> throw CancellationException("Simulated detail delete cancel")
                        2 -> throw java.io.IOException("Simulated detail delete IO failure")
                        else -> container.taskRepository.deleteLocalTask(id)
                    }
                }
            }
            val detailVm3 = createTrackedViewModel {
                WatchTaskDetailViewModel(
                    taskRepository = flakyDetailRepo,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            val baseline3 = detailVm3.viewModelScope.coroutineContext.job.children.toSet()
            val collector3 = launch { detailVm3.uiState.collect { } }
            try {
                detailVm3.load(t3.id)
                withTimeout(5_000) { detailVm3.uiState.first { it.task?.id == t3.id } }

                detailVm3.deleteTask()
                withTimeout(5_000) {
                    while (true) {
                        val children = detailVm3.viewModelScope.coroutineContext.job.children
                            .filter { it !in baseline3 }
                            .toList()
                        if (children.isEmpty()) break
                        children.forEach { it.join() }
                    }
                }
                assertThat(detailVm3.uiState.value.deleted).isFalse()

                detailVm3.deleteTask()
                withTimeout(5_000) {
                    while (true) {
                        val children = detailVm3.viewModelScope.coroutineContext.job.children
                            .filter { it !in baseline3 }
                            .toList()
                        if (children.isEmpty()) break
                        children.forEach { it.join() }
                    }
                }
                assertThat(detailVm3.uiState.value.deleted).isFalse()

                detailVm3.deleteTask()
                withTimeout(5_000) { detailVm3.uiState.first { it.deleted } }
                assertThat(detailVm3.uiState.value.deleted).isTrue()
            } finally {
                collector3.cancel()
            }
    }

    private fun fakeMessageEvent(path: String, data: ByteArray): MessageEvent = object : MessageEvent {
        override fun getRequestId(): Int = 1
        override fun getPath(): String = path
        override fun getData(): ByteArray = data
        override fun getSourceNodeId(): String = "phone-node-1"
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchTaskListViewModel_15xConcurrentToggleVsDelete_neverResurrectsDeletedSyncedTask(): Unit = runBlocking {
            val colUrl = "https://cal.example.com/tasks/"
            val vm = createTrackedViewModel {
                WatchTaskListViewModel(
                    taskRepository = container.taskRepository,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    syncStatusTracker = container.syncStatusTracker,
                    ioDispatcher = Dispatchers.Default,
                )
            }
            val baselineChildren = vm.viewModelScope.coroutineContext.job.children.toSet()

            repeat(15) { idx ->
                val taskId = "toggle-del-race-$idx"
                container.taskRepository.applyRemoteSyncResult(
                    collectionId = colUrl,
                    remoteTasks = listOf(
                        TodoTask(
                            id = taskId,
                            uid = "uid-$taskId",
                            collectionId = colUrl,
                            summary = "Synced $idx",
                            etag = "\"etag-$idx\"",
                            remoteHref = "${colUrl}uid-$taskId.ics",
                            syncState = SyncState.SYNCED,
                        ),
                    ),
                    deleteMissingSyncedTasks = false,
                )

                val gate = CompletableDeferred<Unit>()
                val jobs = listOf(
                    async(Dispatchers.Default) {
                        gate.await()
                        vm.toggleComplete(taskId)
                    },
                    async(Dispatchers.Default) {
                        gate.await()
                        vm.deleteTask(taskId)
                    },
                )
                gate.complete(Unit)
                jobs.awaitAll()
                withTimeout(5_000) {
                    while (true) {
                        val children = vm.viewModelScope.coroutineContext.job.children
                            .filter { it !in baselineChildren }
                            .toList()
                        if (children.isEmpty()) break
                        children.forEach { it.join() }
                    }
                }

                assertThat(container.taskRepository.getTask(taskId)?.syncState)
                    .isEqualTo(SyncState.PENDING_DELETE)
            }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchTaskListAndSettingsViewModel_preCancelledScope_neverWedgeIsSyncingFlow(): Unit = runBlocking {
            val listStore = ViewModelStore()
            val listFactory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = WatchTaskListViewModel(
                    taskRepository = container.taskRepository,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    syncStatusTracker = container.syncStatusTracker,
                    ioDispatcher = Dispatchers.IO,
                ) as T
            }
            val listVm = ViewModelProvider(listStore, listFactory)[WatchTaskListViewModel::class.java]
            trackedViewModelStores += listStore
            trackedViewModelJobs += listVm.viewModelScope.coroutineContext.job
            listStore.clear()
            listVm.syncNow()

            val listSyncField = WatchTaskListViewModel::class.java.getDeclaredField("isSyncingFlow")
            listSyncField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val listInternalSync = listSyncField.get(listVm) as kotlinx.coroutines.flow.StateFlow<Boolean>
            assertThat(listInternalSync.value).isFalse()
            assertThat(listVm.uiState.value.isSyncing).isFalse()

            val settingsStore = ViewModelStore()
            val settingsFactory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = WatchSettingsViewModel(
                    settingsRepository = container.settingsRepository,
                    taskRepository = container.taskRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    syncStatusTracker = container.syncStatusTracker,
                    ioDispatcher = Dispatchers.IO,
                ) as T
            }
            val settingsVm = ViewModelProvider(settingsStore, settingsFactory)[WatchSettingsViewModel::class.java]
            trackedViewModelStores += settingsStore
            trackedViewModelJobs += settingsVm.viewModelScope.coroutineContext.job
            settingsStore.clear()
            settingsVm.syncNow()

            val settingsSyncField = WatchSettingsViewModel::class.java.getDeclaredField("isSyncingFlow")
            settingsSyncField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val settingsInternalSync = settingsSyncField.get(settingsVm) as kotlinx.coroutines.flow.StateFlow<Boolean>
            assertThat(settingsInternalSync.value).isFalse()
            assertThat(settingsVm.uiState.value.isSyncing).isFalse()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchSettingsViewModel_slowUpdateSettings_doesNotClobberNewerErrorOrSyncStatus(): Unit = runBlocking {
            val slowWriteStarted = CompletableDeferred<Unit>()
            val releaseSlowWrite = CompletableDeferred<Unit>()
            val writeAttempt = AtomicInteger(0)
            val racingRepo = object : SettingsRepository by container.settingsRepository {
                override suspend fun updateAppSettings(transform: (AppSettings) -> AppSettings) {
                    when (writeAttempt.incrementAndGet()) {
                        1 -> {
                            slowWriteStarted.complete(Unit)
                            releaseSlowWrite.await()
                            container.settingsRepository.updateAppSettings(transform)
                        }
                        2 -> throw java.io.IOException("Newer watch settings failure")
                        else -> container.settingsRepository.updateAppSettings(transform)
                    }
                }
            }
            val vm = createTrackedViewModel {
                WatchSettingsViewModel(
                    settingsRepository = racingRepo,
                    taskRepository = container.taskRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    syncStatusTracker = container.syncStatusTracker,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            val baselineChildren = vm.viewModelScope.coroutineContext.job.children.toSet()
            val collector = launch { vm.uiState.collect { } }
            try {
                vm.setHapticsEnabled(false)
                withTimeout(5_000) { slowWriteStarted.await() }
                vm.setCompactWatchCards(true)
                releaseSlowWrite.complete(Unit)

                withTimeout(5_000) {
                    vm.uiState.first { it.statusMessage == "Newer watch settings failure" }
                }
                withTimeout(5_000) {
                    while (true) {
                        val children = vm.viewModelScope.coroutineContext.job.children
                            .filter { it !in baselineChildren }
                            .toList()
                        if (children.isEmpty()) break
                        children.forEach { it.join() }
                    }
                }
                assertThat(vm.uiState.value.statusMessage).isEqualTo("Newer watch settings failure")
            } finally {
                collector.cancel()
            }
    }

    @Test
    fun watchWearableListenerService_serializesConcurrentMessagesFifo_andIsolatesErrors(): Unit = runBlocking {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val thirdCompleted = CompletableDeferred<Unit>()
        val configCallCount = AtomicInteger(0)

        val customSettingsRepo = object : SettingsRepository by container.settingsRepository {
            override suspend fun updateSyncConfig(transform: (SyncConfig) -> SyncConfig) {
                val idx = configCallCount.incrementAndGet()
                events += "config-$idx-start"
                if (idx == 1) {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
                if (idx == 2) {
                    events += "config-$idx-throw"
                    throw IllegalStateException("Simulated config handler failure")
                }
                container.settingsRepository.updateSyncConfig(transform)
                events += "config-$idx-end"
            }
        }
        val customTaskRepo = object : TaskRepository by container.taskRepository {
            override suspend fun applyRemoteSyncResult(
                collectionId: String,
                remoteTasks: List<TodoTask>,
                deleteMissingSyncedTasks: Boolean,
            ) {
                if (remoteTasks.any { it.id == "fifo-1" }) {
                    events += "snapshot-start"
                    container.taskRepository.applyRemoteSyncResult(collectionId, remoteTasks, deleteMissingSyncedTasks)
                    events += "snapshot-end"
                    thirdCompleted.complete(Unit)
                } else {
                    container.taskRepository.applyRemoteSyncResult(collectionId, remoteTasks, deleteMissingSyncedTasks)
                }
            }
        }
        val customHandler = WatchDataLayerSyncHandler(
            taskRepository = customTaskRepo,
            settingsRepository = customSettingsRepo,
            syncCoordinator = container.syncCoordinator,
            reminderScheduler = container.reminderScheduler,
            widgetRefresher = container.recordingWidgetRefresher,
            syncStatusTracker = container.syncStatusTracker,
        )
        val customContainer = object : WearDoWatchContainer by container {
            override val dataLayerSyncHandler: WatchDataLayerSyncHandler = customHandler
        }
        WearDoWatchRuntime.containerProvider = { customContainer }
        try {
            val service = Robolectric.setupService(WatchWearableListenerService::class.java)
            val cfgBytes = WearDataLayerCodec.encodeSyncConfig(
                WearSyncConfigPayload(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = "https://cal.example.com/dav/",
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf("https://cal.example.com/dav/tasks/"),
                    periodicIntervalMinutes = 30,
                    relayFallbackEnabled = true,
                    pushedAtEpochMs = 1_700_000_000_000L,
                ),
            ).toByteArray(StandardCharsets.UTF_8)
            val snapBytes = WearDataLayerCodec.encodeTasksSnapshot(
                WearTasksSnapshotPayload(
                    tasks = listOf(
                        TodoTask(
                            id = "fifo-1",
                            uid = "uid-fifo-1",
                            collectionId = "local",
                            summary = "FIFO Snapshot",
                            syncState = SyncState.SYNCED,
                        ),
                    ),
                    directories = emptyList(),
                    generatedAtEpochMs = 1_700_000_000_100L,
                ),
            ).toByteArray(StandardCharsets.UTF_8)

            // 1. First config message pauses on releaseFirst
            service.onMessageReceived(fakeMessageEvent(WearDataLayerContract.PATH_SYNC_CONFIG, cfgBytes))
            withTimeout(5_000) { firstStarted.await() }

            // 2. Second config message (throws) and 3. snapshot message arrive while 1 is still running
            service.onMessageReceived(fakeMessageEvent(WearDataLayerContract.PATH_SYNC_CONFIG, cfgBytes))
            service.onMessageReceived(fakeMessageEvent(WearDataLayerContract.PATH_TASKS_SNAPSHOT, snapBytes))

            // Neither 2 nor 3 may start before 1 finishes
            assertThat(events).containsExactly("config-1-start")

            releaseFirst.complete(Unit)
            withTimeout(5_000) { thirdCompleted.await() }
            container.awaitIdleReceivers()

            assertThat(events).containsExactly(
                "config-1-start",
                "config-1-end",
                "config-2-start",
                "config-2-throw",
                "snapshot-start",
                "snapshot-end",
            ).inOrder()
            assertThat(container.taskRepository.getTask("fifo-1")?.summary).isEqualTo("FIFO Snapshot")
        } finally {
            WearDoWatchRuntime.containerProvider = null
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchTaskEditorViewModel_updateRecurrenceFrequency_clearsIncompatiblePartsForIcsExport(): Unit =
        runBlocking {
                container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "watch-rrule-1",
                        uid = "uid-watch-rrule-1",
                        collectionId = "local",
                        summary = "Monthly to weekly task",
                        recurrenceRule = "FREQ=MONTHLY;BYMONTHDAY=15;BYMONTH=6",
                        updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
                    ),
                )
                val editor = createTrackedViewModel {
                    WatchTaskEditorViewModel(
                        taskRepository = container.taskRepository,
                        settingsRepository = container.settingsRepository,
                        syncCoordinator = container.syncCoordinator,
                        reminderScheduler = container.reminderScheduler,
                        widgetRefresher = container.recordingWidgetRefresher,
                        ioDispatcher = Dispatchers.IO,
                    )
                }
                editor.load(taskId = "watch-rrule-1", initialParentUid = null)
                withTimeout(5_000) { editor.uiState.first { it.isLoaded } }

                assertThat(editor.uiState.value.recurrenceFrequency).isEqualTo(RecurrenceFrequency.MONTHLY)
                assertThat(editor.uiState.value.recurrenceByMonthDay).containsExactly(15)
                assertThat(editor.uiState.value.recurrenceByMonth).containsExactly(6)

                editor.updateRecurrenceFrequency(RecurrenceFrequency.WEEKLY)
                assertThat(editor.uiState.value.recurrenceByMonthDay).isEmpty()
                assertThat(editor.uiState.value.recurrenceByMonth).isEmpty()

                editor.saveTask()
                withTimeout(5_000) { editor.uiState.first { it.savedSuccessfully && !it.isSaving } }

                val saved = container.taskRepository.getTask("watch-rrule-1")!!
                assertThat(saved.recurrenceRule).isEqualTo("FREQ=WEEKLY")
                assertThat(saved.recurrenceRule).doesNotContain("BYMONTHDAY")
                assertThat(saved.recurrenceRule).doesNotContain("BYMONTH")

                val exported = IcsCodec.exportTasks(listOf(saved))
                val reparsed = IcsCodec.parseTasks(exported).single()
                assertThat(reparsed.recurrenceRule).contains("FREQ=WEEKLY")
                assertThat(reparsed.recurrenceRule).doesNotContain("BYMONTHDAY")
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun watchTaskListAndSettingsViewModel_reflectPreExistingAndLiveSyncStatusOnFrame1BeforeUpstreamReposEmit(): Unit =
        runBlocking {
                val initialSyncAt = Instant.parse("2026-12-14T18:00:00Z")
                val updatedSyncAt = Instant.parse("2026-12-14T18:05:00Z")
                container.syncStatusTracker.recordPeriodicScheduled(true)
                container.syncStatusTracker.recordSyncResult("Synced standalone", initialSyncAt)

                val suspendedTaskRepo = object : TaskRepository by container.taskRepository {
                    override fun observeTasks(filter: TaskFilter) = flow<List<TodoTask>> {
                        awaitCancellation()
                    }
                }
                val suspendedSettingsRepo = object : SettingsRepository by container.settingsRepository {
                    override fun observeAppSettings() = flow<AppSettings> {
                        awaitCancellation()
                    }

                    override fun observeSyncConfig() = flow<SyncConfig> {
                        awaitCancellation()
                    }
                }

                val listVm = createTrackedViewModel {
                    WatchTaskListViewModel(
                        taskRepository = suspendedTaskRepo,
                        settingsRepository = suspendedSettingsRepo,
                        syncCoordinator = container.syncCoordinator,
                        reminderScheduler = container.reminderScheduler,
                        widgetRefresher = container.recordingWidgetRefresher,
                        syncStatusTracker = container.syncStatusTracker,
                        ioDispatcher = Dispatchers.IO,
                    )
                }
                val settingsVm = createTrackedViewModel {
                    WatchSettingsViewModel(
                        settingsRepository = suspendedSettingsRepo,
                        taskRepository = suspendedTaskRepo,
                        syncCoordinator = container.syncCoordinator,
                        reminderScheduler = container.reminderScheduler,
                        widgetRefresher = container.recordingWidgetRefresher,
                        syncStatusTracker = container.syncStatusTracker,
                        ioDispatcher = Dispatchers.IO,
                    )
                }

                // Frame 1 (immediately after construction, before any collector or Room/DataStore emission)
                assertThat(listVm.uiState.value.statusMessage).isEqualTo("Synced standalone")
                assertThat(listVm.uiState.value.lastSyncedAt).isEqualTo(initialSyncAt)
                assertThat(listVm.uiState.value.isPeriodicScheduled).isTrue()

                assertThat(settingsVm.uiState.value.statusMessage).isEqualTo("Synced standalone")
                assertThat(settingsVm.uiState.value.syncStatus.lastSyncedAt).isEqualTo(initialSyncAt)
                assertThat(settingsVm.uiState.value.syncStatus.isPeriodicScheduled).isTrue()

                // Live syncStatusTracker updates propagate immediately even while Room/DataStore never emit
                val listCollector = launch { listVm.uiState.collect { } }
                val settingsCollector = launch { settingsVm.uiState.collect { } }
                try {
                    container.syncStatusTracker.recordPeriodicScheduled(false)
                    container.syncStatusTracker.recordSyncResult("Updated standalone", updatedSyncAt)

                    withTimeout(5_000) {
                        listVm.uiState.first {
                            it.statusMessage == "Updated standalone" &&
                                it.lastSyncedAt == updatedSyncAt &&
                                !it.isPeriodicScheduled
                        }
                        settingsVm.uiState.first {
                            it.statusMessage == "Updated standalone" &&
                                it.syncStatus.lastSyncedAt == updatedSyncAt &&
                                !it.syncStatus.isPeriodicScheduled
                        }
                    }
                } finally {
                    listCollector.cancel()
                    settingsCollector.cancel()
                }
        }

    @Test
    fun watchDataLayerSyncHandler_waitsForSyncViaCompanionRelayLock_andNeverResurrectsDeletedPendingCreate(): Unit =
        runBlocking {
            val remoteCol = "https://cloud.example.com/dav/tasks/"
            val remoteDir = CalDavDirectory(
                url = remoteCol,
                displayName = "Tasks",
                supportedComponents = setOf("VTODO"),
                supportsVTodo = true,
            )
            container.settingsRepository.updateSyncConfig {
                SyncConfig(mode = SyncMode.COMPANION_RELAY, relayFallbackEnabled = true)
            }
            val created = container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "watch-race-1",
                    uid = "u-watch-handler-race",
                    collectionId = "local",
                    summary = "Transient watch task",
                    updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
                ),
            )

            val snapshotPayload = WearTasksSnapshotPayload(
                tasks = listOf(
                    created.copy(
                        id = "u-watch-handler-race",
                        collectionId = remoteCol,
                        etag = "\"etag-1\"",
                        remoteHref = "${remoteCol}u-watch-handler-race.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
                directories = listOf(remoteDir),
                generatedAtEpochMs = 1_700_000_000_200L,
            )
            val snapshotJson = WearDataLayerCodec.encodeTasksSnapshot(snapshotPayload)

            val createSent = CompletableDeferred<Unit>()
            val allowCreateFinish = CompletableDeferred<Unit>()
            val snapshotReadStarted = CompletableDeferred<Unit>()
            val releaseSnapshotRead = CompletableDeferred<Unit>()
            val sentMutations = java.util.Collections.synchronizedList(mutableListOf<WearTaskMutationPayload>())

            val gatedDataLayer = object : WearDataLayerClient {
                override suspend fun isWatchAppInstalled(): Boolean = true
                override suspend fun getConnectedNodes(): List<WearNodeInfo> =
                    listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true))
                override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean = true
                private var echoedId: String? = null
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int {
                    echoedId = request.requestId
                    return 1
                }
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int {
                    sentMutations += mutation
                    if (mutation.operation == MutationOperation.CREATE.name && !createSent.isCompleted) {
                        createSent.complete(Unit)
                        allowCreateFinish.await()
                    }
                    return 1
                }
                override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload {
                    snapshotReadStarted.complete(Unit)
                    releaseSnapshotRead.await()
                    return snapshotPayload.copy(requestId = echoedId)
                }
            }

            val events = java.util.Collections.synchronizedList(mutableListOf<String>())
            val spyTaskRepo = object : TaskRepository by container.taskRepository {
                override suspend fun applyRemoteSyncResult(
                    collectionId: String,
                    remoteTasks: List<TodoTask>,
                    deleteMissingSyncedTasks: Boolean,
                ) {
                    events += "apply:$collectionId:${remoteTasks.size}"
                    container.taskRepository.applyRemoteSyncResult(
                        collectionId = collectionId,
                        remoteTasks = remoteTasks,
                        deleteMissingSyncedTasks = deleteMissingSyncedTasks,
                    )
                }
            }

            val coordinator = DefaultSyncCoordinator(
                taskRepository = spyTaskRepo,
                settingsRepository = container.settingsRepository,
                calDavClient = container.calDavClient,
                dmfsTasksBridge = null,
                wearDataLayerClient = gatedDataLayer,
                workScheduler = container.workScheduler,
                ioDispatcher = Dispatchers.IO,
                postSyncHook = createWatchPostSyncHook(
                    taskRepository = spyTaskRepo,
                    settingsRepository = container.settingsRepository,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    syncStatusTracker = container.syncStatusTracker,
                ),
            )
            val handler = WatchDataLayerSyncHandler(
                taskRepository = spyTaskRepo,
                settingsRepository = container.settingsRepository,
                syncCoordinator = coordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                syncStatusTracker = container.syncStatusTracker,
                runWithSyncLock = { block -> coordinator.withSyncLock { block() } },
            )

            val syncJob = async(Dispatchers.IO) {
                coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            }
            withTimeout(5_000) { createSent.await() }
            allowCreateFinish.complete(Unit)
            withTimeout(5_000) { snapshotReadStarted.await() }

            // User deletes local PENDING_CREATE task while syncViaCompanionRelay awaits snapshot read
            container.taskRepository.deleteLocalTask(created.id)
            assertThat(container.taskRepository.getTask(created.id)?.syncState).isEqualTo(SyncState.PENDING_DELETE)

            // Concurrent snapshot message arrives on WearDataLayer while syncViaCompanionRelay holds syncMutex
            val handlerJob = async(Dispatchers.IO) {
                handler.onTasksSnapshotReceived(snapshotJson)
            }
            kotlinx.coroutines.delay(150)
            assertThat(handlerJob.isCompleted).isFalse()
            assertThat(events).isEmpty()

            // Release snapshot read -> syncViaCompanionRelay finishes first, then handler applies snapshot
            releaseSnapshotRead.complete(Unit)
            val syncOutcome = withTimeout(5_000) { syncJob.await() }
            val ingestedCount = withTimeout(5_000) { handlerJob.await() }

            assertThat(syncOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(ingestedCount).isEqualTo(1)
            assertThat(sentMutations.map { it.operation }).containsExactly(
                MutationOperation.CREATE.name,
                MutationOperation.DELETE.name,
            ).inOrder()
            assertThat(container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
            assertThat(container.taskRepository.getTask(created.id)?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            assertThat(container.taskRepository.getPendingOperations().map { it.operation })
                .containsExactly(MutationOperation.DELETE)
        }

    @Test
    fun watchDataLayerSyncHandler_coalescesLocalPendingCreateWithRemoteSnapshot_andPreservesUnreflectedEdits(): Unit =
        runBlocking {
            val remoteCol = "https://cloud.example.com/dav/tasks/"
            val remoteDir = CalDavDirectory(
                url = remoteCol,
                displayName = "Tasks",
                supportedComponents = setOf("VTODO"),
                supportsVTodo = true,
            )
            val fixedTime = Instant.parse("2026-12-03T10:00:00Z")

            // 1. Local PENDING_CREATE task whose fields match snapshot -> coalesced to single SYNCED row in remoteCol
            container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "watch-local-id",
                    uid = "u1",
                    collectionId = "local",
                    summary = "Buy Milk",
                    priority = 2,
                    updatedAt = fixedTime,
                ),
            )
            // 2. Local PENDING_CREATE task with unreflected local edits -> migrated to remoteCol preserving PENDING_UPDATE
            container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "watch-local-edited",
                    uid = "u2",
                    collectionId = "local",
                    summary = "Watch Offline Edit",
                    priority = 1,
                    updatedAt = fixedTime.plusSeconds(30),
                ),
            )

            val snapshotJson = WearDataLayerCodec.encodeTasksSnapshot(
                WearTasksSnapshotPayload(
                    tasks = listOf(
                        TodoTask(
                            id = "phone-u1",
                            uid = "u1",
                            collectionId = remoteCol,
                            summary = "Buy Milk",
                            priority = 2,
                            etag = "\"e1\"",
                            remoteHref = "${remoteCol}u1.ics",
                            syncState = SyncState.SYNCED,
                            updatedAt = fixedTime,
                        ),
                        TodoTask(
                            id = "phone-u2",
                            uid = "u2",
                            collectionId = remoteCol,
                            summary = "Older Phone Summary",
                            priority = 5,
                            etag = "\"e2\"",
                            remoteHref = "${remoteCol}u2.ics",
                            syncState = SyncState.SYNCED,
                            updatedAt = fixedTime,
                        ),
                    ),
                    directories = listOf(remoteDir),
                    generatedAtEpochMs = fixedTime.plusSeconds(60).toEpochMilli(),
                ),
            )

            val count = container.dataLayerSyncHandler.onTasksSnapshotReceived(snapshotJson)
            assertThat(count).isEqualTo(2)

            val allTasks = container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(allTasks).hasSize(2)

            val syncedTask = allTasks.single { it.uid == "u1" }
            assertThat(syncedTask.collectionId).isEqualTo(remoteCol)
            assertThat(syncedTask.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(syncedTask.etag).isEqualTo("\"e1\"")
            assertThat(syncedTask.remoteHref).isEqualTo("${remoteCol}u1.ics")

            val editedTask = allTasks.single { it.uid == "u2" }
            assertThat(editedTask.id).isEqualTo("watch-local-edited")
            assertThat(editedTask.collectionId).isEqualTo(remoteCol)
            assertThat(editedTask.summary).isEqualTo("Watch Offline Edit")
            assertThat(editedTask.priority).isEqualTo(1)
            assertThat(editedTask.syncState).isEqualTo(SyncState.PENDING_UPDATE)
            assertThat(editedTask.etag).isEqualTo("\"e2\"")
            assertThat(editedTask.remoteHref).isEqualTo("${remoteCol}u2.ics")

            val pending = container.taskRepository.getPendingOperations()
            assertThat(pending).hasSize(1)
            assertThat(pending.single().taskId).isEqualTo("watch-local-edited")
            assertThat(pending.single().operation).isEqualTo(MutationOperation.UPDATE)
            assertThat(pending.single().collectionId).isEqualTo(remoteCol)
            assertThat(pending.single().expectedEtag).isEqualTo("\"e2\"")
        }

    @Test
    fun watchSync_disablesOutboundRelay_andPostSyncHookRecordsNormalizedFailure(): Unit = runBlocking {
        // 1. DefaultWearDoWatchContainer sets enableOutboundRelay = false on DefaultSyncCoordinator
        val prodContainer = DefaultWearDoWatchContainer(
            context = context,
            ioDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Main,
        )
        val enableRelayField = DefaultSyncCoordinator::class.java.getDeclaredField("enableOutboundRelay")
        enableRelayField.isAccessible = true
        assertThat(enableRelayField.getBoolean(prodContainer.syncCoordinator)).isFalse()

        // 2. Post-sync hook records SyncOutcome.Failure with normalized message (never bare "ro")
        val hook = createWatchPostSyncHook(
            taskRepository = container.taskRepository,
            settingsRepository = container.settingsRepository,
            reminderScheduler = container.reminderScheduler,
            widgetRefresher = container.recordingWidgetRefresher,
            syncStatusTracker = container.syncStatusTracker,
        )
        hook.onSyncCompleted(SyncTrigger.MANUAL_PULL_TO_REFRESH, SyncOutcome.Failure("ro", retryable = true))
        assertThat(container.syncStatusTracker.lastSyncMessage()).isEqualTo("Sync failed. (ro)")
        assertThat(container.syncStatusTracker.status.value.lastErrorMessage).isEqualTo("Sync failed. (ro)")
    }

    @Test
    fun watchViewModels_surfaceAndNormalizeMutationSyncFailures_andPropagateEditorFailureToTracker(): Unit = runBlocking {
        container.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.DIRECT_CALDAV, serverUrl = "https://cal.example.com/dav")
        }
        val task = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "err-t1",
                uid = "uid-err-t1",
                collectionId = "local",
                summary = "Error Task",
            ),
        )
        val failingCoordinator = RecordingSyncCoordinator(
            outcome = SyncOutcome.Failure(reason = "ro", retryable = false),
        )

        // 1. WatchTaskListViewModel inspects SyncOutcome.Failure on toggleComplete, deleteTask, quickAdd
        val listVm = createTrackedViewModel {
            WatchTaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = failingCoordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                syncStatusTracker = container.syncStatusTracker,
                ioDispatcher = Dispatchers.IO,
            )
        }
        val listCollector = launch { listVm.uiState.collect { } }
        try {
            withTimeout(5_000) { listVm.uiState.first { !it.isLoading } }
            listVm.toggleComplete(task.id)
            val afterToggle = withTimeout(5_000) {
                listVm.uiState.first { it.errorMessage != null }
            }
            assertThat(afterToggle.errorMessage).isEqualTo("Sync failed. (ro)")
            listVm.clearErrorMessage()
            withTimeout(5_000) { listVm.uiState.first { it.errorMessage == null } }

            assertThat(listVm.quickAdd("Quick Added With Failing Sync")).isTrue()
            val afterQuickAdd = withTimeout(5_000) {
                listVm.uiState.first { it.errorMessage != null }
            }
            assertThat(afterQuickAdd.errorMessage).isEqualTo("Sync failed. (ro)")
            listVm.clearErrorMessage()
            withTimeout(5_000) { listVm.uiState.first { it.errorMessage == null } }

            listVm.deleteTask(task.id)
            val afterDelete = withTimeout(5_000) {
                listVm.uiState.first { it.errorMessage != null }
            }
            assertThat(afterDelete.errorMessage).isEqualTo("Sync failed. (ro)")
            listVm.clearErrorMessage()
        } finally {
            listCollector.cancel()
        }

        // 2. WatchTaskDetailViewModel surfaces SyncOutcome.Failure on toggleComplete
        val detailTask = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "err-det-1",
                uid = "uid-err-det-1",
                collectionId = "local",
                summary = "Detail Error Task",
            ),
        )
        val detailVm = createTrackedViewModel {
            WatchTaskDetailViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = failingCoordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                ioDispatcher = Dispatchers.IO,
                syncStatusTracker = container.syncStatusTracker,
            )
        }
        val detailCollector = launch { detailVm.uiState.collect { } }
        try {
            detailVm.load(detailTask.id)
            withTimeout(5_000) { detailVm.uiState.first { it.task?.id == detailTask.id } }
            detailVm.toggleComplete()
            val detailErr = withTimeout(5_000) { detailVm.uiState.first { it.errorMessage != null } }
            assertThat(detailErr.errorMessage).isEqualTo("Sync failed. (ro)")
            detailVm.clearErrorMessage()
            withTimeout(5_000) { detailVm.uiState.first { it.errorMessage == null } }
        } finally {
            detailCollector.cancel()
        }

        // 3. WatchTaskEditorViewModel keeps offline-first savedSuccessfully = true AND propagates failure to tracker
        val editorVm = createTrackedViewModel {
            WatchTaskEditorViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = failingCoordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                ioDispatcher = Dispatchers.IO,
                syncStatusTracker = container.syncStatusTracker,
            )
        }
        editorVm.load(taskId = null, initialParentUid = null)
        withTimeout(5_000) { editorVm.uiState.first { it.isLoaded } }
        editorVm.updateSummary("Offline Saved Task")
        editorVm.saveTask()
        val afterEditorSave = withTimeout(5_000) {
            editorVm.uiState.first { it.savedSuccessfully && !it.isSaving }
        }
        assertThat(afterEditorSave.savedSuccessfully).isTrue()
        assertThat(container.syncStatusTracker.status.value.lastErrorMessage).isEqualTo("Sync failed. (ro)")
    }

    @Test
    fun watchTaskListAndDetailViewModels_avoidEmptyFlash_decoupleSyncTicks_andUseTargetedParentLookup(): Unit =
        runBlocking {
            // 1. Frame 1 before upstream emits keeps isLoading = true and needsCompanionSetup = false
            val suspendedTaskRepo = object : TaskRepository by container.taskRepository {
                override fun observeTasks(filter: TaskFilter): Flow<List<TodoTask>> = flow { awaitCancellation() }
            }
            val suspendedSettingsRepo = object : SettingsRepository by container.settingsRepository {
                override fun observeAppSettings(): Flow<AppSettings> = flow { awaitCancellation() }
                override fun observeSyncConfig(): Flow<SyncConfig> = flow { awaitCancellation() }
            }
            val loadingVm = createTrackedViewModel {
                WatchTaskListViewModel(
                    taskRepository = suspendedTaskRepo,
                    settingsRepository = suspendedSettingsRepo,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    syncStatusTracker = container.syncStatusTracker,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            assertThat(loadingVm.uiState.value.isLoading).isTrue()
            assertThat(loadingVm.uiState.value.needsCompanionSetup).isFalse()

            // 2. WatchTaskDetailViewModel uses observeTaskSummaryByUid instead of full-table observeTasks
            val fullObserveCalls = AtomicInteger(0)
            val targetedLookupCalls = AtomicInteger(0)
            val parentTask = container.taskRepository.upsertLocalTask(
                TodoTask(id = "p1", uid = "uid-p1", collectionId = "local", summary = "Parent Summary"),
            )
            val childTask = container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "c1",
                    uid = "uid-c1",
                    collectionId = "local",
                    summary = "Child Task",
                    parentUid = parentTask.uid,
                ),
            )
            val spyRepo = object : TaskRepository by container.taskRepository {
                override fun observeTasks(filter: TaskFilter): Flow<List<TodoTask>> {
                    fullObserveCalls.incrementAndGet()
                    return container.taskRepository.observeTasks(filter)
                }

                override fun observeTaskSummaryByUid(uid: String): Flow<String?> {
                    targetedLookupCalls.incrementAndGet()
                    return container.taskRepository.observeTaskSummaryByUid(uid)
                }
            }
            val detailVm = createTrackedViewModel {
                WatchTaskDetailViewModel(
                    taskRepository = spyRepo,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    ioDispatcher = Dispatchers.IO,
                    syncStatusTracker = container.syncStatusTracker,
                )
            }
            val detailJob = launch { detailVm.uiState.collect { } }
            try {
                detailVm.load(childTask.id)
                val loaded = withTimeout(5_000) {
                    detailVm.uiState.first { it.task?.id == childTask.id && it.parentSummary == "Parent Summary" }
                }
                assertThat(loaded.parentSummary).isEqualTo("Parent Summary")
                assertThat(targetedLookupCalls.get()).isEqualTo(1)
                assertThat(fullObserveCalls.get()).isEqualTo(0)
            } finally {
                detailJob.cancel()
            }

            // 3. Sync status ticks do not cause redundant re-filtering in WatchTaskListViewModel
            val tasksFlow = MutableStateFlow(listOf(parentTask, childTask))
            val observeCount = AtomicInteger(0)
            val decoupledVm = createTrackedViewModel {
                WatchTaskListViewModel(
                    taskRepository = object : TaskRepository by container.taskRepository {
                        override fun observeTasks(filter: TaskFilter): Flow<List<TodoTask>> {
                            observeCount.incrementAndGet()
                            return tasksFlow
                        }
                    },
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    widgetRefresher = container.recordingWidgetRefresher,
                    syncStatusTracker = container.syncStatusTracker,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            val listJob = launch { decoupledVm.uiState.collect { } }
            try {
                val initial = withTimeout(5_000) { decoupledVm.uiState.first { !it.isLoading } }
                val rowsRef = initial.visibleRows
                container.syncStatusTracker.recordSyncResult("Tick 1", Instant.parse("2026-12-22T15:00:00Z"))
                val afterTick = withTimeout(5_000) {
                    decoupledVm.uiState.first { it.statusMessage == "Tick 1" }
                }
                assertThat(afterTick.visibleRows).isSameInstanceAs(rowsRef)
                assertThat(observeCount.get()).isEqualTo(1)
            } finally {
                listJob.cancel()
            }
        }

    @Test
    fun platformWatchWidgetRefresher_coalescesBurstAndSchedulesTrailingRefresh(): Unit = runBlocking {
        val scopeJob = SupervisorJob()
        val scope = CoroutineScope(scopeJob + Dispatchers.IO)
        try {
            var nowMs = 1_000L
            val refresher = PlatformWatchWidgetRefresher(
                context = context,
                complicationUpdateRequester = container.recordingComplicationRequester,
                scope = scope,
                coalesceWindowMs = 80L,
                elapsedRealtimeMs = { nowMs },
            )
            // Burst of 5 calls at same timestamp -> 1 leading execution immediately
            repeat(5) { refresher.refreshAll() }
            assertThat(container.recordingComplicationRequester.requestCount).isEqualTo(1)

            // Wait for trailing flush -> 1 trailing execution collapses the burst into 2 total
            nowMs = 1_200L
            withTimeout(5_000) {
                while (container.recordingComplicationRequester.requestCount < 2) {
                    kotlinx.coroutines.delay(15)
                }
            }
            assertThat(container.recordingComplicationRequester.requestCount).isEqualTo(2)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun syncHandler_rejectedStaleSnapshot_doesNotClearSyncErrorOrReportSuccess(): Unit = runBlocking {
        val snap = WearTasksSnapshotPayload(
            tasks = listOf(
                TodoTask(id = "stale-1", uid = "uid-stale-1", collectionId = "dmfs:1", summary = "Initial"),
            ),
            generatedAtEpochMs = 1_000L,
        )
        assertThat(container.dataLayerSyncHandler.onTasksSnapshotReceived(WearDataLayerCodec.encodeTasksSnapshot(snap)))
            .isEqualTo(1)
        container.syncStatusTracker.recordSyncError("Previous sync error")
        val seqBefore = container.syncStatusTracker.status.value.updateSeq

        val stale = snap.copy(generatedAtEpochMs = 900L)
        assertThat(container.dataLayerSyncHandler.onTasksSnapshotReceived(WearDataLayerCodec.encodeTasksSnapshot(stale)))
            .isEqualTo(0)
        assertThat(container.syncStatusTracker.status.value.lastErrorMessage).isEqualTo("Previous sync error")
        assertThat(container.syncStatusTracker.status.value.updateSeq).isEqualTo(seqBefore)
    }

    @Test
    fun syncHandler_concurrentLocalEditDuringSnapshotApply_remainsPendingAndIsNotOverwritten(): Unit = runBlocking {
        val initial = container.taskRepository.upsertLocalTask(
            TodoTask(id = "race-local-1", uid = "uid-race-local-1", collectionId = "local", summary = "A"),
        )
        val pauseAfterInitialRead = CompletableDeferred<Unit>()
        val resumeApply = CompletableDeferred<Unit>()
        val interceptedRepo = object : TaskRepository by container.taskRepository {
            private var pausedOnce = false
            override suspend fun reconcileLocalTaskWithSnapshotMatch(
                taskId: String,
                targetCollectionId: String,
                remoteEtag: String?,
                remoteHref: String?,
                isReflected: (TodoTask) -> Boolean,
            ) {
                if (!pausedOnce) {
                    pausedOnce = true
                    pauseAfterInitialRead.complete(Unit)
                    resumeApply.await()
                }
                container.taskRepository.reconcileLocalTaskWithSnapshotMatch(
                    taskId = taskId,
                    targetCollectionId = targetCollectionId,
                    remoteEtag = remoteEtag,
                    remoteHref = remoteHref,
                    isReflected = isReflected,
                )
            }
        }
        val handler = WatchDataLayerSyncHandler(
            taskRepository = interceptedRepo,
            settingsRepository = container.settingsRepository,
            syncCoordinator = container.syncCoordinator,
            reminderScheduler = container.reminderScheduler,
            widgetRefresher = container.recordingWidgetRefresher,
            syncStatusTracker = container.syncStatusTracker,
        )
        val snapshotJson = WearDataLayerCodec.encodeTasksSnapshot(
            WearTasksSnapshotPayload(
                tasks = listOf(
                    TodoTask(
                        id = "remote-1",
                        uid = initial.uid,
                        collectionId = "dmfs:1",
                        summary = "A",
                        etag = "\"e1\"",
                        remoteHref = "dmfs:1/a",
                        syncState = SyncState.SYNCED,
                    ),
                ),
                generatedAtEpochMs = 2_000L,
            ),
        )
        val applyJob = async(Dispatchers.IO) { handler.onTasksSnapshotReceived(snapshotJson) }
        withTimeout(5_000) { pauseAfterInitialRead.await() }
        // User edits summary to "B" after the handler read "A" but before reconciliation runs.
        container.taskRepository.upsertLocalTask(initial.copy(summary = "B"))
        resumeApply.complete(Unit)
        withTimeout(5_000) { applyJob.await() }

        val after = container.taskRepository.getTask(initial.id)
        assertThat(after?.summary).isEqualTo("B")
        assertThat(after?.syncState).isEqualTo(SyncState.PENDING_UPDATE)
        assertThat(container.taskRepository.getPendingOperations().any { it.taskId == initial.id }).isTrue()
    }

    @Test
    fun syncHandler_unsolicitedSnapshotMissingSyncedTask_triggersValidatedPullWithoutDeletingUnvalidated(): Unit = runBlocking {
        container.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.COMPANION_RELAY, relayFallbackEnabled = true)
        }
        container.taskRepository.applyRemoteSyncResult(
            collectionId = "dmfs:1",
            remoteTasks = listOf(
                TodoTask(id = "r-del-1", uid = "uid-r-del-1", collectionId = "dmfs:1", summary = "Deleted on Phone", syncState = SyncState.SYNCED),
            ),
            deleteMissingSyncedTasks = true,
        )
        val recordingCoordinator = RecordingSyncCoordinator()
        container.fakeWearDataLayerClient.connectedNodes = listOf(WearNodeInfo("phone-1", "Phone", true))
        val handler = WatchDataLayerSyncHandler(
            taskRepository = container.taskRepository,
            settingsRepository = container.settingsRepository,
            syncCoordinator = recordingCoordinator,
            reminderScheduler = container.reminderScheduler,
            widgetRefresher = container.recordingWidgetRefresher,
            syncStatusTracker = container.syncStatusTracker,
            wearDataLayerClient = container.fakeWearDataLayerClient,
            workScheduler = container.recordingWorkScheduler,
        )
        val emptySnapshot = WearTasksSnapshotPayload(
            tasks = emptyList(),
            generatedAtEpochMs = 5_000L,
        )
        handler.onTasksSnapshotReceived(WearDataLayerCodec.encodeTasksSnapshot(emptySnapshot))
        // Unvalidated snapshot stays non-destructive, but triggers a validated COMPANION_RELAY pull.
        assertThat(container.taskRepository.getTask("r-del-1")).isNotNull()
        assertThat(recordingCoordinator.syncTriggers).containsExactly(SyncTrigger.COMPANION_RELAY)
    }

    @Test
    fun syncHandler_freshWatchRedactedDirectCalDav_fallsBackToRelayOrLocalOnly(): Unit = runBlocking {
        val redactedWithRelay = WearSyncConfigPayload(
            mode = SyncMode.DIRECT_CALDAV,
            serverUrl = "https://cloud.example.com/dav",
            username = "alice",
            password = "",
            relayFallbackEnabled = true,
            pushedAtEpochMs = 1_000L,
        )
        val resolvedRelay = container.dataLayerSyncHandler.onSyncConfigReceived(
            WearDataLayerCodec.encodeSyncConfig(redactedWithRelay),
        )
        assertThat(resolvedRelay?.mode).isEqualTo(SyncMode.COMPANION_RELAY)

        val redactedNoRelay = redactedWithRelay.copy(
            relayFallbackEnabled = false,
            periodicSyncEnabled = true,
            pushedAtEpochMs = 2_000L,
        )
        val resolvedLocal = container.dataLayerSyncHandler.onSyncConfigReceived(
            WearDataLayerCodec.encodeSyncConfig(redactedNoRelay),
        )
        assertThat(resolvedLocal?.mode).isEqualTo(SyncMode.LOCAL_ONLY)
        assertThat(resolvedLocal?.periodicSyncEnabled).isFalse()
    }

    @Test
    fun editorViewModel_preservesRecurrenceIdentityTemporalMetadataExtraPartsAndBlocksSaveUntilLoaded(): Unit = runBlocking {
        val existing = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "rec-ed-1",
                uid = "uid-rec-ed-1",
                collectionId = "dmfs:1",
                summary = "First Monday",
                recurrenceId = "20261207T090000Z",
                recurrenceRule = "FREQ=MONTHLY;BYDAY=MO;BYSETPOS=1",
                temporalMetadata = mapOf("DTSTART_VALUE" to "DATE"),
                syncState = SyncState.SYNCED,
            ),
        )
        val editorVm = createTrackedViewModel {
            WatchTaskEditorViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = RecordingSyncCoordinator(),
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                ioDispatcher = Dispatchers.IO,
                syncStatusTracker = container.syncStatusTracker,
            )
        }
        // Save before load completes must be ignored.
        editorVm.saveTask()
        assertThat(editorVm.uiState.value.isSaving).isFalse()

        editorVm.load(taskId = existing.id, initialParentUid = null)
        withTimeout(5_000) { editorVm.uiState.first { it.isLoaded } }

        // Applying the same frequency must preserve BYDAY and BYSETPOS.
        editorVm.updateRecurrenceFrequency(RecurrenceFrequency.MONTHLY)
        editorVm.updateSummary("First Monday Edited")
        editorVm.addReminder(offsetMinutes = 0)
        editorVm.saveTask()
        withTimeout(5_000) { editorVm.uiState.first { it.savedSuccessfully } }

        val reloaded = container.taskRepository.getTask(existing.id)!!
        assertThat(reloaded.summary).isEqualTo("First Monday Edited")
        assertThat(reloaded.recurrenceId).isEqualTo("20261207T090000Z")
        assertThat(reloaded.temporalMetadata).containsEntry("DTSTART_VALUE", "DATE")
        assertThat(reloaded.recurrenceRule).contains("BYDAY=MO")
        assertThat(reloaded.recurrenceRule).contains("BYSETPOS=1")
        assertThat(reloaded.reminders.single().relation)
            .isEqualTo(org.aralozkaya.weardo.shared.model.ReminderRelation.END)

        // Missing task ID must enter non-saveable loadFailed state instead of creating a new task.
        val missingVm = createTrackedViewModel {
            WatchTaskEditorViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = RecordingSyncCoordinator(),
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                ioDispatcher = Dispatchers.IO,
                syncStatusTracker = container.syncStatusTracker,
            )
        }
        missingVm.load(taskId = "does-not-exist", initialParentUid = null)
        val missingState = withTimeout(5_000) { missingVm.uiState.first { it.loadFailed } }
        assertThat(missingState.isLoaded).isFalse()
        assertThat(missingState.canSave).isFalse()
    }

    @Test
    fun detailAndEditorViewModels_failedDeleteDoesNotCancelReminders_andDetailInvokesNotificationCallback(): Unit = runBlocking {
        val task = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "fail-del-1",
                uid = "uid-fail-del-1",
                collectionId = "local",
                summary = "Protected Task",
                due = Instant.parse("2026-12-30T10:00:00Z"),
                reminders = listOf(
                    org.aralozkaya.weardo.shared.model.TaskReminder(
                        id = "r-keep",
                        offsetMinutes = -15,
                        relation = org.aralozkaya.weardo.shared.model.ReminderRelation.END,
                    ),
                ),
            ),
        )
        var cancelledIds = mutableListOf<String>()
        val recordingScheduler = object : WatchReminderSchedulerContract by container.reminderScheduler {
            override suspend fun cancelTaskReminders(taskId: String) {
                cancelledIds += taskId
            }
        }
        val failingDeleteRepo = object : TaskRepository by container.taskRepository {
            override suspend fun deleteLocalTask(id: String) {
                throw IllegalStateException("disk full")
            }
        }
        val dismissedNotifications = mutableListOf<String>()
        val detailVm = createTrackedViewModel {
            WatchTaskDetailViewModel(
                taskRepository = failingDeleteRepo,
                settingsRepository = container.settingsRepository,
                syncCoordinator = RecordingSyncCoordinator(),
                reminderScheduler = recordingScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                ioDispatcher = Dispatchers.IO,
                onTaskCompleted = { dismissedNotifications += it },
            )
        }
        val detailJob = launch { detailVm.uiState.collect { } }
        try {
            detailVm.load(task.id)
            withTimeout(5_000) { detailVm.uiState.first { it.task?.id == task.id } }
            detailVm.deleteTask()
            withTimeout(5_000) { detailVm.uiState.first { it.errorMessage != null } }
            assertThat(cancelledIds).isEmpty()
            assertThat(dismissedNotifications).isEmpty()
        } finally {
            detailJob.cancel()
        }

        // Successful detail completion invokes notification-removal callback.
        val notificationCancelled = CompletableDeferred<String>()
        val okDetailVm = createTrackedViewModel {
            WatchTaskDetailViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = RecordingSyncCoordinator(),
                reminderScheduler = recordingScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                ioDispatcher = Dispatchers.IO,
                onTaskCompleted = {
                    dismissedNotifications += it
                    notificationCancelled.complete(it)
                },
            )
        }
        val okJob = launch { okDetailVm.uiState.collect { } }
        try {
            okDetailVm.load(task.id)
            withTimeout(5_000) { okDetailVm.uiState.first { it.task?.id == task.id } }
            okDetailVm.toggleComplete()
            withTimeout(5_000) { okDetailVm.uiState.first { it.task?.status == TaskStatus.COMPLETED } }
            withTimeout(5_000) { notificationCancelled.await() }
            assertThat(dismissedNotifications).containsExactly(task.id)
        } finally {
            okJob.cancel()
        }
    }

    @Test
    fun taskListViewModel_releasesMutationLockBeforeSlowSync_andRefreshesTodayFilterOnDateChange(): Unit = runBlocking {
        container.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.DIRECT_CALDAV, serverUrl = "https://cal.example.com/dav")
        }
        val t1 = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "lock-1",
                uid = "uid-lock-1",
                collectionId = "local",
                summary = "Task 1",
                due = Instant.parse("2026-12-03T12:00:00Z"),
            ),
        )
        val t2 = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "lock-2",
                uid = "uid-lock-2",
                collectionId = "local",
                summary = "Task 2",
                due = Instant.parse("2026-12-04T12:00:00Z"),
            ),
        )
        val firstSyncStarted = CompletableDeferred<Unit>()
        val releaseFirstSync = CompletableDeferred<Unit>()
        val slowCoordinator = object : SyncCoordinator {
            private var callCount = 0
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                if (callCount++ == 0) {
                    firstSyncStarted.complete(Unit)
                    releaseFirstSync.await()
                }
                return SyncOutcome.Success(1, 0, 0)
            }

            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }
        var currentInstant = Instant.parse("2026-12-03T23:55:00Z")
        val listVm = createTrackedViewModel {
            WatchTaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = slowCoordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                syncStatusTracker = container.syncStatusTracker,
                ioDispatcher = Dispatchers.IO,
                zoneId = java.time.ZoneOffset.UTC,
                nowProvider = { currentInstant },
            )
        }
        val collectJob = launch { listVm.uiState.collect { } }
        try {
            withTimeout(5_000) { listVm.uiState.first { !it.isLoading } }
            listVm.setQuickFilter(org.aralozkaya.weardo.feature.ui.tasks.WatchQuickFilter.DUE_TODAY)
            val dec3 = withTimeout(5_000) {
                listVm.uiState.first { it.quickFilter == org.aralozkaya.weardo.feature.ui.tasks.WatchQuickFilter.DUE_TODAY }
            }
            assertThat(dec3.visibleRows.map { it.id }).containsExactly(t1.id)

            // Refreshing date after midnight updates DUE_TODAY without modifying tasks.
            currentInstant = Instant.parse("2026-12-04T00:05:00Z")
            listVm.refreshCurrentDate()
            val dec4 = withTimeout(5_000) {
                listVm.uiState.first { it.visibleRows.map { r -> r.id } == listOf(t2.id) }
            }
            assertThat(dec4.visibleRows.map { it.id }).containsExactly(t2.id)

            // Slow network sync for t1 must NOT block t2's local completion.
            listVm.toggleComplete(t1.id)
            withTimeout(5_000) { firstSyncStarted.await() }
            listVm.toggleComplete(t2.id)
            withTimeout(5_000) {
                while (container.taskRepository.getTask(t2.id)?.status != TaskStatus.COMPLETED) {
                    kotlinx.coroutines.delay(10)
                }
            }
            releaseFirstSync.complete(Unit)
        } finally {
            releaseFirstSync.complete(Unit)
            collectJob.cancel()
        }
    }

    @Test
    fun settingsViewModel_serializesAutoSyncEnableThenDisableInFifoOrder(): Unit = runBlocking {
        val scheduledEvents = mutableListOf<String>()
        val recordingCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome = SyncOutcome.Success(0, 0, 0)
            override fun schedulePeriodicSync(intervalMinutes: Int) {
                synchronized(scheduledEvents) { scheduledEvents += "enable:$intervalMinutes" }
            }
            override fun cancelPeriodicSync() {
                synchronized(scheduledEvents) { scheduledEvents += "disable" }
            }
        }
        val vm = createTrackedViewModel {
            WatchSettingsViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                syncCoordinator = recordingCoordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                syncStatusTracker = container.syncStatusTracker,
                ioDispatcher = Dispatchers.IO,
            )
        }
        vm.schedulePeriodicSync(30)
        vm.cancelPeriodicSync()
        withTimeout(5_000) {
            while (synchronized(scheduledEvents) { scheduledEvents.size < 2 } ||
                container.syncStatusTracker.isPeriodicScheduled()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        assertThat(scheduledEvents).containsExactly("enable:30", "disable").inOrder()
        assertThat(container.settingsRepository.getSyncConfig().periodicSyncEnabled).isFalse()
        assertThat(container.syncStatusTracker.isPeriodicScheduled()).isFalse()
    }

    @Test
    fun taskListViewModel_mutationSyncFailure_dismissalNeverReappears(): Unit = runBlocking {
        container.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.DIRECT_CALDAV, serverUrl = "https://cal.example.com/dav")
        }
        val task = container.taskRepository.upsertLocalTask(
            TodoTask(id = "dismiss-once-1", uid = "uid-dismiss-once-1", collectionId = "local", summary = "Dismiss Once"),
        )
        val failingCoordinator = RecordingSyncCoordinator(outcome = SyncOutcome.Failure("ro", retryable = false))
        val listVm = createTrackedViewModel {
            WatchTaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = failingCoordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                syncStatusTracker = container.syncStatusTracker,
                ioDispatcher = Dispatchers.IO,
            )
        }
        val collectJob = launch { listVm.uiState.collect { } }
        try {
            withTimeout(5_000) { listVm.uiState.first { !it.isLoading } }
            listVm.toggleComplete(task.id)
            withTimeout(5_000) { listVm.uiState.first { it.errorMessage == "Sync failed. (ro)" } }
            listVm.clearErrorMessage()
            assertThat(container.syncStatusTracker.status.value.lastErrorMessage).isNull()
            // Wait briefly to confirm no delayed duplicate write resurrects the dismissed dialog.
            kotlinx.coroutines.delay(100)
            assertThat(listVm.uiState.value.errorMessage).isNull()
        } finally {
            collectJob.cancel()
        }
    }

    @Test
    fun detailViewModel_surfacesPartialConflictWithTracker_andReleasesLockBeforeSlowSync(): Unit = runBlocking {
        container.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.DIRECT_CALDAV, serverUrl = "https://cal.example.com/dav")
        }
        val parent = container.taskRepository.upsertLocalTask(
            TodoTask(id = "det-p1", uid = "uid-det-p1", collectionId = "local", summary = "Parent"),
        )
        val subA = container.taskRepository.upsertLocalTask(
            TodoTask(id = "det-sA", uid = "uid-det-sA", collectionId = "local", summary = "Sub A", parentUid = parent.uid),
        )
        val subB = container.taskRepository.upsertLocalTask(
            TodoTask(id = "det-sB", uid = "uid-det-sB", collectionId = "local", summary = "Sub B", parentUid = parent.uid),
        )
        val firstSyncStarted = CompletableDeferred<Unit>()
        val releaseFirstSync = CompletableDeferred<Unit>()
        val subBSyncCompleted = CompletableDeferred<Unit>()
        val refreshCount = AtomicInteger(0)
        val trackingRefresher = object : org.aralozkaya.weardo.feature.sync.WatchWidgetRefresher {
            override fun refreshAll() {
                if (refreshCount.incrementAndGet() >= 3) {
                    subBSyncCompleted.complete(Unit)
                }
            }
        }
        val conflictCoordinator = object : SyncCoordinator {
            private var callCount = 0
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                if (callCount++ == 0) {
                    firstSyncStarted.complete(Unit)
                    releaseFirstSync.await()
                    return SyncOutcome.PartialConflict(1, "Conflict on server")
                }
                return SyncOutcome.Success(0, 0, 0)
            }
            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }
        val detailVm = createTrackedViewModel {
            WatchTaskDetailViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = conflictCoordinator,
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = trackingRefresher,
                ioDispatcher = Dispatchers.IO,
                syncStatusTracker = container.syncStatusTracker,
            )
        }
        val collectJob = launch { detailVm.uiState.collect { } }
        try {
            detailVm.load(parent.id)
            withTimeout(5_000) { detailVm.uiState.first { it.task?.id == parent.id } }
            detailVm.toggleComplete(subA.id)
            withTimeout(5_000) { firstSyncStarted.await() }
            // Subtask B must complete locally and finish its full toggle/sync before A releases.
            detailVm.toggleComplete(subB.id)
            withTimeout(5_000) { subBSyncCompleted.await() }
            assertThat(container.taskRepository.getTask(subB.id)?.status).isEqualTo(TaskStatus.COMPLETED)
            releaseFirstSync.complete(Unit)
            // PartialConflict must stay visible in detail uiState even though tracker.recordSyncResult clears lastErrorMessage.
            val conflictState = withTimeout(5_000) {
                detailVm.uiState.first { it.errorMessage == "Conflict on server" }
            }
            assertThat(conflictState.errorMessage).isEqualTo("Conflict on server")
        } finally {
            releaseFirstSync.complete(Unit)
            collectJob.cancel()
        }
    }

    @Test
    fun editorViewModel_summaryOnlyEdit_preservesDateOnlyUntilBesideDateOnlyDtStart(): Unit = runBlocking {
        val sourceIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//WearDo//Test//EN
            BEGIN:VTODO
            UID:uid-date-only-rrule-1
            SUMMARY:Daily Standup
            DTSTART;VALUE=DATE:20270101
            RRULE:FREQ=DAILY;UNTIL=20270131
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        val parsed = IcsCodec.parseTasks(sourceIcs, defaultCollectionId = "dmfs:1").single()
        val existing = container.taskRepository.upsertLocalTask(
            parsed.copy(
                id = "date-only-rrule-1",
                syncState = SyncState.SYNCED,
            ),
        )
        assertThat(existing.temporalMetadata["DTSTART"]).startsWith("DATE:20270101|")
        val editorVm = createTrackedViewModel {
            WatchTaskEditorViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = RecordingSyncCoordinator(),
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                ioDispatcher = Dispatchers.IO,
                syncStatusTracker = container.syncStatusTracker,
            )
        }
        editorVm.load(taskId = existing.id, initialParentUid = null)
        withTimeout(5_000) { editorVm.uiState.first { it.isLoaded } }
        editorVm.updateSummary("Daily Standup Renamed")
        editorVm.saveTask()
        withTimeout(5_000) { editorVm.uiState.first { it.savedSuccessfully } }

        val reloaded = container.taskRepository.getTask(existing.id)!!
        assertThat(reloaded.summary).isEqualTo("Daily Standup Renamed")
        assertThat(reloaded.recurrenceRule).isEqualTo("FREQ=DAILY;UNTIL=20270131")
        assertThat(reloaded.temporalMetadata["DTSTART"]).startsWith("DATE:20270101|")
        val exportedIcs = IcsCodec.exportTasks(listOf(reloaded))
        assertThat(exportedIcs).contains("DTSTART;VALUE=DATE:20270101")
        assertThat(exportedIcs).contains("RRULE:FREQ=DAILY;UNTIL=20270131")
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun postSyncHook_readsLatestTasksUnderSchedulerLock_soConcurrentReopenKeepsReminder(): Unit = runBlocking {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val directConfig = SyncConfig(mode = SyncMode.DIRECT_CALDAV, serverUrl = "https://cal.example.com/dav")
        val fixedNow = Instant.parse("2026-12-03T10:00:00Z")
        val alarmManager = context.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = org.robolectric.Shadows.shadowOf(alarmManager)
        val testDispatcher = StandardTestDispatcher()
        val realScheduler = org.aralozkaya.weardo.feature.alerts.WatchReminderScheduler(
            context = context,
            ioDispatcher = testDispatcher,
            nowProvider = { fixedNow },
        )
        val taskB = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "reopen-race-b",
                uid = "uid-reopen-race-b",
                collectionId = "dmfs:1",
                summary = "Subtask B",
                status = TaskStatus.COMPLETED,
                due = fixedNow.plusSeconds(3600),
                reminders = listOf(
                    org.aralozkaya.weardo.shared.model.TaskReminder(
                        id = "r-b",
                        offsetMinutes = -15,
                        relation = org.aralozkaya.weardo.shared.model.ReminderRelation.END,
                    ),
                ),
                updatedAt = fixedNow,
            ),
        )
        val expectedTriggerMs = fixedNow.plusSeconds(2700).toEpochMilli()

        val mutexHeld = CompletableDeferred<Unit>()
        val releaseMutex = CompletableDeferred<Unit>()
        val observeCallCount = AtomicInteger(0)

        val immediateSettingsRepo = object : SettingsRepository by container.settingsRepository {
            override suspend fun getSyncConfig(): SyncConfig = directConfig
        }
        val observingRepo = object : TaskRepository by container.taskRepository {
            override fun observeTasks(filter: TaskFilter): kotlinx.coroutines.flow.Flow<List<TodoTask>> {
                observeCallCount.incrementAndGet()
                return container.taskRepository.observeTasks(filter)
            }
        }
        val hook = createWatchPostSyncHook(
            taskRepository = observingRepo,
            settingsRepository = immediateSettingsRepo,
            reminderScheduler = realScheduler,
            widgetRefresher = container.recordingWidgetRefresher,
            syncStatusTracker = container.syncStatusTracker,
            nowProvider = { fixedNow },
        )

        val holderJob = launch(testDispatcher) {
            realScheduler.syncSchedulesFromSource {
                mutexHeld.complete(Unit)
                releaseMutex.await()
                emptyList()
            }
        }
        val hookJob = launch(testDispatcher) {
            // Delay launching until holderJob has acquired scheduleMutex inside advanceUntilIdle.
            mutexHeld.await()
            hook.onSyncCompleted(SyncTrigger.LOCAL_MUTATION, SyncOutcome.Success(0, 1, 0))
        }
        try {
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(mutexHeld.isCompleted).isTrue()
            // hookJob must have run into scheduleMutex and suspended BEFORE reading tasks.
            assertThat(hookJob.isActive).isTrue()
            assertThat(observeCallCount.get()).isEqualTo(0)

            // Reopen B while post-sync reconciliation is suspended on scheduleMutex.
            container.taskRepository.reopenIfDone(taskB.id)
            releaseMutex.complete(Unit)
            withTimeout(5_000) {
                while (!holderJob.isCompleted || !hookJob.isCompleted) {
                    testDispatcher.scheduler.advanceUntilIdle()
                    kotlinx.coroutines.delay(10)
                }
            }

            assertThat(observeCallCount.get()).isEqualTo(1)
            assertThat(container.taskRepository.getTask(taskB.id)?.status).isEqualTo(TaskStatus.NEEDS_ACTION)
            assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(expectedTriggerMs)
        } finally {
            releaseMutex.complete(Unit)
            holderJob.cancel()
            hookJob.cancel()
            testDispatcher.scheduler.advanceUntilIdle()
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while ((!holderJob.isCompleted || !hookJob.isCompleted) && System.nanoTime() < deadline) {
                Thread.yield()
                testDispatcher.scheduler.advanceUntilIdle()
            }
        }
    }

    @Test
    fun settingsViewModel_andTaskListViewModel_persistRapidUpdatesInSubmissionOrder(): Unit = runBlocking {
        // WatchSettingsViewModel: setDefaultPriority(2) then setDefaultPriority(7) must apply in order [2, 7].
        val settingsFirstStarted = CompletableDeferred<Unit>()
        val releaseSettingsFirst = CompletableDeferred<Unit>()
        val settingsWriteCount = AtomicInteger(0)
        val settingsWriteCompleted = AtomicInteger(0)
        val settingsRecordedPriorities = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val gatedSettingsRepoForSettingsVm = object : SettingsRepository by container.settingsRepository {
            override suspend fun updateAppSettings(transform: (AppSettings) -> AppSettings) {
                val idx = settingsWriteCount.incrementAndGet()
                val updated = transform(container.settingsRepository.getAppSettings())
                settingsRecordedPriorities.add(updated.defaultPriority)
                if (idx == 1) {
                    settingsFirstStarted.complete(Unit)
                    releaseSettingsFirst.await()
                }
                container.settingsRepository.updateAppSettings(transform)
                settingsWriteCompleted.incrementAndGet()
            }
        }
        val settingsVm = createTrackedViewModel {
            WatchSettingsViewModel(
                settingsRepository = gatedSettingsRepoForSettingsVm,
                taskRepository = container.taskRepository,
                syncCoordinator = RecordingSyncCoordinator(),
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                syncStatusTracker = container.syncStatusTracker,
                ioDispatcher = Dispatchers.IO,
            )
        }
        settingsVm.setDefaultPriority(2)
        settingsVm.setDefaultPriority(7)
        withTimeout(5_000) { settingsFirstStarted.await() }
        releaseSettingsFirst.complete(Unit)
        withTimeout(5_000) {
            while (settingsWriteCompleted.get() < 2) {
                kotlinx.coroutines.delay(10)
            }
        }
        assertThat(settingsRecordedPriorities).containsExactly(2, 7).inOrder()
        assertThat(container.settingsRepository.getAppSettings().defaultPriority).isEqualTo(7)

        // WatchTaskListViewModel: setSortOrder(PRIORITY) then setSortOrder(ALPHABETICAL) must apply in order.
        val listFirstStarted = CompletableDeferred<Unit>()
        val releaseListFirst = CompletableDeferred<Unit>()
        val listWriteCount = AtomicInteger(0)
        val listWriteCompleted = AtomicInteger(0)
        val listRecordedSorts = java.util.Collections.synchronizedList(
            mutableListOf<org.aralozkaya.weardo.shared.model.TaskSortOrder>(),
        )
        val gatedSettingsRepoForListVm = object : SettingsRepository by container.settingsRepository {
            override suspend fun updateAppSettings(transform: (AppSettings) -> AppSettings) {
                val idx = listWriteCount.incrementAndGet()
                val updated = transform(container.settingsRepository.getAppSettings())
                listRecordedSorts.add(updated.sortOrder)
                if (idx == 1) {
                    listFirstStarted.complete(Unit)
                    releaseListFirst.await()
                }
                container.settingsRepository.updateAppSettings(transform)
                listWriteCompleted.incrementAndGet()
            }
        }
        val listVm = createTrackedViewModel {
            WatchTaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = gatedSettingsRepoForListVm,
                syncCoordinator = RecordingSyncCoordinator(),
                reminderScheduler = container.reminderScheduler,
                widgetRefresher = container.recordingWidgetRefresher,
                syncStatusTracker = container.syncStatusTracker,
                ioDispatcher = Dispatchers.IO,
            )
        }
        listVm.setSortOrder(org.aralozkaya.weardo.shared.model.TaskSortOrder.PRIORITY)
        listVm.setSortOrder(org.aralozkaya.weardo.shared.model.TaskSortOrder.SUMMARY)
        withTimeout(5_000) { listFirstStarted.await() }
        releaseListFirst.complete(Unit)
        withTimeout(5_000) {
            while (listWriteCompleted.get() < 2) {
                kotlinx.coroutines.delay(10)
            }
        }
        assertThat(listRecordedSorts)
            .containsExactly(
                org.aralozkaya.weardo.shared.model.TaskSortOrder.PRIORITY,
                org.aralozkaya.weardo.shared.model.TaskSortOrder.SUMMARY,
            )
            .inOrder()
        assertThat(container.settingsRepository.getAppSettings().sortOrder)
            .isEqualTo(org.aralozkaya.weardo.shared.model.TaskSortOrder.SUMMARY)
    }
}
