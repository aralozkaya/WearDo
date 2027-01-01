package org.aralozkaya.weardo.feature

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.feature.alerts.WatchBootCompletedReceiver
import org.aralozkaya.weardo.feature.alerts.WatchNotificationChannels
import org.aralozkaya.weardo.feature.alerts.WatchReminderActionReceiver
import org.aralozkaya.weardo.feature.alerts.WatchReminderAlarmReceiver
import org.aralozkaya.weardo.feature.alerts.WatchReminderNotificationPoster
import org.aralozkaya.weardo.feature.alerts.WatchReminderScheduler
import org.aralozkaya.weardo.feature.di.WearDoWatchRuntime
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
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
class WatchReminderSchedulerAndReceiverTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var container: TestWearDoWatchContainer
    private val fixedNow = Instant.parse("2026-12-03T10:00:00Z")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().build(),
        )
        container = TestWearDoWatchContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            nowProvider = { fixedNow },
        )
        WearDoWatchRuntime.containerProvider = { container }
        WatchNotificationChannels.ensureChannels(context)
    }

    @After
    fun tearDown() {
        WearDoWatchRuntime.containerProvider = null
        container.close()
    }

    @Test
    fun priorityTask_schedulesExactAlarm_andFiringPostsImportanceHighNotification(): Unit = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val task = TodoTask(
            id = "urgent-1",
            uid = "uid-urgent-1",
            collectionId = "local",
            summary = "Lock Door",
            priority = 1,
            due = fixedNow.plusSeconds(3600),
            reminders = listOf(
                TaskReminder(
                    id = "rem-1",
                    offsetMinutes = -15,
                    relation = ReminderRelation.END,
                    action = ReminderAction.DISPLAY,
                ),
            ),
            updatedAt = fixedNow,
        )
        container.taskRepository.upsertLocalTask(task)
        container.reminderScheduler.scheduleTaskReminders(task)

        val shadowAlarm = shadowOf(alarmManager)
        assertThat(shadowAlarm.scheduledAlarms).hasSize(1)
        val scheduled = shadowAlarm.scheduledAlarms.first()
        assertThat(scheduled.triggerAtMs).isEqualTo(fixedNow.plusSeconds(2700).toEpochMilli())

        // Fire the scheduled alarm
        val fireIntent = shadowOf(scheduled.operation).savedIntent
        WatchReminderAlarmReceiver().onReceive(context, fireIntent)
        container.awaitIdleReceivers()

        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)
        assertThat(shadowNm.allNotifications).hasSize(1)
        val posted = shadowNm.allNotifications.first()
        assertThat(posted.channelId).isEqualTo(WatchNotificationChannels.CHANNEL_PRIORITY_ALERTS)
        assertThat(posted.actions.map { it.title.toString() }).containsExactly("Complete", "Snooze 15m")
    }

    @Test
    fun deniedPostNotifications_postsZeroNotifications_withoutSecurityException(): Unit = runBlocking {
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val task = TodoTask(
            id = "denied-1",
            uid = "uid-denied-1",
            collectionId = "local",
            summary = "Silent Alert",
            priority = 1,
            due = fixedNow.plusSeconds(1800),
            reminders = listOf(TaskReminder(id = "r1", offsetMinutes = 0, relation = ReminderRelation.END)),
            updatedAt = fixedNow,
        )
        container.taskRepository.upsertLocalTask(task)
        WatchReminderNotificationPoster.postReminderNotification(
            context = context,
            taskId = task.id,
            taskSummary = task.summary,
            taskDescription = null,
            reminderId = "r1",
            isHighPriority = true,
        )
        val nm = context.getSystemService(NotificationManager::class.java)
        assertThat(shadowOf(nm).allNotifications).isEmpty()
    }

    @Test
    fun exactAlarmDenied_fallsBackToInexactAlarm_withoutWorkManagerDuplicate(): Unit = runBlocking {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val task = TodoTask(
            id = "inexact-1",
            uid = "uid-inexact-1",
            collectionId = "local",
            summary = "Inexact Task",
            due = fixedNow.plusSeconds(1800),
            reminders = listOf(TaskReminder(id = "r1", offsetMinutes = 0, relation = ReminderRelation.END)),
            updatedAt = fixedNow,
        )
        container.reminderScheduler.scheduleTaskReminders(task)
        assertThat(shadowOf(alarmManager).scheduledAlarms).hasSize(1)
        val workInfos = WorkManager.getInstance(context)
            .getWorkInfosByTag(WatchReminderScheduler.workTagForTask(task.id))
            .get()
        assertThat(workInfos).isEmpty()
    }

    @Test
    fun completeAndSnoozeActions_updateTaskAndReschedule_andSafeOnDeletedTask(): Unit = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val t1 = TodoTask(
            id = "act-1",
            uid = "uid-act-1",
            collectionId = "local",
            summary = "Call Mom",
            priority = 2,
            due = fixedNow.plusSeconds(1800),
            reminders = listOf(TaskReminder(id = "rem-1", offsetMinutes = 0, relation = ReminderRelation.END)),
            updatedAt = fixedNow,
        )
        container.taskRepository.upsertLocalTask(t1)
        WatchReminderNotificationPoster.postReminderNotification(
            context = context,
            taskId = t1.id,
            taskSummary = t1.summary,
            taskDescription = null,
            reminderId = "rem-1",
            isHighPriority = true,
        )

        val nm = context.getSystemService(NotificationManager::class.java)
        val posted = shadowOf(nm).allNotifications.single()
        val snoozeIntent = shadowOf(posted.actions[1].actionIntent).savedIntent
        WatchReminderActionReceiver().onReceive(context, snoozeIntent)
        container.awaitIdleReceivers()

        assertThat(shadowOf(nm).allNotifications).isEmpty()
        assertThat(shadowOf(alarmManager).scheduledAlarms).hasSize(1)

        // Complete action
        WatchReminderNotificationPoster.postReminderNotification(
            context = context,
            taskId = t1.id,
            taskSummary = t1.summary,
            taskDescription = null,
            reminderId = "rem-1",
            isHighPriority = true,
        )
        val posted2 = shadowOf(nm).allNotifications.single()
        val completeIntent = shadowOf(posted2.actions[0].actionIntent).savedIntent
        WatchReminderActionReceiver().onReceive(context, completeIntent)
        container.awaitIdleReceivers()

        assertThat(container.taskRepository.getTask(t1.id)?.status).isEqualTo(TaskStatus.COMPLETED)
        assertThat(shadowOf(nm).allNotifications).isEmpty()
        assertThat(shadowOf(alarmManager).scheduledAlarms).isEmpty()

        // Snooze on deleted task does not recreate task or crash
        container.taskRepository.deleteLocalTask(t1.id)
        WatchReminderActionReceiver().onReceive(context, snoozeIntent)
        container.awaitIdleReceivers()
        assertThat(container.taskRepository.getTask(t1.id)).isNull()
    }

    @Test
    fun multipleValarms_haveUniqueRequestCodes_andCompletedTaskSuppressed_andBootReschedulesOnlyActive(): Unit = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val active1 = TodoTask(
            id = "multi-1",
            uid = "uid-multi-1",
            collectionId = "local",
            summary = "Two Alarms",
            due = fixedNow.plusSeconds(7200),
            reminders = listOf(
                TaskReminder(id = "r-60", offsetMinutes = -60, relation = ReminderRelation.END),
                TaskReminder(id = "r-5", offsetMinutes = -5, relation = ReminderRelation.END),
            ),
            updatedAt = fixedNow,
        )
        val active2 = TodoTask(
            id = "active-2",
            uid = "uid-active-2",
            collectionId = "local",
            summary = "One Alarm",
            due = fixedNow.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-0", offsetMinutes = 0, relation = ReminderRelation.END)),
            updatedAt = fixedNow,
        )
        val completed = TodoTask(
            id = "done-1",
            uid = "uid-done-1",
            collectionId = "local",
            summary = "Already Done",
            status = TaskStatus.COMPLETED,
            due = fixedNow.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-done", offsetMinutes = 0, relation = ReminderRelation.END)),
            updatedAt = fixedNow,
        )
        container.taskRepository.upsertLocalTask(active1)
        container.taskRepository.upsertLocalTask(active2)
        container.taskRepository.upsertLocalTask(completed)

        assertThat(WatchReminderScheduler.requestCodeFor("multi-1", "r-60"))
            .isNotEqualTo(WatchReminderScheduler.requestCodeFor("multi-1", "r-5"))

        WatchBootCompletedReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        container.awaitIdleReceivers()

        assertThat(shadowOf(alarmManager).scheduledAlarms).hasSize(3)

        // Firing alarm for completed task suppresses notification
        WatchReminderAlarmReceiver().onReceive(
            context,
            Intent(context, WatchReminderAlarmReceiver::class.java).apply {
                putExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID, completed.id)
                putExtra(WatchReminderAlarmReceiver.EXTRA_REMINDER_ID, "r-done")
            },
        )
        container.awaitIdleReceivers()
        val nm = context.getSystemService(NotificationManager::class.java)
        assertThat(shadowOf(nm).allNotifications).isEmpty()
    }

    @Test
    fun completeAction_preservesCancelledTaskStatus(): Unit = runBlocking {
        val cancelled = TodoTask(
            id = "cancelled-1",
            uid = "uid-cancelled-1",
            collectionId = "local",
            summary = "Cancelled Task",
            status = TaskStatus.CANCELLED,
            due = fixedNow.plusSeconds(1800),
            reminders = listOf(TaskReminder(id = "rem-c1", offsetMinutes = 0, relation = ReminderRelation.END)),
            updatedAt = fixedNow,
        )
        container.taskRepository.upsertLocalTask(cancelled)

        val completeIntent = Intent(context, WatchReminderActionReceiver::class.java).apply {
            action = WatchReminderActionReceiver.ACTION_COMPLETE_TASK
            putExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID, cancelled.id)
            putExtra(
                WatchReminderActionReceiver.EXTRA_NOTIFICATION_ID,
                WatchReminderNotificationPoster.notificationIdForTask(cancelled.id),
            )
        }
        WatchReminderActionReceiver().onReceive(context, completeIntent)
        container.awaitIdleReceivers()

        val reloaded = container.taskRepository.getTask(cancelled.id)
        assertThat(reloaded?.status).isEqualTo(TaskStatus.CANCELLED)
        assertThat(reloaded?.completedAt).isNull()
    }

    @Test
    fun notificationIdForTask_isPositiveAndNamespacedAgainstBareTaskIdHash() {
        val taskId = "shared-task-1"
        val watchNotifId = WatchReminderNotificationPoster.notificationIdForTask(taskId)
        assertThat(watchNotifId).isGreaterThan(0)
        assertThat(watchNotifId).isNotEqualTo(WatchReminderScheduler.stablePositiveHash(taskId))
        assertThat(watchNotifId).isEqualTo(WatchReminderScheduler.stablePositiveHash("watch\u0000$taskId"))
    }

    @Test
    fun watchReminderScheduler_concurrentScheduleAndCancel_leavesZeroOrphanAlarms() = runBlocking {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val alarmManager = context.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)

        var scheduleGate = CompletableDeferred<Unit>()
        val gatedScheduler = WatchReminderScheduler(
            context = context,
            ioDispatcher = Dispatchers.Default,
            nowProvider = {
                val gate = scheduleGate
                if (!gate.isCompleted) {
                    gate.complete(Unit)
                    Thread.sleep(40)
                }
                fixedNow
            },
        )
        val task = TodoTask(
            id = "race-watch-rem-1",
            uid = "uid-race-watch-rem-1",
            collectionId = "local",
            summary = "Watch Race Task",
            due = fixedNow.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r1", offsetMinutes = -15, relation = ReminderRelation.END)),
            updatedAt = fixedNow,
        )

        repeat(10) {
            scheduleGate = CompletableDeferred()
            val gate = scheduleGate
            val scheduleJob = async(Dispatchers.Default) {
                gatedScheduler.scheduleTaskReminders(task)
            }
            gate.await()
            val cancelJob = async(Dispatchers.Default) {
                gatedScheduler.cancelTaskReminders(task.id)
            }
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
        val scheduler = WatchReminderScheduler(
            context = context,
            ioDispatcher = Dispatchers.IO,
            nowProvider = { currentNow },
        )
        val task = TodoTask(
            id = "snooze-keep-watch-1",
            uid = "uid-snooze-keep-watch-1",
            collectionId = "local",
            summary = "Snoozed Watch Task",
            due = fixedNow.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-orig", offsetMinutes = -15, relation = ReminderRelation.END)),
            updatedAt = fixedNow,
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

        // Overdue undelivered snooze (now >= snoozeAt) enqueues KEEP recovery work without losing regular VALARM
        container.taskRepository.upsertLocalTask(task)
        scheduler.scheduleSnooze(task, snoozeMinutes = 15)
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(expectedSnoozeMs)
        currentNow = fixedNow.plusSeconds(16 * 60L)
        val snoozeId = org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator.snoozeReminderId(task.id)
        val snoozeWorkName = WatchReminderScheduler.uniqueWorkName(task.id, snoozeId, isSnooze = true)
        scheduler.syncSchedules(listOf(task))
        val snoozeWorkInfos = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(snoozeWorkName)
            .get()
        assertThat(snoozeWorkInfos).isNotEmpty()
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).contains(expectedValarmMs)

        // Wait for the overdue snooze recovery worker to finish claiming delivery and cancelling the snooze alarm.
        kotlinx.coroutines.withTimeout(5_000) {
            while (!WorkManager.getInstance(context)
                    .getWorkInfosForUniqueWork(snoozeWorkName)
                    .get()
                    .any { it.state.isFinished }
            ) {
                kotlinx.coroutines.delay(15)
            }
        }
        // Subsequent delivery claim for the same snooze trigger must be rejected as already claimed.
        assertThat(
            scheduler.markReminderDelivered(
                taskId = task.id,
                reminderId = snoozeId,
                triggerEpochMs = expectedSnoozeMs,
                isSnooze = true,
            ),
        ).isFalse()
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(expectedValarmMs)
    }

    @Test
    fun syncSchedules_recoversOverdueRegularAndSnoozeReminders_evenWhenPendingIntentTokenRetained(): Unit = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val alarmManager = context.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)

        var currentNow = fixedNow
        val scheduler = WatchReminderScheduler(
            context = context,
            ioDispatcher = Dispatchers.IO,
            nowProvider = { currentNow },
        )
        val task = TodoTask(
            id = "token-retained-1",
            uid = "uid-token-retained-1",
            collectionId = "local",
            summary = "Revoked Exact Alarm Task",
            due = fixedNow.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-1", offsetMinutes = -15, relation = ReminderRelation.END)),
            updatedAt = fixedNow,
        )
        container.taskRepository.upsertLocalTask(task)
        scheduler.scheduleTaskReminders(task)
        scheduler.scheduleSnooze(task, snoozeMinutes = 5)
        val regTriggerMs = fixedNow.plusSeconds(2700).toEpochMilli()
        val snoozeId = org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator.snoozeReminderId(task.id)
        val snoozeTriggerMs = fixedNow.plusSeconds(300).toEpochMilli()
        assertThat(shadowAlarm.scheduledAlarms).hasSize(2)

        // Simulate platform dropping alarms on exact-alarm revocation while retaining PendingIntent tokens.
        for (scheduled in shadowAlarm.scheduledAlarms) {
            alarmManager.cancel(checkNotNull(scheduled.operation))
        }
        assertThat(shadowAlarm.scheduledAlarms).isEmpty()
        assertThat(WatchReminderScheduler.hasPendingAlarmIntent(context, task.id, "r-1", isSnooze = false)).isTrue()
        assertThat(WatchReminderScheduler.hasPendingAlarmIntent(context, task.id, snoozeId, isSnooze = true)).isTrue()

        // Advance past both triggers and resync: recovery WorkManager jobs must be enqueued despite tokens existing.
        currentNow = fixedNow.plusSeconds(2800)
        scheduler.syncSchedules(listOf(task))

        val regWorkName = WatchReminderScheduler.uniqueWorkName(task.id, "r-1", isSnooze = false)
        val snoozeWorkName = WatchReminderScheduler.uniqueWorkName(task.id, snoozeId, isSnooze = true)
        val wm = WorkManager.getInstance(context)
        val regInfos = wm.getWorkInfosForUniqueWork(regWorkName).get()
        val snoozeInfos = wm.getWorkInfosForUniqueWork(snoozeWorkName).get()
        assertThat(regInfos).isNotEmpty()
        assertThat(snoozeInfos).isNotEmpty()

        // Wait for BOTH recovery workers to succeed before clearing notifications and sending duplicate intents.
        val nm = context.getSystemService(NotificationManager::class.java)
        kotlinx.coroutines.withTimeout(5_000) {
            while (
                wm.getWorkInfosForUniqueWork(regWorkName).get().none { it.state == WorkInfo.State.SUCCEEDED } ||
                wm.getWorkInfosForUniqueWork(snoozeWorkName).get().none { it.state == WorkInfo.State.SUCCEEDED }
            ) {
                kotlinx.coroutines.delay(15)
            }
        }
        assertThat(shadowOf(nm).allNotifications).hasSize(1)

        // Firing duplicate alarm intents with the same trigger epochs must NOT re-post after delivery claim.
        val countBefore = shadowOf(nm).allNotifications.size
        nm.cancelAll()
        val dupRegIntent = Intent(context, WatchReminderAlarmReceiver::class.java).apply {
            putExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID, task.id)
            putExtra(WatchReminderAlarmReceiver.EXTRA_REMINDER_ID, "r-1")
            putExtra(WatchReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS, regTriggerMs)
            putExtra(WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE, false)
        }
        val dupSnoozeIntent = Intent(context, WatchReminderAlarmReceiver::class.java).apply {
            putExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID, task.id)
            putExtra(WatchReminderAlarmReceiver.EXTRA_REMINDER_ID, snoozeId)
            putExtra(WatchReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS, snoozeTriggerMs)
            putExtra(WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE, true)
        }
        WatchReminderAlarmReceiver().onReceive(context, dupRegIntent)
        WatchReminderAlarmReceiver().onReceive(context, dupSnoozeIntent)
        container.awaitIdleReceivers()
        assertThat(countBefore).isEqualTo(1)
        assertThat(shadowOf(nm).allNotifications).isEmpty()
    }

    @Test
    fun syncSchedules_preservesOverdueUndeliveredRegularReminder_andSuppressesStaleAlarmAndWorkerAfterDueMoves(): Unit = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val alarmManager = context.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)

        var currentNow = fixedNow
        val scheduler = WatchReminderScheduler(
            context = context,
            ioDispatcher = Dispatchers.IO,
            nowProvider = { currentNow },
        )
        val task = TodoTask(
            id = "overdue-reg-1",
            uid = "uid-overdue-reg-1",
            collectionId = "local",
            summary = "Overdue Reminder",
            due = fixedNow.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-1", offsetMinutes = -15, relation = ReminderRelation.END)),
            updatedAt = fixedNow,
        )
        container.taskRepository.upsertLocalTask(task)
        scheduler.scheduleTaskReminders(task)
        val originalTriggerMs = fixedNow.plusSeconds(2700).toEpochMilli()
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(originalTriggerMs)

        // Move task due time forward while keeping reminder ID "r-1"; delivering stale trigger must NOT post.
        val movedTask = task.copy(due = fixedNow.plusSeconds(7200))
        container.taskRepository.upsertLocalTask(movedTask)
        val staleIntent = Intent(context, WatchReminderAlarmReceiver::class.java).apply {
            putExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID, movedTask.id)
            putExtra(WatchReminderAlarmReceiver.EXTRA_REMINDER_ID, "r-1")
            putExtra(WatchReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS, originalTriggerMs)
            putExtra(WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE, false)
        }
        WatchReminderAlarmReceiver().onReceive(context, staleIntent)
        container.awaitIdleReceivers()
        val nm = context.getSystemService(NotificationManager::class.java)
        assertThat(shadowOf(nm).allNotifications).isEmpty()

        // Same stale-trigger suppression holds in WatchReminderFallbackWorker.
        val worker = androidx.work.testing.TestListenableWorkerBuilder<org.aralozkaya.weardo.feature.alerts.WatchReminderFallbackWorker>(context)
            .setInputData(
                androidx.work.workDataOf(
                    WatchReminderAlarmReceiver.EXTRA_TASK_ID to movedTask.id,
                    WatchReminderAlarmReceiver.EXTRA_REMINDER_ID to "r-1",
                    WatchReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS to originalTriggerMs,
                    WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE to false,
                ),
            )
            .build()
        val result = worker.doWork()
        assertThat(result).isEqualTo(androidx.work.ListenableWorker.Result.success())
        assertThat(shadowOf(nm).allNotifications).isEmpty()
    }

    @Test
    fun fallbackWorker_doesNotCancelNewlyScheduledTriggerWithSameReminderId(): Unit = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val alarmManager = context.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)

        val realScheduler = WatchReminderScheduler(
            context = context,
            ioDispatcher = Dispatchers.IO,
            nowProvider = { fixedNow },
        )
        val taskT1 = TodoTask(
            id = "replace-trigger-1",
            uid = "uid-replace-trigger-1",
            collectionId = "local",
            summary = "Rescheduled Trigger Task",
            due = fixedNow.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-1", offsetMinutes = -15, relation = ReminderRelation.END)),
            updatedAt = fixedNow,
        )
        val triggerT1Ms = fixedNow.plusSeconds(2700).toEpochMilli()
        val taskT2 = taskT1.copy(due = fixedNow.plusSeconds(7200))
        val triggerT2Ms = fixedNow.plusSeconds(6300).toEpochMilli()

        container.taskRepository.upsertLocalTask(taskT1)
        realScheduler.scheduleTaskReminders(taskT1)
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(triggerT1Ms)

        // Wrap container so a new future trigger T2 with the same reminder ID is scheduled immediately
        // after markReminderDelivered claims T1 and before FallbackWorker finishes posting.
        val interceptingScheduler = object : org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract by realScheduler {
            override suspend fun markReminderDelivered(
                taskId: String,
                reminderId: String,
                triggerEpochMs: Long?,
                cancelWork: Boolean,
                isSnooze: Boolean?,
            ): Boolean {
                val accepted = realScheduler.markReminderDelivered(
                    taskId = taskId,
                    reminderId = reminderId,
                    triggerEpochMs = triggerEpochMs,
                    cancelWork = cancelWork,
                    isSnooze = isSnooze,
                )
                if (accepted) {
                    realScheduler.scheduleTaskReminders(taskT2)
                }
                return accepted
            }
        }
        val wrappedContainer = object : org.aralozkaya.weardo.feature.di.WearDoWatchContainer by container {
            override val reminderScheduler: org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
                get() = interceptingScheduler
        }
        WearDoWatchRuntime.containerProvider = { wrappedContainer }
        try {
            val worker = androidx.work.testing.TestListenableWorkerBuilder<org.aralozkaya.weardo.feature.alerts.WatchReminderFallbackWorker>(context)
                .setInputData(
                    androidx.work.workDataOf(
                        WatchReminderAlarmReceiver.EXTRA_TASK_ID to taskT1.id,
                        WatchReminderAlarmReceiver.EXTRA_REMINDER_ID to "r-1",
                        WatchReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS to triggerT1Ms,
                        WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE to false,
                    ),
                )
                .build()
            val result = worker.doWork()
            assertThat(result).isEqualTo(androidx.work.ListenableWorker.Result.success())
            // T2's alarm must remain scheduled (no second unguarded cancellation outside scheduleMutex).
            assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(triggerT2Ms)
        } finally {
            WearDoWatchRuntime.containerProvider = { container }
        }
    }

    @Test
    fun snoozeAction_onOldNotification_leavesMovedReplacementReminderScheduled(): Unit = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val alarmManager = context.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)

        val taskT1 = TodoTask(
            id = "snooze-moved-1",
            uid = "uid-snooze-moved-1",
            collectionId = "local",
            summary = "Move After Notification",
            due = fixedNow.plusSeconds(3600),
            reminders = listOf(TaskReminder(id = "r-1", offsetMinutes = -15, relation = ReminderRelation.END)),
            updatedAt = fixedNow,
        )
        val triggerT1Ms = fixedNow.plusSeconds(2700).toEpochMilli()
        val taskT2 = taskT1.copy(due = fixedNow.plusSeconds(7200))
        val triggerT2Ms = fixedNow.plusSeconds(6300).toEpochMilli()
        val expectedSnoozeMs = fixedNow.plusSeconds(15 * 60L).toEpochMilli()

        container.taskRepository.upsertLocalTask(taskT1)
        container.reminderScheduler.scheduleTaskReminders(taskT1)
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(triggerT1Ms)

        // Deliver T1 so its notification is posted and T1 is claimed.
        val alarmIntent = Intent(context, WatchReminderAlarmReceiver::class.java).apply {
            putExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID, taskT1.id)
            putExtra(WatchReminderAlarmReceiver.EXTRA_REMINDER_ID, "r-1")
            putExtra(WatchReminderAlarmReceiver.EXTRA_TRIGGER_EPOCH_MS, triggerT1Ms)
            putExtra(WatchReminderAlarmReceiver.EXTRA_IS_SNOOZE, false)
        }
        WatchReminderAlarmReceiver().onReceive(context, alarmIntent)
        container.awaitIdleReceivers()

        val nm = context.getSystemService(NotificationManager::class.java)
        val posted = shadowOf(nm).allNotifications.single()
        val snoozeIntent = shadowOf(posted.actions[1].actionIntent).savedIntent

        // Move task due time forward while reusing reminder ID "r-1", scheduling replacement trigger T2.
        container.taskRepository.upsertLocalTask(taskT2)
        container.reminderScheduler.scheduleTaskReminders(taskT2)
        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs }).containsExactly(triggerT2Ms)

        // Snoozing the old notification must schedule snooze without cancelling T2.
        WatchReminderActionReceiver().onReceive(context, snoozeIntent)
        container.awaitIdleReceivers()

        assertThat(shadowAlarm.scheduledAlarms.map { it.triggerAtMs })
            .containsExactly(triggerT2Ms, expectedSnoozeMs)
    }
}
