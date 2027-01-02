package org.aralozkaya.weardo.e2e.crossapp.tests

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.renderer.TileRenderer
import androidx.wear.tiles.testing.TestTileClient
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.crossapp.harness.CrossAppTestHarness
import org.aralozkaya.weardo.feature.complications.CompletionProgressComplicationService
import org.aralozkaya.weardo.feature.tiles.FullPageTaskListTileService
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardocompanion.feature.ics.IcsExportResult
import org.aralozkaya.weardocompanion.feature.ics.IcsImportResult
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executor

/**
 * `T4-04`: Complex `VTODO` Project `.ics` Import -> Sync to Watch -> Subtask & Progress Execution ->
 * Tile & Complication Update -> Phone `.ics` Export preserving RFC 5545 & `X-*` fields.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class T4_04ComplexProjectIcsRoundTripTest {

    @get:Rule
    val harness = CrossAppTestHarness()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var safProvider: CrossAppSafProvider
    private val directExecutor = Executor { it.run() }

    @Before
    fun setUp() {
        safProvider = Robolectric.setupContentProvider(
            CrossAppSafProvider::class.java,
            CrossAppSafProvider.AUTHORITY,
        )
        safProvider.reset(harness.tempFolder.newFolder("t4_04_saf"))
    }

    @Test
    fun t4_04_complexProjectIcsRoundTripAcrossPhoneAndWatch() {
        harness.server.configureStandardNextcloudCollections()
        val collectionUrl = harness.server.url("/dav/calendars/alice/tasks-only/")
        runBlocking {
            val cfg = SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = harness.server.wellKnownUrl(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(collectionUrl),
            )
            harness.phoneContainer.settingsRepository.updateSyncConfig { cfg }
            harness.watchContainer.settingsRepository.updateSyncConfig { cfg }
        }

        val futureDueUtc = DateTimeFormatter
            .ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC)
            .format(Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS))

        val projectIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//WearDo//T4-04//EN
            BEGIN:VTODO
            UID:release-v1
            DTSTAMP:20261201T080000Z
            DTSTART:20261205T090000Z
            DUE:$futureDueUtc
            SUMMARY:Release v1.0
            DESCRIPTION:Main release milestone
            PRIORITY:1
            STATUS:IN-PROCESS
            PERCENT-COMPLETE:25
            CATEGORIES:Release,Mobile,Wear
            RRULE:FREQ=WEEKLY;INTERVAL=1;BYDAY=FR
            EXDATE:20261212T090000Z
            X-CUSTOM-TAG:alpha
            END:VTODO
            BEGIN:VTODO
            UID:release-sub-1
            DTSTAMP:20261201T080000Z
            SUMMARY:Tag Release Branch
            RELATED-TO;RELTYPE=PARENT:release-v1
            STATUS:NEEDS-ACTION
            END:VTODO
            BEGIN:VTODO
            UID:release-sub-2
            DTSTAMP:20261201T080000Z
            SUMMARY:Publish Notes
            RELATED-TO;RELTYPE=PARENT:release-v1
            STATUS:NEEDS-ACTION
            END:VTODO
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        runBlocking {
            val inUri = safProvider.putDocument("project.ics", projectIcs)
            assertThat(harness.phoneContainer.icsFileService.importFromUri(inUri, collectionUrl))
                .isEqualTo(IcsImportResult.Imported(3))
            assertThat(harness.phoneContainer.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION))
                .isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(harness.watchContainer.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH))
                .isInstanceOf(SyncOutcome.Success::class.java)
        }

        // Verify Phone UI displays imported project
        harness.renderPhoneUi(composeRule) {
            WearDoCompanionApp(container = harness.phoneContainer, autoCheckWatchInstallOnStart = false)
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem("release-v1")))
        composeRule.onNodeWithText("Release v1.0").assertIsDisplayed()

        // On Watch UI: open parent detail, complete subtask 1, then edit parent progress 25% -> 50%
        harness.renderWatchUi(composeRule) {
            WearDoWatchApp(container = harness.watchContainer)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("release-v1")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("release-v1")).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.detailSubtaskRow("release-sub-1")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.detailSubtaskRow("release-sub-1")).performClick()
        composeRule.waitUntil(5_000) {
            runBlocking { harness.watchContainer.taskRepository.getTask("release-sub-1")?.status == TaskStatus.COMPLETED }
        }

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_DETAIL_EDIT_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DETAIL_EDIT_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Release v1.0").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_PERCENT_SLIDER))
        composeRule.onNode(hasScrollToNodeAction()).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 50f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Progress: 25%").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription("Increase progress").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Progress: 50%").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_DELETE_BUTTON))
        composeRule.onNode(hasScrollToNodeAction()).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            runBlocking { harness.watchContainer.taskRepository.getTask("release-v1")?.percentComplete == 50 }
        }

        // Verify Full-Page Tile & CompletionProgressComplicationService reflect 1/3 completed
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
        assertThat(collectTexts(frame).joinToString(" ")).contains("2 Open Tasks")

        runBlocking {
            val progSvc = Robolectric.setupService(CompletionProgressComplicationService::class.java)
            val ranged = progSvc.onComplicationRequest(ComplicationRequest(1, ComplicationType.RANGED_VALUE, false)) as RangedValueComplicationData
            assertThat(ranged.value).isEqualTo(1f)
            assertThat(ranged.max).isEqualTo(3f)
        }

        // Sync Watch -> Phone -> Export .ics and verify all RFC 5545 + X-* fields preserved
        runBlocking {
            assertThat(harness.watchContainer.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION))
                .isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(harness.phoneContainer.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH))
                .isInstanceOf(SyncOutcome.Success::class.java)

            val phoneTasks = harness.phoneContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            val outUri = safProvider.reserveOutputDocument("project_out.ics")
            assertThat(harness.phoneContainer.icsFileService.exportToUri(outUri, phoneTasks))
                .isEqualTo(IcsExportResult.Exported(3))

            val exportedText = safProvider.readDocumentText("project_out.ics")
            val reParsed = IcsCodec.parseTasks(exportedText).associateBy { it.uid }
            val parentOut = reParsed.getValue("release-v1")
            assertThat(parentOut.percentComplete).isEqualTo(50)
            assertThat(parentOut.recurrenceRule).contains("FREQ=WEEKLY")
            assertThat(parentOut.exDates).hasSize(1)
            assertThat(parentOut.categories).containsExactly("Release", "Mobile", "Wear")
            assertThat(parentOut.extraProperties).containsEntry("X-CUSTOM-TAG", "alpha")
            assertThat(reParsed.getValue("release-sub-1").status).isEqualTo(TaskStatus.COMPLETED)
            assertThat(reParsed.getValue("release-sub-1").parentUid).isEqualTo("release-v1")
            assertThat(reParsed.getValue("release-sub-2").parentUid).isEqualTo("release-v1")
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
