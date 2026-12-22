package org.aralozkaya.weardo.e2e.crossapp.tests

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.crossapp.harness.CrossAppTestHarness
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `T4-08`: Non-Sync Personalization Isolation Across Phone & Watch across sync and simulated restart.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class T4_08NonSyncPersonalizationIsolationTest {

    @get:Rule
    val harness = CrossAppTestHarness()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    @Test
    fun t4_08_nonSyncSettingsRemainIsolatedAcrossSyncAndRestart() {
        harness.server.configureStandardNextcloudCollections()
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = harness.server.url(collectionPath)
        harness.server.seedTask(collectionPath, VTodoFixtureFactory.minimalTask(uid = "iso-active", collectionId = collectionUrl, summary = "Active Shared"))
        harness.server.seedTask(collectionPath, VTodoFixtureFactory.completedTask(uid = "iso-done", summary = "Done Shared").copy(collectionId = collectionUrl))

        val sharedSyncCfg = SyncConfig(
            mode = SyncMode.DIRECT_CALDAV,
            serverUrl = harness.server.wellKnownUrl(),
            username = "alice",
            password = "secret",
            selectedCollectionUrls = listOf(collectionUrl),
        )

        runBlocking {
            harness.phoneContainer.settingsRepository.updateSyncConfig { sharedSyncCfg }
            harness.watchContainer.settingsRepository.updateSyncConfig { sharedSyncCfg }

            // Distinct Phone vs Watch non-sync personalization
            harness.phoneContainer.settingsRepository.updateAppSettings {
                it.copy(
                    themeMode = ThemeMode.DARK,
                    showCompletedTasks = false,
                    sortOrder = TaskSortOrder.PRIORITY,
                    compactWatchCards = false,
                    hapticsEnabled = true,
                )
            }
            harness.watchContainer.settingsRepository.updateAppSettings {
                it.copy(
                    themeMode = ThemeMode.SYSTEM,
                    compactWatchCards = true,
                    hapticsEnabled = false,
                    showCompletedTasks = true,
                    sortOrder = TaskSortOrder.DUE_DATE,
                )
            }

            // Sync both devices
            assertThat(harness.phoneContainer.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH))
                .isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(harness.watchContainer.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH))
                .isInstanceOf(SyncOutcome.Success::class.java)

            // Simulate app restart via DataStore recreation on both devices
            val phoneRestartedRepo = harness.phoneStorage.recreateSettingsRepositoryAcrossRestart()
            val watchRestartedRepo = harness.watchStorage.recreateSettingsRepositoryAcrossRestart()

            val phoneSettings = phoneRestartedRepo.getAppSettings()
            val watchSettings = watchRestartedRepo.getAppSettings()

            assertThat(phoneSettings.themeMode).isEqualTo(ThemeMode.DARK)
            assertThat(phoneSettings.showCompletedTasks).isFalse()
            assertThat(phoneSettings.sortOrder).isEqualTo(TaskSortOrder.PRIORITY)

            assertThat(watchSettings.compactWatchCards).isTrue()
            assertThat(watchSettings.hapticsEnabled).isFalse()
            assertThat(watchSettings.showCompletedTasks).isTrue()
            assertThat(watchSettings.sortOrder).isEqualTo(TaskSortOrder.DUE_DATE)

            // SyncConfig untouched
            assertThat(phoneRestartedRepo.getSyncConfig()).isEqualTo(sharedSyncCfg)
            assertThat(watchRestartedRepo.getSyncConfig()).isEqualTo(sharedSyncCfg)
        }

        // Phone UI hides completed task while Watch UI shows it
        harness.renderPhoneUi(composeRule) {
            WearDoCompanionApp(container = harness.phoneContainer, autoCheckWatchInstallOnStart = false)
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem("iso-active")))
        composeRule.onNodeWithTag(WearDoTestTags.taskItem("iso-active")).assertIsDisplayed()
        assertThat(composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("iso-done")).fetchSemanticsNodes()).isEmpty()

        harness.renderWatchUi(composeRule) {
            WearDoWatchApp(container = harness.watchContainer)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("iso-active")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("iso-active")).assertIsDisplayed()
        assertThat(composeRule.onAllNodesWithTag(WearDoWatchTestTags.taskCard("iso-done")).fetchSemanticsNodes()).isEmpty()

        // Switch watch filter to All to reveal completed task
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
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("iso-done")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskCard("iso-done")).assertIsDisplayed()
    }
}
