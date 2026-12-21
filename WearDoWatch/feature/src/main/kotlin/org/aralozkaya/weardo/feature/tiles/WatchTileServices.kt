package org.aralozkaya.weardo.feature.tiles

import android.content.ComponentName
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.material3.ButtonDefaults
import androidx.wear.protolayout.material3.CardDefaults
import androidx.wear.protolayout.material3.DataCardStyle
import androidx.wear.protolayout.material3.MaterialScope
import androidx.wear.protolayout.material3.PrimaryLayoutMargins
import androidx.wear.protolayout.material3.TitleCardStyle
import androidx.wear.protolayout.material3.Typography
import androidx.wear.protolayout.material3.buttonGroup
import androidx.wear.protolayout.material3.materialScopeWithResources
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textButton
import androidx.wear.protolayout.material3.textDataCard
import androidx.wear.protolayout.material3.titleCard
import androidx.wear.protolayout.modifiers.LayoutModifier
import androidx.wear.protolayout.modifiers.clickable
import androidx.wear.protolayout.modifiers.contentDescription
import androidx.wear.protolayout.modifiers.loadAction
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.Material3TileService
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import kotlinx.coroutines.withContext
import org.aralozkaya.weardo.feature.alerts.WatchReminderAlarmReceiver
import org.aralozkaya.weardo.feature.di.WearDoWatchRuntime
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.DisplayFormatters
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.TileLayoutOption
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.model.WidgetTaskFilter
import org.aralozkaya.weardo.shared.sync.ReminderTriggerCalculator
import java.time.Instant

abstract class BaseWearDoTileService(
    private val layoutOption: TileLayoutOption,
) : Material3TileService(
    allowDynamicTheme = true,
    defaultColorScheme = expressiveWatchTileColorScheme(),
) {

    private companion object {
        val TILE_SAFE_MARGINS = PrimaryLayoutMargins.customizedPrimaryLayoutMargin(
            start = 0.08f,
            end = 0.08f,
            bottom = 0.09f,
        )
        val TILE_PAGING_MARGINS = PrimaryLayoutMargins.customizedPrimaryLayoutMargin(
            start = 0.08f,
            end = 0.08f,
            bottom = 0.125f,
        )
        val TILE_SIMPLE_LIST_MARGINS = PrimaryLayoutMargins.customizedPrimaryLayoutMargin(
            start = 0.10f,
            end = 0.10f,
            bottom = 0.08f,
        )
    }

    override suspend fun MaterialScope.tileResponse(
        requestParams: RequestBuilders.TileRequest,
    ): TileBuilders.Tile {
        val container = WearDoWatchRuntime.resolve(applicationContext)
        val snapshot = if (container != null) {
            withContext(container.ioDispatcher) {
                WatchTileDataLoader.handleClickableAction(
                    container = container,
                    lastClickableId = requestParams.currentState.lastClickableId,
                    androidContext = applicationContext,
                )
                WatchTileDataLoader.loadSnapshot(
                    container = container,
                    layoutOption = layoutOption,
                )
            }
        } else {
            WatchTileDataLoader.buildSnapshot(emptyList())
        }

        val launchComponent = ComponentName(
            applicationContext.packageName,
            "org.aralozkaya.weardo.MainActivity",
        )
        val layout = if (snapshot.useDynamicColor) {
            buildLayoutForOption(snapshot, launchComponent)
        } else {
            materialScopeWithResources(
                context = applicationContext,
                protoLayoutScope = requestParams.scope,
                deviceConfiguration = requestParams.deviceConfiguration,
                allowDynamicTheme = false,
                defaultColorScheme = expressiveWatchTileColorScheme(),
            ) {
                buildLayoutForOption(snapshot, launchComponent)
            }
        }

        return TileBuilders.Tile.Builder()
            .setResourcesVersion("")
            .setFreshnessIntervalMillis(15 * 60 * 1000L)
            .setTileTimeline(
                TimelineBuilders.Timeline.fromLayoutElement(layout),
            )
            .build()
    }

    private fun MaterialScope.buildLayoutForOption(
        snapshot: WatchTileSnapshot,
        launchComponent: ComponentName,
    ): LayoutElementBuilders.LayoutElement = when (layoutOption) {
        TileLayoutOption.COMPACT_SUMMARY -> buildCompactSummaryLayout(snapshot, launchComponent)
        TileLayoutOption.SPLIT_NEXT_TASKS -> buildSplitNextTasksLayout(snapshot, launchComponent)
        TileLayoutOption.FULL_PAGE_TASK_LIST -> buildFullPageTaskListLayout(snapshot, launchComponent)
        TileLayoutOption.SIMPLE_TASK_LIST -> buildSimpleTaskListLayout(snapshot, launchComponent)
    }

    private fun MaterialScope.openAppClickable(
        launchComponent: ComponentName,
        id: String = WatchTileDataLoader.CLICK_OPEN_APP,
    ) = clickable(
        action = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(launchComponent.packageName)
                    .setClassName(launchComponent.className)
                    .build(),
            )
            .build(),
        id = id,
    )

    private fun MaterialScope.openTaskClickable(
        launchComponent: ComponentName,
        taskId: String,
    ) = clickable(
        action = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(launchComponent.packageName)
                    .setClassName(launchComponent.className)
                    .addKeyToExtraMapping(
                        WatchReminderAlarmReceiver.EXTRA_TASK_ID,
                        ActionBuilders.AndroidStringExtra.Builder().setValue(taskId).build(),
                    )
                    .build(),
            )
            .build(),
        id = "open_task:$taskId",
    )

    private fun MaterialScope.openWidgetConfigClickable(packageName: String) = clickable(
        action = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(packageName)
                    .setClassName(WatchTileActions.WIDGET_CONFIG_ACTIVITY_CLASS)
                    .addKeyToExtraMapping(
                        WatchTileActions.EXTRA_TILE_LAYOUT,
                        ActionBuilders.AndroidStringExtra.Builder().setValue(layoutOption.name).build(),
                    )
                    .build(),
            )
            .build(),
        id = WatchTileActions.CLICK_OPEN_WIDGET_CONFIG,
    )

    private fun MaterialScope.createTaskClickable(launchComponent: ComponentName) = clickable(
        action = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(launchComponent.packageName)
                    .setClassName(launchComponent.className)
                    .addKeyToExtraMapping(
                        WatchTileActions.EXTRA_CREATE_TASK,
                        ActionBuilders.AndroidStringExtra.Builder().setValue("true").build(),
                    )
                    .build(),
            )
            .build(),
        id = WatchTileActions.CLICK_CREATE_TASK,
    )

    private fun MaterialScope.completeTaskClickable(taskId: String) = clickable(
        action = loadAction(),
        id = "${WatchTileDataLoader.CLICK_COMPLETE_PREFIX}$taskId",
    )

    private fun MaterialScope.cycleFilterClickable() = clickable(
        action = loadAction(),
        id = "${WatchTileDataLoader.CLICK_CYCLE_FILTER_PREFIX}${layoutOption.name}",
    )

    private fun MaterialScope.cycleSortClickable() = clickable(
        action = loadAction(),
        id = "${WatchTileDataLoader.CLICK_CYCLE_SORT_PREFIX}${layoutOption.name}",
    )

    private fun MaterialScope.nextPageClickable(totalPages: Int) = clickable(
        action = loadAction(),
        id = "${WatchTileDataLoader.CLICK_NEXT_PAGE_PREFIX}${layoutOption.name}:$totalPages",
    )

    private fun MaterialScope.prevPageClickable(totalPages: Int) = clickable(
        action = loadAction(),
        id = "${WatchTileDataLoader.CLICK_PREV_PAGE_PREFIX}${layoutOption.name}:$totalPages",
    )

    private data class PageSlice(
        val tasks: List<TodoTask>,
        val safePage: Int,
        val totalPages: Int,
    )

    private fun slicePage(snapshot: WatchTileSnapshot, pageSize: Int): PageSlice {
        val all = snapshot.filteredTasks
        val totalPages = if (all.isEmpty()) 1 else (all.size + pageSize - 1) / pageSize
        val safePage = snapshot.pageIndex.coerceIn(0, totalPages - 1)
        val tasks = all.drop(safePage * pageSize).take(pageSize)
        return PageSlice(tasks = tasks, safePage = safePage, totalPages = totalPages)
    }

    private fun MaterialScope.buildCompactSummaryLayout(
        snapshot: WatchTileSnapshot,
        launchComponent: ComponentName,
    ): LayoutElementBuilders.LayoutElement {
        val slice = slicePage(snapshot, pageSize = 1)
        val topTask = slice.tasks.firstOrNull()
        val isSmallDisplay = deviceConfiguration.screenWidthDp < 210f
        return primaryLayout(
            margins = if (slice.totalPages > 1) TILE_PAGING_MARGINS else TILE_SAFE_MARGINS,
            titleSlot = if (isSmallDisplay && slice.totalPages > 1) {
                null
            } else {
                {
                    text(
                        text = "WearDo".layoutString,
                        typography = Typography.TITLE_SMALL,
                        color = colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
            },
            mainSlot = {
                val taskContent = if (topTask == null) {
                    val emptyTitle = if (snapshot.widgetFilter == WidgetTaskFilter.OPEN) {
                        "All caught up"
                    } else {
                        "No ${DisplayFormatters.formatWidgetFilterLabel(snapshot.widgetFilter).lowercase()} tasks"
                    }
                    titleCard(
                        onClick = openAppClickable(launchComponent),
                        title = {
                            text(
                                text = emptyTitle.layoutString,
                                typography = Typography.TITLE_SMALL,
                                color = colorScheme.onSurface,
                                maxLines = 1,
                            )
                        },
                        content = {
                            text(
                                text = "Tap below to open".layoutString,
                                typography = Typography.BODY_SMALL,
                                color = colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        },
                        height = expand(),
                        style = if (isSmallDisplay) {
                            TitleCardStyle.smallTitleCardStyle()
                        } else {
                            TitleCardStyle.defaultTitleCardStyle()
                        },
                        colors = with(CardDefaults) { filledTonalCardColors() },
                    )
                } else {
                    val subtitle = formatCompactSubtitle(snapshot, topTask)
                    textDataCard(
                        onClick = completeTaskClickable(topTask.id),
                        title = {
                            text(
                                text = DisplayFormatters.ellipsizeText(
                                    formatTaskSummary(topTask),
                                    if (isSmallDisplay) 18 else 26,
                                ).layoutString,
                                typography = Typography.TITLE_SMALL,
                                color = colorScheme.onSurface,
                                maxLines = 1,
                            )
                        },
                        content = {
                            text(
                                text = subtitle.layoutString,
                                typography = Typography.BODY_SMALL,
                                color = colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        },
                        modifier = LayoutModifier.contentDescription("Toggle ${topTask.summary}, $subtitle"),
                        width = expand(),
                        height = expand(),
                        style = DataCardStyle.smallCompactDataCardStyle(),
                        colors = with(CardDefaults) { filledTonalCardColors() },
                    )
                }
                mainSlotWithControls(
                    taskContent = taskContent,
                    snapshot = snapshot,
                    slice = slice,
                    launchComponent = launchComponent,
                )
            },
        )
    }

    private fun MaterialScope.buildSplitNextTasksLayout(
        snapshot: WatchTileSnapshot,
        launchComponent: ComponentName,
    ): LayoutElementBuilders.LayoutElement {
        val slice = slicePage(snapshot, pageSize = 2)
        val visibleTasks = slice.tasks
        val isSmallDisplay = deviceConfiguration.screenWidthDp < 210f
        val headerLabel = when (snapshot.widgetFilter) {
            WidgetTaskFilter.OPEN -> "${snapshot.openCount} Open · ${snapshot.completedCount} Done"
            WidgetTaskFilter.ALL -> "${snapshot.filteredTasks.size} All Tasks"
            WidgetTaskFilter.DUE_TODAY -> "${snapshot.filteredTasks.size} Due Today"
            WidgetTaskFilter.HIGH_PRIORITY -> "${snapshot.filteredTasks.size} High Priority"
        }
        return primaryLayout(
            margins = if (slice.totalPages > 1) TILE_PAGING_MARGINS else TILE_SAFE_MARGINS,
            titleSlot = {
                text(
                    text = headerLabel.layoutString,
                    typography = Typography.TITLE_SMALL,
                    color = colorScheme.onSurface,
                    maxLines = 1,
                )
            },
            mainSlot = {
                val taskContent = if (visibleTasks.isEmpty()) {
                    val emptyTitle = if (snapshot.widgetFilter == WidgetTaskFilter.OPEN) {
                        "No open tasks"
                    } else {
                        "No ${DisplayFormatters.formatWidgetFilterLabel(snapshot.widgetFilter).lowercase()} tasks"
                    }
                    titleCard(
                        onClick = openAppClickable(launchComponent),
                        title = {
                            text(
                                text = emptyTitle.layoutString,
                                typography = Typography.TITLE_SMALL,
                                color = colorScheme.onSurface,
                                maxLines = 1,
                            )
                        },
                        content = {
                            text(
                                text = "${snapshot.completedCount} completed".layoutString,
                                typography = Typography.BODY_SMALL,
                                color = colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        },
                        height = expand(),
                        style = if (isSmallDisplay) {
                            TitleCardStyle.smallTitleCardStyle()
                        } else {
                            TitleCardStyle.defaultTitleCardStyle()
                        },
                    )
                } else {
                    buttonGroup(
                        width = expand(),
                        height = expand(),
                    ) {
                        visibleTasks.forEach { task ->
                            buttonGroupItem {
                                textButton(
                                    onClick = completeTaskClickable(task.id),
                                    labelContent = {
                                        text(
                                            text = DisplayFormatters.ellipsizeText(
                                                formatTaskSummary(task),
                                                if (isSmallDisplay) 12 else 18,
                                            ).layoutString,
                                            typography = Typography.LABEL_MEDIUM,
                                            maxLines = 2,
                                        )
                                    },
                                    width = expand(),
                                    height = expand(),
                                    colors = if (ReminderTriggerCalculator.isHighPriority(task) && !PriorityStatusUtils.isDone(task.status)) {
                                        with(ButtonDefaults) { filledVariantButtonColors() }
                                    } else {
                                        with(ButtonDefaults) { filledTonalButtonColors() }
                                    },
                                )
                            }
                        }
                    }
                }
                mainSlotWithControls(
                    taskContent = taskContent,
                    snapshot = snapshot,
                    slice = slice,
                    launchComponent = launchComponent,
                )
            },
        )
    }

    private fun MaterialScope.buildFullPageTaskListLayout(
        snapshot: WatchTileSnapshot,
        launchComponent: ComponentName,
    ): LayoutElementBuilders.LayoutElement {
        val isSmallDisplay = deviceConfiguration.screenWidthDp < 210f
        val maxDisplayed = if (isSmallDisplay) 2 else 3
        val slice = slicePage(snapshot, pageSize = maxDisplayed)
        val visibleTasks = slice.tasks
        val headerLabel = when (snapshot.widgetFilter) {
            WidgetTaskFilter.OPEN -> if (snapshot.openCount == 0) {
                "WearDo Tasks"
            } else if (snapshot.overdueCount > 0) {
                "${snapshot.openCount} Open · ${snapshot.overdueCount} Late"
            } else {
                "${snapshot.openCount} Open Tasks"
            }
            WidgetTaskFilter.ALL -> "${snapshot.filteredTasks.size} All Tasks"
            WidgetTaskFilter.DUE_TODAY -> "${snapshot.filteredTasks.size} Due Today"
            WidgetTaskFilter.HIGH_PRIORITY -> "${snapshot.filteredTasks.size} High Priority"
        }

        return primaryLayout(
            margins = if (slice.totalPages > 1) TILE_PAGING_MARGINS else TILE_SAFE_MARGINS,
            titleSlot = {
                text(
                    text = headerLabel.layoutString,
                    typography = Typography.TITLE_SMALL,
                    color = colorScheme.onSurface,
                    maxLines = 1,
                )
            },
            mainSlot = {
                val taskContent = if (visibleTasks.isEmpty()) {
                    val emptyTitle = if (snapshot.widgetFilter == WidgetTaskFilter.OPEN) {
                        "All tasks complete"
                    } else {
                        "No ${DisplayFormatters.formatWidgetFilterLabel(snapshot.widgetFilter).lowercase()} tasks"
                    }
                    titleCard(
                        onClick = openAppClickable(launchComponent),
                        title = {
                            text(
                                text = emptyTitle.layoutString,
                                typography = Typography.TITLE_SMALL,
                                color = colorScheme.onSurface,
                                maxLines = 1,
                            )
                        },
                        content = {
                            text(
                                text = "Tap below to open or filter".layoutString,
                                typography = Typography.BODY_SMALL,
                                color = colorScheme.onSurfaceVariant,
                                maxLines = if (isSmallDisplay) 1 else 2,
                            )
                        },
                        height = expand(),
                        style = if (isSmallDisplay) {
                            TitleCardStyle.smallTitleCardStyle()
                        } else {
                            TitleCardStyle.defaultTitleCardStyle()
                        },
                    )
                } else if (!isSmallDisplay && visibleTasks.size == 1 && slice.totalPages == 1) {
                    val topTask = visibleTasks.first()
                    textDataCard(
                        onClick = completeTaskClickable(topTask.id),
                        title = {
                            text(
                                text = DisplayFormatters.ellipsizeText(formatTaskSummary(topTask), 24).layoutString,
                                typography = Typography.LABEL_LARGE,
                                color = colorScheme.onSurface,
                                maxLines = 1,
                            )
                        },
                        content = {
                            text(
                                text = formatTaskMeta(topTask).layoutString,
                                typography = Typography.BODY_SMALL,
                                color = if (DateTimeUtils.isOverdue(topTask)) {
                                    colorScheme.error
                                } else {
                                    colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                            )
                        },
                        width = expand(),
                        height = expand(),
                        style = DataCardStyle.smallCompactDataCardStyle(),
                        colors = with(CardDefaults) { filledTonalCardColors() },
                    )
                } else {
                    val maxChars = when {
                        isSmallDisplay && visibleTasks.size == 1 -> 18
                        isSmallDisplay -> 12
                        visibleTasks.size == 1 -> 24
                        visibleTasks.size == 2 -> 18
                        else -> 14
                    }
                    val labelTypography = if (!isSmallDisplay && visibleTasks.size == 3) {
                        Typography.LABEL_SMALL
                    } else {
                        Typography.LABEL_MEDIUM
                    }
                    buttonGroup(
                        width = expand(),
                        height = expand(),
                    ) {
                        visibleTasks.forEach { task ->
                            buttonGroupItem {
                                textButton(
                                    onClick = completeTaskClickable(task.id),
                                    labelContent = {
                                        text(
                                            text = DisplayFormatters.ellipsizeText(
                                                formatTaskSummary(task),
                                                maxChars,
                                            ).layoutString,
                                            typography = labelTypography,
                                            maxLines = 2,
                                        )
                                    },
                                    width = expand(),
                                    height = expand(),
                                    colors = if (ReminderTriggerCalculator.isHighPriority(task) && !PriorityStatusUtils.isDone(task.status)) {
                                        with(ButtonDefaults) { filledVariantButtonColors() }
                                    } else {
                                        with(ButtonDefaults) { filledTonalButtonColors() }
                                    },
                                )
                            }
                        }
                    }
                }
                mainSlotWithControls(
                    taskContent = taskContent,
                    snapshot = snapshot,
                    slice = slice,
                    launchComponent = launchComponent,
                )
            },
        )
    }

    private fun MaterialScope.buildSimpleTaskListLayout(
        snapshot: WatchTileSnapshot,
        launchComponent: ComponentName,
    ): LayoutElementBuilders.LayoutElement {
        val isSmallDisplay = deviceConfiguration.screenWidthDp < 210f
        val maxRows = if (isSmallDisplay) 3 else 4
        val visibleTasks = snapshot.filteredTasks.take(maxRows)
        val overflowCount = (snapshot.filteredTasks.size - visibleTasks.size).coerceAtLeast(0)
        val filterLabel = DisplayFormatters.formatWidgetFilterLabel(snapshot.widgetFilter)
        val topBarHeight = if (isSmallDisplay) 26f else 28f
        val bottomBarHeight = 28f
        val rowHeight = if (isSmallDisplay) 26f else 28f
        val topSideInsetDp = deviceConfiguration.screenWidthDp * (if (isSmallDisplay) 0.08f else 0.06f)
        val bottomSideInsetDp = deviceConfiguration.screenWidthDp * 0.12f

        return primaryLayout(
            margins = TILE_SIMPLE_LIST_MARGINS,
            titleSlot = null,
            mainSlot = {
                val topBar = LayoutElementBuilders.Box.Builder()
                    .setWidth(expand())
                    .setHeight(dp(topBarHeight))
                    .setModifiers(
                        ModifiersBuilders.Modifiers.Builder()
                            .setPadding(
                                ModifiersBuilders.Padding.Builder()
                                    .setStart(dp(topSideInsetDp))
                                    .setEnd(dp(topSideInsetDp))
                                    .build(),
                            )
                            .build(),
                    )
                    .addContent(
                        LayoutElementBuilders.Row.Builder()
                            .setWidth(expand())
                            .setHeight(dp(topBarHeight))
                            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                            .addContent(
                                simpleListPill(
                                    label = if (isSmallDisplay) "Filter" else "Sort & Filter",
                                    onClick = openWidgetConfigClickable(launchComponent.packageName),
                                    contentDesc = "Sort and filter tasks",
                                    backgroundColor = colorScheme.secondaryContainer.prop,
                                    textColor = colorScheme.onSecondaryContainer,
                                    heightDp = topBarHeight,
                                ),
                            )
                            .addContent(LayoutElementBuilders.Spacer.Builder().setWidth(dp(4f)).build())
                            .addContent(
                                simpleListPill(
                                    label = "+",
                                    onClick = createTaskClickable(launchComponent),
                                    contentDesc = "Add task",
                                    backgroundColor = colorScheme.primary.prop,
                                    textColor = colorScheme.onPrimary,
                                    heightDp = topBarHeight,
                                    width = dp(if (isSmallDisplay) 34f else 38f),
                                ),
                            )
                            .build(),
                    )
                    .build()

                val listBody = LayoutElementBuilders.Column.Builder()
                    .setWidth(expand())
                    .setHeight(expand())
                    .setHorizontalAlignment(
                        if (visibleTasks.isEmpty()) {
                            LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER
                        } else {
                            LayoutElementBuilders.HORIZONTAL_ALIGN_START
                        },
                    )
                    .apply {
                        if (visibleTasks.isEmpty()) {
                            val emptyTitle = if (snapshot.widgetFilter == WidgetTaskFilter.OPEN) {
                                "All caught up"
                            } else {
                                "No ${filterLabel.lowercase()} tasks"
                            }
                            addContent(LayoutElementBuilders.Spacer.Builder().setHeight(expand()).build())
                            addContent(
                                text(
                                    text = emptyTitle.layoutString,
                                    typography = Typography.TITLE_SMALL,
                                    color = colorScheme.onSurface,
                                    maxLines = 1,
                                ),
                            )
                            addContent(
                                text(
                                    text = "Tap + to add a task".layoutString,
                                    typography = Typography.BODY_SMALL,
                                    color = colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                ),
                            )
                            addContent(LayoutElementBuilders.Spacer.Builder().setHeight(expand()).build())
                        } else {
                            addContent(LayoutElementBuilders.Spacer.Builder().setHeight(expand()).build())
                            visibleTasks.forEachIndexed { index, task ->
                                val isDone = PriorityStatusUtils.isDone(task.status)
                                val isHigh = ReminderTriggerCalculator.isHighPriority(task) && !isDone
                                val circleColor = if (isHigh) colorScheme.error.prop else colorScheme.primary.prop
                                val maxSummaryChars = when {
                                    isSmallDisplay -> 16
                                    isHigh || task.priority in 1..3 -> 16
                                    else -> 20
                                }
                                val circleIndicator = LayoutElementBuilders.Box.Builder()
                                    .setWidth(dp(18f))
                                    .setHeight(dp(18f))
                                    .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                                    .setModifiers(
                                        ModifiersBuilders.Modifiers.Builder()
                                            .setBackground(
                                                ModifiersBuilders.Background.Builder()
                                                    .apply {
                                                        if (isDone) {
                                                            setColor(colorScheme.primary.prop)
                                                        }
                                                    }
                                                    .setCorner(
                                                        ModifiersBuilders.Corner.Builder()
                                                            .setRadius(dp(9f))
                                                            .build(),
                                                    )
                                                    .build(),
                                            )
                                            .apply {
                                                if (!isDone) {
                                                    setBorder(
                                                        ModifiersBuilders.Border.Builder()
                                                            .setWidth(dp(1.8f))
                                                            .setColor(circleColor)
                                                            .build(),
                                                    )
                                                }
                                            }
                                            .build(),
                                    )
                                    .apply {
                                        if (isDone) {
                                            addContent(
                                                text(
                                                    text = "✓".layoutString,
                                                    typography = Typography.LABEL_SMALL,
                                                    color = colorScheme.onPrimary,
                                                    maxLines = 1,
                                                ),
                                            )
                                        }
                                    }
                                    .build()

                                val toggleTarget = LayoutElementBuilders.Box.Builder()
                                    .setWidth(dp(28f))
                                    .setHeight(dp(rowHeight))
                                    .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                                    .setModifiers(
                                        ModifiersBuilders.Modifiers.Builder()
                                            .setClickable(completeTaskClickable(task.id))
                                            .setSemantics(
                                                ModifiersBuilders.Semantics.Builder()
                                                    .setContentDescription(
                                                        if (isDone) "Reopen ${task.summary}" else "Complete ${task.summary}",
                                                    )
                                                    .build(),
                                            )
                                            .build(),
                                    )
                                    .addContent(circleIndicator)
                                    .build()

                                val titleTarget = LayoutElementBuilders.Box.Builder()
                                    .setWidth(expand())
                                    .setHeight(dp(rowHeight))
                                    .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_START)
                                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                                    .setModifiers(
                                        ModifiersBuilders.Modifiers.Builder()
                                            .setClickable(openTaskClickable(launchComponent, task.id))
                                            .setSemantics(
                                                ModifiersBuilders.Semantics.Builder()
                                                    .setContentDescription("Open ${task.summary}")
                                                    .build(),
                                            )
                                            .build(),
                                    )
                                    .addContent(
                                        text(
                                            text = DisplayFormatters.ellipsizeText(
                                                task.summary,
                                                maxSummaryChars,
                                            ).layoutString,
                                            typography = Typography.BODY_MEDIUM,
                                            color = if (isDone) colorScheme.onSurfaceVariant else colorScheme.onSurface,
                                            maxLines = 1,
                                        ),
                                    )
                                    .build()

                                val row = LayoutElementBuilders.Row.Builder()
                                    .setWidth(expand())
                                    .setHeight(dp(rowHeight))
                                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                                    .addContent(toggleTarget)
                                    .addContent(LayoutElementBuilders.Spacer.Builder().setWidth(dp(6f)).build())
                                    .addContent(titleTarget)
                                    .apply {
                                        if (!isSmallDisplay && !isDone && task.priority in 1..3) {
                                            addContent(LayoutElementBuilders.Spacer.Builder().setWidth(dp(4f)).build())
                                            addContent(
                                                text(
                                                    text = "P${task.priority}".layoutString,
                                                    typography = Typography.LABEL_SMALL,
                                                    color = if (isHigh) colorScheme.error else colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                ),
                                            )
                                        }
                                    }
                                    .build()

                                addContent(row)
                                if (index < visibleTasks.lastIndex) {
                                    addContent(
                                        LayoutElementBuilders.Box.Builder()
                                            .setWidth(expand())
                                            .setHeight(dp(1f))
                                            .setModifiers(
                                                ModifiersBuilders.Modifiers.Builder()
                                                    .setPadding(
                                                        ModifiersBuilders.Padding.Builder()
                                                            .setStart(dp(34f))
                                                            .build(),
                                                    )
                                                    .setBackground(
                                                        ModifiersBuilders.Background.Builder()
                                                            .setColor(colorScheme.outlineVariant.prop)
                                                            .build(),
                                                    )
                                                    .build(),
                                            )
                                            .build(),
                                    )
                                }
                            }
                            addContent(LayoutElementBuilders.Spacer.Builder().setHeight(expand()).build())
                        }
                    }
                    .build()

                val bottomBar = if (visibleTasks.isEmpty()) {
                    null
                } else {
                    val bottomLabel = if (overflowCount > 0) "+$overflowCount more" else "Open"
                    LayoutElementBuilders.Box.Builder()
                        .setWidth(expand())
                        .setHeight(dp(bottomBarHeight))
                        .setModifiers(
                            ModifiersBuilders.Modifiers.Builder()
                                .setPadding(
                                    ModifiersBuilders.Padding.Builder()
                                        .setStart(dp(bottomSideInsetDp))
                                        .setEnd(dp(bottomSideInsetDp))
                                        .build(),
                                )
                                .build(),
                        )
                        .addContent(
                            simpleListPill(
                                label = bottomLabel,
                                onClick = openAppClickable(launchComponent),
                                contentDesc = if (overflowCount > 0) "$overflowCount more tasks. Tap to open WearDo." else bottomLabel,
                                backgroundColor = colorScheme.primary.prop,
                                textColor = colorScheme.onPrimary,
                                heightDp = bottomBarHeight,
                            ),
                        )
                        .build()
                }

                LayoutElementBuilders.Column.Builder()
                    .setWidth(expand())
                    .setHeight(expand())
                    .addContent(topBar)
                    .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(2f)).build())
                    .addContent(listBody)
                    .apply {
                        if (bottomBar != null) {
                            addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(2f)).build())
                            addContent(bottomBar)
                        }
                    }
                    .build()
            },
        )
    }

    private fun MaterialScope.simpleListPill(
        label: String,
        onClick: ModifiersBuilders.Clickable,
        contentDesc: String,
        backgroundColor: ColorBuilders.ColorProp,
        textColor: androidx.wear.protolayout.types.LayoutColor,
        heightDp: Float,
        width: androidx.wear.protolayout.DimensionBuilders.ContainerDimension = expand(),
    ): LayoutElementBuilders.LayoutElement = LayoutElementBuilders.Box.Builder()
        .setWidth(width)
        .setHeight(dp(heightDp))
        .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
        .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
        .setModifiers(
            ModifiersBuilders.Modifiers.Builder()
                .setClickable(onClick)
                .setSemantics(
                    ModifiersBuilders.Semantics.Builder()
                        .setContentDescription(contentDesc)
                        .build(),
                )
                .setBackground(
                    ModifiersBuilders.Background.Builder()
                        .setColor(backgroundColor)
                        .setCorner(
                            ModifiersBuilders.Corner.Builder()
                                .setRadius(dp(heightDp / 2f))
                                .build(),
                        )
                        .build(),
                )
                .build(),
        )
        .addContent(
            text(
                text = label.layoutString,
                typography = Typography.LABEL_SMALL,
                color = textColor,
                maxLines = 1,
            ),
        )
        .build()

    private fun MaterialScope.mainSlotWithControls(
        taskContent: LayoutElementBuilders.LayoutElement,
        snapshot: WatchTileSnapshot,
        slice: PageSlice,
        launchComponent: ComponentName,
    ): LayoutElementBuilders.LayoutElement {
        val spacerHeightDp = if (slice.totalPages > 1 && deviceConfiguration.screenWidthDp < 210f) 2f else 4f
        return LayoutElementBuilders.Column.Builder()
            .setWidth(expand())
            .setHeight(expand())
            .addContent(taskContent)
            .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(spacerHeightDp)).build())
            .addContent(bottomControlsBar(snapshot, slice, launchComponent))
            .build()
    }

    private fun MaterialScope.bottomControlsBar(
        snapshot: WatchTileSnapshot,
        slice: PageSlice,
        launchComponent: ComponentName,
    ): LayoutElementBuilders.LayoutElement {
        val filterLabel = DisplayFormatters.formatWidgetFilterLabel(snapshot.widgetFilter)
        val hasPaging = slice.totalPages > 1
        val rightLabel = if (hasPaging) {
            "${slice.safePage + 1}/${slice.totalPages} ›"
        } else {
            "Open"
        }
        val rightClickable = if (hasPaging) {
            nextPageClickable(slice.totalPages)
        } else {
            openAppClickable(launchComponent)
        }
        val isSmallDisplay = deviceConfiguration.screenWidthDp < 210f
        val sideInsetDp = if (hasPaging) {
            deviceConfiguration.screenWidthDp * (if (isSmallDisplay) 0.017f else 0.030f)
        } else {
            deviceConfiguration.screenWidthDp * 0.08f
        }
        return LayoutElementBuilders.Box.Builder()
            .setWidth(expand())
            .setHeight(dp(48f))
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(dp(sideInsetDp))
                            .setEnd(dp(sideInsetDp))
                            .build(),
                    )
                    .build(),
            )
            .addContent(
                buttonGroup(
                    width = expand(),
                    height = dp(48f),
                ) {
                    if (hasPaging) {
                        buttonGroupItem {
                            textButton(
                                onClick = prevPageClickable(slice.totalPages),
                                labelContent = {
                                    text(
                                        text = "‹".layoutString,
                                        typography = Typography.LABEL_SMALL,
                                        color = colorScheme.onSecondaryContainer,
                                        maxLines = 1,
                                    )
                                },
                                modifier = LayoutModifier.contentDescription("Previous page"),
                                width = expand(),
                                height = dp(48f),
                                colors = with(ButtonDefaults) { filledTonalButtonColors() },
                            )
                        }
                    }
                    buttonGroupItem {
                        textButton(
                            onClick = cycleFilterClickable(),
                            labelContent = {
                                text(
                                    text = filterLabel.layoutString,
                                    typography = Typography.LABEL_SMALL,
                                    color = colorScheme.onSecondaryContainer,
                                    maxLines = 1,
                                )
                            },
                            modifier = LayoutModifier.contentDescription("Widget filter: $filterLabel. Tap to change."),
                            width = expand(),
                            height = dp(48f),
                            colors = with(ButtonDefaults) { filledTonalButtonColors() },
                        )
                    }
                    buttonGroupItem {
                        textButton(
                            onClick = rightClickable,
                            labelContent = {
                                text(
                                    text = rightLabel.layoutString,
                                    typography = Typography.LABEL_SMALL,
                                    color = colorScheme.onPrimary,
                                    maxLines = 1,
                                )
                            },
                            modifier = LayoutModifier.contentDescription(
                                if (hasPaging) "Page ${slice.safePage + 1} of ${slice.totalPages}. Tap for next page." else rightLabel,
                            ),
                            width = expand(),
                            height = dp(48f),
                            colors = with(ButtonDefaults) { filledButtonColors() },
                        )
                    }
                },
            )
            .build()
    }

    private fun formatCompactSubtitle(snapshot: WatchTileSnapshot, topTask: TodoTask): String {
        if (snapshot.widgetFilter == WidgetTaskFilter.OPEN) {
            return buildString {
                append("${snapshot.openCount} open")
                if (snapshot.overdueCount > 0) {
                    append(" · ${snapshot.overdueCount} overdue")
                } else if (snapshot.highPriorityCount > 0) {
                    append(" · ${snapshot.highPriorityCount} urgent")
                }
            }
        }
        return if (PriorityStatusUtils.isDone(topTask.status)) {
            "Done · ${snapshot.filteredTasks.size} total"
        } else {
            "${snapshot.filteredTasks.size} ${DisplayFormatters.formatWidgetFilterLabel(snapshot.widgetFilter).lowercase()}"
        }
    }

    private fun formatTaskSummary(task: TodoTask): String =
        if (PriorityStatusUtils.isDone(task.status)) "✓ ${task.summary}" else task.summary

    private fun formatTaskMeta(task: TodoTask, now: Instant = Instant.now()): String {
        val parts = mutableListOf<String>()
        if (PriorityStatusUtils.isDone(task.status)) parts += "Completed"
        if (task.priority in 1..4) parts += "P${task.priority}"
        if (task.due != null) {
            parts += if (DateTimeUtils.isOverdue(task, now)) {
                "Overdue"
            } else {
                DateTimeUtils.formatDisplayDate(task.due!!)
            }
        }
        if (parts.isEmpty()) parts += "Tap to complete"
        return parts.joinToString(" · ")
    }
}

class CompactSummaryTileService : BaseWearDoTileService(TileLayoutOption.COMPACT_SUMMARY)

class SplitNextTasksTileService : BaseWearDoTileService(TileLayoutOption.SPLIT_NEXT_TASKS)

class FullPageTaskListTileService : BaseWearDoTileService(TileLayoutOption.FULL_PAGE_TASK_LIST)

class SimpleTaskListTileService : BaseWearDoTileService(TileLayoutOption.SIMPLE_TASK_LIST)
