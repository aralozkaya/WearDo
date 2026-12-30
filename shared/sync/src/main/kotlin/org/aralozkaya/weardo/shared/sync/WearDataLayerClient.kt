package org.aralozkaya.weardo.shared.sync

import android.content.Context
import kotlinx.coroutines.flow.first
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.TaskFilter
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
    val relayFallbackEnabled: Boolean = false,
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
    val requestId: String? = null,
)

@Serializable
data class WearTasksSnapshotPayload(
    val tasks: List<TodoTask>,
    val directories: List<CalDavDirectory> = emptyList(),
    val generatedAtEpochMs: Long,
    // Legacy snapshots do not establish which collections are complete.
    val completeCollectionIds: Set<String> = emptySet(),
    val requestId: String? = null,
    val fullDavx5Inventory: Boolean = false,
    // False when the provider's absolute alarm rows could not be read. Legacy snapshots default to readable.
    val alarmsReadable: Boolean = true,
    // Tasks whose absolute reminders are absent from provider evidence rather than authoritatively empty:
    // inactive tasks have no scheduled alarm rows. Failed repairs are also marked individually.
    val absoluteRemindersUnverified: Set<WearTaskRef> = emptySet(),
) {
    private fun incomplete(task: TodoTask): Boolean =
        !alarmsReadable || WearTaskRef.of(task) in absoluteRemindersUnverified ||
            (fullDavx5Inventory && !ReminderTriggerCalculator.isTaskEligibleForReminders(task))

    internal fun hasUnverifiedActiveReminders(task: TodoTask): Boolean =
        incomplete(task) && ReminderTriggerCalculator.isTaskEligibleForReminders(task)

    fun reflects(local: TodoTask, remote: TodoTask, mutationCommitted: Boolean = false): Boolean {
        val verified = !incomplete(remote)
        // An active task needs positive alarm evidence before retiring a reminder edit.
        if (!verified && (!mutationCommitted || hasUnverifiedActiveReminders(remote))) return false
        return TaskSnapshotMatcher.isTaskReflectedInSnapshot(local, remote, absoluteRemindersVerified = verified)
    }

    suspend fun tasksForReconciliation(repository: TaskRepository): List<TodoTask> {
        if (tasks.none(::incomplete)) return tasks
        val cached = repository.observeTasks(TaskFilter(includeCompleted = true)).first().associateBy(WearTaskRef::of)
        return tasks.map { retainAbsoluteReminders(it, cached[WearTaskRef.of(it)]) }
    }

    internal fun retainAbsoluteReminders(remote: TodoTask, cached: TodoTask?): TodoTask {
        if (!incomplete(remote) || cached == null) return remote
        if (cached.remoteHref != null && cached.remoteHref != remote.remoteHref) return remote
        val missing = remote.missingAbsoluteReminders(cached)
        return if (missing.isEmpty()) remote else remote.copy(reminders = remote.reminders + missing)
    }
}

@Serializable
data class WearTaskRef(
    val collectionId: String,
    val uid: String,
    val recurrenceId: String = "",
) {
    companion object {
        fun of(task: TodoTask): WearTaskRef =
            WearTaskRef(task.collectionId.ifBlank { "local" }, task.uid, task.recurrenceId.orEmpty())
    }
}

@Serializable
data class WearTaskMutationPayload(
    val operation: String,
    val taskId: String,
    val taskUid: String,
    val collectionId: String,
    val task: TodoTask? = null,
    val expectedEtag: String? = null,
    val createdAtEpochMs: Long,
    val mutationSeqId: Long? = null,
)

@Serializable
data class WearTaskMutationReceipt(
    val operation: String,
    val taskId: String,
    val taskUid: String,
    val collectionId: String,
    val mutationSeqId: Long? = null,
    val committedCollectionId: String? = null,
    val committedRemoteHref: String? = null,
    val committedEtag: String? = null,
    val conflict: Boolean = false,
    val conflictReason: String? = null,
) {
    fun matchesRequest(request: WearTaskMutationPayload): Boolean =
        operation == request.operation &&
            taskId == request.taskId &&
            taskUid == request.taskUid &&
            collectionId == request.collectionId &&
            mutationSeqId == request.mutationSeqId
}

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
    suspend fun clearTasksSnapshot(): Boolean = true
    suspend fun publishTasksSnapshot(
        tasks: List<TodoTask>, directories: List<CalDavDirectory>, completeCollectionIds: Set<String>,
        requestId: String? = null,
        fullDavx5Inventory: Boolean = false,
    ): Boolean = publishTasksSnapshot(
        WearTasksSnapshotPayload(tasks, directories, System.currentTimeMillis(), completeCollectionIds, requestId, fullDavx5Inventory),
    )
    suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean
    suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload?
    suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int
    /** A mutation succeeds only after the selected peer confirms processing this exact mutation. */
    suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int
    suspend fun sendTaskMutationWithReceipt(
        nodeId: String,
        mutation: WearTaskMutationPayload,
    ): WearTaskMutationReceipt? {
        if (sendTaskMutation(nodeId, mutation) != 1) return null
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

    fun encodeTaskMutationReceipt(receipt: WearTaskMutationReceipt): String = json.encodeToString(receipt)
    fun decodeTaskMutationReceipt(raw: String): WearTaskMutationReceipt = json.decodeFromString(raw)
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

    override suspend fun clearSyncConfig(): Boolean = clearLocalItem(WearDataLayerContract.PATH_SYNC_CONFIG)

    override suspend fun clearTasksSnapshot(): Boolean = clearLocalItem(WearDataLayerContract.PATH_TASKS_SNAPSHOT)

    private suspend fun clearLocalItem(path: String): Boolean = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = false) {
            val localId = Wearable.getNodeClient(appContext).localNode.await().id
            Wearable.getDataClient(appContext)
                .deleteDataItems(Uri.parse("wear://$localId$path"))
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

    override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = false) {
            val now = System.currentTimeMillis()
            val payload = snapshot.copy(generatedAtEpochMs = now)
            val jsonString = WearDataLayerCodec.encodeTasksSnapshot(payload)
            putJsonDataItem(WearDataLayerContract.PATH_TASKS_SNAPSHOT, jsonString, now)
            true
        }
    }

    override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = null) {
            val raw = readJsonDataItem(WearDataLayerContract.PATH_TASKS_SNAPSHOT, nodeId) ?: return@runSafeDataLayer null
            WearDataLayerCodec.decodeTasksSnapshot(raw)
        }
    }

    override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = 0) {
            val bytes = WearDataLayerCodec.encodeSyncRequest(request).toByteArray(StandardCharsets.UTF_8)
            sendMessage(nodeId, WearDataLayerContract.PATH_SYNC_REQUEST, bytes)
        }
    }

    override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int =
        if (sendTaskMutationWithReceipt(nodeId, mutation)?.let { !it.conflict } == true) 1 else 0

    override suspend fun sendTaskMutationWithReceipt(
        nodeId: String,
        mutation: WearTaskMutationPayload,
    ): WearTaskMutationReceipt? = withContext(ioDispatcher) {
        runSafeDataLayer(defaultValue = null) {
            val bytes = WearDataLayerCodec.encodeTaskMutation(mutation).toByteArray(StandardCharsets.UTF_8)
            // A delivered message is not a commit receipt. Older peers fail closed.
            val rawReceipt = Wearable.getMessageClient(appContext)
                .sendRequest(nodeId, WearDataLayerContract.PATH_TASK_MUTATION, bytes).await()
            parseVerifiedMutationReceipt(mutation, bytes, rawReceipt)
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

    private suspend fun sendMessage(nodeId: String, path: String, bytes: ByteArray): Int {
        Wearable.getMessageClient(appContext).sendMessage(nodeId, path, bytes).await()
        return 1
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

        internal fun parseVerifiedMutationReceipt(
            mutation: WearTaskMutationPayload,
            requestBytes: ByteArray,
            rawReceipt: ByteArray,
        ): WearTaskMutationReceipt? {
            if (rawReceipt.isEmpty()) return null
            if (requestBytes.contentEquals(rawReceipt)) {
                if (mutation.operation == MutationOperation.CREATE.name && mutation.collectionId == "local") {
                    return null
                }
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
            val receipt = try {
                WearDataLayerCodec.decodeTaskMutationReceipt(rawReceipt.toString(StandardCharsets.UTF_8))
            } catch (_: Exception) {
                return null
            }
            if (!receipt.matchesRequest(mutation)) return null
            if (mutation.operation != MutationOperation.DELETE.name) {
                if (receipt.committedCollectionId.isNullOrBlank()) return null
                if (mutation.collectionId != "local" && receipt.committedCollectionId != mutation.collectionId) {
                    return null
                }
            }
            return receipt
        }
    }
}
