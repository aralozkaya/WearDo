package org.aralozkaya.weardo.e2e.mobile.tests

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performTextReplacement
import androidx.core.app.ActivityOptionsCompat
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.harness.FakeCalDavServer
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.e2e.mobile.harness.E2eMobileHostRule
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardocompanion.feature.ics.IcsExportResult
import org.aralozkaya.weardocompanion.feature.ics.IcsImportResult
import org.aralozkaya.weardo.e2e.mobile.CompanionActivityHost
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.nio.charset.StandardCharsets
import java.time.Instant

/**
 * F9: `WearDoCompanion` CalDAV `.ics` Import & Export via SAF (`content://`) and `IcsFileService`
 * (`T1-F9-01..06`, `T2-F9-01..06`, `T3-06`, `T3-10` SAF variant, `T3-16`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class F9CompanionIcsImportExportTest {

    @get:Rule
    val host = E2eMobileHostRule()

    @get:Rule
    val server = FakeCalDavServer()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var safProvider: FakeSafDocumentProvider

    @Before
    fun setUp() {
        safProvider = Robolectric.setupContentProvider(
            FakeSafDocumentProvider::class.java,
            FakeSafDocumentProvider.AUTHORITY,
        )
        safProvider.reset(tempFolder.newFolder("saf_docs"))
    }

    @Test
    fun t1_f9_01_importsFullVtodoFixturePreservingAllFields(): Unit = runBlocking {
        val uri = safProvider.putDocument("full_vtodo.ics", VTodoFixtureFactory.loadIcsFixture("full_vtodo.ics"))
        val result = host.container.icsFileService.importFromUri(uri, "local")
        assertThat(result).isInstanceOf(IcsImportResult.Imported::class.java)
        assertThat((result as IcsImportResult.Imported).count).isAtLeast(1)

        val tasks = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        val primary = tasks.first { it.uid == "fixture-full-parent" }
        assertThat(primary.summary.trim()).isNotEmpty()
        assertThat(primary.priority).isAtLeast(1)
        assertThat(primary.due).isNotNull()
        assertThat(primary.recurrenceRule.orEmpty().trim()).isNotEmpty()
        assertThat(primary.reminders).isNotEmpty()
        assertThat(primary.categories).isNotEmpty()
    }

    @Test
    fun t1_f9_02_exportsThreeFullTasksToValidRfc5545Stream(): Unit = runBlocking {
        val tasks = listOf(
            VTodoFixtureFactory.fullTask(uid = "exp-1", summary = "Export One"),
            VTodoFixtureFactory.fullTask(uid = "exp-2", summary = "Export Two"),
            VTodoFixtureFactory.completedTask(uid = "exp-3", summary = "Export Three"),
        )
        val outUri = safProvider.reserveOutputDocument("three_tasks.ics")
        val exportResult = host.container.icsFileService.exportToUri(outUri, tasks)
        assertThat(exportResult).isEqualTo(IcsExportResult.Exported(3))

        val exportedText = safProvider.readDocumentText("three_tasks.ics")
        assertThat(exportedText).contains("BEGIN:VCALENDAR")
        val parsed = IcsCodec.parseTasks(exportedText)
        assertThat(parsed.map { it.uid }).containsExactly("exp-1", "exp-2", "exp-3")
    }

    @Test
    fun t1_f9_03_exportClearImportRoundTripMatchesAllFiveDiverseTasks(): Unit = runBlocking {
        val original = listOf(
            VTodoFixtureFactory.minimalTask(uid = "rt-1", summary = "Minimal"),
            VTodoFixtureFactory.fullTask(uid = "rt-2", summary = "Full"),
            VTodoFixtureFactory.subtask(uid = "rt-3", parentUid = "rt-2", summary = "Subtask"),
            VTodoFixtureFactory.completedTask(uid = "rt-4", summary = "Completed"),
            VTodoFixtureFactory.fullTask(uid = "rt-5", summary = "Custom X", parentUid = null)
                .copy(extraProperties = mapOf("X-WEARDO-CUSTOM" to "keep-me")),
        )
        val outUri = safProvider.reserveOutputDocument("roundtrip_5.ics")
        assertThat(host.container.icsFileService.exportToUri(outUri, original))
            .isEqualTo(IcsExportResult.Exported(5))

        // Clear DB by replacing via applyRemoteSyncResult or deleting local tasks
        host.container.taskRepository.importTasks(original, "local")
        for (t in original) {
            host.container.taskRepository.deleteLocalTask(t.id)
        }
        assertThat(host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()

        val importResult = host.container.icsFileService.importFromUri(outUri, "local")
        assertThat(importResult).isEqualTo(IcsImportResult.Imported(5))
        val restored = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            .associateBy { it.uid }

        assertThat(restored.keys).containsExactly("rt-1", "rt-2", "rt-3", "rt-4", "rt-5")
        val rt2 = restored.getValue("rt-2")
        assertThat(rt2.priority).isEqualTo(1)
        assertThat(rt2.categories).containsExactly("Work", "Release", "WearOS")
        assertThat(rt2.reminders).hasSize(2)
        assertThat(rt2.recurrenceRule).contains("FREQ=WEEKLY")
        assertThat(restored.getValue("rt-3").parentUid).isEqualTo("rt-2")
        assertThat(restored.getValue("rt-4").status).isEqualTo(TaskStatus.COMPLETED)
        assertThat(restored.getValue("rt-5").extraProperties).containsEntry("X-WEARDO-CUSTOM", "keep-me")
    }

    @Test
    fun t1_f9_04_mixedVeventAndVtodoImportsStrictlyVtodos(): Unit = runBlocking {
        val uri = safProvider.putDocument("mixed.ics", VTodoFixtureFactory.loadIcsFixture("mixed_vevent_vtodo.ics"))
        val result = host.container.icsFileService.importFromUri(uri, "local")
        assertThat(result).isInstanceOf(IcsImportResult.Imported::class.java)
        val count = (result as IcsImportResult.Imported).count
        val imported = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(imported).hasSize(count)
        assertThat(imported.none { it.summary.contains("Meeting", ignoreCase = true) && it.uid.startsWith("vevent") }).isTrue()
    }

    @Test
    fun t1_f9_05_reimportingExistingUidUpsertsWithoutDuplicateRows(): Unit = runBlocking {
        val v1 = IcsCodec.exportTasks(listOf(VTodoFixtureFactory.minimalTask(uid = "u1", summary = "Version 1")))
        val v2 = IcsCodec.exportTasks(listOf(VTodoFixtureFactory.minimalTask(uid = "u1", summary = "Version 2")))

        assertThat(host.container.icsFileService.importFromUri(safProvider.putDocument("v1.ics", v1), "local"))
            .isEqualTo(IcsImportResult.Imported(1))
        assertThat(host.container.icsFileService.importFromUri(safProvider.putDocument("v2.ics", v2), "local"))
            .isEqualTo(IcsImportResult.Imported(1))

        val tasks = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(tasks).hasSize(1)
        assertThat(tasks.single().summary).isEqualTo("Version 2")
    }

    @Test
    fun t1_f9_06_safContentUriExportWritesValidUtf8IcsBytes(): Unit = runBlocking {
        val outUri = safProvider.reserveOutputDocument("saf_export.ics")
        val tasks = listOf(VTodoFixtureFactory.fullTask(uid = "saf-1", summary = "SAF Task ✅"))

        val result = host.container.icsFileService.exportToUri(outUri, tasks)
        assertThat(result).isEqualTo(IcsExportResult.Exported(1))

        val bytes = safProvider.readDocumentBytes("saf_export.ics")
        assertThat(bytes).isNotEmpty()
        val text = String(bytes, StandardCharsets.UTF_8)
        assertThat(text).contains("SAF Task ✅")
        assertThat(IcsCodec.parseTasks(text)).hasSize(1)
    }

    @Test
    fun t2_f9_01_emptyOrGarbageFileReturnsCleanErrorLeavingRepoUnmodified(): Unit = runBlocking {
        host.container.taskRepository.upsertLocalTask(VTodoFixtureFactory.minimalTask(uid = "existing-1"))

        val zeroByteUri = safProvider.putDocument("empty.ics", "")
        val emptyRes = host.container.icsFileService.importFromUri(zeroByteUri, "local")
        assertThat(emptyRes).isInstanceOf(IcsImportResult.Failed::class.java)

        val garbageUri = safProvider.putDocument("garbage.ics", "not an ics payload at all")
        val garbageRes = host.container.icsFileService.importFromUri(garbageUri, "local")
        assertThat(garbageRes).isInstanceOf(IcsImportResult.Failed::class.java)

        val tasks = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(tasks.map { it.uid }).containsExactly("existing-1")
    }

    @Test
    fun t2_f9_02_veventOnlyFileReturnsNoTasksFoundWithoutCrash(): Unit = runBlocking {
        val uri = safProvider.putDocument("events_only.ics", VTodoFixtureFactory.rawVEventIcs())
        val result = host.container.icsFileService.importFromUri(uri, "local")
        assertThat(result).isEqualTo(IcsImportResult.NoTasksFound)
        assertThat(host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
    }

    @Test
    fun t2_f9_03_validPlusDueAndDurationConflictRetainsDue(): Unit = runBlocking {
        val uri = safProvider.putDocument("due_dur.ics", VTodoFixtureFactory.loadIcsFixture("due_and_duration.ics"))
        val result = host.container.icsFileService.importFromUri(uri, "local")
        assertThat(result).isInstanceOf(IcsImportResult.Imported::class.java)

        val tasks = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(tasks).isNotEmpty()
        assertThat(tasks.all { it.due != null }).isTrue()
    }

    @Test
    fun t2_f9_04_exportEmptyTaskRepositoryWritesValidEmptyVcalendar(): Unit = runBlocking {
        val outUri = safProvider.reserveOutputDocument("empty_export.ics")
        val result = host.container.icsFileService.exportToUri(outUri, emptyList())
        assertThat(result).isEqualTo(IcsExportResult.Exported(0))

        val exported = safProvider.readDocumentText("empty_export.ics")
        assertThat(exported).contains("BEGIN:VCALENDAR")
        assertThat(exported).contains("END:VCALENDAR")
        assertThat(IcsCodec.parseTasks(exported)).isEmpty()
    }

    @Test
    fun t2_f9_05_safUriFileNotFoundOrSecurityExceptionSurfacesReadableError(): Unit = runBlocking {
        val missingUri = Uri.parse("content://${FakeSafDocumentProvider.AUTHORITY}/does_not_exist.ics")
        val fnfResult = host.container.icsFileService.importFromUri(missingUri, "local")
        assertThat(fnfResult).isInstanceOf(IcsImportResult.Failed::class.java)

        safProvider.throwSecurityExceptionOnOpen = true
        val deniedUri = safProvider.putDocument("protected.ics", "BEGIN:VCALENDAR\nEND:VCALENDAR")
        val secResult = host.container.icsFileService.importFromUri(deniedUri, "local")
        assertThat(secResult).isInstanceOf(IcsImportResult.Failed::class.java)
        assertThat((secResult as IcsImportResult.Failed).message.trim()).isNotEmpty()
    }

    @Test
    fun t2_f9_06_utf8BomAndHundredCyclicRelatedTasksImportCleanly(): Unit = runBlocking {
        val body = buildString {
            append("\uFEFF")
            append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//WearDo//E2E//EN\r\n")
            for (i in 0 until 100) {
                val next = (i + 1) % 100
                append("BEGIN:VTODO\r\n")
                append("UID:cycle-$i\r\n")
                append("DTSTAMP:20261201T080000Z\r\n")
                append("SUMMARY:Cyclic Task $i\r\n")
                append("RELATED-TO;RELTYPE=PARENT:cycle-$next\r\n")
                append("END:VTODO\r\n")
            }
            append("END:VCALENDAR\r\n")
        }
        val uri = safProvider.putDocument("bom_cyclic_100.ics", body)
        val result = host.container.icsFileService.importFromUri(uri, "local")

        assertThat(result).isEqualTo(IcsImportResult.Imported(100))
        val tasks = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(tasks).hasSize(100)
    }

    @Test
    fun t3_06_importDueDurationConflictEditPercent100ExportDropsDurationAndSetsCompleted(): Unit = runBlocking {
        val uri = safProvider.putDocument("due_dur.ics", VTodoFixtureFactory.loadIcsFixture("due_and_duration.ics"))
        val imported = host.container.icsFileService.importFromUri(uri, "local")
        assertThat(imported).isInstanceOf(IcsImportResult.Imported::class.java)

        val stored = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().first()
        val expectedDue = stored.due
        assertThat(expectedDue).isNotNull()

        val completed = stored.copy(
            status = TaskStatus.COMPLETED,
            percentComplete = 100,
            completedAt = Instant.parse("2026-12-03T12:00:00Z"),
        )
        host.container.taskRepository.upsertLocalTask(completed)

        val outUri = safProvider.reserveOutputDocument("t3_06_out.ics")
        val all = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(host.container.icsFileService.exportToUri(outUri, all))
            .isEqualTo(IcsExportResult.Exported(all.size))

        val exportedText = safProvider.readDocumentText("t3_06_out.ics")
        assertThat(exportedText).contains("STATUS:COMPLETED")
        assertThat(exportedText).contains("PERCENT-COMPLETE:100")
        assertThat(exportedText).doesNotContain("\nDURATION:")

        val reParsed = IcsCodec.parseTasks(exportedText).first { it.uid == stored.uid }
        assertThat(reParsed.due).isEqualTo(expectedDue)
        assertThat(reParsed.status).isEqualTo(TaskStatus.COMPLETED)
        assertThat(reParsed.percentComplete).isEqualTo(100)
    }

    @Test
    fun t3_10_safImportThreeTasksIntoCaldavCollectionAndSyncPushesWithEtags(): Unit = runBlocking {
        server.configureStandardNextcloudCollections()
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = server.url(collectionPath)
        host.container.settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.wellKnownUrl(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(collectionUrl),
            )
        }

        val ics = IcsCodec.exportTasks(
            listOf(
                VTodoFixtureFactory.minimalTask(uid = "saf-cal-1", summary = "SAF Cal 1"),
                VTodoFixtureFactory.minimalTask(uid = "saf-cal-2", summary = "SAF Cal 2"),
                VTodoFixtureFactory.minimalTask(uid = "saf-cal-3", summary = "SAF Cal 3"),
            ),
        )
        val uri = safProvider.putDocument("three_cal.ics", ics)
        assertThat(host.container.icsFileService.importFromUri(uri, collectionUrl))
            .isEqualTo(IcsImportResult.Imported(3))

        val outcome = host.container.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat((outcome as SyncOutcome.Success).pushedMutations).isEqualTo(3)

        val stored = host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(stored).hasSize(3)
        assertThat(stored.all { it.syncState == SyncState.SYNCED && !it.etag.isNullOrBlank() }).isTrue()
    }

    @Test
    fun t3_16_uiSafImportEditSummaryAndPriorityThenExportRetainsRruleValarmCategoriesXProps() {
        val initialTask = VTodoFixtureFactory.fullTask(
            uid = "ui-saf-rt",
            summary = "Initial SAF Summary",
            parentUid = null,
        ).copy(priority = 5)
        val importUri = safProvider.putDocument("ui_import.ics", IcsCodec.exportTasks(listOf(initialTask)))
        val exportUri = safProvider.reserveOutputDocument("ui_export.ics")

        val fakeRegistry = object : ActivityResultRegistry() {
            @Suppress("UNCHECKED_CAST")
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                val result: Any? = if (input is Array<*>) importUri else exportUri
                dispatchResult(requestCode, result as O)
            }
        }
        val fakeRegistryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = fakeRegistry
        }

        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides fakeRegistryOwner) {
                CompanionActivityHost(host.container)
            }
        }

        // Import via Settings screen
        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETTINGS).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.SETTINGS_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SETTINGS_IMPORT_ICS).performScrollTo().performClick()
        composeRule.waitUntil(5_000) {
            runBlocking {
                host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                    .any { it.summary == "Initial SAF Summary" }
            }
        }
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Initial SAF Summary").fetchSemanticsNodes().isNotEmpty()
        }

        // Open task in editor, change summary and priority
        val importedId = runBlocking {
            host.container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().single().id
        }
        composeRule.onNodeWithTag(WearDoTestTags.taskItem(importedId)).performClick()
        composeRule.onNodeWithTag(WearDoTestTags.EDITOR_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.INPUT_SUMMARY).performTextReplacement("Edited SAF Summary")
        composeRule.onNodeWithText("High (1)").performScrollTo().performClick()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SAVE_TASK).performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.TASK_LIST_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }

        // Export via Settings screen
        composeRule.onNodeWithTag(WearDoTestTags.BTN_OPEN_SETTINGS).performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.SETTINGS_SCREEN).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SETTINGS_EXPORT_ICS).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)

        composeRule.waitUntil(5_000) {
            safProvider.readDocumentBytes("ui_export.ics").isNotEmpty()
        }

        val exportedText = safProvider.readDocumentText("ui_export.ics")
        val reParsed = IcsCodec.parseTasks(exportedText).single()
        assertThat(reParsed.summary).isEqualTo("Edited SAF Summary")
        assertThat(reParsed.priority).isEqualTo(1)
        assertThat(reParsed.recurrenceRule).contains("FREQ=WEEKLY")
        assertThat(reParsed.reminders).hasSize(2)
        assertThat(reParsed.categories).containsExactly("Work", "Release", "WearOS")
        assertThat(reParsed.extraProperties).containsEntry("X-APPLE-SORT-ORDER", "5")
        assertThat(reParsed.extraProperties).containsEntry("X-WEARDO-TAG", "alpha")
    }
}

class FakeSafDocumentProvider : ContentProvider() {

    private lateinit var rootDir: File

    @Volatile
    var throwSecurityExceptionOnOpen: Boolean = false

    fun reset(dir: File) {
        rootDir = dir
        rootDir.mkdirs()
        throwSecurityExceptionOnOpen = false
    }

    fun putDocument(name: String, content: String): Uri {
        val file = File(rootDir, name)
        file.writeText(content, StandardCharsets.UTF_8)
        return Uri.parse("content://$AUTHORITY/$name")
    }

    fun reserveOutputDocument(name: String): Uri {
        val file = File(rootDir, name)
        if (!file.exists()) {
            file.createNewFile()
        }
        return Uri.parse("content://$AUTHORITY/$name")
    }

    fun readDocumentBytes(name: String): ByteArray {
        val file = File(rootDir, name)
        return if (file.isFile) file.readBytes() else ByteArray(0)
    }

    fun readDocumentText(name: String): String =
        String(readDocumentBytes(name), StandardCharsets.UTF_8)

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (throwSecurityExceptionOnOpen) {
            throw SecurityException("SAF URI permission revoked for $uri")
        }
        val name = uri.lastPathSegment ?: throw FileNotFoundException("Missing path segment: $uri")
        val file = File(rootDir, name)
        val pfdMode = when {
            'w' in mode -> {
                if (!file.exists()) file.createNewFile()
                ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
            }
            else -> {
                if (!file.exists()) throw FileNotFoundException("Document not found: $uri")
                ParcelFileDescriptor.MODE_READ_ONLY
            }
        }
        return ParcelFileDescriptor.open(file, pfdMode)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String = "text/calendar"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        const val AUTHORITY = "org.aralozkaya.weardo.test.documents"
    }
}
