package org.aralozkaya.weardocompanion.feature.ui.setup

import org.aralozkaya.weardocompanion.feature.ui.CompanionIcons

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
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.sync.DmfsAvailability
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.aralozkaya.weardocompanion.feature.ui.tasks.WearDoSnackbar
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SyncSetupScreen(
    viewModel: SyncSetupViewModel,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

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

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .testTag(WearDoTestTags.SETUP_SCREEN),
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
            MediumFlexibleTopAppBar(
                title = { Text("Sync & DAVx⁵ Setup") },
                subtitle = { Text("Configure offline, Direct CalDAV, or DAVx⁵ sync") },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.testTag(WearDoTestTags.BTN_SETUP_BACK),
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
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    top = 16.dp,
                    bottom = padding.calculateBottomPadding() + 24.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Sync Mode", style = MaterialTheme.typography.titleMedium)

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
                ) {
                    Text("Offline")
                }
                ToggleButton(
                    checked = uiState.mode == SyncMode.DIRECT_CALDAV,
                    onCheckedChange = { if (it) viewModel.selectMode(SyncMode.DIRECT_CALDAV) },
                    shapes = ButtonGroupDefaults.connectedMiddleButtonShapes(),
                    modifier = Modifier
                        .weight(1f)
                        .testTag(WearDoTestTags.MODE_DIRECT_CALDAV),
                ) {
                    Text("CalDAV")
                }
                ToggleButton(
                    checked = uiState.mode == SyncMode.DAVX5_PROVIDER || uiState.mode == SyncMode.DAVX5_RELAY,
                    onCheckedChange = { if (it) viewModel.selectMode(SyncMode.DAVX5_PROVIDER) },
                    shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                    modifier = Modifier
                        .weight(1f)
                        .testTag(WearDoTestTags.MODE_DAVX5_RELAY),
                ) {
                    Text("DAVx⁵")
                }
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
                        Text("Direct CalDAV Server", style = MaterialTheme.typography.titleMedium)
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
                            Text("Discover VTODO Directories")
                        }

                        if (uiState.discoveredDirectories.isNotEmpty()) {
                            Text(
                                "Task-Capable Directories (VTODO)",
                                style = MaterialTheme.typography.labelLarge,
                            )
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
                                            text = "${dir.supportedComponents.joinToString(", ")} • ${dir.url}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(
                visible = uiState.mode == SyncMode.DAVX5_PROVIDER || uiState.mode == SyncMode.DAVX5_RELAY,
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
                        Text("DAVx⁵ / OpenTasks Bridge", style = MaterialTheme.typography.titleMedium)
                        val availabilityText = when (uiState.dmfsAvailability) {
                            DmfsAvailability.Available ->
                                "org.dmfs.tasks provider is available (${uiState.dmfsTaskLists.size} task list(s))."
                            DmfsAvailability.PermissionDenied ->
                                "Task provider installed, waiting for READ_TASKS / WRITE_TASKS permission."
                            DmfsAvailability.ProviderMissing, null ->
                                "No org.dmfs.tasks provider detected yet. Install DAVx⁵ + a task provider (OpenTasks / Tasks.org / jtx Board)."
                        }
                        Text(availabilityText, style = MaterialTheme.typography.bodyMedium)

                        uiState.dmfsTaskLists.forEach { list ->
                            Text(
                                text = "• ${list.displayName} (${list.accountName})",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                onClick = { viewModel.launchDavx5Setup(context) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag(WearDoTestTags.BTN_LAUNCH_DAVX5),
                            ) {
                                Text("Open DAVx⁵ Setup")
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
                    Text("Periodic Sync & Watch Relay", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "Sync every ${uiState.periodicIntervalMinutes} minutes (minimum 15m)",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = uiState.periodicIntervalMinutes.toFloat(),
                        onValueChange = { viewModel.updateIntervalMinutes(it.roundToInt()) },
                        valueRange = 15f..240f,
                        steps = 14,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(WearDoTestTags.SLIDER_SYNC_INTERVAL),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Automatic watch sharing", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "Share tasks and sync settings with paired watches in offline or DAVx⁵ mode. Turning this off cannot remove copies already received.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = uiState.relayFallbackEnabled,
                            onCheckedChange = viewModel::updateRelayFallbackEnabled,
                            modifier = Modifier.testTag(WearDoTestTags.SWITCH_RELAY_FALLBACK),
                        )
                    }
                }
            }

            Button(
                onClick = viewModel::saveAndSync,
                enabled = uiState.isInitialized && !uiState.isSavingAndSyncing,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(WearDoTestTags.BTN_SAVE_AND_SYNC),
            ) {
                if (uiState.isSavingAndSyncing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = LocalContentColor.current,
                    )
                } else {
                    Icon(CompanionIcons.CloudSync, contentDescription = null)
                }
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text("Save & Sync Now")
            }

            FilledTonalButton(
                onClick = viewModel::pushConfigToWatch,
                enabled = uiState.isInitialized && !uiState.isPushingToWatch,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(WearDoTestTags.BTN_PUSH_CONFIG_TO_WATCH),
            ) {
                if (uiState.isPushingToWatch) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = LocalContentColor.current,
                    )
                } else {
                    Icon(CompanionIcons.Watch, contentDescription = null)
                }
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text("Push Config & Snapshot to Watch")
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}
