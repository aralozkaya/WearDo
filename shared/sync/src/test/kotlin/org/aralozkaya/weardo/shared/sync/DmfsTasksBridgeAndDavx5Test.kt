package org.aralozkaya.weardo.shared.sync

import android.content.ContentProvider
import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.data.db.WearDoDatabase
import org.aralozkaya.weardo.shared.data.repository.DataStoreSettingsRepository
import org.aralozkaya.weardo.shared.data.repository.InMemoryCredentialStore
import org.aralozkaya.weardo.shared.data.repository.RoomTaskRepository
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class DmfsTasksBridgeAndDavx5Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Context
    private lateinit var database: WearDoDatabase
    private lateinit var taskRepository: RoomTaskRepository
    private lateinit var settingsRepository: DataStoreSettingsRepository
    private lateinit var bridge: ContentResolverDmfsTasksBridge
    private lateinit var coordinator: DefaultSyncCoordinator

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, WearDoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        taskRepository = RoomTaskRepository(database, testDispatcher)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = TestScope(testDispatcher),
            produceFile = { File(tempFolder.newFolder(), "dmfs_prefs.preferences_pb") },
        )
        settingsRepository = DataStoreSettingsRepository(
            preferencesDataStore = dataStore,
            credentialStore = InMemoryCredentialStore(),
            directoryDao = database.directoryDao(),
            ioDispatcher = testDispatcher,
        )
        bridge = ContentResolverDmfsTasksBridge(context, testDispatcher)
        coordinator = DefaultSyncCoordinator(
            taskRepository = taskRepository,
            settingsRepository = settingsRepository,
            calDavClient = CalDavClient(ioDispatcher = testDispatcher),
            dmfsTasksBridge = bridge,
            ioDispatcher = testDispatcher,
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun missingProvider_returnsProviderMissingAndNonRetryableFailure() = runTest(testDispatcher) {
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
        assertThat(bridge.checkAvailability()).isEqualTo(DmfsAvailability.ProviderMissing)

        val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((outcome as SyncOutcome.Failure).retryable).isFalse()
    }

    @Test
    fun permissionDeniedProvider_returnsPermissionDeniedGracefully() = runTest(testDispatcher) {
        val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
            .create(DmfsTasksContract.AUTHORITY)
            .get()
        provider.denyRead = true

        assertThat(bridge.checkAvailability()).isEqualTo(DmfsAvailability.PermissionDenied)

        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
        val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((outcome as SyncOutcome.Failure).retryable).isFalse()
    }

    @Test
    fun dmfsProvider_roundTripsFullVTodoFieldsAndSyncsCoordinator() = runTest(testDispatcher) {
        val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
            .create(DmfsTasksContract.AUTHORITY)
            .get()
        val listId = provider.insertTaskList("Work Tasks")

        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

        val dtStart = Instant.parse("2026-12-05T09:00:00Z")
        val due = Instant.parse("2026-12-05T17:00:00Z")
        val local = TodoTask(
            id = "dmfs-local-1",
            uid = "uid-dmfs-1",
            collectionId = ContentResolverDmfsTasksBridge.collectionIdForList(listId),
            summary = "Prepare release",
            description = "Verify DAVx5 bridge",
            status = TaskStatus.IN_PROCESS,
            priority = 1,
            dtStart = dtStart,
            due = due,
            percentComplete = 50,
            categories = listOf("Work", "Release"),
            recurrenceRule = "FREQ=WEEKLY;INTERVAL=1",
            parentUid = "uid-parent-0",
            reminders = listOf(
                TaskReminder(
                    id = "rem-dmfs-1",
                    offsetMinutes = -30,
                    relation = ReminderRelation.START,
                    action = ReminderAction.DISPLAY,
                    description = "Soon",
                ),
            ),
        )
        taskRepository.upsertLocalTask(local)

        val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 1, pushedMutations = 1))

        val synced = taskRepository.observeTasks(TaskFilter()).first().single()
        assertThat(synced.summary).isEqualTo("Prepare release")
        assertThat(synced.description).isEqualTo("Verify DAVx5 bridge")
        assertThat(synced.status).isEqualTo(TaskStatus.IN_PROCESS)
        assertThat(synced.priority).isEqualTo(1)
        assertThat(synced.dtStart).isEqualTo(dtStart)
        assertThat(synced.due).isEqualTo(due)
        assertThat(synced.percentComplete).isEqualTo(50)
        assertThat(synced.categories).containsExactly("Work", "Release")
        assertThat(synced.recurrenceRule).isEqualTo("FREQ=WEEKLY;INTERVAL=1")
        assertThat(synced.parentUid).isEqualTo("uid-parent-0")
        assertThat(synced.reminders).isNotEmpty()
    }

    @Test
    fun davx5SetupHelper_buildsExpectedExplicitLoginIntent() {
        val intent = Davx5SetupHelper.buildLoginIntent(
            serverUrl = " https://cloud.example.com/remote.php/dav ",
            username = "alice",
            password = "secret",
        )
        assertThat(intent.component?.packageName).isEqualTo("at.bitfire.davdroid")
        assertThat(intent.component?.className).isEqualTo("at.bitfire.davdroid.ui.setup.LoginActivity")
        assertThat(intent.getStringExtra("url")).isEqualTo("https://cloud.example.com/remote.php/dav")
        assertThat(intent.getStringExtra("username")).isEqualTo("alice")
        assertThat(intent.getStringExtra("password")).isEqualTo("secret")
        assertThat(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK).isEqualTo(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @Test
    fun dmfsProvider_migratesLocalTaskWithoutDuplication_andDoesNotDuplicateRemindersOnRoundTrip() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY)
                .get()
            val listId = provider.insertTaskList("Personal")
            val dmfsCollectionId = ContentResolverDmfsTasksBridge.collectionIdForList(listId)

            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            val dtStart = Instant.parse("2026-12-10T10:00:00Z")
            val absTrigger = Instant.parse("2026-12-10T12:00:00Z")
            taskRepository.upsertLocalTask(
                TodoTask(
                    id = "off-dmfs-1",
                    uid = "uid-off-dmfs-1",
                    collectionId = "local",
                    summary = "Offline task with relative and absolute reminders",
                    dtStart = dtStart,
                    reminders = listOf(
                        TaskReminder(
                            id = "rel-1",
                            offsetMinutes = -15,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                        ),
                        TaskReminder(
                            id = "abs-1",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.AUDIO,
                            triggerAt = absTrigger,
                        ),
                    ),
                ),
            )

            val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(outcome).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 1, pushedMutations = 1))

            val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(allTasks).hasSize(1)
            val synced = allTasks.single()
            assertThat(synced.collectionId).isEqualTo(dmfsCollectionId)
            assertThat(synced.reminders).hasSize(2)
            assertThat(synced.reminders.count { it.triggerAt == null && it.offsetMinutes == -15 }).isEqualTo(1)
            assertThat(synced.reminders.count { it.triggerAt == absTrigger && it.action == ReminderAction.AUDIO })
                .isEqualTo(1)
        }

    @Test
    fun softDeletedRowWithSameUid_doesNotBlockRecreateAndSync_andDeleteScopesByListId() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY)
                .get()
            val list1 = provider.insertTaskList("List 1")
            val list2 = provider.insertTaskList("List 2")
            val col1 = ContentResolverDmfsTasksBridge.collectionIdForList(list1)
            val col2 = ContentResolverDmfsTasksBridge.collectionIdForList(list2)

            // Seed a soft-deleted row for uid-soft-1 in list1
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, list1)
                    put(DmfsTasksContract.Tasks.UID, "uid-soft-1")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "uid-soft-1")
                    put(DmfsTasksContract.Tasks.TITLE, "Previously deleted")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                    put(DmfsTasksContract.Tasks.DELETED, 1)
                },
            )

            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            taskRepository.upsertLocalTask(
                TodoTask(
                    id = "recreate-soft-1",
                    uid = "uid-soft-1",
                    collectionId = col1,
                    summary = "Recreated task",
                ),
            )

            val outcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(outcome).isEqualTo(SyncOutcome.Success(syncedCollections = 2, pulledTasks = 1, pushedMutations = 1))

            val tasksInRoom = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(tasksInRoom.map { it.uid }).containsExactly("uid-soft-1")
            assertThat(tasksInRoom.single().summary).isEqualTo("Recreated task")
            assertThat(tasksInRoom.single().syncState).isEqualTo(SyncState.SYNCED)

            // Also verify deleteTask scopes by collectionId when two lists share a UID
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, list2)
                    put(DmfsTasksContract.Tasks.UID, "uid-soft-1")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "uid-soft-1")
                    put(DmfsTasksContract.Tasks.TITLE, "Same UID in list 2")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            assertThat(bridge.deleteTask("uid-soft-1", col2)).isTrue()
            val activeList1Rows = provider.allTaskRows()
                .filter { (it[DmfsTasksContract.Tasks.DELETED] as? Int ?: 0) == 0 }
            assertThat(activeList1Rows).hasSize(1)
            assertThat(activeList1Rows.single()[DmfsTasksContract.Tasks.LIST_ID]).isEqualTo(list1)
        }

    @Test
    fun completedTaskWithPropertyAndAlarmRow_deduplicatesReminder_andIgnoresOrphanedAlarmRow() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY)
                .get()
            val listId = provider.insertTaskList("Tasks")

            val dtStart = Instant.parse("2026-12-10T10:00:00Z")
            val triggerTime = dtStart.minusSeconds(15 * 60L)
            val taskRowId = provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "uid-completed-alarm")
                    put(DmfsTasksContract.Tasks.TITLE, "Completed with alarm")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_COMPLETED)
                    put(DmfsTasksContract.Tasks.DTSTART, dtStart.toEpochMilli())
                    put(DmfsTasksContract.Tasks.COMPLETED, Instant.parse("2026-12-10T11:00:00Z").toEpochMilli())
                },
            )
            provider.insertRawProperty(
                ContentValues().apply {
                    put(DmfsTasksContract.Properties.TASK_ID, taskRowId)
                    put(DmfsTasksContract.Properties.MIMETYPE, DmfsTasksContract.Properties.MIMETYPE_ALARM)
                    put(DmfsTasksContract.Properties.DATA0, -15)
                    put(DmfsTasksContract.Properties.DATA1, DmfsTasksContract.Properties.ALARM_REFERENCE_START_DATE)
                    put(DmfsTasksContract.Properties.DATA2, "Reminder")
                    put(DmfsTasksContract.Properties.DATA3, DmfsTasksContract.Properties.ALARM_TYPE_MESSAGE)
                },
            )
            provider.insertRawAlarm(
                ContentValues().apply {
                    put(DmfsTasksContract.Alarms.TASK_ID, taskRowId)
                    put(DmfsTasksContract.Alarms.ALARM_TIME, triggerTime.toEpochMilli())
                    put(DmfsTasksContract.Alarms.DESCRIPTION, "Reminder")
                    put(DmfsTasksContract.Alarms.ACTION, DmfsTasksContract.Properties.ALARM_TYPE_MESSAGE)
                },
            )
            // Orphaned alarm for non-existent/deleted task row
            provider.insertRawAlarm(
                ContentValues().apply {
                    put(DmfsTasksContract.Alarms.TASK_ID, 99999L)
                    put(DmfsTasksContract.Alarms.ALARM_TIME, triggerTime.toEpochMilli())
                    put(DmfsTasksContract.Alarms.DESCRIPTION, "Orphan")
                    put(DmfsTasksContract.Alarms.ACTION, DmfsTasksContract.Properties.ALARM_TYPE_MESSAGE)
                },
            )

            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(outcome).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 1, pushedMutations = 0))

            val pulled = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
            assertThat(pulled.status).isEqualTo(TaskStatus.COMPLETED)
            assertThat(pulled.reminders).hasSize(1)
            assertThat(pulled.reminders.single().offsetMinutes).isEqualTo(-15)
        }

    @Test
    fun removedOrDisabledTaskList_prunesStaleDmfsTasksWhilePreservingLocalAndCalDavTasks() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY)
                .get()
            val list1 = provider.insertTaskList("Enabled List")
            val list2 = provider.insertTaskList("To Disable")
            val list3 = provider.insertTaskList("To Remove")
            val col1 = ContentResolverDmfsTasksBridge.collectionIdForList(list1)
            val col2 = ContentResolverDmfsTasksBridge.collectionIdForList(list2)
            val col3 = ContentResolverDmfsTasksBridge.collectionIdForList(list3)

            fun seedProviderTask(listId: Long, uid: String, title: String) {
                provider.insertRawTask(
                    ContentValues().apply {
                        put(DmfsTasksContract.Tasks.LIST_ID, listId)
                        put(DmfsTasksContract.Tasks.UID, uid)
                        put(DmfsTasksContract.Tasks.TITLE, title)
                        put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                    },
                )
            }
            seedProviderTask(list1, "uid-l1", "Task L1")
            seedProviderTask(list2, "uid-l2", "Task L2")
            seedProviderTask(list3, "uid-l3", "Task L3")

            // Seed unrelated local & Direct CalDAV tasks that must NEVER be pruned by DAVx5 sync
            taskRepository.applyRemoteSyncResult(
                collectionId = "local",
                remoteTasks = listOf(
                    TodoTask(id = "keep-local", uid = "uid-keep-local", collectionId = "local", summary = "Keep Local"),
                ),
            )
            taskRepository.applyRemoteSyncResult(
                collectionId = "https://dav.example.com/tasks/",
                remoteTasks = listOf(
                    TodoTask(
                        id = "keep-caldav",
                        uid = "uid-keep-caldav",
                        collectionId = "https://dav.example.com/tasks/",
                        summary = "Keep CalDAV",
                    ),
                ),
            )

            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val firstOutcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(firstOutcome).isEqualTo(
                SyncOutcome.Success(syncedCollections = 3, pulledTasks = 3, pushedMutations = 0),
            )

            // Disable list2 (sync_enabled = 0) and remove list3 completely
            provider.setListSyncEnabled(list2, enabled = false)
            provider.removeList(list3)

            // fetchAllTasks still reports list2 in taskLists for UI setup, but excludes it from tasksByCollectionId
            val fetchAfterDisable = bridge.fetchAllTasks()
            assertThat(fetchAfterDisable.taskLists.map { it.id }).containsExactly(list1, list2)
            assertThat(fetchAfterDisable.tasksByCollectionId.keys).containsExactly(col1)
            // Explicitly addressed disabled list must NOT silently retarget to col1
            assertThat(bridge.resolveTargetCollectionId(col2)).isNull()
            // Unaddressed "local" task still resolves to enabled col1
            assertThat(bridge.resolveTargetCollectionId("local")).isEqualTo(col1)

            val secondOutcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(secondOutcome).isEqualTo(
                SyncOutcome.Success(syncedCollections = 1, pulledTasks = 1, pushedMutations = 0),
            )

            val remaining = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(remaining.map { it.collectionId to it.uid }).containsExactly(
                col1 to "uid-l1",
                "local" to "uid-keep-local",
                "https://dav.example.com/tasks/" to "uid-keep-caldav",
            )
            assertThat(remaining.none { it.collectionId == col2 || it.collectionId == col3 }).isTrue()
        }

    @Test
    fun cancellationAfterProviderWritePersistsCleanupBeforeRethrowing() = runTest(testDispatcher) {
        val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
            .create(DmfsTasksContract.AUTHORITY).get()
        val collection = ContentResolverDmfsTasksBridge.collectionIdForList(provider.insertTaskList("Tasks"))
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
        val created = taskRepository.upsertLocalTask(TodoTask("cancel", "cancel", collection, "Temporary"))
        val racing = object : DmfsTasksBridge by bridge {
            override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                val result = bridge.createTaskWithCollection(task)
                taskRepository.deleteLocalTask(task.id)
                kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.cancel()
                return result
            }
        }
        val sync = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            dmfsTasksBridge = racing, ioDispatcher = testDispatcher,
        )
        val attempt = launch { sync.syncNow(SyncTrigger.LOCAL_MUTATION) }
        attempt.join()
        assertThat(attempt.isCancelled).isTrue()
        assertThat(taskRepository.getTask(created.id)?.syncState).isEqualTo(SyncState.PENDING_DELETE)
        assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.DELETE)
        coordinator.syncNow(SyncTrigger.PERIODIC)
        assertThat(provider.allTaskRows()).isEmpty()
    }

    @Test
    fun syncDavx5Provider_pendingCreateDeletedDuringInFlightUpsert_deletesFromProviderBeforeFetch() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY)
                .get()
            val listId = provider.insertTaskList("Tasks")
            val dmfsColId = ContentResolverDmfsTasksBridge.collectionIdForList(listId)

            val task = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "dmfs-race-del",
                    uid = "uid-dmfs-race-del",
                    collectionId = dmfsColId,
                    summary = "Transient DAVx5 task",
                    updatedAt = Instant.parse("2026-12-10T10:00:00Z"),
                ),
            )

            val racingBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    val result = bridge.createTaskWithCollection(task)
                    // Simulate user deleting the PENDING_CREATE task while upsertTask was in-flight
                    taskRepository.deleteLocalTask(task.id)
                    return result
                }
            }
            val racingCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = racingBridge,
                ioDispatcher = testDispatcher,
            )

            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val outcome = racingCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getTask(task.id)).isNull()
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
            assertThat(provider.allTaskRows()).isEmpty()
        }

    @Test
    fun syncDavx5Provider_pendingCreateDeletedDuringInFlightUpsert_cleanupDeleteThrowsOnSync1_retriesAndDeletesOnSync2() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY)
                .get()
            val listId = provider.insertTaskList("Tasks")
            val dmfsColId = ContentResolverDmfsTasksBridge.collectionIdForList(listId)

            val task = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "dmfs-ghost",
                    uid = "u-dmfs-ghost",
                    collectionId = dmfsColId,
                    summary = "Transient DAVx5 ghost",
                    updatedAt = Instant.parse("2026-12-10T10:00:00Z"),
                ),
            )

            var throwOnDelete = true
            val racingBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    val result = bridge.createTaskWithCollection(task)
                    taskRepository.deleteLocalTask(task.id)
                    return result
                }

                override suspend fun deleteTaskResult(taskUid: String, collectionId: String, expectedRemoteHref: String?): DmfsDeleteResult {
                    if (throwOnDelete) {
                        throw IllegalStateException("Transient provider delete failure")
                    }
                    return bridge.deleteTaskResult(taskUid, collectionId, expectedRemoteHref)
                }
            }
            val racingCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = racingBridge,
                ioDispatcher = testDispatcher,
            )

            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            // Sync #1: cleanup delete throws -> retryable failure, hidden PENDING_DELETE tombstone queued
            val firstOutcome = racingCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((firstOutcome as SyncOutcome.Failure).retryable).isTrue()
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().map { it.uid })
                .doesNotContain("u-dmfs-ghost")
            assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.DELETE)

            // Sync #2: delete succeeds -> task remains absent everywhere
            throwOnDelete = false
            val secondOutcome = racingCoordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(secondOutcome).isEqualTo(
                SyncOutcome.Success(syncedCollections = 1, pulledTasks = 0, pushedMutations = 1),
            )
            assertThat(taskRepository.getTask("dmfs-ghost")).isNull()
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
            assertThat(provider.allTaskRows()).isEmpty()
        }

    @Test
    fun dmfsContract_usesOpenTasks142MimeTypesAlarmsTzExdatesAndNoLastModifiedWrite() = runTest(testDispatcher) {
        assertThat(DmfsTasksContract.Properties.ID).isEqualTo("property_id")
        assertThat(DmfsTasksContract.Properties.MIMETYPE_CATEGORY).isEqualTo("vnd.android.cursor.item/category")
        assertThat(DmfsTasksContract.Properties.MIMETYPE_RELATION).isEqualTo("vnd.android.cursor.item/relation")
        assertThat(DmfsTasksContract.Properties.MIMETYPE_ALARM).isEqualTo("vnd.android.cursor.item/alarm")
        assertThat(ContentResolverDmfsTasksBridge.alarmActionToDmfs(ReminderAction.DISPLAY)).isEqualTo(1)
        assertThat(ContentResolverDmfsTasksBridge.alarmActionToDmfs(ReminderAction.EMAIL)).isEqualTo(2)
        assertThat(ContentResolverDmfsTasksBridge.alarmActionToDmfs(ReminderAction.AUDIO)).isEqualTo(4)
        assertThat(ContentResolverDmfsTasksBridge.alarmActionFromDmfs(4)).isEqualTo(ReminderAction.AUDIO)
        assertThat(ContentResolverDmfsTasksBridge.alarmActionFromDmfs(2)).isEqualTo(ReminderAction.EMAIL)
        assertThat(ContentResolverDmfsTasksBridge.alarmActionFromDmfs(1)).isEqualTo(ReminderAction.DISPLAY)

        val exInstant = Instant.parse("2026-12-10T10:00:00Z")
        assertThat(ContentResolverDmfsTasksBridge.formatRfc5545UtcList(listOf(exInstant)))
            .isEqualTo("20261210T100000Z")
        assertThat(ContentResolverDmfsTasksBridge.parseEpochInstantList("20261210T100000Z"))
            .containsExactly(exInstant)

        val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
            .create(DmfsTasksContract.AUTHORITY)
            .get()
        val listId = provider.insertTaskList("OpenTasks")
        val colId = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
        val task = TodoTask(
            id = "ot-1",
            uid = "ot-1",
            collectionId = colId,
            summary = "Contract task",
            dtStart = exInstant,
            exDates = listOf(exInstant),
            reminders = listOf(
                TaskReminder(
                    id = "rem-audio",
                    offsetMinutes = -15,
                    relation = ReminderRelation.START,
                    action = ReminderAction.AUDIO,
                ),
            ),
        )
        val result = bridge.upsertTaskWithCollection(task)
        assertThat(result).isNotNull()
        assertThat(result!!.collectionId).isEqualTo(colId)
        val row = provider.allTaskRows().single()
        assertThat(row[DmfsTasksContract.Tasks.TZ]).isEqualTo("UTC")
        assertThat(row.containsKey(DmfsTasksContract.Tasks.LAST_MODIFIED)).isFalse()
        assertThat(row[DmfsTasksContract.Tasks.EXDATE]).isEqualTo("20261210T100000Z")
        val pulled = bridge.fetchAllTasks().tasksByCollectionId[colId]!!.single()
        assertThat(pulled.exDates).containsExactly(exInstant)
        assertThat(pulled.reminders.single().action).isEqualTo(ReminderAction.AUDIO)
        assertThat(pulled.reminders.single().relation).isEqualTo(ReminderRelation.START)
    }

    @Test
    fun syncCreates499CategoriesAndEditsThemWithoutYieldingBetweenWrites() = runTest(testDispatcher) {
        val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
            .create(DmfsTasksContract.AUTHORITY).get()
        provider.insertTaskList("Other")
        val collection = ContentResolverDmfsTasksBridge.collectionIdForList(provider.insertTaskList("Large"))
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
        val categories = (1..499).map { "category-$it" }
        val task = TodoTask("boundary", "boundary", collection, "Original", categories = categories)
        taskRepository.upsertLocalTask(task)
        assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(provider.lastBatchWrites).isEqualTo(500)
        assertThat(taskRepository.getPendingOperations()).isEmpty()
        val saved = checkNotNull(taskRepository.getTask(task.id))
        assertThat(saved.categories).containsExactlyElementsIn(categories)
        assertThat(saved.remoteHref).isEqualTo("${DmfsTasksContract.TASKS_URI}/${provider.allTaskRows().single()["_id"]}")
        val changed = categories.drop(1) + "replacement"
        taskRepository.upsertLocalTask(saved.copy(summary = "Edited", categories = changed))
        assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(provider.lastBatchWrites).isLessThan(10)
        assertThat(taskRepository.getPendingOperations()).isEmpty()
        val stored = bridge.fetchAllTasks().tasksByCollectionId.getValue(collection).single()
        assertThat(stored.summary).isEqualTo("Edited")
        assertThat(stored.categories).containsExactlyElementsIn(changed)
    }

    @Test
    fun largeUpdatesCompactDeletesAndOversizedWritesLeaveProviderIntact() = runTest(testDispatcher) {
        val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
            .create(DmfsTasksContract.AUTHORITY).get()
        val collection = ContentResolverDmfsTasksBridge.collectionIdForList(provider.insertTaskList("Large"))
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
        val task = TodoTask("large", "large", collection, "Original", categories = (1..250).map { "old-$it" })
        bridge.upsertTask(task)
        val updated = task.copy(summary = "Updated", categories = (1..250).map { "new-$it" })
        bridge.upsertTask(updated)
        assertThat(bridge.fetchAllTasks().tasksByCollectionId.getValue(collection).single().categories)
            .containsExactlyElementsIn(updated.categories)
        val oversized = task.copy(id = "oversized", uid = "oversized", categories = (1..500).map { "item-$it" })
        taskRepository.upsertLocalTask(oversized)
        val failure = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION) as SyncOutcome.Failure
        assertThat(failure.retryable).isFalse()
        assertThat(taskRepository.getPendingOperations().single().taskUid).isEqualTo(oversized.uid)
        assertThat(runCatching { bridge.upsertTask(task.copy(categories = oversized.categories)) }.exceptionOrNull())
            .isInstanceOf(DmfsBatchTooLargeException::class.java)
        val stored = bridge.fetchAllTasks().tasksByCollectionId.getValue(collection).single()
        assertThat(stored.summary).isEqualTo("Updated")
        assertThat(stored.categories).containsExactlyElementsIn(updated.categories)
    }

    @Test
    fun delayedDeleteDoesNotRemoveReplacementWithSameUid() = runTest(testDispatcher) {
        val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
            .create(DmfsTasksContract.AUTHORITY).get()
        val collection = ContentResolverDmfsTasksBridge.collectionIdForList(provider.insertTaskList("Replacement"))
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
        val task = TodoTask("replace", "replace", collection, "Original")
        bridge.upsertTask(task)
        coordinator.syncNow(SyncTrigger.PERIODIC)
        taskRepository.deleteLocalTask(task.id)
        assertThat(bridge.deleteTask(task.uid, collection)).isTrue()
        bridge.upsertTask(task.copy(summary = "Replacement"))
        taskRepository.upsertLocalTask(TodoTask("other", "other", collection, "Other"))
        assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
        val rows = bridge.fetchAllTasks().tasksByCollectionId.getValue(collection)
        assertThat(rows.map { it.summary }).containsExactly("Replacement", "Other")
        assertThat(taskRepository.getTask(task.id)?.summary).isEqualTo("Replacement")
        assertThat(taskRepository.getPendingOperations()).isEmpty()
    }

    @Test
    fun retainedCategoriesAreRecheckedInsideBatchOnRemovalAndRename() = runTest(testDispatcher) {
        val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
            .create(DmfsTasksContract.AUTHORITY).get()
        val collection = ContentResolverDmfsTasksBridge.collectionIdForList(provider.insertTaskList("Concurrent"))
        val task = TodoTask("race", "race", collection, "Original", categories = listOf("work"))
        bridge.upsertTask(task)
        for (remove in listOf(true, false)) {
            val propertyId = provider.allPropertyRows().single()[DmfsTasksContract.Properties.ID] as Long
            val uri = ContentUris.withAppendedId(DmfsTasksContract.PROPERTIES_URI, propertyId)
            provider.beforeNextBatch = {
                if (remove) provider.delete(uri, null, null)
                else provider.update(uri, ContentValues().apply { put(DmfsTasksContract.Properties.DATA1, "other") }, null, null)
            }
            bridge.upsertTask(task.copy(summary = "Edited"))
            val stored = bridge.fetchAllTasks().tasksByCollectionId.getValue(collection).single()
            assertThat(stored.categories).containsExactly("work")
            assertThat(stored.summary).isEqualTo("Edited")
        }
    }

    @Test
    fun inactiveAlarmSurvivesAcceptServerAndExternalReopenButNotExplicitRemoval() = runTest(testDispatcher) {
        val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
            .create(DmfsTasksContract.AUTHORITY).get()
        val collection = ContentResolverDmfsTasksBridge.collectionIdForList(provider.insertTaskList("Reopen"))
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
        val trigger = Instant.parse("2030-01-01T10:00:00Z")
        val task = TodoTask(
            id = "inactive", uid = "inactive", collectionId = collection, summary = "Original",
            status = TaskStatus.COMPLETED, completedAt = Instant.parse("2026-01-01T10:00:00Z"),
            reminders = listOf(TaskReminder(
                id = "absolute", offsetMinutes = 0, relation = ReminderRelation.START,
                action = ReminderAction.AUDIO, triggerAt = trigger,
            )),
        )
        taskRepository.upsertLocalTask(task)
        assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
        taskRepository.upsertLocalTask(task.copy(summary = "Edited"))
        taskRepository.markMutationConflict(task.id, "conflict")
        assertThat(coordinator.resolveConflictAcceptServer(task.id)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(taskRepository.getTask(task.id)?.summary).isEqualTo("Original")
        assertThat(taskRepository.getTask(task.id)?.reminders?.single()?.triggerAt).isEqualTo(trigger)
        assertThat(provider.allAlarmRows()).isEmpty()

        provider.update(DmfsTasksContract.TASKS_URI, ContentValues().apply {
            put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
            putNull(DmfsTasksContract.Tasks.COMPLETED)
        }, null, null)
        provider.rejectAlarmsQuery = true
        repeat(2) {
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            val reopened = checkNotNull(taskRepository.getTask(task.id))
            assertThat(reopened.pendingAlarmRestore).isTrue()
            assertThat(reopened.reminders.single().triggerAt).isEqualTo(trigger)
            assertThat(provider.allAlarmRows()).isEmpty()
        }
        provider.rejectAlarmsQuery = false
        val denied = object : DmfsTasksBridge by bridge {
            override suspend fun restoreReopenedAlarms(task: TodoTask, reminders: List<TaskReminder>) {
                throw SecurityException("Read only")
            }
        }
        val readOnly = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            dmfsTasksBridge = denied, ioDispatcher = testDispatcher,
        )
        assertThat(readOnly.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(taskRepository.getTask(task.id)?.pendingAlarmRestore).isTrue()
        assertThat(provider.allAlarmRows()).isEmpty()
        repeat(2) {
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getTask(task.id)?.reminders?.single()?.triggerAt).isEqualTo(trigger)
            assertThat(provider.allAlarmRows()).hasSize(1)
        }
        provider.delete(DmfsTasksContract.ALARMS_URI, null, null)
        assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(taskRepository.getTask(task.id)?.reminders).isEmpty()
    }

    @Test
    fun davx5NeverRoutesCalDavWorkToFirstList() = runTest(testDispatcher) {
        val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
            .create(DmfsTasksContract.AUTHORITY).get()
        provider.insertTaskList("Tasks")
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
        val task = TodoTask("foreign", "foreign", "https://example.com/private/", "Private")
        taskRepository.upsertLocalTask(task)
        coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(provider.allTaskRows()).isEmpty()
        assertThat(taskRepository.getPendingOperations().single().collectionId).isEqualTo(task.collectionId)
    }

    @Test
    fun davx5_cancelledCreateWithExistingSameUidInTargetList_doesNotOverwriteOrDeleteExistingRow() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "shared-uid")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "shared-uid")
                    put(DmfsTasksContract.Tasks.TITLE, "Pre-existing task")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            // 1. Fresh "local" colliding CREATE marks CONFLICT on the FIRST sync using staged mutation identity
            val localCreate = taskRepository.upsertLocalTask(
                TodoTask(id = "local-dup-1", uid = "shared-uid", collectionId = "local", summary = "Attempted create"),
            )
            val conflictOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(conflictOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask(localCreate.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Pre-existing task")

            // Keep Local on a conflicted CREATE must NOT overwrite the pre-existing same-UID provider row,
            // and must clear a fresh staging marker so deleting the rejected draft cancels cleanly.
            val blockedKeep = coordinator.resolveConflictKeepLocal(localCreate.id)
            assertThat(blockedKeep).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Pre-existing task")
            assertThat(taskRepository.getTask(localCreate.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getPendingOperations().single { it.taskId == localCreate.id }.attemptedCreateHref).isNull()

            // Once the colliding provider row is removed, Keep Local creates the draft cleanly.
            val existingId = provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID] as Long
            provider.delete(ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, existingId), null, null)
            val keepOutcome = coordinator.resolveConflictKeepLocal(localCreate.id)
            assertThat(keepOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Attempted create")
            assertThat(taskRepository.getPendingOperations()).isEmpty()

            // Deleting a rejected fresh draft removes it cleanly without creating a DELETE tombstone.
            val freshProviderId = provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "fresh-uid")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "fresh-uid")
                    put(DmfsTasksContract.Tasks.TITLE, "Pre-existing fresh")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            val rejectedFresh = taskRepository.upsertLocalTask(
                TodoTask(id = "local-dup-fresh-del", uid = "fresh-uid", collectionId = "local", summary = "Fresh rejected"),
            )
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(coordinator.resolveConflictKeepLocal(rejectedFresh.id)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getPendingOperations().single { it.taskId == rejectedFresh.id }.attemptedCreateHref).isNull()
            taskRepository.deleteLocalTask(rejectedFresh.id)
            assertThat(taskRepository.getTask(rejectedFresh.id)).isNull()
            assertThat(taskRepository.getPendingOperations().none { it.taskId == rejectedFresh.id }).isTrue()
            provider.delete(ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, freshProviderId), null, null)

            // Previously staged uncertain CREATE preserves its staging marker on Keep Local rejection.
            val uncertainProviderId = provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "uncertain-uid-keep")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "uncertain-uid-keep")
                    put(DmfsTasksContract.Tasks.TITLE, "Pre-existing uncertain")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            val uncertainDraft = taskRepository.upsertLocalTask(
                TodoTask(id = "local-dup-uncertain", uid = "uncertain-uid-keep", collectionId = "local", summary = "Uncertain"),
            )
            val uncertainSeq = taskRepository.getPendingOperations().single { it.taskId == uncertainDraft.id }.seqId
            assertThat(taskRepository.stagePendingCreate(uncertainDraft.id, uncertainSeq, collection, attemptedHref = "")).isTrue()
            taskRepository.markMutationConflict(uncertainDraft.id, "Prior uncertain attempt")
            assertThat(coordinator.resolveConflictKeepLocal(uncertainDraft.id)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getPendingOperations().single { it.taskId == uncertainDraft.id }.attemptedCreateHref).isEqualTo("")
            taskRepository.deleteLocalTask(uncertainDraft.id)
            assertThat(taskRepository.getPendingOperations().single { it.taskId == uncertainDraft.id }.operation).isEqualTo(MutationOperation.DELETE)
            taskRepository.markMutationSynced(uncertainDraft.id, newEtag = null, expectedOperation = MutationOperation.DELETE)
            provider.delete(ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, uncertainProviderId), null, null)

            // 2. Cancelled colliding CREATE retires locally without deleting or overwriting existing row
            val cancelCreate = taskRepository.upsertLocalTask(
                TodoTask(id = "local-dup-2", uid = "shared-uid", collectionId = "local", summary = "Cancelled create"),
            )
            val racingBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    val result = bridge.createTaskWithCollection(task)
                    taskRepository.deleteLocalTask(task.id)
                    return result
                }
            }
            val racingCoordinator = DefaultSyncCoordinator(
                taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = racingBridge, ioDispatcher = testDispatcher,
            )
            val cancelOutcome = racingCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(cancelOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Attempted create")
            assertThat(taskRepository.getTask(cancelCreate.id)).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun davx5_cancelledStagedCreateAfterProcessExit_deletesMatchingRowAndProtectsModifiedRow() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            // 1. Matching row present after crash -> marks CONFLICT without auto-deleting, then Keep Local deletes it
            val matchTask = taskRepository.upsertLocalTask(
                TodoTask(id = "stage-match", uid = "stage-match", collectionId = "local", summary = "Staged DAVx5"),
            )
            val matchSeq = taskRepository.getPendingOperations().single { it.taskId == matchTask.id }.seqId
            assertThat(taskRepository.stagePendingCreate(matchTask.id, matchSeq, collection, attemptedHref = "")).isTrue()
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "stage-match")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "stage-match")
                    put(DmfsTasksContract.Tasks.TITLE, "Staged DAVx5")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            taskRepository.deleteLocalTask(matchTask.id)

            val matchOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(matchOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(taskRepository.getTask(matchTask.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            // Keep Local must refuse to blindly delete an unverified row; Accept Server adopts its verified href,
            // after which an explicit local delete removes it safely.
            val refusedKeepDelete = coordinator.resolveConflictKeepLocal(matchTask.id)
            assertThat(refusedKeepDelete).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(taskRepository.getTask(matchTask.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getPendingOperations().single { it.taskId == matchTask.id }.operation)
                .isEqualTo(MutationOperation.DELETE)

            val adoptedMatch = coordinator.resolveConflictAcceptServer(matchTask.id)
            assertThat(adoptedMatch).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            val adoptedId = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                .single { it.uid == "stage-match" }.id
            taskRepository.deleteLocalTask(adoptedId)
            val verifiedDeleteOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(verifiedDeleteOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows()).isEmpty()
            assertThat(taskRepository.getTask(adoptedId)).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()

            // 2. Modified row -> marks CONFLICT and keeps provider row untouched
            val modTask = taskRepository.upsertLocalTask(
                TodoTask(id = "stage-mod", uid = "stage-mod", collectionId = "local", summary = "Staged DAVx5"),
            )
            val modSeq = taskRepository.getPendingOperations().single { it.taskId == modTask.id }.seqId
            assertThat(taskRepository.stagePendingCreate(modTask.id, modSeq, collection, attemptedHref = "")).isTrue()
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "stage-mod")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "stage-mod")
                    put(DmfsTasksContract.Tasks.TITLE, "Modified in provider")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            taskRepository.deleteLocalTask(modTask.id)

            val modOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(modOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Modified in provider")
            assertThat(taskRepository.getTask(modTask.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            // 3. Absent row -> auto-retires cleanly
            val absentTask = taskRepository.upsertLocalTask(
                TodoTask(id = "stage-absent", uid = "stage-absent", collectionId = "local", summary = "Never inserted"),
            )
            val absentSeq = taskRepository.getPendingOperations().single { it.taskId == absentTask.id }.seqId
            assertThat(taskRepository.stagePendingCreate(absentTask.id, absentSeq, collection, attemptedHref = "")).isTrue()
            taskRepository.deleteLocalTask(absentTask.id)
            taskRepository.markMutationSynced(modTask.id, newEtag = null, expectedOperation = MutationOperation.DELETE)

            val absentOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(absentOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getTask(absentTask.id)).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun davx5_retriedStagedCreateCollision_preservesRecoveryMarker_andKeepLocalHandlesCancelledNewInsert() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            // 1. Retried previously staged CREATE hitting existing row preserves attemptedCreateHref
            val existingRowUri = provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "uncertain-uid")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "uncertain-uid")
                    put(DmfsTasksContract.Tasks.TITLE, "Existing")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            val draft = taskRepository.upsertLocalTask(
                TodoTask(id = "uncertain-draft", uid = "uncertain-uid", collectionId = "local", summary = "Uncertain"),
            )
            val seq = taskRepository.getPendingOperations().single { it.taskId == draft.id }.seqId
            assertThat(taskRepository.stagePendingCreate(draft.id, seq, collection, attemptedHref = "")).isTrue()

            val retryOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(retryOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getPendingOperations().single().attemptedCreateHref).isEqualTo("")
            taskRepository.deleteLocalTask(draft.id)
            assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.DELETE)

            // Clean up for Keep Local race test
            taskRepository.markMutationSynced(draft.id, newEtag = null, expectedOperation = MutationOperation.DELETE)
            provider.delete(ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, existingRowUri), null, null)

            // 2. Keep Local on conflicted CREATE when colliding row disappeared and delete races insert
            val keepRace = taskRepository.upsertLocalTask(
                TodoTask(id = "keep-race", uid = "keep-race", collectionId = "local", summary = "Keep race"),
            )
            taskRepository.markMutationConflict(keepRace.id, "Prior collision", clearStagedCreate = true)
            val racingBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    val result = bridge.createTaskWithCollection(task)
                    taskRepository.deleteLocalTask(task.id)
                    return result
                }
            }
            val racingCoordinator = DefaultSyncCoordinator(
                taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = racingBridge, ioDispatcher = testDispatcher,
            )
            val raceOutcome = racingCoordinator.resolveConflictKeepLocal(keepRace.id)
            assertThat(raceOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows()).isEmpty()
            assertThat(taskRepository.getTask(keepRace.id)).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun coincidentAbsoluteAlarmsSurviveProviderRoundTrip() = runTest(testDispatcher) {
        val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
            .create(DmfsTasksContract.AUTHORITY).get()
        val collection = ContentResolverDmfsTasksBridge.collectionIdForList(provider.insertTaskList("Tasks"))
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
        val alarm = TaskReminder(id = "one", triggerAt = Instant.parse("2030-01-01T10:00:00Z"), description = "One")
        val task = TodoTask("pair", "pair", collection, "Pair", reminders = listOf(
            alarm, alarm.copy(id = "two", description = "Two", action = ReminderAction.AUDIO),
        ))
        taskRepository.upsertLocalTask(task)
        assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(provider.allAlarmRows()).hasSize(2)
        assertThat(taskRepository.getTask(task.id)?.reminders?.map { it.description }).containsExactly("One", "Two")
    }

    @Test
    fun davx5_keepLocalOnUpdate_recreatesAbsentRowViaCreateOnly_andRefusesSameUidSuccessor() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            val task = taskRepository.upsertLocalTask(
                TodoTask(id = "recreate-1", uid = "u-recreate-1", collectionId = collection, summary = "V1"),
            )
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
            val initialRowId = provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID] as Long

            // Delete original row from provider and edit locally -> normal sync marks CONFLICT.
            provider.delete(ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, initialRowId), null, null)
            taskRepository.upsertLocalTask(taskRepository.getTask(task.id)!!.copy(summary = "V2 after removal"))
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            // Keep Local recreates the absent row via create-only path cleanly.
            val recreated = coordinator.resolveConflictKeepLocal(task.id)
            assertThat(recreated).isInstanceOf(SyncOutcome.Success::class.java)
            val recreatedRow = provider.allTaskRows().single()
            assertThat(recreatedRow[DmfsTasksContract.Tasks.TITLE]).isEqualTo("V2 after removal")
            val recreatedRowId = recreatedRow[DmfsTasksContract.Tasks.ID] as Long
            assertThat(taskRepository.getTask(task.id)?.remoteHref).isEqualTo("${DmfsTasksContract.TASKS_URI}/$recreatedRowId")
            assertThat(taskRepository.getPendingOperations()).isEmpty()

            // Now replace with a DIFFERENT same-UID successor row -> Keep Local must NOT overwrite it.
            provider.delete(ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, recreatedRowId), null, null)
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "u-recreate-1")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "u-recreate-1")
                    put(DmfsTasksContract.Tasks.TITLE, "Successor task")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            taskRepository.upsertLocalTask(taskRepository.getTask(task.id)!!.copy(summary = "V3 conflicting edit"))
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            val blocked = coordinator.resolveConflictKeepLocal(task.id)
            assertThat(blocked).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Successor task")
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)
        }

    @Test
    fun unreadableAlarmTable_preservesSyncedAbsoluteRemindersAndKeepsEditsPending() = runTest(testDispatcher) {
        val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
            .create(DmfsTasksContract.AUTHORITY).get()
        val collection = ContentResolverDmfsTasksBridge.collectionIdForList(provider.insertTaskList("Strict"))
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
        val trigger = Instant.parse("2027-01-01T10:00:00Z")
        val task = TodoTask(
            id = "alarm-task", uid = "alarm-task", collectionId = collection, summary = "Original",
            reminders = listOf(TaskReminder(
                id = "absolute", offsetMinutes = 0, relation = ReminderRelation.START,
                action = ReminderAction.AUDIO, triggerAt = trigger,
            )),
        )
        taskRepository.upsertLocalTask(task)
        assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
        taskRepository.toggleComplete(task.id)
        assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(provider.allAlarmRows()).isEmpty()
        assertThat(taskRepository.getTask(task.id)?.reminders?.single()?.triggerAt).isEqualTo(trigger)
        taskRepository.toggleComplete(task.id)
        assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(provider.allAlarmRows()).hasSize(1)
        provider.rejectAlarmsQuery = true
        assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
        val cached = checkNotNull(taskRepository.getTask(task.id))
        assertThat(cached.reminders.single().triggerAt).isEqualTo(trigger)
        taskRepository.upsertLocalTask(cached.copy(summary = "Edited"))
        assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.UPDATE)
        assertThat(taskRepository.getTask(task.id)?.reminders?.single()?.triggerAt).isEqualTo(trigger)
        assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Original")
        taskRepository.markMutationConflict(task.id, "conflict")
        val pending = taskRepository.getPendingOperations()
        val result = coordinator.resolveConflictAcceptServer(task.id)
        assertThat((result as SyncOutcome.Failure).retryable).isTrue()
        assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)
        assertThat(taskRepository.getPendingOperations()).isEqualTo(pending)
    }

    @Test
    fun dmfsProvider_rejectsAlarmsQuery_preservesNonParentRelations_andKeepsDeleteTombstoneOnFailedDelete() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY)
                .get()
            provider.rejectAlarmsQuery = true
            val listId = provider.insertTaskList("OpenTasksStrict")
            val colId = ContentResolverDmfsTasksBridge.collectionIdForList(listId)

            val taskRowId = provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "uid-rel-keep")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "uid-rel-keep")
                    put(DmfsTasksContract.Tasks.TITLE, "Initial")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            provider.insertRawProperty(
                ContentValues().apply {
                    put(DmfsTasksContract.Properties.TASK_ID, taskRowId)
                    put(DmfsTasksContract.Properties.MIMETYPE, DmfsTasksContract.Properties.MIMETYPE_RELATION)
                    put(DmfsTasksContract.Properties.DATA3, "parent-old")
                    put(DmfsTasksContract.Properties.DATA2, "PARENT")
                },
            )
            provider.insertRawProperty(
                ContentValues().apply {
                    put(DmfsTasksContract.Properties.TASK_ID, taskRowId)
                    put(DmfsTasksContract.Properties.MIMETYPE, DmfsTasksContract.Properties.MIMETYPE_RELATION)
                    put(DmfsTasksContract.Properties.DATA3, "child-keep")
                    put(DmfsTasksContract.Properties.DATA2, "CHILD")
                },
            )
            provider.insertRawProperty(
                ContentValues().apply {
                    put(DmfsTasksContract.Properties.TASK_ID, taskRowId)
                    put(DmfsTasksContract.Properties.MIMETYPE, DmfsTasksContract.Properties.MIMETYPE_RELATION)
                    put(DmfsTasksContract.Properties.DATA3, "sibling-keep")
                    put(DmfsTasksContract.Properties.DATA2, "SIBLING")
                },
            )
            provider.insertRawAlarm(
                ContentValues().apply {
                    put(DmfsTasksContract.Alarms.TASK_ID, taskRowId)
                    put(DmfsTasksContract.Alarms.ALARM_TIME, 10000L)
                    put(DmfsTasksContract.Alarms.ACTION, 1)
                },
            )

            // Upsert succeeds without querying ALARMS_URI, replaces PARENT, preserves CHILD/SIBLING, clears stale alarm
            val updated = bridge.upsertTaskWithCollection(
                TodoTask(
                    id = "rel-keep",
                    uid = "uid-rel-keep",
                    collectionId = colId,
                    summary = "Updated",
                    parentUid = "parent-new",
                ),
            )
            assertThat(updated).isNotNull()
            val rels = provider.allPropertyRows()
                .filter { it[DmfsTasksContract.Properties.MIMETYPE] == DmfsTasksContract.Properties.MIMETYPE_RELATION }
                .map { it[DmfsTasksContract.Properties.DATA2] to it[DmfsTasksContract.Properties.DATA3] }
            assertThat(rels).containsExactly(
                "CHILD" to "child-keep",
                "SIBLING" to "sibling-keep",
                "PARENT" to "parent-new",
            )
            assertThat(provider.allAlarmRows()).isEmpty()

            for (unscoped in listOf("local", "https://dav.example/tasks/", listId.toString(), "dmfs:bad")) {
                assertThat(bridge.deleteTaskResult("uid-rel-keep", unscoped)).isEqualTo(DmfsDeleteResult.ALREADY_ABSENT)
            }
            provider.rejectTaskDelete = true
            assertThat(bridge.deleteTaskResult("uid-rel-keep", colId)).isEqualTo(DmfsDeleteResult.FAILED)
            assertThat(provider.allPropertyRows()).hasSize(3)
            provider.rejectTaskDelete = false

            // Delete with rejectAlarmsQuery=true succeeds
            assertThat(bridge.deleteTaskResult("uid-rel-keep", colId)).isEqualTo(DmfsDeleteResult.DELETED)
            assertThat(provider.allTaskRows()).isEmpty()

            // When bridge returns FAILED, coordinator must NOT retire the DELETE tombstone,
            // yet unrelated enabled lists must still push and pull.
            val otherListId = provider.insertTaskList("OtherEnabled")
            val otherCol = ContentResolverDmfsTasksBridge.collectionIdForList(otherListId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val syncedTask = TodoTask(
                id = "fail-del",
                uid = "uid-fail-del",
                collectionId = colId,
                summary = "Cannot delete yet",
                etag = "\"e1\"",
            )
            taskRepository.applyRemoteSyncResult(colId, listOf(syncedTask))
            taskRepository.deleteLocalTask(syncedTask.id)
            taskRepository.upsertLocalTask(
                TodoTask(
                    id = "push-after-del-fail",
                    uid = "uid-push-after-del-fail",
                    collectionId = otherCol,
                    summary = "Pushed despite delete failure",
                ),
            )
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, otherListId)
                    put(DmfsTasksContract.Tasks.UID, "uid-pull-after-del-fail")
                    put(DmfsTasksContract.Tasks.TITLE, "Pulled despite delete failure")
                },
            )

            val failingDeleteBridge = object : DmfsTasksBridge by bridge {
                override suspend fun deleteTaskResult(taskUid: String, collectionId: String, expectedRemoteHref: String?): DmfsDeleteResult =
                    DmfsDeleteResult.FAILED
            }
            val failCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = failingDeleteBridge,
                ioDispatcher = testDispatcher,
            )
            val outcome = failCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((outcome as SyncOutcome.Failure).retryable).isTrue()
            assertThat(taskRepository.getTask(syncedTask.id)?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            assertThat(taskRepository.getPendingOperations().any {
                it.taskId == syncedTask.id && it.operation == MutationOperation.DELETE
            }).isTrue()
            assertThat(provider.allTaskRows().any {
                it[DmfsTasksContract.Tasks.LIST_ID] == otherListId &&
                    it[DmfsTasksContract.Tasks.UID] == "uid-push-after-del-fail"
            }).isTrue()
            assertThat(taskRepository.getTask("uid-pull-after-del-fail")?.summary).isEqualTo("Pulled despite delete failure")
        }

    @Test
    fun resolveConflictAcceptServerDavx5_scopesToTaskCollectionAndRejectsAmbiguousLocalMigration() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY)
                .get()
            val list1 = provider.insertTaskList("List 1")
            val list2 = provider.insertTaskList("List 2")
            val col1 = ContentResolverDmfsTasksBridge.collectionIdForList(list1)
            val col2 = ContentResolverDmfsTasksBridge.collectionIdForList(list2)

            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, list1)
                    put(DmfsTasksContract.Tasks.UID, "shared-uid")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "shared-uid")
                    put(DmfsTasksContract.Tasks.TITLE, "Server copy in list 1")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, list2)
                    put(DmfsTasksContract.Tasks.UID, "shared-uid")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "shared-uid")
                    put(DmfsTasksContract.Tasks.TITLE, "Server copy in list 2")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )

            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            taskRepository.applyRemoteSyncResult(
                col2,
                listOf(TodoTask(id = "c2-task", uid = "shared-uid", collectionId = col2, summary = "Local edit 2", etag = "\"e2\"")),
            )
            taskRepository.upsertLocalTask(
                TodoTask(id = "c2-task", uid = "shared-uid", collectionId = col2, summary = "Local edit 2 modified", etag = "\"e2\""),
            )
            taskRepository.markMutationConflict("c2-task", "412 conflict")

            val acceptCol2 = coordinator.resolveConflictAcceptServer("c2-task")
            assertThat(acceptCol2).isInstanceOf(SyncOutcome.Success::class.java)
            val resolved = taskRepository.getTask("c2-task")
            assertThat(resolved?.collectionId).isEqualTo(col2)
            assertThat(resolved?.summary).isEqualTo("Server copy in list 2")
            assertThat(resolved?.syncState).isEqualTo(SyncState.SYNCED)

            // Ambiguous "local" migration across two collections must fail instead of guessing
            taskRepository.upsertLocalTask(
                TodoTask(id = "local-amb", uid = "shared-uid", collectionId = "local", summary = "Local conflict"),
            )
            taskRepository.markMutationConflict("local-amb", "412 conflict")
            val ambOutcome = coordinator.resolveConflictAcceptServer("local-amb")
            assertThat(ambOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((ambOutcome as SyncOutcome.Failure).retryable).isFalse()
            assertThat(taskRepository.getTask("local-amb")?.syncState).isEqualTo(SyncState.CONFLICT)
        }

    @Test
    fun davx5_cancelledStagedCreate_whenListDisabled_preservesDeleteCleanupRecord() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Work")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            val otherListId = provider.insertTaskList("Personal")
            val otherCollection = ContentResolverDmfsTasksBridge.collectionIdForList(otherListId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            val task = TodoTask(id = "staged-disabled", uid = "uid-staged-disabled", collectionId = "local", summary = "Staged create")
            taskRepository.upsertLocalTask(task)
            val seqId = taskRepository.getPendingOperations().single { it.taskId == task.id }.seqId
            assertThat(taskRepository.stagePendingCreate(task.id, seqId, collection, attemptedHref = "")).isTrue()
            taskRepository.deleteLocalTask(task.id)

            // Queue an unrelated mutation for an enabled list AFTER the disabled list's cleanup record.
            taskRepository.upsertLocalTask(
                TodoTask(
                    id = "push-other",
                    uid = "uid-push-other",
                    collectionId = otherCollection,
                    summary = "Pushed to enabled list",
                ),
            )
            // Provider already has a task in the enabled list to be pulled.
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, otherListId)
                    put(DmfsTasksContract.Tasks.UID, "uid-pulled-other")
                    put(DmfsTasksContract.Tasks.TITLE, "Pulled from enabled list")
                },
            )

            // Provider already committed the row before crash; list is now disabled.
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "uid-staged-disabled")
                    put(DmfsTasksContract.Tasks.TITLE, "Staged create")
                },
            )
            provider.setListSyncEnabled(listId, enabled = false)

            val disabledOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(disabledOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((disabledOutcome as SyncOutcome.Failure).retryable).isFalse()
            assertThat(taskRepository.getPendingOperations().any {
                it.taskId == task.id && it.operation == MutationOperation.DELETE
            }).isTrue()
            // Unrelated enabled list was NOT blocked: push and pull both completed.
            assertThat(provider.allTaskRows().any {
                it[DmfsTasksContract.Tasks.LIST_ID] == otherListId &&
                    it[DmfsTasksContract.Tasks.UID] == "uid-push-other"
            }).isTrue()
            assertThat(taskRepository.getTask("uid-pulled-other")?.summary).isEqualTo("Pulled from enabled list")

            // Re-enable the list: recovery now sees the surviving row and marks CONFLICT instead of dropping cleanup.
            provider.setListSyncEnabled(listId, enabled = true)
            val reenabledOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(reenabledOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getPendingOperations().any {
                it.taskId == task.id && it.operation == MutationOperation.DELETE
            }).isTrue()
        }

    @Test
    fun davx5_queuedUpdate_whenOriginalRowReplacedBySameUid_marksConflictWithoutOverwritingSuccessor() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            val original = TodoTask(id = "uid-upd-replace", uid = "uid-upd-replace", collectionId = collection, summary = "Original")
            bridge.upsertTask(original)
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)

            val synced = taskRepository.getTask(original.id)!!
            taskRepository.upsertLocalTask(synced.copy(summary = "Local edit on original"))

            // Delete original provider row and insert a successor row carrying the same UID.
            assertThat(bridge.deleteTask(original.uid, collection)).isTrue()
            val successorRowId = provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "uid-upd-replace")
                    put(DmfsTasksContract.Tasks.TITLE, "Successor row")
                },
            )

            val outcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat((outcome as SyncOutcome.PartialConflict).conflictCount).isEqualTo(1)
            assertThat(taskRepository.getTask(original.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            val successor = provider.allTaskRows().single { it[DmfsTasksContract.Tasks.ID] == successorRowId }
            assertThat(successor[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Successor row")
        }

    @Test
    fun davx5_failedDeleteBeforeOversizedBatch_preservesRetryableFailure() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            val delTask = TodoTask(
                id = "del-before-big",
                uid = "uid-del-before-big",
                collectionId = collection,
                summary = "Delete fails",
                etag = "\"e1\"",
            )
            taskRepository.applyRemoteSyncResult(collection, listOf(delTask))
            taskRepository.deleteLocalTask(delTask.id)
            taskRepository.upsertLocalTask(
                TodoTask(
                    id = "oversized-after-del",
                    uid = "uid-oversized-after-del",
                    collectionId = collection,
                    summary = "Too many categories",
                    categories = (1..501).map { "cat-$it" },
                ),
            )

            val failingDeleteBridge = object : DmfsTasksBridge by bridge {
                override suspend fun deleteTaskResult(
                    taskUid: String,
                    collectionId: String,
                    expectedRemoteHref: String?,
                ): DmfsDeleteResult = DmfsDeleteResult.FAILED
            }
            val failCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = failingDeleteBridge,
                ioDispatcher = testDispatcher,
            )

            val outcome = failCoordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((outcome as SyncOutcome.Failure).retryable).isTrue()
            val pending = taskRepository.getPendingOperations()
            val delMut = pending.single { it.taskId == delTask.id }
            assertThat(delMut.operation).isEqualTo(MutationOperation.DELETE)
            val oversizedMut = pending.single { it.taskId == "oversized-after-del" }
            assertThat(oversizedMut.operation).isEqualTo(MutationOperation.CREATE)
            assertThat(oversizedMut.retryCount).isGreaterThan(0)
            assertThat(oversizedMut.lastError).isNotEmpty()
        }

    @Test
    fun dmfsTasksBridge_defaultCreateAndUpdate_refuseImplicitUpsertFallback() = runTest(testDispatcher) {
        var upsertCalled = false
        val minimalBridge = object : DmfsTasksBridge {
            override suspend fun checkAvailability(): DmfsAvailability = DmfsAvailability.Available
            override suspend fun fetchAllTasks(): DmfsFetchResult = DmfsFetchResult(emptyList(), emptyMap())
            override suspend fun upsertTask(task: TodoTask): String? {
                upsertCalled = true
                return "1"
            }
            override suspend fun deleteTask(taskUid: String, collectionId: String): Boolean = true
        }
        val task = TodoTask(id = "d-1", uid = "u-d-1", collectionId = "dmfs:1", summary = "Test")

        val createErr = runCatching { minimalBridge.createTaskWithCollection(task) }.exceptionOrNull()
        assertThat(createErr).isInstanceOf(UnsupportedOperationException::class.java)

        val updateErr = runCatching { minimalBridge.updateTaskWithCollection(task, "${DmfsTasksContract.TASKS_URI}/1") }.exceptionOrNull()
        assertThat(updateErr).isInstanceOf(UnsupportedOperationException::class.java)
        assertThat(upsertCalled).isFalse()
    }

    @Test
    fun davx5_postWriteAlarmVerificationFailure_recordsCommittedRowAndRepairsOnRetryWithoutCreateConflict() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("StrictAlarms")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val trigger = Instant.parse("2028-01-01T09:00:00Z")
            val task = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "alarm-verify-1",
                    uid = "u-alarm-verify-1",
                    collectionId = collection,
                    summary = "With absolute alarm",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-1",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )

            // Sync #1: provider commits the task row, but post-write alarm verification fails.
            var failVerificationOnce = true
            val verifyingBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    val actual = bridge.createTaskWithCollection(task) ?: return null
                    if (failVerificationOnce) {
                        failVerificationOnce = false
                        return actual.copy(
                            remindersVerified = false,
                            reminderVerificationError = "DAVx5 did not store the absolute reminders.",
                        )
                    }
                    return actual
                }
            }
            val firstCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = verifyingBridge,
                ioDispatcher = testDispatcher,
            )

            val firstOutcome = firstCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((firstOutcome as SyncOutcome.Failure).retryable).isTrue()
            val rowAfterFirst = provider.allTaskRows().single()
            val committedRowId = rowAfterFirst[DmfsTasksContract.Tasks.ID] as Long
            val committedHref = "${DmfsTasksContract.TASKS_URI}/$committedRowId"

            val afterFirst = taskRepository.getTask(task.id)!!
            assertThat(afterFirst.syncState).isEqualTo(SyncState.PENDING_UPDATE)
            assertThat(afterFirst.remoteHref).isEqualTo(committedHref)
            val mutAfterFirst = taskRepository.getPendingOperations().single { it.taskId == task.id }
            assertThat(mutAfterFirst.operation).isEqualTo(MutationOperation.UPDATE)
            assertThat(mutAfterFirst.remoteHref).isEqualTo(committedHref)

            // Sync #2: retries as an UPDATE against the committed rowId (no duplicate, no CREATE conflict!).
            val secondOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(secondOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID]).isEqualTo(committedRowId)
            assertThat(provider.allAlarmRows()).hasSize(1)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun davx5_keepLocalUpdateRecreationInterruptedBeforeAck_preservesActionableDeleteConflictInsteadOfRetiringAsReplaced() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            val task = taskRepository.upsertLocalTask(
                TodoTask(id = "rec-int-1", uid = "u-rec-int-1", collectionId = collection, summary = "Row A"),
            )
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
            val rowAId = provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID] as Long

            // Delete row A from provider and edit locally -> normal sync marks CONFLICT.
            provider.delete(ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, rowAId), null, null)
            taskRepository.upsertLocalTask(taskRepository.getTask(task.id)!!.copy(summary = "Recreated Row B"))
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            // Keep Local inserts row B then crashes BEFORE Room can acknowledge row B's HREF.
            val crashAfterInsertBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    val inserted = bridge.createTaskWithCollection(task)
                    checkNotNull(inserted)
                    throw RuntimeException("Simulated crash after inserting row B")
                }
            }
            val crashingCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = crashAfterInsertBridge,
                ioDispatcher = testDispatcher,
            )
            val crashOutcome = crashingCoordinator.resolveConflictKeepLocal(task.id)
            assertThat(crashOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            val rowBRow = provider.allTaskRows().single()
            assertThat(rowBRow[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Recreated Row B")
            val stagedMut = taskRepository.getPendingOperations().single { it.taskId == task.id }
            assertThat(stagedMut.operation).isEqualTo(MutationOperation.CREATE)
            assertThat(stagedMut.remoteHref).isNull()
            assertThat(stagedMut.attemptedCreateHref).isEqualTo("")

            // Deleting the local task must NOT retire as REPLACED against row A or resurrect row B.
            taskRepository.deleteLocalTask(task.id)
            val deleteOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(deleteOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            // Keep Local must refuse to delete unverified row B without verified ownership identity.
            val refusedDelete = coordinator.resolveConflictKeepLocal(task.id)
            assertThat(refusedDelete).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Recreated Row B")
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getPendingOperations().single { it.taskId == task.id }.operation)
                .isEqualTo(MutationOperation.DELETE)

            // Accepting server adopts row B with its verified HREF; deleting it afterward removes row B cleanly.
            val accepted = coordinator.resolveConflictAcceptServer(task.id)
            assertThat(accepted).isInstanceOf(SyncOutcome.Success::class.java)
            val adoptedId = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                .single { it.uid == task.uid }.id
            taskRepository.deleteLocalTask(adoptedId)
            val deleted = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(deleted).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows()).isEmpty()
            assertThat(taskRepository.getTask(adoptedId)).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun davx5_unverifiedAbsoluteReminder_doesNotBlockUnrelatedWritesOrInventoryPull() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig {
                it.copy(mode = SyncMode.DAVX5_PROVIDER, relayFallbackEnabled = true)
            }
            val trigger = Instant.parse("2028-02-01T10:00:00Z")

            val task1 = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "unver-1",
                    uid = "u-unver-1",
                    collectionId = collection,
                    summary = "Task with unverified alarm",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-unver-1",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )
            val task2 = taskRepository.upsertLocalTask(
                TodoTask(id = "unver-2", uid = "u-unver-2", collectionId = collection, summary = "Unrelated task"),
            )
            val remoteId = provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "u-remote-pull-1")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "u-remote-pull-1")
                    put(DmfsTasksContract.Tasks.TITLE, "Pulled remote task")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            assertThat(remoteId).isGreaterThan(0L)

            val publishedSnapshots = mutableListOf<WearTasksSnapshotPayload>()
            val recordingRelay = object : WearDataLayerClient {
                override suspend fun isWatchAppInstalled(): Boolean = true
                override suspend fun getConnectedNodes(): List<WearNodeInfo> = emptyList()
                override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean {
                    publishedSnapshots += snapshot
                    return true
                }
                override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? = null
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int = 0
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int = 0
            }

            var failOnce = true
            val verifyingBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    val actual = bridge.createTaskWithCollection(task) ?: return null
                    if (task.uid == task1.uid && failOnce) {
                        failOnce = false
                        // Remove the alarm row so the subsequent provider read genuinely sees empty alarms
                        // while alarmsReadable remains true.
                        provider.delete(
                            DmfsTasksContract.ALARMS_URI,
                            "${DmfsTasksContract.Alarms.TASK_ID} = ?",
                            arrayOf(actual.rowId),
                        )
                        return actual.copy(
                            remindersVerified = false,
                            reminderVerificationError = "DAVx5 did not store the absolute reminders.",
                        )
                    }
                    return actual
                }
            }
            val firstCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = verifyingBridge,
                wearDataLayerClient = recordingRelay,
                ioDispatcher = testDispatcher,
            )

            val firstOutcome = firstCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((firstOutcome as SyncOutcome.Failure).retryable).isTrue()

            val task1RowId = provider.allTaskRows().single { it[DmfsTasksContract.Tasks.UID] == task1.uid }[DmfsTasksContract.Tasks.ID] as Long
            val task1Local = taskRepository.getTask(task1.id)!!
            assertThat(task1Local.syncState).isEqualTo(SyncState.PENDING_UPDATE)
            assertThat(task1Local.remoteHref).isEqualTo("${DmfsTasksContract.TASKS_URI}/$task1RowId")

            // Unrelated task 2 was still pushed and remote inventory was still pulled.
            assertThat(taskRepository.getTask(task2.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(provider.allTaskRows().any { it[DmfsTasksContract.Tasks.UID] == task2.uid }).isTrue()
            val allLocal = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(allLocal.any { it.uid == "u-remote-pull-1" }).isTrue()

            // Published relay snapshot marks task1 as unverified while keeping raw provider reminders.
            assertThat(publishedSnapshots).hasSize(1)
            val snapshot = publishedSnapshots.single()
            assertThat(snapshot.alarmsReadable).isTrue()
            val publishedTask1 = snapshot.tasks.single { it.uid == task1.uid }
            assertThat(publishedTask1.reminders).isEmpty()
            assertThat(snapshot.absoluteRemindersUnverified).contains(WearTaskRef.of(task1))
            assertThat(snapshot.absoluteRemindersUnverified).doesNotContain(WearTaskRef.of(task2))

            // Second sync retries task 1 cleanly and succeeds.
            val secondOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(secondOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getTask(task1.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun davx5_alarmPreflightFailure_isolatesAffectedTaskAndContinuesUnrelatedWorkAndRelay() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig {
                it.copy(mode = SyncMode.DAVX5_PROVIDER, relayFallbackEnabled = true)
            }
            provider.rejectAlarmsQuery = true

            val trigger = Instant.parse("2028-04-01T12:00:00Z")
            val taskWithAbs = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "preflight-1",
                    uid = "u-preflight-1",
                    collectionId = collection,
                    summary = "Needs alarm preflight",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-pf-1",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )
            val plainTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "preflight-2",
                    uid = "u-preflight-2",
                    collectionId = collection,
                    summary = "Plain task",
                ),
            )
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, "u-preflight-remote")
                    put(DmfsTasksContract.Tasks.SYNC_ID, "u-preflight-remote")
                    put(DmfsTasksContract.Tasks.TITLE, "Existing remote")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )

            val publishedSnapshots = mutableListOf<WearTasksSnapshotPayload>()
            val recordingRelay = object : WearDataLayerClient {
                override suspend fun isWatchAppInstalled(): Boolean = true
                override suspend fun getConnectedNodes(): List<WearNodeInfo> = emptyList()
                override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean {
                    publishedSnapshots += snapshot
                    return true
                }
                override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? = null
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int = 0
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int = 0
            }
            val isolatedCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = bridge,
                wearDataLayerClient = recordingRelay,
                ioDispatcher = testDispatcher,
            )

            val outcome = isolatedCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((outcome as SyncOutcome.Failure).retryable).isTrue()

            // Affected task was never written and remains pending with retryCount incremented.
            assertThat(provider.allTaskRows().any { it[DmfsTasksContract.Tasks.UID] == taskWithAbs.uid }).isFalse()
            val blockedMut = taskRepository.getPendingOperations().single { it.taskId == taskWithAbs.id }
            assertThat(blockedMut.retryCount).isGreaterThan(0)
            assertThat(blockedMut.lastError).isNotEmpty()

            // Unrelated plain task was written and synced, remote task was pulled, and relay snapshot published.
            assertThat(provider.allTaskRows().any { it[DmfsTasksContract.Tasks.UID] == plainTask.uid }).isTrue()
            assertThat(taskRepository.getTask(plainTask.id)?.syncState).isEqualTo(SyncState.SYNCED)
            val allLocal = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(allLocal.any { it.uid == "u-preflight-remote" }).isTrue()
            assertThat(publishedSnapshots).hasSize(1)
            assertThat(publishedSnapshots.single().alarmsReadable).isFalse()
        }

    @Test
    fun davx5_keepLocalRejectedCreateReplacedByNewerEdit_recordsConflictAndLastError() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            val uid = "u-replaced-create-1"
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, uid)
                    put(DmfsTasksContract.Tasks.SYNC_ID, uid)
                    put(DmfsTasksContract.Tasks.TITLE, "Existing provider task")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )

            val task = taskRepository.upsertLocalTask(
                TodoTask(id = "rep-create-1", uid = uid, collectionId = collection, summary = "Local draft v1"),
            )
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            val editingBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    // User edits task while create is in flight, replacing the staged CREATE with a new seqId.
                    taskRepository.upsertLocalTask(task.copy(summary = "Local draft v2"))
                    return DmfsUpsertResult(
                        rowId = "99",
                        collectionId = collection,
                        created = false,
                    )
                }
            }
            val editingCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = editingBridge,
                ioDispatcher = testDispatcher,
            )

            val outcome = editingCoordinator.resolveConflictKeepLocal(task.id)
            assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            val replacedMut = taskRepository.getPendingOperations().single { it.taskId == task.id }
            assertThat(replacedMut.operation).isEqualTo(MutationOperation.CREATE)
            assertThat(replacedMut.lastError).isNotEmpty()
            assertThat(replacedMut.attemptedCreateHref).isNull()

            // Stale-mutation guard still ignores an unrelated replacement mutation in a different collection.
            val otherTask = taskRepository.upsertLocalTask(
                TodoTask(id = "rep-create-other", uid = "u-rep-other", collectionId = collection, summary = "Other"),
            )
            val otherMut = taskRepository.getPendingOperations().single { it.taskId == otherTask.id }
            val unrelatedExpected = otherMut.copy(collectionId = "dmfs:99999", attemptedCreateHref = "")
            val retired = taskRepository.recordRejectedCreateAttempt(
                taskId = otherTask.id,
                expectedMutation = unrelatedExpected,
                errorMessage = "Should be ignored",
                wasPreviouslyStaged = false,
            )
            assertThat(retired).isFalse()
            assertThat(taskRepository.getTask(otherTask.id)?.syncState).isEqualTo(SyncState.PENDING_CREATE)
            assertThat(taskRepository.getPendingOperations().single { it.taskId == otherTask.id }.lastError).isNull()
        }

    @Test
    fun davx5_blockedFailures_preserveRetryabilityRegardlessOfQueueOrder() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            provider.rejectAlarmsQuery = true

            val trigger = Instant.parse("2028-05-01T09:00:00Z")
            val tooManyCategories = (1..501).map { "cat-$it" }

            // Order 1: non-retryable oversized CREATE queued BEFORE retryable alarm-preflight failure.
            val oversizedFirst = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "order1-big",
                    uid = "u-order1-big",
                    collectionId = collection,
                    summary = "Oversized first",
                    categories = tooManyCategories,
                ),
            )
            val preflightSecond = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "order1-pf",
                    uid = "u-order1-pf",
                    collectionId = collection,
                    summary = "Preflight second",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-o1",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )
            val outcome1 = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(outcome1).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((outcome1 as SyncOutcome.Failure).retryable).isTrue()

            // Clear order 1 queue before testing order 2.
            taskRepository.deleteLocalTask(oversizedFirst.id)
            taskRepository.deleteLocalTask(preflightSecond.id)
            assertThat(taskRepository.getPendingOperations()).isEmpty()

            // Order 2: retryable alarm-preflight failure queued BEFORE non-retryable oversized CREATE.
            taskRepository.upsertLocalTask(
                TodoTask(
                    id = "order2-pf",
                    uid = "u-order2-pf",
                    collectionId = collection,
                    summary = "Preflight first",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-o2",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )
            taskRepository.upsertLocalTask(
                TodoTask(
                    id = "order2-big",
                    uid = "u-order2-big",
                    collectionId = collection,
                    summary = "Oversized second",
                    categories = tooManyCategories,
                ),
            )
            val outcome2 = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(outcome2).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((outcome2 as SyncOutcome.Failure).retryable).isTrue()
        }

    @Test
    fun davx5_syncRejectedCreateReplacedByNewerEdit_recordsConflictInSameCycle() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            val uid = "u-sync-rep-create"
            provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, uid)
                    put(DmfsTasksContract.Tasks.SYNC_ID, uid)
                    put(DmfsTasksContract.Tasks.TITLE, "Remote existing row")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            val local = taskRepository.upsertLocalTask(
                TodoTask(id = "sync-rep-1", uid = uid, collectionId = collection, summary = "Local v1"),
            )

            val editingBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    taskRepository.upsertLocalTask(task.copy(summary = "Edited mid-sync"))
                    return DmfsUpsertResult(rowId = "77", collectionId = collection, created = false)
                }
            }
            val editingCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = editingBridge,
                ioDispatcher = testDispatcher,
            )

            val outcome = editingCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask(local.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            val replacedMut = taskRepository.getPendingOperations().single { it.taskId == local.id }
            assertThat(replacedMut.operation).isEqualTo(MutationOperation.CREATE)
            assertThat(replacedMut.lastError).isNotEmpty()
            assertThat(replacedMut.attemptedCreateHref).isNull()
        }

    @Test
    fun davx5_firstCreateAlarmPreflightFailureThenCancel_retiresWithoutOwnershipConflictAndPreservesSameUidRow() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val trigger = Instant.parse("2028-06-01T10:00:00Z")

            // Sub-case 1: ordinary sync first create fails preflight -> clears attemptedCreateHref -> cancel retires cleanly.
            val uid1 = "u-preflight-cancel"
            val otherRow1Id = provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, uid1)
                    put(DmfsTasksContract.Tasks.SYNC_ID, uid1)
                    put(DmfsTasksContract.Tasks.TITLE, "Other client row 1")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            val task1 = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "pf-cancel-1",
                    uid = uid1,
                    collectionId = collection,
                    summary = "Local create 1",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-pfc-1",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )
            provider.rejectAlarmsQuery = true
            val firstSync = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(firstSync).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((firstSync as SyncOutcome.Failure).retryable).isTrue()
            assertThat(taskRepository.getPendingOperations().single { it.taskId == task1.id }.attemptedCreateHref).isNull()

            taskRepository.deleteLocalTask(task1.id)
            assertThat(taskRepository.getTask(task1.id)).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()

            provider.rejectAlarmsQuery = false
            val afterCancel = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(afterCancel).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows().single { it[DmfsTasksContract.Tasks.UID] == uid1 }[DmfsTasksContract.Tasks.ID])
                .isEqualTo(otherRow1Id)

            // Sub-case 2: Keep Local unstaged create fails preflight while local delete races -> retires cleanly.
            val uid2 = "u-preflight-kl-cancel"
            val otherRow2Id = provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, uid2)
                    put(DmfsTasksContract.Tasks.SYNC_ID, uid2)
                    put(DmfsTasksContract.Tasks.TITLE, "Other client row 2")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            val task2 = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "pf-kl-cancel-2",
                    uid = uid2,
                    collectionId = collection,
                    summary = "Local conflict create 2",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-pfc-2",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )
            taskRepository.markMutationConflict(task2.id, "Prior conflict")
            val racingPreflightBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    if (task.uid == uid2) {
                        taskRepository.deleteLocalTask(task2.id)
                        throw DmfsAlarmPreflightException("Alarms unavailable", retryable = true)
                    }
                    return bridge.createTaskWithCollection(task)
                }
            }
            val racingCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = racingPreflightBridge,
                ioDispatcher = testDispatcher,
            )
            val klOutcome = racingCoordinator.resolveConflictKeepLocal(task2.id)
            assertThat(klOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getTask(task2.id)).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
            assertThat(provider.allTaskRows().single { it[DmfsTasksContract.Tasks.UID] == uid2 }[DmfsTasksContract.Tasks.ID])
                .isEqualTo(otherRow2Id)

            // Sub-case 3: Previously staged create failing preflight keeps its staging marker so cancel raises conflict.
            val uid3 = "u-preflight-staged-keep"
            val otherRow3Id = provider.insertRawTask(
                ContentValues().apply {
                    put(DmfsTasksContract.Tasks.LIST_ID, listId)
                    put(DmfsTasksContract.Tasks.UID, uid3)
                    put(DmfsTasksContract.Tasks.SYNC_ID, uid3)
                    put(DmfsTasksContract.Tasks.TITLE, "Other client row 3")
                    put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                },
            )
            val task3 = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "pf-staged-3",
                    uid = uid3,
                    collectionId = collection,
                    summary = "Previously staged create",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-pfc-3",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )
            val mut3 = taskRepository.getPendingOperations().single { it.taskId == task3.id }
            assertThat(taskRepository.stagePendingCreate(task3.id, mut3.seqId, collection, attemptedHref = "")).isTrue()

            provider.rejectAlarmsQuery = true
            val stagedFail = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(stagedFail).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat(taskRepository.getPendingOperations().single { it.taskId == task3.id }.attemptedCreateHref)
                .isEqualTo("")

            taskRepository.deleteLocalTask(task3.id)
            provider.rejectAlarmsQuery = false
            val cancelConflict = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(cancelConflict).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask(task3.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(provider.allTaskRows().single { it[DmfsTasksContract.Tasks.UID] == uid3 }[DmfsTasksContract.Tasks.ID])
                .isEqualTo(otherRow3Id)
        }

    @Test
    fun davx5_unassignedLocalCreateFailsAlarmPreflight_recoversAndSyncsWithoutLocalEdit() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("DefaultTasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val trigger = Instant.parse("2028-07-01T08:00:00Z")

            val localTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "local-pf-recover",
                    uid = "u-local-pf-recover",
                    collectionId = "local",
                    summary = "Unassigned with alarm",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-lpr-1",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )

            provider.rejectAlarmsQuery = true
            val failedOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(failedOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((failedOutcome as SyncOutcome.Failure).retryable).isTrue()

            val pendingAfterFail = taskRepository.getPendingOperations().single { it.taskId == localTask.id }
            assertThat(pendingAfterFail.collectionId).isEqualTo("local")
            assertThat(pendingAfterFail.attemptedCreateHref).isNull()
            assertThat(provider.allTaskRows()).isEmpty()

            // Restore alarm access without editing the task; periodic sync retries cleanly.
            provider.rejectAlarmsQuery = false
            val recoveredOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(recoveredOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(provider.allAlarmRows()).hasSize(1)
            val synced = taskRepository.getTask(localTask.id)!!
            assertThat(synced.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(synced.collectionId).isEqualTo(collection)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun davx5_keepLocalRetryableAlarmPreflightFailure_transitionsToPendingCreateForAutomaticSync() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val trigger = Instant.parse("2028-08-01T14:00:00Z")

            // Unstaged CREATE in CONFLICT failing retryable preflight transitions back to PENDING_CREATE.
            val task = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "kl-pf-retry-1",
                    uid = "u-kl-pf-retry-1",
                    collectionId = "local",
                    summary = "Retryable Keep Local",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-kpr-1",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )
            taskRepository.markMutationConflict(task.id, "Prior conflict")
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            provider.rejectAlarmsQuery = true
            val klOutcome = coordinator.resolveConflictKeepLocal(task.id)
            assertThat(klOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((klOutcome as SyncOutcome.Failure).retryable).isTrue()

            val afterFail = taskRepository.getTask(task.id)!!
            assertThat(afterFail.syncState).isEqualTo(SyncState.PENDING_CREATE)
            val mutAfterFail = taskRepository.getPendingOperations().single { it.taskId == task.id }
            assertThat(mutAfterFail.attemptedCreateHref).isNull()
            assertThat(mutAfterFail.collectionId).isEqualTo("local")

            // Automatic periodic sync now pushes the task with its alarm cleanly.
            provider.rejectAlarmsQuery = false
            val periodicOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(periodicOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(provider.allAlarmRows()).hasSize(1)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getTask(task.id)?.collectionId).isEqualTo(collection)

            // Previously staged CREATE in CONFLICT failing preflight stays CONFLICT (ambiguous outcome).
            val stagedTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "kl-pf-staged-2",
                    uid = "u-kl-pf-staged-2",
                    collectionId = collection,
                    summary = "Previously staged conflict",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-kpr-2",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )
            val stagedMut = taskRepository.getPendingOperations().single { it.taskId == stagedTask.id }
            assertThat(taskRepository.stagePendingCreate(stagedTask.id, stagedMut.seqId, collection, attemptedHref = "")).isTrue()
            taskRepository.markMutationConflict(stagedTask.id, "Ambiguous prior attempt")

            provider.rejectAlarmsQuery = true
            val stagedOutcome = coordinator.resolveConflictKeepLocal(stagedTask.id)
            assertThat(stagedOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat(taskRepository.getTask(stagedTask.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getPendingOperations().single { it.taskId == stagedTask.id }.attemptedCreateHref)
                .isEqualTo("")
        }

    @Test
    fun davx5_unassignedCreateWithUnverifiedReminderCollidingWithDirtyDestTask_preservesCommittedHrefAndRepairsViaKeepLocal() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val trigger = Instant.parse("2028-09-01T15:00:00Z")
            val sharedUid = "u-collide-unver"

            // Separate dirty CONFLICT task already occupying (collection, sharedUid, "") in Room.
            val destTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "dest-dirty-1",
                    uid = sharedUid,
                    collectionId = collection,
                    summary = "Dirty destination task",
                ),
            )
            taskRepository.markMutationConflict(destTask.id, "Destination conflict")

            // Unassigned "local" task with the same UID and an eligible absolute reminder.
            val localTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "local-unver-collide",
                    uid = sharedUid,
                    collectionId = "local",
                    summary = "Local unassigned task",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-col-1",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )

            var failOnce = true
            var committedRowId = -1L
            val collidingBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    val actual = bridge.createTaskWithCollection(task) ?: return null
                    if (task.uid == sharedUid && failOnce) {
                        failOnce = false
                        committedRowId = actual.rowId.toLong()
                        provider.delete(
                            DmfsTasksContract.ALARMS_URI,
                            "${DmfsTasksContract.Alarms.TASK_ID} = ?",
                            arrayOf(actual.rowId),
                        )
                        return actual.copy(
                            remindersVerified = false,
                            reminderVerificationError = "DAVx5 did not store the absolute reminders.",
                        )
                    }
                    return actual
                }
            }
            val collidingCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = collidingBridge,
                ioDispatcher = testDispatcher,
            )

            val firstOutcome = collidingCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((firstOutcome as SyncOutcome.Failure).retryable).isTrue()
            val committedHref = "${DmfsTasksContract.TASKS_URI}/$committedRowId"

            val localAfter = taskRepository.getTask(localTask.id)!!
            assertThat(localAfter.collectionId).isEqualTo("local")
            assertThat(localAfter.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(localAfter.remoteHref).isEqualTo(committedHref)
            val localMut = taskRepository.getPendingOperations().single { it.taskId == localTask.id }
            assertThat(localMut.operation).isEqualTo(MutationOperation.UPDATE)
            assertThat(localMut.collectionId).isEqualTo(collection)
            assertThat(localMut.remoteHref).isEqualTo(committedHref)
            assertThat(localMut.attemptedCreateHref).isNull()
            assertThat(taskRepository.getTask(destTask.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            // Keep Local while destTask is still dirty updates committedRowId in place (restoring alarm)
            // and returns PartialConflict rather than claiming Success.
            val midOutcome = coordinator.resolveConflictKeepLocal(localTask.id)
            assertThat(midOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID]).isEqualTo(committedRowId)
            assertThat(provider.allAlarmRows()).hasSize(1)
            assertThat(taskRepository.getTask(localTask.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            // Removing the dirty destination task lets Keep Local finalize migration and sync cleanly.
            taskRepository.deleteLocalTask(destTask.id)
            val finalOutcome = coordinator.resolveConflictKeepLocal(localTask.id)
            assertThat(finalOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID]).isEqualTo(committedRowId)
            assertThat(provider.allAlarmRows()).hasSize(1)
            assertThat(taskRepository.getTask(localTask.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getTask(localTask.id)?.collectionId).isEqualTo(collection)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun davx5_ordinaryUpdateRetryOnRetainedLocalTaskCollidingWithDirtyDest_reportsPartialConflictAndContinuesUnrelatedSync() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val trigger = Instant.parse("2028-10-01T16:00:00Z")
            val sharedUid = "u-ord-upd-col"

            val destTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "ord-dest-dirty",
                    uid = sharedUid,
                    collectionId = collection,
                    summary = "Dirty destination",
                ),
            )
            taskRepository.markMutationConflict(destTask.id, "Destination conflict")

            val localTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "ord-local-collide",
                    uid = sharedUid,
                    collectionId = "local",
                    summary = "Initial local",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-ord-1",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )

            var failOnce = true
            var committedRowId = -1L
            val collidingBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    val actual = bridge.createTaskWithCollection(task) ?: return null
                    if (task.uid == sharedUid && failOnce) {
                        failOnce = false
                        committedRowId = actual.rowId.toLong()
                        provider.delete(
                            DmfsTasksContract.ALARMS_URI,
                            "${DmfsTasksContract.Alarms.TASK_ID} = ?",
                            arrayOf(actual.rowId),
                        )
                        return actual.copy(
                            remindersVerified = false,
                            reminderVerificationError = "DAVx5 did not store the absolute reminders.",
                        )
                    }
                    return actual
                }
            }
            val collidingCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = collidingBridge,
                ioDispatcher = testDispatcher,
            )

            val firstOutcome = collidingCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            val committedHref = "${DmfsTasksContract.TASKS_URI}/$committedRowId"
            assertThat(taskRepository.getTask(localTask.id)?.remoteHref).isEqualTo(committedHref)

            // Edit retained local task (keeps destination-bound UPDATE and transitions to PENDING_UPDATE)
            // and queue an unrelated task in the provider list.
            taskRepository.upsertLocalTask(
                taskRepository.getTask(localTask.id)!!.copy(summary = "Edited retained local"),
            )
            val otherTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "ord-other-1",
                    uid = "u-ord-other-1",
                    collectionId = collection,
                    summary = "Unrelated task",
                ),
            )

            val retryOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(retryOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)

            val localAfter = taskRepository.getTask(localTask.id)!!
            assertThat(localAfter.collectionId).isEqualTo("local")
            assertThat(localAfter.syncState).isEqualTo(SyncState.CONFLICT)
            val providerRow = provider.allTaskRows().single { it[DmfsTasksContract.Tasks.ID] == committedRowId }
            assertThat(providerRow[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Edited retained local")
            assertThat(provider.allAlarmRows()).hasSize(1)

            // Unrelated task was still pushed and marked SYNCED.
            assertThat(taskRepository.getTask(otherTask.id)?.syncState).isEqualTo(SyncState.SYNCED)
        }

    @Test
    fun davx5_verifiedUnassignedCreateCollidingWithDirtyDestTask_preservesCommittedHrefAndUpdatesInPlaceViaKeepLocal() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val sharedUid = "u-ver-collide"

            val destTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "ver-dest-dirty",
                    uid = sharedUid,
                    collectionId = collection,
                    summary = "Dirty destination task",
                ),
            )
            taskRepository.markMutationConflict(destTask.id, "Destination conflict")

            val localTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "ver-local-collide",
                    uid = sharedUid,
                    collectionId = "local",
                    summary = "Verified unassigned create",
                ),
            )

            val firstOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            val committedRowId = provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID] as Long
            val committedHref = "${DmfsTasksContract.TASKS_URI}/$committedRowId"

            val localAfter = taskRepository.getTask(localTask.id)!!
            assertThat(localAfter.collectionId).isEqualTo("local")
            assertThat(localAfter.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(localAfter.remoteHref).isEqualTo(committedHref)
            val pendingAfter = taskRepository.getPendingOperations().single { it.taskId == localTask.id }
            assertThat(pendingAfter.operation).isEqualTo(MutationOperation.UPDATE)
            assertThat(pendingAfter.collectionId).isEqualTo(collection)
            assertThat(pendingAfter.remoteHref).isEqualTo(committedHref)
            assertThat(pendingAfter.attemptedCreateHref).isNull()

            // Keep Local while destTask is still dirty updates committedRowId in place (no duplicate CREATE conflict).
            val midOutcome = coordinator.resolveConflictKeepLocal(localTask.id)
            assertThat(midOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID]).isEqualTo(committedRowId)

            // Deleting the dirty destination task lets Keep Local finalize migration cleanly.
            taskRepository.deleteLocalTask(destTask.id)
            val finalOutcome = coordinator.resolveConflictKeepLocal(localTask.id)
            assertThat(finalOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID]).isEqualTo(committedRowId)
            assertThat(taskRepository.getTask(localTask.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getTask(localTask.id)?.collectionId).isEqualTo(collection)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun davx5_relayPublication_propagatesCancellationAndContinuesSnapshotWhenPushConfigFails() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            provider.insertTaskList("Tasks")
            settingsRepository.updateSyncConfig {
                it.copy(mode = SyncMode.DAVX5_PROVIDER, relayFallbackEnabled = true)
            }

            // 1. pushSyncConfig throwing a non-cancellation exception must still allow snapshot publication.
            var snapshotPublished = false
            val configFailingRelay = object : WearDataLayerClient {
                override suspend fun isWatchAppInstalled(): Boolean = true
                override suspend fun getConnectedNodes(): List<WearNodeInfo> = emptyList()
                override suspend fun pushSyncConfig(config: SyncConfig): Boolean {
                    throw RuntimeException("Config push failed")
                }
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean {
                    snapshotPublished = true
                    return true
                }
                override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? = null
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int = 0
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int = 0
            }
            val configFailCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = bridge,
                wearDataLayerClient = configFailingRelay,
                ioDispatcher = testDispatcher,
            )
            assertThat(configFailCoordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(snapshotPublished).isTrue()

            // 2. publishTasksSnapshot throwing CancellationException must propagate instead of returning Success.
            val cancellingRelay = object : WearDataLayerClient {
                override suspend fun isWatchAppInstalled(): Boolean = true
                override suspend fun getConnectedNodes(): List<WearNodeInfo> = emptyList()
                override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean {
                    throw kotlinx.coroutines.CancellationException("Cancelled during snapshot publish")
                }
                override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? = null
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int = 0
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int = 0
            }
            val cancellingCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = bridge,
                wearDataLayerClient = cancellingRelay,
                ioDispatcher = testDispatcher,
            )
            val thrown = runCatching { cancellingCoordinator.syncNow(SyncTrigger.PERIODIC) }.exceptionOrNull()
            assertThat(thrown).isInstanceOf(kotlinx.coroutines.CancellationException::class.java)
        }

    @Test
    fun davx5_keepLocalRecreationWhenDestinationOccupied_recordsConflictAndSkipsCreate() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val sharedUid = "u-rec-occ"

            val destTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "rec-occ-dest",
                    uid = sharedUid,
                    collectionId = collection,
                    summary = "Dirty destination task",
                ),
            )
            taskRepository.markMutationConflict(destTask.id, "Destination conflict")

            val due = Instant.parse("2028-11-15T12:00:00Z")
            val localTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "rec-occ-local",
                    uid = sharedUid,
                    collectionId = "local",
                    summary = "Unassigned create",
                    status = TaskStatus.IN_PROCESS,
                    due = due,
                ),
            )

            // Sync #1 commits the row in provider, collides in Room, and preserves the committed HREF as UPDATE.
            val firstOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            val committedRowId = provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID] as Long
            val committedHref = "${DmfsTasksContract.TASKS_URI}/$committedRowId"
            assertThat(taskRepository.getTask(localTask.id)?.collectionId).isEqualTo("local")
            assertThat(taskRepository.getTask(localTask.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getTask(localTask.id)?.remoteHref).isEqualTo(committedHref)

            // Provider row is deleted while destTask remains dirty in Room.
            provider.delete(ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, committedRowId), null, null)
            assertThat(provider.allTaskRows()).isEmpty()

            var createCalled = false
            val guardedBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    createCalled = true
                    return bridge.createTaskWithCollection(task)
                }
            }
            val guardedCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = guardedBridge,
                ioDispatcher = testDispatcher,
            )

            val blockedOutcome = guardedCoordinator.resolveConflictKeepLocal(localTask.id)
            assertThat(blockedOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(createCalled).isFalse()
            assertThat(provider.allTaskRows()).isEmpty()
            val retainedLocal = taskRepository.getTask(localTask.id)!!
            assertThat(retainedLocal.collectionId).isEqualTo("local")
            assertThat(retainedLocal.syncState).isEqualTo(SyncState.CONFLICT)
            val retainedMut = taskRepository.getPendingOperations().single { it.taskId == localTask.id }
            assertThat(retainedMut.operation).isEqualTo(MutationOperation.UPDATE)
            assertThat(retainedMut.lastError).isNotEmpty()
            assertThat(taskRepository.getTask(destTask.id)?.collectionId).isEqualTo(collection)
            assertThat(taskRepository.getTask(destTask.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            // Once destTask is removed, Keep Local recreates and syncs localTask cleanly.
            taskRepository.deleteLocalTask(destTask.id)
            val finalOutcome = coordinator.resolveConflictKeepLocal(localTask.id)
            assertThat(finalOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            val recreatedRow = provider.allTaskRows().single()
            assertThat(recreatedRow[DmfsTasksContract.Tasks.TITLE]).isEqualTo(localTask.summary)
            assertThat(recreatedRow[DmfsTasksContract.Tasks.STATUS]).isEqualTo(DmfsTasksContract.STATUS_IN_PROCESS)
            assertThat(recreatedRow[DmfsTasksContract.Tasks.DUE]).isEqualTo(due.toEpochMilli())
            assertThat(taskRepository.getTask(localTask.id)?.collectionId).isEqualTo(collection)
            assertThat(taskRepository.getTask(localTask.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun davx5_keepLocalRecreationWithConcurrentEditBetweenReads_sendsNewerPayloadBoundToAcknowledgedSeqId() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            val task = taskRepository.upsertLocalTask(
                TodoTask(id = "kl-race-payload", uid = "u-kl-race-payload", collectionId = collection, summary = "Row A"),
            )
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
            val rowAId = provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID] as Long

            // Delete provider row and edit locally so sync marks CONFLICT.
            provider.delete(ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, rowAId), null, null)
            taskRepository.upsertLocalTask(taskRepository.getTask(task.id)!!.copy(summary = "Before concurrent edit"))
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            var injectedEdit = false
            val racingRepo = object : org.aralozkaya.weardo.shared.data.repository.TaskRepository by taskRepository {
                override suspend fun getPendingOperations(): List<org.aralozkaya.weardo.shared.data.repository.PendingMutation> {
                    if (!injectedEdit) {
                        injectedEdit = true
                        taskRepository.upsertLocalTask(
                            taskRepository.getTask(task.id)!!.copy(summary = "Edited between reads"),
                        )
                    }
                    return taskRepository.getPendingOperations()
                }
            }
            val racingCoordinator = DefaultSyncCoordinator(
                taskRepository = racingRepo,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = bridge,
                ioDispatcher = testDispatcher,
            )

            val outcome = racingCoordinator.resolveConflictKeepLocal(task.id)
            assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(injectedEdit).isTrue()
            val row = provider.allTaskRows().single()
            assertThat(row[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Edited between reads")
            val synced = taskRepository.getTask(task.id)!!
            assertThat(synced.summary).isEqualTo("Edited between reads")
            assertThat(synced.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun davx5_keepLocalUnverifiedReminder_transitionsConflictToPendingUpdateForPeriodicRetry() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }
            val trigger = Instant.parse("2028-03-01T11:00:00Z")

            val task = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "kl-unver-1",
                    uid = "u-kl-unver-1",
                    collectionId = collection,
                    summary = "Original",
                    reminders = listOf(
                        TaskReminder(
                            id = "abs-kl-1",
                            offsetMinutes = 0,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                            triggerAt = trigger,
                        ),
                    ),
                ),
            )
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
            val originalRowId = provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID] as Long

            // Delete remotely and edit locally so sync marks CONFLICT.
            provider.delete(ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, originalRowId), null, null)
            taskRepository.upsertLocalTask(taskRepository.getTask(task.id)!!.copy(summary = "Keep Local"))
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            var failOnce = true
            val verifyingBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    val actual = bridge.createTaskWithCollection(task) ?: return null
                    if (failOnce) {
                        failOnce = false
                        return actual.copy(
                            remindersVerified = false,
                            reminderVerificationError = "DAVx5 did not store the absolute reminders.",
                        )
                    }
                    return actual
                }
            }
            val keepLocalCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = verifyingBridge,
                ioDispatcher = testDispatcher,
            )

            val keepOutcome = keepLocalCoordinator.resolveConflictKeepLocal(task.id)
            assertThat(keepOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((keepOutcome as SyncOutcome.Failure).retryable).isTrue()

            val committedRowId = provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID] as Long
            val afterKeep = taskRepository.getTask(task.id)!!
            assertThat(afterKeep.syncState).isEqualTo(SyncState.PENDING_UPDATE)
            assertThat(afterKeep.remoteHref).isEqualTo("${DmfsTasksContract.TASKS_URI}/$committedRowId")

            // Automatic periodic sync now picks up the PENDING_UPDATE task and succeeds without duplicates.
            val periodicOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(periodicOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(provider.allTaskRows()).hasSize(1)
            assertThat(provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID]).isEqualTo(committedRowId)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun davx5_keepLocalRecreationRejectedWhileLocalDeleteRaces_retiresCleanlyAndPreservesConcurrentRow() =
        runTest(testDispatcher) {
            val provider = Robolectric.buildContentProvider(TestDmfsProvider::class.java)
                .create(DmfsTasksContract.AUTHORITY).get()
            val listId = provider.insertTaskList("Tasks")
            val collection = ContentResolverDmfsTasksBridge.collectionIdForList(listId)
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER) }

            val task = taskRepository.upsertLocalTask(
                TodoTask(id = "race-rec-1", uid = "u-race-rec-1", collectionId = collection, summary = "Local A"),
            )
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
            val rowAId = provider.allTaskRows().single()[DmfsTasksContract.Tasks.ID] as Long

            // Delete row A from provider and edit locally so sync marks CONFLICT.
            provider.delete(ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, rowAId), null, null)
            taskRepository.upsertLocalTask(taskRepository.getTask(task.id)!!.copy(summary = "Local Edit"))
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            var racingRowId = -1L
            val racingBridge = object : DmfsTasksBridge by bridge {
                override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
                    // Simulate another client inserting the same UID and local user deleting during recreation.
                    racingRowId = provider.insertRawTask(
                        ContentValues().apply {
                            put(DmfsTasksContract.Tasks.LIST_ID, listId)
                            put(DmfsTasksContract.Tasks.UID, task.uid)
                            put(DmfsTasksContract.Tasks.SYNC_ID, task.uid)
                            put(DmfsTasksContract.Tasks.TITLE, "Other client B")
                            put(DmfsTasksContract.Tasks.STATUS, DmfsTasksContract.STATUS_NEEDS_ACTION)
                        },
                    )
                    taskRepository.deleteLocalTask(task.id)
                    return DmfsUpsertResult(
                        rowId = racingRowId.toString(),
                        collectionId = collection,
                        created = false,
                    )
                }
            }
            val racingCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = racingBridge,
                ioDispatcher = testDispatcher,
            )

            val outcome = racingCoordinator.resolveConflictKeepLocal(task.id)
            assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
            val remainingProviderRows = provider.allTaskRows()
            assertThat(remainingProviderRows).hasSize(1)
            assertThat(remainingProviderRows.single()[DmfsTasksContract.Tasks.ID]).isEqualTo(racingRowId)
            assertThat(remainingProviderRows.single()[DmfsTasksContract.Tasks.TITLE]).isEqualTo("Other client B")
        }

    class TestDmfsProvider : ContentProvider() {
        var denyRead = false
        var rejectAlarmsQuery = false
        var rejectTaskDelete = false
        private val seq = AtomicLong(1L)
        private val lists = CopyOnWriteArrayList<MutableMap<String, Any?>>()
        private val tasks = CopyOnWriteArrayList<MutableMap<String, Any?>>()
        private val alarms = CopyOnWriteArrayList<MutableMap<String, Any?>>()
        private val props = CopyOnWriteArrayList<MutableMap<String, Any?>>()

        private val matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(DmfsTasksContract.AUTHORITY, "tasklists", 1)
            addURI(DmfsTasksContract.AUTHORITY, "tasks", 2)
            addURI(DmfsTasksContract.AUTHORITY, "tasks/#", 3)
            addURI(DmfsTasksContract.AUTHORITY, "alarms", 4)
            addURI(DmfsTasksContract.AUTHORITY, "alarms/#", 5)
            addURI(DmfsTasksContract.AUTHORITY, "properties", 6)
            addURI(DmfsTasksContract.AUTHORITY, "properties/#", 7)
        }

        fun insertTaskList(name: String, syncEnabled: Int = 1): Long {
            val id = seq.getAndIncrement()
            lists += linkedMapOf(
                "_id" to id,
                "list_name" to name,
                "account_name" to "alice@example.com",
                "account_type" to "at.bitfire.davdroid",
                "sync_enabled" to syncEnabled,
            )
            return id
        }

        fun setListSyncEnabled(listId: Long, enabled: Boolean) {
            lists.firstOrNull { it["_id"] == listId }?.set("sync_enabled", if (enabled) 1 else 0)
        }

        fun removeList(listId: Long) {
            lists.removeAll { it["_id"] == listId }
            tasks.removeAll { it[DmfsTasksContract.Tasks.LIST_ID] == listId }
        }

        fun insertRawTask(values: ContentValues): Long = ContentUris.parseId(insert(DmfsTasksContract.TASKS_URI, values)!!)

        fun insertRawProperty(values: ContentValues): Long {
            val id = seq.getAndIncrement()
            val row = linkedMapOf<String, Any?>(DmfsTasksContract.Properties.ID to id)
            values.valueSet().forEach { row[it.key] = it.value }
            props += row
            return id
        }

        fun insertRawAlarm(values: ContentValues): Long =
            ContentUris.parseId(insert(DmfsTasksContract.ALARMS_URI, values)!!)

        fun allTaskRows(): List<Map<String, Any?>> = tasks.map { it.toMap() }
        fun allPropertyRows(): List<Map<String, Any?>> = props.map { it.toMap() }
        fun allAlarmRows(): List<Map<String, Any?>> = alarms.map { it.toMap() }

        var lastBatchWrites = 0
            private set
        var beforeNextBatch: (() -> Unit)? = null

        override fun applyBatch(operations: ArrayList<ContentProviderOperation>): Array<ContentProviderResult> {
            beforeNextBatch?.let { hook ->
                beforeNextBatch = null
                hook()
            }
            var sinceYield = 0
            var writes = 0
            for ((index, operation) in operations.withIndex()) {
                check(++sinceYield < 500) { "OpenTasks operation limit reached" }
                if (index > 0 && operation.isYieldAllowed) {
                    check(writes == 0) { "A contended yield would commit partial task data" }
                    sinceYield = 0
                }
                if (!operation.isAssertQuery) writes++
            }
            lastBatchWrites = writes
            return super.applyBatch(operations)
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            if (denyRead) throw SecurityException("READ_TASKS denied")
            if (rejectAlarmsQuery && (matcher.match(uri) == 4 || matcher.match(uri) == 5)) {
                throw IllegalArgumentException("Unknown URL $uri")
            }
            val (table, id) = resolve(uri) ?: return null
            val idKey = if (table === props) DmfsTasksContract.Properties.ID else "_id"
            val selectedId = if (table === lists && selection == "_id = ?") selectionArgs?.single()?.toLong() else id
            var rows: List<MutableMap<String, Any?>> = if (selectedId == null) table else table.filter { it[idKey] == selectedId }
            if (table === props && selection?.contains(" IN (") == true && selectionArgs != null) {
                // Retained-category assertions bind each ID to its expected value.
                val taskId = selectionArgs[0].toLong()
                val mimetype = selectionArgs[1]
                val expected = selectionArgs.drop(2).chunked(2).associate { it[0].toLong() to it[1] }
                rows = rows.filter { row ->
                    row[DmfsTasksContract.Properties.TASK_ID] == taskId &&
                        row[DmfsTasksContract.Properties.MIMETYPE] == mimetype &&
                        expected[row[idKey]] == (row[DmfsTasksContract.Properties.DATA1] ?: row[DmfsTasksContract.Properties.DATA0])
                }
            }
            val cols = projection?.toList()
                ?: rows.flatMap { it.keys }.distinct().ifEmpty { listOf(idKey) }
            val cursor = MatrixCursor(cols.toTypedArray())
            rows.forEach { row -> cursor.addRow(cols.map { row[it] }.toTypedArray()) }
            return cursor
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            val (table, _) = resolve(uri) ?: return null
            val id = seq.getAndIncrement()
            val idKey = if (table === props) DmfsTasksContract.Properties.ID else "_id"
            val row = linkedMapOf<String, Any?>(idKey to id)
            values?.valueSet()?.forEach { row[it.key] = it.value }
            table += row
            return ContentUris.withAppendedId(uri, id)
        }

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            val (table, id) = resolve(uri) ?: return 0
            val idKey = if (table === props) DmfsTasksContract.Properties.ID else "_id"
            var count = 0
            table.filter { id == null || it[idKey] == id }.forEach { row ->
                values?.valueSet()?.forEach { row[it.key] = it.value }
                count++
            }
            return count
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            val (table, id) = resolve(uri) ?: return 0
            val idKey = if (table === props) DmfsTasksContract.Properties.ID else "_id"
            if (table === tasks && rejectTaskDelete) return 0
            if (id == null) {
                if (table === props && selection?.contains(" IN (") == true && selectionArgs != null) {
                    val taskId = selectionArgs.first().toLong()
                    val ids = selectionArgs.drop(1).map(String::toLong).toSet()
                    val before = table.size
                    table.removeAll { it[DmfsTasksContract.Properties.TASK_ID] == taskId && it[idKey] in ids }
                    return before - table.size
                }
                if (table === alarms && selection?.trim() == "${DmfsTasksContract.Alarms.TASK_ID} = ?" && selectionArgs?.size == 1) {
                    val targetTaskId = selectionArgs[0].toLongOrNull()
                    val before = table.size
                    table.removeAll { it[DmfsTasksContract.Alarms.TASK_ID] == targetTaskId }
                    return before - table.size
                }
                val c = table.size
                table.clear()
                return c
            }
            return if (table.removeAll { it[idKey] == id }) 1 else 0
        }

        override fun getType(uri: Uri): String? = null

        private fun resolve(uri: Uri): Pair<CopyOnWriteArrayList<MutableMap<String, Any?>>, Long?>? =
            when (matcher.match(uri)) {
                1 -> lists to null
                2 -> tasks to null
                3 -> tasks to ContentUris.parseId(uri)
                4 -> alarms to null
                5 -> alarms to ContentUris.parseId(uri)
                6 -> props to null
                7 -> props to ContentUris.parseId(uri)
                else -> null
            }
    }
}
