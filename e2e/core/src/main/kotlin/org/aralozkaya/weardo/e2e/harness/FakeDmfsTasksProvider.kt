package org.aralozkaya.weardo.e2e.harness

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import org.aralozkaya.weardo.shared.sync.DmfsTasksContract
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Robolectric [ContentProvider] simulating DAVx⁵'s `org.dmfs.tasks` authority
 * (`content://org.dmfs.tasks/{tasklists,tasks,alarms,properties}`) with toggleable availability
 * and `READ_TASKS`/`WRITE_TASKS` permission enforcement for Phase B.2 F7 integration tests.
 */
class FakeDmfsTasksProvider : ContentProvider() {

    private val nextId = AtomicLong(1L)
    private val taskLists = CopyOnWriteArrayList<MutableMap<String, Any?>>()
    private val tasks = CopyOnWriteArrayList<MutableMap<String, Any?>>()
    private val alarms = CopyOnWriteArrayList<MutableMap<String, Any?>>()
    private val properties = CopyOnWriteArrayList<MutableMap<String, Any?>>()

    private val uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
        addURI(AUTHORITY, "tasklists", CODE_TASKLISTS)
        addURI(AUTHORITY, "tasklists/#", CODE_TASKLIST_ITEM)
        addURI(AUTHORITY, "tasks", CODE_TASKS)
        addURI(AUTHORITY, "tasks/#", CODE_TASK_ITEM)
        addURI(AUTHORITY, "alarms", CODE_ALARMS)
        addURI(AUTHORITY, "alarms/#", CODE_ALARM_ITEM)
        addURI(AUTHORITY, "properties", CODE_PROPERTIES)
        addURI(AUTHORITY, "properties/#", CODE_PROPERTY_ITEM)
    }

    override fun onCreate(): Boolean = true

    fun resetState(
        available: Boolean = true,
        readGranted: Boolean = true,
        writeGranted: Boolean = true,
    ) {
        isAvailable = available
        readPermissionGranted = readGranted
        writePermissionGranted = writeGranted
        taskLists.clear()
        tasks.clear()
        alarms.clear()
        properties.clear()
        nextId.set(1L)
    }

    fun seedTaskList(
        name: String = "Nextcloud Tasks",
        accountName: String = "alice@cloud.example.com",
        accountType: String = "at.bitfire.davdroid",
    ): Long {
        val id = nextId.getAndIncrement()
        taskLists += linkedMapOf(
            "_id" to id,
            "list_name" to name,
            "account_name" to accountName,
            "account_type" to accountType,
            "sync_enabled" to 1,
            "visible" to 1,
        )
        return id
    }

    fun seedTask(
        listId: Long,
        uid: String,
        title: String,
        description: String? = null,
        status: Int = 0,
        priority: Int = 0,
        dueMillis: Long? = null,
        percentComplete: Int = 0,
        dtstartMillis: Long? = null,
        completedMillis: Long? = null,
        rrule: String? = null,
        exdate: String? = null,
        rdate: String? = null,
        parentId: Long? = null,
        lastModifiedMillis: Long? = null,
    ): Long {
        val id = nextId.getAndIncrement()
        tasks += linkedMapOf(
            "_id" to id,
            "list_id" to listId,
            "_uid" to uid,
            "_sync_id" to uid,
            "title" to title,
            "description" to description,
            "status" to status,
            "priority" to priority,
            "dtstart" to dtstartMillis,
            "due" to dueMillis,
            "completed" to completedMillis,
            "percent_complete" to percentComplete,
            "rrule" to rrule,
            "exdate" to exdate,
            "rdate" to rdate,
            "parent_id" to parentId,
            "last_modified" to lastModifiedMillis,
            "_dirty" to 0,
            "_deleted" to 0,
        )
        return id
    }

    fun seedAlarm(
        taskId: Long,
        alarmTimeMillis: Long,
        description: String? = null,
        action: Int = 1,
    ): Long {
        val id = nextId.getAndIncrement()
        alarms += linkedMapOf(
            "_id" to id,
            "task_id" to taskId,
            "alarm_time" to alarmTimeMillis,
            "description" to description,
            "action" to action,
        )
        return id
    }

    fun seedProperty(
        taskId: Long,
        mimetype: String,
        data0: Any? = null,
        data1: Any? = null,
        data2: Any? = null,
        data3: Any? = null,
    ): Long {
        val id = nextId.getAndIncrement()
        properties += linkedMapOf(
            "property_id" to id,
            "task_id" to taskId,
            "mimetype" to mimetype,
            "data0" to data0,
            "data1" to data1,
            "data2" to data2,
            "data3" to data3,
        )
        return id
    }

    fun seedCategory(taskId: Long, category: String): Long =
        seedProperty(
            taskId = taskId,
            mimetype = "vnd.android.cursor.item/category",
            data1 = category,
        )

    fun seedRelation(taskId: Long, relType: String = "PARENT", relatedUid: String): Long =
        seedProperty(
            taskId = taskId,
            mimetype = "vnd.android.cursor.item/relation",
            data2 = relType,
            data3 = relatedUid,
        )

    fun allTasks(): List<Map<String, Any?>> = tasks.map { it.toMap() }
    fun allAlarms(): List<Map<String, Any?>> = alarms.map { it.toMap() }
    fun allProperties(): List<Map<String, Any?>> = properties.map { it.toMap() }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        if (!isAvailable) return null
        if (!readPermissionGranted) {
            throw SecurityException("Missing org.dmfs.permission.READ_TASKS")
        }
        val (table, itemId) = resolveTable(uri) ?: return null
        val idKey = if (table === properties) "property_id" else "_id"
        var rows = table.filter { row ->
            (itemId == null || row[idKey] == itemId) && matchesSelection(row, selection, selectionArgs)
        }
        if (!sortOrder.isNullOrBlank()) {
            val parts = sortOrder.trim().split(Regex("\\s+"))
            val sortCol = parts[0]
            val descending = parts.getOrNull(1).equals("DESC", ignoreCase = true)
            rows = rows.sortedWith { a, b ->
                val aVal = a[sortCol]
                val bVal = b[sortCol]
                when {
                    aVal == null && bVal == null -> 0
                    aVal == null -> 1
                    bVal == null -> -1
                    else -> {
                        val cmp = if (aVal is Number && bVal is Number) {
                            aVal.toDouble().compareTo(bVal.toDouble())
                        } else {
                            compareValues(aVal.toString(), bVal.toString())
                        }
                        if (descending) -cmp else cmp
                    }
                }
            }
        }
        val columns = projection?.toList()
            ?: rows.flatMap { it.keys }.distinct().ifEmpty { defaultColumnsFor(uri) }
        val cursor = MatrixCursor(columns.toTypedArray())
        for (row in rows) {
            cursor.addRow(columns.map { col -> row[col] }.toTypedArray())
        }
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        if (!isAvailable) return null
        if (!writePermissionGranted) {
            throw SecurityException("Missing org.dmfs.permission.WRITE_TASKS")
        }
        val (table, _) = resolveTable(uri) ?: throw IllegalArgumentException("Unsupported URI: $uri")
        val id = nextId.getAndIncrement()
        val idKey = if (table === properties) "property_id" else "_id"
        val row = linkedMapOf<String, Any?>(idKey to id)
        values?.valueSet()?.forEach { entry -> row[entry.key] = entry.value }
        table += row
        return ContentUris.withAppendedId(uri, id)
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int {
        if (!isAvailable) return 0
        if (!writePermissionGranted) {
            throw SecurityException("Missing org.dmfs.permission.WRITE_TASKS")
        }
        val (table, itemId) = resolveTable(uri) ?: return 0
        val idKey = if (table === properties) "property_id" else "_id"
        var updated = 0
        for (row in table) {
            if ((itemId == null || row[idKey] == itemId) && matchesSelection(row, selection, selectionArgs)) {
                values?.valueSet()?.forEach { entry -> row[entry.key] = entry.value }
                updated++
            }
        }
        return updated
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        if (!isAvailable) return 0
        if (!writePermissionGranted) {
            throw SecurityException("Missing org.dmfs.permission.WRITE_TASKS")
        }
        val (table, itemId) = resolveTable(uri) ?: return 0
        val idKey = if (table === properties) "property_id" else "_id"
        if (itemId == null && selection.isNullOrBlank()) {
            val count = table.size
            table.clear()
            return count
        }
        val toRemove = table.filter { row ->
            (itemId == null || row[idKey] == itemId) && matchesSelection(row, selection, selectionArgs)
        }
        table.removeAll(toRemove.toSet())
        return toRemove.size
    }

    private fun matchesSelection(
        row: Map<String, Any?>,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Boolean {
        if (selection.isNullOrBlank()) return true
        if (" IN (VALUES " in selection) {
            val args = requireNotNull(selectionArgs)
            val data1 = row[DmfsTasksContract.Properties.DATA1]
            val name = data1?.takeIf { it != "" } ?: row[DmfsTasksContract.Properties.DATA0]
            return row[DmfsTasksContract.Properties.TASK_ID]?.toString() == args[0] &&
                row[DmfsTasksContract.Properties.MIMETYPE] == args[1] &&
                args.drop(2).chunked(2).any { (id, value) ->
                    row[DmfsTasksContract.Properties.ID]?.toString() == id && name == value
                }
        }
        val clauses = selection.split(Regex("""\bAND\b""", RegexOption.IGNORE_CASE))
        var argIndex = 0
        for (rawClause in clauses) {
            val clause = rawClause.trim().removeSurrounding("(", ")").trim()
            if (clause.isEmpty()) continue

            val inMatch = Regex("""^([A-Za-z0-9_]+) IN \(([?,]+)\)$""").matchEntire(clause)
            if (inMatch != null) {
                val count = inMatch.groupValues[2].count { it == '?' }
                val values = requireNotNull(selectionArgs).slice(argIndex until argIndex + count)
                if (row[inMatch.groupValues[1]]?.toString() !in values) return false
                argIndex += count
                continue
            }

            val isNullMatch = Regex("""^([A-Za-z0-9_]+)\s+IS\s+NULL$""", RegexOption.IGNORE_CASE).matchEntire(clause)
            if (isNullMatch != null) {
                val col = isNullMatch.groupValues[1]
                if (row[col] != null) return false
                continue
            }

            val isNotNullMatch = Regex("""^([A-Za-z0-9_]+)\s+IS\s+NOT\s+NULL$""", RegexOption.IGNORE_CASE).matchEntire(clause)
            if (isNotNullMatch != null) {
                val col = isNotNullMatch.groupValues[1]
                if (row[col] == null) return false
                continue
            }

            val cmpMatch = Regex("""^([A-Za-z0-9_]+)\s*(=|!=|<>)\s*(.+)$""").matchEntire(clause)
            if (cmpMatch != null) {
                val col = cmpMatch.groupValues[1]
                val op = cmpMatch.groupValues[2]
                val rhsRaw = cmpMatch.groupValues[3].trim()
                val expectedVal = if (rhsRaw == "?") {
                    val arg = selectionArgs?.getOrNull(argIndex++)
                        ?: throw IllegalArgumentException("Missing selectionArg for clause: $clause")
                    arg
                } else {
                    rhsRaw.removeSurrounding("'").removeSurrounding("\"")
                }
                val actualVal = row[col]?.toString()
                val equalsMatch = actualVal == expectedVal
                if (op == "=" && !equalsMatch) return false
                if ((op == "!=" || op == "<>") && equalsMatch) return false
                continue
            }

            throw IllegalArgumentException("Unsupported FakeDmfsTasksProvider selection clause: $clause")
        }
        return true
    }

    override fun getType(uri: Uri): String = when (uriMatcher.match(uri)) {
        CODE_TASKLISTS -> "vnd.android.cursor.dir/org.dmfs.tasks.tasklists"
        CODE_TASKLIST_ITEM -> "vnd.android.cursor.item/org.dmfs.tasks.tasklists"
        CODE_TASKS -> "vnd.android.cursor.dir/org.dmfs.tasks.tasks"
        CODE_TASK_ITEM -> "vnd.android.cursor.item/org.dmfs.tasks.tasks"
        CODE_ALARMS -> "vnd.android.cursor.dir/org.dmfs.tasks.alarms"
        CODE_ALARM_ITEM -> "vnd.android.cursor.item/org.dmfs.tasks.alarms"
        CODE_PROPERTIES -> "vnd.android.cursor.dir/org.dmfs.tasks.properties"
        CODE_PROPERTY_ITEM -> "vnd.android.cursor.item/org.dmfs.tasks.properties"
        else -> throw IllegalArgumentException("Unknown URI: $uri")
    }

    private fun resolveTable(uri: Uri): Pair<CopyOnWriteArrayList<MutableMap<String, Any?>>, Long?>? =
        when (uriMatcher.match(uri)) {
            CODE_TASKLISTS -> taskLists to null
            CODE_TASKLIST_ITEM -> taskLists to ContentUris.parseId(uri)
            CODE_TASKS -> tasks to null
            CODE_TASK_ITEM -> tasks to ContentUris.parseId(uri)
            CODE_ALARMS -> alarms to null
            CODE_ALARM_ITEM -> alarms to ContentUris.parseId(uri)
            CODE_PROPERTIES -> properties to null
            CODE_PROPERTY_ITEM -> properties to ContentUris.parseId(uri)
            else -> null
        }

    private fun defaultColumnsFor(uri: Uri): List<String> = when (uriMatcher.match(uri)) {
        CODE_TASKLISTS, CODE_TASKLIST_ITEM -> listOf("_id", "list_name", "account_name", "account_type")
        CODE_TASKS, CODE_TASK_ITEM -> listOf("_id", "list_id", "_uid", "title", "description", "status", "priority", "due", "percent_complete")
        CODE_ALARMS, CODE_ALARM_ITEM -> listOf("_id", "task_id", "alarm_time", "description")
        else -> listOf("property_id", "task_id", "mimetype", "data0")
    }

    companion object {
        const val AUTHORITY = "org.dmfs.tasks"
        val TASKLISTS_URI: Uri = Uri.parse("content://$AUTHORITY/tasklists")
        val TASKS_URI: Uri = Uri.parse("content://$AUTHORITY/tasks")
        val ALARMS_URI: Uri = Uri.parse("content://$AUTHORITY/alarms")
        val PROPERTIES_URI: Uri = Uri.parse("content://$AUTHORITY/properties")

        private const val CODE_TASKLISTS = 1
        private const val CODE_TASKLIST_ITEM = 2
        private const val CODE_TASKS = 3
        private const val CODE_TASK_ITEM = 4
        private const val CODE_ALARMS = 5
        private const val CODE_ALARM_ITEM = 6
        private const val CODE_PROPERTIES = 7
        private const val CODE_PROPERTY_ITEM = 8

        @Volatile
        var isAvailable: Boolean = true

        @Volatile
        var readPermissionGranted: Boolean = true

        @Volatile
        var writePermissionGranted: Boolean = true
    }
}
