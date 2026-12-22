package org.aralozkaya.weardo.e2e.crossapp.tests

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.crossapp.harness.CrossAppTestHarness
import org.aralozkaya.weardo.feature.alerts.WatchBootCompletedReceiver
import org.aralozkaya.weardo.feature.alerts.WatchReminderActionReceiver
import org.aralozkaya.weardo.feature.alerts.WatchReminderAlarmReceiver
import org.aralozkaya.weardo.feature.alerts.WatchReminderNotificationPoster
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardocompanion.feature.alerts.BootCompletedReceiver
import org.aralozkaya.weardocompanion.feature.alerts.ReminderActionReceiver
import org.aralozkaya.weardocompanion.feature.alerts.ReminderAlarmReceiver
import org.aralozkaya.weardocompanion.feature.alerts.ReminderNotificationPoster
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * `T4-05`: Permission-Denied Graceful Degradation (`POST_NOTIFICATIONS` / `SCHEDULE_EXACT_ALARM`),
 * Inexact Fallback & Reboot Recovery (`ACTION_BOOT_COMPLETED`) across Phone and Watch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class T4_05PermissionDeniedAndBootRecoveryTest {

    @get:Rule
    val harness = CrossAppTestHarness()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = harness.context.applicationContext as Application
    }

    @Test
    fun t4_05_deniedPermissionsDegradeGracefullyAndRecoverOnGrantPlusBootCompleted() {
        // 1. Deny POST_NOTIFICATIONS and exact alarms on both Phone & Watch
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)

        val phoneTask = TodoTask(
            id = "p-perm-1",
            uid = "uid-p-perm-1",
            collectionId = "local",
            summary = "Phone Urgent Perm",
            priority = 1,
            due = harness.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "rp1", offsetMinutes = -15, relation = ReminderRelation.END, action = ReminderAction.DISPLAY)),
        )
        val watchTask = TodoTask(
            id = "w-perm-1",
            uid = "uid-w-perm-1",
            collectionId = "local",
            summary = "Watch Urgent Perm",
            priority = 1,
            due = harness.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "rw1", offsetMinutes = -15, relation = ReminderRelation.END, action = ReminderAction.DISPLAY)),
        )

        runBlocking {
            harness.phoneContainer.taskRepository.upsertLocalTask(phoneTask)
            harness.phoneContainer.reminderScheduler.scheduleTaskReminders(phoneTask)

            harness.watchContainer.taskRepository.upsertLocalTask(watchTask)
            harness.watchContainer.reminderScheduler.scheduleTaskReminders(watchTask)
        }

        // Inexact AlarmManager scheduled without SecurityException; firing posts 0 notifications
        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        assertThat(shadowOf(alarmManager).scheduledAlarms).hasSize(2)
        for (alarm in shadowOf(alarmManager).scheduledAlarms.toList()) {
            val intent = shadowOf(alarm.operation).savedIntent
            if (intent.component?.className?.contains("WatchReminderAlarmReceiver") == true) {
                WatchReminderAlarmReceiver().onReceive(app, intent)
            } else {
                ReminderAlarmReceiver().onReceive(app, intent)
            }
        }
        harness.awaitIdleReceivers()
        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        assertThat(harness.phoneNotifications()).isEmpty()
        assertThat(harness.watchNotifications()).isEmpty()
        assertThat(shadowOf(notifManager).allNotifications).isEmpty()

        // Verify Phone & Watch UIs surface exact-alarm & notification permission guidance cleanly
        val phoneNotifBannerMatcher = hasTestTag(WearDoTestTags.NOTIFICATION_PERMISSION_BANNER)
        val watchNotifBannerMatcher = hasTestTag(WearDoWatchTestTags.WATCH_SETTING_NOTIFICATION_PERMISSION) or
            hasText("Notifications off", substring = true, ignoreCase = true)
        harness.renderPhoneUi(composeRule) {
            WearDoCompanionApp(container = harness.phoneContainer, autoCheckWatchInstallOnStart = false)
        }
        val phoneListHasNotifBanner = composeRule.onAllNodes(phoneNotifBannerMatcher).fetchSemanticsNodes().isNotEmpty()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETTINGS).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_EXACT_ALARM_SETTINGS).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Exact alarm permission not granted", substring = true).performScrollTo().assertIsDisplayed()
        val phoneSettingsHasNotifBanner = composeRule.onAllNodes(
            phoneNotifBannerMatcher or hasText("Notification permission denied", substring = true, ignoreCase = true),
        ).fetchSemanticsNodes().isNotEmpty()

        harness.renderWatchUi(composeRule) {
            WearDoWatchApp(container = harness.watchContainer)
        }
        val watchListHasNotifBanner = composeRule.onAllNodes(watchNotifBannerMatcher).fetchSemanticsNodes().isNotEmpty()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON).performClick()
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTING_EXACT_ALARM_BUTTON))
        composeRule.onNodeWithText("Grant exact alarms").assertIsDisplayed()
        val watchSettingsHasNotifBanner = composeRule.onAllNodes(watchNotifBannerMatcher).fetchSemanticsNodes().isNotEmpty()

        // 2. Grant permissions and broadcast ACTION_BOOT_COMPLETED on both Phone & Watch
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        BootCompletedReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        WatchBootCompletedReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        harness.awaitIdleReceivers()

        val rescheduled = shadowOf(alarmManager).scheduledAlarms
        assertThat(rescheduled).hasSize(2)

        // Fire both rescheduled alarms -> notifications post cleanly on their respective channels, and Snooze works on both
        for (alarm in rescheduled.toList()) {
            val intent = shadowOf(alarm.operation).savedIntent
            if (intent.component?.className?.contains("WatchReminderAlarmReceiver") == true) {
                WatchReminderAlarmReceiver().onReceive(app, intent)
            } else {
                ReminderAlarmReceiver().onReceive(app, intent)
            }
        }
        harness.awaitIdleReceivers()

        assertThat(harness.phoneNotifications()).hasSize(1)
        assertThat(harness.watchNotifications()).hasSize(1)
        val phoneNotif = harness.phoneNotificationForTask(phoneTask.id)
        val watchNotif = harness.watchNotificationForTask(watchTask.id)
        assertThat(phoneNotif).isNotNull()
        assertThat(watchNotif).isNotNull()

        val phoneSnoozeIntent = shadowOf(phoneNotif!!.actions[1].actionIntent).savedIntent
        val watchSnoozeIntent = shadowOf(watchNotif!!.actions[1].actionIntent).savedIntent
        ReminderActionReceiver().onReceive(app, phoneSnoozeIntent)
        WatchReminderActionReceiver().onReceive(app, watchSnoozeIntent)
        harness.awaitIdleReceivers()

        val expectedSnoozeMs = harness.nowInstant.plusSeconds(15 * 60L).toEpochMilli()
        assertThat(shadowOf(alarmManager).scheduledAlarms.count { it.triggerAtMs == expectedSnoozeMs })
            .isEqualTo(2)

        // Honest TEST_INFRA.md T4-05 check: both Phone & Watch Compose UIs must display notification permission banner when denied
        assertWithMessage("Phone Compose UI must display notification permission banner when POST_NOTIFICATIONS is denied (TEST_INFRA.md T4-05)")
            .that(phoneListHasNotifBanner || phoneSettingsHasNotifBanner)
            .isTrue()
        assertWithMessage("Watch Compose UI must display notification permission banner when POST_NOTIFICATIONS is denied (TEST_INFRA.md T4-05)")
            .that(watchListHasNotifBanner || watchSettingsHasNotifBanner)
            .isTrue()
    }
}
