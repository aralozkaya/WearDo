package org.aralozkaya.weardo.e2e.crossapp.tests

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.core.app.ActivityOptionsCompat
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.renderer.TileRenderer
import androidx.wear.tiles.testing.TestTileClient
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.crossapp.harness.CrossAppTestHarness
import org.aralozkaya.weardo.feature.alerts.WatchNotificationChannels
import org.aralozkaya.weardo.feature.alerts.WatchReminderAlarmReceiver
import org.aralozkaya.weardo.feature.alerts.WatchReminderNotificationPoster
import org.aralozkaya.weardo.feature.complications.HighPriorityComplicationService
import org.aralozkaya.weardo.feature.complications.OpenTasksComplicationService
import org.aralozkaya.weardo.feature.tiles.FullPageTaskListTileService
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.e2e.mobile.CompanionActivityHost
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.io.FileNotFoundException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.Executor

/**
 * `T4-01`: Full Nextcloud Lifecycle: Phone Setup -> Standalone Watch Sync -> Tile & Complication ->
 * Priority Alert -> Offline Watch Completion -> Reconnect PUT -> Phone `.ics` Export.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class T4_01FullNextcloudLifecycleTest {

    @get:Rule
    val harness = CrossAppTestHarness()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: Application
    private lateinit var safProvider: CrossAppSafProvider
    private val directExecutor = Executor { it.run() }

    @Before
    fun setUp() {
        app = harness.context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        safProvider = Robolectric.setupContentProvider(
            CrossAppSafProvider::class.java,
            CrossAppSafProvider.AUTHORITY,
        )
        safProvider.reset(harness.tempFolder.newFolder("t4_01_saf"))
    }

    @Test
    fun t4_01_fullNextcloudLifecycleAcrossPhoneAndStandaloneWatch() {
        harness.server.configureStandardNextcloudCollections()
        harness.enableDataLayerRelayBridge()
        harness.dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = true)

        val outUri = safProvider.reserveOutputDocument("t4_01_export.ics")
        val fakeRegistryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = object : ActivityResultRegistry() {
                @Suppress("UNCHECKED_CAST")
                override fun <I, O> onLaunch(
                    requestCode: Int,
                    contract: ActivityResultContract<I, O>,
                    input: I,
                    options: ActivityOptionsCompat?,
                ) {
                    dispatchResult(requestCode, outUri as O)
                }
            }
        }

        // 1. Phone discovers VTODO directory via SyncSetupScreen, creates urgent task via TaskEditorScreen, syncs without transferring credentials
        harness.renderPhoneUi(composeRule) {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides fakeRegistryOwner) {
                CompanionActivityHost(harness.phoneContainer)
            }
        }
        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETUP).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.SETUP_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.MODE_DIRECT_CALDAV).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SERVER_URL).performScrollTo().performTextReplacement(harness.server.wellKnownUrl())
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_USERNAME).performScrollTo().performTextReplacement("alice")
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_PASSWORD).performScrollTo().performTextReplacement("secret")
        composeRule.onNodeWithTag(WearDoTestTags.BTN_DISCOVER_DIRECTORIES).performScrollTo().performClick()

        val tasksOnlyUrl = harness.server.url("/dav/calendars/alice/tasks-only/")
        val mixedUrl = harness.server.url("/dav/calendars/alice/mixed/")
        val sharedEmptyUrl = harness.server.url("/dav/calendars/alice/shared-empty/")
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.directoryCheckbox(tasksOnlyUrl)).fetchSemanticsNodes().isNotEmpty()
        }
        // Keep only /tasks-only/ selected for deterministic task creation target
        composeRule.onNodeWithTag(WearDoTestTags.directoryCheckbox(mixedUrl)).performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.directoryCheckbox(sharedEmptyUrl)).performScrollTo().performClick()

        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_AND_SYNC).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(5_000) {
            runBlocking {
                harness.phoneContainer.settingsRepository.getSyncConfig().mode == SyncMode.DIRECT_CALDAV
            }
        }
        // Standalone watch authentication is configured independently of the phone's retained data.
        runBlocking {
            assertThat(harness.watchContainer.settingsRepository.getSyncConfig().password).isEmpty()
            harness.watchContainer.settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = harness.server.wellKnownUrl(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(tasksOnlyUrl),
                )
            }
        }
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        // Create "Submit Report" (priority=1, due Dec 10, 2026, VALARM) via TaskEditorScreen UI
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("Submit Report")
        composeRule.onNodeWithText("High (1)").performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_PICK_DUE_DATE).performScrollTo().performClick()
        selectDateInMaterialDatePicker("12102026")
        composeRule.onNodeWithText("Confirm").performClick()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_ADD_REMINDER).performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                runBlocking {
                    harness.phoneContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                        .any { it.summary == "Submit Report" && it.syncState == SyncState.SYNCED }
                }
        }
        val phoneTask = runBlocking {
            harness.phoneContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem(phoneTask.id)))
        composeRule.onNodeWithText("Submit Report").assertIsDisplayed()

        // 2. Disconnect phone node -> Watch syncs standalone via WearDoWatchApp pull-to-refresh
        harness.setDirectionalConnectivity(phoneToWatch = false, watchToPhone = false)
        harness.dataLayer.reset()
        assertThat(harness.dataLayer.connectedNodes()).isEmpty()

        harness.renderWatchUi(composeRule) {
            WearDoWatchApp(container = harness.watchContainer)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_PULL_TO_REFRESH).performTouchInput {
            swipeDown()
        }
        composeRule.waitUntil(5_000) {
            runBlocking {
                harness.watchContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                    .any { it.uid == phoneTask.uid }
            }
        }
        val watchTask = runBlocking {
            harness.watchContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
        }
        assertThat(watchTask.uid).isEqualTo(phoneTask.uid)

        // 3. Verify Watch UI, Full-Page Tile & Complications
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard(watchTask.id)))
        composeRule.onNodeWithText("Submit Report").assertIsDisplayed()

        val tileClient = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val tileFuture = tileClient.requestTile(
            RequestBuilders.TileRequest.Builder()
                .setDeviceConfiguration(
                    DeviceParametersBuilders.DeviceParameters.Builder()
                        .setScreenWidthDp(227)
                        .setScreenHeightDp(227)
                        .setScreenDensity(2.0f)
                        .setScreenShape(DeviceParametersBuilders.SCREEN_SHAPE_ROUND)
                        .build(),
                )
                .build(),
        )
        while (!tileFuture.isDone) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        val tile = tileFuture.get()
        val resFuture = tileClient.requestTileResourcesAsync(
            RequestBuilders.ResourcesRequest.Builder().setVersion(tile.resourcesVersion).build(),
        )
        while (!resFuture.isDone) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        val parent = FrameLayout(app)
        TileRenderer.Builder(app, directExecutor) {}.build()
            .inflateAsync(tile.tileTimeline!!.timelineEntries.first().layout!!, resFuture.get(), parent).get()
        assertThat(collectTexts(parent).joinToString(" ")).contains("Submit Report")

        runBlocking {
            val openSvc = Robolectric.setupService(OpenTasksComplicationService::class.java)
            val highSvc = Robolectric.setupService(HighPriorityComplicationService::class.java)
            val openShort = openSvc.onComplicationRequest(ComplicationRequest(1, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
            val highShort = highSvc.onComplicationRequest(ComplicationRequest(2, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
            assertThat(openShort.text.getTextAt(app.resources, Instant.now()).toString()).isEqualTo("1")
            assertThat(highShort.text.getTextAt(app.resources, Instant.now()).toString()).isEqualTo("1")
        }

        // 4. Fire IMPORTANCE_HIGH priority alert scheduled by Watch sync (channel-filtered)
        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        val watchAlarm = shadowOf(alarmManager).scheduledAlarms.first { alarm ->
            shadowOf(alarm.operation).savedIntent.component?.className?.contains("WatchReminderAlarmReceiver") == true
        }
        val alarmIntent = shadowOf(watchAlarm.operation).savedIntent
        WatchReminderAlarmReceiver().onReceive(app, alarmIntent)
        harness.awaitIdleReceivers()

        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        val notif = harness.watchNotificationForTask(watchTask.id)
        assertThat(notif).isNotNull()
        assertThat(notif!!.channelId).isEqualTo(WatchNotificationChannels.CHANNEL_PRIORITY_ALERTS)
        assertThat(notifManager.getNotificationChannel(notif.channelId).importance)
            .isEqualTo(NotificationManager.IMPORTANCE_HIGH)

        // 5. Watch completes offline via WearDoWatchApp UI -> queues PENDING_UPDATE -> reconnects PUT (If-Match)
        harness.server.enqueueStatus(503, body = "Offline temporarily", methodFilter = "PUT")
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard(watchTask.id)))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskToggle(watchTask.id)).performClick()

        composeRule.waitUntil(5_000) {
            runBlocking {
                harness.watchContainer.taskRepository.getTask(watchTask.id)?.status == TaskStatus.COMPLETED &&
                    harness.watchContainer.taskRepository.getPendingOperations().size == 1
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.taskCard(watchTask.id)).fetchSemanticsNodes().isEmpty()
        }
        // Switch filter to All so completed task shows "Mark open"
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_FILTER_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_ALL).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithContentDescription("Mark open").fetchSemanticsNodes().isNotEmpty()
        }

        // Server recovers -> scroll back to top and pull-to-refresh replays PUT with If-Match
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_PULL_TO_REFRESH).performTouchInput {
            swipeDown()
        }
        composeRule.waitUntil(5_000) {
            runBlocking {
                harness.watchContainer.taskRepository.getPendingOperations().isEmpty() &&
                    harness.watchContainer.taskRepository.getTask(watchTask.id)?.syncState == SyncState.SYNCED
            }
        }
        val putWithIfMatch = harness.server.recordedRequests.last { it.method == "PUT" }
        assertThat(putWithIfMatch.headers["If-Match"]).isNotNull()

        // 6. Phone pulls & exports .ics via WearDoCompanionApp UI preserving STATUS:COMPLETED, COMPLETED, PRIORITY:1, VALARM, UID
        harness.renderPhoneUi(composeRule) {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides fakeRegistryOwner) {
                CompanionActivityHost(harness.phoneContainer)
            }
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH).performTouchInput {
            swipeDown()
        }
        composeRule.waitUntil(5_000) {
            runBlocking {
                harness.phoneContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                    .singleOrNull()?.status == TaskStatus.COMPLETED
            }
        }

        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETTINGS).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.SETTINGS_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SETTINGS_EXPORT_ICS).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(5_000) {
            safProvider.readDocumentText("t4_01_export.ics").isNotBlank()
        }

        val exportedIcs = safProvider.readDocumentText("t4_01_export.ics")
        assertThat(exportedIcs).contains("STATUS:COMPLETED")
        assertThat(exportedIcs).contains("PRIORITY:1")
        assertThat(exportedIcs).contains("BEGIN:VALARM")
        assertThat(exportedIcs).contains("UID:${phoneTask.uid}")

        val parsed = IcsCodec.parseTasks(exportedIcs).single()
        assertThat(parsed.uid).isEqualTo(phoneTask.uid)
        assertThat(parsed.status).isEqualTo(TaskStatus.COMPLETED)
        assertThat(parsed.completedAt).isNotNull()
        assertThat(parsed.priority).isEqualTo(1)
        assertThat(parsed.reminders).isNotEmpty()
    }

    private fun selectDateInMaterialDatePicker(mmDdYyyy: String) {
        val switchMatcher = hasAnyAncestor(isDialog()) and
            hasContentDescription("input", substring = true, ignoreCase = true)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(switchMatcher).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodes(switchMatcher).onFirst().performClick()

        val textFieldMatcher = hasAnyAncestor(isDialog()) and hasSetTextAction()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(textFieldMatcher).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodes(textFieldMatcher).onFirst().performTextReplacement(mmDdYyyy)
        composeRule.onNodeWithText("OK").performClick()
    }

    private fun collectTexts(view: View): List<String> {
        val out = mutableListOf<String>()
        if (view is TextView && !view.text.isNullOrBlank()) out += view.text.toString()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) out += collectTexts(view.getChildAt(i))
        }
        return out
    }
}

class CrossAppSafProvider : ContentProvider() {
    private lateinit var rootDir: File

    fun reset(dir: File) {
        rootDir = dir
        rootDir.mkdirs()
    }

    fun putDocument(name: String, content: String): Uri {
        val file = File(rootDir, name)
        file.writeText(content, StandardCharsets.UTF_8)
        return Uri.parse("content://$AUTHORITY/$name")
    }

    fun reserveOutputDocument(name: String): Uri {
        val file = File(rootDir, name)
        if (!file.exists()) file.createNewFile()
        return Uri.parse("content://$AUTHORITY/$name")
    }

    fun readDocumentText(name: String): String =
        File(rootDir, name).readText(StandardCharsets.UTF_8)

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = uri.lastPathSegment ?: throw FileNotFoundException("Missing segment")
        val file = File(rootDir, name)
        val pfdMode = if ('w' in mode) {
            if (!file.exists()) file.createNewFile()
            ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
        } else {
            if (!file.exists()) throw FileNotFoundException("Missing $uri")
            ParcelFileDescriptor.MODE_READ_ONLY
        }
        return ParcelFileDescriptor.open(file, pfdMode)
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
    override fun getType(uri: Uri): String = "text/calendar"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "org.aralozkaya.weardo.crossapp.saf"
    }
}
