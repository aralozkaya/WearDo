package org.aralozkaya.weardocompanion.feature.alerts

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardocompanion.feature.di.WearDoReminderRuntime

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        val container = WearDoReminderRuntime.resolve(context) ?: return
        val pendingResult = goAsync()
        container.receiverScope.launch(container.ioDispatcher) {
            try {
                NotificationChannels.ensureChannels(context)
                if (container.settingsRepository.getSyncConfig().mode.isCompanionBridgeOnly()) {
                    container.reminderScheduler.syncSchedules(emptyList())
                    return@launch
                }
                val activeTasks = container.taskRepository
                    .observeTasks(TaskFilter(includeCompleted = false))
                    .first()
                container.reminderScheduler.syncSchedules(activeTasks)
            } finally {
                pendingResult?.finish()
            }
        }
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
        )
    }
}
