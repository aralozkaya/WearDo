package org.aralozkaya.weardocompanion

import android.app.Application
import kotlinx.coroutines.Dispatchers
import org.aralozkaya.weardo.shared.sync.WearDoSyncRuntime
import org.aralozkaya.weardocompanion.feature.alerts.NotificationChannels
import org.aralozkaya.weardocompanion.feature.di.DefaultWearDoAppContainer
import org.aralozkaya.weardocompanion.feature.di.WearDoAppContainer
import org.aralozkaya.weardocompanion.feature.di.WearDoContainerProvider
import org.aralozkaya.weardocompanion.feature.di.WearDoReminderRuntime

class WearDoCompanionApplication : Application(), WearDoContainerProvider {
    override val wearDoContainer: WearDoAppContainer by lazy {
        DefaultWearDoAppContainer(
            context = this,
            ioDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Main.immediate,
        )
    }

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.ensureChannels(this)
        org.aralozkaya.weardocompanion.feature.widgets.PhoneWidgets.observeIfInstalled(this, wearDoContainer)
        WearDoSyncRuntime.coordinatorProvider = { context ->
            val app = context.applicationContext as? WearDoContainerProvider
            app?.wearDoContainer?.syncCoordinator ?: wearDoContainer.syncCoordinator
        }
        WearDoReminderRuntime.containerProvider = { context ->
            val app = context.applicationContext as? WearDoContainerProvider
            app?.wearDoContainer ?: wearDoContainer
        }
    }
}
