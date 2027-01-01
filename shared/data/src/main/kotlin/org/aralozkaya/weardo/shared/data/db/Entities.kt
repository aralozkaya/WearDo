package org.aralozkaya.weardo.shared.data.db

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskStatus
import java.time.Instant

@Entity(
    tableName = "tasks",
    indices = [
        Index(value = ["collectionId", "uid", "recurrenceId"], unique = true),
        Index(value = ["parentUid"]),
        Index(value = ["syncState"]),
    ],
)
data class TaskEntity(
    @PrimaryKey val id: String,
    val uid: String,
    val collectionId: String,
    val summary: String,
    val description: String?,
    val status: TaskStatus,
    val completedAt: Instant?,
    val priority: Int,
    val dtStart: Instant?,
    val due: Instant?,
    val percentComplete: Int,
    val categories: List<String>,
    val recurrenceRule: String?,
    val exDates: List<Instant>,
    val rDates: List<Instant>,
    val parentUid: String?,
    val etag: String?,
    val syncState: SyncState,
    val updatedAt: Instant,
    val extraProperties: Map<String, String>,
    val sequence: Int,
    val remoteHref: String?,
    val dtStamp: Instant? = null,
    val recurrenceId: String = "",
    val temporalMetadata: Map<String, String> = emptyMap(),
    @androidx.room.ColumnInfo(defaultValue = "0") val pendingAlarmRestore: Boolean = false,
)

@Entity(
    tableName = "task_reminders",
    foreignKeys = [
        ForeignKey(
            entity = TaskEntity::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["taskId"]),
    ],
)
data class ReminderEntity(
    @PrimaryKey val id: String,
    val taskId: String,
    val offsetMinutes: Int,
    val relation: ReminderRelation,
    val action: ReminderAction,
    val triggerAt: Instant?,
    val description: String?,
    val repeatCount: Int,
    val snoozeDurationMinutes: Int?,
    val offsetSeconds: Int? = null,
)

data class TaskWithReminders(
    @Embedded val task: TaskEntity,
    @Relation(
        parentColumn = "id",
        entityColumn = "taskId",
    )
    val reminders: List<ReminderEntity>,
)

@Entity(tableName = "caldav_directories")
data class CalDavDirectoryEntity(
    @PrimaryKey val url: String,
    val displayName: String,
    val supportedComponents: Set<String>,
    val ctag: String?,
    val syncToken: String?,
    val supportsVTodo: Boolean,
)

enum class MutationOperation {
    CREATE,
    UPDATE,
    DELETE,
}

@Entity(
    tableName = "pending_mutations",
    indices = [
        Index(value = ["taskId"]),
        Index(value = ["collectionId"]),
    ],
)
data class PendingMutationEntity(
    @PrimaryKey(autoGenerate = true) val seqId: Long = 0,
    val taskId: String,
    val taskUid: String,
    val collectionId: String,
    val operation: MutationOperation,
    val expectedEtag: String?,
    val remoteHref: String?,
    val payloadJson: String?,
    val createdAt: Instant,
    val retryCount: Int = 0,
    val lastError: String? = null,
    val attemptedCreateHref: String? = null,
)

@Entity(tableName = "applied_collection_moves")
data class AppliedCollectionMoveEntity(
    @PrimaryKey val moveId: String,
    val appliedAtEpochMs: Long,
    @androidx.room.ColumnInfo(defaultValue = "0") val directoriesApplied: Boolean = false,
)

@Entity(
    tableName = "deferred_collection_migrations",
    foreignKeys = [
        ForeignKey(
            entity = TaskEntity::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class DeferredCollectionMigrationEntity(
    @PrimaryKey val taskId: String,
    val oldCollectionId: String,
    val newCollectionId: String,
)

@Entity(
    tableName = "processed_relay_mutations",
    indices = [Index(value = ["mutationKey"], unique = true)],
)
data class ProcessedRelayMutationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val mutationKey: String,
    val receiptJson: String,
    val recordedAtEpochMs: Long,
)
