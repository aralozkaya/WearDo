package org.aralozkaya.weardo.e2e.mobile.tests

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.work.WorkManager
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.e2e.mobile.harness.E2eMobileHostRule
import org.aralozkaya.weardo.e2e.mobile.harness.MergedMobileManifestHelper
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardocompanion.feature.alerts.NotificationChannels
import org.aralozkaya.weardocompanion.feature.alerts.PhoneReminderScheduler
import org.aralozkaya.weardocompanion.feature.alerts.ReminderActionReceiver
import org.aralozkaya.weardocompanion.feature.alerts.ReminderAlarmReceiver
import org.aralozkaya.weardocompanion.feature.alerts.ReminderNotificationPoster
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.aralozkaya.weardocompanion.feature.ui.settings.SettingsViewModel
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.time.Instant

/**
 * F10: `WearDoCompanion` Non-Sync Settings & Phone Notifications / Priority Alerts
 * (`T1-F10-01..06`, `T2-F10-01..06`, `T3-17`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class F10CompanionSettingsAndAlertsTest {

    @get:Rule
    val host = E2eMobileHostRule()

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
    fun t1_f10_01_rendersAllSevenPhoneSettingsControlsWithoutRequiringSyncSetup() {
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETTINGS).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.SETTINGS_SCREEN).assertIsDisplayed()

        val expectedTags = listOf(
            WearDoTestTags.THEME_SYSTEM,
            WearDoTestTags.THEME_LIGHT,
            WearDoTestTags.THEME_DARK,
            WearDoTestTags.SWITCH_DYNAMIC_COLOR,
            WearDoTestTags.SWITCH_HAPTICS,
            WearDoTestTags.SWITCH_SHOW_COMPLETED,
            WearDoTestTags.SORT_SELECTOR,
            WearDoTestTags.PRIORITY_DEFAULT_SELECTOR,
            WearDoTestTags.REMINDER_DEFAULT_SELECTOR,
        )
        for (tag in expectedTags) {
            composeRule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
        }
        // Watch-only compactWatchCards must not appear on Phone settings
        composeRule.onAllNodesWithText("Compact", substring = true, ignoreCase = true)
            .fetchSemanticsNodes().let { assertThat(it).isEmpty() }
    }

    @Test
    fun t1_f10_02_showCompletedFalseAndPrioritySortReflectOnTaskList() {
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "p5", summary = "Medium P5").copy(priority = 5),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "p1", summary = "Urgent P1").copy(priority = 1),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.completedTask(uid = "done", summary = "Hidden Completed"),
            )
        }

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETTINGS).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.SWITCH_SHOW_COMPLETED).performScrollTo().performClick()
        composeRule.onNodeWithText("Priority").performScrollTo().performClick()

        composeRule.waitUntil(5_000) {
            runBlocking {
                val s = host.container.settingsRepository.getAppSettings()
                !s.showCompletedTasks && s.sortOrder == TaskSortOrder.PRIORITY
            }
        }

        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("done")).fetchSemanticsNodes().let {
            assertThat(it).isEmpty()
        }
        val p1Top = composeRule.onNodeWithTag(WearDoTestTags.taskItem("p1"))
            .fetchSemanticsNode().boundsInRoot.top
        val p5Top = composeRule.onNodeWithTag(WearDoTestTags.taskItem("p5"))
            .fetchSemanticsNode().boundsInRoot.top
        assertThat(p1Top).isLessThan(p5Top)
    }

    @Test
    fun t1_f10_03_defaultPriorityAndReminderPrefillNewTaskEditor() {
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETTINGS).performClick()
        composeRule.onNodeWithText("High").performScrollTo().performClick()
        composeRule.onNodeWithText("30m").performScrollTo().performClick()

        composeRule.waitUntil(5_000) {
            runBlocking {
                val s = host.container.settingsRepository.getAppSettings()
                s.defaultPriority == 1 && s.defaultReminderMinutes == 30
            }
        }

        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()

        composeRule.onNodeWithText("Priority (1)").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("30m before (from start)").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun t1_f10_04_urgentTaskAlarmSchedulesAndPostsOnImportanceHighChannel(): Unit = runBlocking {
        val urgent = TodoTask(
            id = "urgent-meds",
            uid = "uid-urgent-meds",
            collectionId = "local",
            summary = "Urgent Meds",
            description = "Take dose immediately",
            priority = 1,
            due = host.nowInstant.plusSeconds(600),
            reminders = listOf(
                TaskReminder(
                    id = "r-meds",
                    offsetMinutes = -5,
                    relation = ReminderRelation.END,
                    action = ReminderAction.DISPLAY,
                ),
            ),
        )
        host.container.taskRepository.upsertLocalTask(urgent)
        host.container.reminderScheduler.scheduleTaskReminders(urgent)

        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)
        assertThat(shadowAlarm.scheduledAlarms).hasSize(1)
        val alarm = shadowAlarm.scheduledAlarms.single()
        assertThat(alarm.triggerAtMs).isEqualTo(host.nowInstant.plusSeconds(300).toEpochMilli())

        val alarmIntent = shadowOf(alarm.operation).savedIntent
        ReminderAlarmReceiver().onReceive(app, alarmIntent)
        host.awaitIdleReceivers()

        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        val notif = shadowOf(notifManager).getNotification(
            ReminderNotificationPoster.notificationIdForTask("urgent-meds"),
        )
        assertThat(notif).isNotNull()
        assertThat(notif.channelId).isEqualTo(NotificationChannels.CHANNEL_PRIORITY_ALERTS)
        assertThat(notifManager.getNotificationChannel(notif.channelId).importance)
            .isEqualTo(NotificationManager.IMPORTANCE_HIGH)
    }

    @Test
    fun t1_f10_05_notificationCompleteAndSnoozePendingIntentsMutateStateAndCancelNotifications(): Unit = runBlocking {
        val taskComplete = TodoTask(
            id = "notif-complete",
            uid = "uid-nc",
            collectionId = "local",
            summary = "Finish Report",
            priority = 2,
            due = host.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "rc", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        val taskSnooze = TodoTask(
            id = "notif-snooze",
            uid = "uid-ns",
            collectionId = "local",
            summary = "Water Garden",
            priority = 5,
            due = host.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "rs", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        host.container.taskRepository.upsertLocalTask(taskComplete)
        host.container.taskRepository.upsertLocalTask(taskSnooze)

        ReminderNotificationPoster.postReminderNotification(
            context = app,
            taskId = taskComplete.id,
            taskSummary = taskComplete.summary,
            taskDescription = null,
            reminderId = "rc",
            isHighPriority = true,
        )
        ReminderNotificationPoster.postReminderNotification(
            context = app,
            taskId = taskSnooze.id,
            taskSummary = taskSnooze.summary,
            taskDescription = null,
            reminderId = "rs",
            isHighPriority = false,
        )

        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        val shadowNotif = shadowOf(notifManager)
        val completeNotif = shadowNotif.getNotification(ReminderNotificationPoster.notificationIdForTask(taskComplete.id))
        val snoozeNotif = shadowNotif.getNotification(ReminderNotificationPoster.notificationIdForTask(taskSnooze.id))

        val completeActionIntent = shadowOf(completeNotif.actions[0].actionIntent).savedIntent
        val snoozeActionIntent = shadowOf(snoozeNotif.actions[1].actionIntent).savedIntent

        ReminderActionReceiver().onReceive(app, completeActionIntent)
        ReminderActionReceiver().onReceive(app, snoozeActionIntent)
        host.awaitIdleReceivers()

        assertThat(host.container.taskRepository.getTask(taskComplete.id)?.status)
            .isEqualTo(TaskStatus.COMPLETED)
        assertThat(shadowNotif.getNotification(ReminderNotificationPoster.notificationIdForTask(taskComplete.id)))
            .isNull()
        assertThat(shadowNotif.getNotification(ReminderNotificationPoster.notificationIdForTask(taskSnooze.id)))
            .isNull()

        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        val snoozeTriggerMs = host.nowInstant.plusSeconds(15 * 60L).toEpochMilli()
        assertThat(shadowOf(alarmManager).scheduledAlarms.any { it.triggerAtMs == snoozeTriggerMs }).isTrue()
    }

    @Test
    fun t1_f10_06_mobileMergedManifestDeclaresAllRequiredPermissionsAndQueries() {
        val manifest = MergedMobileManifestHelper.parseMergedManifest()
        assertThat(manifest.packageName).isEqualTo("org.aralozkaya.weardo")
        assertThat(manifest.usesPermissions).containsAtLeast(
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.SCHEDULE_EXACT_ALARM",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "android.permission.WAKE_LOCK",
            "android.permission.VIBRATE",
            "org.dmfs.permission.READ_TASKS",
            "org.dmfs.permission.WRITE_TASKS",
        )
        assertThat(manifest.queriesProviders).contains("org.dmfs.tasks")
        assertThat(manifest.queriesPackages).contains("at.bitfire.davdroid")
    }

    @Test
    fun t2_f10_01_deniedPostNotificationsPostsZeroNotificationsWithoutSecurityException() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ReminderNotificationPoster.postReminderNotification(
            context = app,
            taskId = "denied-1",
            taskSummary = "Should Not Post",
            taskDescription = null,
            reminderId = "r-1",
            isHighPriority = true,
        )
        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        assertThat(shadowOf(notifManager).allNotifications).isEmpty()

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_SCREEN).assertIsDisplayed()

        val hasTaskListPrompt = hasNotificationPermissionGuidance()
        if (!hasTaskListPrompt) {
            composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETTINGS).performClick()
            composeRule.onNodeWithTag(WearDoTestTags.SETTINGS_SCREEN).assertIsDisplayed()
        }
        val hasPrompt = hasTaskListPrompt || hasNotificationPermissionGuidance()
        assertWithMessage(
            "TEST_INFRA T2-F10-01: Phone Compose UI must display a POST_NOTIFICATIONS permission prompt/guidance when denied",
        ).that(hasPrompt).isTrue()
    }

    private fun hasNotificationPermissionGuidance(): Boolean {
        val nodes = composeRule.onAllNodes(hasText("notification", substring = true, ignoreCase = true))
            .fetchSemanticsNodes()
        return nodes.any { node ->
            val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }.lowercase()
            val keywords = listOf("permission", "allow", "enable", "grant", "denied")
            keywords.any { it in texts }
        }
    }

    @Test
    fun t2_f10_02_exactAlarmDeniedFallsBackToInexactAndWorkManagerWithoutSecurityException(): Unit = runBlocking {
        val task = TodoTask(
            id = "exact-denied-1",
            uid = "uid-exact-denied-1",
            collectionId = "local",
            summary = "Fallback Alert",
            due = host.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r1", offsetMinutes = -15, relation = ReminderRelation.END)),
        )

        // Exact denied -> inexact AlarmManager fallback
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        host.container.reminderScheduler.scheduleTaskReminders(task)
        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        assertThat(shadowOf(alarmManager).scheduledAlarms).hasSize(1)

        // AlarmManager unavailable -> WorkManager fallback
        host.container.reminderScheduler.cancelTaskReminders(task.id)
        host.alarmManagerOverride = { null }
        host.container.reminderScheduler.scheduleTaskReminders(task)
        val works = WorkManager.getInstance(app)
            .getWorkInfosByTag(PhoneReminderScheduler.workTagForTask(task.id))
            .get()
        assertThat(works).hasSize(1)
    }

    @Test
    fun t2_f10_03_outOfBoundsDefaultPriorityAndReminderMinutesClampSafely() {
        val vm = SettingsViewModel(
            settingsRepository = host.container.settingsRepository,
            taskRepository = host.container.taskRepository,
            icsFileService = host.container.icsFileService,
            reminderScheduler = host.container.reminderScheduler,
            watchInstallCoordinator = host.container.watchInstallCoordinator,
            ioDispatcher = host.ioDispatcher,
        )

        vm.setDefaultPriority(99)
        vm.setDefaultReminderMinutes(-15)
        composeRule.waitUntil(5_000) {
            runBlocking {
                val s = host.container.settingsRepository.getAppSettings()
                s.defaultPriority == 9 && s.defaultReminderMinutes == 0
            }
        }

        vm.setDefaultPriority(-1)
        composeRule.waitUntil(5_000) {
            runBlocking { host.container.settingsRepository.getAppSettings().defaultPriority == 0 }
        }

        vm.setDefaultReminderMinutes(99999)
        composeRule.waitUntil(5_000) {
            runBlocking { host.container.settingsRepository.getAppSettings().defaultReminderMinutes > 0 }
        }

        val finalSettings = runBlocking { host.container.settingsRepository.getAppSettings() }
        assertThat(finalSettings.defaultPriority).isIn(0..9)
        assertThat(finalSettings.defaultReminderMinutes).isAtLeast(0)

        // Verify UI / Editor opens cleanly without crashing for large reminder offset
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()
    }

    @Test
    fun t2_f10_04_pastOrCompletedOrCancelledTasksDoNotScheduleOrFireNotifications(): Unit = runBlocking {
        val stale = TodoTask(
            id = "stale-1",
            uid = "uid-stale-1",
            collectionId = "local",
            summary = "Past Due",
            due = host.nowInstant.minusSeconds(7200),
            reminders = listOf(TaskReminder(id = "r-stale", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        val completed = VTodoFixtureFactory.completedTask(uid = "done-rem").copy(
            due = host.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-done", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        val cancelled = TodoTask(
            id = "cancel-rem",
            uid = "uid-cancel-rem",
            collectionId = "local",
            summary = "Cancelled",
            status = TaskStatus.CANCELLED,
            due = host.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-cancel", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        host.container.taskRepository.upsertLocalTask(stale)
        host.container.taskRepository.upsertLocalTask(completed)
        host.container.taskRepository.upsertLocalTask(cancelled)

        host.container.reminderScheduler.syncSchedules(listOf(stale, completed, cancelled))
        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        assertThat(shadowOf(alarmManager).scheduledAlarms).isEmpty()

        ReminderAlarmReceiver().onReceive(
            app,
            Intent(app, ReminderAlarmReceiver::class.java).apply {
                putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, completed.id)
                putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID, "r-done")
            },
        )
        host.awaitIdleReceivers()
        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        assertThat(shadowOf(notifManager).allNotifications).isEmpty()
    }

    @Test
    @Config(sdk = [31, 37])
    fun t2_f10_05_toggleDynamicColorAndThemeModeAcrossApi31And37WithoutCrash() {
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETTINGS).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.THEME_DARK).performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.SWITCH_DYNAMIC_COLOR).performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.THEME_LIGHT).performScrollTo().performClick()

        composeRule.waitUntil(5_000) {
            runBlocking {
                val s = host.container.settingsRepository.getAppSettings()
                s.themeMode == ThemeMode.LIGHT && !s.useDynamicColor
            }
        }
        composeRule.onNodeWithTag(WearDoTestTags.SETTINGS_SCREEN).assertIsDisplayed()
    }

    @Test
    fun t2_f10_06_deletingAndCompletingTasksCancelsScheduledAlarmsAndSuppressesNotifications() {
        val tDelete = TodoTask(
            id = "del-alarm-1",
            uid = "uid-da-1",
            collectionId = "local",
            summary = "Delete Me",
            due = host.nowInstant.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-da-1", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        val tComplete = TodoTask(
            id = "comp-alarm-2",
            uid = "uid-ca-2",
            collectionId = "local",
            summary = "Complete Me",
            due = host.nowInstant.plusSeconds(5400),
            reminders = listOf(TaskReminder(id = "r-ca-2", offsetMinutes = -15, relation = ReminderRelation.END)),
        )
        runBlocking {
            host.container.taskRepository.upsertLocalTask(tDelete)
            host.container.taskRepository.upsertLocalTask(tComplete)
            host.container.reminderScheduler.syncSchedules(listOf(tDelete, tComplete))
        }

        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)
        assertThat(shadowAlarm.scheduledAlarms).hasSize(2)
        val firedIntents = shadowAlarm.scheduledAlarms.map { shadowOf(it.operation).savedIntent }

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_EMPTY).fetchSemanticsNodes().isEmpty()
        }

        // Complete 1 task through WearDoCompanionApp UI checkbox
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem(tComplete.id)))
        composeRule.onNodeWithTag(WearDoTestTags.taskCheckbox(tComplete.id)).performClick()
        composeRule.waitUntil(5_000) {
            runBlocking { host.container.taskRepository.getTask(tComplete.id)?.status == TaskStatus.COMPLETED }
        }

        // Delete 1 task through WearDoCompanionApp UI (TaskItem -> Editor -> BTN_DELETE_TASK)
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem(tDelete.id)))
        composeRule.onNodeWithTag(WearDoTestTags.taskItem(tDelete.id)).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.BTN_DELETE_TASK).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.BTN_DELETE_TASK).performScrollTo().performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty() &&
                runBlocking { host.container.taskRepository.getTask(tDelete.id) == null }
        }
        composeRule.waitUntil(5_000) {
            shadowAlarm.scheduledAlarms.isEmpty()
        }
        assertThat(shadowAlarm.scheduledAlarms).isEmpty()

        for (intent in firedIntents) {
            ReminderAlarmReceiver().onReceive(app, intent)
        }
        host.awaitIdleReceivers()

        val notifManager = app.getSystemService(NotificationManager::class.java)!!
        assertThat(shadowOf(notifManager).allNotifications).isEmpty()
    }

    @Test
    fun t3_17_settingsDefaultsPrefillEditorSchedule45mAlarmAndHideOnCompletion() {
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        // Drive SettingsScreen UI controls
        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETTINGS).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.SETTINGS_SCREEN).assertIsDisplayed()

        composeRule.onNodeWithTag(WearDoTestTags.SWITCH_SHOW_COMPLETED).performScrollTo().performClick()
        composeRule.onNode(
            hasAnyAncestor(hasTestTag(WearDoTestTags.PRIORITY_DEFAULT_SELECTOR)) and hasText("Med"),
        ).performScrollTo().performClick()
        composeRule.onNode(
            hasAnyAncestor(hasTestTag(WearDoTestTags.REMINDER_DEFAULT_SELECTOR)) and hasText("30m"),
        ).performScrollTo().performClick()

        composeRule.waitUntil(5_000) {
            runBlocking {
                val s = host.container.settingsRepository.getAppSettings()
                !s.showCompletedTasks && s.defaultPriority == 5 && s.defaultReminderMinutes == 30
            }
        }

        // Apply exact T3-17 defaultPriority=2 and defaultReminderMinutes=45 via SettingsViewModel
        // (SettingsScreen preset chips offer 0/9/5/1 and 0/15/30/60)
        val settingsVm = SettingsViewModel(
            settingsRepository = host.container.settingsRepository,
            taskRepository = host.container.taskRepository,
            icsFileService = host.container.icsFileService,
            reminderScheduler = host.container.reminderScheduler,
            watchInstallCoordinator = host.container.watchInstallCoordinator,
            ioDispatcher = host.ioDispatcher,
        )
        settingsVm.setDefaultPriority(2)
        settingsVm.setDefaultReminderMinutes(45)

        composeRule.waitUntil(5_000) {
            runBlocking {
                val s = host.container.settingsRepository.getAppSettings()
                !s.showCompletedTasks && s.defaultPriority == 2 && s.defaultReminderMinutes == 45
            }
        }
        composeRule.onNodeWithTag(WearDoTestTags.SWITCH_SHOW_COMPLETED).performScrollTo().assertIsOff()
        composeRule.onNodeWithContentDescription("Back").performClick()

        // Create task via FAB_CREATE_TASK -> TaskEditorScreen UI -> prefilled priority = 2 & -45m reminder
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithText("Priority (2)").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("45m before (from start)").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("Prefilled Default Task")

        // Pick future dtStart via TaskEditorScreen Date/Time picker UI so ViewModel schedules the -45m alarm
        composeRule.onNodeWithTag(WearDoTestTags.BTN_PICK_START_DATE).performScrollTo().performClick()
        selectDateInMaterialDatePicker("12102026")
        composeRule.onNodeWithText("Confirm").performClick()

        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        val created = runBlocking {
            host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
        }
        assertThat(created.priority).isEqualTo(2)
        assertThat(created.reminders.single().offsetMinutes).isEqualTo(-45)
        assertThat(created.dtStart).isNotNull()

        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        val expectedAlarmMs = created.dtStart!!.minusSeconds(45 * 60L).toEpochMilli()
        composeRule.waitUntil(5_000) {
            shadowOf(alarmManager).scheduledAlarms.any { it.triggerAtMs == expectedAlarmMs }
        }
        assertThat(shadowOf(alarmManager).scheduledAlarms.any { it.triggerAtMs == expectedAlarmMs }).isTrue()

        // Complete task via UI checkbox -> disappears immediately when showCompletedTasks=false
        composeRule.onNodeWithTag(WearDoTestTags.taskCheckbox(created.id)).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.taskItem(created.id)).fetchSemanticsNodes().isEmpty()
        }
    }

    @Test
    fun r3_phoneSyncStatusTracker_normalizesFragmentaryErrorsAndSurfacesFullSnackbarOnTaskList() {
        val tracker = host.container.syncStatusTracker
        val fragEvent = tracker.recordError(rawMessage = "ro", fallback = "Sync failed.")
        assertThat(fragEvent.isError).isTrue()
        assertThat(fragEvent.message).isEqualTo("Sync failed. (ro)")

        val nullEvent = tracker.recordError(rawMessage = "null", fallback = "CalDAV sync failed.")
        assertThat(nullEvent.message).isEqualTo("CalDAV sync failed.")

        val throwableEvent = tracker.recordThrowable(
            throwable = IllegalStateException("ro", java.io.IOException("Socket reset by peer")),
            fallback = "Sync failed.",
        )
        assertThat(throwableEvent.message).isEqualTo("Sync failed. (IllegalStateException: ro; Socket reset by peer)")

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(throwableEvent.message).fetchSemanticsNodes().isNotEmpty()
        }
        val snackbarNode = composeRule.onNodeWithText(throwableEvent.message).assertIsDisplayed()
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
            composeRule.onAllNodesWithText(throwableEvent.message).fetchSemanticsNodes().isEmpty()
        }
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
