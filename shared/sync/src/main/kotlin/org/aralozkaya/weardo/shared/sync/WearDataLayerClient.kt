package org.aralozkaya.weardo.shared.sync

import android.content.Context
import android.net.Uri
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TodoTask
import java.nio.charset.StandardCharsets

@Serializable
data class WearSyncConfigPayload(
    val mode: SyncMode,
    val serverUrl: String,
    val username: String,
    val password: String,
    val selectedCollectionUrls: List<String> = emptyList(),
    val periodicIntervalMinutes: Int = 30,
    val periodicSyncEnabled: Boolean = true,
    val relayFallbackEnabled: Boolean = true,
    val pushedAtEpochMs: Long,
) {
    fun toSyncConfig(): SyncConfig = SyncConfig(
        mode = mode,
        serverUrl = serverUrl,
        username = username,
        password = password,
        selectedCollectionUrls = selectedCollectionUrls,
        periodicIntervalMinutes = periodicIntervalMinutes,
        periodicSyncEnabled = periodicSyncEnabled,
        relayFallbackEnabled = relayFallbackEnabled,
    )

    companion object {
        fun fromSyncConfig(config: SyncConfig, pushedAtEpochMs: Long = System.currentTimeMillis()): WearSyncConfigPayload =
            WearSyncConfigPayload(
                mode = config.mode,
                serverUrl = config.serverUrl,
                username = config.username,
                password = "",
                selectedCollectionUrls = config.selectedCollectionUrls,
                periodicIntervalMinutes = config.periodicIntervalMinutes,
                periodicSyncEnabled = config.periodicSyncEnabled,
                relayFallbackEnabled = config.relayFallbackEnabled,
                pushedAtEpochMs = pushedAtEpochMs,
            )
    }
}

@Serializable
data class WearSyncRequestPayload(
    val trigger: SyncTrigger,
    val requestedAtEpochMs: Long,
    val collectionUrl: String? = null,
)

@Serializable
data class WearTasksSnapshotPayload(
    val tasks: List<TodoTask>,
    val directories: List<CalDavDirectory> = emptyList(),
    val generatedAtEpochMs: Long,
    // Legacy snapshots do not establish which collections are complete.
    val completeCollectionIds: Set<String> = emptySet(),
)

@Serializable
data class WearTaskMutationPayload(
    val operation: String,
    val taskId: String,
    val taskUid: String,
    val collectionId: String,
    val task: TodoTask? = null,
    val expectedEtag: String? = null,
    val createdAtEpochMs: Long,
)

data class WearNodeInfo(
    val id: String,
    val displayName: String,
    val isNearby: Boolean,
)

interface WearDataLayerClient {
    suspend fun isWatchAppInstalled(): Boolean
    suspend fun getConnectedNodes(): List<WearNodeInfo>
    suspend fun pushSyncConfig(config: SyncConfig): Boolean
    suspend fun clearSyncConfig(): Boolean = true
    suspend fun readLatestSyncConfig(): SyncConfig?
    suspend fun publishTasksSnapshot(tasks: List<TodoTask>, directories: List<CalDavDirectory>): Boolean
    suspend fun readLatestTasksSnapshot(): WearTasksSnapshotPayload?
    suspend fun sendSyncRequest(request: WearSyncRequestPayload): Int
    suspend fun sendTaskMutation(mutation: WearTaskMutationPayload): Int
}

object WearDataLayerCodec {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encodeSyncConfig(payload: WearSyncConfigPayload): String = json.encodeToString(payload)
    fun decodeSyncConfig(raw: String): WearSyncConfigPayload = json.decodeFromString(raw)

    fun encodeSyncRequest(payload: WearSyncRequestPayload): String = json.encodeToString(payload)
    fun decodeSyncRequest(raw: String): WearSyncRequestPayload = json.decodeFromString(raw)

    fun encodeTasksSnapshot(payload: WearTasksSnapshotPayload): String = json.encodeToString(payload)
    fun decodeTasksSnapshot(raw: String): WearTasksSnapshotPayload = json.decodeFromString(raw)

    fun encodeTaskMutation(payload: WearTaskMutationPayload): String = json.encodeToString(payload)
    fun decodeTaskMutation(raw: String): WearTaskMutationPayload = json.decodeFromString(raw)
}

class PlayServicesWearDataLayerClient(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher,
) : WearDataLayerClient {
    private val appContext = context.applicationContext

    override suspend fun isWatchAppInstalled(): Boolean = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = false) {
            val info = Wearable.getCapabilityClient(appContext)
                .getCapability(WearDataLayerContract.CAPABILITY_WATCH_INSTALLED, CapabilityClient.FILTER_REACHABLE)
                .await()
            info.nodes.isNotEmpty()
        }
    }

    override suspend fun getConnectedNodes(): List<WearNodeInfo> = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = emptyList()) {
            Wearable.getNodeClient(appContext).connectedNodes.await().map { node ->
                WearNodeInfo(
                    id = node.id,
                    displayName = node.displayName,
                    isNearby = node.isNearby,
                )
            }
        }
    }

    override suspend fun pushSyncConfig(config: SyncConfig): Boolean = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = false) {
            val payload = WearSyncConfigPayload.fromSyncConfig(config)
            val jsonString = WearDataLayerCodec.encodeSyncConfig(payload)
            putJsonDataItem(WearDataLayerContract.PATH_SYNC_CONFIG, jsonString, payload.pushedAtEpochMs)
            true
        }
    }

    override suspend fun clearSyncConfig(): Boolean = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = false) {
            val localId = Wearable.getNodeClient(appContext).localNode.await().id
            Wearable.getDataClient(appContext)
                .deleteDataItems(Uri.parse("wear://$localId${WearDataLayerContract.PATH_SYNC_CONFIG}"))
                .await()
            true
        }
    }

    override suspend fun readLatestSyncConfig(): SyncConfig? = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = null) {
            val raw = readJsonDataItem(WearDataLayerContract.PATH_SYNC_CONFIG) ?: return@runSafeDataLayer null
            WearDataLayerCodec.decodeSyncConfig(raw).toSyncConfig()
        }
    }

    override suspend fun publishTasksSnapshot(
        tasks: List<TodoTask>,
        directories: List<CalDavDirectory>,
    ): Boolean = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = false) {
            val now = System.currentTimeMillis()
            val payload = WearTasksSnapshotPayload(
                tasks = tasks,
                directories = directories,
                generatedAtEpochMs = now,
                completeCollectionIds = tasks.mapTo(mutableSetOf()) { it.collectionId.ifBlank { "local" } } +
                    directories.map { it.url },
            )
            val jsonString = WearDataLayerCodec.encodeTasksSnapshot(payload)
            putJsonDataItem(WearDataLayerContract.PATH_TASKS_SNAPSHOT, jsonString, now)
            true
        }
    }

    override suspend fun readLatestTasksSnapshot(): WearTasksSnapshotPayload? = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = null) {
            val peer = getConnectedNodes().singleOrNull() ?: return@runSafeDataLayer null
            val raw = readJsonDataItem(WearDataLayerContract.PATH_TASKS_SNAPSHOT, peer.id) ?: return@runSafeDataLayer null
            WearDataLayerCodec.decodeTasksSnapshot(raw)
        }
    }

    override suspend fun sendSyncRequest(request: WearSyncRequestPayload): Int = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = 0) {
            val bytes = WearDataLayerCodec.encodeSyncRequest(request).toByteArray(StandardCharsets.UTF_8)
            sendMessageToAllConnectedNodes(WearDataLayerContract.PATH_SYNC_REQUEST, bytes)
        }
    }

    override suspend fun sendTaskMutation(mutation: WearTaskMutationPayload): Int = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = 0) {
            val bytes = WearDataLayerCodec.encodeTaskMutation(mutation).toByteArray(StandardCharsets.UTF_8)
            sendMessageToAllConnectedNodes(WearDataLayerContract.PATH_TASK_MUTATION, bytes)
        }
    }

    private suspend fun putJsonDataItem(path: String, jsonString: String, timestampMs: Long) {
        val bytes = jsonString.toByteArray(StandardCharsets.UTF_8)
        val useAsset = shouldUseAsset(bytes.size)
        val request = PutDataMapRequest.create(path).apply {
            if (useAsset) {
                dataMap.remove(KEY_JSON)
                dataMap.putAsset(KEY_JSON_ASSET, Asset.createFromBytes(bytes))
            } else {
                dataMap.remove(KEY_JSON_ASSET)
                dataMap.putString(KEY_JSON, jsonString)
            }
            dataMap.putLong(KEY_TIMESTAMP, timestampMs)
        }.asPutDataRequest().setUrgent()
        Wearable.getDataClient(appContext).putDataItem(request).await()
    }

    private suspend fun readJsonDataItem(path: String, nodeId: String = "*"): String? {
        val buffer = Wearable.getDataClient(appContext)
            .getDataItems(Uri.parse("wear://$nodeId$path"))
            .await()
        var latestTimestamp = Long.MIN_VALUE
        var latestJson: String? = null
        var latestAsset: Asset? = null
        try {
            for (item in buffer) {
                val map = DataMapItem.fromDataItem(item).dataMap
                val candidateAsset = map.getAsset(KEY_JSON_ASSET)
                val candidateJson = map.getString(KEY_JSON)
                val ts = map.getLong(KEY_TIMESTAMP, 0L)
                if ((candidateAsset != null || candidateJson != null) && ts >= latestTimestamp) {
                    latestTimestamp = ts
                    latestAsset = candidateAsset
                    latestJson = if (candidateAsset != null) null else candidateJson
                }
            }
        } finally {
            buffer.release()
        }
        val asset = latestAsset ?: return latestJson
        val fdResult = Wearable.getDataClient(appContext).getFdForAsset(asset).await()
        return fdResult.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    private suspend fun sendMessageToAllConnectedNodes(path: String, bytes: ByteArray): Int {
        val nodes = Wearable.getNodeClient(appContext).connectedNodes.await()
        val messageClient = Wearable.getMessageClient(appContext)
        var delivered = 0
        for (node in nodes) {
            try {
                messageClient.sendMessage(node.id, path, bytes).await()
                delivered++
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                // Skip unreachable node and continue delivering to remaining nodes.
            }
        }
        return delivered
    }

    private inline fun <T> runSafeDataLayer(defaultValue: T, block: () -> T): T {
        return try {
            block()
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: ApiException) {
            defaultValue
        } catch (_: SecurityException) {
            defaultValue
        } catch (_: IllegalStateException) {
            defaultValue
        } catch (_: Exception) {
            defaultValue
        }
    }

    companion object {
        private const val KEY_JSON = "json"
        private const val KEY_JSON_ASSET = "json_asset"
        private const val KEY_TIMESTAMP = "timestamp"
        internal const val ASSET_THRESHOLD_BYTES = 48 * 1024

        internal fun shouldUseAsset(byteSize: Int): Boolean = byteSize > ASSET_THRESHOLD_BYTES
    }
}
