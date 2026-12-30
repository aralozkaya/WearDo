package org.aralozkaya.weardocompanion.feature

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.wearable.MessageEvent
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.DmfsAvailability
import org.aralozkaya.weardo.shared.sync.DmfsFetchResult
import org.aralozkaya.weardo.shared.sync.DmfsTaskList
import org.aralozkaya.weardo.shared.sync.DmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.DmfsUpsertResult
import org.aralozkaya.weardo.shared.sync.DmfsDeleteResult
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WearDataLayerCodec
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import org.aralozkaya.weardo.shared.sync.WearSyncRequestPayload
import org.aralozkaya.weardo.shared.sync.WearTaskMutationPayload
import org.aralozkaya.weardocompanion.feature.di.WearDoReminderRuntime
import org.aralozkaya.weardocompanion.feature.sync.CompanionWearableListenerService
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class CompanionDataLayerSyncTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fixedNow = Instant.parse("2026-12-03T10:00:00Z")
    private lateinit var context: Context
    private lateinit var container: TestWearDoAppContainer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        container = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            nowProvider = { fixedNow },
        )
    }

    @After
    fun tearDown() {
        WearDoReminderRuntime.containerProvider = null
        container.close()
    }

    @Test
    fun listenerService_processesCreateUpdateDeleteAndSyncRequestFifo_andPublishesSnapshot(): Unit = runBlocking {
        val dmfsTasks = ConcurrentHashMap<String, TodoTask>()
        val dmfsCollection = "dmfs://list/1"
        val inMemoryDmfs = object : DmfsTasksBridge {
            override suspend fun checkAvailability(): DmfsAvailability = DmfsAvailability.Available
            override suspend fun resolveTargetCollectionId(collectionId: String): String = dmfsCollection
            override suspend fun fetchAllTasks(): DmfsFetchResult = DmfsFetchResult(
                taskLists = listOf(
                    DmfsTaskList(
                        id = 1L,
                        accountName = "alice@example.com",
                        accountType = "bitfire.at.davdroid",
                        displayName = "DAVx5 Tasks",
                        syncEnabled = true,
                    ),
                ),
                tasksByCollectionId = mapOf(dmfsCollection to dmfsTasks.values.toList()),
            )

            override suspend fun upsertTask(task: TodoTask): String {
                val stored = task.copy(
                    collectionId = dmfsCollection,
                    syncState = SyncState.SYNCED,
                    remoteHref = "content://org.dmfs.tasks/tasks/${task.uid}",
                )
                dmfsTasks[task.uid] = stored
                return task.uid
            }

            override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult {
                val existing = dmfsTasks[task.uid]
                if (existing != null) {
                    return DmfsUpsertResult(rowId = task.uid, collectionId = dmfsCollection, created = false)
                }
                val rowId = upsertTask(task)
                return DmfsUpsertResult(rowId = rowId, collectionId = dmfsCollection, created = true)
            }

            override suspend fun updateTaskWithCollection(
                task: TodoTask,
                expectedRemoteHref: String?,
            ): DmfsUpsertResult {
                val current = dmfsTasks[task.uid]
                    ?: return DmfsUpsertResult(rowId = "", collectionId = dmfsCollection, replaced = true)
                if (expectedRemoteHref != null && current.remoteHref != expectedRemoteHref) {
                    return DmfsUpsertResult(rowId = task.uid, collectionId = dmfsCollection, replaced = true)
                }
                val rowId = upsertTask(task)
                return DmfsUpsertResult(rowId = rowId, collectionId = dmfsCollection)
            }

            override suspend fun deleteTaskResult(
                taskUid: String, collectionId: String, expectedRemoteHref: String?,
            ): DmfsDeleteResult {
                val current = dmfsTasks[taskUid] ?: return DmfsDeleteResult.ALREADY_ABSENT
                if (expectedRemoteHref != null && current.remoteHref != expectedRemoteHref) return DmfsDeleteResult.REPLACED
                return if (dmfsTasks.remove(taskUid, current)) DmfsDeleteResult.DELETED else DmfsDeleteResult.FAILED
            }

            override suspend fun deleteTask(taskUid: String, collectionId: String): Boolean {
                dmfsTasks.remove(taskUid)
                return true
            }
        }

        val customContainer = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            nowProvider = { fixedNow },
        )
        val dmfsCoordinator = DefaultSyncCoordinator(
            taskRepository = customContainer.taskRepository,
            settingsRepository = customContainer.settingsRepository,
            calDavClient = customContainer.calDavClient,
            dmfsTasksBridge = inMemoryDmfs,
            wearDataLayerClient = customContainer.wearDataLayerClient,
            workScheduler = customContainer.recordingWorkScheduler,
            ioDispatcher = Dispatchers.IO,
        )
        val phoneWithDmfsContainer = object : org.aralozkaya.weardocompanion.feature.di.WearDoAppContainer by customContainer {
            override val syncCoordinator = dmfsCoordinator
            override val dataLayerSyncHandler = org.aralozkaya.weardocompanion.feature.sync.CompanionDataLayerSyncHandler(
                taskRepository = customContainer.taskRepository,
                settingsRepository = customContainer.settingsRepository,
                syncCoordinator = dmfsCoordinator,
                reminderScheduler = customContainer.reminderScheduler,
                dmfsTasksBridge = inMemoryDmfs,
            )
        }

        try {
            phoneWithDmfsContainer.settingsRepository.updateSyncConfig {
                SyncConfig(mode = SyncMode.DAVX5_PROVIDER, relayFallbackEnabled = true)
            }
            WearDoReminderRuntime.containerProvider = { phoneWithDmfsContainer }
            val service = Robolectric.buildService(CompanionWearableListenerService::class.java).create().get()

            // 1. Watch creates a task and immediately sends sync_request
            val watchTask = TodoTask(
                id = "watch-local-id",
                uid = "uid-watch-1",
                collectionId = "local",
                summary = "Buy Bread",
                priority = 2,
                syncState = SyncState.PENDING_CREATE,
                updatedAt = fixedNow,
            )
            val createBytes = WearDataLayerCodec.encodeTaskMutation(
                WearTaskMutationPayload(
                    operation = MutationOperation.CREATE.name,
                    taskId = watchTask.id,
                    taskUid = watchTask.uid,
                    collectionId = watchTask.collectionId,
                    task = watchTask,
                    createdAtEpochMs = fixedNow.toEpochMilli(),
                    mutationSeqId = 1L,
                ),
            ).toByteArray(StandardCharsets.UTF_8)
            val createReceipt = service.onRequest("watch-1", WearDataLayerContract.PATH_TASK_MUTATION, createBytes)
            service.onMessageReceived(
                fakeMessageEvent(
                    path = WearDataLayerContract.PATH_SYNC_REQUEST,
                    data = WearDataLayerCodec.encodeSyncRequest(
                        WearSyncRequestPayload(
                            trigger = SyncTrigger.COMPANION_RELAY,
                            requestedAtEpochMs = fixedNow.toEpochMilli(),
                        ),
                    ).toByteArray(StandardCharsets.UTF_8),
                ),
            )
            customContainer.awaitIdleReceivers()

            val decodedCreateReceipt = WearDataLayerCodec.decodeTaskMutationReceipt(
                createReceipt.result.toString(StandardCharsets.UTF_8),
            )
            assertThat(decodedCreateReceipt.operation).isEqualTo(MutationOperation.CREATE.name)
            assertThat(decodedCreateReceipt.taskId).isEqualTo(watchTask.id)
            assertThat(decodedCreateReceipt.taskUid).isEqualTo(watchTask.uid)
            assertThat(decodedCreateReceipt.collectionId).isEqualTo("local")
            assertThat(decodedCreateReceipt.mutationSeqId).isEqualTo(1L)
            assertThat(decodedCreateReceipt.committedCollectionId).isEqualTo(dmfsCollection)
            assertThat(dmfsTasks.keys).containsExactly("uid-watch-1")
            assertThat(dmfsTasks["uid-watch-1"]?.summary).isEqualTo("Buy Bread")
            val snapAfterCreate = customContainer.fakeWearDataLayerClient.publishedSnapshots.lastOrNull()
            assertThat(snapAfterCreate).isNotNull()
            assertThat(snapAfterCreate!!.tasks.map { it.summary }).containsExactly("Buy Bread")

            // 2. Watch updates the task -> Phone updates DB & DAVx5
            val updatedWatchTask = watchTask.copy(
                collectionId = dmfsCollection,
                summary = "Buy Sourdough",
                status = TaskStatus.IN_PROCESS,
            )
            service.onMessageReceived(
                fakeMessageEvent(
                    path = WearDataLayerContract.PATH_TASK_MUTATION,
                    data = WearDataLayerCodec.encodeTaskMutation(
                        WearTaskMutationPayload(
                            operation = MutationOperation.UPDATE.name,
                            taskId = updatedWatchTask.id,
                            taskUid = updatedWatchTask.uid,
                            collectionId = updatedWatchTask.collectionId,
                            task = updatedWatchTask,
                            createdAtEpochMs = fixedNow.plusSeconds(10).toEpochMilli(),
                        ),
                    ).toByteArray(StandardCharsets.UTF_8),
                ),
            )
            service.onMessageReceived(
                fakeMessageEvent(
                    path = WearDataLayerContract.PATH_SYNC_REQUEST,
                    data = WearDataLayerCodec.encodeSyncRequest(
                        WearSyncRequestPayload(
                            trigger = SyncTrigger.COMPANION_RELAY,
                            requestedAtEpochMs = fixedNow.plusSeconds(11).toEpochMilli(),
                        ),
                    ).toByteArray(StandardCharsets.UTF_8),
                ),
            )
            customContainer.awaitIdleReceivers()

            assertThat(dmfsTasks["uid-watch-1"]?.summary).isEqualTo("Buy Sourdough")

            // 3. Watch deletes by UID even with a different Watch-side taskId -> Phone resolves by UID+collection and deletes
            val deleteBytes = WearDataLayerCodec.encodeTaskMutation(
                WearTaskMutationPayload(
                    operation = MutationOperation.DELETE.name,
                    taskId = "different-watch-row-id",
                    taskUid = "uid-watch-1",
                    collectionId = dmfsCollection,
                    createdAtEpochMs = fixedNow.plusSeconds(20).toEpochMilli(),
                ),
            ).toByteArray(StandardCharsets.UTF_8)
            val receipt = service.onRequest("watch-1", WearDataLayerContract.PATH_TASK_MUTATION, deleteBytes)
            customContainer.awaitIdleReceivers()
            val decodedDeleteReceipt = WearDataLayerCodec.decodeTaskMutationReceipt(
                receipt.result.toString(StandardCharsets.UTF_8),
            )
            assertThat(decodedDeleteReceipt.operation).isEqualTo(MutationOperation.DELETE.name)
            assertThat(decodedDeleteReceipt.taskId).isEqualTo("different-watch-row-id")
            assertThat(decodedDeleteReceipt.taskUid).isEqualTo("uid-watch-1")
            assertThat(decodedDeleteReceipt.collectionId).isEqualTo(dmfsCollection)
            assertThat(decodedDeleteReceipt.committedCollectionId).isEqualTo(dmfsCollection)
            assertThat(customContainer.taskRepository.getPendingOperations().single().operation)
                .isEqualTo(MutationOperation.DELETE)
            service.onMessageReceived(
                fakeMessageEvent(
                    path = WearDataLayerContract.PATH_SYNC_REQUEST,
                    data = WearDataLayerCodec.encodeSyncRequest(
                        WearSyncRequestPayload(
                            trigger = SyncTrigger.COMPANION_RELAY,
                            requestedAtEpochMs = fixedNow.plusSeconds(21).toEpochMilli(),
                        ),
                    ).toByteArray(StandardCharsets.UTF_8),
                ),
            )
            customContainer.awaitIdleReceivers()

            assertThat(dmfsTasks).isEmpty()
            val phoneRemaining = customContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(phoneRemaining).isEmpty()
            assertThat(customContainer.fakeWearDataLayerClient.publishedSnapshots.lastOrNull()?.tasks).isEmpty()

            // A complete relay response must represent the provider even when Room has a conflicting edit.
            val remote = watchTask.copy(collectionId = dmfsCollection, summary = "Provider", syncState = SyncState.SYNCED)
            dmfsTasks[remote.uid] = remote
            customContainer.taskRepository.applyRemoteSyncResult(dmfsCollection, listOf(remote))
            customContainer.taskRepository.upsertLocalTask(remote.copy(summary = "Uncommitted"))
            customContainer.taskRepository.markMutationConflict(remote.id, "conflict")
            dmfsCoordinator.syncRelayRequest(WearSyncRequestPayload(SyncTrigger.COMPANION_RELAY, 1L, requestId = "conflict"))
            val reply = customContainer.fakeWearDataLayerClient.publishedSnapshots.last()
            assertThat(reply.requestId).isEqualTo("conflict")
            assertThat(reply.fullDavx5Inventory).isTrue()
            assertThat(reply.completeCollectionIds).containsExactly(dmfsCollection)
            assertThat(reply.tasks.single().summary).isEqualTo("Provider")
            assertThat(customContainer.taskRepository.getTask(remote.id)?.summary).isEqualTo("Uncommitted")
        } finally {
            WearDoReminderRuntime.containerProvider = null
            customContainer.close()
        }
    }

    @Test
    fun handler_publishesLocalOnlySnapshotWhenRelayEnabled_andIgnoresMalformedPayloads(): Unit = runBlocking {
        container.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.LOCAL_ONLY, relayFallbackEnabled = true)
        }
        container.taskRepository.upsertLocalTask(
            TodoTask(id = "loc-1", uid = "uid-loc-1", collectionId = "local", summary = "Offline Phone Task"),
        )

        // Malformed inputs return gracefully without throwing
        assertThat(container.dataLayerSyncHandler.onTaskMutationReceived("{not-valid-json")).isFalse()
        assertThat(container.dataLayerSyncHandler.onSyncRequestReceived("not-json")).isNull()

        // Valid sync request in LOCAL_ONLY mode publishes snapshot when relayFallbackEnabled = true
        val outcome = container.dataLayerSyncHandler.onSyncRequestReceived(
            WearDataLayerCodec.encodeSyncRequest(
                WearSyncRequestPayload(
                    trigger = SyncTrigger.COMPANION_RELAY,
                    requestedAtEpochMs = fixedNow.toEpochMilli(),
                    requestId = "watch-request",
                ),
            ),
        )
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        val published = container.fakeWearDataLayerClient.publishedSnapshots.lastOrNull()
        assertThat(published).isNotNull()
        assertThat(published!!.requestId).isEqualTo("watch-request")
        assertThat(published.completeCollectionIds).containsExactly("local")
        assertThat(published.tasks.map { it.summary }).containsExactly("Offline Phone Task")
    }

    @Test
    fun onTaskMutationReceived_watchUpdateWithLocalCollectionId_updatesExistingRemoteTaskWithoutDuplication(): Unit =
        runBlocking {
            val remoteCol = "https://cloud.example.com/dav/tasks/"
            container.taskRepository.applyRemoteSyncResult(
                collectionId = remoteCol,
                remoteTasks = listOf(
                    TodoTask(
                        id = "u1",
                        uid = "u1",
                        collectionId = remoteCol,
                        summary = "Original on Phone",
                        etag = "\"e1\"",
                        remoteHref = "${remoteCol}u1.ics",
                        syncState = SyncState.SYNCED,
                        updatedAt = fixedNow,
                    ),
                ),
            )

            val watchEdit = TodoTask(
                id = "watch-local-id",
                uid = "u1",
                collectionId = "local",
                summary = "Edited on Watch",
                status = TaskStatus.IN_PROCESS,
                syncState = SyncState.PENDING_UPDATE,
                updatedAt = fixedNow.plusSeconds(30),
            )
            val handled = container.dataLayerSyncHandler.onTaskMutationReceived(
                WearDataLayerCodec.encodeTaskMutation(
                    WearTaskMutationPayload(
                        operation = MutationOperation.UPDATE.name,
                        taskId = watchEdit.id,
                        taskUid = watchEdit.uid,
                        collectionId = watchEdit.collectionId,
                        task = watchEdit,
                        createdAtEpochMs = fixedNow.plusSeconds(30).toEpochMilli(),
                    ),
                ),
            )
            assertThat(handled).isTrue()

            val allTasks = container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(allTasks).hasSize(1)
            val updated = allTasks.single()
            assertThat(updated.id).isEqualTo("u1")
            assertThat(updated.uid).isEqualTo("u1")
            assertThat(updated.collectionId).isEqualTo(remoteCol)
            assertThat(updated.summary).isEqualTo("Edited on Watch")
            assertThat(updated.status).isEqualTo(TaskStatus.IN_PROCESS)
            assertThat(updated.syncState).isEqualTo(SyncState.PENDING_UPDATE)
            assertThat(updated.etag).isEqualTo("\"e1\"")
            assertThat(updated.remoteHref).isEqualTo("${remoteCol}u1.ics")

            val outbox = container.taskRepository.getPendingOperations()
            assertThat(outbox).hasSize(1)
            assertThat(outbox.single().operation).isEqualTo(MutationOperation.UPDATE)
            assertThat(outbox.single().collectionId).isEqualTo(remoteCol)
            assertThat(outbox.single().expectedEtag).isEqualTo("\"e1\"")
        }

    @Test
    fun onTaskMutationReceived_deleteWithExplicitCollectionB_doesNotDeleteColATaskWithSameUid(): Unit =
        runBlocking {
            val colA = "https://cloud.example.com/dav/colA/"
            val colB = "https://cloud.example.com/dav/colB/"
            container.taskRepository.applyRemoteSyncResult(
                collectionId = colA,
                remoteTasks = listOf(
                    TodoTask(
                        id = "id-a",
                        uid = "shared-uid",
                        collectionId = colA,
                        summary = "Task in ColA",
                        etag = "\"ea\"",
                        remoteHref = "${colA}shared-uid.ics",
                        syncState = SyncState.SYNCED,
                        updatedAt = fixedNow,
                    ),
                ),
            )

            // Explicit colB DELETE (e.g. colB task already removed) must NOT cross-delete colA task with shared UID
            val handledExplicit = container.dataLayerSyncHandler.onTaskMutationReceived(
                WearDataLayerCodec.encodeTaskMutation(
                    WearTaskMutationPayload(
                        operation = MutationOperation.DELETE.name,
                        taskId = "id-b",
                        taskUid = "shared-uid",
                        collectionId = colB,
                        createdAtEpochMs = fixedNow.plusSeconds(10).toEpochMilli(),
                    ),
                ),
            )
            assertThat(handledExplicit).isTrue()

            val remainingAfterExplicit = container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(remainingAfterExplicit).hasSize(1)
            assertThat(remainingAfterExplicit.single().id).isEqualTo("id-a")
            assertThat(remainingAfterExplicit.single().collectionId).isEqualTo(colA)
            assertThat(remainingAfterExplicit.single().syncState).isEqualTo(SyncState.SYNCED)
            assertThat(container.taskRepository.getPendingOperations()).isEmpty()

            val cleanup = WearTaskMutationPayload(
                operation = MutationOperation.DELETE.name, taskId = "watch-local-id", taskUid = "shared-uid",
                collectionId = "local", createdAtEpochMs = fixedNow.toEpochMilli(), mutationSeqId = 42L,
            )
            assertThat(container.dataLayerSyncHandler.onTaskMutationReceived(
                WearDataLayerCodec.encodeTaskMutation(cleanup),
            )).isFalse()
            assertThat(container.taskRepository.getTask("id-a")?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(container.taskRepository.getPendingOperations()).isEmpty()

            // Legacy local-collection DELETE fallback still resolves matching UID across remote collection
            val handledLocal = container.dataLayerSyncHandler.onTaskMutationReceived(
                WearDataLayerCodec.encodeTaskMutation(
                    WearTaskMutationPayload(
                        operation = MutationOperation.DELETE.name,
                        taskId = "watch-local-id",
                        taskUid = "shared-uid",
                        collectionId = "local",
                        createdAtEpochMs = fixedNow.plusSeconds(20).toEpochMilli(),
                    ),
                ),
            )
            assertThat(handledLocal).isTrue()
            assertThat(container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
            assertThat(container.taskRepository.getPendingOperations().map { it.operation })
                .containsExactly(MutationOperation.DELETE)
        }

    @Test
    fun onTaskMutationReceived_deleteWithExplicitColB_whenTaskIdCollidesWithColA_deletesColBOnly(): Unit =
        runBlocking {
            val colA = "https://cloud.example.com/dav/colA/"
            val colB = "https://cloud.example.com/dav/colB/"
            container.taskRepository.applyRemoteSyncResult(
                collectionId = colA,
                remoteTasks = listOf(
                    TodoTask(
                        id = "shared-uid",
                        uid = "shared-uid",
                        collectionId = colA,
                        summary = "ColA Task",
                        etag = "\"ea\"",
                        remoteHref = "${colA}shared-uid.ics",
                        syncState = SyncState.SYNCED,
                        updatedAt = fixedNow,
                    ),
                ),
            )
            container.taskRepository.applyRemoteSyncResult(
                collectionId = colB,
                remoteTasks = listOf(
                    TodoTask(
                        id = "shared-uid",
                        uid = "shared-uid",
                        collectionId = colB,
                        summary = "ColB Task",
                        etag = "\"eb\"",
                        remoteHref = "${colB}shared-uid.ics",
                        syncState = SyncState.SYNCED,
                        updatedAt = fixedNow,
                    ),
                ),
            )

            val seededTasks = container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            val colATask = seededTasks.single { it.collectionId == colA }
            val colBTask = seededTasks.single { it.collectionId == colB }
            assertThat(colATask.id).isEqualTo("shared-uid")
            assertThat(colBTask.id).isNotEqualTo("shared-uid")

            // Explicit colB DELETE with blank taskUid colliding by taskId must NOT delete colA
            val handledBlankUid = container.dataLayerSyncHandler.onTaskMutationReceived(
                WearDataLayerCodec.encodeTaskMutation(
                    WearTaskMutationPayload(
                        operation = MutationOperation.DELETE.name,
                        taskId = "shared-uid",
                        taskUid = "",
                        collectionId = colB,
                        createdAtEpochMs = fixedNow.plusSeconds(5).toEpochMilli(),
                    ),
                ),
            )
            assertThat(handledBlankUid).isTrue()
            assertThat(container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first())
                .hasSize(2)
            assertThat(container.taskRepository.getPendingOperations()).isEmpty()

            // Explicit colB DELETE with taskId == shared-uid (Watch's colB row id) must delete colB only
            val handled = container.dataLayerSyncHandler.onTaskMutationReceived(
                WearDataLayerCodec.encodeTaskMutation(
                    WearTaskMutationPayload(
                        operation = MutationOperation.DELETE.name,
                        taskId = "shared-uid",
                        taskUid = "shared-uid",
                        collectionId = colB,
                        createdAtEpochMs = fixedNow.plusSeconds(10).toEpochMilli(),
                    ),
                ),
            )
            assertThat(handled).isTrue()

            val remaining = container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(remaining).hasSize(1)
            assertThat(remaining.single().id).isEqualTo("shared-uid")
            assertThat(remaining.single().collectionId).isEqualTo(colA)
            assertThat(remaining.single().syncState).isEqualTo(SyncState.SYNCED)
            assertThat(container.taskRepository.getTask(colBTask.id)?.syncState).isEqualTo(SyncState.PENDING_DELETE)

            val outbox = container.taskRepository.getPendingOperations()
            assertThat(outbox).hasSize(1)
            assertThat(outbox.single().operation).isEqualTo(MutationOperation.DELETE)
            assertThat(outbox.single().taskId).isEqualTo(colBTask.id)
            assertThat(outbox.single().collectionId).isEqualTo(colB)
            assertThat(outbox.single().expectedEtag).isEqualTo("\"eb\"")
        }

    @Test
    fun onRequest_unassignedCreateInDavx5Mode_failsClosedWhenNoTargetListAvailable(): Unit = runBlocking {
        container.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.DAVX5_PROVIDER, relayFallbackEnabled = true)
        }
        WearDoReminderRuntime.containerProvider = { container }
        val service = Robolectric.buildService(CompanionWearableListenerService::class.java).create().get()
        val task = TodoTask(
            id = "watch-no-list",
            uid = "uid-no-list",
            collectionId = "local",
            summary = "Should fail closed",
            syncState = SyncState.PENDING_CREATE,
            updatedAt = fixedNow,
        )
        val createBytes = WearDataLayerCodec.encodeTaskMutation(
            WearTaskMutationPayload(
                operation = MutationOperation.CREATE.name,
                taskId = task.id,
                taskUid = task.uid,
                collectionId = "local",
                task = task,
                createdAtEpochMs = fixedNow.toEpochMilli(),
                mutationSeqId = 9L,
            ),
        ).toByteArray(StandardCharsets.UTF_8)

        val receipt = service.onRequest("watch-1", WearDataLayerContract.PATH_TASK_MUTATION, createBytes)
        container.awaitIdleReceivers()

        assertThat(receipt.result).isEmpty()
        assertThat(container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
    }

    @Test
    fun onRequest_unassignedCreateInLocalOnlyMode_returnsLocalCommittedCollectionReceipt(): Unit = runBlocking {
        container.settingsRepository.updateSyncConfig {
            SyncConfig(mode = SyncMode.LOCAL_ONLY, relayFallbackEnabled = true)
        }
        WearDoReminderRuntime.containerProvider = { container }
        val service = Robolectric.buildService(CompanionWearableListenerService::class.java).create().get()
        val task = TodoTask(
            id = "watch-local-only",
            uid = "uid-local-only",
            collectionId = "local",
            summary = "Offline watch task",
            syncState = SyncState.PENDING_CREATE,
            updatedAt = fixedNow,
        )
        val createBytes = WearDataLayerCodec.encodeTaskMutation(
            WearTaskMutationPayload(
                operation = MutationOperation.CREATE.name,
                taskId = task.id,
                taskUid = task.uid,
                collectionId = "local",
                task = task,
                createdAtEpochMs = fixedNow.toEpochMilli(),
                mutationSeqId = 10L,
            ),
        ).toByteArray(StandardCharsets.UTF_8)

        val receipt = service.onRequest("watch-1", WearDataLayerContract.PATH_TASK_MUTATION, createBytes)
        container.awaitIdleReceivers()

        val decoded = WearDataLayerCodec.decodeTaskMutationReceipt(receipt.result.toString(StandardCharsets.UTF_8))
        assertThat(decoded.operation).isEqualTo(MutationOperation.CREATE.name)
        assertThat(decoded.taskId).isEqualTo(task.id)
        assertThat(decoded.taskUid).isEqualTo(task.uid)
        assertThat(decoded.collectionId).isEqualTo("local")
        assertThat(decoded.mutationSeqId).isEqualTo(10L)
        assertThat(decoded.committedCollectionId).isEqualTo("local")
        assertThat(container.taskRepository.getTask(task.id)?.collectionId).isEqualTo("local")
    }

    @Test
    fun handler_prefersMatchingLocalRowOverRemoteSameUid_andRejectsAmbiguousUidMatch(): Unit = runBlocking {
        val remoteCol = "https://cloud.example.com/dav/tasks/"
        container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "local-row-1",
                uid = "dup-uid",
                collectionId = "local",
                summary = "Local Original",
                syncState = SyncState.PENDING_CREATE,
                updatedAt = fixedNow,
            ),
        )
        container.taskRepository.applyRemoteSyncResult(
            collectionId = remoteCol,
            remoteTasks = listOf(
                TodoTask(
                    id = "remote-row-1",
                    uid = "dup-uid",
                    collectionId = remoteCol,
                    summary = "Remote Original",
                    etag = "\"er1\"",
                    remoteHref = "${remoteCol}dup-uid.ics",
                    syncState = SyncState.SYNCED,
                    updatedAt = fixedNow,
                ),
            ),
        )

        val updateLocalPayload = WearTaskMutationPayload(
            operation = MutationOperation.UPDATE.name,
            taskId = "local-row-1",
            taskUid = "dup-uid",
            collectionId = "local",
            task = TodoTask(
                id = "local-row-1",
                uid = "dup-uid",
                collectionId = "local",
                summary = "Local Updated",
                syncState = SyncState.PENDING_UPDATE,
                updatedAt = fixedNow.plusSeconds(5),
            ),
            createdAtEpochMs = fixedNow.plusSeconds(5).toEpochMilli(),
        )
        assertThat(
            container.dataLayerSyncHandler.onTaskMutationReceived(
                WearDataLayerCodec.encodeTaskMutation(updateLocalPayload),
                peerId = "watch-a",
            ),
        ).isTrue()
        assertThat(container.taskRepository.getTask("local-row-1")?.summary).isEqualTo("Local Updated")
        assertThat(container.taskRepository.getTask("remote-row-1")?.summary).isEqualTo("Remote Original")

        // Unknown row ID with duplicate UID across local + remote must be rejected as ambiguous
        val ambiguousPayload = updateLocalPayload.copy(
            taskId = "unknown-watch-id",
            task = updateLocalPayload.task!!.copy(id = "unknown-watch-id", summary = "Ambiguous"),
        )
        assertThat(
            container.dataLayerSyncHandler.onTaskMutationReceived(
                WearDataLayerCodec.encodeTaskMutation(ambiguousPayload),
                peerId = "watch-a",
            ),
        ).isFalse()
        assertThat(container.taskRepository.getTask("local-row-1")?.summary).isEqualTo("Local Updated")
        assertThat(container.taskRepository.getTask("remote-row-1")?.summary).isEqualTo("Remote Original")
    }

    @Test
    fun handler_persistsIdempotentReceiptsPerPeer_andPreventsStaleRedeliveryOverwrite(): Unit = runBlocking {
        val handler1 = org.aralozkaya.weardocompanion.feature.sync.CompanionDataLayerSyncHandler(
            taskRepository = container.taskRepository,
            settingsRepository = container.settingsRepository,
            syncCoordinator = container.syncCoordinator,
            reminderScheduler = container.reminderScheduler,
            dmfsTasksBridge = container.dmfsTasksBridge,
        )
        val task = TodoTask(
            id = "idem-1",
            uid = "uid-idem-1",
            collectionId = "local",
            summary = "Initial Watch Create",
            updatedAt = fixedNow,
        )
        val createJson = WearDataLayerCodec.encodeTaskMutation(
            WearTaskMutationPayload(
                operation = MutationOperation.CREATE.name,
                taskId = task.id,
                taskUid = task.uid,
                collectionId = "local",
                task = task,
                createdAtEpochMs = fixedNow.toEpochMilli(),
                mutationSeqId = 77L,
            ),
        )
        val firstReceipt = handler1.onTaskMutationReceivedWithReceipt(createJson, peerId = "watch-1")
        assertThat(firstReceipt).isNotNull()

        // Phone user edits and deletes the task before watch retries CREATE seqId 77
        container.taskRepository.upsertLocalTask(task.copy(summary = "Phone Edit"))
        container.taskRepository.deleteLocalTask(task.id)
        assertThat(container.taskRepository.getTask(task.id)).isNull()

        // Fresh handler sharing the same Room DB returns transactional cached receipt without resurrecting
        val handler2 = org.aralozkaya.weardocompanion.feature.sync.CompanionDataLayerSyncHandler(
            taskRepository = container.taskRepository,
            settingsRepository = container.settingsRepository,
            syncCoordinator = container.syncCoordinator,
            reminderScheduler = container.reminderScheduler,
            dmfsTasksBridge = container.dmfsTasksBridge,
        )
        val retryReceipt = handler2.onTaskMutationReceivedWithReceipt(createJson, peerId = "watch-1")
        assertThat(retryReceipt).isEqualTo(firstReceipt)
        assertThat(container.taskRepository.getTask(task.id)).isNull()

        // Different peerId is isolated from watch-1's cached receipt
        val otherPeerReceipt = handler2.onTaskMutationReceivedWithReceipt(createJson, peerId = "watch-2")
        assertThat(otherPeerReceipt).isNotNull()
        assertThat(container.taskRepository.getTask(task.id)?.summary).isEqualTo("Initial Watch Create")
    }

    @Test
    fun handler_rejectsStaleDeleteWithMismatchedEtag_andAcceptsMatchingOrNullEtag(): Unit = runBlocking {
        val col = "https://cloud.example.com/dav/tasks/"
        container.taskRepository.applyRemoteSyncResult(
            collectionId = col,
            remoteTasks = listOf(
                TodoTask(
                    id = "etag-del-1",
                    uid = "uid-etag-del-1",
                    collectionId = col,
                    summary = "Server v2",
                    etag = "\"e2\"",
                    remoteHref = "${col}etag-del-1.ics",
                    syncState = SyncState.SYNCED,
                    updatedAt = fixedNow,
                ),
            ),
        )
        val staleDelete = WearDataLayerCodec.encodeTaskMutation(
            WearTaskMutationPayload(
                operation = MutationOperation.DELETE.name,
                taskId = "etag-del-1",
                taskUid = "uid-etag-del-1",
                collectionId = col,
                expectedEtag = "\"e1\"",
                createdAtEpochMs = fixedNow.toEpochMilli(),
                mutationSeqId = 55L,
            ),
        )
        val conflictReceipt = container.dataLayerSyncHandler.onTaskMutationReceivedWithReceipt(staleDelete, "watch-1")
        assertThat(conflictReceipt).isNotNull()
        assertThat(conflictReceipt!!.conflict).isTrue()
        assertThat(conflictReceipt.conflictReason).contains("ETag mismatch")
        assertThat(container.dataLayerSyncHandler.onTaskMutationReceived(staleDelete, "watch-1")).isFalse()
        assertThat(container.taskRepository.getTask("etag-del-1")?.syncState).isEqualTo(SyncState.SYNCED)
        assertThat(container.taskRepository.getPendingOperations()).isEmpty()

        val matchingDelete = WearDataLayerCodec.encodeTaskMutation(
            WearTaskMutationPayload(
                operation = MutationOperation.DELETE.name,
                taskId = "etag-del-1",
                taskUid = "uid-etag-del-1",
                collectionId = col,
                expectedEtag = "\"e2\"",
                createdAtEpochMs = fixedNow.toEpochMilli(),
                mutationSeqId = 56L,
            ),
        )
        val okReceipt = container.dataLayerSyncHandler.onTaskMutationReceivedWithReceipt(matchingDelete, "watch-1")
        assertThat(okReceipt).isNotNull()
        assertThat(okReceipt!!.conflict).isFalse()
        assertThat(container.taskRepository.getTask("etag-del-1")?.syncState).isEqualTo(SyncState.PENDING_DELETE)
    }

    @Test
    fun handler_sequencedLocalDeleteRequiresOwningRowEvenWithMatchingUid(): Unit = runBlocking {
        val providerTask = TodoTask(
            id = "provider-task",
            uid = "shared-uid",
            collectionId = "dmfs://list/1",
            summary = "Keep this provider task",
        )
        val repository = container.taskRepository
        repository.applyRemoteSyncResult(providerTask.collectionId, listOf(providerTask))
        val original = checkNotNull(repository.getTask(providerTask.id))
        val delete = WearTaskMutationPayload(
            operation = MutationOperation.DELETE.name,
            taskId = "watch-task",
            taskUid = providerTask.uid,
            collectionId = "local",
            createdAtEpochMs = fixedNow.toEpochMilli(),
            mutationSeqId = 1L,
        )

        val rejected = container.dataLayerSyncHandler.onTaskMutationReceivedWithReceipt(
            WearDataLayerCodec.encodeTaskMutation(delete),
            peerId = "watch-1",
        )
        assertThat(rejected).isNull()
        assertThat(repository.getTask(providerTask.id)).isEqualTo(original)
        assertThat(repository.getPendingOperations()).isEmpty()

        // A watch-owned row that moved to a provider list still has its original ID.
        val ownedTask = providerTask.copy(id = delete.taskId, collectionId = "dmfs://list/2")
        repository.applyRemoteSyncResult(ownedTask.collectionId, listOf(ownedTask))
        val accepted = checkNotNull(
            container.dataLayerSyncHandler.onTaskMutationReceivedWithReceipt(
                WearDataLayerCodec.encodeTaskMutation(delete),
                peerId = "watch-1",
            ),
        )
        assertThat(accepted.conflict).isFalse()
        assertThat(accepted.committedCollectionId).isEqualTo(ownedTask.collectionId)
        assertThat(repository.getTask(providerTask.id)).isEqualTo(original)
        val pending = repository.getPendingOperations().single()
        assertThat(pending.operation).isEqualTo(MutationOperation.DELETE)
        assertThat(pending.taskId).isEqualTo(ownedTask.id)
    }

    @Test
    fun relayCoordinator_staleDeleteConflict_marksConflictAndContinuesQueue(): Unit = runBlocking {
        val watchContainer = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            nowProvider = { fixedNow },
        )
        try {
            val col = "dmfs://list/1"
            watchContainer.settingsRepository.updateSyncConfig {
                SyncConfig(mode = SyncMode.COMPANION_RELAY, relayFallbackEnabled = true)
            }
            watchContainer.taskRepository.applyRemoteSyncResult(
                col,
                listOf(
                    TodoTask(
                        id = "stale-1",
                        uid = "uid-stale-1",
                        collectionId = col,
                        summary = "Stale on watch",
                        etag = "\"e1\"",
                        syncState = SyncState.SYNCED,
                        updatedAt = fixedNow,
                    ),
                ),
            )
            watchContainer.taskRepository.deleteLocalTask("stale-1")
            watchContainer.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "later-1",
                    uid = "uid-later-1",
                    collectionId = col,
                    summary = "Follow-up create",
                    syncState = SyncState.PENDING_CREATE,
                    updatedAt = fixedNow,
                ),
            )

            val sentOps = mutableListOf<String>()
            var lastReqId: String? = null
            val relayClient = object : org.aralozkaya.weardo.shared.sync.WearDataLayerClient {
                override suspend fun isWatchAppInstalled() = true
                override suspend fun getConnectedNodes() =
                    listOf(org.aralozkaya.weardo.shared.sync.WearNodeInfo("phone-1", "Phone", true))
                override suspend fun pushSyncConfig(config: SyncConfig) = true
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: org.aralozkaya.weardo.shared.sync.WearTasksSnapshotPayload) = true
                override suspend fun readLatestTasksSnapshot(nodeId: String) =
                    org.aralozkaya.weardo.shared.sync.WearTasksSnapshotPayload(
                        tasks = emptyList(),
                        generatedAtEpochMs = fixedNow.toEpochMilli(),
                        completeCollectionIds = setOf(col),
                        requestId = lastReqId,
                    )
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int {
                    lastReqId = request.requestId
                    return 1
                }
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload) = 1
                override suspend fun sendTaskMutationWithReceipt(
                    nodeId: String,
                    mutation: WearTaskMutationPayload,
                ): org.aralozkaya.weardo.shared.sync.WearTaskMutationReceipt {
                    sentOps += "${mutation.operation}:${mutation.taskId}"
                    return if (mutation.taskId == "stale-1") {
                        org.aralozkaya.weardo.shared.sync.WearTaskMutationReceipt(
                            operation = mutation.operation,
                            taskId = mutation.taskId,
                            taskUid = mutation.taskUid,
                            collectionId = mutation.collectionId,
                            mutationSeqId = mutation.mutationSeqId,
                            conflict = true,
                            conflictReason = "ETag mismatch",
                        )
                    } else {
                        org.aralozkaya.weardo.shared.sync.WearTaskMutationReceipt(
                            operation = mutation.operation,
                            taskId = mutation.taskId,
                            taskUid = mutation.taskUid,
                            collectionId = mutation.collectionId,
                            mutationSeqId = mutation.mutationSeqId,
                            committedCollectionId = col,
                        )
                    }
                }
            }
            val coordinator = DefaultSyncCoordinator(
                taskRepository = watchContainer.taskRepository,
                settingsRepository = watchContainer.settingsRepository,
                calDavClient = watchContainer.calDavClient,
                dmfsTasksBridge = watchContainer.dmfsTasksBridge,
                wearDataLayerClient = relayClient,
                workScheduler = watchContainer.recordingWorkScheduler,
                ioDispatcher = Dispatchers.IO,
            )
            val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(sentOps).containsExactly("DELETE:stale-1", "CREATE:later-1").inOrder()
            assertThat(watchContainer.taskRepository.getTask("stale-1")?.syncState).isEqualTo(SyncState.CONFLICT)
        } finally {
            watchContainer.close()
        }
    }

    @Test
    fun listenerService_onRequest_catchesRepositoryExceptionAndFailsTaskCleanly(): Unit = runBlocking {
        val throwingRepo = object : org.aralozkaya.weardo.shared.data.repository.TaskRepository by container.taskRepository {
            override suspend fun upsertLocalTask(task: TodoTask): TodoTask {
                throw IllegalStateException("Simulated repo failure")
            }

            override suspend fun upsertLocalTaskWithRelayReceipt(
                task: TodoTask,
                mutationKey: String?,
                buildReceiptJson: (TodoTask) -> String,
            ): Pair<TodoTask?, String?> {
                throw IllegalStateException("Simulated repo failure")
            }
        }
        val failingHandler = org.aralozkaya.weardocompanion.feature.sync.CompanionDataLayerSyncHandler(
            taskRepository = throwingRepo,
            settingsRepository = container.settingsRepository,
            syncCoordinator = container.syncCoordinator,
            reminderScheduler = container.reminderScheduler,
            dmfsTasksBridge = container.dmfsTasksBridge,
        )
        val failingContainer = object : org.aralozkaya.weardocompanion.feature.di.WearDoAppContainer by container {
            override val dataLayerSyncHandler = failingHandler
        }
        WearDoReminderRuntime.containerProvider = { failingContainer }
        val service = Robolectric.buildService(CompanionWearableListenerService::class.java).create().get()
        val payload = WearDataLayerCodec.encodeTaskMutation(
            WearTaskMutationPayload(
                operation = MutationOperation.CREATE.name,
                taskId = "boom-1",
                taskUid = "uid-boom-1",
                collectionId = "local",
                task = TodoTask(id = "boom-1", uid = "uid-boom-1", collectionId = "local", summary = "Boom"),
                createdAtEpochMs = fixedNow.toEpochMilli(),
                mutationSeqId = 123L,
            ),
        ).toByteArray(StandardCharsets.UTF_8)

        val rpcTask = service.onRequest("watch-1", WearDataLayerContract.PATH_TASK_MUTATION, payload)
        container.awaitIdleReceivers()

        assertThat(rpcTask.isComplete).isTrue()
        assertThat(rpcTask.isSuccessful).isFalse()
        assertThat(rpcTask.exception).hasMessageThat().contains("Simulated repo failure")
    }

    private fun fakeMessageEvent(path: String, data: ByteArray): MessageEvent = object : MessageEvent {
        override fun getRequestId(): Int = 1
        override fun getPath(): String = path
        override fun getData(): ByteArray = data
        override fun getSourceNodeId(): String = "watch-node-1"
    }
}
