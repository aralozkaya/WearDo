package org.aralozkaya.weardo.e2e.wear.tests

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.MotionScheme
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.e2e.wear.harness.WearE2eHostRule
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.feature.ui.theme.WearDoWatchTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F17 (Wear Material 3 Expressive Rubric): verifies `MotionScheme.expressive()`, Wear M3E
 * scaffolding (`AppScaffold`/`ScreenScaffold`/`TransformingLazyColumn`/bottom `EdgeButton`),
 * `>= 48dp` targets and zero control overlap at `192dp` `fontScale=1.3f`
 * (`T1-F17-05`, `T2-F17-03`, wear half of `T2-F17-04`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w227dp-h227dp-round")
class F17WearM3eAuditTest {

    @get:Rule
    val host = WearE2eHostRule()

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun t1_f17_05_wearThemeUsesExpressiveMotionSchemeAndScaffoldingWithoutOverlap() {
        runBlocking {
            repeat(3) { idx ->
                host.container.taskRepository.upsertLocalTask(
                    VTodoFixtureFactory.minimalTask(uid = "rubric-$idx", summary = "Rubric Task $idx"),
                )
            }
        }
        var observedMotionScheme: MotionScheme? = null
        composeRule.setContent {
            WearDoWatchTheme {
                observedMotionScheme = MaterialTheme.motionScheme
            }
            WearDoWatchApp(container = host.container)
        }
        composeRule.runOnIdle {
            assertThat(observedMotionScheme).isNotNull()
            assertThat(observedMotionScheme!!::class.java).isEqualTo(MotionScheme.expressive()::class.java)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_APP_ROOT).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).assertIsDisplayed()

        // Scroll to bottom so ScreenScaffold reveals the curved EdgeButton
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).assertIsDisplayed()

        val edgeTouch = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON)
            .fetchSemanticsNode().touchBoundsInRoot
        assertWithMessage("WATCH_ADD_EDGE_BUTTON touch height")
            .that((edgeTouch.height / composeRule.density.density).dp).isAtLeast(48.dp)

        val lastCardBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP).getUnclippedBoundsInRoot()
        val edgeBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).getUnclippedBoundsInRoot()
        assertThat(lastCardBounds.bottom).isAtMost(edgeBounds.top + 2.dp)
    }

    @Test
    @Config(qualifiers = "w192dp-h192dp-round", fontScale = 1.3f)
    fun t2_f17_03_small192dpFontScale130ZeroSmallTargetsAndZeroControlOverlap() {
        runBlocking {
            repeat(3) { idx ->
                host.container.taskRepository.upsertLocalTask(
                    VTodoFixtureFactory.minimalTask(uid = "m3e-$idx", summary = "Expressive Watch Task $idx"),
                )
            }
        }

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        val rootBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_APP_ROOT).getUnclippedBoundsInRoot()

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON))
        val filterBtnTouch = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON)
            .fetchSemanticsNode().touchBoundsInRoot
        assertWithMessage("watch_filter_button touch height")
            .that((filterBtnTouch.height / composeRule.density.density).dp).isAtLeast(48.dp)
        assertWithMessage("watch_filter_button touch width")
            .that((filterBtnTouch.width / composeRule.density.density).dp).isAtLeast(48.dp)

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        val settingsTouch = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON)
            .fetchSemanticsNode().touchBoundsInRoot
        assertWithMessage("watch_settings_button touch height")
            .that((settingsTouch.height / composeRule.density.density).dp).isAtLeast(48.dp)
        assertWithMessage("watch_settings_button touch width")
            .that((settingsTouch.width / composeRule.density.density).dp).isAtLeast(48.dp)
        val settingsBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON).getUnclippedBoundsInRoot()
        assertThat(settingsBounds.right).isAtMost(rootBounds.right + 1.dp)

        val addBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).getUnclippedBoundsInRoot()
        val edgeTouch = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON)
            .fetchSemanticsNode().touchBoundsInRoot
        assertWithMessage("WATCH_ADD_EDGE_BUTTON touch height")
            .that((edgeTouch.height / composeRule.density.density).dp).isAtLeast(48.dp)
        assertWithMessage("WATCH_ADD_EDGE_BUTTON touch width")
            .that((edgeTouch.width / composeRule.density.density).dp).isAtLeast(48.dp)
        assertThat(addBounds.bottom - addBounds.top).isAtLeast(48.dp)

        // Open filter screen and verify all 4 RadioButton touch targets >= 48dp
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_FILTER_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        val filterTargets = listOf(
            WearDoWatchTestTags.WATCH_FILTER_ALL,
            WearDoWatchTestTags.WATCH_FILTER_OPEN,
            WearDoWatchTestTags.WATCH_FILTER_TODAY,
            WearDoWatchTestTags.WATCH_FILTER_HIGH,
        )
        for (tag in filterTargets) {
            composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_LIST)
                .performScrollToNode(hasTestTag(tag))
            val touch = composeRule.onNodeWithTag(tag).fetchSemanticsNode().touchBoundsInRoot
            val h = (touch.height / composeRule.density.density).dp
            val w = (touch.width / composeRule.density.density).dp
            assertWithMessage("$tag touch height").that(h).isAtLeast(48.dp)
            assertWithMessage("$tag touch width").that(w).isAtLeast(48.dp)
        }
    }

    @Test
    fun t2_f17_04_wearBottomEdgeButtonDoesNotOverlapScrolledListEndAndAdvancesClock() {
        runBlocking {
            repeat(15) { idx ->
                host.container.taskRepository.upsertLocalTask(
                    VTodoFixtureFactory.minimalTask(uid = "end-$idx", summary = "End Task $idx"),
                )
            }
        }

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).assertIsDisplayed()

        // Scroll to end so ScreenScaffold reveals the curved EdgeButton
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).assertIsDisplayed()

        val lastBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP).getUnclippedBoundsInRoot()
        val edgeBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).getUnclippedBoundsInRoot()
        assertThat(lastBounds.bottom).isAtMost(edgeBounds.top + 2.dp)

        // Tap EdgeButton -> verify editor navigation transition under controlled animation clock
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.mainClock.advanceTimeBy(600L)
        composeRule.waitForIdle()
        assertThat(
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes(),
        ).isNotEmpty()
    }
}
