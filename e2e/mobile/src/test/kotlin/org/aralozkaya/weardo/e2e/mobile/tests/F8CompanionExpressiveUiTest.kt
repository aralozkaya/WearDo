package org.aralozkaya.weardo.e2e.mobile.tests

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.harness.FakeCalDavServer
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.e2e.mobile.harness.E2eMobileHostRule
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * F8: `WearDoCompanion` Material 3 Expressive UI & full `VTODO` CRUD
 * (`T1-F8-01..06`, `T2-F8-01..06`, `T3-15`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class F8CompanionExpressiveUiTest {

    @get:Rule
    val host = E2eMobileHostRule()

    @get:Rule
    val server = FakeCalDavServer()

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun swipeCompletesReopensAndAsksBeforeDeleting() {
        val repo = host.container.taskRepository
        runBlocking {
            host.container.settingsRepository.updateAppSettings { it.copy(showCompletedTasks = true) }
            repo.upsertLocalTask(VTodoFixtureFactory.minimalTask(uid = "one", summary = "One"))
        }
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }
        val tag = WearDoTestTags.taskItem("one")
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        val row = composeRule.onNodeWithTag(tag).performScrollTo()
        fun status() = runBlocking { repo.getTask("one")?.status }
        row.performTouchInput { swipeRight() }
        composeRule.waitUntil(5_000) { status() == TaskStatus.COMPLETED }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag(WearDoTestTags.taskCheckbox("one")) and isOn()).fetchSemanticsNodes().isNotEmpty()
        }
        row.performTouchInput { swipeRight() }
        composeRule.waitUntil(5_000) { status() == TaskStatus.NEEDS_ACTION }
        fun swipeToDelete() {
            row.performTouchInput { swipeLeft(startX = width * 0.72f, endX = width * 0.03f) }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag("task_delete_confirmation").fetchSemanticsNodes().isNotEmpty()
            }
        }
        swipeToDelete()
        composeRule.onNodeWithTag("cancel_task_delete").performClick()
        assertThat(status()).isEqualTo(TaskStatus.NEEDS_ACTION)
        swipeToDelete()
        composeRule.onNodeWithTag("confirm_task_delete").performClick()
        composeRule.waitUntil(5_000) { status() == null }
    }

    @Test
    fun longPressSelectsTasksForBulkCompletionAndReopening() {
        val repo = host.container.taskRepository
        val ids = listOf("one", "two")
        runBlocking {
            host.container.settingsRepository.updateAppSettings { it.copy(showCompletedTasks = true) }
            for (id in ids) repo.upsertLocalTask(VTodoFixtureFactory.minimalTask(uid = id, summary = id))
        }
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }
        fun row(id: String) = composeRule.onNodeWithTag(WearDoTestTags.taskItem(id)).performScrollTo()
        fun awaitAction(status: TaskStatus) {
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag("selection_close").fetchSemanticsNodes().isEmpty() &&
                    runBlocking { ids.all { repo.getTask(it)?.status == status } }
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("one")).fetchSemanticsNodes().isNotEmpty()
        }
        row("one").performTouchInput { longClick() }
        row("two").performClick()
        composeRule.onNodeWithTag("selection_complete").performClick()
        awaitAction(TaskStatus.COMPLETED)
        row("one").performTouchInput { longClick() }
        composeRule.onNodeWithTag("selection_all").performClick()
        composeRule.onNodeWithTag("selection_reopen").performClick()
        awaitAction(TaskStatus.NEEDS_ACTION)
    }

    @Test
    fun swipeCompleteUnderOpenFilter_staysCompletedAfterSwitchingToAll() {
        val repo = host.container.taskRepository
        runBlocking {
            host.container.settingsRepository.updateAppSettings {
                it.copy(
                    showCompletedTasks = true,
                    listFilter = org.aralozkaya.weardo.shared.model.WidgetTaskFilter.OPEN,
                )
            }
            repo.upsertLocalTask(VTodoFixtureFactory.minimalTask(uid = "swipe-open", summary = "Open Task"))
        }
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }
        val tag = WearDoTestTags.taskItem("swipe-open")
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag(tag).performScrollTo().performTouchInput { swipeRight() }
        composeRule.waitUntil(5_000) {
            runBlocking { repo.getTask("swipe-open")?.status == TaskStatus.COMPLETED }
        }
        // Wait for the row to disappear under the Open filter
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }

        // Switch to All filter and confirm the re-added row starts settled and stays COMPLETED
        composeRule.onNodeWithTag(WearDoTestTags.FILTER_ALL).performClick()
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        composeRule.waitForIdle()
        assertThat(runBlocking { repo.getTask("swipe-open")?.status }).isEqualTo(TaskStatus.COMPLETED)
    }

    @Test
    fun widgetLaunchWhileEditorHasUnsavedChanges_promptsBeforeDiscardingDraft() {
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "w-other", summary = "Other Task"),
            )
        }
        val initialTaskId = androidx.compose.runtime.mutableStateOf<String?>(null)
        val createTask = androidx.compose.runtime.mutableStateOf(false)
        val requestId = androidx.compose.runtime.mutableLongStateOf(0L)
        composeRule.setContent {
            WearDoCompanionApp(
                container = host.container,
                initialTaskId = initialTaskId.value,
                initialTaskRequestId = requestId.longValue,
                createTask = createTask.value,
                autoCheckWatchInstallOnStart = false,
            )
        }

        // Open new task editor and type an unsaved draft
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.INPUT_SUMMARY).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("Unsaved Draft")

        // Simulate tapping another task in a widget -> must show confirmation dialog and preserve draft on cancel
        composeRule.runOnIdle {
            initialTaskId.value = "w-other"
            createTask.value = false
            requestId.longValue++
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("widget_discard_changes_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("cancel_widget_discard").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("widget_discard_changes_dialog").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("Unsaved Draft").assertIsDisplayed()

        // Confirm discarding opens the tapped widget task
        composeRule.runOnIdle {
            initialTaskId.value = "w-other"
            createTask.value = false
            requestId.longValue++
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("widget_discard_changes_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("confirm_widget_discard").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Other Task").fetchSemanticsNodes().isNotEmpty()
        }

        // Now modify the existing task and tap widget + -> must prompt and open a blank editor on confirm
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextReplacement("Other Task (Dirty)")
        composeRule.runOnIdle {
            initialTaskId.value = null
            createTask.value = true
            requestId.longValue++
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("widget_discard_changes_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("cancel_widget_discard").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("widget_discard_changes_dialog").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("Other Task (Dirty)").assertIsDisplayed()

        composeRule.runOnIdle {
            initialTaskId.value = null
            createTask.value = true
            requestId.longValue++
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("widget_discard_changes_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("confirm_widget_discard").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Other Task (Dirty)").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag(WearDoTestTags.INPUT_SUMMARY).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun widgetDiscardDialog_retainsDraftAndPendingTargetAcrossRecreation() {
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "w-recreate", summary = "Recreate Target"),
            )
        }
        val restorationTester = androidx.compose.ui.test.junit4.StateRestorationTester(composeRule)
        val initialTaskId = androidx.compose.runtime.mutableStateOf<String?>(null)
        val createTask = androidx.compose.runtime.mutableStateOf(false)
        val requestId = androidx.compose.runtime.mutableLongStateOf(0L)
        restorationTester.setContent {
            WearDoCompanionApp(
                container = host.container,
                initialTaskId = initialTaskId.value,
                initialTaskRequestId = requestId.longValue,
                onInitialTaskConsumed = {
                    initialTaskId.value = null
                    createTask.value = false
                },
                createTask = createTask.value,
                autoCheckWatchInstallOnStart = false,
            )
        }

        // Open new task editor and enter an unsaved draft
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.INPUT_SUMMARY).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("Retained Draft")

        // Trigger widget task launch while dirty (onInitialTaskConsumed clears activity arguments)
        composeRule.runOnIdle {
            initialTaskId.value = "w-recreate"
            createTask.value = false
            requestId.longValue++
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("widget_discard_changes_dialog").fetchSemanticsNodes().isNotEmpty()
        }

        // Emulate activity recreation (savedInstanceState restore)
        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("widget_discard_changes_dialog").fetchSemanticsNodes().isNotEmpty()
        }

        // Keeping the draft preserves the unsaved text
        composeRule.onNodeWithTag("cancel_widget_discard").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("widget_discard_changes_dialog").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("Retained Draft").assertIsDisplayed()

        // Re-trigger widget launch, recreate again, and confirm -> opens the retained pending target
        composeRule.runOnIdle {
            initialTaskId.value = "w-recreate"
            createTask.value = false
            requestId.longValue++
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("widget_discard_changes_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("widget_discard_changes_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("confirm_widget_discard").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(
                    hasTestTag(WearDoTestTags.INPUT_SUMMARY) and hasText("Recreate Target", substring = true),
                ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).assertTextContains("Recreate Target")
    }

    @Test
    fun widgetLaunchWhileEditorIsSaving_disablesConfirmUntilSaveCompletes() {
        val baseRepo = host.container.taskRepository
        val saveStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseSave = kotlinx.coroutines.CompletableDeferred<Unit>()
        runBlocking {
            baseRepo.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "w-after-save", summary = "After Save Target"),
            )
        }
        val gatedRepo = object : org.aralozkaya.weardo.shared.data.repository.TaskRepository by baseRepo {
            override suspend fun upsertLocalTask(task: TodoTask): TodoTask {
                if (task.summary == "Saving Draft") {
                    saveStarted.complete(Unit)
                    releaseSave.await()
                }
                return baseRepo.upsertLocalTask(task)
            }
        }
        val baseContainer = host.container
        val gatedContainer = object : org.aralozkaya.weardocompanion.feature.di.WearDoAppContainer by baseContainer {
            override val taskRepository: org.aralozkaya.weardo.shared.data.repository.TaskRepository = gatedRepo
        }
        val initialTaskId = androidx.compose.runtime.mutableStateOf<String?>(null)
        val createTask = androidx.compose.runtime.mutableStateOf(false)
        val requestId = androidx.compose.runtime.mutableLongStateOf(0L)
        composeRule.setContent {
            WearDoCompanionApp(
                container = gatedContainer,
                initialTaskId = initialTaskId.value,
                initialTaskRequestId = requestId.longValue,
                onInitialTaskConsumed = {
                    initialTaskId.value = null
                    createTask.value = false
                },
                createTask = createTask.value,
                autoCheckWatchInstallOnStart = false,
            )
        }

        // Open editor, enter draft, and tap Save (held in progress by gatedRepo)
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.INPUT_SUMMARY).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("Saving Draft")
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()
        runBlocking { kotlinx.coroutines.withTimeout(5_000) { saveStarted.await() } }

        // Trigger widget launch while save is still running -> confirm must be disabled
        composeRule.runOnIdle {
            initialTaskId.value = "w-after-save"
            createTask.value = false
            requestId.longValue++
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("widget_discard_changes_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("confirm_widget_discard").assertIsNotEnabled()

        // Release the save -> old editor closes safely, confirm enables, and target opens and stays open
        releaseSave.complete(Unit)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(
                hasTestTag("confirm_widget_discard") and androidx.compose.ui.test.isEnabled(),
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("confirm_widget_discard").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(
                    hasTestTag(WearDoTestTags.INPUT_SUMMARY) and hasText("After Save Target", substring = true),
                ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).assertTextContains("After Save Target")
    }

    @Test
    fun t1_f8_01_launchesMainScreenWithExpressiveChromeAndThreeSeededTasks() {
        runBlocking {
            host.container.settingsRepository.updateAppSettings { it.copy(showCompletedTasks = true) }
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "t1", summary = "Morning Standup"),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "t2", summary = "Review PRs"),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.completedTask(uid = "t3", summary = "Shipped Build"),
            )
        }

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.SEARCH_BAR).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SORT_MENU).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH).assertIsDisplayed()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("t1")).fetchSemanticsNodes().isNotEmpty()
        }
        for (id in listOf("t1", "t2", "t3")) {
            composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
                .performScrollToNode(hasTestTag(WearDoTestTags.taskItem(id)))
            composeRule.onNodeWithTag(WearDoTestTags.taskItem(id)).assertIsDisplayed()
        }
    }

    @Test
    fun t1_f8_02_createsFullVtodoTaskFromEditorAndPersistsAllFields() {
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()

        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("Quarterly Review")
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_DESCRIPTION).performTextInput("Prepare slides and metrics")
        composeRule.onNodeWithText("High (1)").performScrollTo().performClick()

        composeRule.onNodeWithTag(WearDoTestTags.INPUT_CATEGORY).performScrollTo().performTextInput("Work")
        composeRule.onNodeWithTag(WearDoTestTags.BTN_ADD_CATEGORY).performScrollTo().performClick()

        composeRule.onNodeWithTag(WearDoTestTags.RECURRENCE_FREQ_SELECTOR).performScrollTo()
        composeRule.onNodeWithText("Weekly").performClick()
        composeRule.onNodeWithText("Every 1 cycle(s)").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_ADD_REMINDER).performScrollTo().performClick()

        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        val saved = runBlocking {
            host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        }.single { it.summary == "Quarterly Review" }

        assertThat(saved.description).isEqualTo("Prepare slides and metrics")
        assertThat(saved.priority).isEqualTo(1)
        assertThat(saved.categories).contains("Work")
        assertThat(saved.recurrenceRule).contains("FREQ=WEEKLY")
        assertThat(saved.reminders).isNotEmpty()

        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem(saved.id)))
        composeRule.onNodeWithText("Quarterly Review").assertIsDisplayed()
    }

    @Test
    fun t1_f8_03_editsPercentCompleteStatusAndAddsLinkedSubtask() {
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "report-uid", summary = "Report"),
            )
        }

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("report-uid")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN).performTouchInput { swipeUp() }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem("report-uid")))
        composeRule.onNodeWithTag(WearDoTestTags.taskItem("report-uid")).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()

        composeRule.onNodeWithText("Active").performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.SLIDER_PERCENT)
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(60f) }

        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        val updated = runBlocking { host.container.taskRepository.getTask("report-uid")!! }
        assertThat(updated.status).isEqualTo(TaskStatus.IN_PROCESS)
        assertThat(updated.percentComplete).isEqualTo(60)

        composeRule.onNodeWithTag(WearDoTestTags.taskItem("report-uid")).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.BTN_ADD_SUBTASK).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.BTN_ADD_SUBTASK).performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("Draft intro")
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()

        composeRule.waitUntil(5_000) {
            runBlocking { host.container.taskRepository.observeSubtasks("report-uid").first().isNotEmpty() }
        }
        val subtasks = runBlocking { host.container.taskRepository.observeSubtasks("report-uid").first() }
        assertThat(subtasks.map { it.summary }).containsExactly("Draft intro")
    }

    @Test
    fun t1_f8_04_quickFilterSegmentsToggleSelectionAndFilterCounts() {
        val zoneId = ZoneId.systemDefault()
        val todayDate = LocalDate.now(zoneId)
        val fixedNow = todayDate.atTime(10, 0).atZone(zoneId).toInstant()
        host.nowInstant = fixedNow
        runBlocking {
            host.container.settingsRepository.updateAppSettings { it.copy(showCompletedTasks = true) }
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "today-1", summary = "Due Today Task")
                    .copy(priority = 5, due = fixedNow.plus(1, ChronoUnit.HOURS)),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "high-1", summary = "Urgent Future Task")
                    .copy(priority = 1, due = fixedNow.plus(3, ChronoUnit.DAYS)),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.completedTask(uid = "done-1", summary = "Completed Task"),
            )
        }

        composeRule.setContent {
            WearDoCompanionApp(
                container = host.container,
                autoCheckWatchInstallOnStart = false,
                nowProvider = { host.nowInstant },
            )
        }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("today-1")).fetchSemanticsNodes().isNotEmpty()
        }

        // All -> 3
        composeRule.onNodeWithTag(WearDoTestTags.FILTER_ALL).assertIsOn()
        assertTaskPresentAfterScroll("today-1")
        assertTaskPresentAfterScroll("high-1")
        assertTaskPresentAfterScroll("done-1")

        // Open -> 2
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN).performScrollToNode(hasTestTag(WearDoTestTags.FILTER_OPEN))
        composeRule.onNodeWithTag(WearDoTestTags.FILTER_OPEN).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag(WearDoTestTags.FILTER_OPEN) and isOn()).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("done-1")).fetchSemanticsNodes().isEmpty()
        }
        assertTaskPresentAfterScroll("today-1")
        assertTaskPresentAfterScroll("high-1")
        assertThat(composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("done-1")).fetchSemanticsNodes()).isEmpty()

        // Today -> 1
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN).performScrollToNode(hasTestTag(WearDoTestTags.FILTER_TODAY))
        composeRule.onNodeWithTag(WearDoTestTags.FILTER_TODAY).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag(WearDoTestTags.FILTER_TODAY) and isOn()).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("high-1")).fetchSemanticsNodes().isEmpty()
        }
        assertTaskPresentAfterScroll("today-1")
        assertThat(composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("high-1")).fetchSemanticsNodes()).isEmpty()

        // High -> 1
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN).performScrollToNode(hasTestTag(WearDoTestTags.FILTER_HIGH))
        composeRule.onNodeWithTag(WearDoTestTags.FILTER_HIGH).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag(WearDoTestTags.FILTER_HIGH) and isOn()).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("today-1")).fetchSemanticsNodes().isEmpty()
        }
        assertTaskPresentAfterScroll("high-1")
        assertThat(composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("today-1")).fetchSemanticsNodes()).isEmpty()
    }

    @Test
    fun t1_f8_05_togglesCompletionOnListAndDeletesTaskFromEditor() {
        runBlocking {
            host.container.settingsRepository.updateAppSettings { it.copy(showCompletedTasks = true) }
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "milk-1", summary = "Buy Milk"),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "note-1", summary = "Old Note"),
            )
        }

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.taskCheckbox("milk-1")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN).performTouchInput { swipeUp() }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem("milk-1")))
        composeRule.onNodeWithTag(WearDoTestTags.taskCheckbox("milk-1")).performClick()
        composeRule.waitUntil(5_000) {
            runBlocking { host.container.taskRepository.getTask("milk-1")?.status == TaskStatus.COMPLETED }
        }

        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN).performTouchInput { swipeUp() }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem("note-1")))
        composeRule.onNodeWithTag(WearDoTestTags.taskItem("note-1")).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.BTN_DELETE_TASK).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.BTN_DELETE_TASK).performScrollTo().performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitUntil(5_000) {
            runBlocking { host.container.taskRepository.getTask("note-1") == null }
        }
        composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("note-1")).fetchSemanticsNodes().let {
            assertThat(it).isEmpty()
        }
    }

    @Test
    fun t1_f8_06_pullToRefreshSyncsRemoteTaskFromMockWebServer() {
        server.configureStandardNextcloudCollections()
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = server.url(collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(
                uid = "remote-pull-1",
                collectionId = collectionUrl,
                summary = "Server Synced Task",
            ),
        )
        runBlocking {
            host.container.settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.wellKnownUrl(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(collectionUrl),
                )
            }
        }

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH)
            .performTouchInput { swipeDown() }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Server Synced Task").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Server Synced Task").assertIsDisplayed()
    }

    @Test
    fun t2_f8_01_emptyRepositoryShowsExpressiveEmptyStateWithReachableCreateAction() {
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_EMPTY).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).assertIsDisplayed()
        composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_LOADING).fetchSemanticsNodes().let {
            assertThat(it).isEmpty()
        }
    }

    @Test
    fun t2_f8_02_longRtlEmojiSummaryAndTwentyCategoriesPersistWithoutOverflow() {
        val longSummary = ("🚀 مهم جداً — " + "LongTaskSegment_".repeat(32)).take(512)
        assertThat(longSummary.length).isEqualTo(512)
        val twentyCategories = (1..20).map { "Cat$it" }

        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "rtl-long-1",
                    uid = "rtl-long-1",
                    collectionId = "local",
                    summary = longSummary,
                    categories = twentyCategories,
                ),
            )
        }

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.waitUntil(5_000) {
            runBlocking { host.container.taskRepository.getTask("rtl-long-1") != null }
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem("rtl-long-1")))
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(
                WearDoTestTags.taskTitle("rtl-long-1"),
                useUnmergedTree = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        val rootBounds = composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_SCREEN).getUnclippedBoundsInRoot()
        val titleBounds = composeRule.onNodeWithTag(
            WearDoTestTags.taskTitle("rtl-long-1"),
            useUnmergedTree = true,
        ).getUnclippedBoundsInRoot()
        assertThat(titleBounds.right).isAtMost(rootBounds.right + 1.dp)

        val stored = runBlocking { host.container.taskRepository.getTask("rtl-long-1")!! }
        assertThat(stored.summary).hasLength(512)
        assertThat(stored.categories).hasSize(20)
    }

    @Test
    fun t2_f8_03_blankSummaryBlockedWithValidationErrorAndZeroTasksInserted() {
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("   ")
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()

        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_ERROR_BANNER).assertIsDisplayed()
        val all = runBlocking { host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first() }
        assertThat(all).isEmpty()
    }

    @Test
    fun t2_f8_04_startAfterDueBlockedWithDateRangeValidationWarning() {
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("Inverted Dates")

        // Pick Start = Dec 10, 2026
        composeRule.onNodeWithTag(WearDoTestTags.BTN_PICK_START_DATE).performScrollTo().performClick()
        selectDateInMaterialDatePicker("12102026")
        composeRule.onNodeWithText("Confirm").performClick()

        // Pick Due = Dec 05, 2026
        composeRule.onNodeWithTag(WearDoTestTags.BTN_PICK_DUE_DATE).performScrollTo().performClick()
        selectDateInMaterialDatePicker("12052026")
        composeRule.onNodeWithText("Confirm").performClick()

        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_ERROR_BANNER).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_ERROR_BANNER).assertIsDisplayed()
        val all = runBlocking { host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first() }
        assertThat(all).isEmpty()
    }

    @Test
    @Config(sdk = [37], qualifiers = "w320dp-h640dp", fontScale = 1.5f)
    fun t2_f8_05_narrow320dpLargeFontHasReachableButtonsAndZeroButtonOverlap() {
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        val interactiveTags = listOf(
            WearDoTestTags.FAB_CREATE_TASK,
            WearDoTestTags.FILTER_ALL,
            WearDoTestTags.FILTER_OPEN,
            WearDoTestTags.FILTER_TODAY,
            WearDoTestTags.FILTER_HIGH,
            WearDoTestTags.SEARCH_BAR,
            WearDoTestTags.BTN_OPEN_SETUP,
            WearDoTestTags.BTN_OPEN_SETTINGS,
        )
        for (tag in interactiveTags) {
            val touchRect = composeRule.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().touchBoundsInRoot
            val heightDp = (touchRect.height / composeRule.density.density).dp
            assertWithMessage("$tag touch height").that(heightDp).isAtLeast(48.dp)
        }

        val boundsByTag = interactiveTags.associateWith { tag ->
            composeRule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        }

        val filterRects = listOf(
            WearDoTestTags.FILTER_ALL,
            WearDoTestTags.FILTER_OPEN,
            WearDoTestTags.FILTER_TODAY,
            WearDoTestTags.FILTER_HIGH,
        ).map { boundsByTag.getValue(it) }
        for (i in 0 until filterRects.lastIndex) {
            assertThat(filterRects[i].right).isAtMost(filterRects[i + 1].left + 1.dp)
        }
    }

    @Test
    fun t2_f8_06_pullToRefreshWith401ErrorStopsSpinnerShowsSnackbarAndPreservesLocalTasks() {
        server.configureStandardNextcloudCollections()
        val collectionUrl = server.url("/dav/calendars/alice/tasks-only/")
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "keep-me", summary = "Preserved Local Task"),
            )
            host.container.settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.wellKnownUrl(),
                    username = "alice",
                    password = "wrong-password",
                    selectedCollectionUrls = listOf(collectionUrl),
                )
            }
        }

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH)
            .performTouchInput { swipeDown() }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("401", substring = true).fetchSemanticsNodes().isNotEmpty() ||
                composeRule.onAllNodesWithText("Authentication", substring = true, ignoreCase = true)
                    .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_LOADING).fetchSemanticsNodes().let {
            assertThat(it).isEmpty()
        }
        val localTasks = runBlocking { host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first() }
        assertThat(localTasks.map { it.uid }).containsExactly("keep-me")
    }

    @Test
    fun t3_15_syncPullToRefreshUpdatesComposeListAndHandles401Failure() {
        server.configureStandardNextcloudCollections()
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = server.url(collectionPath)
        server.seedTask(
            collectionPath = collectionPath,
            task = VTodoFixtureFactory.minimalTask(uid = "t3-15-remote", collectionId = collectionUrl, summary = "Remote T3-15"),
        )
        runBlocking {
            host.container.settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.wellKnownUrl(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(collectionUrl),
                )
            }
        }

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH).performTouchInput { swipeDown() }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Remote T3-15").fetchSemanticsNodes().isNotEmpty()
        }

        // Subsequent 401 failure surfaces non-blocking Snackbar and keeps synced list intact
        runBlocking {
            host.container.settingsRepository.updateSyncConfig { it.copy(password = "bad") }
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH).performTouchInput { swipeDown() }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("401", substring = true).fetchSemanticsNodes().isNotEmpty() ||
                composeRule.onAllNodesWithText("Authentication", substring = true, ignoreCase = true)
                    .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Remote T3-15").assertIsDisplayed()
    }

    @Test
    fun r3_phoneMutationCalDavFailures_surfaceFullMultiLineSnackbarWithoutTruncation() {
        server.configureStandardNextcloudCollections()
        val collectionUrl = server.url("/dav/calendars/alice/tasks-only/")
        val longDetail =
            "SabreDAV VObject validation rejected property on line 14 — " +
                "invalid DTSTART timezone parameter in VTODO component; verify server calendar configuration " +
                "and collection ACL permissions before retrying."
        runBlocking {
            host.container.settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.wellKnownUrl(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(collectionUrl),
                )
            }
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(
                    uid = "phone-err-1",
                    collectionId = collectionUrl,
                    summary = "Toggle Fail Task",
                ),
            )
        }

        // 1. Toggle completion hits HTTP 500 XML error -> full multi-line Snackbar without truncation
        server.enqueueStatus(
            code = 500,
            body = """
                <?xml version="1.0" encoding="utf-8"?>
                <d:error xmlns:d="DAV:" xmlns:s="http://sabredav.org/ns">
                  <s:message>$longDetail</s:message>
                </d:error>
            """.trimIndent(),
            methodFilter = "PUT",
        )

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.taskCheckbox("phone-err-1")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem("phone-err-1")))
        composeRule.onNodeWithTag(WearDoTestTags.taskCheckbox("phone-err-1")).performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(longDetail, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        val snackbarNode = composeRule.onNodeWithText(longDetail, substring = true).assertIsDisplayed()
        val textLayouts = mutableListOf<TextLayoutResult>()
        snackbarNode.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(textLayouts)
        assertThat(textLayouts).isNotEmpty()
        val layout = textLayouts.first()
        assertThat(layout.layoutInput.maxLines).isEqualTo(Int.MAX_VALUE)
        assertThat(layout.layoutInput.softWrap).isTrue()
        assertThat(layout.layoutInput.overflow).isEqualTo(TextOverflow.Clip)
        assertThat(layout.didOverflowHeight).isFalse()
        assertThat(layout.multiParagraph.didExceedMaxLines).isFalse()

        composeRule.onAllNodes(hasContentDescription("Dismiss")).onFirst().performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(longDetail, substring = true).fetchSemanticsNodes().isEmpty()
        }

        // 2. Editor save hits HTTP 400 with short "ro" body -> navigates back offline-first and shows full error Snackbar
        server.enqueueStatus(code = 400, body = "ro", methodFilter = "PUT")
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("Save Fail Task")
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("PUT failed with HTTP 400: ro", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("PUT failed with HTTP 400: ro", substring = true).assertIsDisplayed()
    }

    private fun assertTaskPresentAfterScroll(id: String) {
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem(id)))
        composeRule.onNodeWithTag(WearDoTestTags.taskItem(id)).assertIsDisplayed()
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
}
