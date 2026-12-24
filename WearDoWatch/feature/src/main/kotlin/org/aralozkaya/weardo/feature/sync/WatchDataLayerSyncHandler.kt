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
    private val lastSnapshotByNode = mutableMapOf<String?, Long>()

    suspend fun onSyncConfigReceived(rawJson: String): SyncConfig? {
        val payload = runCatching { WearDataLayerCodec.decodeSyncConfig(rawJson) }.getOrNull()
            ?: return null
        val incoming = normalizeConfigForWatch(payload.toSyncConfig())
        settingsRepository.updateSyncConfig { current ->
            // A redacted relay payload must not erase credentials configured on the watch.
            if (incoming.mode == SyncMode.DIRECT_CALDAV && incoming.password.isEmpty() &&
                current.mode == SyncMode.DIRECT_CALDAV && current.serverUrl == incoming.serverUrl &&
                current.username == incoming.username
            ) {
                incoming.copy(password = current.password)
            } else {
                incoming
            }
        }
        val normalized = settingsRepository.getSyncConfig()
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

    // Bind the snapshot before waiting for another sync to finish. A switch during the wait
    // invalidates the old account's reads and writes.
    private suspend fun applyForCurrentAccount(block: suspend () -> Unit) =
        settingsRepository.withAccountScope { runWithSyncLock(block) }

    suspend fun onTasksSnapshotReceived(rawJson: String, sourceNodeId: String? = null): Int {
        val snapshot = runCatching { WearDataLayerCodec.decodeTasksSnapshot(rawJson) }.getOrNull()
            ?: return 0

        // Only the requesting coordinator can validate a reply against the selected node and request.
        if (snapshot.requestId != null) return 0
        applyForCurrentAccount {
            if (snapshot.generatedAtEpochMs <= (lastSnapshotByNode[sourceNodeId] ?: Long.MIN_VALUE)) return@applyForCurrentAccount
            val config = settingsRepository.getSyncConfig()
            if (config.mode == SyncMode.COMPANION_RELAY && snapshot.directories.isNotEmpty()) {
                settingsRepository.saveDirectoriesFor(config, snapshot.directories)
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
                    val remoteCandidates = remoteTasks.filter {
                        it.uid == localTask.uid && it.recurrenceId.orEmpty() == localTask.recurrenceId.orEmpty()
                    }
                    if (remoteCandidates.size != 1) continue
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

            val grouped = snapshot.tasks.groupBy { it.collectionId.ifBlank { "local" } }
            for (collectionId in grouped.keys) {
                taskRepository.applyRemoteSyncResult(
                    collectionId = collectionId,
                    remoteTasks = grouped[collectionId].orEmpty(),
                    deleteMissingSyncedTasks = false,
                )
            }
            lastSnapshotByNode[sourceNodeId] = snapshot.generatedAtEpochMs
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
