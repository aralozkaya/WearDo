package org.aralozkaya.weardocompanion.feature.ui.onboarding

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.aralozkaya.weardo.shared.model.DisplayFormatters
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardo.shared.sync.DmfsAvailability
import org.aralozkaya.weardo.shared.sync.DmfsTasksContract
import org.aralozkaya.weardocompanion.feature.ui.CompanionIcons
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.aralozkaya.weardocompanion.feature.ui.components.WatchInstallBannerCard
import org.aralozkaya.weardocompanion.feature.ui.components.rememberNotificationPermissionState
import org.aralozkaya.weardocompanion.feature.ui.tasks.WearDoSnackbar
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallCoordinator
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallState

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OnboardingScreen(
    viewModel: OnboardingViewModel,
    onCompleted: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val notificationPermission = rememberNotificationPermissionState()
    val dmfsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        viewModel.refreshDmfsStatus()
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshExactAlarmCapability()
        if (uiState.mode.isCompanionBridgeOnly()) {
            viewModel.refreshDmfsStatus()
        }
    }

    LaunchedEffect(uiState.completed) {
        if (uiState.completed) {
            onCompleted()
        }
    }

    LaunchedEffect(uiState.errorMessage) {
        val msg = uiState.errorMessage ?: return@LaunchedEffect
        snackbarHostState.currentSnackbarData?.dismiss()
        try {
            snackbarHostState.showSnackbar(
                message = msg,
                withDismissAction = true,
                duration = SnackbarDuration.Long,
            )
        } finally {
            viewModel.clearErrorMessage()
        }
    }

    LaunchedEffect(uiState.statusMessage) {
        val msg = uiState.statusMessage ?: return@LaunchedEffect
        snackbarHostState.currentSnackbarData?.dismiss()
        try {
            snackbarHostState.showSnackbar(
                message = msg,
                duration = SnackbarDuration.Short,
            )
        } finally {
            viewModel.clearStatusMessage()
        }
    }

    val stepNumber = uiState.step.ordinal + 1
    val stepProgress = stepNumber / 3f

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag(WearDoTestTags.ONBOARDING_SCREEN),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.imePadding(),
            ) { data ->
                WearDoSnackbar(
                    data = data,
                    isError = data.visuals.withDismissAction,
                )
            }
        },
        topBar = {
            TopAppBar(
                title = { Text("Welcome to WearDo") },
                actions = {
                    TextButton(
                        onClick = viewModel::skipOnboarding,
                        enabled = !uiState.isFinishing,
                        modifier = Modifier.testTag(WearDoTestTags.BTN_ONBOARDING_SKIP),
                    ) {
                        Text("Skip")
                    }
                },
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
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    top = 8.dp,
                    bottom = padding.calculateBottomPadding() + 24.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Step $stepNumber of 3",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                LinearProgressIndicator(
                    progress = { stepProgress },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            AnimatedContent(
                targetState = uiState.step,
                label = "onboarding_step",
            ) { step ->
                when (step) {
                    OnboardingStep.SYNC_MODE -> {
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text(
                                text = "Choose how WearDo syncs",
                                style = MaterialTheme.typography.headlineSmall,
                            )
                            Text(
                                text = "Use Offline or Direct CalDAV for the full phone & watch to-do app, or select DAVx⁵ to run this phone app strictly as a watch bridge.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                            ) {
                                ToggleButton(
                                    checked = uiState.mode == SyncMode.LOCAL_ONLY,
                                    onCheckedChange = { if (it) viewModel.selectMode(SyncMode.LOCAL_ONLY) },
                                    shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag(WearDoTestTags.MODE_LOCAL_ONLY),
                                ) { Text("Offline") }
                                ToggleButton(
                                    checked = uiState.mode == SyncMode.DIRECT_CALDAV,
                                    onCheckedChange = { if (it) viewModel.selectMode(SyncMode.DIRECT_CALDAV) },
                                    shapes = ButtonGroupDefaults.connectedMiddleButtonShapes(),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag(WearDoTestTags.MODE_DIRECT_CALDAV),
                                ) { Text("CalDAV") }
                                ToggleButton(
                                    checked = uiState.mode.isCompanionBridgeOnly(),
                                    onCheckedChange = { if (it) viewModel.selectMode(SyncMode.DAVX5_PROVIDER) },
                                    shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag(WearDoTestTags.MODE_DAVX5_RELAY),
                                ) { Text("DAVx⁵") }
                            }

                            AnimatedVisibility(visible = uiState.mode == SyncMode.DIRECT_CALDAV) {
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
                                        Text("CalDAV Account", style = MaterialTheme.typography.titleMedium)
                                        OutlinedTextField(
                                            value = uiState.serverUrl,
                                            onValueChange = viewModel::updateServerUrl,
                                            label = { Text("Server / Principal URL") },
                                            placeholder = { Text("https://cloud.example.com/remote.php/dav") },
                                            singleLine = true,
                                            keyboardOptions = KeyboardOptions(
                                                keyboardType = KeyboardType.Uri,
                                                imeAction = ImeAction.Next,
                                            ),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag(WearDoTestTags.INPUT_SERVER_URL),
                                        )
                                        OutlinedTextField(
                                            value = uiState.username,
                                            onValueChange = viewModel::updateUsername,
                                            label = { Text("Username") },
                                            singleLine = true,
                                            keyboardOptions = KeyboardOptions(
                                                imeAction = ImeAction.Next,
                                            ),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag(WearDoTestTags.INPUT_USERNAME),
                                        )
                                        OutlinedTextField(
                                            value = uiState.password,
                                            onValueChange = viewModel::updatePassword,
                                            label = { Text("App Password / Password") },
                                            visualTransformation = PasswordVisualTransformation(),
                                            singleLine = true,
                                            keyboardOptions = KeyboardOptions(
                                                keyboardType = KeyboardType.Password,
                                                imeAction = ImeAction.Done,
                                            ),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag(WearDoTestTags.INPUT_PASSWORD),
                                        )
                                        FilledTonalButton(
                                            onClick = viewModel::discoverDirectories,
                                            enabled = !uiState.isDiscovering,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag(WearDoTestTags.BTN_DISCOVER_DIRECTORIES),
                                        ) {
                                            if (uiState.isDiscovering) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(18.dp),
                                                    strokeWidth = 2.dp,
                                                    color = LocalContentColor.current,
                                                )
                                            } else {
                                                Icon(CompanionIcons.Refresh, contentDescription = null)
                                            }
                                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                            Text("Discover Task Lists")
                                        }
                                        uiState.discoveredDirectories.forEach { dir ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Checkbox(
                                                    checked = dir.url in uiState.selectedCollectionUrls,
                                                    onCheckedChange = { viewModel.toggleDirectorySelection(dir.url) },
                                                    modifier = Modifier.testTag(WearDoTestTags.directoryCheckbox(dir.url)),
                                                )
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(dir.displayName, style = MaterialTheme.typography.bodyLarge)
                                                    Text(
                                                        text = dir.url,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            AnimatedVisibility(visible = uiState.mode.isCompanionBridgeOnly()) {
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
                                        Text("DAVx⁵ Companion Bridge", style = MaterialTheme.typography.titleMedium)
                                        Text(
                                            text = "In DAVx⁵ mode, phone task editing, search, .ics tools, and phone reminders are disabled. This app solely bridges your DAVx⁵ task app to WearDoWatch.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Checkbox(
                                                checked = uiState.relayFallbackEnabled,
                                                onCheckedChange = viewModel::updateRelayFallbackEnabled,
                                                modifier = Modifier.testTag(WearDoTestTags.SWITCH_RELAY_FALLBACK),
                                            )
                                            Text("Automatically share tasks and sync settings with paired watches")
                                        }
                                        val availabilityText = when (uiState.dmfsAvailability) {
                                            DmfsAvailability.Available ->
                                                "Task provider ready (${uiState.dmfsTaskLists.size} task list(s))."
                                            DmfsAvailability.PermissionDenied ->
                                                "Task provider detected; permission will be requested in the next step."
                                            DmfsAvailability.ProviderMissing, null ->
                                                "No task provider detected yet. Install DAVx⁵ plus OpenTasks, Tasks.org, or jtx Board."
                                        }
                                        Text(availabilityText, style = MaterialTheme.typography.bodyMedium)
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            FilledTonalButton(
                                                onClick = { viewModel.launchDavx5Setup(context) },
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .testTag(WearDoTestTags.BTN_LAUNCH_DAVX5),
                                            ) {
                                                Text("Open DAVx⁵")
                                            }
                                            OutlinedButton(
                                                onClick = viewModel::refreshDmfsStatus,
                                                enabled = !uiState.isCheckingDmfs,
                                                modifier = Modifier.testTag(WearDoTestTags.BTN_RECHECK_DMFS),
                                            ) {
                                                if (uiState.isCheckingDmfs) {
                                                    CircularProgressIndicator(
                                                        modifier = Modifier.size(18.dp),
                                                        strokeWidth = 2.dp,
                                                        color = LocalContentColor.current,
                                                    )
                                                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                                }
                                                Text("Recheck")
                                            }
                                        }
                                    }
                                }
                            }

                            Button(
                                onClick = viewModel::saveSyncAndAdvance,
                                enabled = !uiState.isSavingSync,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag(WearDoTestTags.BTN_ONBOARDING_NEXT),
                            ) {
                                if (uiState.isSavingSync) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = LocalContentColor.current,
                                    )
                                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                }
                                Text("Continue")
                            }
                        }
                    }

                    OnboardingStep.PERMISSIONS -> {
                        val isCompanionMode = uiState.mode.isCompanionBridgeOnly()
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text(
                                text = "Permissions & Alerts",
                                style = MaterialTheme.typography.headlineSmall,
                            )
                            Text(
                                text = "Grant the permissions needed for timely reminders and syncing.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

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
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Icon(CompanionIcons.NotificationsActive, contentDescription = null)
                                        Text("Notifications", style = MaterialTheme.typography.titleMedium)
                                    }
                                    Text(
                                        text = if (notificationPermission.isGranted) {
                                            "Notifications are allowed."
                                        } else {
                                            "Allow notifications to receive task alerts and priority reminders."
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
                                            .testTag(WearDoTestTags.BTN_ONBOARDING_GRANT_NOTIFICATIONS),
                                    ) {
                                        Text(if (notificationPermission.isGranted) "Allowed" else "Allow Notifications")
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
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Text("Exact Alarms", style = MaterialTheme.typography.titleMedium)
                                        Text(
                                            text = if (uiState.canScheduleExactAlarms) {
                                                "Exact alarms are allowed for punctual reminders."
                                            } else {
                                                "Optional: allow exact alarms so reminders fire at the exact scheduled minute."
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        OutlinedButton(
                                            onClick = { viewModel.openExactAlarmSettings(context) },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag(WearDoTestTags.BTN_ONBOARDING_GRANT_EXACT_ALARM),
                                        ) {
                                            Text(if (uiState.canScheduleExactAlarms) "Exact Alarms Allowed" else "Allow Exact Alarms")
                                        }
                                    }
                                }
                            } else {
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
                                        Text("DAVx⁵ Task Access", style = MaterialTheme.typography.titleMedium)
                                        Text(
                                            text = when (uiState.dmfsAvailability) {
                                                DmfsAvailability.Available ->
                                                    "Task provider access granted (${uiState.dmfsTaskLists.size} list(s))."
                                                DmfsAvailability.PermissionDenied ->
                                                    "Grant read/write task permissions so WearDo can bridge DAVx⁵ tasks to your watch."
                                                DmfsAvailability.ProviderMissing, null ->
                                                    "Task provider not found yet. You can install it later and grant access from the companion screen."
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        FilledTonalButton(
                                            onClick = {
                                                dmfsPermissionLauncher.launch(
                                                    arrayOf(
                                                        DmfsTasksContract.PERMISSION_READ_TASKS,
                                                        DmfsTasksContract.PERMISSION_WRITE_TASKS,
                                                    ),
                                                )
                                            },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag(WearDoTestTags.BTN_ONBOARDING_GRANT_DMFS),
                                        ) {
                                            Text(
                                                if (uiState.dmfsAvailability == DmfsAvailability.Available) {
                                                    "Task Access Granted"
                                                } else {
                                                    "Grant Task Access"
                                                },
                                            )
                                        }
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { viewModel.goToStep(OnboardingStep.SYNC_MODE) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag(WearDoTestTags.BTN_ONBOARDING_BACK),
                                ) { Text("Back") }
                                Button(
                                    onClick = { viewModel.goToStep(OnboardingStep.WATCH_FINISH) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag(WearDoTestTags.BTN_ONBOARDING_NEXT),
                                ) { Text("Continue") }
                            }
                        }
                    }

                    OnboardingStep.WATCH_FINISH -> {
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text(
                                text = "Pair your watch & finish",
                                style = MaterialTheme.typography.headlineSmall,
                            )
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
                                    Text("WearDoWatch Companion", style = MaterialTheme.typography.titleMedium)
                                    val watchSummary = when (val ws = uiState.watchInstallState) {
                                        WatchInstallState.Idle ->
                                            "Check if WearDoWatch is installed on your paired Wear OS watch."
                                        WatchInstallState.Checking ->
                                            "Checking paired Wear OS devices…"
                                        WatchInstallState.NoWatchConnected ->
                                            "No paired Wear OS watch connected right now."
                                        is WatchInstallState.AlreadyInstalled ->
                                            "Installed on: ${ws.nodeNames.joinToString()}."
                                        is WatchInstallState.PromptTriggered ->
                                            "Install prompt sent to ${ws.targetNodes.joinToString { it.displayName }}."
                                        is WatchInstallState.PromptFailed,
                                        is WatchInstallState.Unavailable ->
                                            "Watch check did not complete. Tap below to retry."
                                    }
                                    Text(watchSummary, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        text = WatchInstallCoordinator.SILENT_INSTALL_RESTRICTION_NOTICE,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    val isChecking = uiState.watchInstallState == WatchInstallState.Checking
                                    FilledTonalButton(
                                        onClick = viewModel::checkWatchInstall,
                                        enabled = !isChecking,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag(WearDoTestTags.BTN_CHECK_WATCH_INSTALL),
                                    ) {
                                        if (isChecking) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(18.dp),
                                                strokeWidth = 2.dp,
                                                color = LocalContentColor.current,
                                            )
                                        } else {
                                            Icon(CompanionIcons.Watch, contentDescription = null)
                                        }
                                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                        Text("Check / Install on Watch")
                                    }
                                }
                            }

                            WatchInstallBannerCard(
                                state = uiState.watchInstallState,
                                onPromptInstall = viewModel::checkWatchInstall,
                                onDismiss = viewModel::dismissWatchInstall,
                            )

                            Card(
                                shape = MaterialTheme.shapes.large,
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = "Ready: ${DisplayFormatters.formatSyncModeLabel(uiState.mode)}",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                    Text(
                                        text = if (uiState.mode.isCompanionBridgeOnly()) {
                                            "Running in DAVx⁵ Watch Bridge companion mode. You can switch modes anytime in Sync Setup."
                                        } else {
                                            "Running in full to-do app mode across phone and watch."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { viewModel.goToStep(OnboardingStep.PERMISSIONS) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag(WearDoTestTags.BTN_ONBOARDING_BACK),
                                ) { Text("Back") }
                                Button(
                                    onClick = viewModel::finishOnboarding,
                                    enabled = !uiState.isFinishing,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag(WearDoTestTags.BTN_ONBOARDING_FINISH),
                                ) {
                                    if (uiState.isFinishing) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.dp,
                                            color = LocalContentColor.current,
                                        )
                                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                    }
                                    Text("Get Started")
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}
