package org.aralozkaya.weardo.shared.model

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import org.junit.Test
import java.time.Instant

class SharedModelTest {

    @Test
    fun todoTask_jsonSerializationRoundTrip_preservesAllFields() {
        val original = TodoTask(
            id = "local-1",
            uid = "uid-1",
            collectionId = "https://cal.example.com/tasks/",
            summary = "Buy milk",
            description = "Whole milk 2L",
            status = TaskStatus.IN_PROCESS,
            completedAt = null,
            priority = 2,
            dtStart = Instant.parse("2026-12-03T08:00:00Z"),
            due = Instant.parse("2026-12-03T18:00:00Z"),
            percentComplete = 50,
            categories = listOf("Groceries", "Urgent"),
            recurrenceRule = "FREQ=WEEKLY;INTERVAL=1",
            exDates = listOf(Instant.parse("2026-12-10T18:00:00Z")),
            rDates = listOf(Instant.parse("2026-12-12T18:00:00Z")),
            parentUid = "parent-uid-0",
            reminders = listOf(
                TaskReminder(
                    id = "rem-1",
                    offsetMinutes = -15,
                    relation = ReminderRelation.END,
                    action = ReminderAction.DISPLAY,
                    description = "Reminder",
                    offsetSeconds = -900,
                ),
            ),
            etag = "\"etag-1\"",
            syncState = SyncState.PENDING_UPDATE,
            updatedAt = Instant.parse("2026-12-03T09:00:00Z"),
            extraProperties = mapOf("X-CUSTOM" to "val"),
            sequence = 3,
            remoteHref = "/tasks/uid-1.ics",
            dtStamp = Instant.parse("2026-12-03T08:30:00Z"),
            recurrenceId = "20261203T080000Z",
            temporalMetadata = mapOf("DTSTART" to "TZID:Europe/Istanbul|1796284800000"),
        )

        val encoded = Json.encodeToString(original)
        val decoded = Json.decodeFromString<TodoTask>(encoded)

        assertThat(decoded).isEqualTo(original)
    }

    @Test
    fun etagUtils_normalizesWeakAndUnquotedEtags() {
        assertThat(EtagUtils.isWeakEtag("W/\"abc123\"")).isTrue()
        assertThat(EtagUtils.isWeakEtag("w/\"abc123\"")).isTrue()
        assertThat(EtagUtils.isWeakEtag("\"abc123\"")).isFalse()

        assertThat(EtagUtils.normalizeEtag("W/\"abc123\"")).isEqualTo("W/\"abc123\"")
        assertThat(EtagUtils.normalizeEtag("  w/abc123  ")).isEqualTo("W/\"abc123\"")
        assertThat(EtagUtils.normalizeEtag("\"\"")).isEqualTo("\"\"")
        assertThat(EtagUtils.normalizeEtag("W/\"\"")).isEqualTo("W/\"\"")
        assertThat(EtagUtils.normalizeEtag("   ")).isNull()
        assertThat(EtagUtils.normalizeEtag("*")).isNull()

        assertThat(EtagUtils.normalizeStrongEtag("W/\"abc123\"")).isNull()
        assertThat(EtagUtils.normalizeStrongEtag("  w/abc123  ")).isNull()
        assertThat(EtagUtils.normalizeStrongEtag("abc123")).isEqualTo("\"abc123\"")
        assertThat(EtagUtils.normalizeStrongEtag("\"abc123\"")).isEqualTo("\"abc123\"")
        assertThat(EtagUtils.normalizeStrongEtag("\"\"")).isEqualTo("\"\"")
        assertThat(EtagUtils.normalizeStrongEtag("   ")).isNull()
        assertThat(EtagUtils.normalizeStrongEtag("*")).isNull()
        assertThat(EtagUtils.normalizeStrongEtag(" * ")).isNull()

        assertThat(EtagUtils.etagsMatch("W/\"tag1\"", "tag1")).isTrue()
        assertThat(EtagUtils.etagsMatch("\"\"", "\"\"")).isTrue()
        assertThat(EtagUtils.etagsMatch("\"tag1\"", "\"tag2\"")).isFalse()
        assertThat(EtagUtils.etagsMatch(null, "\"tag2\"")).isFalse()
    }

    @Test
    fun taskValidation_clampsAndDetectsCyclesAndInvalidDates() {
        assertThat(TaskValidation.clampPriority(-5)).isEqualTo(0)
        assertThat(TaskValidation.clampPriority(99)).isEqualTo(9)
        assertThat(TaskValidation.clampPercentComplete(-1)).isEqualTo(0)
        assertThat(TaskValidation.clampPercentComplete(150)).isEqualTo(100)

        assertThat(TaskValidation.normalizeCategories(listOf("Work, Urgent", "Work", " WearOS "))).containsExactly("Work", "Urgent", "WearOS").inOrder()
        assertThat(TaskValidation.sanitizeCategories(listOf("Work, Inc", " Urgent ", "Work, Inc", " "))).containsExactly("Work, Inc", "Urgent").inOrder()
        assertThat(TaskValidation.sanitizeParentUid("uid-1", "uid-1")).isNull()
        assertThat(TaskValidation.sanitizeParentUid("uid-1", " uid-1 ")).isNull()
        assertThat(TaskValidation.sanitizeParentUid("uid-1", "parent-1")).isEqualTo("parent-1")

        val parentMap = mapOf("a" to "b", "b" to "c", "c" to null)
        assertThat(TaskValidation.wouldCreateParentCycle("c", "a", parentMap)).isTrue()
        assertThat(TaskValidation.wouldCreateParentCycle("d", "a", parentMap)).isFalse()

        val badTask = TodoTask(
            id = "1",
            uid = "",
            collectionId = "col",
            summary = " ",
            priority = 99,
            percentComplete = 120,
            dtStart = Instant.parse("2026-12-05T10:00:00Z"),
            due = Instant.parse("2026-12-04T10:00:00Z"),
            parentUid = "",
        )
        val errors = TaskValidation.validate(badTask)
        assertThat(errors).hasSize(5)

        val selfParentTask = TodoTask(
            id = "2",
            uid = "uid-1",
            collectionId = "col",
            summary = "Self parent with whitespace",
            parentUid = " uid-1 ",
        )
        val selfParentErrors = TaskValidation.validate(selfParentTask)
        assertThat(selfParentErrors).containsExactly("Task cannot reference itself as parent.")
    }

    @Test
    fun priorityStatusUtils_toggleFilterAndSort_behavesCorrectly() {
        val now = Instant.parse("2026-12-03T12:00:00Z")
        val t1 = TodoTask(
            id = "1",
            uid = "u1",
            collectionId = "c1",
            summary = "Low priority due soon",
            status = TaskStatus.NEEDS_ACTION,
            priority = 9,
            due = Instant.parse("2026-12-04T10:00:00Z"),
            categories = listOf("Home"),
            updatedAt = now,
        )
        val t2 = TodoTask(
            id = "2",
            uid = "u2",
            collectionId = "c1",
            summary = "High priority",
            status = TaskStatus.IN_PROCESS,
            priority = 1,
            due = Instant.parse("2026-12-06T10:00:00Z"),
            categories = listOf("Work"),
            updatedAt = now.minusSeconds(60),
        )
        val t3 = TodoTask(
            id = "3",
            uid = "u3",
            collectionId = "c1",
            summary = "Deleted tombstone",
            syncState = SyncState.PENDING_DELETE,
            updatedAt = now,
        )

        val toggled = PriorityStatusUtils.toggleCompletion(t1, now)
        assertThat(toggled.status).isEqualTo(TaskStatus.COMPLETED)
        assertThat(toggled.completedAt).isEqualTo(now)
        assertThat(toggled.percentComplete).isEqualTo(100)

        val reopened = PriorityStatusUtils.toggleCompletion(t1.copy(status = TaskStatus.CANCELLED), now)
        assertThat(reopened.status).isEqualTo(TaskStatus.NEEDS_ACTION)

        val untoggled = PriorityStatusUtils.toggleCompletion(toggled, now)
        assertThat(untoggled.status).isEqualTo(TaskStatus.NEEDS_ACTION)
        assertThat(untoggled.completedAt).isNull()
        assertThat(untoggled.percentComplete).isEqualTo(0)

        val sortedByPriority = PriorityStatusUtils.filterAndSort(
            listOf(t1, t2, t3),
            TaskFilter(sortOrder = TaskSortOrder.PRIORITY),
        )
        assertThat(sortedByPriority.map { it.id }).containsExactly("2", "1").inOrder()

        val sortedByDue = PriorityStatusUtils.filterAndSort(
            listOf(t1, t2, t3),
            TaskFilter(sortOrder = TaskSortOrder.DUE_DATE),
        )
        assertThat(sortedByDue.map { it.id }).containsExactly("1", "2").inOrder()
    }

    @Test
    fun dateTimeUtils_overdueAndDueTodayChecks() {
        val now = Instant.parse("2026-12-03T12:00:00Z")
        val overdueTask = TodoTask(
            id = "1",
            uid = "u1",
            collectionId = "c1",
            summary = "Past due",
            due = Instant.parse("2026-12-03T11:00:00Z"),
        )
        val completedPastDue = overdueTask.copy(status = TaskStatus.COMPLETED)
        assertThat(DateTimeUtils.isOverdue(overdueTask, now)).isTrue()
        assertThat(DateTimeUtils.isOverdue(completedPastDue, now)).isFalse()
        assertThat(DateTimeUtils.isDueToday(overdueTask, now)).isTrue()
        assertThat(DateTimeUtils.utcStartOfDay(2026, 12, 5)).isEqualTo(Instant.parse("2026-12-05T00:00:00Z"))
    }
}
