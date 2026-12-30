package org.aralozkaya.weardocompanion.feature.sync

import android.content.Context
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.data.repository.ConditionalDeleteResult
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardo.shared.sync.DmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.WearDataLayerCodec
import org.aralozkaya.weardo.shared.sync.WearTaskMutationPayload
import org.aralozkaya.weardo.shared.sync.WearTaskMutationReceipt
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler

interface RelayReceiptStore {
    fun get(key: String): WearTaskMutationReceipt?
    fun put(key: String, receipt: WearTaskMutationReceipt)
}

class InMemoryRelayReceiptStore(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) : RelayReceiptStore {
    private val lock = Any()
    private val entries = object : LinkedHashMap<String, WearTaskMutationReceipt>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WearTaskMutationReceipt>?): Boolean =
            size > maxEntries
    }

    override fun get(key: String): WearTaskMutationReceipt? = synchronized(lock) { entries[key] }

    override fun put(key: String, receipt: WearTaskMutationReceipt) {
        synchronized(lock) {
            entries.remove(key)
            entries[key] = receipt
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 500
    }
}

class SharedPreferencesRelayReceiptStore(
    context: Context,
    private val maxEntries: Int = InMemoryRelayReceiptStore.DEFAULT_MAX_ENTRIES,
) : RelayReceiptStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    override fun get(key: String): WearTaskMutationReceipt? = synchronized(lock) {
        readMap()[key]
    }

    override fun put(key: String, receipt: WearTaskMutationReceipt) {
        synchronized(lock) {
            val map = readMap()
            map.remove(key)
            map[key] = receipt
            while (map.size > maxEntries) {
                val eldestKey = map.entries.firstOrNull()?.key ?: break
                map.remove(eldestKey)
            }
            val array = JSONArray()
            for ((k, v) in map) {
                array.put(
                    JSONObject()
                        .put("k", k)
                        .put("r", WearDataLayerCodec.encodeTaskMutationReceipt(v)),
                )
            }
            prefs.edit()
                .putString(KEY_RECEIPTS, array.toString())
                .commit()
        }
    }

    private fun readMap(): LinkedHashMap<String, WearTaskMutationReceipt> {
        val raw = prefs.getString(KEY_RECEIPTS, null) ?: return linkedMapOf()
        val result = linkedMapOf<String, WearTaskMutationReceipt>()
        runCatching {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val key = obj.optString("k", "")
                val encodedReceipt = obj.optString("r", "")
                if (key.isEmpty() || encodedReceipt.isEmpty()) continue
                val receipt = runCatching {
                    WearDataLayerCodec.decodeTaskMutationReceipt(encodedReceipt)
                }.getOrNull() ?: continue
                result[key] = receipt
            }
        }
        return result
    }

    companion object {
        private const val PREFS_NAME = "weardo_relay_receipts"
        private const val KEY_RECEIPTS = "receipts_json"
    }
}

class CompanionDataLayerSyncHandler(
    private val taskRepository: TaskRepository,
    private val settingsRepository: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    private val reminderScheduler: ReminderScheduler,
    private val dmfsTasksBridge: DmfsTasksBridge? = null,
    private val receiptStore: RelayReceiptStore = InMemoryRelayReceiptStore(),
) {
    private val relayMutex = Mutex()

    suspend fun onTaskMutationReceived(
        rawJson: String,
        peerId: String = DEFAULT_PEER_ID,
    ): Boolean = onTaskMutationReceivedWithReceipt(rawJson, peerId) != null

    suspend fun onTaskMutationReceivedWithReceipt(
        rawJson: String,
        peerId: String = DEFAULT_PEER_ID,
    ): WearTaskMutationReceipt? {
        val mutation = runCatching { WearDataLayerCodec.decodeTaskMutation(rawJson) }.getOrNull()
            ?: return null

        return relayMutex.withLock {
            val idempotencyKey = mutation.mutationSeqId?.let { seqId ->
                buildIdempotencyKey(peerId, seqId, mutation)
            }
            if (idempotencyKey != null) {
                receiptStore.get(idempotencyKey)?.let { cached ->
                    return@withLock cached
                }
            }

            val receipt: WearTaskMutationReceipt? = when (mutation.operation) {
                MutationOperation.CREATE.name,
                MutationOperation.UPDATE.name -> {
                    val incoming = mutation.task ?: return@withLock null
                    if (mutation.collectionId.isNotBlank() &&
                        mutation.collectionId != "local" &&
                        incoming.collectionId.isNotBlank() &&
                        incoming.collectionId != mutation.collectionId
                    ) {
                        return@withLock null
                    }
                    val resolvedTask = if (incoming.collectionId.isBlank() || incoming.collectionId == "local") {
                        val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                        val byId = taskRepository.getTask(incoming.id)
                            ?.takeIf { incoming.uid.isBlank() || it.uid == incoming.uid }
                        // A retried CREATE can follow migration to a provider list, but must still own the row.
                        if (mutation.operation == MutationOperation.CREATE.name && mutation.mutationSeqId != null &&
                            allTasks.any { it.uid == incoming.uid && it.id != incoming.id }
                        ) return@withLock null
                        val existing = byId ?: if (incoming.uid.isNotBlank()) {
                            val uidMatches = allTasks.filter { it.uid == incoming.uid }
                            if (uidMatches.size > 1) return@withLock null
                            uidMatches.singleOrNull()
                        } else {
                            null
                        }
                        val baseCollection = (existing?.collectionId ?: incoming.collectionId).ifBlank { "local" }
                        val targetCollection = if (baseCollection == "local") {
                            val config = settingsRepository.getSyncConfig()
                            if (config.mode == SyncMode.DAVX5_PROVIDER || config.mode == SyncMode.DAVX5_RELAY) {
                                dmfsTasksBridge?.resolveTargetCollectionId("local")?.takeIf { it.isNotBlank() }
                                    ?: return@withLock null
                            } else {
                                "local"
                            }
                        } else {
                            baseCollection
                        }
                        if (existing != null) {
                            incoming.copy(
                                id = existing.id,
                                collectionId = targetCollection,
                                etag = incoming.etag ?: existing.etag,
                                remoteHref = incoming.remoteHref ?: existing.remoteHref,
                            )
                        } else {
                            incoming.copy(
                                collectionId = targetCollection,
                            )
                        }
                    } else {
                        incoming.copy(
                            collectionId = mutation.collectionId.ifBlank { incoming.collectionId },
                        )
                    }
                    val saved = taskRepository.upsertLocalTask(resolvedTask)
                    WearTaskMutationReceipt(
                        operation = mutation.operation,
                        taskId = mutation.taskId,
                        taskUid = mutation.taskUid,
                        collectionId = mutation.collectionId,
                        mutationSeqId = mutation.mutationSeqId,
                        committedCollectionId = saved.collectionId.ifBlank { "local" },
                        committedRemoteHref = saved.remoteHref?.takeIf { it.isNotBlank() },
                        committedEtag = saved.etag?.takeIf { it.isNotBlank() },
                    )
                }
                MutationOperation.DELETE.name -> {
                    val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                    val allowCrossCollectionFallback =
                        mutation.collectionId.isBlank() || mutation.collectionId == "local"
                    // Sequenced local deletes include compensation for a cancelled CREATE. Migration
                    // preserves its Room ID. Never substitute an unrelated provider row by UID.
                    val deletedTarget: TodoTask? = if (allowCrossCollectionFallback && mutation.mutationSeqId != null) {
                        val owned = taskRepository.getTask(mutation.taskId)
                            ?: if (allTasks.none { it.uid == mutation.taskUid }) {
                                val alreadyAbsentReceipt = WearTaskMutationReceipt(
                                    operation = mutation.operation,
                                    taskId = mutation.taskId,
                                    taskUid = mutation.taskUid,
                                    collectionId = mutation.collectionId,
                                    mutationSeqId = mutation.mutationSeqId,
                                    committedCollectionId = mutation.collectionId.takeIf { it.isNotBlank() && it != "local" },
                                )
                                if (idempotencyKey != null) {
                                    receiptStore.put(idempotencyKey, alreadyAbsentReceipt)
                                }
                                return@withLock alreadyAbsentReceipt
                            } else {
                                return@withLock null
                            }
                        if (mutation.taskUid.isBlank() || owned.uid != mutation.taskUid) return@withLock null
                        val deleteResult = taskRepository.deleteLocalTaskIfEtagMatches(owned.id, mutation.expectedEtag)
                        if (deleteResult == ConditionalDeleteResult.ETAG_MISMATCH) return@withLock null
                        owned
                    } else {
                        // A watch-local ID may have been migrated on the phone. Never guess between lists.
                        if (allowCrossCollectionFallback && mutation.taskUid.isNotBlank() &&
                            allTasks.count { it.uid == mutation.taskUid } > 1
                        ) return@withLock null
                        val existing = taskRepository.getTask(mutation.taskId)
                            ?.takeIf {
                                (allowCrossCollectionFallback || it.collectionId == mutation.collectionId) &&
                                    (mutation.taskUid.isBlank() || it.uid == mutation.taskUid)
                            }
                            ?: allTasks.firstOrNull {
                                mutation.taskUid.isNotBlank() &&
                                    it.uid == mutation.taskUid &&
                                    (mutation.collectionId.isBlank() || it.collectionId == mutation.collectionId)
                            }
                            ?: if (allowCrossCollectionFallback && mutation.taskUid.isNotBlank()) {
                                allTasks.firstOrNull { it.uid == mutation.taskUid }
                            } else {
                                null
                            }
                        if (existing != null) {
                            val deleteResult = taskRepository.deleteLocalTaskIfEtagMatches(
                                existing.id,
                                mutation.expectedEtag,
                            )
                            if (deleteResult == ConditionalDeleteResult.ETAG_MISMATCH) return@withLock null
                        }
                        existing
                    }
                    WearTaskMutationReceipt(
                        operation = mutation.operation,
                        taskId = mutation.taskId,
                        taskUid = mutation.taskUid,
                        collectionId = mutation.collectionId,
                        mutationSeqId = mutation.mutationSeqId,
                        committedCollectionId = deletedTarget?.collectionId?.takeIf { it.isNotBlank() }
                            ?: mutation.collectionId.takeIf { it.isNotBlank() && it != "local" },
                        committedRemoteHref = deletedTarget?.remoteHref?.takeIf { it.isNotBlank() },
                        committedEtag = deletedTarget?.etag?.takeIf { it.isNotBlank() },
                    )
                }
                else -> null
            }

            if (receipt != null && idempotencyKey != null) {
                receiptStore.put(idempotencyKey, receipt)
            }
            receipt
        }
    }

    suspend fun onSyncRequestReceived(rawJson: String): SyncOutcome? {
        val request = runCatching { WearDataLayerCodec.decodeSyncRequest(rawJson) }.getOrNull()
            ?: return null

        return relayMutex.withLock {
            val outcome = syncCoordinator.syncRelayRequest(request)
            val config = settingsRepository.getSyncConfig()
            if (config.mode.isCompanionBridgeOnly()) {
                reminderScheduler.syncSchedules(emptyList())
            } else {
                val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                reminderScheduler.syncSchedules(allTasks)
            }
            outcome
        }
    }

    private fun buildIdempotencyKey(
        peerId: String,
        seqId: Long,
        mutation: WearTaskMutationPayload,
    ): String = "$peerId|$seqId|${mutation.operation}|${mutation.taskId}|${mutation.taskUid}|${mutation.collectionId}|${mutation.createdAtEpochMs}"

    companion object {
        const val DEFAULT_PEER_ID = "default_peer"
    }
}
