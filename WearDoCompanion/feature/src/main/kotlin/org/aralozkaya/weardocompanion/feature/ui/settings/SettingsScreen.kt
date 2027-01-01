package org.aralozkaya.weardocompanion.feature.ui.settings

import org.aralozkaya.weardocompanion.feature.ui.CompanionIcons

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.aralozkaya.weardocompanion.feature.ui.components.WatchInstallBannerCard
import org.aralozkaya.weardocompanion.feature.ui.components.rememberNotificationPermissionState
import org.aralozkaya.weardocompanion.feature.ui.tasks.WearDoSnackbar
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallCoordinator
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallState

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalLayoutApi::class,
)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onRequestImportIcs: () -> Unit,
    onRequestExportIcs: () -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val notificationPermission = rememberNotificationPermissionState()
    val isCompanionMode = uiState.syncMode.isCompanionBridgeOnly()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshExactAlarmCapability()
    }

    LaunchedEffect(uiState.statusMessageEpoch) {
        val epoch = uiState.statusMessageEpoch
        val msg = uiState.statusMessage ?: return@LaunchedEffect
        val isError = !msg.startsWith("Imported ") &&
            !msg.startsWith("Exported ") &&
            !msg.startsWith("No VTODO ")
        snackbarHostState.currentSnackbarData?.dismiss()
        try {
            snackbarHostState.showSnackbar(
                message = msg,
                withDismissAction = isError,
                duration = if (isError) SnackbarDuration.Long else SnackbarDuration.Short,
            )
        } finally {
            viewModel.clearStatusMessage(epoch)
        }
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .testTag(WearDoTestTags.SETTINGS_SCREEN),
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                WearDoSnackbar(
                    data = data,
                    isError = data.visuals.withDismissAction,
                )
            }
        },
        topBar = {
            MediumFlexibleTopAppBar(
                title = { Text("Settings") },
                subtitle = {
                    Text(
                        if (isCompanionMode) {
                            "Appearance & watch companion setup"
                        } else {
                            "Appearance, defaults, .ics files & watch setup"
                        },
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.testTag(WearDoTestTags.BTN_SETTINGS_BACK),
                    ) {
                        Icon(CompanionIcons.ArrowBack, contentDescription = "Back")
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        val layoutDirection = LocalLayoutDirection.current
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = padding.calculateStartPadding(layoutDirection),
                    end = padding.calculateEndPadding(layoutDirection),
                    top = padding.calculateTopPadding(),
                )
                .verticalScroll(rememberScrollState())
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    top = 16.dp,
                    bottom = padding.calculateBottomPadding() + 24.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("Appearance", style = MaterialTheme.typography.titleMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    ) {
                        ToggleButton(
                            checked = uiState.appSettings.themeMode == ThemeMode.SYSTEM,
                            onCheckedChange = { if (it) viewModel.setThemeMode(ThemeMode.SYSTEM) },
                            shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                            modifier = Modifier
                                .weight(1f)
                                .testTag(WearDoTestTags.THEME_SYSTEM),
                        ) { Text("System") }
                        ToggleButton(
                            checked = uiState.appSettings.themeMode == ThemeMode.LIGHT,
                            onCheckedChange = { if (it) viewModel.setThemeMode(ThemeMode.LIGHT) },
                            shapes = ButtonGroupDefaults.connectedMiddleButtonShapes(),
                            modifier = Modifier
                                .weight(1f)
                                .testTag(WearDoTestTags.THEME_LIGHT),
                        ) { Text("Light") }
                        ToggleButton(
                            checked = uiState.appSettings.themeMode == ThemeMode.DARK,
                            onCheckedChange = { if (it) viewModel.setThemeMode(ThemeMode.DARK) },
                            shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                            modifier = Modifier
                                .weight(1f)
                                .testTag(WearDoTestTags.THEME_DARK),
                        ) { Text("Dark") }
                    }
                    SettingSwitchRow(
                        title = "Dynamic Color",
                        subtitle = "Match Pixel wallpaper palette via Material You",
                        checked = uiState.appSettings.useDynamicColor,
                        onCheckedChange = viewModel::setUseDynamicColor,
                        testTag = WearDoTestTags.SWITCH_DYNAMIC_COLOR,
                    )
                    if (!isCompanionMode) {
                        SettingSwitchRow(
                            title = "Haptic Feedback",
                            subtitle = "Tactile confirmation when completing tasks",
                            checked = uiState.appSettings.hapticsEnabled,
                            onCheckedChange = viewModel::setHapticsEnabled,
                            testTag = WearDoTestTags.SWITCH_HAPTICS,
                        )
                    }
                }
            }

            if (isCompanionMode) {
                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("DAVx⁵ Companion Mode", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Task defaults, .ics import/export, and phone reminders are disabled while bridging DAVx⁵ to WearDoWatch. Switch sync mode in Sync Setup to re-enable full phone to-do features.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (!isCompanionMode) {
                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("Task List & Defaults", style = MaterialTheme.typography.titleMedium)
                    SettingSwitchRow(
                        title = "Show Completed Tasks",
                        subtitle = "Display completed and cancelled tasks in list",
                        checked = uiState.appSettings.showCompletedTasks,
                        onCheckedChange = viewModel::setShowCompletedTasks,
                        testTag = WearDoTestTags.SWITCH_SHOW_COMPLETED,
                    )

                    Text("Default Sort Order", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(WearDoTestTags.SORT_SELECTOR),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        listOf(
                            TaskSortOrder.DUE_DATE to "Due",
                            TaskSortOrder.PRIORITY to "Priority",
                            TaskSortOrder.SUMMARY to "Name",
                        ).forEach { (order, label) ->
                            FilterChip(
                                selected = uiState.appSettings.sortOrder == order,
                                onClick = { viewModel.setSortOrder(order) },
                                label = { Text(label) },
                                modifier = Modifier.testTag(
                                    WearDoTestTags.settingsSortOption(order.name.lowercase()),
                                ),
                            )
                        }
                    }

                    Text("Default Task Priority", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(WearDoTestTags.PRIORITY_DEFAULT_SELECTOR),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        listOf(0 to "None", 9 to "Low", 5 to "Med", 1 to "High").forEach { (prio, label) ->
                            FilterChip(
                                selected = uiState.appSettings.defaultPriority == prio,
                                onClick = { viewModel.setDefaultPriority(prio) },
                                label = { Text(label) },
                                modifier = Modifier.testTag(WearDoTestTags.settingsPriorityOption(prio)),
                            )
                        }
                    }

                    Text("Default Reminder Offset", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(WearDoTestTags.REMINDER_DEFAULT_SELECTOR),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        listOf(0 to "Off", 15 to "15m", 30 to "30m", 60 to "1h").forEach { (mins, label) ->
                            FilterChip(
                                selected = uiState.appSettings.defaultReminderMinutes == mins,
                                onClick = { viewModel.setDefaultReminderMinutes(mins) },
                                label = { Text(label) },
                                modifier = Modifier.testTag(WearDoTestTags.settingsReminderOption(mins)),
                            )
                        }
                    }
                }
            }

            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("CalDAV File Import / Export (.ics)", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = onRequestImportIcs,
                            enabled = !uiState.isImporting,
                            modifier = Modifier
                                .weight(1f)
                                .testTag(WearDoTestTags.BTN_SETTINGS_IMPORT_ICS),
                        ) {
                            if (uiState.isImporting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = LocalContentColor.current,
                                )
                            } else {
                                Icon(CompanionIcons.FileDownload, contentDescription = null)
                            }
                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                            Text("Import .ics")
                        }
                        OutlinedButton(
                            onClick = onRequestExportIcs,
                            enabled = !uiState.isExporting,
                            modifier = Modifier
                                .weight(1f)
                                .testTag(WearDoTestTags.BTN_SETTINGS_EXPORT_ICS),
                        ) {
                            if (uiState.isExporting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = LocalContentColor.current,
                                )
                            } else {
                                Icon(CompanionIcons.FileUpload, contentDescription = null)
                            }
                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                            Text("Export .ics")
                        }
                    }
                }
            }
            }

            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Watch Companion Install", style = MaterialTheme.typography.titleMedium)
                    val watchSummary = when (val ws = uiState.watchInstallState) {
                        WatchInstallState.Idle -> "Tap below to verify WearDoWatch installation on paired watches."
                        WatchInstallState.Checking -> "Checking connected Wear OS devices…"
                        WatchInstallState.NoWatchConnected -> "No paired Wear OS watch currently connected."
                        is WatchInstallState.AlreadyInstalled ->
                            "WearDoWatch is installed on: ${ws.nodeNames.joinToString()}."
                        is WatchInstallState.PromptTriggered ->
                            "Play Store prompt sent to ${ws.targetNodes.joinToString { it.displayName }}."
                        is WatchInstallState.PromptFailed,
                        is WatchInstallState.Unavailable ->
                            "Watch install check did not complete. Tap below to retry."
                    }
                    Text(watchSummary, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = WatchInstallCoordinator.SILENT_INSTALL_RESTRICTION_NOTICE,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val isCheckingWatch = uiState.watchInstallState == WatchInstallState.Checking
                    FilledTonalButton(
                        onClick = viewModel::checkWatchInstall,
                        enabled = !isCheckingWatch,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(WearDoTestTags.BTN_CHECK_WATCH_INSTALL),
                    ) {
                        if (isCheckingWatch) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = LocalContentColor.current,
                            )
                        } else {
                            Icon(CompanionIcons.Watch, contentDescription = null)
                        }
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("Check / Prompt Watch Install")
                    }
                }
            }

            WatchInstallBannerCard(
                state = uiState.watchInstallState,
                onPromptInstall = viewModel::checkWatchInstall,
                onDismiss = viewModel::dismissWatchInstall,
            )

            if (!isCompanionMode) {
            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Phone Reminders & Priority Alerts", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = if (notificationPermission.isGranted) {
                            "Notification permission is granted for task reminders and priority alerts."
                        } else {
                            "Notification permission denied; allow notifications to receive task reminders and priority alerts."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    FilledTonalButton(
                        onClick = {
                            if (notificationPermission.isGranted) {
                                notificationPermission.openNotificationSettings()
                            } else {
                                notificationPermission.requestOrOpenSettings()
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag(WearDoTestTags.BTN_NOTIFICATION_SETTINGS),
                    ) {
                        Icon(CompanionIcons.NotificationsActive, contentDescription = null)
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(
                            if (notificationPermission.isGranted) {
                                "Notification Settings"
                            } else {
                                "Allow Notification Permission"
                            },
                        )
                    }
                    Text(
                        text = if (uiState.canScheduleExactAlarms) {
                            "Exact alarm scheduling is granted for punctual reminders."
                        } else {
                            "Exact alarm permission not granted; reminders use battery-friendly inexact & WorkManager fallback."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedButton(
                        onClick = { viewModel.openExactAlarmSettings(context) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag(WearDoTestTags.BTN_EXACT_ALARM_SETTINGS),
                    ) {
                        Icon(CompanionIcons.NotificationsActive, contentDescription = null)
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("Exact Alarm Settings")
                    }
                }
            }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag),
        )
    }
}
