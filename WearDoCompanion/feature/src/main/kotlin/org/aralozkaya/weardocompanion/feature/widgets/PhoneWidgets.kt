package org.aralozkaya.weardocompanion.feature.widgets

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.shared.data.repository.TaskAction
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.DateTimeUtils
import org.aralozkaya.weardo.shared.model.PriorityStatusUtils
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardocompanion.feature.R
import org.aralozkaya.weardocompanion.feature.alerts.ReminderAlarmReceiver.Companion.EXTRA_TASK_ID
import org.aralozkaya.weardocompanion.feature.di.WearDoAppContainer
import org.aralozkaya.weardocompanion.feature.di.WearDoReminderRuntime
import org.aralozkaya.weardocompanion.feature.ui.theme.phoneColorScheme
import java.time.ZoneId

class OpenTasksWidget : TasksWidgetProvider()
class TodayWidget : TasksWidgetProvider()

private const val COMPLETE = "org.aralozkaya.weardo.widget.COMPLETE"
private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

abstract class TasksWidgetProvider : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = WearDoReminderRuntime.resolve(context) ?: return
        val app = context.applicationContext
        PhoneWidgets.observeIfInstalled(app, container)
        when (intent.action) {
            AppWidgetManager.ACTION_APPWIDGET_UPDATE,
            AppWidgetManager.ACTION_APPWIDGET_OPTIONS_CHANGED,
            COMPLETE -> {
                val pending = goAsync()
                container.receiverScope.launch {
                    try {
                        if (intent.action == COMPLETE) {
                            val id = intent.getStringExtra(EXTRA_TASK_ID) ?: return@launch
                            container.settingsRepository.withAccountScope {
                                val mode = container.settingsRepository.getSyncConfig().mode
                                if (!mode.isCompanionBridgeOnly()) {
                                    container.taskRepository.applyTaskAction(setOf(id), TaskAction.COMPLETE)
                                    if (mode != SyncMode.LOCAL_ONLY) {
                                        container.workScheduler.enqueueImmediateSync(SyncTrigger.LOCAL_MUTATION)
                                    }
                                    container.reminderScheduler.cancelTaskReminders(id)
                                }
                            }
                        }
                        PhoneWidgets.refresh(app, container)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e("PhoneWidgets", "Widget action failed", e)
                    } finally {
                        pending.finish()
                    }
                }
            }
            else -> super.onReceive(context, intent)
        }
    }
}

object PhoneWidgets {
    const val ADD = "org.aralozkaya.weardo.widget.ADD"
    private var observer: Job? = null
    private val providers = listOf(OpenTasksWidget::class.java, TodayWidget::class.java)

    private fun snapshots(container: WearDoAppContainer) = combine(
        container.taskRepository.observeTasks(TaskFilter(includeCompleted = true)),
        container.settingsRepository.observeAppSettings(),
        container.settingsRepository.observeSyncConfig(),
    ) { tasks, settings, config -> WidgetSnapshot(tasks, settings, config.mode) }

    @Synchronized
    fun observeIfInstalled(context: Context, container: WearDoAppContainer) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        if (providers.none { manager.getAppWidgetIds(ComponentName(context, it)).isNotEmpty() }) {
            observer?.cancel()
            observer = null
        } else if (observer?.isActive != true) {
            observer = container.receiverScope.launch {
                try {
                    snapshots(container).collect { publish(context, it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("PhoneWidgets", "Widget observation failed", e)
                }
            }
        }
    }

    internal suspend fun refresh(context: Context, container: WearDoAppContainer) {
        publish(context, snapshots(container).first())
    }

    private fun publish(context: Context, snapshot: WidgetSnapshot) {
        val manager = AppWidgetManager.getInstance(context)
        for (provider in providers) {
            val component = ComponentName(context, provider)
            for (id in manager.getAppWidgetIds(component)) {
                val height = manager.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 200)
                manager.updateAppWidget(id, snapshot.views(context, provider == TodayWidget::class.java, height))
            }
        }
    }
}

internal class WidgetSnapshot(
    private val tasks: List<TodoTask>,
    private val settings: AppSettings,
    private val mode: SyncMode,
) {
    fun views(context: Context, today: Boolean, height: Int): RemoteViews {
        val dark = when (settings.themeMode) {
            ThemeMode.DARK -> true
            ThemeMode.LIGHT -> false
            ThemeMode.SYSTEM -> context.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        }
        val colors = phoneColorScheme(context, dark, settings.useDynamicColor)
        val bridge = mode.isCompanionBridgeOnly()
        val zone = ZoneId.systemDefault()
        val visible = if (bridge) emptyList() else PriorityStatusUtils.filterAndSort(
            tasks, TaskFilter(includeCompleted = false, sortOrder = settings.sortOrder),
        ).filter { !today || DateTimeUtils.isDueToday(it, zoneId = zone) }
        val title = context.getString(if (today) R.string.widget_today else R.string.widget_open_tasks)
        val empty = when {
            bridge -> R.string.widget_bridge
            today -> R.string.widget_empty_today
            else -> R.string.widget_empty
        }
        return RemoteViews(context.packageName, R.layout.phone_widget).apply {
            setInt(R.id.widget_root, "setBackgroundColor", colors.surfaceContainer.toArgb())
            setTextViewText(R.id.widget_title, if (bridge) title else "$title (${visible.size})")
            setTextColor(R.id.widget_title, colors.onSurface.toArgb())
            setOnClickPendingIntent(R.id.widget_root, launch(context))
            setViewVisibility(R.id.widget_add, if (bridge) View.GONE else View.VISIBLE)
            setTextColor(R.id.widget_add, colors.primary.toArgb())
            setOnClickPendingIntent(R.id.widget_add, launch(context, action = PhoneWidgets.ADD))
            setViewVisibility(R.id.widget_empty, if (visible.isEmpty()) View.VISIBLE else View.GONE)
            setTextViewText(R.id.widget_empty, context.getString(empty))
            setTextColor(R.id.widget_empty, colors.onSurfaceVariant.toArgb())
            removeAllViews(R.id.widget_rows)
            for (task in visible.take(((height - 60) / 48).coerceIn(1, 8))) {
                val complete = Intent(context, OpenTasksWidget::class.java).apply {
                    action = COMPLETE
                    identifier = task.id
                    putExtra(EXTRA_TASK_ID, task.id)
                }
                addView(R.id.widget_rows, RemoteViews(context.packageName, R.layout.phone_widget_task).apply {
                    setTextViewText(R.id.widget_task, task.summary)
                    setTextColor(R.id.widget_task, colors.onSurface.toArgb())
                    setTextColor(R.id.widget_check, colors.primary.toArgb())
                    setContentDescription(R.id.widget_check, context.getString(R.string.widget_complete, task.summary))
                    setOnClickPendingIntent(R.id.widget_task, launch(context, task.id))
                    setOnClickPendingIntent(R.id.widget_check, PendingIntent.getBroadcast(context, 0, complete, FLAGS))
                })
            }
        }
    }

    private fun launch(context: Context, id: String? = null, action: String = Intent.ACTION_MAIN): PendingIntent {
        val intent = Intent(action).apply {
            setClassName(context.packageName, "org.aralozkaya.weardocompanion.MainActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            identifier = id
            if (id != null) putExtra(EXTRA_TASK_ID, id)
        }
        return PendingIntent.getActivity(context, 0, intent, FLAGS)
    }
}
