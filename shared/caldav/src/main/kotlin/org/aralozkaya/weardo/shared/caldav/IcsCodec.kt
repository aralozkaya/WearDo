package org.aralozkaya.weardo.shared.caldav

import biweekly.Biweekly
import biweekly.ICalDataType
import biweekly.ICalVersion
import biweekly.ICalendar
import biweekly.component.VAlarm
import biweekly.component.VTodo
import biweekly.io.ParseContext
import biweekly.io.ParseWarning
import biweekly.io.TimezoneAssignment
import biweekly.io.TimezoneInfo
import biweekly.io.WriteContext
import biweekly.io.scribe.property.RecurrenceRuleScribe
import biweekly.parameter.ICalParameters
import biweekly.parameter.Related
import biweekly.parameter.RelationshipType
import biweekly.property.Action
import biweekly.property.Categories
import biweekly.property.DateDue
import biweekly.property.DateStart
import biweekly.property.Description
import biweekly.property.ExceptionDates
import biweekly.property.ICalProperty
import biweekly.property.ProductId
import biweekly.property.RawProperty
import biweekly.property.RecurrenceDates
import biweekly.property.RecurrenceId
import biweekly.property.RecurrenceRule
import biweekly.property.RelatedTo
import biweekly.property.Status
import biweekly.property.Trigger
import biweekly.util.DateTimeComponents
import biweekly.util.Duration
import biweekly.util.ICalDate
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TaskValidation
import org.aralozkaya.weardo.shared.model.TodoTask
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.abs

class IcsParseException(
    message: String,
    cause: Throwable? = null,
) : CalDavParseException(message, cause)

/**
 * RFC 5545 VCALENDAR / VTODO codec backed by permissive-licensed `biweekly` (BSD-2-Clause)
 * with strict structural, malformed-date, TZ, clamping, RRULE, RELATED-TO, VALARM, and X-* guards.
 */
object IcsCodec {
    private val recurrenceScribe = RecurrenceRuleScribe()

    private val STRICT_STANDARD_PROPS = setOf(
        "DUE",
        "DTSTART",
        "COMPLETED",
        "EXDATE",
        "RDATE",
        "DTSTAMP",
        "LAST-MODIFIED",
        "RRULE",
        "PRIORITY",
        "PERCENT-COMPLETE",
        "STATUS",
        "SEQUENCE",
        "DURATION",
        "TRIGGER",
        "RECURRENCE-ID",
    )

    private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT)
    private val LOCAL_DATETIME_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss", Locale.ROOT)
    private val UTC_DATETIME_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC)

    private val STRICT_VALARM_PROPS = setOf(
        "TRIGGER",
        "DURATION",
        "REPEAT",
        "ACTION",
    )

    private const val RELATED_TO_EXTRA_PREFIX = "RELATED-TO;"
    private const val MAX_LINE_OCTETS = 75

    fun parseTasks(
        icsContent: String,
        defaultCollectionId: String = "local",
    ): List<TodoTask> {
        val sanitized = stripLeadingUtf8Bom(icsContent)
        if (sanitized.isBlank()) {
            throw IcsParseException("iCalendar content must not be blank.")
        }

        validateComponentFraming(sanitized)

        val warnings = mutableListOf<List<ParseWarning>>()
        val calendars = try {
            Biweekly.parse(sanitized).warnings(warnings).all()
        } catch (ex: Exception) {
            throw IcsParseException("Failed to parse iCalendar payload: ${ex.message}", ex)
        }

        if (calendars.isEmpty()) {
            throw IcsParseException("No VCALENDAR component found in input.")
        }

        checkFatalParseWarnings(warnings)

        val usedUids = HashSet<String>()
        for (cal in calendars) {
            for (vtodo in cal.todos) {
                vtodo.uid?.value?.trim()?.takeIf { it.isNotEmpty() }?.let { usedUids += it }
            }
        }

        val tasks = mutableListOf<TodoTask>()
        var taskIndex = 0
        for (cal in calendars) {
            val tzInfo = cal.timezoneInfo
            for (vtodo in cal.todos) {
                tasks += vtodoToModel(
                    vtodo = vtodo,
                    tzInfo = tzInfo,
                    defaultCollectionId = defaultCollectionId,
                    taskIndex = taskIndex,
                    usedUids = usedUids,
                )
                taskIndex++
            }
        }
        return tasks
    }

    fun exportTasks(tasks: List<TodoTask>): String {
        val calendar = ICalendar().apply {
            productId = ProductId("-//WearDo//WearDo CalDAV 1.0//EN")
        }
        val tzInfo = calendar.timezoneInfo
        for (task in tasks) {
            calendar.addTodo(modelToVTodo(task, tzInfo))
        }
        val unfolded = Biweekly.write(calendar).foldLines(false).go()
        // Biweekly prefixes global timezone IDs with "/". Restore the original IANA
        // spelling only on temporal property parameters, leaving free text intact.
        return foldIcsContent(globalTimezonePrefix.replace(unfolded, "$1"))
    }

    private val globalTimezonePrefix = Regex(
        """(?m)^((?:DTSTART|DUE|RECURRENCE-ID|EXDATE|RDATE)(?:;[^:\r\n]*)?;TZID=)/""",
    )

    private fun stripLeadingUtf8Bom(icsContent: String): String {
        var idx = 0
        while (idx < icsContent.length && (icsContent[idx] == '\uFEFF' || icsContent[idx].isWhitespace())) {
            idx++
        }
        return if (idx == 0) icsContent else icsContent.substring(idx)
    }

    private fun foldIcsContent(unfoldedIcs: String): String {
        val normalized = unfoldedIcs
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        val lines = normalized.split('\n')
        val out = StringBuilder(normalized.length + 64)
        for (index in lines.indices) {
            if (index > 0) {
                out.append("\r\n")
            }
            val line = lines[index]
            if (line.isNotEmpty()) {
                appendFoldedLine(out, line)
            }
        }
        return out.toString()
    }

    private fun appendFoldedLine(out: StringBuilder, line: String) {
        var currentOctets = 0
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            val charCount = Character.charCount(cp)
            val cpOctets = utf8OctetLength(cp)
            if (currentOctets + cpOctets > MAX_LINE_OCTETS) {
                out.append("\r\n ")
                currentOctets = 1
            }
            out.append(line, i, i + charCount)
            currentOctets += cpOctets
            i += charCount
        }
    }

    private fun utf8OctetLength(codePoint: Int): Int = when {
        codePoint <= 0x7F -> 1
        codePoint <= 0x7FF -> 2
        codePoint in 0xD800..0xDFFF -> 1
        codePoint <= 0xFFFF -> 3
        else -> 4
    }

    private fun validateComponentFraming(icsContent: String) {
        val unfolded = icsContent
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .replace(Regex("\n[ \t]"), "")
        val rawLines = unfolded.split('\n')
        var hasVCalendar = false
        var vCalendarDepth = 0
        var vTodoDepth = 0
        var vEventDepth = 0
        var vAlarmDepth = 0

        for (raw in rawLines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.equals("BEGIN:VCALENDAR", ignoreCase = true) -> {
                    hasVCalendar = true
                    vCalendarDepth++
                }
                line.equals("END:VCALENDAR", ignoreCase = true) -> {
                    if (vAlarmDepth > 0) {
                        throw IcsParseException("Unclosed VALARM component before END:VCALENDAR.")
                    }
                    if (vTodoDepth > 0) {
                        throw IcsParseException("Unclosed VTODO component before END:VCALENDAR.")
                    }
                    if (vEventDepth > 0) {
                        throw IcsParseException("Unclosed VEVENT component before END:VCALENDAR.")
                    }
                    vCalendarDepth--
                    if (vCalendarDepth < 0) {
                        throw IcsParseException("Unmatched END:VCALENDAR.")
                    }
                }
                line.equals("BEGIN:VTODO", ignoreCase = true) -> {
                    if (vCalendarDepth <= 0) {
                        throw IcsParseException("VTODO encountered outside VCALENDAR.")
                    }
                    vTodoDepth++
                }
                line.equals("END:VTODO", ignoreCase = true) -> {
                    if (vAlarmDepth > 0) {
                        throw IcsParseException("Unclosed VALARM component before END:VTODO.")
                    }
                    vTodoDepth--
                    if (vTodoDepth < 0) {
                        throw IcsParseException("Unmatched END:VTODO.")
                    }
                }
                line.equals("BEGIN:VEVENT", ignoreCase = true) -> {
                    if (vCalendarDepth <= 0) {
                        throw IcsParseException("VEVENT encountered outside VCALENDAR.")
                    }
                    vEventDepth++
                }
                line.equals("END:VEVENT", ignoreCase = true) -> {
                    if (vAlarmDepth > 0) {
                        throw IcsParseException("Unclosed VALARM component before END:VEVENT.")
                    }
                    vEventDepth--
                    if (vEventDepth < 0) {
                        throw IcsParseException("Unmatched END:VEVENT.")
                    }
                }
                line.equals("BEGIN:VALARM", ignoreCase = true) -> {
                    if (vCalendarDepth <= 0) {
                        throw IcsParseException("VALARM encountered outside VCALENDAR.")
                    }
                    if (vAlarmDepth > 0) {
                        throw IcsParseException("Nested VALARM component is not allowed.")
                    }
                    if (vTodoDepth == 0 && vEventDepth == 0) {
                        throw IcsParseException("VALARM must be enclosed within VTODO or VEVENT.")
                    }
                    vAlarmDepth++
                }
                line.equals("END:VALARM", ignoreCase = true) -> {
                    vAlarmDepth--
                    if (vAlarmDepth < 0) {
                        throw IcsParseException("Unmatched END:VALARM.")
                    }
                }
            }
        }

        if (!hasVCalendar) {
            throw IcsParseException("Missing BEGIN:VCALENDAR.")
        }
        if (vCalendarDepth != 0) {
            throw IcsParseException("Unclosed VCALENDAR component (missing END:VCALENDAR).")
        }
        if (vTodoDepth != 0) {
            throw IcsParseException("Unclosed VTODO component (missing END:VTODO).")
        }
        if (vEventDepth != 0) {
            throw IcsParseException("Unclosed VEVENT component (missing END:VEVENT).")
        }
        if (vAlarmDepth != 0) {
            throw IcsParseException("Unclosed VALARM component (missing END:VALARM).")
        }
    }

    private fun checkFatalParseWarnings(warningsPerCalendar: List<List<ParseWarning>>) {
        for (calWarnings in warningsPerCalendar) {
            for (warning in calWarnings) {
                val code = warning.code
                val message = warning.message ?: ""
                if (code == 7 || code == 17 || code == 18 || code == 25) {
                    throw IcsParseException("Malformed iCalendar property (code=$code): $message")
                }
            }
        }
    }

    private fun vtodoToModel(
        vtodo: VTodo,
        tzInfo: TimezoneInfo,
        defaultCollectionId: String,
        taskIndex: Int,
        usedUids: MutableSet<String>,
    ): TodoTask {
        // Biweekly moves failed standard properties (such as DUE:NOTADATE) into experimentalProperties.
        for (rawProp in vtodo.experimentalProperties) {
            val upperName = rawProp.name.uppercase()
            if (upperName in STRICT_STANDARD_PROPS) {
                throw IcsParseException(
                    "Malformed standard property $upperName could not be parsed: ${rawProp.value}",
                )
            }
        }

        val summary = vtodo.summary?.value?.let(::normalizeNewlines) ?: ""
        val description = vtodo.description?.value?.let(::normalizeNewlines)
        val rawUid = vtodo.uid?.value?.let(::normalizeNewlines)?.trim()?.takeIf { it.isNotEmpty() }
        val uid = rawUid ?: generateFallbackUid(
            vtodo = vtodo,
            summary = summary,
            description = description,
            taskIndex = taskIndex,
            usedUids = usedUids,
        )

        val status = TaskStatus.fromRfcValue(vtodo.status?.value)
        val completedAt = vtodo.completed?.value?.let { icDateToInstant(it) }
        val priority = TaskValidation.clampPriority(vtodo.priority?.value ?: 0)
        val percentComplete = TaskValidation.clampPercentComplete(vtodo.percentComplete?.value ?: 0)

        val dtStartProp = vtodo.dateStart
        val dtStart = dtStartProp?.value?.let { icDateToInstant(it) }
        val explicitDueProp = vtodo.dateDue
        val explicitDue = explicitDueProp?.value?.let { icDateToInstant(it) }
        val duration = vtodo.duration?.value
        val due = when {
            explicitDue != null -> explicitDue
            dtStart != null && duration != null -> addDurationUtc(dtStart, duration)
            else -> null
        }

        val temporalMetadata = linkedMapOf<String, String>()
        if (dtStartProp?.value != null && dtStart != null) {
            encodeTemporalSpec(dtStartProp, dtStartProp.value, dtStart, tzInfo)?.let {
                temporalMetadata["DTSTART"] = it
            }
        }
        if (explicitDueProp?.value != null && explicitDue != null) {
            encodeTemporalSpec(explicitDueProp, explicitDueProp.value, explicitDue, tzInfo)?.let {
                temporalMetadata["DUE"] = it
            }
        }

        val recurrenceIdProp = vtodo.recurrenceId
        val recurrenceId = recurrenceIdProp?.value?.let { recDate ->
            formatRecurrenceId(recurrenceIdProp, recDate, tzInfo)
        }
        val taskId = if (recurrenceId != null) "$uid#$recurrenceId" else uid

        val categories = TaskValidation.sanitizeCategories(
            vtodo.categories.flatMap { it.values }.map(::normalizeNewlines),
        )

        val recurrenceRule = vtodo.recurrenceRule?.let { rrule ->
            if (rrule.value?.frequency == null) {
                throw IcsParseException("Malformed RRULE: missing required FREQ part.")
            }
            recurrenceScribe.writeText(
                rrule,
                WriteContext(ICalVersion.V2_0, tzInfo, null),
            )
        }

        val exDates = mutableListOf<Instant>()
        val exDateSpecs = mutableListOf<String>()
        for (exProp in vtodo.exceptionDates) {
            for (d in exProp.values) {
                val inst = icDateToInstant(d)
                exDates += inst
                exDateSpecs += encodeTemporalSpec(exProp, d, inst, tzInfo) ?: "UTC|${inst.toEpochMilli()}"
            }
        }
        if (exDateSpecs.any { !it.startsWith("UTC|") }) {
            temporalMetadata["EXDATE"] = exDateSpecs.joinToString(",")
        }

        val rDates = mutableListOf<Instant>()
        val rDateSpecs = mutableListOf<String>()
        for (rdProp in vtodo.recurrenceDates) {
            for (d in rdProp.dates) {
                val inst = icDateToInstant(d)
                rDates += inst
                rDateSpecs += encodeTemporalSpec(rdProp, d, inst, tzInfo) ?: "UTC|${inst.toEpochMilli()}"
            }
        }
        if (rDateSpecs.any { !it.startsWith("UTC|") }) {
            temporalMetadata["RDATE"] = rDateSpecs.joinToString(",")
        }

        var parentUid: String? = null
        val extraProps = linkedMapOf<String, String>()
        var nonParentRelIndex = 0

        for (rel in vtodo.relatedTo) {
            val targetUid = rel.value?.let(::normalizeNewlines)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val relType = rel.relationshipType
            // Per RFC 5545 §3.8.4.5: omitted RELTYPE defaults to PARENT.
            if (relType == null || relType == RelationshipType.PARENT) {
                if (parentUid == null && targetUid != uid) {
                    parentUid = targetUid
                }
            } else {
                val baseKey = "${RELATED_TO_EXTRA_PREFIX}RELTYPE=${relType.value}"
                val key = if (baseKey !in extraProps) {
                    baseKey
                } else {
                    nonParentRelIndex++
                    "$baseKey#$nonParentRelIndex"
                }
                extraProps[key] = targetUid
            }
        }

        val dupExtraIndices = mutableMapOf<String, Int>()
        for (rawProp in vtodo.experimentalProperties) {
            val upper = rawProp.name.uppercase()
            if (upper in STRICT_STANDARD_PROPS) continue
            val baseKey = encodeRawPropertyKey(rawProp)
            val key = if (baseKey !in extraProps) {
                baseKey
            } else {
                val next = (dupExtraIndices[baseKey] ?: 1) + 1
                dupExtraIndices[baseKey] = next
                "$baseKey#$next"
            }
            extraProps[key] = rawProp.value ?: ""
        }

        val reminders = vtodo.alarms.mapIndexedNotNull { index, alarm ->
            for (rawProp in alarm.experimentalProperties) {
                val upperName = rawProp.name.uppercase()
                if (upperName in STRICT_VALARM_PROPS || upperName in STRICT_STANDARD_PROPS) {
                    throw IcsParseException(
                        "Malformed VALARM property $upperName could not be parsed: ${rawProp.value}",
                    )
                }
            }
            alarmToReminder(taskId, index, alarm)
        }

        val dtStamp = vtodo.dateTimeStamp?.value?.let { icDateToInstant(it) }
        val updatedAt = vtodo.lastModified?.value?.let { icDateToInstant(it) }
            ?: dtStamp
            ?: Instant.now()

        val sequence = (vtodo.sequence?.value ?: 0).coerceAtLeast(0)

        return TodoTask(
            id = taskId,
            uid = uid,
            collectionId = defaultCollectionId,
            summary = summary,
            description = description,
            status = status,
            completedAt = completedAt,
            priority = priority,
            dtStart = dtStart,
            due = due,
            percentComplete = percentComplete,
            categories = categories,
            recurrenceRule = recurrenceRule,
            exDates = exDates,
            rDates = rDates,
            parentUid = parentUid,
            reminders = reminders,
            etag = null,
            syncState = SyncState.SYNCED,
            updatedAt = updatedAt,
            extraProperties = extraProps,
            sequence = sequence,
            dtStamp = dtStamp,
            recurrenceId = recurrenceId,
            temporalMetadata = temporalMetadata,
        )
    }

    private fun modelToVTodo(task: TodoTask, tzInfo: TimezoneInfo): VTodo {
        val vtodo = VTodo()
        vtodo.setUid(task.uid)
        vtodo.setDateTimeStamp(Date.from(task.dtStamp ?: task.updatedAt))
        vtodo.setLastModified(Date.from(task.updatedAt))
        vtodo.setSequence(task.sequence.coerceAtLeast(0))
        vtodo.setSummary(task.summary)
        task.description?.let { vtodo.setDescription(it) }

        task.recurrenceId?.takeIf { it.isNotBlank() }?.let { rawRecId ->
            val recProp = buildRecurrenceIdProperty(rawRecId, tzInfo)
            vtodo.recurrenceId = recProp
        }

        val status = when (task.status) {
            TaskStatus.NEEDS_ACTION -> Status.needsAction()
            TaskStatus.IN_PROCESS -> Status(TaskStatus.IN_PROCESS.rfcValue)
            TaskStatus.COMPLETED -> Status.completed()
            TaskStatus.CANCELLED -> Status.cancelled()
        }
        vtodo.status = status

        if (task.status == TaskStatus.COMPLETED) {
            vtodo.setCompleted(Date.from(task.completedAt ?: task.updatedAt))
        } else {
            task.completedAt?.let { vtodo.setCompleted(Date.from(it)) }
        }

        val clampedPriority = TaskValidation.clampPriority(task.priority)
        if (clampedPriority > 0) {
            vtodo.setPriority(clampedPriority)
        }

        val clampedPercent = TaskValidation.clampPercentComplete(task.percentComplete)
        if (clampedPercent > 0 || task.status == TaskStatus.COMPLETED) {
            vtodo.setPercentComplete(clampedPercent)
        }

        task.dtStart?.let { dtStart ->
            val dateStart = DateStart(Date.from(dtStart))
            applyTemporalSpec(dateStart, dtStart, task.temporalMetadata["DTSTART"], tzInfo) { updated ->
                dateStart.value = updated
            }
            vtodo.dateStart = dateStart
        }
        task.due?.let { due ->
            val dateDue = DateDue(Date.from(due))
            applyTemporalSpec(dateDue, due, task.temporalMetadata["DUE"], tzInfo) { updated ->
                dateDue.value = updated
            }
            vtodo.dateDue = dateDue
        }

        val categories = TaskValidation.sanitizeCategories(task.categories)
        if (categories.isNotEmpty()) {
            vtodo.addCategories(Categories(categories))
        }

        val rruleRaw = task.recurrenceRule?.trim()?.takeIf { it.isNotEmpty() }
        if (rruleRaw != null) {
            val ctx = ParseContext().apply { version = ICalVersion.V2_0 }
            val parsedRRule = try {
                recurrenceScribe.parseText(
                    rruleRaw,
                    ICalDataType.RECUR,
                    ICalParameters(),
                    ctx,
                )
            } catch (ex: Exception) {
                throw IcsParseException("Malformed recurrence rule '$rruleRaw': ${ex.message}", ex)
            }
            val fatalWarning = ctx.warnings.firstOrNull {
                it.code == 7 || it.code == 17 || it.code == 18 || it.code == 25
            }
            if (fatalWarning != null) {
                throw IcsParseException(
                    "Malformed recurrence rule '$rruleRaw' (code=${fatalWarning.code}): ${fatalWarning.message}",
                )
            }
            if (parsedRRule !is RecurrenceRule || parsedRRule.value?.frequency == null) {
                throw IcsParseException("Malformed recurrence rule '$rruleRaw': missing required FREQ part.")
            }
            vtodo.recurrenceRule = parsedRRule
        }

        if (task.exDates.isNotEmpty()) {
            val specs = task.temporalMetadata["EXDATE"]?.split(',')?.takeIf { it.size == task.exDates.size }
            if (specs != null) {
                val grouped = linkedMapOf<String, MutableList<Pair<Instant, String>>>()
                task.exDates.forEachIndexed { idx, inst ->
                    val spec = specs[idx]
                    val groupKey = temporalGroupKey(spec, inst)
                    grouped.getOrPut(groupKey) { mutableListOf() }.add(inst to spec)
                }
                for ((_, entries) in grouped) {
                    val ex = ExceptionDates()
                    applyTemporalGroupContext(ex, entries.first().second, entries.first().first, tzInfo)
                    for ((inst, spec) in entries) {
                        ex.values.add(buildICalDateForSpec(inst, spec))
                    }
                    vtodo.addExceptionDates(ex)
                }
            } else {
                val ex = ExceptionDates()
                task.exDates.forEach { ex.values.add(ICalDate(Date.from(it), true)) }
                vtodo.addExceptionDates(ex)
            }
        }

        if (task.rDates.isNotEmpty()) {
            val specs = task.temporalMetadata["RDATE"]?.split(',')?.takeIf { it.size == task.rDates.size }
            if (specs != null) {
                val grouped = linkedMapOf<String, MutableList<Pair<Instant, String>>>()
                task.rDates.forEachIndexed { idx, inst ->
                    val spec = specs[idx]
                    val groupKey = temporalGroupKey(spec, inst)
                    grouped.getOrPut(groupKey) { mutableListOf() }.add(inst to spec)
                }
                for ((_, entries) in grouped) {
                    val rd = RecurrenceDates()
                    applyTemporalGroupContext(rd, entries.first().second, entries.first().first, tzInfo)
                    for ((inst, spec) in entries) {
                        rd.dates.add(buildICalDateForSpec(inst, spec))
                    }
                    vtodo.addRecurrenceDates(rd)
                }
            } else {
                val rd = RecurrenceDates()
                task.rDates.forEach { rd.dates.add(ICalDate(Date.from(it), true)) }
                vtodo.addRecurrenceDates(rd)
            }
        }

        val sanitizedParent = TaskValidation.sanitizeParentUid(task.uid, task.parentUid)
        if (sanitizedParent != null) {
            val rel = RelatedTo(sanitizedParent).apply {
                relationshipType = RelationshipType.PARENT
            }
            vtodo.addRelatedTo(rel)
        }

        for ((rawKey, rawValue) in task.extraProperties) {
            if (rawKey.startsWith(RELATED_TO_EXTRA_PREFIX, ignoreCase = true)) {
                val relTypeToken = rawKey
                    .substringAfter("RELTYPE=", "")
                    .substringBefore("#")
                    .trim()
                if (relTypeToken.isNotEmpty() && rawValue.isNotBlank()) {
                    val rel = RelatedTo(rawValue).apply {
                        relationshipType = RelationshipType.get(relTypeToken)
                    }
                    vtodo.addRelatedTo(rel)
                }
                continue
            }

            val strippedKey = stripDuplicateSuffix(rawKey)
            val propName = strippedKey.substringBefore(';').trim()
            if (propName.isEmpty() || propName.uppercase() in STRICT_STANDARD_PROPS) {
                continue
            }
            val rawProp = vtodo.addExperimentalProperty(propName, rawValue)
            if (';' in strippedKey) {
                val paramPart = strippedKey.substringAfter(';')
                for (segment in paramPart.split(';')) {
                    val eqIdx = segment.indexOf('=')
                    if (eqIdx > 0) {
                        val pName = segment.substring(0, eqIdx).trim()
                        val pVals = segment.substring(eqIdx + 1).split(',')
                        pVals.forEach { v -> rawProp.parameters.put(pName, percentDecodeParamValue(v.trim())) }
                    }
                }
            }
        }

        for (reminder in task.reminders) {
            vtodo.addAlarm(reminderToAlarm(reminder, task.summary))
        }

        return vtodo
    }

    private fun addDurationUtc(start: Instant, duration: Duration): Instant {
        val sign = if (duration.isPrior) -1L else 1L
        val weeks = (duration.weeks ?: 0).toLong() * sign
        val days = (duration.days ?: 0).toLong() * sign
        val hours = (duration.hours ?: 0).toLong() * sign
        val minutes = (duration.minutes ?: 0).toLong() * sign
        val seconds = (duration.seconds ?: 0).toLong() * sign

        return ZonedDateTime.ofInstant(start, ZoneOffset.UTC)
            .plusWeeks(weeks)
            .plusDays(days)
            .plusHours(hours)
            .plusMinutes(minutes)
            .plusSeconds(seconds)
            .toInstant()
    }

    private fun icDateToInstant(date: Date): Instant {
        if (date is ICalDate && !date.hasTime()) {
            val rc = date.rawComponents
            if (rc != null) {
                return DateTimeUtils.utcStartOfDay(rc.year, rc.month, rc.date)
            }
        }
        return Instant.ofEpochMilli(date.time)
    }

    private fun alarmToReminder(
        taskUid: String,
        index: Int,
        alarm: VAlarm,
    ): TaskReminder? {
        val actionProp = alarm.action ?: return null
        val triggerProp = alarm.trigger ?: return null

        val action = when {
            actionProp.isAudio -> ReminderAction.AUDIO
            actionProp.isEmail -> ReminderAction.EMAIL
            else -> ReminderAction.DISPLAY
        }

        val triggerDate = triggerProp.date
        val triggerDuration = triggerProp.duration
        if (triggerDate == null && triggerDuration == null) {
            return null
        }

        val relation = if (triggerProp.related == Related.END) {
            ReminderRelation.END
        } else {
            ReminderRelation.START
        }

        val offsetSeconds = if (triggerDuration != null) {
            durationToSignedSeconds(triggerDuration)
        } else {
            0L
        }
        val offsetMinutes = (offsetSeconds / 60L).toInt()

        val triggerAt = triggerDate?.let { icDateToInstant(it) }
        val repeatCount = (alarm.repeat?.value ?: 0).coerceAtLeast(0)
        val snoozeMinutes = alarm.duration?.value?.let { abs((durationToSignedSeconds(it) / 60L).toInt()) }

        return TaskReminder(
            id = "$taskUid-alarm-$index",
            offsetMinutes = offsetMinutes,
            relation = relation,
            action = action,
            triggerAt = triggerAt,
            description = (alarm.description?.value ?: alarm.summary?.value)?.let(::normalizeNewlines),
            repeatCount = repeatCount,
            snoozeDurationMinutes = snoozeMinutes,
            offsetSeconds = if (triggerDuration != null) offsetSeconds.toInt() else null,
        )
    }

    private fun reminderToAlarm(reminder: TaskReminder, fallbackSummary: String): VAlarm {
        val trigger = if (reminder.triggerAt != null) {
            Trigger(Date.from(reminder.triggerAt))
        } else {
            val totalSeconds = reminder.effectiveOffsetSeconds
            val absSec = abs(totalSeconds)
            val days = (absSec / 86_400L).toInt()
            val remAfterDays = absSec % 86_400L
            val hours = (remAfterDays / 3_600L).toInt()
            val remAfterHours = remAfterDays % 3_600L
            val minutes = (remAfterHours / 60L).toInt()
            val seconds = (remAfterHours % 60L).toInt()
            val durationBuilder = Duration.builder().prior(totalSeconds < 0)
            if (days > 0) durationBuilder.days(days)
            if (hours > 0) durationBuilder.hours(hours)
            if (minutes > 0 || (days == 0 && hours == 0 && seconds == 0)) durationBuilder.minutes(minutes)
            if (seconds > 0) durationBuilder.seconds(seconds)
            val related = if (reminder.relation == ReminderRelation.END) {
                Related.END
            } else {
                Related.START
            }
            Trigger(durationBuilder.build(), related)
        }

        val alarm = when (reminder.action) {
            ReminderAction.AUDIO -> VAlarm.audio(trigger)
            ReminderAction.EMAIL -> VAlarm(Action.email(), trigger).apply {
                summary = biweekly.property.Summary(reminder.description ?: fallbackSummary)
                description = Description(reminder.description ?: fallbackSummary)
            }
            ReminderAction.DISPLAY -> VAlarm.display(
                trigger,
                reminder.description ?: fallbackSummary,
            )
        }

        if (reminder.action == ReminderAction.AUDIO && !reminder.description.isNullOrBlank()) {
            alarm.description = Description(reminder.description)
        }

        if (reminder.repeatCount > 0) {
            alarm.setRepeat(reminder.repeatCount)
            val snoozeMins = (reminder.snoozeDurationMinutes ?: 10).coerceAtLeast(1)
            alarm.setDuration(Duration.builder().minutes(snoozeMins).build())
        }

        return alarm
    }

    private fun durationToSignedSeconds(duration: Duration): Long {
        val weeks = (duration.weeks ?: 0).toLong()
        val days = (duration.days ?: 0).toLong()
        val hours = (duration.hours ?: 0).toLong()
        val minutes = (duration.minutes ?: 0).toLong()
        val seconds = (duration.seconds ?: 0).toLong()
        val totalSeconds = (weeks * 7L * 86_400L) + (days * 86_400L) + (hours * 3_600L) + (minutes * 60L) + seconds
        return if (duration.isPrior) -totalSeconds else totalSeconds
    }

    private fun encodeTemporalSpec(
        prop: ICalProperty,
        date: ICalDate,
        instant: Instant,
        tzInfo: TimezoneInfo,
    ): String? {
        if (!date.hasTime()) {
            val rc = date.rawComponents
            val dateText = if (rc != null) {
                String.format(Locale.ROOT, "%04d%02d%02d", rc.year, rc.month, rc.date)
            } else {
                DATE_FORMATTER.format(instant.atZone(ZoneOffset.UTC).toLocalDate())
            }
            return "DATE:$dateText|${instant.toEpochMilli()}"
        }
        val assignedTz = tzInfo.getTimezone(prop)
        val tzId = assignedTz?.globalId?.takeIf { it.isNotBlank() }
            ?: prop.parameters?.timezoneId?.takeIf { it.isNotBlank() }
        if (tzId != null && !tzId.equals("UTC", ignoreCase = true) && !tzId.equals("Etc/UTC", ignoreCase = true)) {
            return "TZID:$tzId|${instant.toEpochMilli()}"
        }
        if (tzInfo.isFloating(prop)) {
            val rc = date.rawComponents
            val localText = if (rc != null) {
                String.format(Locale.ROOT, "%04d%02d%02dT%02d%02d%02d", rc.year, rc.month, rc.date, rc.hour, rc.minute, rc.second)
            } else {
                LOCAL_DATETIME_FORMATTER.format(LocalDateTime.ofInstant(instant, ZoneOffset.UTC))
            }
            return "FLOATING:$localText|${instant.toEpochMilli()}"
        }
        return null
    }

    private fun formatRecurrenceId(
        prop: RecurrenceId,
        date: ICalDate,
        tzInfo: TimezoneInfo,
    ): String {
        if (!date.hasTime()) {
            val rc = date.rawComponents
            val dateText = if (rc != null) {
                String.format(Locale.ROOT, "%04d%02d%02d", rc.year, rc.month, rc.date)
            } else {
                DATE_FORMATTER.format(icDateToInstant(date).atZone(ZoneOffset.UTC).toLocalDate())
            }
            return "DATE:$dateText"
        }
        val assignedTz = tzInfo.getTimezone(prop)
        val tzId = assignedTz?.globalId?.takeIf { it.isNotBlank() }
            ?: prop.parameters?.timezoneId?.takeIf { it.isNotBlank() }
        val rc = date.rawComponents
        if (tzId != null && !tzId.equals("UTC", ignoreCase = true) && !tzId.equals("Etc/UTC", ignoreCase = true)) {
            val localText = if (rc != null) {
                String.format(Locale.ROOT, "%04d%02d%02dT%02d%02d%02d", rc.year, rc.month, rc.date, rc.hour, rc.minute, rc.second)
            } else {
                val zone = runCatching { ZoneId.of(tzId) }.getOrDefault(ZoneOffset.UTC)
                LOCAL_DATETIME_FORMATTER.format(LocalDateTime.ofInstant(icDateToInstant(date), zone))
            }
            return "TZID=$tzId:$localText"
        }
        if (tzInfo.isFloating(prop)) {
            val localText = if (rc != null) {
                String.format(Locale.ROOT, "%04d%02d%02dT%02d%02d%02d", rc.year, rc.month, rc.date, rc.hour, rc.minute, rc.second)
            } else {
                LOCAL_DATETIME_FORMATTER.format(LocalDateTime.ofInstant(icDateToInstant(date), ZoneOffset.UTC))
            }
            return "FLOATING:$localText"
        }
        return UTC_DATETIME_FORMATTER.format(icDateToInstant(date))
    }

    private fun buildRecurrenceIdProperty(rawRecId: String, tzInfo: TimezoneInfo): RecurrenceId {
        return when {
            rawRecId.startsWith("DATE:") -> {
                val dateStr = rawRecId.removePrefix("DATE:")
                val ld = LocalDate.parse(dateStr, DATE_FORMATTER)
                val comps = DateTimeComponents(ld.year, ld.monthValue, ld.dayOfMonth)
                RecurrenceId(ICalDate(comps, false))
            }
            rawRecId.startsWith("TZID=") -> {
                val afterPrefix = rawRecId.removePrefix("TZID=")
                val tzId = afterPrefix.substringBefore(':')
                val dtStr = afterPrefix.substringAfter(':')
                val ldt = LocalDateTime.parse(dtStr, LOCAL_DATETIME_FORMATTER)
                val tz = TimeZone.getTimeZone(tzId)
                val comps = DateTimeComponents(ldt.year, ldt.monthValue, ldt.dayOfMonth, ldt.hour, ldt.minute, ldt.second, false)
                val instant = ldt.atZone(tz.toZoneId()).toInstant()
                val prop = RecurrenceId(ICalDate(Date.from(instant), comps, true))
                tzInfo.setTimezone(prop, TimezoneAssignment(tz, tzId))
                prop
            }
            rawRecId.startsWith("FLOATING:") -> {
                val dtStr = rawRecId.removePrefix("FLOATING:")
                val ldt = LocalDateTime.parse(dtStr, LOCAL_DATETIME_FORMATTER)
                val comps = DateTimeComponents(ldt.year, ldt.monthValue, ldt.dayOfMonth, ldt.hour, ldt.minute, ldt.second, false)
                val prop = RecurrenceId(ICalDate(comps, true))
                tzInfo.setFloating(prop, true)
                prop
            }
            else -> {
                val inst = runCatching { Instant.from(UTC_DATETIME_FORMATTER.parse(rawRecId)) }
                    .getOrElse { Instant.parse(rawRecId) }
                RecurrenceId(ICalDate(Date.from(inst), true))
            }
        }
    }

    private fun applyTemporalSpec(
        prop: ICalProperty,
        instant: Instant,
        spec: String?,
        tzInfo: TimezoneInfo,
        setDate: (ICalDate) -> Unit,
    ) {
        if (spec == null) return
        val expectedMillis = spec.substringAfterLast('|', "").toLongOrNull() ?: return
        if (expectedMillis != instant.toEpochMilli()) return
        val descriptor = spec.substringBeforeLast('|')
        when {
            descriptor.startsWith("DATE:") -> {
                val ld = LocalDate.parse(descriptor.removePrefix("DATE:"), DATE_FORMATTER)
                setDate(ICalDate(DateTimeComponents(ld.year, ld.monthValue, ld.dayOfMonth), false))
            }
            descriptor.startsWith("TZID:") -> {
                val tzId = descriptor.removePrefix("TZID:")
                val tz = TimeZone.getTimeZone(tzId)
                val zdt = instant.atZone(tz.toZoneId())
                val comps = DateTimeComponents(zdt.year, zdt.monthValue, zdt.dayOfMonth, zdt.hour, zdt.minute, zdt.second, false)
                setDate(ICalDate(Date.from(instant), comps, true))
                tzInfo.setTimezone(prop, TimezoneAssignment(tz, tzId))
            }
            descriptor.startsWith("FLOATING:") -> {
                val ldt = LocalDateTime.parse(descriptor.removePrefix("FLOATING:"), LOCAL_DATETIME_FORMATTER)
                val comps = DateTimeComponents(ldt.year, ldt.monthValue, ldt.dayOfMonth, ldt.hour, ldt.minute, ldt.second, false)
                setDate(ICalDate(comps, true))
                tzInfo.setFloating(prop, true)
            }
        }
    }

    private fun temporalGroupKey(spec: String, instant: Instant): String {
        val expectedMillis = spec.substringAfterLast('|', "").toLongOrNull()
        if (expectedMillis == null || expectedMillis != instant.toEpochMilli()) return "UTC"
        val descriptor = spec.substringBeforeLast('|')
        return when {
            descriptor.startsWith("DATE:") -> "DATE"
            descriptor.startsWith("TZID:") -> "TZID:${descriptor.removePrefix("TZID:")}"
            descriptor.startsWith("FLOATING:") -> "FLOATING"
            else -> "UTC"
        }
    }

    private fun applyTemporalGroupContext(
        prop: ICalProperty,
        spec: String,
        instant: Instant,
        tzInfo: TimezoneInfo,
    ) {
        val groupKey = temporalGroupKey(spec, instant)
        when {
            groupKey.startsWith("TZID:") -> {
                val tzId = groupKey.removePrefix("TZID:")
                val tz = TimeZone.getTimeZone(tzId)
                tzInfo.setTimezone(prop, TimezoneAssignment(tz, tzId))
            }
            groupKey == "FLOATING" -> tzInfo.setFloating(prop, true)
        }
    }

    private fun buildICalDateForSpec(instant: Instant, spec: String): ICalDate {
        val expectedMillis = spec.substringAfterLast('|', "").toLongOrNull()
        if (expectedMillis == null || expectedMillis != instant.toEpochMilli()) {
            return ICalDate(Date.from(instant), true)
        }
        val descriptor = spec.substringBeforeLast('|')
        return when {
            descriptor.startsWith("DATE:") -> {
                val ld = LocalDate.parse(descriptor.removePrefix("DATE:"), DATE_FORMATTER)
                ICalDate(DateTimeComponents(ld.year, ld.monthValue, ld.dayOfMonth), false)
            }
            descriptor.startsWith("TZID:") -> {
                val tzId = descriptor.removePrefix("TZID:")
                val zdt = instant.atZone(TimeZone.getTimeZone(tzId).toZoneId())
                val comps = DateTimeComponents(zdt.year, zdt.monthValue, zdt.dayOfMonth, zdt.hour, zdt.minute, zdt.second, false)
                ICalDate(Date.from(instant), comps, true)
            }
            descriptor.startsWith("FLOATING:") -> {
                val ldt = LocalDateTime.parse(descriptor.removePrefix("FLOATING:"), LOCAL_DATETIME_FORMATTER)
                val comps = DateTimeComponents(ldt.year, ldt.monthValue, ldt.dayOfMonth, ldt.hour, ldt.minute, ldt.second, false)
                ICalDate(comps, true)
            }
            else -> ICalDate(Date.from(instant), true)
        }
    }

    private fun stripDuplicateSuffix(rawKey: String): String {
        val hashIdx = rawKey.lastIndexOf('#')
        if (hashIdx <= 0) return rawKey
        val suffix = rawKey.substring(hashIdx + 1)
        return if (suffix.isNotEmpty() && suffix.all { it.isDigit() }) {
            rawKey.substring(0, hashIdx)
        } else {
            rawKey
        }
    }

    private fun percentEncodeParamValue(value: String): String {
        val sb = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '%' -> sb.append("%25")
                ';' -> sb.append("%3B")
                ',' -> sb.append("%2C")
                '=' -> sb.append("%3D")
                '"' -> sb.append("%22")
                '#' -> sb.append("%23")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun percentDecodeParamValue(value: String): String {
        if ('%' !in value) return value
        return value
            .replace("%23", "#")
            .replace("%22", "\"")
            .replace("%3D", "=")
            .replace("%2C", ",")
            .replace("%3B", ";")
            .replace("%25", "%")
    }

    private fun encodeRawPropertyKey(rawProp: RawProperty): String {
        val params = rawProp.parameters
        if (params == null || params.isEmpty) {
            return rawProp.name
        }
        val paramSuffix = params.asMap().entries
            .sortedBy { it.key }
            .joinToString(";") { (k, values) ->
                "$k=${values.joinToString(",") { percentEncodeParamValue(it) }}"
            }
        return "${rawProp.name};$paramSuffix"
    }

    private fun normalizeNewlines(value: String): String = value.replace("\r\n", "\n")

    private fun generateFallbackUid(
        vtodo: VTodo,
        summary: String,
        description: String?,
        taskIndex: Int,
        usedUids: MutableSet<String>,
    ): String {
        var salt = 0
        while (true) {
            val seed = "$taskIndex|$salt|$summary|$description|" +
                "${vtodo.dateStart?.value?.time}|${vtodo.dateDue?.value?.time}|${vtodo.dateTimeStamp?.value?.time}"
            val candidate = UUID.nameUUIDFromBytes(seed.toByteArray(StandardCharsets.UTF_8)).toString()
            if (usedUids.add(candidate)) {
                return candidate
            }
            salt++
        }
    }
}
