package org.aralozkaya.weardocompanion.feature.ics

import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.caldav.IcsParseException
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.TodoTask
import java.io.IOException
import java.nio.charset.StandardCharsets

sealed interface IcsImportResult {
    data class Imported(val count: Int) : IcsImportResult
    data object NoTasksFound : IcsImportResult
    data class Failed(val message: String) : IcsImportResult
}

sealed interface IcsExportResult {
    data class Exported(val count: Int) : IcsExportResult
    data class Failed(val message: String) : IcsExportResult
}

class IcsFileService(
    private val contentResolver: ContentResolver,
    private val taskRepository: TaskRepository,
    private val icsCodec: IcsCodec = IcsCodec,
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun importFromUri(
        uri: Uri,
        targetCollectionId: String = "local",
    ): IcsImportResult = withContext(ioDispatcher) {
        try {
            val rawContent = contentResolver.openInputStream(uri)?.use { stream ->
                stream.bufferedReader(StandardCharsets.UTF_8).readText()
            } ?: return@withContext IcsImportResult.Failed("Unable to open selected .ics file.")

            val parsedTasks = icsCodec.parseTasks(
                icsContent = rawContent,
                defaultCollectionId = targetCollectionId,
            )
            if (parsedTasks.isEmpty()) {
                return@withContext IcsImportResult.NoTasksFound
            }
            val importedCount = taskRepository.importTasks(parsedTasks, targetCollectionId)
            IcsImportResult.Imported(importedCount)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: IcsParseException) {
            IcsImportResult.Failed(ex.message ?: "Invalid iCalendar (.ics) file.")
        } catch (ex: IOException) {
            IcsImportResult.Failed(ex.message ?: "Failed reading .ics file.")
        } catch (ex: SecurityException) {
            IcsImportResult.Failed(ex.message ?: "Permission denied reading .ics file.")
        } catch (ex: IllegalArgumentException) {
            IcsImportResult.Failed(ex.message ?: "Invalid .ics file URI.")
        } catch (ex: IllegalStateException) {
            IcsImportResult.Failed(ex.message ?: "Unable to read .ics file.")
        }
    }

    suspend fun exportToUri(
        uri: Uri,
        tasks: List<TodoTask>,
    ): IcsExportResult = withContext(ioDispatcher) {
        try {
            val icsText = icsCodec.exportTasks(tasks)
            val outputStream = contentResolver.openOutputStream(uri, "wt")
                ?: return@withContext IcsExportResult.Failed("Unable to open destination .ics file.")
            outputStream.use { stream ->
                stream.write(icsText.toByteArray(StandardCharsets.UTF_8))
                stream.flush()
            }
            IcsExportResult.Exported(tasks.size)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: IOException) {
            IcsExportResult.Failed(ex.message ?: "Failed writing .ics file.")
        } catch (ex: SecurityException) {
            IcsExportResult.Failed(ex.message ?: "Permission denied writing .ics file.")
        } catch (ex: IllegalArgumentException) {
            IcsExportResult.Failed(ex.message ?: "Invalid destination .ics file URI.")
        } catch (ex: IllegalStateException) {
            IcsExportResult.Failed(ex.message ?: "Unable to write .ics file.")
        }
    }
}
