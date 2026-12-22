package org.aralozkaya.weardocompanion.feature.ui.settings

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardocompanion.feature.di.LocalWearDoContainer
import org.aralozkaya.weardocompanion.feature.di.WearDoContainerProvider
import org.aralozkaya.weardocompanion.feature.ui.theme.WearDoTheme

/**
 * Settings is hosted in its own Activity so Android plays the system cross-activity
 * predictive back animation (the same one Pixel system apps use).
 */
class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        window.isNavigationBarContrastEnforced = false
        val container = (application as WearDoContainerProvider).wearDoContainer
        setContent {
            val appSettings by container.settingsRepository.observeAppSettings()
                .collectAsStateWithLifecycle(initialValue = AppSettings())
            androidx.compose.runtime.CompositionLocalProvider(LocalWearDoContainer provides container) {
                WearDoTheme(
                    themeMode = appSettings.themeMode,
                    useDynamicColor = appSettings.useDynamicColor,
                ) {
                    val settingsViewModel: SettingsViewModel = viewModel(
                        factory = viewModelFactory {
                            initializer {
                                SettingsViewModel(
                                    settingsRepository = container.settingsRepository,
                                    taskRepository = container.taskRepository,
                                    icsFileService = container.icsFileService,
                                    reminderScheduler = container.reminderScheduler,
                                    watchInstallCoordinator = container.watchInstallCoordinator,
                                    ioDispatcher = container.ioDispatcher,
                                )
                            }
                        },
                    )
                    val importIcsLauncher = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.OpenDocument(),
                    ) { uri -> if (uri != null) settingsViewModel.importIcs(uri) }
                    val exportIcsLauncher = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.CreateDocument("text/calendar"),
                    ) { uri -> if (uri != null) settingsViewModel.exportIcs(uri) }
                    SettingsScreen(
                        viewModel = settingsViewModel,
                        onRequestImportIcs = {
                            importIcsLauncher.launch(arrayOf("text/calendar", "application/ics", "*/*"))
                        },
                        onRequestExportIcs = { exportIcsLauncher.launch("weardo_tasks.ics") },
                        onNavigateBack = { finish() },
                    )
                }
            }
        }
    }
}