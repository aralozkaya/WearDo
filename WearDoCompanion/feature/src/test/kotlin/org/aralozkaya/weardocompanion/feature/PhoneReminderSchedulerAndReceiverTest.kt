package org.aralozkaya.weardocompanion.feature

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WearDoSyncRuntime
import org.aralozkaya.weardo.shared.sync.WearDoSyncWorker
import org.aralozkaya.weardo.shared.sync.WearSyncWorkConstants
import org.aralozkaya.weardocompanion.feature.alerts.BootCompletedReceiver
import org.aralozkaya.weardocompanion.feature.alerts.NotificationChannels
import org.aralozkaya.weardocompanion.feature.alerts.PhoneReminderScheduler
import org.aralozkaya.weardocompanion.feature.alerts.ReminderActionReceiver
import org.aralozkaya.weardocompanion.feature.alerts.ReminderAlarmReceiver
import org.aralozkaya.weardocompanion.feature.alerts.ReminderFallbackWorker
import org.aralozkaya.weardocompanion.feature.alerts.ReminderNotificationPoster
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler
import org.aralozkaya.weardocompanion.feature.di.DefaultWearDoAppContainer
import org.aralozkaya.weardocompanion.feature.di.WearDoReminderRuntime
import org.aralozkaya.weardocompanion.feature.di.createPhonePostSyncHook
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class PhoneReminderSchedulerAndReceiverTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val serverRule = MockWebServerRule()

    private val fixedNow = Instant.parse("2026-12-03T10:00:00Z")
    private lateinit var context: Application
    private lateinit var container: TestWearDoAppContainer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().build(),
        )
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        container = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            nowProvider = { fixedNow },
        )
        WearDoReminderRuntime.containerProvider = { container }
    }

    @After
    fun tearDown() {
        WearDoReminderRuntime.containerProvider = null
        container.close()
    }

    @Test
    fun scheduler_usesExactAlarmWhenPermitted_andFallsBackWithoutDoubleSchedulingWhenDenied() =
        runBlocking {
            val alarmManager = context.getSystemService(AlarmManager::class.java)!!
            val shadowAlarm = shadowOf(alarmManager)

            val task = TodoTask(
                id = "rem-task-1",
                uid = "uid-rem-1",
                collectionId = "local",
                summary = "Submit report",
                priority = 1,
                due = fixedNow.plusSeconds(3600),
                reminders = listOf(
                    TaskReminder(
                        id = "r1",
                        offsetMinutes = -15,
                        relation = ReminderRelation.END,
                        action = ReminderAction.DISPLAY,
                    ),
                ),
            )

            // Exact allowed -> AlarmManager exact only, no WorkManager job
            org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
            container.reminderScheduler.scheduleTaskReminders(task)
            assertThat(shadowAlarm.scheduledAlarms).hasSize(1)
            val exactAlarm = shadowAlarm.scheduledAlarms.single()
            assertThat(exactAlarm.triggerAtMs)
                .isEqualTo(fixedNow.plusSeconds(2700).toEpochMilli())
            assertThat(exactAlarm.windowLengthMs).isEqualTo(0L)
            assertThat(exactAlarm.isAllowWhileIdle).isTrue()
            assertThat(
                WorkManager.getInstance(context)
                    .getWorkInfosByTag(PhoneReminderScheduler.workTagForTask(task.id))
                    .get(),
            ).isEmpty()

            // Exact denied with AlarmManager available -> single inexact alarm, NO double WorkManager fallback
            container.reminderScheduler.cancelTaskReminders(task.id)
            org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(false)
            container.reminderScheduler.scheduleTaskReminders(task)
            assertThat(shadowAlarm.scheduledAlarms).hasSize(1)
            val inexactAlarm = shadowAlarm.scheduledAlarms.single()
            assertThat(inexactAlarm.windowLengthMs).isNotEqualTo(0L)
            assertThat(inexactAlarm.isAllowWhileIdle).isTrue()
            assertThat(
                WorkManager.getInstance(context)
                    .getWorkInfosByTag(PhoneReminderScheduler.workTagForTask(task.id))
                    .get(),
            ).isEmpty()

            // When AlarmManager is unavailable -> falls back to single WorkManager job
            container.reminderScheduler.cancelTaskReminders(task.id)
            val workOnlyScheduler = PhoneReminderScheduler(
                context = context,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
                alarmManagerProvider = { null },
            )
            workOnlyScheduler.scheduleTaskReminders(task)
            assertThat(shadowAlarm.scheduledAlarms).isEmpty()
            val fallbackWork = WorkManager.getInstance(context)
                .getWorkInfosByTag(PhoneReminderScheduler.workTagForTask(task.id))
                .get()
            assertThat(fallbackWork).hasSize(1)
        }

    @Test
    fun notificationChannels_routeHighPriorityToHighImportance_andStandardToDefault() {
        NotificationChannels.ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java)!!

        val priorityChannel = manager.getNotificationChannel(NotificationChannels.CHANNEL_PRIORITY_ALERTS)
        val standardChannel = manager.getNotificationChannel(NotificationChannels.CHANNEL_TASK_REMINDERS)
        assertThat(priorityChannel.importance).isEqualTo(NotificationManager.IMPORTANCE_HIGH)
        assertThat(standardChannel.importance).isEqualTo(NotificationManager.IMPORTANCE_DEFAULT)

        ReminderNotificationPoster.postReminderNotification(
            context = context,
            taskId = "notif-high",
            taskSummary = "Urgent alert",
            taskDescription = "Priority 1",
            reminderId = "r-high",
            isHighPriority = true,
        )
        ReminderNotificationPoster.postReminderNotification(
            context = context,
            taskId = "notif-std",
            taskSummary = "Normal reminder",
            taskDescription = null,
            reminderId = "r-std",
            isHighPriority = false,
        )

        val highNotif = shadowOf(manager).getNotification(
            ReminderNotificationPoster.notificationIdForTask("notif-high"),
        )
        val stdNotif = shadowOf(manager).getNotification(
            ReminderNotificationPoster.notificationIdForTask("notif-std"),
        )
        assertThat(highNotif.channelId).isEqualTo(NotificationChannels.CHANNEL_PRIORITY_ALERTS)
        assertThat(stdNotif.channelId).isEqualTo(NotificationChannels.CHANNEL_TASK_REMINDERS)
        assertThat(highNotif.actions).hasLength(2)
    }

    @Test
    fun receivers_completeMarksTaskCompleted_snoozeSchedules15m_andBootReschedules() =
        runBlocking {
            val task = container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "act-1",
                    uid = "uid-act-1",
                    collectionId = "local",
                    summary = "Action task",
                    priority = 2,
                    due = fixedNow.plusSeconds(7200),
                    reminders = listOf(
                        TaskReminder(id = "r-act", offsetMinutes = -30, relation = ReminderRelation.END),
                    ),
                ),
            )

            val alarmManager = context.getSystemService(AlarmManager::class.java)!!
            val shadowAlarm = shadowOf(alarmManager)

            // BootCompletedReceiver reschedules active task reminders
            BootCompletedReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            waitForCondition { shadowAlarm.scheduledAlarms.isNotEmpty() }
            assertThat(shadowAlarm.scheduledAlarms).isNotEmpty()

            // Snooze 15m schedules +15m alarm
            val snoozeIntent = Intent(ReminderActionReceiver.ACTION_SNOOZE_TASK).apply {
                putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, task.id)
                putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID, "r-act")
            }
            ReminderActionReceiver().onReceive(context, snoozeIntent)
            val expectedSnoozeMs = fixedNow.plusSeconds(15 * 60L).toEpochMilli()
            waitForCondition { shadowAlarm.scheduledAlarms.any { it.triggerAtMs == expectedSnoozeMs } }
            assertThat(shadowAlarm.scheduledAlarms.any { it.triggerAtMs == expectedSnoozeMs }).isTrue()

            // Complete marks task COMPLETED
            val completeIntent = Intent(ReminderActionReceiver.ACTION_COMPLETE_TASK).apply {
                putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, task.id)
            }
            ReminderActionReceiver().onReceive(context, completeIntent)
            waitForCondition {
                kotlinx.coroutines.runBlocking {
                    container.taskRepository.getTask(task.id)?.status == TaskStatus.COMPLETED
                }
            }
            val updated = container.taskRepository.getTask(task.id)!!
            assertThat(updated.status).isEqualTo(TaskStatus.COMPLETED)
        }

    @Test
    fun scheduler_avoidsHashCollisions_andCancelsPersistedAlarmsAcrossRestart() = runBlocking {
        val alarmManager = context.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)

        // "Aa" and "BB" have identical String.hashCode(); neither requestCodes nor PendingIntents nor notifIds may collide.
        assertThat(PhoneReminderScheduler.requestCodeFor("Aa", "BB"))
            .isNotEqualTo(PhoneReminderScheduler.requestCodeFor("BB", "Aa"))
        assertThat(ReminderNotificationPoster.notificationIdForTask("Aa"))
            .isNotEqualTo(ReminderNotificationPoster.notificationIdForTask("BB"))

        val firstScheduler = PhoneReminderScheduler(context, Dispatchers.IO, nowProvider = { fixedNow })
        firstScheduler.scheduleTaskReminders(
            TodoTask(
                id = "Aa",
                uid = "uid-Aa",
                collectionId = "local",
                summary = "Task Aa",
                due = fixedNow.plusSeconds(3600),
                reminders = listOf(TaskReminder(id = "BB", offsetMinutes = -10, relation = ReminderRelation.END)),
            ),
        )
        firstScheduler.scheduleTaskReminders(
            TodoTask(
                id = "BB",
                uid = "uid-BB",
                collectionId = "local",
                summary = "Task BB",
                due = fixedNow.plusSeconds(7200),
                reminders = listOf(TaskReminder(id = "Aa", offsetMinutes = -10, relation = ReminderRelation.END)),
            ),
        )
        assertThat(shadowAlarm.scheduledAlarms).hasSize(2)

        // Simulate process restart with a brand-new PhoneReminderScheduler instance
        val restartedScheduler = PhoneReminderScheduler(context, Dispatchers.IO, nowProvider = { fixedNow })
        restartedScheduler.cancelTaskReminders("Aa")

        assertThat(shadowAlarm.scheduledAlarms).hasSize(1)
        val remainingIntent = shadowOf(shadowAlarm.scheduledAlarms.single().operation).savedIntent
        assertThat(remainingIntent.getStringExtra(ReminderAlarmReceiver.EXTRA_TASK_ID)).isEqualTo("BB")

        // syncSchedules(emptyList()) on a fresh restarted instance also cancels remaining persisted alarms
        val restartedScheduler2 = PhoneReminderScheduler(context, Dispatchers.IO, nowProvider = { fixedNow })
        restartedScheduler2.syncSchedules(emptyList())
        assertThat(shadowAlarm.scheduledAlarms).isEmpty()
    }

    @Test
    fun receivers_skipDeletedTaskAndRemovedReminder_andSnoozeCancelsWorkFallback() = runBlocking {
        val notifManager = context.getSystemService(NotificationManager::class.java)!!
        val shadowNotif = shadowOf(notifManager)

        // 1. Deleted task -> ReminderAlarmReceiver and ReminderFallbackWorker must NOT post notification
        ReminderAlarmReceiver().onReceive(
            context,
            Intent(context, ReminderAlarmReceiver::class.java).apply {
                putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, "deleted-task-id")
                putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID, "rem-deleted")
            },
        )
        container.awaitIdleReceivers()
        assertThat(shadowNotif.allNotifications).isEmpty()

        val deletedWorker = TestListenableWorkerBuilder<ReminderFallbackWorker>(context)
            .setInputData(
                workDataOf(
                    ReminderAlarmReceiver.EXTRA_TASK_ID to "deleted-task-id",
                    ReminderAlarmReceiver.EXTRA_REMINDER_ID to "rem-deleted",
                ),
            )
            .build()
        deletedWorker.doWork()
        assertThat(shadowNotif.allNotifications).isEmpty()

        // 2. Active task whose reminder was removed -> must NOT post notification for removed reminderId
        val activeTask = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "active-rem-check",
                uid = "uid-active-rem-check",
                collectionId = "local",
                summary = "Active task",
                due = fixedNow.plusSeconds(3600),
                reminders = listOf(TaskReminder(id = "current-rem", offsetMinutes = -15, relation = ReminderRelation.END)),
            ),
        )
        ReminderAlarmReceiver().onReceive(
            context,
            Intent(context, ReminderAlarmReceiver::class.java).apply {
                putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, activeTask.id)
                putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID, "removed-old-rem")
            },
        )
        container.awaitIdleReceivers()
        assertThat(shadowNotif.allNotifications).isEmpty()

        val removedRemWorker = TestListenableWorkerBuilder<ReminderFallbackWorker>(context)
            .setInputData(
                workDataOf(
                    ReminderAlarmReceiver.EXTRA_TASK_ID to activeTask.id,
                    ReminderAlarmReceiver.EXTRA_REMINDER_ID to "removed-old-rem",
                ),
            )
            .build()
        removedRemWorker.doWork()
        assertThat(shadowNotif.allNotifications).isEmpty()

        // 3. ACTION_SNOOZE_TASK cancels pending WorkManager fallback for the original reminder
        val wm = WorkManager.getInstance(context)
        val req = OneTimeWorkRequestBuilder<ReminderFallbackWorker>()
            .setInitialDelay(10, java.util.concurrent.TimeUnit.MINUTES)
            .addTag(PhoneReminderScheduler.workTagForTask(activeTask.id))
            .build()
        wm.enqueueUniqueWork(
            PhoneReminderScheduler.uniqueWorkName(activeTask.id, "current-rem"),
            androidx.work.ExistingWorkPolicy.REPLACE,
            req,
        ).result.get()

        ReminderActionReceiver().onReceive(
            context,
            Intent(ReminderActionReceiver.ACTION_SNOOZE_TASK).apply {
                putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, activeTask.id)
                putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID, "current-rem")
            },
        )
        waitForCondition {
            wm.getWorkInfosForUniqueWork(PhoneReminderScheduler.uniqueWorkName(activeTask.id, "current-rem"))
                .get()
                .all { it.state == WorkInfo.State.CANCELLED }
        }
        val afterSnoozeInfos = wm.getWorkInfosForUniqueWork(
            PhoneReminderScheduler.uniqueWorkName(activeTask.id, "current-rem"),
        ).get()
        assertThat(afterSnoozeInfos.all { it.state == WorkInfo.State.CANCELLED }).isTrue()
    }

    @Test
    fun completeAction_preservesCancelledTaskStatus() = runBlocking {
        val cancelled = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "cancelled-phone-1",
                uid = "uid-cancelled-phone-1",
                collectionId = "local",
                summary = "Cancelled Phone Task",
                status = TaskStatus.CANCELLED,
                due = fixedNow.plusSeconds(1800),
                reminders = listOf(TaskReminder(id = "rem-cp1", offsetMinutes = 0, relation = ReminderRelation.END)),
            ),
        )

        val completeIntent = Intent(ReminderActionReceiver.ACTION_COMPLETE_TASK).apply {
            putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, cancelled.id)
            putExtra(
                ReminderActionReceiver.EXTRA_NOTIFICATION_ID,
                ReminderNotificationPoster.notificationIdForTask(cancelled.id),
            )
        }
        ReminderActionReceiver().onReceive(context, completeIntent)
        container.awaitIdleReceivers()

        val reloaded = container.taskRepository.getTask(cancelled.id)
        assertThat(reloaded?.status).isEqualTo(TaskStatus.CANCELLED)
        assertThat(reloaded?.completedAt).isNull()
    }

    private fun waitForCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }
    }

    @Test
    fun phoneReminderScheduler_concurrentScheduleAndCancel_leavesZeroOrphanAlarms() = runBlocking {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val alarmManager = context.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)

        var scheduleEntered = CompletableDeferred<Unit>()
        var releaseSchedule = CompletableDeferred<Unit>()
        var cancelDispatched = CompletableDeferred<Unit>()
        val gatedScheduler = PhoneReminderScheduler(
            context = context,
            ioDispatcher = Dispatchers.Default,
            nowProvider = {
                val entered = scheduleEntered
                if (!entered.isCompleted) {
                    entered.complete(Unit)
                    runBlocking { releaseSchedule.await() }
                }
                fixedNow
            },
        )
        val task = TodoTask(
            id = "race-phone-rem-1",
            uid = "uid-race-phone-rem-1",
            collectionId = "local",
            summary = "Race Task",
            due = fixedNow.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r1", offsetMinutes = -15, relation = ReminderRelation.END)),
        )

        repeat(5) {
            scheduleEntered = CompletableDeferred()
            releaseSchedule = CompletableDeferred()
            cancelDispatched = CompletableDeferred()
            val scheduleJob = async(Dispatchers.Default) {
                gatedScheduler.scheduleTaskReminders(task)
            }
            scheduleEntered.await()
            val cancelJob = async(Dispatchers.Default) {
                cancelDispatched.complete(Unit)
                gatedScheduler.cancelTaskReminders(task.id)
            }
            cancelDispatched.await()
            // Give the cancel coroutine a deterministic turn to block on scheduleMutex while schedule is paused.
            kotlinx.coroutines.yield()
            assertThat(cancelJob.isCompleted).isFalse()
            releaseSchedule.complete(Unit)
            awaitAll(scheduleJob, cancelJob)
            assertThat(shadowAlarm.scheduledAlarms).isEmpty()
        }
    }

    @Test
    fun syncSchedules_preservesActiveFutureSnooze_andCancelsWhenCompletedOrRemoved(): Unit = runBlocking {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val alarmManager = context.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)

        var currentNow = fixedNow
        val scheduler = PhoneReminderScheduler(
            context = context,
            ioDispatcher = Dispatchers.IO,
            nowProvider = { currentNow },
        )
        val task = TodoTask(
            id = "snooze-keep-phone-1",
            uid = "uid-snooze-keep-phone-1",
            collectionId = "local",
            summary = "Snoozed Phone Task",
            due = fixedNow.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-orig", offsetMinutes = -15, relation = ReminderRelation.END)),
        )

        scheduler.scheduleSnooze(task, snoozeMinutes = 15)
        val expectedSnoozeMs = fixedNow.plusSeconds(15 * 60L).toEpochMilli()
        val expectedValarmMs = fixedNow.plusSeconds(2700L).toEpochMilli()
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(expectedSnoozeMs)

        // Subsequent syncSchedules must preserve active snooze alongside regular VALARM reminder
        scheduler.syncSchedules(listOf(task))
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs })
            .containsExactly(expectedSnoozeMs, expectedValarmMs)

        // Completing the task cancels both regular reminder and active snooze
        scheduler.syncSchedules(listOf(task.copy(status = TaskStatus.COMPLETED)))
        assertThat(shadowAlarm.scheduledAlarms).isEmpty()

        // Re-snooze and then syncSchedules(emptyList()) -> cancels snooze too
        scheduler.scheduleSnooze(task, snoozeMinutes = 15)
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(expectedSnoozeMs)
        scheduler.syncSchedules(emptyList())
        assertThat(shadowAlarm.scheduledAlarms).isEmpty()

        // Overdue UNDELIVERED snooze (now >= snoozeAt, not yet delivered) is preserved across syncSchedules
        scheduler.scheduleSnooze(task, snoozeMinutes = 15)
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(expectedSnoozeMs)
        currentNow = fixedNow.plusSeconds(16 * 60L)
        scheduler.syncSchedules(listOf(task))
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs })
            .containsExactly(expectedSnoozeMs, expectedValarmMs)

        // Once delivered, markReminderDelivered clears the overdue snooze
        scheduler.markReminderDelivered(task.id, org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator.snoozeReminderId(task.id))
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(expectedValarmMs)

        // Overdue UNDELIVERED regular reminder is preserved until delivered or removed
        currentNow = fixedNow.plusSeconds(46 * 60L)
        scheduler.syncSchedules(listOf(task))
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(expectedValarmMs)
        scheduler.markReminderDelivered(task.id, "r-orig")
        assertThat(shadowAlarm.scheduledAlarms).isEmpty()
    }

    @Test
    fun worker_defaultContainer_schedulesAlarm(): Unit = runBlocking {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val alarmManager = context.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)

        val defaultContainer = DefaultWearDoAppContainer(
            context = context,
            ioDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Main.immediate,
            calDavClientOverride = org.aralozkaya.weardo.shared.caldav.CalDavClient(
                ioDispatcher = Dispatchers.IO,
                allowInsecureHttp = true,
            ),
            credentialStoreOverride = org.aralozkaya.weardo.shared.data.repository.InMemoryCredentialStore(),
        )
        val server = serverRule.server
        val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
        defaultContainer.settingsRepository.updateSyncConfig {
            SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/.well-known/caldav").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(collectionUrl),
                relayFallbackEnabled = false,
            )
        }

        val futureDue = Instant.now().plusSeconds(7200)
        val dueIcs = futureDue.toString()
            .replace("-", "")
            .replace(":", "")
            .replace(Regex("\\.\\d+Z$"), "Z")
        val reportBody = """<?xml version="1.0" encoding="utf-8" ?>
<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
  <D:response>
    <D:href>/dav/calendars/alice/tasks/uid-bg-rem-1.ics</D:href>
    <D:propstat>
      <D:prop>
        <D:getetag>"bg-e1"</D:getetag>
        <C:calendar-data>BEGIN:VCALENDAR
VERSION:2.0
PRODID:-//Test//EN
BEGIN:VTODO
UID:uid-bg-rem-1
DTSTAMP:20261203T100000Z
DUE:$dueIcs
SUMMARY:Background Pulled Reminder Task
PRIORITY:1
STATUS:NEEDS-ACTION
BEGIN:VALARM
ACTION:DISPLAY
DESCRIPTION:Background reminder
TRIGGER:-PT15M
END:VALARM
END:VTODO
END:VCALENDAR</C:calendar-data>
      </D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
</D:multistatus>"""
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .addHeader("Content-Type", "application/xml; charset=utf-8")
                .body(reportBody)
                .build(),
        )

        WearDoSyncRuntime.coordinatorProvider = { defaultContainer.syncCoordinator }
        try {
            val worker = TestListenableWorkerBuilder<WearDoSyncWorker>(context)
                .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to SyncTrigger.PERIODIC.name))
                .build()
            val result = worker.doWork()
            assertThat(result).isEqualTo(ListenableWorker.Result.success())
            assertThat(shadowAlarm.scheduledAlarms).hasSize(1)
            val scheduledIntent = shadowOf(shadowAlarm.scheduledAlarms.single().operation).savedIntent
            assertThat(scheduledIntent.getStringExtra(ReminderAlarmReceiver.EXTRA_TASK_ID))
                .isEqualTo("uid-bg-rem-1")

            // Follow-up background sync when remote deletes the task cancels the alarm
            server.enqueue(
                MockResponse.Builder()
                    .code(207)
                    .addHeader("Content-Type", "application/xml; charset=utf-8")
                    .body("""<D:multistatus xmlns:D="DAV:"/>""")
                    .build(),
            )
            val secondWorker = TestListenableWorkerBuilder<WearDoSyncWorker>(context)
                .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to SyncTrigger.PERIODIC.name))
                .build()
            assertThat(secondWorker.doWork()).isEqualTo(ListenableWorker.Result.success())
            assertThat(shadowAlarm.scheduledAlarms).isEmpty()
        } finally {
            WearDoSyncRuntime.coordinatorProvider = null
        }
    }

    @Test
    fun createPhonePostSyncHook_handlesPartialConflict_localOnly_andFailure(): Unit = runBlocking {
        var syncSchedulesCount = 0
        val countingScheduler = object : ReminderScheduler by container.reminderScheduler {
            override suspend fun syncSchedules(tasks: List<TodoTask>) {
                syncSchedulesCount++
                container.reminderScheduler.syncSchedules(tasks)
            }
        }
        val hook = createPhonePostSyncHook(
            taskRepository = container.taskRepository,
            settingsRepository = container.settingsRepository,
            reminderScheduler = countingScheduler,
        )

        container.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.LOCAL_ONLY)
        }
        hook.onSyncCompleted(SyncTrigger.PERIODIC, SyncOutcome.Failure("Network error", retryable = true))
        assertThat(syncSchedulesCount).isEqualTo(0)

        hook.onSyncCompleted(SyncTrigger.PERIODIC, SyncOutcome.Success(0, 0, 0))
        assertThat(syncSchedulesCount).isEqualTo(0)

        hook.onSyncCompleted(SyncTrigger.COMPANION_RELAY, SyncOutcome.Success(0, 1, 0))
        assertThat(syncSchedulesCount).isEqualTo(1)

        hook.onSyncCompleted(SyncTrigger.PERIODIC, SyncOutcome.PartialConflict(conflictCount = 1, message = "1 conflict"))
        assertThat(syncSchedulesCount).isEqualTo(2)

        // Direct CalDAV Failure still reconciles reminders because partial progress may have committed
        container.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.DIRECT_CALDAV, serverUrl = "https://cal.example.com/dav/")
        }
        hook.onSyncCompleted(SyncTrigger.PERIODIC, SyncOutcome.Failure("Partial failure", retryable = true))
        assertThat(syncSchedulesCount).isEqualTo(3)
    }

    @Test
    fun fallbackWorker_andBootReceiver_suppressRemindersInBridgeMode(): Unit = runBlocking {
        val alarmManager = context.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)
        val notifManager = context.getSystemService(NotificationManager::class.java)!!

        container.settingsRepository.updateSyncConfig { SyncConfig(mode = SyncMode.DAVX5_PROVIDER) }
        val task = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "bridge-rem-1",
                uid = "uid-bridge-rem-1",
                collectionId = "local",
                summary = "Should not notify",
                due = fixedNow.plusSeconds(3600),
                reminders = listOf(TaskReminder(id = "br-1", offsetMinutes = -15, relation = ReminderRelation.END)),
            ),
        )
        BootCompletedReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        container.awaitIdleReceivers()
        assertThat(shadowAlarm.scheduledAlarms).isEmpty()

        val worker = TestListenableWorkerBuilder<ReminderFallbackWorker>(context)
            .setInputData(
                workDataOf(
                    ReminderAlarmReceiver.EXTRA_TASK_ID to task.id,
                    ReminderAlarmReceiver.EXTRA_REMINDER_ID to "br-1",
                    ReminderAlarmReceiver.EXTRA_IS_HIGH_PRIORITY to false,
                ),
            )
            .build()
        assertThat(worker.doWork()).isEqualTo(ListenableWorker.Result.success())
        assertThat(shadowOf(notifManager).allNotifications).isEmpty()
    }

    @Test
    fun completeIfOpen_repeatedOverlappingCompletes_neverReopensTask(): Unit = runBlocking {
        val task = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "idem-complete-1",
                uid = "uid-idem-complete-1",
                collectionId = "local",
                summary = "Complete me once",
            ),
        )
        val results = (1..4).map {
            async(Dispatchers.Default) { container.taskRepository.completeIfOpen(task.id) }
        }.awaitAll()
        assertThat(results.filterNotNull()).hasSize(1)
        assertThat(container.taskRepository.getTask(task.id)?.status).isEqualTo(TaskStatus.COMPLETED)
    }

    @Test
    fun defaultContainer_rejectsCredSaveWhenStoreUnavailable(): Unit = runBlocking {
        val unavailable = org.aralozkaya.weardocompanion.feature.di.UnavailableCredentialStore(
            SecurityException("AndroidKeyStore unavailable"),
        )
        val containerUnavailable = DefaultWearDoAppContainer(
            context = context,
            ioDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Main.immediate,
            credentialStoreOverride = unavailable,
        )
        // Local-only mode still works
        containerUnavailable.settingsRepository.updateSyncConfig { SyncConfig(mode = SyncMode.LOCAL_ONLY) }
        assertThat(containerUnavailable.settingsRepository.getSyncConfig().mode).isEqualTo(SyncMode.LOCAL_ONLY)

        // Saving account credentials must throw instead of silently persisting into volatile memory
        val result = runCatching {
            containerUnavailable.settingsRepository.updateSyncConfig {
                SyncConfig(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = "https://cal.example.com/dav/",
                    username = "alice",
                    password = "secret",
                )
            }
        }
        assertThat(result.isFailure).isTrue()
        val thrown = result.exceptionOrNull()!!
        assertThat(thrown).isInstanceOf(IllegalStateException::class.java)
        assertThat(thrown.message).contains("Secure credential storage is unavailable")
        val causalChain = generateSequence(thrown) { it.cause }.toList()
        assertThat(causalChain.any { it is SecurityException }).isTrue()
    }

    @Test
    fun staleDeliveryCallback_doesNotCancelRescheduledAlarm_andFallbackWorkerPostsWithoutSelfCancel(): Unit =
        runBlocking {
            org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
            val alarmManager = context.getSystemService(AlarmManager::class.java)!!
            val shadowAlarm = shadowOf(alarmManager)
            val notifManager = context.getSystemService(NotificationManager::class.java)!!

            val task = container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "stale-cb-1",
                    uid = "uid-stale-cb-1",
                    collectionId = "local",
                    summary = "Rescheduled reminder",
                    due = fixedNow.plusSeconds(7200),
                    reminders = listOf(
                        TaskReminder(id = "r-move", offsetMinutes = -15, relation = ReminderRelation.END),
                    ),
                ),
            )
            val oldTriggerMs = fixedNow.plusSeconds(3600).toEpochMilli()
            container.reminderScheduler.scheduleTaskReminders(task)
            val newTriggerMs = fixedNow.plusSeconds(7200 - 900).toEpochMilli()
            assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(newTriggerMs)

            // Late alarm callback for old trigger timestamp must NOT clear or cancel the replacement alarm or post
            ReminderAlarmReceiver().onReceive(
                context,
                Intent(context, ReminderAlarmReceiver::class.java).apply {
                    putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, task.id)
                    putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID, "r-move")
                    putExtra(ReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS, oldTriggerMs)
                },
            )
            container.awaitIdleReceivers()
            assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(newTriggerMs)
            assertThat(shadowOf(notifManager).allNotifications).isEmpty()

            // Stale fallback worker skips posting
            val staleWorker = TestListenableWorkerBuilder<ReminderFallbackWorker>(context)
                .setInputData(
                    workDataOf(
                        ReminderAlarmReceiver.EXTRA_TASK_ID to task.id,
                        ReminderAlarmReceiver.EXTRA_REMINDER_ID to "r-move",
                        ReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS to oldTriggerMs,
                    ),
                )
                .build()
            assertThat(staleWorker.doWork()).isEqualTo(ListenableWorker.Result.success())
            assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(newTriggerMs)
            assertThat(shadowOf(notifManager).allNotifications).isEmpty()

            // Register matching unique work so cancelWork = false vs true is observable
            val wm = WorkManager.getInstance(context)
            val workName = PhoneReminderScheduler.uniqueWorkName(task.id, "r-move")
            val registeredReq = OneTimeWorkRequestBuilder<ReminderFallbackWorker>()
                .setInitialDelay(10, java.util.concurrent.TimeUnit.MINUTES)
                .addTag(PhoneReminderScheduler.workTagForTask(task.id))
                .build()
            wm.enqueueUniqueWork(workName, androidx.work.ExistingWorkPolicy.REPLACE, registeredReq).result.get()
            assertThat(wm.getWorkInfosForUniqueWork(workName).get().single().state)
                .isEqualTo(WorkInfo.State.ENQUEUED)

            // Matching fallback worker posts cleanly, clears alarm tracking, and leaves unique work uncancelled
            val currentWorker = TestListenableWorkerBuilder<ReminderFallbackWorker>(context)
                .setInputData(
                    workDataOf(
                        ReminderAlarmReceiver.EXTRA_TASK_ID to task.id,
                        ReminderAlarmReceiver.EXTRA_REMINDER_ID to "r-move",
                        ReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS to newTriggerMs,
                    ),
                )
                .build()
            assertThat(currentWorker.doWork()).isEqualTo(ListenableWorker.Result.success())
            assertThat(shadowOf(notifManager).allNotifications).hasSize(1)
            assertThat(shadowAlarm.scheduledAlarms).isEmpty()
            assertThat(wm.getWorkInfosForUniqueWork(workName).get().single().state)
                .isEqualTo(WorkInfo.State.ENQUEUED)
        }

    @Test
    fun importedSnoozePrefixedUidReminder_deliversOnAlarmAndFallback_andPreservesSnoozeValidation(): Unit =
        runBlocking {
            org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
            val alarmManager = context.getSystemService(AlarmManager::class.java)!!
            val shadowAlarm = shadowOf(alarmManager)
            val notifManager = context.getSystemService(NotificationManager::class.java)!!
            val shadowNotif = shadowOf(notifManager)

            val futureDue = fixedNow.plusSeconds(7200)
            val dueIcs = futureDue.toString()
                .replace("-", "")
                .replace(":", "")
                .replace(Regex("\\.\\d+Z$"), "Z")

            val alarmIcs = """
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//Test//EN
                BEGIN:VTODO
                UID:snooze_demo
                DTSTAMP:20261203T100000Z
                DUE:$dueIcs
                SUMMARY:Imported snooze-prefixed alarm
                STATUS:NEEDS-ACTION
                BEGIN:VALARM
                ACTION:DISPLAY
                DESCRIPTION:Alarm check
                TRIGGER:-PT15M
                END:VALARM
                END:VTODO
                END:VCALENDAR
            """.trimIndent()
            val parsed = org.aralozkaya.weardo.shared.caldav.IcsCodec.parseTasks(alarmIcs)
            assertThat(parsed).hasSize(1)
            assertThat(parsed.single().reminders.single().id).isEqualTo("snooze_demo-alarm-0")

            container.taskRepository.importTasks(parsed, "local")
            val importedTask = container.taskRepository.getTask(parsed.single().id)!!
            container.reminderScheduler.syncSchedules(listOf(importedTask))
            assertThat(shadowAlarm.scheduledAlarms).hasSize(1)
            val scheduledIntent = shadowOf(shadowAlarm.scheduledAlarms.single().operation).savedIntent
            assertThat(scheduledIntent.getStringExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID))
                .isEqualTo("snooze_demo-alarm-0")
            assertThat(scheduledIntent.getBooleanExtra(ReminderAlarmReceiver.EXTRA_IS_SNOOZE, true))
                .isFalse()

            // AlarmManager delivery posts notification for regular reminder even though ID starts with "snooze_"
            ReminderAlarmReceiver().onReceive(context, scheduledIntent)
            container.awaitIdleReceivers()
            assertThat(shadowNotif.allNotifications).hasSize(1)
            assertThat(shadowAlarm.scheduledAlarms).isEmpty()

            // Fallback WorkManager delivery for another snooze-prefixed imported UID also posts cleanly
            notifManager.cancelAll()
            val workIcs = alarmIcs.replace("UID:snooze_demo", "UID:snooze_demo_work")
            val parsedWork = org.aralozkaya.weardo.shared.caldav.IcsCodec.parseTasks(workIcs)
            container.taskRepository.importTasks(parsedWork, "local")
            val importedWorkTask = container.taskRepository.getTask(parsedWork.single().id)!!
            val fallbackScheduler = PhoneReminderScheduler(
                context = context,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
                alarmManagerProvider = { null },
            )
            fallbackScheduler.syncSchedules(listOf(importedWorkTask))
            val workName = PhoneReminderScheduler.uniqueWorkName(
                importedWorkTask.id,
                importedWorkTask.reminders.single().id,
                isSnooze = false,
            )
            val enqueuedInfo = WorkManager.getInstance(context).getWorkInfosForUniqueWork(workName).get().single()
            assertThat(enqueuedInfo.state).isEqualTo(WorkInfo.State.ENQUEUED)

            val expectedTriggerMs = fixedNow.plusSeconds(7200 - 900).toEpochMilli()
            val fallbackWorker = TestListenableWorkerBuilder<ReminderFallbackWorker>(context)
                .setInputData(
                    workDataOf(
                        ReminderAlarmReceiver.EXTRA_TASK_ID to importedWorkTask.id,
                        ReminderAlarmReceiver.EXTRA_REMINDER_ID to importedWorkTask.reminders.single().id,
                        ReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS to expectedTriggerMs,
                        ReminderAlarmReceiver.EXTRA_IS_SNOOZE to false,
                    ),
                )
                .build()
            assertThat(fallbackWorker.doWork()).isEqualTo(ListenableWorker.Result.success())
            assertThat(shadowNotif.allNotifications).hasSize(1)

            // Real snooze scheduling still validates its snooze timestamp
            notifManager.cancelAll()
            container.reminderScheduler.scheduleSnooze(importedTask, snoozeMinutes = 15)
            val snoozeIntent = shadowOf(shadowAlarm.scheduledAlarms.single().operation).savedIntent
            assertThat(snoozeIntent.getBooleanExtra(ReminderAlarmReceiver.EXTRA_IS_SNOOZE, false)).isTrue()
            val snoozeTriggerMs = snoozeIntent.getLongExtra(ReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS, -1L)
            assertThat(snoozeTriggerMs).isGreaterThan(0L)

            val staleSnoozeIntent = Intent(snoozeIntent).apply {
                putExtra(ReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS, snoozeTriggerMs - 60_000L)
            }
            ReminderAlarmReceiver().onReceive(context, staleSnoozeIntent)
            container.awaitIdleReceivers()
            assertThat(shadowNotif.allNotifications).isEmpty()
            assertThat(shadowAlarm.scheduledAlarms).hasSize(1)

            ReminderAlarmReceiver().onReceive(context, snoozeIntent)
            container.awaitIdleReceivers()
            assertThat(shadowNotif.allNotifications).hasSize(1)
            assertThat(shadowAlarm.scheduledAlarms).isEmpty()
        }
}
