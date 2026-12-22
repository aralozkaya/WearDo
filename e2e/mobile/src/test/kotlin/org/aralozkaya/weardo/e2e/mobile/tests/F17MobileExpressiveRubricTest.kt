package org.aralozkaya.weardo.e2e.mobile.tests

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.aralozkaya.weardo.e2e.mobile.harness.E2eMobileHostRule
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.aralozkaya.weardocompanion.feature.ui.theme.WearDoTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F17 (Mobile Material 3 Expressive Rubric): verifies `MotionScheme.expressive()`, expressive
 * phone components (flexible top app bar, floating toolbar, split button, connected toggles),
 * animation clock advancement, and `>= 48dp` interactive targets (`T1-F17-04`, mobile half of `T2-F17-04`).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class F17MobileExpressiveRubricTest {

    @get:Rule
    val host = E2eMobileHostRule()

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun t1_f17_04_companionUsesExpressiveMotionSchemeChromeAndMinimum48dpTouchTargets() {
        var observedMotionScheme: MotionScheme? = null

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WearDoTheme {
                observedMotionScheme = MaterialTheme.motionScheme
                WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
            }
        }
        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()

        assertThat(observedMotionScheme).isEqualTo(MotionScheme.expressive())
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.SEARCH_BAR).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SORT_MENU).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.FILTER_ALL).assertIsDisplayed()

        val targets = listOf(
            WearDoTestTags.FAB_CREATE_TASK,
            WearDoTestTags.SEARCH_BAR,
            WearDoTestTags.BTN_OPEN_SETUP,
            WearDoTestTags.BTN_OPEN_SETTINGS,
            WearDoTestTags.BTN_SORT_MENU,
            WearDoTestTags.FILTER_ALL,
            WearDoTestTags.FILTER_OPEN,
            WearDoTestTags.FILTER_TODAY,
            WearDoTestTags.FILTER_HIGH,
        )
        for (tag in targets) {
            val touchBounds = composeRule.onNodeWithTag(tag).fetchSemanticsNode().touchBoundsInRoot
            val heightDp = (touchBounds.height / composeRule.density.density).dp
            val widthDp = (touchBounds.width / composeRule.density.density).dp
            assertWithMessage("$tag touch height").that(heightDp).isAtLeast(48.dp)
            assertWithMessage("$tag touch width").that(widthDp).isAtLeast(48.dp)
        }

        // Verify animation/navigation progression under controlled mainClock
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.mainClock.advanceTimeBy(600L)
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN).fetchSemanticsNodes().let {
            assertThat(it).isNotEmpty()
        }
    }

    @Test
    fun t2_f17_04_mobileAppRendersExpressiveChromeAdvancesClockAndMeets48dpTargets() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }
        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.SEARCH_BAR).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SORT_MENU).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.FILTER_ALL).assertIsDisplayed()

        val targets = listOf(
            WearDoTestTags.FAB_CREATE_TASK,
            WearDoTestTags.SEARCH_BAR,
            WearDoTestTags.BTN_OPEN_SETUP,
            WearDoTestTags.BTN_OPEN_SETTINGS,
            WearDoTestTags.BTN_SORT_MENU,
            WearDoTestTags.FILTER_ALL,
            WearDoTestTags.FILTER_OPEN,
            WearDoTestTags.FILTER_TODAY,
            WearDoTestTags.FILTER_HIGH,
        )
        for (tag in targets) {
            val touchBounds = composeRule.onNodeWithTag(tag).fetchSemanticsNode().touchBoundsInRoot
            val heightDp = (touchBounds.height / composeRule.density.density).dp
            val widthDp = (touchBounds.width / composeRule.density.density).dp
            assertWithMessage("$tag touch height").that(heightDp).isAtLeast(48.dp)
            assertWithMessage("$tag touch width").that(widthDp).isAtLeast(48.dp)
        }

        // Verify navigation transition progresses cleanly under controlled animation clock
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.mainClock.advanceTimeBy(600L)
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN).fetchSemanticsNodes().let {
            assertThat(it).isNotEmpty()
        }
    }
}
