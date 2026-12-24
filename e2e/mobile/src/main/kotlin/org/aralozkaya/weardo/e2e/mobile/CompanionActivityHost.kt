package org.aralozkaya.weardo.e2e.mobile

import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import org.aralozkaya.weardocompanion.feature.di.WearDoAppContainer
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp
import org.aralozkaya.weardocompanion.feature.ui.settings.SettingsActivity
import org.aralozkaya.weardocompanion.feature.ui.settings.SettingsActivityContent
import org.aralozkaya.weardocompanion.feature.ui.setup.SyncSetupActivity
import org.aralozkaya.weardocompanion.feature.ui.setup.SyncSetupActivityContent

/** Robolectric records startActivity without opening the destination in the Compose test window. */
@Composable
fun CompanionActivityHost(container: WearDoAppContainer) {
    val base = LocalContext.current
    var destination by remember { mutableStateOf<String?>(null) }
    val context = remember(base) {
        object : ContextWrapper(base) {
            override fun startActivity(intent: Intent) {
                when (val target = intent.component?.className) {
                    SettingsActivity::class.java.name, SyncSetupActivity::class.java.name -> destination = target
                    else -> super.startActivity(intent)
                }
            }
        }
    }
    when (destination) {
        SettingsActivity::class.java.name -> SettingsActivityContent(container) { destination = null }
        SyncSetupActivity::class.java.name -> SyncSetupActivityContent(container) { destination = null }
        else -> CompositionLocalProvider(LocalContext provides context) {
            WearDoCompanionApp(container = container, autoCheckWatchInstallOnStart = false)
        }
    }
}
