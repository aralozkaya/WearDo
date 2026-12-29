package org.aralozkaya.weardo.shared.model

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * Shared pure-Kotlin date/time formatting and validation helpers.
 */
object DateTimeUtils {
    private val DATE_DISPLAY_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val DATE_TIME_DISPLAY_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun parseIsoInstantOrNull(raw: String?): Instant? {
        if (raw.isNullOrBlank()) return null
        return try {
            Instant.parse(raw.trim())
        } catch (_: DateTimeParseException) {
            null
        }
    }

    fun formatIsoInstant(instant: Instant?): String? = instant?.toString()

    fun utcStartOfDay(year: Int, month: Int, dayOfMonth: Int): Instant =
        LocalDate.of(year, month, dayOfMonth)
            .atStartOfDay(ZoneOffset.UTC)
            .toInstant()

    fun isOverdue(task: TodoTask, now: Instant = Instant.now()): Boolean {
        val due = task.due ?: return false
        if (task.status == TaskStatus.COMPLETED || task.status == TaskStatus.CANCELLED) {
            return false
        }
        return due.isBefore(now)
    }

    fun isDueToday(
        task: TodoTask,
        now: Instant = Instant.now(),
        zoneId: ZoneId = ZoneOffset.UTC,
    ): Boolean {
        val due = task.due ?: return false
        val dueDate = due.atZone(zoneId).toLocalDate()
        val today = now.atZone(zoneId).toLocalDate()
        return dueDate == today
    }

    fun formatDisplayDate(instant: Instant, zoneId: ZoneId = ZoneId.systemDefault()): String =
        DATE_DISPLAY_FORMATTER.format(instant.atZone(zoneId))

    fun formatDisplayDateTime(instant: Instant, zoneId: ZoneId = ZoneId.systemDefault()): String =
        DATE_TIME_DISPLAY_FORMATTER.format(instant.atZone(zoneId))

    fun formatOffsetMinutes(offsetMinutes: Int): String {
        val duration = Duration.ofMinutes(offsetMinutes.toLong())
        return duration.toString()
    }
}
