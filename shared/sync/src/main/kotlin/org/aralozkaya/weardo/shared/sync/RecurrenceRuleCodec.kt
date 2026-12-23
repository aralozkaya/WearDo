package org.aralozkaya.weardo.shared.sync

import org.aralozkaya.weardo.shared.model.RecurrenceFrequency
import org.aralozkaya.weardo.shared.model.RecurrenceRule
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Pure-Kotlin RFC 5545 RRULE parser & formatter shared by Companion and Watch UIs.
 */
object RecurrenceRuleCodec {
    private val UNTIL_UTC_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private val UNTIL_LOCAL_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
    private val UNTIL_DATE_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd")

    fun parse(rawRrule: String?): RecurrenceRule? {
        val cleaned = rawRrule?.trim()
            ?.removePrefix("RRULE:")
            ?.removePrefix("rrule:")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        val parts = cleaned.split(';')
            .mapNotNull { segment ->
                val idx = segment.indexOf('=')
                if (idx <= 0) null
                else segment.substring(0, idx).trim().uppercase() to segment.substring(idx + 1).trim()
            }
            .toMap()

        val freqRaw = parts["FREQ"] ?: return null
        val frequency = runCatching { RecurrenceFrequency.valueOf(freqRaw.uppercase()) }.getOrNull()
            ?: return null

        val interval = parts["INTERVAL"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val count = parts["COUNT"]?.toIntOrNull()?.takeIf { it > 0 }
        val until = parts["UNTIL"]?.let(::parseUntil)
        val byDay = parts["BYDAY"]
            ?.split(',')
            ?.map { it.trim().uppercase() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        val byMonthDay = parts["BYMONTHDAY"]
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?: emptyList()
        val byMonth = parts["BYMONTH"]
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?: emptyList()
        val knownKeys = setOf("FREQ", "INTERVAL", "COUNT", "UNTIL", "BYDAY", "BYMONTHDAY", "BYMONTH")
        val extraParts = linkedMapOf<String, String>()
        for ((key, value) in parts) {
            if (key !in knownKeys && value.isNotEmpty()) {
                extraParts[key] = value
            }
        }

        return RecurrenceRule(
            frequency = frequency,
            interval = interval,
            count = count,
            until = until,
            byDay = byDay,
            byMonthDay = byMonthDay,
            byMonth = byMonth,
            extraParts = extraParts,
        )
    }

    fun format(rule: RecurrenceRule?): String? {
        if (rule == null) return null
        val tokens = mutableListOf("FREQ=${rule.frequency.name}")
        if (rule.interval > 1) {
            tokens += "INTERVAL=${rule.interval}"
        }
        if (rule.byDay.isNotEmpty()) {
            tokens += "BYDAY=${rule.byDay.joinToString(",") { it.trim().uppercase() }}"
        }
        if (rule.byMonthDay.isNotEmpty()) {
            tokens += "BYMONTHDAY=${rule.byMonthDay.joinToString(",")}"
        }
        if (rule.byMonth.isNotEmpty()) {
            tokens += "BYMONTH=${rule.byMonth.joinToString(",")}"
        }
        if (rule.count != null && rule.count!! > 0) {
            tokens += "COUNT=${rule.count}"
        } else if (rule.until != null) {
            tokens += "UNTIL=${UNTIL_UTC_FORMATTER.format(rule.until)}"
        }
        val hasOtherByPart = rule.hasSelector(rule.extraParts)
        for ((key, value) in rule.extraParts) {
            val cleanKey = key.trim().uppercase()
            val cleanVal = value.trim()
            if (cleanKey == "BYSETPOS" && !hasOtherByPart) continue
            if (cleanKey.isNotEmpty() && cleanVal.isNotEmpty()) {
                tokens += "$cleanKey=$cleanVal"
            }
        }
        return tokens.joinToString(";")
    }

    private fun RecurrenceRule.hasSelector(extras: Map<String, String>): Boolean =
        byDay.isNotEmpty() || byMonthDay.isNotEmpty() || byMonth.isNotEmpty() ||
            extras.any { (key, value) ->
                val name = key.trim().uppercase()
                name.startsWith("BY") && name != "BYSETPOS" && value.isNotBlank()
            }

    fun transitionFrequency(
        rule: RecurrenceRule,
        targetFrequency: RecurrenceFrequency,
    ): RecurrenceRule {
        val base = when (targetFrequency) {
            RecurrenceFrequency.MONTHLY, RecurrenceFrequency.YEARLY -> rule.copy(
                frequency = targetFrequency,
                byDay = emptyList(),
            )
            RecurrenceFrequency.WEEKLY -> rule.copy(
                frequency = targetFrequency,
                byMonthDay = emptyList(),
                byMonth = emptyList(),
            )
            else -> rule.copy(
                frequency = targetFrequency,
                byDay = emptyList(),
                byMonthDay = emptyList(),
                byMonth = emptyList(),
            )
        }
        val filteredExtras = base.extraParts.filterKeys { rawKey ->
            val upper = rawKey.trim().uppercase()
            when (upper) {
                "BYWEEKNO", "BYYEARDAY" -> targetFrequency == RecurrenceFrequency.YEARLY
                else -> true
            }
        }.toMutableMap()
        if (!base.hasSelector(filteredExtras)) {
            filteredExtras.keys.removeAll { it.trim().equals("BYSETPOS", ignoreCase = true) }
        }
        return base.copy(extraParts = filteredExtras)
    }

    private fun parseUntil(raw: String): Instant? {
        val value = raw.trim()
        return runCatching { Instant.from(UNTIL_UTC_FORMATTER.parse(value)) }.getOrNull()
            ?: runCatching {
                LocalDateTime.parse(value, UNTIL_LOCAL_FORMATTER).toInstant(ZoneOffset.UTC)
            }.getOrNull()
            ?: runCatching {
                LocalDate.parse(value, UNTIL_DATE_FORMATTER).atStartOfDay(ZoneOffset.UTC).toInstant()
            }.getOrNull()
            ?: runCatching { Instant.parse(value) }.getOrNull()
    }
}
