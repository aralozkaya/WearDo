package org.aralozkaya.weardo.e2e.crossapp.tests

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.crossapp.harness.CrossAppTestHarness
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Cross-module shared parity tests (`T1-F17-03`, `T2-F17-05`): verifies `:mobile` and `:wear`
 * share `:shared:model`, `:shared:caldav`, `:shared:data`, and `:shared:sync` with zero field divergence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class CrossModuleSharedParityTest {

    @get:Rule
    val harness = CrossAppTestHarness()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    @Test
    fun t1_f17_03_fullFieldTaskCreatedViaMobileFlowRendersIdenticallyViaWatchFlow() {
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        harness.server.configureStandardNextcloudCollections()
        val collectionUrl = harness.server.url(collectionPath)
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

        // Create full-field task via Phone UI
        harness.renderPhoneUi(composeRule) {
            WearDoCompanionApp(container = harness.phoneContainer, autoCheckWatchInstallOnStart = false)
        }
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("Cross Parity Task")
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_DESCRIPTION).performTextInput("Shared model contract")
        composeRule.onNodeWithText("High (1)").performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_CATEGORY).performScrollTo().performTextInput("Parity")
        composeRule.onNodeWithTag(WearDoTestTags.BTN_ADD_CATEGORY).performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.RECURRENCE_FREQ_SELECTOR).performScrollTo()
        composeRule.onNodeWithText("Weekly").performClick()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_ADD_REMINDER).performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        runBlocking {
            harness.phoneContainer.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            harness.watchContainer.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        }

        val phoneTask = runBlocking {
            harness.phoneContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
        }
        val watchTask = runBlocking {
            harness.watchContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
        }
        assertThat(watchTask.uid).isEqualTo(phoneTask.uid)
        assertThat(watchTask.summary).isEqualTo("Cross Parity Task")
        assertThat(watchTask.description).isEqualTo("Shared model contract")
        assertThat(watchTask.priority).isEqualTo(1)
        assertThat(watchTask.categories).containsExactly("Parity")
        assertThat(watchTask.recurrenceRule).isEqualTo(phoneTask.recurrenceRule)
        assertThat(watchTask.reminders).hasSize(phoneTask.reminders.size)

        // Render Watch UI and open Detail
        harness.renderWatchUi(composeRule) {
            WearDoWatchApp(container = harness.watchContainer)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard(watchTask.id)))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard(watchTask.id)).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Cross Parity Task").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Cross Parity Task").assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_LIST)
            .performScrollToNode(androidx.compose.ui.test.hasText("Parity"))
        composeRule.onAllNodesWithText("Parity").fetchSemanticsNodes().let {
            assertThat(it).isNotEmpty()
        }
    }

    @Test
    fun t2_f17_05_sameComplexIcsWithXPropsRruleExdatePersistsIdenticallyAcrossMobileAndWatch(): Unit = runBlocking {
        val complex = VTodoFixtureFactory.fullTask(
            uid = "boundary-parity-1",
            summary = "Boundary Parity",
            parentUid = null,
        )
        val rawIcs = IcsCodec.exportTasks(listOf(complex))

        val mobileParsed = IcsCodec.parseTasks(rawIcs, defaultCollectionId = "local")
        val wearParsed = IcsCodec.parseTasks(rawIcs, defaultCollectionId = "local")

        harness.phoneContainer.taskRepository.importTasks(mobileParsed, "local")
        harness.watchContainer.taskRepository.importTasks(wearParsed, "local")

        val fromMobile = harness.phoneContainer.taskRepository.getTask("boundary-parity-1")!!
        val fromWatch = harness.watchContainer.taskRepository.getTask("boundary-parity-1")!!

        assertThat(fromWatch.summary).isEqualTo(fromMobile.summary)
        assertThat(fromWatch.description).isEqualTo(fromMobile.description)
        assertThat(fromWatch.priority).isEqualTo(fromMobile.priority)
        assertThat(fromWatch.percentComplete).isEqualTo(fromMobile.percentComplete)
        assertThat(fromWatch.categories).isEqualTo(fromMobile.categories)
        assertThat(fromWatch.recurrenceRule).isEqualTo(fromMobile.recurrenceRule)
        assertThat(fromWatch.exDates).isEqualTo(fromMobile.exDates)
        assertThat(fromWatch.rDates).isEqualTo(fromMobile.rDates)
        assertThat(fromWatch.reminders.size).isEqualTo(fromMobile.reminders.size)
        assertThat(fromWatch.extraProperties).isEqualTo(fromMobile.extraProperties)
    }
}
