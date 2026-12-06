package org.aralozkaya.weardocompanion.feature.sync

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.isCompanionBridgeOnly
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
import org.aralozkaya.weardo.shared.sync.WearDataLayerCodec
import org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler

class CompanionDataLayerSyncHandler(
    private val taskRepository: TaskRepository,
    private val settingsRepository: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    private val wearDataLayerClient: WearDataLayerClient,
    private val reminderScheduler: ReminderScheduler,
) {
    private val relayMutex = Mutex()

    suspend fun onTaskMutationReceived(rawJson: String): Boolean {
        val mutation = runCatching { WearDataLayerCodec.decodeTaskMutation(rawJson) }.getOrNull()
            ?: return false

        return relayMutex.withLock {
            when (mutation.operation) {
                MutationOperation.CREATE.name,
                MutationOperation.UPDATE.name -> {
                    val incoming = mutation.task ?: return@withLock false
                    val resolvedTask = if (incoming.collectionId.isBlank() || incoming.collectionId == "local") {
                        val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                        val byId = taskRepository.getTask(incoming.id)
                            ?.takeIf { incoming.uid.isBlank() || it.uid == incoming.uid }
                        val existing = allTasks.firstOrNull {
                            incoming.uid.isNotBlank() &&
                                it.uid == incoming.uid &&
                                it.collectionId.isNotBlank() &&
                                it.collectionId != "local"
                        }
                            ?: byId
                            ?: allTasks.firstOrNull { incoming.uid.isNotBlank() && it.uid == incoming.uid }
                        if (existing != null) {
                            incoming.copy(
                                id = existing.id,
                                collectionId = existing.collectionId.ifBlank { "local" },
                                etag = incoming.etag ?: existing.etag,
                                remoteHref = incoming.remoteHref ?: existing.remoteHref,
                            )
                        } else {
                            incoming.copy(
                                collectionId = incoming.collectionId.ifBlank { "local" },
                            )
                        }
                    } else {
                        incoming
                    }
                    taskRepository.upsertLocalTask(resolvedTask)
                    true
                }
                MutationOperation.DELETE.name -> {
                    val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                    val allowCrossCollectionFallback =
                        mutation.collectionId.isBlank() || mutation.collectionId == "local"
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
                    true
                }
                else -> false
            }
        }
    }

    suspend fun onSyncRequestReceived(rawJson: String): SyncOutcome? {
        runCatching { WearDataLayerCodec.decodeSyncRequest(rawJson) }.getOrNull()
            ?: return null

        return relayMutex.withLock {
            val outcome = syncCoordinator.syncNow(SyncTrigger.COMPANION_RELAY)
            val config = settingsRepository.getSyncConfig()
            if (config.mode == SyncMode.LOCAL_ONLY && config.relayFallbackEnabled) {
                val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                val directories = settingsRepository.observeDirectories().first()
                wearDataLayerClient.publishTasksSnapshot(allTasks, directories)
            }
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
