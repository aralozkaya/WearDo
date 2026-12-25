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
    override fun onRequest(nodeId: String, path: String, request: ByteArray): com.google.android.gms.tasks.Task<ByteArray> =
        com.google.android.gms.tasks.Tasks.forResult(
            if (path == WearDataLayerContract.PATH_WATCH_PING && request.size == 16) request else byteArrayOf(),
        )

    private val queueLock = Any()
    private var lastJob: Job? = null

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val updates = mutableListOf<Triple<String, String, String?>>()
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
            updates += Triple(path, json, event.dataItem.uri.host)
        }
        if (updates.isEmpty()) return

        val container = WearDoWatchRuntime.resolve(applicationContext) ?: return
        enqueueWork(container) {
            for ((path, json, sourceNodeId) in updates) {
                dispatch(container, path, json, sourceNodeId)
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
        val sourceNodeId = messageEvent.sourceNodeId
        enqueueWork(container) {
            dispatch(container, path, payload, sourceNodeId)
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
        sourceNodeId: String?,
    ) {
        try {
            when (path) {
                WearDataLayerContract.PATH_SYNC_CONFIG ->
                    container.dataLayerSyncHandler.onSyncConfigReceived(payload)
                WearDataLayerContract.PATH_TASKS_SNAPSHOT ->
                    container.dataLayerSyncHandler.onTasksSnapshotReceived(payload, sourceNodeId)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
        }
    }

    companion object {
        private const val KEY_JSON = "json"
    }
}
