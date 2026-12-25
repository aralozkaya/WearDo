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
    private var launchSequence by mutableStateOf(0)
    private var initialTaskId by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        window.isNavigationBarContrastEnforced = false
        initialTaskId = intent?.getStringExtra(ReminderAlarmReceiver.EXTRA_TASK_ID)

        val container = (application as WearDoContainerProvider).wearDoContainer
        setContent {
            WearDoCompanionApp(
                container = container,
                initialTaskId = initialTaskId,
                createTask = intent?.action == org.aralozkaya.weardocompanion.feature.widgets.PhoneWidgets.ADD,
                launchSequence = launchSequence,
                showOnboardingIfNeeded = true,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        launchSequence++
        initialTaskId = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_TASK_ID)
    }
}
