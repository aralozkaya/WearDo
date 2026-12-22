package org.aralozkaya.weardo.e2e.wear.tests

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.work.WorkManager
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.wear.harness.MergedWearManifestHelper
import org.aralozkaya.weardo.e2e.wear.harness.WearE2eHostRule
import org.aralozkaya.weardo.feature.alerts.WatchBootCompletedReceiver
import org.aralozkaya.weardo.feature.alerts.WatchNotificationChannels
import org.aralozkaya.weardo.feature.alerts.WatchReminderActionReceiver
import org.aralozkaya.weardo.feature.alerts.WatchReminderAlarmReceiver
import org.aralozkaya.weardo.feature.alerts.WatchReminderNotificationPoster
import org.aralozkaya.weardo.feature.alerts.WatchReminderScheduler
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * F16: `WearDoWatch` Notifications, Priority Alerts & Permissions (`T1-F16-01..06`, `T2-F16-01..06`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class F16WatchAlertsAndPermissionsTest {

    @get:Rule
    val host = WearE2eHostRule()

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = host.context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    @Test
    fun t1_f16_01_mergedManifestDeclaresWatchFeaturesStandaloneAndRequiredPermissions() {
        val manifest = MergedWearManifestHelper.parseMergedManifest()
        assertThat(manifest.packageName).isEqualTo("org.aralozkaya.weardo")
        assertThat(manifest.usesFeatures).contains(PackageManager.FEATURE_WATCH)
        assertThat(manifest.applicationMetaData["com.google.android.wearable.standalone"]).isEqualTo("true")
        assertThat(manifest.usesPermissions).containsAtLeast(
            Manifest.permission.INTERNET,
            Manifest.permission.ACCESS_NETWORK_STATE,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.SCHEDULE_EXACT_ALARM,
            Manifest.permission.RECEIVE_BOOT_COMPLETED,
            Manifest.permission.WAKE_LOCK,
            Manifest.permission.VIBRATE,
        )
        assertThat(manifest.usesPermissions).doesNotContain("android.permission.USE_EXACT_ALARM")
        assertThat(manifest.receivers).containsAtLeast(
            "org.aralozkaya.weardo.feature.alerts.WatchReminderAlarmReceiver",
            "org.aralozkaya.weardo.feature.alerts.WatchReminderActionReceiver",
            "org.aralozkaya.weardo.feature.alerts.WatchBootCompletedReceiver",
        )
    }

    @Test
    fun t1_f16_02_priorityOneAlarmSchedulesExactAndPostsOnImportanceHighChannel(): Unit = runBlocking {
        val urgent = TodoTask(
            id = "w-urgent-1",
            uid = "uid-w-urgent-1",
            collectionId = "local",
            summary = "Watch Priority Alert",
            priority = 1,
            due = host.nowInstant.plusSeconds(1200),
            reminders = listOf(TaskReminder(id = "r-p1", offsetMinutes = -10, relation = ReminderRelation.END, action = ReminderAction.DISPLAY)),
        )
        host.container.taskRepository.upsertLocalTask(urgent)
        host.container.reminderScheduler.scheduleTaskReminders(urgent)

        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)
        assertThat(shadowAlarm.scheduledAlarms).hasSize(1)

        val alarmIntent = shadowOf(shadowAlarm.scheduledAlarms.single().operation).savedIntent
        WatchReminderAlarmReceiver().onReceive(app, alarmIntent)
        host.awaitIdleReceivers()

        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        val notif = shadowOf(notifManager).getNotification(
            WatchReminderNotificationPoster.notificationIdForTask(urgent.id),
        )
        assertThat(notif).isNotNull()
        assertThat(notif.channelId).isEqualTo(WatchNotificationChannels.CHANNEL_PRIORITY_ALERTS)
        assertThat(notifManager.getNotificationChannel(notif.channelId).importance)
            .isEqualTo(NotificationManager.IMPORTANCE_HIGH)
    }

    @Test
    fun t1_f16_03_standardReminderPostsNotificationWithCompleteAndSnoozeActions(): Unit = runBlocking {
        val standard = TodoTask(
            id = "w-std-1",
            uid = "uid-w-std-1",
            collectionId = "local",
            summary = "Standard Reminder",
            priority = 5,
            due = host.nowInstant.plusSeconds(1800),
            reminders = listOf(TaskReminder(id = "r-std", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        host.container.taskRepository.upsertLocalTask(standard)
        host.container.reminderScheduler.scheduleTaskReminders(standard)

        val alarmIntent = shadowOf(shadowOf(app.getSystemService(AlarmManager::class.java)!!).scheduledAlarms.single().operation).savedIntent
        WatchReminderAlarmReceiver().onReceive(app, alarmIntent)
        host.awaitIdleReceivers()

        val notif = shadowOf(app.getSystemService(NotificationManager::class.java)!!)
            .getNotification(WatchReminderNotificationPoster.notificationIdForTask(standard.id))
        assertThat(notif).isNotNull()
        assertThat(notif.channelId).isEqualTo(WatchNotificationChannels.CHANNEL_TASK_REMINDERS)
        assertThat(notif.actions.map { it.title.toString() }).containsAtLeast("Complete", "Snooze 15m")
    }

    @Test
    fun t1_f16_04_completeActionBroadcastCompletesTaskAndDismissesNotification(): Unit = runBlocking {
        val task = TodoTask(
            id = "lock-door",
            uid = "uid-lock-door",
            collectionId = "local",
            summary = "Lock Door",
            priority = 5,
            due = host.nowInstant.plusSeconds(1800),
            reminders = listOf(TaskReminder(id = "r-ld", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        host.container.taskRepository.upsertLocalTask(task)
        WatchReminderNotificationPoster.postReminderNotification(
            context = app,
            taskId = task.id,
            taskSummary = task.summary,
            taskDescription = null,
            reminderId = "r-ld",
            isHighPriority = false,
        )

        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        val notif = shadowOf(notifManager).getNotification(WatchReminderNotificationPoster.notificationIdForTask(task.id))
        val completeIntent = shadowOf(notif.actions[0].actionIntent).savedIntent

        WatchReminderActionReceiver().onReceive(app, completeIntent)
        host.awaitIdleReceivers()

        assertThat(host.container.taskRepository.getTask(task.id)?.status).isEqualTo(TaskStatus.COMPLETED)
        assertThat(shadowOf(notifManager).getNotification(WatchReminderNotificationPoster.notificationIdForTask(task.id)))
            .isNull()
    }

    @Test
    fun t1_f16_05_snoozeActionBroadcastDismissesNotificationAndSchedulesFutureAlarm(): Unit = runBlocking {
        val task = TodoTask(
            id = "call-mom",
            uid = "uid-call-mom",
            collectionId = "local",
            summary = "Call Mom",
            priority = 5,
            due = host.nowInstant.plusSeconds(1800),
            reminders = listOf(TaskReminder(id = "r-cm", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        host.container.taskRepository.upsertLocalTask(task)
        WatchReminderNotificationPoster.postReminderNotification(
            context = app,
            taskId = task.id,
            taskSummary = task.summary,
            taskDescription = null,
            reminderId = "r-cm",
            isHighPriority = false,
        )

        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        val notif = shadowOf(notifManager).getNotification(WatchReminderNotificationPoster.notificationIdForTask(task.id))
        val snoozeIntent = shadowOf(notif.actions[1].actionIntent).savedIntent

        WatchReminderActionReceiver().onReceive(app, snoozeIntent)
        host.awaitIdleReceivers()

        assertThat(shadowOf(notifManager).getNotification(WatchReminderNotificationPoster.notificationIdForTask(task.id)))
            .isNull()
        val expectedSnoozeMs = host.nowInstant.plusSeconds(15 * 60L).toEpochMilli()
        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        assertThat(shadowOf(alarmManager).scheduledAlarms.any { it.triggerAtMs == expectedSnoozeMs }).isTrue()
    }

    @Test
    fun t1_f16_06_bootCompletedReschedulesActiveFutureTasksOnly(): Unit = runBlocking {
        val active1 = TodoTask(
            id = "boot-a1",
            uid = "u-ba1",
            collectionId = "local",
            summary = "Boot Active 1",
            due = host.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r1", offsetMinutes = -10, relation = ReminderRelation.END)),
        )
        val active2 = TodoTask(
            id = "boot-a2",
            uid = "u-ba2",
            collectionId = "local",
            summary = "Boot Active 2",
            due = host.nowInstant.plusSeconds(7200),
            reminders = listOf(TaskReminder(id = "r2", offsetMinutes = -10, relation = ReminderRelation.END)),
        )
        val done = TodoTask(
            id = "boot-done",
            uid = "u-bdone",
            collectionId = "local",
            summary = "Boot Done",
            status = TaskStatus.COMPLETED,
            due = host.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r3", offsetMinutes = -10, relation = ReminderRelation.END)),
        )
        host.container.taskRepository.upsertLocalTask(active1)
        host.container.taskRepository.upsertLocalTask(active2)
        host.container.taskRepository.upsertLocalTask(done)

        WatchBootCompletedReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        host.awaitIdleReceivers()

        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        assertThat(shadowOf(alarmManager).scheduledAlarms).hasSize(2)
    }

    @Test
    @Config(qualifiers = "w227dp-h227dp-round")
    fun t2_f16_01_deniedPostNotificationsPostsZeroNotificationsWithoutSecurityException() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        WatchReminderNotificationPoster.postReminderNotification(
            context = app,
            taskId = "w-denied-1",
            taskSummary = "Should Not Post",
            taskDescription = null,
            reminderId = "r-denied",
            isHighPriority = true,
        )
        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        assertThat(shadowOf(notifManager).allNotifications).isEmpty()

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }
        composeRule.waitForIdle()
        val notifMatcher = hasText("notification", substring = true, ignoreCase = true)
        val listHasGuidance = composeRule.onAllNodes(notifMatcher).fetchSemanticsNodes().isNotEmpty()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_SETTINGS_BUTTON).performClick()
        composeRule.waitForIdle()
        val settingsHasGuidance = composeRule.onAllNodes(notifMatcher).fetchSemanticsNodes().isNotEmpty() ||
            runCatching {
                composeRule.onNode(hasScrollToNodeAction())
                    .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SETTING_NOTIFICATION_PERMISSION))
                composeRule.onAllNodes(notifMatcher).fetchSemanticsNodes().isNotEmpty()
            }.getOrDefault(false)

        assertWithMessage("Watch Compose UI must guide the user when POST_NOTIFICATIONS is denied (TEST_INFRA.md T2-F16-01)")
            .that(listHasGuidance || settingsHasGuidance)
            .isTrue()
    }

    @Test
    fun t2_f16_02_exactAlarmDeniedFallsBackToInexactAndWorkManagerWithoutSecurityException(): Unit = runBlocking {
        val task = TodoTask(
            id = "w-exact-denied",
            uid = "uid-w-exact-denied",
            collectionId = "local",
            summary = "Fallback Watch",
            due = host.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r1", offsetMinutes = -15, relation = ReminderRelation.END)),
        )

        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        host.container.reminderScheduler.scheduleTaskReminders(task)
        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        assertThat(shadowOf(alarmManager).scheduledAlarms).hasSize(1)

        host.container.reminderScheduler.cancelTaskReminders(task.id)
        host.alarmManagerOverride = { null }
        host.container.reminderScheduler.scheduleTaskReminders(task)
        val works = WorkManager.getInstance(app)
            .getWorkInfosByTag(WatchReminderScheduler.workTagForTask(task.id))
            .get()
        assertThat(works).hasSize(1)
    }

    @Test
    fun t2_f16_03_completedOrDeletedTaskSuppressesFiredAlarmNotification(): Unit = runBlocking {
        val task = TodoTask(
            id = "suppress-1",
            uid = "uid-sup-1",
            collectionId = "local",
            summary = "Suppressed",
            due = host.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-sup", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        host.container.taskRepository.upsertLocalTask(task)
        host.container.reminderScheduler.scheduleTaskReminders(task)
        val alarmIntent = shadowOf(shadowOf(app.getSystemService(AlarmManager::class.java)!!).scheduledAlarms.single().operation).savedIntent

        host.container.taskRepository.toggleComplete(task.id)
        WatchReminderAlarmReceiver().onReceive(app, alarmIntent)
        host.awaitIdleReceivers()

        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        assertThat(shadowOf(notifManager).allNotifications).isEmpty()
    }

    @Test
    fun t2_f16_04_multipleValarmsHaveUniqueRequestCodesAndRescheduleCancelsStale(): Unit = runBlocking {
        val due1 = host.nowInstant.plusSeconds(7200)
        val task = TodoTask(
            id = "multi-valarm",
            uid = "uid-multi-v",
            collectionId = "local",
            summary = "Multi VALARM",
            due = due1,
            reminders = listOf(
                TaskReminder(id = "r-60", offsetMinutes = -60, relation = ReminderRelation.END),
                TaskReminder(id = "r-5", offsetMinutes = -5, relation = ReminderRelation.END),
            ),
        )
        host.container.taskRepository.upsertLocalTask(task)
        host.container.reminderScheduler.scheduleTaskReminders(task)

        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)
        assertThat(shadowAlarm.scheduledAlarms).hasSize(2)
        val codes = shadowAlarm.scheduledAlarms.map { shadowOf(it.operation).requestCode }.toSet()
        assertThat(codes).hasSize(2)

        val due2 = due1.plusSeconds(3600)
        val updated = task.copy(due = due2)
        host.container.taskRepository.upsertLocalTask(updated)
        host.container.reminderScheduler.scheduleTaskReminders(updated)

        assertThat(shadowAlarm.scheduledAlarms).hasSize(2)
        val triggerTimes = shadowAlarm.scheduledAlarms.map { it.triggerAtMs }.toSet()
        assertThat(triggerTimes).containsExactly(
            due2.minusSeconds(3600).toEpochMilli(),
            due2.minusSeconds(300).toEpochMilli(),
        )
    }

    @Test
    fun t2_f16_05_bootCompletedOnZeroTasksSchedulesZeroAlarms() {
        WatchBootCompletedReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        host.awaitIdleReceivers()

        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        assertThat(shadowOf(alarmManager).scheduledAlarms).isEmpty()
        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        assertThat(shadowOf(notifManager).allNotifications).isEmpty()
    }

    @Test
    fun t2_f16_06_staleSnoozeOnDeletedTaskCancelsNotificationWithoutRecreating(): Unit = runBlocking {
        val task = TodoTask(
            id = "stale-snooze",
            uid = "uid-stale-snz",
            collectionId = "local",
            summary = "Deleted Before Snooze",
            due = host.nowInstant.plusSeconds(1800),
            reminders = listOf(TaskReminder(id = "r-ss", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        host.container.taskRepository.upsertLocalTask(task)
        WatchReminderNotificationPoster.postReminderNotification(
            context = app,
            taskId = task.id,
            taskSummary = task.summary,
            taskDescription = null,
            reminderId = "r-ss",
            isHighPriority = false,
        )
        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        val snoozeIntent = shadowOf(
            shadowOf(notifManager).getNotification(WatchReminderNotificationPoster.notificationIdForTask(task.id)).actions[1].actionIntent,
        ).savedIntent

        host.container.taskRepository.deleteLocalTask(task.id)
        WatchReminderActionReceiver().onReceive(app, snoozeIntent)
        host.awaitIdleReceivers()

        assertThat(host.container.taskRepository.getTask(task.id)).isNull()
        assertThat(shadowOf(notifManager).allNotifications).isEmpty()
        assertThat(shadowOf(app.getSystemService(AlarmManager::class.java)!!).scheduledAlarms).isEmpty()
    }
}
