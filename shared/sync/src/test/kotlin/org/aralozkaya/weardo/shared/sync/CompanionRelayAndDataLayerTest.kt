package org.aralozkaya.weardo.shared.sync

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.data.db.WearDoDatabase
import org.aralozkaya.weardo.shared.data.repository.DataStoreSettingsRepository
import org.aralozkaya.weardo.shared.data.repository.InMemoryCredentialStore
import org.aralozkaya.weardo.shared.data.repository.RoomTaskRepository
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class CompanionRelayAndDataLayerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var database: WearDoDatabase
    private lateinit var taskRepository: RoomTaskRepository
    private lateinit var settingsRepository: DataStoreSettingsRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, WearDoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        taskRepository = RoomTaskRepository(database, testDispatcher)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = TestScope(testDispatcher),
            produceFile = { File(tempFolder.newFolder(), "relay_prefs.preferences_pb") },
        )
        settingsRepository = DataStoreSettingsRepository(
            preferencesDataStore = dataStore,
            credentialStore = InMemoryCredentialStore(),
            directoryDao = database.directoryDao(),
            ioDispatcher = testDispatcher,
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun wearDataLayerCodec_roundTripsAllPayloads() {
        val configPayload = WearSyncConfigPayload.fromSyncConfig(
            SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = "https://cloud.example.com/dav",
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf("https://cloud.example.com/dav/tasks/"),
                periodicIntervalMinutes = 30,
                relayFallbackEnabled = true,
            ),
            pushedAtEpochMs = 123456789L,
        )
        val decodedConfig = WearDataLayerCodec.decodeSyncConfig(
            WearDataLayerCodec.encodeSyncConfig(configPayload),
        )
        assertThat(decodedConfig).isEqualTo(configPayload)
        assertThat(decodedConfig.password).isEmpty()

        val requestPayload = WearSyncRequestPayload(
            trigger = SyncTrigger.COMPANION_RELAY,
            requestedAtEpochMs = 999L,
            collectionUrl = "https://cloud.example.com/dav/tasks/",
        )
        assertThat(
            WearDataLayerCodec.decodeSyncRequest(WearDataLayerCodec.encodeSyncRequest(requestPayload)),
        ).isEqualTo(requestPayload)

        val snapshot = WearTasksSnapshotPayload(
            tasks = listOf(
                TodoTask(
                    id = "s1",
                    uid = "uid-s1",
                    collectionId = "col-1",
                    summary = "Snapshot Task",
                    updatedAt = Instant.parse("2026-12-01T12:00:00Z"),
                ),
            ),
            directories = listOf(
                CalDavDirectory(
                    url = "col-1",
                    displayName = "Tasks",
                    supportedComponents = setOf("VTODO"),
                    supportsVTodo = true,
                ),
            ),
            generatedAtEpochMs = 555L,
        )
        assertThat(
            WearDataLayerCodec.decodeTasksSnapshot(WearDataLayerCodec.encodeTasksSnapshot(snapshot)),
        ).isEqualTo(snapshot)
    }

    @Test
    fun companionRelaySync_pushesMutationsAndAppliesSnapshot() = runTest(testDispatcher) {
        val fakeDataLayer = FakeWearDataLayerClient(
            nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
            snapshot = WearTasksSnapshotPayload(
                tasks = listOf(
                    TodoTask(
                        id = "rel-1",
                        uid = "uid-rel-1",
                        collectionId = "col-relay",
                        summary = "Relayed from phone",
                        updatedAt = Instant.parse("2026-12-01T12:00:00Z"),
                    ),
                ),
                directories = listOf(
                    CalDavDirectory("col-relay", "Relay", setOf("VTODO"), supportsVTodo = true),
                ),
                generatedAtEpochMs = 1000L,
            ),
        )
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }

        taskRepository.upsertLocalTask(
            TodoTask(
                id = "watch-local",
                uid = "uid-watch-local",
                collectionId = "col-relay",
                summary = "Watch edit",
            ),
        )

        val coordinator = DefaultSyncCoordinator(
            taskRepository = taskRepository,
            settingsRepository = settingsRepository,
            calDavClient = CalDavClient(ioDispatcher = testDispatcher),
            wearDataLayerClient = fakeDataLayer,
            ioDispatcher = testDispatcher,
        )

        val outcome = coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
        assertThat(outcome).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 1, pushedMutations = 1))
        assertThat(fakeDataLayer.sentMutations).hasSize(1)
        assertThat(fakeDataLayer.sentRequests).hasSize(1)

        val tasks = taskRepository.observeTasks(TaskFilter()).first()
        assertThat(tasks.map { it.uid }).contains("uid-rel-1")
        assertThat(tasks.first { it.uid == "uid-rel-1" }.syncState).isEqualTo(SyncState.SYNCED)
    }

    @Test
    fun companionRelaySync_deletesSyncedTasksWhenEmptySnapshotReceived_whileProtectingPendingCreate() =
        runTest(testDispatcher) {
            val relayDir = CalDavDirectory("col-relay", "Relay", setOf("VTODO"), supportsVTodo = true)
            taskRepository.applyRemoteSyncResult(
                collectionId = "col-relay",
                remoteTasks = listOf(
                    TodoTask(
                        id = "rel-gone",
                        uid = "uid-rel-gone",
                        collectionId = "col-relay",
                        summary = "Deleted on phone",
                        updatedAt = Instant.parse("2026-12-01T12:00:00Z"),
                    ),
                ),
            )

            val fakeDataLayer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = emptyList(),
                    directories = listOf(relayDir),
                    completeCollectionIds = setOf(relayDir.url),
                    generatedAtEpochMs = System.currentTimeMillis() + 5_000L,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }

            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = fakeDataLayer,
                ioDispatcher = testDispatcher,
            )

            val outcome = coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            assertThat(outcome).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 0, pushedMutations = 0))
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
        }

    @Test
    fun companionRelaySync_protectsPendingCreateTasksOnStaleEmptySnapshot_andReconcilesWithoutDuplicatesWhenReflected() =
        runTest(testDispatcher) {
            val remoteCollection = "https://dav.local/tasks/"
            val remoteDir = CalDavDirectory(remoteCollection, "Tasks", setOf("VTODO"), supportsVTodo = true)

            // Seed a previously SYNCED task that was deleted remotely.
            taskRepository.applyRemoteSyncResult(
                collectionId = remoteCollection,
                remoteTasks = listOf(
                    TodoTask(
                        id = "old-synced",
                        uid = "uid-old-synced",
                        collectionId = remoteCollection,
                        summary = "Deleted remotely",
                        etag = "\"etag-old\"",
                        updatedAt = Instant.parse("2026-12-01T10:00:00Z"),
                    ),
                ),
            )

            // Create two new offline tasks: one in "local" and one targeting the remote collection.
            val newLocalTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "new-local",
                    uid = "uid-new-local",
                    collectionId = "local",
                    summary = "Watch offline local task",
                    updatedAt = Instant.parse("2026-12-01T11:00:00Z"),
                ),
            )
            val newRemoteTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "new-remote",
                    uid = "uid-new-remote",
                    collectionId = remoteCollection,
                    summary = "Watch offline remote-col task",
                    updatedAt = Instant.parse("2026-12-01T11:05:00Z"),
                ),
            )

            // Pre-push / empty snapshot (phone hasn't republished yet; old-synced was removed remotely).
            val fakeDataLayer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = emptyList(),
                    directories = listOf(remoteDir),
                    generatedAtEpochMs = 2000L,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }

            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = fakeDataLayer,
                ioDispatcher = testDispatcher,
            )

            val firstOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(firstOutcome).isEqualTo(
                SyncOutcome.Success(syncedCollections = 1, pulledTasks = 0, pushedMutations = 2),
            )

            val afterFirstSync = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            // A retained snapshot cannot confirm the deletion of the previously synced task.
            assertThat(afterFirstSync.map { it.uid }).containsExactly("uid-old-synced", "uid-new-local", "uid-new-remote")
            assertThat(afterFirstSync.first { it.uid == "uid-new-local" }.syncState).isEqualTo(SyncState.PENDING_CREATE)
            assertThat(afterFirstSync.first { it.uid == "uid-new-local" }.collectionId).isEqualTo("local")
            assertThat(afterFirstSync.first { it.uid == "uid-new-remote" }.syncState).isEqualTo(SyncState.PENDING_CREATE)
            assertThat(taskRepository.getPendingOperations()).hasSize(2)

            // Subsequent snapshot arrives with both newly created tasks reflected in the remote collection.
            fakeDataLayer.snapshot = WearTasksSnapshotPayload(
                tasks = listOf(
                    newLocalTask.copy(
                        collectionId = remoteCollection,
                        etag = "\"etag-new-local\"",
                        remoteHref = "${remoteCollection}uid-new-local.ics",
                        syncState = SyncState.SYNCED,
                    ),
                    newRemoteTask.copy(
                        collectionId = remoteCollection,
                        etag = "\"etag-new-remote\"",
                        remoteHref = "${remoteCollection}uid-new-remote.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
                directories = listOf(remoteDir),
                completeCollectionIds = setOf(remoteDir.url),
                generatedAtEpochMs = System.currentTimeMillis() + 5_000L,
            )

            val secondOutcome = coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            assertThat(secondOutcome).isEqualTo(
                SyncOutcome.Success(syncedCollections = 1, pulledTasks = 2, pushedMutations = 2),
            )

            val afterSecondSync = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(afterSecondSync).hasSize(2)
            assertThat(afterSecondSync.map { it.uid }).containsExactly("uid-new-local", "uid-new-remote")
            val reconciledLocal = afterSecondSync.first { it.uid == "uid-new-local" }
            val reconciledRemote = afterSecondSync.first { it.uid == "uid-new-remote" }
            assertThat(reconciledLocal.collectionId).isEqualTo(remoteCollection)
            assertThat(reconciledLocal.etag).isEqualTo("\"etag-new-local\"")
            assertThat(reconciledLocal.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(reconciledRemote.collectionId).isEqualTo(remoteCollection)
            assertThat(reconciledRemote.etag).isEqualTo("\"etag-new-remote\"")
            assertThat(reconciledRemote.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun companionRelaySync_protectsPendingUpdateAndDeleteOnPrePushSnapshot_andReconcilesOnceReflected() =
        runTest(testDispatcher) {
            val remoteCollection = "https://dav.local/tasks/"
            val remoteDir = CalDavDirectory(remoteCollection, "Tasks", setOf("VTODO"), supportsVTodo = true)

            val initialEditTask = TodoTask(
                id = "edit-1",
                uid = "uid-edit-1",
                collectionId = remoteCollection,
                summary = "Original summary",
                etag = "\"etag-1\"",
                remoteHref = "${remoteCollection}uid-edit-1.ics",
                updatedAt = Instant.parse("2026-12-01T10:00:00Z"),
            )
            val initialDeleteTask = TodoTask(
                id = "del-1",
                uid = "uid-del-1",
                collectionId = remoteCollection,
                summary = "To delete on watch",
                etag = "\"etag-del-1\"",
                remoteHref = "${remoteCollection}uid-del-1.ics",
                updatedAt = Instant.parse("2026-12-01T10:00:00Z"),
            )
            taskRepository.applyRemoteSyncResult(
                collectionId = remoteCollection,
                remoteTasks = listOf(initialEditTask, initialDeleteTask),
            )

            taskRepository.upsertLocalTask(initialEditTask.copy(summary = "Edited on watch"))
            taskRepository.deleteLocalTask("del-1")

            // Stale pre-push snapshot still has Original summary & old etag, plus deleted task.
            val fakeDataLayer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = listOf(initialEditTask, initialDeleteTask),
                    directories = listOf(remoteDir),
                    generatedAtEpochMs = 2000L,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }

            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = fakeDataLayer,
                ioDispatcher = testDispatcher,
            )

            coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            val afterStale = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(afterStale.map { it.uid }).containsExactly("uid-edit-1")
            assertThat(afterStale.single().summary).isEqualTo("Edited on watch")
            assertThat(afterStale.single().syncState).isEqualTo(SyncState.PENDING_UPDATE)
            assertThat(taskRepository.getPendingOperations()).hasSize(2)

            // Post-push snapshot reflects new ETag + updated summary and removes uid-del-1.
            fakeDataLayer.snapshot = WearTasksSnapshotPayload(
                tasks = listOf(
                    initialEditTask.copy(
                        summary = "Edited on watch",
                        etag = "\"etag-2\"",
                    ),
                ),
                directories = listOf(remoteDir),
                completeCollectionIds = setOf(remoteDir.url),
                generatedAtEpochMs = System.currentTimeMillis() + 5_000L,
            )

            coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            val afterFresh = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(afterFresh.map { it.uid }).containsExactly("uid-edit-1")
            assertThat(afterFresh.single().summary).isEqualTo("Edited on watch")
            assertThat(afterFresh.single().etag).isEqualTo("\"etag-2\"")
            assertThat(afterFresh.single().syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun companionRelaySync_multiCollectionSameUid_doesNotCrossContaminateOrDeleteOtherCollectionTask() =
        runTest(testDispatcher) {
            val col1 = "https://dav.local/col1/"
            val col2 = "https://dav.local/col2/"
            val dir1 = CalDavDirectory(col1, "Col 1", setOf("VTODO"), supportsVTodo = true)
            val dir2 = CalDavDirectory(col2, "Col 2", setOf("VTODO"), supportsVTodo = true)

            val col1Task = TodoTask(
                id = "t-col1",
                uid = "shared-uid",
                collectionId = col1,
                summary = "Task in Col 1",
                etag = "\"etag-col1\"",
                updatedAt = Instant.parse("2026-12-01T10:00:00Z"),
            )
            taskRepository.applyRemoteSyncResult(col1, listOf(col1Task))

            val col2Task = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "t-col2",
                    uid = "shared-uid",
                    collectionId = col2,
                    summary = "Task in Col 2",
                    updatedAt = Instant.parse("2026-12-01T11:00:00Z"),
                ),
            )

            // Pre-push snapshot only includes col1Task, not col2Task
            val fakeDataLayer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = listOf(col1Task),
                    directories = listOf(dir1, dir2),
                    generatedAtEpochMs = 2000L,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }

            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = fakeDataLayer,
                ioDispatcher = testDispatcher,
            )

            coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)

            val afterStale = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(afterStale).hasSize(2)
            val preservedCol1 = afterStale.first { it.collectionId == col1 }
            val preservedCol2 = afterStale.first { it.collectionId == col2 }
            assertThat(preservedCol1.id).isEqualTo("t-col1")
            assertThat(preservedCol1.summary).isEqualTo("Task in Col 1")
            assertThat(preservedCol1.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(preservedCol2.id).isEqualTo("t-col2")
            assertThat(preservedCol2.summary).isEqualTo("Task in Col 2")
            assertThat(preservedCol2.syncState).isEqualTo(SyncState.PENDING_CREATE)
            assertThat(taskRepository.getPendingOperations()).hasSize(1)

            // Fresh snapshot includes both col1 and col2 tasks
            fakeDataLayer.snapshot = WearTasksSnapshotPayload(
                tasks = listOf(
                    col1Task,
                    col2Task.copy(collectionId = col2, etag = "\"etag-col2\"", syncState = SyncState.SYNCED),
                ),
                directories = listOf(dir1, dir2),
                generatedAtEpochMs = 3000L,
            )

            coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            val afterFresh = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(afterFresh).hasSize(2)
            assertThat(afterFresh.first { it.collectionId == col1 }.summary).isEqualTo("Task in Col 1")
            assertThat(afterFresh.first { it.collectionId == col2 }.summary).isEqualTo("Task in Col 2")
            assertThat(afterFresh.all { it.syncState == SyncState.SYNCED }).isTrue()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun companionRelaySync_coalescedPendingCreate_protectedAgainstStaleSnapshotOfInitialDraft() =
        runTest(testDispatcher) {
            val remoteCollection = "https://dav.local/tasks/"
            val remoteDir = CalDavDirectory(remoteCollection, "Tasks", setOf("VTODO"), supportsVTodo = true)

            val draft1 = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "draft-1",
                    uid = "uid-draft-1",
                    collectionId = remoteCollection,
                    summary = "Draft 1",
                ),
            )

            val fakeDataLayer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = emptyList(),
                    directories = listOf(remoteDir),
                    generatedAtEpochMs = 1000L,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }

            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = fakeDataLayer,
                ioDispatcher = testDispatcher,
            )

            coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)

            // Coalesce an offline edit into PENDING_CREATE before Draft 1 snapshot comes back
            taskRepository.upsertLocalTask(draft1.copy(summary = "Draft 2"))

            fakeDataLayer.snapshot = WearTasksSnapshotPayload(
                tasks = listOf(
                    draft1.copy(summary = "Draft 1", etag = "\"etag-d1\"", syncState = SyncState.SYNCED),
                ),
                directories = listOf(remoteDir),
                generatedAtEpochMs = 2000L,
            )

            coordinator.syncNow(SyncTrigger.COMPANION_RELAY)

            val afterStale = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
            assertThat(afterStale.summary).isEqualTo("Draft 2")
            assertThat(afterStale.syncState).isEqualTo(SyncState.PENDING_CREATE)
            assertThat(taskRepository.getPendingOperations()).hasSize(1)

            // Now snapshot reflects Draft 2
            fakeDataLayer.snapshot = WearTasksSnapshotPayload(
                tasks = listOf(
                    draft1.copy(summary = "Draft 2", etag = "\"etag-d2\"", syncState = SyncState.SYNCED),
                ),
                directories = listOf(remoteDir),
                generatedAtEpochMs = 3000L,
            )

            coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            val afterFresh = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
            assertThat(afterFresh.summary).isEqualTo("Draft 2")
            assertThat(afterFresh.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun companionRelaySync_pendingUpdateWithNullExpectedEtag_protectedAgainstStaleSnapshotWithEtag() =
        runTest(testDispatcher) {
            val remoteCollection = "https://dav.local/tasks/"
            val remoteDir = CalDavDirectory(remoteCollection, "Tasks", setOf("VTODO"), supportsVTodo = true)

            val initial = TodoTask(
                id = "null-etag-1",
                uid = "uid-null-etag-1",
                collectionId = remoteCollection,
                summary = "Original on phone",
                etag = null,
            )
            taskRepository.applyRemoteSyncResult(remoteCollection, listOf(initial))
            taskRepository.upsertLocalTask(initial.copy(summary = "Watch offline edit"))

            val fakeDataLayer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = listOf(initial.copy(etag = "\"etag-1\"", syncState = SyncState.SYNCED)),
                    directories = listOf(remoteDir),
                    generatedAtEpochMs = 2000L,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }

            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = fakeDataLayer,
                ioDispatcher = testDispatcher,
            )

            coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            val afterStale = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
            assertThat(afterStale.summary).isEqualTo("Watch offline edit")
            assertThat(afterStale.syncState).isEqualTo(SyncState.PENDING_UPDATE)
            assertThat(taskRepository.getPendingOperations()).hasSize(1)
        }

    @Test
    fun companionRelaySync_pendingUpdateWithDifferentPrePushEtag_protectedAgainstConcurrentEditSnapshot() =
        runTest(testDispatcher) {
            val remoteCollection = "https://dav.local/tasks/"
            val remoteDir = CalDavDirectory(remoteCollection, "Tasks", setOf("VTODO"), supportsVTodo = true)

            val initial = TodoTask(
                id = "conc-1",
                uid = "uid-conc-1",
                collectionId = remoteCollection,
                summary = "Original",
                etag = "\"etag-1\"",
            )
            taskRepository.applyRemoteSyncResult(remoteCollection, listOf(initial))
            taskRepository.upsertLocalTask(initial.copy(summary = "Watch edit"))

            val fakeDataLayer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = listOf(
                        initial.copy(summary = "Desktop edit", etag = "\"etag-2\"", syncState = SyncState.SYNCED),
                    ),
                    directories = listOf(remoteDir),
                    generatedAtEpochMs = 2000L,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }

            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = fakeDataLayer,
                ioDispatcher = testDispatcher,
            )

            coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            val afterStale = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
            assertThat(afterStale.summary).isEqualTo("Watch edit")
            assertThat(afterStale.syncState).isEqualTo(SyncState.PENDING_UPDATE)
            assertThat(taskRepository.getPendingOperations()).hasSize(1)
        }

    @Test
    fun companionRelaySync_phoneInLocalOnlyMode_reconcilesWatchLocalTaskAndCleansUpWhenDeleted() =
        runTest(testDispatcher) {
            val watchLocal = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "watch-local-only",
                    uid = "uid-watch-local-only",
                    collectionId = "local",
                    summary = "Watch task in local-only phone mode",
                ),
            )

            val fakeDataLayer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = listOf(
                        watchLocal.copy(collectionId = "local", syncState = SyncState.SYNCED),
                    ),
                    directories = emptyList(),
                    generatedAtEpochMs = 2000L,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }

            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = fakeDataLayer,
                ioDispatcher = testDispatcher,
            )

            coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            val afterSync = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(afterSync).hasSize(1)
            assertThat(afterSync.single().collectionId).isEqualTo("local")
            assertThat(afterSync.single().syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getPendingOperations()).isEmpty()

            // Subsequent LOCAL_ONLY snapshot removes the task -> local SYNCED row is pruned
            fakeDataLayer.snapshot = WearTasksSnapshotPayload(
                tasks = emptyList(),
                directories = emptyList(),
                completeCollectionIds = setOf("local"),
                generatedAtEpochMs = System.currentTimeMillis() + 5_000L,
            )
            coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
        }

    @Test
    fun companionRelaySync_subSecondCompletedAt_reconcilesAgainstSecondPrecisionCalDavSnapshot() =
        runTest(testDispatcher) {
            val remoteCollection = "https://dav.local/tasks/"
            val remoteDir = CalDavDirectory(remoteCollection, "Tasks", setOf("VTODO"), supportsVTodo = true)

            val initial = TodoTask(
                id = "subsec-1",
                uid = "uid-subsec-1",
                collectionId = remoteCollection,
                summary = "Complete me",
                etag = "\"etag-1\"",
            )
            taskRepository.applyRemoteSyncResult(remoteCollection, listOf(initial))
            val subSecondTime = Instant.parse("2026-12-01T12:00:00.789Z")
            val completedLocal = taskRepository.upsertLocalTask(
                initial.copy(
                    status = TaskStatus.COMPLETED,
                    percentComplete = 100,
                    completedAt = subSecondTime,
                ),
            )

            // CalDAV / IcsCodec round-trips COMPLETED at second precision
            val fakeDataLayer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = listOf(
                        completedLocal.copy(
                            completedAt = Instant.parse("2026-12-01T12:00:00Z"),
                            etag = "\"etag-2\"",
                            syncState = SyncState.SYNCED,
                        ),
                    ),
                    directories = listOf(remoteDir),
                    generatedAtEpochMs = 2000L,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }

            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = fakeDataLayer,
                ioDispatcher = testDispatcher,
            )

            coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            val reconciled = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
            assertThat(reconciled.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(reconciled.etag).isEqualTo("\"etag-2\"")
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun companionRelaySync_pendingCreateDeletedLocallyDuringInFlightMutation_doesNotResurrectAndSendsDelete() =
        runTest(testDispatcher) {
            val remoteCollection = "https://dav.local/tasks/"
            val remoteDir = CalDavDirectory(remoteCollection, "Tasks", setOf("VTODO"), supportsVTodo = true)

            val created = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "w-relay-ghost",
                    uid = "u-relay-ghost",
                    collectionId = "local",
                    summary = "Watch transient task",
                    updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
                ),
            )

            val createMutationArrived = CompletableDeferred<Unit>()
            val allowCreateMutationFinish = CompletableDeferred<Unit>()
            val gatedDataLayer = object : WearDataLayerClient {
                val sentMutations = mutableListOf<WearTaskMutationPayload>()
                var snapshot = WearTasksSnapshotPayload(
                    tasks = listOf(
                        created.copy(
                            collectionId = remoteCollection,
                            etag = "\"etag-relay-1\"",
                            remoteHref = "${remoteCollection}u-relay-ghost.ics",
                            syncState = SyncState.SYNCED,
                        ),
                    ),
                    directories = listOf(remoteDir),
                    generatedAtEpochMs = 2000L,
                )

                override suspend fun isWatchAppInstalled(): Boolean = true
                override suspend fun getConnectedNodes(): List<WearNodeInfo> =
                    listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true))
                override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean = true
                private var echoedId: String? = null
                override suspend fun readLatestTasksSnapshot(nodeId: String) = snapshot.copy(requestId = echoedId)
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int {
                    echoedId = request.requestId
                    return 1
                }
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int {
                    sentMutations += mutation
                    if (mutation.operation == MutationOperation.CREATE.name && !createMutationArrived.isCompleted) {
                        createMutationArrived.complete(Unit)
                        allowCreateMutationFinish.await()
                    }
                    return 1
                }
            }
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }

            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = gatedDataLayer,
                ioDispatcher = testDispatcher,
            )

            val sync1 = async {
                coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            }
            createMutationArrived.await()

            // Delete the local PENDING_CREATE task while sendTaskMutation(CREATE) is in-flight
            taskRepository.deleteLocalTask("w-relay-ghost")
            assertThat(taskRepository.getTask("w-relay-ghost")?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            allowCreateMutationFinish.complete(Unit)

            val outcome1 = sync1.await()
            assertThat(outcome1).isInstanceOf(SyncOutcome.Success::class.java)

            // Snapshot included u-relay-ghost, but watch DB MUST NOT resurrect it and MUST send/queue DELETE
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().map { it.uid })
                .doesNotContain("u-relay-ghost")
            assertThat(gatedDataLayer.sentMutations.map { it.operation to it.taskUid }).containsExactly(
                MutationOperation.CREATE.name to "u-relay-ghost",
                MutationOperation.DELETE.name to "u-relay-ghost",
            ).inOrder()
            assertThat(taskRepository.getTask("w-relay-ghost")?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.DELETE)

            val cleanup = gatedDataLayer.sentMutations.last()
            assertThat(cleanup.collectionId).isEqualTo("local")
            assertThat(cleanup.expectedEtag).isNull()
            assertThat(taskRepository.getTask("w-relay-ghost")?.remoteHref).isNull()
            // A complete inventory confirms deletion of an unassigned task.
            gatedDataLayer.snapshot = WearTasksSnapshotPayload(
                tasks = emptyList(),
                directories = listOf(remoteDir),
                fullDavx5Inventory = true,
                completeCollectionIds = setOf(remoteDir.url),
                generatedAtEpochMs = System.currentTimeMillis() + 5_000L,
            )
            val outcome2 = coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            assertThat(outcome2).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getTask("w-relay-ghost")).isNull()
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun companionRelaySync_pendingCreateDeletedLocallyWithStaleEmptySnapshot_doesNotResurrectOnNextRemoteSnapshot() =
        runTest(testDispatcher) {
            val remoteCollection = "https://dav.local/tasks/"
            val remoteDir = CalDavDirectory(remoteCollection, "Tasks", setOf("VTODO"), supportsVTodo = true)

            val created = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "w-relay-stale",
                    uid = "u-relay-stale",
                    collectionId = "local",
                    summary = "Watch stale snapshot ghost",
                    updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
                ),
            )

            val createMutationArrived = CompletableDeferred<Unit>()
            val allowCreateMutationFinish = CompletableDeferred<Unit>()
            val gatedDataLayer = object : WearDataLayerClient {
                var snapshot = WearTasksSnapshotPayload(
                    tasks = emptyList(),
                    directories = listOf(remoteDir),
                    generatedAtEpochMs = 1000L,
                )

                override suspend fun isWatchAppInstalled(): Boolean = true
                override suspend fun getConnectedNodes(): List<WearNodeInfo> =
                    listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true))
                override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean = true
                private var echoedId: String? = null
                override suspend fun readLatestTasksSnapshot(nodeId: String) = snapshot.copy(requestId = echoedId)
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int {
                    echoedId = request.requestId
                    return 1
                }
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int {
                    if (mutation.operation == MutationOperation.CREATE.name && !createMutationArrived.isCompleted) {
                        createMutationArrived.complete(Unit)
                        allowCreateMutationFinish.await()
                    }
                    return 1
                }
            }
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }

            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = gatedDataLayer,
                ioDispatcher = testDispatcher,
            )

            val sync1 = async {
                coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            }
            createMutationArrived.await()
            taskRepository.deleteLocalTask("w-relay-stale")
            allowCreateMutationFinish.complete(Unit)
            sync1.await()

            // Tombstone starts in "local" because snapshot #1 was empty
            assertThat(taskRepository.getTask("w-relay-stale")?.collectionId).isEqualTo("local")
            assertThat(taskRepository.getTask("w-relay-stale")?.syncState).isEqualTo(SyncState.PENDING_DELETE)

            // Snapshot #2 arrives with u-relay-stale in remoteCollection before phone processed DELETE
            gatedDataLayer.snapshot = WearTasksSnapshotPayload(
                tasks = listOf(
                    created.copy(
                        collectionId = remoteCollection,
                        etag = "\"etag-stale-2\"",
                        remoteHref = "${remoteCollection}u-relay-stale.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
                directories = listOf(remoteDir),
                generatedAtEpochMs = 2000L,
            )
            coordinator.syncNow(SyncTrigger.COMPANION_RELAY)

            // Must NOT prematurely clear "local" tombstone or resurrect under remoteCollection!
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
            assertThat(taskRepository.getTask("w-relay-stale")?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            assertThat(taskRepository.getTask("w-relay-stale")?.collectionId).isEqualTo("local")
            assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.DELETE)

            // Partial coverage does not settle an unassigned delete. A full DAVx5 response and receipt do.
            gatedDataLayer.snapshot = WearTasksSnapshotPayload(
                tasks = emptyList(),
                directories = listOf(remoteDir),
                completeCollectionIds = setOf(remoteDir.url),
                generatedAtEpochMs = System.currentTimeMillis() + 5_000L,
            )
            coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            assertThat(taskRepository.getTask("w-relay-stale")?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            gatedDataLayer.snapshot = gatedDataLayer.snapshot.copy(fullDavx5Inventory = true)
            coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            assertThat(taskRepository.getTask("w-relay-stale")).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun companionRelaySync_doesNotRetireDeleteFromStaleSnapshot_orPruneUnmentionedCollections() =
        runTest(testDispatcher) {
            val colA = "https://dav.local/colA/"
            val colB = "https://dav.local/colB/"
            val taskA = TodoTask(
                id = "a-1",
                uid = "uid-a-1",
                collectionId = colA,
                summary = "Task in A",
                etag = "\"e-a\"",
                updatedAt = Instant.parse("2026-12-01T10:00:00Z"),
            )
            val taskB = TodoTask(
                id = "b-1",
                uid = "uid-b-1",
                collectionId = colB,
                summary = "Task in B",
                etag = "\"e-b\"",
                updatedAt = Instant.parse("2026-12-01T10:00:00Z"),
            )
            taskRepository.applyRemoteSyncResult(colA, listOf(taskA))
            taskRepository.applyRemoteSyncResult(colB, listOf(taskB))
            taskRepository.deleteLocalTask(taskA.id)

            // Snapshot generated BEFORE delete mutation and ONLY containing colA (colB omitted!)
            val fakeDataLayer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = emptyList(),
                    directories = listOf(CalDavDirectory(colA, "Col A", setOf("VTODO"), supportsVTodo = true)),
                    generatedAtEpochMs = 1000L,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = fakeDataLayer,
                ioDispatcher = testDispatcher,
            )

            coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            // Stale snapshot must NOT clear the pending delete tombstone
            assertThat(taskRepository.getTask(taskA.id)?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            assertThat(taskRepository.getPendingOperations().any { it.taskId == taskA.id }).isTrue()
            // Narrow snapshot omitting colB must NOT delete taskB
            assertThat(taskRepository.getTask(taskB.id)).isNotNull()
        }

    @Test
    fun companionRelaySync_nonLocalSnapshotDoesNotPruneLocalTasks_andStaleReplayedSnapshotDoesNotPrune() =
        runTest(testDispatcher) {
            val colA = "https://dav.local/colA/"
            val localSynced = TodoTask(
                id = "loc-synced",
                uid = "uid-loc-synced",
                collectionId = "local",
                summary = "Local synced task",
                updatedAt = Instant.parse("2026-12-01T10:00:00Z"),
            )
            val remoteSynced = TodoTask(
                id = "rem-synced",
                uid = "uid-rem-synced",
                collectionId = colA,
                summary = "Remote synced task",
                etag = "\"e-rem\"",
                updatedAt = Instant.parse("2026-12-01T10:00:00Z"),
            )
            taskRepository.applyRemoteSyncResult("local", listOf(localSynced))
            taskRepository.applyRemoteSyncResult(colA, listOf(remoteSynced))

            val fakeDataLayer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = listOf(remoteSynced),
                    directories = listOf(CalDavDirectory(colA, "Col A", setOf("VTODO"), supportsVTodo = true)),
                    generatedAtEpochMs = 5000L,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = fakeDataLayer,
                ioDispatcher = testDispatcher,
            )

            // Non-local snapshot must NOT prune synced "local" tasks
            coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            assertThat(taskRepository.getTask("loc-synced")).isNotNull()
            assertThat(taskRepository.getTask("rem-synced")).isNotNull()

            // A retained response with an ahead clock cannot prune a synced row.
            fakeDataLayer.respond = false
            fakeDataLayer.snapshot = WearTasksSnapshotPayload(
                tasks = emptyList(),
                directories = listOf(CalDavDirectory(colA, "Col A", setOf("VTODO"), supportsVTodo = true)),
                generatedAtEpochMs = Long.MAX_VALUE,
                completeCollectionIds = setOf(colA),
                requestId = fakeDataLayer.sentRequests.single().requestId,
            )
            assertThat(coordinator.syncNow(SyncTrigger.COMPANION_RELAY)).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat(taskRepository.getTask("rem-synced")).isNotNull()
            fakeDataLayer.nodes = listOf(WearNodeInfo("replacement", "Phone", true))
            fakeDataLayer.respond = true
            fakeDataLayer.snapshot = fakeDataLayer.snapshot?.copy(generatedAtEpochMs = 1L)
            assertThat(coordinator.syncNow(SyncTrigger.COMPANION_RELAY)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getTask("rem-synced")).isNull()
            assertThat(taskRepository.getTask("loc-synced")).isNotNull()
        }

    @Test
    fun resolveConflictAcceptServerRelay_scopesToTaskCollectionAndDoesNotPruneLocalOnNonLocalSnapshot() =
        runTest(testDispatcher) {
            val colA = "https://dav.local/colA/"
            val colB = "https://dav.local/colB/"
            taskRepository.applyRemoteSyncResult(
                "local",
                listOf(TodoTask(id = "loc-keep", uid = "uid-loc-keep", collectionId = "local", summary = "Keep local")),
            )
            taskRepository.applyRemoteSyncResult(
                colB,
                listOf(TodoTask(id = "b-conflict", uid = "dup-uid", collectionId = colB, summary = "Old B", etag = "\"e-b1\"")),
            )
            taskRepository.upsertLocalTask(
                TodoTask(id = "b-conflict", uid = "dup-uid", collectionId = colB, summary = "Local edit B", etag = "\"e-b1\""),
            )
            taskRepository.markMutationConflict("b-conflict", "412")

            val fakeDataLayer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = listOf(
                        TodoTask(id = "a-srv", uid = "dup-uid", collectionId = colA, summary = "Server A", etag = "\"e-a\""),
                        TodoTask(id = "b-srv", uid = "dup-uid", collectionId = colB, summary = "Server B", etag = "\"e-b2\""),
                    ),
                    directories = listOf(
                        CalDavDirectory(colA, "Col A", setOf("VTODO"), supportsVTodo = true),
                        CalDavDirectory(colB, "Col B", setOf("VTODO"), supportsVTodo = true),
                    ),
                    generatedAtEpochMs = 4000L,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
            val coordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = fakeDataLayer,
                ioDispatcher = testDispatcher,
            )

            val outcome = coordinator.resolveConflictAcceptServer("b-conflict")
            assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getTask("b-conflict")?.collectionId).isEqualTo(colB)
            assertThat(taskRepository.getTask("b-conflict")?.summary).isEqualTo("Server B")
            assertThat(taskRepository.getTask("loc-keep")).isNotNull()
        }

    @Test
    fun localConflictWithBothLocalAndRemoteMatchesRemainsUnresolved() = runTest(testDispatcher) {
        val task = TodoTask("draft", "dup", "local", "Draft")
        taskRepository.upsertLocalTask(task)
        taskRepository.markMutationConflict(task.id, "Collision")
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
        val layer = FakeWearDataLayerClient(
            listOf(WearNodeInfo("phone", "Phone", true)),
            WearTasksSnapshotPayload(
                listOf(task, task.copy(id = "other", collectionId = "dmfs:1")),
                generatedAtEpochMs = System.currentTimeMillis() + 1000,
            ),
        )
        val coordinator = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            wearDataLayerClient = layer, ioDispatcher = testDispatcher,
        )
        assertThat(coordinator.resolveConflictAcceptServer(task.id)).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)
        assertThat(taskRepository.getPendingOperations()).hasSize(1)
    }

    @Test
    fun unreadableRelayAlarmsPreserveSyncedRemindersAndCannotResolveAnEdit() = runTest(testDispatcher) {
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
        val reminder = TaskReminder(triggerAt = Instant.parse("2030-01-01T10:00:00Z"))
        val task = TodoTask("alarm", "alarm", "dmfs:1", "Alarm", reminders = listOf(reminder))
        taskRepository.applyRemoteSyncResult(task.collectionId, listOf(task))
        val layer = FakeWearDataLayerClient(
            listOf(WearNodeInfo("phone", "Phone", true)),
            WearTasksSnapshotPayload(
                listOf(task.copy(reminders = emptyList())), generatedAtEpochMs = 1L,
                completeCollectionIds = setOf(task.collectionId), fullDavx5Inventory = true, alarmsReadable = false,
            ),
        )
        val coordinator = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            wearDataLayerClient = layer, ioDispatcher = testDispatcher,
        )
        coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
        val stored = checkNotNull(taskRepository.getTask(task.id))
        assertThat(stored.reminders.single().triggerAt).isEqualTo(reminder.triggerAt)
        taskRepository.upsertLocalTask(stored.copy(reminders = emptyList()))
        coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
        assertThat(taskRepository.getPendingOperations()).hasSize(1)
        taskRepository.markMutationConflict(task.id, "conflict")
        assertThat(coordinator.resolveConflictAcceptServer(task.id)).isInstanceOf(SyncOutcome.Failure::class.java)
        layer.snapshot = layer.snapshot!!.copy(
            alarmsReadable = true, absoluteRemindersUnverified = setOf(WearTaskRef.of(task)),
        )
        assertThat(coordinator.resolveConflictAcceptServer(task.id)).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)
        assertThat(taskRepository.getPendingOperations()).hasSize(1)
    }

    @Test
    fun completedReminderEditRequiresMatchingMutationReceipt() = runTest(testDispatcher) {
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
        val first = TaskReminder(id = "first", triggerAt = Instant.parse("2030-01-01T10:00:00Z"), description = "One")
        val second = first.copy(id = "second", description = "Two")
        val task = TodoTask("done", "done", "dmfs:1", "Done", status = TaskStatus.COMPLETED, percentComplete = 100,
            completedAt = Instant.parse("2029-01-01T10:00:00Z"), reminders = listOf(first))
        taskRepository.applyRemoteSyncResult(task.collectionId, listOf(task))
        val edited = taskRepository.upsertLocalTask(task.copy(reminders = listOf(first, second)))
        val remote = edited.copy(reminders = listOf(first.copy(id = "provider")))
        val snapshot = WearTasksSnapshotPayload(listOf(remote), generatedAtEpochMs = 1L, fullDavx5Inventory = true,
            completeCollectionIds = setOf(task.collectionId))
        assertThat(snapshot.reflects(edited, remote)).isFalse()
        assertThat(snapshot.retainAbsoluteReminders(remote, edited).reminders.map { it.description })
            .containsExactly("One", "Two")
        val layer = FakeWearDataLayerClient(listOf(WearNodeInfo("phone", "Phone", true)), snapshot)
        val coordinator = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            wearDataLayerClient = layer, ioDispatcher = testDispatcher,
        )
        layer.commit = false
        assertThat(coordinator.syncNow(SyncTrigger.COMPANION_RELAY)).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.UPDATE)
        layer.commit = true
        coordinator.syncNow(SyncTrigger.COMPANION_RELAY)
        assertThat(taskRepository.getPendingOperations()).isEmpty()
        assertThat(taskRepository.getTask(task.id)?.reminders).hasSize(2)
        taskRepository.deleteLocalTask(task.id)
        layer.snapshot = snapshot.copy(tasks = emptyList(), completeCollectionIds = emptySet())
        assertThat(coordinator.syncNow(SyncTrigger.COMPANION_RELAY)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
        assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)
        assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.DELETE)
        assertThat(coordinator.resolveConflictAcceptServer(task.id)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(taskRepository.getTask(task.id)).isNull()
    }

    @Test
    fun relayRejectsMultiplePeersBeforeDeliveryAndWaitsForDelayedDeleteConfirmation() = runTest(testDispatcher) {
        val task = TodoTask(id = "delayed", uid = "delayed", collectionId = "dmfs:1", summary = "Delete")
        taskRepository.applyRemoteSyncResult(task.collectionId, listOf(task))
        taskRepository.deleteLocalTask(task.id)
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
        val phone = WearNodeInfo("phone", "Phone", true)
        val layer = FakeWearDataLayerClient(
            nodes = listOf(phone, WearNodeInfo("other", "Other", true)),
            snapshot = WearTasksSnapshotPayload(listOf(task), generatedAtEpochMs = 1L),
        )
        val coordinator = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            wearDataLayerClient = layer, ioDispatcher = testDispatcher,
        )
        assertThat(coordinator.syncNow(SyncTrigger.COMPANION_RELAY)).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat(layer.sentMutations).isEmpty()
        assertThat(layer.sentRequests).isEmpty()
        layer.nodes = listOf(phone)
        layer.snapshot = layer.snapshot?.copy(generatedAtEpochMs = Long.MAX_VALUE)
        layer.respondAfterFirstRead = true
        assertThat(coordinator.syncNow(SyncTrigger.COMPANION_RELAY)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(layer.reads).isEqualTo(2)
        assertThat(layer.sentMutations.single().operation).isEqualTo("DELETE")
        assertThat(taskRepository.getPendingOperations()).isEmpty()
        assertThat(taskRepository.getTask(task.id)).isNull()
    }

    @Test
    fun absentTransportDoesNotBlockSyncOrDiscardWithdrawal() = runTest(testDispatcher) {
        settingsRepository.updateSyncConfig { it.copy(relayFallbackEnabled = true) }
        val stale = settingsRepository.getSyncConfig()
        settingsRepository.updateSyncConfig { it.copy(relayFallbackEnabled = false) }
        val token = checkNotNull(settingsRepository.pendingRelayWithdrawal())
        val coordinator = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher), ioDispatcher = testDispatcher,
        )
        assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(settingsRepository.pendingRelayWithdrawal()).isEqualTo(token)
        settingsRepository.confirmRelayWithdrawal(token)
        settingsRepository.withRelayConsent(stale) { error("Stale consent published after withdrawal") }
    }

    @Test
    fun withdrawnDeleteDoesNotConflictWithNewerImport() = runTest(testDispatcher) {
        val task = TodoTask("old", "old", "dmfs:1", "Original")
        taskRepository.applyRemoteSyncResult(task.collectionId, listOf(task))
        taskRepository.deleteLocalTask(task.id)
        val deletion = taskRepository.getPendingOperations().single()
        taskRepository.importTasks(listOf(task.copy(summary = "Imported")), task.collectionId)
        assertThat(taskRepository.markMutationConflict(task.id, "withdrawn", deletion)).isFalse()
        assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.PENDING_UPDATE)
        assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.UPDATE)
    }

    @Test
    fun failedWithdrawalReportsRetryAndAttemptsBothPaths() = runTest(testDispatcher) {
        val layer = FakeWearDataLayerClient(emptyList(), null)
        layer.canClearTasks = false
        val coordinator = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            wearDataLayerClient = layer, ioDispatcher = testDispatcher,
        )
        assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
        settingsRepository.updateSyncConfig { it.copy(relayFallbackEnabled = true) }
        settingsRepository.updateSyncConfig { it.copy(relayFallbackEnabled = false) }
        layer.configCleared = false
        val outcome = coordinator.syncNow(SyncTrigger.PERIODIC)
        assertThat((outcome as SyncOutcome.Failure).retryable).isTrue()
        assertThat(settingsRepository.pendingRelayWithdrawal()).isNotNull()
        assertThat(layer.configCleared).isTrue()
        layer.canClearTasks = true
        assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(settingsRepository.pendingRelayWithdrawal()).isNull()
    }

    @Test
    fun localOnlyRequiresExplicitConsentBeforeSharingTasks() = runTest(testDispatcher) {
        val layer = FakeWearDataLayerClient(listOf(WearNodeInfo("watch", "Watch", true)), null)
        val coordinator = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            wearDataLayerClient = layer, ioDispatcher = testDispatcher,
        )
        assertThat(settingsRepository.getSyncConfig().relayFallbackEnabled).isFalse()
        coordinator.syncRelayRequest(WearSyncRequestPayload(SyncTrigger.COMPANION_RELAY, 1L, requestId = "watch"))
        assertThat(layer.snapshot).isNull()
    }

    @Test
    fun localOnlyPublisherDeclaresEmptyLocalCollectionComplete() = runTest(testDispatcher) {
        val layer = FakeWearDataLayerClient(listOf(WearNodeInfo("watch", "Watch", true)), null)
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.LOCAL_ONLY, relayFallbackEnabled = true) }
        val coordinator = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            wearDataLayerClient = layer, ioDispatcher = testDispatcher,
        )
        coordinator.syncRelayRequest(WearSyncRequestPayload(SyncTrigger.LOCAL_MUTATION, 1L, requestId = "test"))
        assertThat(layer.snapshot?.requestId).isEqualTo("test")
        assertThat(layer.snapshot?.completeCollectionIds).containsExactly("local")
        assertThat(layer.snapshot?.tasks).isEmpty()
    }

    @Test
    fun localOnlyRelayRequest_optOutDuringCleanup_doesNotConfirmWithdrawalOrPublish() = runTest(testDispatcher) {
        val cleanupStarted = CompletableDeferred<Unit>()
        val allowCleanupFinish = CompletableDeferred<Unit>()
        val published = mutableListOf<WearTasksSnapshotPayload>()
        val layer = object : WearDataLayerClient {
            override suspend fun isWatchAppInstalled(): Boolean = true
            override suspend fun getConnectedNodes(): List<WearNodeInfo> =
                listOf(WearNodeInfo("watch", "Watch", true))
            override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
            override suspend fun readLatestSyncConfig(): SyncConfig? = null
            override suspend fun clearTasksSnapshot(): Boolean {
                cleanupStarted.complete(Unit)
                allowCleanupFinish.await()
                return true
            }
            override suspend fun clearSyncConfig(): Boolean = true
            override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean {
                published += snapshot
                return true
            }
            override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? = null
            override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int = 0
            override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int = 0
        }
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.LOCAL_ONLY, relayFallbackEnabled = true) }
        val coordinator = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            wearDataLayerClient = layer, ioDispatcher = testDispatcher,
        )

        val syncDeferred = async {
            coordinator.syncRelayRequest(WearSyncRequestPayload(SyncTrigger.COMPANION_RELAY, 1L, requestId = "r1"))
        }
        cleanupStarted.await()
        settingsRepository.updateSyncConfig { it.copy(relayFallbackEnabled = false) }
        val token = checkNotNull(settingsRepository.pendingRelayWithdrawal())
        allowCleanupFinish.complete(Unit)

        assertThat(syncDeferred.await()).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(published).isEmpty()
        assertThat(settingsRepository.pendingRelayWithdrawal()).isEqualTo(token)
    }

    @Test
    fun davx5Sync_optOutAndModeSwitchDuringFetch_succeedsWithoutPublishingOrClearingWithdrawal() =
        runTest(testDispatcher) {
            val layer = FakeWearDataLayerClient(listOf(WearNodeInfo("watch", "Watch", true)), null)
            val bridge = object : DmfsTasksBridge {
                override suspend fun checkAvailability(): DmfsAvailability = DmfsAvailability.Available
                override suspend fun fetchAllTasks(): DmfsFetchResult {
                    settingsRepository.updateSyncConfig {
                        it.copy(mode = SyncMode.LOCAL_ONLY, relayFallbackEnabled = false)
                    }
                    return DmfsFetchResult(emptyList(), emptyMap())
                }
                override suspend fun upsertTask(task: TodoTask): String? = null
                override suspend fun deleteTask(taskUid: String, collectionId: String): Boolean = true
            }
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.DAVX5_PROVIDER, relayFallbackEnabled = true) }
            val coordinator = DefaultSyncCoordinator(
                taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
                dmfsTasksBridge = bridge, wearDataLayerClient = layer, ioDispatcher = testDispatcher,
            )

            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(layer.snapshot).isNull()
            assertThat(settingsRepository.pendingRelayWithdrawal()).isNotNull()
        }

    @Test
    fun unassignedLocalDelete_withSameIdAndUidInOtherDavx5List_retiresAndShowsOtherTask() =
        runTest(testDispatcher) {
            val created = taskRepository.upsertLocalTask(
                TodoTask(id = "u-dup", uid = "u-dup", collectionId = "local", summary = "Cancelled local"),
            )
            val otherListTask = TodoTask(
                id = "u-dup",
                uid = "u-dup",
                collectionId = "dmfs:2",
                summary = "Other list",
                syncState = SyncState.SYNCED,
            )
            val createArrived = CompletableDeferred<Unit>()
            val allowCreateFinish = CompletableDeferred<Unit>()
            val layer = object : WearDataLayerClient {
                var snapshot = WearTasksSnapshotPayload(
                    tasks = listOf(otherListTask),
                    directories = listOf(CalDavDirectory("dmfs:2", "Other", setOf("VTODO"), supportsVTodo = true)),
                    generatedAtEpochMs = 1L,
                    completeCollectionIds = setOf("dmfs:2"),
                    fullDavx5Inventory = true,
                )
                private var echoedId: String? = null
                override suspend fun isWatchAppInstalled(): Boolean = true
                override suspend fun getConnectedNodes(): List<WearNodeInfo> =
                    listOf(WearNodeInfo("phone", "Phone", true))
                override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean = true
                override suspend fun readLatestTasksSnapshot(nodeId: String) = snapshot.copy(requestId = echoedId)
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int {
                    echoedId = request.requestId
                    return 1
                }
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int {
                    if (mutation.operation == MutationOperation.CREATE.name && !createArrived.isCompleted) {
                        createArrived.complete(Unit)
                        allowCreateFinish.await()
                    }
                    return 1
                }
            }
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
            val coordinator = DefaultSyncCoordinator(
                taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = layer, ioDispatcher = testDispatcher,
            )

            // Queue a local tombstone with the same id and uid as the dmfs:2 task
            val sync1 = async { coordinator.syncNow(SyncTrigger.LOCAL_MUTATION) }
            createArrived.await()
            taskRepository.deleteLocalTask(created.id)
            allowCreateFinish.complete(Unit)
            assertThat(sync1.await()).isInstanceOf(SyncOutcome.Success::class.java)

            // Send the committed local DELETE against the full DAVx5 inventory containing dmfs:2/u-dup
            assertThat(coordinator.syncNow(SyncTrigger.COMPANION_RELAY)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
            val visible = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(visible.map { it.collectionId to it.summary }).containsExactly("dmfs:2" to "Other list")
        }

    @Test
    fun emptyFullDavx5Inventory_clearsWithdrawnDirectories() = runTest(testDispatcher) {
        settingsRepository.saveDirectories(
            listOf(CalDavDirectory("dmfs:1", "Work", setOf("VTODO"), supportsVTodo = true)),
        )
        assertThat(settingsRepository.observeDirectories().first()).hasSize(1)
        val layer = FakeWearDataLayerClient(
            nodes = listOf(WearNodeInfo("phone", "Phone", true)),
            snapshot = WearTasksSnapshotPayload(
                tasks = emptyList(),
                directories = emptyList(),
                generatedAtEpochMs = System.currentTimeMillis(),
                completeCollectionIds = emptySet(),
                fullDavx5Inventory = true,
            ),
        )
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
        val coordinator = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            wearDataLayerClient = layer, ioDispatcher = testDispatcher,
        )

        assertThat(coordinator.syncNow(SyncTrigger.COMPANION_RELAY)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(settingsRepository.observeDirectories().first()).isEmpty()
    }

    @Test
    fun acceptServerRelay_withdrawnCollection_succeedsEvenWhenAlarmsUnreadable() = runTest(testDispatcher) {
        val task = TodoTask("w-gone", "w-gone", "dmfs:1", "Withdrawn task")
        taskRepository.applyRemoteSyncResult(task.collectionId, listOf(task))
        taskRepository.deleteLocalTask(task.id)
        taskRepository.markMutationConflict(task.id, "withdrawn")

        val layer = FakeWearDataLayerClient(
            nodes = listOf(WearNodeInfo("phone", "Phone", true)),
            snapshot = WearTasksSnapshotPayload(
                tasks = emptyList(),
                directories = emptyList(),
                generatedAtEpochMs = System.currentTimeMillis(),
                completeCollectionIds = emptySet(),
                fullDavx5Inventory = true,
                alarmsReadable = false,
            ),
        )
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
        val coordinator = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            wearDataLayerClient = layer, ioDispatcher = testDispatcher,
        )

        val outcome = coordinator.resolveConflictAcceptServer(task.id)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(taskRepository.getTask(task.id)).isNull()
        assertThat(taskRepository.getPendingOperations()).isEmpty()
    }

    @Test
    fun companionRelaySync_cancelledCreateProcessExitBeforeSnapshot_retainsDurableDeleteForNextSync() =
        runTest(testDispatcher) {
            val created = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "w-relay-crash",
                    uid = "u-relay-crash",
                    collectionId = "local",
                    summary = "Watch create before crash",
                ),
            )
            val sentMutations = mutableListOf<WearTaskMutationPayload>()
            var failSnapshotWithCancel = true
            val layer = object : WearDataLayerClient {
                private var echoedId: String? = null
                override suspend fun isWatchAppInstalled(): Boolean = true
                override suspend fun getConnectedNodes(): List<WearNodeInfo> =
                    listOf(WearNodeInfo("phone-1", "Pixel 9", isNearby = true))
                override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean = true
                override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? =
                    WearTasksSnapshotPayload(
                        tasks = emptyList(),
                        directories = emptyList(),
                        generatedAtEpochMs = System.currentTimeMillis(),
                        completeCollectionIds = setOf("local"),
                        fullDavx5Inventory = true,
                        requestId = echoedId,
                    )
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int {
                    if (failSnapshotWithCancel) {
                        taskRepository.deleteLocalTask(created.id)
                        throw kotlinx.coroutines.CancellationException("Simulated process exit")
                    }
                    echoedId = request.requestId
                    return 1
                }
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int {
                    sentMutations += mutation
                    return 1
                }
            }
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
            val coordinator1 = DefaultSyncCoordinator(
                taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = layer, ioDispatcher = testDispatcher,
            )

            val caught = runCatching { coordinator1.syncNow(SyncTrigger.LOCAL_MUTATION) }.exceptionOrNull()
            assertThat(caught).isInstanceOf(kotlinx.coroutines.CancellationException::class.java)
            assertThat(taskRepository.getTask(created.id)?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.DELETE)

            // Fresh coordinator after restart replays DELETE and retires it cleanly on full inventory.
            failSnapshotWithCancel = false
            val coordinator2 = DefaultSyncCoordinator(
                taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = layer, ioDispatcher = testDispatcher,
            )
            assertThat(coordinator2.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(sentMutations.map { it.operation to it.taskUid }).containsExactly(
                MutationOperation.CREATE.name to "u-relay-crash",
                MutationOperation.DELETE.name to "u-relay-crash",
            ).inOrder()
            assertThat(taskRepository.getTask(created.id)).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun wearDataLayerCodec_roundTripsMutationReceipt_andParseVerifiedMutationReceiptEnforcesCommittedTarget() {
        val createRequest = WearTaskMutationPayload(
            operation = MutationOperation.CREATE.name,
            taskId = "t-local",
            taskUid = "u-local",
            collectionId = "local",
            task = TodoTask(id = "t-local", uid = "u-local", collectionId = "local", summary = "New"),
            createdAtEpochMs = 100L,
            mutationSeqId = 7L,
        )
        val createBytes = WearDataLayerCodec.encodeTaskMutation(createRequest).toByteArray(Charsets.UTF_8)
        val receipt = WearTaskMutationReceipt(
            operation = createRequest.operation,
            taskId = createRequest.taskId,
            taskUid = createRequest.taskUid,
            collectionId = createRequest.collectionId,
            mutationSeqId = createRequest.mutationSeqId,
            committedCollectionId = "dmfs:2",
            committedRemoteHref = "content://org.dmfs.tasks/tasks/99",
            committedEtag = "\"e-99\"",
        )
        val decoded = WearDataLayerCodec.decodeTaskMutationReceipt(WearDataLayerCodec.encodeTaskMutationReceipt(receipt))
        assertThat(decoded).isEqualTo(receipt)

        // Structured receipt with committed target is accepted.
        val receiptBytes = WearDataLayerCodec.encodeTaskMutationReceipt(receipt).toByteArray(Charsets.UTF_8)
        assertThat(PlayServicesWearDataLayerClient.parseVerifiedMutationReceipt(createRequest, createBytes, receiptBytes))
            .isEqualTo(receipt)

        // Legacy raw echo for an unassigned CREATE fails closed because it cannot identify the committed list/row.
        assertThat(PlayServicesWearDataLayerClient.parseVerifiedMutationReceipt(createRequest, createBytes, createBytes))
            .isNull()

        // Mismatched taskUid, mutationSeqId, or missing committedCollectionId fails closed.
        assertThat(
            PlayServicesWearDataLayerClient.parseVerifiedMutationReceipt(
                createRequest,
                createBytes,
                WearDataLayerCodec.encodeTaskMutationReceipt(receipt.copy(taskUid = "other")).toByteArray(Charsets.UTF_8),
            ),
        ).isNull()
        assertThat(
            PlayServicesWearDataLayerClient.parseVerifiedMutationReceipt(
                createRequest,
                createBytes,
                WearDataLayerCodec.encodeTaskMutationReceipt(receipt.copy(mutationSeqId = 8L)).toByteArray(Charsets.UTF_8),
            ),
        ).isNull()
        assertThat(
            PlayServicesWearDataLayerClient.parseVerifiedMutationReceipt(
                createRequest,
                createBytes,
                WearDataLayerCodec.encodeTaskMutationReceipt(receipt.copy(committedCollectionId = null)).toByteArray(Charsets.UTF_8),
            ),
        ).isNull()

        // Pre-assigned UPDATE and DELETE reject mismatched committedCollectionId and accept legacy echo.
        val assignedUpdate = createRequest.copy(
            operation = MutationOperation.UPDATE.name,
            collectionId = "dmfs:1",
            task = createRequest.task?.copy(collectionId = "dmfs:1", remoteHref = "content://org.dmfs.tasks/tasks/10"),
        )
        val updateBytes = WearDataLayerCodec.encodeTaskMutation(assignedUpdate).toByteArray(Charsets.UTF_8)
        assertThat(PlayServicesWearDataLayerClient.parseVerifiedMutationReceipt(assignedUpdate, updateBytes, updateBytes))
            .isNotNull()
        assertThat(
            PlayServicesWearDataLayerClient.parseVerifiedMutationReceipt(
                assignedUpdate,
                updateBytes,
                WearDataLayerCodec.encodeTaskMutationReceipt(
                    WearTaskMutationReceipt(
                        operation = assignedUpdate.operation,
                        taskId = assignedUpdate.taskId,
                        taskUid = assignedUpdate.taskUid,
                        collectionId = assignedUpdate.collectionId,
                        mutationSeqId = assignedUpdate.mutationSeqId,
                        committedCollectionId = "dmfs:2",
                    ),
                ).toByteArray(Charsets.UTF_8),
            ),
        ).isNull()

        val assignedDelete = assignedUpdate.copy(operation = MutationOperation.DELETE.name, task = null)
        val deleteBytes = WearDataLayerCodec.encodeTaskMutation(assignedDelete).toByteArray(Charsets.UTF_8)
        assertThat(PlayServicesWearDataLayerClient.parseVerifiedMutationReceipt(assignedDelete, deleteBytes, deleteBytes))
            .isNotNull()
    }

    @Test
    fun verifiedDeleteReceipt_preservesConflictAndRejectsReceiptForDifferentMutation() {
        val request = WearTaskMutationPayload(
            operation = MutationOperation.DELETE.name,
            taskId = "watch-task",
            taskUid = "shared-uid",
            collectionId = "dmfs:1",
            expectedEtag = "outdated",
            createdAtEpochMs = 100L,
            mutationSeqId = 7L,
        )
        val requestBytes = WearDataLayerCodec.encodeTaskMutation(request).toByteArray(Charsets.UTF_8)
        val conflict = WearTaskMutationReceipt(
            operation = request.operation,
            taskId = request.taskId,
            taskUid = request.taskUid,
            collectionId = request.collectionId,
            mutationSeqId = request.mutationSeqId,
            conflict = true,
            conflictReason = "Task changed on companion",
        )

        fun parse(receipt: WearTaskMutationReceipt): WearTaskMutationReceipt? {
            val bytes = WearDataLayerCodec.encodeTaskMutationReceipt(receipt).toByteArray(Charsets.UTF_8)
            return PlayServicesWearDataLayerClient.parseVerifiedMutationReceipt(request, requestBytes, bytes)
        }

        assertThat(parse(conflict)).isEqualTo(conflict)
        assertThat(parse(conflict.copy(mutationSeqId = 8L))).isNull()
        assertThat(parse(conflict.copy(taskId = "other-task"))).isNull()
    }

    @Test
    fun companionRelaySync_unassignedCreateWithDuplicateUidInMultipleLists_usesCommittedReceiptTarget() =
        runTest(testDispatcher) {
            val local = taskRepository.upsertLocalTask(
                TodoTask(id = "w-dup-receipt", uid = "u-dup-receipt", collectionId = "local", summary = "Shared task"),
            )
            val list1Task = TodoTask(
                id = "u-dup-receipt",
                uid = "u-dup-receipt",
                collectionId = "dmfs:1",
                summary = "Shared task",
                remoteHref = "content://org.dmfs.tasks/tasks/10",
                etag = "\"e-10\"",
                syncState = SyncState.SYNCED,
            )
            val list2Task = TodoTask(
                id = "u-dup-receipt",
                uid = "u-dup-receipt",
                collectionId = "dmfs:2",
                summary = "Shared task",
                remoteHref = "content://org.dmfs.tasks/tasks/99",
                etag = "\"e-99\"",
                syncState = SyncState.SYNCED,
            )
            val layer = object : WearDataLayerClient {
                private var echoedId: String? = null
                override suspend fun isWatchAppInstalled(): Boolean = true
                override suspend fun getConnectedNodes(): List<WearNodeInfo> =
                    listOf(WearNodeInfo("phone", "Phone", true))
                override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean = true
                override suspend fun readLatestTasksSnapshot(nodeId: String) = WearTasksSnapshotPayload(
                    tasks = listOf(list1Task, list2Task),
                    directories = listOf(
                        CalDavDirectory("dmfs:1", "First", setOf("VTODO"), supportsVTodo = true),
                        CalDavDirectory("dmfs:2", "Second", setOf("VTODO"), supportsVTodo = true),
                    ),
                    generatedAtEpochMs = 1L,
                    completeCollectionIds = setOf("dmfs:1", "dmfs:2"),
                    requestId = echoedId,
                    fullDavx5Inventory = true,
                )
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int {
                    echoedId = request.requestId
                    return 1
                }
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int = 1
                override suspend fun sendTaskMutationWithReceipt(
                    nodeId: String,
                    mutation: WearTaskMutationPayload,
                ): WearTaskMutationReceipt = WearTaskMutationReceipt(
                    operation = mutation.operation,
                    taskId = mutation.taskId,
                    taskUid = mutation.taskUid,
                    collectionId = mutation.collectionId,
                    mutationSeqId = mutation.mutationSeqId,
                    committedCollectionId = "dmfs:2",
                    committedRemoteHref = "content://org.dmfs.tasks/tasks/99",
                    committedEtag = "\"e-99\"",
                )
            }
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
            val coordinator = DefaultSyncCoordinator(
                taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = layer, ioDispatcher = testDispatcher,
            )

            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getPendingOperations()).isEmpty()
            val synced = taskRepository.getTask(local.id)!!
            assertThat(synced.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(synced.collectionId).isEqualTo("dmfs:2")
            assertThat(synced.remoteHref).isEqualTo("content://org.dmfs.tasks/tasks/99")
            assertThat(synced.etag).isEqualTo("\"e-99\"")
        }

    @Test
    fun companionRelaySync_unassignedCreateWithoutCommittedReceiptTarget_refusesAmbiguousMultiListMatch() =
        runTest(testDispatcher) {
            val local = taskRepository.upsertLocalTask(
                TodoTask(id = "w-dup-ambig", uid = "u-dup-ambig", collectionId = "local", summary = "Shared task"),
            )
            val list1Task = TodoTask(
                id = "u-dup-ambig",
                uid = "u-dup-ambig",
                collectionId = "dmfs:1",
                summary = "Shared task",
                remoteHref = "content://org.dmfs.tasks/tasks/10",
                etag = "\"e-10\"",
                syncState = SyncState.SYNCED,
            )
            val list2Task = TodoTask(
                id = "u-dup-ambig",
                uid = "u-dup-ambig",
                collectionId = "dmfs:2",
                summary = "Shared task",
                remoteHref = "content://org.dmfs.tasks/tasks/99",
                etag = "\"e-99\"",
                syncState = SyncState.SYNCED,
            )
            val layer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone", "Phone", true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = listOf(list1Task, list2Task),
                    directories = listOf(
                        CalDavDirectory("dmfs:1", "First", setOf("VTODO"), supportsVTodo = true),
                        CalDavDirectory("dmfs:2", "Second", setOf("VTODO"), supportsVTodo = true),
                    ),
                    generatedAtEpochMs = 1L,
                    completeCollectionIds = setOf("dmfs:1", "dmfs:2"),
                    fullDavx5Inventory = true,
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
            val coordinator = DefaultSyncCoordinator(
                taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = layer, ioDispatcher = testDispatcher,
            )

            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
            val remaining = taskRepository.getTask(local.id)!!
            assertThat(remaining.syncState).isEqualTo(SyncState.PENDING_CREATE)
            assertThat(remaining.collectionId).isEqualTo("local")
            assertThat(remaining.remoteHref).isNull()
            assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.CREATE)
        }

    @Test
    fun companionRelay_deleteConflict_keepLocalRebasesEtagAndCompletesDelete() = runTest(testDispatcher) {
        val remoteCollection = "https://dav.local/tasks/"
        val dir = CalDavDirectory(remoteCollection, "Tasks", setOf("VTODO"), supportsVTodo = true)
        val initial = TodoTask(
            id = "relay-del-rebase-1",
            uid = "uid-relay-del-rebase-1",
            collectionId = remoteCollection,
            summary = "Task to delete",
            remoteHref = "https://dav.local/tasks/1.ics",
            etag = "\"e1\"",
        )
        taskRepository.applyRemoteSyncResult(remoteCollection, listOf(initial))
        taskRepository.deleteLocalTask(initial.id)

        val companionTask = initial.copy(summary = "Renamed on phone", etag = "\"e2\"", syncState = SyncState.SYNCED)
        var currentCompanionTask: TodoTask? = companionTask
        val sentMutations = mutableListOf<WearTaskMutationPayload>()
        val layer = object : WearDataLayerClient {
            private var lastReqId: String? = null
            override suspend fun isWatchAppInstalled(): Boolean = true
            override suspend fun getConnectedNodes(): List<WearNodeInfo> =
                listOf(WearNodeInfo("phone", "Phone", true))
            override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
            override suspend fun readLatestSyncConfig(): SyncConfig? = null
            override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean = true
            override suspend fun readLatestTasksSnapshot(nodeId: String) = WearTasksSnapshotPayload(
                tasks = listOfNotNull(currentCompanionTask),
                directories = listOf(dir),
                generatedAtEpochMs = System.currentTimeMillis(),
                completeCollectionIds = setOf(remoteCollection),
                requestId = lastReqId,
            )
            override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int {
                lastReqId = request.requestId
                return 1
            }
            override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int = 1
            override suspend fun sendTaskMutationWithReceipt(
                nodeId: String,
                mutation: WearTaskMutationPayload,
            ): WearTaskMutationReceipt {
                sentMutations += mutation
                val existing = currentCompanionTask
                if (mutation.operation == MutationOperation.DELETE.name &&
                    existing != null &&
                    mutation.expectedEtag != existing.etag
                ) {
                    return WearTaskMutationReceipt(
                        operation = mutation.operation,
                        taskId = mutation.taskId,
                        taskUid = mutation.taskUid,
                        collectionId = mutation.collectionId,
                        mutationSeqId = mutation.mutationSeqId,
                        conflict = true,
                        conflictReason = "ETag mismatch",
                    )
                }
                currentCompanionTask = null
                return WearTaskMutationReceipt(
                    operation = mutation.operation,
                    taskId = mutation.taskId,
                    taskUid = mutation.taskUid,
                    collectionId = mutation.collectionId,
                    mutationSeqId = mutation.mutationSeqId,
                    committedCollectionId = remoteCollection,
                    committedRemoteHref = existing?.remoteHref,
                    committedEtag = existing?.etag,
                )
            }
        }
        settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
        val coordinator = DefaultSyncCoordinator(
            taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
            wearDataLayerClient = layer, ioDispatcher = testDispatcher,
        )

        val firstOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(firstOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
        assertThat(taskRepository.getTask(initial.id)?.syncState).isEqualTo(SyncState.CONFLICT)
        val firstSeqId = sentMutations.single().mutationSeqId
        assertThat(sentMutations.single().expectedEtag).isEqualTo("\"e1\"")

        val resolveOutcome = coordinator.resolveConflictKeepLocal(initial.id)
        assertThat(resolveOutcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(sentMutations).hasSize(2)
        assertThat(sentMutations[1].expectedEtag).isEqualTo("\"e2\"")
        assertThat(sentMutations[1].mutationSeqId).isNotEqualTo(firstSeqId)
        assertThat(taskRepository.getTask(initial.id)).isNull()
        assertThat(taskRepository.getPendingOperations()).isEmpty()
    }

    @Test
    fun companionRelay_deleteConflict_keepLocalPreservesStaleDeleteProtectionOnConcurrentEdit() =
        runTest(testDispatcher) {
            val remoteCollection = "https://dav.local/tasks/"
            val dir = CalDavDirectory(remoteCollection, "Tasks", setOf("VTODO"), supportsVTodo = true)
            val initial = TodoTask(
                id = "relay-del-race-1",
                uid = "uid-relay-del-race-1",
                collectionId = remoteCollection,
                summary = "Task to delete",
                etag = "\"e1\"",
            )
            taskRepository.applyRemoteSyncResult(remoteCollection, listOf(initial))
            taskRepository.deleteLocalTask(initial.id)

            var currentCompanionTask = initial.copy(summary = "Edit 2", etag = "\"e2\"", syncState = SyncState.SYNCED)
            var bumpAfterSnapshot = false
            val sentMutations = mutableListOf<WearTaskMutationPayload>()
            val layer = object : WearDataLayerClient {
                private var lastReqId: String? = null
                override suspend fun isWatchAppInstalled(): Boolean = true
                override suspend fun getConnectedNodes(): List<WearNodeInfo> =
                    listOf(WearNodeInfo("phone", "Phone", true))
                override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean = true
                override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload {
                    val snap = WearTasksSnapshotPayload(
                        tasks = listOf(currentCompanionTask),
                        directories = listOf(dir),
                        generatedAtEpochMs = System.currentTimeMillis(),
                        completeCollectionIds = setOf(remoteCollection),
                        requestId = lastReqId,
                    )
                    if (bumpAfterSnapshot) {
                        currentCompanionTask = currentCompanionTask.copy(summary = "Edit 3", etag = "\"e3\"")
                    }
                    return snap
                }
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int {
                    lastReqId = request.requestId
                    return 1
                }
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int = 1
                override suspend fun sendTaskMutationWithReceipt(
                    nodeId: String,
                    mutation: WearTaskMutationPayload,
                ): WearTaskMutationReceipt {
                    sentMutations += mutation
                    return WearTaskMutationReceipt(
                        operation = mutation.operation,
                        taskId = mutation.taskId,
                        taskUid = mutation.taskUid,
                        collectionId = mutation.collectionId,
                        mutationSeqId = mutation.mutationSeqId,
                        conflict = mutation.expectedEtag != currentCompanionTask.etag,
                        conflictReason = "ETag mismatch",
                    )
                }
            }
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
            val coordinator = DefaultSyncCoordinator(
                taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = layer, ioDispatcher = testDispatcher,
            )

            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            bumpAfterSnapshot = true
            val resolveOutcome = coordinator.resolveConflictKeepLocal(initial.id)
            assertThat(resolveOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(sentMutations.last().expectedEtag).isEqualTo("\"e2\"")
            assertThat(taskRepository.getTask(initial.id)?.syncState).isEqualTo(SyncState.CONFLICT)
        }

    @Test
    fun companionRelay_deleteConflict_keepLocalFinalizesWhenAlreadyRemoved_andAcceptServerAdoptsCompanion() =
        runTest(testDispatcher) {
            val remoteCollection = "https://dav.local/tasks/"
            val dir = CalDavDirectory(remoteCollection, "Tasks", setOf("VTODO"), supportsVTodo = true)
            val alreadyRemoved = TodoTask(
                id = "relay-del-gone-1",
                uid = "uid-relay-del-gone-1",
                collectionId = remoteCollection,
                summary = "Gone on phone",
                etag = "\"e1\"",
            )
            val acceptTarget = TodoTask(
                id = "relay-del-accept-1",
                uid = "uid-relay-del-accept-1",
                collectionId = remoteCollection,
                summary = "Original",
                etag = "\"e1\"",
            )
            taskRepository.applyRemoteSyncResult(remoteCollection, listOf(alreadyRemoved, acceptTarget))
            taskRepository.deleteLocalTask(alreadyRemoved.id)
            taskRepository.deleteLocalTask(acceptTarget.id)
            taskRepository.markMutationConflict(alreadyRemoved.id, "Conflict 1")
            taskRepository.markMutationConflict(acceptTarget.id, "Conflict 2")

            val updatedOnCompanion = acceptTarget.copy(
                summary = "Kept on phone",
                etag = "\"e2\"",
                syncState = SyncState.SYNCED,
            )
            val layer = FakeWearDataLayerClient(
                nodes = listOf(WearNodeInfo("phone", "Phone", true)),
                snapshot = WearTasksSnapshotPayload(
                    tasks = listOf(updatedOnCompanion),
                    directories = listOf(dir),
                    generatedAtEpochMs = System.currentTimeMillis(),
                    completeCollectionIds = setOf(remoteCollection),
                ),
            )
            settingsRepository.updateSyncConfig { it.copy(mode = SyncMode.COMPANION_RELAY) }
            val coordinator = DefaultSyncCoordinator(
                taskRepository, settingsRepository, CalDavClient(ioDispatcher = testDispatcher),
                wearDataLayerClient = layer, ioDispatcher = testDispatcher,
            )

            assertThat(coordinator.resolveConflictKeepLocal(alreadyRemoved.id)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getTask(alreadyRemoved.id)).isNull()

            assertThat(coordinator.resolveConflictAcceptServer(acceptTarget.id)).isInstanceOf(SyncOutcome.Success::class.java)
            val adopted = taskRepository.getTask(acceptTarget.id)!!
            assertThat(adopted.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(adopted.summary).isEqualTo("Kept on phone")
            assertThat(adopted.etag).isEqualTo("\"e2\"")
        }

    private class FakeWearDataLayerClient(
        var nodes: List<WearNodeInfo>,
        var snapshot: WearTasksSnapshotPayload?,
    ) : WearDataLayerClient {
        val sentRequests = mutableListOf<WearSyncRequestPayload>()
        val sentMutations = mutableListOf<WearTaskMutationPayload>()

        override suspend fun isWatchAppInstalled(): Boolean = true
        override suspend fun getConnectedNodes(): List<WearNodeInfo> = nodes
        override suspend fun pushSyncConfig(config: SyncConfig): Boolean = true
        override suspend fun readLatestSyncConfig(): SyncConfig? = null
        var reads = 0
        var respondAfterFirstRead = false
        var canClearTasks = true
        var configCleared = false
        override suspend fun clearTasksSnapshot() = canClearTasks
        override suspend fun clearSyncConfig(): Boolean {
            configCleared = true
            return true
        }
        var commit = true
        var respond = true
        override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean {
            this.snapshot = snapshot
            return true
        }
        override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? {
            reads++
            if (respondAfterFirstRead && reads > 1) {
                return WearTasksSnapshotPayload(
                    tasks = emptyList(), generatedAtEpochMs = 1L, requestId = sentRequests.single().requestId,
                    completeCollectionIds = setOf(sentMutations.single().collectionId),
                )
            }
            if (respondAfterFirstRead || !respond) return snapshot
            return snapshot?.copy(requestId = sentRequests.last().requestId)
        }
        override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int {
            sentRequests += request
            return nodes.size
        }
        override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int {
            sentMutations += mutation
            return if (commit) nodes.size else 0
        }
    }
}
