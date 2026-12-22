package org.aralozkaya.weardo.feature.sync

import kotlinx.coroutines.flow.first
import org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.TaskSnapshotMatcher
import org.aralozkaya.weardo.shared.sync.WearDataLayerCodec
import java.time.Instant

interface WatchWidgetRefresher {
    fun refreshAll()
}

interface WatchSyncStatusTracker {
    fun recordSyncResult(message: String, at: Instant = Instant.now())
    fun recordPeriodicScheduled(scheduled: Boolean)
    fun lastSyncedAt(): Instant?
    fun lastSyncMessage(): String?
    fun isPeriodicScheduled(): Boolean
}

class WatchDataLayerSyncHandler(
    private val taskRepository: TaskRepository,
    private val settingsRepository: SettingsRepository,
    private val syncCoordinator: SyncCoordinator,
    private val reminderScheduler: WatchReminderSchedulerContract,
    private val widgetRefresher: WatchWidgetRefresher,
    private val syncStatusTracker: WatchSyncStatusTracker? = null,
    private val nowProvider: () -> Instant = { Instant.now() },
    private val runWithSyncLock: suspend (suspend () -> Unit) -> Unit = { block ->
        syncCoordinator.withSyncLock { block() }
    },
) {
    suspend fun onSyncConfigReceived(rawJson: String): SyncConfig? {
        val payload = runCatching { WearDataLayerCodec.decodeSyncConfig(rawJson) }.getOrNull()
            ?: return null
        val normalized = normalizeConfigForWatch(payload.toSyncConfig())
        settingsRepository.updateSyncConfig { normalized }
        if (normalized.mode != SyncMode.LOCAL_ONLY && normalized.periodicSyncEnabled) {
            syncCoordinator.schedulePeriodicSync(normalized.periodicIntervalMinutes)
            syncStatusTracker?.recordPeriodicScheduled(true)
        } else {
            syncCoordinator.cancelPeriodicSync()
            syncStatusTracker?.recordPeriodicScheduled(false)
        }
        syncStatusTracker?.recordSyncResult(
            message = "Config received (${normalized.mode.name})",
            at = nowProvider(),
        )
        widgetRefresher.refreshAll()
        return normalized
    }

    suspend fun onTasksSnapshotReceived(rawJson: String): Int {
        val snapshot = runCatching { WearDataLayerCodec.decodeTasksSnapshot(rawJson) }.getOrNull()
            ?: return 0

        runWithSyncLock {
            if (snapshot.directories.isNotEmpty()) {
                settingsRepository.saveDirectories(snapshot.directories)
            }

            val existingBeforeCoalesce = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            val remoteTasks = snapshot.tasks.filter {
                it.uid.isNotBlank() && it.collectionId.isNotBlank() && it.collectionId != "local"
            }
            if (remoteTasks.isNotEmpty()) {
                val pendingByTaskId = taskRepository.getPendingOperations().groupBy { it.taskId }
                for (localTask in existingBeforeCoalesce) {
                    if (localTask.collectionId != "local" ||
                        localTask.uid.isBlank() ||
                        localTask.syncState == SyncState.PENDING_DELETE
                    ) {
                        continue
                    }
                    val remoteCandidates = remoteTasks.filter { it.uid == localTask.uid }
                    if (remoteCandidates.isEmpty()) continue
                    val reflectedRemote = remoteCandidates.firstOrNull { candidate ->
                        TaskSnapshotMatcher.isTaskReflectedInSnapshot(localTask, candidate)
                    }
                    val pending = pendingByTaskId[localTask.id]?.lastOrNull {
                        it.operation != MutationOperation.DELETE
                    }
                    if (localTask.syncState == SyncState.SYNCED ||
                        (localTask.syncState != SyncState.CONFLICT && reflectedRemote != null)
                    ) {
                        val targetRemote = reflectedRemote ?: remoteCandidates.first()
                        taskRepository.markMutationSynced(
                            taskId = localTask.id,
                            newEtag = targetRemote.etag,
                            newRemoteHref = targetRemote.remoteHref,
                            newCollectionId = targetRemote.collectionId,
                            expectedMutationSeqId = pending?.seqId,
                            expectedOperation = pending?.operation,
                        )
                    } else {
                        val targetRemote = remoteCandidates.first()
                        taskRepository.migrateLocalTaskToRemoteCollection(
                            taskId = localTask.id,
                            targetCollectionId = targetRemote.collectionId,
                            remoteEtag = targetRemote.etag,
                            remoteHref = targetRemote.remoteHref,
                        )
                    }
                }
            }

            val existingLocalTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            val grouped = snapshot.tasks.groupBy { it.collectionId.ifBlank { "local" } }
            val targetCollections = linkedSetOf<String>().apply {
                addAll(grouped.keys)
                addAll(snapshot.directories.map { it.url })
                addAll(existingLocalTasks.map { it.collectionId })
            }.filterNot { it == "local" }

            for (collectionId in targetCollections) {
                taskRepository.applyRemoteSyncResult(
                    collectionId = collectionId,
                    remoteTasks = grouped[collectionId].orEmpty(),
                    deleteMissingSyncedTasks = true,
                )
            }

            val snapshotLocalTasks = grouped["local"].orEmpty()
            val hasSyncedLocalTasks = existingLocalTasks.any {
                it.collectionId == "local" && it.syncState == SyncState.SYNCED
            }
            val isLocalOnlySnapshot = snapshot.directories.isEmpty() && targetCollections.isEmpty()
            if (snapshotLocalTasks.isNotEmpty() || isLocalOnlySnapshot || hasSyncedLocalTasks) {
                taskRepository.applyRemoteSyncResult(
                    collectionId = "local",
                    remoteTasks = snapshotLocalTasks,
                    deleteMissingSyncedTasks = true,
                )
            }
        }

        val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        reminderScheduler.syncSchedules(allTasks)
        syncStatusTracker?.recordSyncResult(
            message = "Synced ${snapshot.tasks.size} task(s) from companion",
            at = nowProvider(),
        )
        widgetRefresher.refreshAll()
        return snapshot.tasks.size
    }

    companion object {
        fun normalizeConfigForWatch(incoming: SyncConfig): SyncConfig {
            val watchMode = when (incoming.mode) {
                SyncMode.DAVX5_PROVIDER,
                SyncMode.DAVX5_RELAY -> {
                    if (incoming.relayFallbackEnabled) {
                        SyncMode.COMPANION_RELAY
                    } else if (incoming.serverUrl.isNotBlank()) {
                        SyncMode.DIRECT_CALDAV
                    } else {
                        SyncMode.COMPANION_RELAY
                    }
                }
                SyncMode.LOCAL_ONLY,
                SyncMode.DIRECT_CALDAV,
                SyncMode.COMPANION_RELAY -> incoming.mode
            }
            return incoming.copy(mode = watchMode)
        }
    }
}
