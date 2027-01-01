package org.aralozkaya.weardo.e2e.tests

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.aralozkaya.weardo.e2e.harness.InMemoryE2eStorageRule
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.caldav.IcsParseException
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.TimeZone

/**
 * F4: Full VTODO Domain Model & RFC 5545 Codec (T1-F4-01..06, T2-F4-01..06, T3-05).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class F4VTodoModelAndIcsCodecTest {

    @get:Rule
    val storageRule = InMemoryE2eStorageRule()

    @Test
    fun t1_f4_01_minimalVTodoParsesAndExportsValidVCalendar() {
        val minimalIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Test//Test//EN
            BEGIN:VTODO
            UID:minimal-1
            DTSTAMP:20261201T080000Z
            SUMMARY:Minimal Task
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val parsed = IcsCodec.parseTasks(minimalIcs)
        assertThat(parsed).hasSize(1)
        assertThat(parsed.single().uid).isEqualTo("minimal-1")
        assertThat(parsed.single().summary).isEqualTo("Minimal Task")

        val exported = IcsCodec.exportTasks(parsed)
        assertThat(exported).contains("BEGIN:VCALENDAR")
        assertThat(exported).contains("VERSION:2.0")
        assertThat(exported).contains("PRODID:")
        assertThat(exported).contains("BEGIN:VTODO")
        assertThat(exported).contains("END:VTODO")
    }

    @Test
    fun t1_f4_02_fullVTodoRoundTripPreservesAllCoreFields() {
        val original = VTodoFixtureFactory.fullTask(uid = "roundtrip-full")
        val exported = IcsCodec.exportTasks(listOf(original))
        val reparsed = IcsCodec.parseTasks(exported, defaultCollectionId = original.collectionId).single()

        assertThat(reparsed.uid).isEqualTo(original.uid)
        assertThat(reparsed.summary).isEqualTo(original.summary)
        assertThat(reparsed.description).isEqualTo(original.description)
        assertThat(reparsed.status).isEqualTo(TaskStatus.IN_PROCESS)
        assertThat(reparsed.priority).isEqualTo(1)
        assertThat(reparsed.dtStart).isEqualTo(original.dtStart)
        assertThat(reparsed.due).isEqualTo(original.due)
        assertThat(reparsed.percentComplete).isEqualTo(65)
        assertThat(reparsed.categories).containsExactly("Work", "Release", "WearOS").inOrder()
        assertThat(reparsed.sequence).isEqualTo(3)
        assertThat(reparsed.updatedAt).isEqualTo(original.updatedAt)
    }

    @Test
    fun t1_f4_03_completedStatusCompletedTimestampAndPercentCompleteSurviveRoundTrip() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//WearDo//Test//EN
            BEGIN:VTODO
            UID:completed-1
            DTSTAMP:20261201T140000Z
            SUMMARY:Ship Build
            STATUS:COMPLETED
            COMPLETED:20261201T143000Z
            PERCENT-COMPLETE:100
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val parsed = IcsCodec.parseTasks(ics).single()
        assertThat(parsed.status).isEqualTo(TaskStatus.COMPLETED)
        assertThat(parsed.completedAt).isEqualTo(Instant.parse("2026-12-01T14:30:00Z"))
        assertThat(parsed.percentComplete).isEqualTo(100)

        val reparsed = IcsCodec.parseTasks(IcsCodec.exportTasks(listOf(parsed))).single()
        assertThat(reparsed.status).isEqualTo(TaskStatus.COMPLETED)
        assertThat(reparsed.completedAt).isEqualTo(Instant.parse("2026-12-01T14:30:00Z"))
        assertThat(reparsed.percentComplete).isEqualTo(100)
    }

    @Test
    fun t1_f4_04_recurrenceRuleExDateAndRDateSurviveRoundTrip() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//WearDo//Test//EN
            BEGIN:VTODO
            UID:recur-1
            DTSTAMP:20261201T080000Z
            DTSTART:20261207T090000Z
            SUMMARY:Biweekly Sync
            RRULE:FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,FR
            EXDATE:20261214T090000Z
            RDATE:20261221T090000Z
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val first = IcsCodec.parseTasks(ics).single()
        val exported = IcsCodec.exportTasks(listOf(first))
        val second = IcsCodec.parseTasks(exported).single()

        assertThat(second.recurrenceRule).contains("FREQ=WEEKLY")
        assertThat(second.recurrenceRule).contains("INTERVAL=2")
        assertThat(second.recurrenceRule).contains("BYDAY=MO,FR")
        assertThat(second.exDates).containsExactly(Instant.parse("2026-12-14T09:00:00Z"))
        assertThat(second.rDates).containsExactly(Instant.parse("2026-12-21T09:00:00Z"))
    }

    @Test
    fun t1_f4_05_relatedToParentAndNestedValarmsRoundTripCleanly() {
        val fixture = VTodoFixtureFactory.loadIcsFixture("full_vtodo.ics")
        val tasks = IcsCodec.parseTasks(fixture)
        val reparsed = IcsCodec.parseTasks(IcsCodec.exportTasks(tasks))

        val parent = reparsed.first { it.uid == "fixture-full-parent" }
        val child = reparsed.first { it.uid == "fixture-full-child" }

        assertThat(parent.parentUid).isEqualTo("fixture-epic-root")
        assertThat(child.parentUid).isEqualTo("fixture-full-parent")
        assertThat(parent.reminders).hasSize(2)

        val displayAlarm = parent.reminders.first { it.action == ReminderAction.DISPLAY }
        assertThat(displayAlarm.offsetMinutes).isEqualTo(-15)
        assertThat(displayAlarm.relation).isEqualTo(ReminderRelation.START)
        assertThat(displayAlarm.description).isEqualTo("Review release notes")

        val audioAlarm = parent.reminders.first { it.action == ReminderAction.AUDIO }
        assertThat(audioAlarm.offsetMinutes).isEqualTo(-60)
        assertThat(audioAlarm.repeatCount).isEqualTo(2)
        assertThat(audioAlarm.snoozeDurationMinutes).isEqualTo(5)
    }

    @Test
    fun t1_f4_06_unknownXPropertiesFoldedLinesAndUtf8EmojiSurviveRoundTrip() {
        val fixture = VTodoFixtureFactory.loadIcsFixture("full_vtodo.ics")
        val parsed = IcsCodec.parseTasks(fixture).first { it.uid == "fixture-full-parent" }
        val reparsed = IcsCodec.parseTasks(IcsCodec.exportTasks(listOf(parsed))).single()

        assertThat(reparsed.summary).isEqualTo("Launch WearDo Release 🚀")
        assertThat(reparsed.description).contains("folded long text continuation")
        assertThat(reparsed.description).contains("emoji ✅")
        assertThat(reparsed.extraProperties["X-APPLE-SORT-ORDER"]).isEqualTo("5")
        assertThat(reparsed.extraProperties["X-WEARDO-TAG"]).isEqualTo("alpha")
    }

    @Test
    fun t2_f4_01_duePrioritizedOverDurationAndExportDropsDuration() {
        val fixture = VTodoFixtureFactory.loadIcsFixture("due_and_duration.ics")
        val parsed = IcsCodec.parseTasks(fixture).single()

        assertThat(parsed.due).isEqualTo(Instant.parse("2026-12-05T15:00:00Z"))
        val exported = IcsCodec.exportTasks(listOf(parsed))
        assertThat(exported).contains("DUE:20261205T150000Z")
        assertThat(exported).doesNotContain("\nDURATION:")

        // When DUE is absent, DTSTART + DURATION computes DUE cleanly
        val durationOnlyIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//WearDo//Test//EN
            BEGIN:VTODO
            UID:duration-only-1
            DTSTAMP:20261201T080000Z
            DTSTART:20261205T090000Z
            DURATION:PT2H
            SUMMARY:Duration Only
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        val durationParsed = IcsCodec.parseTasks(durationOnlyIcs).single()
        assertThat(durationParsed.due).isEqualTo(Instant.parse("2026-12-05T11:00:00Z"))
    }

    @Test
    fun t2_f4_02_priorityAndPercentCompleteBoundariesAreClampedCleanly() {
        fun parseWithBounds(priority: Int, percent: Int) = IcsCodec.parseTasks(
            """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:bva-$priority-$percent
            DTSTAMP:20261201T080000Z
            SUMMARY:BVA
            PRIORITY:$priority
            PERCENT-COMPLETE:$percent
            END:VTODO
            END:VCALENDAR
            """.trimIndent(),
        ).single()

        assertThat(parseWithBounds(-1, -1).let { it.priority to it.percentComplete }).isEqualTo(0 to 0)
        assertThat(parseWithBounds(0, 0).let { it.priority to it.percentComplete }).isEqualTo(0 to 0)
        assertThat(parseWithBounds(1, 50).let { it.priority to it.percentComplete }).isEqualTo(1 to 50)
        assertThat(parseWithBounds(9, 100).let { it.priority to it.percentComplete }).isEqualTo(9 to 100)
        assertThat(parseWithBounds(10, 101).let { it.priority to it.percentComplete }).isEqualTo(9 to 100)

        val nonNumericPriority = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VTODO
            UID:bad-prio-1
            DTSTAMP:20261201T080000Z
            SUMMARY:Bad Priority
            PRIORITY:HIGH
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        val ex = runCatching { IcsCodec.parseTasks(nonNumericPriority) }.exceptionOrNull()
        assertThat(ex).isInstanceOf(IcsParseException::class.java)
    }

    @Test
    fun t2_f4_03_blankOrMalformedIcsThrowsIcsParseException() {
        for (bad in listOf("", "   \r\n  ", VTodoFixtureFactory.loadIcsFixture("malformed.ics"))) {
            val ex = runCatching { IcsCodec.parseTasks(bad) }.exceptionOrNull()
            assertThat(ex).isInstanceOf(IcsParseException::class.java)
        }
    }

    @Test
    fun t2_f4_04_valueDateAndTzidParseAccuratelyIndependentOfSystemTimezone() {
        val previousTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            val ics = """
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//WearDo//Test//EN
                BEGIN:VTIMEZONE
                TZID:America/New_York
                BEGIN:STANDARD
                DTSTART:19701101T020000
                TZOFFSETFROM:-0400
                TZOFFSETTO:-0500
                TZNAME:EST
                END:STANDARD
                END:VTIMEZONE
                BEGIN:VTODO
                UID:tz-test-1
                DTSTAMP:20261201T080000Z
                DTSTART;VALUE=DATE:20261225
                DUE;TZID=America/New_York:20261206T120000
                SUMMARY:Holiday Deadline
                END:VTODO
                END:VCALENDAR
            """.trimIndent()

            val parsed = IcsCodec.parseTasks(ics).single()
            assertThat(parsed.dtStart).isEqualTo(Instant.parse("2026-12-25T00:00:00Z"))
            assertThat(parsed.due).isEqualTo(Instant.parse("2026-12-06T17:00:00Z"))
        } finally {
            TimeZone.setDefault(previousTz)
        }
    }

    @Test
    fun t2_f4_05_valarmMissingTriggerAbsoluteTriggerAndLongDescriptionFolding() {
        val longDesc = "WearDo long description payload " + "x".repeat(5200)
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//WearDo//Test//EN
            BEGIN:VTODO
            UID:alarm-fold-1
            DTSTAMP:20261201T080000Z
            SUMMARY:Folding and Alarm Test
            DESCRIPTION:$longDesc
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:Broken alarm without trigger
            END:VALARM
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:Valid absolute alarm
            TRIGGER;VALUE=DATE-TIME:20261205T084500Z
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val parsed = IcsCodec.parseTasks(ics).single()
        assertThat(parsed.reminders).hasSize(1)
        assertThat(parsed.reminders.single().triggerAt).isEqualTo(Instant.parse("2026-12-05T08:45:00Z"))
        assertThat(parsed.description).isEqualTo(longDesc)

        val exported = IcsCodec.exportTasks(listOf(parsed))
        val lines = exported.split("\r\n").filter { it.isNotEmpty() }
        assertThat(lines).isNotEmpty()
        for (line in lines) {
            assertThat(line.toByteArray(StandardCharsets.UTF_8).size).isAtMost(75)
        }

        // RFC 5545 §3.1: folding MUST respect <= 75 UTF-8 octets even for 4-byte emoji characters
        val emojiDesc = "Emoji payload " + "🚀".repeat(150)
        val emojiTask = VTodoFixtureFactory.minimalTask(uid = "emoji-fold-1").copy(description = emojiDesc)
        val emojiExported = IcsCodec.exportTasks(listOf(emojiTask))
        val emojiLines = emojiExported.split("\r\n").filter { it.isNotEmpty() }
        assertThat(emojiLines).isNotEmpty()
        for (line in emojiLines) {
            assertThat(line.toByteArray(StandardCharsets.UTF_8).size).isAtMost(75)
        }
        val emojiReparsed = IcsCodec.parseTasks(emojiExported).single()
        assertThat(emojiReparsed.description).isEqualTo(emojiDesc)
    }

    @Test
    fun t2_f4_06_cancelledStatusEmptySummaryAndMissingUidHandledSafely() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//WearDo//Test//EN
            BEGIN:VTODO
            DTSTAMP:20261201T080000Z
            SUMMARY:
            STATUS:CANCELLED
            END:VTODO
            END:VCALENDAR
        """.trimIndent()

        val first = IcsCodec.parseTasks(ics).single()
        assertThat(first.status).isEqualTo(TaskStatus.CANCELLED)
        assertThat(first.summary).isEmpty()
        assertThat(first.uid).isNotEmpty()

        // Two VTODOs in the same VCALENDAR both omitting UID must receive distinct UIDs (no Room overwrite collision)
        val twoMissingUidIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//WearDo//Test//EN
            BEGIN:VTODO
            DTSTAMP:20261201T080000Z
            DTSTART:20261205T090000Z
            SUMMARY:Duplicate Missing UID
            DESCRIPTION:Same body
            END:VTODO
            BEGIN:VTODO
            DTSTAMP:20261201T080000Z
            DTSTART:20261205T090000Z
            SUMMARY:Duplicate Missing UID
            DESCRIPTION:Same body
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        val twoParsed = IcsCodec.parseTasks(twoMissingUidIcs)
        assertThat(twoParsed).hasSize(2)
        assertThat(twoParsed[0].uid).isNotEmpty()
        assertThat(twoParsed[1].uid).isNotEmpty()
        assertThat(twoParsed[0].uid).isNotEqualTo(twoParsed[1].uid)
    }

    @Test
    fun t3_05_complexIcsImportedIntoRoomExportsWithZeroDataLoss() = runTest(storageRule.dispatcher) {
        val collectionId = "cal-project"
        val parent = VTodoFixtureFactory.fullTask(uid = "proj-parent", collectionId = collectionId, parentUid = null)
        val child1 = VTodoFixtureFactory.subtask(uid = "proj-sub-1", parentUid = parent.uid, collectionId = collectionId)
        val child2 = VTodoFixtureFactory.subtask(uid = "proj-sub-2", parentUid = parent.uid, collectionId = collectionId)

        val complexIcs = IcsCodec.exportTasks(listOf(parent, child1, child2))
        val parsed = IcsCodec.parseTasks(complexIcs, defaultCollectionId = collectionId)
        val importedCount = storageRule.taskRepository.importTasks(parsed, collectionId)
        assertThat(importedCount).isEqualTo(3)

        val stored = storageRule.taskRepository.observeTasks(TaskFilter(collectionId = collectionId)).first()
        assertThat(stored).hasSize(3)
        val subtasks = storageRule.taskRepository.observeSubtasks(parent.uid).first()
        assertThat(subtasks.map { it.uid }).containsExactly("proj-sub-1", "proj-sub-2")

        val reExported = IcsCodec.exportTasks(stored)
        val roundTripped = IcsCodec.parseTasks(reExported, defaultCollectionId = collectionId)
        val rtParent = roundTripped.first { it.uid == "proj-parent" }

        assertThat(rtParent.summary).isEqualTo(parent.summary)
        assertThat(rtParent.description).isEqualTo(parent.description)
        assertThat(rtParent.status).isEqualTo(parent.status)
        assertThat(rtParent.priority).isEqualTo(parent.priority)
        assertThat(rtParent.dtStart).isEqualTo(parent.dtStart)
        assertThat(rtParent.due).isEqualTo(parent.due)
        assertThat(rtParent.percentComplete).isEqualTo(parent.percentComplete)
        assertThat(rtParent.categories).isEqualTo(parent.categories)
        assertThat(rtParent.sequence).isEqualTo(parent.sequence)
        assertThat(rtParent.recurrenceRule).isEqualTo(parent.recurrenceRule)
        assertThat(rtParent.exDates).isEqualTo(parent.exDates)
        assertThat(rtParent.rDates).isEqualTo(parent.rDates)
        assertThat(rtParent.reminders).hasSize(2)
        val rtDisplay = rtParent.reminders.first { it.action == ReminderAction.DISPLAY }
        assertThat(rtDisplay.offsetMinutes).isEqualTo(-15)
        assertThat(rtDisplay.relation).isEqualTo(ReminderRelation.START)
        assertThat(rtDisplay.description).isEqualTo("Review release notes")
        val rtAudio = rtParent.reminders.first { it.action == ReminderAction.AUDIO }
        assertThat(rtAudio.offsetMinutes).isEqualTo(-60)
        assertThat(rtAudio.relation).isEqualTo(ReminderRelation.START)
        assertThat(rtAudio.repeatCount).isEqualTo(2)
        assertThat(rtAudio.snoozeDurationMinutes).isEqualTo(5)
        assertThat(rtParent.extraProperties["X-APPLE-SORT-ORDER"]).isEqualTo("5")
        assertThat(rtParent.extraProperties["X-WEARDO-TAG"]).isEqualTo("alpha")
        assertThat(rtParent.extraProperties["RELATED-TO;RELTYPE=SIBLING"]).isEqualTo("sibling-task-1")
    }
}
