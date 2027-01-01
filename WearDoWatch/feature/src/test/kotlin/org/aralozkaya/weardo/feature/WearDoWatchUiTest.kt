package org.aralozkaya.weardo.feature

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w227dp-h227dp-round")
class WearDoWatchUiTest {

    private val composeRule = createComposeRule()
    private val tempFolder = TemporaryFolder()
    private lateinit var context: Context
    private lateinit var container: TestWearDoWatchContainer
    private val extraCloseables = mutableListOf<TestWearDoWatchContainer>()

    private val containerCleanupRule = object : TestWatcher() {
        override fun finished(description: Description) {
            val closeables = extraCloseables.toList()
            extraCloseables.clear()
            closeables.forEach { it.close() }
            if (::container.isInitialized) {
                container.close()
            }
        }
    }

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(tempFolder)
        .around(containerCleanupRule)
        .around(composeRule)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        container = TestWearDoWatchContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
        )
    }

    @Test
    fun emptyState_createTask_detailOmitsNulls_subtaskToggle_andBlankSummaryBlocked() {
        composeRule.setContent {
            WearDoWatchApp(container = container)
        }

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EMPTY_STATE))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EMPTY_STATE).assertIsDisplayed()

        // Open Editor via scroll-revealed EdgeButton
        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        // Attempt save with blank summary -> blocked with validation error, 0 tasks saved
        scrollToRevealSaveButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_EDITOR_VALIDATION_ERROR).fetchSemanticsNodes().isNotEmpty()
        }
        assertThat(runBlocking { container.taskRepository.observeTasks().first() }).isEmpty()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ERROR_DIALOG).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ERROR_DIALOG_OK).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_ERROR_DIALOG).fetchSemanticsNodes().isEmpty()
        }

        // Enter summary and save
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).performTextInput("Walk Dog")
        scrollToRevealSaveButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        val saved = runBlocking { container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first() }
        assertThat(saved.map { it.summary }).containsExactly("Walk Dog")
        val taskId = saved.single().id

        // Open detail and verify zero "null" literals
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard(taskId)))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard(taskId)).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Walk Dog").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithText("null").assertCountEquals(0)

        // Add subtask and verify toggle in Detail
        runBlocking {
            container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "sub-1",
                    uid = "uid-sub-1",
                    collectionId = "local",
                    summary = "Leash up",
                    parentUid = saved.single().uid,
                ),
            )
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking {
                container.taskRepository.observeSubtasks(saved.single().uid).first().isNotEmpty()
            }
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.detailSubtaskRow("sub-1")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.detailSubtaskRow("sub-1")).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking { container.taskRepository.getTask("sub-1")?.status == TaskStatus.COMPLETED }
        }
    }

    @Test
    @Config(qualifiers = "w192dp-h192dp-round", fontScale = 1.3f)
    fun smallRoundDisplay_withFontScale130_hasNoClippingAndAtLeast48dpTargets() {
        runBlocking {
            repeat(5) { idx ->
                container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "sm-$idx",
                        uid = "uid-sm-$idx",
                        collectionId = "local",
                        summary = "Long task summary number $idx that should wrap or ellipsize cleanly without horizontal overflow on small watch displays",
                        priority = (idx % 3) + 1,
                    ),
                )
            }
        }

        composeRule.setContent {
            WearDoWatchApp(container = container)
        }

        val rootBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_APP_ROOT).getBoundsInRoot()

        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("sm-0")))
        val cardBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("sm-0")).getBoundsInRoot()
        assertThat(cardBounds.right.value).isAtMost(rootBounds.right.value + 1f)
        assertThat((cardBounds.bottom - cardBounds.top).value).isAtLeast(48f)

        scrollToRevealAddButton()
        val settingsBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON).getBoundsInRoot()
        assertThat((settingsBounds.bottom - settingsBounds.top).value).isAtLeast(48f)
        assertThat(settingsBounds.right.value).isAtMost(rootBounds.right.value + 1f)

        val addButtonBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).getBoundsInRoot()
        assertThat((addButtonBounds.bottom - addButtonBounds.top).value).isAtLeast(48f)
    }

    @Test
    fun twentyItemsScrollToEnd_edgeButtonDoesNotOverlapLastItem_andSwipePartialDoesNotMutate() {
        runBlocking {
            repeat(20) { idx ->
                container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "item-$idx",
                        uid = "uid-item-$idx",
                        collectionId = "local",
                        summary = "Task $idx",
                    ),
                )
            }
        }

        composeRule.setContent {
            WearDoWatchApp(container = container)
        }

        // Partial swipe left (< threshold) on item-0 must NOT complete it
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("item-0")))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("item-0")).performTouchInput {
            swipeLeft(startX = centerX, endX = centerX - 24f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        assertThat(runBlocking { container.taskRepository.getTask("item-0")?.status }).isEqualTo(TaskStatus.NEEDS_ACTION)

        // Scroll to bottom (Settings button) and nudge up slightly so ScreenScaffold reveals EdgeButton without overlapping
        scrollToRevealAddButton()

        val lastItemBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON).getBoundsInRoot()
        val edgeButtonBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).getBoundsInRoot()
        assertThat((edgeButtonBounds.bottom - edgeButtonBounds.top).value).isAtLeast(48f)
        assertThat(lastItemBounds.bottom.value).isAtMost(edgeButtonBounds.top.value + 2f)
    }

    @Test
    fun rotaryScroll_filterToggle_andPullToRefreshWithMockWebServer() {
        val server = MockWebServer()
        server.start()
        try {
            val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
            runBlocking {
                container.settingsRepository.updateSyncConfig {
                    SyncConfig(
                        mode = SyncMode.DIRECT_CALDAV,
                        serverUrl = server.url("/.well-known/caldav").toString(),
                        username = "alice",
                        password = "secret",
                        selectedCollectionUrls = listOf(collectionUrl),
                    )
                }
                val seeded = (0 until 10).map { i ->
                    TodoTask(
                        id = "open-$i",
                        uid = "uo-$i",
                        collectionId = collectionUrl,
                        summary = "Open $i",
                        syncState = SyncState.SYNCED,
                    )
                } + (0 until 5).map { i ->
                    TodoTask(
                        id = "done-$i",
                        uid = "ud-$i",
                        collectionId = collectionUrl,
                        summary = "Done $i",
                        status = TaskStatus.COMPLETED,
                        completedAt = Instant.now(),
                        syncState = SyncState.SYNCED,
                    )
                }
                container.taskRepository.applyRemoteSyncResult(
                    collectionId = collectionUrl,
                    remoteTasks = seeded,
                    deleteMissingSyncedTasks = false,
                )
            }

            composeRule.setContent {
                WearDoWatchApp(container = container)
            }

            // Rotary scroll
            composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).performRotaryScrollInput {
                rotateToScrollVertically(200f)
            }
            composeRule.waitForIdle()

            // Default filter is Open -> completed tasks hidden initially
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithTag(WearDoWatchTestTags.taskCard("done-0")).fetchSemanticsNodes().isEmpty()
            }

            // Open filter screen -> select All filter -> shows completed tasks
            composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
                .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON))
            composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON).performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_FILTER_SCREEN).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_ALL).performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
                .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("done-0")))
            composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("done-0")).assertIsDisplayed()

            // Open filter screen -> select Open filter -> hides completed tasks again
            composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
                .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON))
            composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON).performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_FILTER_SCREEN).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_FILTER_OPEN).performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                    composeRule.onAllNodesWithTag(WearDoWatchTestTags.taskCard("done-0")).fetchSemanticsNodes().isEmpty()
            }

            // Back to top and pull-to-refresh
            server.enqueue(
                MockResponse.Builder()
                    .code(207)
                    .body(
                        """<?xml version="1.0" encoding="utf-8" ?>
<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
  <D:response>
    <D:href>/dav/calendars/alice/tasks/refreshed.ics</D:href>
    <D:propstat>
      <D:prop>
        <D:getetag>"r1"</D:getetag>
        <C:calendar-data>BEGIN:VCALENDAR
VERSION:2.0
PRODID:-//Test//EN
BEGIN:VTODO
UID:uid-watch-refreshed
DTSTAMP:20261203T100000Z
SUMMARY:Watch Refreshed
STATUS:NEEDS-ACTION
END:VTODO
END:VCALENDAR</C:calendar-data>
      </D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
</D:multistatus>""",
                    )
                    .build(),
            )
            composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
                .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON))
            composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_PULL_TO_REFRESH).performTouchInput {
                swipeDown()
            }
            composeRule.waitUntil(timeoutMillis = 5_000) {
                runBlocking {
                    container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                        .any { it.summary == "Watch Refreshed" }
                }
            }
            val all = runBlocking { container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first() }
            assertThat(all.map { it.summary }).contains("Watch Refreshed")
        } finally {
            server.close()
        }
    }

    @Test
    fun taskEditor_recurrencePicker_save_andSettingsUi_persistChanges() {
        composeRule.setContent {
            WearDoWatchApp(container = container)
        }

        // Open editor via scroll-revealed EdgeButton
        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).assertIsDisplayed()

        // Enter summary and open Recurrence Picker (scroll to next item so EdgeButton isn't over it)
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).performTextInput("Picker Task")
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_CATEGORIES_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_RECURRENCE_BUTTON).performClick()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_RECURRENCE_PICKER).assertIsDisplayed()
        composeRule.onNodeWithText("Apply").performClick()

        scrollToRevealSaveButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking {
                container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                    .any { it.summary == "Picker Task" }
            }
        }
        assertThat(
            runBlocking {
                container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().map { it.summary }
            },
        ).contains("Picker Task")

        // Wait for LaunchedEffect(savedSuccessfully) -> popBackStack() back to Task List
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON).performClick()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTING_COMPACT_CARDS).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking { container.settingsRepository.getAppSettings().compactWatchCards }
        }
        assertThat(runBlocking { container.settingsRepository.getAppSettings().compactWatchCards }).isTrue()
    }

    @Test
    fun taskEditor_datePicker_displaysCleanly() {
        composeRule.setContent {
            WearDoWatchApp(container = container)
        }
        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_DUE_DATE))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_DUE_DATE).performClick()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DATE_PICKER).assertIsDisplayed()
    }

    @Test
    fun taskEditor_subPickers_backPressDismissesOnlyPickerAndPreservesDraft() {
        lateinit var backDispatcher: OnBackPressedDispatcher
        composeRule.setContent {
            backDispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            WearDoWatchApp(container = container)
        }

        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT)
            .performTextInput("Unsaved Draft")

        // 1. START_DATE
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_START_DATE))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_START_DATE).performClick()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DATE_PICKER).assertIsDisplayed()
        composeRule.runOnUiThread { backDispatcher.onBackPressed() }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN)
                .fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_DATE_PICKER)
                    .fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("Unsaved Draft").assertIsDisplayed()

        // 2. DUE_DATE
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_DUE_DATE))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_DUE_DATE).performClick()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DATE_PICKER).assertIsDisplayed()
        composeRule.runOnUiThread { backDispatcher.onBackPressed() }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN)
                .fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_DATE_PICKER)
                    .fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("Unsaved Draft").assertIsDisplayed()

        // 3. DUE_DATE -> confirm advances to DUE_TIME -> back dismisses picker and preserves draft
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_DUE_DATE))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_PICK_DUE_DATE).performClick()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DATE_PICKER).assertIsDisplayed()
        repeat(4) {
            if (composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_DATE_PICKER).fetchSemanticsNodes().isEmpty()) {
                return@repeat
            }
            val confirmNodes = composeRule.onAllNodes(
                hasClickAction() and hasContentDescription("Confirm", substring = true, ignoreCase = true),
            ).fetchSemanticsNodes()
            if (confirmNodes.isNotEmpty()) {
                composeRule.onAllNodes(
                    hasClickAction() and hasContentDescription("Confirm", substring = true, ignoreCase = true),
                ).onFirst().performClick()
                composeRule.waitForIdle()
            } else {
                val nextNodes = composeRule.onAllNodes(
                    hasClickAction() and hasContentDescription("Next", substring = true, ignoreCase = true),
                ).fetchSemanticsNodes()
                if (nextNodes.isNotEmpty()) {
                    composeRule.onAllNodes(
                        hasClickAction() and hasContentDescription("Next", substring = true, ignoreCase = true),
                    ).onFirst().performClick()
                    composeRule.waitForIdle()
                }
            }
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TIME_PICKER).assertIsDisplayed()
        composeRule.runOnUiThread { backDispatcher.onBackPressed() }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN)
                .fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TIME_PICKER)
                    .fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("Unsaved Draft").assertIsDisplayed()

        // 4. RECURRENCE
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_RECURRENCE_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_RECURRENCE_BUTTON).performClick()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_RECURRENCE_PICKER).assertIsDisplayed()
        composeRule.runOnUiThread { backDispatcher.onBackPressed() }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN)
                .fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_RECURRENCE_PICKER)
                    .fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("Unsaved Draft").assertIsDisplayed()

        // 5. Final Back with activePicker == NONE pops the editor back to task list
        composeRule.runOnUiThread { backDispatcher.onBackPressed() }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).assertIsDisplayed()
    }

    @Test
    fun notificationPermissionCard_shownWhenDenied_andClearedOnGrantPlusResume() {
        val app = context.applicationContext as Application
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        var activityRef: ComponentActivity? = null

        composeRule.setContent {
            activityRef = LocalContext.current as? ComponentActivity
            WearDoWatchApp(container = container)
        }

        // Navigate to bottom full-width Settings button and verify both top guidance and permission card are visible
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON))
        composeRule.onNodeWithText("Settings").assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_SETTINGS_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTING_NOTIFICATION_PERMISSION))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTING_NOTIFICATION_PERMISSION).assertIsDisplayed()

        // Grant permission and simulate ON_RESUME -> card disappears reactively
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        composeRule.runOnUiThread {
            val registry = activityRef?.lifecycle as? LifecycleRegistry
            registry?.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            registry?.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_SETTING_NOTIFICATION_PERMISSION)
                .fetchSemanticsNodes().isEmpty()
        }
    }

    @Test
    fun upwardScrollFromBottom_doesNotTriggerSpuriousPullToRefresh_whileTopPullTriggersSync() {
        val recordingCoordinator = RecordingSyncCoordinator()
        val recordingContainer = TestWearDoWatchContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            customSyncCoordinator = recordingCoordinator,
        ).also { extraCloseables += it }

        runBlocking {
            recordingContainer.settingsRepository.updateSyncConfig {
                SyncConfig(mode = SyncMode.COMPANION_RELAY)
            }
            repeat(12) { idx ->
                recordingContainer.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "u-$idx",
                        uid = "uid-u-$idx",
                        collectionId = "local",
                        summary = "Watch Item $idx",
                    ),
                )
            }
        }

        composeRule.setContent {
            WearDoWatchApp(container = recordingContainer)
        }

        // Scroll down to bottom item (canScrollBackward == true)
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("u-11")))

        // Upward scroll (finger moves downward while mid-list) must NOT trigger pull-to-refresh
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_PULL_TO_REFRESH).performTouchInput {
            swipeDown()
        }
        composeRule.waitForIdle()
        assertThat(recordingCoordinator.syncTriggers).isEmpty()

        // Scroll back to top of list and perform pull-to-refresh -> triggers MANUAL_PULL_TO_REFRESH
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_FILTER_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_PULL_TO_REFRESH).performTouchInput {
            swipeDown()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            recordingCoordinator.syncTriggers.isNotEmpty() &&
                recordingContainer.syncStatusTracker.status.value.lastSyncedAt != null
        }
        composeRule.waitForIdle()
        assertThat(recordingCoordinator.syncTriggers).containsExactly(
            org.aralozkaya.weardo.shared.sync.SyncTrigger.MANUAL_PULL_TO_REFRESH,
        )
    }

    @Test
    fun taskEditor_scrollingThroughNotesAndPriority_hasNoVerticalOverlap() {
        composeRule.setContent {
            WearDoWatchApp(container = container)
        }
        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_DESCRIPTION_INPUT))
        composeRule.waitForIdle()
        val notesNodes = composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_EDITOR_DESCRIPTION_INPUT)
            .fetchSemanticsNodes()
        assertThat(notesNodes).isNotEmpty()
        val notesBottom = notesNodes.first().boundsInRoot.bottom

        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_PRIORITY_SLIDER))
        composeRule.waitForIdle()

        val priorityLabelNode = composeRule.onNodeWithText("Priority: 0").fetchSemanticsNode()
        val priorityLabelTop = priorityLabelNode.boundsInRoot.top
        val notesNodesAfter = composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_EDITOR_DESCRIPTION_INPUT)
            .fetchSemanticsNodes()
        if (notesNodesAfter.isNotEmpty()) {
            assertThat(priorityLabelTop).isAtLeast(notesNodesAfter.first().boundsInRoot.bottom - 1f)
        } else {
            assertThat(notesBottom).isAtMost(priorityLabelNode.boundsInRoot.bottom)
        }
        val priorityLabelBottom = priorityLabelNode.boundsInRoot.bottom
        val sliderTop = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_PRIORITY_SLIDER)
            .fetchSemanticsNode().boundsInRoot.top
        assertThat(sliderTop).isAtLeast(priorityLabelBottom - 1f)
    }

    @Test
    fun taskEditor_statusAndCategoriesSubScreens_persistChanges() {
        composeRule.setContent {
            WearDoWatchApp(container = container)
        }
        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).performTextInput("SubScreen Task")

        // Select status via radio sub-screen
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_STATUS_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_STATUS_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUBSCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.watchOption("status_in_process")).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        // Add category via dedicated sub-screen
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_CATEGORIES_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_CATEGORIES_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_EDITOR_CATEGORY_INPUT).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_CATEGORY_INPUT).performTextInput("Errands")
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_ADD_CATEGORY).performClick()
        composeRule.onNode(hasScrollToNodeAction()).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.onNodeWithText("Done").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        scrollToRevealSaveButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking {
                container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                    .any { it.summary == "SubScreen Task" }
            }
        }
        val saved = runBlocking {
            container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                .single { it.summary == "SubScreen Task" }
        }
        assertThat(saved.status).isEqualTo(TaskStatus.IN_PROCESS)
        assertThat(saved.categories).containsExactly("Errands")
    }

    @Test
    fun taskDetail_tapSummaryOpensEditor_addSubtaskPrefillsParent_andEdgeButtonCompletes() {
        runBlocking {
            container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "det-1",
                    uid = "uid-det-1",
                    collectionId = "local",
                    summary = "Detail Parent",
                ),
            )
        }
        lateinit var backDispatcher: OnBackPressedDispatcher
        composeRule.setContent {
            backDispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            WearDoWatchApp(container = container)
        }

        // Open detail
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("det-1")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("det-1")).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_DETAIL_EDIT_BUTTON).fetchSemanticsNodes().isNotEmpty()
        }

        // 1. Tapping task summary card opens Edit screen
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DETAIL_EDIT_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.runOnUiThread { backDispatcher.onBackPressed() }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        // 2. Full-row Add subtask opens editor with parent pre-filled
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_DETAIL_ADD_SUBTASK_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DETAIL_ADD_SUBTASK_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).performTextInput("Child Sub")
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_PARENT_BUTTON))
        composeRule.onNodeWithText("Parent: Detail Parent").assertIsDisplayed()
        scrollToRevealSaveButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        val child = runBlocking {
            container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                .single { it.summary == "Child Sub" }
        }
        assertThat(child.parentUid).isEqualTo("uid-det-1")

        // 3. Bottom EdgeButton toggles completion
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_DETAIL_DELETE_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_LIST).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DETAIL_TOGGLE_COMPLETE).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking { container.taskRepository.getTask("det-1")?.status == TaskStatus.COMPLETED }
        }
    }

    @Test
    fun watchSettings_autoSyncToggle_disablesAndReenablesPeriodSlider() {
        composeRule.setContent {
            WearDoWatchApp(container = container)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_SETTINGS_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }

        // Scroll to Auto sync toggle and verify period slider is enabled by default without duplicate subtext
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTING_PERIODIC_SYNC_TOGGLE))
        composeRule.onNodeWithText("Every 30 min").assertDoesNotExist()
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTING_INTERVAL_SLIDER))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTING_INTERVAL_SLIDER).assertIsEnabled()
        composeRule.onNodeWithText("Sync every 30 min").assertIsDisplayed()

        // Turn Auto sync OFF -> slider disables & periodicSyncEnabled persists false
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTING_PERIODIC_SYNC_TOGGLE))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTING_PERIODIC_SYNC_TOGGLE).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking { !container.settingsRepository.getSyncConfig().periodicSyncEnabled }
        }
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTING_INTERVAL_SLIDER))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTING_INTERVAL_SLIDER).assertIsNotEnabled()

        // Turn Auto sync back ON -> slider re-enables & periodicSyncEnabled persists true
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTING_PERIODIC_SYNC_TOGGLE))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTING_PERIODIC_SYNC_TOGGLE).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking { container.settingsRepository.getSyncConfig().periodicSyncEnabled }
        }
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTING_INTERVAL_SLIDER))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTING_INTERVAL_SLIDER).assertIsEnabled()
    }

    @Test
    fun errorDialogs_onListEditorFlowAndDetailScreen_renderFullNormalizedErrorWithoutTruncation() {
        val failingCoordinator = RecordingSyncCoordinator(
            outcome = SyncOutcome.Failure(reason = "ro", retryable = false),
        )
        val failingContainer = TestWearDoWatchContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            customSyncCoordinator = failingCoordinator,
        ).also { extraCloseables += it }

        runBlocking {
            failingContainer.settingsRepository.updateSyncConfig {
                SyncConfig(mode = SyncMode.DIRECT_CALDAV, serverUrl = "https://cal.example.com/dav")
            }
            failingContainer.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "err-ui-1",
                    uid = "uid-err-ui-1",
                    collectionId = "local",
                    summary = "Watch Sync Failure Target",
                ),
            )
        }

        composeRule.setContent {
            WearDoWatchApp(container = failingContainer)
        }

        // 1. Open Editor, save task -> navigates back offline-first and List immediately displays full normalized error
        scrollToRevealAddButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).performTextInput("Saved Before Sync Error")
        scrollToRevealSaveButton()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN)
                .fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_ERROR_DIALOG)
                    .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Sync failed. (ro)").assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ERROR_DIALOG_OK).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_ERROR_DIALOG).fetchSemanticsNodes().isEmpty()
        }

        // 2. Open Detail and toggle complete -> Detail screen shows modal error AlertDialog with full message
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("err-ui-1")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("err-ui-1")).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_DETAIL_DELETE_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_LIST).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DETAIL_TOGGLE_COMPLETE).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_DETAIL_ERROR_TEXT)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Sync failed. (ro)").assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ERROR_DIALOG_OK).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_ERROR_DIALOG).fetchSemanticsNodes().isEmpty()
        }
    }

    @Test
    fun watchTheme_lightModeDiffersFromDarkMode() {
        var lightBg: androidx.compose.ui.graphics.Color? = null
        var darkBg: androidx.compose.ui.graphics.Color? = null
        composeRule.setContent {
            org.aralozkaya.weardo.feature.ui.theme.WearDoWatchTheme(
                themeMode = org.aralozkaya.weardo.shared.model.ThemeMode.LIGHT,
                useDynamicColor = false,
            ) {
                lightBg = androidx.wear.compose.material3.MaterialTheme.colorScheme.background
            }
            org.aralozkaya.weardo.feature.ui.theme.WearDoWatchTheme(
                themeMode = org.aralozkaya.weardo.shared.model.ThemeMode.DARK,
                useDynamicColor = false,
            ) {
                darkBg = androidx.wear.compose.material3.MaterialTheme.colorScheme.background
            }
        }
        composeRule.waitForIdle()
        assertThat(lightBg).isNotNull()
        assertThat(darkBg).isNotNull()
        assertThat(lightBg).isNotEqualTo(darkBg)
    }

    @Test
    fun taskDetail_deleteDialog_exposesStableTags() = runBlocking {
        container.taskRepository.upsertLocalTask(
            TodoTask(id = "del-tag-1", uid = "uid-del-tag-1", collectionId = "local", summary = "Tag Task"),
        )
        composeRule.setContent {
            WearDoWatchApp(container = container)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.taskCard("del-tag-1")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("del-tag-1")).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_DETAIL_DELETE_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DETAIL_DELETE_BUTTON).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_DETAIL_DELETE_DIALOG).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DETAIL_CANCEL_DELETE).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_DETAIL_CANCEL_DELETE).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_DETAIL_DELETE_DIALOG).fetchSemanticsNodes().isEmpty()
        }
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
}
