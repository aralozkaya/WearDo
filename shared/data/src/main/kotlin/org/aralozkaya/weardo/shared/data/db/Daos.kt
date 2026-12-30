package org.aralozkaya.weardo.shared.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import org.aralozkaya.weardo.shared.model.SyncState
import java.time.Instant

private const val ACTIVE_TASK = "syncState != 'PENDING_DELETE' AND NOT EXISTS " +
    "(SELECT 1 FROM pending_mutations p WHERE p.taskId = tasks.id AND p.operation = 'DELETE')"

@Dao
interface TaskDao {
    @Transaction
    @Query("SELECT * FROM tasks WHERE $ACTIVE_TASK")
    fun observeActiveTasks(): Flow<List<TaskWithReminders>>

    @Transaction
    @Query("SELECT * FROM tasks WHERE id = :id")
    fun observeTaskById(id: String): Flow<TaskWithReminders?>

    @Transaction
    @Query("SELECT * FROM tasks WHERE uid = :uid AND $ACTIVE_TASK LIMIT 1")
    fun observeTaskByUid(uid: String): Flow<TaskWithReminders?>

    @Query("SELECT summary FROM tasks WHERE uid = :uid AND $ACTIVE_TASK LIMIT 1")
    fun observeTaskSummaryByUid(uid: String): Flow<String?>

    @Query("SELECT summary FROM tasks WHERE uid = :uid AND $ACTIVE_TASK LIMIT 1")
    suspend fun getTaskSummaryByUid(uid: String): String?

    @Transaction
    @Query("SELECT * FROM tasks WHERE parentUid = :parentUid AND $ACTIVE_TASK")
    fun observeSubtasks(parentUid: String): Flow<List<TaskWithReminders>>

    @Transaction
    @Query("SELECT * FROM tasks WHERE id = :id")
    suspend fun getTaskById(id: String): TaskWithReminders?

    @Transaction
    @Query("SELECT * FROM tasks WHERE collectionId = :collectionId AND uid = :uid AND recurrenceId = '' LIMIT 1")
    suspend fun getTaskByCollectionAndUid(collectionId: String, uid: String): TaskWithReminders?

    @Transaction
    @Query("SELECT * FROM tasks WHERE collectionId = :collectionId AND uid = :uid AND recurrenceId = :recurrenceId LIMIT 1")
    suspend fun getTaskByCollectionUidAndRecurrenceId(
        collectionId: String,
        uid: String,
        recurrenceId: String,
    ): TaskWithReminders?

    @Transaction
    @Query("SELECT * FROM tasks WHERE collectionId = :collectionId")
    suspend fun getAllTasksForCollection(collectionId: String): List<TaskWithReminders>

    @Upsert
    suspend fun upsertTask(task: TaskEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReminders(reminders: List<ReminderEntity>)

    @Query("DELETE FROM task_reminders WHERE taskId = :taskId")
    suspend fun deleteRemindersForTask(taskId: String)

    @Query("SELECT taskId FROM task_reminders WHERE id = :id LIMIT 1")
    suspend fun getReminderTaskId(id: String): String?

    @Query("DELETE FROM tasks WHERE id = :id")
    suspend fun deleteTaskById(id: String)

    @Query(
        "UPDATE tasks SET syncState = :syncState, etag = :etag, remoteHref = :remoteHref, updatedAt = :updatedAt WHERE id = :id",
    )
    suspend fun updateSyncMetadata(
        id: String,
        syncState: SyncState,
        etag: String?,
        remoteHref: String?,
        updatedAt: Instant,
    )

    @Query("UPDATE tasks SET collectionId = :collectionId, remoteHref = :remoteHref WHERE id = :id")
    suspend fun updateCollectionAndHref(
        id: String,
        collectionId: String,
        remoteHref: String?,
    )
}

@Dao
interface DirectoryDao {
    @Query("SELECT EXISTS(SELECT 1 FROM pending_mutations)")
    suspend fun hasPendingMutations(): Boolean

    @Query("DELETE FROM tasks WHERE syncState = 'SYNCED' AND (collectionId LIKE 'https://%' OR collectionId LIKE 'http://%')")
    suspend fun clearSyncedCalDavCache()

    @Query("SELECT * FROM caldav_directories ORDER BY displayName ASC, url ASC")
    fun observeDirectories(): Flow<List<CalDavDirectoryEntity>>

    @Query("SELECT * FROM caldav_directories ORDER BY displayName ASC, url ASC")
    suspend fun getDirectories(): List<CalDavDirectoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDirectories(directories: List<CalDavDirectoryEntity>)

    @Query("DELETE FROM caldav_directories")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceAll(directories: List<CalDavDirectoryEntity>) {
        deleteAll()
        if (directories.isNotEmpty()) {
            upsertDirectories(directories)
        }
    }

    @Query("UPDATE applied_collection_moves SET directoriesApplied = 1 WHERE moveId IN (:moveIds)")
    suspend fun markDirectoriesApplied(moveIds: List<String>)

    @Query("SELECT moveId FROM applied_collection_moves WHERE directoriesApplied = 1 AND moveId IN (:moveIds)")
    suspend fun getDirectoryAppliedMoveIds(moveIds: List<String>): List<String>

    @Transaction
    suspend fun replaceAllAndMarkMoves(
        directories: List<CalDavDirectoryEntity>,
        appliedMoveIds: List<String>,
    ) {
        replaceAll(directories)
        if (appliedMoveIds.isNotEmpty()) {
            markDirectoriesApplied(appliedMoveIds)
        }
    }
}

@Dao
interface PendingMutationDao {
    @Query("SELECT * FROM pending_mutations ORDER BY seqId ASC")
    suspend fun getAllOrdered(): List<PendingMutationEntity>

    @Query("SELECT * FROM pending_mutations WHERE taskId = :taskId ORDER BY seqId ASC")
    suspend fun getForTask(taskId: String): List<PendingMutationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(mutation: PendingMutationEntity): Long

    @Query("DELETE FROM pending_mutations WHERE taskId = :taskId")
    suspend fun deleteForTask(taskId: String)

    @Query("DELETE FROM pending_mutations WHERE seqId = :seqId")
    suspend fun deleteBySeqId(seqId: Long)

    @Query("UPDATE pending_mutations SET retryCount = retryCount + 1, lastError = :lastError WHERE seqId = :seqId")
    suspend fun incrementRetry(seqId: Long, lastError: String?)

    @Query("UPDATE pending_mutations SET lastError = :lastError WHERE taskId = :taskId")
    suspend fun setLastErrorForTask(taskId: String, lastError: String?)
}

@Dao
interface CollectionMoveDao {
    @Query("SELECT moveId FROM applied_collection_moves WHERE moveId IN (:moveIds)")
    suspend fun getAppliedMoveIds(moveIds: List<String>): List<String>

    @Query("SELECT moveId FROM applied_collection_moves WHERE directoriesApplied = 1 AND moveId IN (:moveIds)")
    suspend fun getDirectoryAppliedMoveIds(moveIds: List<String>): List<String>

    @Query("UPDATE applied_collection_moves SET directoriesApplied = 1 WHERE moveId IN (:moveIds)")
    suspend fun markDirectoriesApplied(moveIds: List<String>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAppliedMoves(moves: List<AppliedCollectionMoveEntity>)

    @Query("SELECT * FROM deferred_collection_migrations WHERE taskId = :taskId LIMIT 1")
    suspend fun getDeferredMigration(taskId: String): DeferredCollectionMigrationEntity?

    @Query("SELECT * FROM deferred_collection_migrations")
    suspend fun getAllDeferredMigrations(): List<DeferredCollectionMigrationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDeferredMigration(entity: DeferredCollectionMigrationEntity)

    @Query("DELETE FROM deferred_collection_migrations WHERE taskId = :taskId")
    suspend fun deleteDeferredMigration(taskId: String)
}

@Dao
interface ProcessedRelayMutationDao {
    @Query("SELECT receiptJson FROM processed_relay_mutations WHERE mutationKey = :mutationKey LIMIT 1")
    suspend fun getReceiptJson(mutationKey: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ProcessedRelayMutationEntity)

    @Query(
        "DELETE FROM processed_relay_mutations WHERE mutationKey NOT IN " +
            "(SELECT mutationKey FROM processed_relay_mutations ORDER BY recordedAtEpochMs DESC LIMIT :keepLimit)",
    )
    suspend fun pruneOldest(keepLimit: Int)
}
