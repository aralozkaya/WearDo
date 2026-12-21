package org.aralozkaya.weardo

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.feature.alerts.WatchReminderNotificationPoster
import org.aralozkaya.weardo.feature.di.WearDoWatchContainerProvider
import org.aralozkaya.weardo.feature.tiles.WatchTileActions
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TileLayoutOption
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.model.WidgetTaskFilter
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = WearDoWatchApplication::class)
class WearManifestAndShellTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    @Test
    fun manifestDeclaresWatchMetadataPermissionsTilesComplicationsWearXmlAndReceivers() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or
                PackageManager.GET_RECEIVERS or
                PackageManager.GET_SERVICES or
                PackageManager.GET_ACTIVITIES or
                PackageManager.GET_META_DATA or
                PackageManager.GET_CONFIGURATIONS,
        )

        assertThat(pkgInfo.packageName).isEqualTo("org.aralozkaya.weardo")

        // Watch capability XML
        val capResId = context.resources.getIdentifier("android_wear_capabilities", "array", context.packageName)
        assertThat(capResId).isNotEqualTo(0)
        assertThat(context.resources.getStringArray(capResId).toList()).contains("wear_do_watch_installed")

        // Watch hardware feature, hardware acceleration & standalone metadata
        assertThat(pkgInfo.reqFeatures?.mapNotNull { it.name }.orEmpty()).contains(PackageManager.FEATURE_WATCH)
        assertThat(pkgInfo.applicationInfo?.flags?.and(ApplicationInfo.FLAG_HARDWARE_ACCELERATED))
            .isNotEqualTo(0)
        assertThat(pkgInfo.applicationInfo?.metaData?.getBoolean("com.google.android.wearable.standalone")).isTrue()

        // Permissions (never USE_EXACT_ALARM)
        val permissions = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertThat(permissions).containsAtLeast(
            Manifest.permission.INTERNET,
            Manifest.permission.ACCESS_NETWORK_STATE,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.SCHEDULE_EXACT_ALARM,
            Manifest.permission.RECEIVE_BOOT_COMPLETED,
            Manifest.permission.WAKE_LOCK,
            Manifest.permission.VIBRATE,
        )
        assertThat(permissions).doesNotContain("android.permission.USE_EXACT_ALARM")

        // Tile & Complication & DataLayer Services
        val services = pkgInfo.services.orEmpty()
        val serviceNames = services.map { it.name }
        assertThat(serviceNames).containsAtLeast(
            "org.aralozkaya.weardo.feature.sync.WatchWearableListenerService",
            "org.aralozkaya.weardo.feature.tiles.CompactSummaryTileService",
            "org.aralozkaya.weardo.feature.tiles.SplitNextTasksTileService",
            "org.aralozkaya.weardo.feature.tiles.FullPageTaskListTileService",
            "org.aralozkaya.weardo.feature.tiles.SimpleTaskListTileService",
            "org.aralozkaya.weardo.feature.complications.OpenTasksComplicationService",
            "org.aralozkaya.weardo.feature.complications.NextDueComplicationService",
            "org.aralozkaya.weardo.feature.complications.CompletionProgressComplicationService",
            "org.aralozkaya.weardo.feature.complications.HighPriorityComplicationService",
        )

        val tileServices = services.filter {
            it.permission == "com.google.android.wearable.permission.BIND_TILE_PROVIDER"
        }
        assertThat(tileServices).hasSize(4)
        for (tileSvc in tileServices) {
            assertThat(tileSvc.metaData?.getInt("androidx.wear.tiles.PREVIEW")).isNotEqualTo(0)
        }

        val complicationServices = services.filter {
            it.permission == "com.google.android.wearable.permission.BIND_COMPLICATION_PROVIDER"
        }
        assertThat(complicationServices).hasSize(4)
        for (compSvc in complicationServices) {
            val supportedTypes = compSvc.metaData?.getString("android.support.wearable.complications.SUPPORTED_TYPES").orEmpty()
            assertThat(supportedTypes).isNotEmpty()
            assertThat(supportedTypes).doesNotContain("MONOCHROMATIC_IMAGE")
            assertThat(compSvc.metaData?.getInt("android.support.wearable.complications.UPDATE_PERIOD_SECONDS")).isGreaterThan(0)
        }

        // Activities include WidgetConfigActivity
        val activityNames = pkgInfo.activities?.map { it.name }.orEmpty()
        assertThat(activityNames).contains("org.aralozkaya.weardo.WidgetConfigActivity")

        // Receivers
        val receivers = pkgInfo.receivers?.map { it.name }.orEmpty()
        assertThat(receivers).containsAtLeast(
            "org.aralozkaya.weardo.feature.alerts.WatchReminderAlarmReceiver",
            "org.aralozkaya.weardo.feature.alerts.WatchReminderActionReceiver",
            "org.aralozkaya.weardo.feature.alerts.WatchBootCompletedReceiver",
        )

        // Application container & MainActivity shell launch
        val app = context.applicationContext as WearDoWatchContainerProvider
        assertThat(app.wearDoWatchContainer).isNotNull()

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        assertThat(controller.get().isFinishing).isFalse()
    }

    @Test
    fun mainActivity_repeatedNotificationTapWithSameTaskId_reopensTaskDetail() {
        val app = ApplicationProvider.getApplicationContext<WearDoWatchApplication>()
        runBlocking {
            app.wearDoWatchContainer.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "notif-repeat-1",
                    uid = "uid-notif-repeat-1",
                    collectionId = "local",
                    summary = "Repeated Alert",
                ),
            )
        }

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller.newIntent(WatchReminderNotificationPoster.buildLaunchAppIntent(app, "notif-repeat-1"))

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN)
                .fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Repeated Alert").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Repeated Alert").assertIsDisplayed()

        // Navigate back to task list
        composeRule.runOnUiThread {
            controller.get().onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }

        // Re-tap notification with the SAME taskId
        controller.newIntent(WatchReminderNotificationPoster.buildLaunchAppIntent(app, "notif-repeat-1"))
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN)
                .fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Repeated Alert").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_DETAIL_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithText("Repeated Alert").assertIsDisplayed()
    }

    @Test
    fun widgetConfigActivity_updatesFilterAndSortIndependently_andFinishesOnDone() {
        val app = ApplicationProvider.getApplicationContext<WearDoWatchApplication>()
        val launchIntent = Intent(app, WidgetConfigActivity::class.java).apply {
            putExtra(WatchTileActions.EXTRA_TILE_LAYOUT, TileLayoutOption.SIMPLE_TASK_LIST.name)
        }
        val controller = Robolectric.buildActivity(WidgetConfigActivity::class.java, launchIntent).setup()

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_WIDGET_CONFIG_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.widgetFilterOption("high_priority")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.widgetFilterOption("high_priority")).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking {
                app.wearDoWatchContainer.settingsRepository.getAppSettings().simpleListTileFilter ==
                    WidgetTaskFilter.HIGH_PRIORITY
            }
        }

        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.widgetSortOption("priority")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.widgetSortOption("priority")).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking {
                app.wearDoWatchContainer.settingsRepository.getAppSettings().simpleListTileSortOrder ==
                    TaskSortOrder.PRIORITY
            }
        }
        // App sortOrder must remain unaffected
        assertThat(runBlocking { app.wearDoWatchContainer.settingsRepository.getAppSettings().sortOrder })
            .isEqualTo(TaskSortOrder.DUE_DATE)

        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.widgetSortOption("status")))
        composeRule.onNode(hasScrollToNodeAction()).performTouchInput {
            swipeUp(startY = bottom - 20f, endY = top + 20f, durationMillis = 300)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_WIDGET_CONFIG_DONE)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_WIDGET_CONFIG_DONE).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { controller.get().isFinishing }
        assertThat(controller.get().isFinishing).isTrue()
    }

    @Test
    fun mainActivity_createTaskExtra_opensTaskEditorDirectly() {
        val app = ApplicationProvider.getApplicationContext<WearDoWatchApplication>()
        val launchIntent = Intent(app, MainActivity::class.java).apply {
            putExtra(WatchTileActions.EXTRA_CREATE_TASK, "true")
        }
        Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_EDITOR_SCREEN).assertIsDisplayed()
    }
}
