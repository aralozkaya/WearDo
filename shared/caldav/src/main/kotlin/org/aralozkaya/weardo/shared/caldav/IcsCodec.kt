package org.aralozkaya.weardo.shared.caldav

import biweekly.Biweekly
import biweekly.ICalDataType
import biweekly.ICalVersion
import biweekly.ICalendar
import biweekly.component.VAlarm
import biweekly.component.VTodo
import biweekly.io.ParseContext
import biweekly.io.ParseWarning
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
import biweekly.property.RecurrenceRule
import biweekly.property.RelatedTo
import biweekly.property.Status
import biweekly.property.Trigger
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
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Date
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
    )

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
        for (task in tasks) {
            calendar.addTodo(modelToVTodo(task))
        }
        val unfolded = Biweekly.write(calendar).foldLines(false).go()
        return foldIcsContent(unfolded)
    }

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

        val dtStart = vtodo.dateStart?.value?.let { icDateToInstant(it) }
        val explicitDue = vtodo.dateDue?.value?.let { icDateToInstant(it) }
        val duration = vtodo.duration?.value
        val due = when {
            explicitDue != null -> explicitDue
            dtStart != null && duration != null -> addDurationUtc(dtStart, duration)
            else -> null
        }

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

        val exDates = vtodo.exceptionDates
            .flatMap { it.values }
            .map { icDateToInstant(it) }

        val rDates = vtodo.recurrenceDates
            .flatMap { it.dates }
            .map { icDateToInstant(it) }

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

        for (rawProp in vtodo.experimentalProperties) {
            val upper = rawProp.name.uppercase()
            if (upper in STRICT_STANDARD_PROPS) continue
            val key = encodeRawPropertyKey(rawProp)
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
            alarmToReminder(uid, index, alarm)
        }

        val updatedAt = vtodo.lastModified?.value?.let { icDateToInstant(it) }
            ?: vtodo.dateTimeStamp?.value?.let { icDateToInstant(it) }
            ?: Instant.now()

        val sequence = (vtodo.sequence?.value ?: 0).coerceAtLeast(0)

        return TodoTask(
            id = uid,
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
        )
    }

    private fun modelToVTodo(task: TodoTask): VTodo {
        val vtodo = VTodo()
        vtodo.setUid(task.uid)
        vtodo.setDateTimeStamp(Date.from(task.updatedAt))
        vtodo.setLastModified(Date.from(task.updatedAt))
        vtodo.setSequence(task.sequence.coerceAtLeast(0))
        vtodo.setSummary(task.summary)
        task.description?.let { vtodo.setDescription(it) }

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

        task.dtStart?.let { vtodo.dateStart = DateStart(Date.from(it)) }
        task.due?.let { vtodo.dateDue = DateDue(Date.from(it)) }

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
            val ex = ExceptionDates()
            task.exDates.forEach { ex.values.add(ICalDate(Date.from(it), true)) }
            vtodo.addExceptionDates(ex)
        }

        if (task.rDates.isNotEmpty()) {
            val rd = RecurrenceDates()
            task.rDates.forEach { rd.dates.add(ICalDate(Date.from(it), true)) }
            vtodo.addRecurrenceDates(rd)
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

            val propName = rawKey.substringBefore(';').trim()
            if (propName.isEmpty() || propName.uppercase() in STRICT_STANDARD_PROPS) {
                continue
            }
            val rawProp = vtodo.addExperimentalProperty(propName, rawValue)
            if (';' in rawKey) {
                val paramPart = rawKey.substringAfter(';')
                for (segment in paramPart.split(';')) {
                    val eqIdx = segment.indexOf('=')
                    if (eqIdx > 0) {
                        val pName = segment.substring(0, eqIdx).trim()
                        val pVals = segment.substring(eqIdx + 1).split(',')
                        pVals.forEach { v -> rawProp.parameters.put(pName, v.trim()) }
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

        val offsetMinutes = if (triggerDuration != null) {
            durationToSignedMinutes(triggerDuration)
        } else {
            0
        }

        val triggerAt = triggerDate?.let { icDateToInstant(it) }
        val repeatCount = (alarm.repeat?.value ?: 0).coerceAtLeast(0)
        val snoozeMinutes = alarm.duration?.value?.let { abs(durationToSignedMinutes(it)) }

        return TaskReminder(
            id = "$taskUid-alarm-$index",
            offsetMinutes = offsetMinutes,
            relation = relation,
            action = action,
            triggerAt = triggerAt,
            description = (alarm.description?.value ?: alarm.summary?.value)?.let(::normalizeNewlines),
            repeatCount = repeatCount,
            snoozeDurationMinutes = snoozeMinutes,
        )
    }

    private fun reminderToAlarm(reminder: TaskReminder, fallbackSummary: String): VAlarm {
        val trigger = if (reminder.triggerAt != null) {
            Trigger(Date.from(reminder.triggerAt))
        } else {
            val minutes = reminder.offsetMinutes
            val duration = Duration.builder()
                .prior(minutes < 0)
                .minutes(abs(minutes))
                .build()
            val related = if (reminder.relation == ReminderRelation.END) {
                Related.END
            } else {
                Related.START
            }
            Trigger(duration, related)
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

    private fun durationToSignedMinutes(duration: Duration): Int {
        val weeks = duration.weeks ?: 0
        val days = duration.days ?: 0
        val hours = duration.hours ?: 0
        val minutes = duration.minutes ?: 0
        val seconds = duration.seconds ?: 0
        val totalMinutes = (weeks * 7 * 24 * 60) + (days * 24 * 60) + (hours * 60) + minutes + (seconds / 60)
        return if (duration.isPrior) -totalMinutes else totalMinutes
    }

    private fun encodeRawPropertyKey(rawProp: RawProperty): String {
        val params = rawProp.parameters
        if (params == null || params.isEmpty) {
            return rawProp.name
        }
        val paramSuffix = params.asMap().entries
            .sortedBy { it.key }
            .joinToString(";") { (k, values) -> "$k=${values.joinToString(",")}" }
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
