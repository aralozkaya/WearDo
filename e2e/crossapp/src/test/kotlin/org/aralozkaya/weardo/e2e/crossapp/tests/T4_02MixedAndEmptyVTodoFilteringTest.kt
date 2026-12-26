package org.aralozkaya.weardo.e2e.crossapp.tests

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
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
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.feature.complications.OpenTasksComplicationService
import org.aralozkaya.weardo.feature.tiles.FullPageTaskListTileService
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.Executor

/**
 * `T4-02`: Mixed `VEVENT`+`VTODO` & Empty-of-`VTODO` Nextcloud Calendar Filtering across
 * Phone UI, Watch UI, Full-Page Tile, and Open-Count Complication.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class T4_02MixedAndEmptyVTodoFilteringTest {

    @get:Rule
    val harness = CrossAppTestHarness()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val directExecutor = Executor { it.run() }

    @Test
    fun t4_02_mixedAndEmptyVTodoFilteringSurfacesStrictlyThreeTasksZeroEventsAcrossAllSurfaces() {
        harness.server.configureStandardNextcloudCollections()
        val tasksOnlyPath = "/dav/calendars/alice/tasks-only/"
        val mixedPath = "/dav/calendars/alice/mixed/"
        val eventsOnlyPath = "/dav/calendars/alice/events-only/"
        val sharedEmptyPath = "/dav/calendars/alice/shared-empty/"

        val tasksOnlyUrl = harness.server.url(tasksOnlyPath)
        val mixedUrl = harness.server.url(mixedPath)
        val eventsOnlyUrl = harness.server.url(eventsOnlyPath)
        val sharedEmptyUrl = harness.server.url(sharedEmptyPath)

        // Seed 2 VTODOs in /tasks-only/, 1 VTODO + 1 VEVENT in /mixed/, 1 VEVENT in /events-only/, 3 VEVENTs in /shared-empty/
        harness.server.seedTask(tasksOnlyPath, VTodoFixtureFactory.minimalTask(uid = "t-only-1", collectionId = tasksOnlyUrl, summary = "Work Task 1"))
        harness.server.seedTask(tasksOnlyPath, VTodoFixtureFactory.minimalTask(uid = "t-only-2", collectionId = tasksOnlyUrl, summary = "Work Task 2"))
        harness.server.seedTask(mixedPath, VTodoFixtureFactory.minimalTask(uid = "t-mixed-1", collectionId = mixedUrl, summary = "Personal Task 3"))
        harness.server.seedRawResource(mixedPath, "mixed-ev.ics", VTodoFixtureFactory.rawVEventIcs("ev-mix", "Doctor Event"))
        harness.server.seedRawResource(eventsOnlyPath, "holiday.ics", VTodoFixtureFactory.rawVEventIcs("ev-hol", "Public Holiday"))
        repeat(3) { i ->
            harness.server.seedRawResource(sharedEmptyPath, "empty-ev-$i.ics", VTodoFixtureFactory.rawVEventIcs("ev-emp-$i", "Shared Event $i"))
        }

        runBlocking {
            val baseConfig = SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = harness.server.wellKnownUrl(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = emptyList(),
            )
            harness.phoneContainer.settingsRepository.updateSyncConfig { baseConfig }
            harness.watchContainer.settingsRepository.updateSyncConfig { baseConfig }

            val phoneOutcome = harness.phoneContainer.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            val watchOutcome = harness.watchContainer.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(phoneOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(watchOutcome).isInstanceOf(SyncOutcome.Success::class.java)

            val phoneDirs = harness.phoneContainer.settingsRepository.observeDirectories().first()
            val watchDirs = harness.watchContainer.settingsRepository.observeDirectories().first()
            assertThat(phoneDirs.filter { it.supportsVTodo }.map { it.url })
                .containsExactly(tasksOnlyUrl, mixedUrl, sharedEmptyUrl)
            assertThat(watchDirs.filter { it.supportsVTodo }.map { it.url })
                .containsExactly(tasksOnlyUrl, mixedUrl, sharedEmptyUrl)
            assertThat(phoneDirs.none { it.url == eventsOnlyUrl && it.supportsVTodo }).isTrue()

            val phoneTasks = harness.phoneContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            val watchTasks = harness.watchContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(phoneTasks.map { it.summary }).containsExactly("Work Task 1", "Work Task 2", "Personal Task 3")
            assertThat(watchTasks.map { it.summary }).containsExactly("Work Task 1", "Work Task 2", "Personal Task 3")
        }

        // Phone UI shows strictly the 3 tasks
        harness.renderPhoneUi(composeRule) {
            WearDoCompanionApp(container = harness.phoneContainer, autoCheckWatchInstallOnStart = false)
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem("t-mixed-1")))
        composeRule.onNodeWithText("Work Task 1").assertIsDisplayed()
        composeRule.onNodeWithText("Personal Task 3").assertIsDisplayed()

        // Watch UI shows strictly the 3 tasks
        harness.renderWatchUi(composeRule) {
            WearDoWatchApp(container = harness.watchContainer)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("t-mixed-1")))
        composeRule.onNodeWithText("Work Task 1").assertIsDisplayed()
        composeRule.onNodeWithText("Personal Task 3").assertIsDisplayed()

        // Full-Page Tile & OpenTasksComplicationService reflect "3"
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
        val frame = FrameLayout(harness.context)
        TileRenderer.Builder(harness.context, directExecutor) {}.build()
            .inflateAsync(tile.tileTimeline!!.timelineEntries.first().layout!!, resFuture.get(), frame).get()
        val tileText = collectTexts(frame).joinToString(" ")
        assertThat(tileText).contains("3 Open Tasks")
        assertThat(tileText).doesNotContain("Doctor Event")

        runBlocking {
            val openSvc = Robolectric.setupService(OpenTasksComplicationService::class.java)
            val openShort = openSvc.onComplicationRequest(ComplicationRequest(1, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
            assertThat(openShort.text.getTextAt(harness.context.resources, Instant.now()).toString()).isEqualTo("3")
        }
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
