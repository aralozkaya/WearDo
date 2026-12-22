package org.aralozkaya.weardo.feature.complications

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import org.aralozkaya.weardo.feature.alerts.WatchReminderNotificationPoster
import org.aralozkaya.weardo.shared.model.ComplicationOption
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.DisplayFormatters
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator
import java.time.Instant
import java.time.ZoneId

interface WatchComplicationUpdateRequester {
    fun requestUpdateAll()
}

class PlayServicesWatchComplicationUpdateRequester(
    context: Context,
) : WatchComplicationUpdateRequester {
    private val appContext = context.applicationContext

    override fun requestUpdateAll() {
        val serviceClasses = listOf(
            OpenTasksComplicationService::class.java,
            NextDueComplicationService::class.java,
            CompletionProgressComplicationService::class.java,
            HighPriorityComplicationService::class.java,
        )
        for (serviceClass in serviceClasses) {
            runCatching {
                ComplicationDataSourceUpdateRequester.create(
                    appContext,
                    ComponentName(appContext, serviceClass),
                ).requestUpdateAll()
            }
        }
    }
}

object WatchComplicationDataBuilder {

    fun buildTapAction(context: Context, requestCode: Int): PendingIntent {
        val intent = WatchReminderNotificationPoster.buildLaunchAppIntent(context)
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun buildForOption(
        context: Context,
        option: ComplicationOption,
        complicationType: ComplicationType,
        tasks: List<TodoTask>,
        supportedTypes: Set<ComplicationType>,
        tapAction: PendingIntent? = null,
        now: Instant = Instant.now(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): ComplicationData? {
        if (complicationType !in supportedTypes) return null

        val visibleTasks = tasks.filter { it.syncState != SyncState.PENDING_DELETE }
        val activeTasks = visibleTasks.filter { !PriorityStatusUtils.isDone(it.status) }
        val completedCount = visibleTasks.count { it.status == TaskStatus.COMPLETED }
        val totalCount = visibleTasks.size
        val openCount = activeTasks.size
        val overdueCount = activeTasks.count { DateTimeUtils.isOverdue(it, now) }
        val highPriorityTasks = activeTasks.filter { ReminderTriggerCalculator.isHighPriority(it) }
        val highCount = highPriorityTasks.size
        val nextTask = PriorityStatusUtils.sortTasks(activeTasks, TaskSortOrder.DUE_DATE).firstOrNull()

        return when (option) {
            ComplicationOption.OPEN_COUNT -> buildOpenCount(
                context = context,
                complicationType = complicationType,
                openCount = openCount,
                totalCount = totalCount,
                completedCount = completedCount,
                tapAction = tapAction,
            )
            ComplicationOption.NEXT_DUE_TASK -> buildNextDue(
                context = context,
                complicationType = complicationType,
                nextTask = nextTask,
                openCount = openCount,
                tapAction = tapAction,
                zoneId = zoneId,
            )
            ComplicationOption.COMPLETION_PROGRESS -> buildCompletionProgress(
                complicationType = complicationType,
                completedCount = completedCount,
                totalCount = totalCount,
                tapAction = tapAction,
            )
            ComplicationOption.HIGH_PRIORITY_COUNT -> buildHighPriority(
                context = context,
                complicationType = complicationType,
                highCount = highCount,
                overdueCount = overdueCount,
                openCount = openCount,
                tapAction = tapAction,
            )
        }
    }

    fun previewTasks(now: Instant = Instant.parse("2026-12-03T12:00:00Z")): List<TodoTask> = listOf(
        TodoTask(
            id = "preview-1",
            uid = "preview-1",
            collectionId = "local",
            summary = "Submit Report",
            priority = 1,
            due = now.plusSeconds(3600),
            status = TaskStatus.NEEDS_ACTION,
            updatedAt = now,
        ),
        TodoTask(
            id = "preview-2",
            uid = "preview-2",
            collectionId = "local",
            summary = "Call Dentist",
            priority = 5,
            due = now.plusSeconds(7200),
            status = TaskStatus.NEEDS_ACTION,
            updatedAt = now,
        ),
        TodoTask(
            id = "preview-3",
            uid = "preview-3",
            collectionId = "local",
            summary = "Morning Stretch",
            priority = 5,
            percentComplete = 100,
            status = TaskStatus.COMPLETED,
            completedAt = now,
            updatedAt = now,
        ),
    )

    private fun buildOpenCount(
        context: Context,
        complicationType: ComplicationType,
        openCount: Int,
        totalCount: Int,
        completedCount: Int,
        tapAction: PendingIntent?,
    ): ComplicationData? {
        val desc = plainText("$openCount open tasks, $completedCount completed")
        val monoImage = monochromaticIcon(context, android.R.drawable.ic_menu_agenda)
        val smallImg = smallIcon(context, android.R.drawable.ic_menu_agenda)

        return when (complicationType) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(
                text = plainText(openCount.toString()),
                contentDescription = desc,
            )
                .setTitle(plainText("Open"))
                .setMonochromaticImage(monoImage)
                .setTapAction(tapAction)
                .build()

            ComplicationType.RANGED_VALUE -> {
                val max = totalCount.coerceAtLeast(1).toFloat()
                val value = openCount.toFloat().coerceIn(0f, max)
                RangedValueComplicationData.Builder(
                    value = value,
                    min = 0f,
                    max = max,
                    contentDescription = desc,
                )
                    .setText(plainText(openCount.toString()))
                    .setTitle(plainText("Open"))
                    .setMonochromaticImage(monoImage)
                    .setTapAction(tapAction)
                    .build()
            }

            ComplicationType.MONOCHROMATIC_IMAGE -> MonochromaticImageComplicationData.Builder(
                monochromaticImage = monoImage,
                contentDescription = desc,
            )
                .setTapAction(tapAction)
                .build()

            ComplicationType.SMALL_IMAGE -> SmallImageComplicationData.Builder(
                smallImage = smallImg,
                contentDescription = desc,
            )
                .setTapAction(tapAction)
                .build()

            else -> null
        }
    }

    private fun buildNextDue(
        context: Context,
        complicationType: ComplicationType,
        nextTask: TodoTask?,
        openCount: Int,
        tapAction: PendingIntent?,
        zoneId: ZoneId,
    ): ComplicationData? {
        val summaryText = nextTask?.summary?.trim()?.takeIf { it.isNotEmpty() } ?: "All clear"
        val dueLabel = nextTask?.due?.let { DateTimeUtils.formatDisplayDateTime(it, zoneId) }
            ?: if (nextTask != null) "Open ($openCount)" else "WearDo"
        val shortSummary = DisplayFormatters.ellipsizeText(summaryText, 24)
        val longSummary = if (nextTask != null) {
            DisplayFormatters.ellipsizeText(summaryText, 64)
        } else {
            "No open tasks"
        }
        val desc = plainText(if (nextTask != null) "Next task: $summaryText" else "No open tasks")
        val monoImage = monochromaticIcon(context, android.R.drawable.ic_menu_my_calendar)
        val smallImg = smallIcon(context, android.R.drawable.ic_menu_my_calendar)

        return when (complicationType) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(
                text = plainText(shortSummary),
                contentDescription = desc,
            )
                .setTitle(plainText(if (nextTask?.due != null) dueLabel.takeLast(5) else "Next"))
                .setMonochromaticImage(monoImage)
                .setTapAction(tapAction)
                .build()

            ComplicationType.LONG_TEXT -> LongTextComplicationData.Builder(
                text = plainText(longSummary),
                contentDescription = desc,
            )
                .setTitle(plainText(dueLabel))
                .setMonochromaticImage(monoImage)
                .setTapAction(tapAction)
                .build()

            ComplicationType.MONOCHROMATIC_IMAGE -> MonochromaticImageComplicationData.Builder(
                monochromaticImage = monoImage,
                contentDescription = desc,
            )
                .setTapAction(tapAction)
                .build()

            ComplicationType.SMALL_IMAGE -> SmallImageComplicationData.Builder(
                smallImage = smallImg,
                contentDescription = desc,
            )
                .setTapAction(tapAction)
                .build()

            else -> null
        }
    }

    private fun buildCompletionProgress(
        complicationType: ComplicationType,
        completedCount: Int,
        totalCount: Int,
        tapAction: PendingIntent?,
    ): ComplicationData? {
        val percent = if (totalCount > 0) ((completedCount * 100) / totalCount).coerceIn(0, 100) else 0
        val max = totalCount.coerceAtLeast(1).toFloat()
        val value = completedCount.toFloat().coerceIn(0f, max)
        val desc = plainText("$completedCount of $totalCount tasks completed ($percent%)")

        return when (complicationType) {
            ComplicationType.RANGED_VALUE -> RangedValueComplicationData.Builder(
                value = value,
                min = 0f,
                max = max,
                contentDescription = desc,
            )
                .setText(plainText("$percent%"))
                .setTitle(plainText("$completedCount/$totalCount"))
                .setTapAction(tapAction)
                .build()

            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(
                text = plainText("$percent%"),
                contentDescription = desc,
            )
                .setTitle(plainText("Done"))
                .setTapAction(tapAction)
                .build()

            ComplicationType.LONG_TEXT -> LongTextComplicationData.Builder(
                text = plainText("$completedCount of $totalCount completed ($percent%)"),
                contentDescription = desc,
            )
                .setTitle(plainText("Progress"))
                .setTapAction(tapAction)
                .build()

            else -> null
        }
    }

    private fun buildHighPriority(
        context: Context,
        complicationType: ComplicationType,
        highCount: Int,
        overdueCount: Int,
        openCount: Int,
        tapAction: PendingIntent?,
    ): ComplicationData? {
        val desc = plainText("$highCount high-priority tasks, $overdueCount overdue")
        val monoImage = monochromaticIcon(context, android.R.drawable.ic_dialog_alert)
        val smallImg = smallIcon(context, android.R.drawable.ic_dialog_alert)

        return when (complicationType) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(
                text = plainText(highCount.toString()),
                contentDescription = desc,
            )
                .setTitle(plainText("Urgent"))
                .setMonochromaticImage(monoImage)
                .setTapAction(tapAction)
                .build()

            ComplicationType.LONG_TEXT -> LongTextComplicationData.Builder(
                text = plainText(
                    if (highCount == 0 && overdueCount == 0) {
                        "No urgent tasks"
                    } else {
                        "$highCount urgent ($overdueCount overdue)"
                    },
                ),
                contentDescription = desc,
            )
                .setTitle(plainText("High Priority"))
                .setMonochromaticImage(monoImage)
                .setTapAction(tapAction)
                .build()

            ComplicationType.RANGED_VALUE -> {
                val max = openCount.coerceAtLeast(1).toFloat()
                val value = highCount.toFloat().coerceIn(0f, max)
                RangedValueComplicationData.Builder(
                    value = value,
                    min = 0f,
                    max = max,
                    contentDescription = desc,
                )
                    .setText(plainText(highCount.toString()))
                    .setTitle(plainText("Urgent"))
                    .setMonochromaticImage(monoImage)
                    .setTapAction(tapAction)
                    .build()
            }

            ComplicationType.MONOCHROMATIC_IMAGE -> MonochromaticImageComplicationData.Builder(
                monochromaticImage = monoImage,
                contentDescription = desc,
            )
                .setTapAction(tapAction)
                .build()

            ComplicationType.SMALL_IMAGE -> SmallImageComplicationData.Builder(
                smallImage = smallImg,
                contentDescription = desc,
            )
                .setTapAction(tapAction)
                .build()

            else -> null
        }
    }

    private fun plainText(value: String): PlainComplicationText =
        PlainComplicationText.Builder(value).build()

    private fun monochromaticIcon(context: Context, resId: Int): MonochromaticImage =
        MonochromaticImage.Builder(Icon.createWithResource(context, resId)).build()

    private fun smallIcon(context: Context, resId: Int): SmallImage =
        SmallImage.Builder(Icon.createWithResource(context, resId), SmallImageType.ICON).build()
}
