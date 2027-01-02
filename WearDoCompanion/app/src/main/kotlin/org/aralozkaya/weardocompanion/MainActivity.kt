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
    private var pendingCreateTask by mutableStateOf(false)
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
            pendingCreateTask = savedInstanceState.getBoolean(KEY_PENDING_CREATE_TASK, false)
            initialTaskRequestId = savedInstanceState.getLong(KEY_REQUEST_ID, 0L)
        } else {
            handleLaunchIntent(intent)
        }

        val container = (application as WearDoContainerProvider).wearDoContainer
        setContent {
            WearDoCompanionApp(
                container = container,
                initialTaskId = initialTaskId,
                initialTaskRequestId = initialTaskRequestId,
                onInitialTaskConsumed = {
                    initialTaskId = null
                    pendingCreateTask = false
                },
                createTask = pendingCreateTask,
                showOnboardingIfNeeded = true,
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PENDING_TASK_ID, initialTaskId)
        outState.putBoolean(KEY_PENDING_CREATE_TASK, pendingCreateTask)
        outState.putLong(KEY_REQUEST_ID, initialTaskRequestId)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(intent: Intent?) {
        val taskId = intent?.getStringExtra(ReminderAlarmReceiver.EXTRA_TASK_ID)
            ?.takeIf { it.isNotBlank() }
        val isCreate = intent?.action == org.aralozkaya.weardocompanion.feature.widgets.PhoneWidgets.ADD
        if (taskId == null && !isCreate) return
        initialTaskId = taskId
        pendingCreateTask = isCreate && taskId == null
        initialTaskRequestId++
    }

    companion object {
        private const val KEY_PENDING_TASK_ID = "state_pending_task_id"
        private const val KEY_PENDING_CREATE_TASK = "state_pending_create_task"
        private const val KEY_REQUEST_ID = "state_pending_task_request_id"
    }
}
