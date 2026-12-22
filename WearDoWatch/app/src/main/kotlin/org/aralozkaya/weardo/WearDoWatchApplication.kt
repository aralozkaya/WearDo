package org.aralozkaya.weardo

import android.app.Application
import kotlinx.coroutines.Dispatchers
import org.aralozkaya.weardo.feature.alerts.WatchNotificationChannels
import org.aralozkaya.weardo.feature.di.DefaultWearDoWatchContainer
import org.aralozkaya.weardo.feature.di.WearDoWatchContainer
import org.aralozkaya.weardo.feature.di.WearDoWatchContainerProvider
import org.aralozkaya.weardo.feature.di.WearDoWatchRuntime
import org.aralozkaya.weardo.shared.sync.WearDoSyncRuntime

class WearDoWatchApplication : Application(), WearDoWatchContainerProvider {
    override val wearDoWatchContainer: WearDoWatchContainer by lazy {
        DefaultWearDoWatchContainer(
            context = this,
            ioDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Main.immediate,
        )
    }

    override fun onCreate() {
        super.onCreate()
        WatchNotificationChannels.ensureChannels(this)
        WearDoSyncRuntime.coordinatorProvider = { context ->
            val app = context.applicationContext as? WearDoWatchContainerProvider
            app?.wearDoWatchContainer?.syncCoordinator ?: wearDoWatchContainer.syncCoordinator
        }
        WearDoWatchRuntime.containerProvider = { context ->
            val app = context.applicationContext as? WearDoWatchContainerProvider
            app?.wearDoWatchContainer ?: wearDoWatchContainer
        }
    }
}
