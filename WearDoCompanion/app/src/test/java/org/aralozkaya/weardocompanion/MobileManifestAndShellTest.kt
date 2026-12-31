package org.aralozkaya.weardocompanion

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WearDoSyncRuntime
import org.aralozkaya.weardo.shared.sync.WearDoSyncWorker
import org.aralozkaya.weardo.shared.sync.WearSyncWorkConstants
import org.aralozkaya.weardocompanion.feature.alerts.ReminderAlarmReceiver
import org.aralozkaya.weardocompanion.feature.di.WearDoContainerProvider
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = WearDoCompanionApplication::class)
class MobileManifestAndShellTest {

    @get:Rule
    val serverRule = MockWebServerRule()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    @After
    fun tearDown() {
        WearDoSyncRuntime.coordinatorProvider = null
    }

    @Test
    fun manifestDeclaresAlignedApplicationIdRequiredPermissionsAndReceivers() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or
                PackageManager.GET_RECEIVERS or
                PackageManager.GET_SERVICES or
                PackageManager.GET_ACTIVITIES,
        )

        assertThat(pkgInfo.packageName).isEqualTo("org.aralozkaya.weardo")

        val permissions = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertThat(permissions).containsAtLeast(
            Manifest.permission.INTERNET,
            Manifest.permission.ACCESS_NETWORK_STATE,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.SCHEDULE_EXACT_ALARM,
            Manifest.permission.RECEIVE_BOOT_COMPLETED,
            Manifest.permission.WAKE_LOCK,
            Manifest.permission.VIBRATE,
            "org.dmfs.permission.READ_TASKS",
            "org.dmfs.permission.WRITE_TASKS",
        )
        assertThat(permissions).doesNotContain("android.permission.USE_EXACT_ALARM")

        val receivers = pkgInfo.receivers?.map { it.name }.orEmpty()
        assertThat(receivers).containsAtLeast(
            "org.aralozkaya.weardocompanion.feature.alerts.ReminderAlarmReceiver",
            "org.aralozkaya.weardocompanion.feature.alerts.ReminderActionReceiver",
            "org.aralozkaya.weardocompanion.feature.alerts.BootCompletedReceiver",
        )

        val services = pkgInfo.services?.map { it.name }.orEmpty()
        assertThat(services).contains(
            "org.aralozkaya.weardocompanion.feature.sync.CompanionWearableListenerService",
        )

        val app = context.applicationContext as WearDoContainerProvider
        assertThat(app.wearDoContainer).isNotNull()

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        assertThat(controller.get().isFinishing).isFalse()
    }

    @Test
    fun app_syncWorker_schedulesReminderAlarm(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<WearDoCompanionApplication>()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app,
            Configuration.Builder().build(),
        )
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val alarmManager = app.getSystemService(AlarmManager::class.java)!!
        val shadowAlarm = shadowOf(alarmManager)

        val server = serverRule.server
        val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
        app.wearDoContainer.settingsRepository.updateSyncConfig {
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
    <D:href>/dav/calendars/alice/tasks/uid-app-bg-1.ics</D:href>
    <D:propstat>
      <D:prop>
        <D:getetag>"app-e1"</D:getetag>
        <C:calendar-data>BEGIN:VCALENDAR
VERSION:2.0
PRODID:-//Test//EN
BEGIN:VTODO
UID:uid-app-bg-1
DTSTAMP:20261203T100000Z
DUE:$dueIcs
SUMMARY:App Background Reminder
PRIORITY:1
STATUS:NEEDS-ACTION
BEGIN:VALARM
ACTION:DISPLAY
DESCRIPTION:App worker reminder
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

        val previousProvider = org.aralozkaya.weardo.shared.sync.WearDoSyncRuntime.coordinatorProvider
        val httpTestCoordinator = org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator(
            taskRepository = app.wearDoContainer.taskRepository,
            settingsRepository = app.wearDoContainer.settingsRepository,
            calDavClient = org.aralozkaya.weardo.shared.caldav.CalDavClient(
                ioDispatcher = app.wearDoContainer.ioDispatcher,
                allowInsecureHttp = true,
            ),
            dmfsTasksBridge = app.wearDoContainer.dmfsTasksBridge,
            wearDataLayerClient = app.wearDoContainer.wearDataLayerClient,
            workScheduler = app.wearDoContainer.workScheduler,
            ioDispatcher = app.wearDoContainer.ioDispatcher,
            postSyncHook = org.aralozkaya.weardocompanion.feature.di.createPhonePostSyncHook(
                taskRepository = app.wearDoContainer.taskRepository,
                settingsRepository = app.wearDoContainer.settingsRepository,
                reminderScheduler = app.wearDoContainer.reminderScheduler,
            ),
        )
        org.aralozkaya.weardo.shared.sync.WearDoSyncRuntime.coordinatorProvider = { httpTestCoordinator }
        try {
            val worker = TestListenableWorkerBuilder<WearDoSyncWorker>(app)
                .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to SyncTrigger.PERIODIC.name))
                .build()
            val result = worker.doWork()
            assertThat(result).isEqualTo(ListenableWorker.Result.success())
            assertThat(shadowAlarm.scheduledAlarms).hasSize(1)
            val scheduledIntent = shadowOf(shadowAlarm.scheduledAlarms.single().operation).savedIntent
            assertThat(scheduledIntent.getStringExtra(ReminderAlarmReceiver.EXTRA_TASK_ID))
                .isEqualTo("uid-app-bg-1")
        } finally {
            org.aralozkaya.weardo.shared.sync.WearDoSyncRuntime.coordinatorProvider = previousProvider
        }
    }

    @Test
    @Config(sdk = [31])
    fun isPostNotificationsGranted_onApi31_checksNotificationManagerEnabled() {
        val app = ApplicationProvider.getApplicationContext<WearDoCompanionApplication>()
        val shadowNotif = shadowOf(app.getSystemService(android.app.NotificationManager::class.java)!!)
        shadowNotif.setNotificationsEnabled(false)
        assertThat(
            org.aralozkaya.weardocompanion.feature.ui.components.isPostNotificationsGranted(app),
        ).isFalse()

        shadowNotif.setNotificationsEnabled(true)
        assertThat(
            org.aralozkaya.weardocompanion.feature.ui.components.isPostNotificationsGranted(app),
        ).isTrue()
    }

    @Test
    fun mainActivity_preservesConsumedReminderStateAcrossRecreation() {
        val app = ApplicationProvider.getApplicationContext<WearDoCompanionApplication>()
        runBlocking {
            app.wearDoContainer.settingsRepository.updateAppSettings {
                it.copy(onboardingCompleted = true)
            }
            app.wearDoContainer.settingsRepository.updateSyncConfig {
                SyncConfig(mode = SyncMode.LOCAL_ONLY)
            }
            app.wearDoContainer.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "task-rotate-1",
                    uid = "uid-task-rotate-1",
                    collectionId = "local",
                    summary = "Rotate reminder task",
                ),
            )
        }

        val launchIntent = android.content.Intent(app, MainActivity::class.java).apply {
            putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, "task-rotate-1")
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()
        val outState = android.os.Bundle()
        try {
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()

            composeRule.onNodeWithTag(WearDoTestTags.BTN_EDITOR_BACK).performClick()
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN)
                    .fetchSemanticsNodes()
                    .isNotEmpty() &&
                    composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN)
                        .fetchSemanticsNodes()
                        .isEmpty()
            }

            controller.saveInstanceState(outState)
            assertThat(outState.getString("state_pending_task_id")).isNull()
            assertThat(outState.getLong("state_pending_task_request_id")).isEqualTo(1L)
        } finally {
            controller.pause().stop().destroy()
        }

        val recreatedController = Robolectric.buildActivity(MainActivity::class.java, launchIntent)
            .create(outState)
            .start()
            .restoreInstanceState(outState)
            .resume()
            .visible()
        try {
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN)
                    .fetchSemanticsNodes()
                    .isNotEmpty() &&
                    composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("task-rotate-1"))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_SCREEN).assertIsDisplayed()
            assertThat(
                composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN).fetchSemanticsNodes(),
            ).isEmpty()

            val outState2 = android.os.Bundle()
            recreatedController.saveInstanceState(outState2)
            assertThat(outState2.getString("state_pending_task_id")).isNull()
            assertThat(outState2.getLong("state_pending_task_request_id")).isEqualTo(1L)
        } finally {
            recreatedController.pause().stop().destroy()
        }
    }
}
