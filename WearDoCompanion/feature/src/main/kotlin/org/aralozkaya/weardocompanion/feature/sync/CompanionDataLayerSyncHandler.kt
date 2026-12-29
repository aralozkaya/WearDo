package org.aralozkaya.weardocompanion.feature.sync

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.aralozkaya.weardo.shared.data.db.MutationOperation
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
import org.aralozkaya.weardo.shared.sync.WearTaskMutationReceipt
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler

class CompanionDataLayerSyncHandler(
    private val taskRepository: TaskRepository,
    private val settingsRepository: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    private val reminderScheduler: ReminderScheduler,
    private val dmfsTasksBridge: DmfsTasksBridge? = null,
) {
    private val relayMutex = Mutex()

    suspend fun onTaskMutationReceived(rawJson: String): Boolean =
        onTaskMutationReceivedWithReceipt(rawJson) != null

    suspend fun onTaskMutationReceivedWithReceipt(rawJson: String): WearTaskMutationReceipt? {
        val mutation = runCatching { WearDataLayerCodec.decodeTaskMutation(rawJson) }.getOrNull()
            ?: return null

        return relayMutex.withLock {
            when (mutation.operation) {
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
                        val existing = allTasks.firstOrNull {
                            incoming.uid.isNotBlank() &&
                                it.uid == incoming.uid &&
                                it.collectionId.isNotBlank() &&
                                it.collectionId != "local"
                        }
                            ?: byId
                            ?: allTasks.firstOrNull { incoming.uid.isNotBlank() && it.uid == incoming.uid }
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
                                return@withLock WearTaskMutationReceipt(
                                    operation = mutation.operation,
                                    taskId = mutation.taskId,
                                    taskUid = mutation.taskUid,
                                    collectionId = mutation.collectionId,
                                    mutationSeqId = mutation.mutationSeqId,
                                    committedCollectionId = mutation.collectionId.takeIf { it.isNotBlank() && it != "local" },
                                )
                            } else {
                                return@withLock null
                            }
                        if (mutation.taskUid.isBlank() || owned.uid != mutation.taskUid) return@withLock null
                        taskRepository.deleteLocalTask(owned.id)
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
                            taskRepository.deleteLocalTask(existing.id)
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
        }
    }

    suspend fun onSyncRequestReceived(rawJson: String): SyncOutcome? {
        val request = runCatching { WearDataLayerCodec.decodeSyncRequest(rawJson) }.getOrNull()
            ?: return null

        return relayMutex.withLock {
            val outcome = syncCoordinator.syncRelayRequest(request)
            val config = settingsRepository.getSyncConfig()
            if (outcome is SyncOutcome.Success || outcome is SyncOutcome.PartialConflict) {
                if (config.mode.isCompanionBridgeOnly()) {
                    reminderScheduler.syncSchedules(emptyList())
                } else {
                    val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                    reminderScheduler.syncSchedules(allTasks)
                }
            }
            outcome
        }
    }
}
