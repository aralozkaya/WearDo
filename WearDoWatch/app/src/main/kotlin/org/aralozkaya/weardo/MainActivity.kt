package org.aralozkaya.weardo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import org.aralozkaya.weardo.feature.alerts.WatchReminderAlarmReceiver
import org.aralozkaya.weardo.feature.di.WearDoWatchContainerProvider
import org.aralozkaya.weardo.feature.tiles.WatchTileActions
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp

class MainActivity : ComponentActivity() {
    private var initialTaskId by mutableStateOf<String?>(null)
    private var initialTaskRequestId by mutableLongStateOf(0L)
    private var initialCreateTaskRequestId by mutableLongStateOf(0L)

    @SuppressLint("InvalidFragmentVersionForActivityResult")
    private val requestNotificationsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* Granted or denied gracefully */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            dispatchLaunchTaskIntent(intent)
        }
        requestNotificationPermissionIfNeeded()

        val container = (application as WearDoWatchContainerProvider).wearDoWatchContainer
        setContent {
            WearDoWatchApp(
                container = container,
                initialTaskId = initialTaskId,
                initialTaskRequestId = initialTaskRequestId,
                initialCreateTaskRequestId = initialCreateTaskRequestId,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatchLaunchTaskIntent(intent)
    }

    private fun dispatchLaunchTaskIntent(intent: Intent?) {
        if (intent?.getStringExtra(WatchTileActions.EXTRA_CREATE_TASK) == "true") {
            initialCreateTaskRequestId += 1L
            return
        }
        val taskId = intent?.getStringExtra(WatchReminderAlarmReceiver.EXTRA_TASK_ID)
        if (!taskId.isNullOrBlank()) {
            initialTaskId = taskId
            initialTaskRequestId += 1L
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
