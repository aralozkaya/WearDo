package org.aralozkaya.weardo.feature

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.aralozkaya.weardo.feature.complications.CompletionProgressComplicationService
import org.aralozkaya.weardo.feature.complications.HighPriorityComplicationService
import org.aralozkaya.weardo.feature.complications.NextDueComplicationService
import org.aralozkaya.weardo.feature.complications.OpenTasksComplicationService
import org.aralozkaya.weardo.feature.complications.WatchComplicationDataBuilder
import org.aralozkaya.weardo.feature.di.WearDoWatchRuntime
import org.aralozkaya.weardo.shared.model.ComplicationOption
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class WatchComplicationServicesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var container: TestWearDoWatchContainer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        container = TestWearDoWatchContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
        )
        WearDoWatchRuntime.containerProvider = { container }
    }

    @After
    fun tearDown() {
        WearDoWatchRuntime.containerProvider = null
        container.close()
    }

    @Test
    fun allComplicationServices_returnDistinctOutputs_tapActions_andValidPreviews() = runTest {
        val now = Instant.parse("2026-12-03T12:00:00Z")
        runBlocking {
            val tasks = listOf(
                TodoTask(id = "t1", uid = "u1", collectionId = "local", summary = "Dentist", priority = 1, due = now.plusSeconds(1800), status = TaskStatus.NEEDS_ACTION),
                TodoTask(id = "t2", uid = "u2", collectionId = "local", summary = "Groceries", priority = 5, due = now.plusSeconds(86400), status = TaskStatus.NEEDS_ACTION),
                TodoTask(id = "t3", uid = "u3", collectionId = "local", summary = "Urgent Tax", priority = 2, due = now.minusSeconds(3600), status = TaskStatus.NEEDS_ACTION),
                TodoTask(id = "t4", uid = "u4", collectionId = "local", summary = "Done 1", status = TaskStatus.COMPLETED, completedAt = now),
                TodoTask(id = "t5", uid = "u5", collectionId = "local", summary = "Done 2", status = TaskStatus.COMPLETED, completedAt = now),
            )
            tasks.forEach { container.taskRepository.upsertLocalTask(it) }
        }

        val openSvc = Robolectric.setupService(OpenTasksComplicationService::class.java)
        val nextSvc = Robolectric.setupService(NextDueComplicationService::class.java)
        val progSvc = Robolectric.setupService(CompletionProgressComplicationService::class.java)
        val highSvc = Robolectric.setupService(HighPriorityComplicationService::class.java)

        val openShort = openSvc.onComplicationRequest(ComplicationRequest(1, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
        assertThat(openShort.text.getTextAt(context.resources, Instant.now()).toString()).isEqualTo("3")
        assertThat(openShort.tapAction).isNotNull()
        assertThat(shadowOf(openShort.tapAction).savedIntent.component?.packageName).isEqualTo(context.packageName)

        val openRanged = openSvc.onComplicationRequest(ComplicationRequest(2, ComplicationType.RANGED_VALUE, false)) as RangedValueComplicationData
        assertThat(openRanged.value).isEqualTo(3f)
        assertThat(openRanged.min).isEqualTo(0f)
        assertThat(openRanged.max).isEqualTo(5f)

        val nextLong = nextSvc.onComplicationRequest(ComplicationRequest(3, ComplicationType.LONG_TEXT, false)) as LongTextComplicationData
        assertThat(nextLong.text.getTextAt(context.resources, Instant.now()).toString()).isEqualTo("Urgent Tax")

        val progRanged = progSvc.onComplicationRequest(ComplicationRequest(4, ComplicationType.RANGED_VALUE, false)) as RangedValueComplicationData
        assertThat(progRanged.value).isEqualTo(2f)
        assertThat(progRanged.max).isEqualTo(5f)

        val highShort = highSvc.onComplicationRequest(ComplicationRequest(5, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
        assertThat(highShort.text.getTextAt(context.resources, Instant.now()).toString()).isEqualTo("2")
        assertThat(highSvc.onComplicationRequest(ComplicationRequest(6, ComplicationType.MONOCHROMATIC_IMAGE, false)))
            .isInstanceOf(MonochromaticImageComplicationData::class.java)
        assertThat(highSvc.onComplicationRequest(ComplicationRequest(7, ComplicationType.SMALL_IMAGE, false)))
            .isInstanceOf(SmallImageComplicationData::class.java)

        // Previews for every supported type + null for unsupported
        for (type in OpenTasksComplicationService.SUPPORTED_TYPES) {
            assertThat(openSvc.getPreviewData(type)).isNotNull()
        }
        assertThat(openSvc.getPreviewData(ComplicationType.PHOTO_IMAGE)).isNull()
        assertThat(openSvc.onComplicationRequest(ComplicationRequest(8, ComplicationType.PHOTO_IMAGE, false))).isNull()

        for (type in NextDueComplicationService.SUPPORTED_TYPES) {
            assertThat(nextSvc.getPreviewData(type)).isNotNull()
        }
        for (type in CompletionProgressComplicationService.SUPPORTED_TYPES) {
            assertThat(progSvc.getPreviewData(type)).isNotNull()
        }
        for (type in HighPriorityComplicationService.SUPPORTED_TYPES) {
            assertThat(highSvc.getPreviewData(type)).isNotNull()
        }
    }

    @Test
    fun zeroTasks_andAllCompleted_andLongDatedPrioritization_andConcurrencyAreSafe() = runTest {
        val openSvc = Robolectric.setupService(OpenTasksComplicationService::class.java)
        val progSvc = Robolectric.setupService(CompletionProgressComplicationService::class.java)
        val nextSvc = Robolectric.setupService(NextDueComplicationService::class.java)

        // 0 tasks
        val zeroRanged = progSvc.onComplicationRequest(ComplicationRequest(10, ComplicationType.RANGED_VALUE, false)) as RangedValueComplicationData
        assertThat(zeroRanged.min).isEqualTo(0f)
        assertThat(zeroRanged.max).isAtLeast(1f)
        assertThat(zeroRanged.value).isAtLeast(zeroRanged.min)
        assertThat(zeroRanged.value).isAtMost(zeroRanged.max)
        val zeroOpen = openSvc.onComplicationRequest(ComplicationRequest(11, ComplicationType.SHORT_TEXT, false)) as ShortTextComplicationData
        assertThat(zeroOpen.text.getTextAt(context.resources, Instant.now()).toString()).isEqualTo("0")

        // 5/5 completed
        runBlocking {
            repeat(5) { idx ->
                container.taskRepository.upsertLocalTask(
                    TodoTask(id = "c-$idx", uid = "uc-$idx", collectionId = "local", summary = "Done $idx", status = TaskStatus.COMPLETED),
                )
            }
        }
        val fullProg = progSvc.onComplicationRequest(ComplicationRequest(12, ComplicationType.RANGED_VALUE, false)) as RangedValueComplicationData
        assertThat(fullProg.value).isEqualTo(5f)
        assertThat(fullProg.max).isEqualTo(5f)
        assertThat(fullProg.max).isGreaterThan(fullProg.min)

        // 150-char dated vs undated
        val longSummary = "A".repeat(150)
        runBlocking {
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "undated", uid = "uu", collectionId = "local", summary = "Undated First"),
            )
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "dated", uid = "ud", collectionId = "local", summary = longSummary, due = Instant.parse("2026-12-04T09:00:00Z")),
            )
        }
        val d1 = async { nextSvc.onComplicationRequest(ComplicationRequest(101, ComplicationType.SHORT_TEXT, false)) }
        val d2 = async { nextSvc.onComplicationRequest(ComplicationRequest(102, ComplicationType.LONG_TEXT, false)) }
        val r1 = d1.await() as ShortTextComplicationData
        val r2 = d2.await() as LongTextComplicationData
        assertThat(r1.text.getTextAt(context.resources, Instant.now()).toString()).startsWith("AAAA")
        assertThat(r2.text.getTextAt(context.resources, Instant.now()).toString()).startsWith("AAAA")
    }

    @Test
    fun buildForOption_excludesPendingDeleteTasksAcrossAllComplicationOptions() {
        val now = Instant.parse("2026-12-03T12:00:00Z")
        val pendingDeleteTasks = listOf(
            TodoTask(
                id = "del-open",
                uid = "uid-del-open",
                collectionId = "local",
                summary = "Deleted Urgent Task",
                priority = 1,
                due = now.minusSeconds(600),
                status = TaskStatus.NEEDS_ACTION,
                syncState = SyncState.PENDING_DELETE,
                updatedAt = now,
            ),
            TodoTask(
                id = "del-done",
                uid = "uid-del-done",
                collectionId = "local",
                summary = "Deleted Done Task",
                status = TaskStatus.COMPLETED,
                completedAt = now,
                syncState = SyncState.PENDING_DELETE,
                updatedAt = now,
            ),
        )

        val openShort = WatchComplicationDataBuilder.buildForOption(
            context = context,
            option = ComplicationOption.OPEN_COUNT,
            complicationType = ComplicationType.SHORT_TEXT,
            tasks = pendingDeleteTasks,
            supportedTypes = OpenTasksComplicationService.SUPPORTED_TYPES,
            now = now,
        ) as ShortTextComplicationData
        assertThat(openShort.text.getTextAt(context.resources, now).toString()).isEqualTo("0")

        val nextLong = WatchComplicationDataBuilder.buildForOption(
            context = context,
            option = ComplicationOption.NEXT_DUE_TASK,
            complicationType = ComplicationType.LONG_TEXT,
            tasks = pendingDeleteTasks,
            supportedTypes = NextDueComplicationService.SUPPORTED_TYPES,
            now = now,
        ) as LongTextComplicationData
        assertThat(nextLong.text.getTextAt(context.resources, now).toString()).isEqualTo("No open tasks")

        val progressLong = WatchComplicationDataBuilder.buildForOption(
            context = context,
            option = ComplicationOption.COMPLETION_PROGRESS,
            complicationType = ComplicationType.LONG_TEXT,
            tasks = pendingDeleteTasks,
            supportedTypes = CompletionProgressComplicationService.SUPPORTED_TYPES,
            now = now,
        ) as LongTextComplicationData
        assertThat(progressLong.text.getTextAt(context.resources, now).toString()).isEqualTo("0 of 0 completed (0%)")

        val highShort = WatchComplicationDataBuilder.buildForOption(
            context = context,
            option = ComplicationOption.HIGH_PRIORITY_COUNT,
            complicationType = ComplicationType.SHORT_TEXT,
            tasks = pendingDeleteTasks,
            supportedTypes = HighPriorityComplicationService.SUPPORTED_TYPES,
            now = now,
        ) as ShortTextComplicationData
        assertThat(highShort.text.getTextAt(context.resources, now).toString()).isEqualTo("0")
    }
}
