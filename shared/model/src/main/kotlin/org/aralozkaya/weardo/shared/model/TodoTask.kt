@file:UseSerializers(InstantIso8601Serializer::class)

package org.aralozkaya.weardo.shared.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import java.time.Instant
import java.util.UUID

/**
 * RFC 5545 §3.8.1.11 VTODO STATUS values.
 */
@Serializable
enum class TaskStatus(val rfcValue: String) {
    NEEDS_ACTION("NEEDS-ACTION"),
    IN_PROCESS("IN-PROCESS"),
    COMPLETED("COMPLETED"),
    CANCELLED("CANCELLED");

    companion object {
        fun fromRfcValue(raw: String?): TaskStatus {
            val normalized = raw?.trim()?.uppercase() ?: return NEEDS_ACTION
            return when (normalized) {
                "IN-PROCESS", "IN-PROGRESS" -> IN_PROCESS
                else -> entries.firstOrNull { it.rfcValue == normalized } ?: NEEDS_ACTION
            }
        }
    }
}

/**
 * Semantic priority tiers mapped from RFC 5545 §3.8.1.9 numeric priorities (0..9).
 */
@Serializable
enum class TaskPriority(val defaultNumeric: Int) {
    UNDEFINED(0),
    HIGH(1),
    MEDIUM(5),
    LOW(9);

    companion object {
        fun fromNumeric(value: Int): TaskPriority {
            val clamped = value.coerceIn(0, 9)
            return when {
                clamped == 0 -> UNDEFINED
                clamped in 1..4 -> HIGH
                clamped == 5 -> MEDIUM
                else -> LOW
            }
        }
    }
}

@Serializable
enum class ReminderRelation {
    START,
    END,
}

@Serializable
enum class ReminderAction {
    DISPLAY,
    AUDIO,
    EMAIL,
}

/**
 * Represents a VALARM reminder attached to a VTODO task.
 * Supports relative triggers (offsetMinutes relative to DTSTART or DUE)
 * and optional absolute UTC DATE-TIME triggers (triggerAt).
 */
@Serializable
data class TaskReminder(
    val id: String = UUID.randomUUID().toString(),
    val offsetMinutes: Int = -15,
    val relation: ReminderRelation = ReminderRelation.START,
    val action: ReminderAction = ReminderAction.DISPLAY,
    val triggerAt: Instant? = null,
    val description: String? = null,
    val repeatCount: Int = 0,
    val snoozeDurationMinutes: Int? = null,
    val offsetSeconds: Int? = null,
) {
    val effectiveOffsetSeconds: Long
        get() = offsetSeconds?.toLong() ?: (offsetMinutes.toLong() * 60L)
}

@Serializable
enum class SyncState {
    SYNCED,
    PENDING_CREATE,
    PENDING_UPDATE,
    PENDING_DELETE,
    CONFLICT,
}

@Serializable
enum class RecurrenceFrequency {
    SECONDLY,
    MINUTELY,
    HOURLY,
    DAILY,
    WEEKLY,
    MONTHLY,
    YEARLY,
}

/**
 * Structured representation of an RFC 5545 RRULE for UI editing and validation.
 */
@Serializable
data class RecurrenceRule(
    val frequency: RecurrenceFrequency,
    val interval: Int = 1,
    val count: Int? = null,
    val until: Instant? = null,
    val byDay: List<String> = emptyList(),
    val byMonthDay: List<Int> = emptyList(),
    val byMonth: List<Int> = emptyList(),
    val extraParts: Map<String, String> = emptyMap(),
)

/**
 * Core VTODO domain model shared across pure-JVM CalDAV, Room storage, sync, phone, and watch UI.
 */
@Serializable
data class TodoTask(
    val id: String,
    val uid: String,
    val collectionId: String,
    val summary: String,
    val description: String? = null,
    val status: TaskStatus = TaskStatus.NEEDS_ACTION,
    val completedAt: Instant? = null,
    val priority: Int = 0,
    val dtStart: Instant? = null,
    val due: Instant? = null,
    val percentComplete: Int = 0,
    val categories: List<String> = emptyList(),
    val recurrenceRule: String? = null,
    val exDates: List<Instant> = emptyList(),
    val rDates: List<Instant> = emptyList(),
    val parentUid: String? = null,
    val reminders: List<TaskReminder> = emptyList(),
    val etag: String? = null,
    val syncState: SyncState = SyncState.SYNCED,
    val updatedAt: Instant = Instant.EPOCH,
    val extraProperties: Map<String, String> = emptyMap(),
    val sequence: Int = 0,
    val remoteHref: String? = null,
    val dtStamp: Instant? = null,
    val recurrenceId: String? = null,
    val temporalMetadata: Map<String, String> = emptyMap(),
    // Device-local recovery state, never exported to CalDAV or the Wear Data Layer.
    @kotlinx.serialization.Transient val pendingAlarmRestore: Boolean = false,
)
