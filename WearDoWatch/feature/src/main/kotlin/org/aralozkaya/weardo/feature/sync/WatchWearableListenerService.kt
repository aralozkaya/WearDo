package org.aralozkaya.weardo.feature.sync

import android.content.Context
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import org.aralozkaya.weardo.feature.di.WearDoWatchContainer
import org.aralozkaya.weardo.feature.di.WearDoWatchRuntime
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import java.nio.charset.StandardCharsets

class WatchWearableListenerService : WearableListenerService() {
    override fun onRequest(nodeId: String, path: String, request: ByteArray): com.google.android.gms.tasks.Task<ByteArray> =
        com.google.android.gms.tasks.Tasks.forResult(
            if (path == WearDataLayerContract.PATH_WATCH_PING && request.size == 16) request else byteArrayOf(),
        )

    private data class PendingDataUpdate(
        val path: String,
        val inlineJson: String?,
        val asset: Asset?,
        val sourceNodeId: String?,
    )

    private val queueLock = Any()
    private var lastJob: Job? = null

    internal var assetPayloadReader: suspend (Context, Asset) -> String? = ::defaultReadAssetPayload

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val updates = mutableListOf<PendingDataUpdate>()
        for (event in dataEvents) {
            if (event.type != DataEvent.TYPE_CHANGED) continue
            val path = event.dataItem.uri.path ?: continue
            if (path != WearDataLayerContract.PATH_SYNC_CONFIG &&
                path != WearDataLayerContract.PATH_TASKS_SNAPSHOT
            ) {
                continue
            }
            val dataMap = runCatching {
                DataMapItem.fromDataItem(event.dataItem).dataMap
            }.getOrNull() ?: continue
            val asset = dataMap.getAsset(KEY_JSON_ASSET)
            val inlineJson = if (asset == null) dataMap.getString(KEY_JSON) else null
            if (asset == null && inlineJson == null) continue
            updates += PendingDataUpdate(
                path = path,
                inlineJson = inlineJson,
                asset = asset,
                sourceNodeId = event.dataItem.uri.host,
            )
        }
        if (updates.isEmpty()) return

        val container = WearDoWatchRuntime.resolve(applicationContext) ?: return
        enqueueWork(container) {
            for (update in updates) {
                val payload = try {
                    update.inlineJson ?: update.asset?.let { asset ->
                        assetPayloadReader(applicationContext, asset)
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    null
                }
                if (payload.isNullOrBlank()) continue
                dispatch(container, update.path, payload, update.sourceNodeId)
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
        private const val KEY_JSON_ASSET = "json_asset"

        private suspend fun defaultReadAssetPayload(context: Context, asset: Asset): String? {
            val fdResult = Wearable.getDataClient(context).getFdForAsset(asset).await()
            return try {
                fdResult.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            } finally {
                fdResult.release()
            }
        }
    }
}
