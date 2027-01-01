package org.aralozkaya.weardo.feature.tiles

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.feature.alerts.WatchReminderNotificationPoster
import org.aralozkaya.weardo.feature.di.WearDoWatchContainer
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.DisplayFormatters
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TileLayoutOption
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.model.WidgetTaskFilter
import org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import java.time.Instant
import java.time.ZoneId

data class WatchTileSnapshot(
    val openTasks: List<TodoTask>,
    val totalTaskCount: Int,
    val openCount: Int,
    val completedCount: Int,
    val overdueCount: Int,
    val highPriorityCount: Int,
    val hasMoreTasks: Boolean,
    val filteredTasks: List<TodoTask> = openTasks,
    val widgetFilter: WidgetTaskFilter = WidgetTaskFilter.OPEN,
    val widgetSortOrder: TaskSortOrder = TaskSortOrder.DUE_DATE,
    val pageIndex: Int = 0,
    val useDynamicColor: Boolean = true,
)

object WatchTileDataLoader {
    const val MAX_TILE_TASKS = 50
    const val CLICK_COMPLETE_PREFIX = "complete:"
    const val CLICK_REOPEN_PREFIX = "reopen:"
    const val CLICK_CYCLE_FILTER_PREFIX = "cycle_filter:"
    const val CLICK_CYCLE_SORT_PREFIX = "cycle_sort:"
    const val CLICK_NEXT_PAGE_PREFIX = "next_page:"
    const val CLICK_PREV_PAGE_PREFIX = "prev_page:"
    const val CLICK_OPEN_APP = "open_app"
    const val CLICK_REFRESH = "refresh_tile"

    suspend fun handleClickableAction(
        container: WearDoWatchContainer,
        lastClickableId: String?,
        androidContext: android.content.Context,
    ) {
        val clickableId = lastClickableId?.trim().orEmpty()
        if (clickableId.isEmpty()) return

        if (clickableId.startsWith(CLICK_CYCLE_FILTER_PREFIX)) {
            val layoutName = clickableId.removePrefix(CLICK_CYCLE_FILTER_PREFIX).trim()
            val layout = runCatching { TileLayoutOption.valueOf(layoutName) }.getOrNull() ?: return
            container.settingsRepository.updateAppSettings { current ->
                val nextFilter = DisplayFormatters.nextWidgetFilter(current.widgetFilterFor(layout))
                current.withWidgetFilter(layout, nextFilter)
            }
            container.widgetRefresher.refreshAll()
            return
        }

        if (clickableId.startsWith(CLICK_CYCLE_SORT_PREFIX)) {
            val layoutName = clickableId.removePrefix(CLICK_CYCLE_SORT_PREFIX).trim()
            val layout = runCatching { TileLayoutOption.valueOf(layoutName) }.getOrNull() ?: return
            container.settingsRepository.updateAppSettings { current ->
                val nextSort = DisplayFormatters.nextWidgetSortOrder(current.widgetSortOrderFor(layout))
                current.withWidgetSortOrder(layout, nextSort)
            }
            container.widgetRefresher.refreshAll()
            return
        }

        if (clickableId.startsWith(CLICK_NEXT_PAGE_PREFIX) || clickableId.startsWith(CLICK_PREV_PAGE_PREFIX)) {
            val isPrev = clickableId.startsWith(CLICK_PREV_PAGE_PREFIX)
            val prefix = if (isPrev) CLICK_PREV_PAGE_PREFIX else CLICK_NEXT_PAGE_PREFIX
            val payload = clickableId.removePrefix(prefix).trim()
            val parts = payload.split(":")
            if (parts.size != 2) return
            val layout = runCatching { TileLayoutOption.valueOf(parts[0]) }.getOrNull() ?: return
            val totalPages = parts[1].toIntOrNull()?.coerceAtLeast(1) ?: return
            container.settingsRepository.updateAppSettings { current ->
                val clampedCurrent = current.widgetPageFor(layout).coerceIn(0, totalPages - 1)
                val delta = if (isPrev) -1 else 1
                val nextPage = (clampedCurrent + delta + totalPages) % totalPages
                current.withWidgetPage(layout, nextPage)
            }
            container.widgetRefresher.refreshAll()
            return
        }

        val isCompleteAction = clickableId.startsWith(CLICK_COMPLETE_PREFIX)
        val isReopenAction = clickableId.startsWith(CLICK_REOPEN_PREFIX)
        if (!isCompleteAction && !isReopenAction) return
        val prefix = if (isReopenAction) CLICK_REOPEN_PREFIX else CLICK_COMPLETE_PREFIX
        val taskId = clickableId.removePrefix(prefix).trim()
        if (taskId.isEmpty()) return

        val updated = if (isReopenAction) {
            container.taskRepository.reopenIfDone(taskId)
        } else {
            container.taskRepository.completeIfOpen(taskId)
        } ?: return
        if (PriorityStatusUtils.isDone(updated.status)) {
            container.reminderScheduler.cancelTaskReminders(updated.id)
            WatchReminderNotificationPoster.cancelNotificationForTask(androidContext, updated.id)
        } else {
            container.reminderScheduler.scheduleTaskReminders(updated)
        }
        container.widgetRefresher.refreshAll()

        val mode = container.settingsRepository.getSyncConfig().mode
        if (mode != SyncMode.LOCAL_ONLY) {
            container.receiverScope.launch(container.ioDispatcher) {
                val preSeq = container.syncStatusTracker.status.value.updateSeq
                val outcome = try {
                    container.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                if (outcome is SyncOutcome.Success || outcome is SyncOutcome.PartialConflict) {
                    if (container.syncStatusTracker.status.value.updateSeq == preSeq) {
                        container.widgetRefresher.refreshAll()
                    }
                } else if (outcome == null || (outcome is SyncOutcome.Failure && outcome.retryable)) {
                    runCatching { container.workScheduler.enqueueImmediateSync(SyncTrigger.LOCAL_MUTATION) }
                }
            }
        }
    }

    suspend fun loadSnapshot(
        container: WearDoWatchContainer,
        now: Instant = Instant.now(),
        layoutOption: TileLayoutOption = TileLayoutOption.FULL_PAGE_TASK_LIST,
    ): WatchTileSnapshot {
        val settings = container.settingsRepository.observeAppSettings().first()
        val widgetSort = settings.widgetSortOrderFor(layoutOption)
        val allTasks = container.taskRepository
            .observeTasks(TaskFilter(includeCompleted = true, sortOrder = widgetSort))
            .first()
        return buildSnapshot(
            allTasks = allTasks,
            sortOrder = widgetSort,
            now = now,
            widgetFilter = settings.widgetFilterFor(layoutOption),
            pageIndex = settings.widgetPageFor(layoutOption),
            useDynamicColor = settings.useDynamicColor,
        )
    }

    fun buildSnapshot(
        allTasks: List<TodoTask>,
        sortOrder: TaskSortOrder = TaskSortOrder.DUE_DATE,
        now: Instant = Instant.now(),
        widgetFilter: WidgetTaskFilter = WidgetTaskFilter.OPEN,
        pageIndex: Int = 0,
        zoneId: ZoneId = ZoneId.systemDefault(),
        useDynamicColor: Boolean = true,
    ): WatchTileSnapshot {
        val visibleTasks = allTasks.filter { it.syncState != SyncState.PENDING_DELETE }
        val sortedActive = PriorityStatusUtils.sortTasks(
            tasks = visibleTasks.filter { !PriorityStatusUtils.isDone(it.status) },
            sortOrder = sortOrder,
        )
        val filteredTasks = when (widgetFilter) {
            WidgetTaskFilter.OPEN -> sortedActive
            WidgetTaskFilter.ALL -> PriorityStatusUtils.sortTasks(
                tasks = visibleTasks,
                sortOrder = sortOrder,
            )
            WidgetTaskFilter.DUE_TODAY -> sortedActive.filter {
                DateTimeUtils.isDueToday(it, now, zoneId)
            }
            WidgetTaskFilter.HIGH_PRIORITY -> sortedActive.filter {
                ReminderTriggerCalculator.isHighPriority(it)
            }
        }
        val boundedOpenTasks = sortedActive.take(MAX_TILE_TASKS)
        val completedCount = visibleTasks.count { it.status == TaskStatus.COMPLETED }
        val overdueCount = sortedActive.count { DateTimeUtils.isOverdue(it, now) }
        val highPriorityCount = sortedActive.count { ReminderTriggerCalculator.isHighPriority(it) }
        return WatchTileSnapshot(
            openTasks = boundedOpenTasks,
            totalTaskCount = visibleTasks.size,
            openCount = sortedActive.size,
            completedCount = completedCount,
            overdueCount = overdueCount,
            highPriorityCount = highPriorityCount,
            hasMoreTasks = visibleTasks.size > MAX_TILE_TASKS || sortedActive.size > 3,
            filteredTasks = filteredTasks,
            widgetFilter = widgetFilter,
            widgetSortOrder = sortOrder,
            pageIndex = pageIndex.coerceAtLeast(0),
            useDynamicColor = useDynamicColor,
        )
    }
}
