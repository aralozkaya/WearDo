package org.aralozkaya.weardo.e2e.wear.tests

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.aralozkaya.weardo.e2e.wear.harness.MergedWearManifestHelper
import org.aralozkaya.weardo.e2e.wear.harness.WearE2eHostRule
import org.aralozkaya.weardo.feature.complications.CompletionProgressComplicationService
import org.aralozkaya.weardo.feature.complications.HighPriorityComplicationService
import org.aralozkaya.weardo.feature.complications.NextDueComplicationService
import org.aralozkaya.weardo.feature.complications.OpenTasksComplicationService
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * F15: `WearDoWatch` Selectable Watch Face Complications (`T1-F15-01..06`, `T2-F15-01..06`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class F15WatchComplicationsTest {

    @get:Rule
    val host = WearE2eHostRule()

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun t1_f15_01_mergedManifestDeclaresFourComplicationProvidersSupportedTypesAndPeriod() {
        val manifest = MergedWearManifestHelper.parseMergedManifest()
        assertThat(manifest.complicationServices).hasSize(4)
        assertThat(manifest.complicationServices.map { it.name }).containsExactly(
            "org.aralozkaya.weardo.feature.complications.OpenTasksComplicationService",
            "org.aralozkaya.weardo.feature.complications.NextDueComplicationService",
            "org.aralozkaya.weardo.feature.complications.CompletionProgressComplicationService",
            "org.aralozkaya.weardo.feature.complications.HighPriorityComplicationService",
        )
        for (svc in manifest.complicationServices) {
            assertThat(svc.permission).isEqualTo("com.google.android.wearable.permission.BIND_COMPLICATION_PROVIDER")
            assertThat(svc.intentActions).contains("android.support.wearable.complications.ACTION_COMPLICATION_UPDATE_REQUEST")
            assertThat(svc.supportedComplicationTypes).isNotEmpty()
            assertThat(svc.updatePeriodSeconds).isGreaterThan(0)
        }
    }

    @Test
    fun t1_f15_02_openCountAndCompletionProgressReturnAccurateCountsAndRangedValues() = runTest {
        val now = host.nowInstant
        runBlocking {
            listOf(
                TodoTask(id = "a1", uid = "ua1", collectionId = "local", summary = "Active 1"),
                TodoTask(id = "a2", uid = "ua2", collectionId = "local", summary = "Active 2"),
                TodoTask(id = "a3", uid = "ua3", collectionId = "local", summary = "Active 3"),
                TodoTask(id = "c1", uid = "uc1", collectionId = "local", summary = "Done 1", status = TaskStatus.COMPLETED, completedAt = now),
                TodoTask(id = "c2", uid = "uc2", collectionId = "local", summary = "Done 2", status = TaskStatus.COMPLETED, completedAt = now),
            ).forEach { host.container.taskRepository.upsertLocalTask(it) }
        }

        val openSvc = Robolectric.setupService(OpenTasksComplicationService::class.java)
        val progSvc = Robolectric.setupService(CompletionProgressComplicationService::class.java)

        val openShort = openSvc.onComplicationRequest(ComplicationRequest(1, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
        assertThat(openShort.text.getTextAt(host.context.resources, Instant.now()).toString()).isEqualTo("3")

        val openRanged = openSvc.onComplicationRequest(ComplicationRequest(2, ComplicationType.RANGED_VALUE, false)) as RangedValueComplicationData
        assertThat(openRanged.value).isEqualTo(3f)
        assertThat(openRanged.min).isEqualTo(0f)
        assertThat(openRanged.max).isEqualTo(5f)

        val progRanged = progSvc.onComplicationRequest(ComplicationRequest(3, ComplicationType.RANGED_VALUE, false)) as RangedValueComplicationData
        assertThat(progRanged.value).isEqualTo(2f)
        assertThat(progRanged.min).isEqualTo(0f)
        assertThat(progRanged.max).isEqualTo(5f)
    }

    @Test
    fun t1_f15_03_nextDueComplicationSelectsEarliestDueTaskAcrossShortAndLongText() = runTest {
        val dentistDue = Instant.parse("2026-12-03T14:30:00Z")
        val groceriesDue = Instant.parse("2026-12-04T14:30:00Z")
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                TodoTask(id = "g1", uid = "ug1", collectionId = "local", summary = "Groceries", due = groceriesDue),
            )
            host.container.taskRepository.upsertLocalTask(
                TodoTask(id = "d1", uid = "ud1", collectionId = "local", summary = "Dentist", due = dentistDue),
            )
        }

        val nextSvc = Robolectric.setupService(NextDueComplicationService::class.java)
        val longData = nextSvc.onComplicationRequest(ComplicationRequest(10, ComplicationType.LONG_TEXT, false)) as LongTextComplicationData
        val shortData = nextSvc.onComplicationRequest(ComplicationRequest(11, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData

        assertThat(longData.text.getTextAt(host.context.resources, Instant.now()).toString()).isEqualTo("Dentist")
        assertThat(shortData.text.getTextAt(host.context.resources, Instant.now()).toString()).isEqualTo("Dentist")
    }

    @Test
    fun t1_f15_04_highPriorityComplicationSupportsTextRangedAndImageTypes() = runTest {
        val now = Instant.now()
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                TodoTask(id = "hp1", uid = "uhp1", collectionId = "local", summary = "Overdue Urgent", priority = 1, due = now.minusSeconds(3600)),
            )
            host.container.taskRepository.upsertLocalTask(
                TodoTask(id = "hp2", uid = "uhp2", collectionId = "local", summary = "Future Urgent", priority = 2, due = now.plusSeconds(3600)),
            )
        }

        val highSvc = Robolectric.setupService(HighPriorityComplicationService::class.java)
        val shortData = highSvc.onComplicationRequest(ComplicationRequest(20, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
        assertThat(shortData.text.getTextAt(host.context.resources, now).toString()).isEqualTo("2")

        val longData = highSvc.onComplicationRequest(ComplicationRequest(21, ComplicationType.LONG_TEXT, false)) as LongTextComplicationData
        assertThat(longData.text.getTextAt(host.context.resources, now).toString()).contains("2 urgent")
        assertThat(longData.text.getTextAt(host.context.resources, now).toString()).contains("1 overdue")

        val monoData = highSvc.onComplicationRequest(ComplicationRequest(22, ComplicationType.MONOCHROMATIC_IMAGE, false))
        assertThat(monoData).isInstanceOf(MonochromaticImageComplicationData::class.java)

        val smallImgData = highSvc.onComplicationRequest(ComplicationRequest(23, ComplicationType.SMALL_IMAGE, false))
        assertThat(smallImgData).isInstanceOf(SmallImageComplicationData::class.java)
    }

    @Test
    fun t1_f15_05_getPreviewDataReturnsNonNullMatchingTypeForEveryManifestSupportedType() = runTest {
        val manifest = MergedWearManifestHelper.parseMergedManifest()
        val bySimpleName = manifest.complicationServices.associateBy { it.name.substringAfterLast('.') }

        val serviceInstances = mapOf(
            "OpenTasksComplicationService" to Robolectric.setupService(OpenTasksComplicationService::class.java),
            "NextDueComplicationService" to Robolectric.setupService(NextDueComplicationService::class.java),
            "CompletionProgressComplicationService" to Robolectric.setupService(CompletionProgressComplicationService::class.java),
            "HighPriorityComplicationService" to Robolectric.setupService(HighPriorityComplicationService::class.java),
        )

        for ((simpleName, service) in serviceInstances) {
            val declaredTypes = bySimpleName.getValue(simpleName).supportedComplicationTypes
            assertThat(declaredTypes).isNotEmpty()
            for (type in declaredTypes) {
                val preview = service.getPreviewData(type)
                assertThat(preview).isNotNull()
                assertThat(preview!!.type).isEqualTo(type)
            }
        }
    }

    @Test
    @Config(qualifiers = "w227dp-h227dp-round")
    fun t1_f15_06_tapActionLaunchesWatchAppAndMutationRefreshTriggersRequester() {
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "comp-tap-1",
                    uid = "u-comp-tap-1",
                    collectionId = "local",
                    summary = "Tap Mutation Task",
                ),
            )
        }
        val openSvc = Robolectric.setupService(OpenTasksComplicationService::class.java)
        val initialData = runBlocking {
            openSvc.onComplicationRequest(ComplicationRequest(30, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
        }
        assertThat(initialData.tapAction).isNotNull()
        val launchIntent = shadowOf(initialData.tapAction).savedIntent
        assertThat(launchIntent.component?.packageName).isEqualTo(host.context.packageName)
        assertThat(initialData.text.getTextAt(host.context.resources, Instant.now()).toString()).isEqualTo("1")
        assertThat(host.complicationUpdateRequester.requestCount).isEqualTo(0)

        composeRule.setContent {
            WearDoWatchApp(container = host.container)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.taskCard("comp-tap-1")))
        composeRule.onNodeWithTag(WearDoWatchTestTags.taskToggle("comp-tap-1")).performClick()

        composeRule.waitUntil(5_000) {
            host.complicationUpdateRequester.requestCount >= 1 &&
                runBlocking { host.container.taskRepository.getTask("comp-tap-1")?.status == TaskStatus.COMPLETED }
        }
        assertThat(host.complicationUpdateRequester.requestCount).isAtLeast(1)

        val updatedData = runBlocking {
            openSvc.onComplicationRequest(ComplicationRequest(30, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
        }
        assertThat(updatedData.text.getTextAt(host.context.resources, Instant.now()).toString()).isEqualTo("0")
    }

    @Test
    fun t2_f15_01_unsupportedComplicationTypeReturnsNullSafely() = runTest {
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                TodoTask(id = "u1", uid = "uu1", collectionId = "local", summary = "Task 1"),
            )
            host.container.taskRepository.upsertLocalTask(
                TodoTask(id = "u2", uid = "uu2", collectionId = "local", summary = "Task 2"),
            )
        }
        val openSvc = Robolectric.setupService(OpenTasksComplicationService::class.java)
        val nextSvc = Robolectric.setupService(NextDueComplicationService::class.java)
        val progSvc = Robolectric.setupService(CompletionProgressComplicationService::class.java)
        val highSvc = Robolectric.setupService(HighPriorityComplicationService::class.java)

        assertThat(openSvc.onComplicationRequest(ComplicationRequest(40, ComplicationType.PHOTO_IMAGE, false))).isNull()
        assertThat(nextSvc.onComplicationRequest(ComplicationRequest(41, ComplicationType.PHOTO_IMAGE, false))).isNull()
        assertThat(progSvc.onComplicationRequest(ComplicationRequest(42, ComplicationType.SMALL_IMAGE, false))).isNull()
        assertThat(highSvc.onComplicationRequest(ComplicationRequest(43, ComplicationType.PHOTO_IMAGE, false))).isNull()
    }

    @Test
    fun t2_f15_02_zeroTasksHandledSafelyWithMaxAtLeastOne() = runTest {
        val openSvc = Robolectric.setupService(OpenTasksComplicationService::class.java)
        val progSvc = Robolectric.setupService(CompletionProgressComplicationService::class.java)
        val nextSvc = Robolectric.setupService(NextDueComplicationService::class.java)

        val openShort = openSvc.onComplicationRequest(ComplicationRequest(50, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
        assertThat(openShort.text.getTextAt(host.context.resources, Instant.now()).toString()).isEqualTo("0")

        val progRanged = progSvc.onComplicationRequest(ComplicationRequest(51, ComplicationType.RANGED_VALUE, false)) as RangedValueComplicationData
        assertThat(progRanged.min).isEqualTo(0f)
        assertThat(progRanged.max).isAtLeast(1f)
        assertThat(progRanged.value).isEqualTo(0f)

        val nextLong = nextSvc.onComplicationRequest(ComplicationRequest(52, ComplicationType.LONG_TEXT, false)) as LongTextComplicationData
        assertThat(nextLong.text.getTextAt(host.context.resources, Instant.now()).toString()).isNotEmpty()
    }

    @Test
    fun t2_f15_03_getPreviewDataForUnsupportedVsSupportedTypes() = runTest {
        val progSvc = Robolectric.setupService(CompletionProgressComplicationService::class.java)
        assertThat(progSvc.getPreviewData(ComplicationType.RANGED_VALUE)).isNotNull()
        assertThat(progSvc.getPreviewData(ComplicationType.PHOTO_IMAGE)).isNull()
        assertThat(progSvc.getPreviewData(ComplicationType.MONOCHROMATIC_IMAGE)).isNull()
    }

    @Test
    fun t2_f15_04_150CharDatedTaskPrioritizedOverUndatedTask() = runTest {
        val summary150 = "Dated150_" + "B".repeat(141)
        assertThat(summary150).hasLength(150)
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                TodoTask(id = "undated", uid = "uu", collectionId = "local", summary = "Undated Task"),
            )
            host.container.taskRepository.upsertLocalTask(
                TodoTask(id = "dated", uid = "ud", collectionId = "local", summary = summary150, due = Instant.parse("2026-12-05T09:00:00Z")),
            )
        }

        val nextSvc = Robolectric.setupService(NextDueComplicationService::class.java)
        val shortData = nextSvc.onComplicationRequest(ComplicationRequest(60, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
        val longData = nextSvc.onComplicationRequest(ComplicationRequest(61, ComplicationType.LONG_TEXT, false)) as LongTextComplicationData

        assertThat(shortData.text.getTextAt(host.context.resources, Instant.now()).toString()).startsWith("Dated150_")
        assertThat(longData.text.getTextAt(host.context.resources, Instant.now()).toString()).startsWith("Dated150_")
    }

    @Test
    fun t2_f15_05_fiveOfFiveCompletedRangedValueSatisfiesMinLeValueEqMax() = runTest {
        runBlocking {
            repeat(5) { idx ->
                host.container.taskRepository.upsertLocalTask(
                    TodoTask(id = "done-$idx", uid = "udone-$idx", collectionId = "local", summary = "Done $idx", status = TaskStatus.COMPLETED),
                )
            }
        }
        val progSvc = Robolectric.setupService(CompletionProgressComplicationService::class.java)
        val ranged = progSvc.onComplicationRequest(ComplicationRequest(70, ComplicationType.RANGED_VALUE, false)) as RangedValueComplicationData
        assertThat(ranged.min).isEqualTo(0f)
        assertThat(ranged.value).isEqualTo(5f)
        assertThat(ranged.max).isEqualTo(5f)
        assertThat(ranged.max).isGreaterThan(ranged.min)
    }

    @Test
    fun t2_f15_06_concurrentAsyncRequestsResolveWithMatchingTypesAndZeroRace() = runTest {
        runBlocking {
            repeat(3) { idx ->
                host.container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "conc-$idx",
                        uid = "uconc-$idx",
                        collectionId = "local",
                        summary = "Concurrent $idx",
                        due = host.nowInstant.plusSeconds(600L * (idx + 1)),
                    ),
                )
            }
        }

        val nextSvc = Robolectric.setupService(NextDueComplicationService::class.java)
        val d1 = async { nextSvc.onComplicationRequest(ComplicationRequest(101, ComplicationType.SHORT_TEXT, false)) }
        val d2 = async { nextSvc.onComplicationRequest(ComplicationRequest(102, ComplicationType.LONG_TEXT, false)) }
        val r1 = d1.await()
        val r2 = d2.await()
        assertThat(r1).isInstanceOf(ShortTextComplicationData::class.java)
        assertThat(r2).isInstanceOf(LongTextComplicationData::class.java)
    }
}
