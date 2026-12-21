package org.aralozkaya.weardo.feature.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.Slider
import androidx.wear.compose.material3.SliderDefaults
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.feature.ui.components.WatchFieldLabel
import org.aralozkaya.weardo.feature.ui.components.WatchNotificationPermissionCard
import org.aralozkaya.weardo.feature.ui.components.WatchOptionListScreen
import org.aralozkaya.weardo.feature.ui.components.WatchRadioOption
import org.aralozkaya.weardo.feature.ui.components.rememberWatchListContentPadding
import org.aralozkaya.weardo.feature.ui.components.rememberWatchNotificationPermissionState
import org.aralozkaya.weardo.feature.ui.components.watchSectionHeader
import org.aralozkaya.weardo.shared.model.ComplicationOption
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.DisplayFormatters
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.aralozkaya.weardo.shared.model.TileLayoutOption

private enum class SettingsSubScreen {
    NONE,
    SORT_ORDER,
    THEME_MODE,
    TILE_LAYOUT,
    COMPLICATION_OPTION,
}

@Composable
fun WatchSettingsScreen(
    uiState: WatchSettingsUiState,
    onToggleCompactCards: (Boolean) -> Unit,
    onToggleHaptics: (Boolean) -> Unit,
    onToggleDynamicColor: (Boolean) -> Unit,
    onSelectSortOrder: (TaskSortOrder) -> Unit,
    onSelectThemeMode: (ThemeMode) -> Unit,
    onChangeDefaultPriority: (Int) -> Unit,
    onChangeDefaultReminderMinutes: (Int) -> Unit,
    onSelectTileLayout: (TileLayoutOption) -> Unit,
    onSelectComplicationOption: (ComplicationOption) -> Unit,
    onSchedulePeriodicSync: (Int) -> Unit,
    onCancelPeriodicSync: () -> Unit,
    onOpenExactAlarmSettings: (android.content.Context) -> Unit,
    modifier: Modifier = Modifier,
    onClearStatusMessage: () -> Unit = {},
    onDismissError: () -> Unit = {},
) {
    DisposableEffect(Unit) {
        onDispose {
            onClearStatusMessage()
        }
    }
    var activeSubScreen by remember { mutableStateOf(SettingsSubScreen.NONE) }
    BackHandler(enabled = activeSubScreen != SettingsSubScreen.NONE) {
        activeSubScreen = SettingsSubScreen.NONE
    }

    val context = LocalContext.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val (notificationsGranted, requestNotificationPermission) = rememberWatchNotificationPermissionState()

    AnimatedContent(
        targetState = activeSubScreen,
        label = "watch_settings_subscreen",
        modifier = modifier.fillMaxSize(),
    ) { subScreen ->
        when (subScreen) {
            SettingsSubScreen.SORT_ORDER -> {
                val options = remember {
                    TaskSortOrder.entries.map { order ->
                        WatchRadioOption(
                            value = order,
                            label = DisplayFormatters.formatSortOrderLabel(order),
                            testTag = WearDoWatchTestTags.watchOption("sort_${order.name.lowercase()}"),
                            key = order.name,
                        )
                    }
                }
                WatchOptionListScreen(
                    title = "Sort order",
                    options = options,
                    selectedValue = uiState.appSettings.sortOrder,
                    onSelect = { selected ->
                        onSelectSortOrder(selected)
                        activeSubScreen = SettingsSubScreen.NONE
                    },
                    screenTestTag = WearDoWatchTestTags.WATCH_SETTINGS_SUBSCREEN,
                )
            }
            SettingsSubScreen.THEME_MODE -> {
                val options = remember {
                    ThemeMode.entries.map { mode ->
                        WatchRadioOption(
                            value = mode,
                            label = DisplayFormatters.formatThemeModeLabel(mode),
                            testTag = WearDoWatchTestTags.watchOption("theme_${mode.name.lowercase()}"),
                            key = mode.name,
                        )
                    }
                }
                WatchOptionListScreen(
                    title = "Theme",
                    options = options,
                    selectedValue = uiState.appSettings.themeMode,
                    onSelect = { selected ->
                        onSelectThemeMode(selected)
                        activeSubScreen = SettingsSubScreen.NONE
                    },
                    screenTestTag = WearDoWatchTestTags.WATCH_SETTINGS_SUBSCREEN,
                )
            }
            SettingsSubScreen.TILE_LAYOUT -> {
                val options = remember {
                    TileLayoutOption.entries.map { layout ->
                        WatchRadioOption(
                            value = layout,
                            label = DisplayFormatters.formatTileLayoutLabel(layout),
                            testTag = WearDoWatchTestTags.watchOption("tile_${layout.name.lowercase()}"),
                            key = layout.name,
                        )
                    }
                }
                WatchOptionListScreen(
                    title = "Tile layout",
                    options = options,
                    selectedValue = uiState.appSettings.defaultTileLayout,
                    onSelect = { selected ->
                        onSelectTileLayout(selected)
                        activeSubScreen = SettingsSubScreen.NONE
                    },
                    screenTestTag = WearDoWatchTestTags.WATCH_SETTINGS_SUBSCREEN,
                )
            }
            SettingsSubScreen.COMPLICATION_OPTION -> {
                val options = remember {
                    ComplicationOption.entries.map { option ->
                        WatchRadioOption(
                            value = option,
                            label = DisplayFormatters.formatComplicationOptionLabel(option),
                            testTag = WearDoWatchTestTags.watchOption("comp_${option.name.lowercase()}"),
                            key = option.name,
                        )
                    }
                }
                WatchOptionListScreen(
                    title = "Complication",
                    options = options,
                    selectedValue = uiState.appSettings.defaultComplicationOption,
                    onSelect = { selected ->
                        onSelectComplicationOption(selected)
                        activeSubScreen = SettingsSubScreen.NONE
                    },
                    screenTestTag = WearDoWatchTestTags.WATCH_SETTINGS_SUBSCREEN,
                )
            }
            SettingsSubScreen.NONE -> {
                ScreenScaffold(
                    scrollState = listState,
                    scrollIndicator = { ScrollIndicator(state = listState) },
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(WearDoWatchTestTags.WATCH_SETTINGS_SCREEN),
                ) { contentPadding ->
                    TransformingLazyColumn(
                        state = listState,
                        contentPadding = rememberWatchListContentPadding(
                            scaffoldPadding = contentPadding,
                            hasEdgeButton = false,
                        ),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        watchSectionHeader(
                            key = "display_header",
                            title = "Display",
                            transformationSpec = transformationSpec,
                            isFirst = true,
                        )

                        item(key = "compact_cards", contentType = "switch") {
                            SwitchButton(
                                checked = uiState.appSettings.compactWatchCards,
                                onCheckedChange = onToggleCompactCards,
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_SETTING_COMPACT_CARDS),
                            ) {
                                Text("Compact cards", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }

                        item(key = "haptics", contentType = "switch") {
                            SwitchButton(
                                checked = uiState.appSettings.hapticsEnabled,
                                onCheckedChange = onToggleHaptics,
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_SETTING_HAPTICS),
                            ) {
                                Text("Haptics", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }

                        item(key = "dynamic_color", contentType = "switch") {
                            SwitchButton(
                                checked = uiState.appSettings.useDynamicColor,
                                onCheckedChange = onToggleDynamicColor,
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_SETTING_DYNAMIC_COLOR),
                            ) {
                                Text("Dynamic color", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }

                        item(key = "theme_mode", contentType = "option_button") {
                            FilledTonalButton(
                                onClick = { activeSubScreen = SettingsSubScreen.THEME_MODE },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_SETTING_THEME_MODE),
                            ) {
                                Text(
                                    text = "Theme: ${DisplayFormatters.formatThemeModeLabel(uiState.appSettings.themeMode)}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        watchSectionHeader(
                            key = "tasks_header",
                            title = "Tasks",
                            transformationSpec = transformationSpec,
                        )

                        item(key = "sort_order", contentType = "option_button") {
                            FilledTonalButton(
                                onClick = { activeSubScreen = SettingsSubScreen.SORT_ORDER },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_SETTING_SORT_ORDER),
                            ) {
                                Text(
                                    text = "Sort: ${DisplayFormatters.formatSortOrderLabel(uiState.appSettings.sortOrder)}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        item(key = "default_priority", contentType = "slider") {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                WatchFieldLabel(text = "Default priority: ${uiState.appSettings.defaultPriority}")
                                Slider(
                                    value = uiState.appSettings.defaultPriority.coerceIn(0, 9),
                                    onValueChange = onChangeDefaultPriority,
                                    valueProgression = 0..9,
                                    segmented = true,
                                    decreaseIcon = {
                                        SliderDefaults.DecreaseIcon(
                                            contentDescription = "Decrease default priority",
                                            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_SETTING_DEFAULT_PRIORITY_DOWN),
                                        )
                                    },
                                    increaseIcon = {
                                        SliderDefaults.IncreaseIcon(
                                            contentDescription = "Increase default priority",
                                            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_SETTING_DEFAULT_PRIORITY_UP),
                                        )
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag(WearDoWatchTestTags.WATCH_SETTING_DEFAULT_PRIORITY_SLIDER),
                                )
                            }
                        }

                        item(key = "default_reminder", contentType = "slider") {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                WatchFieldLabel(text = "Default reminder: ${uiState.appSettings.defaultReminderMinutes}m")
                                val snappedReminder = ((uiState.appSettings.defaultReminderMinutes + 2) / 5 * 5).coerceIn(0, 60)
                                Slider(
                                    value = snappedReminder,
                                    onValueChange = onChangeDefaultReminderMinutes,
                                    valueProgression = 0..60 step 5,
                                    segmented = false,
                                    decreaseIcon = {
                                        SliderDefaults.DecreaseIcon(
                                            contentDescription = "Decrease default reminder by 5 minutes",
                                            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_SETTING_REMINDER_DOWN),
                                        )
                                    },
                                    increaseIcon = {
                                        SliderDefaults.IncreaseIcon(
                                            contentDescription = "Increase default reminder by 5 minutes",
                                            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_SETTING_REMINDER_UP),
                                        )
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag(WearDoWatchTestTags.WATCH_SETTING_REMINDER_SLIDER),
                                )
                            }
                        }

                        watchSectionHeader(
                            key = "widgets_header",
                            title = "Widgets",
                            transformationSpec = transformationSpec,
                        )

                        item(key = "tile_layout", contentType = "option_button") {
                            FilledTonalButton(
                                onClick = { activeSubScreen = SettingsSubScreen.TILE_LAYOUT },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_SETTING_TILE_LAYOUT),
                            ) {
                                Text(
                                    text = "Tile: ${DisplayFormatters.formatTileLayoutLabel(uiState.appSettings.defaultTileLayout)}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        item(key = "complication_option", contentType = "option_button") {
                            FilledTonalButton(
                                onClick = { activeSubScreen = SettingsSubScreen.COMPLICATION_OPTION },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_SETTING_COMPLICATION_OPTION),
                            ) {
                                Text(
                                    text = "Complication: ${DisplayFormatters.formatComplicationOptionLabel(uiState.appSettings.defaultComplicationOption)}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        watchSectionHeader(
                            key = "sync_header",
                            title = "Sync & Alerts",
                            transformationSpec = transformationSpec,
                        )

                        item(key = "periodic_sync_toggle", contentType = "switch") {
                            val periodicEnabled = uiState.syncConfig.periodicSyncEnabled
                            val snappedInterval = ((uiState.syncConfig.periodicIntervalMinutes + 7) / 15 * 15).coerceIn(15, 120)
                            SwitchButton(
                                checked = periodicEnabled,
                                onCheckedChange = { enabled ->
                                    if (enabled) {
                                        onSchedulePeriodicSync(snappedInterval)
                                    } else {
                                        onCancelPeriodicSync()
                                    }
                                },
                                label = {
                                    Text("Auto sync", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_SETTING_PERIODIC_SYNC_TOGGLE),
                            )
                        }

                        item(key = "periodic_sync_interval", contentType = "slider") {
                            val periodicEnabled = uiState.syncConfig.periodicSyncEnabled
                            val snappedInterval = ((uiState.syncConfig.periodicIntervalMinutes + 7) / 15 * 15).coerceIn(15, 120)
                            Column(modifier = Modifier.fillMaxWidth()) {
                                WatchFieldLabel(
                                    text = "Sync every ${DisplayFormatters.formatSyncIntervalLabel(snappedInterval)}",
                                    enabled = periodicEnabled,
                                )
                                Slider(
                                    value = snappedInterval,
                                    onValueChange = onSchedulePeriodicSync,
                                    valueProgression = 15..120 step 15,
                                    enabled = periodicEnabled,
                                    segmented = true,
                                    decreaseIcon = {
                                        SliderDefaults.DecreaseIcon(
                                            contentDescription = "Decrease periodic sync interval by 15 minutes",
                                            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_SETTING_INTERVAL_DOWN),
                                        )
                                    },
                                    increaseIcon = {
                                        SliderDefaults.IncreaseIcon(
                                            contentDescription = "Increase periodic sync interval by 15 minutes",
                                            modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_SETTING_INTERVAL_UP),
                                        )
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag(WearDoWatchTestTags.WATCH_SETTING_INTERVAL_SLIDER),
                                )
                            }
                        }

                        if (!notificationsGranted) {
                            item(key = "notification_permission", contentType = "permission_card") {
                                WatchNotificationPermissionCard(
                                    onClick = requestNotificationPermission,
                                    transformation = SurfaceTransformation(transformationSpec),
                                    modifier = Modifier
                                        .transformedHeight(this, transformationSpec)
                                        .testTag(WearDoWatchTestTags.WATCH_SETTING_NOTIFICATION_PERMISSION),
                                )
                            }
                        }

                        item(key = "exact_alarm_btn", contentType = "option_button") {
                            FilledTonalButton(
                                onClick = { onOpenExactAlarmSettings(context) },
                                transformation = SurfaceTransformation(transformationSpec),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .transformedHeight(this, transformationSpec)
                                    .testTag(WearDoWatchTestTags.WATCH_SETTING_EXACT_ALARM_BUTTON),
                            ) {
                                Text(
                                    text = if (uiState.canScheduleExactAlarms) {
                                        "Exact alarms: Allowed"
                                    } else {
                                        "Grant exact alarms"
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        item(key = "sync_info_card", contentType = "sync_info") {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 12.dp, start = 12.dp, end = 12.dp, bottom = 6.dp),
                            ) {
                                Text(
                                    text = "Mode: ${DisplayFormatters.formatSyncModeLabel(uiState.syncConfig.mode)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                val lastSyncText = uiState.syncStatus.lastSyncedAt?.let {
                                    "Last synced: ${DateTimeUtils.formatDisplayDateTime(it)}"
                                } ?: "Not synced yet"
                                Text(
                                    text = lastSyncText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                val nonErrorStatus = uiState.statusMessage?.takeIf { it != uiState.errorMessage }
                                nonErrorStatus?.let { msg ->
                                    Text(
                                        text = msg,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    AlertDialog(
        visible = uiState.errorMessage != null,
        onDismissRequest = onDismissError,
        title = { Text("Error") },
        text = {
            Text(
                text = uiState.errorMessage.orEmpty(),
                softWrap = true,
                maxLines = Int.MAX_VALUE,
                overflow = TextOverflow.Clip,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        edgeButton = {
            EdgeButton(
                onClick = onDismissError,
                buttonSize = EdgeButtonSize.Small,
                modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_ERROR_DIALOG_OK),
            ) {
                Text("OK")
            }
        },
        modifier = Modifier.testTag(WearDoWatchTestTags.WATCH_ERROR_DIALOG),
    )
}
