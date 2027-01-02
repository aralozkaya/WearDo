package org.aralozkaya.weardo.e2e.wear.tests

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.StateBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.renderer.TileRenderer
import androidx.wear.tiles.testing.TestTileClient
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import com.google.common.truth.Truth.assertThat
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.harness.FakeCalDavServer
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.e2e.wear.harness.WearE2eHostRule
import org.aralozkaya.weardo.feature.alerts.WatchNotificationChannels
import org.aralozkaya.weardo.feature.alerts.WatchReminderActionReceiver
import org.aralozkaya.weardo.feature.alerts.WatchReminderAlarmReceiver
import org.aralozkaya.weardo.feature.alerts.WatchReminderNotificationPoster
import org.aralozkaya.weardo.feature.complications.HighPriorityComplicationService
import org.aralozkaya.weardo.feature.complications.OpenTasksComplicationService
import org.aralozkaya.weardo.feature.tiles.CompactSummaryTileService
import org.aralozkaya.weardo.feature.tiles.FullPageTaskListTileService
import org.aralozkaya.weardo.feature.tiles.WatchTileDataLoader
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WearDataLayerCodec
import org.aralozkaya.weardo.shared.sync.WearSyncConfigPayload
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

/**
 * Tier 3 Pairwise Combinatorial Tests for Watch features (`T3-19`..`T3-27`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w227dp-h227dp-round")
class T3WearPairwiseTest {

    @get:Rule
    val host = WearE2eHostRule()

    @get:Rule
    val server = FakeCalDavServer()

    @get:Rule
    val composeRule = createComposeRule()

    private val directExecutor = Executor { runnable -> runnable.run() }
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = host.context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    private fun <T> awaitFuture(future: ListenableFuture<T>): T {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!future.isDone && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        if (!future.isDone) {
            future.cancel(true)
            throw AssertionError("Timed out waiting for tile/resource future after 5000ms")
        }
        return future.get()
    }

    private fun tileRequest(state: StateBuilders.State = StateBuilders.State.Builder().build()): RequestBuilders.TileRequest =
        RequestBuilders.TileRequest.Builder()
            .setDeviceConfiguration(
                DeviceParametersBuilders.DeviceParameters.Builder()
                    .setScreenWidthDp(227)
                    .setScreenHeightDp(227)
                    .setScreenDensity(2.0f)
                    .setScreenShape(DeviceParametersBuilders.SCREEN_SHAPE_ROUND)
                    .build(),
            )
            .setCurrentState(state)
            .build()

    private fun inflateTile(
        tile: TileBuilders.Tile,
        resources: ResourceBuilders.Resources,
        onLoadAction: (StateBuilders.State) -> Unit = {},
    ): FrameLayout {
        val parent = FrameLayout(host.context)
        val layout = tile.tileTimeline!!.timelineEntries.first().layout!!
        val renderer = TileRenderer.Builder(host.context, directExecutor) { state -> onLoadAction(state) }.build()
        renderer.inflateAsync(layout, resources, parent).get()
        return parent
    }

    private fun collectTexts(view: View): List<String> {
        val out = mutableListOf<String>()
        if (view is TextView && !view.text.isNullOrBlank()) out += view.text.toString()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) out += collectTexts(view.getChildAt(i))
        }
        return out
    }

    private fun collectClickables(view: View, out: MutableList<View>) {
        if (view.isClickable) out += view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectClickables(view.getChildAt(i), out)
        }
    }

    @Test
    fun t3_19_dataLayerConfigPushThenDisconnectPhoneAndSyncStandaloneHttps(): Unit = runBlocking {
        server.configureStandardNextcloudCollections()
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = server.url(collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "t3-19-remote", collectionId = collectionUrl, summary = "T3-19 Server Task"),
        )

        val pushedConfig = SyncConfig(
            mode = SyncMode.DIRECT_CALDAV,
            serverUrl = server.wellKnownUrl(),
            username = "alice",
            password = "secret",
            selectedCollectionUrls = listOf(collectionUrl),
            periodicIntervalMinutes = 30,
        )
        val rawJson = WearDataLayerCodec.encodeSyncConfig(WearSyncConfigPayload.fromSyncConfig(pushedConfig))
        // A redacted relay push must never expose the password or leave a fresh watch in unauthenticated DIRECT_CALDAV.
        val initialApplied = host.container.dataLayerSyncHandler.onSyncConfigReceived(rawJson)
        assertThat(initialApplied).isNotNull()
        assertThat(initialApplied!!.password).isEmpty()
        assertThat(initialApplied.mode).isEqualTo(SyncMode.LOCAL_ONLY)
        assertThat(initialApplied.periodicSyncEnabled).isFalse()

        // Once the standalone watch supplies its own credentials, a redacted push preserves them.
        host.container.settingsRepository.updateSyncConfig { pushedConfig }
        val applied = host.container.dataLayerSyncHandler.onSyncConfigReceived(rawJson)
        assertThat(applied).isNotNull()
        assertThat(applied!!.mode).isEqualTo(SyncMode.DIRECT_CALDAV)
        assertThat(applied.password).isEqualTo("secret")

        // Disconnect phone nodes completely
        host.dataLayer.reset()
        assertThat(host.dataLayer.connectedNodes()).isEmpty()

        val outcome = host.container.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        val tasks = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(tasks.map { it.summary }).containsExactly("T3-19 Server Task")
        assertThat(server.recordedRequests.any { it.method == "REPORT" }).isTrue()
    }

    @Test
    fun t3_20_offlineWatchUiAddThenPullToRefreshUploadsPutWithEtag() {
        server.configureStandardNextcloudCollections()
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = server.url(collectionPath)
        runBlocking {
            host.container.settingsRepository.updateSyncConfig {
                SyncConfig(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.wellKnownUrl(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(collectionUrl),
                )
            }
        }

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        // Make save-time upload fail so the task remains PENDING_CREATE until pull-to-refresh
        server.enqueueStatus(code = 503, methodFilter = "PUT")

        // Add "Pack Bag" offline via Watch UI
        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).performTextInput("Pack Bag")
        scrollToRevealSaveButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        val savedOffline = runBlocking {
            host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
        }
        assertThat(savedOffline.syncState).isNotEqualTo(SyncState.SYNCED)
        assertThat(savedOffline.etag).isNull()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard(savedOffline.id)))
        composeRule.onNodeWithText("Pack Bag").assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON))

        val putsBeforeRefresh = server.recordedRequests.count { it.method == "PUT" }

        // Pull-to-refresh uploads PUT and saves ETag
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_PULL_TO_REFRESH).performTouchInput { swipeDown() }
        composeRule.waitUntil(5_000) {
            runBlocking {
                val t = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                    .firstOrNull { it.summary == "Pack Bag" }
                t?.syncState == SyncState.SYNCED && !t.etag.isNullOrBlank()
            }
        }
        assertThat(server.recordedRequests.count { it.method == "PUT" }).isGreaterThan(putsBeforeRefresh)
    }

    @Test
    fun t3_21_watchUiAddThenFullPageTileQuickCompleteReflectsInWatchUi() {
        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).performTextInput("Water Plants")
        scrollToRevealSaveButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        val added = runBlocking {
            host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
        }

        // Render Full-Page Tile and tap quick-complete
        val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val tile = awaitFuture(fullClient.requestTile(tileRequest()))
        val resources = awaitFuture(
            fullClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(tile.resourcesVersion).build(),
            ),
        )
        val capturedState = AtomicReference<StateBuilders.State?>()
        val inflated = inflateTile(tile, resources) { capturedState.set(it) }
        assertThat(collectTexts(inflated).joinToString(" ")).contains("Water Plants")

        val clickables = mutableListOf<View>()
        collectClickables(inflated, clickables)
        val completeState = clickables.firstNotNullOf { view ->
            capturedState.set(null)
            view.performClick()
            capturedState.get()?.takeIf { it.lastClickableId == "${WatchTileDataLoader.CLICK_COMPLETE_PREFIX}${added.id}" }
        }
        awaitFuture(fullClient.requestTile(tileRequest(state = completeState)))

        composeRule.waitUntil(5_000) {
            runBlocking { host.container.taskRepository.getTask(added.id)?.status == TaskStatus.COMPLETED }
        }
        assertThat(runBlocking { host.container.taskRepository.getTask(added.id)?.status })
            .isEqualTo(TaskStatus.COMPLETED)
    }

    @Test
    fun t3_22_standaloneWatchSyncUpdatesFullPageAndCompactTiles() {
        server.configureStandardNextcloudCollections()
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = server.url(collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "flight-1", collectionId = collectionUrl, summary = "Flight Check-in")
                .copy(priority = 1, due = host.nowInstant.plusSeconds(1800)),
        )
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "taxi-1", collectionId = collectionUrl, summary = "Book Airport Taxi")
                .copy(priority = 2, due = host.nowInstant.plusSeconds(3600)),
        )
        runBlocking {
            host.container.settingsRepository.updateSyncConfig {
                SyncConfig(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.wellKnownUrl(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(collectionUrl),
                )
            }
        }

        // Trigger standalone watch sync through WatchTaskListViewModel via WearDoWatchApp pull-to-refresh
        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_PULL_TO_REFRESH).performTouchInput {
            swipeDown()
        }
        composeRule.waitUntil(5_000) {
            host.widgetRefresher.refreshCount >= 1 &&
                runBlocking { host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().size == 2 }
        }

        val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val compactClient = TestTileClient(CompactSummaryTileService(), directExecutor)
        val fullTile = awaitFuture(fullClient.requestTile(tileRequest()))
        val compactTile = awaitFuture(compactClient.requestTile(tileRequest()))
        val fullResources = awaitFuture(
            fullClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(fullTile.resourcesVersion).build(),
            ),
        )
        val compactResources = awaitFuture(
            compactClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(compactTile.resourcesVersion).build(),
            ),
        )
        assertThat(collectTexts(inflateTile(fullTile, fullResources)).joinToString(" ")).contains("Flight Check-in")
        assertThat(collectTexts(inflateTile(compactTile, compactResources)).joinToString(" ")).contains("Flight Check-in")
    }

    @Test
    fun t3_23_standaloneWatchSyncUpdatesComplicationsAndInvokesRequester() {
        server.configureStandardNextcloudCollections()
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = server.url(collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.completedTask(uid = "done-sync-1", summary = "Already Done")
                .copy(collectionId = collectionUrl),
        )
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "p1-sync-1", collectionId = collectionUrl, summary = "Urgent Synced")
                .copy(priority = 1),
        )
        runBlocking {
            host.container.settingsRepository.updateSyncConfig {
                SyncConfig(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.wellKnownUrl(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(collectionUrl),
                )
            }
        }

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_PULL_TO_REFRESH).performTouchInput {
            swipeDown()
        }
        composeRule.waitUntil(5_000) {
            host.complicationUpdateRequester.requestCount >= 1 &&
                runBlocking { host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().size == 2 }
        }
        assertThat(host.complicationUpdateRequester.requestCount).isAtLeast(1)

        val openSvc = Robolectric.setupService(OpenTasksComplicationService::class.java)
        val highSvc = Robolectric.setupService(HighPriorityComplicationService::class.java)
        val (openShort, highShort) = runBlocking {
            val o = openSvc.onComplicationRequest(ComplicationRequest(1, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
            val h = highSvc.onComplicationRequest(ComplicationRequest(2, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
            o to h
        }

        assertThat(openShort.text.getTextAt(host.context.resources, Instant.now()).toString()).isEqualTo("1")
        assertThat(highShort.text.getTextAt(host.context.resources, Instant.now()).toString()).isEqualTo("1")
    }

    @Test
    fun t3_24_watchUiPriorityOneCreateFiresAlarmAndNotificationCompleteUpdatesUi() {
        val zoneId = ZoneId.systemDefault()
        host.nowInstant = LocalDate.now(zoneId).atTime(7, 0).atZone(zoneId).toInstant()

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).performTextInput("Urgent Watch UI")
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_PRIORITY_SLIDER))
        composeRule.onNodeWithContentDescription("Increase priority").performClick()

        // Pick start date and chained start time through Watch DatePicker + TimePicker
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_START_DATE))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_START_DATE).performClick()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DATE_PICKER).assertIsDisplayed()
        confirmWearPicker(WearDoWatchTestTags.WATCH_DATE_PICKER)
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TIME_PICKER).assertIsDisplayed()
        confirmWearPicker(WearDoWatchTestTags.WATCH_TIME_PICKER)

        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_REMINDERS_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_REMINDERS_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_EDITOR_ADD_REMINDER_BUTTON).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_ADD_REMINDER_BUTTON).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasContentDescription("Remove reminder"))
        composeRule.onNode(hasScrollToNodeAction()).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Done").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        scrollToRevealSaveButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        val created = runBlocking {
            host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
        }
        assertThat(created.priority).isEqualTo(1)
        assertThat(created.dtStart).isNotNull()

        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        composeRule.waitUntil(5_000) {
            shadowOf(alarmManager).scheduledAlarms.isNotEmpty()
        }
        val alarmIntent = shadowOf(shadowOf(alarmManager).scheduledAlarms.first().operation).savedIntent
        WatchReminderAlarmReceiver().onReceive(app, alarmIntent)
        host.awaitIdleReceivers()

        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        val notif = shadowOf(notifManager).getNotification(WatchReminderNotificationPoster.notificationIdForTask(created.id))
        assertThat(notif).isNotNull()
        assertThat(notif.channelId).isEqualTo(WatchNotificationChannels.CHANNEL_PRIORITY_ALERTS)

        val completeIntent = shadowOf(notif.actions[0].actionIntent).savedIntent
        WatchReminderActionReceiver().onReceive(app, completeIntent)
        host.awaitIdleReceivers()

        composeRule.waitUntil(5_000) {
            runBlocking { host.container.taskRepository.getTask(created.id)?.status == TaskStatus.COMPLETED }
        }
        assertThat(runBlocking { host.container.taskRepository.getTask(created.id)?.status }).isEqualTo(TaskStatus.COMPLETED)

        // Switch filter to All so completed task appears in WearDoWatchApp UI with "Mark open"
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_FILTER_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_ALL).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard(created.id)))
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithContentDescription("Mark open").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription("Mark open").assertIsDisplayed()
    }

    private fun scrollToRevealAddButton() {
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.waitForIdle()
    }

    private fun scrollToRevealSaveButton() {
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_REMINDERS_BUTTON))
        composeRule.onNode(hasScrollToNodeAction()).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.waitForIdle()
    }

    private fun confirmWearPicker(pickerTag: String) {
        repeat(4) {
            if (composeRule.onAllNodesWithTag(pickerTag).fetchSemanticsNodes().isEmpty()) {
                return
            }
            val confirmNodes = composeRule.onAllNodes(
                hasClickAction() and hasContentDescription("Confirm", substring = true, ignoreCase = true),
            ).fetchSemanticsNodes()
            if (confirmNodes.isNotEmpty()) {
                composeRule.onAllNodes(
                    hasClickAction() and hasContentDescription("Confirm", substring = true, ignoreCase = true),
                ).onFirst().performClick()
                composeRule.waitForIdle()
                return
            }
            val nextNodes = composeRule.onAllNodes(
                hasClickAction() and hasContentDescription("Next", substring = true, ignoreCase = true),
            ).fetchSemanticsNodes()
            if (nextNodes.isNotEmpty()) {
                composeRule.onAllNodes(
                    hasClickAction() and hasContentDescription("Next", substring = true, ignoreCase = true),
                ).onFirst().performClick()
                composeRule.waitForIdle()
            } else {
                val clickables = composeRule.onAllNodes(hasClickAction()).fetchSemanticsNodes()
                if (clickables.isNotEmpty()) {
                    composeRule.onAllNodes(hasClickAction()).onFirst().performClick()
                    composeRule.waitForIdle()
                }
            }
        }
    }

    @Test
    fun t3_25_firedAlertDismissedAndAlarmsCancelledByTileQuickComplete() {
        val task = TodoTask(
            id = "pay-rent",
            uid = "uid-pay-rent",
            collectionId = "local",
            summary = "Pay Rent",
            priority = 1,
            due = host.nowInstant.plusSeconds(3600),
            reminders = listOf(
                TaskReminder(id = "r-rent-early", offsetMinutes = -30, relation = ReminderRelation.END),
                TaskReminder(id = "r-rent-late", offsetMinutes = -5, relation = ReminderRelation.END),
            ),
        )
        runBlocking {
            host.container.taskRepository.upsertLocalTask(task)
            host.container.reminderScheduler.scheduleTaskReminders(task)
        }

        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        assertThat(shadowOf(alarmManager).scheduledAlarms).hasSize(2)
        val firstAlarm = shadowOf(alarmManager).scheduledAlarms.minBy { it.triggerAtTime }
        val alarmIntent = shadowOf(firstAlarm.operation).savedIntent
        WatchReminderAlarmReceiver().onReceive(app, alarmIntent)
        host.awaitIdleReceivers()

        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        assertThat(shadowOf(notifManager).getNotification(WatchReminderNotificationPoster.notificationIdForTask("pay-rent")))
            .isNotNull()
        // The second, later reminder must still be scheduled before tile completion cancels it.
        assertThat(shadowOf(alarmManager).scheduledAlarms).hasSize(1)

        val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val initialTile = awaitFuture(fullClient.requestTile(tileRequest()))
        val resources = awaitFuture(
            fullClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(initialTile.resourcesVersion).build(),
            ),
        )
        val capturedState = AtomicReference<StateBuilders.State?>()
        val inflated = inflateTile(initialTile, resources) { capturedState.set(it) }
        val clickables = mutableListOf<View>()
        collectClickables(inflated, clickables)
        val clickState = clickables.firstNotNullOf { view ->
            capturedState.set(null)
            view.performClick()
            capturedState.get()?.takeIf { it.lastClickableId == "${WatchTileDataLoader.CLICK_COMPLETE_PREFIX}pay-rent" }
        }
        awaitFuture(fullClient.requestTile(tileRequest(state = clickState)))

        assertThat(runBlocking { host.container.taskRepository.getTask("pay-rent")?.status }).isEqualTo(TaskStatus.COMPLETED)
        assertThat(shadowOf(notifManager).getNotification(WatchReminderNotificationPoster.notificationIdForTask("pay-rent")))
            .isNull()
        assertThat(shadowOf(alarmManager).scheduledAlarms).isEmpty()
    }

    @Test
    fun t3_26_highPriorityAlertSnoozeThenCompleteUpdatesHighPriorityComplication(): Unit = runBlocking {
        val task = TodoTask(
            id = "snooze-hp",
            uid = "uid-snooze-hp",
            collectionId = "local",
            summary = "Urgent Snooze",
            priority = 1,
            due = host.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-hp", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        host.container.taskRepository.upsertLocalTask(task)
        WatchReminderNotificationPoster.postReminderNotification(
            context = app,
            taskId = task.id,
            taskSummary = task.summary,
            taskDescription = null,
            reminderId = "r-hp",
            isHighPriority = true,
        )

        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        val notif = shadowOf(notifManager).getNotification(WatchReminderNotificationPoster.notificationIdForTask(task.id))
        val snoozeIntent = shadowOf(notif.actions[1].actionIntent).savedIntent
        WatchReminderActionReceiver().onReceive(app, snoozeIntent)
        host.awaitIdleReceivers()

        val highSvc = Robolectric.setupService(HighPriorityComplicationService::class.java)
        val whileSnoozed = highSvc.onComplicationRequest(ComplicationRequest(1, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
        assertThat(whileSnoozed.text.getTextAt(host.context.resources, Instant.now()).toString()).isEqualTo("1")

        host.container.taskRepository.toggleComplete(task.id)
        val afterComplete = highSvc.onComplicationRequest(ComplicationRequest(2, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
        assertThat(afterComplete.text.getTextAt(host.context.resources, Instant.now()).toString()).isEqualTo("0")
    }

    @Test
    fun t3_27_watchStandaloneSyncFiltersVTodoOnlyMixedAndEmptyVTodoCapableCollections(): Unit = runBlocking {
        server.configureStandardNextcloudCollections()
        val tasksOnlyUrl = server.url("/dav/calendars/alice/tasks-only/")
        val mixedUrl = server.url("/dav/calendars/alice/mixed/")
        val eventsOnlyPath = "/dav/calendars/alice/events-only/"
        val sharedEmptyPath = "/dav/calendars/alice/shared-empty/"
        val sharedEmptyUrl = server.url(sharedEmptyPath)

        server.seedTask("/dav/calendars/alice/tasks-only/", VTodoFixtureFactory.minimalTask(uid = "a-1", collectionId = tasksOnlyUrl, summary = "Task A1"))
        server.seedTask("/dav/calendars/alice/mixed/", VTodoFixtureFactory.minimalTask(uid = "b-1", collectionId = mixedUrl, summary = "Task B1"))
        server.seedRawResource("/dav/calendars/alice/mixed/", "meeting.ics", VTodoFixtureFactory.rawVEventIcs("ev-m", "Mixed Event"))
        server.seedRawResource(eventsOnlyPath, "holiday.ics", VTodoFixtureFactory.rawVEventIcs("ev-h", "Holiday"))
        server.seedRawResource(sharedEmptyPath, "empty-ev-1.ics", VTodoFixtureFactory.rawVEventIcs("ev-e1", "Calendar Only 1"))
        server.seedRawResource(sharedEmptyPath, "empty-ev-2.ics", VTodoFixtureFactory.rawVEventIcs("ev-e2", "Calendar Only 2"))

        host.container.settingsRepository.updateSyncConfig {
            SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.wellKnownUrl(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = emptyList(),
            )
        }

        val outcome = host.container.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        val success = outcome as SyncOutcome.Success
        assertThat(success.syncedCollections).isEqualTo(3)
        assertThat(success.pulledTasks).isEqualTo(2)

        val savedDirs = host.container.settingsRepository.observeDirectories().first()
        val vtodoDirs = savedDirs.filter { it.supportsVTodo }.map { it.url }
        assertThat(vtodoDirs).containsExactly(tasksOnlyUrl, mixedUrl, sharedEmptyUrl)

        val storedTasks = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(storedTasks.map { it.uid }).containsExactly("a-1", "b-1")
    }
}
