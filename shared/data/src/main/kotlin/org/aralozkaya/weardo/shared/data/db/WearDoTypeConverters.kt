package org.aralozkaya.weardo.shared.data.db

import androidx.room.TypeConverter
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskStatus
import java.time.Instant

class WearDoTypeConverters {
    private val json = Json { ignoreUnknownKeys = true }

    @TypeConverter
    fun instantToLong(value: Instant?): Long? = value?.toEpochMilli()

    @TypeConverter
    fun longToInstant(value: Long?): Instant? = value?.let { Instant.ofEpochMilli(it) }

    @TypeConverter
    fun instantListToString(value: List<Instant>): String =
        json.encodeToString(value.map { it.toEpochMilli() })

    @TypeConverter
    fun stringToInstantList(value: String): List<Instant> {
        if (value.isBlank()) return emptyList()
        return json.decodeFromString<List<Long>>(value).map { Instant.ofEpochMilli(it) }
    }

    @TypeConverter
    fun stringListToString(value: List<String>): String = json.encodeToString(value)

    @TypeConverter
    fun stringToStringList(value: String): List<String> {
        if (value.isBlank()) return emptyList()
        return json.decodeFromString(value)
    }

    @TypeConverter
    fun stringSetToString(value: Set<String>): String = json.encodeToString(value.toList())

    @TypeConverter
    fun stringToStringSet(value: String): Set<String> {
        if (value.isBlank()) return emptySet()
        return json.decodeFromString<List<String>>(value).toSet()
    }

    @TypeConverter
    fun stringMapToString(value: Map<String, String>): String = json.encodeToString(value)

    @TypeConverter
    fun stringToStringMap(value: String): Map<String, String> {
        if (value.isBlank()) return emptyMap()
        return json.decodeFromString(value)
    }

    @TypeConverter
    fun taskStatusToString(value: TaskStatus): String = value.name

    @TypeConverter
    fun stringToTaskStatus(value: String): TaskStatus = TaskStatus.valueOf(value)

    @TypeConverter
    fun syncStateToString(value: SyncState): String = value.name

    @TypeConverter
    fun stringToSyncState(value: String): SyncState = SyncState.valueOf(value)

    @TypeConverter
    fun reminderRelationToString(value: ReminderRelation): String = value.name

    @TypeConverter
    fun stringToReminderRelation(value: String): ReminderRelation = ReminderRelation.valueOf(value)

    @TypeConverter
    fun reminderActionToString(value: ReminderAction): String = value.name

    @TypeConverter
    fun stringToReminderAction(value: String): ReminderAction = ReminderAction.valueOf(value)

    @TypeConverter
    fun mutationOperationToString(value: MutationOperation): String = value.name

    @TypeConverter
    fun stringToMutationOperation(value: String): MutationOperation = MutationOperation.valueOf(value)
}
