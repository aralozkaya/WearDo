package org.aralozkaya.weardocompanion.feature.ui.components

import org.aralozkaya.weardocompanion.feature.ui.CompanionIcons

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags

fun isPostNotificationsGranted(context: Context): Boolean {
    val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED && notificationsEnabled
    } else {
        notificationsEnabled
    }
}

fun buildAppNotificationSettingsIntent(context: Context): Intent =
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

private fun buildAppDetailsSettingsIntent(context: Context): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Immutable
data class NotificationPermissionState(
    val isGranted: Boolean,
    val requestOrOpenSettings: () -> Unit,
    val openNotificationSettings: () -> Unit,
)

@Composable
fun rememberNotificationPermissionState(): NotificationPermissionState {
    val context = LocalContext.current
    var isGranted by remember(context) { mutableStateOf(isPostNotificationsGranted(context)) }
    var permanentlyDenied by remember { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val current = isPostNotificationsGranted(context)
        isGranted = current
        if (current) {
            permanentlyDenied = false
        }
    }

    val openSettings: () -> Unit = {
        val launchedAppNotif = runCatching {
            context.startActivity(buildAppNotificationSettingsIntent(context))
        }.isSuccess
        if (!launchedAppNotif) {
            runCatching { context.startActivity(buildAppDetailsSettingsIntent(context)) }
        }
    }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val resolved = granted || isPostNotificationsGranted(context)
        isGranted = resolved
        if (!resolved && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val activity = context.findActivity()
            if (activity == null || !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.POST_NOTIFICATIONS)) {
                permanentlyDenied = true
            }
        }
    }

    val requestOrOpenSettings: () -> Unit = {
        if (!isPostNotificationsGranted(context)) {
            val needsRuntimePermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            if (!needsRuntimePermission || permanentlyDenied || context.findActivity() == null) {
                openSettings()
            } else {
                val launched = runCatching {
                    launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }.isSuccess
                if (!launched) {
                    openSettings()
                }
            }
        }
    }

    return remember(isGranted) {
        NotificationPermissionState(
            isGranted = isGranted,
            requestOrOpenSettings = requestOrOpenSettings,
            openNotificationSettings = openSettings,
        )
    }
}

@Composable
fun NotificationPermissionBannerCard(
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ElevatedCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag(WearDoTestTags.NOTIFICATION_PERMISSION_BANNER),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = CompanionIcons.NotificationsOff,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = "Notification permission denied",
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            Text(
                text = "Allow notification permission so WearDo can deliver task reminders and priority alerts.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(
                    onClick = onOpenSettings,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag(WearDoTestTags.BTN_NOTIFICATION_BANNER_SETTINGS),
                ) {
                    Text("Settings")
                }
                Button(
                    onClick = onRequestPermission,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag(WearDoTestTags.BTN_ENABLE_NOTIFICATIONS),
                ) {
                    Text("Allow Notifications")
                }
            }
        }
    }
}
