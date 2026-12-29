package org.aralozkaya.weardo.shared.caldav

import com.google.common.truth.Truth.assertThat
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.TimeZone

class IcsCodecTest {

    @Test
    fun fullRoundTrip_preservesAllSupportedVtodoFieldsAndXProperties() {
        val original = TodoTask(
            id = "task-full-1",
            uid = "task-full-1",
            collectionId = "col-1",
            summary = "Prepare WearDo release",
            description = "Verify VTODO round-trip\nwith multiline notes",
            status = TaskStatus.IN_PROCESS,
            completedAt = null,
            priority = 2,
            dtStart = Instant.parse("2026-12-03T08:00:00Z"),
            due = Instant.parse("2026-12-05T17:30:00Z"),
            percentComplete = 65,
            categories = listOf("Work", "WearOS", "CalDAV"),
            recurrenceRule = "FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,FR",
            exDates = listOf(Instant.parse("2026-12-11T17:30:00Z")),
            rDates = listOf(Instant.parse("2026-12-13T17:30:00Z")),
            parentUid = "epic-parent-1",
            reminders = listOf(
                TaskReminder(
                    id = "r1",
                    offsetMinutes = -15,
                    relation = ReminderRelation.END,
                    action = ReminderAction.DISPLAY,
                    description = "15 min before due",
                ),
                TaskReminder(
                    id = "r2",
                    offsetMinutes = 0,
                    relation = ReminderRelation.START,
                    action = ReminderAction.AUDIO,
                    triggerAt = Instant.parse("2026-12-03T07:45:00Z"),
                    repeatCount = 2,
                    snoozeDurationMinutes = 5,
                ),
            ),
            updatedAt = Instant.parse("2026-12-03T09:00:00Z"),
            extraProperties = mapOf(
                "X-OC-HIDPI" to "TRUE",
                "X-CUSTOM;FOO=BAR" to "baz",
                "RELATED-TO;RELTYPE=CHILD" to "subtask-99",
            ),
            sequence = 4,
        )

        val ics = IcsCodec.exportTasks(listOf(original))
        assertThat(ics).contains("\r\n")
        assertThat(ics).contains("BEGIN:VTODO")
        assertThat(ics).contains("END:VTODO")

        val parsed = IcsCodec.parseTasks(ics, defaultCollectionId = "col-1")
        assertThat(parsed).hasSize(1)
        val roundTripped = parsed.first()

        assertThat(roundTripped.uid).isEqualTo(original.uid)
        assertThat(roundTripped.summary).isEqualTo(original.summary)
        assertThat(roundTripped.description).isEqualTo(original.description)
        assertThat(roundTripped.status).isEqualTo(TaskStatus.IN_PROCESS)
        assertThat(roundTripped.priority).isEqualTo(2)
        assertThat(roundTripped.dtStart).isEqualTo(original.dtStart)
        assertThat(roundTripped.due).isEqualTo(original.due)
        assertThat(roundTripped.percentComplete).isEqualTo(65)
        assertThat(roundTripped.categories).containsExactly("Work", "WearOS", "CalDAV").inOrder()
        assertThat(roundTripped.recurrenceRule).contains("FREQ=WEEKLY")
        assertThat(roundTripped.recurrenceRule).contains("INTERVAL=2")
        assertThat(roundTripped.exDates).containsExactlyElementsIn(original.exDates)
        assertThat(roundTripped.rDates).containsExactlyElementsIn(original.rDates)
        assertThat(roundTripped.parentUid).isEqualTo("epic-parent-1")
        assertThat(roundTripped.sequence).isEqualTo(4)
        assertThat(roundTripped.extraProperties["X-OC-HIDPI"]).isEqualTo("TRUE")
        assertThat(roundTripped.extraProperties["X-CUSTOM;FOO=BAR"]).isEqualTo("baz")
        assertThat(roundTripped.extraProperties["RELATED-TO;RELTYPE=CHILD"]).isEqualTo("subtask-99")

        assertThat(roundTripped.reminders).hasSize(2)
        assertThat(roundTripped.reminders[0].offsetMinutes).isEqualTo(-15)
        assertThat(roundTripped.reminders[0].relation).isEqualTo(ReminderRelation.END)
        assertThat(roundTripped.reminders[0].action).isEqualTo(ReminderAction.DISPLAY)
        assertThat(roundTripped.reminders[1].action).isEqualTo(ReminderAction.AUDIO)
        assertThat(roundTripped.reminders[1].triggerAt).isEqualTo(Instant.parse("2026-12-03T07:45:00Z"))
        assertThat(roundTripped.reminders[1].repeatCount).isEqualTo(2)
        assertThat(roundTripped.reminders[1].snoozeDurationMinutes).isEqualTo(5)
    }

    @Test
    fun parseTasks_blankGarbageAndTruncatedInputs_throwIcsParseException() {
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks("")
        }
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks("not an icalendar at all\r\nhello")
        }
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(
                "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\nUID:1\r\nSUMMARY:Truncated\r\n",
            )
        }
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(
                "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\nUID:1\r\nSUMMARY:Unclosed todo\r\nEND:VCALENDAR\r\n",
            )
        }
    }

    @Test
    fun parseTasks_malformedDueOrRrule_throwsIcsParseException() {
        val badDue = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:bad-due
            SUMMARY:Bad due date
            DUE:NOTADATE
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(badDue)
        }

        val badRrule = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:bad-rrule
            SUMMARY:Bad rrule
            RRULE:FREQ=NOTAREALFREQ
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(badRrule)
        }
    }

    @Test
    fun parseTasks_clampsPriorityAndPercent_andFlattensCategories() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:clamp-1
            SUMMARY:Clamped task
            PRIORITY:99
            PERCENT-COMPLETE:150
            CATEGORIES:Work,Urgent
            CATEGORIES:WearOS, Work
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val parsed = IcsCodec.parseTasks(ics).single()
        assertThat(parsed.priority).isEqualTo(9)
        assertThat(parsed.percentComplete).isEqualTo(100)
        assertThat(parsed.categories).containsExactly("Work", "Urgent", "WearOS").inOrder()
    }

    @Test
    fun parseTasks_veventOnly_returnsEmptyList_andMixedReturnsOnlyVtodos() {
        val veventOnly = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VEVENT
            UID:evt-1
            SUMMARY:Team Standup
            DTSTART:20261205T090000Z
            END:VEVENT
            END:VCALENDAR
        """.trimIndent()
        assertThat(IcsCodec.parseTasks(veventOnly)).isEmpty()

        val mixed = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VEVENT
            UID:evt-1
            SUMMARY:Event
            DTSTART:20261205T090000Z
            END:VEVENT
            BEGIN:VTODO
            UID:todo-1
            SUMMARY:Task
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        val tasks = IcsCodec.parseTasks(mixed)
        assertThat(tasks.map { it.uid }).containsExactly("todo-1")
    }

    @Test
    fun parseTasks_valueDateAndTzidAndDueOverDurationAndReltypeDefault() {
        val prevTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            val ics = """
                BEGIN:VCALENDAR
                VERSION:2.0
                BEGIN:VTODO
                UID:tz-1
                SUMMARY:All-day start with TZID due
                DTSTART;VALUE=DATE:20261205
                DUE;TZID=Europe/Istanbul:20261206T120000
                DURATION:PT1H
                RELATED-TO:parent-default
                RELATED-TO:tz-1
                END:VTODO
                BEGIN:VTODO
                UID:dur-2
                SUMMARY:Duration fallback
                DTSTART:20261205T090000Z
                DURATION:PT2H
                END:VTODO
                END:VCALENDAR
            """.trimIndent()

            val tasks = IcsCodec.parseTasks(ics)
            assertThat(tasks).hasSize(2)

            val first = tasks[0]
            assertThat(first.dtStart).isEqualTo(Instant.parse("2026-12-05T00:00:00Z"))
            assertThat(first.due).isEqualTo(Instant.parse("2026-12-06T09:00:00Z"))
            assertThat(first.parentUid).isEqualTo("parent-default")

            val second = tasks[1]
            assertThat(second.due).isEqualTo(Instant.parse("2026-12-05T11:00:00Z"))
        } finally {
            TimeZone.setDefault(prevTz)
        }
    }

    @Test
    fun parseTasks_malformedValarmTriggerOrDuration_throwsIcsParseException() {
        val badTrigger = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:bad-alarm-trigger
            SUMMARY:Alarm with bad trigger
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:Remind
            TRIGGER:NOTATRIGGER
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(badTrigger)
        }

        val badDuration = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:bad-alarm-duration
            SUMMARY:Alarm with bad duration
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:Remind
            TRIGGER:-PT15M
            REPEAT:2
            DURATION:BAD
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(badDuration)
        }
    }

    @Test
    fun parseAndExportTasks_rruleWithoutFreq_throwsIcsParseException() {
        val garbageRrule = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:garbage-rrule
            SUMMARY:Garbage RRULE
            RRULE:GARBAGE
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(garbageRrule)
        }

        val badExportTask = TodoTask(
            id = "bad-exp",
            uid = "bad-exp",
            collectionId = "col",
            summary = "Invalid RRULE export",
            recurrenceRule = "GARBAGE",
        )
        assertThrows(IcsParseException::class.java) {
            IcsCodec.exportTasks(listOf(badExportTask))
        }
    }

    @Test
    fun parseTasks_foldedDescriptionContainingEndVtodo_parsesCleanly() {
        val foldedIcs = "BEGIN:VCALENDAR\r\n" +
            "VERSION:2.0\r\n" +
            "BEGIN:VTODO\r\n" +
            "UID:fold-1\r\n" +
            "SUMMARY:Folded description\r\n" +
            "DESCRIPTION:Line one\r\n" +
            " END:VTODO\r\n" +
            "END:VTODO\r\n" +
            "END:VCALENDAR\r\n"

        val tasks = IcsCodec.parseTasks(foldedIcs)
        assertThat(tasks).hasSize(1)
        assertThat(tasks.single().uid).isEqualTo("fold-1")
        assertThat(tasks.single().description).isEqualTo("Line oneEND:VTODO")
    }

    @Test
    fun parseTasks_valueDatePlusDurationAcrossDst_remainsUtcInvariant() {
        val prevTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            val ics = """
                BEGIN:VCALENDAR
                VERSION:2.0
                BEGIN:VTODO
                UID:dst-1
                SUMMARY:DST boundary all-day task
                DTSTART;VALUE=DATE:20261101
                DURATION:P1D
                END:VTODO
                END:VCALENDAR
            """.trimIndent()

            val task = IcsCodec.parseTasks(ics).single()
            assertThat(task.dtStart).isEqualTo(Instant.parse("2026-11-01T00:00:00Z"))
            assertThat(task.due).isEqualTo(Instant.parse("2026-11-02T00:00:00Z"))
        } finally {
            TimeZone.setDefault(prevTz)
        }
    }

    @Test
    fun parseAndExportTasks_escapedCommaInCategories_preservesCategoryValue() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:cat-escape-1
            SUMMARY:Escaped comma category
            CATEGORIES:Work\, Inc,Urgent
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val parsed = IcsCodec.parseTasks(ics).single()
        assertThat(parsed.categories).containsExactly("Work, Inc", "Urgent").inOrder()

        val exported = IcsCodec.exportTasks(listOf(parsed))
        val reParsed = IcsCodec.parseTasks(exported).single()
        assertThat(reParsed.categories).containsExactly("Work, Inc", "Urgent").inOrder()
    }

    @Test
    fun exportTasks_utf8MultiByteBoundaryFolding_neverExceeds75OctetsAndRoundTrips() {
        val boundaryPayloads = listOf(
            // 12-byte "DESCRIPTION:" + 59..64 ASCII bytes + 4-byte emoji hits 75, 76, 77, 78, 79, 80 octet boundaries
            "a".repeat(59) + "🚀" + "b".repeat(20),
            "a".repeat(60) + "🚀" + "b".repeat(20),
            "a".repeat(61) + "🚀" + "b".repeat(20),
            "a".repeat(62) + "🚀" + "b".repeat(20),
            "a".repeat(63) + "🚀" + "b".repeat(20),
            // 2-byte Latin ("é" = 2 UTF-8 bytes) and 3-byte CJK/Euro ("漢€" = 6 UTF-8 bytes)
            "é".repeat(100),
            "漢€".repeat(80),
            // Pure 4-byte emojis across multiple continuation lines
            "🚀🎉🧪".repeat(50),
        )

        for ((idx, payload) in boundaryPayloads.withIndex()) {
            val task = TodoTask(
                id = "utf8-fold-$idx",
                uid = "utf8-fold-$idx",
                collectionId = "col",
                summary = "Summary 🚀漢é $idx " + "🚀".repeat(25),
                description = payload,
                updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
            )

            val exported = IcsCodec.exportTasks(listOf(task))
            val physicalLines = exported.split("\r\n").filter { it.isNotEmpty() }
            assertThat(physicalLines).isNotEmpty()
            for (line in physicalLines) {
                assertThat(line.toByteArray(StandardCharsets.UTF_8).size).isAtMost(75)
            }
            assertThat(exported).doesNotContain("\uFFFD")

            val reparsed = IcsCodec.parseTasks(exported).single()
            assertThat(reparsed.summary).isEqualTo(task.summary)
            assertThat(reparsed.description).isEqualTo(task.description)
        }
    }

    @Test
    fun exportTasks_foldImmediatelyBeforeSpaceOrTab_preservesWhitespaceOnRoundTrip() {
        // "DESCRIPTION:" is 12 octets. 63 'a's reach exact 75 octets so the following spaces/tabs land on fold boundaries.
        val descBeforeSpace = "a".repeat(63) + "  tail-after-spaces" + "b".repeat(55) + "  second-fold-spaces"
        val descBeforeTab = "a".repeat(63) + "\t\ttail-after-tabs"

        for ((idx, desc) in listOf(descBeforeSpace, descBeforeTab).withIndex()) {
            val task = TodoTask(
                id = "ws-fold-$idx",
                uid = "ws-fold-$idx",
                collectionId = "col",
                summary = "Whitespace fold $idx",
                description = desc,
                updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
            )

            val exported = IcsCodec.exportTasks(listOf(task))
            for (line in exported.split("\r\n").filter { it.isNotEmpty() }) {
                assertThat(line.toByteArray(StandardCharsets.UTF_8).size).isAtMost(75)
            }

            val reparsed = IcsCodec.parseTasks(exported).single()
            assertThat(reparsed.description).isEqualTo(desc)
        }
    }

    @Test
    fun parseTasks_missingAndBlankUidVtodos_assignDistinctDeterministicNonCollidingUids() {
        val singleMissingUidIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//WearDo//Test//EN
            BEGIN:VTODO
            DTSTAMP:20261201T080000Z
            DTSTART:20261205T090000Z
            SUMMARY:Identical Task
            DESCRIPTION:Identical Body
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        val defaultIndexZeroUid = IcsCodec.parseTasks(singleMissingUidIcs).single().uid
        assertThat(defaultIndexZeroUid).isNotEmpty()

        val multiIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//WearDo//Test//EN
            BEGIN:VTODO
            DTSTAMP:20261201T080000Z
            DTSTART:20261205T090000Z
            SUMMARY:Identical Task
            DESCRIPTION:Identical Body
            END:VTODO
            BEGIN:VTODO
            UID:   
            DTSTAMP:20261201T080000Z
            DTSTART:20261205T090000Z
            SUMMARY:Identical Task
            DESCRIPTION:Identical Body
            END:VTODO
            BEGIN:VTODO
            DTSTAMP:20261201T080000Z
            DTSTART:20261205T090000Z
            SUMMARY:Identical Task
            DESCRIPTION:Identical Body
            END:VTODO
            BEGIN:VTODO
            UID:$defaultIndexZeroUid
            DTSTAMP:20261201T080000Z
            DTSTART:20261205T090000Z
            SUMMARY:Explicit Colliding UID
            DESCRIPTION:Must keep explicit UID
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val firstParse = IcsCodec.parseTasks(multiIcs)
        val secondParse = IcsCodec.parseTasks(multiIcs)

        assertThat(firstParse).hasSize(4)
        assertThat(firstParse.map { it.uid }.distinct()).hasSize(4)
        assertThat(firstParse.map { it.id }.distinct()).hasSize(4)
        assertThat(firstParse.all { it.uid.isNotBlank() && it.id.isNotBlank() }).isTrue()
        assertThat(firstParse[3].uid).isEqualTo(defaultIndexZeroUid)
        assertThat(firstParse[0].uid).isNotEqualTo(defaultIndexZeroUid)

        // Deterministic across repeated parses
        assertThat(secondParse.map { it.uid }).isEqualTo(firstParse.map { it.uid })
        assertThat(secondParse.map { it.id }).isEqualTo(firstParse.map { it.id })
    }

    @Test
    fun exportAndParseTasks_embeddedNewlinesInTextFieldsAndValarms_preserveLfWithoutCrLfLeakage() {
        val original = TodoTask(
            id = "nl-roundtrip-1",
            uid = "nl-roundtrip-1",
            collectionId = "col",
            summary = "Line1 🚀\nLine2 👨‍👩‍👧‍👦\n" + "漢".repeat(30) + "\n\tIndented € é",
            description = "Desc1\n\nDesc2 🚀漢€é\n\tTail " + "🎉".repeat(25),
            categories = listOf("Cat1\nLine2", "Work, Inc\nTeam 🚀", "Simple"),
            reminders = listOf(
                TaskReminder(
                    id = "r-display",
                    offsetMinutes = -15,
                    relation = ReminderRelation.START,
                    action = ReminderAction.DISPLAY,
                    description = "Display line 1 🚀\nDisplay line 2 漢€é " + "🚀".repeat(20),
                ),
                TaskReminder(
                    id = "r-audio",
                    offsetMinutes = -5,
                    relation = ReminderRelation.END,
                    action = ReminderAction.AUDIO,
                    description = "Audio line 1\nAudio line 2 é漢",
                ),
                TaskReminder(
                    id = "r-email",
                    offsetMinutes = -30,
                    relation = ReminderRelation.START,
                    action = ReminderAction.EMAIL,
                    description = "Email line 1\nEmail line 2 👨‍👩‍👧‍👦 " + "€".repeat(25),
                ),
            ),
            updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
        )

        val exported = IcsCodec.exportTasks(listOf(original))
        for (line in exported.split("\r\n").filter { it.isNotEmpty() }) {
            assertThat(line.toByteArray(StandardCharsets.UTF_8).size).isAtMost(75)
        }
        assertThat(exported).doesNotContain("\uFFFD")

        val reparsed = IcsCodec.parseTasks(exported, defaultCollectionId = "col").single()
        assertThat(reparsed.summary).isEqualTo(original.summary)
        assertThat(reparsed.description).isEqualTo(original.description)
        assertThat(reparsed.categories).containsExactlyElementsIn(original.categories).inOrder()
        assertThat(reparsed.reminders).hasSize(3)
        assertThat(reparsed.reminders[0].description).isEqualTo(original.reminders[0].description)
        assertThat(reparsed.reminders[1].description).isEqualTo(original.reminders[1].description)
        assertThat(reparsed.reminders[2].description).isEqualTo(original.reminders[2].description)
        assertThat(reparsed.summary).doesNotContain("\r")
        assertThat(reparsed.description).doesNotContain("\r")
        assertThat(reparsed.categories.any { "\r" in it }).isFalse()
        assertThat(reparsed.reminders.any { it.description?.contains("\r") == true }).isFalse()
    }

    @Test
    fun parseTasks_valarmSummaryFallbackAndEscapedNewlines_normalizesToLf() {
        val ics = (
            "BEGIN:VCALENDAR\r\n" +
                "VERSION:2.0\r\n" +
                "BEGIN:VTODO\r\n" +
                "UID:alarm-summary-nl\r\n" +
                "SUMMARY:Sum A\\nSum B\\NLine C\r\n" +
                "DESCRIPTION:Desc A\\nDesc B\r\n" +
                "CATEGORIES:Alpha\\nBeta,Gamma\r\n" +
                "BEGIN:VALARM\r\n" +
                "ACTION:EMAIL\r\n" +
                "TRIGGER:-PT10M\r\n" +
                "SUMMARY:Email Subject 1\\nEmail Subject 2\r\n" +
                "END:VALARM\r\n" +
                "END:VTODO\r\n" +
                "END:VCALENDAR\r\n"
            )

        val parsed = IcsCodec.parseTasks(ics).single()
        assertThat(parsed.summary).isEqualTo("Sum A\nSum B\nLine C")
        assertThat(parsed.description).isEqualTo("Desc A\nDesc B")
        assertThat(parsed.categories).containsExactly("Alpha\nBeta", "Gamma").inOrder()
        assertThat(parsed.reminders).hasSize(1)
        assertThat(parsed.reminders.single().action).isEqualTo(ReminderAction.EMAIL)
        assertThat(parsed.reminders.single().description).isEqualTo("Email Subject 1\nEmail Subject 2")
    }

    @Test
    fun parseTasks_leadingUtf8BomAndMultipleBoms_parsesCleanly() {
        val baseCrlf = "BEGIN:VCALENDAR\r\n" +
            "VERSION:2.0\r\n" +
            "BEGIN:VTODO\r\n" +
            "UID:bom-1\r\n" +
            "SUMMARY:BOM Task\r\n" +
            "END:VTODO\r\n" +
            "END:VCALENDAR\r\n"
        val baseLf = baseCrlf.replace("\r\n", "\n")

        val singleBom = IcsCodec.parseTasks("\uFEFF$baseCrlf")
        val multiBomWithLeadingWhitespace = IcsCodec.parseTasks("  \r\n\uFEFF\uFEFF \n$baseLf")

        assertThat(singleBom.map { it.uid }).containsExactly("bom-1")
        assertThat(singleBom.single().summary).isEqualTo("BOM Task")
        assertThat(multiBomWithLeadingWhitespace.map { it.uid }).containsExactly("bom-1")
        assertThat(multiBomWithLeadingWhitespace.single().summary).isEqualTo("BOM Task")
    }

    @Test
    fun parseTasks_bomOnlyOrBomBeforeMalformedIcs_throwsIcsParseException() {
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks("\uFEFF")
        }
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks("  \r\n\uFEFF\uFEFF  \n")
        }
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(
                "\uFEFFBEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\nUID:bad\r\nEND:VCALENDAR\r\n",
            )
        }
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(
                "\uFEFFBEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\nUID:bad\r\nDUE:INVALID\r\nEND:VTODO\r\nEND:VCALENDAR\r\n",
            )
        }
    }

    @Test
    fun parseTasks_unclosedValarmOrOrphanEndValarm_throwsIcsParseException() {
        val unclosedInsideVtodo = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:unclosed-valarm-1
            SUMMARY:Alarm not closed
            BEGIN:VALARM
            ACTION:DISPLAY
            TRIGGER:-PT15M
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(unclosedInsideVtodo)
        }

        val unclosedAtEof = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:unclosed-valarm-2
            SUMMARY:Alarm not closed at EOF
            BEGIN:VALARM
            ACTION:DISPLAY
            TRIGGER:-PT15M
        """.trimIndent()
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(unclosedAtEof)
        }

        val orphanEndValarm = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:orphan-valarm
            SUMMARY:Orphan END:VALARM
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(orphanEndValarm)
        }
    }

    @Test
    fun parseTasks_nestedValarmAndTopLevelValarm_throwIcsParseException() {
        val nestedValarm = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:nested-valarm
            SUMMARY:Nested alarm
            BEGIN:VALARM
            ACTION:DISPLAY
            TRIGGER:-PT15M
            BEGIN:VALARM
            ACTION:AUDIO
            TRIGGER:-PT5M
            END:VALARM
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(nestedValarm)
        }

        val topLevelValarm = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VALARM
            ACTION:DISPLAY
            TRIGGER:-PT15M
            END:VALARM
            BEGIN:VTODO
            UID:valid-todo
            SUMMARY:Valid todo
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(topLevelValarm)
        }

        val veventUnclosedValarm = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VEVENT
            UID:evt-bad-alarm
            DTSTART:20261205T090000Z
            BEGIN:VALARM
            ACTION:DISPLAY
            TRIGGER:-PT10M
            END:VEVENT
            END:VCALENDAR
        """.trimIndent()
        assertThrows(IcsParseException::class.java) {
            IcsCodec.parseTasks(veventUnclosedValarm)
        }
    }

    @Test
    fun parseTasks_vtimezoneAndVeventWithValidValarmAlongWithVtodo_parsesCleanly() {
        val mixedWithVeventValarm = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTIMEZONE
            TZID:Europe/Istanbul
            BEGIN:STANDARD
            DTSTART:19700101T000000
            TZOFFSETFROM:+0300
            TZOFFSETTO:+0300
            END:STANDARD
            END:VTIMEZONE
            BEGIN:VEVENT
            UID:evt-with-alarm
            DTSTART:20261205T090000Z
            SUMMARY:Meeting
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:Meeting soon
            TRIGGER:-PT10M
            END:VALARM
            END:VEVENT
            BEGIN:VTODO
            UID:todo-with-alarm
            SUMMARY:Watch task
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:Task soon
            TRIGGER:-PT15M
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val tasks = IcsCodec.parseTasks(mixedWithVeventValarm)
        assertThat(tasks).hasSize(1)
        assertThat(tasks.single().uid).isEqualTo("todo-with-alarm")
        assertThat(tasks.single().reminders).hasSize(1)
    }

    @Test
    fun roundTrip_preservesValueDateFloatingTzidExdatesAndRdates() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:temporal-1
            SUMMARY:Temporal fidelity
            DTSTART;VALUE=DATE:20261205
            DUE;TZID=Europe/Istanbul:20261206T120000
            EXDATE;VALUE=DATE:20261212
            RDATE;TZID=Europe/Istanbul:20261213T120000
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val parsed = IcsCodec.parseTasks(ics).single()
        val exported = IcsCodec.exportTasks(listOf(parsed))
        assertThat(exported).contains("DTSTART;VALUE=DATE:20261205")
        assertThat(exported).contains("TZID=Europe/Istanbul:20261206T120000")
        assertThat(exported).contains("EXDATE;VALUE=DATE:20261212")
        assertThat(exported).contains("RDATE;TZID=Europe/Istanbul:20261213T120000")
    }

    @Test
    fun roundTrip_preservesRepeatedXPropertiesAndDelimitedParamValues() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:xprop-1
            SUMMARY:Repeated X props
            X-TAG:alpha
            X-TAG:beta
            X-CUSTOM;FOO="A;B,C":val1
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val parsed = IcsCodec.parseTasks(ics).single()
        val exported = IcsCodec.exportTasks(listOf(parsed))
        assertThat(exported).contains("X-TAG:alpha")
        assertThat(exported).contains("X-TAG:beta")

        val reparsed = IcsCodec.parseTasks(exported).single()
        assertThat(reparsed.extraProperties.values).containsAtLeast("alpha", "beta", "val1")
    }

    @Test
    fun roundTrip_preservesRecurrenceIdOverridesSeparatelyFromMaster() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:series-1
            SUMMARY:Master task
            RRULE:FREQ=WEEKLY
            DTSTART:20261201T090000Z
            END:VTODO
            BEGIN:VTODO
            UID:series-1
            RECURRENCE-ID:20261208T090000Z
            SUMMARY:Override instance
            DTSTART:20261208T100000Z
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val parsed = IcsCodec.parseTasks(ics)
        assertThat(parsed).hasSize(2)
        val master = parsed.first { it.recurrenceId == null }
        val override = parsed.first { it.recurrenceId != null }
        assertThat(master.id).isEqualTo("series-1")
        assertThat(override.id).isEqualTo("series-1#20261208T090000Z")
        assertThat(override.summary).isEqualTo("Override instance")

        val exported = IcsCodec.exportTasks(parsed)
        assertThat(exported).contains("RECURRENCE-ID:20261208T090000Z")
        val reparsed = IcsCodec.parseTasks(exported)
        assertThat(reparsed).hasSize(2)
    }

    @Test
    fun roundTrip_preservesDtStampDistinctFromLastModified_andSubMinuteTrigger() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:precision-1
            SUMMARY:Sub-minute reminder
            DTSTAMP:20261201T080000Z
            LAST-MODIFIED:20261202T143000Z
            DTSTART:20261205T090000Z
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:30 seconds before
            TRIGGER:-PT30S
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val parsed = IcsCodec.parseTasks(ics).single()
        assertThat(parsed.dtStamp).isEqualTo(Instant.parse("2026-12-01T08:00:00Z"))
        assertThat(parsed.updatedAt).isEqualTo(Instant.parse("2026-12-02T14:30:00Z"))
        assertThat(parsed.reminders.single().offsetSeconds).isEqualTo(-30)

        val exported = IcsCodec.exportTasks(listOf(parsed))
        assertThat(exported).contains("DTSTAMP:20261201T080000Z")
        assertThat(exported).contains("LAST-MODIFIED:20261202T143000Z")
        assertThat(exported).contains("TRIGGER;RELATED=START:-PT30S")
    }

    @Test
    fun roundTrip_underArabicLocale_usesAsciiDigitsAndDoesNotDownloadTimezones() {
        val previousLocale = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar"))
            val ics = """
                BEGIN:VCALENDAR
                VERSION:2.0
                BEGIN:VTODO
                UID:locale-1
                SUMMARY:Locale safe
                DTSTART;VALUE=DATE:20261205
                DUE;TZID=Europe/Istanbul:20261206T120000
                RECURRENCE-ID;VALUE=DATE:20261205
                END:VTODO
                END:VCALENDAR
            """.trimIndent()

            val parsed = IcsCodec.parseTasks(ics).single()
            assertThat(parsed.recurrenceId).isEqualTo("DATE:20261205")
            assertThat(parsed.temporalMetadata["DTSTART"]).startsWith("DATE:20261205|")

            val exported = IcsCodec.exportTasks(listOf(parsed))
            assertThat(exported).contains("DTSTART;VALUE=DATE:20261205")
            assertThat(exported).contains("RECURRENCE-ID;VALUE=DATE:20261205")
            assertThat(exported).contains("TZID=Europe/Istanbul:20261206T120000")
        } finally {
            java.util.Locale.setDefault(previousLocale)
        }
    }
}
