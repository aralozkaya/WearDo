package org.aralozkaya.weardo.e2e.tests

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.aralozkaya.weardo.e2e.harness.FakeCalDavServer
import org.aralozkaya.weardo.e2e.harness.FakeDavx5AccountEnv
import org.aralozkaya.weardo.e2e.harness.FakeDmfsTasksProvider
import org.aralozkaya.weardo.e2e.harness.FakeWearDataLayerHarness
import org.aralozkaya.weardo.e2e.harness.InMemoryE2eStorageRule
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.sync.ContentResolverDmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.Davx5SetupHelper
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.DmfsTasksContract
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WearDataLayerCodec
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import org.aralozkaya.weardo.shared.sync.WearDoSyncRuntime
import org.aralozkaya.weardo.shared.sync.WearDoSyncWorker
import org.aralozkaya.weardo.shared.sync.WearDoWorkerFactory
import org.aralozkaya.weardo.shared.sync.WearSyncWorkConstants
import org.aralozkaya.weardo.shared.sync.WorkManagerSyncScheduler
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * F7: Sync Engine, WorkManager, DAVx⁵ (`org.dmfs.tasks`), and Wearable Data Layer integration
 * (`T1-F7-01..06`, `T2-F7-01..06`, `T3-08..T3-14`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class F7SyncEngineAndDataLayerTest {

    @get:Rule
    val storage = InMemoryE2eStorageRule()

    @get:Rule
    val server = FakeCalDavServer()

    private lateinit var app: Application
    private lateinit var dmfsProvider: FakeDmfsTasksProvider
    private lateinit var dataLayer: FakeWearDataLayerHarness
    private lateinit var calDavClient: CalDavClient
    private lateinit var workScheduler: WorkManagerSyncScheduler

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app,
            Configuration.Builder().build(),
        )
        dmfsProvider = Robolectric.setupContentProvider(
            FakeDmfsTasksProvider::class.java,
            DmfsTasksContract.AUTHORITY,
        )
        dmfsProvider.resetState()
        dataLayer = FakeWearDataLayerHarness()
        calDavClient = CalDavClient(ioDispatcher = storage.dispatcher, allowInsecureHttp = true)
        workScheduler = WorkManagerSyncScheduler(app)
        server.configureStandardNextcloudCollections()
    }

    @After
    fun tearDown() {
        WearDoSyncRuntime.coordinatorProvider = null
        dataLayer.reset()
    }

    private fun newCoordinator(
        localStorage: InMemoryE2eStorageRule = storage,
        dmfsBridge: ContentResolverDmfsTasksBridge? = ContentResolverDmfsTasksBridge(app, localStorage.dispatcher),
    ): DefaultSyncCoordinator = DefaultSyncCoordinator(
        taskRepository = localStorage.taskRepository,
        settingsRepository = localStorage.settingsRepository,
        calDavClient = calDavClient,
        dmfsTasksBridge = dmfsBridge,
        wearDataLayerClient = dataLayer.asWearDataLayerClient(),
        workScheduler = workScheduler,
        ioDispatcher = localStorage.dispatcher,
    )

    private fun configureDirectCalDav(
        localStorage: InMemoryE2eStorageRule = storage,
        collectionPath: String = "/dav/calendars/alice/tasks-only/",
    ): String = runBlocking {
        val collectionUrl = server.url(collectionPath)
        localStorage.settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.wellKnownUrl(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(collectionUrl),
                periodicIntervalMinutes = 30,
                relayFallbackEnabled = true,
            )
        }
        collectionUrl
    }

    @Test
    fun t1_f7_01_directCaldavManualSyncPushesLocalAndPullsRemoteTasks(): Unit = runBlocking {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath = collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(
                uid = "remote-task-1",
                collectionId = collectionUrl,
                summary = "Remote Nextcloud Task",
            ),
            etag = "\"etag-remote-1\"",
        )

        storage.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(
                uid = "local-task-1",
                collectionId = collectionUrl,
                summary = "Local Created Task",
            ),
        )

        val outcome = newCoordinator().syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        val success = outcome as SyncOutcome.Success
        assertThat(success.syncedCollections).isEqualTo(1)
        assertThat(success.pushedMutations).isEqualTo(1)
        assertThat(success.pulledTasks).isEqualTo(2)

        assertThat(storage.taskRepository.getPendingOperations()).isEmpty()
        val stored = storage.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(stored.map { it.uid }).containsExactly("remote-task-1", "local-task-1")
        assertThat(stored.all { it.syncState == SyncState.SYNCED }).isTrue()
        assertThat(server.getResource(collectionPath, "local-task-1.ics")).isNotNull()
    }

    @Test
    fun t1_f7_02_periodicSyncSchedulesAndExecutesViaWorkManager(): Unit = runBlocking {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath = collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(
                uid = "periodic-remote-1",
                collectionId = collectionUrl,
                summary = "Periodic Pull Task",
            ),
        )

        val coordinator = newCoordinator()
        WearDoSyncRuntime.coordinatorProvider = { coordinator }
        coordinator.schedulePeriodicSync(30)

        val workInfos = WorkManager.getInstance(app)
            .getWorkInfosForUniqueWork(WearSyncWorkConstants.WORK_NAME_PERIODIC_SYNC)
            .get()
        assertThat(workInfos).hasSize(1)
        assertThat(workInfos.single().state).isEqualTo(WorkInfo.State.ENQUEUED)
        assertThat(workInfos.single().tags).contains(WearSyncWorkConstants.TAG_SYNC_WORK)
        assertThat(workInfos.single().periodicityInfo?.repeatIntervalMillis).isEqualTo(30L * 60_000L)

        val worker = TestListenableWorkerBuilder<WearDoSyncWorker>(app)
            .setWorkerFactory(WearDoWorkerFactory { coordinator })
            .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to SyncTrigger.PERIODIC.name))
            .build()
        val result = worker.startWork().get()
        assertThat(result).isEqualTo(ListenableWorker.Result.success())

        val tasks = storage.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(tasks.map { it.uid }).containsExactly("periodic-remote-1")
    }

    @Test
    fun t1_f7_03_cancelPeriodicSyncTransitionsWorkToCancelled() {
        val coordinator = newCoordinator()
        coordinator.schedulePeriodicSync(30)
        coordinator.cancelPeriodicSync()

        val workInfos = WorkManager.getInstance(app)
            .getWorkInfosForUniqueWork(WearSyncWorkConstants.WORK_NAME_PERIODIC_SYNC)
            .get()
        assertThat(workInfos).hasSize(1)
        assertThat(workInfos.single().state).isEqualTo(WorkInfo.State.CANCELLED)
    }

    @Test
    fun t1_f7_04_dmfsProviderSyncReadsTasksAlarmsPropertiesAndWritesEditsBack(): Unit = runBlocking {
        val listId = dmfsProvider.seedTaskList(name = "Nextcloud Tasks")
        val collectionId = ContentResolverDmfsTasksBridge.COLLECTION_PREFIX + listId
        val row1 = dmfsProvider.seedTask(
            listId = listId,
            uid = "dmfs-uid-1",
            title = "Pay Taxes",
            description = "Submit quarterly filing",
            status = DmfsTasksContract.STATUS_IN_PROCESS,
            priority = 1,
            dueMillis = Instant.parse("2026-12-10T17:00:00Z").toEpochMilli(),
            percentComplete = 40,
        )
        dmfsProvider.seedAlarm(row1, Instant.parse("2026-12-10T16:45:00Z").toEpochMilli(), "Reminder")
        dmfsProvider.seedCategory(row1, "Finance")
        dmfsProvider.seedRelation(row1, relType = "PARENT", relatedUid = "epic-parent-uid")

        dmfsProvider.seedTask(
            listId = listId,
            uid = "dmfs-uid-2",
            title = "Archive Receipts",
            status = DmfsTasksContract.STATUS_NEEDS_ACTION,
            priority = 5,
        )

        storage.settingsRepository.updateSyncConfig {
            it.copy(mode = SyncMode.DAVX5_PROVIDER)
        }
        storage.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(
                uid = "local-dmfs-new",
                collectionId = collectionId,
                summary = "Push Back To DAVx5",
            ),
        )

        val outcome = newCoordinator().syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        val success = outcome as SyncOutcome.Success
        assertThat(success.pushedMutations).isEqualTo(1)
        assertThat(success.pulledTasks).isAtLeast(2)

        val tasks = storage.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        val first = tasks.first { it.uid == "dmfs-uid-1" }
        assertThat(first.summary).isEqualTo("Pay Taxes")
        assertThat(first.priority).isEqualTo(1)
        assertThat(first.categories).containsExactly("Finance")
        assertThat(first.parentUid).isEqualTo("epic-parent-uid")
        assertThat(first.reminders).hasSize(1)

        val providerTitles = dmfsProvider.allTasks().map { it[DmfsTasksContract.Tasks.TITLE] }
        assertThat(providerTitles).contains("Push Back To DAVx5")
    }

    @Test
    fun t1_f7_05_davx5SetupHelperEmitsExplicitLoginIntentWithPrefillExtras() {
        val launched = Davx5SetupHelper.launchDavx5Login(
            context = app,
            serverUrl = " https://cloud.example.com/remote.php/dav ",
            username = "alice",
            password = "app-password",
        )
        assertThat(launched).isTrue()

        val startedIntent = shadowOf(app).nextStartedActivity
        assertThat(startedIntent).isNotNull()
        assertThat(startedIntent.component).isEqualTo(
            ComponentName(Davx5SetupHelper.DAVX5_PACKAGE, Davx5SetupHelper.LOGIN_ACTIVITY),
        )
        assertThat(startedIntent.getStringExtra("url")).isEqualTo("https://cloud.example.com/remote.php/dav")
        assertThat(startedIntent.getStringExtra("username")).isEqualTo("alice")
        assertThat(startedIntent.getStringExtra("password")).isEqualTo("app-password")
        assertThat(startedIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK).isNotEqualTo(0)
    }

    @Test
    fun t1_f7_06_wearDataLayerConfigPushAndWatchCompanionRelaySync(): Unit = runTest(storage.dispatcher) {
        dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = true)
        val watchStorage = InMemoryE2eStorageRule(dispatcher = storage.dispatcher)
        watchStorage.start()
        try {
            val dataLayerClient = dataLayer.asWearDataLayerClient()
            val collectionUrl = server.url("/dav/calendars/alice/tasks-only/")
            val config = storage.settingsRepository.getSyncConfig().copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.wellKnownUrl(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(collectionUrl),
            )
            assertThat(dataLayerClient.pushSyncConfig(config)).isTrue()

            val snapshotTask = VTodoFixtureFactory.minimalTask(
                uid = "phone-relayed-1",
                collectionId = collectionUrl,
                summary = "Relayed From Phone",
                etag = "\"r1\"",
            )
            assertThat(dataLayerClient.publishTasksSnapshot(listOf(snapshotTask), emptyList(), setOf(collectionUrl))).isTrue()

            val pushedPayloadPaths = dataLayer.sentPayloads.map { it.path }
            assertThat(pushedPayloadPaths).containsAtLeast(
                WearDataLayerContract.PATH_SYNC_CONFIG,
                WearDataLayerContract.PATH_TASKS_SNAPSHOT,
            )

            val receivedConfig = dataLayerClient.readLatestSyncConfig()
            assertThat(receivedConfig).isNotNull()
            assertThat(receivedConfig!!.serverUrl).isEqualTo(server.wellKnownUrl())

            watchStorage.settingsRepository.updateSyncConfig {
                it.copy(mode = SyncMode.COMPANION_RELAY)
            }
            watchStorage.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(
                    uid = "watch-created-1",
                    collectionId = collectionUrl,
                    summary = "Created On Watch",
                ),
            )

            dataLayer.mutationReceiver = { json ->
                val mutation = WearDataLayerCodec.decodeTaskMutation(json)
                storage.taskRepository.upsertLocalTask(checkNotNull(mutation.task))
                true
            }
            dataLayer.replyToSyncRequests(checkNotNull(dataLayerClient.readLatestTasksSnapshot("watch-1")))
            val watchCoordinator = newCoordinator(localStorage = watchStorage)
            val relayOutcome = watchCoordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            assertThat(relayOutcome).isInstanceOf(SyncOutcome.Success::class.java)

            val emittedPaths = dataLayer.sentPayloads.map { it.path }
            assertThat(emittedPaths).containsAtLeast(
                WearDataLayerContract.PATH_TASK_MUTATION,
                WearDataLayerContract.PATH_SYNC_REQUEST,
            )

            val watchTasks = watchStorage.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(watchTasks.map { it.uid }).contains("phone-relayed-1")
        } finally {
            watchStorage.stop()
        }
    }

    @Test
    fun t2_f7_01_davx5AccountManagerPasswordReadThrowsSecurityExceptionHandledGracefully() {
        val accountEnv = FakeDavx5AccountEnv(app)
        try {
            val account = accountEnv.addDavx5Account(
                accountName = "alice@cloud.example.com",
                password = "secret",
                disallowCrossUidPasswordRead = true,
            )
            assertThat(accountEnv.getDavx5Accounts()).hasLength(1)
            val secEx = runCatching { accountEnv.readAccountPassword(account) }.exceptionOrNull()
            assertThat(secEx).isInstanceOf(SecurityException::class.java)

            // Clean-room fallback: app never relies on AccountManager.getPassword();
            // Davx5SetupHelper launches LoginActivity prefill and dmfs provider remains usable.
            val launched = Davx5SetupHelper.launchDavx5Login(
                context = app,
                serverUrl = "https://cloud.example.com/dav",
                username = account.name,
                password = "",
            )
            assertThat(launched).isTrue()
            assertThat(shadowOf(app).nextStartedActivity?.component?.packageName)
                .isEqualTo(Davx5SetupHelper.DAVX5_PACKAGE)
        } finally {
            accountEnv.clear()
        }
    }

    @Test
    fun t2_f7_02_missingDmfsTasksProviderReturnsNonRetryableFailure(): Unit = runBlocking {
        FakeDmfsTasksProvider.isAvailable = false
        storage.settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
        storage.taskRepository.upsertLocalTask(VTodoFixtureFactory.minimalTask(uid = "keep-local"))

        val outcome = newCoordinator().syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
        val failure = outcome as SyncOutcome.Failure
        assertThat(failure.retryable).isFalse()
        assertThat(failure.reason.lowercase()).contains("org.dmfs.tasks")

        val tasks = storage.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(tasks.map { it.uid }).containsExactly("keep-local")
    }

    @Test
    fun t2_f7_03_dmfsPermissionDeniedSurfacesFailureWithoutCrash(): Unit = runBlocking {
        dmfsProvider.resetState(available = true, readGranted = false, writeGranted = false)
        storage.settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

        val outcome = newCoordinator().syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
        val failure = outcome as SyncOutcome.Failure
        assertThat(failure.retryable).isFalse()
        assertThat(failure.reason.lowercase()).contains("permission")
    }

    @Test
    fun t2_f7_04_caldav503PreservesOutboxAndWorkerRequestsRetry(): Unit = runBlocking {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath = collectionPath)
        storage.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(uid = "pending-1", collectionId = collectionUrl),
        )
        storage.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(uid = "pending-2", collectionId = collectionUrl),
        )

        server.enqueueStatus(503, body = "Service Unavailable", methodFilter = "PUT")
        val coordinator = newCoordinator()
        val worker = TestListenableWorkerBuilder<WearDoSyncWorker>(app)
            .setWorkerFactory(WearDoWorkerFactory { coordinator })
            .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to SyncTrigger.PERIODIC.name))
            .build()

        val result = worker.startWork().get()
        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
        assertThat(storage.taskRepository.getPendingOperations()).hasSize(2)
    }

    @Test
    fun t2_f7_05_companionRelayWithZeroConnectedNodesFailsCleanlyPreservingOutbox(): Unit = runBlocking {
        dataLayer.reset()
        storage.settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
        storage.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(uid = "watch-offline-1", summary = "Pending Watch Edit"),
        )

        val outcome = newCoordinator().syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((outcome as SyncOutcome.Failure).retryable).isTrue()
        assertThat(storage.taskRepository.getPendingOperations()).hasSize(1)
    }

    @Test
    fun t2_f7_06_http412ConflictResolvesViaKeepLocalWithoutInfiniteLoop(): Unit = runBlocking {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath = collectionPath)
        val initial = VTodoFixtureFactory.minimalTask(
            uid = "conflict-task",
            collectionId = collectionUrl,
            summary = "Initial Summary",
        )
        server.seedTask(collectionPath, initial, etag = "\"v1\"")

        val coordinator = newCoordinator()
        assertThat(coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH))
            .isInstanceOf(SyncOutcome.Success::class.java)

        // Remote changes to v2 while local edits with stale v1
        server.rotateServerResource(
            collectionPath = collectionPath,
            fileName = "conflict-task.ics",
            updatedTask = initial.copy(summary = "Remote v2"),
            newEtag = "\"v2\"",
        )
        val localTask = storage.taskRepository.getTask("conflict-task")!!
        storage.taskRepository.upsertLocalTask(localTask.copy(summary = "Local Offline Edit"))

        val firstSync = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(firstSync).isInstanceOf(SyncOutcome.PartialConflict::class.java)
        assertThat(storage.taskRepository.getTask("conflict-task")?.syncState).isEqualTo(SyncState.CONFLICT)

        // Subsequent sync skips conflicted item without infinite PUT loop
        val putCountBeforeSecondSync = server.recordedRequests.count { it.method == "PUT" }
        coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        val putCountAfterSecondSync = server.recordedRequests.count { it.method == "PUT" }
        assertThat(putCountAfterSecondSync).isEqualTo(putCountBeforeSecondSync)

        // Explicit keep-local resolution fetches v2 and pushes cleanly
        val resolved = coordinator.resolveConflictKeepLocal("conflict-task")
        assertThat(resolved).isInstanceOf(SyncOutcome.Success::class.java)
        val finalTask = storage.taskRepository.getTask("conflict-task")!!
        assertThat(finalTask.syncState).isEqualTo(SyncState.SYNCED)
        assertThat(finalTask.summary).isEqualTo("Local Offline Edit")
        assertThat(storage.taskRepository.getPendingOperations()).isEmpty()
    }

    @Test
    fun t3_08_caldav412EtagConflictBetweenClientAndServer(): Unit = runBlocking {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath = collectionPath)
        val seed = VTodoFixtureFactory.minimalTask(
            uid = "t3-08-task",
            collectionId = collectionUrl,
            summary = "Base Title",
        )
        server.seedTask(collectionPath, seed, etag = "\"v1\"")

        val coordinator = newCoordinator()
        coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)

        server.rotateServerResource(
            collectionPath = collectionPath,
            fileName = "t3-08-task.ics",
            updatedTask = seed.copy(summary = "Server Updated"),
            newEtag = "\"v2\"",
        )
        val existing = storage.taskRepository.getTask("t3-08-task")!!
        storage.taskRepository.upsertLocalTask(existing.copy(summary = "Client Updated"))

        val conflictOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(conflictOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
        assertThat((conflictOutcome as SyncOutcome.PartialConflict).conflictCount).isEqualTo(1)
        assertThat(storage.taskRepository.getTask("t3-08-task")?.syncState).isEqualTo(SyncState.CONFLICT)

        val resolveOutcome = coordinator.resolveConflictKeepLocal("t3-08-task")
        assertThat(resolveOutcome).isInstanceOf(SyncOutcome.Success::class.java)
        val after = storage.taskRepository.getTask("t3-08-task")!!
        val serverEtag = server.getResource(collectionPath, "t3-08-task.ics")?.etag
        assertThat(after.syncState).isEqualTo(SyncState.SYNCED)
        assertThat(serverEtag).isNotNull()
        assertThat(after.etag).isEqualTo(serverEtag)
        assertThat(after.etag).isNotEqualTo("\"v1\"")
        assertThat(after.etag).isNotEqualTo("\"v2\"")
    }

    @Test
    fun t3_09_workManagerWorkerReplaysCreateUpdateDeleteInOrder(): Unit = runBlocking {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath = collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "upd-1", collectionId = collectionUrl, summary = "Before Update"),
            etag = "\"u-v1\"",
        )
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "del-1", collectionId = collectionUrl, summary = "To Delete"),
            etag = "\"d-v1\"",
        )

        val coordinator = newCoordinator()
        assertThat(coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH))
            .isInstanceOf(SyncOutcome.Success::class.java)

        // Offline mutations: create + update + delete
        storage.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(uid = "new-1", collectionId = collectionUrl, summary = "Created Offline"),
        )
        val upd = storage.taskRepository.getTask("upd-1")!!
        storage.taskRepository.upsertLocalTask(upd.copy(summary = "Updated Offline", status = TaskStatus.COMPLETED))
        storage.taskRepository.deleteLocalTask("del-1")

        val requestCountBefore = server.recordedRequests.size
        val worker = TestListenableWorkerBuilder<WearDoSyncWorker>(app)
            .setWorkerFactory(WearDoWorkerFactory { coordinator })
            .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to SyncTrigger.LOCAL_MUTATION.name))
            .build()
        assertThat(worker.startWork().get()).isEqualTo(ListenableWorker.Result.success())

        val replayRequests = server.recordedRequests.drop(requestCountBefore)
        val newPut = replayRequests.first { it.method == "PUT" && it.url.encodedPath.endsWith("/new-1.ics") }
        assertThat(newPut.headers["If-None-Match"]).isEqualTo("*")

        val updPut = replayRequests.first { it.method == "PUT" && it.url.encodedPath.endsWith("/upd-1.ics") }
        assertThat(updPut.headers["If-Match"]).contains("u-v1")

        val delReq = replayRequests.first { it.method == "DELETE" && it.url.encodedPath.endsWith("/del-1.ics") }
        assertThat(delReq.headers["If-Match"]).contains("d-v1")

        assertThat(storage.taskRepository.getPendingOperations()).isEmpty()
        assertThat(server.getResource(collectionPath, "del-1.ics")).isNull()
        assertThat(server.getResource(collectionPath, "new-1.ics")).isNotNull()
    }

    @Test
    fun t3_10_importIcsTasksIntoCaldavCollectionAndSyncPushesToServer(): Unit = runBlocking {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath = collectionPath)
        val tasksToImport = listOf(
            VTodoFixtureFactory.minimalTask(uid = "imp-1", summary = "Imported 1"),
            VTodoFixtureFactory.minimalTask(uid = "imp-2", summary = "Imported 2"),
            VTodoFixtureFactory.minimalTask(uid = "imp-3", summary = "Imported 3"),
        )
        val rawIcs = IcsCodec.exportTasks(tasksToImport)
        val parsed = IcsCodec.parseTasks(rawIcs, defaultCollectionId = collectionUrl)
        assertThat(storage.taskRepository.importTasks(parsed, collectionUrl)).isEqualTo(3)

        val outcome = newCoordinator().syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat((outcome as SyncOutcome.Success).pushedMutations).isEqualTo(3)

        val stored = storage.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(stored).hasSize(3)
        assertThat(stored.all { it.syncState == SyncState.SYNCED && !it.etag.isNullOrBlank() }).isTrue()
        assertThat(server.listResources(collectionPath)).hasSize(3)
    }

    @Test
    fun t3_11_dmfsTasksSyncThenIcsExportPreservesPrioritiesDueAndAlarms(): Unit = runBlocking {
        val listId = dmfsProvider.seedTaskList(name = "DAVx5 Export Test")
        val due1 = Instant.parse("2026-12-12T15:00:00Z")
        val alarm1 = Instant.parse("2026-12-12T14:30:00Z")
        val row1 = dmfsProvider.seedTask(
            listId = listId,
            uid = "dmfs-export-1",
            title = "Flight Check-in",
            priority = 1,
            dueMillis = due1.toEpochMilli(),
        )
        dmfsProvider.seedAlarm(row1, alarm1.toEpochMilli(), "Check in now")

        dmfsProvider.seedTask(
            listId = listId,
            uid = "dmfs-export-2",
            title = "Pack Passport",
            priority = 3,
            dueMillis = Instant.parse("2026-12-12T18:00:00Z").toEpochMilli(),
        )

        storage.settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
        assertThat(newCoordinator().syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH))
            .isInstanceOf(SyncOutcome.Success::class.java)

        val synced = storage.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        val exportedIcs = IcsCodec.exportTasks(synced)
        val reParsed = IcsCodec.parseTasks(exportedIcs)

        assertThat(reParsed).hasSize(2)
        val first = reParsed.first { it.uid == "dmfs-export-1" }
        assertThat(first.priority).isEqualTo(1)
        assertThat(first.due).isEqualTo(due1)
        assertThat(first.reminders).hasSize(1)
        assertThat(first.reminders.single().triggerAt).isEqualTo(alarm1)
    }

    @Test
    fun t3_12_watchCapabilityTransitionTriggersConfigPushToWatch(): Unit = runBlocking {
        dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = false)
        val client = dataLayer.asWearDataLayerClient()
        assertThat(client.isWatchAppInstalled()).isFalse()

        dataLayer.setWatchInstalled("watch-1", true)
        assertThat(client.isWatchAppInstalled()).isTrue()

        val config = storage.settingsRepository.getSyncConfig().copy(
            mode = SyncMode.DIRECT_CALDAV,
            serverUrl = server.wellKnownUrl(),
            username = "alice",
            password = "secret",
            selectedCollectionUrls = listOf(server.url("/dav/calendars/alice/tasks-only/")),
        )
        assertThat(client.pushSyncConfig(config)).isTrue()
        val received = client.readLatestSyncConfig()
        assertThat(received).isEqualTo(config.copy(password = ""))
    }

    @Test
    fun t3_13_companionDiscoversDirectoryPushesConfigWatchSyncsStandalone(): Unit = runBlocking {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "nc-task-1", summary = "Nextcloud Remote"),
        )

        val discovered = calDavClient.discoverVTodoDirectories(
            server.wellKnownUrl(),
            CalDavCredentials("alice", "secret"),
        ).filter { it.supportsVTodo }
        val targetCollection = discovered.first { it.url.endsWith("/tasks-only/") }.url

        dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = true)
        val companionConfig = storage.settingsRepository.getSyncConfig().copy(
            mode = SyncMode.DIRECT_CALDAV,
            serverUrl = server.wellKnownUrl(),
            username = "alice",
            password = "secret",
            selectedCollectionUrls = listOf(targetCollection),
        )
        dataLayer.asWearDataLayerClient().pushSyncConfig(companionConfig)

        // Disconnect phone node — watch operates standalone via DIRECT_CALDAV
        dataLayer.reset()
        val watchStorage = InMemoryE2eStorageRule(dispatcher = storage.dispatcher)
        watchStorage.start()
        try {
            val watchConfig = companionConfig
            watchStorage.settingsRepository.updateSyncConfig { watchConfig }
            watchStorage.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(
                    uid = "watch-standalone-1",
                    collectionId = targetCollection,
                    summary = "Watch Standalone Task",
                ),
            )

            val watchCoordinator = newCoordinator(localStorage = watchStorage, dmfsBridge = null)
            val outcome = watchCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)

            val watchTasks = watchStorage.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(watchTasks.map { it.uid }).containsExactly("nc-task-1", "watch-standalone-1")
            assertThat(server.getResource(collectionPath, "watch-standalone-1.ics")).isNotNull()
        } finally {
            watchStorage.stop()
        }
    }

    @Test
    fun t3_14_settingsFilteringAndSortingPersistAcrossRestartsWithoutMutatingSyncState(): Unit = runBlocking {
        storage.settingsRepository.updateAppSettings {
            it.copy(
                showCompletedTasks = false,
                sortOrder = TaskSortOrder.DUE_DATE,
                defaultPriority = 2,
            )
        }
        storage.taskRepository.applyRemoteSyncResult(
            collectionId = "local",
            remoteTasks = listOf(
                VTodoFixtureFactory.minimalTask(
                    uid = "later",
                    summary = "Later Task",
                    syncState = SyncState.SYNCED,
                    etag = "\"e1\"",
                ).copy(due = Instant.parse("2026-12-20T10:00:00Z")),
                VTodoFixtureFactory.minimalTask(
                    uid = "sooner",
                    summary = "Sooner Task",
                    syncState = SyncState.SYNCED,
                    etag = "\"e2\"",
                ).copy(due = Instant.parse("2026-12-05T10:00:00Z")),
                VTodoFixtureFactory.completedTask(uid = "done-1")
                    .copy(etag = "\"e3\"", syncState = SyncState.SYNCED),
            ),
            deleteMissingSyncedTasks = false,
        )

        val restartedSettingsRepo = storage.recreateSettingsRepositoryAcrossRestart()
        val persistedSettings = restartedSettingsRepo.getAppSettings()
        assertThat(persistedSettings.showCompletedTasks).isFalse()
        assertThat(persistedSettings.sortOrder).isEqualTo(TaskSortOrder.DUE_DATE)
        assertThat(persistedSettings.defaultPriority).isEqualTo(2)

        val allTasks = storage.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        val filtered = PriorityStatusUtils.filterAndSort(
            tasks = allTasks,
            filter = TaskFilter(
                includeCompleted = persistedSettings.showCompletedTasks,
                sortOrder = persistedSettings.sortOrder,
            ),
        )
        assertThat(filtered.map { it.uid }).containsExactly("sooner", "later").inOrder()
        assertThat(allTasks.all { it.syncState == SyncState.SYNCED }).isTrue()
    }

    @Test
    fun r3_directCaldavNormalizesShortAndUnexpectedErrorsAndKeepsSnapshotsPrivate(): Unit = runBlocking {
        dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = true)
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath = collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "relay-check-1", collectionId = collectionUrl, summary = "Relay Check"),
        )

        // 1. Watch-mode coordinator (enableOutboundRelay = false) skips Data Layer relay
        val watchModeCoordinator = DefaultSyncCoordinator(
            taskRepository = storage.taskRepository,
            settingsRepository = storage.settingsRepository,
            calDavClient = calDavClient,
            dmfsTasksBridge = null,
            wearDataLayerClient = dataLayer.asWearDataLayerClient(),
            workScheduler = workScheduler,
            ioDispatcher = storage.dispatcher,
            enableOutboundRelay = false,
        )
        assertThat(watchModeCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH))
            .isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(dataLayer.sentPayloads).isEmpty()

        // Direct CalDAV keeps tasks and account configuration off the Data Layer.
        assertThat(newCoordinator().syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH))
            .isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(dataLayer.sentPayloads).isEmpty()

        // 3. Server HTTP 400 with fragmentary "ro" body -> full diagnostic failure reason
        storage.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(uid = "frag-err-1", collectionId = collectionUrl, summary = "Trigger 400"),
        )
        server.enqueueStatus(code = 400, body = "ro", methodFilter = "PUT")
        val httpFailure = newCoordinator().syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(httpFailure).isInstanceOf(SyncOutcome.Failure::class.java)
        val httpReason = (httpFailure as SyncOutcome.Failure).reason
        assertThat(httpReason).contains("PUT failed with HTTP 400")
        assertThat(httpReason).contains("ro")
        assertThat(httpReason.length).isGreaterThan(10)

        // 4. Unexpected non-CalDavException throwable with fragmentary "ro" -> caught & normalized
        val throwingRepo = object : TaskRepository by storage.taskRepository {
            override suspend fun getPendingOperations() = throw IllegalStateException("ro")
        }
        val unexpectedCoordinator = DefaultSyncCoordinator(
            taskRepository = throwingRepo,
            settingsRepository = storage.settingsRepository,
            calDavClient = calDavClient,
            dmfsTasksBridge = null,
            wearDataLayerClient = dataLayer.asWearDataLayerClient(),
            workScheduler = workScheduler,
            ioDispatcher = storage.dispatcher,
        )
        val unexpectedFailure = unexpectedCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(unexpectedFailure).isInstanceOf(SyncOutcome.Failure::class.java)
        val unexpectedReason = (unexpectedFailure as SyncOutcome.Failure).reason
        assertThat(unexpectedReason).contains("IllegalStateException: ro")
        assertThat(unexpectedReason).isEqualTo(
            ErrorMessageFormatter.fromThrowable(IllegalStateException("ro"), "CalDAV sync failed."),
        )
    }
}
