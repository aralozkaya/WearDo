package org.aralozkaya.weardo.e2e.harness

import android.content.Intent
import androidx.wear.remote.interactions.RemoteActivityHelper
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardo.shared.sync.WearDataLayerCodec
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import org.aralozkaya.weardo.shared.sync.WearNodeInfo
import org.aralozkaya.weardo.shared.sync.WearSyncConfigPayload
import org.aralozkaya.weardo.shared.sync.WearSyncRequestPayload
import org.aralozkaya.weardo.shared.sync.WearTaskMutationPayload
import org.aralozkaya.weardo.shared.sync.WearTaskMutationReceipt
import org.aralozkaya.weardo.shared.sync.WearTasksSnapshotPayload
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Thread-safe deterministic in-memory test double for Wearable Data Layer (`NodeClient`, `CapabilityClient`,
 * `DataClient`/`MessageClient` on [WearDataLayerContract] paths, and `RemoteActivityHelper`).
 */
class FakeWearDataLayerHarness {

    data class WearNode(
        val id: String,
        val displayName: String,
        val isNearby: Boolean = true,
        val capabilities: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    )

    data class TransmittedPayload(
        val targetNodeId: String?,
        val path: String,
        val payload: ByteArray,
    )

    data class RemoteInstallAttempt(
        val targetNodeId: String?,
        val intent: Intent,
    )

    var mutationReceiver: (suspend (String) -> Boolean)? = null
    var mutationReceiptReceiver: (suspend (String) -> WearTaskMutationReceipt?)? = null
    private val nodes = ConcurrentHashMap<String, WearNode>()
    private val latestDataItems = ConcurrentHashMap<String, ByteArray>()
    private val _sentPayloads = CopyOnWriteArrayList<TransmittedPayload>()
    private val _remoteInstallAttempts = CopyOnWriteArrayList<RemoteInstallAttempt>()
    private val messageListeners = CopyOnWriteArrayList<(TransmittedPayload) -> Unit>()

    @Volatile
    var capabilityClientException: Exception? = null

    @Volatile
    var remoteIntentExceptionMessage: String? = null

    val sentPayloads: List<TransmittedPayload> get() = _sentPayloads.toList()
    val remoteInstallAttempts: List<RemoteInstallAttempt> get() = _remoteInstallAttempts.toList()

    fun reset() {
        mutationReceiver = null
        mutationReceiptReceiver = null
        nodes.clear()
        latestDataItems.clear()
        _sentPayloads.clear()
        _remoteInstallAttempts.clear()
        messageListeners.clear()
        capabilityClientException = null
        remoteIntentExceptionMessage = null
    }

    fun addNode(
        id: String,
        displayName: String = "Pixel Watch",
        isNearby: Boolean = true,
        watchAppInstalled: Boolean = false,
    ): WearNode {
        val caps = ConcurrentHashMap.newKeySet<String>()
        if (watchAppInstalled) {
            caps += WearDataLayerContract.CAPABILITY_WATCH_INSTALLED
        }
        val node = WearNode(id = id, displayName = displayName, isNearby = isNearby, capabilities = caps)
        nodes[id] = node
        return node
    }

    fun removeNode(id: String) {
        nodes.remove(id)
    }

    fun setWatchInstalled(nodeId: String, installed: Boolean) {
        val node = nodes[nodeId] ?: return
        if (installed) {
            node.capabilities += WearDataLayerContract.CAPABILITY_WATCH_INSTALLED
        } else {
            node.capabilities -= WearDataLayerContract.CAPABILITY_WATCH_INSTALLED
        }
    }

    fun connectedNodes(): List<WearNode> {
        capabilityClientException?.let { throw it }
        return nodes.values.toList()
    }

    fun nodesWithCapability(capability: String): List<WearNode> {
        capabilityClientException?.let { throw it }
        return nodes.values.filter { capability in it.capabilities }
    }

    fun putDataItem(path: String, payload: ByteArray) {
        latestDataItems[path] = payload.copyOf()
        val item = TransmittedPayload(targetNodeId = null, path = path, payload = payload.copyOf())
        _sentPayloads += item
        messageListeners.forEach { it(item) }
    }

    fun sendMessage(targetNodeId: String, path: String, payload: ByteArray): Boolean {
        if (!nodes.containsKey(targetNodeId)) return false
        val item = TransmittedPayload(targetNodeId = targetNodeId, path = path, payload = payload.copyOf())
        _sentPayloads += item
        messageListeners.forEach { it(item) }
        return true
    }

    fun sendBroadcastMessage(path: String, payload: ByteArray): Int {
        var delivered = 0
        for (nodeId in nodes.keys) {
            if (sendMessage(nodeId, path, payload)) {
                delivered++
            }
        }
        return delivered
    }

    fun getLatestDataItem(path: String): ByteArray? = latestDataItems[path]?.copyOf()

    fun replyToSyncRequests(snapshot: WearTasksSnapshotPayload) {
        addMessageListener { packet ->
            if (packet.path == WearDataLayerContract.PATH_SYNC_REQUEST) {
                val request = WearDataLayerCodec.decodeSyncRequest(packet.payload.decodeToString())
                val reply = snapshot.copy(requestId = request.requestId)
                putDataItem(WearDataLayerContract.PATH_TASKS_SNAPSHOT, WearDataLayerCodec.encodeTasksSnapshot(reply).encodeToByteArray())
            }
        }
    }

    fun addMessageListener(listener: (TransmittedPayload) -> Unit) {
        messageListeners += listener
    }

    fun removeMessageListener(listener: (TransmittedPayload) -> Unit) {
        messageListeners -= listener
    }

    fun startRemoteActivity(targetNodeId: String?, intent: Intent) {
        remoteIntentExceptionMessage?.let { msg ->
            throw RemoteActivityHelper.RemoteIntentException(msg)
        }
        _remoteInstallAttempts += RemoteInstallAttempt(targetNodeId = targetNodeId, intent = Intent(intent))
    }

    fun asWearDataLayerClient(): WearDataLayerClient = object : WearDataLayerClient {
        override suspend fun isWatchAppInstalled(): Boolean =
            nodesWithCapability(WearDataLayerContract.CAPABILITY_WATCH_INSTALLED).isNotEmpty()

        override suspend fun getConnectedNodes(): List<WearNodeInfo> =
            connectedNodes().map { node ->
                WearNodeInfo(id = node.id, displayName = node.displayName, isNearby = node.isNearby)
            }

        override suspend fun pushSyncConfig(config: SyncConfig): Boolean {
            val json = WearDataLayerCodec.encodeSyncConfig(WearSyncConfigPayload.fromSyncConfig(config))
            putDataItem(WearDataLayerContract.PATH_SYNC_CONFIG, json.toByteArray(StandardCharsets.UTF_8))
            return true
        }

        override suspend fun readLatestSyncConfig(): SyncConfig? {
            val bytes = getLatestDataItem(WearDataLayerContract.PATH_SYNC_CONFIG) ?: return null
            return WearDataLayerCodec.decodeSyncConfig(bytes.toString(StandardCharsets.UTF_8)).toSyncConfig()
        }

        override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean {
            val json = WearDataLayerCodec.encodeTasksSnapshot(snapshot)
            putDataItem(WearDataLayerContract.PATH_TASKS_SNAPSHOT, json.toByteArray(StandardCharsets.UTF_8))
            return true
        }

        override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? {
            val bytes = getLatestDataItem(WearDataLayerContract.PATH_TASKS_SNAPSHOT) ?: return null
            return WearDataLayerCodec.decodeTasksSnapshot(bytes.toString(StandardCharsets.UTF_8))
        }

        override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int {
            val bytes = WearDataLayerCodec.encodeSyncRequest(request).toByteArray(StandardCharsets.UTF_8)
            return if (sendMessage(nodeId, WearDataLayerContract.PATH_SYNC_REQUEST, bytes)) 1 else 0
        }

        override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int =
            if (sendTaskMutationWithReceipt(nodeId, mutation) != null) 1 else 0

        override suspend fun sendTaskMutationWithReceipt(
            nodeId: String,
            mutation: WearTaskMutationPayload,
        ): WearTaskMutationReceipt? {
            val bytes = WearDataLayerCodec.encodeTaskMutation(mutation).toByteArray(StandardCharsets.UTF_8)
            if (!nodes.containsKey(nodeId)) return null
            _sentPayloads += TransmittedPayload(nodeId, WearDataLayerContract.PATH_TASK_MUTATION, bytes)
            val rawJson = bytes.toString(StandardCharsets.UTF_8)
            val receiptReceiver = mutationReceiptReceiver
            if (receiptReceiver != null) {
                return receiptReceiver(rawJson)?.takeIf { it.matchesRequest(mutation) }
            }
            if (mutationReceiver?.invoke(rawJson) != true) return null
            return WearTaskMutationReceipt(
                operation = mutation.operation,
                taskId = mutation.taskId,
                taskUid = mutation.taskUid,
                collectionId = mutation.collectionId,
                mutationSeqId = mutation.mutationSeqId,
                committedCollectionId = mutation.collectionId.takeIf { it.isNotBlank() && it != "local" },
                committedRemoteHref = mutation.task?.remoteHref?.takeIf { it.isNotBlank() },
                committedEtag = mutation.expectedEtag?.takeIf { it.isNotBlank() },
            )
        }
    }
}
