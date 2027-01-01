package org.aralozkaya.weardo.shared.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.data.db.ProcessedRelayMutationEntity
import org.aralozkaya.weardo.shared.data.db.WearDoDatabase
import org.aralozkaya.weardo.shared.data.repository.ConditionalDeleteResult
import org.aralozkaya.weardo.shared.data.repository.ConditionalUpdateResult
import org.aralozkaya.weardo.shared.data.repository.RoomTaskRepository
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class WearDoDatabaseAndRepositoryTest {

    private lateinit var database: WearDoDatabase
    private lateinit var repository: RoomTaskRepository
    private val testDispatcher = UnconfinedTestDispatcher()
    private var now = Instant.parse("2026-12-03T10:00:00Z")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, WearDoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = RoomTaskRepository(
            database = database,
            ioDispatcher = testDispatcher,
            clockNow = { now },
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun relayUpsert_receiptBuilderFailureRollsBackTaskAndOutbox() = runTest(testDispatcher) {
        val task = relayTask()
        val failure = IllegalStateException("Receipt could not be built")

        val thrown = runCatching {
            repository.upsertLocalTaskWithRelayReceipt(task, "create-1") { throw failure }
        }.exceptionOrNull()

        assertThat(thrown).isInstanceOf(IllegalStateException::class.java)
        assertThat(thrown?.message).isEqualTo("Receipt could not be built")
        assertThat(repository.getTask(task.id)).isNull()
        assertThat(repository.getPendingOperations()).isEmpty()
        assertThat(repository.getProcessedRelayReceiptJson("create-1")).isNull()
    }

    @Test
    fun relayDelete_receiptBuilderFailureRestoresTaskAndExistingOutboxEntry() = runTest(testDispatcher) {
        val task = repository.upsertLocalTask(relayTask())
        val originalOutbox = repository.getPendingOperations().single()
        val failure = IllegalStateException("Receipt could not be built")

        val thrown = runCatching {
            repository.deleteLocalTaskIfEtagMatchesWithRelayReceipt(task.id, null, "delete-1") { throw failure }
        }.exceptionOrNull()

        assertThat(thrown).isInstanceOf(IllegalStateException::class.java)
        assertThat(thrown?.message).isEqualTo("Receipt could not be built")
        assertThat(repository.getTask(task.id)).isEqualTo(task)
        assertThat(repository.getPendingOperations()).containsExactly(originalOutbox)
        assertThat(repository.getProcessedRelayReceiptJson("delete-1")).isNull()
    }

    @Test
    fun relayDelete_mismatchDoesNotReserveKey_andSuccessfulReplayKeepsTombstoneUnchanged() =
        runTest(testDispatcher) {
            val remoteTask = relayTask().copy(etag = "\"current\"")
            repository.applyRemoteSyncResult(remoteTask.collectionId, listOf(remoteTask))
            val key = "delete-1"

            val rejected = repository.deleteLocalTaskIfEtagMatchesWithRelayReceipt(remoteTask.id, "stale", key) {
                error("A rejected delete must not build a success receipt")
            }

            assertThat(rejected).isEqualTo(ConditionalDeleteResult.ETAG_MISMATCH to null)
            assertThat(repository.getProcessedRelayReceiptJson(key)).isNull()
            assertThat(repository.getTask(remoteTask.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(repository.getPendingOperations()).isEmpty()

            val accepted = repository.deleteLocalTaskIfEtagMatchesWithRelayReceipt(remoteTask.id, "current", key) {
                assertThat(it?.id).isEqualTo(remoteTask.id)
                """{"deleted":true}"""
            }
            assertThat(accepted.first).isEqualTo(ConditionalDeleteResult.DELETED)
            assertThat(repository.getProcessedRelayReceiptJson(key)).isEqualTo(accepted.second)
            assertThat(repository.getTask(remoteTask.id)?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            val tombstone = repository.getPendingOperations().single()
            assertThat(tombstone.operation).isEqualTo(MutationOperation.DELETE)
            assertThat(tombstone.expectedEtag).isEqualTo(remoteTask.etag)

            now = now.plusSeconds(60)
            val replay = repository.deleteLocalTaskIfEtagMatchesWithRelayReceipt(remoteTask.id, "current", key) {
                error("A replay must return the stored receipt")
            }
            assertThat(replay).isEqualTo(accepted)
            assertThat(repository.getPendingOperations()).containsExactly(tombstone)
        }

    @Test
    fun relayDelete_missingTaskReplayDoesNotDeleteTaskCreatedInTheMeantime() = runTest(testDispatcher) {
        val task = relayTask()
        val key = "delete-before-create"
        val missing = repository.deleteLocalTaskIfEtagMatchesWithRelayReceipt(task.id, null, key) {
            assertThat(it).isNull()
            """{"alreadyAbsent":true}"""
        }
        assertThat(missing.first).isEqualTo(ConditionalDeleteResult.NOT_FOUND)
        assertThat(repository.getProcessedRelayReceiptJson(key)).isEqualTo(missing.second)
        assertThat(repository.getPendingOperations()).isEmpty()

        val created = repository.upsertLocalTask(task)
        val createMutation = repository.getPendingOperations().single()
        val replay = repository.deleteLocalTaskIfEtagMatchesWithRelayReceipt(task.id, null, key) {
            error("A replay must return the stored receipt")
        }

        assertThat(replay.second).isEqualTo(missing.second)
        assertThat(repository.getTask(task.id)).isEqualTo(created)
        assertThat(repository.getPendingOperations()).containsExactly(createMutation)
    }

    @Test
    fun relayReceiptCache_evictsOldestReceiptWhenCapacityIsExceeded() = runTest(testDispatcher) {
        val capacity = 500
        val receiptJson = """{"deleted":true}"""
        val oldest = now.minusSeconds(capacity.toLong())
        database.withTransaction {
            repeat(capacity) { index ->
                database.processedRelayMutationDao().upsert(
                    ProcessedRelayMutationEntity(
                        mutationKey = "key-$index",
                        receiptJson = receiptJson,
                        recordedAtEpochMs = oldest.plusSeconds(index.toLong()).toEpochMilli(),
                    ),
                )
            }
        }
        assertThat(repository.getProcessedRelayReceiptJson("key-0")).isEqualTo(receiptJson)

        repository.recordProcessedRelayReceiptJson("newest", receiptJson)

        assertThat(repository.getProcessedRelayReceiptJson("key-0")).isNull()
        assertThat(repository.getProcessedRelayReceiptJson("key-1")).isEqualTo(receiptJson)
        assertThat(repository.getProcessedRelayReceiptJson("newest")).isEqualTo(receiptJson)
    }

    @Test
    fun relayReceiptCache_backwardClockJumpDoesNotEvictNewestReceipt() = runTest(testDispatcher) {
        val capacity = 500
        val receiptJson = """{"deleted":true}"""
        val base = now.plusSeconds(1000L)
        database.withTransaction {
            repeat(capacity) { index ->
                database.processedRelayMutationDao().upsert(
                    ProcessedRelayMutationEntity(
                        mutationKey = "key-$index",
                        receiptJson = receiptJson,
                        recordedAtEpochMs = base.plusSeconds(index.toLong()).toEpochMilli(),
                    ),
                )
            }
        }
        now = now.minusSeconds(500L)

        repository.recordProcessedRelayReceiptJson("newest-backward", receiptJson)

        assertThat(repository.getProcessedRelayReceiptJson("key-0")).isNull()
        assertThat(repository.getProcessedRelayReceiptJson("key-1")).isEqualTo(receiptJson)
        assertThat(repository.getProcessedRelayReceiptJson("newest-backward")).isEqualTo(receiptJson)
    }

    @Test
    fun conditionalUpdate_acceptsBaselineWithSubMillisecondDueAndCoalescesPendingCreate() = runTest(testDispatcher) {
        val preciseDue = Instant.parse("2026-12-04T10:00:00.123456789Z")
        val persistedDue = Instant.parse("2026-12-04T10:00:00.123Z")
        val baseline = repository.upsertLocalTask(relayTask().copy(due = preciseDue))
        assertThat(repository.getTask(baseline.id)?.due).isEqualTo(persistedDue)

        val result = repository.updateLocalTaskIfUnchanged(baseline, baseline.copy(summary = "Edited on phone"))

        assertThat(result).isInstanceOf(ConditionalUpdateResult.Updated::class.java)
        assertThat(repository.getTask(baseline.id)?.summary).isEqualTo("Edited on phone")
        assertThat(repository.getTask(baseline.id)?.due).isEqualTo(persistedDue)
        val pending = repository.getPendingOperations().single()
        assertThat(pending.operation).isEqualTo(MutationOperation.CREATE)
        assertThat(pending.payload?.summary).isEqualTo("Edited on phone")
    }

    @Test
    fun conditionalUpdateAndCompleteIfOpen_doNotResurrectPendingDelete() = runTest(testDispatcher) {
        val remoteTask = relayTask().copy(etag = "\"current\"")
        repository.applyRemoteSyncResult(remoteTask.collectionId, listOf(remoteTask))
        val baseline = checkNotNull(repository.getTask(remoteTask.id))
        repository.deleteLocalTask(remoteTask.id)
        val tombstone = repository.getPendingOperations().single()
        assertThat(tombstone.operation).isEqualTo(MutationOperation.DELETE)

        val update = repository.updateLocalTaskIfUnchanged(baseline, baseline.copy(summary = "Stale editor"))
        assertThat(update).isEqualTo(ConditionalUpdateResult.StaleOrDeleted)
        assertThat(repository.completeIfOpen(remoteTask.id)).isNull()
        assertThat(repository.getTask(remoteTask.id)?.syncState).isEqualTo(SyncState.PENDING_DELETE)
        assertThat(repository.getPendingOperations()).containsExactly(tombstone)
    }

    @Test
    fun conditionalUpdate_rejectsConcurrentReminderEditWithoutChangingOutbox() = runTest(testDispatcher) {
        val reminder = TaskReminder(
            id = "reminder-1",
            offsetMinutes = -15,
            relation = ReminderRelation.END,
            action = ReminderAction.DISPLAY,
        )
        val task = relayTask().copy(
            due = Instant.parse("2026-12-04T10:00:00Z"),
            reminders = listOf(reminder),
        )
        repository.upsertLocalTask(task)
        val baseline = checkNotNull(repository.getTask(task.id))
        val changedReminder = baseline.reminders.single().copy(offsetMinutes = -30)
        repository.upsertLocalTask(baseline.copy(reminders = listOf(changedReminder)))
        val newerMutation = repository.getPendingOperations().single()

        val result = repository.updateLocalTaskIfUnchanged(baseline, baseline.copy(summary = "Stale edit"))

        assertThat(result).isEqualTo(ConditionalUpdateResult.StaleOrDeleted)
        val current = checkNotNull(repository.getTask(task.id))
        assertThat(current.summary).isEqualTo(baseline.summary)
        assertThat(current.reminders).containsExactly(changedReminder)
        assertThat(repository.getPendingOperations()).containsExactly(newerMutation)
    }

    @Test
    fun conditionalUpdate_afterSyncMetadataRefresh_usesLatestEtagAndRemoteHref() = runTest(testDispatcher) {
        val task = relayTask().copy(
            etag = "\"v1\"",
            remoteHref = "https://cal.example.com/tasks/original.ics",
        )
        repository.applyRemoteSyncResult(task.collectionId, listOf(task))
        val baseline = checkNotNull(repository.getTask(task.id))
        val refreshed = task.copy(
            etag = "\"v2\"",
            remoteHref = "https://cal.example.com/tasks/renamed.ics",
        )
        repository.applyRemoteSyncResult(task.collectionId, listOf(refreshed))
        assertThat(repository.getTask(task.id)?.etag).isEqualTo(refreshed.etag)
        assertThat(repository.getTask(task.id)?.remoteHref).isEqualTo(refreshed.remoteHref)

        val result = repository.updateLocalTaskIfUnchanged(baseline, baseline.copy(summary = "Edited on phone"))

        assertThat(result).isInstanceOf(ConditionalUpdateResult.Updated::class.java)
        val current = checkNotNull(repository.getTask(task.id))
        assertThat(current.summary).isEqualTo("Edited on phone")
        assertThat(current.etag).isEqualTo(refreshed.etag)
        assertThat(current.remoteHref).isEqualTo(refreshed.remoteHref)
        val pending = repository.getPendingOperations().single()
        assertThat(pending.operation).isEqualTo(MutationOperation.UPDATE)
        assertThat(pending.expectedEtag).isEqualTo(refreshed.etag)
        assertThat(pending.remoteHref).isEqualTo(refreshed.remoteHref)
    }

    private fun relayTask() = TodoTask(
        id = "relay-task",
        uid = "relay-uid",
        collectionId = "https://cal.example.com/tasks/",
        summary = "Pack for the trip",
    )

    @Test
    fun offlineCrud_andCascadeReminders_andOutboxCoalescing() = runTest(testDispatcher) {
        val initial = TodoTask(
            id = "task-1",
            uid = "uid-1",
            collectionId = "https://cal.example.com/tasks/",
            summary = "Write M1 tests",
            description = "Cover all edge cases",
            status = TaskStatus.NEEDS_ACTION,
            priority = 2,
            dtStart = Instant.parse("2026-12-03T08:00:00Z"),
            due = Instant.parse("2026-12-03T18:00:00Z"),
            percentComplete = 25,
            categories = listOf("Work", "WearOS"),
            recurrenceRule = "FREQ=DAILY;COUNT=3",
            exDates = listOf(Instant.parse("2026-12-04T18:00:00Z")),
            rDates = listOf(Instant.parse("2026-12-06T18:00:00Z")),
            parentUid = "parent-uid",
            reminders = listOf(
                TaskReminder(
                    id = "rem-1",
                    offsetMinutes = -15,
                    relation = ReminderRelation.END,
                    action = ReminderAction.DISPLAY,
                    description = "Due soon",
                ),
            ),
            extraProperties = mapOf("X-WEARDO" to "1"),
        )

        val created = repository.upsertLocalTask(initial)
        assertThat(created.syncState).isEqualTo(SyncState.PENDING_CREATE)

        val observed = repository.observeTask("task-1").first()
        assertThat(observed).isNotNull()
        assertThat(observed!!.reminders).hasSize(1)
        assertThat(observed.categories).containsExactly("Work", "WearOS").inOrder()

        // Second local update while still PENDING_CREATE should coalesce into CREATE.
        now = now.plusSeconds(60)
        repository.toggleComplete("task-1")

        val pendingAfterUpdate = repository.getPendingOperations()
        assertThat(pendingAfterUpdate).hasSize(1)
        assertThat(pendingAfterUpdate.first().operation).isEqualTo(MutationOperation.CREATE)
        assertThat(pendingAfterUpdate.first().payload?.status).isEqualTo(TaskStatus.COMPLETED)

        // Deleting an unsynced PENDING_CREATE cancels both the task and outbox entry.
        repository.deleteLocalTask("task-1")
        assertThat(repository.getTask("task-1")).isNull()
        assertThat(repository.getPendingOperations()).isEmpty()
    }

    @Test
    fun syncedTask_deleteCreatesTombstone_andApplyRemoteProtectsPendingEdits() = runTest(testDispatcher) {
        val collectionUrl = "https://cal.example.com/tasks/"
        val remoteA = TodoTask(
            id = "uid-a",
            uid = "uid-a",
            collectionId = collectionUrl,
            summary = "Remote A",
            etag = "W/\"etag-a1\"",
            syncState = SyncState.SYNCED,
            updatedAt = now,
            remoteHref = "${collectionUrl}uid-a.ics",
        )
        val remoteB = TodoTask(
            id = "uid-b",
            uid = "uid-b",
            collectionId = collectionUrl,
            summary = "Remote B",
            etag = "\"etag-b1\"",
            syncState = SyncState.SYNCED,
            updatedAt = now,
            remoteHref = "${collectionUrl}uid-b.ics",
        )

        repository.applyRemoteSyncResult(collectionUrl, listOf(remoteA, remoteB))

        // Local edit on A -> PENDING_UPDATE; local delete on B -> PENDING_DELETE tombstone.
        repository.upsertLocalTask(remoteA.copy(summary = "Local Edit A"))
        repository.deleteLocalTask("uid-b")

        // Active tasks should show A (edited) and hide B (tombstoned).
        val active = repository.observeTasks(TaskFilter(collectionId = collectionUrl)).first()
        assertThat(active.map { it.uid }).containsExactly("uid-a")
        assertThat(active.first().summary).isEqualTo("Local Edit A")

        val ops = repository.getPendingOperations()
        assertThat(ops.map { it.operation }).containsExactly(
            MutationOperation.UPDATE,
            MutationOperation.DELETE,
        ).inOrder()
        assertThat(ops[1].expectedEtag).isEqualTo("\"etag-b1\"")

        // Remote sync pushes newer B and older A -> neither PENDING_UPDATE A nor PENDING_DELETE B may be clobbered!
        val serverNewA = remoteA.copy(summary = "Server Overwrite A", etag = "\"etag-a2\"")
        val serverNewB = remoteB.copy(summary = "Server B", etag = "\"etag-b2\"")
        val serverNewC = TodoTask(
            id = "uid-c",
            uid = "uid-c",
            collectionId = collectionUrl,
            summary = "Server C",
            etag = "\"etag-c1\"",
            updatedAt = now,
        )
        repository.applyRemoteSyncResult(collectionUrl, listOf(serverNewA, serverNewB, serverNewC))

        val afterSync = repository.observeTasks(TaskFilter(collectionId = collectionUrl)).first()
        assertThat(afterSync.map { it.uid }).containsExactly("uid-a", "uid-c")
        assertThat(afterSync.first { it.uid == "uid-a" }.summary).isEqualTo("Local Edit A")

        // Conflict marks CONFLICT while preserving local edits.
        repository.markMutationConflict("uid-a", "HTTP 412 Precondition Failed")
        val conflicted = repository.getTask("uid-a")
        assertThat(conflicted?.syncState).isEqualTo(SyncState.CONFLICT)
        assertThat(conflicted?.summary).isEqualTo("Local Edit A")

        // Completing deletion sync removes tombstone and outbox entry.
        repository.markMutationSynced("uid-b", newEtag = null)
        assertThat(repository.getTask("uid-b")).isNull()
    }

    @Test
    fun observeSubtasks_filtersByParentUid() = runTest(testDispatcher) {
        val parent = TodoTask(id = "p1", uid = "p1", collectionId = "c", summary = "Parent")
        val child = TodoTask(id = "c1", uid = "c1", collectionId = "c", summary = "Child", parentUid = "p1")
        repository.upsertLocalTask(parent)
        repository.upsertLocalTask(child)

        val subtasks = repository.observeSubtasks("p1").first()
        assertThat(subtasks.map { it.uid }).containsExactly("c1")
    }

    @Test
    fun sameUidAcrossTwoCollections_coexistsIndependentlyOnSyncImportAndUpsert() = runTest(testDispatcher) {
        val workCol = "https://cal.example.com/work/"
        val personalCol = "https://cal.example.com/personal/"
        val archiveCol = "https://cal.example.com/archive/"

        val workTask = TodoTask(
            id = "shared-uid",
            uid = "shared-uid",
            collectionId = workCol,
            summary = "Work task",
            etag = "\"etag-work\"",
            reminders = listOf(
                TaskReminder(
                    id = "shared-uid-alarm-0",
                    offsetMinutes = -10,
                    relation = ReminderRelation.END,
                    action = ReminderAction.DISPLAY,
                    description = "Work alarm",
                ),
            ),
            updatedAt = now,
        )
        val personalTask = TodoTask(
            id = "shared-uid",
            uid = "shared-uid",
            collectionId = personalCol,
            summary = "Personal task",
            etag = "\"etag-personal\"",
            reminders = listOf(
                TaskReminder(
                    id = "shared-uid-alarm-0",
                    offsetMinutes = -30,
                    relation = ReminderRelation.START,
                    action = ReminderAction.AUDIO,
                    description = "Personal alarm",
                ),
            ),
            updatedAt = now,
        )

        repository.applyRemoteSyncResult(workCol, listOf(workTask))
        repository.applyRemoteSyncResult(personalCol, listOf(personalTask))

        val workObserved = repository.observeTasks(TaskFilter(collectionId = workCol)).first()
        val personalObserved = repository.observeTasks(TaskFilter(collectionId = personalCol)).first()
        assertThat(workObserved).hasSize(1)
        assertThat(personalObserved).hasSize(1)
        assertThat(workObserved.single().summary).isEqualTo("Work task")
        assertThat(workObserved.single().reminders.single().description).isEqualTo("Work alarm")
        assertThat(personalObserved.single().summary).isEqualTo("Personal task")
        assertThat(personalObserved.single().reminders.single().description).isEqualTo("Personal alarm")
        assertThat(workObserved.single().id).isNotEqualTo(personalObserved.single().id)

        // Import same UID/id into a third collection -> creates independent row without touching work/personal.
        val archiveImport = TodoTask(
            id = "shared-uid",
            uid = "shared-uid",
            collectionId = archiveCol,
            summary = "Archive import",
            updatedAt = now,
        )
        repository.importTasks(listOf(archiveImport), archiveCol)
        assertThat(repository.observeTasks(TaskFilter(collectionId = archiveCol)).first().single().summary)
            .isEqualTo("Archive import")
        assertThat(repository.observeTasks(TaskFilter(collectionId = workCol)).first().single().summary)
            .isEqualTo("Work task")
        assertThat(repository.observeTasks(TaskFilter(collectionId = personalCol)).first().single().summary)
            .isEqualTo("Personal task")

        // Local upsert with colliding id into personalCol updates personalCol in place without altering workCol.
        repository.upsertLocalTask(
            TodoTask(
                id = workObserved.single().id,
                uid = "shared-uid",
                collectionId = personalCol,
                summary = "Personal updated",
                updatedAt = now,
            ),
        )
        assertThat(repository.observeTasks(TaskFilter(collectionId = workCol)).first().single().summary)
            .isEqualTo("Work task")
        assertThat(repository.observeTasks(TaskFilter(collectionId = personalCol)).first().single().summary)
            .isEqualTo("Personal updated")
    }

    @Test
    fun deleteLocalTask_thenImportSameUidAndCollection_replacesDeleteMutationWithUpdate() = runTest(testDispatcher) {
        val collectionUrl = "https://cal.example.com/tasks/"
        val remote = TodoTask(
            id = "tomb-1",
            uid = "tomb-1",
            collectionId = collectionUrl,
            summary = "Original synced",
            etag = "\"etag-t1\"",
            syncState = SyncState.SYNCED,
            updatedAt = now,
            remoteHref = "${collectionUrl}tomb-1.ics",
        )
        repository.applyRemoteSyncResult(collectionUrl, listOf(remote))
        val syncedId = repository.observeTasks(TaskFilter(collectionId = collectionUrl)).first().single().id

        repository.deleteLocalTask(syncedId)
        val opsAfterDelete = repository.getPendingOperations()
        assertThat(opsAfterDelete).hasSize(1)
        assertThat(opsAfterDelete.single().operation).isEqualTo(MutationOperation.DELETE)

        now = now.plusSeconds(120)
        val reimported = TodoTask(
            id = "tomb-1",
            uid = "tomb-1",
            collectionId = collectionUrl,
            summary = "Re-imported summary",
            categories = listOf("Work, Inc", "Urgent"),
            updatedAt = now,
        )
        val count = repository.importTasks(listOf(reimported), collectionUrl)
        assertThat(count).isEqualTo(1)

        val opsAfterImport = repository.getPendingOperations()
        assertThat(opsAfterImport).hasSize(1)
        val mutation = opsAfterImport.single()
        assertThat(mutation.operation).isEqualTo(MutationOperation.UPDATE)
        assertThat(mutation.taskId).isEqualTo(syncedId)
        assertThat(mutation.taskUid).isEqualTo("tomb-1")
        assertThat(mutation.collectionId).isEqualTo(collectionUrl)
        assertThat(mutation.expectedEtag).isEqualTo("\"etag-t1\"")
        assertThat(mutation.remoteHref).isEqualTo("${collectionUrl}tomb-1.ics")

        val active = repository.observeTasks(TaskFilter(collectionId = collectionUrl)).first()
        assertThat(active).hasSize(1)
        assertThat(active.single().syncState).isEqualTo(SyncState.PENDING_UPDATE)
        assertThat(active.single().summary).isEqualTo("Re-imported summary")
        assertThat(active.single().categories).containsExactly("Work, Inc", "Urgent").inOrder()
        assertThat(active.single().etag).isEqualTo("\"etag-t1\"")
        assertThat(active.single().remoteHref).isEqualTo("${collectionUrl}tomb-1.ics")
    }

    @Test
    fun markMutationSynced_migratesLocalCollectionId_preservingRemindersWithoutDuplication() =
        runTest(testDispatcher) {
            val remoteCol = "https://cal.example.com/tasks/"
            val localTask = TodoTask(
                id = "off-1",
                uid = "uid-off-1",
                collectionId = "local",
                summary = "Offline task",
                reminders = listOf(
                    TaskReminder(
                        id = "off-rem-1",
                        offsetMinutes = -15,
                        relation = ReminderRelation.START,
                        action = ReminderAction.DISPLAY,
                    ),
                ),
                updatedAt = now,
            )
            repository.upsertLocalTask(localTask)

            repository.markMutationSynced(
                taskId = "off-1",
                newEtag = "\"etag-off-1\"",
                newRemoteHref = "${remoteCol}uid-off-1.ics",
                newCollectionId = remoteCol,
            )

            assertThat(repository.getPendingOperations()).isEmpty()

            repository.applyRemoteSyncResult(
                collectionId = remoteCol,
                remoteTasks = listOf(
                    localTask.copy(
                        id = "uid-off-1",
                        collectionId = remoteCol,
                        etag = "\"etag-off-1\"",
                        remoteHref = "${remoteCol}uid-off-1.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )

            val allTasks = repository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(allTasks).hasSize(1)
            val single = allTasks.single()
            assertThat(single.id).isEqualTo("off-1")
            assertThat(single.collectionId).isEqualTo(remoteCol)
            assertThat(single.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(single.reminders).hasSize(1)
            assertThat(single.reminders.single().id).isEqualTo("off-rem-1")
        }

    @Test
    fun markMutationSynced_withExpectedSeqId_preservesNewerLocalUpdateAndUpdatesEtagAndHref() =
        runTest(testDispatcher) {
            val colUrl = "https://cal.example.com/tasks/"
            repository.upsertLocalTask(
                TodoTask(
                    id = "race-edit-1",
                    uid = "uid-race-edit-1",
                    collectionId = "local",
                    summary = "Edit v1",
                    updatedAt = now,
                ),
            )
            val pushedCreateOp = repository.getPendingOperations().single()
            assertThat(pushedCreateOp.operation).isEqualTo(MutationOperation.CREATE)

            // Newer local edit arrives while CREATE PUT (Edit v1) is in-flight
            now = now.plusSeconds(10)
            repository.upsertLocalTask(
                repository.getTask("race-edit-1")!!.copy(summary = "Edit v2"),
            )

            // In-flight PUT (Edit v1) finishes and calls markMutationSynced with stale seqId
            repository.markMutationSynced(
                taskId = "race-edit-1",
                newEtag = "\"etag-v1\"",
                newRemoteHref = "${colUrl}uid-race-edit-1.ics",
                newCollectionId = colUrl,
                expectedMutationSeqId = pushedCreateOp.seqId,
                expectedOperation = pushedCreateOp.operation,
            )

            val afterAck = repository.getTask("race-edit-1")!!
            assertThat(afterAck.summary).isEqualTo("Edit v2")
            assertThat(afterAck.syncState).isEqualTo(SyncState.PENDING_UPDATE)
            assertThat(afterAck.etag).isEqualTo("\"etag-v1\"")
            assertThat(afterAck.remoteHref).isEqualTo("${colUrl}uid-race-edit-1.ics")
            assertThat(afterAck.collectionId).isEqualTo(colUrl)

            val remainingOp = repository.getPendingOperations().single()
            assertThat(remainingOp.operation).isEqualTo(MutationOperation.UPDATE)
            assertThat(remainingOp.expectedEtag).isEqualTo("\"etag-v1\"")
            assertThat(remainingOp.remoteHref).isEqualTo("${colUrl}uid-race-edit-1.ics")
            assertThat(remainingOp.payload?.summary).isEqualTo("Edit v2")

            // Remote REPORT returning Edit v1 must NOT overwrite local Edit v2
            repository.applyRemoteSyncResult(
                collectionId = colUrl,
                remoteTasks = listOf(
                    TodoTask(
                        id = "uid-race-edit-1",
                        uid = "uid-race-edit-1",
                        collectionId = colUrl,
                        summary = "Edit v1",
                        etag = "\"etag-v1\"",
                        remoteHref = "${colUrl}uid-race-edit-1.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )
            assertThat(repository.getTask("race-edit-1")?.summary).isEqualTo("Edit v2")

            // Next push marks remainingOp synced cleanly
            repository.markMutationSynced(
                taskId = "race-edit-1",
                newEtag = "\"etag-v2\"",
                newRemoteHref = "${colUrl}uid-race-edit-1.ics",
                newCollectionId = colUrl,
                expectedMutationSeqId = remainingOp.seqId,
                expectedOperation = remainingOp.operation,
            )
            assertThat(repository.getTask("race-edit-1")?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(repository.getPendingOperations()).isEmpty()
        }

    @Test
    fun markMutationSynced_withExpectedSeqId_preservesPendingDeleteTombstoneAndUpdatesEtagAndHref() =
        runTest(testDispatcher) {
            val colUrl = "https://cal.example.com/tasks/"
            repository.applyRemoteSyncResult(
                collectionId = colUrl,
                remoteTasks = listOf(
                    TodoTask(
                        id = "race-del-1",
                        uid = "uid-race-del-1",
                        collectionId = colUrl,
                        summary = "Synced",
                        etag = "\"etag-0\"",
                        remoteHref = "${colUrl}uid-race-del-1.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )
            repository.upsertLocalTask(repository.getTask("race-del-1")!!.copy(summary = "Local edit"))
            val pushedUpdateOp = repository.getPendingOperations().single()
            assertThat(pushedUpdateOp.operation).isEqualTo(MutationOperation.UPDATE)

            // User deletes task locally while UPDATE PUT is in-flight
            now = now.plusSeconds(10)
            repository.deleteLocalTask("race-del-1")

            // In-flight PUT finishes with new ETag -> must NOT delete tombstone or task
            repository.markMutationSynced(
                taskId = "race-del-1",
                newEtag = "\"etag-1\"",
                newRemoteHref = "${colUrl}uid-race-del-1.ics",
                newCollectionId = colUrl,
                expectedMutationSeqId = pushedUpdateOp.seqId,
                expectedOperation = pushedUpdateOp.operation,
            )

            val tombstoned = repository.getTask("race-del-1")!!
            assertThat(tombstoned.syncState).isEqualTo(SyncState.PENDING_DELETE)
            assertThat(tombstoned.etag).isEqualTo("\"etag-1\"")

            val deleteOp = repository.getPendingOperations().single()
            assertThat(deleteOp.operation).isEqualTo(MutationOperation.DELETE)
            assertThat(deleteOp.expectedEtag).isEqualTo("\"etag-1\"")
            assertThat(deleteOp.remoteHref).isEqualTo("${colUrl}uid-race-del-1.ics")

            // Matching DELETE seqId deletes task and tombstone cleanly
            repository.markMutationSynced(
                taskId = "race-del-1",
                newEtag = null,
                expectedMutationSeqId = deleteOp.seqId,
                expectedOperation = deleteOp.operation,
            )
            assertThat(repository.getTask("race-del-1")).isNull()
            assertThat(repository.getPendingOperations()).isEmpty()
        }

    @Test
    fun toggleComplete_onPendingDeleteTask_returnsNullWithoutResurrectingTombstone() =
        runTest(testDispatcher) {
            val colUrl = "https://cal.example.com/tasks/"
            repository.applyRemoteSyncResult(
                collectionId = colUrl,
                remoteTasks = listOf(
                    TodoTask(
                        id = "tomb-toggle-1",
                        uid = "uid-tomb-toggle-1",
                        collectionId = colUrl,
                        summary = "To Delete",
                        etag = "\"etag-1\"",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )
            repository.deleteLocalTask("tomb-toggle-1")
            assertThat(repository.getTask("tomb-toggle-1")?.syncState).isEqualTo(SyncState.PENDING_DELETE)

            val toggled = repository.toggleComplete("tomb-toggle-1")
            assertThat(toggled).isNull()
            assertThat(repository.getTask("tomb-toggle-1")?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            assertThat(repository.getPendingOperations().single().operation).isEqualTo(MutationOperation.DELETE)
        }

    @Test
    fun toggleComplete_20xConcurrentDoubleToggle_preservesInitialStatus() = runBlocking {
        repository.upsertLocalTask(
            TodoTask(
                id = "double-toggle-1",
                uid = "uid-double-toggle-1",
                collectionId = "local",
                summary = "Concurrent Toggle",
                status = TaskStatus.NEEDS_ACTION,
                updatedAt = now,
            ),
        )

        repeat(20) {
            val before = repository.getTask("double-toggle-1")!!.status
            val gate = CompletableDeferred<Unit>()
            val results = listOf(
                async(Dispatchers.Default) {
                    gate.await()
                    repository.toggleComplete("double-toggle-1")
                },
                async(Dispatchers.Default) {
                    gate.await()
                    repository.toggleComplete("double-toggle-1")
                },
            )
            gate.complete(Unit)
            results.awaitAll()
            val after = repository.getTask("double-toggle-1")!!.status
            assertThat(after).isEqualTo(before)
        }
    }

    @Test
    fun markMutationSynced_conflictDeleteCas_finalizesWhenMatching_andPreservesConcurrentReimportAsPendingCreate() =
        runTest(testDispatcher) {
            val colUrl = "https://cal.example.com/tasks/"
            repository.applyRemoteSyncResult(
                collectionId = colUrl,
                remoteTasks = listOf(
                    TodoTask(
                        id = "cas-del-1",
                        uid = "uid-cas-del-1",
                        collectionId = colUrl,
                        summary = "Synced v1",
                        etag = "\"etag-1\"",
                        remoteHref = "${colUrl}uid-cas-del-1.ics",
                        syncState = SyncState.SYNCED,
                    ),
                    TodoTask(
                        id = "cas-del-2",
                        uid = "uid-cas-del-2",
                        collectionId = colUrl,
                        summary = "Synced v2",
                        etag = "\"etag-1\"",
                        remoteHref = "${colUrl}uid-cas-del-2.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )

            // Both become CONFLICT with DELETE outbox entries (e.g. HTTP 412 on DELETE)
            repository.deleteLocalTask("cas-del-1")
            repository.markMutationConflict("cas-del-1", "HTTP 412")
            val delOp1 = repository.getPendingOperations().single { it.taskId == "cas-del-1" }

            repository.deleteLocalTask("cas-del-2")
            repository.markMutationConflict("cas-del-2", "HTTP 412")
            val delOp2 = repository.getPendingOperations().single { it.taskId == "cas-del-2" }

            // Case 1: Matching DELETE seqId/operation on CONFLICT task deletes task and outbox cleanly.
            repository.markMutationSynced(
                taskId = "cas-del-1",
                newEtag = null,
                expectedMutationSeqId = delOp1.seqId,
                expectedOperation = delOp1.operation,
            )
            assertThat(repository.getTask("cas-del-1")).isNull()
            assertThat(repository.getPendingOperations().none { it.taskId == "cas-del-1" }).isTrue()

            // Case 2: Concurrent importTasks recreates cas-del-2 while remote DELETE is in-flight.
            now = now.plusSeconds(30)
            repository.importTasks(
                tasks = listOf(
                    TodoTask(
                        id = "uid-cas-del-2",
                        uid = "uid-cas-del-2",
                        collectionId = colUrl,
                        summary = "Reimported while delete in-flight",
                        updatedAt = now,
                    ),
                ),
                collectionId = colUrl,
            )

            // Stale DELETE completion must NOT wipe out the reimported task; it must become PENDING_CREATE (etag = null).
            repository.markMutationSynced(
                taskId = "cas-del-2",
                newEtag = null,
                expectedMutationSeqId = delOp2.seqId,
                expectedOperation = delOp2.operation,
            )
            val preserved = repository.getTask("cas-del-2")
            assertThat(preserved).isNotNull()
            assertThat(preserved!!.summary).isEqualTo("Reimported while delete in-flight")
            assertThat(preserved.syncState).isEqualTo(SyncState.PENDING_CREATE)
            assertThat(preserved.etag).isNull()
            assertThat(preserved.remoteHref).isNull()

            val remainingOp = repository.getPendingOperations().single { it.taskId == "cas-del-2" }
            assertThat(remainingOp.operation).isEqualTo(MutationOperation.CREATE)
            assertThat(remainingOp.expectedEtag).isNull()
            assertThat(remainingOp.remoteHref).isNull()
        }

    @Test
    fun ensurePendingDeleteTombstone_insertsWhenAbsent_andIsNoOpIfConcurrentCreateOrImportExists() =
        runTest(testDispatcher) {
            val colUrl = "https://cal.example.com/tasks/"
            val ghostTask = TodoTask(
                id = "ghost-1",
                uid = "uid-ghost-1",
                collectionId = colUrl,
                summary = "Ghost task",
                etag = "\"etag-ghost\"",
                remoteHref = "${colUrl}uid-ghost-1.ics",
                updatedAt = now,
            )

            // 1. Absent -> inserts hidden PENDING_DELETE + DELETE outbox entry
            repository.ensurePendingDeleteTombstone(ghostTask)
            assertThat(repository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
            val tombstoned = repository.getTask("ghost-1")
            assertThat(tombstoned).isNotNull()
            assertThat(tombstoned!!.syncState).isEqualTo(SyncState.PENDING_DELETE)
            assertThat(tombstoned.etag).isEqualTo("\"etag-ghost\"")
            assertThat(tombstoned.remoteHref).isEqualTo("${colUrl}uid-ghost-1.ics")
            val deleteOp = repository.getPendingOperations().single()
            assertThat(deleteOp.operation).isEqualTo(MutationOperation.DELETE)
            assertThat(deleteOp.collectionId).isEqualTo(colUrl)
            assertThat(deleteOp.expectedEtag).isEqualTo("\"etag-ghost\"")
            assertThat(deleteOp.remoteHref).isEqualTo("${colUrl}uid-ghost-1.ics")

            // 2. Concurrent importTasks in same collection with different id -> ensurePendingDeleteTombstone is a no-op
            val imported = TodoTask(
                id = "reimported-diff-id",
                uid = "uid-reimported",
                collectionId = colUrl,
                summary = "Fresh import",
                updatedAt = now,
            )
            repository.importTasks(listOf(imported), colUrl)
            repository.ensurePendingDeleteTombstone(
                imported.copy(
                    id = "old-deleted-id",
                    etag = "\"etag-old\"",
                    remoteHref = "${colUrl}uid-reimported.ics",
                ),
            )
            val afterImport = repository.observeTasks(TaskFilter(includeCompleted = true)).first()
                .single { it.uid == "uid-reimported" }
            assertThat(afterImport.syncState).isEqualTo(SyncState.PENDING_CREATE)
            assertThat(afterImport.summary).isEqualTo("Fresh import")
            assertThat(repository.getTask("old-deleted-id")).isNull()
            assertThat(
                repository.getPendingOperations().single { it.taskUid == "uid-reimported" }.operation,
            ).isEqualTo(MutationOperation.CREATE)

            // 3. Concurrent upsertLocalTask with same id (in "local") -> ensurePendingDeleteTombstone is a no-op
            val recreated = repository.upsertLocalTask(
                TodoTask(
                    id = "recreated-same-id",
                    uid = "uid-recreated-same-id",
                    collectionId = "local",
                    summary = "Recreated locally",
                    updatedAt = now,
                ),
            )
            repository.ensurePendingDeleteTombstone(
                recreated.copy(
                    collectionId = colUrl,
                    etag = "\"etag-stale\"",
                    remoteHref = "${colUrl}uid-recreated-same-id.ics",
                ),
            )
            val kept = repository.getTask("recreated-same-id")!!
            assertThat(kept.syncState).isEqualTo(SyncState.PENDING_CREATE)
            assertThat(kept.summary).isEqualTo("Recreated locally")
            assertThat(
                repository.getPendingOperations().single { it.taskId == "recreated-same-id" }.operation,
            ).isEqualTo(MutationOperation.CREATE)
        }

    @Test
    fun applyRemoteSyncResult_protectsLocalPendingDeleteTombstone_whenCollectionTransitionsToRemote() =
        runTest(testDispatcher) {
            val remoteCol = "https://cal.example.com/tasks/"
            repository.ensurePendingDeleteTombstone(
                TodoTask(
                    id = "local-tomb-1",
                    uid = "uid-local-tomb-1",
                    collectionId = "local",
                    summary = "Deleted watch task",
                    updatedAt = now,
                ),
            )

            repository.applyRemoteSyncResult(
                collectionId = remoteCol,
                remoteTasks = listOf(
                    TodoTask(
                        id = "uid-local-tomb-1",
                        uid = "uid-local-tomb-1",
                        collectionId = remoteCol,
                        summary = "Deleted watch task",
                        etag = "\"etag-remote-1\"",
                        remoteHref = "${remoteCol}uid-local-tomb-1.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )

            // Must remain hidden and NOT resurrected under remoteCol
            assertThat(repository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
            val migratedTomb = repository.getTask("local-tomb-1")!!
            assertThat(migratedTomb.syncState).isEqualTo(SyncState.PENDING_DELETE)
            assertThat(migratedTomb.collectionId).isEqualTo("local")
            assertThat(migratedTomb.etag).isNull()
            val deleteOp = repository.getPendingOperations().single()
            assertThat(deleteOp.operation).isEqualTo(MutationOperation.DELETE)
            assertThat(deleteOp.collectionId).isEqualTo("local")
            assertThat(deleteOp.remoteHref).isNull()
            assertThat(deleteOp.expectedEtag).isNull()
        }

    @Test
    fun ensurePendingDeleteTombstone_migratesExistingLocalTombstoneInsteadOfInsertingDuplicate(): Unit =
        runTest(testDispatcher) {
            val colA = "https://cal.example.com/dav/colA/"
            repository.ensurePendingDeleteTombstone(
                TodoTask(
                    id = "id-local",
                    uid = "u1",
                    collectionId = "local",
                    summary = "Deleted locally",
                    etag = null,
                    remoteHref = null,
                    updatedAt = now,
                ),
            )

            now = now.plusSeconds(15)
            repository.ensurePendingDeleteTombstone(
                TodoTask(
                    id = "id-remote",
                    uid = "u1",
                    collectionId = colA,
                    summary = "Deleted remotely",
                    etag = "\"etag-strong\"",
                    remoteHref = "${colA}u1.ics",
                    updatedAt = now,
                ),
            )

            assertThat(repository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
            assertThat(repository.getTask("id-remote")).isNull()

            val migrated = repository.getTask("id-local")
            assertThat(migrated).isNotNull()
            assertThat(migrated!!.syncState).isEqualTo(SyncState.PENDING_DELETE)
            assertThat(migrated.collectionId).isEqualTo(colA)
            assertThat(migrated.etag).isEqualTo("\"etag-strong\"")
            assertThat(migrated.remoteHref).isEqualTo("${colA}u1.ics")

            val pending = repository.getPendingOperations()
            assertThat(pending).hasSize(1)
            val op = pending.single()
            assertThat(op.taskId).isEqualTo("id-local")
            assertThat(op.taskUid).isEqualTo("u1")
            assertThat(op.collectionId).isEqualTo(colA)
            assertThat(op.operation).isEqualTo(MutationOperation.DELETE)
            assertThat(op.expectedEtag).isEqualTo("\"etag-strong\"")
            assertThat(op.remoteHref).isEqualTo("${colA}u1.ics")
        }

    @Test
    fun observeTasks_distinctUntilChanged_andTargetedUidSummaryQueriesWorkWithoutFullScanEmissions() =
        runBlocking {
            val ioRepo = RoomTaskRepository(
                database = database,
                ioDispatcher = Dispatchers.IO,
                clockNow = { now },
            )
            ioRepo.upsertLocalTask(
                TodoTask(
                    id = "p-1",
                    uid = "parent-uid-1",
                    collectionId = "c1",
                    summary = "Parent Title",
                    updatedAt = now,
                ),
            )

            val c1Emissions = mutableListOf<List<TodoTask>>()
            val parentSummaryEmissions = mutableListOf<String?>()
            val c1Job = launch(Dispatchers.IO) {
                ioRepo.observeTasks(TaskFilter(collectionId = "c1")).collect {
                    synchronized(c1Emissions) { c1Emissions += it }
                }
            }
            val summaryJob = launch(Dispatchers.IO) {
                ioRepo.observeTaskSummaryByUid("parent-uid-1").collect {
                    synchronized(parentSummaryEmissions) { parentSummaryEmissions += it }
                }
            }
            try {
                withTimeout(5_000) {
                    while (synchronized(c1Emissions) { c1Emissions.size } < 1 ||
                        synchronized(parentSummaryEmissions) { parentSummaryEmissions.size } < 1
                    ) {
                        delay(10)
                    }
                }

                // Touch tasks table for another collection c2 -> c1 and parent-uid-1 summary must NOT re-emit
                ioRepo.upsertLocalTask(
                    TodoTask(
                        id = "other-1",
                        uid = "other-uid-1",
                        collectionId = "c2",
                        summary = "Other collection task",
                        updatedAt = now,
                    ),
                )
                delay(100)
                assertThat(synchronized(c1Emissions) { c1Emissions.size }).isEqualTo(1)
                assertThat(synchronized(parentSummaryEmissions) { parentSummaryEmissions.size }).isEqualTo(1)
                assertThat(ioRepo.getTaskSummaryByUid("parent-uid-1")).isEqualTo("Parent Title")
                assertThat(ioRepo.observeTaskByUid("parent-uid-1").first()?.summary).isEqualTo("Parent Title")

                // Update parent summary -> targeted summary flow emits updated summary
                now = now.plusSeconds(10)
                ioRepo.upsertLocalTask(
                    ioRepo.getTask("p-1")!!.copy(summary = "Updated Parent Title"),
                )
                withTimeout(5_000) {
                    while (synchronized(parentSummaryEmissions) { parentSummaryEmissions.lastOrNull() != "Updated Parent Title" }) {
                        delay(10)
                    }
                }
                assertThat(ioRepo.getTaskSummaryByUid("parent-uid-1")).isEqualTo("Updated Parent Title")

                // Delete parent -> targeted summary flow emits null
                ioRepo.deleteLocalTask("p-1")
                withTimeout(5_000) {
                    while (synchronized(parentSummaryEmissions) { parentSummaryEmissions.lastOrNull() != null }) {
                        delay(10)
                    }
                }
                assertThat(ioRepo.getTaskSummaryByUid("parent-uid-1")).isNull()
                assertThat(ioRepo.observeTaskByUid("parent-uid-1").first()).isNull()
            } finally {
                c1Job.cancel()
                summaryJob.cancel()
            }
        }

    @Test
    fun recurrenceIdOverride_coexistsWithMasterInSameCollection() = runTest(testDispatcher) {
        val col = "https://cal.example.com/tasks/"
        val master = TodoTask(
            id = "series-1",
            uid = "series-1",
            collectionId = col,
            summary = "Weekly standup",
            recurrenceRule = "FREQ=WEEKLY",
            updatedAt = now,
        )
        val override = TodoTask(
            id = "series-1#20261208T090000Z",
            uid = "series-1",
            recurrenceId = "20261208T090000Z",
            collectionId = col,
            summary = "Rescheduled standup",
            updatedAt = now,
        )
        repository.applyRemoteSyncResult(col, listOf(master, override))
        val tasks = repository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(tasks).hasSize(2)
        assertThat(tasks.map { it.summary }).containsExactly("Weekly standup", "Rescheduled standup")
    }

    @Test
    fun collectionMigration_doesNotDeleteDirtyCollidingTaskOrOutbox() = runTest(testDispatcher) {
        val colRemote = "https://cal.example.com/tasks/"
        val remoteDirty = repository.upsertLocalTask(
            TodoTask(
                id = "remote-dirty",
                uid = "uid-collide",
                collectionId = colRemote,
                summary = "Dirty remote edit",
                updatedAt = now,
            ),
        )
        val localTask = repository.upsertLocalTask(
            TodoTask(
                id = "local-migrating",
                uid = "uid-collide",
                collectionId = "local",
                summary = "Local edit",
                updatedAt = now,
            ),
        )

        repository.migrateLocalTaskToRemoteCollection(
            taskId = localTask.id,
            targetCollectionId = colRemote,
            remoteEtag = "\"etag-1\"",
            remoteHref = "${colRemote}uid-collide.ics",
        )

        // Dirty colliding task and its pending mutation MUST survive intact
        val preservedRemote = repository.getTask(remoteDirty.id)
        assertThat(preservedRemote).isNotNull()
        assertThat(preservedRemote!!.summary).isEqualTo("Dirty remote edit")
        assertThat(repository.getPendingOperations().any { it.taskId == remoteDirty.id }).isTrue()
        // Migrating task stays in "local" marked CONFLICT rather than clobbering target
        val localAfter = repository.getTask(localTask.id)!!
        assertThat(localAfter.collectionId).isEqualTo("local")
        assertThat(localAfter.syncState).isEqualTo(SyncState.CONFLICT)
    }

    @Test
    fun acceptServerConflictResolution_isAtomicAndRejectsConcurrentLocalEdits() = runTest(testDispatcher) {
        val col = "https://cal.example.com/tasks/"
        val created = repository.upsertLocalTask(
            TodoTask(
                id = "conflict-atomic",
                uid = "u-conflict-atomic",
                collectionId = col,
                summary = "Local version",
                updatedAt = now,
            ),
        )
        repository.markMutationConflict(created.id, "HTTP 412")
        val conflicted = repository.getTask(created.id)!!
        val expectedSeqIds = repository.getPendingOperations()
            .filter { it.taskId == created.id }
            .map { it.seqId }
            .toSet()

        // Concurrent edit arrives before resolution commits -> must return false and preserve edit
        now = now.plusSeconds(30)
        repository.upsertLocalTask(conflicted.copy(summary = "Newer user edit"))
        val rejected = repository.acceptServerConflictResolution(
            taskId = created.id,
            expectedUpdatedAt = conflicted.updatedAt,
            expectedMutationSeqIds = expectedSeqIds,
            collectionId = col,
            remoteTask = conflicted.copy(summary = "Stale server version", syncState = SyncState.SYNCED),
        )
        assertThat(rejected).isFalse()
        assertThat(repository.getTask(created.id)!!.summary).isEqualTo("Newer user edit")

        // When unchanged -> commits atomically
        repository.markMutationConflict(created.id, "HTTP 412 again")
        val conflicted2 = repository.getTask(created.id)!!
        val expectedSeqIds2 = repository.getPendingOperations()
            .filter { it.taskId == created.id }
            .map { it.seqId }
            .toSet()
        val accepted = repository.acceptServerConflictResolution(
            taskId = created.id,
            expectedUpdatedAt = conflicted2.updatedAt,
            expectedMutationSeqIds = expectedSeqIds2,
            collectionId = col,
            remoteTask = conflicted2.copy(summary = "Server wins", etag = "\"v2\"", syncState = SyncState.SYNCED),
        )
        assertThat(accepted).isTrue()
        val finalTask = repository.getTask(created.id)!!
        assertThat(finalTask.summary).isEqualTo("Server wins")
        assertThat(finalTask.syncState).isEqualTo(SyncState.SYNCED)
        assertThat(repository.getPendingOperations().filter { it.taskId == created.id }).isEmpty()
    }

    @Test
    fun acceptServerConflictResolution_rejectsCollisionWithDirtyDestinationTask_preservingBoth() =
        runTest(testDispatcher) {
            val colRemote = "https://cal.example.com/tasks/"
            val localConflict = repository.upsertLocalTask(
                TodoTask(
                    id = "task-a-local",
                    uid = "uid-shared",
                    collectionId = "local",
                    summary = "Task A local conflict",
                    updatedAt = now,
                ),
            )
            repository.markMutationConflict(localConflict.id, "Conflict")
            val expectedSeqIds = repository.getPendingOperations()
                .filter { it.taskId == localConflict.id }
                .map { it.seqId }
                .toSet()

            val dirtyDest = repository.upsertLocalTask(
                TodoTask(
                    id = "task-b-remote",
                    uid = "uid-shared",
                    collectionId = colRemote,
                    summary = "Task B dirty edit",
                    reminders = listOf(
                        TaskReminder(
                            id = "rem-b-1",
                            offsetMinutes = -10,
                            relation = ReminderRelation.START,
                            action = ReminderAction.DISPLAY,
                        ),
                    ),
                    updatedAt = now,
                ),
            )

            val accepted = repository.acceptServerConflictResolution(
                taskId = localConflict.id,
                expectedUpdatedAt = repository.getTask(localConflict.id)!!.updatedAt,
                expectedMutationSeqIds = expectedSeqIds,
                collectionId = colRemote,
                remoteTask = localConflict.copy(
                    collectionId = colRemote,
                    summary = "Server version",
                    etag = "\"v2\"",
                    syncState = SyncState.SYNCED,
                ),
            )
            assertThat(accepted).isFalse()

            // Task B, its reminders, and its outbox MUST be completely intact
            val preservedB = repository.getTask(dirtyDest.id)!!
            assertThat(preservedB.summary).isEqualTo("Task B dirty edit")
            assertThat(preservedB.reminders).hasSize(1)
            assertThat(repository.getPendingOperations().any { it.taskId == dirtyDest.id }).isTrue()
            // Task A retains its conflict and outbox
            val preservedA = repository.getTask(localConflict.id)!!
            assertThat(preservedA.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(repository.getPendingOperations().any { it.taskId == localConflict.id }).isTrue()
        }

    @Test
    fun deleteLocalTask_stagedCreateWithDirtyCollision_doesNotThrowAndRetainsCleanupDelete(): Unit =
        runTest(testDispatcher) {
            val colA = "https://cal.example.com/dav/colA/"
            val dirtyRemote = repository.upsertLocalTask(
                TodoTask(
                    id = "remote-dirty",
                    uid = "u-collide",
                    collectionId = colA,
                    summary = "Dirty remote task",
                    etag = "\"etag-dirty\"",
                    updatedAt = now,
                ),
            )
            val stagedLocal = repository.upsertLocalTask(
                TodoTask(
                    id = "local-staged",
                    uid = "u-collide",
                    collectionId = "local",
                    summary = "Staged local create",
                    updatedAt = now,
                ),
            )
            val createSeqId = repository.getPendingOperations()
                .single { it.taskId == stagedLocal.id }
                .seqId
            val stagedHref = "${colA}u-collide.ics"
            assertThat(repository.stageCalDavCreate(stagedLocal.id, createSeqId, colA, stagedHref)).isTrue()

            repository.deleteLocalTask(stagedLocal.id)

            val preservedRemote = repository.getTask(dirtyRemote.id)!!
            assertThat(preservedRemote.summary).isEqualTo("Dirty remote task")
            assertThat(preservedRemote.syncState).isEqualTo(SyncState.PENDING_CREATE)
            assertThat(repository.getTask(stagedLocal.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            val cleanup = repository.getPendingOperations().single { it.taskId == stagedLocal.id }
            assertThat(cleanup.operation).isEqualTo(MutationOperation.DELETE)
            assertThat(cleanup.collectionId).isEqualTo(colA)
            assertThat(cleanup.remoteHref).isEqualTo(stagedHref)
        }

    @Test
    fun deleteLocalTask_stagedCreateWithSyncedCollision_preservesSyncedTaskAndReminders(): Unit =
        runTest(testDispatcher) {
            val colA = "https://cal.example.com/dav/colA/"
            val existingHref = "${colA}existing.ics"
            val syncedRemote = TodoTask(
                id = "remote-synced",
                uid = "u-sync-collide",
                collectionId = colA,
                summary = "Synced remote task",
                etag = "\"etag-sync-1\"",
                remoteHref = existingHref,
                reminders = listOf(
                    TaskReminder(
                        id = "rem-sync-1",
                        offsetMinutes = -15,
                        relation = ReminderRelation.END,
                        action = ReminderAction.DISPLAY,
                    ),
                ),
                syncState = SyncState.SYNCED,
                updatedAt = now,
            )
            repository.applyRemoteSyncResult(colA, listOf(syncedRemote))

            val stagedLocal = repository.upsertLocalTask(
                TodoTask(
                    id = "local-staged-sync",
                    uid = "u-sync-collide",
                    collectionId = "local",
                    summary = "Staged local draft",
                    updatedAt = now,
                ),
            )
            val createSeqId = repository.getPendingOperations()
                .single { it.taskId == stagedLocal.id }
                .seqId
            val stagedHref = "${colA}u-sync-collide.ics"
            assertThat(repository.stagePendingCreate(stagedLocal.id, createSeqId, colA, stagedHref)).isTrue()

            repository.deleteLocalTask(stagedLocal.id)

            val preservedSynced = repository.getTask(syncedRemote.id)!!
            assertThat(preservedSynced.summary).isEqualTo("Synced remote task")
            assertThat(preservedSynced.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(preservedSynced.remoteHref).isEqualTo(existingHref)
            assertThat(preservedSynced.reminders).hasSize(1)

            val draftAfter = repository.getTask(stagedLocal.id)!!
            assertThat(draftAfter.collectionId).isEqualTo("local")
            assertThat(draftAfter.syncState).isEqualTo(SyncState.PENDING_DELETE)

            val cleanup = repository.getPendingOperations().single { it.taskId == stagedLocal.id }
            assertThat(cleanup.operation).isEqualTo(MutationOperation.DELETE)
            assertThat(cleanup.collectionId).isEqualTo(colA)
            assertThat(cleanup.remoteHref).isEqualTo(stagedHref)
            assertThat(cleanup.attemptedCreateHref).isEqualTo(stagedHref)
            assertThat(cleanup.payload?.summary).isEqualTo("Staged local draft")
        }

    @Test
    fun deleteLocalTask_repeatedDeletion_preservesExistingDeleteDestinationAndRecoveryMetadata(): Unit =
        runTest(testDispatcher) {
            val colId = "dmfs:1"
            val dirtyRemote = repository.upsertLocalTask(
                TodoTask(
                    id = "dmfs-dirty",
                    uid = "u-repeat-del",
                    collectionId = colId,
                    summary = "Dirty remote row",
                    updatedAt = now,
                ),
            )
            val draft = repository.upsertLocalTask(
                TodoTask(
                    id = "local-repeat-del",
                    uid = "u-repeat-del",
                    collectionId = "local",
                    summary = "Draft to cancel",
                    updatedAt = now,
                ),
            )
            val createSeqId = repository.getPendingOperations().single { it.taskId == draft.id }.seqId
            assertThat(repository.stagePendingCreate(draft.id, createSeqId, colId, attemptedHref = "")).isTrue()

            repository.deleteLocalTask(draft.id)
            assertThat(repository.getTask(draft.id)?.collectionId).isEqualTo("local")
            assertThat(repository.getTask(draft.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            // Repeated delete (e.g., Keep Local) must keep the staged DELETE destination and metadata intact.
            repository.deleteLocalTask(draft.id)

            val preservedDirty = repository.getTask(dirtyRemote.id)!!
            assertThat(preservedDirty.summary).isEqualTo("Dirty remote row")
            assertThat(preservedDirty.syncState).isEqualTo(SyncState.PENDING_CREATE)

            val cleanup = repository.getPendingOperations().single { it.taskId == draft.id }
            assertThat(cleanup.operation).isEqualTo(MutationOperation.DELETE)
            assertThat(cleanup.collectionId).isEqualTo(colId)
            assertThat(cleanup.attemptedCreateHref).isEqualTo("")
            assertThat(cleanup.payload?.summary).isEqualTo("Draft to cancel")
        }

    @Test
    fun applyRemoteSyncResult_boundLocalTombstone_suppressesOnlyTargetCollection(): Unit =
        runTest(testDispatcher) {
            val colA = "https://cal.example.com/dav/colA/"
            val colB = "https://cal.example.com/dav/colB/"
            val syncedA = TodoTask(
                id = "a-sync",
                uid = "u-scoped",
                collectionId = colA,
                summary = "Synced in A",
                etag = "\"e-a\"",
                remoteHref = "${colA}existing.ics",
                syncState = SyncState.SYNCED,
                updatedAt = now,
            )
            repository.applyRemoteSyncResult(colA, listOf(syncedA))

            val draft = repository.upsertLocalTask(
                TodoTask(
                    id = "local-bound-tomb",
                    uid = "u-scoped",
                    collectionId = "local",
                    summary = "Staged for A",
                    updatedAt = now,
                ),
            )
            val seq = repository.getPendingOperations().single { it.taskId == draft.id }.seqId
            assertThat(repository.stagePendingCreate(draft.id, seq, colA, "${colA}u-scoped.ics")).isTrue()
            repository.deleteLocalTask(draft.id)

            // Draft remains in "local" with DELETE bound to colA.
            assertThat(repository.getTask(draft.id)?.collectionId).isEqualTo("local")

            // Importing same UID into colB must NOT be suppressed by colA-bound local tombstone.
            val remoteB = TodoTask(
                id = "b-sync",
                uid = "u-scoped",
                collectionId = colB,
                summary = "Visible in B",
                etag = "\"e-b\"",
                remoteHref = "${colB}u-scoped.ics",
                syncState = SyncState.SYNCED,
            )
            repository.applyRemoteSyncResult(colB, listOf(remoteB))
            assertThat(repository.getTask("b-sync")?.summary).isEqualTo("Visible in B")

            // Unbound "local" tombstone still suppresses uncached remote tasks.
            repository.ensurePendingDeleteTombstone(
                TodoTask(id = "unbound-tomb", uid = "u-unbound", collectionId = "local", summary = "Unbound"),
            )
            repository.applyRemoteSyncResult(
                colB,
                listOf(
                    remoteB,
                    TodoTask(id = "b-suppressed", uid = "u-unbound", collectionId = colB, summary = "Suppressed"),
                ),
            )
            assertThat(repository.getTask("b-suppressed")).isNull()
        }

    @Test
    fun migrateCollectionUrl_movesTasksRemindersAndOutboxAndHandlesCollisions(): Unit =
        runTest(testDispatcher) {
            val oldCol = "https://cal.example.com/old/tasks/"
            val newCol = "https://cal.example.com/new/tasks/"
            val clean = TodoTask(
                id = "m-clean",
                uid = "u-clean",
                collectionId = oldCol,
                summary = "Clean task",
                etag = "\"e-c\"",
                remoteHref = "${oldCol}clean.ics",
                reminders = listOf(
                    TaskReminder(id = "rem-clean", offsetMinutes = -10, relation = ReminderRelation.END, action = ReminderAction.DISPLAY),
                ),
                syncState = SyncState.SYNCED,
                updatedAt = now,
            )
            val dupCleanNew = TodoTask(
                id = "m-dup-new",
                uid = "u-dup",
                collectionId = newCol,
                summary = "New clean dup",
                etag = "\"e-dn\"",
                remoteHref = "${newCol}dup.ics",
                syncState = SyncState.SYNCED,
                updatedAt = now,
            )
            val dupDirtyOld = TodoTask(
                id = "m-dup-old",
                uid = "u-dup",
                collectionId = oldCol,
                summary = "Old dirty edit",
                etag = "\"e-do\"",
                remoteHref = "${oldCol}dup.ics",
                syncState = SyncState.SYNCED,
                updatedAt = now,
            )
            val reusedUpdateOld = TodoTask(
                id = "m-reused-upd",
                uid = "u-reused-upd",
                collectionId = oldCol,
                summary = "Old update before reuse",
                etag = "\"e-same\"",
                remoteHref = "${oldCol}reused-upd.ics",
                syncState = SyncState.SYNCED,
                updatedAt = now,
            )
            val reusedDeleteOld = TodoTask(
                id = "m-reused-del",
                uid = "u-reused-del",
                collectionId = oldCol,
                summary = "Old delete before reuse",
                etag = "\"e-same-del\"",
                remoteHref = "${oldCol}reused-del.ics",
                syncState = SyncState.SYNCED,
                updatedAt = now,
            )
            val staged = TodoTask(
                id = "m-staged",
                uid = "u-staged",
                collectionId = "local",
                summary = "Staged create",
                updatedAt = now,
            )
            val stagedDel = TodoTask(
                id = "m-staged-del",
                uid = "u-staged-del",
                collectionId = "local",
                summary = "Cancelled staged create",
                updatedAt = now,
            )
            repository.applyRemoteSyncResult(oldCol, listOf(clean, dupDirtyOld, reusedUpdateOld, reusedDeleteOld))
            repository.applyRemoteSyncResult(newCol, listOf(dupCleanNew))
            repository.upsertLocalTask(dupDirtyOld.copy(summary = "Old dirty edit local"))
            repository.upsertLocalTask(reusedUpdateOld.copy(summary = "Local edit on reused slot"))
            repository.deleteLocalTask(reusedDeleteOld.id)
            repository.upsertLocalTask(staged)
            val stagedSeq = repository.getPendingOperations().single { it.taskId == staged.id }.seqId
            assertThat(repository.stagePendingCreate(staged.id, stagedSeq, oldCol, "${oldCol}staged.ics")).isTrue()
            repository.upsertLocalTask(stagedDel)
            val stagedDelSeq = repository.getPendingOperations().single { it.taskId == stagedDel.id }.seqId
            assertThat(repository.stagePendingCreate(stagedDel.id, stagedDelSeq, oldCol, "${oldCol}staged-del.ics")).isTrue()
            repository.deleteLocalTask(stagedDel.id)

            val verifiedMembers = listOf(
                dupDirtyOld.copy(
                    collectionId = newCol,
                    remoteHref = "${newCol}dup.ics",
                    etag = "\"e-do\"",
                ),
                TodoTask(
                    id = "srv-reused-upd",
                    uid = "u-replacement-upd",
                    collectionId = newCol,
                    summary = "Replacement task",
                    etag = "\"e-same\"",
                    remoteHref = "${newCol}reused-upd.ics",
                ),
                TodoTask(
                    id = "srv-reused-del",
                    uid = "u-replacement-del",
                    collectionId = newCol,
                    summary = "Replacement delete task",
                    etag = "\"e-same-del\"",
                    remoteHref = "${newCol}reused-del.ics",
                ),
                TodoTask(
                    id = "srv-existing-same-uid",
                    uid = "u-staged-del",
                    collectionId = newCol,
                    summary = "Existing task with same UID",
                    etag = "\"e-existing\"",
                    remoteHref = "${newCol}existing.ics",
                ),
            )
            repository.migrateCollectionUrl(
                oldCollectionId = oldCol,
                newCollectionId = newCol,
                rebaseHref = { href -> href?.replace(oldCol, newCol) },
                verifiedMembers = verifiedMembers,
            )

            val migratedClean = repository.getTask("m-clean")!!
            assertThat(migratedClean.collectionId).isEqualTo(newCol)
            assertThat(migratedClean.remoteHref).isEqualTo("${newCol}clean.ics")
            assertThat(migratedClean.reminders).hasSize(1)

            val migratedDirty = repository.getTask("m-dup-old")!!
            assertThat(migratedDirty.collectionId).isEqualTo(newCol)
            assertThat(migratedDirty.summary).isEqualTo("Old dirty edit local")
            assertThat(migratedDirty.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(migratedDirty.etag).isNull()
            assertThat(migratedDirty.remoteHref).isEqualTo("${newCol}dup.ics")
            assertThat(repository.getTask("m-dup-new")).isNull()

            val dirtyMut = repository.getPendingOperations().single { it.taskId == "m-dup-old" }
            assertThat(dirtyMut.collectionId).isEqualTo(newCol)
            assertThat(dirtyMut.remoteHref).isEqualTo("${newCol}dup.ics")
            assertThat(dirtyMut.expectedEtag).isNull()
            assertThat(dirtyMut.lastError).isNotNull()
            assertThat(dirtyMut.payload?.collectionId).isEqualTo(newCol)
            assertThat(dirtyMut.payload?.remoteHref).isEqualTo("${newCol}dup.ics")

            val reusedUpdTask = repository.getTask("m-reused-upd")!!
            assertThat(reusedUpdTask.collectionId).isEqualTo(newCol)
            assertThat(reusedUpdTask.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(reusedUpdTask.etag).isNull()
            assertThat(reusedUpdTask.remoteHref).isNull()
            val reusedUpdMut = repository.getPendingOperations().single { it.taskId == "m-reused-upd" }
            assertThat(reusedUpdMut.collectionId).isEqualTo(newCol)
            assertThat(reusedUpdMut.expectedEtag).isNull()
            assertThat(reusedUpdMut.remoteHref).isNull()

            val reusedDelTask = repository.getTask("m-reused-del")!!
            assertThat(reusedDelTask.collectionId).isEqualTo(newCol)
            assertThat(reusedDelTask.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(reusedDelTask.etag).isNull()
            assertThat(reusedDelTask.remoteHref).isEqualTo("${newCol}reused-del.ics")
            val reusedDelMut = repository.getPendingOperations().single { it.taskId == "m-reused-del" }
            assertThat(reusedDelMut.collectionId).isEqualTo(newCol)
            assertThat(reusedDelMut.expectedEtag).isNull()
            assertThat(reusedDelMut.remoteHref).isEqualTo("${newCol}reused-del.ics")

            val stagedDelTask = repository.getTask(stagedDel.id)!!
            assertThat(stagedDelTask.collectionId).isEqualTo(newCol)
            assertThat(stagedDelTask.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(stagedDelTask.etag).isNull()
            assertThat(stagedDelTask.remoteHref).isEqualTo("${newCol}staged-del.ics")
            val stagedDelMut = repository.getPendingOperations().single { it.taskId == stagedDel.id }
            assertThat(stagedDelMut.collectionId).isEqualTo(newCol)
            assertThat(stagedDelMut.expectedEtag).isNull()
            assertThat(stagedDelMut.remoteHref).isEqualTo("${newCol}staged-del.ics")
            assertThat(stagedDelMut.attemptedCreateHref).isEqualTo("${newCol}staged-del.ics")

            val stagedTask = repository.getTask(staged.id)!!
            assertThat(stagedTask.collectionId).isEqualTo("local")
            assertThat(stagedTask.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(stagedTask.etag).isNull()
            assertThat(stagedTask.remoteHref).isNull()
            val stagedMut = repository.getPendingOperations().single { it.taskId == staged.id }
            assertThat(stagedMut.collectionId).isEqualTo(newCol)
            assertThat(stagedMut.remoteHref).isNull()
            assertThat(stagedMut.expectedEtag).isNull()
            assertThat(stagedMut.attemptedCreateHref).isEqualTo("${newCol}staged.ics")
        }

    @Test
    fun markMutationSynced_whenDirtyDestinationCollides_preservesOutboxAndMarksConflict() =
        runTest(testDispatcher) {
            val oldCol = "https://cal.example.com/old/"
            val newCol = "https://cal.example.com/new/"
            repository.applyRemoteSyncResult(
                collectionId = oldCol,
                remoteTasks = listOf(
                    TodoTask(
                        id = "src-match",
                        uid = "uid-collide-1",
                        collectionId = oldCol,
                        summary = "Old v1",
                        etag = "\"e-old-1\"",
                        remoteHref = "${oldCol}c1.ics",
                        syncState = SyncState.SYNCED,
                    ),
                    TodoTask(
                        id = "src-stale",
                        uid = "uid-collide-2",
                        collectionId = oldCol,
                        summary = "Old v2",
                        etag = "\"e-old-2\"",
                        remoteHref = "${oldCol}c2.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )
            repository.upsertLocalTask(repository.getTask("src-match")!!.copy(summary = "Old v1 edited"))
            val matchOp = repository.getPendingOperations().single { it.taskId == "src-match" }
            repository.upsertLocalTask(repository.getTask("src-stale")!!.copy(summary = "Old v2 edit 1"))
            val staleSeq = repository.getPendingOperations().single { it.taskId == "src-stale" }.seqId
            repository.upsertLocalTask(repository.getTask("src-stale")!!.copy(summary = "Old v2 edit 2"))

            // Dirty colliding tasks in destination collection.
            repository.upsertLocalTask(
                TodoTask(
                    id = "dst-match",
                    uid = "uid-collide-1",
                    collectionId = newCol,
                    summary = "Dest dirty 1",
                    updatedAt = now,
                ),
            )
            repository.upsertLocalTask(
                TodoTask(
                    id = "dst-stale",
                    uid = "uid-collide-2",
                    collectionId = newCol,
                    summary = "Dest dirty 2",
                    updatedAt = now,
                ),
            )

            // Matching-seqId completion refused due to dirty collision -> outbox preserved, original metadata kept.
            repository.markMutationSynced(
                taskId = "src-match",
                newEtag = "\"e-new-1\"",
                newRemoteHref = "${newCol}c1.ics",
                newCollectionId = newCol,
                expectedMutationSeqId = matchOp.seqId,
                expectedOperation = matchOp.operation,
            )
            val srcMatch = repository.getTask("src-match")!!
            assertThat(srcMatch.collectionId).isEqualTo(oldCol)
            assertThat(srcMatch.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(srcMatch.etag).isEqualTo("\"e-old-1\"")
            assertThat(srcMatch.remoteHref).isEqualTo("${oldCol}c1.ics")
            val srcMatchOp = repository.getPendingOperations().single { it.taskId == "src-match" }
            assertThat(srcMatchOp.collectionId).isEqualTo(oldCol)
            assertThat(srcMatchOp.lastError).contains("conflicts")
            assertThat(repository.getTask("dst-match")?.summary).isEqualTo("Dest dirty 1")

            // Stale-seqId completion refused due to dirty collision -> outbox preserved and stays bound to oldCol.
            repository.markMutationSynced(
                taskId = "src-stale",
                newEtag = "\"e-new-2\"",
                newRemoteHref = "${newCol}c2.ics",
                newCollectionId = newCol,
                expectedMutationSeqId = staleSeq,
                expectedOperation = MutationOperation.UPDATE,
            )
            val srcStale = repository.getTask("src-stale")!!
            assertThat(srcStale.collectionId).isEqualTo(oldCol)
            assertThat(srcStale.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(srcStale.etag).isEqualTo("\"e-old-2\"")
            assertThat(srcStale.remoteHref).isEqualTo("${oldCol}c2.ics")
            val srcStaleOp = repository.getPendingOperations().single { it.taskId == "src-stale" }
            assertThat(srcStaleOp.collectionId).isEqualTo(oldCol)
            assertThat(srcStaleOp.lastError).contains("conflicts")
            assertThat(repository.getTask("dst-stale")?.summary).isEqualTo("Dest dirty 2")
        }

    @Test
    fun migrateCollectionUrls_swapCycleWithFeeders_movesEachSourceToItsOwnDestinationAtomically() =
        runTest(testDispatcher) {
            val colP = "https://cal.example.com/p/"
            val colQ = "https://cal.example.com/q/"
            val colR = "https://cal.example.com/r/"
            val colS = "https://cal.example.com/s/"

            val taskP = TodoTask(id = "t-p", uid = "u-p", collectionId = colP, summary = "From P", etag = "\"ep\"", remoteHref = "${colP}p.ics")
            val taskQ = TodoTask(id = "t-q", uid = "u-q", collectionId = colQ, summary = "From Q", etag = "\"eq\"", remoteHref = "${colQ}q.ics")
            val taskR = TodoTask(id = "t-r", uid = "u-r", collectionId = colR, summary = "From R", etag = "\"er\"", remoteHref = "${colR}r.ics")
            val taskS = TodoTask(id = "t-s", uid = "u-s", collectionId = colS, summary = "From S", etag = "\"es\"", remoteHref = "${colS}s.ics")
            val colPColliding = TodoTask(id = "t-p-dup", uid = "u-dup", collectionId = colP, summary = "Dup P", etag = "\"edp\"", remoteHref = "${colP}dup.ics")
            val colQColliding = TodoTask(id = "t-q-dup", uid = "u-dup", collectionId = colQ, summary = "Dup Q", etag = "\"edq\"", remoteHref = "${colQ}dup.ics")

            repository.applyRemoteSyncResult(colP, listOf(taskP, colPColliding))
            repository.applyRemoteSyncResult(colQ, listOf(taskQ, colQColliding))
            repository.applyRemoteSyncResult(colR, listOf(taskR))
            repository.applyRemoteSyncResult(colS, listOf(taskS))

            repository.upsertLocalTask(taskP.copy(summary = "From P edited"))
            repository.upsertLocalTask(taskQ.copy(summary = "From Q edited"))
            repository.upsertLocalTask(taskR.copy(summary = "From R edited"))
            repository.upsertLocalTask(taskS.copy(summary = "From S edited"))
            repository.upsertLocalTask(colPColliding.copy(summary = "Dup P edited"))
            repository.upsertLocalTask(colQColliding.copy(summary = "Dup Q edited"))

            val verifiedR = listOf(
                taskP.copy(collectionId = colR, remoteHref = "${colR}p.ics"),
                taskQ.copy(collectionId = colR, remoteHref = "${colR}q.ics"),
                colPColliding.copy(collectionId = colR, remoteHref = "${colR}dup.ics"),
            )
            val verifiedP = listOf(
                taskR.copy(collectionId = colP, remoteHref = "${colP}r.ics"),
                taskS.copy(collectionId = colP, remoteHref = "${colP}s.ics"),
            )

            repository.migrateCollectionUrls(
                listOf(
                    org.aralozkaya.weardo.shared.data.repository.CollectionMigration(
                        oldCollectionId = colP,
                        newCollectionId = colR,
                        rebaseHref = { it?.replace(colP, colR) },
                        verifiedMembers = verifiedR,
                    ),
                    org.aralozkaya.weardo.shared.data.repository.CollectionMigration(
                        oldCollectionId = colR,
                        newCollectionId = colP,
                        rebaseHref = { it?.replace(colR, colP) },
                        verifiedMembers = verifiedP,
                    ),
                    org.aralozkaya.weardo.shared.data.repository.CollectionMigration(
                        oldCollectionId = colQ,
                        newCollectionId = colR,
                        rebaseHref = { it?.replace(colQ, colR) },
                        verifiedMembers = verifiedR,
                    ),
                    org.aralozkaya.weardo.shared.data.repository.CollectionMigration(
                        oldCollectionId = colS,
                        newCollectionId = colP,
                        rebaseHref = { it?.replace(colS, colP) },
                        verifiedMembers = verifiedP,
                    ),
                ),
            )

            assertThat(repository.getTask("t-p")?.collectionId).isEqualTo(colR)
            assertThat(repository.getTask("t-q")?.collectionId).isEqualTo(colR)
            assertThat(repository.getTask("t-r")?.collectionId).isEqualTo(colP)
            assertThat(repository.getTask("t-s")?.collectionId).isEqualTo(colP)
            assertThat(repository.getTask("t-p-dup")?.collectionId).isEqualTo(colR)
            // Colliding dirty task from Q must be restored out of staging back to Q as CONFLICT.
            val dupQ = repository.getTask("t-q-dup")!!
            assertThat(dupQ.collectionId).isEqualTo(colQ)
            assertThat(dupQ.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(repository.getPendingOperations().single { it.taskId == "t-q-dup" }.collectionId).isEqualTo(colQ)
            // Zero rows left in any staging collection.
            val allTasks = repository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(allTasks.none { it.collectionId.startsWith("__weardo_move_stage__") }).isTrue()
        }

    @Test
    fun migrateCollectionUrls_unstagedCreateBoundToOldCollection_marksConflictWithoutAutoRetarget() =
        runTest(testDispatcher) {
            val oldCol = "https://cal.example.com/old/"
            val newCol = "https://cal.example.com/new/"
            val draftInOld = repository.upsertLocalTask(
                TodoTask(
                    id = "unstaged-old",
                    uid = "u-unstaged-old",
                    collectionId = oldCol,
                    summary = "Draft bound to old",
                    updatedAt = now,
                ),
            )
            repository.migrateCollectionUrl(oldCollectionId = oldCol, newCollectionId = newCol)

            val after = repository.getTask(draftInOld.id)!!
            assertThat(after.syncState).isEqualTo(SyncState.CONFLICT)
            val mut = repository.getPendingOperations().single { it.taskId == draftInOld.id }
            assertThat(mut.operation).isEqualTo(MutationOperation.CREATE)
            assertThat(mut.lastError).isNotNull()
        }

    @Test
    fun migrateCollectionUrls_sameMoveIdIsIdempotentForSwapCycle() =
        runTest(testDispatcher) {
            val colP = "https://cal.example.com/p/"
            val colR = "https://cal.example.com/r/"
            val taskP = TodoTask(id = "idem-p", uid = "u-idem-p", collectionId = colP, summary = "P", etag = "\"ep\"", remoteHref = "${colP}p.ics")
            val taskR = TodoTask(id = "idem-r", uid = "u-idem-r", collectionId = colR, summary = "R", etag = "\"er\"", remoteHref = "${colR}r.ics")
            repository.applyRemoteSyncResult(colP, listOf(taskP))
            repository.applyRemoteSyncResult(colR, listOf(taskR))
            repository.upsertLocalTask(taskP.copy(summary = "P edited"))
            repository.upsertLocalTask(taskR.copy(summary = "R edited"))

            val batch = listOf(
                org.aralozkaya.weardo.shared.data.repository.CollectionMigration(
                    oldCollectionId = colP,
                    newCollectionId = colR,
                    rebaseHref = { it?.replace(colP, colR) },
                    verifiedMembers = listOf(taskP.copy(collectionId = colR, remoteHref = "${colR}p.ics")),
                    moveId = "move-p-to-r",
                ),
                org.aralozkaya.weardo.shared.data.repository.CollectionMigration(
                    oldCollectionId = colR,
                    newCollectionId = colP,
                    rebaseHref = { it?.replace(colR, colP) },
                    verifiedMembers = listOf(taskR.copy(collectionId = colP, remoteHref = "${colP}r.ics")),
                    moveId = "move-r-to-p",
                ),
            )
            repository.migrateCollectionUrls(batch)
            assertThat(repository.getTask("idem-p")?.collectionId).isEqualTo(colR)
            assertThat(repository.getTask("idem-r")?.collectionId).isEqualTo(colP)
            assertThat(repository.getAppliedCollectionMoveIds(listOf("move-p-to-r", "move-r-to-p")))
                .containsExactly("move-p-to-r", "move-r-to-p")

            // Replaying the same batch with the same moveIds MUST be a no-op (never swap back!).
            repository.migrateCollectionUrls(batch)
            assertThat(repository.getTask("idem-p")?.collectionId).isEqualTo(colR)
            assertThat(repository.getTask("idem-p")?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(repository.getTask("idem-r")?.collectionId).isEqualTo(colP)
            assertThat(repository.getTask("idem-r")?.syncState).isEqualTo(SyncState.CONFLICT)
        }

    @Test
    fun migrateCollectionUrls_collidingDirtyRow_recordsDeferredMigrationAndResolvesOnceDestinationClean() =
        runTest(testDispatcher) {
            val oldCol = "https://cal.example.com/old/"
            val newCol = "https://cal.example.com/new/"
            val src = TodoTask(id = "def-src", uid = "u-def", collectionId = oldCol, summary = "Old", etag = "\"e1\"", remoteHref = "${oldCol}def.ics")
            val dst = TodoTask(id = "def-dst", uid = "u-def", collectionId = newCol, summary = "New", etag = "\"e2\"", remoteHref = "${newCol}def.ics")
            repository.applyRemoteSyncResult(oldCol, listOf(src))
            repository.applyRemoteSyncResult(newCol, listOf(dst))
            repository.upsertLocalTask(src.copy(summary = "Old dirty"))
            repository.upsertLocalTask(dst.copy(summary = "New dirty"))

            repository.migrateCollectionUrl(oldCol, newCol, rebaseHref = { it?.replace(oldCol, newCol) })
            val deferred = repository.getDeferredCollectionMigration("def-src")
            assertThat(deferred).isNotNull()
            assertThat(deferred!!.oldCollectionId).isEqualTo(oldCol)
            assertThat(deferred.newCollectionId).isEqualTo(newCol)

            // Still blocked while destination row is dirty.
            assertThat(repository.resolveDeferredCollectionMigration("def-src", newCol, { it?.replace(oldCol, newCol) })).isFalse()
            assertThat(repository.getTask("def-src")?.collectionId).isEqualTo(oldCol)

            // Once destination row becomes synced, deferred migration resolves cleanly.
            val dstOp = repository.getPendingOperations().single { it.taskId == "def-dst" }
            repository.markMutationSynced("def-dst", newEtag = "\"e2-s\"", expectedMutationSeqId = dstOp.seqId)
            assertThat(repository.resolveDeferredCollectionMigration("def-src", newCol, { it?.replace(oldCol, newCol) })).isTrue()
            assertThat(repository.getDeferredCollectionMigration("def-src")).isNull()
            assertThat(repository.getTask("def-src")?.collectionId).isEqualTo(newCol)
            assertThat(repository.getTask("def-src")?.remoteHref).isEqualTo("${newCol}def.ics")
            assertThat(repository.getPendingOperations().single { it.taskId == "def-src" }.collectionId).isEqualTo(newCol)
        }

    @Test
    fun deferredCollectionMigration_survivesLocalEditAndToggle_andCascadesOnDelete() =
        runTest(testDispatcher) {
            val oldCol = "https://cal.example.com/old/"
            val newCol = "https://cal.example.com/new/"
            val src = TodoTask(id = "def-edit", uid = "u-def-edit", collectionId = oldCol, summary = "Old", etag = "\"e1\"", remoteHref = "${oldCol}def-edit.ics")
            val dst = TodoTask(id = "def-edit-dst", uid = "u-def-edit", collectionId = newCol, summary = "New", etag = "\"e2\"", remoteHref = "${newCol}def-edit.ics")
            repository.applyRemoteSyncResult(oldCol, listOf(src))
            repository.applyRemoteSyncResult(newCol, listOf(dst))
            repository.upsertLocalTask(src.copy(summary = "Old dirty"))
            repository.upsertLocalTask(dst.copy(summary = "New dirty"))

            repository.migrateCollectionUrl(oldCol, newCol, rebaseHref = { it?.replace(oldCol, newCol) })
            assertThat(repository.getDeferredCollectionMigration("def-edit")).isNotNull()

            // Editing and toggling the existing task must NOT cascade-delete its deferred migration record.
            val current = repository.getTask("def-edit")!!
            repository.upsertLocalTask(current.copy(summary = "Old dirty edited again"))
            assertThat(repository.getDeferredCollectionMigration("def-edit")?.newCollectionId).isEqualTo(newCol)

            repository.toggleComplete("def-edit")
            val afterToggle = repository.getDeferredCollectionMigration("def-edit")
            assertThat(afterToggle).isNotNull()
            assertThat(afterToggle!!.oldCollectionId).isEqualTo(oldCol)
            assertThat(afterToggle.newCollectionId).isEqualTo(newCol)

            // Actual deletion removes the deferred migration record cleanly.
            repository.deleteLocalTask("def-edit")
            repository.markMutationSynced("def-edit", newEtag = null, expectedOperation = MutationOperation.DELETE)
            assertThat(repository.getTask("def-edit")).isNull()
            assertThat(repository.getDeferredCollectionMigration("def-edit")).isNull()
        }
}
