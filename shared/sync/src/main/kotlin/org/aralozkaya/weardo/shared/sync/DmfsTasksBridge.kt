package org.aralozkaya.weardo.shared.sync

import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.OperationApplicationException
import android.database.Cursor
import android.net.Uri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TaskValidation
import org.aralozkaya.weardo.shared.model.TodoTask
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Clean-room contract constants for `org.dmfs.tasks` ContentProvider (OpenTasks / DAVx5 bridge).
 */
object DmfsTasksContract {
    const val AUTHORITY = "org.dmfs.tasks"
    val TASK_LISTS_URI: Uri = Uri.parse("content://$AUTHORITY/tasklists")
    val TASKS_URI: Uri = Uri.parse("content://$AUTHORITY/tasks")
    val ALARMS_URI: Uri = Uri.parse("content://$AUTHORITY/alarms")
    val PROPERTIES_URI: Uri = Uri.parse("content://$AUTHORITY/properties")

    const val PERMISSION_READ_TASKS = "org.dmfs.permission.READ_TASKS"
    const val PERMISSION_WRITE_TASKS = "org.dmfs.permission.WRITE_TASKS"

    object TaskLists {
        const val ID = "_id"
        const val ACCOUNT_NAME = "account_name"
        const val ACCOUNT_TYPE = "account_type"
        const val LIST_NAME = "list_name"
        const val SYNC_ENABLED = "sync_enabled"
        const val VISIBLE = "visible"
    }

    object Tasks {
        const val ID = "_id"
        const val LIST_ID = "list_id"
        const val UID = "_uid"
        const val SYNC_ID = "_sync_id"
        const val TITLE = "title"
        const val DESCRIPTION = "description"
        const val STATUS = "status"
        const val COMPLETED = "completed"
        const val PRIORITY = "priority"
        const val DTSTART = "dtstart"
        const val DUE = "due"
        const val TZ = "tz"
        const val PERCENT_COMPLETE = "percent_complete"
        const val RRULE = "rrule"
        const val EXDATE = "exdate"
        const val RDATE = "rdate"
        const val PARENT_ID = "parent_id"
        const val LAST_MODIFIED = "last_modified"
        const val DELETED = "_deleted"
    }

    object Alarms {
        const val ID = "_id"
        const val TASK_ID = "task_id"
        const val ALARM_TIME = "alarm_time"
        const val DESCRIPTION = "description"
        const val ACTION = "action"
    }

    object Properties {
        const val ID = "property_id"
        const val TASK_ID = "task_id"
        const val MIMETYPE = "mimetype"
        const val DATA0 = "data0"
        const val DATA1 = "data1"
        const val DATA2 = "data2"
        const val DATA3 = "data3"

        const val MIMETYPE_CATEGORY = "vnd.android.cursor.item/category"
        const val MIMETYPE_RELATION = "vnd.android.cursor.item/relation"
        const val MIMETYPE_ALARM = "vnd.android.cursor.item/alarm"

        // OpenTasks 1.4.2 TaskContract.Property.Alarm enum values
        const val ALARM_TYPE_NOTHING = 0
        const val ALARM_TYPE_MESSAGE = 1
        const val ALARM_TYPE_EMAIL = 2
        const val ALARM_TYPE_SOUND = 4

        const val ALARM_REFERENCE_DUE_DATE = 1
        const val ALARM_REFERENCE_START_DATE = 2
    }

    const val STATUS_NEEDS_ACTION = 0
    const val STATUS_IN_PROCESS = 1
    const val STATUS_COMPLETED = 2
    const val STATUS_CANCELLED = 3
}

sealed interface DmfsAvailability {
    data object Available : DmfsAvailability
    data object ProviderMissing : DmfsAvailability
    data object PermissionDenied : DmfsAvailability
}

data class DmfsTaskList(
    val id: Long,
    val accountName: String,
    val accountType: String,
    val displayName: String,
    val syncEnabled: Boolean,
)

data class DmfsFetchResult(
    val taskLists: List<DmfsTaskList>,
    val tasksByCollectionId: Map<String, List<TodoTask>>,
    val alarmsReadable: Boolean = true,
    // A copy enriched for local recovery must not turn cached reminders into provider evidence.
    val providerTasks: Map<String, List<TodoTask>> = tasksByCollectionId,
)

data class DmfsUpsertResult(
    val rowId: String,
    val collectionId: String,
    val created: Boolean = true,
    val replaced: Boolean = false,
    val remindersVerified: Boolean = true,
    val reminderVerificationError: String? = null,
)

enum class DmfsDeleteResult {
    DELETED,
    ALREADY_ABSENT,
    /** The expected resource is gone, but a different provider row now carries the same UID. It was kept. */
    REPLACED,
    FAILED,
}

interface DmfsTasksBridge {
    suspend fun checkAvailability(): DmfsAvailability
    suspend fun restoreReopenedAlarms(task: TodoTask, reminders: List<TaskReminder>) {}
    suspend fun fetchAllTasks(): DmfsFetchResult
    suspend fun upsertTask(task: TodoTask): String?
    suspend fun upsertTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
        val rowId = upsertTask(task) ?: return null
        val targetCollectionId = task.collectionId
            .takeIf { it.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX) }
            ?: resolveTargetCollectionId(task.collectionId)
            ?: return DmfsUpsertResult(rowId = rowId, collectionId = task.collectionId)
        return DmfsUpsertResult(rowId = rowId, collectionId = targetCollectionId)
    }
    suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? {
        throw UnsupportedOperationException(
            "DmfsTasksBridge adapter must explicitly implement createTaskWithCollection.",
        )
    }
    suspend fun updateTaskWithCollection(
        task: TodoTask,
        expectedRemoteHref: String? = task.remoteHref,
    ): DmfsUpsertResult? {
        throw UnsupportedOperationException(
            "DmfsTasksBridge adapter must explicitly implement updateTaskWithCollection.",
        )
    }
    suspend fun deleteTask(taskUid: String, collectionId: String): Boolean
    // UID-only adapters cannot safely act on a delete bound to a specific provider row.
    suspend fun deleteTaskResult(taskUid: String, collectionId: String, expectedRemoteHref: String? = null): DmfsDeleteResult {
        if (expectedRemoteHref != null) return DmfsDeleteResult.FAILED
        return if (deleteTask(taskUid, collectionId)) DmfsDeleteResult.DELETED else DmfsDeleteResult.FAILED
    }
    suspend fun resolveTargetCollectionId(collectionId: String): String? = null
}

class DmfsBatchTooLargeException : IllegalArgumentException(
    "This task has too many categories or reminders for the task provider. Reduce them and sync again.",
)

class DmfsAlarmPreflightException(
    message: String,
    cause: Throwable? = null,
    val retryable: Boolean = cause !is SecurityException,
) : IllegalStateException(message, cause)

class ContentResolverDmfsTasksBridge(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher,
) : DmfsTasksBridge {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    override suspend fun checkAvailability(): DmfsAvailability = withContext(ioDispatcher) {
        try {
            val cursor = resolver.query(
                DmfsTasksContract.TASK_LISTS_URI,
                arrayOf(DmfsTasksContract.TaskLists.ID),
                null,
                null,
                null,
            ) ?: return@withContext DmfsAvailability.ProviderMissing
            cursor.close()
            DmfsAvailability.Available
        } catch (_: SecurityException) {
            DmfsAvailability.PermissionDenied
        } catch (_: IllegalArgumentException) {
            DmfsAvailability.ProviderMissing
        } catch (_: UnsupportedOperationException) {
            DmfsAvailability.ProviderMissing
        }
    }

    override suspend fun fetchAllTasks(): DmfsFetchResult = withContext(ioDispatcher) {
        val taskLists = queryTaskLists()
        val categoriesByTaskRowId = mutableMapOf<Long, MutableList<String>>()
        val parentUidByTaskRowId = mutableMapOf<Long, String>()
        val remindersByTaskRowId = mutableMapOf<Long, MutableList<TaskReminder>>()

        val uidByRowId = mutableMapOf<Long, String>()
        val rawTasks = mutableListOf<RawDmfsTaskRow>()

        checkNotNull(resolver.query(DmfsTasksContract.TASKS_URI, null, null, null, null)).use { cursor ->
            while (cursor.moveToNext()) {
                val deleted = cursor.getIntOrNull(DmfsTasksContract.Tasks.DELETED) ?: 0
                if (deleted != 0) continue

                val rowId = cursor.getLongOrNull(DmfsTasksContract.Tasks.ID) ?: continue
                val listId = cursor.getLongOrNull(DmfsTasksContract.Tasks.LIST_ID) ?: 0L
                val uid = cursor.getStringOrNull(DmfsTasksContract.Tasks.UID)?.takeIf { it.isNotBlank() }
                    ?: cursor.getStringOrNull(DmfsTasksContract.Tasks.SYNC_ID)?.takeIf { it.isNotBlank() }
                    ?: "dmfs-task-$rowId"
                uidByRowId[rowId] = uid

                rawTasks += RawDmfsTaskRow(
                    rowId = rowId,
                    listId = listId,
                    uid = uid,
                    summary = cursor.getStringOrNull(DmfsTasksContract.Tasks.TITLE).orEmpty(),
                    description = cursor.getStringOrNull(DmfsTasksContract.Tasks.DESCRIPTION),
                    status = statusFromDmfs(cursor.getIntOrNull(DmfsTasksContract.Tasks.STATUS)),
                    completedAt = cursor.getLongOrNull(DmfsTasksContract.Tasks.COMPLETED)
                        ?.takeIf { it > 0L }?.let(Instant::ofEpochMilli),
                    priority = TaskValidation.clampPriority(
                        cursor.getIntOrNull(DmfsTasksContract.Tasks.PRIORITY) ?: 0,
                    ),
                    dtStart = cursor.getLongOrNull(DmfsTasksContract.Tasks.DTSTART)
                        ?.takeIf { it > 0L }?.let(Instant::ofEpochMilli),
                    due = cursor.getLongOrNull(DmfsTasksContract.Tasks.DUE)
                        ?.takeIf { it > 0L }?.let(Instant::ofEpochMilli),
                    percentComplete = TaskValidation.clampPercentComplete(
                        cursor.getIntOrNull(DmfsTasksContract.Tasks.PERCENT_COMPLETE) ?: 0,
                    ),
                    rrule = cursor.getStringOrNull(DmfsTasksContract.Tasks.RRULE)?.takeIf { it.isNotBlank() },
                    exDates = parseEpochInstantList(cursor.getStringOrNull(DmfsTasksContract.Tasks.EXDATE)),
                    rDates = parseEpochInstantList(cursor.getStringOrNull(DmfsTasksContract.Tasks.RDATE)),
                    parentRowId = cursor.getLongOrNull(DmfsTasksContract.Tasks.PARENT_ID),
                    updatedAt = cursor.getLongOrNull(DmfsTasksContract.Tasks.LAST_MODIFIED)
                        ?.takeIf { it > 0L }?.let(Instant::ofEpochMilli) ?: Instant.now(),
                )
            }
        }

        val rawTasksByRowId = rawTasks.associateBy { it.rowId }
        readProperties(
            categoriesByTaskRowId = categoriesByTaskRowId,
            parentUidByTaskRowId = parentUidByTaskRowId,
            remindersByTaskRowId = remindersByTaskRowId,
        )
        val alarmsReadable = try {
            readAlarmsTable(remindersByTaskRowId, rawTasksByRowId)
            true
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: RuntimeException) {
            // Discard partial results. Relative alarms came from the properties table.
            remindersByTaskRowId.values.forEach { alarms -> alarms.removeAll { it.triggerAt != null } }
            false
        }

        val enabledLists = taskLists.filter { it.syncEnabled }
        val enabledListIds = enabledLists.map { it.id }.toSet()

        val tasksByCollectionId = linkedMapOf<String, MutableList<TodoTask>>()
        for (list in enabledLists) {
            tasksByCollectionId.getOrPut(collectionIdForList(list.id)) { mutableListOf() }
        }

        for (raw in rawTasks) {
            if (raw.listId !in enabledListIds) continue
            val collectionId = collectionIdForList(raw.listId)
            val resolvedParentUid = parentUidByTaskRowId[raw.rowId]
                ?: raw.parentRowId?.let { uidByRowId[it] }
            val task = TodoTask(
                id = raw.uid,
                uid = raw.uid,
                collectionId = collectionId,
                summary = raw.summary,
                description = raw.description,
                status = raw.status,
                completedAt = raw.completedAt,
                priority = raw.priority,
                dtStart = raw.dtStart,
                due = raw.due,
                percentComplete = raw.percentComplete,
                categories = TaskValidation.sanitizeCategories(categoriesByTaskRowId[raw.rowId].orEmpty()),
                recurrenceRule = raw.rrule,
                exDates = raw.exDates,
                rDates = raw.rDates,
                parentUid = TaskValidation.sanitizeParentUid(raw.uid, resolvedParentUid),
                reminders = remindersByTaskRowId[raw.rowId].orEmpty(),
                syncState = SyncState.SYNCED,
                updatedAt = raw.updatedAt,
                remoteHref = ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, raw.rowId).toString(),
            )
            tasksByCollectionId.getOrPut(collectionId) { mutableListOf() }.add(task)
        }

        DmfsFetchResult(
            taskLists = taskLists,
            tasksByCollectionId = tasksByCollectionId,
            alarmsReadable = alarmsReadable,
        )
    }

    override suspend fun upsertTask(task: TodoTask): String? =
        upsertTaskWithCollection(task)?.rowId

    override suspend fun upsertTaskWithCollection(task: TodoTask): DmfsUpsertResult? =
        writeTaskInternal(task, createOnly = false)

    override suspend fun createTaskWithCollection(task: TodoTask): DmfsUpsertResult? =
        writeTaskInternal(task, createOnly = true)

    override suspend fun updateTaskWithCollection(
        task: TodoTask,
        expectedRemoteHref: String?,
    ): DmfsUpsertResult? = writeTaskInternal(task, createOnly = false, expectedRemoteHref = expectedRemoteHref)

    private data class WriteTaskRowResult(
        val rowId: Long,
        val inserted: Boolean,
        val replaced: Boolean = false,
    )

    private suspend fun writeTaskInternal(
        task: TodoTask,
        createOnly: Boolean,
        expectedRemoteHref: String? = null,
    ): DmfsUpsertResult? = withContext(ioDispatcher) {
        val absoluteTimes = if (ReminderTriggerCalculator.isTaskEligibleForReminders(task)) {
            task.reminders.mapNotNull { it.triggerAt?.toEpochMilli() }
        } else emptyList()
        if (absoluteTimes.isNotEmpty()) {
            // Do not commit an unreadable absolute reminder or replace existing provider rows.
            try {
                queryAlarms().use { it.count }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (ex: Exception) {
                val reason = ex.message?.takeIf { it.isNotBlank() }
                    ?: "Could not read DAVx5 alarms before writing task."
                throw DmfsAlarmPreflightException(
                    message = reason,
                    cause = ex,
                    retryable = ex !is SecurityException,
                )
            }
        }
        val targetListId = resolveTargetListId(task.collectionId) ?: return@withContext null
        val resolvedCollectionId = collectionIdForList(targetListId)
        withContext(NonCancellable) {
            // A concurrent provider client can invalidate retained rows. The batch asserts them; re-read and retry.
            var attempt = 1
            var rowId: Long
            var inserted: Boolean
            while (true) {
                try {
                    val written = writeTaskRows(task, targetListId, createOnly, expectedRemoteHref)
                    if (written.replaced) {
                        return@withContext DmfsUpsertResult(
                            rowId = if (written.rowId > 0) written.rowId.toString() else "",
                            collectionId = resolvedCollectionId,
                            created = false,
                            replaced = true,
                        )
                    }
                    rowId = written.rowId
                    inserted = written.inserted
                    break
                } catch (ex: OperationApplicationException) {
                    if (attempt++ >= MAX_BATCH_ATTEMPTS) throw ex
                }
            }
            if (createOnly && !inserted) {
                return@withContext DmfsUpsertResult(
                    rowId = rowId.toString(),
                    collectionId = resolvedCollectionId,
                    created = false,
                )
            }
            if (absoluteTimes.isNotEmpty()) {
                val verificationError = try {
                    val stored = mutableListOf<Long>()
                    queryAlarms().use { cursor ->
                        while (cursor.moveToNext()) {
                            if (cursor.getLongOrNull(DmfsTasksContract.Alarms.TASK_ID) == rowId) {
                                cursor.getLongOrNull(DmfsTasksContract.Alarms.ALARM_TIME)?.let(stored::add)
                            }
                        }
                    }
                    if (absoluteTimes.all { stored.remove(it) }) {
                        null
                    } else {
                        "DAVx5 did not store the absolute reminders."
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    ex.message?.takeIf { it.isNotBlank() } ?: "Could not verify DAVx5 absolute reminders."
                }
                if (verificationError != null) {
                    return@withContext DmfsUpsertResult(
                        rowId = rowId.toString(),
                        collectionId = resolvedCollectionId,
                        created = inserted,
                        remindersVerified = false,
                        reminderVerificationError = verificationError,
                    )
                }
            }
            DmfsUpsertResult(rowId = rowId.toString(), collectionId = resolvedCollectionId, created = inserted)
        }
    }

    private fun writeTaskRows(
        task: TodoTask,
        targetListId: Long,
        createOnly: Boolean,
        expectedRemoteHref: String? = null,
    ): WriteTaskRowResult {
        val existingRowId = findTaskRowIdByUid(task.uid, targetListId)
        if (createOnly && existingRowId != null) {
            return WriteTaskRowResult(existingRowId, inserted = false)
        }
        if (!createOnly && !expectedRemoteHref.isNullOrBlank()) {
            val prefix = "${DmfsTasksContract.TASKS_URI}/"
            val expectedRowId = expectedRemoteHref.removePrefix(prefix)
                .takeIf { expectedRemoteHref.startsWith(prefix) }
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
            if (expectedRowId == null || existingRowId != expectedRowId) {
                return WriteTaskRowResult(existingRowId ?: -1L, inserted = false, replaced = true)
            }
        }
        val parentRowId = task.parentUid?.let {
            findTaskRowIdByUid(it, targetListId) ?: findTaskRowIdByUid(it)
        }

        val values = ContentValues().apply {
            put(DmfsTasksContract.Tasks.LIST_ID, targetListId)
            put(DmfsTasksContract.Tasks.UID, task.uid)
            put(DmfsTasksContract.Tasks.SYNC_ID, task.uid)
            put(DmfsTasksContract.Tasks.TITLE, task.summary)
            if (task.description != null) put(DmfsTasksContract.Tasks.DESCRIPTION, task.description)
            else putNull(DmfsTasksContract.Tasks.DESCRIPTION)
            put(DmfsTasksContract.Tasks.STATUS, statusToDmfs(task.status))
            if (task.completedAt != null) put(DmfsTasksContract.Tasks.COMPLETED, task.completedAt!!.toEpochMilli())
            else putNull(DmfsTasksContract.Tasks.COMPLETED)
            put(DmfsTasksContract.Tasks.PRIORITY, TaskValidation.clampPriority(task.priority))
            if (task.dtStart != null) put(DmfsTasksContract.Tasks.DTSTART, task.dtStart!!.toEpochMilli())
            else putNull(DmfsTasksContract.Tasks.DTSTART)
            if (task.due != null) put(DmfsTasksContract.Tasks.DUE, task.due!!.toEpochMilli())
            else putNull(DmfsTasksContract.Tasks.DUE)
            if (task.dtStart != null || task.due != null) {
                put(DmfsTasksContract.Tasks.TZ, "UTC")
            } else {
                putNull(DmfsTasksContract.Tasks.TZ)
            }
            put(DmfsTasksContract.Tasks.PERCENT_COMPLETE, TaskValidation.clampPercentComplete(task.percentComplete))
            if (!task.recurrenceRule.isNullOrBlank()) put(DmfsTasksContract.Tasks.RRULE, task.recurrenceRule)
            else putNull(DmfsTasksContract.Tasks.RRULE)
            if (task.exDates.isNotEmpty()) put(DmfsTasksContract.Tasks.EXDATE, formatRfc5545UtcList(task.exDates))
            else putNull(DmfsTasksContract.Tasks.EXDATE)
            if (task.rDates.isNotEmpty()) put(DmfsTasksContract.Tasks.RDATE, formatRfc5545UtcList(task.rDates))
            else putNull(DmfsTasksContract.Tasks.RDATE)
            if (parentRowId != null) put(DmfsTasksContract.Tasks.PARENT_ID, parentRowId)
            else putNull(DmfsTasksContract.Tasks.PARENT_ID)
            // Do not write LAST_MODIFIED: OpenTasks rejects last_modified from non-sync-adapter callers.
        }

        // Submit the parent and its owned children together. A vanished parent fails the batch
        // and is rediscovered on retry rather than leaving orphaned children.
        val categories = TaskValidation.sanitizeCategories(task.categories).toMutableSet()
        val deletes = mutableListOf<ContentProviderOperation>()
        val asserts = mutableListOf<ContentProviderOperation>()
        val parent = if (existingRowId == null) {
            ContentProviderOperation.newInsert(DmfsTasksContract.TASKS_URI)
        } else {
            val itemUri = ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, existingRowId)
            deletes.deleteRelatedPropertiesAndAlarms(existingRowId, categories, asserts)
            ContentProviderOperation.newUpdate(itemUri).withExpectedCount(1)
        }
        val children = mutableListOf<ChildInsert>()
        children.insertTaskPropertiesAndAlarms(task, categories)
        val result = applyTaskBatch(targetListId, existingRowId, children, parent.withValues(values), deletes, asserts)
        return if (existingRowId == null) {
            WriteTaskRowResult(ContentUris.parseId(checkNotNull(result.uri)), inserted = true)
        } else {
            WriteTaskRowResult(existingRowId, inserted = false)
        }
    }

    override suspend fun deleteTask(taskUid: String, collectionId: String): Boolean =
        deleteTaskResult(taskUid, collectionId) == DmfsDeleteResult.DELETED

    override suspend fun deleteTaskResult(taskUid: String, collectionId: String, expectedRemoteHref: String?): DmfsDeleteResult =
        withContext(ioDispatcher) {
            val targetListId = collectionId.removePrefix(COLLECTION_PREFIX).toLongOrNull()
                ?.takeIf { it > 0 && collectionIdForList(it) == collectionId }
                ?: return@withContext DmfsDeleteResult.ALREADY_ABSENT
            val rowId = findTaskRowIdByUid(taskUid, targetListId)
                ?: return@withContext DmfsDeleteResult.ALREADY_ABSENT
            // Let the provider own child cleanup. A rejected parent delete must leave metadata intact.
            val itemUri = ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, rowId)
            if (expectedRemoteHref != null && itemUri.toString() != expectedRemoteHref) {
                // Never delete a replacement row. The original resource is already absent.
                return@withContext DmfsDeleteResult.REPLACED
            }
            val deletedRows = resolver.delete(itemUri, null, null)
            if (deletedRows > 0) {
                DmfsDeleteResult.DELETED
            } else if (findTaskRowIdByUid(taskUid, targetListId) == null) {
                DmfsDeleteResult.ALREADY_ABSENT
            } else {
                DmfsDeleteResult.FAILED
            }
        }

    override suspend fun resolveTargetCollectionId(collectionId: String): String? = withContext(ioDispatcher) {
        resolveTargetListId(collectionId)?.let(::collectionIdForList)
    }

    private fun queryTaskLists(): List<DmfsTaskList> {
        val result = mutableListOf<DmfsTaskList>()
        checkNotNull(resolver.query(DmfsTasksContract.TASK_LISTS_URI, null, null, null, null)).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLongOrNull(DmfsTasksContract.TaskLists.ID) ?: continue
                result += DmfsTaskList(
                    id = id,
                    accountName = cursor.getStringOrNull(DmfsTasksContract.TaskLists.ACCOUNT_NAME).orEmpty(),
                    accountType = cursor.getStringOrNull(DmfsTasksContract.TaskLists.ACCOUNT_TYPE).orEmpty(),
                    displayName = cursor.getStringOrNull(DmfsTasksContract.TaskLists.LIST_NAME)
                        ?.takeIf { it.isNotBlank() } ?: "Tasks #$id",
                    syncEnabled = (cursor.getIntOrNull(DmfsTasksContract.TaskLists.SYNC_ENABLED) ?: 1) != 0,
                )
            }
        }
        return result
    }

    private fun readProperties(
        categoriesByTaskRowId: MutableMap<Long, MutableList<String>>,
        parentUidByTaskRowId: MutableMap<Long, String>,
        remindersByTaskRowId: MutableMap<Long, MutableList<TaskReminder>>,
    ) {
        runCatching {
            resolver.query(DmfsTasksContract.PROPERTIES_URI, null, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val taskId = cursor.getLongOrNull(DmfsTasksContract.Properties.TASK_ID) ?: continue
                    val mimetype = cursor.getStringOrNull(DmfsTasksContract.Properties.MIMETYPE) ?: continue
                    when (mimetype) {
                        DmfsTasksContract.Properties.MIMETYPE_CATEGORY -> {
                            val name = cursor.getStringOrNull(DmfsTasksContract.Properties.DATA1)
                                ?.takeIf { it.isNotBlank() }
                                ?: cursor.getStringOrNull(DmfsTasksContract.Properties.DATA0)?.takeIf { it.isNotBlank() }
                            if (name != null) {
                                categoriesByTaskRowId.getOrPut(taskId) { mutableListOf() }.add(name)
                            }
                        }
                        DmfsTasksContract.Properties.MIMETYPE_RELATION -> {
                            val relType = cursor.getStringOrNull(DmfsTasksContract.Properties.DATA2)
                            val relatedUid = cursor.getStringOrNull(DmfsTasksContract.Properties.DATA3)
                                ?.takeIf { it.isNotBlank() }
                                ?: cursor.getStringOrNull(DmfsTasksContract.Properties.DATA0)?.takeIf { it.isNotBlank() }
                            if (relatedUid != null && (relType == null || relType.equals("PARENT", ignoreCase = true) || relType == "0")) {
                                parentUidByTaskRowId.putIfAbsent(taskId, relatedUid)
                            }
                        }
                        DmfsTasksContract.Properties.MIMETYPE_ALARM -> {
                            val offsetMinutes = cursor.getIntOrNull(DmfsTasksContract.Properties.DATA0) ?: -15
                            val refRaw = cursor.getIntOrNull(DmfsTasksContract.Properties.DATA1)
                                ?: DmfsTasksContract.Properties.ALARM_REFERENCE_START_DATE
                            val msg = cursor.getStringOrNull(DmfsTasksContract.Properties.DATA2)
                            val actionRaw = cursor.getIntOrNull(DmfsTasksContract.Properties.DATA3)
                                ?: DmfsTasksContract.Properties.ALARM_TYPE_MESSAGE
                            remindersByTaskRowId.getOrPut(taskId) { mutableListOf() }.add(
                                TaskReminder(
                                    id = "dmfs-$taskId-prop-${remindersByTaskRowId[taskId]?.size ?: 0}",
                                    offsetMinutes = offsetMinutes,
                                    relation = if (refRaw == DmfsTasksContract.Properties.ALARM_REFERENCE_DUE_DATE) {
                                        ReminderRelation.END
                                    } else {
                                        ReminderRelation.START
                                    },
                                    action = alarmActionFromDmfs(actionRaw),
                                    description = msg,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun queryAlarms() =
        checkNotNull(resolver.query(DmfsTasksContract.ALARMS_URI, null, null, null, null)) {
            "The task provider did not return an alarms cursor."
        }

    private fun readAlarmsTable(
        remindersByTaskRowId: MutableMap<Long, MutableList<TaskReminder>>,
        rawTasksByRowId: Map<Long, RawDmfsTaskRow>,
    ) {
        val unmatched = remindersByTaskRowId.mapValues { (_, rows) -> rows.toMutableList() }
        queryAlarms().use { cursor ->
            while (cursor.moveToNext()) {
                val taskId = cursor.getLongOrNull(DmfsTasksContract.Alarms.TASK_ID) ?: continue
                val rawTask = rawTasksByRowId[taskId] ?: continue
                val alarmTime = cursor.getLongOrNull(DmfsTasksContract.Alarms.ALARM_TIME)
                val description = cursor.getStringOrNull(DmfsTasksContract.Alarms.DESCRIPTION)
                val actionInt = cursor.getIntOrNull(DmfsTasksContract.Alarms.ACTION) ?: 0
                val existing = remindersByTaskRowId.getOrPut(taskId) { mutableListOf() }
                val triggerAt = alarmTime?.takeIf { it > 0L }?.let(Instant::ofEpochMilli)
                if (triggerAt != null) {
                    // Use NEEDS_ACTION in stubTask so ReminderTriggerCalculator computes relative
                    // triggers for deduplication even when the underlying task is COMPLETED or CANCELLED.
                    val stubTask = TodoTask(
                        id = rawTask.uid,
                        uid = rawTask.uid,
                        collectionId = collectionIdForList(rawTask.listId),
                        summary = rawTask.summary,
                        status = TaskStatus.NEEDS_ACTION,
                        dtStart = rawTask.dtStart,
                        due = rawTask.due,
                    )
                    val property = unmatched[taskId]?.firstOrNull { rem ->
                        rem.triggerAt == null && rem.action == alarmActionFromDmfs(actionInt) &&
                            (rem.description ?: rawTask.summary) == (description ?: rawTask.summary) &&
                            ReminderTriggerCalculator.computeTriggerInstant(stubTask, rem) == triggerAt
                    }
                    if (property != null) {
                        unmatched[taskId]?.remove(property)
                    } else {
                        existing.add(
                            TaskReminder(
                                id = "dmfs-$taskId-alarm-${existing.size}",
                                offsetMinutes = 0,
                                relation = ReminderRelation.START,
                                action = alarmActionFromDmfs(actionInt),
                                triggerAt = triggerAt,
                                description = description,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun resolveTargetListId(collectionId: String): Long? {
        val lists = queryTaskLists().filter { it.syncEnabled }
        if (collectionId.startsWith(COLLECTION_PREFIX)) {
            val parsed = collectionId.removePrefix(COLLECTION_PREFIX).toLongOrNull() ?: return null
            // Never silently retarget an explicitly addressed dmfs:<id> list to another list.
            return lists.firstOrNull { it.id == parsed }?.id
        }
        return if (collectionId == "local") lists.firstOrNull()?.id else null
    }

    private fun findTaskRowIdByUid(uid: String, listId: Long? = null): Long? {
        checkNotNull(resolver.query(DmfsTasksContract.TASKS_URI, null, null, null, null)).use { cursor ->
            while (cursor.moveToNext()) {
                val deleted = cursor.getIntOrNull(DmfsTasksContract.Tasks.DELETED) ?: 0
                if (deleted != 0) continue
                if (listId != null) {
                    val rowListId = cursor.getLongOrNull(DmfsTasksContract.Tasks.LIST_ID)
                    if (rowListId != listId) continue
                }
                val candidateUid = cursor.getStringOrNull(DmfsTasksContract.Tasks.UID)?.takeIf { it.isNotBlank() }
                    ?: cursor.getStringOrNull(DmfsTasksContract.Tasks.SYNC_ID)?.takeIf { it.isNotBlank() }
                if (candidateUid == uid) {
                    return cursor.getLongOrNull(DmfsTasksContract.Tasks.ID)
                }
            }
        }
        return null
    }

    override suspend fun restoreReopenedAlarms(task: TodoTask, reminders: List<TaskReminder>) {
        withContext(ioDispatcher) {
            val listId = checkNotNull(resolveTargetListId(task.collectionId))
            val rowId = checkNotNull(findTaskRowIdByUid(task.uid, listId))
            check(task.remoteHref == ContentUris.withAppendedId(DmfsTasksContract.TASKS_URI, rowId).toString())
            val children = mutableListOf<ChildInsert>()
            for (reminder in reminders) {
                val instant = ReminderTriggerCalculator.computeTriggerInstant(task, reminder) ?: continue
                children.addAlarm(task, reminder, instant)
            }
            if (children.isNotEmpty()) applyTaskBatch(listId, rowId, children)
        }
    }

    private data class ChildInsert(val uri: Uri, val taskColumn: String, val values: ContentValues)

    private fun applyTaskBatch(
        listId: Long,
        rowId: Long?,
        children: List<ChildInsert>,
        parent: ContentProviderOperation.Builder? = null,
        deletes: List<ContentProviderOperation> = emptyList(),
        asserts: List<ContentProviderOperation> = emptyList(),
    ): android.content.ContentProviderResult {
        // OpenTasks counts every operation, including reads, toward the yield-point limit.
        val writes = children.size + deletes.size + asserts.size + if (parent == null) 0 else 1
        if (writes > MAX_ATOMIC_WRITES) throw DmfsBatchTooLargeException()
        val operations = arrayListOf<ContentProviderOperation>()
        // OpenTasks 1.4.2 SQLiteContentProvider.applyBatch increments before checking the
        // limit, then resets to zero BEFORE applying a yieldable operation at index > 0.
        // Only a read may precede that boundary. Never yield between writes.
        val atLimit = writes == MAX_ATOMIC_WRITES
        if (atLimit) {
            operations += ContentProviderOperation.newAssertQuery(DmfsTasksContract.TASK_LISTS_URI)
                .withSelection("${DmfsTasksContract.TaskLists.ID} = ?", arrayOf(listId.toString()))
                .withExpectedCount(1)
                .build()
        }
        val firstWrite = operations.size
        if (parent != null) operations += parent.withYieldAllowed(atLimit).build()
        // Retained rows are validated after the yield point, inside the same transaction as the writes.
        operations.addAll(asserts)
        operations.addAll(deletes)
        for (child in children) {
            val insert = ContentProviderOperation.newInsert(child.uri).withValues(child.values)
            if (rowId == null) insert.withValueBackReference(child.taskColumn, firstWrite)
            else insert.withValue(child.taskColumn, rowId)
            operations += insert.withYieldAllowed(atLimit && operations.size == firstWrite).build()
        }
        return resolver.applyBatch(DmfsTasksContract.AUTHORITY, operations)[firstWrite]
    }

    private fun MutableList<ChildInsert>.addAlarm(
        task: TodoTask, reminder: TaskReminder, absolute: Instant,
    ) {
        add(ChildInsert(DmfsTasksContract.ALARMS_URI, DmfsTasksContract.Alarms.TASK_ID, ContentValues().apply {
            put(DmfsTasksContract.Alarms.ALARM_TIME, absolute.toEpochMilli())
            put(DmfsTasksContract.Alarms.DESCRIPTION, reminder.description ?: task.summary)
            put(DmfsTasksContract.Alarms.ACTION, alarmActionToDmfs(reminder.action))
        }))
    }

    private fun MutableList<ChildInsert>.insertTaskPropertiesAndAlarms(task: TodoTask, categories: Set<String>) {
        fun addProperty(values: ContentValues) =
            add(ChildInsert(DmfsTasksContract.PROPERTIES_URI, DmfsTasksContract.Properties.TASK_ID, values))

        for (category in categories) {
            val values = ContentValues().apply {
                put(DmfsTasksContract.Properties.MIMETYPE, DmfsTasksContract.Properties.MIMETYPE_CATEGORY)
                put(DmfsTasksContract.Properties.DATA1, category)
            }
            addProperty(values)
        }
        val parentUid = TaskValidation.sanitizeParentUid(task.uid, task.parentUid)
        if (parentUid != null) {
            val values = ContentValues().apply {
                put(DmfsTasksContract.Properties.MIMETYPE, DmfsTasksContract.Properties.MIMETYPE_RELATION)
                put(DmfsTasksContract.Properties.DATA2, "PARENT")
                put(DmfsTasksContract.Properties.DATA3, parentUid)
            }
            addProperty(values)
        }
        for (reminder in task.reminders) {
            val actionInt = alarmActionToDmfs(reminder.action)
            if (reminder.triggerAt == null) {
                val propValues = ContentValues().apply {
                    put(DmfsTasksContract.Properties.MIMETYPE, DmfsTasksContract.Properties.MIMETYPE_ALARM)
                    put(DmfsTasksContract.Properties.DATA0, reminder.offsetMinutes)
                    put(
                        DmfsTasksContract.Properties.DATA1,
                        if (reminder.relation == ReminderRelation.END) {
                            DmfsTasksContract.Properties.ALARM_REFERENCE_DUE_DATE
                        } else {
                            DmfsTasksContract.Properties.ALARM_REFERENCE_START_DATE
                        },
                    )
                    put(DmfsTasksContract.Properties.DATA2, reminder.description ?: task.summary)
                    put(DmfsTasksContract.Properties.DATA3, actionInt)
                }
                addProperty(propValues)
            }

            val absolute = ReminderTriggerCalculator.computeTriggerInstant(task, reminder)
            if (absolute != null) addAlarm(task, reminder, absolute)
        }
    }

    private fun MutableList<ContentProviderOperation>.deleteRelatedPropertiesAndAlarms(
        taskRowId: Long,
        categoriesToInsert: MutableSet<String>,
        retainedAsserts: MutableList<ContentProviderOperation>,
    ) {
        val propIds = mutableListOf<Long>()
        val retainedCategories = mutableListOf<Pair<Long, String>>()
        checkNotNull(resolver.query(DmfsTasksContract.PROPERTIES_URI, null, null, null, null)).use { cursor ->
            while (cursor.moveToNext()) {
                val mimetype = cursor.getStringOrNull(DmfsTasksContract.Properties.MIMETYPE)
                if (cursor.getLongOrNull(DmfsTasksContract.Properties.TASK_ID) != taskRowId ||
                    mimetype !in OWNED_PROPERTY_MIMETYPES
                ) {
                    continue
                }
                if (mimetype == DmfsTasksContract.Properties.MIMETYPE_CATEGORY) {
                    // Retain one existing row per requested category, including its provider mapping.
                    val name = cursor.getStringOrNull(DmfsTasksContract.Properties.DATA1)
                        ?.takeIf { it.isNotBlank() } ?: cursor.getStringOrNull(DmfsTasksContract.Properties.DATA0)
                    val propertyId = cursor.getLongOrNull(DmfsTasksContract.Properties.ID)
                    if (name != null && propertyId != null && categoriesToInsert.remove(name)) {
                        retainedCategories += propertyId to name
                        continue
                    }
                }
                if (mimetype == DmfsTasksContract.Properties.MIMETYPE_RELATION) {
                    val relType = cursor.getStringOrNull(DmfsTasksContract.Properties.DATA2)
                    val isRepresentedParent = relType.isNullOrBlank() ||
                        relType.equals("PARENT", ignoreCase = true) ||
                        relType == "0"
                    if (!isRepresentedParent) {
                        // Preserve CHILD, SIBLING, and other relation subtypes that this bridge does not represent.
                        continue
                    }
                }
                cursor.getLongOrNull(DmfsTasksContract.Properties.ID)?.let { propIds += it }
            }
        }
        // Verify both identity and value. A concurrent rename keeps the same property ID.
        for (rows in retainedCategories.chunked(400)) {
            val pairs = rows.joinToString(",") { "(?,?)" }
            val args = listOf(taskRowId.toString(), DmfsTasksContract.Properties.MIMETYPE_CATEGORY) +
                rows.flatMap { (id, name) -> listOf(id.toString(), name) }
            with(DmfsTasksContract.Properties) {
                retainedAsserts += ContentProviderOperation.newAssertQuery(DmfsTasksContract.PROPERTIES_URI)
                    .withSelection(
                        "$TASK_ID = ? AND $MIMETYPE = ? AND " +
                            "($ID, COALESCE(NULLIF($DATA1, ''), $DATA0)) IN (VALUES $pairs)",
                        args.toTypedArray(),
                    )
                    .withExpectedCount(rows.size)
                    .build()
            }
        }
        // Bound the SQL argument count and delete only the owned rows selected above.
        for (ids in propIds.chunked(400)) {
            val placeholders = ids.joinToString(",") { "?" }
            val selection = "${DmfsTasksContract.Properties.TASK_ID} = ? AND ${DmfsTasksContract.Properties.ID} IN ($placeholders)"
            add(ContentProviderOperation.newDelete(DmfsTasksContract.PROPERTIES_URI)
                .withSelection(selection, (listOf(taskRowId) + ids).map(Long::toString).toTypedArray())
                .build())
        }
        // Delete alarm rows by selection because OpenTasks 1.4.2 does not support query() on /alarms.
        add(ContentProviderOperation.newDelete(DmfsTasksContract.ALARMS_URI)
            .withSelection("${DmfsTasksContract.Alarms.TASK_ID} = ?", arrayOf(taskRowId.toString()))
            .build())
    }

    private data class RawDmfsTaskRow(
        val rowId: Long,
        val listId: Long,
        val uid: String,
        val summary: String,
        val description: String?,
        val status: TaskStatus,
        val completedAt: Instant?,
        val priority: Int,
        val dtStart: Instant?,
        val due: Instant?,
        val percentComplete: Int,
        val rrule: String?,
        val exDates: List<Instant>,
        val rDates: List<Instant>,
        val parentRowId: Long?,
        val updatedAt: Instant,
    )

    companion object {
        const val COLLECTION_PREFIX = "dmfs:"
        private const val MAX_ATOMIC_WRITES = 500
        private const val MAX_BATCH_ATTEMPTS = 3

        private val OWNED_PROPERTY_MIMETYPES = setOf(
            DmfsTasksContract.Properties.MIMETYPE_CATEGORY,
            DmfsTasksContract.Properties.MIMETYPE_RELATION,
            DmfsTasksContract.Properties.MIMETYPE_ALARM,
        )

        private val RFC5545_UTC_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        private val RFC5545_LOCAL_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
        private val RFC5545_DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd")

        fun collectionIdForList(listId: Long): String = "$COLLECTION_PREFIX$listId"

        internal fun alarmActionFromDmfs(code: Int?): ReminderAction = when (code) {
            DmfsTasksContract.Properties.ALARM_TYPE_SOUND -> ReminderAction.AUDIO
            DmfsTasksContract.Properties.ALARM_TYPE_EMAIL -> ReminderAction.EMAIL
            else -> ReminderAction.DISPLAY
        }

        internal fun alarmActionToDmfs(action: ReminderAction): Int = when (action) {
            ReminderAction.AUDIO -> DmfsTasksContract.Properties.ALARM_TYPE_SOUND
            ReminderAction.EMAIL -> DmfsTasksContract.Properties.ALARM_TYPE_EMAIL
            ReminderAction.DISPLAY -> DmfsTasksContract.Properties.ALARM_TYPE_MESSAGE
        }

        internal fun statusFromDmfs(code: Int?): TaskStatus = when (code) {
            DmfsTasksContract.STATUS_IN_PROCESS -> TaskStatus.IN_PROCESS
            DmfsTasksContract.STATUS_COMPLETED -> TaskStatus.COMPLETED
            DmfsTasksContract.STATUS_CANCELLED -> TaskStatus.CANCELLED
            else -> TaskStatus.NEEDS_ACTION
        }

        internal fun statusToDmfs(status: TaskStatus): Int = when (status) {
            TaskStatus.NEEDS_ACTION -> DmfsTasksContract.STATUS_NEEDS_ACTION
            TaskStatus.IN_PROCESS -> DmfsTasksContract.STATUS_IN_PROCESS
            TaskStatus.COMPLETED -> DmfsTasksContract.STATUS_COMPLETED
            TaskStatus.CANCELLED -> DmfsTasksContract.STATUS_CANCELLED
        }

        internal fun parseEpochInstantList(raw: String?): List<Instant> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw.split(',')
                .mapNotNull { token ->
                    val trimmed = token.trim()
                    if (trimmed.isEmpty()) return@mapNotNull null
                    runCatching { Instant.from(RFC5545_UTC_FORMATTER.parse(trimmed)) }.getOrNull()
                        ?: runCatching {
                            LocalDateTime.parse(trimmed, RFC5545_LOCAL_FORMATTER).toInstant(ZoneOffset.UTC)
                        }.getOrNull()
                        ?: runCatching {
                            LocalDate.parse(trimmed, RFC5545_DATE_FORMATTER).atStartOfDay(ZoneOffset.UTC).toInstant()
                        }.getOrNull()
                        ?: trimmed.toLongOrNull()?.let(Instant::ofEpochMilli)
                        ?: runCatching { Instant.parse(trimmed) }.getOrNull()
                }
        }

        internal fun formatRfc5545UtcList(instants: List<Instant>): String =
            instants.joinToString(",") { RFC5545_UTC_FORMATTER.format(it) }
    }
}

private fun Cursor.getStringOrNull(column: String): String? {
    val idx = getColumnIndex(column)
    if (idx < 0 || isNull(idx)) return null
    return getString(idx)
}

private fun Cursor.getIntOrNull(column: String): Int? {
    val idx = getColumnIndex(column)
    if (idx < 0 || isNull(idx)) return null
    return getInt(idx)
}

private fun Cursor.getLongOrNull(column: String): Long? {
    val idx = getColumnIndex(column)
    if (idx < 0 || isNull(idx)) return null
    return getLong(idx)
}
