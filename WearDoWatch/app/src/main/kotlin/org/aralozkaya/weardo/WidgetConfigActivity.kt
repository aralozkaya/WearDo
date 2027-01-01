package org.aralozkaya.weardo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.TimeText
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.aralozkaya.weardo.feature.di.WearDoWatchContainerProvider
import org.aralozkaya.weardo.feature.tiles.WatchTileActions
import org.aralozkaya.weardo.feature.ui.theme.WearDoWatchTheme
import org.aralozkaya.weardo.feature.ui.tiles.WatchWidgetConfigScreen
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
import org.aralozkaya.weardo.shared.model.TileLayoutOption

class WidgetConfigActivity : ComponentActivity() {
    private val queueLock = Any()
    private var inFlightWrites = 0
    private var pendingFinish = false

    private var pendingFinishUi by mutableStateOf(false)
    private var errorMessage by mutableStateOf<String?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layoutOption = intent?.getStringExtra(WatchTileActions.EXTRA_TILE_LAYOUT)
            ?.let { runCatching { TileLayoutOption.valueOf(it) }.getOrNull() }
            ?: TileLayoutOption.SIMPLE_TASK_LIST
        val container = (application as WearDoWatchContainerProvider).wearDoWatchContainer

        fun enqueueUpdate(transform: (AppSettings) -> AppSettings) {
            synchronized(queueLock) {
                inFlightWrites++
            }
            val completion = container.widgetConfigUpdateQueue.enqueue {
                container.settingsRepository.updateAppSettings(transform)
                container.widgetRefresher.refreshAll()
            }
            completion.invokeOnCompletion {
                val failure = if (completion.isCancelled) null else completion.getCompleted()
                val failedMessage = failure?.let {
                    ErrorMessageFormatter.fromThrowable(it, "Failed to save widget settings.")
                }
                val shouldFinish: Boolean
                val stillWaitingToFinish: Boolean
                synchronized(queueLock) {
                    inFlightWrites = (inFlightWrites - 1).coerceAtLeast(0)
                    if (failedMessage != null) {
                        pendingFinish = false
                    }
                    shouldFinish = inFlightWrites == 0 && pendingFinish && failedMessage == null
                    if (shouldFinish) {
                        pendingFinish = false
                    }
                    stillWaitingToFinish = pendingFinish
                }
                runOnUiThread {
                    pendingFinishUi = stillWaitingToFinish
                    if (failedMessage != null) {
                        errorMessage = failedMessage
                    } else if (shouldFinish && !isFinishing && !isDestroyed) {
                        finish()
                    }
                }
            }
        }

        setContent {
            val appSettings by container.settingsRepository.observeAppSettings()
                .collectAsStateWithLifecycle(initialValue = AppSettings())

            WearDoWatchTheme(
                themeMode = appSettings.themeMode,
                useDynamicColor = appSettings.useDynamicColor,
            ) {
                AppScaffold(timeText = { TimeText() }) {
                    WatchWidgetConfigScreen(
                        selectedFilter = appSettings.widgetFilterFor(layoutOption),
                        selectedSortOrder = appSettings.widgetSortOrderFor(layoutOption),
                        onSelectFilter = { filter ->
                            enqueueUpdate { it.withWidgetFilter(layoutOption, filter) }
                        },
                        onSelectSortOrder = { order ->
                            enqueueUpdate { it.withWidgetSortOrder(layoutOption, order) }
                        },
                        onDone = {
                            val finishNow = synchronized(queueLock) {
                                if (inFlightWrites == 0) {
                                    true
                                } else {
                                    pendingFinish = true
                                    false
                                }
                            }
                            if (finishNow) {
                                finish()
                            } else {
                                pendingFinishUi = true
                            }
                        },
                        isSaving = pendingFinishUi,
                        errorMessage = errorMessage,
                        onDismissError = { errorMessage = null },
                    )
                }
            }
        }
    }
}
