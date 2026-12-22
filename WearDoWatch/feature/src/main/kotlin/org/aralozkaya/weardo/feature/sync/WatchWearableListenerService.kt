package org.aralozkaya.weardo.feature.sync

import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.feature.di.WearDoWatchContainer
import org.aralozkaya.weardo.feature.di.WearDoWatchRuntime
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import java.nio.charset.StandardCharsets

class WatchWearableListenerService : WearableListenerService() {
    private val queueLock = Any()
    private var lastJob: Job? = null

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val updates = mutableListOf<Pair<String, String>>()
        for (event in dataEvents) {
            if (event.type != DataEvent.TYPE_CHANGED) continue
            val path = event.dataItem.uri.path ?: continue
            if (path != WearDataLayerContract.PATH_SYNC_CONFIG &&
                path != WearDataLayerContract.PATH_TASKS_SNAPSHOT
            ) {
                continue
            }
            val json = runCatching {
                DataMapItem.fromDataItem(event.dataItem).dataMap.getString(KEY_JSON)
            }.getOrNull() ?: continue
            updates += path to json
        }
        if (updates.isEmpty()) return

        val container = WearDoWatchRuntime.resolve(applicationContext) ?: return
        enqueueWork(container) {
            for ((path, json) in updates) {
                dispatch(container, path, json)
            }
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        val path = messageEvent.path
        if (path != WearDataLayerContract.PATH_SYNC_CONFIG &&
            path != WearDataLayerContract.PATH_TASKS_SNAPSHOT
        ) {
            return
        }
        val payload = String(messageEvent.data, StandardCharsets.UTF_8)
        if (payload.isBlank()) return

        val container = WearDoWatchRuntime.resolve(applicationContext) ?: return
        enqueueWork(container) {
            dispatch(container, path, payload)
        }
    }

    private fun enqueueWork(
        container: WearDoWatchContainer,
        block: suspend () -> Unit,
    ) {
        val job = synchronized(queueLock) {
            val previous = lastJob
            val created = container.receiverScope.launch(
                context = container.ioDispatcher,
                start = CoroutineStart.LAZY,
            ) {
                previous?.join()
                block()
            }
            lastJob = created
            created
        }
        job.start()
    }

    private suspend fun dispatch(
        container: WearDoWatchContainer,
        path: String,
        payload: String,
    ) {
        try {
            when (path) {
                WearDataLayerContract.PATH_SYNC_CONFIG ->
                    container.dataLayerSyncHandler.onSyncConfigReceived(payload)
                WearDataLayerContract.PATH_TASKS_SNAPSHOT ->
                    container.dataLayerSyncHandler.onTasksSnapshotReceived(payload)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
        }
    }

    companion object {
        private const val KEY_JSON = "json"
    }
}
