package org.aralozkaya.weardo.feature.complications

import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.aralozkaya.weardo.feature.di.WearDoWatchRuntime
import org.aralozkaya.weardo.shared.model.ComplicationOption
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TodoTask

abstract class BaseWearDoComplicationService(
    private val option: ComplicationOption,
    private val supportedTypes: Set<ComplicationType>,
    private val tapRequestCodeBase: Int,
) : SuspendingComplicationDataSourceService() {

    protected open suspend fun loadTasks(): List<TodoTask> {
        val container = WearDoWatchRuntime.resolve(applicationContext) ?: return emptyList()
        return withContext(container.ioDispatcher) {
            container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        }
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (request.complicationType !in supportedTypes) return null
        val tasks = loadTasks()
        val tapAction = WatchComplicationDataBuilder.buildTapAction(
            context = applicationContext,
            requestCode = tapRequestCodeBase + request.complicationInstanceId,
        )
        return WatchComplicationDataBuilder.buildForOption(
            context = applicationContext,
            option = option,
            complicationType = request.complicationType,
            tasks = tasks,
            supportedTypes = supportedTypes,
            tapAction = tapAction,
        )
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        if (type !in supportedTypes) return null
        return WatchComplicationDataBuilder.buildForOption(
            context = applicationContext,
            option = option,
            complicationType = type,
            tasks = WatchComplicationDataBuilder.previewTasks(),
            supportedTypes = supportedTypes,
            tapAction = null,
        )
    }
}

class OpenTasksComplicationService : BaseWearDoComplicationService(
    option = ComplicationOption.OPEN_COUNT,
    supportedTypes = SUPPORTED_TYPES,
    tapRequestCodeBase = 41_000,
) {
    companion object {
        val SUPPORTED_TYPES = setOf(
            ComplicationType.SHORT_TEXT,
            ComplicationType.RANGED_VALUE,
            ComplicationType.MONOCHROMATIC_IMAGE,
            ComplicationType.SMALL_IMAGE,
        )
    }
}

class NextDueComplicationService : BaseWearDoComplicationService(
    option = ComplicationOption.NEXT_DUE_TASK,
    supportedTypes = SUPPORTED_TYPES,
    tapRequestCodeBase = 42_000,
) {
    companion object {
        val SUPPORTED_TYPES = setOf(
            ComplicationType.SHORT_TEXT,
            ComplicationType.LONG_TEXT,
            ComplicationType.MONOCHROMATIC_IMAGE,
            ComplicationType.SMALL_IMAGE,
        )
    }
}

class CompletionProgressComplicationService : BaseWearDoComplicationService(
    option = ComplicationOption.COMPLETION_PROGRESS,
    supportedTypes = SUPPORTED_TYPES,
    tapRequestCodeBase = 43_000,
) {
    companion object {
        val SUPPORTED_TYPES = setOf(
            ComplicationType.RANGED_VALUE,
            ComplicationType.SHORT_TEXT,
            ComplicationType.LONG_TEXT,
        )
    }
}

class HighPriorityComplicationService : BaseWearDoComplicationService(
    option = ComplicationOption.HIGH_PRIORITY_COUNT,
    supportedTypes = SUPPORTED_TYPES,
    tapRequestCodeBase = 44_000,
) {
    companion object {
        val SUPPORTED_TYPES = setOf(
            ComplicationType.SHORT_TEXT,
            ComplicationType.LONG_TEXT,
            ComplicationType.RANGED_VALUE,
            ComplicationType.MONOCHROMATIC_IMAGE,
            ComplicationType.SMALL_IMAGE,
        )
    }
}
