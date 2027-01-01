package org.aralozkaya.weardocompanion.feature

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardocompanion.feature.ics.IcsExportResult
import org.aralozkaya.weardocompanion.feature.ics.IcsImportResult
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class IcsFileServiceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var container: TestWearDoAppContainer

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        container = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = testDispatcher,
        )
    }

    @After
    fun tearDown() {
        container.close()
    }

    @Test
    fun exportAndReimport_preservesAllSupportedVTodoFields() = runTest(testDispatcher) {
        val original = TodoTask(
            id = "ics-1",
            uid = "uid-ics-roundtrip",
            collectionId = "local",
            summary = "Round-trip ICS Task",
            description = "Full VTODO fidelity",
            status = TaskStatus.IN_PROCESS,
            priority = 2,
            dtStart = Instant.parse("2026-12-05T08:00:00Z"),
            due = Instant.parse("2026-12-06T18:00:00Z"),
            percentComplete = 45,
            categories = listOf("Alpha", "Beta"),
            recurrenceRule = "FREQ=WEEKLY;INTERVAL=1;BYDAY=MO,WE",
            exDates = listOf(Instant.parse("2026-12-12T08:00:00Z")),
            rDates = listOf(Instant.parse("2026-12-15T08:00:00Z")),
            parentUid = "uid-parent-root",
            reminders = listOf(
                TaskReminder(
                    id = "rem-1",
                    offsetMinutes = -15,
                    relation = ReminderRelation.START,
                    action = ReminderAction.DISPLAY,
                    description = "Check task",
                ),
            ),
            extraProperties = mapOf("X-WEARDO-NOTE" to "custom-value"),
        )

        val exportFile = File(tempFolder.root, "export.ics")
        val exportResult = container.icsFileService.exportToUri(Uri.fromFile(exportFile), listOf(original))
        assertThat(exportResult).isEqualTo(IcsExportResult.Exported(1))

        val importResult = container.icsFileService.importFromUri(Uri.fromFile(exportFile), "local")
        assertThat(importResult).isEqualTo(IcsImportResult.Imported(1))

        val imported = container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single()
        assertThat(imported.uid).isEqualTo("uid-ics-roundtrip")
        assertThat(imported.summary).isEqualTo("Round-trip ICS Task")
        assertThat(imported.description).isEqualTo("Full VTODO fidelity")
        assertThat(imported.status).isEqualTo(TaskStatus.IN_PROCESS)
        assertThat(imported.priority).isEqualTo(2)
        assertThat(imported.dtStart).isEqualTo(Instant.parse("2026-12-05T08:00:00Z"))
        assertThat(imported.due).isEqualTo(Instant.parse("2026-12-06T18:00:00Z"))
        assertThat(imported.percentComplete).isEqualTo(45)
        assertThat(imported.categories).containsExactly("Alpha", "Beta")
        assertThat(imported.recurrenceRule).contains("FREQ=WEEKLY")
        assertThat(imported.exDates).hasSize(1)
        assertThat(imported.rDates).hasSize(1)
        assertThat(imported.parentUid).isEqualTo("uid-parent-root")
        assertThat(imported.reminders).hasSize(1)
        assertThat(imported.extraProperties).containsEntry("X-WEARDO-NOTE", "custom-value")
    }

    @Test
    fun importIntoSelectedCollection_doesNotOverwriteLocalTaskWithSameUid() = runTest(testDispatcher) {
        val localTask = TodoTask(id = "local-task", uid = "shared-uid", collectionId = "local", summary = "Keep local")
        container.taskRepository.upsertLocalTask(localTask)
        val collectionId = "https://cal.example.com/imports/"
        val file = tempFolder.newFile("selected.ics")
        file.writeText(
            """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Test//Test//EN
            BEGIN:VTODO
            UID:shared-uid
            SUMMARY:Préparer le café
            END:VTODO
            END:VCALENDAR
            """.trimIndent(),
        )

        val result = container.icsFileService.importFromUri(Uri.fromFile(file), collectionId)

        assertThat(result).isEqualTo(IcsImportResult.Imported(1))
        val tasks = container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(tasks).hasSize(2)
        assertThat(tasks.filter { it.uid == localTask.uid }.associate { it.collectionId to it.summary })
            .containsExactly("local", "Keep local", collectionId, "Préparer le café")
    }

    @Test
    fun importMissingFile_reportsFailureWithoutWritingTasks() = runTest(testDispatcher) {
        val missingFile = File(tempFolder.root, "missing.ics")

        val result = container.icsFileService.importFromUri(Uri.fromFile(missingFile))

        assertThat(result).isInstanceOf(IcsImportResult.Failed::class.java)
        assertThat(container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
        assertThat(container.taskRepository.getPendingOperations()).isEmpty()
    }

    @Test
    fun exportToDirectory_reportsFailure() = runTest(testDispatcher) {
        val directory = tempFolder.newFolder("destination")
        val task = TodoTask(id = "task-1", uid = "task-1", collectionId = "local", summary = "Pack")

        val result = container.icsFileService.exportToUri(Uri.fromFile(directory), listOf(task))

        assertThat(result).isInstanceOf(IcsExportResult.Failed::class.java)
    }

    @Test
    fun mixedVEventAndVTodo_importsOnlyTodos_andVEventOnlyReturnsNoTasksFound() = runTest(testDispatcher) {
        val mixedFile = File(tempFolder.root, "mixed.ics")
        mixedFile.writeText(
            """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Test//Test//EN
            BEGIN:VEVENT
            UID:event-1
            DTSTART:20261205T100000Z
            DTEND:20261205T110000Z
            SUMMARY:Team meeting
            END:VEVENT
            BEGIN:VTODO
            UID:todo-only-1
            SUMMARY:Imported VTODO
            PRIORITY:1
            END:VTODO
            END:VCALENDAR
            """.trimIndent(),
        )

        val mixedResult = container.icsFileService.importFromUri(Uri.fromFile(mixedFile))
        assertThat(mixedResult).isEqualTo(IcsImportResult.Imported(1))

        val eventOnlyFile = File(tempFolder.root, "events.ics")
        eventOnlyFile.writeText(
            """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Test//Test//EN
            BEGIN:VEVENT
            UID:event-2
            DTSTART:20261205T100000Z
            SUMMARY:Only event
            END:VEVENT
            END:VCALENDAR
            """.trimIndent(),
        )
        assertThat(container.icsFileService.importFromUri(Uri.fromFile(eventOnlyFile)))
            .isEqualTo(IcsImportResult.NoTasksFound)

        val brokenFile = File(tempFolder.root, "broken.ics")
        brokenFile.writeText("NOT AN ICS FILE")
        val brokenResult = container.icsFileService.importFromUri(Uri.fromFile(brokenFile))
        assertThat(brokenResult).isInstanceOf(IcsImportResult.Failed::class.java)
    }
}
