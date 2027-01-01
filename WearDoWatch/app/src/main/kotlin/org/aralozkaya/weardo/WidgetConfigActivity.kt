package org.aralozkaya.weardo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.TimeText
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.feature.di.WearDoWatchContainerProvider
import org.aralozkaya.weardo.feature.tiles.WatchTileActions
import org.aralozkaya.weardo.feature.ui.theme.WearDoWatchTheme
import org.aralozkaya.weardo.feature.ui.tiles.WatchWidgetConfigScreen
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.TileLayoutOption

class WidgetConfigActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layoutOption = intent?.getStringExtra(WatchTileActions.EXTRA_TILE_LAYOUT)
            ?.let { runCatching { TileLayoutOption.valueOf(it) }.getOrNull() }
            ?: TileLayoutOption.SIMPLE_TASK_LIST
        val container = (application as WearDoWatchContainerProvider).wearDoWatchContainer

        setContent {
            val appSettings by container.settingsRepository.observeAppSettings()
                .collectAsStateWithLifecycle(initialValue = AppSettings())
            val scope = rememberCoroutineScope()

            WearDoWatchTheme(
                themeMode = appSettings.themeMode,
                useDynamicColor = appSettings.useDynamicColor,
            ) {
                AppScaffold(timeText = { TimeText() }) {
                    WatchWidgetConfigScreen(
                        selectedFilter = appSettings.widgetFilterFor(layoutOption),
                        selectedSortOrder = appSettings.widgetSortOrderFor(layoutOption),
                        onSelectFilter = { filter ->
                            scope.launch(container.ioDispatcher) {
                                container.settingsRepository.updateAppSettings {
                                    it.withWidgetFilter(layoutOption, filter)
                                }
                                container.widgetRefresher.refreshAll()
                            }
                        },
                        onSelectSortOrder = { order ->
                            scope.launch(container.ioDispatcher) {
                                container.settingsRepository.updateAppSettings {
                                    it.withWidgetSortOrder(layoutOption, order)
                                }
                                container.widgetRefresher.refreshAll()
                            }
                        },
                        onDone = { finish() },
                    )
                }
            }
        }
    }
}
