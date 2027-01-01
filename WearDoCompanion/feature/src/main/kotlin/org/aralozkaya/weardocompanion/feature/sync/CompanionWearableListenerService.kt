package org.aralozkaya.weardocompanion.feature.sync

import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.shared.sync.WearDataLayerCodec
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import org.aralozkaya.weardocompanion.feature.di.WearDoAppContainer
import org.aralozkaya.weardocompanion.feature.di.WearDoReminderRuntime
import java.nio.charset.StandardCharsets

class CompanionWearableListenerService : WearableListenerService() {
    private val queueLock = Any()
    private var lastJob: Job? = null

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val updates = mutableListOf<Triple<String, String, String>>()
        for (event in dataEvents) {
            if (event.type != DataEvent.TYPE_CHANGED) continue
            val uri = event.dataItem.uri
            val path = uri.path ?: continue
            if (path != WearDataLayerContract.PATH_TASK_MUTATION &&
                path != WearDataLayerContract.PATH_SYNC_REQUEST
            ) {
                continue
            }
            val json = runCatching {
                DataMapItem.fromDataItem(event.dataItem).dataMap.getString(KEY_JSON)
            }.getOrNull() ?: continue
            val peerId = uri.host?.takeIf { it.isNotBlank() } ?: CompanionDataLayerSyncHandler.DEFAULT_PEER_ID
            updates += Triple(path, json, peerId)
        }
        if (updates.isEmpty()) return

        val container = WearDoReminderRuntime.resolve(applicationContext) ?: return
        enqueueWork(container) {
            for ((path, json, peerId) in updates) {
                dispatch(container, path, json, peerId)
            }
        }
    }

    override fun onRequest(nodeId: String, path: String, request: ByteArray): Task<ByteArray> {
        if (path != WearDataLayerContract.PATH_TASK_MUTATION) return Tasks.forResult(byteArrayOf())
        val container = WearDoReminderRuntime.resolve(applicationContext) ?: return Tasks.forResult(byteArrayOf())
        val result = TaskCompletionSource<ByteArray>()
        val peerId = nodeId.ifBlank { CompanionDataLayerSyncHandler.DEFAULT_PEER_ID }
        // Keep RPCs in the same FIFO as creates and sync requests. Return a structured receipt only after Room commits.
        enqueueWork(container) {
            try {
                val receipt = container.dataLayerSyncHandler.onTaskMutationReceivedWithReceipt(
                    rawJson = request.toString(StandardCharsets.UTF_8),
                    peerId = peerId,
                )
                val responseBytes = receipt?.let {
                    WearDataLayerCodec.encodeTaskMutationReceipt(it).toByteArray(StandardCharsets.UTF_8)
                } ?: byteArrayOf()
                result.trySetResult(responseBytes)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                result.trySetException(
                    t as? Exception ?: IllegalStateException("Relay mutation failed", t),
                )
            }
        }.invokeOnCompletion { failure ->
            if (failure != null) result.trySetException(IllegalStateException("Relay mutation failed", failure))
        }
        return result.task
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        val path = messageEvent.path
        if (path != WearDataLayerContract.PATH_TASK_MUTATION &&
            path != WearDataLayerContract.PATH_SYNC_REQUEST
        ) {
            return
        }
        val payload = String(messageEvent.data, StandardCharsets.UTF_8)
        if (payload.isBlank()) return
        val peerId = messageEvent.sourceNodeId.ifBlank { CompanionDataLayerSyncHandler.DEFAULT_PEER_ID }

        val container = WearDoReminderRuntime.resolve(applicationContext) ?: return
        enqueueWork(container) {
            dispatch(container, path, payload, peerId)
        }
    }

    private fun enqueueWork(
        container: WearDoAppContainer,
        block: suspend () -> Unit,
    ): Job {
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
        return job
    }

    private suspend fun dispatch(
        container: WearDoAppContainer,
        path: String,
        payload: String,
        peerId: String,
    ) {
        try {
            when (path) {
                WearDataLayerContract.PATH_TASK_MUTATION ->
                    container.dataLayerSyncHandler.onTaskMutationReceived(payload, peerId)
                WearDataLayerContract.PATH_SYNC_REQUEST ->
                    container.dataLayerSyncHandler.onSyncRequestReceived(payload)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
        }
    }

    companion object {
        private const val KEY_JSON = "json"
    }
}
