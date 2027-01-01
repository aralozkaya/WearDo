package org.aralozkaya.weardo.e2e.harness

import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import java.nio.charset.StandardCharsets
import java.time.Instant

/**
 * Deterministic builder for RFC 5545 VTODO domain objects and .ics fixture payloads.
 */
object VTodoFixtureFactory {

    val DEFAULT_NOW: Instant = Instant.parse("2026-12-03T10:00:00Z")

    fun loadIcsFixture(fileName: String): String {
        val path = "fixtures/ics/$fileName"
        val stream = requireNotNull(
            VTodoFixtureFactory::class.java.classLoader?.getResourceAsStream(path),
        ) { "Missing E2E ICS fixture resource: $path" }
        return stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
    }

    fun minimalTask(
        uid: String = "task-minimal-1",
        collectionId: String = "local",
        summary: String = "Minimal E2E Task",
        updatedAt: Instant = DEFAULT_NOW,
        etag: String? = null,
        syncState: SyncState = SyncState.SYNCED,
    ): TodoTask = TodoTask(
        id = uid,
        uid = uid,
        collectionId = collectionId,
        summary = summary,
        updatedAt = updatedAt,
        etag = etag,
        syncState = syncState,
    )

    fun fullTask(
        uid: String = "task-full-1",
        collectionId: String = "local",
        summary: String = "Full Featured Task 🚀",
        parentUid: String? = "epic-root-uid",
        updatedAt: Instant = DEFAULT_NOW,
        etag: String? = null,
        syncState: SyncState = SyncState.SYNCED,
    ): TodoTask = TodoTask(
        id = uid,
        uid = uid,
        collectionId = collectionId,
        summary = summary,
        description = "Detailed release task with multi-line\nnotes and emoji ✅",
        status = TaskStatus.IN_PROCESS,
        completedAt = null,
        priority = 1,
        dtStart = Instant.parse("2026-12-05T09:00:00Z"),
        due = Instant.parse("2026-12-10T17:00:00Z"),
        percentComplete = 65,
        categories = listOf("Work", "Release", "WearOS"),
        recurrenceRule = "FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,FR",
        exDates = listOf(Instant.parse("2026-12-14T09:00:00Z")),
        rDates = listOf(Instant.parse("2026-12-21T09:00:00Z")),
        parentUid = parentUid,
        reminders = listOf(
            TaskReminder(
                id = "$uid-alarm-0",
                offsetMinutes = -15,
                relation = ReminderRelation.START,
                action = ReminderAction.DISPLAY,
                description = "Review release notes",
            ),
            TaskReminder(
                id = "$uid-alarm-1",
                offsetMinutes = -60,
                relation = ReminderRelation.START,
                action = ReminderAction.AUDIO,
                repeatCount = 2,
                snoozeDurationMinutes = 5,
            ),
        ),
        etag = etag,
        syncState = syncState,
        updatedAt = updatedAt,
        extraProperties = linkedMapOf(
            "X-APPLE-SORT-ORDER" to "5",
            "X-WEARDO-TAG" to "alpha",
            "RELATED-TO;RELTYPE=SIBLING" to "sibling-task-1",
        ),
        sequence = 3,
    )

    fun subtask(
        uid: String,
        parentUid: String,
        collectionId: String = "local",
        summary: String = "Subtask $uid",
        priority: Int = 3,
        updatedAt: Instant = DEFAULT_NOW,
    ): TodoTask = TodoTask(
        id = uid,
        uid = uid,
        collectionId = collectionId,
        summary = summary,
        status = TaskStatus.NEEDS_ACTION,
        priority = priority,
        due = Instant.parse("2026-12-08T12:00:00Z"),
        parentUid = parentUid,
        updatedAt = updatedAt,
    )

    fun completedTask(
        uid: String = "task-completed-1",
        collectionId: String = "local",
        summary: String = "Completed Task",
        completedAt: Instant = Instant.parse("2026-12-01T14:30:00Z"),
    ): TodoTask = TodoTask(
        id = uid,
        uid = uid,
        collectionId = collectionId,
        summary = summary,
        status = TaskStatus.COMPLETED,
        completedAt = completedAt,
        percentComplete = 100,
        updatedAt = completedAt,
    )

    fun rawVEventIcs(
        uid: String = "vevent-1",
        summary: String = "Calendar Meeting",
    ): String = """
        BEGIN:VCALENDAR
        VERSION:2.0
        PRODID:-//WearDo//E2E Test Fixtures 1.0//EN
        BEGIN:VEVENT
        UID:$uid
        DTSTAMP:20261201T080000Z
        DTSTART:20261205T100000Z
        DTEND:20261205T110000Z
        SUMMARY:$summary
        END:VEVENT
        END:VCALENDAR
    """.trimIndent().replace("\n", "\r\n") + "\r\n"
}
