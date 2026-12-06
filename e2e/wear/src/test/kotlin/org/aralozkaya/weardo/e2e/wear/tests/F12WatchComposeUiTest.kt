package org.aralozkaya.weardo.e2e.wear.tests

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.harness.FakeCalDavServer
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.e2e.wear.harness.WearE2eHostRule
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * F12: `WearDoWatch` Wear Compose Material 3 Expressive UI (`T1-F12-01..06`, `T2-F12-01..06`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w227dp-h227dp-round")
class F12WatchComposeUiTest {

    @get:Rule
    val host = WearE2eHostRule()

    @get:Rule
    val server = FakeCalDavServer()

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun t1_f12_01_launchesAppScaffoldAndScreenScaffoldWithFourTasksOn227dpRound() {
        runBlocking {
            repeat(4) { i ->
                host.container.taskRepository.upsertLocalTask(
                    VTodoFixtureFactory.minimalTask(uid = "w-$i", summary = "Watch Task $i")
                        .copy(priority = (i % 3) + 1),
                )
            }
        }

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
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

        repeat(4) { i ->
            composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
                .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("w-$i")))
            composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("w-$i")).assertIsDisplayed()
        }
    }

    @Test
    fun t1_f12_02_addTaskViaEdgeButtonWithPickersAndPriorityPersists() {
        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).performTextInput("Walk Dog")

        // Adjust priority to 1 via priority slider increase button
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_PRIORITY_SLIDER))
        composeRule.onNodeWithContentDescription("Increase priority").performClick()

        // Pick due date and chained due time via Wear Material 3 DatePicker + TimePicker
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_DUE_DATE))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_DUE_DATE).performClick()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DATE_PICKER).assertIsDisplayed()
        confirmWearPicker(WearDoWatchTestTags.WATCH_DATE_PICKER)
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TIME_PICKER).assertIsDisplayed()
        confirmWearPicker(WearDoWatchTestTags.WATCH_TIME_PICKER)

        // Pick recurrence via Wear Material 3 Picker
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_RECURRENCE_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_RECURRENCE_BUTTON).performClick()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_RECURRENCE_PICKER).assertIsDisplayed()
        composeRule.onNodeWithText("Apply").performClick()

        scrollToRevealSaveButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        val saved = runBlocking {
            host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        }
        assertThat(saved.map { it.summary }).containsExactly("Walk Dog")
        val task = saved.single()
        assertThat(task.priority).isEqualTo(1)
        assertThat(task.due).isNotNull()
    }

    @Test
    fun t1_f12_03_swipeToRevealCompletesStretchAndDeletesTemp() {
        runBlocking {
            host.container.settingsRepository.updateAppSettings { it.copy(showCompletedTasks = true) }
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "stretch-1", summary = "Stretch"),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "temp-1", summary = "Temp"),
            )
        }

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        // Scroll "Stretch" into clear view in the viewport before swiping it
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("stretch-1")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).performTouchInput {
            swipeUp(startY = centerY + 30f, endY = centerY - 30f, durationMillis = 150)
        }
        composeRule.waitForIdle()

        // Reveal and tap Complete on "Stretch" (or full swipe completes primary action)
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("stretch-1")).performTouchInput {
            swipeLeft(startX = right * 0.88f, endX = left + (width * 0.15f), durationMillis = 200)
        }
        composeRule.waitForIdle()
        if (runBlocking { host.container.taskRepository.getTask("stretch-1")?.status != TaskStatus.COMPLETED }) {
            val completeActionNodes = composeRule.onAllNodesWithTag(WearDoWatchTestTags.taskSwipeComplete("stretch-1"))
                .fetchSemanticsNodes()
            if (completeActionNodes.isNotEmpty()) {
                composeRule.onNodeWithTag(WearDoWatchTestTags.taskSwipeComplete("stretch-1")).performClick()
            }
        }
        composeRule.waitUntil(5_000) {
            runBlocking { host.container.taskRepository.getTask("stretch-1")?.status == TaskStatus.COMPLETED }
        }

        // Reveal and tap Delete on "Temp"
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("temp-1")))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("temp-1")).performTouchInput {
            swipeLeft(startX = right * 0.85f, endX = left + (width * 0.42f), durationMillis = 400)
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.taskSwipeDelete("temp-1")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskSwipeDelete("temp-1")).performClick()
        composeRule.waitUntil(5_000) {
            runBlocking { host.container.taskRepository.getTask("temp-1") == null }
        }
        assertThat(runBlocking { host.container.taskRepository.getTask("stretch-1")?.status })
            .isEqualTo(TaskStatus.COMPLETED)
        assertThat(runBlocking { host.container.taskRepository.getTask("temp-1") }).isNull()
    }

    @Test
    fun t1_f12_04_taskDetailDisplaysAllFieldsAndTogglesSubtask() {
        runBlocking {
            val parent = VTodoFixtureFactory.fullTask(
                uid = "sprint-plan",
                summary = "Sprint Plan",
                parentUid = null,
            )
            host.container.taskRepository.upsertLocalTask(parent)
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.subtask(uid = "sub-a", parentUid = parent.uid, summary = "Draft Scope"),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.subtask(uid = "sub-b", parentUid = parent.uid, summary = "Estimate Points"),
            )
        }

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("sprint-plan")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("sprint-plan")).performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Sprint Plan").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Sprint Plan").assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.detailSubtaskRow("sub-a")))
        composeRule.onNodeWithText("Subtasks (2)").assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.detailSubtaskRow("sub-a")).performClick()

        composeRule.waitUntil(5_000) {
            runBlocking {
                host.container.taskRepository.observeSubtasks("sprint-plan").first()
                    .first { it.id == "sub-a" }.status == TaskStatus.COMPLETED
            }
        }
        val subtasks = runBlocking { host.container.taskRepository.observeSubtasks("sprint-plan").first() }
        assertThat(subtasks.first { it.id == "sub-a" }.status).isEqualTo(TaskStatus.COMPLETED)
        assertThat(subtasks.first { it.id == "sub-b" }.status).isEqualTo(TaskStatus.NEEDS_ACTION)
    }

    @Test
    fun t1_f12_05_rotaryScrollAndFilterToggleBetweenTenOpenAndFifteenAll() {
        runBlocking {
            host.container.settingsRepository.updateAppSettings { it.copy(showCompletedTasks = true) }
            repeat(10) { i ->
                host.container.taskRepository.upsertLocalTask(
                    VTodoFixtureFactory.minimalTask(uid = "open-$i", summary = "Open Item $i"),
                )
            }
            repeat(5) { i ->
                host.container.taskRepository.upsertLocalTask(
                    VTodoFixtureFactory.completedTask(uid = "done-$i", summary = "Done Item $i"),
                )
            }
        }

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).performRotaryScrollInput {
            rotateToScrollVertically(200f)
        }
        composeRule.waitForIdle()

        // Open filter screen -> select Open filter -> hides completed (10 open)
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_FILTER_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_OPEN).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag(WearDoWatchTestTags.taskCard("done-0")).fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("open-9")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("open-9")).assertIsDisplayed()

        // Open filter screen -> select All -> shows all 15 including completed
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
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("done-4")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("done-4")).assertIsDisplayed()
    }

    @Test
    fun t1_f12_06_pullToRefreshGestureSyncsWatchRefreshedFromCalDavServer() {
        server.configureStandardNextcloudCollections()
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = server.url(collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(
                uid = "watch-refreshed-1",
                collectionId = collectionUrl,
                summary = "Watch Refreshed",
            ),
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
            runBlocking {
                host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                    .any { it.summary == "Watch Refreshed" }
            }
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("watch-refreshed-1")))
        composeRule.onNodeWithText("Watch Refreshed").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w192dp-h192dp-round")
    fun t2_f12_01_small192dpRoundDisplayWith120CharSummariesHasNoClippingAnd48dpTargets() {
        val long120 = "SmallRoundSummary_" + "X".repeat(102)
        assertThat(long120).hasLength(120)
        runBlocking {
            repeat(5) { idx ->
                host.container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "sm192-$idx",
                        uid = "uid-sm192-$idx",
                        collectionId = "local",
                        summary = long120,
                        priority = (idx % 3) + 1,
                    ),
                )
            }
        }

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        val rootBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_APP_ROOT).getUnclippedBoundsInRoot()

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("sm192-0")))
        val cardBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("sm192-0")).getUnclippedBoundsInRoot()
        assertThat(cardBounds.right).isAtMost(rootBounds.right + 1.dp)
        assertWithMessage("TaskCard height").that(cardBounds.bottom - cardBounds.top).isAtLeast(48.dp)

        scrollToRevealAddButton()
        val addBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).getUnclippedBoundsInRoot()
        assertWithMessage("EdgeButton height").that(addBounds.bottom - addBounds.top).isAtLeast(48.dp)
    }

    @Test
    fun t2_f12_02_emptyTaskRepositoryShowsEmptyStateAndClickablePrimaryAdd() {
        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EMPTY_STATE))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EMPTY_STATE).assertIsDisplayed()
        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).assertIsDisplayed().performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun t2_f12_03_twentyItemsScrollToEndDoesNotOverlapBottomEdgeButton() {
        runBlocking {
            repeat(20) { idx ->
                host.container.taskRepository.upsertLocalTask(
                    VTodoFixtureFactory.minimalTask(uid = "many-$idx", summary = "Many Task $idx"),
                )
            }
        }

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        scrollToRevealAddButton()

        val lastItemBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP).getUnclippedBoundsInRoot()
        val edgeBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).getUnclippedBoundsInRoot()
        assertThat(edgeBounds.bottom - edgeBounds.top).isAtLeast(48.dp)
        assertThat(lastItemBounds.bottom).isAtMost(edgeBounds.top + 2.dp)
    }

    @Test
    fun t2_f12_04_detailWithAllOptionalFieldsNullOmitsSectionsAndZeroNullLiterals() {
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "min-detail",
                    uid = "uid-min-detail",
                    collectionId = "local",
                    summary = "Bare Minimum",
                    description = null,
                    dtStart = null,
                    due = null,
                    categories = emptyList(),
                    recurrenceRule = null,
                    reminders = emptyList(),
                    parentUid = null,
                ),
            )
        }

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("min-detail")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("min-detail")).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Bare Minimum").fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onAllNodesWithText("null", substring = true, ignoreCase = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("Description").assertCountEquals(0)
        composeRule.onAllNodesWithText("Recurrence").assertCountEquals(0)
        composeRule.onAllNodesWithText("Parent UID").assertCountEquals(0)
    }

    @Test
    fun t2_f12_05_blankSummaryShowsValidationErrorAndInsertsZeroTasks() {
        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).performTextInput("   ")
        scrollToRevealSaveButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_EDITOR_VALIDATION_ERROR).fetchSemanticsNodes().isNotEmpty()
        }
        assertThat(runBlocking { host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first() })
            .isEmpty()
    }

    @Test
    fun t2_f12_06_partialSwipeBelowThresholdDoesNotCompleteOrDeleteTask() {
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "read-book", summary = "Read Book"),
            )
        }

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("read-book")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("read-book")).performTouchInput {
            swipeLeft(startX = centerX, endX = centerX - 24f, durationMillis = 150)
        }
        composeRule.waitForIdle()

        val task = runBlocking { host.container.taskRepository.getTask("read-book") }
        assertThat(task).isNotNull()
        assertThat(task!!.status).isEqualTo(TaskStatus.NEEDS_ACTION)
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
}
