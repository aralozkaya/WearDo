package org.aralozkaya.weardocompanion.feature.ui.setup

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardocompanion.feature.di.LocalWearDoContainer
import org.aralozkaya.weardocompanion.feature.di.WearDoAppContainer
import org.aralozkaya.weardocompanion.feature.di.WearDoContainerProvider
import org.aralozkaya.weardocompanion.feature.ui.theme.WearDoTheme

/** Hosted in its own Activity so Android plays the system cross-activity predictive back animation. */
class SyncSetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        window.isNavigationBarContrastEnforced = false
        val container = (application as WearDoContainerProvider).wearDoContainer
        setContent { SyncSetupActivityContent(container, onNavigateBack = { finish() }) }
    }
}

@Composable
fun SyncSetupActivityContent(container: WearDoAppContainer, onNavigateBack: () -> Unit) {
    val appSettings by container.settingsRepository.observeAppSettings()
        .collectAsStateWithLifecycle(initialValue = AppSettings())
    CompositionLocalProvider(LocalWearDoContainer provides container) {
        WearDoTheme(
            themeMode = appSettings.themeMode,
            useDynamicColor = appSettings.useDynamicColor,
        ) {
            val setupViewModel: SyncSetupViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        SyncSetupViewModel(
                            settingsRepository = container.settingsRepository,
                            taskRepository = container.taskRepository,
                            calDavClient = container.calDavClient,
                            dmfsTasksBridge = container.dmfsTasksBridge,
                            wearDataLayerClient = container.wearDataLayerClient,
                            syncCoordinator = container.syncCoordinator,
                            ioDispatcher = container.ioDispatcher,
                            reminderScheduler = container.reminderScheduler,
                        )
                    }
                },
            )
            SyncSetupScreen(viewModel = setupViewModel, onNavigateBack = onNavigateBack)
        }
    }
}
