package org.aralozkaya.weardocompanion.feature

import android.app.AlarmManager
import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.data.repository.ConditionalUpdateResult
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.RecurrenceFrequency
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler
import org.aralozkaya.weardocompanion.feature.ui.editor.TaskEditorViewModel
import org.aralozkaya.weardocompanion.feature.ui.tasks.QuickTaskFilter
import org.aralozkaya.weardocompanion.feature.ui.tasks.TaskListViewModel
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class TaskListAndEditorViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fixedNow = Instant.parse("2026-12-03T10:00:00Z")
    private lateinit var container: TestWearDoAppContainer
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

    private fun clearAndJoinTrackedViewModels(onAfterClearBeforeJoin: () -> Unit = {}) {
        val stores = trackedViewModelStores.toList()
        val jobs = trackedViewModelJobs.toList()
        trackedViewModelStores.clear()
        trackedViewModelJobs.clear()
        stores.forEach { it.clear() }
        onAfterClearBeforeJoin()
        runBlocking {
            withTimeout(5_000) {
                jobs.forEach { it.join() }
            }
        }
    }

    @Before
    fun setUp() {
        trackedViewModelStores.clear()
        trackedViewModelJobs.clear()
        Dispatchers.setMain(Dispatchers.Unconfined)
        val context = ApplicationProvider.getApplicationContext<Context>()
        container = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            nowProvider = { fixedNow },
        )
    }

    @After
    fun tearDown() {
        try {
            clearAndJoinTrackedViewModels()
            if (::container.isInitialized) {
                container.close()
            }
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            Dispatchers.resetMain()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun editor_validatesBlankSummaryAndDueBeforeStart_andPreventsParentCycles() = runBlocking {
        val parent = container.taskRepository.upsertLocalTask(
            TodoTask(id = "p1", uid = "uid-p1", collectionId = "local", summary = "Parent"),
        )
        val child = container.taskRepository.upsertLocalTask(
            TodoTask(id = "c1", uid = "uid-c1", collectionId = "local", summary = "Child", parentUid = parent.uid),
        )

        val editor = createTrackedViewModel {
            TaskEditorViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }

        editor.load(taskId = parent.id, initialParentUid = null)
        withTimeout(5_000) { editor.uiState.first { it.isLoaded } }
        assertThat(editor.uiState.value.availableParents.map { it.uid }).doesNotContain(child.uid)

        editor.selectParent(child.uid)
        assertThat(editor.uiState.value.validationErrors).isNotEmpty()

        editor.updateSummary("   ")
        editor.saveTask()
        assertThat(editor.uiState.value.validationErrors).isNotEmpty()
        assertThat(editor.uiState.value.savedSuccessfully).isFalse()

        editor.updateSummary("Parent Updated")
        editor.updateDtStart(Instant.parse("2026-12-10T12:00:00Z"))
        editor.updateDue(Instant.parse("2026-12-10T09:00:00Z"))
        editor.saveTask()
        assertThat(editor.uiState.value.validationErrors.any { it.contains("Due date") }).isTrue()
        assertThat(editor.uiState.value.savedSuccessfully).isFalse()
    }

    @Test
    fun editor_savesFullVTodoFields_andPreservesExtraProperties() = runBlocking {
        val existing = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "edit-1",
                uid = "uid-edit-1",
                collectionId = "local",
                summary = "Initial",
                extraProperties = mapOf("X-CUSTOM-FLAG" to "keep-me"),
                sequence = 4,
                etag = "\"etag-4\"",
                remoteHref = "https://example.com/uid-edit-1.ics",
            ),
        )

        val editor = createTrackedViewModel {
            TaskEditorViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }
        editor.load(taskId = existing.id, initialParentUid = null)
        withTimeout(5_000) { editor.uiState.first { it.isLoaded } }

        editor.updateSummary("Full VTODO Task")
        editor.updateDescription("Detailed description")
        editor.updateStatus(TaskStatus.IN_PROCESS)
        editor.updatePercentComplete(65)
        editor.updatePriority(2)
        editor.updateDtStart(Instant.parse("2026-12-04T09:00:00Z"))
        editor.updateDue(Instant.parse("2026-12-04T17:00:00Z"))
        editor.addCategory("Work")
        editor.addCategory("Urgent")
        editor.updateRecurrenceFrequency(RecurrenceFrequency.WEEKLY)
        editor.updateRecurrenceInterval(2)
        editor.toggleRecurrenceWeekday("MO")
        editor.toggleRecurrenceWeekday("FR")
        editor.addExDate(Instant.parse("2026-12-11T09:00:00Z"))
        editor.addRDate(Instant.parse("2026-12-12T09:00:00Z"))
        editor.addReminder(offsetMinutes = -30, relation = ReminderRelation.END, action = ReminderAction.AUDIO)
        editor.saveTask()
        withTimeout(5_000) { editor.uiState.first { it.savedSuccessfully } }

        val saved = container.taskRepository.getTask(existing.id)!!
        assertThat(saved.summary).isEqualTo("Full VTODO Task")
        assertThat(saved.description).isEqualTo("Detailed description")
        assertThat(saved.status).isEqualTo(TaskStatus.IN_PROCESS)
        assertThat(saved.percentComplete).isEqualTo(65)
        assertThat(saved.priority).isEqualTo(2)
        assertThat(saved.categories).containsExactly("Work", "Urgent")
        assertThat(saved.recurrenceRule).isEqualTo("FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,FR")
        assertThat(saved.exDates).hasSize(1)
        assertThat(saved.rDates).hasSize(1)
        assertThat(saved.reminders).hasSize(1)
        assertThat(saved.extraProperties).containsEntry("X-CUSTOM-FLAG", "keep-me")
        assertThat(saved.sequence).isEqualTo(4)
        assertThat(saved.etag).isEqualTo("\"etag-4\"")
    }

    @Test
    fun taskList_filtersSearchesSortsAndTogglesCompletion() = runBlocking {
        container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "t1",
                uid = "u1",
                collectionId = "local",
                summary = "Urgent fix",
                priority = 1,
                due = fixedNow.plusSeconds(3600),
                categories = listOf("Work"),
            ),
        )
        container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "t2",
                uid = "u2",
                collectionId = "local",
                summary = "Groceries",
                priority = 9,
                due = fixedNow.plusSeconds(86400 * 3),
                categories = listOf("Home"),
            ),
        )

        val vm = createTrackedViewModel {
            TaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }

        val initial = withTimeout(5_000) { vm.uiState.first { it.allTasks.size == 2 } }
        assertThat(initial.visibleTasks).hasSize(2)

        vm.setQuickFilter(QuickTaskFilter.HIGH_PRIORITY)
        val highOnly = withTimeout(5_000) {
            vm.uiState.first { it.quickFilter == QuickTaskFilter.HIGH_PRIORITY && it.visibleTasks.size == 1 }
        }
        assertThat(highOnly.visibleTasks.single().id).isEqualTo("t1")

        vm.setQuickFilter(QuickTaskFilter.ALL)
        vm.setSearchQuery("groc")
        val searched = withTimeout(5_000) {
            vm.uiState.first { it.visibleTasks.size == 1 && it.searchQuery == "groc" }
        }
        assertThat(searched.visibleTasks.single().id).isEqualTo("t2")

        vm.setSearchQuery("")
        vm.setSortOrder(TaskSortOrder.SUMMARY)
        vm.toggleComplete("t1")
        val updatedList = withTimeout(5_000) {
            container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first { tasks ->
                tasks.firstOrNull { it.id == "t1" }?.status == TaskStatus.COMPLETED
            }
        }
        val updated = updatedList.first { it.id == "t1" }
        assertThat(updated.status).isEqualTo(TaskStatus.COMPLETED)
        assertThat(updated.percentComplete).isEqualTo(100)
    }

    @Test
    fun editor_preservesRruleUntilByMonthDayByMonth_ignoresDuplicateLoad_andClearsAbsoluteTriggerOnRelativeEdit() =
        runBlocking {
            val rrule = "FREQ=MONTHLY;BYMONTHDAY=15;BYMONTH=6;UNTIL=20270615T000000Z"
            val absTrigger = Instant.parse("2026-12-25T09:00:00Z")
            val existing = container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "rrule-abs-1",
                    uid = "uid-rrule-abs-1",
                    collectionId = "local",
                    summary = "Original Monthly",
                    recurrenceRule = rrule,
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-rem",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            triggerAt = absTrigger,
                        ),
                    ),
                ),
            )

            val editor = createTrackedViewModel {
                TaskEditorViewModel(
                    taskRepository = container.taskRepository,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    ioDispatcher = Dispatchers.IO,
                    nowProvider = { fixedNow },
                )
            }
            editor.load(taskId = existing.id, initialParentUid = null)
            withTimeout(5_000) { editor.uiState.first { it.isLoaded } }

            // User edits summary, then config change / recomposition triggers load(existing.id, null) again
            editor.updateSummary("Edited Monthly")
            editor.load(taskId = existing.id, initialParentUid = null)
            assertThat(editor.uiState.value.summary).isEqualTo("Edited Monthly")

            // Switching absolute-trigger reminder to relative offset/relation clears triggerAt
            editor.setReminderRelativeOffset(0, -15)
            assertThat(editor.uiState.value.reminders.single().offsetMinutes).isEqualTo(-15)
            assertThat(editor.uiState.value.reminders.single().triggerAt).isNull()
            editor.setReminderRelation(0, ReminderRelation.END)
            assertThat(editor.uiState.value.reminders.single().relation).isEqualTo(ReminderRelation.END)
            assertThat(editor.uiState.value.reminders.single().triggerAt).isNull()

            editor.saveTask()
            withTimeout(5_000) { editor.uiState.first { it.savedSuccessfully } }

            val saved = container.taskRepository.getTask(existing.id)!!
            assertThat(saved.summary).isEqualTo("Edited Monthly")
            assertThat(saved.recurrenceRule).isEqualTo(rrule)
            assertThat(saved.reminders.single().triggerAt).isNull()
            assertThat(saved.reminders.single().offsetMinutes).isEqualTo(-15)
            assertThat(saved.reminders.single().relation).isEqualTo(ReminderRelation.END)
        }

    @Test
    fun taskList_syncNowAndExportIcsWorkWithoutUiCollector_andCancelsDeletedReminders() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val alarmManager = context.getSystemService(AlarmManager::class.java)!!
            val shadowAlarm = shadowOf(alarmManager)
            org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)

            val colUrl = "https://cal.example.com/tasks/"
            val syncedTask = TodoTask(
                id = "sync-rem-1",
                uid = "uid-sync-rem-1",
                collectionId = colUrl,
                summary = "Synced task",
                due = fixedNow.plusSeconds(3600),
                reminders = listOf(TaskReminder(id = "sr-1", offsetMinutes = -15, relation = ReminderRelation.END)),
            )

            var remoteBatch: List<TodoTask> = listOf(syncedTask)
            val dynamicCoordinator = object : SyncCoordinator {
                override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                    container.taskRepository.applyRemoteSyncResult(
                        collectionId = colUrl,
                        remoteTasks = remoteBatch,
                        deleteMissingSyncedTasks = true,
                    )
                    return SyncOutcome.Success(1, remoteBatch.size, 0)
                }

                override suspend fun resolveConflictAcceptServer(taskId: String): SyncOutcome {
                    container.taskRepository.markMutationSynced(taskId, newEtag = null, newCollectionId = colUrl)
                    return syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                }

                override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
                override fun cancelPeriodicSync() = Unit
            }

            val vm = createTrackedViewModel {
                TaskListViewModel(
                    taskRepository = container.taskRepository,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = dynamicCoordinator,
                    icsFileService = container.icsFileService,
                    reminderScheduler = container.reminderScheduler,
                    watchInstallCoordinator = container.watchInstallCoordinator,
                    ioDispatcher = Dispatchers.IO,
                    nowProvider = { fixedNow },
                )
            }

            // Do NOT collect vm.uiState — verify syncNow and exportIcs query TaskRepository directly
            vm.syncNow()
            withTimeout(5_000) {
                while (shadowAlarm.scheduledAlarms.isEmpty()) {
                    kotlinx.coroutines.delay(20)
                }
            }
            assertThat(shadowAlarm.scheduledAlarms).hasSize(1)

            val exportFile = File(tempFolder.root, "direct_export.ics")
            vm.exportIcs(Uri.fromFile(exportFile))
            withTimeout(5_000) {
                while (!exportFile.exists() || exportFile.length() == 0L) {
                    kotlinx.coroutines.delay(20)
                }
            }
            val exportedTasks = IcsCodec.parseTasks(exportFile.readText())
            assertThat(exportedTasks.map { it.uid }).containsExactly("uid-sync-rem-1")

            // Remote deletes the last task -> syncNow still calls reminderScheduler.syncSchedules(emptyList()) and cancels alarm
            remoteBatch = emptyList()
            vm.syncNow()
            withTimeout(5_000) {
                while (shadowAlarm.scheduledAlarms.isNotEmpty()) {
                    kotlinx.coroutines.delay(20)
                }
            }
            assertThat(shadowAlarm.scheduledAlarms).isEmpty()

            // Verify acceptServerConflictTask clears CONFLICT & outbox and pulls server state
            container.taskRepository.applyRemoteSyncResult(colUrl, listOf(syncedTask))
            container.taskRepository.upsertLocalTask(syncedTask.copy(summary = "Local conflicted edit"))
            container.taskRepository.markMutationConflict(syncedTask.id, "412")
            assertThat(container.taskRepository.getTask(syncedTask.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            remoteBatch = listOf(syncedTask.copy(summary = "Server winner"))
            vm.acceptServerConflictTask(container.taskRepository.getTask(syncedTask.id)!!)
            withTimeout(5_000) {
                while (
                    container.taskRepository.getTask(syncedTask.id)?.let {
                        it.syncState == SyncState.SYNCED && it.summary == "Server winner"
                    } != true
                ) {
                    kotlinx.coroutines.delay(20)
                }
            }
            assertThat(container.taskRepository.getTask(syncedTask.id)?.summary).isEqualTo("Server winner")
            assertThat(container.taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun taskList_rapidPullToRefresh_coalescesFollowUpSyncAndEmitsDistinctConsecutiveErrorEvents() =
        runBlocking {
            val firstSyncStarted = CompletableDeferred<Unit>()
            val releaseFirstSync = CompletableDeferred<Unit>()
            val secondSyncCompleted = CompletableDeferred<Unit>()
            val recordedTriggers = mutableListOf<SyncTrigger>()
            var callCount = 0

            val controlledCoordinator = object : SyncCoordinator {
                override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                    callCount++
                    val index = callCount
                    recordedTriggers += trigger
                    return when (index) {
                        1 -> {
                            firstSyncStarted.complete(Unit)
                            releaseFirstSync.await()
                            SyncOutcome.Success(syncedCollections = 1, pulledTasks = 1, pushedMutations = 0)
                        }
                        2 -> {
                            secondSyncCompleted.complete(Unit)
                            SyncOutcome.Failure("HTTP 401 Unauthorized", retryable = false)
                        }
                        else -> SyncOutcome.Failure("HTTP 401 Unauthorized", retryable = false)
                    }
                }

                override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
                override fun cancelPeriodicSync() = Unit
            }

            val vm = createTrackedViewModel {
                TaskListViewModel(
                    taskRepository = container.taskRepository,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = controlledCoordinator,
                    icsFileService = container.icsFileService,
                    reminderScheduler = container.reminderScheduler,
                    watchInstallCoordinator = container.watchInstallCoordinator,
                    ioDispatcher = Dispatchers.IO,
                    nowProvider = { fixedNow },
                )
            }
            val collectorJob = launch { vm.uiState.collect { } }
            try {
                vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                withTimeout(5_000) { firstSyncStarted.await() }
                withTimeout(5_000) { vm.uiState.first { it.isSyncing } }

                // Queue multiple manual pull-to-refresh calls while sync #1 is in flight -> coalesced to one follow-up
                vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                releaseFirstSync.complete(Unit)

                withTimeout(5_000) { secondSyncCompleted.await() }
                val afterSecond = withTimeout(5_000) {
                    vm.uiState.first { !it.isSyncing && it.statusMessageEvent != null }
                }
                assertThat(recordedTriggers).hasSize(2)
                assertThat(afterSecond.statusMessage).isEqualTo("HTTP 401 Unauthorized")
                val firstErrorId = afterSecond.statusMessageEvent!!.id

                // A 3rd sync producing the exact same error string emits a strictly newer event ID
                vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                val afterThird = withTimeout(5_000) {
                    vm.uiState.first { !it.isSyncing && (it.statusMessageEvent?.id ?: 0L) > firstErrorId }
                }
                val secondErrorId = afterThird.statusMessageEvent!!.id
                assertThat(secondErrorId).isGreaterThan(firstErrorId)
                assertThat(afterThird.statusMessage).isEqualTo("HTTP 401 Unauthorized")

                // Stale clear from firstErrorId must not wipe secondErrorId; matching clear does
                vm.clearStatusMessage(firstErrorId)
                assertThat(vm.uiState.value.statusMessageEvent?.id).isEqualTo(secondErrorId)
                vm.clearStatusMessage(secondErrorId)
                withTimeout(5_000) { vm.uiState.first { it.statusMessageEvent == null } }
                assertThat(vm.uiState.value.statusMessage).isNull()
            } finally {
                collectorJob.cancel()
            }
        }

    @Test
    fun taskList_acceptServerConflictFailurePreservesConflictAndOutbox_andQueuesConflictActionsDuringActiveSync() =
        runBlocking {
            val colUrl = "https://cal.example.com/tasks/"
            val t1 = TodoTask(
                id = "conf-1",
                uid = "uid-conf-1",
                collectionId = colUrl,
                summary = "Task 1",
                syncState = SyncState.SYNCED,
            )
            val t2 = TodoTask(
                id = "conf-2",
                uid = "uid-conf-2",
                collectionId = colUrl,
                summary = "Task 2",
                syncState = SyncState.SYNCED,
            )
            container.taskRepository.applyRemoteSyncResult(colUrl, listOf(t1, t2))
            val local1 = container.taskRepository.upsertLocalTask(t1.copy(summary = "Local Edit 1"))
            val local2 = container.taskRepository.upsertLocalTask(t2.copy(summary = "Local Edit 2"))
            container.taskRepository.markMutationConflict(local1.id, "412")
            container.taskRepository.markMutationConflict(local2.id, "412")

            val firstSyncStarted = CompletableDeferred<Unit>()
            val releaseFirstSync = CompletableDeferred<Unit>()
            val operations = mutableListOf<String>()
            var failAcceptServer = true

            val coordinator = object : SyncCoordinator {
                override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                    operations += "sync:${trigger.name}"
                    firstSyncStarted.complete(Unit)
                    releaseFirstSync.await()
                    return SyncOutcome.Success(1, 0, 0)
                }

                override suspend fun resolveConflictKeepLocal(taskId: String): SyncOutcome {
                    operations += "keep:$taskId"
                    container.taskRepository.markMutationSynced(taskId, newEtag = "\"v2\"")
                    return SyncOutcome.Success(1, 0, 1)
                }

                override suspend fun resolveConflictAcceptServer(taskId: String): SyncOutcome {
                    operations += "accept:$taskId"
                    if (failAcceptServer) {
                        return SyncOutcome.Failure("HTTP 503 Unavailable", retryable = true)
                    }
                    container.taskRepository.markMutationSynced(taskId, newEtag = null, newCollectionId = colUrl)
                    return SyncOutcome.Success(1, 1, 0)
                }

                override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
                override fun cancelPeriodicSync() = Unit
            }

            val vm = createTrackedViewModel {
                TaskListViewModel(
                    taskRepository = container.taskRepository,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = coordinator,
                    icsFileService = container.icsFileService,
                    reminderScheduler = container.reminderScheduler,
                    watchInstallCoordinator = container.watchInstallCoordinator,
                    ioDispatcher = Dispatchers.IO,
                    nowProvider = { fixedNow },
                )
            }
            val collectorJob = launch { vm.uiState.collect { } }
            try {
                // 1. Start active sync and queue retryConflictTask(local1) + acceptServerConflictTask(local2)
                vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                withTimeout(5_000) { firstSyncStarted.await() }
                withTimeout(5_000) { vm.uiState.first { it.isSyncing } }

                vm.retryConflictTask(local1)
                vm.acceptServerConflictTask(local2)
                assertThat(operations).containsExactly("sync:MANUAL_PULL_TO_REFRESH")

                releaseFirstSync.complete(Unit)
                withTimeout(5_000) { vm.uiState.first { !it.isSyncing } }

                assertThat(operations).containsExactly(
                    "sync:MANUAL_PULL_TO_REFRESH",
                    "keep:${local1.id}",
                    "accept:${local2.id}",
                ).inOrder()
                // local1 resolved; local2 failed with 503 -> CONFLICT & outbox MUST remain preserved!
                assertThat(container.taskRepository.getTask(local1.id)?.syncState).isEqualTo(SyncState.SYNCED)
                assertThat(container.taskRepository.getTask(local2.id)?.syncState).isEqualTo(SyncState.CONFLICT)
                assertThat(container.taskRepository.getPendingOperations().map { it.taskId })
                    .containsExactly(local2.id)

                // 2. Retry acceptServerConflictTask when server succeeds -> clears CONFLICT & outbox
                failAcceptServer = false
                vm.acceptServerConflictTask(local2)
                withTimeout(5_000) {
                    while (container.taskRepository.getTask(local2.id)?.syncState != SyncState.SYNCED) {
                        kotlinx.coroutines.delay(20)
                    }
                }
                assertThat(container.taskRepository.getPendingOperations()).isEmpty()
            } finally {
                collectorJob.cancel()
            }
        }

    @Test
    fun taskListViewModel_surfacesStorageAndSyncErrorsWithoutCrashingScope() = runBlocking {
        val throwingCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                throw java.io.IOException("Simulated sync explosion")
            }

            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }
        val vm = createTrackedViewModel {
            TaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = throwingCoordinator,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }
        val collectorJob = launch { vm.uiState.collect { } }
        try {
            vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            val afterError = withTimeout(5_000) {
                vm.uiState.first { !it.isSyncing && it.statusMessage == "Simulated sync explosion" }
            }
            assertThat(afterError.isSyncing).isFalse()

            // Import from nonexistent file -> surfaces error cleanly without crashing scope
            vm.importIcs(Uri.fromFile(File(tempFolder.root, "missing_file.ics")))
            val afterImportErr = withTimeout(5_000) {
                vm.uiState.first { it.statusMessage?.startsWith("Import failed:") == true }
            }
            assertThat(afterImportErr.statusMessage).contains("Import failed:")
        } finally {
            collectorJob.cancel()
        }
    }

    @Test
    fun taskEditorViewModel_resetsIsSavingOnFailure_andRecoversOnRetry() = runBlocking {
        var failSave = true
        val flakyTaskRepo = object : TaskRepository by container.taskRepository {
            override suspend fun upsertLocalTask(task: TodoTask): TodoTask {
                if (failSave) {
                    failSave = false
                    throw java.io.IOException("Simulated editor DB write failure")
                }
                return container.taskRepository.upsertLocalTask(task)
            }
        }
        val editor = createTrackedViewModel {
            TaskEditorViewModel(
                taskRepository = flakyTaskRepo,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }
        editor.load(taskId = null, initialParentUid = null)
        withTimeout(5_000) { editor.uiState.first { it.isLoaded } }

        editor.updateSummary("Task after failure")
        editor.saveTask()
        val afterFailure = withTimeout(5_000) {
            editor.uiState.first { !it.isSaving && it.validationErrors.isNotEmpty() }
        }
        assertThat(afterFailure.savedSuccessfully).isFalse()
        assertThat(afterFailure.validationErrors).contains("Simulated editor DB write failure")

        editor.saveTask()
        val afterSuccess = withTimeout(5_000) {
            editor.uiState.first { it.savedSuccessfully && !it.isSaving }
        }
        assertThat(afterSuccess.savedSuccessfully).isTrue()
    }

    @Test
    fun taskEditorViewModel_loadRetryAfterCancellationAndTransientFailure_reloadsExistingTask() = runBlocking {
        val existing = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "retry-load-1",
                uid = "uid-retry-load-1",
                collectionId = "local",
                summary = "Recovered Existing Task",
                description = "Stored notes",
                priority = 2,
            ),
        )
        val attempts = AtomicInteger(0)
        val flakyTaskRepo = object : TaskRepository by container.taskRepository {
            override suspend fun getTask(id: String): TodoTask? {
                return when (attempts.incrementAndGet()) {
                    1 -> throw kotlinx.coroutines.CancellationException("Simulated load cancel")
                    2 -> throw java.io.IOException("Transient load error")
                    else -> container.taskRepository.getTask(id)
                }
            }
        }
        val editor = createTrackedViewModel {
            TaskEditorViewModel(
                taskRepository = flakyTaskRepo,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }

        // Attempt 1: cancelled mid-load -> must NOT wedge loadedKey
        editor.load(taskId = existing.id, initialParentUid = null)
        withTimeout(5_000) {
            while (attempts.get() < 1) {
                kotlinx.coroutines.delay(10)
            }
            while (true) {
                val children = editor.viewModelScope.coroutineContext.job.children.toList()
                if (children.isEmpty()) break
                children.forEach { it.join() }
            }
        }
        assertThat(editor.uiState.value.isEditingExisting).isFalse()
        assertThat(editor.uiState.value.isInitialized).isFalse()
        assertThat(editor.uiState.value.validationErrors).isEmpty()

        // Attempt 2: transient IOException -> surfaces error with isLoaded=true, must NOT wedge loadedKey
        editor.load(taskId = existing.id, initialParentUid = null)
        val afterFailure = withTimeout(5_000) {
            editor.uiState.first { it.isLoaded && it.validationErrors.contains("Transient load error") }
        }
        assertThat(afterFailure.isEditingExisting).isFalse()
        assertThat(afterFailure.taskId).isEmpty()

        // Attempt 3: retry succeeds -> reloads existing task and clears stale error
        editor.load(taskId = existing.id, initialParentUid = null)
        val reloaded = withTimeout(5_000) {
            editor.uiState.first { it.isLoaded && it.isEditingExisting }
        }
        assertThat(reloaded.taskId).isEqualTo(existing.id)
        assertThat(reloaded.summary).isEqualTo("Recovered Existing Task")
        assertThat(reloaded.description).isEqualTo("Stored notes")
        assertThat(reloaded.priority).isEqualTo(2)
        assertThat(reloaded.validationErrors).isEmpty()
    }

    @Test
    fun taskEditorViewModel_concurrentOffMainSaveTask_launchesSingleUpsertAndResetsIsSaving() = runBlocking {
        val upsertStarted = CompletableDeferred<Unit>()
        val releaseUpsert = CompletableDeferred<Unit>()
        val upsertCount = AtomicInteger(0)
        val gatedRepo = object : TaskRepository by container.taskRepository {
            override suspend fun upsertLocalTask(task: TodoTask): TodoTask {
                upsertCount.incrementAndGet()
                upsertStarted.complete(Unit)
                releaseUpsert.await()
                return container.taskRepository.upsertLocalTask(task)
            }
        }
        val editor = createTrackedViewModel {
            TaskEditorViewModel(
                taskRepository = gatedRepo,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }
        editor.load(taskId = null, initialParentUid = null)
        withTimeout(5_000) { editor.uiState.first { it.isLoaded } }

        // Early validation failure must release isSaving/inFlightSave cleanly
        editor.updateSummary("   ")
        editor.saveTask()
        assertThat(editor.uiState.value.isSaving).isFalse()
        assertThat(editor.uiState.value.validationErrors).isNotEmpty()

        editor.updateSummary("Concurrent off-Main save")

        val startGate = CompletableDeferred<Unit>()
        val callers = (1..8).map {
            async(Dispatchers.Default) {
                startGate.await()
                editor.saveTask()
            }
        }
        startGate.complete(Unit)
        callers.awaitAll()

        withTimeout(5_000) { upsertStarted.await() }
        assertThat(editor.uiState.value.isSaving).isTrue()
        assertThat(upsertCount.get()).isEqualTo(1)

        releaseUpsert.complete(Unit)
        val afterSave = withTimeout(5_000) {
            editor.uiState.first { it.savedSuccessfully && !it.isSaving }
        }
        assertThat(upsertCount.get()).isEqualTo(1)
        assertThat(afterSave.isSaving).isFalse()
        assertThat(afterSave.validationErrors).isEmpty()
    }

    @Test
    fun taskEditorViewModel_concurrentOffMainLoadStorm_neverClobbersIsLoaded() = runBlocking {
        val taskA = TodoTask(
            id = "storm-task-a",
            uid = "uid-storm-task-a",
            collectionId = "local",
            summary = "Alpha Task",
        )
        val taskB = TodoTask(
            id = "storm-task-b",
            uid = "uid-storm-task-b",
            collectionId = "local",
            summary = "Beta Task",
        )
        val tasks = listOf(taskA, taskB)
        val fastTaskRepo = object : TaskRepository by container.taskRepository {
            override fun observeTasks(filter: TaskFilter) = flowOf(tasks)
            override suspend fun getTask(id: String): TodoTask? = when (id) {
                taskA.id -> taskA
                taskB.id -> taskB
                else -> null
            }
        }
        val fastSettingsRepo = object : SettingsRepository by container.settingsRepository {
            override suspend fun getAppSettings(): AppSettings = AppSettings()
            override suspend fun getSyncConfig(): SyncConfig = SyncConfig()
        }

        val editor = createTrackedViewModel {
            TaskEditorViewModel(
                taskRepository = fastTaskRepo,
                settingsRepository = fastSettingsRepo,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                ioDispatcher = Dispatchers.Default,
                nowProvider = { fixedNow },
            )
        }

        var wedgedRounds = 0
        for (round in 1..2_000) {
            val gate = CompletableDeferred<Unit>()
            val callers = (0 until 4).map { idx ->
                val targetId = if ((round + idx) % 2 == 0) taskA.id else taskB.id
                async(Dispatchers.Default) {
                    gate.await()
                    editor.load(taskId = targetId, initialParentUid = null)
                }
            }
            gate.complete(Unit)
            callers.awaitAll()
            while (true) {
                val children = editor.viewModelScope.coroutineContext.job.children.toList()
                if (children.isEmpty()) break
                children.forEach { it.join() }
            }
            if (!editor.uiState.value.isLoaded) {
                wedgedRounds++
            }
        }
        assertThat(wedgedRounds).isEqualTo(0)
        assertThat(editor.uiState.value.isLoaded).isTrue()
    }

    @Test
    fun taskEditorViewModel_deleteTask_serializesWithSaveAndDoubleDelete_andResetsIsSavingOnCancelAndFailure() =
        runBlocking {
            val existing = container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "del-edit-1",
                    uid = "uid-del-edit-1",
                    collectionId = "local",
                    summary = "Task to Delete",
                ),
            )

            // 1. New-task deleteTask() is a no-op
            val newEditor = createTrackedViewModel {
                TaskEditorViewModel(
                    taskRepository = container.taskRepository,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    ioDispatcher = Dispatchers.IO,
                    nowProvider = { fixedNow },
                )
            }
            newEditor.load(taskId = null, initialParentUid = null)
            withTimeout(5_000) { newEditor.uiState.first { it.isLoaded } }
            newEditor.deleteTask()
            assertThat(newEditor.uiState.value.isSaving).isFalse()
            assertThat(newEditor.uiState.value.deletedSuccessfully).isFalse()

            // 2. Gated deleteLocalTask: 8 concurrent deleteTask() + concurrent saveTask() -> single delete, 0 upserts
            val deleteStarted = CompletableDeferred<Unit>()
            val releaseDelete = CompletableDeferred<Unit>()
            val deleteCount = AtomicInteger(0)
            val upsertCount = AtomicInteger(0)
            val cancelCount = AtomicInteger(0)
            val gatedRepo = object : TaskRepository by container.taskRepository {
                override suspend fun deleteLocalTask(id: String) {
                    deleteCount.incrementAndGet()
                    deleteStarted.complete(Unit)
                    releaseDelete.await()
                    container.taskRepository.deleteLocalTask(id)
                }

                override suspend fun upsertLocalTask(task: TodoTask): TodoTask {
                    upsertCount.incrementAndGet()
                    return container.taskRepository.upsertLocalTask(task)
                }

                override suspend fun updateLocalTaskIfUnchanged(
                    baseline: TodoTask,
                    updated: TodoTask,
                ): ConditionalUpdateResult {
                    upsertCount.incrementAndGet()
                    return container.taskRepository.updateLocalTaskIfUnchanged(baseline, updated)
                }
            }
            val countingScheduler = object : ReminderScheduler by container.reminderScheduler {
                override suspend fun cancelTaskReminders(taskId: String) {
                    cancelCount.incrementAndGet()
                    container.reminderScheduler.cancelTaskReminders(taskId)
                }
            }

            val editor = createTrackedViewModel {
                TaskEditorViewModel(
                    taskRepository = gatedRepo,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = countingScheduler,
                    ioDispatcher = Dispatchers.IO,
                    nowProvider = { fixedNow },
                )
            }
            editor.load(taskId = existing.id, initialParentUid = null)
            withTimeout(5_000) { editor.uiState.first { it.isLoaded && it.isEditingExisting } }
            editor.updateSummary("Updated before delete")

            val startGate = CompletableDeferred<Unit>()
            val deleteCallers = (1..8).map {
                async(Dispatchers.Default) {
                    startGate.await()
                    editor.deleteTask()
                }
            }
            startGate.complete(Unit)
            deleteCallers.awaitAll()

            withTimeout(5_000) { deleteStarted.await() }
            assertThat(editor.uiState.value.isSaving).isTrue()
            assertThat(deleteCount.get()).isEqualTo(1)
            assertThat(cancelCount.get()).isEqualTo(1)

            // Concurrent saveTask() bursts while deleteTask() is in flight must execute 0 upserts
            val saveCallers = (1..4).map {
                async(Dispatchers.Default) {
                    editor.saveTask()
                }
            }
            saveCallers.awaitAll()
            assertThat(upsertCount.get()).isEqualTo(0)

            releaseDelete.complete(Unit)
            val afterDelete = withTimeout(5_000) {
                editor.uiState.first { it.deletedSuccessfully && !it.isSaving }
            }
            assertThat(afterDelete.deletedSuccessfully).isTrue()
            assertThat(deleteCount.get()).isEqualTo(1)
            assertThat(upsertCount.get()).isEqualTo(0)

            // Post-delete saveTask() must NOT resurrect the deleted task
            editor.saveTask()
            while (true) {
                val children = editor.viewModelScope.coroutineContext.job.children.toList()
                if (children.isEmpty()) break
                children.forEach { it.join() }
            }
            assertThat(upsertCount.get()).isEqualTo(0)
            assertThat(container.taskRepository.getTask(existing.id)).isNull()

            // 3. Gated upsertLocalTask in saveTask(): concurrent deleteTask() executes 0 deletes / 0 cancels
            val existing2 = container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "save-vs-del-2",
                    uid = "uid-save-vs-del-2",
                    collectionId = "local",
                    summary = "Save Wins In Flight",
                ),
            )
            val upsertStarted2 = CompletableDeferred<Unit>()
            val releaseUpsert2 = CompletableDeferred<Unit>()
            val deleteCount2 = AtomicInteger(0)
            val cancelCount2 = AtomicInteger(0)
            val upsertCount2 = AtomicInteger(0)
            val gatedSaveRepo = object : TaskRepository by container.taskRepository {
                override suspend fun upsertLocalTask(task: TodoTask): TodoTask {
                    upsertCount2.incrementAndGet()
                    upsertStarted2.complete(Unit)
                    releaseUpsert2.await()
                    return container.taskRepository.upsertLocalTask(task)
                }

                override suspend fun updateLocalTaskIfUnchanged(
                    baseline: TodoTask,
                    updated: TodoTask,
                ): ConditionalUpdateResult {
                    upsertCount2.incrementAndGet()
                    upsertStarted2.complete(Unit)
                    releaseUpsert2.await()
                    return container.taskRepository.updateLocalTaskIfUnchanged(baseline, updated)
                }

                override suspend fun deleteLocalTask(id: String) {
                    deleteCount2.incrementAndGet()
                    container.taskRepository.deleteLocalTask(id)
                }
            }
            val countingScheduler2 = object : ReminderScheduler by container.reminderScheduler {
                override suspend fun cancelTaskReminders(taskId: String) {
                    cancelCount2.incrementAndGet()
                    container.reminderScheduler.cancelTaskReminders(taskId)
                }
            }
            val saveEditor = createTrackedViewModel {
                TaskEditorViewModel(
                    taskRepository = gatedSaveRepo,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = countingScheduler2,
                    ioDispatcher = Dispatchers.IO,
                    nowProvider = { fixedNow },
                )
            }
            saveEditor.load(taskId = existing2.id, initialParentUid = null)
            withTimeout(5_000) { saveEditor.uiState.first { it.isLoaded && it.isEditingExisting } }
            saveEditor.updateSummary("Saved first")
            saveEditor.saveTask()
            withTimeout(5_000) { upsertStarted2.await() }
            assertThat(saveEditor.uiState.value.isSaving).isTrue()

            saveEditor.deleteTask()
            assertThat(deleteCount2.get()).isEqualTo(0)
            assertThat(cancelCount2.get()).isEqualTo(0)

            releaseUpsert2.complete(Unit)
            withTimeout(5_000) { saveEditor.uiState.first { it.savedSuccessfully && !it.isSaving } }
            assertThat(upsertCount2.get()).isEqualTo(1)
            assertThat(deleteCount2.get()).isEqualTo(0)
            assertThat(cancelCount2.get()).isEqualTo(0)

            // 4. CancellationException and IOException during deleteLocalTask reset isSaving and allow retry
            val existing3 = container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "del-retry-3",
                    uid = "uid-del-retry-3",
                    collectionId = "local",
                    summary = "Retry Delete Task",
                ),
            )
            val deleteAttempts = AtomicInteger(0)
            val flakyDeleteRepo = object : TaskRepository by container.taskRepository {
                override suspend fun deleteLocalTask(id: String) {
                    when (deleteAttempts.incrementAndGet()) {
                        1 -> throw CancellationException("Simulated delete cancel")
                        2 -> throw java.io.IOException("Simulated delete IO failure")
                        else -> container.taskRepository.deleteLocalTask(id)
                    }
                }
            }
            val retryEditor = createTrackedViewModel {
                TaskEditorViewModel(
                    taskRepository = flakyDeleteRepo,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = container.syncCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    ioDispatcher = Dispatchers.IO,
                    nowProvider = { fixedNow },
                )
            }
            retryEditor.load(taskId = existing3.id, initialParentUid = null)
            withTimeout(5_000) { retryEditor.uiState.first { it.isLoaded && it.isEditingExisting } }

            // Attempt 1: CancellationException resets isSaving without surfacing error
            retryEditor.deleteTask()
            while (true) {
                val children = retryEditor.viewModelScope.coroutineContext.job.children.toList()
                if (children.isEmpty()) break
                children.forEach { it.join() }
            }
            assertThat(retryEditor.uiState.value.isSaving).isFalse()
            assertThat(retryEditor.uiState.value.deletedSuccessfully).isFalse()
            assertThat(retryEditor.uiState.value.validationErrors).isEmpty()

            // Attempt 2: IOException resets isSaving and surfaces error
            retryEditor.deleteTask()
            val afterIoFail = withTimeout(5_000) {
                retryEditor.uiState.first { !it.isSaving && it.validationErrors.isNotEmpty() }
            }
            assertThat(afterIoFail.deletedSuccessfully).isFalse()
            assertThat(afterIoFail.validationErrors).contains("Simulated delete IO failure")

            // Attempt 3: Retry succeeds and clears stale error
            retryEditor.deleteTask()
            val afterRetry = withTimeout(5_000) {
                retryEditor.uiState.first { it.deletedSuccessfully && !it.isSaving }
            }
            assertThat(afterRetry.deletedSuccessfully).isTrue()
            assertThat(afterRetry.validationErrors).isEmpty()
        }

    @Test
    fun taskListViewModel_20xConcurrentDoubleToggle_preservesInitialStatus(): Unit = runBlocking {
        val initial = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "vm-double-toggle-1",
                uid = "uid-vm-double-toggle-1",
                collectionId = "local",
                summary = "VM Concurrent Double Toggle",
                status = TaskStatus.NEEDS_ACTION,
                updatedAt = fixedNow,
            ),
        )
        val vm = createTrackedViewModel {
            TaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.Default,
                nowProvider = { fixedNow },
            )
        }
        val baselineChildren = vm.viewModelScope.coroutineContext.job.children.toSet()

        repeat(20) {
            val expectedStatus = container.taskRepository.getTask(initial.id)!!.status
            val gate = CompletableDeferred<Unit>()
            val callers = listOf(
                async(Dispatchers.Default) {
                    gate.await()
                    vm.toggleComplete(initial.id)
                },
                async(Dispatchers.Default) {
                    gate.await()
                    vm.toggleComplete(initial.id)
                },
            )
            gate.complete(Unit)
            withTimeout(5_000) {
                callers.awaitAll()
                while (true) {
                    val children = vm.viewModelScope.coroutineContext.job.children
                        .filter { it !in baselineChildren }
                        .toList()
                    if (children.isEmpty()) break
                    children.forEach { it.join() }
                }
            }
            assertThat(container.taskRepository.getTask(initial.id)?.status).isEqualTo(expectedStatus)
        }
    }

    @Test
    fun taskListViewModel_preCancelledScope_neverWedgesIsSyncingFlag(): Unit = runBlocking {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = TaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            ) as T
        }
        val vm = ViewModelProvider(store, factory)[TaskListViewModel::class.java]
        trackedViewModelStores += store
        trackedViewModelJobs += vm.viewModelScope.coroutineContext.job
        val task = TodoTask(
            id = "precancel-1",
            uid = "uid-precancel-1",
            collectionId = "local",
            summary = "Pre-cancelled task",
        )

        store.clear()

        vm.syncNow()
        assertThat(vm.uiState.value.isSyncing).isFalse()

        vm.retryConflictTask(task)
        assertThat(vm.uiState.value.isSyncing).isFalse()

        vm.acceptServerConflictTask(task)
        assertThat(vm.uiState.value.isSyncing).isFalse()

        val isSyncingField = TaskListViewModel::class.java.getDeclaredField("isSyncingFlow")
        isSyncingField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val internalFlow = isSyncingField.get(vm) as kotlinx.coroutines.flow.StateFlow<Boolean>
        assertThat(internalFlow.value).isFalse()
    }

    @Test
    fun taskList_toggleComplete_surfacesNormalizedSyncOutcomeFailureAndThrowable() = runBlocking {
        container.settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = "https://cal.example.com/dav/",
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf("https://cal.example.com/dav/tasks/"),
            )
        }
        val task = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "toggle-err-1",
                uid = "uid-toggle-err-1",
                collectionId = "https://cal.example.com/dav/tasks/",
                summary = "Toggle Sync Fail Task",
            ),
        )

        var mode = 0
        val failingCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                return if (mode == 0) {
                    SyncOutcome.Failure("ro", retryable = false)
                } else {
                    throw IllegalStateException("xy")
                }
            }

            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }

        val vm = createTrackedViewModel {
            TaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = failingCoordinator,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }
        val collectorJob = launch { vm.uiState.collect { } }
        try {
            vm.toggleComplete(task.id)
            val afterOutcomeFailure = withTimeout(5_000) {
                vm.uiState.first { it.statusMessageEvent != null }
            }
            assertThat(afterOutcomeFailure.statusMessage).isEqualTo("Failed syncing task changes. (ro)")
            assertThat(afterOutcomeFailure.statusMessageEvent?.isError).isTrue()
            val firstEventId = afterOutcomeFailure.statusMessageEvent!!.id

            mode = 1
            vm.toggleComplete(task.id)
            val afterThrowable = withTimeout(5_000) {
                vm.uiState.first { (it.statusMessageEvent?.id ?: 0L) > firstEventId }
            }
            assertThat(afterThrowable.statusMessage)
                .isEqualTo("Failed syncing task changes. (IllegalStateException: xy)")
            assertThat(afterThrowable.statusMessageEvent?.isError).isTrue()
        } finally {
            collectorJob.cancel()
        }
    }

    @Test
    fun editor_saveAndDelete_navigateBackOfflineFirstWhileSurfacingSyncFailureToTaskList() = runBlocking {
        container.settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = "https://cal.example.com/dav/",
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf("https://cal.example.com/dav/tasks/"),
            )
        }
        var nextOutcome: SyncOutcome = SyncOutcome.Failure(
            reason = "HTTP 502 Bad Gateway: Upstream CalDAV error while saving task",
            retryable = true,
        )
        val sharedCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome = nextOutcome
            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }

        val listVm = createTrackedViewModel {
            TaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = sharedCoordinator,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }
        val editorVm = createTrackedViewModel {
            TaskEditorViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = sharedCoordinator,
                reminderScheduler = container.reminderScheduler,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }

        val listCollector = launch { listVm.uiState.collect { } }
        try {
            editorVm.load(taskId = null, initialParentUid = null)
            withTimeout(5_000) { editorVm.uiState.first { it.isLoaded } }

            editorVm.updateSummary("Offline-First Sync Error Task")
            editorVm.saveTask()
            val afterSave = withTimeout(5_000) {
                editorVm.uiState.first { it.savedSuccessfully && !it.isSaving }
            }
            assertThat(afterSave.savedSuccessfully).isTrue()

            val listAfterSave = withTimeout(5_000) {
                listVm.uiState.first { it.statusMessageEvent != null }
            }
            assertThat(listAfterSave.statusMessage)
                .isEqualTo("HTTP 502 Bad Gateway: Upstream CalDAV error while saving task")
            assertThat(listAfterSave.statusMessageEvent?.isError).isTrue()
            val saveEventId = listAfterSave.statusMessageEvent!!.id
            listVm.clearStatusMessage(saveEventId)

            val savedTask = container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                .single { it.summary == "Offline-First Sync Error Task" }

            nextOutcome = SyncOutcome.Failure(reason = "ro", retryable = false)
            val deleteEditorVm = createTrackedViewModel {
                TaskEditorViewModel(
                    taskRepository = container.taskRepository,
                    settingsRepository = container.settingsRepository,
                    syncCoordinator = sharedCoordinator,
                    reminderScheduler = container.reminderScheduler,
                    ioDispatcher = Dispatchers.IO,
                    nowProvider = { fixedNow },
                )
            }
            deleteEditorVm.load(taskId = savedTask.id, initialParentUid = null)
            withTimeout(5_000) { deleteEditorVm.uiState.first { it.isLoaded && it.isEditingExisting } }

            deleteEditorVm.deleteTask()
            val afterDelete = withTimeout(5_000) {
                deleteEditorVm.uiState.first { it.deletedSuccessfully && !it.isSaving }
            }
            assertThat(afterDelete.deletedSuccessfully).isTrue()
            assertThat(container.taskRepository.getTask(savedTask.id)).isNull()

            val listAfterDelete = withTimeout(5_000) {
                listVm.uiState.first { (it.statusMessageEvent?.id ?: 0L) > saveEventId }
            }
            assertThat(listAfterDelete.statusMessage)
                .isEqualTo("Task deleted locally, but sync failed. (ro)")
            assertThat(listAfterDelete.statusMessageEvent?.isError).isTrue()
        } finally {
            listCollector.cancel()
        }
    }

    @Test
    fun taskEditorViewModel_preservesRruleExtraParts_metadata_recurrenceId_andClearsOffsetSeconds(): Unit = runBlocking {
        val originalDtStamp = Instant.parse("2026-12-01T08:00:00Z")
        val existing = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "meta-task-1",
                uid = "uid-meta-1",
                collectionId = "local",
                summary = "Last Weekday Meeting",
                due = fixedNow.plusSeconds(7200),
                recurrenceRule = "FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1",
                dtStamp = originalDtStamp,
                recurrenceId = "20261203T100000Z",
                temporalMetadata = mapOf("X-TZ" to "Europe/Istanbul"),
                reminders = listOf(
                    TaskReminder(
                        id = "sec-rem-1",
                        offsetMinutes = -60,
                        offsetSeconds = -3600,
                        relation = ReminderRelation.END,
                    ),
                ),
            ),
        )
        val editor = createTrackedViewModel {
            TaskEditorViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }
        editor.load(taskId = existing.id, initialParentUid = null)
        withTimeout(5_000) { editor.uiState.first { it.isInitialized } }

        editor.updateSummary("Renamed Last Weekday Meeting")
        editor.setReminderRelativeOffset(0, -15)
        editor.saveTask()
        withTimeout(5_000) { editor.uiState.first { it.savedSuccessfully && !it.isSaving } }

        val saved = container.taskRepository.getTask(existing.id)!!
        assertThat(saved.summary).isEqualTo("Renamed Last Weekday Meeting")
        assertThat(saved.recurrenceRule).contains("BYSETPOS=-1")
        assertThat(saved.dtStamp).isEqualTo(originalDtStamp)
        assertThat(saved.recurrenceId).isEqualTo("20261203T100000Z")
        assertThat(saved.temporalMetadata).containsEntry("X-TZ", "Europe/Istanbul")
        val savedReminder = saved.reminders.single()
        assertThat(savedReminder.offsetMinutes).isEqualTo(-15)
        assertThat(savedReminder.offsetSeconds).isNull()
        assertThat(savedReminder.effectiveOffsetSeconds).isEqualTo(-900L)
    }

    @Test
    fun taskEditorViewModel_blocksEditsAndSaveBeforeInit_rejectsStaleSave_andRefreshesSubtasks(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val existing = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "edit-guard-1",
                uid = "uid-edit-guard-1",
                collectionId = "local",
                summary = "Original",
                description = "Original notes",
            ),
        )
        val gatedRepo = object : TaskRepository by container.taskRepository {
            override suspend fun getTask(id: String): TodoTask? {
                gate.await()
                return container.taskRepository.getTask(id)
            }
        }
        val editor = createTrackedViewModel {
            TaskEditorViewModel(
                taskRepository = gatedRepo,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }
        editor.load(taskId = existing.id, initialParentUid = null)
        // Before load finishes: edits and save must be ignored
        editor.updateSummary("Premature edit")
        editor.saveTask()
        assertThat(editor.uiState.value.summary).isEmpty()
        assertThat(editor.uiState.value.isInitialized).isFalse()

        gate.complete(Unit)
        withTimeout(5_000) { editor.uiState.first { it.isInitialized } }
        assertThat(editor.uiState.value.summary).isEqualTo("Original")

        // Create a subtask and reload the retained editor -> subtasks refresh without losing unsaved edits
        editor.updateSummary("Unsaved local summary")
        container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "sub-1",
                uid = "uid-sub-1",
                collectionId = "local",
                summary = "New Subtask",
                parentUid = existing.uid,
            ),
        )
        editor.load(taskId = existing.id, initialParentUid = null)
        val withSubtask = withTimeout(5_000) { editor.uiState.first { it.subtasks.any { s -> s.id == "sub-1" } } }
        assertThat(withSubtask.summary).isEqualTo("Unsaved local summary")

        // Intervening change in repository -> save must reject stale snapshot without overwriting description
        container.taskRepository.upsertLocalTask(existing.copy(description = "Synced newer description"))
        editor.saveTask()
        val afterConflict = withTimeout(5_000) {
            editor.uiState.first { !it.isSaving && it.validationErrors.isNotEmpty() }
        }
        assertThat(afterConflict.savedSuccessfully).isFalse()
        assertThat(container.taskRepository.getTask(existing.id)?.description).isEqualTo("Synced newer description")
    }

    @Test
    fun taskListViewModel_clearsSelectedCategoryWhenNoTaskContainsIt(): Unit = runBlocking {
        val task = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "cat-task-1",
                uid = "uid-cat-1",
                collectionId = "local",
                summary = "Categorized",
                categories = listOf("Work"),
            ),
        )
        val listVm = createTrackedViewModel {
            TaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }
        val collector = launch(Dispatchers.Main.immediate) { listVm.uiState.collect {} }
        try {
            withTimeout(5_000) { listVm.uiState.first { it.availableCategories == listOf("Work") } }
            listVm.selectCategory("Work")
            withTimeout(5_000) { listVm.uiState.first { it.selectedCategory == "Work" } }

            container.taskRepository.upsertLocalTask(task.copy(categories = emptyList()))
            val updated = withTimeout(5_000) {
                listVm.uiState.first { it.availableCategories.isEmpty() && it.selectedCategory == null }
            }
            assertThat(updated.visibleTasks.map { it.id }).containsExactly(task.id)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun taskEditorViewModel_allowsSaveWhenOnlySyncMetadataChanged_andSubMilliRetry(): Unit = runBlocking {
        val nanoNow = Instant.parse("2026-12-03T10:00:00.123456789Z")
        val col = "https://cloud.example.com/dav/tasks/"
        container.taskRepository.applyRemoteSyncResult(
            col,
            listOf(
                TodoTask(
                    id = "meta-only-1",
                    uid = "uid-meta-only-1",
                    collectionId = col,
                    summary = "Initial Summary",
                    description = "Initial Notes",
                    etag = "\"e1\"",
                    remoteHref = "${col}meta-only-1.ics",
                    syncState = SyncState.SYNCED,
                    updatedAt = nanoNow,
                ),
            ),
        )
        val editor = createTrackedViewModel {
            TaskEditorViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                reminderScheduler = container.reminderScheduler,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { nanoNow },
            )
        }
        editor.load(taskId = "meta-only-1", initialParentUid = null)
        withTimeout(5_000) { editor.uiState.first { it.isInitialized } }

        // Background sync updates only sync bookkeeping (etag, remoteHref, updatedAt) -> save must succeed
        container.taskRepository.markMutationSynced(
            taskId = "meta-only-1",
            newEtag = "\"e2\"",
            newRemoteHref = "${col}renamed.ics",
            newCollectionId = col,
        )
        editor.updateSummary("Edited Summary")
        editor.saveTask()
        val afterSave = withTimeout(5_000) { editor.uiState.first { it.savedSuccessfully && !it.isSaving } }
        assertThat(afterSave.savedSuccessfully).isTrue()
        val stored = container.taskRepository.getTask("meta-only-1")!!
        assertThat(stored.summary).isEqualTo("Edited Summary")
        assertThat(stored.etag).isEqualTo("\"e2\"")
        assertThat(stored.remoteHref).isEqualTo("${col}renamed.ics")

        // Retry with nanosecond baseline against millisecond-rounded Room row must also succeed
        val baselineNano = stored.copy(updatedAt = nanoNow.plusNanos(987654))
        val retryResult = container.taskRepository.updateLocalTaskIfUnchanged(
            baseline = baselineNano,
            updated = baselineNano.copy(summary = "Retry Summary"),
        )
        assertThat(retryResult).isInstanceOf(ConditionalUpdateResult.Updated::class.java)
    }

    @Test
    fun applyAction_returnsFalseOnLocalFailure_andTrueWhenLocalSucceedsDespiteSyncFailure(): Unit = runBlocking {
        val task = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "batch-result-1",
                uid = "uid-batch-result-1",
                collectionId = "local",
                summary = "Batch target",
            ),
        )
        container.settingsRepository.updateSyncConfig {
            SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = "https://cal.example.com/dav/",
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf("https://cal.example.com/dav/tasks/"),
            )
        }
        var failLocalMutation = true
        val flakyRepo = object : TaskRepository by container.taskRepository {
            override suspend fun applyTaskAction(
                ids: Set<String>,
                action: org.aralozkaya.weardo.shared.data.repository.TaskAction,
            ) {
                if (failLocalMutation) {
                    throw java.io.IOException("Simulated local batch failure")
                }
                container.taskRepository.applyTaskAction(ids, action)
            }
        }
        val failingSyncCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome =
                SyncOutcome.Failure("Simulated sync failure", retryable = true)

            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }
        val vm = createTrackedViewModel {
            TaskListViewModel(
                taskRepository = flakyRepo,
                settingsRepository = container.settingsRepository,
                syncCoordinator = failingSyncCoordinator,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }
        val collectorJob = launch { vm.uiState.collect { } }
        try {
            val failedResult = withTimeout(5_000) {
                vm.applyAction(setOf(task.id), org.aralozkaya.weardo.shared.data.repository.TaskAction.COMPLETE)!!.await()
            }
            assertThat(failedResult).isFalse()
            assertThat(container.taskRepository.getTask(task.id)?.status).isEqualTo(TaskStatus.NEEDS_ACTION)

            failLocalMutation = false
            val succeededResult = withTimeout(5_000) {
                vm.applyAction(setOf(task.id), org.aralozkaya.weardo.shared.data.repository.TaskAction.COMPLETE)!!.await()
            }
            assertThat(succeededResult).isTrue()
            assertThat(container.taskRepository.getTask(task.id)?.status).isEqualTo(TaskStatus.COMPLETED)
            // Wait for the async failing sync to finish and surface error without affecting the local result
            withTimeout(5_000) {
                vm.uiState.first { !it.isSyncing && it.statusMessage == "Simulated sync failure" }
            }
        } finally {
            collectorJob.cancel()
        }
    }

    @Test
    fun applyAction_whileSyncActive_queuesLocalMutationAndPreservesManualTrigger(): Unit = runBlocking {
        val task = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "batch-sync-1",
                uid = "uid-batch-sync-1",
                collectionId = "local",
                summary = "Sync queued target",
            ),
        )
        container.settingsRepository.updateSyncConfig {
            SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = "https://cal.example.com/dav/",
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf("https://cal.example.com/dav/tasks/"),
            )
        }
        val triggers = java.util.Collections.synchronizedList(mutableListOf<SyncTrigger>())
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        val callCount = AtomicInteger(0)
        val gatedCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                val n = callCount.incrementAndGet()
                triggers += trigger
                when (n) {
                    1 -> {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    2 -> {
                        secondStarted.complete(Unit)
                        releaseSecond.await()
                    }
                }
                return SyncOutcome.Success(syncedCollections = 1, pulledTasks = 0, pushedMutations = 1)
            }

            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }
        val vm = createTrackedViewModel {
            TaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = gatedCoordinator,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }
        val collectorJob = launch { vm.uiState.collect { } }
        try {
            // Case 1: LOCAL_MUTATION while sync #1 is active queues a follow-up LOCAL_MUTATION sync
            vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            withTimeout(5_000) { firstStarted.await() }
            assertThat(
                withTimeout(5_000) {
                    vm.applyAction(setOf(task.id), org.aralozkaya.weardo.shared.data.repository.TaskAction.COMPLETE)!!.await()
                },
            ).isTrue()
            releaseFirst.complete(Unit)
            withTimeout(5_000) { secondStarted.await() }

            // Case 2: pending MANUAL_PULL_TO_REFRESH is NOT downgraded by a later LOCAL_MUTATION
            vm.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(
                withTimeout(5_000) {
                    vm.applyAction(setOf(task.id), org.aralozkaya.weardo.shared.data.repository.TaskAction.REOPEN)!!.await()
                },
            ).isTrue()
            releaseSecond.complete(Unit)
            withTimeout(5_000) {
                while (triggers.size < 3) {
                    kotlinx.coroutines.delay(10)
                }
                vm.uiState.first { !it.isSyncing }
            }
            assertThat(triggers).containsExactly(
                SyncTrigger.MANUAL_PULL_TO_REFRESH,
                SyncTrigger.LOCAL_MUTATION,
                SyncTrigger.MANUAL_PULL_TO_REFRESH,
            ).inOrder()
        } finally {
            collectorJob.cancel()
        }
    }

    @Test
    fun applyAction_serializesReminderRefreshWithSubsequentReopenMutation(): Unit = runBlocking {
        val task = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "batch-rem-1",
                uid = "uid-batch-rem-1",
                collectionId = "local",
                summary = "Reminder serialized",
                due = fixedNow.plusSeconds(3600),
                reminders = listOf(TaskReminder(id = "r1", offsetMinutes = -15, relation = ReminderRelation.END)),
            ),
        )
        val firstSyncStarted = CompletableDeferred<Unit>()
        val releaseFirstSync = CompletableDeferred<Unit>()
        val syncCall = AtomicInteger(0)
        val observedStatuses = java.util.Collections.synchronizedList(mutableListOf<TaskStatus>())
        val gatedScheduler = object : ReminderScheduler by container.reminderScheduler {
            override suspend fun syncSchedules(tasks: List<TodoTask>) {
                val n = syncCall.incrementAndGet()
                val status = tasks.single { it.id == task.id }.status
                observedStatuses += status
                if (n == 1) {
                    firstSyncStarted.complete(Unit)
                    releaseFirstSync.await()
                }
            }
        }
        val vm = createTrackedViewModel {
            TaskListViewModel(
                taskRepository = container.taskRepository,
                settingsRepository = container.settingsRepository,
                syncCoordinator = container.syncCoordinator,
                icsFileService = container.icsFileService,
                reminderScheduler = gatedScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
                nowProvider = { fixedNow },
            )
        }
        val collectorJob = launch { vm.uiState.collect { } }
        try {
            assertThat(
                withTimeout(5_000) {
                    vm.applyAction(setOf(task.id), org.aralozkaya.weardo.shared.data.repository.TaskAction.COMPLETE)!!.await()
                },
            ).isTrue()
            withTimeout(5_000) { firstSyncStarted.await() }

            // Reopen must wait for the in-flight COMPLETE reminder refresh under mutationMutex
            val reopenDeferred = vm.applyAction(setOf(task.id), org.aralozkaya.weardo.shared.data.repository.TaskAction.REOPEN)!!
            kotlinx.coroutines.delay(50)
            assertThat(reopenDeferred.isCompleted).isFalse()

            releaseFirstSync.complete(Unit)
            assertThat(withTimeout(5_000) { reopenDeferred.await() }).isTrue()
            withTimeout(5_000) {
                while (observedStatuses.size < 2) {
                    kotlinx.coroutines.delay(10)
                }
            }
            assertThat(observedStatuses).containsExactly(TaskStatus.COMPLETED, TaskStatus.NEEDS_ACTION).inOrder()
        } finally {
            collectorJob.cancel()
        }
    }
}
