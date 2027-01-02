package org.aralozkaya.weardo.shared.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.aralozkaya.weardo.shared.data.db.AppliedCollectionMoveEntity
import org.aralozkaya.weardo.shared.data.db.DeferredCollectionMigrationEntity
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.data.db.PendingMutationEntity
import org.aralozkaya.weardo.shared.data.db.ProcessedRelayMutationEntity
import org.aralozkaya.weardo.shared.data.db.WearDoDatabase
import org.aralozkaya.weardo.shared.data.db.toDomain
import org.aralozkaya.weardo.shared.data.db.toEntity
import org.aralozkaya.weardo.shared.model.EtagUtils
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TaskValidation
import org.aralozkaya.weardo.shared.model.TodoTask
import java.time.Instant
import java.util.UUID

data class PendingMutation(
    val seqId: Long,
    val taskId: String,
    val taskUid: String,
    val collectionId: String,
    val operation: MutationOperation,
    val expectedEtag: String?,
    val remoteHref: String?,
    val payload: TodoTask?,
    val createdAt: Instant,
    val retryCount: Int,
    val lastError: String?,
    val attemptedCreateHref: String? = null,
)

data class CollectionMigration(
    val oldCollectionId: String,
    val newCollectionId: String,
    val rebaseHref: (String?) -> String? = { it },
    val verifiedMembers: List<TodoTask> = emptyList(),
    val moveId: String? = null,
)

data class DeferredCollectionMigration(
    val taskId: String,
    val oldCollectionId: String,
    val newCollectionId: String,
)

enum class StageRecreationResult {
    STAGED,
    NOT_STAGED,
    DESTINATION_OCCUPIED,
}

enum class ConditionalDeleteResult {
    DELETED,
    NOT_FOUND,
    ETAG_MISMATCH,
}

enum class TaskAction { COMPLETE, REOPEN, DELETE }

sealed interface ConditionalUpdateResult {
    data class Updated(val task: TodoTask) : ConditionalUpdateResult
    data object StaleOrDeleted : ConditionalUpdateResult
}

private data class CanonicalReminderContent(
    val id: String,
    val offsetMinutes: Int,
    val relation: org.aralozkaya.weardo.shared.model.ReminderRelation,
    val action: org.aralozkaya.weardo.shared.model.ReminderAction,
    val triggerAtEpochMs: Long?,
    val description: String?,
    val repeatCount: Int,
    val snoozeDurationMinutes: Int?,
    val offsetSeconds: Int?,
)

private data class CanonicalTaskContent(
    val id: String,
    val uid: String,
    val recurrenceId: String,
    val summary: String,
    val description: String?,
    val status: org.aralozkaya.weardo.shared.model.TaskStatus,
    val completedAtEpochMs: Long?,
    val priority: Int,
    val dtStartEpochMs: Long?,
    val dueEpochMs: Long?,
    val percentComplete: Int,
    val categories: List<String>,
    val recurrenceRule: String?,
    val exDatesEpochMs: List<Long>,
    val rDatesEpochMs: List<Long>,
    val parentUid: String?,
    val reminders: List<CanonicalReminderContent>,
    val extraProperties: Map<String, String>,
    val sequence: Int,
    val dtStampEpochMs: Long?,
    val temporalMetadata: Map<String, String>,
)

private fun TodoTask.canonicalPersistedContent(): CanonicalTaskContent = CanonicalTaskContent(
    id = id,
    uid = uid,
    recurrenceId = recurrenceId.orEmpty(),
    summary = summary,
    description = description,
    status = status,
    completedAtEpochMs = completedAt?.toEpochMilli(),
    priority = priority,
    dtStartEpochMs = dtStart?.toEpochMilli(),
    dueEpochMs = due?.toEpochMilli(),
    percentComplete = percentComplete,
    categories = categories,
    recurrenceRule = recurrenceRule,
    exDatesEpochMs = exDates.map { it.toEpochMilli() },
    rDatesEpochMs = rDates.map { it.toEpochMilli() },
    parentUid = parentUid,
    reminders = reminders.map {
        CanonicalReminderContent(
            id = it.id,
            offsetMinutes = it.offsetMinutes,
            relation = it.relation,
            action = it.action,
            triggerAtEpochMs = it.triggerAt?.toEpochMilli(),
            description = it.description,
            repeatCount = it.repeatCount,
            snoozeDurationMinutes = it.snoozeDurationMinutes,
            offsetSeconds = it.offsetSeconds,
        )
    },
    extraProperties = extraProperties,
    sequence = sequence,
    dtStampEpochMs = dtStamp?.toEpochMilli(),
    temporalMetadata = temporalMetadata,
)

interface TaskRepository {
    suspend fun applyTaskAction(ids: Set<String>, action: TaskAction)
    fun observeTasks(filter: TaskFilter = TaskFilter()): Flow<List<TodoTask>>
    fun observeTask(id: String): Flow<TodoTask?>
    fun observeTaskByUid(uid: String): Flow<TodoTask?> =
        observeTasks(TaskFilter(includeCompleted = true))
            .map { tasks -> tasks.firstOrNull { it.uid == uid } }
            .distinctUntilChanged()
    fun observeTaskSummaryByUid(uid: String): Flow<String?> =
        observeTaskByUid(uid)
            .map { it?.summary }
            .distinctUntilChanged()
    suspend fun getTaskSummaryByUid(uid: String): String? =
        observeTaskByUid(uid).first()?.summary
    fun observeSubtasks(parentUid: String): Flow<List<TodoTask>>
    suspend fun getTask(id: String): TodoTask?
    suspend fun upsertLocalTask(task: TodoTask): TodoTask
    suspend fun updateLocalTaskIfUnchanged(baseline: TodoTask, updated: TodoTask): ConditionalUpdateResult {
        val current = getTask(baseline.id) ?: return ConditionalUpdateResult.StaleOrDeleted
        if (current.canonicalPersistedContent() != baseline.canonicalPersistedContent()) {
            return ConditionalUpdateResult.StaleOrDeleted
        }
        val merged = updated.copy(
            collectionId = current.collectionId,
            etag = current.etag,
            remoteHref = current.remoteHref,
            syncState = current.syncState,
        )
        return ConditionalUpdateResult.Updated(upsertLocalTask(merged))
    }
    suspend fun getProcessedRelayReceiptJson(mutationKey: String): String? = null
    suspend fun recordProcessedRelayReceiptJson(mutationKey: String, receiptJson: String) {}
    suspend fun upsertLocalTaskWithRelayReceipt(
        task: TodoTask,
        mutationKey: String?,
        buildReceiptJson: (TodoTask) -> String,
    ): Pair<TodoTask?, String?> {
        if (mutationKey != null) {
            getProcessedRelayReceiptJson(mutationKey)?.let { return null to it }
        }
        val saved = upsertLocalTask(task)
        val receiptJson = buildReceiptJson(saved)
        if (mutationKey != null) {
            recordProcessedRelayReceiptJson(mutationKey, receiptJson)
        }
        return saved to receiptJson
    }
    suspend fun toggleComplete(id: String): TodoTask?
    suspend fun completeIfOpen(id: String): TodoTask? {
        val existing = getTask(id) ?: return null
        if (PriorityStatusUtils.isDone(existing.status)) return null
        return toggleComplete(id)
    }
    suspend fun reopenIfDone(id: String): TodoTask? {
        val existing = getTask(id) ?: return null
        if (!PriorityStatusUtils.isDone(existing.status)) return null
        val reopened = existing.copy(
            status = TaskStatus.NEEDS_ACTION,
            completedAt = null,
            percentComplete = if (existing.percentComplete == 100) 0 else existing.percentComplete,
        )
        return upsertLocalTask(reopened)
    }
    suspend fun deleteLocalTask(id: String)
    suspend fun rebasePendingDeleteForConflictResolution(
        taskId: String,
        expectedMutationSeqId: Long?,
        newEtag: String?,
        newCollectionId: String? = null,
        newRemoteHref: String? = null,
    ): Boolean = false
    suspend fun deleteLocalTaskIfEtagMatches(id: String, expectedEtag: String?): ConditionalDeleteResult {
        val existing = getTask(id) ?: return ConditionalDeleteResult.NOT_FOUND
        val normalizedExpected = EtagUtils.normalizeEtag(expectedEtag)
        if (normalizedExpected != null && EtagUtils.normalizeEtag(existing.etag) != normalizedExpected) {
            return ConditionalDeleteResult.ETAG_MISMATCH
        }
        deleteLocalTask(id)
        return ConditionalDeleteResult.DELETED
    }
    suspend fun deleteLocalTaskIfEtagMatchesWithRelayReceipt(
        id: String,
        expectedEtag: String?,
        mutationKey: String?,
        buildReceiptJson: (TodoTask?) -> String,
    ): Pair<ConditionalDeleteResult, String?> {
        if (mutationKey != null) {
            getProcessedRelayReceiptJson(mutationKey)?.let {
                return ConditionalDeleteResult.DELETED to it
            }
        }
        val existing = getTask(id)
        val result = deleteLocalTaskIfEtagMatches(id, expectedEtag)
        if (result == ConditionalDeleteResult.ETAG_MISMATCH) {
            return ConditionalDeleteResult.ETAG_MISMATCH to null
        }
        val receiptJson = buildReceiptJson(existing)
        if (mutationKey != null) {
            recordProcessedRelayReceiptJson(mutationKey, receiptJson)
        }
        return result to receiptJson
    }
    suspend fun importTasks(tasks: List<TodoTask>, collectionId: String): Int
    suspend fun getPendingOperations(): List<PendingMutation>
    suspend fun markMutationSynced(
        taskId: String,
        newEtag: String?,
        newRemoteHref: String? = null,
        newCollectionId: String? = null,
        expectedMutationSeqId: Long? = null,
        expectedOperation: MutationOperation? = null,
    )
    suspend fun stagePendingCreate(
        taskId: String,
        seqId: Long,
        collectionId: String,
        attemptedHref: String = "",
    ): Boolean
    suspend fun stageCalDavCreate(taskId: String, seqId: Long, collectionUrl: String, href: String): Boolean =
        stagePendingCreate(taskId, seqId, collectionUrl, href)
    suspend fun stagePendingRecreation(
        taskId: String,
        seqId: Long,
        collectionId: String,
    ): StageRecreationResult = StageRecreationResult.NOT_STAGED
    suspend fun recordCommittedProviderWriteForRetry(
        taskId: String,
        collectionId: String,
        remoteHref: String,
        errorMessage: String,
    ) {}
    suspend fun recordRejectedCreateAttempt(
        taskId: String,
        expectedMutation: PendingMutation?,
        errorMessage: String,
        wasPreviouslyStaged: Boolean,
    ): Boolean = false
    suspend fun recordNoWriteCreateFailure(
        taskId: String,
        expectedMutation: PendingMutation?,
        errorMessage: String,
        wasPreviouslyStaged: Boolean,
        incrementRetry: Boolean = true,
        retryable: Boolean = false,
    ): Boolean = false
    suspend fun markMutationConflict(
        taskId: String,
        errorMessage: String? = null,
        expectedMutation: PendingMutation? = null,
        clearStagedCreate: Boolean = false,
    ): Boolean
    suspend fun markMutationRetry(seqId: Long, errorMessage: String?)
    suspend fun ensurePendingDeleteTombstone(task: TodoTask) {}
    suspend fun migrateLocalTaskToRemoteCollection(
        taskId: String,
        targetCollectionId: String,
        remoteEtag: String?,
        remoteHref: String?,
    ) {}
    suspend fun reconcileLocalTaskWithSnapshotMatch(
        taskId: String,
        targetCollectionId: String,
        remoteEtag: String?,
        remoteHref: String?,
        isReflected: (TodoTask) -> Boolean,
    ) {
        val existing = getTask(taskId) ?: return
        if (existing.collectionId != "local" || existing.syncState == SyncState.PENDING_DELETE) return
        val pending = getPendingOperations()
            .filter { it.taskId == taskId }
            .lastOrNull { it.operation != MutationOperation.DELETE }
        if (existing.syncState == SyncState.SYNCED ||
            (existing.syncState != SyncState.CONFLICT && isReflected(existing))
        ) {
            markMutationSynced(
                taskId = taskId,
                newEtag = remoteEtag,
                newRemoteHref = remoteHref,
                newCollectionId = targetCollectionId,
                expectedMutationSeqId = pending?.seqId,
                expectedOperation = pending?.operation,
            )
        } else {
            migrateLocalTaskToRemoteCollection(
                taskId = taskId,
                targetCollectionId = targetCollectionId,
                remoteEtag = remoteEtag,
                remoteHref = remoteHref,
            )
        }
    }
    suspend fun acceptServerConflictResolution(
        taskId: String,
        expectedUpdatedAt: Instant,
        expectedMutationSeqIds: Set<Long>,
        collectionId: String,
        remoteTask: TodoTask?,
    ): Boolean = false
    suspend fun migrateCollectionUrl(
        oldCollectionId: String,
        newCollectionId: String,
        rebaseHref: (String?) -> String? = { it },
        verifiedMembers: List<TodoTask> = emptyList(),
    ) {}
    suspend fun migrateCollectionUrls(migrations: List<CollectionMigration>) {
        for (migration in migrations) {
            migrateCollectionUrl(
                oldCollectionId = migration.oldCollectionId,
                newCollectionId = migration.newCollectionId,
                rebaseHref = migration.rebaseHref,
                verifiedMembers = migration.verifiedMembers,
            )
        }
    }
    suspend fun getAppliedCollectionMoveIds(moveIds: Collection<String>): Set<String> = emptySet()
    suspend fun getDirectoryAppliedCollectionMoveIds(moveIds: Collection<String>): Set<String> = emptySet()
    suspend fun markCollectionMoveDirectoriesApplied(moveIds: Collection<String>) {}
    suspend fun getDeferredCollectionMigration(taskId: String): DeferredCollectionMigration? = null
    suspend fun resolveDeferredCollectionMigration(
        taskId: String,
        targetCollectionId: String,
        rebaseHref: (String?) -> String? = { it },
        verifiedMembers: List<TodoTask> = emptyList(),
    ): Boolean = false
    suspend fun applyRemoteSyncResult(
        collectionId: String,
        remoteTasks: List<TodoTask>,
        deleteMissingSyncedTasks: Boolean = true,
    )
}

class RoomTaskRepository(
    private val database: WearDoDatabase,
    private val ioDispatcher: CoroutineDispatcher,
    private val clockNow: () -> Instant = { Instant.now() },
) : TaskRepository {

    private val taskDao = database.taskDao()
    private val outboxDao = database.pendingMutationDao()
    private val collectionMoveDao = database.collectionMoveDao()
    private val processedRelayDao = database.processedRelayMutationDao()
    private val accountWrites = AccountWrites.forDao(database.directoryDao())
    private val json = Json { ignoreUnknownKeys = true }

    override fun observeTasks(filter: TaskFilter): Flow<List<TodoTask>> =
        taskDao.observeActiveTasks()
            .map { rows ->
                PriorityStatusUtils.filterAndSort(rows.map { it.toDomain() }, filter)
            }
            .distinctUntilChanged()
            .flowOn(ioDispatcher)

    override fun observeTask(id: String): Flow<TodoTask?> =
        taskDao.observeTaskById(id)
            .map { it?.toDomain() }
            .distinctUntilChanged()
            .flowOn(ioDispatcher)

    override fun observeTaskByUid(uid: String): Flow<TodoTask?> =
        taskDao.observeTaskByUid(uid)
            .map { it?.toDomain() }
            .distinctUntilChanged()
            .flowOn(ioDispatcher)

    override fun observeTaskSummaryByUid(uid: String): Flow<String?> =
        taskDao.observeTaskSummaryByUid(uid)
            .distinctUntilChanged()
            .flowOn(ioDispatcher)

    override suspend fun getTaskSummaryByUid(uid: String): String? = withContext(ioDispatcher) {
        taskDao.getTaskSummaryByUid(uid)
    }

    override fun observeSubtasks(parentUid: String): Flow<List<TodoTask>> =
        taskDao.observeSubtasks(parentUid)
            .map { rows -> rows.map { it.toDomain() } }
            .distinctUntilChanged()
            .flowOn(ioDispatcher)

    override suspend fun getTask(id: String): TodoTask? = withContext(ioDispatcher) {
        taskDao.getTaskById(id)?.toDomain()
    }

    override suspend fun upsertLocalTask(task: TodoTask): TodoTask = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
                upsertLocalTaskInTransaction(task)
            }
        }
    }

    override suspend fun updateLocalTaskIfUnchanged(
        baseline: TodoTask,
        updated: TodoTask,
    ): ConditionalUpdateResult = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(baseline.id)
                    ?: return@withTransaction ConditionalUpdateResult.StaleOrDeleted
                val hasDeleteTombstone = existing.task.syncState == SyncState.PENDING_DELETE ||
                    outboxDao.getForTask(baseline.id).any { it.operation == MutationOperation.DELETE }
                if (hasDeleteTombstone) {
                    return@withTransaction ConditionalUpdateResult.StaleOrDeleted
                }
                val current = existing.toDomain()
                if (current.canonicalPersistedContent() != baseline.canonicalPersistedContent()) {
                    return@withTransaction ConditionalUpdateResult.StaleOrDeleted
                }
                val merged = updated.copy(
                    collectionId = current.collectionId,
                    etag = current.etag,
                    remoteHref = current.remoteHref,
                    syncState = current.syncState,
                )
                ConditionalUpdateResult.Updated(upsertLocalTaskInTransaction(merged))
            }
        }
    }

    override suspend fun getProcessedRelayReceiptJson(mutationKey: String): String? =
        withContext(ioDispatcher) {
            accountWrites.read { processedRelayDao.getReceiptJson(mutationKey) }
        }

    override suspend fun recordProcessedRelayReceiptJson(mutationKey: String, receiptJson: String) {
        withContext(ioDispatcher) {
            accountWrites.write {
                database.withTransaction {
                    processedRelayDao.upsert(
                        ProcessedRelayMutationEntity(
                            mutationKey = mutationKey,
                            receiptJson = receiptJson,
                            recordedAtEpochMs = clockNow().toEpochMilli(),
                        ),
                    )
                    processedRelayDao.pruneOldest(RELAY_RECEIPT_LIMIT)
                }
            }
        }
    }

    override suspend fun upsertLocalTaskWithRelayReceipt(
        task: TodoTask,
        mutationKey: String?,
        buildReceiptJson: (TodoTask) -> String,
    ): Pair<TodoTask?, String?> = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
                if (mutationKey != null) {
                    processedRelayDao.getReceiptJson(mutationKey)?.let { cached ->
                        return@withTransaction null to cached
                    }
                }
                val saved = upsertLocalTaskInTransaction(task)
                val receiptJson = buildReceiptJson(saved)
                if (mutationKey != null) {
                    processedRelayDao.upsert(
                        ProcessedRelayMutationEntity(
                            mutationKey = mutationKey,
                            receiptJson = receiptJson,
                            recordedAtEpochMs = clockNow().toEpochMilli(),
                        ),
                    )
                    processedRelayDao.pruneOldest(RELAY_RECEIPT_LIMIT)
                }
                saved to receiptJson
            }
        }
    }

    override suspend fun toggleComplete(id: String): TodoTask? = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(id) ?: return@withTransaction null
                val hasDeleteTombstone = existing.task.syncState == SyncState.PENDING_DELETE ||
                    outboxDao.getForTask(id).any { it.operation == MutationOperation.DELETE }
                if (hasDeleteTombstone) {
                    return@withTransaction null
                }
                val toggled = PriorityStatusUtils.toggleCompletion(existing.toDomain(), clockNow())
                upsertLocalTaskInTransaction(toggled)
            }
        }
    }

    override suspend fun completeIfOpen(id: String): TodoTask? = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(id) ?: return@withTransaction null
                val hasDeleteTombstone = existing.task.syncState == SyncState.PENDING_DELETE ||
                    outboxDao.getForTask(id).any { it.operation == MutationOperation.DELETE }
                if (hasDeleteTombstone) {
                    return@withTransaction null
                }
                val domain = existing.toDomain()
                if (PriorityStatusUtils.isDone(domain.status)) {
                    return@withTransaction null
                }
                val completed = PriorityStatusUtils.toggleCompletion(domain, clockNow())
                upsertLocalTaskInTransaction(completed)
            }
        }
    }

    override suspend fun reopenIfDone(id: String): TodoTask? = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(id) ?: return@withTransaction null
                val hasDeleteTombstone = existing.task.syncState == SyncState.PENDING_DELETE ||
                    outboxDao.getForTask(id).any { it.operation == MutationOperation.DELETE }
                if (hasDeleteTombstone) {
                    return@withTransaction null
                }
                val domain = existing.toDomain()
                if (!PriorityStatusUtils.isDone(domain.status)) {
                    return@withTransaction null
                }
                val reopened = domain.copy(
                    status = TaskStatus.NEEDS_ACTION,
                    completedAt = null,
                    percentComplete = if (domain.percentComplete == 100) 0 else domain.percentComplete,
                    updatedAt = clockNow(),
                )
                upsertLocalTaskInTransaction(reopened)
            }
        }
    }

    override suspend fun deleteLocalTask(id: String) = applyTaskAction(setOf(id), TaskAction.DELETE)

    override suspend fun applyTaskAction(ids: Set<String>, action: TaskAction) = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
                val now = clockNow()
                for (id in ids) {
                    val existing = taskDao.getTaskById(id) ?: continue
                    val mutations = outboxDao.getForTask(id)
                    if (action == TaskAction.DELETE) {
                        deleteLocalTaskInTransaction(existing, now)
                    } else if (existing.task.syncState == SyncState.PENDING_DELETE ||
                        mutations.any { it.operation == MutationOperation.DELETE }
                    ) {
                        continue
                    } else if (PriorityStatusUtils.isDone(existing.task.status) != (action == TaskAction.COMPLETE)) {
                        upsertLocalTaskInTransaction(PriorityStatusUtils.toggleCompletion(existing.toDomain(), now))
                    }
                }
            }
        }
    }

    override suspend fun rebasePendingDeleteForConflictResolution(
        taskId: String,
        expectedMutationSeqId: Long?,
        newEtag: String?,
        newCollectionId: String?,
        newRemoteHref: String?,
    ): Boolean = withContext(ioDispatcher) {
        val now = clockNow()
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(taskId) ?: return@withTransaction false
                val mutations = outboxDao.getForTask(taskId)
                val existingDelete = mutations.lastOrNull { it.operation == MutationOperation.DELETE }
                if (expectedMutationSeqId != null && existingDelete?.seqId != expectedMutationSeqId) {
                    return@withTransaction false
                }
                if (existing.task.syncState != SyncState.CONFLICT &&
                    existing.task.syncState != SyncState.PENDING_DELETE &&
                    existingDelete == null
                ) {
                    return@withTransaction false
                }
                val targetCollection = newCollectionId?.takeIf { it.isNotBlank() }
                    ?: existingDelete?.collectionId?.takeIf { it.isNotBlank() }
                    ?: existing.task.collectionId
                val targetHref = newRemoteHref?.takeIf { it.isNotBlank() }
                    ?: existingDelete?.remoteHref
                    ?: existing.task.remoteHref
                val normalizedEtag = EtagUtils.normalizeEtag(newEtag)
                outboxDao.deleteForTask(taskId)
                val colliding = if (targetCollection != existing.task.collectionId) {
                    taskDao.getTaskByCollectionUidAndRecurrenceId(
                        targetCollection,
                        existing.task.uid,
                        existing.task.recurrenceId,
                    )?.takeIf { it.task.id != existing.task.id }
                } else {
                    null
                }
                if (colliding != null) {
                    taskDao.updateSyncMetadata(
                        id = taskId,
                        syncState = SyncState.PENDING_DELETE,
                        etag = normalizedEtag,
                        remoteHref = targetHref,
                        updatedAt = now,
                    )
                } else {
                    updateTaskMetadataPreservingReminders(
                        existing,
                        targetCollection,
                        SyncState.PENDING_DELETE,
                        normalizedEtag,
                        targetHref,
                        now,
                    )
                }
                outboxDao.upsert(
                    PendingMutationEntity(
                        taskId = taskId,
                        taskUid = existing.task.uid,
                        collectionId = targetCollection,
                        operation = MutationOperation.DELETE,
                        expectedEtag = normalizedEtag,
                        remoteHref = targetHref,
                        payloadJson = existingDelete?.payloadJson,
                        createdAt = now,
                        attemptedCreateHref = existingDelete?.attemptedCreateHref,
                    ),
                )
                true
            }
        }
    }

    override suspend fun deleteLocalTaskIfEtagMatches(
        id: String,
        expectedEtag: String?,
    ): ConditionalDeleteResult = withContext(ioDispatcher) {
        val now = clockNow()
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(id)
                    ?: return@withTransaction ConditionalDeleteResult.NOT_FOUND
                val normalizedExpected = EtagUtils.normalizeEtag(expectedEtag)
                if (normalizedExpected != null) {
                    val existingDelete = outboxDao.getForTask(id)
                        .firstOrNull { it.operation == MutationOperation.DELETE }
                    val currentEtag = EtagUtils.normalizeEtag(existingDelete?.expectedEtag ?: existing.task.etag)
                    if (currentEtag != normalizedExpected) {
                        return@withTransaction ConditionalDeleteResult.ETAG_MISMATCH
                    }
                }
                deleteLocalTaskInTransaction(existing, now)
                ConditionalDeleteResult.DELETED
            }
        }
    }

    override suspend fun deleteLocalTaskIfEtagMatchesWithRelayReceipt(
        id: String,
        expectedEtag: String?,
        mutationKey: String?,
        buildReceiptJson: (TodoTask?) -> String,
    ): Pair<ConditionalDeleteResult, String?> = withContext(ioDispatcher) {
        val now = clockNow()
        accountWrites.write {
            database.withTransaction {
                if (mutationKey != null) {
                    processedRelayDao.getReceiptJson(mutationKey)?.let { cached ->
                        return@withTransaction ConditionalDeleteResult.DELETED to cached
                    }
                }
                val existing = taskDao.getTaskById(id)
                if (existing == null) {
                    val receiptJson = buildReceiptJson(null)
                    if (mutationKey != null) {
                        processedRelayDao.upsert(
                            ProcessedRelayMutationEntity(
                                mutationKey = mutationKey,
                                receiptJson = receiptJson,
                                recordedAtEpochMs = now.toEpochMilli(),
                            ),
                        )
                        processedRelayDao.pruneOldest(RELAY_RECEIPT_LIMIT)
                    }
                    return@withTransaction ConditionalDeleteResult.NOT_FOUND to receiptJson
                }
                val normalizedExpected = EtagUtils.normalizeEtag(expectedEtag)
                if (normalizedExpected != null) {
                    val existingDelete = outboxDao.getForTask(id)
                        .firstOrNull { it.operation == MutationOperation.DELETE }
                    val currentEtag = EtagUtils.normalizeEtag(existingDelete?.expectedEtag ?: existing.task.etag)
                    if (currentEtag != normalizedExpected) {
                        return@withTransaction ConditionalDeleteResult.ETAG_MISMATCH to null
                    }
                }
                val targetDomain = existing.toDomain()
                deleteLocalTaskInTransaction(existing, now)
                val receiptJson = buildReceiptJson(targetDomain)
                if (mutationKey != null) {
                    processedRelayDao.upsert(
                        ProcessedRelayMutationEntity(
                            mutationKey = mutationKey,
                            receiptJson = receiptJson,
                            recordedAtEpochMs = now.toEpochMilli(),
                        ),
                    )
                    processedRelayDao.pruneOldest(RELAY_RECEIPT_LIMIT)
                }
                ConditionalDeleteResult.DELETED to receiptJson
            }
        }
    }

    private companion object {
        const val RELAY_RECEIPT_LIMIT = 500
    }

    private suspend fun deleteLocalTaskInTransaction(
        existing: org.aralozkaya.weardo.shared.data.db.TaskWithReminders,
        now: Instant,
    ) {
        val id = existing.task.id
        val mutations = outboxDao.getForTask(id)
        val isUnsyncedCreate = existing.task.syncState == SyncState.PENDING_CREATE ||
            (mutations.any { it.operation == MutationOperation.CREATE } && existing.task.etag == null)

        val attempted = mutations.firstOrNull { it.operation == MutationOperation.CREATE && it.attemptedCreateHref != null }
        val existingDelete = mutations.firstOrNull { it.operation == MutationOperation.DELETE }
        val committedUpdate = mutations.firstOrNull {
            it.operation == MutationOperation.UPDATE && !it.remoteHref.isNullOrBlank()
        }
        if (isUnsyncedCreate && attempted == null && existingDelete == null) {
            outboxDao.deleteForTask(id)
            taskDao.deleteTaskById(id)
        } else {
            val source = attempted ?: existingDelete ?: committedUpdate
            outboxDao.deleteForTask(id)
            val collection = source?.collectionId ?: existing.task.collectionId
            val href = when {
                attempted != null -> attempted.attemptedCreateHref?.takeIf { it.isNotBlank() } ?: existing.task.remoteHref
                existingDelete != null -> existingDelete.remoteHref ?: existing.task.remoteHref
                committedUpdate != null -> committedUpdate.remoteHref ?: existing.task.remoteHref
                else -> existing.task.remoteHref
            }
            val etag = when {
                attempted != null -> null
                existingDelete != null -> existingDelete.expectedEtag
                committedUpdate != null -> committedUpdate.expectedEtag ?: existing.task.etag
                else -> existing.task.etag
            }
            val colliding = if (source != null && collection != existing.task.collectionId) {
                taskDao.getTaskByCollectionUidAndRecurrenceId(
                    collection,
                    existing.task.uid,
                    existing.task.recurrenceId,
                )?.takeIf { it.task.id != existing.task.id }
            } else {
                null
            }
            if (colliding != null) {
                val collidingHasPending = colliding.task.syncState != SyncState.SYNCED ||
                    outboxDao.getForTask(colliding.task.id).isNotEmpty()
                val sameHref = href != null && colliding.task.remoteHref == href
                val nextState = if (collidingHasPending || sameHref) SyncState.CONFLICT else SyncState.PENDING_DELETE
                // Never evict a colliding row (synced or dirty) on an unacknowledged staged create or repeated delete.
                taskDao.updateSyncMetadata(
                    id = id,
                    syncState = nextState,
                    etag = etag,
                    remoteHref = href,
                    updatedAt = now,
                )
            } else {
                updateTaskMetadataPreservingReminders(
                    existing, collection, SyncState.PENDING_DELETE, etag, href, now,
                )
            }
            outboxDao.upsert(
                PendingMutationEntity(
                    taskId = id,
                    taskUid = existing.task.uid,
                    collectionId = collection,
                    operation = MutationOperation.DELETE,
                    expectedEtag = etag,
                    remoteHref = href,
                    payloadJson = source?.payloadJson,
                    createdAt = now,
                    attemptedCreateHref = source?.attemptedCreateHref,
                ),
            )
        }
    }

    override suspend fun importTasks(tasks: List<TodoTask>, collectionId: String): Int =
        withContext(ioDispatcher) {
            var count = 0
            accountWrites.write {
                database.withTransaction {
                    for (task in tasks) {
                        val prepared = task.copy(
                            collectionId = collectionId,
                            uid = task.uid.ifBlank { UUID.randomUUID().toString() },
                        )
                        upsertLocalTaskInTransaction(prepared)
                        count++
                    }
                }
            }
            count
        }

    private suspend fun upsertLocalTaskInTransaction(task: TodoTask): TodoTask {
        val now = clockNow()
        val resolvedUidInput = task.uid.trim()
        val resolvedRecurrenceId = task.recurrenceId.orEmpty()
        val existingByCollectionAndUid = if (resolvedUidInput.isNotEmpty()) {
            taskDao.getTaskByCollectionUidAndRecurrenceId(
                task.collectionId,
                resolvedUidInput,
                resolvedRecurrenceId,
            )
        } else {
            null
        }
        val existingByIdSameCollection = if (
            existingByCollectionAndUid == null &&
            resolvedUidInput.isEmpty() &&
            task.id.isNotBlank()
        ) {
            taskDao.getTaskById(task.id)?.takeIf { it.task.collectionId == task.collectionId }
        } else {
            null
        }
        val existing = existingByCollectionAndUid ?: existingByIdSameCollection

        val resolvedId = when {
            existing != null -> existing.task.id
            task.id.isBlank() -> UUID.randomUUID().toString()
            taskDao.getTaskById(task.id) != null -> UUID.randomUUID().toString()
            else -> task.id
        }
        val resolvedUid = resolvedUidInput.ifEmpty {
            existing?.task?.uid ?: UUID.randomUUID().toString()
        }
        val existingMutations = outboxDao.getForTask(resolvedId)

        val deleteMutations = existingMutations.filter { it.operation == MutationOperation.DELETE }
        val preservedEtagFromDelete = deleteMutations.firstNotNullOfOrNull { it.expectedEtag }
        val preservedHrefFromDelete = deleteMutations.firstNotNullOfOrNull { it.remoteHref }
        for (delMutation in deleteMutations) {
            outboxDao.deleteBySeqId(delMutation.seqId)
        }

        val nextSyncState = when {
            existing == null -> SyncState.PENDING_CREATE
            existing.task.syncState == SyncState.PENDING_CREATE -> SyncState.PENDING_CREATE
            else -> SyncState.PENDING_UPDATE
        }

        val preservedEtag = existing?.task?.etag
            ?: preservedEtagFromDelete
            ?: EtagUtils.normalizeEtag(task.etag)
        val preservedHref = task.remoteHref
            ?: existing?.task?.remoteHref
            ?: preservedHrefFromDelete

        val safeReminders = resolveReminderIds(resolvedId, task.reminders)
        val normalized = task.copy(
            id = resolvedId,
            uid = resolvedUid,
            priority = TaskValidation.clampPriority(task.priority),
            percentComplete = TaskValidation.clampPercentComplete(task.percentComplete),
            categories = TaskValidation.sanitizeCategories(task.categories),
            parentUid = TaskValidation.sanitizeParentUid(resolvedUid, task.parentUid),
            reminders = safeReminders,
            etag = preservedEtag,
            remoteHref = preservedHref,
            syncState = nextSyncState,
            updatedAt = now,
        )

        taskDao.upsertTask(normalized.toEntity())
        taskDao.deleteRemindersForTask(resolvedId)
        if (normalized.reminders.isNotEmpty()) {
            taskDao.upsertReminders(normalized.reminders.map { it.toEntity(resolvedId) })
        }

        val payloadJson = json.encodeToString(normalized)
        val existingCreate = existingMutations.firstOrNull { it.operation == MutationOperation.CREATE }
        val existingUpdate = existingMutations.firstOrNull { it.operation == MutationOperation.UPDATE }

        for (oldMutation in existingMutations) {
            if (oldMutation.operation != MutationOperation.DELETE) {
                outboxDao.deleteBySeqId(oldMutation.seqId)
            }
        }
        val nextOperation = if (existingCreate != null || nextSyncState == SyncState.PENDING_CREATE) {
            MutationOperation.CREATE
        } else {
            MutationOperation.UPDATE
        }
        val preservedCollectionId = existingCreate?.takeIf { it.attemptedCreateHref != null }?.collectionId
            ?: existingUpdate?.takeIf {
                normalized.collectionId == "local" && !it.remoteHref.isNullOrBlank() && it.collectionId != "local"
            }?.collectionId
            ?: normalized.collectionId
        outboxDao.upsert(
            PendingMutationEntity(
                taskId = resolvedId,
                taskUid = resolvedUid,
                collectionId = preservedCollectionId,
                attemptedCreateHref = existingCreate?.attemptedCreateHref,
                operation = nextOperation,
                expectedEtag = preservedEtag ?: existingUpdate?.expectedEtag,
                remoteHref = normalized.remoteHref ?: existingCreate?.remoteHref ?: existingUpdate?.remoteHref,
                payloadJson = payloadJson,
                createdAt = now,
            ),
        )

        return normalized
    }

    private suspend fun resolveReminderIds(
        taskId: String,
        reminders: List<TaskReminder>,
    ): List<TaskReminder> {
        if (reminders.isEmpty()) return emptyList()
        val usedIds = HashSet<String>(reminders.size)
        return reminders.mapIndexed { index, reminder ->
            val candidate = reminder.id.trim()
            val ownerTaskId = candidate.takeIf { it.isNotEmpty() }?.let { taskDao.getReminderTaskId(it) }
            val needsNewId = candidate.isEmpty() ||
                (ownerTaskId != null && ownerTaskId != taskId) ||
                !usedIds.add(candidate)
            val safeId = if (needsNewId) {
                var generated = "$taskId-alarm-$index"
                while (
                    !usedIds.add(generated) ||
                    (taskDao.getReminderTaskId(generated)?.let { it != taskId } == true)
                ) {
                    generated = UUID.randomUUID().toString()
                }
                generated
            } else {
                candidate
            }
            reminder.copy(id = safeId)
        }
    }

    override suspend fun getPendingOperations(): List<PendingMutation> = withContext(ioDispatcher) {
        accountWrites.read { outboxDao.getAllOrdered() }.map { entity ->
            PendingMutation(
                seqId = entity.seqId,
                taskId = entity.taskId,
                taskUid = entity.taskUid,
                collectionId = entity.collectionId,
                operation = entity.operation,
                expectedEtag = entity.expectedEtag,
                remoteHref = entity.remoteHref,
                payload = entity.payloadJson?.let { json.decodeFromString<TodoTask>(it) },
                createdAt = entity.createdAt,
                retryCount = entity.retryCount,
                lastError = entity.lastError,
                attemptedCreateHref = entity.attemptedCreateHref,
            )
        }
    }

    override suspend fun markMutationSynced(
        taskId: String,
        newEtag: String?,
        newRemoteHref: String?,
        newCollectionId: String?,
        expectedMutationSeqId: Long?,
        expectedOperation: MutationOperation?,
    ) = withContext(ioDispatcher) {
        val now = clockNow()
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(taskId)
                if (existing == null) {
                    outboxDao.deleteForTask(taskId)
                    return@withTransaction
                }
                val currentMutations = outboxDao.getForTask(taskId)
                val matchesExpected = if (expectedMutationSeqId == null) {
                    expectedOperation == null || currentMutations.all { it.operation == expectedOperation }
                } else {
                    currentMutations.any { mutation ->
                        mutation.seqId == expectedMutationSeqId &&
                            (expectedOperation == null || mutation.operation == expectedOperation)
                    }
                }

                if (!matchesExpected) {
                    val normalizedEtag = EtagUtils.normalizeEtag(newEtag) ?: existing.task.etag
                    val resolvedHref = newRemoteHref ?: existing.task.remoteHref
                    val targetCollectionId = newCollectionId?.takeIf { it.isNotBlank() } ?: existing.task.collectionId
                    val hasDeleteTombstone = existing.task.syncState == SyncState.PENDING_DELETE ||
                        currentMutations.any { it.operation == MutationOperation.DELETE }

                    when {
                        hasDeleteTombstone -> {
                            val colliding = if (targetCollectionId != existing.task.collectionId) {
                                taskDao.getTaskByCollectionUidAndRecurrenceId(
                                    targetCollectionId,
                                    existing.task.uid,
                                    existing.task.recurrenceId,
                                )?.takeIf { it.task.id != existing.task.id }
                            } else {
                                null
                            }
                            if (colliding != null) {
                                taskDao.updateSyncMetadata(
                                    id = existing.task.id,
                                    syncState = existing.task.syncState,
                                    etag = normalizedEtag,
                                    remoteHref = resolvedHref,
                                    updatedAt = existing.task.updatedAt,
                                )
                            } else {
                                updateTaskMetadataPreservingReminders(
                                    existing = existing,
                                    targetCollectionId = targetCollectionId,
                                    syncState = SyncState.PENDING_DELETE,
                                    etag = normalizedEtag,
                                    remoteHref = resolvedHref,
                                    updatedAt = existing.task.updatedAt,
                                )
                            }
                            for (mutation in currentMutations) {
                                if (mutation.operation == MutationOperation.DELETE) {
                                    outboxDao.upsert(
                                        mutation.copy(
                                            collectionId = targetCollectionId,
                                            expectedEtag = normalizedEtag,
                                            remoteHref = resolvedHref,
                                        ),
                                    )
                                }
                            }
                        }
                        expectedOperation == MutationOperation.DELETE -> {
                            // Remote DELETE succeeded while a newer local import/create recreated the task locally.
                            val nextSyncState = if (existing.task.syncState == SyncState.CONFLICT) {
                                SyncState.CONFLICT
                            } else {
                                SyncState.PENDING_CREATE
                            }
                            updateTaskMetadataPreservingReminders(
                                existing = existing,
                                targetCollectionId = existing.task.collectionId,
                                syncState = nextSyncState,
                                etag = null,
                                remoteHref = null,
                                updatedAt = existing.task.updatedAt,
                            )
                            val updatedDomain = existing.toDomain().copy(
                                syncState = nextSyncState,
                                etag = null,
                                remoteHref = null,
                            )
                            val updatedPayloadJson = json.encodeToString(updatedDomain)
                            for (mutation in currentMutations) {
                                outboxDao.upsert(
                                    mutation.copy(
                                        operation = MutationOperation.CREATE,
                                        expectedEtag = null,
                                        remoteHref = null,
                                        payloadJson = updatedPayloadJson,
                                    ),
                                )
                            }
                        }
                        else -> {
                            // Newer local edit arrived while CREATE/UPDATE push was in-flight: preserve local edit
                            // as PENDING_UPDATE with the server's latest ETag/href/collectionId so next sync pushes it.
                            val nextSyncState = if (existing.task.syncState == SyncState.CONFLICT) {
                                SyncState.CONFLICT
                            } else {
                                SyncState.PENDING_UPDATE
                            }
                            val adopted = updateTaskMetadataPreservingReminders(
                                existing = existing,
                                targetCollectionId = targetCollectionId,
                                syncState = nextSyncState,
                                etag = normalizedEtag,
                                remoteHref = resolvedHref,
                                updatedAt = existing.task.updatedAt,
                            )
                            if (adopted) {
                                val updatedDomain = existing.toDomain().copy(
                                    collectionId = targetCollectionId,
                                    syncState = nextSyncState,
                                    etag = normalizedEtag,
                                    remoteHref = resolvedHref,
                                )
                                val updatedPayloadJson = json.encodeToString(updatedDomain)
                                for (mutation in currentMutations) {
                                    outboxDao.upsert(
                                        mutation.copy(
                                            collectionId = targetCollectionId,
                                            attemptedCreateHref = null,
                                            operation = MutationOperation.UPDATE,
                                            expectedEtag = normalizedEtag,
                                            remoteHref = resolvedHref,
                                            payloadJson = updatedPayloadJson,
                                        ),
                                    )
                                }
                            } else {
                                val errorMessage = "Task conflicts with an existing local change in the destination collection."
                                if (existing.task.collectionId == "local" &&
                                    resolvedHref != null &&
                                    (expectedOperation == MutationOperation.CREATE ||
                                        currentMutations.any { it.operation == MutationOperation.CREATE })
                                ) {
                                    preserveCommittedCreateOnDirtyCollision(
                                        existing = existing,
                                        currentMutations = currentMutations,
                                        targetCollectionId = targetCollectionId,
                                        normalizedEtag = normalizedEtag,
                                        resolvedHref = resolvedHref,
                                        errorMessage = errorMessage,
                                    )
                                } else {
                                    outboxDao.setLastErrorForTask(taskId, errorMessage)
                                }
                            }
                        }
                    }
                    return@withTransaction
                }

                if (existing.task.syncState == SyncState.PENDING_DELETE ||
                    expectedOperation == MutationOperation.DELETE
                ) {
                    collectionMoveDao.deleteDeferredMigration(taskId)
                    outboxDao.deleteForTask(taskId)
                    taskDao.deleteTaskById(taskId)
                } else {
                    val normalizedEtag = EtagUtils.normalizeEtag(newEtag) ?: existing.task.etag
                    val resolvedHref = newRemoteHref ?: existing.task.remoteHref
                    val targetCollectionId = newCollectionId?.takeIf { it.isNotBlank() } ?: existing.task.collectionId
                    val adopted = updateTaskMetadataPreservingReminders(
                        existing = existing,
                        targetCollectionId = targetCollectionId,
                        syncState = SyncState.SYNCED,
                        etag = normalizedEtag,
                        remoteHref = resolvedHref,
                        updatedAt = now,
                    )
                    if (adopted) {
                        collectionMoveDao.deleteDeferredMigration(taskId)
                        outboxDao.deleteForTask(taskId)
                    } else {
                        val errorMessage = "Task conflicts with an existing local change in the destination collection."
                        if (existing.task.collectionId == "local" &&
                            resolvedHref != null &&
                            (expectedOperation == MutationOperation.CREATE ||
                                currentMutations.any { it.operation == MutationOperation.CREATE })
                        ) {
                            preserveCommittedCreateOnDirtyCollision(
                                existing = existing,
                                currentMutations = currentMutations,
                                targetCollectionId = targetCollectionId,
                                normalizedEtag = normalizedEtag,
                                resolvedHref = resolvedHref,
                                errorMessage = errorMessage,
                            )
                        } else {
                            outboxDao.setLastErrorForTask(taskId, errorMessage)
                        }
                    }
                }
            }
        }
    }

    private suspend fun preserveCommittedCreateOnDirtyCollision(
        existing: org.aralozkaya.weardo.shared.data.db.TaskWithReminders,
        currentMutations: List<PendingMutationEntity>,
        targetCollectionId: String,
        normalizedEtag: String?,
        resolvedHref: String,
        errorMessage: String,
    ) {
        taskDao.updateSyncMetadata(
            id = existing.task.id,
            syncState = SyncState.CONFLICT,
            etag = normalizedEtag,
            remoteHref = resolvedHref,
            updatedAt = existing.task.updatedAt,
        )
        val updatedDomain = existing.toDomain().copy(
            collectionId = targetCollectionId,
            syncState = SyncState.CONFLICT,
            etag = normalizedEtag,
            remoteHref = resolvedHref,
        )
        val updatedPayloadJson = json.encodeToString(updatedDomain)
        for (mutation in currentMutations) {
            outboxDao.upsert(
                mutation.copy(
                    collectionId = targetCollectionId,
                    operation = MutationOperation.UPDATE,
                    expectedEtag = normalizedEtag,
                    remoteHref = resolvedHref,
                    attemptedCreateHref = null,
                    lastError = errorMessage,
                    payloadJson = updatedPayloadJson,
                ),
            )
        }
    }

    private suspend fun updateTaskMetadataPreservingReminders(
        existing: org.aralozkaya.weardo.shared.data.db.TaskWithReminders,
        targetCollectionId: String,
        syncState: SyncState,
        etag: String?,
        remoteHref: String?,
        updatedAt: Instant,
    ): Boolean {
        if (targetCollectionId != existing.task.collectionId) {
            val colliding = taskDao.getTaskByCollectionUidAndRecurrenceId(
                targetCollectionId,
                existing.task.uid,
                existing.task.recurrenceId,
            )
            if (colliding != null && colliding.task.id != existing.task.id) {
                val collidingHasPending = colliding.task.syncState != SyncState.SYNCED ||
                    outboxDao.getForTask(colliding.task.id).isNotEmpty()
                if (collidingHasPending) {
                    // Never delete a dirty colliding task or its pending outbox mutations.
                    // Keep the migrating task in its original collection and mark CONFLICT.
                    taskDao.updateSyncMetadata(
                        id = existing.task.id,
                        syncState = SyncState.CONFLICT,
                        etag = existing.task.etag,
                        remoteHref = existing.task.remoteHref,
                        updatedAt = existing.task.updatedAt,
                    )
                    return false
                }
                outboxDao.deleteForTask(colliding.task.id)
                taskDao.deleteTaskById(colliding.task.id)
            }
            taskDao.upsertTask(
                existing.task.copy(
                    collectionId = targetCollectionId,
                    syncState = syncState,
                    etag = etag,
                    remoteHref = remoteHref,
                    updatedAt = updatedAt,
                ),
            )
            if (existing.reminders.isNotEmpty()) {
                taskDao.upsertReminders(existing.reminders)
            }
        } else {
            taskDao.updateSyncMetadata(
                id = existing.task.id,
                syncState = syncState,
                etag = etag,
                remoteHref = remoteHref,
                updatedAt = updatedAt,
            )
        }
        return true
    }

    // Persist the destination before external I/O. If a DELETE races an uncertain write,
    // Room can retain a tombstone even if the process never sees a response.
    override suspend fun stagePendingCreate(
        taskId: String,
        seqId: Long,
        collectionId: String,
        attemptedHref: String,
    ): Boolean = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
                val create = outboxDao.getForTask(taskId).singleOrNull {
                    it.seqId == seqId && it.operation == MutationOperation.CREATE
                } ?: return@withTransaction false
                outboxDao.upsert(
                    create.copy(
                        collectionId = collectionId,
                        attemptedCreateHref = attemptedHref,
                        remoteHref = attemptedHref.takeIf { it.isNotBlank() } ?: create.remoteHref,
                    ),
                )
                true
            }
        }
    }

    override suspend fun stagePendingRecreation(
        taskId: String,
        seqId: Long,
        collectionId: String,
    ): StageRecreationResult = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(taskId)
                    ?: return@withTransaction StageRecreationResult.NOT_STAGED
                val update = outboxDao.getForTask(taskId).singleOrNull {
                    it.seqId == seqId && it.operation == MutationOperation.UPDATE
                } ?: return@withTransaction StageRecreationResult.NOT_STAGED
                if (collectionId != existing.task.collectionId) {
                    val colliding = taskDao.getTaskByCollectionUidAndRecurrenceId(
                        collectionId,
                        existing.task.uid,
                        existing.task.recurrenceId,
                    )?.takeIf { it.task.id != existing.task.id }
                    if (colliding != null) {
                        return@withTransaction StageRecreationResult.DESTINATION_OCCUPIED
                    }
                }
                val updatedPayloadJson = json.encodeToString(
                    existing.toDomain().copy(
                        collectionId = collectionId,
                        remoteHref = null,
                    ),
                )
                taskDao.updateCollectionAndHref(taskId, collectionId, null)
                outboxDao.upsert(
                    update.copy(
                        collectionId = collectionId,
                        operation = MutationOperation.CREATE,
                        remoteHref = null,
                        attemptedCreateHref = "",
                        payloadJson = updatedPayloadJson,
                    ),
                )
                StageRecreationResult.STAGED
            }
        }
    }

    override suspend fun recordCommittedProviderWriteForRetry(
        taskId: String,
        collectionId: String,
        remoteHref: String,
        errorMessage: String,
    ) = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(taskId) ?: return@withTransaction
                val currentMutations = outboxDao.getForTask(taskId)
                val hasDeleteTombstone = existing.task.syncState == SyncState.PENDING_DELETE ||
                    currentMutations.any { it.operation == MutationOperation.DELETE }
                if (hasDeleteTombstone) {
                    val colliding = if (collectionId != existing.task.collectionId) {
                        taskDao.getTaskByCollectionUidAndRecurrenceId(
                            collectionId,
                            existing.task.uid,
                            existing.task.recurrenceId,
                        )?.takeIf { it.task.id != existing.task.id }
                    } else {
                        null
                    }
                    if (colliding != null) {
                        taskDao.updateSyncMetadata(
                            id = existing.task.id,
                            syncState = existing.task.syncState,
                            etag = existing.task.etag,
                            remoteHref = remoteHref,
                            updatedAt = existing.task.updatedAt,
                        )
                    } else {
                        updateTaskMetadataPreservingReminders(
                            existing = existing,
                            targetCollectionId = collectionId,
                            syncState = SyncState.PENDING_DELETE,
                            etag = existing.task.etag,
                            remoteHref = remoteHref,
                            updatedAt = existing.task.updatedAt,
                        )
                    }
                    for (mutation in currentMutations) {
                        if (mutation.operation == MutationOperation.DELETE) {
                            outboxDao.upsert(
                                mutation.copy(
                                    collectionId = collectionId,
                                    remoteHref = remoteHref,
                                ),
                            )
                        }
                    }
                    return@withTransaction
                }

                val adopted = updateTaskMetadataPreservingReminders(
                    existing = existing,
                    targetCollectionId = collectionId,
                    syncState = SyncState.PENDING_UPDATE,
                    etag = existing.task.etag,
                    remoteHref = remoteHref,
                    updatedAt = existing.task.updatedAt,
                )
                if (adopted) {
                    val updatedDomain = existing.toDomain().copy(
                        collectionId = collectionId,
                        syncState = SyncState.PENDING_UPDATE,
                        remoteHref = remoteHref,
                    )
                    val updatedPayloadJson = json.encodeToString(updatedDomain)
                    for (mutation in currentMutations) {
                        outboxDao.upsert(
                            mutation.copy(
                                collectionId = collectionId,
                                operation = MutationOperation.UPDATE,
                                remoteHref = remoteHref,
                                attemptedCreateHref = null,
                                retryCount = mutation.retryCount + 1,
                                lastError = errorMessage,
                                payloadJson = updatedPayloadJson,
                            ),
                        )
                    }
                } else {
                    taskDao.updateSyncMetadata(
                        id = existing.task.id,
                        syncState = SyncState.CONFLICT,
                        etag = existing.task.etag,
                        remoteHref = remoteHref,
                        updatedAt = existing.task.updatedAt,
                    )
                    val collisionError =
                        "Task conflicts with an existing local change in the destination collection. ($errorMessage)"
                    val updatedDomain = existing.toDomain().copy(
                        collectionId = collectionId,
                        syncState = SyncState.CONFLICT,
                        remoteHref = remoteHref,
                    )
                    val updatedPayloadJson = json.encodeToString(updatedDomain)
                    for (mutation in currentMutations) {
                        outboxDao.upsert(
                            mutation.copy(
                                collectionId = collectionId,
                                operation = MutationOperation.UPDATE,
                                remoteHref = remoteHref,
                                attemptedCreateHref = null,
                                retryCount = mutation.retryCount + 1,
                                lastError = collisionError,
                                payloadJson = updatedPayloadJson,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun PendingMutationEntity.matchesExpectedMutation(expected: PendingMutation): Boolean =
        operation == expected.operation &&
            collectionId == expected.collectionId && (
            seqId == expected.seqId || (
                expected.operation == MutationOperation.CREATE &&
                    expected.attemptedCreateHref != null &&
                    attemptedCreateHref == expected.attemptedCreateHref
                )
            )

    override suspend fun recordRejectedCreateAttempt(
        taskId: String,
        expectedMutation: PendingMutation?,
        errorMessage: String,
        wasPreviouslyStaged: Boolean,
    ): Boolean = withContext(ioDispatcher) {
        val now = clockNow()
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(taskId)
                val currentMutations = outboxDao.getForTask(taskId)
                if (existing == null) {
                    return@withTransaction if (!wasPreviouslyStaged) {
                        outboxDao.deleteForTask(taskId)
                        true
                    } else {
                        false
                    }
                }
                val pendingDelete = currentMutations.lastOrNull { it.operation == MutationOperation.DELETE }
                if (existing.task.syncState == SyncState.PENDING_DELETE || pendingDelete != null) {
                    if (!wasPreviouslyStaged &&
                        pendingDelete != null &&
                        pendingDelete.remoteHref == null &&
                        pendingDelete.attemptedCreateHref != null
                    ) {
                        outboxDao.deleteForTask(taskId)
                        taskDao.deleteTaskById(taskId)
                        return@withTransaction true
                    }
                    taskDao.updateSyncMetadata(
                        id = taskId,
                        syncState = SyncState.CONFLICT,
                        etag = existing.task.etag,
                        remoteHref = existing.task.remoteHref,
                        updatedAt = now,
                    )
                    outboxDao.setLastErrorForTask(taskId, errorMessage)
                    return@withTransaction false
                }
                if (expectedMutation != null && currentMutations.none { it.matchesExpectedMutation(expectedMutation) }) {
                    return@withTransaction false
                }
                taskDao.updateSyncMetadata(
                    id = taskId,
                    syncState = SyncState.CONFLICT,
                    etag = existing.task.etag,
                    remoteHref = existing.task.remoteHref,
                    updatedAt = now,
                )
                if (!wasPreviouslyStaged) {
                    for (mut in currentMutations) {
                        val matches = mut.operation == MutationOperation.CREATE && (
                            expectedMutation == null || mut.matchesExpectedMutation(expectedMutation)
                            )
                        if (matches) {
                            outboxDao.upsert(mut.copy(attemptedCreateHref = null, lastError = errorMessage))
                        } else {
                            outboxDao.upsert(mut.copy(lastError = errorMessage))
                        }
                    }
                } else {
                    outboxDao.setLastErrorForTask(taskId, errorMessage)
                }
                false
            }
        }
    }

    override suspend fun recordNoWriteCreateFailure(
        taskId: String,
        expectedMutation: PendingMutation?,
        errorMessage: String,
        wasPreviouslyStaged: Boolean,
        incrementRetry: Boolean,
        retryable: Boolean,
    ): Boolean = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(taskId)
                val currentMutations = outboxDao.getForTask(taskId)
                if (existing == null) {
                    return@withTransaction if (!wasPreviouslyStaged) {
                        outboxDao.deleteForTask(taskId)
                        true
                    } else {
                        false
                    }
                }
                val pendingDelete = currentMutations.lastOrNull { it.operation == MutationOperation.DELETE }
                if (existing.task.syncState == SyncState.PENDING_DELETE || pendingDelete != null) {
                    if (!wasPreviouslyStaged &&
                        pendingDelete != null &&
                        pendingDelete.remoteHref == null &&
                        pendingDelete.attemptedCreateHref != null
                    ) {
                        outboxDao.deleteForTask(taskId)
                        taskDao.deleteTaskById(taskId)
                        return@withTransaction true
                    }
                    if (incrementRetry && pendingDelete != null) {
                        outboxDao.incrementRetry(pendingDelete.seqId, errorMessage)
                    } else {
                        outboxDao.setLastErrorForTask(taskId, errorMessage)
                    }
                    return@withTransaction false
                }
                if (expectedMutation != null && currentMutations.none { it.matchesExpectedMutation(expectedMutation) }) {
                    return@withTransaction false
                }
                if (retryable && !wasPreviouslyStaged && existing.task.syncState == SyncState.CONFLICT) {
                    taskDao.updateSyncMetadata(
                        id = taskId,
                        syncState = SyncState.PENDING_CREATE,
                        etag = existing.task.etag,
                        remoteHref = existing.task.remoteHref,
                        updatedAt = clockNow(),
                    )
                }
                for (mut in currentMutations) {
                    val matches = mut.operation == MutationOperation.CREATE && (
                        expectedMutation == null || mut.matchesExpectedMutation(expectedMutation)
                        )
                    val nextRetry = if (incrementRetry) mut.retryCount + 1 else mut.retryCount
                    if (matches && !wasPreviouslyStaged) {
                        outboxDao.upsert(
                            mut.copy(
                                collectionId = existing.task.collectionId,
                                attemptedCreateHref = null,
                                retryCount = nextRetry,
                                lastError = errorMessage,
                            ),
                        )
                    } else {
                        outboxDao.upsert(
                            mut.copy(
                                retryCount = nextRetry,
                                lastError = errorMessage,
                            ),
                        )
                    }
                }
                false
            }
        }
    }

    override suspend fun markMutationConflict(
        taskId: String,
        errorMessage: String?,
        expectedMutation: PendingMutation?,
        clearStagedCreate: Boolean,
    ): Boolean = withContext(ioDispatcher) {
        val now = clockNow()
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(taskId) ?: return@withTransaction false
                val currentMutations = outboxDao.getForTask(taskId)
                if (expectedMutation != null && currentMutations.none { it.matchesExpectedMutation(expectedMutation) }) {
                    return@withTransaction false
                }
                taskDao.updateSyncMetadata(
                    id = taskId,
                    syncState = SyncState.CONFLICT,
                    etag = existing.task.etag,
                    remoteHref = existing.task.remoteHref,
                    updatedAt = now,
                )
                if (clearStagedCreate) {
                    for (mut in currentMutations) {
                        val matches = mut.operation == MutationOperation.CREATE && (
                            expectedMutation == null || mut.matchesExpectedMutation(expectedMutation)
                            )
                        if (matches) {
                            outboxDao.upsert(mut.copy(attemptedCreateHref = null, lastError = errorMessage))
                        } else {
                            outboxDao.upsert(mut.copy(lastError = errorMessage))
                        }
                    }
                } else {
                    outboxDao.setLastErrorForTask(taskId, errorMessage)
                }
                true
            }
        }
    }

    override suspend fun markMutationRetry(seqId: Long, errorMessage: String?) =
        withContext(ioDispatcher) {
            outboxDao.incrementRetry(seqId, errorMessage)
        }

    override suspend fun ensurePendingDeleteTombstone(task: TodoTask) = withContext(ioDispatcher) {
        val now = clockNow()
        accountWrites.write {
            database.withTransaction {
                if (taskDao.getTaskById(task.id) != null) {
                    return@withTransaction
                }
                if (task.uid.isNotBlank() &&
                    taskDao.getTaskByCollectionUidAndRecurrenceId(
                        task.collectionId,
                        task.uid,
                        task.recurrenceId.orEmpty(),
                    ) != null
                ) {
                    return@withTransaction
                }
                val normalizedEtag = EtagUtils.normalizeEtag(task.etag)
                if (task.uid.isNotBlank() && task.collectionId != "local") {
                    val localRow = taskDao.getTaskByCollectionUidAndRecurrenceId(
                        "local",
                        task.uid,
                        task.recurrenceId.orEmpty(),
                    )
                    if (localRow != null) {
                        if (localRow.task.syncState != SyncState.PENDING_DELETE) {
                            return@withTransaction
                        }
                        val migratedEtag = normalizedEtag ?: localRow.task.etag
                        val migratedHref = task.remoteHref ?: localRow.task.remoteHref
                        updateTaskMetadataPreservingReminders(
                            existing = localRow,
                            targetCollectionId = task.collectionId,
                            syncState = SyncState.PENDING_DELETE,
                            etag = migratedEtag,
                            remoteHref = migratedHref,
                            updatedAt = now,
                        )
                        val deleteMutations = outboxDao.getForTask(localRow.task.id)
                            .filter { it.operation == MutationOperation.DELETE }
                        if (deleteMutations.isNotEmpty()) {
                            for (mutation in deleteMutations) {
                                outboxDao.upsert(
                                    mutation.copy(
                                        collectionId = task.collectionId,
                                        expectedEtag = migratedEtag,
                                        remoteHref = migratedHref,
                                    ),
                                )
                            }
                        } else {
                            outboxDao.upsert(
                                PendingMutationEntity(
                                    taskId = localRow.task.id,
                                    taskUid = localRow.task.uid,
                                    collectionId = task.collectionId,
                                    operation = MutationOperation.DELETE,
                                    expectedEtag = migratedEtag,
                                    remoteHref = migratedHref,
                                    payloadJson = null,
                                    createdAt = now,
                                ),
                            )
                        }
                        return@withTransaction
                    }
                }
                val tombstoned = task.copy(
                    syncState = SyncState.PENDING_DELETE,
                    etag = normalizedEtag,
                    reminders = emptyList(),
                    updatedAt = now,
                )
                taskDao.upsertTask(tombstoned.toEntity())
                outboxDao.deleteForTask(task.id)
                outboxDao.upsert(
                    PendingMutationEntity(
                        taskId = task.id,
                        taskUid = task.uid,
                        collectionId = task.collectionId,
                        operation = MutationOperation.DELETE,
                        expectedEtag = normalizedEtag,
                        remoteHref = task.remoteHref,
                        payloadJson = null,
                        createdAt = now,
                    ),
                )
            }
        }
    }

    override suspend fun migrateLocalTaskToRemoteCollection(
        taskId: String,
        targetCollectionId: String,
        remoteEtag: String?,
        remoteHref: String?,
    ) = withContext(ioDispatcher) {
        if (targetCollectionId.isBlank() || targetCollectionId == "local") {
            return@withContext
        }
        val now = clockNow()
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(taskId) ?: return@withTransaction
                if (existing.task.collectionId != "local") {
                    return@withTransaction
                }
                val currentMutations = outboxDao.getForTask(taskId)
                val hasDeleteTombstone = existing.task.syncState == SyncState.PENDING_DELETE ||
                    currentMutations.any { it.operation == MutationOperation.DELETE }
                if (hasDeleteTombstone) {
                    return@withTransaction
                }
                val normalizedEtag = EtagUtils.normalizeEtag(remoteEtag) ?: existing.task.etag
                val resolvedHref = remoteHref ?: existing.task.remoteHref
                val nextSyncState = if (existing.task.syncState == SyncState.CONFLICT) {
                    SyncState.CONFLICT
                } else {
                    SyncState.PENDING_UPDATE
                }
                updateTaskMetadataPreservingReminders(
                    existing = existing,
                    targetCollectionId = targetCollectionId,
                    syncState = nextSyncState,
                    etag = normalizedEtag,
                    remoteHref = resolvedHref,
                    updatedAt = existing.task.updatedAt,
                )
                val updatedDomain = existing.toDomain().copy(
                    collectionId = targetCollectionId,
                    syncState = nextSyncState,
                    etag = normalizedEtag,
                    remoteHref = resolvedHref,
                )
                val updatedPayloadJson = json.encodeToString(updatedDomain)
                if (currentMutations.isNotEmpty()) {
                    for (mutation in currentMutations) {
                        outboxDao.upsert(
                            mutation.copy(
                                collectionId = targetCollectionId,
                                operation = MutationOperation.UPDATE,
                                expectedEtag = normalizedEtag,
                                remoteHref = resolvedHref,
                                payloadJson = updatedPayloadJson,
                            ),
                        )
                    }
                } else {
                    outboxDao.upsert(
                        PendingMutationEntity(
                            taskId = taskId,
                            taskUid = existing.task.uid,
                            collectionId = targetCollectionId,
                            operation = MutationOperation.UPDATE,
                            expectedEtag = normalizedEtag,
                            remoteHref = resolvedHref,
                            payloadJson = updatedPayloadJson,
                            createdAt = now,
                        ),
                    )
                }
            }
        }
    }

    override suspend fun reconcileLocalTaskWithSnapshotMatch(
        taskId: String,
        targetCollectionId: String,
        remoteEtag: String?,
        remoteHref: String?,
        isReflected: (TodoTask) -> Boolean,
    ) = withContext(ioDispatcher) {
        if (targetCollectionId.isBlank() || targetCollectionId == "local") {
            return@withContext
        }
        val now = clockNow()
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(taskId) ?: return@withTransaction
                if (existing.task.collectionId != "local") {
                    return@withTransaction
                }
                val currentMutations = outboxDao.getForTask(taskId)
                val hasDeleteTombstone = existing.task.syncState == SyncState.PENDING_DELETE ||
                    currentMutations.any { it.operation == MutationOperation.DELETE }
                if (hasDeleteTombstone) {
                    return@withTransaction
                }
                val currentDomain = existing.toDomain()
                val reflected = isReflected(currentDomain)
                val normalizedEtag = EtagUtils.normalizeEtag(remoteEtag) ?: existing.task.etag
                val resolvedHref = remoteHref ?: existing.task.remoteHref
                if ((currentMutations.isEmpty() && existing.task.syncState == SyncState.SYNCED) ||
                    (existing.task.syncState != SyncState.CONFLICT && reflected)
                ) {
                    val adopted = updateTaskMetadataPreservingReminders(
                        existing = existing,
                        targetCollectionId = targetCollectionId,
                        syncState = SyncState.SYNCED,
                        etag = normalizedEtag,
                        remoteHref = resolvedHref,
                        updatedAt = now,
                    )
                    if (adopted) {
                        collectionMoveDao.deleteDeferredMigration(taskId)
                        outboxDao.deleteForTask(taskId)
                    } else {
                        val errorMessage = "Task conflicts with an existing local change in the destination collection."
                        if (resolvedHref != null && currentMutations.any { it.operation == MutationOperation.CREATE }) {
                            preserveCommittedCreateOnDirtyCollision(
                                existing = existing,
                                currentMutations = currentMutations,
                                targetCollectionId = targetCollectionId,
                                normalizedEtag = normalizedEtag,
                                resolvedHref = resolvedHref,
                                errorMessage = errorMessage,
                            )
                        } else {
                            outboxDao.setLastErrorForTask(taskId, errorMessage)
                        }
                    }
                } else {
                    val nextSyncState = if (existing.task.syncState == SyncState.CONFLICT) {
                        SyncState.CONFLICT
                    } else {
                        SyncState.PENDING_UPDATE
                    }
                    val adopted = updateTaskMetadataPreservingReminders(
                        existing = existing,
                        targetCollectionId = targetCollectionId,
                        syncState = nextSyncState,
                        etag = normalizedEtag,
                        remoteHref = resolvedHref,
                        updatedAt = existing.task.updatedAt,
                    )
                    if (adopted) {
                        val updatedDomain = currentDomain.copy(
                            collectionId = targetCollectionId,
                            syncState = nextSyncState,
                            etag = normalizedEtag,
                            remoteHref = resolvedHref,
                        )
                        val updatedPayloadJson = json.encodeToString(updatedDomain)
                        if (currentMutations.isNotEmpty()) {
                            for (mutation in currentMutations) {
                                outboxDao.upsert(
                                    mutation.copy(
                                        collectionId = targetCollectionId,
                                        operation = MutationOperation.UPDATE,
                                        expectedEtag = normalizedEtag,
                                        remoteHref = resolvedHref,
                                        payloadJson = updatedPayloadJson,
                                    ),
                                )
                            }
                        } else {
                            outboxDao.upsert(
                                PendingMutationEntity(
                                    taskId = taskId,
                                    taskUid = existing.task.uid,
                                    collectionId = targetCollectionId,
                                    operation = MutationOperation.UPDATE,
                                    expectedEtag = normalizedEtag,
                                    remoteHref = resolvedHref,
                                    payloadJson = updatedPayloadJson,
                                    createdAt = now,
                                ),
                            )
                        }
                    } else {
                        val errorMessage = "Task conflicts with an existing local change in the destination collection."
                        if (resolvedHref != null && currentMutations.any { it.operation == MutationOperation.CREATE }) {
                            preserveCommittedCreateOnDirtyCollision(
                                existing = existing,
                                currentMutations = currentMutations,
                                targetCollectionId = targetCollectionId,
                                normalizedEtag = normalizedEtag,
                                resolvedHref = resolvedHref,
                                errorMessage = errorMessage,
                            )
                        } else {
                            outboxDao.setLastErrorForTask(taskId, errorMessage)
                        }
                    }
                }
            }
        }
    }

    override suspend fun acceptServerConflictResolution(
        taskId: String,
        expectedUpdatedAt: Instant,
        expectedMutationSeqIds: Set<Long>,
        collectionId: String,
        remoteTask: TodoTask?,
    ): Boolean = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
                val existing = taskDao.getTaskById(taskId) ?: return@withTransaction false
                val currentMutations = outboxDao.getForTask(taskId)
                val currentSeqIds = currentMutations.map { it.seqId }.toSet()
                if (existing.task.syncState != SyncState.CONFLICT ||
                    existing.task.updatedAt != expectedUpdatedAt ||
                    currentSeqIds != expectedMutationSeqIds
                ) {
                    return@withTransaction false
                }
                if (remoteTask != null) {
                    val colliding = taskDao.getTaskByCollectionUidAndRecurrenceId(
                        collectionId,
                        remoteTask.uid,
                        remoteTask.recurrenceId.orEmpty(),
                    )
                    if (colliding != null && colliding.task.id != taskId) {
                        val collidingHasPending = colliding.task.syncState != SyncState.SYNCED ||
                            outboxDao.getForTask(colliding.task.id).isNotEmpty()
                        if (collidingHasPending) {
                            // Preserve dirty destination task, its reminders, and its outbox.
                            return@withTransaction false
                        }
                        outboxDao.deleteForTask(colliding.task.id)
                        taskDao.deleteTaskById(colliding.task.id)
                    }
                }
                collectionMoveDao.deleteDeferredMigration(taskId)
                outboxDao.deleteForTask(taskId)
                if (remoteTask == null) {
                    taskDao.deleteTaskById(taskId)
                } else {
                    val safeReminders = resolveReminderIds(taskId, remoteTask.reminders)
                    val resolved = remoteTask.copy(
                        id = taskId,
                        collectionId = collectionId,
                        priority = TaskValidation.clampPriority(remoteTask.priority),
                        percentComplete = TaskValidation.clampPercentComplete(remoteTask.percentComplete),
                        categories = TaskValidation.sanitizeCategories(remoteTask.categories),
                        parentUid = TaskValidation.sanitizeParentUid(remoteTask.uid, remoteTask.parentUid),
                        reminders = safeReminders,
                        etag = EtagUtils.normalizeEtag(remoteTask.etag),
                        syncState = SyncState.SYNCED,
                    )
                    taskDao.upsertTask(resolved.toEntity())
                    taskDao.deleteRemindersForTask(taskId)
                    if (resolved.reminders.isNotEmpty()) {
                        taskDao.upsertReminders(resolved.reminders.map { it.toEntity(taskId) })
                    }
                }
                true
            }
        }
    }

    override suspend fun migrateCollectionUrl(
        oldCollectionId: String,
        newCollectionId: String,
        rebaseHref: (String?) -> String?,
        verifiedMembers: List<TodoTask>,
    ) = migrateCollectionUrls(
        listOf(
            CollectionMigration(
                oldCollectionId = oldCollectionId,
                newCollectionId = newCollectionId,
                rebaseHref = rebaseHref,
                verifiedMembers = verifiedMembers,
            ),
        ),
    )

    override suspend fun getAppliedCollectionMoveIds(moveIds: Collection<String>): Set<String> =
        withContext(ioDispatcher) {
            val filtered = moveIds.filter { it.isNotBlank() }.distinct()
            if (filtered.isEmpty()) return@withContext emptySet()
            collectionMoveDao.getAppliedMoveIds(filtered).toSet()
        }

    override suspend fun getDirectoryAppliedCollectionMoveIds(moveIds: Collection<String>): Set<String> =
        withContext(ioDispatcher) {
            val filtered = moveIds.filter { it.isNotBlank() }.distinct()
            if (filtered.isEmpty()) return@withContext emptySet()
            collectionMoveDao.getDirectoryAppliedMoveIds(filtered).toSet()
        }

    override suspend fun markCollectionMoveDirectoriesApplied(moveIds: Collection<String>) =
        withContext(ioDispatcher) {
            val filtered = moveIds.filter { it.isNotBlank() }.distinct()
            if (filtered.isEmpty()) return@withContext
            collectionMoveDao.markDirectoriesApplied(filtered)
        }

    override suspend fun getDeferredCollectionMigration(taskId: String): DeferredCollectionMigration? =
        withContext(ioDispatcher) {
            collectionMoveDao.getDeferredMigration(taskId)?.let {
                DeferredCollectionMigration(
                    taskId = it.taskId,
                    oldCollectionId = it.oldCollectionId,
                    newCollectionId = it.newCollectionId,
                )
            }
        }

    override suspend fun resolveDeferredCollectionMigration(
        taskId: String,
        targetCollectionId: String,
        rebaseHref: (String?) -> String?,
        verifiedMembers: List<TodoTask>,
    ): Boolean = withContext(ioDispatcher) {
        if (targetCollectionId.isBlank()) return@withContext false
        accountWrites.write {
            database.withTransaction {
                val deferred = collectionMoveDao.getDeferredMigration(taskId) ?: return@withTransaction true
                val row = taskDao.getTaskById(taskId) ?: run {
                    collectionMoveDao.deleteDeferredMigration(taskId)
                    return@withTransaction false
                }
                val colliding = taskDao.getTaskByCollectionUidAndRecurrenceId(
                    targetCollectionId,
                    row.task.uid,
                    row.task.recurrenceId,
                )?.takeIf { it.task.id != row.task.id }
                if (colliding != null) {
                    val collidingHasPending = colliding.task.syncState != SyncState.SYNCED ||
                        outboxDao.getForTask(colliding.task.id).isNotEmpty()
                    if (collidingHasPending) {
                        return@withTransaction false
                    }
                    outboxDao.deleteForTask(colliding.task.id)
                    taskDao.deleteTaskById(colliding.task.id)
                }
                if (row.task.collectionId == deferred.oldCollectionId) {
                    taskDao.updateCollectionAndHref(
                        id = row.task.id,
                        collectionId = targetCollectionId,
                        remoteHref = rebaseHref(row.task.remoteHref),
                    )
                }
                fun updatePayloadJson(raw: String?, remoteHref: String?): String? =
                    raw?.let { text ->
                        runCatching { json.decodeFromString<TodoTask>(text) }.getOrNull()?.let { decoded ->
                            val updatedPayload = decoded.copy(
                                collectionId = if (decoded.collectionId == deferred.oldCollectionId) targetCollectionId else decoded.collectionId,
                                remoteHref = remoteHref,
                            )
                            json.encodeToString(updatedPayload)
                        } ?: text
                    }
                for (mut in outboxDao.getForTask(taskId)) {
                    if (mut.collectionId != deferred.oldCollectionId) continue
                    val rebasedMutHref = rebaseHref(mut.remoteHref)
                    val rebasedAttemptedHref = mut.attemptedCreateHref?.let { existingHref ->
                        if (existingHref.isBlank()) existingHref else rebaseHref(existingHref)
                    }
                    outboxDao.upsert(
                        mut.copy(
                            collectionId = targetCollectionId,
                            remoteHref = rebasedMutHref,
                            attemptedCreateHref = rebasedAttemptedHref,
                            payloadJson = updatePayloadJson(mut.payloadJson, rebasedMutHref),
                        ),
                    )
                }
                collectionMoveDao.deleteDeferredMigration(taskId)
                true
            }
        }
    }

    override suspend fun migrateCollectionUrls(
        migrations: List<CollectionMigration>,
    ) = withContext(ioDispatcher) {
        val valid = migrations
            .filter { it.oldCollectionId.isNotBlank() && it.newCollectionId.isNotBlank() && it.oldCollectionId != it.newCollectionId }
            .associateBy { it.oldCollectionId }
            .values
            .toList()
        if (valid.isEmpty()) return@withContext

        val byOld = valid.associateBy { it.oldCollectionId }
        val cycleOldIds = LinkedHashSet<String>()
        for (start in byOld.keys) {
            var current = start
            val visited = LinkedHashSet<String>()
            while (current in byOld) {
                if (!visited.add(current)) {
                    if (current == start) cycleOldIds.add(start)
                    break
                }
                current = byOld.getValue(current).newCollectionId
            }
        }
        val orderedMigrations = ArrayList<CollectionMigration>(valid.size)
        val placedOldIds = HashSet<String>()
        for (migration in valid) {
            if (migration.oldCollectionId in cycleOldIds) {
                orderedMigrations.add(migration)
                placedOldIds.add(migration.oldCollectionId)
            }
        }
        val remaining = valid.filter { it.oldCollectionId !in cycleOldIds }.toMutableList()
        while (remaining.isNotEmpty()) {
            val ready = remaining.filter { it.newCollectionId !in byOld || it.newCollectionId in placedOldIds }
            val batch = ready.ifEmpty { listOf(remaining.first()) }
            for (migration in batch) {
                orderedMigrations.add(migration)
                placedOldIds.add(migration.oldCollectionId)
                remaining.remove(migration)
            }
        }

        accountWrites.write {
            database.withTransaction {
                val candidateMoveIds = orderedMigrations.mapNotNull { it.moveId?.takeIf { id -> id.isNotBlank() } }
                val alreadyApplied = if (candidateMoveIds.isEmpty()) {
                    emptySet()
                } else {
                    collectionMoveDao.getAppliedMoveIds(candidateMoveIds).toSet()
                }
                val pendingMigrations = orderedMigrations.filter {
                    it.moveId.isNullOrBlank() || it.moveId !in alreadyApplied
                }
                if (pendingMigrations.isEmpty()) return@withTransaction

                val existingDeferredSnapshot = collectionMoveDao.getAllDeferredMigrations()
                val allPendingSnapshot = outboxDao.getAllOrdered()
                val pendingByTaskId = allPendingSnapshot.groupBy { it.taskId }
                val snapshotTasksByOld = LinkedHashMap<String, List<org.aralozkaya.weardo.shared.data.db.TaskWithReminders>>(pendingMigrations.size)
                val snapshotMutationsByOld = LinkedHashMap<String, List<PendingMutationEntity>>(pendingMigrations.size)
                for (migration in pendingMigrations) {
                    snapshotTasksByOld[migration.oldCollectionId] = taskDao.getAllTasksForCollection(migration.oldCollectionId)
                    snapshotMutationsByOld[migration.oldCollectionId] = allPendingSnapshot.filter { it.collectionId == migration.oldCollectionId }
                }

                // Phase 1: evacuate every source collection into a unique staging collection so
                // swaps/cycles and feeders all read from the same pre-migration snapshot.
                val stagePrefix = "__weardo_move_stage__${UUID.randomUUID()}__"
                for ((index, migration) in pendingMigrations.withIndex()) {
                    val stageCol = "$stagePrefix$index"
                    for (row in snapshotTasksByOld[migration.oldCollectionId].orEmpty()) {
                        taskDao.updateCollectionAndHref(row.task.id, stageCol, row.task.remoteHref)
                    }
                }

                val conflictReason = "Calendar moved; verify task before syncing."
                val collisionDeferredReason = "Calendar moved; resolve conflicting local task in destination first."

                // Phase 2: place each staged collection into its own composed destination.
                for (migration in pendingMigrations) {
                    val oldCollectionId = migration.oldCollectionId
                    val newCollectionId = migration.newCollectionId
                    val rebaseHref = migration.rebaseHref
                    val oldTasks = snapshotTasksByOld[oldCollectionId].orEmpty()
                    val oldMutations = snapshotMutationsByOld[oldCollectionId].orEmpty()
                    val verifiedByKey = migration.verifiedMembers
                        .filter { it.uid.isNotBlank() }
                        .groupBy { it.uid to it.recurrenceId.orEmpty() }
                    val migratedTaskIds = mutableSetOf<String>()
                    val unmigratedTaskIds = mutableSetOf<String>()
                    val conflictHrefByTaskId = mutableMapOf<String, String?>()

                    fun findUniqueUidMatch(uid: String, recurrenceId: String?): TodoTask? =
                        verifiedByKey[uid to recurrenceId.orEmpty()]?.singleOrNull()

                    fun updatePayloadJson(raw: String?, collectionId: String, remoteHref: String?): String? =
                        raw?.let { text ->
                            runCatching { json.decodeFromString<TodoTask>(text) }.getOrNull()?.let { decoded ->
                                val updatedPayload = decoded.copy(
                                    collectionId = if (decoded.collectionId == oldCollectionId) collectionId else decoded.collectionId,
                                    remoteHref = remoteHref,
                                )
                                json.encodeToString(updatedPayload)
                            } ?: text
                        }

                    suspend fun migrateDirtyRow(
                        row: org.aralozkaya.weardo.shared.data.db.TaskWithReminders,
                        rowPending: List<PendingMutationEntity>,
                    ) {
                        // Never auto-transfer write authority across a redirect based on UID/ETag/href alone:
                        // always require explicit user conflict resolution before writing to newCollectionId.
                        val isUnstagedCreate = row.task.syncState == SyncState.PENDING_CREATE &&
                            rowPending.all { it.operation == MutationOperation.CREATE && it.attemptedCreateHref.isNullOrBlank() }
                        val isDelete = row.task.syncState == SyncState.PENDING_DELETE ||
                            rowPending.any { it.operation == MutationOperation.DELETE }
                        val rowExpectedHref = rowPending.lastOrNull { it.operation == MutationOperation.DELETE }
                            ?.let { it.remoteHref?.takeIf { h -> h.isNotBlank() } ?: it.attemptedCreateHref?.takeIf { h -> h.isNotBlank() } }
                            ?: row.task.remoteHref
                        val conflictHref = if (isDelete) {
                            rebaseHref(rowExpectedHref)
                        } else if (isUnstagedCreate) {
                            null
                        } else {
                            findUniqueUidMatch(row.task.uid, row.task.recurrenceId)?.remoteHref
                        }
                        taskDao.updateCollectionAndHref(row.task.id, newCollectionId, conflictHref)
                        taskDao.updateSyncMetadata(
                            id = row.task.id,
                            syncState = SyncState.CONFLICT,
                            etag = null,
                            remoteHref = conflictHref,
                            updatedAt = row.task.updatedAt,
                        )
                        migratedTaskIds += row.task.id
                        conflictHrefByTaskId[row.task.id] = conflictHref
                    }

                    for (row in oldTasks) {
                        val colliding = taskDao.getTaskByCollectionUidAndRecurrenceId(
                            newCollectionId,
                            row.task.uid,
                            row.task.recurrenceId,
                        )?.takeIf { it.task.id != row.task.id }
                        val rowPending = pendingByTaskId[row.task.id].orEmpty()
                        val rowHasPending = row.task.syncState != SyncState.SYNCED || rowPending.isNotEmpty()
                        val rebasedHref = rebaseHref(row.task.remoteHref)
                        if (colliding == null) {
                            if (!rowHasPending) {
                                taskDao.updateCollectionAndHref(row.task.id, newCollectionId, rebasedHref)
                                migratedTaskIds += row.task.id
                            } else {
                                migrateDirtyRow(row, rowPending)
                            }
                        } else {
                            val collidingHasPending = colliding.task.syncState != SyncState.SYNCED ||
                                outboxDao.getForTask(colliding.task.id).isNotEmpty()
                            when {
                                !rowHasPending -> taskDao.deleteTaskById(row.task.id)
                                !collidingHasPending -> {
                                    outboxDao.deleteForTask(colliding.task.id)
                                    taskDao.deleteTaskById(colliding.task.id)
                                    migrateDirtyRow(row, rowPending)
                                }
                                else -> {
                                    // Restore the unmigrated colliding row out of staging back to oldCollectionId.
                                    taskDao.updateCollectionAndHref(row.task.id, oldCollectionId, row.task.remoteHref)
                                    taskDao.updateSyncMetadata(
                                        id = row.task.id,
                                        syncState = SyncState.CONFLICT,
                                        etag = null,
                                        remoteHref = row.task.remoteHref,
                                        updatedAt = row.task.updatedAt,
                                    )
                                    collectionMoveDao.upsertDeferredMigration(
                                        DeferredCollectionMigrationEntity(
                                            taskId = row.task.id,
                                            oldCollectionId = oldCollectionId,
                                            newCollectionId = newCollectionId,
                                        ),
                                    )
                                    outboxDao.setLastErrorForTask(row.task.id, collisionDeferredReason)
                                    unmigratedTaskIds += row.task.id
                                }
                            }
                        }
                    }

                    for (mut in oldMutations) {
                        if (mut.taskId in unmigratedTaskIds) continue
                        val rebasedAttemptedHref = mut.attemptedCreateHref?.let { existingHref ->
                            if (existingHref.isBlank()) existingHref else rebaseHref(existingHref)
                        }
                        if (mut.taskId in conflictHrefByTaskId) {
                            val conflictHref = conflictHrefByTaskId[mut.taskId]
                            outboxDao.upsert(
                                mut.copy(
                                    collectionId = newCollectionId,
                                    remoteHref = conflictHref,
                                    expectedEtag = null,
                                    attemptedCreateHref = rebasedAttemptedHref,
                                    lastError = conflictReason,
                                    payloadJson = updatePayloadJson(mut.payloadJson, newCollectionId, conflictHref),
                                ),
                            )
                        } else {
                            // Local-only draft (collectionId == "local") or orphaned outbox row bound to oldCollectionId.
                            val localRow = taskDao.getTaskById(mut.taskId)
                            if (localRow != null) {
                                val collidingInTarget = taskDao.getTaskByCollectionUidAndRecurrenceId(
                                    newCollectionId,
                                    localRow.task.uid,
                                    localRow.task.recurrenceId,
                                )?.takeIf { it.task.id != localRow.task.id }
                                val collidingHasPending = collidingInTarget != null && (
                                    collidingInTarget.task.syncState != SyncState.SYNCED ||
                                        outboxDao.getForTask(collidingInTarget.task.id).isNotEmpty()
                                    )
                                if (collidingHasPending) {
                                    taskDao.updateSyncMetadata(
                                        id = localRow.task.id,
                                        syncState = SyncState.CONFLICT,
                                        etag = localRow.task.etag,
                                        remoteHref = localRow.task.remoteHref,
                                        updatedAt = localRow.task.updatedAt,
                                    )
                                    collectionMoveDao.upsertDeferredMigration(
                                        DeferredCollectionMigrationEntity(
                                            taskId = localRow.task.id,
                                            oldCollectionId = oldCollectionId,
                                            newCollectionId = newCollectionId,
                                        ),
                                    )
                                    outboxDao.setLastErrorForTask(localRow.task.id, collisionDeferredReason)
                                    continue
                                }
                            }
                            val taskPending = pendingByTaskId[mut.taskId].orEmpty()
                            val isUnstagedCreate = mut.operation == MutationOperation.CREATE &&
                                mut.attemptedCreateHref.isNullOrBlank() &&
                                (localRow == null || localRow.task.syncState == SyncState.PENDING_CREATE) &&
                                taskPending.all { it.operation == MutationOperation.CREATE && it.attemptedCreateHref.isNullOrBlank() }
                            val uid = localRow?.task?.uid ?: mut.taskUid
                            val recId = localRow?.task?.recurrenceId
                            val isDelete = mut.operation == MutationOperation.DELETE ||
                                localRow?.task?.syncState == SyncState.PENDING_DELETE ||
                                taskPending.any { it.operation == MutationOperation.DELETE }
                            val rawDeleteHref = mut.remoteHref?.takeIf { it.isNotBlank() }
                                ?: mut.attemptedCreateHref?.takeIf { it.isNotBlank() }
                                ?: localRow?.task?.remoteHref?.takeIf { it.isNotBlank() }
                            val conflictHref = if (isDelete) {
                                rebaseHref(rawDeleteHref)
                            } else if (isUnstagedCreate) {
                                null
                            } else {
                                findUniqueUidMatch(uid, recId)?.remoteHref
                            }
                            outboxDao.upsert(
                                mut.copy(
                                    collectionId = newCollectionId,
                                    remoteHref = conflictHref,
                                    expectedEtag = null,
                                    attemptedCreateHref = rebasedAttemptedHref,
                                    lastError = conflictReason,
                                    payloadJson = updatePayloadJson(mut.payloadJson, newCollectionId, conflictHref),
                                ),
                            )
                            if (localRow != null) {
                                taskDao.updateSyncMetadata(
                                    id = localRow.task.id,
                                    syncState = SyncState.CONFLICT,
                                    etag = null,
                                    remoteHref = conflictHref,
                                    updatedAt = localRow.task.updatedAt,
                                )
                            }
                        }
                    }
                }

                // Compose previously deferred colliding migrations forward through this batch.
                val moveMap = pendingMigrations.associate { it.oldCollectionId to it.newCollectionId }
                for (deferred in existingDeferredSnapshot) {
                    val nextDest = moveMap[deferred.newCollectionId] ?: continue
                    if (nextDest == deferred.oldCollectionId) {
                        collectionMoveDao.deleteDeferredMigration(deferred.taskId)
                    } else {
                        collectionMoveDao.upsertDeferredMigration(deferred.copy(newCollectionId = nextDest))
                    }
                }

                val appliedAt = clockNow().toEpochMilli()
                val appliedMoves = pendingMigrations
                    .mapNotNull { it.moveId?.takeIf { id -> id.isNotBlank() } }
                    .distinct()
                    .map { AppliedCollectionMoveEntity(moveId = it, appliedAtEpochMs = appliedAt) }
                if (appliedMoves.isNotEmpty()) {
                    collectionMoveDao.insertAppliedMoves(appliedMoves)
                }
            }
        }
    }

    override suspend fun applyRemoteSyncResult(
        collectionId: String,
        remoteTasks: List<TodoTask>,
        deleteMissingSyncedTasks: Boolean,
    ) = withContext(ioDispatcher) {
        accountWrites.write {
            database.withTransaction {
            val existingLocal = taskDao.getAllTasksForCollection(collectionId)
            val localByKey = existingLocal.associateBy { it.task.uid to it.task.recurrenceId }
            val pendingByTaskId = outboxDao.getAllOrdered().groupBy { it.taskId }
            val localTombstonesByKey = if (collectionId != "local") {
                taskDao.getAllTasksForCollection("local")
                    .filter { row ->
                        val rowMutations = pendingByTaskId[row.task.id].orEmpty()
                        val deleteMutations = rowMutations.filter { it.operation == MutationOperation.DELETE }
                        val isTombstone = row.task.syncState == SyncState.PENDING_DELETE || deleteMutations.isNotEmpty()
                        if (!isTombstone) {
                            false
                        } else {
                            val boundDestinations = deleteMutations
                                .map { it.collectionId }
                                .filter { it.isNotBlank() && it != "local" }
                                .toSet()
                            // Bound tombstones suppress only their target collection; unbound ones still suppress all remote lists.
                            boundDestinations.isEmpty() || collectionId in boundDestinations
                        }
                    }
                    .associateBy { it.task.uid to it.task.recurrenceId }
            } else {
                emptyMap()
            }
            val remoteKeys = HashSet<Pair<String, String>>(remoteTasks.size)

            for (remote in remoteTasks) {
                if (remote.uid.isBlank()) continue
                val key = remote.uid to remote.recurrenceId.orEmpty()
                remoteKeys.add(key)

                val local = localByKey[key]
                // A matching UID does not establish which remote resource a local delete targeted.
                if (local == null && key in localTombstonesByKey) continue
                val hasPending = local != null && (
                    local.task.syncState != SyncState.SYNCED ||
                        !pendingByTaskId[local.task.id].isNullOrEmpty()
                    )

                if (hasPending) {
                    // Protect local PENDING_CREATE / PENDING_UPDATE / PENDING_DELETE / CONFLICT edits.
                    continue
                }

                val resolvedId = when {
                    local != null -> local.task.id
                    remote.id.isBlank() -> UUID.randomUUID().toString()
                    taskDao.getTaskById(remote.id) != null -> UUID.randomUUID().toString()
                    else -> remote.id
                }
                val safeReminders = resolveReminderIds(resolvedId, remote.reminders)
                val synced = remote.copy(
                    id = resolvedId,
                    collectionId = collectionId,
                    priority = TaskValidation.clampPriority(remote.priority),
                    percentComplete = TaskValidation.clampPercentComplete(remote.percentComplete),
                    categories = TaskValidation.sanitizeCategories(remote.categories),
                    parentUid = TaskValidation.sanitizeParentUid(remote.uid, remote.parentUid),
                    reminders = safeReminders,
                    etag = EtagUtils.normalizeEtag(remote.etag),
                    syncState = SyncState.SYNCED,
                )

                taskDao.upsertTask(synced.toEntity())
                taskDao.deleteRemindersForTask(resolvedId)
                if (synced.reminders.isNotEmpty()) {
                    taskDao.upsertReminders(synced.reminders.map { it.toEntity(resolvedId) })
                }
            }

            if (deleteMissingSyncedTasks) {
                for (local in existingLocal) {
                    val isProtected = local.task.syncState != SyncState.SYNCED ||
                        !pendingByTaskId[local.task.id].isNullOrEmpty()
                    val key = local.task.uid to local.task.recurrenceId
                    if (!isProtected && key !in remoteKeys) {
                        taskDao.deleteTaskById(local.task.id)
                    }
                }
            }
        }
        }
    }
}
