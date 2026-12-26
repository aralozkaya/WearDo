package org.aralozkaya.weardo.shared.sync

import com.google.common.truth.Truth.assertThat
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.model.RecurrenceFrequency
import org.aralozkaya.weardo.shared.model.RecurrenceRule
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.Test
import java.time.Instant

class RecurrenceAndReminderHelpersTest {

    @Test
    fun recurrenceRuleCodec_roundTripsWithIcsCodec() {
        val until = Instant.parse("2027-01-31T23:59:59Z")
        val rule = RecurrenceRule(
            frequency = RecurrenceFrequency.WEEKLY,
            interval = 2,
            until = until,
            byDay = listOf("MO", "WE", "FR"),
        )
        val formatted = RecurrenceRuleCodec.format(rule)
        assertThat(formatted).isEqualTo("FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,WE,FR;UNTIL=20270131T235959Z")

        val parsed = RecurrenceRuleCodec.parse(formatted)
        assertThat(parsed).isEqualTo(rule)

        val task = TodoTask(
            id = "rrule-task",
            uid = "rrule-task",
            collectionId = "local",
            summary = "Recurring task",
            recurrenceRule = formatted,
            updatedAt = Instant.parse("2026-12-01T10:00:00Z"),
        )
        val ics = IcsCodec.exportTasks(listOf(task))
        val reparsedTask = IcsCodec.parseTasks(ics).single()
        val reparsedRule = RecurrenceRuleCodec.parse(reparsedTask.recurrenceRule)
        assertThat(reparsedRule?.frequency).isEqualTo(RecurrenceFrequency.WEEKLY)
        assertThat(reparsedRule?.interval).isEqualTo(2)
        assertThat(reparsedRule?.byDay).containsExactly("MO", "WE", "FR").inOrder()
        assertThat(reparsedRule?.until).isEqualTo(until)
    }

    @Test
    fun reminderTriggerCalculator_resolvesStartEndAbsoluteAndSkipsCompleted() {
        val dtStart = Instant.parse("2026-12-10T09:00:00Z")
        val due = Instant.parse("2026-12-10T17:00:00Z")
        val absTrigger = Instant.parse("2026-12-10T12:00:00Z")
        val now = Instant.parse("2026-12-10T08:00:00Z")

        val task = TodoTask(
            id = "rem-1",
            uid = "rem-1",
            collectionId = "local",
            summary = "Critical task",
            priority = 1,
            dtStart = dtStart,
            due = due,
            reminders = listOf(
                TaskReminder(id = "r1", offsetMinutes = -15, relation = ReminderRelation.START, action = ReminderAction.DISPLAY),
                TaskReminder(id = "r2", offsetMinutes = -60, relation = ReminderRelation.END, action = ReminderAction.AUDIO),
                TaskReminder(id = "r3", triggerAt = absTrigger),
            ),
        )

        val triggers = ReminderTriggerCalculator.computeUpcomingTriggers(task, now)
        assertThat(triggers).hasSize(3)
        assertThat(triggers.map { it.triggerAt }).containsExactly(
            Instant.parse("2026-12-10T08:45:00Z"),
            Instant.parse("2026-12-10T12:00:00Z"),
            Instant.parse("2026-12-10T16:00:00Z"),
        ).inOrder()
        assertThat(triggers.all { it.isHighPriority }).isTrue()

        val completed = task.copy(status = TaskStatus.COMPLETED)
        assertThat(ReminderTriggerCalculator.computeUpcomingTriggers(completed, now)).isEmpty()

        val deleted = task.copy(syncState = SyncState.PENDING_DELETE)
        assertThat(ReminderTriggerCalculator.computeUpcomingTriggers(deleted, now)).isEmpty()

        assertThat(ReminderTriggerCalculator.computeSnoozeTrigger(now, 15))
            .isEqualTo(Instant.parse("2026-12-10T08:15:00Z"))
    }

    @Test
    fun recurrenceRuleCodec_transitionFrequency_clearsIncompatibleParts() {
        val monthly = RecurrenceRule(
            frequency = RecurrenceFrequency.MONTHLY,
            interval = 2,
            byMonthDay = listOf(15),
            byMonth = listOf(6),
        )
        val toWeekly = RecurrenceRuleCodec.transitionFrequency(monthly, RecurrenceFrequency.WEEKLY)
        assertThat(toWeekly.frequency).isEqualTo(RecurrenceFrequency.WEEKLY)
        assertThat(toWeekly.interval).isEqualTo(2)
        assertThat(toWeekly.byMonthDay).isEmpty()
        assertThat(toWeekly.byMonth).isEmpty()

        val weeklyWithDays = toWeekly.copy(byDay = listOf("MO", "FR"))
        val toMonthly = RecurrenceRuleCodec.transitionFrequency(weeklyWithDays, RecurrenceFrequency.MONTHLY)
        assertThat(toMonthly.frequency).isEqualTo(RecurrenceFrequency.MONTHLY)
        assertThat(toMonthly.byDay).isEmpty()

        val toDaily = RecurrenceRuleCodec.transitionFrequency(weeklyWithDays, RecurrenceFrequency.DAILY)
        assertThat(toDaily.frequency).isEqualTo(RecurrenceFrequency.DAILY)
        assertThat(toDaily.byDay).isEmpty()
        assertThat(toDaily.byMonthDay).isEmpty()
        assertThat(toDaily.byMonth).isEmpty()
    }

    @Test
    fun recurrenceRuleCodec_preservesUnsupportedPartsLosslessly() {
        val raw = "FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1;WKST=MO"
        val parsed = RecurrenceRuleCodec.parse(raw)!!
        assertThat(parsed.extraParts).containsEntry("BYSETPOS", "-1")
        assertThat(parsed.extraParts).containsEntry("WKST", "MO")
        val formatted = RecurrenceRuleCodec.format(parsed)
        assertThat(formatted).contains("BYSETPOS=-1")
        assertThat(formatted).contains("WKST=MO")
        assertThat(RecurrenceRuleCodec.parse(formatted)).isEqualTo(parsed)
    }

    @Test
    fun recurrenceRuleCodec_transitionFrequency_stripsOrphanBySetPos() {
        val parsed = RecurrenceRuleCodec.parse("FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1;WKST=MO")!!
        val toDaily = RecurrenceRuleCodec.transitionFrequency(parsed, RecurrenceFrequency.DAILY)
        assertThat(toDaily.frequency).isEqualTo(RecurrenceFrequency.DAILY)
        assertThat(toDaily.byDay).isEmpty()
        assertThat(toDaily.extraParts).doesNotContainKey("BYSETPOS")
        assertThat(toDaily.extraParts).containsEntry("WKST", "MO")
        assertThat(RecurrenceRuleCodec.format(toDaily)).isEqualTo("FREQ=DAILY;WKST=MO")
        assertThat(RecurrenceRuleCodec.format(toDaily.copy(extraParts = mapOf("BYSETPOS" to "-1"))))
            .isEqualTo("FREQ=DAILY")
    }

    @Test
    fun taskSnapshotMatcher_detectsReminderMetadataChanges() {
        val base = TodoTask(
            id = "m1",
            uid = "u1",
            collectionId = "c1",
            summary = "Reminder edit",
            reminders = listOf(
                TaskReminder(
                    id = "r1",
                    offsetMinutes = -15,
                    relation = ReminderRelation.START,
                    action = ReminderAction.DISPLAY,
                    description = "Old note",
                    repeatCount = 1,
                    snoozeDurationMinutes = 5,
                ),
            ),
        )
        val descChanged = base.copy(reminders = listOf(base.reminders.single().copy(description = "New note")))
        val repeatChanged = base.copy(reminders = listOf(base.reminders.single().copy(repeatCount = 2)))
        val snoozeChanged = base.copy(reminders = listOf(base.reminders.single().copy(snoozeDurationMinutes = 10)))
        val secChanged = base.copy(reminders = listOf(base.reminders.single().copy(offsetSeconds = -30)))

        assertThat(TaskSnapshotMatcher.isTaskReflectedInSnapshot(descChanged, base)).isFalse()
        assertThat(TaskSnapshotMatcher.isTaskReflectedInSnapshot(repeatChanged, base)).isFalse()
        assertThat(TaskSnapshotMatcher.isTaskReflectedInSnapshot(snoozeChanged, base)).isFalse()
        assertThat(TaskSnapshotMatcher.isTaskReflectedInSnapshot(secChanged, base)).isFalse()
    }

    @Test
    fun wearDataLayerClient_usesAssetAboveThresholdOnly() {
        assertThat(PlayServicesWearDataLayerClient.shouldUseAsset(1024)).isFalse()
        assertThat(
            PlayServicesWearDataLayerClient.shouldUseAsset(PlayServicesWearDataLayerClient.ASSET_THRESHOLD_BYTES),
        ).isFalse()
        assertThat(
            PlayServicesWearDataLayerClient.shouldUseAsset(PlayServicesWearDataLayerClient.ASSET_THRESHOLD_BYTES + 1),
        ).isTrue()
    }
}
