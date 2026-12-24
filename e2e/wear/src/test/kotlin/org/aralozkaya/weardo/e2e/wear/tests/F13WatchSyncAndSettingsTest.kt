package org.aralozkaya.weardo.e2e.wear.tests

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.harness.FakeCalDavServer
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.e2e.wear.harness.MergedWearManifestHelper
import org.aralozkaya.weardo.e2e.wear.harness.WearE2eHostRule
import org.aralozkaya.weardo.feature.di.DefaultWearDoWatchContainer
import org.aralozkaya.weardo.feature.di.createWatchPostSyncHook
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WearDataLayerCodec
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import org.aralozkaya.weardo.shared.sync.WearDoSyncWorker
import org.aralozkaya.weardo.shared.sync.WearDoWorkerFactory
import org.aralozkaya.weardo.shared.sync.WearSyncWorkConstants
import org.aralozkaya.weardo.shared.sync.WearTasksSnapshotPayload
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets
import java.time.Instant

/**
 * F13: `WearDoWatch` Standalone Sync, Companion Relay, WorkManager & Non-Sync Settings
 * (`T1-F13-01..06`, `T2-F13-01..06`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w227dp-h227dp-round")
class F13WatchSyncAndSettingsTest {

    @get:Rule
    val host = WearE2eHostRule()

    @get:Rule
    val server = FakeCalDavServer()

    @get:Rule
    val composeRule = createComposeRule()

    private fun configureDirectCalDav(collectionPath: String = "/dav/calendars/alice/tasks-only/"): String = runBlocking {
        server.configureStandardNextcloudCollections()
        val collectionUrl = server.url(collectionPath)
        host.container.settingsRepository.updateSyncConfig {
            SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.wellKnownUrl(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(collectionUrl),
                periodicIntervalMinutes = 30,
                relayFallbackEnabled = false,
            )
        }
        collectionUrl
    }

    @Test
    fun t1_f13_01_standaloneDirectCaldavSyncWithZeroPhoneNodes(): Unit = runBlocking {
        host.dataLayer.reset()
        assertThat(host.dataLayer.connectedNodes()).isEmpty()

        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "standalone-1", collectionId = collectionUrl, summary = "Standalone One"),
        )
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "standalone-2", collectionId = collectionUrl, summary = "Standalone Two"),
        )

        val outcome = host.container.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat((outcome as SyncOutcome.Success).pulledTasks).isEqualTo(2)

        val stored = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(stored.map { it.uid }).containsExactly("standalone-1", "standalone-2")
        assertThat(stored.all { it.syncState == SyncState.SYNCED }).isTrue()
    }

    @Test
    fun t1_f13_02_offlineCreateOnWatchThenSyncUploadsPutAndSavesEtag(): Unit = runBlocking {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath)

        host.container.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(
                uid = "buy-coffee",
                collectionId = collectionUrl,
                summary = "Buy Coffee",
            ),
        )
        assertThat(host.container.taskRepository.getPendingOperations()).hasSize(1)

        val outcome = host.container.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat((outcome as SyncOutcome.Success).pushedMutations).isEqualTo(1)

        val stored = host.container.taskRepository.getTask("buy-coffee")!!
        assertThat(stored.syncState).isEqualTo(SyncState.SYNCED)
        assertThat(stored.etag).isNotNull()
        assertThat(host.container.taskRepository.getPendingOperations()).isEmpty()

        val putReq = server.recordedRequests.first { it.method == "PUT" }
        assertThat(putReq.headers["If-None-Match"]).isEqualTo("*")
        assertThat(server.getResource(collectionPath, "buy-coffee.ics")).isNotNull()
    }

    @Test
    fun t1_f13_03_companionRelaySyncEmitsSyncRequestAndIngestsSnapshot(): Unit = runBlocking {
        host.dataLayer.addNode("phone-1", "Pixel Phone", watchAppInstalled = true)
        host.container.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.COMPANION_RELAY)
        }
        val collectionUrl = "https://cloud.example.com/dav/calendars/alice/tasks/"
        val snapshot = WearTasksSnapshotPayload(
            tasks = listOf(
                VTodoFixtureFactory.minimalTask(
                    uid = "relay-task-1",
                    collectionId = collectionUrl,
                    summary = "Relayed Task",
                    etag = "\"rel-1\"",
                ),
            ),
            directories = emptyList(),
            generatedAtEpochMs = System.currentTimeMillis(),
        )
        val snapshotBytes = WearDataLayerCodec.encodeTasksSnapshot(snapshot).toByteArray(StandardCharsets.UTF_8)
        host.dataLayer.putDataItem(WearDataLayerContract.PATH_TASKS_SNAPSHOT, snapshotBytes)
        host.dataLayer.replyToSyncRequests(snapshot)

        val outcome = host.container.syncCoordinator.syncNow(SyncTrigger.COMPANION_RELAY)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(host.dataLayer.sentPayloads.any { it.path == WearDataLayerContract.PATH_SYNC_REQUEST }).isTrue()

        val stored = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(stored.map { it.summary }).containsExactly("Relayed Task")
    }

    @Test
    fun t1_f13_04_periodicSyncSchedules30mWorkAndWorkerSyncsWithServer(): Unit = runBlocking {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "w-periodic-1", collectionId = collectionUrl, summary = "Watch Periodic"),
        )

        host.container.syncCoordinator.schedulePeriodicSync(30)
        val infos = WorkManager.getInstance(host.context)
            .getWorkInfosForUniqueWork(WearSyncWorkConstants.WORK_NAME_PERIODIC_SYNC)
            .get()
        assertThat(infos).hasSize(1)
        assertThat(infos.single().state).isEqualTo(WorkInfo.State.ENQUEUED)
        assertThat(infos.single().periodicityInfo?.repeatIntervalMillis).isEqualTo(30L * 60_000L)

        val worker = TestListenableWorkerBuilder<WearDoSyncWorker>(host.context)
            .setWorkerFactory(WearDoWorkerFactory { host.container.syncCoordinator })
            .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to SyncTrigger.PERIODIC.name))
            .build()
        assertThat(worker.startWork().get()).isEqualTo(ListenableWorker.Result.success())
        val tasks = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(tasks.map { it.summary }).containsExactly("Watch Periodic")
    }

    @Test
    fun t1_f13_05_watchNonSyncSettingsTogglesCompactHapticsShowCompletedAndSortOrder() {
        val now = Instant.parse("2026-12-03T12:00:00Z")
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "later", summary = "Later Due")
                    .copy(due = now.plusSeconds(7200)),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "sooner", summary = "Sooner Due")
                    .copy(due = now.plusSeconds(1800), priority = 2),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.completedTask(uid = "done", summary = "Completed Hidden"),
            )
        }

        lateinit var backDispatcher: androidx.activity.OnBackPressedDispatcher
        composeRule.setContent {
            backDispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            WearDoWatchApp(container = host.container)
        }

        // Open Watch Settings
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON).performClick()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_SCREEN).assertIsDisplayed()

        // Toggle compact cards -> true
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTING_COMPACT_CARDS))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTING_COMPACT_CARDS).performClick()
        // Toggle haptics -> false (default true)
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTING_HAPTICS))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTING_HAPTICS).performClick()
        // Open Sort Order radio sub-screen and select Priority
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTING_SORT_ORDER))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTING_SORT_ORDER).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_SETTINGS_SUBSCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.watchOption("sort_priority")).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_SETTINGS_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.waitUntil(5_000) {
            runBlocking {
                val s = host.container.settingsRepository.getAppSettings()
                s.compactWatchCards && !s.hapticsEnabled && s.sortOrder == TaskSortOrder.PRIORITY
            }
        }
        val settings = runBlocking { host.container.settingsRepository.getAppSettings() }
        assertThat(settings.compactWatchCards).isTrue()
        assertThat(settings.hapticsEnabled).isFalse()
        assertThat(settings.sortOrder).isEqualTo(TaskSortOrder.PRIORITY)

        // Return to Watch task list -> completed task hidden by default Open filter & metadata hidden in compact mode
        composeRule.runOnUiThread { backDispatcher.onBackPressed() }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("sooner")))
        composeRule.onNodeWithText("Sooner Due").assertIsDisplayed()
        assertThat(composeRule.onAllNodesWithTag(WearDoWatchTestTags.taskCard("done")).fetchSemanticsNodes()).isEmpty()
        assertThat(composeRule.onAllNodesWithText("P2", substring = true).fetchSemanticsNodes()).isEmpty()
    }

    @Test
    fun t1_f13_06_cancelPeriodicSyncAndWatchSettingsReflectsStandaloneModeAndLastSync(): Unit = runBlocking {
        configureDirectCalDav()
        host.container.syncCoordinator.schedulePeriodicSync(30)
        host.container.syncCoordinator.cancelPeriodicSync()

        val infos = WorkManager.getInstance(host.context)
            .getWorkInfosForUniqueWork(WearSyncWorkConstants.WORK_NAME_PERIODIC_SYNC)
            .get()
        assertThat(infos.single().state).isEqualTo(WorkInfo.State.CANCELLED)

        host.container.syncStatusTracker.recordPeriodicScheduled(false)
        host.container.syncStatusTracker.recordSyncResult("Synced standalone", host.nowInstant)

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP).assertIsDisplayed()
        composeRule.onNodeWithText("Synced standalone", substring = true).assertIsDisplayed()
    }

    @Test
    fun t2_f13_01_transient503ErrorPreservesAllThreeOutboxMutations(): Unit = runBlocking {
        val collectionUrl = configureDirectCalDav()
        host.container.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(uid = "off-1", collectionId = collectionUrl, summary = "Offline 1"),
        )
        host.container.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(uid = "off-2", collectionId = collectionUrl, summary = "Offline 2"),
        )
        host.container.taskRepository.toggleComplete("off-1")
        host.container.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(uid = "off-3", collectionId = collectionUrl, summary = "Offline 3"),
        )
        assertThat(host.container.taskRepository.getPendingOperations()).hasSize(3)

        server.enqueueStatus(503, body = "Unavailable", methodFilter = "PUT")
        val outcome = host.container.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((outcome as SyncOutcome.Failure).retryable).isTrue()
        assertThat(host.container.taskRepository.getPendingOperations()).hasSize(3)
    }

    @Test
    fun t2_f13_02_reconnectAfterTransientFailureReplaysOutboxAndClearsPending(): Unit = runBlocking {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath)
        host.container.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(uid = "rep-1", collectionId = collectionUrl, summary = "Replay 1"),
        )
        host.container.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(uid = "rep-2", collectionId = collectionUrl, summary = "Replay 2"),
        )
        host.container.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(uid = "rep-3", collectionId = collectionUrl, summary = "Replay 3"),
        )
        server.enqueueStatus(503, body = "Unavailable", methodFilter = "PUT")
        assertThat(host.container.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION))
            .isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat(host.container.taskRepository.getPendingOperations()).hasSize(3)

        // Server recovers -> replay all 3 mutations
        val outcome = host.container.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat((outcome as SyncOutcome.Success).pushedMutations).isEqualTo(3)
        assertThat(host.container.taskRepository.getPendingOperations()).isEmpty()
        assertThat(server.listResources(collectionPath)).hasSize(3)
    }

    @Test
    fun t2_f13_03_http412ConflictResolvesDeterministicallyWithoutInfiniteLoop(): Unit = runBlocking {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath)
        val base = VTodoFixtureFactory.minimalTask(uid = "w412", collectionId = collectionUrl, summary = "Watch Base")
        server.seedTask(collectionPath, base, etag = "\"v1\"")
        assertThat(host.container.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH))
            .isInstanceOf(SyncOutcome.Success::class.java)

        server.rotateServerResource(collectionPath, "w412.ics", base.copy(summary = "Server v2"), newEtag = "\"v2\"")
        val local = host.container.taskRepository.getTask("w412")!!
        host.container.taskRepository.upsertLocalTask(local.copy(summary = "Watch Local Edit"))

        val conflict = host.container.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(conflict).isInstanceOf(SyncOutcome.PartialConflict::class.java)
        assertThat(host.container.taskRepository.getTask("w412")?.syncState).isEqualTo(SyncState.CONFLICT)

        val putsBefore = server.recordedRequests.count { it.method == "PUT" }
        host.container.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(server.recordedRequests.count { it.method == "PUT" }).isEqualTo(putsBefore)

        val resolved = host.container.syncCoordinator.resolveConflictKeepLocal("w412")
        assertThat(resolved).isInstanceOf(SyncOutcome.Success::class.java)
        val finalTask = host.container.taskRepository.getTask("w412")!!
        assertThat(finalTask.syncState).isEqualTo(SyncState.SYNCED)
        assertThat(finalTask.summary).isEqualTo("Watch Local Edit")
    }

    @Test
    fun t2_f13_04_companionRelayWithZeroPhoneNodesFailsCleanlyPreservingOutbox(): Unit = runBlocking {
        host.dataLayer.reset()
        host.container.settingsRepository.updateSyncConfig { SyncConfig(mode = SyncMode.COMPANION_RELAY) }
        host.container.taskRepository.upsertLocalTask(
            VTodoFixtureFactory.minimalTask(uid = "watch-unreach", summary = "Unreachable Relay Edit"),
        )

        val outcome = host.container.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((outcome as SyncOutcome.Failure).retryable).isTrue()
        assertThat(host.container.taskRepository.getPendingOperations()).hasSize(1)
    }

    @Test
    fun t2_f13_05_schedulePeriodicSyncClampsZeroAndNegativeIntervalsTo15Minutes() {
        host.container.syncCoordinator.schedulePeriodicSync(0)
        var infos = WorkManager.getInstance(host.context)
            .getWorkInfosForUniqueWork(WearSyncWorkConstants.WORK_NAME_PERIODIC_SYNC)
            .get()
        assertThat(infos.single().periodicityInfo?.repeatIntervalMillis).isEqualTo(15L * 60_000L)

        host.container.syncCoordinator.schedulePeriodicSync(-10)
        infos = WorkManager.getInstance(host.context)
            .getWorkInfosForUniqueWork(WearSyncWorkConstants.WORK_NAME_PERIODIC_SYNC)
            .get()
        assertThat(infos.single().periodicityInfo?.repeatIntervalMillis).isEqualTo(15L * 60_000L)
    }

    @Test
    fun t2_f13_06_unconfiguredWatchShowsSetupGuidanceAndReturnsCleanSyncOutcome() {
        runBlocking {
            host.container.settingsRepository.updateSyncConfig {
                SyncConfig(mode = SyncMode.DIRECT_CALDAV, serverUrl = "")
            }
        }
        val outcome = runBlocking { host.container.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH) }
        assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((outcome as SyncOutcome.Failure).retryable).isFalse()

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETUP_GUIDANCE))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETUP_GUIDANCE).assertIsDisplayed()
        composeRule.onAllNodesWithText("Phone setup optional").fetchSemanticsNodes().let {
            assertThat(it).isNotEmpty()
        }
    }

    @Test
    fun r3_watchDirectCaldavDisablesOutboundRelayAndNormalizesFailureStatus(): Unit = runBlocking {
        host.dataLayer.addNode("phone-1", "Pixel Phone", watchAppInstalled = true)
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = configureDirectCalDav(collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "watch-no-relay", collectionId = collectionUrl, summary = "No Outbound Relay"),
        )

        val watchOnlyCoordinator = DefaultSyncCoordinator(
            taskRepository = host.container.taskRepository,
            settingsRepository = host.container.settingsRepository,
            calDavClient = host.container.calDavClient,
            dmfsTasksBridge = null,
            wearDataLayerClient = host.dataLayer.asWearDataLayerClient(),
            workScheduler = host.container.workScheduler,
            ioDispatcher = host.ioDispatcher,
            postSyncHook = createWatchPostSyncHook(
                taskRepository = host.container.taskRepository,
                settingsRepository = host.container.settingsRepository,
                reminderScheduler = host.container.reminderScheduler,
                widgetRefresher = host.container.widgetRefresher,
                syncStatusTracker = host.container.syncStatusTracker,
                nowProvider = { host.nowInstant },
            ),
            enableOutboundRelay = false,
        )

        val okOutcome = watchOnlyCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(okOutcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(host.dataLayer.sentPayloads).isEmpty()

        // Also verify DefaultWearDoWatchContainer sets enableOutboundRelay = false
        val prodWatchContainer = DefaultWearDoWatchContainer(
            context = host.context,
            ioDispatcher = host.ioDispatcher,
            mainDispatcher = host.mainDispatcher,
        )
        val relayField = DefaultSyncCoordinator::class.java.getDeclaredField("enableOutboundRelay")
        relayField.isAccessible = true
        assertThat(relayField.getBoolean(prodWatchContainer.syncCoordinator)).isFalse()

        // Simulate 401 failure -> post-sync hook + tracker normalize short/auth failure without truncation
        host.container.settingsRepository.updateSyncConfig { it.copy(password = "bad-pass") }
        val failOutcome = watchOnlyCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(failOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
        val trackerStatus = host.container.syncStatusTracker.status.value
        assertThat(trackerStatus.lastErrorMessage).isNotNull()
        assertThat(trackerStatus.lastErrorMessage!!.length).isAtLeast(10)
        assertThat(trackerStatus.lastErrorMessage).contains("401")
    }

    @Test
    fun r4_wearMergedManifestDeclaresHardwareAcceleratedTrue() {
        val manifest = MergedWearManifestHelper.parseMergedManifest()
        assertThat(manifest.rawXml).contains("android:hardwareAccelerated=\"true\"")
    }
}
