package org.aralozkaya.weardocompanion

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.aralozkaya.weardocompanion.feature.alerts.ReminderAlarmReceiver
import org.aralozkaya.weardocompanion.feature.di.WearDoContainerProvider
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp

class MainActivity : ComponentActivity() {
    private var initialTaskId by mutableStateOf<String?>(null)
    private var initialTaskRequestId by mutableStateOf(0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        window.isNavigationBarContrastEnforced = false
        if (savedInstanceState != null) {
            initialTaskId = savedInstanceState.getString(KEY_PENDING_TASK_ID)
            initialTaskRequestId = savedInstanceState.getLong(KEY_REQUEST_ID, 0L)
        } else {
            handleReminderIntent(intent)
        }

        val container = (application as WearDoContainerProvider).wearDoContainer
        setContent {
            WearDoCompanionApp(
                container = container,
                initialTaskId = initialTaskId,
                initialTaskRequestId = initialTaskRequestId,
                onInitialTaskConsumed = { initialTaskId = null },
                showOnboardingIfNeeded = true,
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PENDING_TASK_ID, initialTaskId)
        outState.putLong(KEY_REQUEST_ID, initialTaskRequestId)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleReminderIntent(intent)
    }

    private fun handleReminderIntent(intent: Intent?) {
        val taskId = intent?.getStringExtra(ReminderAlarmReceiver.EXTRA_TASK_ID)
            ?.takeIf { it.isNotBlank() }
            ?: return
        initialTaskId = taskId
        initialTaskRequestId++
    }

    companion object {
        private const val KEY_PENDING_TASK_ID = "state_pending_task_id"
        private const val KEY_REQUEST_ID = "state_pending_task_request_id"
    }
}
