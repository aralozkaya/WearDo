package org.aralozkaya.weardo.feature.sync

import kotlinx.coroutines.flow.first
import org.aralozkaya.weardo.feature.alerts.WatchReminderSchedulerContract
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.SyncWorkScheduler
import org.aralozkaya.weardo.shared.sync.WearDataLayerClient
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
    private val wearDataLayerClient: WearDataLayerClient? = null,
    private val workScheduler: SyncWorkScheduler? = null,
) {
    private val lastSnapshotByNode = mutableMapOf<String?, Long>()

    suspend fun onSyncConfigReceived(rawJson: String): SyncConfig? {
        val payload = runCatching { WearDataLayerCodec.decodeSyncConfig(rawJson) }.getOrNull()
            ?: return null
        val incoming = normalizeConfigForWatch(payload.toSyncConfig())
        settingsRepository.updateSyncConfig { current ->
            resolveIncomingConfig(current, incoming)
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
        var applied = false
        var needsValidatedPull = false
        applyForCurrentAccount {
            if (snapshot.generatedAtEpochMs <= (lastSnapshotByNode[sourceNodeId] ?: Long.MIN_VALUE)) {
                return@applyForCurrentAccount
            }
            val config = settingsRepository.getSyncConfig()
            if (config.mode == SyncMode.COMPANION_RELAY && snapshot.directories.isNotEmpty()) {
                settingsRepository.saveDirectoriesFor(config, snapshot.directories)
            }

            val existingBeforeCoalesce = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            val remoteTasks = snapshot.tasks.filter {
                it.uid.isNotBlank() && it.collectionId.isNotBlank() && it.collectionId != "local"
            }
            if (remoteTasks.isNotEmpty()) {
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
                    val targetRemote = remoteCandidates.first()
                    taskRepository.reconcileLocalTaskWithSnapshotMatch(
                        taskId = localTask.id,
                        targetCollectionId = targetRemote.collectionId,
                        remoteEtag = targetRemote.etag,
                        remoteHref = targetRemote.remoteHref,
                        isReflected = { currentLocal -> snapshot.reflects(currentLocal, targetRemote) },
                    )
                }
            }

            val grouped = snapshot.tasksForReconciliation(taskRepository).groupBy { it.collectionId.ifBlank { "local" } }
            for (collectionId in grouped.keys) {
                taskRepository.applyRemoteSyncResult(
                    collectionId = collectionId,
                    remoteTasks = grouped[collectionId].orEmpty(),
                    deleteMissingSyncedTasks = false,
                )
            }
            if (config.mode == SyncMode.COMPANION_RELAY) {
                val snapshotKeys = snapshot.tasks.map {
                    Triple(it.collectionId, it.uid, it.recurrenceId.orEmpty())
                }.toSet()
                needsValidatedPull = existingBeforeCoalesce.any { existing ->
                    existing.collectionId != "local" &&
                        existing.syncState == SyncState.SYNCED &&
                        Triple(existing.collectionId, existing.uid, existing.recurrenceId.orEmpty()) !in snapshotKeys
                }
            }
            lastSnapshotByNode[sourceNodeId] = snapshot.generatedAtEpochMs
            applied = true
        }

        if (!applied) return 0

        reminderScheduler.syncSchedulesFromSource {
            taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        }
        syncStatusTracker?.recordSyncResult(
            message = "Synced ${snapshot.tasks.size} task(s) from companion",
            at = nowProvider(),
        )
        widgetRefresher.refreshAll()
        if (needsValidatedPull) {
            triggerValidatedPullForPotentialDeletions()
        }
        return snapshot.tasks.size
    }

    private suspend fun triggerValidatedPullForPotentialDeletions() {
        val connectedNodes = wearDataLayerClient?.let {
            runCatching { it.getConnectedNodes() }.getOrNull()
        }
        if (connectedNodes != null && connectedNodes.size == 1) {
            val outcome = runCatching { syncCoordinator.syncNow(SyncTrigger.COMPANION_RELAY) }.getOrNull()
            if (outcome == null || (outcome is SyncOutcome.Failure && outcome.retryable)) {
                workScheduler?.enqueueImmediateSync(SyncTrigger.COMPANION_RELAY)
            }
        } else {
            workScheduler?.enqueueImmediateSync(SyncTrigger.COMPANION_RELAY)
        }
    }

    companion object {
        private fun hasMatchingStoredDirectCredentials(
            current: SyncConfig,
            incoming: SyncConfig,
        ): Boolean = current.mode == SyncMode.DIRECT_CALDAV &&
            current.password.isNotEmpty() &&
            current.serverUrl == incoming.serverUrl &&
            current.username == incoming.username

        // A redacted relay payload must never erase watch credentials, nor leave a fresh watch
        // in DIRECT_CALDAV with no password to authenticate.
        private fun resolveIncomingConfig(current: SyncConfig, incoming: SyncConfig): SyncConfig {
            if (incoming.mode != SyncMode.DIRECT_CALDAV || incoming.password.isNotEmpty()) {
                return incoming
            }
            if (hasMatchingStoredDirectCredentials(current, incoming)) {
                return incoming.copy(password = current.password)
            }
            if (incoming.relayFallbackEnabled) {
                return incoming.copy(mode = SyncMode.COMPANION_RELAY)
            }
            return SyncConfig(
                mode = SyncMode.LOCAL_ONLY,
                periodicSyncEnabled = false,
                periodicIntervalMinutes = incoming.periodicIntervalMinutes,
                relayFallbackEnabled = false,
            )
        }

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
