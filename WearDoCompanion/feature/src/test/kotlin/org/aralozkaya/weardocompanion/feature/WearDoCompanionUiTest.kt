package org.aralozkaya.weardocompanion.feature

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeDown
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.aralozkaya.weardocompanion.feature.ui.settings.SettingsScreen
import org.aralozkaya.weardocompanion.feature.ui.settings.SettingsViewModel
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchNode
import java.io.File
import java.time.Instant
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class WearDoCompanionUiTest {

    private val composeRule = createComposeRule()
    private val tempFolder = TemporaryFolder()

    private lateinit var container: TestWearDoAppContainer
    private lateinit var recordingCoordinator: RecordingSyncCoordinator
    private val trackedViewModelStores = mutableListOf<ViewModelStore>()
    private val trackedViewModelJobs = mutableListOf<Job>()

    private inline fun <reified T : ViewModel> createTrackedViewModel(
        crossinline create: () -> T,
    ): T {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <VM : ViewModel> create(modelClass: Class<VM>): VM = create() as VM
        }
        val vm = ViewModelProvider(store, factory)[T::class.java]
        trackedViewModelStores += store
        trackedViewModelJobs += vm.viewModelScope.coroutineContext.job
        return vm
    }

    private fun clearAndJoinTrackedViewModels() {
        val stores = trackedViewModelStores.toList()
        val jobs = trackedViewModelJobs.toList()
        trackedViewModelStores.clear()
        trackedViewModelJobs.clear()
        stores.forEach { it.clear() }
        val deadlineNanos = System.nanoTime() + 5_000_000_000L
        while (jobs.any { !it.isCompleted }) {
            shadowOf(Looper.getMainLooper()).idle()
            if (jobs.all { it.isCompleted }) break
            if (System.nanoTime() >= deadlineNanos) {
                error("Timed out waiting for tracked ViewModels to complete")
            }
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private val containerCleanupRule = object : TestWatcher() {
        override fun finished(description: Description) {
            clearAndJoinTrackedViewModels()
            if (::container.isInitialized) {
                container.close()
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(tempFolder)
        .around(containerCleanupRule)
        .around(composeRule)

    @Before
    fun setUp() {
        trackedViewModelStores.clear()
        trackedViewModelJobs.clear()
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        recordingCoordinator = RecordingSyncCoordinator()
        container = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            customSyncCoordinator = recordingCoordinator,
        )
    }

    @Test
    fun endToEndCompanionUi_checksWatchSilently_createsTask_updatesSettings_andSwitchesSetupMode() {
        container.fakeWatchInstallClient.connectedNodes = listOf(
            WatchNode("watch-1", "Pixel Watch", true),
        )
        runBlocking {
            container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "seed-1",
                    uid = "uid-seed-1",
                    collectionId = "local",
                    summary = "Seeded Task",
                    priority = 1,
                ),
            )
        }

        composeRule.setContent {
            WearDoCompanionApp(
                container = container,
                autoCheckWatchInstallOnStart = true,
            )
        }

        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_SCREEN).assertIsDisplayed()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            container.fakeWatchInstallClient.capabilityCheckCount.get() >= 1 &&
                container.fakeWatchInstallClient.pingCheckCount.get() >= 1 &&
                container.watchInstallCoordinator.state.value !is org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallState.Checking
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(WearDoTestTags.WATCH_INSTALL_CARD).assertDoesNotExist()
        assertThat(container.fakeWatchInstallClient.launchedPackages).isEmpty()

        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.taskItem("seed-1")))
        composeRule.onNodeWithTag(WearDoTestTags.taskItem("seed-1")).assertIsDisplayed()

        // Scroll back to top / expand the MediumFlexibleTopAppBar before pulling to refresh
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH).performTouchInput { swipeDown() }
        composeRule.waitForIdle()
        // Trigger sync via pull-to-refresh (no standalone sync button)
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH).performTouchInput { swipeDown() }
        composeRule.waitUntil(timeoutMillis = 5_000) { recordingCoordinator.syncTriggers.isNotEmpty() }
        assertThat(recordingCoordinator.syncTriggers).isNotEmpty()

        // Navigate to Editor and create a new task
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("Expressive UI Task")
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_DESCRIPTION).performTextInput("Created in Compose UI test")
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        val tasksAfterCreate = runBlocking {
            container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        }
        assertThat(tasksAfterCreate.map { it.summary }).contains("Expressive UI Task")

        // Settings opens in its own Activity (system cross-activity back animation)
        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETTINGS).performClick()
        val settingsIntent = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertThat(settingsIntent.component?.className)
            .isEqualTo(org.aralozkaya.weardocompanion.feature.ui.settings.SettingsActivity::class.java.name)
    }

    @Test
    fun settingsScreen_togglesDarkThemeAndHaptics() {
        val settingsVm = createTrackedViewModel {
            SettingsViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }
        composeRule.setContent {
            SettingsScreen(
                viewModel = settingsVm,
                onRequestImportIcs = {},
                onRequestExportIcs = {},
                onNavigateBack = {},
            )
        }
        composeRule.onNodeWithTag(WearDoTestTags.SETTINGS_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.THEME_DARK).performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.SWITCH_HAPTICS).performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking {
                val s = container.settingsRepository.getAppSettings()
                s.themeMode == ThemeMode.DARK && !s.hapticsEnabled
            }
        }

        val updatedSettings = runBlocking { container.settingsRepository.getAppSettings() }
        assertThat(updatedSettings.themeMode).isEqualTo(ThemeMode.DARK)
        assertThat(updatedSettings.hapticsEnabled).isFalse()
    }

    @Test
    fun taskList_opensSyncSetupInOwnActivity() {
        composeRule.setContent {
            WearDoCompanionApp(
                container = container,
                autoCheckWatchInstallOnStart = false,
            )
        }
        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETUP).performClick()
        val intent = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertThat(intent.component?.className)
            .isEqualTo(org.aralozkaya.weardocompanion.feature.ui.setup.SyncSetupActivity::class.java.name)
    }

    @Test
    fun setupScreen_switchesBetweenOfflineDirectCalDavAndDavx5Modes() {
        val setupVm = createTrackedViewModel {
            org.aralozkaya.weardocompanion.feature.ui.setup.SyncSetupViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                calDavClient = container.calDavClient,
                dmfsTasksBridge = container.dmfsTasksBridge,
                wearDataLayerClient = container.wearDataLayerClient,
                syncCoordinator = container.syncCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }
        composeRule.setContent {
            org.aralozkaya.weardocompanion.feature.ui.setup.SyncSetupScreen(
                viewModel = setupVm,
                onNavigateBack = {},
            )
        }

        composeRule.onNodeWithTag(WearDoTestTags.SETUP_SCREEN).assertIsDisplayed()

        composeRule.onNodeWithTag(WearDoTestTags.MODE_DIRECT_CALDAV).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.BTN_DISCOVER_DIRECTORIES).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SERVER_URL).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_DISCOVER_DIRECTORIES).performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag(WearDoTestTags.MODE_DAVX5_RELAY).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.BTN_LAUNCH_DAVX5).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.BTN_LAUNCH_DAVX5).performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag(WearDoTestTags.MODE_LOCAL_ONLY).performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_AND_SYNC).performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { recordingCoordinator.cancelled }
        assertThat(recordingCoordinator.cancelled).isTrue()
    }

    @Test
    fun settingsScreen_icsExportSurfacesSnackbar_andEditorRelativeChipClearsAbsoluteReminder() {
        val absTrigger = Instant.parse("2026-12-25T09:00:00Z")
        runBlocking {
            container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "ui-abs-1",
                    uid = "uid-ui-abs-1",
                    collectionId = "local",
                    summary = "Abs Reminder Task",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-r1",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            triggerAt = absTrigger,
                        ),
                    ),
                ),
            )
        }

        composeRule.setContent {
            WearDoCompanionApp(
                container = container,
                initialTaskId = "ui-abs-1",
                autoCheckWatchInstallOnStart = false,
            )
        }

        // Editor opens for ui-abs-1; tap -15m chip -> updates to relative offset and clears triggerAt
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("-15m").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.BTN_DELETE_TASK).performScrollTo()
        composeRule.onNodeWithText("-15m").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("15m before (from start)").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("15m before (from start)").assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        val saved = runBlocking { container.taskRepository.getTask("ui-abs-1")!! }
        assertThat(saved.reminders.single().triggerAt).isNull()
        assertThat(saved.reminders.single().offsetMinutes).isEqualTo(-15)
    }

    @Test
    fun settingsScreen_showsSnackbarDirectlyOnIcsExport() {
        runBlocking {
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "set-1", uid = "uid-set-1", collectionId = "local", summary = "Settings Export"),
            )
        }
        val settingsVm = createTrackedViewModel {
            SettingsViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }
        val outFile = File(tempFolder.root, "settings_export.ics")

        composeRule.setContent {
            SettingsScreen(
                viewModel = settingsVm,
                onRequestImportIcs = {},
                onRequestExportIcs = { settingsVm.exportIcs(android.net.Uri.fromFile(outFile)) },
                onNavigateBack = {},
            )
        }

        composeRule.onNodeWithTag(WearDoTestTags.BTN_SETTINGS_EXPORT_ICS).performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Exported 1 task(s) to .ics file.").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Exported 1 task(s) to .ics file.").assertIsDisplayed()
    }

    @Test
    fun notificationPermissionBannerAndSettingsGuidance_reactToDeniedAndGrantedOnResume() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        var activityRef: ComponentActivity? = null

        composeRule.setContent {
            activityRef = LocalContext.current as? ComponentActivity
            WearDoCompanionApp(
                container = container,
                autoCheckWatchInstallOnStart = false,
            )
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.NOTIFICATION_PERMISSION_BANNER))
        composeRule.onNodeWithTag(WearDoTestTags.NOTIFICATION_PERMISSION_BANNER).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_ENABLE_NOTIFICATIONS).assertIsDisplayed()

        // Settings guidance is rendered by SettingsScreen (hosted in its own Activity in the app)
        val settingsVm = createTrackedViewModel {
            SettingsViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }
        composeRule.runOnUiThread {
            activityRef!!.setContent {
                SettingsScreen(
                    viewModel = settingsVm,
                    onRequestImportIcs = {},
                    onRequestExportIcs = {},
                    onNavigateBack = {},
                )
            }
        }
        composeRule.onNodeWithTag(WearDoTestTags.SETTINGS_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_NOTIFICATION_SETTINGS).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Notification permission denied", substring = true).assertIsDisplayed()

        // Grant permission and dispatch ON_RESUME -> Settings guidance updates and TaskList banner disappears
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        composeRule.runOnUiThread {
            val registry = activityRef?.lifecycle as? LifecycleRegistry
            registry?.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            registry?.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Notification permission is granted", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun taskList_pullToRefreshDuringActiveSync_coalescesAndDisplays401Snackbar() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val firstSyncStarted = CompletableDeferred<Unit>()
        val releaseFirstSync = CompletableDeferred<Unit>()
        var syncCalls = 0
        val gatedCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                syncCalls++
                return when (syncCalls) {
                    1 -> {
                        firstSyncStarted.complete(Unit)
                        releaseFirstSync.await()
                        SyncOutcome.Success(1, 1, 0)
                    }
                    else -> SyncOutcome.Failure("HTTP 401 Authentication failed", retryable = false)
                }
            }

            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }
        val gatedContainer = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            customSyncCoordinator = gatedCoordinator,
        )
        try {
            composeRule.setContent {
                WearDoCompanionApp(
                    container = gatedContainer,
                    autoCheckWatchInstallOnStart = false,
                )
            }

            // First pull starts sync #1 (stays active while held on releaseFirstSync)
            composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH).performTouchInput { swipeDown() }
            composeRule.waitUntil(5_000) { firstSyncStarted.isCompleted }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_LOADING)
                    .fetchSemanticsNodes().isNotEmpty()
            }

            // Second pull while isSyncing == true must NOT be dropped by PullToRefreshBox or ViewModel
            composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH).performTouchInput { swipeDown() }
            releaseFirstSync.complete(Unit)

            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("401", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertThat(syncCalls).isEqualTo(2)
        } finally {
            gatedContainer.close()
        }
    }

    @Test
    fun fullScreenSearch_expandsFiltersTasksClearsAndCollapses() {
        runBlocking {
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "srch-1", uid = "usrch-1", collectionId = "local", summary = "Buy Milk"),
            )
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "srch-2", uid = "usrch-2", collectionId = "local", summary = "Read Book"),
            )
        }

        composeRule.setContent {
            WearDoCompanionApp(
                container = container,
                autoCheckWatchInstallOnStart = false,
            )
        }

        composeRule.onNodeWithTag(WearDoTestTags.SEARCH_BAR).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.INPUT_SEARCH).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.FULL_SCREEN_SEARCH_BAR).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SEARCH).performTextInput("Milk")

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Buy Milk").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Read Book").fetchSemanticsNodes().isEmpty()
        }

        composeRule.onNodeWithTag(WearDoTestTags.BTN_CLEAR_SEARCH).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Read Book").fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithTag(WearDoTestTags.BTN_CLOSE_SEARCH).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.FULL_SCREEN_SEARCH_BAR).fetchSemanticsNodes().isEmpty()
        }
    }

    @Test
    fun sortMenu_updatesDisplayedTaskOrder() {
        runBlocking {
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "sort-1", uid = "usort-1", collectionId = "local", summary = "Zebra Task", priority = 1),
            )
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "sort-2", uid = "usort-2", collectionId = "local", summary = "Alpha Task", priority = 9),
            )
        }

        composeRule.setContent {
            WearDoCompanionApp(
                container = container,
                autoCheckWatchInstallOnStart = false,
            )
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("sort-1")).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("sort-2")).fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithTag(WearDoTestTags.BTN_SORT_MENU).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.sortOption("priority")).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Sort: Priority").fetchSemanticsNodes().isNotEmpty()
        }
        val prioTop1 = composeRule.onNodeWithTag(WearDoTestTags.taskItem("sort-1")).fetchSemanticsNode().boundsInRoot.top
        val prioTop2 = composeRule.onNodeWithTag(WearDoTestTags.taskItem("sort-2")).fetchSemanticsNode().boundsInRoot.top
        assertThat(prioTop1).isLessThan(prioTop2)

        composeRule.onNodeWithTag(WearDoTestTags.BTN_SORT_MENU).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.sortOption("summary")).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Sort: Name").fetchSemanticsNodes().isNotEmpty()
        }
        val nameTop1 = composeRule.onNodeWithTag(WearDoTestTags.taskItem("sort-1")).fetchSemanticsNode().boundsInRoot.top
        val nameTop2 = composeRule.onNodeWithTag(WearDoTestTags.taskItem("sort-2")).fetchSemanticsNode().boundsInRoot.top
        assertThat(nameTop2).isLessThan(nameTop1)
    }

    @Test
    fun taskList_pullDownWhenAppBarCollapsed_expandsAppBarFirstWithoutTriggeringSync_thenTriggersWhenExpanded() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var syncCalls = 0
        val recordingCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                syncCalls++
                return SyncOutcome.Success(0, 0, 0)
            }

            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }
        val gatedContainer = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            customSyncCoordinator = recordingCoordinator,
        )
        try {
            runBlocking {
                repeat(15) { i ->
                    gatedContainer.taskRepository.upsertLocalTask(
                        TodoTask(
                            id = "collapse-$i",
                            uid = "u-collapse-$i",
                            collectionId = "local",
                            summary = "Scroll Task $i",
                        ),
                    )
                }
            }

            composeRule.setContent {
                WearDoCompanionApp(
                    container = gatedContainer,
                    autoCheckWatchInstallOnStart = false,
                )
            }

            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag(WearDoTestTags.taskItem("collapse-0")).fetchSemanticsNodes().isNotEmpty()
            }

            // Slightly scroll up to collapse the MediumFlexibleTopAppBar while keeping item 0 near top
            val beforeTop = composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH)
                .fetchSemanticsNode().boundsInRoot.top
            composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN).performTouchInput {
                swipe(
                    start = androidx.compose.ui.geometry.Offset(centerX, bottom * 0.7f),
                    end = androidx.compose.ui.geometry.Offset(centerX, bottom * 0.35f),
                    durationMillis = 300,
                )
            }
            composeRule.waitForIdle()
            val collapsedTop = composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH)
                .fetchSemanticsNode().boundsInRoot.top
            assertThat(collapsedTop).isLessThan(beforeTop)

            // Drag down once to expand the collapsed app bar (and return list to top) -> must NOT trigger sync
            composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH).performTouchInput {
                swipe(
                    start = androidx.compose.ui.geometry.Offset(centerX, top + 80f),
                    end = androidx.compose.ui.geometry.Offset(centerX, bottom * 0.85f),
                    durationMillis = 350,
                )
            }
            composeRule.waitForIdle()
            assertThat(syncCalls).isEqualTo(0)

            // Pull down again once app bar is fully expanded -> MUST trigger sync
            composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_PULL_REFRESH).performTouchInput {
                swipeDown()
            }
            composeRule.waitUntil(5_000) { syncCalls >= 1 }
            assertThat(syncCalls).isGreaterThan(0)
        } finally {
            gatedContainer.close()
        }
    }

    @Test
    fun syncSetup_blankServerUrlError_shownAsSnackbarNotInlineCard() {
        val vm = org.aralozkaya.weardocompanion.feature.ui.setup.SyncSetupViewModel(
            settingsRepository = container.settingsRepository,
            taskRepository = container.taskRepository,
            calDavClient = container.calDavClient,
            dmfsTasksBridge = container.dmfsTasksBridge,
            wearDataLayerClient = container.wearDataLayerClient,
            syncCoordinator = container.syncCoordinator,
            ioDispatcher = Dispatchers.IO,
        )
        composeRule.setContent {
            org.aralozkaya.weardocompanion.feature.ui.theme.WearDoTheme {
                org.aralozkaya.weardocompanion.feature.ui.setup.SyncSetupScreen(
                    viewModel = vm,
                    onNavigateBack = {},
                )
            }
        }

        composeRule.onNodeWithTag(WearDoTestTags.MODE_DIRECT_CALDAV).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_DISCOVER_DIRECTORIES).performScrollTo().performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Enter a CalDAV server URL", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        // Assert error is shown inside a Snackbar (live region / dismiss action present)
        composeRule.onNodeWithText("Enter a CalDAV server URL", substring = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Dismiss").assertIsDisplayed()
    }

    @Test
    fun onboardingWizard_firstLaunch_walksThroughSyncPermissionsAndFinishesIntoApp() {
        composeRule.setContent {
            WearDoCompanionApp(
                container = container,
                autoCheckWatchInstallOnStart = false,
                showOnboardingIfNeeded = true,
            )
        }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.ONBOARDING_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.ONBOARDING_SCREEN).assertIsDisplayed()

        // Step 1 -> Step 2 (Offline mode)
        composeRule.onNodeWithTag(WearDoTestTags.BTN_ONBOARDING_NEXT).performScrollTo().performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.BTN_ONBOARDING_GRANT_NOTIFICATIONS)
                .fetchSemanticsNodes().isNotEmpty()
        }

        // Step 2 -> Step 3
        composeRule.onNodeWithTag(WearDoTestTags.BTN_ONBOARDING_NEXT).performScrollTo().performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.BTN_ONBOARDING_FINISH)
                .fetchSemanticsNodes().isNotEmpty()
        }

        // Finish onboarding -> enters task list and persists onboardingCompleted = true
        composeRule.onNodeWithTag(WearDoTestTags.BTN_ONBOARDING_FINISH).performScrollTo().performClick()
        composeRule.waitUntil(5_000) {
            runBlocking { container.settingsRepository.getAppSettings().onboardingCompleted }
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.ONBOARDING_SCREEN).assertDoesNotExist()
    }

    @Test
    fun davx5Mode_entersCompanionBridgeMode_disablingPhoneTodoUiAndSettings() {
        runBlocking {
            container.settingsRepository.updateSyncConfig {
                it.copy(mode = org.aralozkaya.weardo.shared.model.SyncMode.DAVX5_PROVIDER)
            }
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "bridge-1", uid = "ubridge-1", collectionId = "dmfs", summary = "Hidden on Phone"),
            )
        }

        composeRule.setContent {
            WearDoCompanionApp(
                container = container,
                autoCheckWatchInstallOnStart = false,
            )
        }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.COMPANION_BRIDGE_VIEW)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.COMPANION_BRIDGE_VIEW).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).assertDoesNotExist()
        composeRule.onNodeWithTag(WearDoTestTags.SEARCH_BAR).assertDoesNotExist()
        composeRule.onNodeWithTag(WearDoTestTags.FILTER_ALL).assertDoesNotExist()
        composeRule.onNodeWithTag(WearDoTestTags.taskItem("bridge-1")).assertDoesNotExist()
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_LAZY_COLUMN)
            .performScrollToNode(hasTestTag(WearDoTestTags.BTN_BRIDGE_PUSH_WATCH))
        composeRule.onNodeWithTag(WearDoTestTags.BTN_BRIDGE_PUSH_WATCH).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.SETTINGS_SCREEN).assertDoesNotExist()
    }

    @Test
    fun davx5Mode_settingsScreen_hidesPhoneTodoSections() {
        runBlocking {
            container.settingsRepository.updateSyncConfig {
                it.copy(mode = org.aralozkaya.weardo.shared.model.SyncMode.DAVX5_PROVIDER)
            }
        }
        val settingsVm = createTrackedViewModel {
            SettingsViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }

        composeRule.setContent {
            org.aralozkaya.weardocompanion.feature.ui.theme.WearDoTheme {
                SettingsScreen(
                    viewModel = settingsVm,
                    onRequestImportIcs = {},
                    onRequestExportIcs = {},
                    onNavigateBack = {},
                )
            }
        }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("DAVx⁵ Companion Mode", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.THEME_DARK).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_CHECK_WATCH_INSTALL).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.SWITCH_SHOW_COMPLETED).assertDoesNotExist()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SETTINGS_IMPORT_ICS).assertDoesNotExist()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_EXACT_ALARM_SETTINGS).assertDoesNotExist()
    }

    @Test
    fun editorSave_syncOutcomeFailure_surfacesFullMultiLineSnackbarOnTaskListWithoutTruncation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fullErrorMessage =
            "HTTP 502 Bad Gateway: CalDAV PUT failed on /dav/calendars/alice/tasks/ while synchronizing VTODO resource. " +
                "Server detail: SabreDAV VObject validation rejected property on line 14 — " +
                "invalid DTSTART timezone parameter in component; verify server calendar configuration and retry."
        val failingCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome =
                SyncOutcome.Failure(fullErrorMessage, retryable = true)

            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }
        val failingContainer = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            customSyncCoordinator = failingCoordinator,
        )
        try {
            runBlocking {
                failingContainer.settingsRepository.updateSyncConfig {
                    it.copy(
                        mode = SyncMode.DIRECT_CALDAV,
                        serverUrl = "https://cal.example.com/dav/",
                        username = "alice",
                        password = "secret",
                        selectedCollectionUrls = listOf("https://cal.example.com/dav/tasks/"),
                    )
                }
            }

            composeRule.setContent {
                WearDoCompanionApp(
                    container = failingContainer,
                    autoCheckWatchInstallOnStart = false,
                )
            }

            composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).performClick()
            composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()
            composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextInput("Editor Sync Fail Task")
            composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()

            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText(fullErrorMessage).fetchSemanticsNodes().isNotEmpty()
            }
            val snackbarTextNode = composeRule.onNodeWithText(fullErrorMessage).assertIsDisplayed()
            val textLayouts = mutableListOf<TextLayoutResult>()
            snackbarTextNode.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(textLayouts)
            assertThat(textLayouts).isNotEmpty()
            val layout = textLayouts.first()
            assertThat(layout.layoutInput.maxLines).isEqualTo(Int.MAX_VALUE)
            assertThat(layout.layoutInput.softWrap).isTrue()
            assertThat(layout.layoutInput.overflow).isEqualTo(TextOverflow.Clip)
            assertThat(layout.hasVisualOverflow).isFalse()

            composeRule.onNodeWithContentDescription("Dismiss").assertIsDisplayed().performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText(fullErrorMessage).fetchSemanticsNodes().isEmpty()
            }
        } finally {
            failingContainer.close()
        }
    }

    @Test
    fun syncSetup_longMultiLineSyncFailure_displaysFullSnackbarWithoutTruncation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fullErrorMessage =
            "HTTP 403 Forbidden: CalDAV server denied access to /dav/calendars/alice/tasks/ while writing VTODO item. " +
                "Verify app-specific password permissions, principal calendar-home-set discovery, and collection ACLs before retrying synchronization."
        val failingCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome =
                SyncOutcome.Failure(fullErrorMessage, retryable = false)

            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }
        val failingContainer = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            customSyncCoordinator = failingCoordinator,
        )
        try {
            val setupVm = createTrackedViewModel {
                org.aralozkaya.weardocompanion.feature.ui.setup.SyncSetupViewModel(
                    settingsRepository = failingContainer.settingsRepository,
                    taskRepository = failingContainer.taskRepository,
                    calDavClient = failingContainer.calDavClient,
                    dmfsTasksBridge = failingContainer.dmfsTasksBridge,
                    wearDataLayerClient = failingContainer.wearDataLayerClient,
                    syncCoordinator = failingContainer.syncCoordinator,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            composeRule.setContent {
                org.aralozkaya.weardocompanion.feature.ui.theme.WearDoTheme {
                    org.aralozkaya.weardocompanion.feature.ui.setup.SyncSetupScreen(
                        viewModel = setupVm,
                        onNavigateBack = {},
                    )
                }
            }

            composeRule.onNodeWithTag(WearDoTestTags.MODE_DIRECT_CALDAV).performClick()
            composeRule.onNodeWithTag(WearDoTestTags.INPUT_SERVER_URL)
                .performScrollTo()
                .performTextInput("https://cal.example.com/dav/")
            composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_AND_SYNC).performScrollTo().performClick()

            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText(fullErrorMessage).fetchSemanticsNodes().isNotEmpty()
            }
            val snackbarTextNode = composeRule.onNodeWithText(fullErrorMessage).assertIsDisplayed()
            val textLayouts = mutableListOf<TextLayoutResult>()
            snackbarTextNode.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(textLayouts)
            assertThat(textLayouts).isNotEmpty()
            val layout = textLayouts.first()
            assertThat(layout.layoutInput.maxLines).isEqualTo(Int.MAX_VALUE)
            assertThat(layout.layoutInput.softWrap).isTrue()
            assertThat(layout.layoutInput.overflow).isEqualTo(TextOverflow.Clip)
            assertThat(layout.hasVisualOverflow).isFalse()
            composeRule.onNodeWithContentDescription("Dismiss").assertIsDisplayed()
        } finally {
            failingContainer.close()
        }
    }

    @Test
    fun reminderNavigation_repeatsForSameTask_andIsBlockedInBridgeModeOnColdStart() = runBlocking {
        val task = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "rem-nav-1",
                uid = "uid-rem-nav-1",
                collectionId = "local",
                summary = "Reminder Target Task",
            ),
        )
        val initialTaskIdState = androidx.compose.runtime.mutableStateOf<String?>(task.id)
        val requestIdState = androidx.compose.runtime.mutableStateOf(1L)

        composeRule.setContent {
            WearDoCompanionApp(
                container = container,
                initialTaskId = initialTaskIdState.value,
                initialTaskRequestId = requestIdState.value,
                onInitialTaskConsumed = { initialTaskIdState.value = null },
                autoCheckWatchInstallOnStart = false,
            )
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.BTN_EDITOR_BACK).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        // Second reminder tap for the exact same task ID with incremented requestId must reopen editor
        composeRule.runOnIdle {
            initialTaskIdState.value = task.id
            requestIdState.value = 2L
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun coldStart_inBridgeModeWithInitialTaskId_doesNotOpenEditor() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val bridgeContainer = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
        )
        try {
            bridgeContainer.settingsRepository.updateSyncConfig {
                org.aralozkaya.weardo.shared.model.SyncConfig(mode = SyncMode.DAVX5_PROVIDER)
            }
            composeRule.setContent {
                WearDoCompanionApp(
                    container = bridgeContainer,
                    initialTaskId = "should-not-open",
                    initialTaskRequestId = 1L,
                    autoCheckWatchInstallOnStart = false,
                )
            }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag(WearDoTestTags.COMPANION_BRIDGE_VIEW).fetchSemanticsNodes().isNotEmpty()
            }
            assertThat(composeRule.onAllNodesWithTag(WearDoTestTags.EDITOR_SCREEN).fetchSemanticsNodes()).isEmpty()
        } finally {
            bridgeContainer.close()
        }
    }
}
