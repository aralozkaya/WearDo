package org.aralozkaya.weardocompanion.feature.ui.components

import org.aralozkaya.weardocompanion.feature.ui.CompanionIcons

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallState

@Composable
fun WatchInstallBannerCard(
    state: WatchInstallState,
    onPromptInstall: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (state) {
        is WatchInstallState.PromptFailed -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                icon = {
                    Icon(
                        imageVector = CompanionIcons.Watch,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                },
                title = { Text("Watch Install Prompt Failed") },
                text = {
                    Text(
                        text = "${state.errorMessage}\n${state.restrictionNotice}",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag(WearDoTestTags.WATCH_INSTALL_NOTICE),
                    )
                },
                confirmButton = {
                    Button(
                        onClick = onPromptInstall,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag(WearDoTestTags.BTN_CHECK_WATCH_INSTALL),
                    ) {
                        Text("Retry")
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag(WearDoTestTags.BTN_DISMISS_WATCH_INSTALL),
                    ) {
                        Text("Dismiss")
                    }
                },
                modifier = modifier.testTag(WearDoTestTags.WATCH_INSTALL_CARD),
            )
        }
        is WatchInstallState.Unavailable -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                icon = {
                    Icon(
                        imageVector = CompanionIcons.Watch,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                },
                title = { Text("Watch Connection Unavailable") },
                text = {
                    Text(
                        text = "${state.errorMessage}\n${state.restrictionNotice}",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag(WearDoTestTags.WATCH_INSTALL_NOTICE),
                    )
                },
                confirmButton = {
                    Button(
                        onClick = onPromptInstall,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag(WearDoTestTags.BTN_CHECK_WATCH_INSTALL),
                    ) {
                        Text("Retry")
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag(WearDoTestTags.BTN_DISMISS_WATCH_INSTALL),
                    ) {
                        Text("Dismiss")
                    }
                },
                modifier = modifier.testTag(WearDoTestTags.WATCH_INSTALL_CARD),
            )
        }
        else -> {
            val shouldShow = state is WatchInstallState.PromptTriggered
            AnimatedVisibility(visible = shouldShow, modifier = modifier) {
                val triggered = state as? WatchInstallState.PromptTriggered ?: return@AnimatedVisibility
                ElevatedCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(WearDoTestTags.WATCH_INSTALL_CARD),
                    colors = CardDefaults.elevatedCardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = CompanionIcons.Watch,
                                contentDescription = null,
                                modifier = Modifier.size(24.dp),
                            )
                            Text(
                                text = "Watch App Prompt Sent (${triggered.targetNodes.joinToString { it.displayName.ifBlank { it.id } }})",
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = triggered.restrictionNotice,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag(WearDoTestTags.WATCH_INSTALL_NOTICE),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag(WearDoTestTags.BTN_DISMISS_WATCH_INSTALL),
                            ) {
                                Text("Dismiss")
                            }
                            Button(
                                onClick = onPromptInstall,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag(WearDoTestTags.BTN_CHECK_WATCH_INSTALL),
                            ) {
                                Text("Prompt Again")
                            }
                        }
                    }
                }
            }
        }
    }
}
