package org.aralozkaya.weardo.e2e.crossapp.tests

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.crossapp.harness.CrossAppTestHarness
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.ContentResolverDmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.DmfsTasksContract
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.e2e.mobile.CompanionActivityHost
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `T4-03`: Watch-Install Onboarding & Companion DAVx⁵ (`org.dmfs.tasks`) Relay Workflow.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class T4_03WatchInstallAndDavx5RelayTest {

    @get:Rule
    val harness = CrossAppTestHarness()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private suspend fun setUpDavx5Relay() {
        harness.dataLayer.addNode("phone", "Phone", watchAppInstalled = true)
        harness.enableDataLayerRelayBridge()
        harness.dmfsProvider.seedTaskList(name = "Tasks")
        harness.phoneContainer.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.DAVX5_PROVIDER, relayFallbackEnabled = true)
        }
        harness.watchContainer.settingsRepository.updateSyncConfig { SyncConfig(mode = SyncMode.COMPANION_RELAY) }
    }

    @Test
    fun completedWatchTaskKeepsAbsoluteReminderThroughRelayAndPassivePull(): Unit = runBlocking {
        setUpDavx5Relay()
        val list = harness.dmfsProvider.seedTaskList("Reminders")
        val id = harness.dmfsProvider.seedTask(list, "alarm", "Alarm")
        var trigger = java.time.Instant.parse("2030-01-01T10:00:00Z")
        harness.dmfsProvider.seedAlarm(id, trigger.toEpochMilli())
        val watch = harness.watchContainer
        val phone = harness.phoneContainer
        suspend fun pull() {
            assertThat(watch.syncCoordinator.syncNow(SyncTrigger.COMPANION_RELAY))
                .isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(watch.taskRepository.getPendingOperations()).isEmpty()
            assertThat(watch.taskRepository.getTask("alarm")?.reminders?.single()?.triggerAt).isEqualTo(trigger)
        }
        pull()
        watch.taskRepository.toggleComplete("alarm")
        pull()
        val completed = checkNotNull(watch.taskRepository.getTask("alarm"))
        trigger = trigger.plusSeconds(3600)
        watch.taskRepository.upsertLocalTask(completed.copy(
            reminders = listOf(completed.reminders.single().copy(triggerAt = trigger)),
        ))
        pull()
        assertThat(phone.taskRepository.getTask("alarm")?.reminders?.single()?.triggerAt).isEqualTo(trigger)
        assertThat(harness.dmfsProvider.allAlarms()).isEmpty()
        assertThat(phone.syncCoordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(watch.taskRepository.getTask("alarm")?.reminders?.single()?.triggerAt).isEqualTo(trigger)
        watch.taskRepository.toggleComplete("alarm")
        pull()
        assertThat(harness.dmfsProvider.allAlarms()).hasSize(1)
    }

    @Test
    fun watchCreateAndEditAtDavx5BatchLimit(): Unit = runBlocking {
        setUpDavx5Relay()
        val watch = harness.watchContainer
        val phone = harness.phoneContainer
        val categories = (1..499).map { "tag-$it" }
        val task = TodoTask("large", "large", "local", "Large task", categories = categories)
        suspend fun syncAndCheck(edit: TodoTask) {
            watch.taskRepository.upsertLocalTask(edit)
            assertThat(watch.syncCoordinator.syncNow(SyncTrigger.COMPANION_RELAY))
                .isInstanceOf(SyncOutcome.Success::class.java)
            for (repo in listOf(watch.taskRepository, phone.taskRepository)) {
                assertThat(repo.getPendingOperations()).isEmpty()
                val saved = repo.observeTasks(TaskFilter(includeCompleted = true)).first().single()
                assertThat(saved.categories).containsExactlyElementsIn(edit.categories)
            }
            assertThat(harness.dmfsProvider.allProperties()).hasSize(499)
        }
        syncAndCheck(task)
        val stored = checkNotNull(watch.taskRepository.getTask(task.id))
        syncAndCheck(stored.copy(categories = listOf("replacement") + categories.drop(1)))
    }

    @Test
    fun cancelledWatchCreateDrainsAfterPhoneReceiptAndFullDavx5Response(): Unit = runBlocking {
        setUpDavx5Relay()
        val repo = harness.watchContainer.taskRepository
        repo.ensurePendingDeleteTombstone(TodoTask("cancelled", "uid-cancelled", "local", "Cancelled create"))
        repo.applyRemoteSyncResult("dmfs:999", listOf(TodoTask("old", "old", "dmfs:999", "Withdrawn")))
        assertThat(repo.getPendingOperations()).hasSize(1)
        val outcome = harness.watchContainer.syncCoordinator.syncNow(SyncTrigger.COMPANION_RELAY)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(repo.getTask("cancelled")).isNull()
        assertThat(repo.getPendingOperations()).isEmpty()
        assertThat(repo.getTask("old")).isNull()
    }

    @Test
    fun unassignedWatchCreateWithSameUidInSecondDavx5List_usesCommittedReceiptList(): Unit = runBlocking {
        harness.dataLayer.addNode("phone", "Phone", watchAppInstalled = true)
        harness.enableDataLayerRelayBridge()
        val list1 = harness.dmfsProvider.seedTaskList(name = "First")
        val list2 = harness.dmfsProvider.seedTaskList(name = "Second")
        harness.dmfsProvider.seedTask(listId = list2, uid = "shared-watch-uid", title = "Shared")
        harness.phoneContainer.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.DAVX5_PROVIDER, relayFallbackEnabled = true)
        }
        harness.watchContainer.settingsRepository.updateSyncConfig { SyncConfig(mode = SyncMode.COMPANION_RELAY) }

        val watch = harness.watchContainer
        val local = watch.taskRepository.upsertLocalTask(
            TodoTask(
                id = "watch-shared-local",
                uid = "shared-watch-uid",
                collectionId = "local",
                summary = "Shared",
            ),
        )
        val outcome = watch.syncCoordinator.syncNow(SyncTrigger.COMPANION_RELAY)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(watch.taskRepository.getPendingOperations()).isEmpty()
        val committed = checkNotNull(watch.taskRepository.getTask(local.id))
        assertThat(committed.syncState).isEqualTo(SyncState.SYNCED)
        assertThat(committed.collectionId).isEqualTo(ContentResolverDmfsTasksBridge.collectionIdForList(list1))
    }

    @Test
    fun t4_03_watchInstallOnboardingThenDavx5RelayBidirectionalSync() {
        // 1. Paired watch initially lacks "wear_do_watch_installed"
        harness.dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = false)
        harness.enableDataLayerRelayBridge()

        harness.renderPhoneUi(composeRule) {
            CompanionActivityHost(harness.phoneContainer)
        }
        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETTINGS).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_CHECK_WATCH_INSTALL).performScrollTo().performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.WATCH_INSTALL_CARD).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.WATCH_INSTALL_NOTICE).performScrollTo().assertIsDisplayed()
        assertThat(harness.dataLayer.remoteInstallAttempts).hasSize(1)
        val remoteIntent = harness.dataLayer.remoteInstallAttempts.single().intent
        assertThat(remoteIntent.action).isEqualTo(Intent.ACTION_VIEW)
        assertThat(remoteIntent.categories).contains(Intent.CATEGORY_BROWSABLE)
        assertThat(remoteIntent.data.toString()).isEqualTo("market://details?id=org.aralozkaya.weardo")

        // 2. Watch installs app mid-session -> capability flips to true
        harness.dataLayer.setWatchInstalled("watch-1", true)
        val installedState = runBlocking {
            harness.phoneContainer.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = true)
        }
        assertThat(installedState).isInstanceOf(WatchInstallState.AlreadyInstalled::class.java)

        // 3. Seed DAVx5 org.dmfs.tasks provider & relay tasks to Watch
        val listId = harness.dmfsProvider.seedTaskList(name = "Nextcloud DAVx5")
        harness.dmfsProvider.seedTask(listId = listId, uid = "dmfs-water", title = "Pay Water", priority = 2)
        harness.dmfsProvider.seedTask(listId = listId, uid = "dmfs-vet", title = "Call Vet", priority = 3)

        runBlocking {
            val cfg = SyncConfig(
                mode = SyncMode.DAVX5_PROVIDER,
                relayFallbackEnabled = true,
            )
            harness.phoneContainer.settingsRepository.updateSyncConfig { cfg }
            val phoneSync = harness.phoneContainer.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(phoneSync).isInstanceOf(SyncOutcome.Success::class.java)
            harness.phoneContainer.wearDataLayerClient.pushSyncConfig(cfg)
        }

        // Verify Watch received COMPANION_RELAY config and both tasks
        harness.renderWatchUi(composeRule) {
            WearDoWatchApp(container = harness.watchContainer)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("dmfs-water")))
        composeRule.onNodeWithText("Pay Water").assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("dmfs-vet")))
        composeRule.onNodeWithText("Call Vet").assertIsDisplayed()

        // 4. Create "Buy Bread" on Watch UI and relay back to FakeDmfsTasksProvider
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SUMMARY_INPUT).performTextInput("Buy Bread")
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_EDITOR_REMINDERS_BUTTON))
        composeRule.onNode(hasScrollToNodeAction()).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_EDITOR_SAVE_BUTTON).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        val relayOutcome = runBlocking {
            harness.watchContainer.syncCoordinator.syncNow(SyncTrigger.COMPANION_RELAY)
        }
        assertThat(relayOutcome).isInstanceOf(SyncOutcome.Success::class.java)

        val dmfsTitles = harness.dmfsProvider.allTasks().map { it[DmfsTasksContract.Tasks.TITLE] }
        assertThat(dmfsTitles).containsAtLeast("Pay Water", "Call Vet", "Buy Bread")
        val phoneTasks = runBlocking {
            harness.phoneContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        }
        assertThat(phoneTasks.map { it.summary }).containsAtLeast("Pay Water", "Call Vet", "Buy Bread")
    }
}
