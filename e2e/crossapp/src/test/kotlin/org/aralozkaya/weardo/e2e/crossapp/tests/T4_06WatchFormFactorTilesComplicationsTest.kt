package org.aralozkaya.weardo.e2e.crossapp.tests

import android.os.Looper
import android.widget.FrameLayout
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.renderer.TileRenderer
import androidx.wear.tiles.testing.TestTileClient
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.crossapp.harness.CrossAppTestHarness
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.feature.complications.CompletionProgressComplicationService
import org.aralozkaya.weardo.feature.complications.HighPriorityComplicationService
import org.aralozkaya.weardo.feature.complications.NextDueComplicationService
import org.aralozkaya.weardo.feature.complications.OpenTasksComplicationService
import org.aralozkaya.weardo.feature.tiles.CompactSummaryTileService
import org.aralozkaya.weardo.feature.tiles.FullPageTaskListTileService
import org.aralozkaya.weardo.feature.tiles.SplitNextTasksTileService
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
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
 * `T4-06`: Small Round (`192dp`, `fontScale=1.2f`) vs Large Round (`227dp`) Watch Form-Factor,
 * Multi-Layout Tiles (`TileRenderer`), and Complication Customization & Previews.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class T4_06WatchFormFactorTilesComplicationsTest {

    @get:Rule
    val harness = CrossAppTestHarness()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val directExecutor = Executor { it.run() }

    @Test
    fun t4_06_smallAndLargeRoundFormFactorsMultiLayoutTilesAndComplications() {
        runBlocking {
            harness.watchContainer.settingsRepository.updateAppSettings {
                it.copy(compactWatchCards = true)
            }
            repeat(6) { idx ->
                harness.watchContainer.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "ff-$idx",
                        uid = "uff-$idx",
                        collectionId = "local",
                        summary = "Form Factor Task $idx with descriptive label",
                        priority = if (idx == 0) 1 else 5,
                        due = harness.nowInstant.plusSeconds(1800L * (idx + 1)),
                    ),
                )
            }
            harness.watchContainer.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.completedTask(uid = "ff-done", summary = "Done Task"),
            )
        }

        // 1. Verify Small Round 192dp + fontScale=1.2f
        verifyWatchLayoutAtFormFactor(qualifiers = "w192dp-h192dp-round", fontScale = 1.2f)

        // 2. Verify Large Round 227dp + fontScale=1.0f
        verifyWatchLayoutAtFormFactor(qualifiers = "w227dp-h227dp-round", fontScale = 1.0f)

        // 3. Inflate all 3 Tile services at both 192dp and 227dp
        val clients = listOf(
            TestTileClient(FullPageTaskListTileService(), directExecutor),
            TestTileClient(CompactSummaryTileService(), directExecutor),
            TestTileClient(SplitNextTasksTileService(), directExecutor),
        )
        for (client in clients) {
            for (widthDp in listOf(192, 227)) {
                val tileFuture = client.requestTile(
                    RequestBuilders.TileRequest.Builder()
                        .setDeviceConfiguration(
                            DeviceParametersBuilders.DeviceParameters.Builder()
                                .setScreenWidthDp(widthDp)
                                .setScreenHeightDp(widthDp)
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
                val resFuture = client.requestTileResourcesAsync(
                    RequestBuilders.ResourcesRequest.Builder().setVersion(tile.resourcesVersion).build(),
                )
                while (!resFuture.isDone) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(5)
                }
                val frame = FrameLayout(harness.context)
                val view = TileRenderer.Builder(harness.context, directExecutor) {}.build()
                    .inflateAsync(tile.tileTimeline!!.timelineEntries.first().layout!!, resFuture.get(), frame)
                    .get()
                assertThat(view).isNotNull()
            }
        }

        // 4. Verify distinct outputs + getPreviewData across all 4 Complication services
        runBlocking {
            val openSvc = Robolectric.setupService(OpenTasksComplicationService::class.java)
            val nextSvc = Robolectric.setupService(NextDueComplicationService::class.java)
            val progSvc = Robolectric.setupService(CompletionProgressComplicationService::class.java)
            val highSvc = Robolectric.setupService(HighPriorityComplicationService::class.java)

            val openText = (openSvc.onComplicationRequest(ComplicationRequest(1, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData)
                .text.getTextAt(harness.context.resources, Instant.now()).toString()
            val nextText = (nextSvc.onComplicationRequest(ComplicationRequest(2, ComplicationType.LONG_TEXT, false)) as LongTextComplicationData)
                .text.getTextAt(harness.context.resources, Instant.now()).toString()
            val progVal = (progSvc.onComplicationRequest(ComplicationRequest(3, ComplicationType.RANGED_VALUE, false)) as RangedValueComplicationData)
                .value
            val highText = (highSvc.onComplicationRequest(ComplicationRequest(4, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData)
                .text.getTextAt(harness.context.resources, Instant.now()).toString()

            assertThat(openText).isEqualTo("6")
            assertThat(nextText).startsWith("Form Factor Task 0")
            assertThat(progVal).isEqualTo(1f)
            assertThat(highText).isEqualTo("1")

            OpenTasksComplicationService.SUPPORTED_TYPES.forEach { assertThat(openSvc.getPreviewData(it)).isNotNull() }
            NextDueComplicationService.SUPPORTED_TYPES.forEach { assertThat(nextSvc.getPreviewData(it)).isNotNull() }
            CompletionProgressComplicationService.SUPPORTED_TYPES.forEach { assertThat(progSvc.getPreviewData(it)).isNotNull() }
            HighPriorityComplicationService.SUPPORTED_TYPES.forEach { assertThat(highSvc.getPreviewData(it)).isNotNull() }
        }
    }

    private fun verifyWatchLayoutAtFormFactor(qualifiers: String, fontScale: Float) {
        harness.renderWatchUi(composeRule, qualifiers = qualifiers, fontScale = fontScale) {
            WearDoWatchApp(container = harness.watchContainer)
        }
        val rootBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_APP_ROOT).getUnclippedBoundsInRoot()

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).performTouchInput {
            swipeUp(startY = centerY + 20f, endY = centerY - 60f, durationMillis = 200)
        }
        composeRule.waitForIdle()

        val settingsTouch = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON).fetchSemanticsNode().touchBoundsInRoot
        assertWithMessage("Settings target height ($qualifiers)")
            .that((settingsTouch.height / composeRule.density.density).dp).isAtLeast(48.dp)

        val addTouch = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).fetchSemanticsNode().touchBoundsInRoot
        assertWithMessage("EdgeButton target height ($qualifiers)")
            .that((addTouch.height / composeRule.density.density).dp).isAtLeast(48.dp)

        val lastBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP).getBoundsInRoot()
        val edgeBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).getUnclippedBoundsInRoot()
        assertThat(lastBounds.left).isAtLeast(rootBounds.left - 1.dp)
        assertThat(lastBounds.right).isAtMost(rootBounds.right + 1.dp)
        assertThat(lastBounds.bottom).isAtMost(edgeBounds.top + 2.dp)
    }
}
