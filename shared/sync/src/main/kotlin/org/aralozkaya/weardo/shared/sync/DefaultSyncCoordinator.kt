package org.aralozkaya.weardo.shared.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.aralozkaya.weardo.shared.caldav.CalDavAuthException
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.caldav.CalDavConflictException
import org.aralozkaya.weardo.shared.caldav.CalDavException
import org.aralozkaya.weardo.shared.caldav.CalDavNotFoundException
import org.aralozkaya.weardo.shared.caldav.CalDavParseException
import org.aralozkaya.weardo.shared.caldav.IcsParseException
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.data.repository.PendingMutation
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TodoTask
import java.time.Instant

class DefaultSyncCoordinator(
    private val taskRepository: TaskRepository,
    private val settingsRepository: SettingsRepository,
    private val calDavClient: CalDavClient,
    private val dmfsTasksBridge: DmfsTasksBridge? = null,
    private val wearDataLayerClient: WearDataLayerClient? = null,
    private val workScheduler: SyncWorkScheduler? = null,
    private val ioDispatcher: CoroutineDispatcher,
    private val postSyncHook: PostSyncHook? = null,
) : SyncCoordinator {

    private val syncMutex = Mutex()

    override suspend fun <T> withSyncLock(block: suspend () -> T): T = syncMutex.withLock {
        block()
    }

    override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome = withContext(ioDispatcher) {
        val outcome = syncMutex.withLock {
            syncNowInternal(trigger)
        }
        invokePostSyncHook(trigger, outcome)
        outcome
    }

    private suspend fun invokePostSyncHook(trigger: SyncTrigger, outcome: SyncOutcome) {
        val hook = postSyncHook ?: return
        try {
            hook.onSyncCompleted(trigger, outcome)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Best-effort post-sync hook must not alter the sync outcome.
        }
    }

    private suspend fun syncNowInternal(trigger: SyncTrigger): SyncOutcome {
        val config = settingsRepository.getSyncConfig()
        return when (config.mode) {
            SyncMode.LOCAL_ONLY -> SyncOutcome.Success(
                syncedCollections = 0,
                pulledTasks = 0,
                pushedMutations = 0,
            )
            SyncMode.DIRECT_CALDAV -> syncDirectCalDav(config)
            SyncMode.DAVX5_PROVIDER,
            SyncMode.DAVX5_RELAY -> syncDavx5Provider(config)
            SyncMode.COMPANION_RELAY -> syncViaCompanionRelay(trigger)
        }
    }

    override suspend fun resolveConflictKeepLocal(taskId: String): SyncOutcome = withContext(ioDispatcher) {
        val outcome = syncMutex.withLock {
            val config = settingsRepository.getSyncConfig()
            val task = taskRepository.getTask(taskId)
                ?: return@withLock syncNowInternal(SyncTrigger.LOCAL_MUTATION)
            val pendingForTask = taskRepository.getPendingOperations().filter { it.taskId == taskId }
            val pendingDelete = pendingForTask.lastOrNull { it.operation == MutationOperation.DELETE }
            val isDeleteConflict = task.syncState == SyncState.PENDING_DELETE || pendingDelete != null

            if (config.mode == SyncMode.DIRECT_CALDAV) {
                val serverUrl = config.serverUrl.trim()
                if (serverUrl.isEmpty()) {
                    return@withLock SyncOutcome.Failure(
                        reason = "CalDAV server URL is not configured.",
                        retryable = false,
                    )
                }
                val credentials = CalDavCredentials(config.username, config.password)
                val targetCollections = try {
                    resolveTargetCollections(config, serverUrl, credentials)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (auth: CalDavAuthException) {
                    return@withLock SyncOutcome.Failure(
                        reason = auth.message ?: "Authentication failed.",
                        retryable = false,
                    )
                } catch (parse: CalDavParseException) {
                    return@withLock SyncOutcome.Failure(
                        reason = parse.message ?: "Malformed CalDAV response.",
                        retryable = false,
                    )
                } catch (parse: IcsParseException) {
                    return@withLock SyncOutcome.Failure(
                        reason = parse.message ?: "Malformed iCalendar response.",
                        retryable = false,
                    )
                } catch (ex: CalDavException) {
                    return@withLock SyncOutcome.Failure(
                        reason = ex.message ?: "CalDAV discovery failed.",
                        retryable = true,
                    )
                }

                val collectionUrl = task.collectionId
                    .takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
                    ?: targetCollections.firstOrNull()
                    ?: return@withLock syncNowInternal(SyncTrigger.LOCAL_MUTATION)

                try {
                    val latestServerTasks = calDavClient.fetchTasks(collectionUrl, credentials).tasks
                    val serverMatch = latestServerTasks.firstOrNull { it.uid == task.uid }
                    if (isDeleteConflict) {
                        if (serverMatch != null) {
                            val candidateHref = serverMatch.remoteHref?.takeIf { it.isNotBlank() }
                                ?: pendingDelete?.remoteHref?.takeIf { it.isNotBlank() }
                                ?: task.remoteHref?.takeIf { it.isNotBlank() }
                            val targetUrl = resolveTaskUrlString(
                                collectionUrl = collectionUrl,
                                task = task.copy(remoteHref = candidateHref),
                            )
                            val latestEtag = serverMatch.etag ?: pendingDelete?.expectedEtag ?: task.etag
                            try {
                                calDavClient.deleteTask(
                                    taskUrl = targetUrl,
                                    etag = latestEtag,
                                    credentials = credentials,
                                )
                            } catch (_: CalDavNotFoundException) {
                                // Already removed remotely; finalize local deletion cleanly.
                            }
                        }
                        taskRepository.markMutationSynced(
                            taskId = task.id,
                            newEtag = null,
                            expectedMutationSeqId = pendingDelete?.seqId,
                            expectedOperation = pendingDelete?.operation ?: MutationOperation.DELETE,
                        )
                        when (val outcome = syncNowInternal(SyncTrigger.LOCAL_MUTATION)) {
                            is SyncOutcome.Success -> outcome.copy(pushedMutations = outcome.pushedMutations + 1)
                            else -> outcome
                        }
                    } else {
                        val pendingUpdate = pendingForTask.lastOrNull { it.operation != MutationOperation.DELETE }
                        val taskForPush = task.copy(
                            collectionId = collectionUrl,
                            etag = serverMatch?.etag,
                            remoteHref = serverMatch?.remoteHref ?: task.remoteHref,
                        )
                        val newEtag = calDavClient.upsertTask(
                            collectionUrl = collectionUrl,
                            task = taskForPush,
                            credentials = credentials,
                        )
                        val resolvedHref = resolveTaskUrlString(collectionUrl, taskForPush)
                        taskRepository.markMutationSynced(
                            taskId = task.id,
                            newEtag = newEtag.ifBlank { null },
                            newRemoteHref = resolvedHref,
                            newCollectionId = collectionUrl,
                            expectedMutationSeqId = pendingUpdate?.seqId,
                            expectedOperation = pendingUpdate?.operation,
                        )
                        when (val outcome = syncNowInternal(SyncTrigger.LOCAL_MUTATION)) {
                            is SyncOutcome.Success -> outcome.copy(pushedMutations = outcome.pushedMutations + 1)
                            else -> outcome
                        }
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (conflict: CalDavConflictException) {
                    val msg = conflict.message ?: "Precondition failed (HTTP 412)."
                    taskRepository.markMutationConflict(task.id, msg)
                    SyncOutcome.PartialConflict(conflictCount = 1, message = msg)
                } catch (auth: CalDavAuthException) {
                    SyncOutcome.Failure(
                        reason = auth.message ?: "Authentication failed while resolving conflict.",
                        retryable = false,
                    )
                } catch (parse: CalDavParseException) {
                    SyncOutcome.Failure(
                        reason = parse.message ?: "Malformed CalDAV response while resolving conflict.",
                        retryable = false,
                    )
                } catch (parse: IcsParseException) {
                    SyncOutcome.Failure(
                        reason = parse.message ?: "Malformed iCalendar response while resolving conflict.",
                        retryable = false,
                    )
                } catch (ex: CalDavException) {
                    SyncOutcome.Failure(
                        reason = ex.message ?: "Failed resolving conflict for ${task.uid}.",
                        retryable = true,
                    )
                }
            } else {
                if (isDeleteConflict) {
                    if (task.syncState != SyncState.PENDING_DELETE) {
                        taskRepository.deleteLocalTask(task.id)
                    }
                } else {
                    taskRepository.upsertLocalTask(task)
                }
                syncNowInternal(SyncTrigger.LOCAL_MUTATION)
            }
        }
        invokePostSyncHook(SyncTrigger.LOCAL_MUTATION, outcome)
        outcome
    }

    override suspend fun resolveConflictAcceptServer(taskId: String): SyncOutcome = withContext(ioDispatcher) {
        val outcome = syncMutex.withLock {
            val config = settingsRepository.getSyncConfig()
            val task = taskRepository.getTask(taskId)
                ?: return@withLock syncNowInternal(SyncTrigger.MANUAL_PULL_TO_REFRESH)

            when (config.mode) {
                SyncMode.LOCAL_ONLY -> {
                    taskRepository.markMutationSynced(task.id, newEtag = null)
                    SyncOutcome.Success(syncedCollections = 0, pulledTasks = 0, pushedMutations = 0)
                }
                SyncMode.DIRECT_CALDAV -> resolveConflictAcceptServerDirectCalDav(config, task)
                SyncMode.DAVX5_PROVIDER,
                SyncMode.DAVX5_RELAY -> resolveConflictAcceptServerDavx5(config, task)
                SyncMode.COMPANION_RELAY -> resolveConflictAcceptServerRelay(task)
            }
        }
        invokePostSyncHook(SyncTrigger.MANUAL_PULL_TO_REFRESH, outcome)
        outcome
    }

    private suspend fun resolveConflictAcceptServerDirectCalDav(
        config: SyncConfig,
        task: TodoTask,
    ): SyncOutcome {
        val serverUrl = config.serverUrl.trim()
        if (serverUrl.isEmpty()) {
            return SyncOutcome.Failure(
                reason = "CalDAV server URL is not configured.",
                retryable = false,
            )
        }
        val credentials = CalDavCredentials(config.username, config.password)
        val targetCollections = try {
            resolveTargetCollections(config, serverUrl, credentials)
        } catch (ex: CancellationException) {
            throw ex
        } catch (auth: CalDavAuthException) {
            return SyncOutcome.Failure(reason = auth.message ?: "Authentication failed.", retryable = false)
        } catch (parse: CalDavParseException) {
            return SyncOutcome.Failure(reason = parse.message ?: "Malformed CalDAV response.", retryable = false)
        } catch (parse: IcsParseException) {
            return SyncOutcome.Failure(reason = parse.message ?: "Malformed iCalendar response.", retryable = false)
        } catch (ex: CalDavException) {
            return SyncOutcome.Failure(reason = ex.message ?: "CalDAV discovery failed.", retryable = true)
        }

        val collectionUrl = task.collectionId
            .takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            ?: targetCollections.firstOrNull()
            ?: return SyncOutcome.Success(syncedCollections = 0, pulledTasks = 0, pushedMutations = 0)

        val fetchResult = try {
            calDavClient.fetchTasks(collectionUrl, credentials)
        } catch (ex: CancellationException) {
            throw ex
        } catch (auth: CalDavAuthException) {
            return SyncOutcome.Failure(
                reason = auth.message ?: "Authentication failed while fetching tasks.",
                retryable = false,
            )
        } catch (parse: CalDavParseException) {
            return SyncOutcome.Failure(
                reason = parse.message ?: "Malformed CalDAV response while fetching tasks.",
                retryable = false,
            )
        } catch (parse: IcsParseException) {
            return SyncOutcome.Failure(
                reason = parse.message ?: "Malformed iCalendar response while fetching tasks.",
                retryable = false,
            )
        } catch (ex: CalDavException) {
            return SyncOutcome.Failure(
                reason = ex.message ?: "Failed fetching tasks from $collectionUrl.",
                retryable = true,
            )
        }

        // Only clear CONFLICT/outbox after the server fetch succeeds.
        taskRepository.markMutationSynced(task.id, newEtag = null, newCollectionId = collectionUrl)
        taskRepository.applyRemoteSyncResult(
            collectionId = collectionUrl,
            remoteTasks = fetchResult.tasks,
            deleteMissingSyncedTasks = true,
        )

        var pulledTasks = fetchResult.tasks.size
        for (otherCollectionUrl in targetCollections) {
            if (otherCollectionUrl == collectionUrl) continue
            try {
                val otherFetch = calDavClient.fetchTasks(otherCollectionUrl, credentials)
                taskRepository.applyRemoteSyncResult(
                    collectionId = otherCollectionUrl,
                    remoteTasks = otherFetch.tasks,
                    deleteMissingSyncedTasks = true,
                )
                pulledTasks += otherFetch.tasks.size
            } catch (ex: CancellationException) {
                throw ex
            } catch (auth: CalDavAuthException) {
                return SyncOutcome.Failure(
                    reason = auth.message ?: "Authentication failed while fetching tasks.",
                    retryable = false,
                )
            } catch (parse: CalDavParseException) {
                return SyncOutcome.Failure(
                    reason = parse.message ?: "Malformed CalDAV response while fetching tasks.",
                    retryable = false,
                )
            } catch (parse: IcsParseException) {
                return SyncOutcome.Failure(
                    reason = parse.message ?: "Malformed iCalendar response while fetching tasks.",
                    retryable = false,
                )
            } catch (ex: CalDavException) {
                return SyncOutcome.Failure(
                    reason = ex.message ?: "Failed fetching tasks from $otherCollectionUrl.",
                    retryable = true,
                )
            }
        }

        bestEffortRelaySnapshotAndConfig(config)
        val syncedCollectionCount = (targetCollections + collectionUrl).distinct().size
        return SyncOutcome.Success(
            syncedCollections = syncedCollectionCount,
            pulledTasks = pulledTasks,
            pushedMutations = 0,
        )
    }

    private suspend fun resolveConflictAcceptServerDavx5(
        config: SyncConfig,
        task: TodoTask,
    ): SyncOutcome {
        val bridge = dmfsTasksBridge ?: return SyncOutcome.Failure(
            reason = "DAVx5 org.dmfs.tasks bridge is not configured.",
            retryable = false,
        )
        when (bridge.checkAvailability()) {
            DmfsAvailability.ProviderMissing -> return SyncOutcome.Failure(
                reason = "DAVx5 task provider (org.dmfs.tasks) is not installed on this device.",
                retryable = false,
            )
            DmfsAvailability.PermissionDenied -> return SyncOutcome.Failure(
                reason = "Missing org.dmfs.permission.READ_TASKS / WRITE_TASKS permission.",
                retryable = false,
            )
            DmfsAvailability.Available -> Unit
        }
        val fetched = try {
            bridge.fetchAllTasks()
        } catch (_: SecurityException) {
            return SyncOutcome.Failure(
                reason = "Permission denied reading from org.dmfs.tasks provider.",
                retryable = false,
            )
        }

        taskRepository.markMutationSynced(task.id, newEtag = null)
        var pulledCount = 0
        for ((collectionId, tasks) in fetched.tasksByCollectionId) {
            taskRepository.applyRemoteSyncResult(
                collectionId = collectionId,
                remoteTasks = tasks,
                deleteMissingSyncedTasks = true,
            )
            pulledCount += tasks.size
        }
        val existingLocalTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        val staleDmfsCollections = existingLocalTasks
            .asSequence()
            .map { it.collectionId }
            .filter {
                it.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX) &&
                    it !in fetched.tasksByCollectionId
            }
            .distinct()
            .toList()
        for (staleCollectionId in staleDmfsCollections) {
            taskRepository.applyRemoteSyncResult(
                collectionId = staleCollectionId,
                remoteTasks = emptyList(),
                deleteMissingSyncedTasks = true,
            )
        }
        bestEffortRelaySnapshotAndConfig(config)
        return SyncOutcome.Success(
            syncedCollections = fetched.tasksByCollectionId.size,
            pulledTasks = pulledCount,
            pushedMutations = 0,
        )
    }

    private suspend fun resolveConflictAcceptServerRelay(task: TodoTask): SyncOutcome {
        val dataLayer = wearDataLayerClient ?: return SyncOutcome.Failure(
            reason = "Wear Data Layer client is unavailable.",
            retryable = false,
        )
        val nodes = dataLayer.getConnectedNodes()
        if (nodes.isEmpty()) {
            return SyncOutcome.Failure(
                reason = "No connected companion/watch node available for relay sync.",
                retryable = true,
            )
        }
        dataLayer.sendSyncRequest(
            WearSyncRequestPayload(
                trigger = SyncTrigger.MANUAL_PULL_TO_REFRESH,
                requestedAtEpochMs = System.currentTimeMillis(),
            ),
        )
        val snapshot = dataLayer.readLatestTasksSnapshot()
            ?: return SyncOutcome.Failure(
                reason = "No tasks snapshot received from companion relay.",
                retryable = true,
            )

        taskRepository.markMutationSynced(task.id, newEtag = null)
        if (snapshot.directories.isNotEmpty()) {
            settingsRepository.saveDirectories(snapshot.directories)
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
        return SyncOutcome.Success(
            syncedCollections = targetCollections.size,
            pulledTasks = snapshot.tasks.size,
            pushedMutations = 0,
        )
    }

    override fun schedulePeriodicSync(intervalMinutes: Int) {
        val safeInterval = intervalMinutes.coerceAtLeast(WearSyncWorkConstants.MIN_PERIODIC_INTERVAL_MINUTES.toInt())
        workScheduler?.schedulePeriodicSync(safeInterval)
    }

    override fun cancelPeriodicSync() {
        workScheduler?.cancelPeriodicSync()
    }

    private suspend fun syncDirectCalDav(config: SyncConfig): SyncOutcome {
        val serverUrl = config.serverUrl.trim()
        if (serverUrl.isEmpty()) {
            return SyncOutcome.Failure(
                reason = "CalDAV server URL is not configured.",
                retryable = false,
            )
        }
        val credentials = CalDavCredentials(
            username = config.username,
            password = config.password,
        )

        val targetCollections = try {
            resolveTargetCollections(config, serverUrl, credentials)
        } catch (ex: CancellationException) {
            throw ex
        } catch (auth: CalDavAuthException) {
            return SyncOutcome.Failure(reason = auth.message ?: "Authentication failed.", retryable = false)
        } catch (parse: CalDavParseException) {
            return SyncOutcome.Failure(reason = parse.message ?: "Malformed CalDAV response.", retryable = false)
        } catch (parse: IcsParseException) {
            return SyncOutcome.Failure(reason = parse.message ?: "Malformed iCalendar response.", retryable = false)
        } catch (ex: CalDavException) {
            return SyncOutcome.Failure(reason = ex.message ?: "CalDAV discovery failed.", retryable = true)
        }

        if (targetCollections.isEmpty()) {
            return SyncOutcome.Success(syncedCollections = 0, pulledTasks = 0, pushedMutations = 0)
        }

        val defaultCollectionUrl = targetCollections.first()
        var pushedCount = 0
        var conflictCount = 0
        var lastConflictMessage: String? = null

        val pendingMutations = taskRepository.getPendingOperations()
        for (mutation in pendingMutations) {
            val currentTask = taskRepository.getTask(mutation.taskId)
            if (currentTask?.syncState == SyncState.CONFLICT) {
                continue
            }
            val collectionUrl = mutation.collectionId
                .takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
                ?: defaultCollectionUrl

            try {
                when (mutation.operation) {
                    MutationOperation.CREATE,
                    MutationOperation.UPDATE -> {
                        val payload = mutation.payload ?: currentTask
                        if (payload == null) {
                            taskRepository.markMutationSynced(
                                taskId = mutation.taskId,
                                newEtag = null,
                                expectedMutationSeqId = mutation.seqId,
                                expectedOperation = mutation.operation,
                            )
                            continue
                        }
                        val taskForPush = payload.copy(
                            collectionId = collectionUrl,
                            etag = mutation.expectedEtag ?: payload.etag,
                            remoteHref = mutation.remoteHref ?: payload.remoteHref,
                        )
                        val newEtag = calDavClient.upsertTask(
                            collectionUrl = collectionUrl,
                            task = taskForPush,
                            credentials = credentials,
                        )
                        val resolvedHref = resolveTaskUrlString(collectionUrl, taskForPush)
                        val normalizedNewEtag = newEtag.ifBlank { null }
                        taskRepository.markMutationSynced(
                            taskId = mutation.taskId,
                            newEtag = normalizedNewEtag,
                            newRemoteHref = resolvedHref,
                            newCollectionId = collectionUrl,
                            expectedMutationSeqId = mutation.seqId,
                            expectedOperation = mutation.operation,
                        )
                        if (taskRepository.getTask(mutation.taskId) == null) {
                            val tombstoneTask = taskForPush.copy(
                                collectionId = collectionUrl,
                                etag = normalizedNewEtag,
                                remoteHref = resolvedHref,
                            )
                            var cleanupConflict = false
                            try {
                                calDavClient.deleteTask(
                                    taskUrl = resolvedHref,
                                    etag = normalizedNewEtag,
                                    credentials = credentials,
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: CalDavNotFoundException) {
                                // Already removed remotely.
                            } catch (conflict: CalDavConflictException) {
                                taskRepository.ensurePendingDeleteTombstone(tombstoneTask)
                                conflictCount++
                                lastConflictMessage = conflict.message ?: "Precondition failed (HTTP 412)."
                                cleanupConflict = true
                            } catch (auth: CalDavAuthException) {
                                taskRepository.ensurePendingDeleteTombstone(tombstoneTask)
                                return SyncOutcome.Failure(
                                    reason = auth.message ?: "Authentication failed during sync push.",
                                    retryable = false,
                                )
                            } catch (parse: CalDavParseException) {
                                taskRepository.ensurePendingDeleteTombstone(tombstoneTask)
                                return SyncOutcome.Failure(
                                    reason = parse.message ?: "Malformed CalDAV payload during sync push.",
                                    retryable = false,
                                )
                            } catch (parse: IcsParseException) {
                                taskRepository.ensurePendingDeleteTombstone(tombstoneTask)
                                return SyncOutcome.Failure(
                                    reason = parse.message ?: "Malformed iCalendar payload during sync push.",
                                    retryable = false,
                                )
                            } catch (ex: Exception) {
                                taskRepository.ensurePendingDeleteTombstone(tombstoneTask)
                                return SyncOutcome.Failure(
                                    reason = ex.message ?: "Failed deleting cancelled task ${mutation.taskUid}.",
                                    retryable = true,
                                )
                            }
                            if (!cleanupConflict) {
                                pushedCount++
                            }
                        } else {
                            pushedCount++
                        }
                    }
                    MutationOperation.DELETE -> {
                        val candidateHref = mutation.remoteHref?.takeIf { it.isNotBlank() }
                            ?: currentTask?.remoteHref?.takeIf { it.isNotBlank() }
                        val targetUrl = resolveTaskUrlString(
                            collectionUrl = collectionUrl,
                            task = TodoTask(
                                id = mutation.taskId,
                                uid = mutation.taskUid,
                                collectionId = collectionUrl,
                                summary = "",
                                remoteHref = candidateHref,
                            ),
                        )
                        try {
                            calDavClient.deleteTask(
                                taskUrl = targetUrl,
                                etag = mutation.expectedEtag,
                                credentials = credentials,
                            )
                        } catch (_: CalDavNotFoundException) {
                            // Already deleted remotely; finalize local tombstone cleanup.
                        }
                        taskRepository.markMutationSynced(
                            taskId = mutation.taskId,
                            newEtag = null,
                            expectedMutationSeqId = mutation.seqId,
                            expectedOperation = mutation.operation,
                        )
                        pushedCount++
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (conflict: CalDavConflictException) {
                conflictCount++
                lastConflictMessage = conflict.message ?: "Precondition failed (HTTP 412)."
                taskRepository.markMutationConflict(mutation.taskId, lastConflictMessage)
            } catch (auth: CalDavAuthException) {
                return SyncOutcome.Failure(
                    reason = auth.message ?: "Authentication failed during sync push.",
                    retryable = false,
                )
            } catch (parse: CalDavParseException) {
                return SyncOutcome.Failure(
                    reason = parse.message ?: "Malformed CalDAV payload during sync push.",
                    retryable = false,
                )
            } catch (parse: IcsParseException) {
                return SyncOutcome.Failure(
                    reason = parse.message ?: "Malformed iCalendar payload during sync push.",
                    retryable = false,
                )
            } catch (ex: CalDavException) {
                taskRepository.markMutationRetry(mutation.seqId, ex.message)
                return SyncOutcome.Failure(
                    reason = ex.message ?: "Failed pushing mutation ${mutation.taskUid}.",
                    retryable = true,
                )
            }
        }

        var pulledTasks = 0
        for (collectionUrl in targetCollections) {
            try {
                val fetchResult = calDavClient.fetchTasks(collectionUrl, credentials)
                taskRepository.applyRemoteSyncResult(
                    collectionId = collectionUrl,
                    remoteTasks = fetchResult.tasks,
                    deleteMissingSyncedTasks = true,
                )
                pulledTasks += fetchResult.tasks.size
            } catch (ex: CancellationException) {
                throw ex
            } catch (auth: CalDavAuthException) {
                return SyncOutcome.Failure(
                    reason = auth.message ?: "Authentication failed while fetching tasks.",
                    retryable = false,
                )
            } catch (parse: CalDavParseException) {
                return SyncOutcome.Failure(
                    reason = parse.message ?: "Malformed CalDAV response while fetching tasks.",
                    retryable = false,
                )
            } catch (parse: IcsParseException) {
                return SyncOutcome.Failure(
                    reason = parse.message ?: "Malformed iCalendar response while fetching tasks.",
                    retryable = false,
                )
            } catch (ex: CalDavException) {
                return SyncOutcome.Failure(
                    reason = ex.message ?: "Failed fetching tasks from $collectionUrl.",
                    retryable = true,
                )
            }
        }

        bestEffortRelaySnapshotAndConfig(config)

        return if (conflictCount > 0) {
            SyncOutcome.PartialConflict(
                conflictCount = conflictCount,
                message = lastConflictMessage ?: "$conflictCount task(s) had server ETag conflicts (HTTP 412).",
            )
        } else {
            SyncOutcome.Success(
                syncedCollections = targetCollections.size,
                pulledTasks = pulledTasks,
                pushedMutations = pushedCount,
            )
        }
    }

    private suspend fun resolveTargetCollections(
        config: SyncConfig,
        serverUrl: String,
        credentials: CalDavCredentials,
    ): List<String> {
        if (config.selectedCollectionUrls.isNotEmpty()) {
            return config.selectedCollectionUrls.distinct()
        }
        val cachedVTodo = settingsRepository.observeDirectories().first()
            .filter { it.supportsVTodo }
            .map { it.url }
        if (cachedVTodo.isNotEmpty()) {
            return cachedVTodo.distinct()
        }
        val discovered = calDavClient.discoverVTodoDirectories(serverUrl, credentials)
        settingsRepository.saveDirectories(discovered)
        return discovered.filter { it.supportsVTodo }.map { it.url }.distinct()
    }

    private suspend fun syncDavx5Provider(config: SyncConfig): SyncOutcome {
        val bridge = dmfsTasksBridge ?: return SyncOutcome.Failure(
            reason = "DAVx5 org.dmfs.tasks bridge is not configured.",
            retryable = false,
        )

        when (bridge.checkAvailability()) {
            DmfsAvailability.ProviderMissing -> return SyncOutcome.Failure(
                reason = "DAVx5 task provider (org.dmfs.tasks) is not installed on this device.",
                retryable = false,
            )
            DmfsAvailability.PermissionDenied -> return SyncOutcome.Failure(
                reason = "Missing org.dmfs.permission.READ_TASKS / WRITE_TASKS permission.",
                retryable = false,
            )
            DmfsAvailability.Available -> Unit
        }

        var pushedCount = 0
        val unresolvedPushedUids = mutableMapOf<String, String>()
        val pending = taskRepository.getPendingOperations()
        for (mutation in pending) {
            val currentTask = taskRepository.getTask(mutation.taskId)
            if (currentTask?.syncState == SyncState.CONFLICT) {
                continue
            }
            try {
                when (mutation.operation) {
                    MutationOperation.CREATE,
                    MutationOperation.UPDATE -> {
                        val payload = mutation.payload ?: currentTask
                        if (payload == null) {
                            taskRepository.markMutationSynced(
                                taskId = mutation.taskId,
                                newEtag = null,
                                expectedMutationSeqId = mutation.seqId,
                                expectedOperation = mutation.operation,
                            )
                            continue
                        }
                        val rowId = bridge.upsertTask(payload)
                        if (rowId != null) {
                            val resolvedCollectionId = payload.collectionId
                                .takeIf { it.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX) }
                                ?: bridge.resolveTargetCollectionId(payload.collectionId)
                            if (resolvedCollectionId == null) {
                                unresolvedPushedUids[mutation.taskId] = payload.uid
                            }
                            taskRepository.markMutationSynced(
                                taskId = mutation.taskId,
                                newEtag = payload.etag,
                                newRemoteHref = "${DmfsTasksContract.TASKS_URI}/$rowId",
                                newCollectionId = resolvedCollectionId,
                                expectedMutationSeqId = mutation.seqId,
                                expectedOperation = mutation.operation,
                            )
                            if (taskRepository.getTask(mutation.taskId) == null) {
                                unresolvedPushedUids.remove(mutation.taskId)
                                val targetCollectionId = resolvedCollectionId ?: mutation.collectionId
                                val tombstoneTask = payload.copy(
                                    collectionId = targetCollectionId,
                                    remoteHref = "${DmfsTasksContract.TASKS_URI}/$rowId",
                                )
                                try {
                                    bridge.deleteTask(mutation.taskUid, targetCollectionId)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: SecurityException) {
                                    taskRepository.ensurePendingDeleteTombstone(tombstoneTask)
                                    return SyncOutcome.Failure(
                                        reason = "Permission denied writing to org.dmfs.tasks provider.",
                                        retryable = false,
                                    )
                                } catch (ex: Exception) {
                                    taskRepository.ensurePendingDeleteTombstone(tombstoneTask)
                                    return SyncOutcome.Failure(
                                        reason = ex.message ?: "Failed deleting cancelled task from DAVx5 provider.",
                                        retryable = true,
                                    )
                                }
                            }
                            pushedCount++
                        } else {
                            taskRepository.markMutationRetry(mutation.seqId, "No DAVx5 task list available.")
                        }
                    }
                    MutationOperation.DELETE -> {
                        bridge.deleteTask(mutation.taskUid, mutation.collectionId)
                        taskRepository.markMutationSynced(
                            taskId = mutation.taskId,
                            newEtag = null,
                            expectedMutationSeqId = mutation.seqId,
                            expectedOperation = mutation.operation,
                        )
                        pushedCount++
                    }
                }
            } catch (_: SecurityException) {
                return SyncOutcome.Failure(
                    reason = "Permission denied writing to org.dmfs.tasks provider.",
                    retryable = false,
                )
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                taskRepository.markMutationRetry(mutation.seqId, ex.message)
                return SyncOutcome.Failure(
                    reason = ex.message ?: "Failed syncing mutation to DAVx5 provider.",
                    retryable = true,
                )
            }
        }

        val fetched = try {
            bridge.fetchAllTasks()
        } catch (_: SecurityException) {
            return SyncOutcome.Failure(
                reason = "Permission denied reading from org.dmfs.tasks provider.",
                retryable = false,
            )
        }

        if (unresolvedPushedUids.isNotEmpty()) {
            for ((taskId, uid) in unresolvedPushedUids) {
                val matched = fetched.tasksByCollectionId.entries.firstOrNull { (_, tasks) ->
                    tasks.any { it.uid == uid }
                }
                if (matched != null && taskRepository.getPendingOperations().none { it.taskId == taskId }) {
                    val matchedTask = matched.value.first { it.uid == uid }
                    taskRepository.markMutationSynced(
                        taskId = taskId,
                        newEtag = matchedTask.etag,
                        newRemoteHref = matchedTask.remoteHref,
                        newCollectionId = matched.key,
                    )
                }
            }
        }

        var pulledCount = 0
        for ((collectionId, tasks) in fetched.tasksByCollectionId) {
            taskRepository.applyRemoteSyncResult(
                collectionId = collectionId,
                remoteTasks = tasks,
                deleteMissingSyncedTasks = true,
            )
            pulledCount += tasks.size
        }

        val existingLocalTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        val staleDmfsCollections = existingLocalTasks
            .asSequence()
            .map { it.collectionId }
            .filter {
                it.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX) &&
                    it !in fetched.tasksByCollectionId
            }
            .distinct()
            .toList()
        for (staleCollectionId in staleDmfsCollections) {
            taskRepository.applyRemoteSyncResult(
                collectionId = staleCollectionId,
                remoteTasks = emptyList(),
                deleteMissingSyncedTasks = true,
            )
        }

        bestEffortRelaySnapshotAndConfig(config)

        return SyncOutcome.Success(
            syncedCollections = fetched.tasksByCollectionId.size,
            pulledTasks = pulledCount,
            pushedMutations = pushedCount,
        )
    }

    private suspend fun syncViaCompanionRelay(trigger: SyncTrigger): SyncOutcome {
        val dataLayer = wearDataLayerClient ?: return SyncOutcome.Failure(
            reason = "Wear Data Layer client is unavailable.",
            retryable = false,
        )

        val nodes = dataLayer.getConnectedNodes()
        if (nodes.isEmpty()) {
            return SyncOutcome.Failure(
                reason = "No connected companion/watch node available for relay sync.",
                retryable = true,
            )
        }

        var pushedMutations = 0
        val deliveredMutations = mutableListOf<Pair<PendingMutation, TodoTask?>>()
        val pending = taskRepository.getPendingOperations()
        for (mutation in pending) {
            val currentTask = taskRepository.getTask(mutation.taskId)
            if (currentTask?.syncState == SyncState.CONFLICT) {
                continue
            }
            val effectivePayload = if (mutation.operation == MutationOperation.DELETE) {
                null
            } else {
                mutation.payload ?: currentTask
            }
            if (mutation.operation != MutationOperation.DELETE && effectivePayload == null) {
                taskRepository.markMutationSynced(
                    taskId = mutation.taskId,
                    newEtag = null,
                    expectedMutationSeqId = mutation.seqId,
                    expectedOperation = mutation.operation,
                )
                continue
            }
            val delivered = dataLayer.sendTaskMutation(
                WearTaskMutationPayload(
                    operation = mutation.operation.name,
                    taskId = mutation.taskId,
                    taskUid = mutation.taskUid,
                    collectionId = mutation.collectionId,
                    task = effectivePayload,
                    expectedEtag = mutation.expectedEtag,
                    createdAtEpochMs = mutation.createdAt.toEpochMilli(),
                ),
            )
            if (delivered > 0) {
                deliveredMutations += mutation to effectivePayload
                pushedMutations++
            } else {
                taskRepository.markMutationRetry(mutation.seqId, "Relay node did not acknowledge mutation.")
                return SyncOutcome.Failure(
                    reason = "Failed to relay pending task mutation via Wearable Data Layer.",
                    retryable = true,
                )
            }
        }

        dataLayer.sendSyncRequest(
            WearSyncRequestPayload(
                trigger = trigger,
                requestedAtEpochMs = System.currentTimeMillis(),
            ),
        )

        val snapshot = dataLayer.readLatestTasksSnapshot()
            ?: return SyncOutcome.Failure(
                reason = "No tasks snapshot received from companion relay.",
                retryable = true,
            )

        if (snapshot.directories.isNotEmpty()) {
            settingsRepository.saveDirectories(snapshot.directories)
        }

        for ((mutation, effectivePayload) in deliveredMutations) {
            when (mutation.operation) {
                MutationOperation.DELETE -> {
                    val stillInSnapshot = snapshot.tasks.any { remote ->
                        remote.uid == mutation.taskUid &&
                            (mutation.collectionId == "local" || remote.collectionId == mutation.collectionId)
                    }
                    if (!stillInSnapshot) {
                        taskRepository.markMutationSynced(
                            taskId = mutation.taskId,
                            newEtag = null,
                            expectedMutationSeqId = mutation.seqId,
                            expectedOperation = mutation.operation,
                        )
                    }
                }
                MutationOperation.CREATE,
                MutationOperation.UPDATE -> {
                    val currentLocalTask = taskRepository.getTask(mutation.taskId)
                    val candidates = if (mutation.collectionId == "local") {
                        val nonLocal = snapshot.tasks.filter { remote ->
                            remote.uid == mutation.taskUid &&
                                remote.collectionId.isNotBlank() &&
                                remote.collectionId != "local"
                        }
                        val localOnly = snapshot.tasks.filter { remote ->
                            remote.uid == mutation.taskUid &&
                                remote.collectionId == "local"
                        }
                        nonLocal + localOnly
                    } else {
                        snapshot.tasks.filter { remote ->
                            remote.uid == mutation.taskUid &&
                                remote.collectionId == mutation.collectionId
                        }
                    }
                    if (currentLocalTask == null) {
                        val remoteMatch = candidates.firstOrNull()
                        val tombstoneCollectionId = remoteMatch?.collectionId?.takeIf { it.isNotBlank() }
                            ?: mutation.collectionId
                        val tombstoneEtag = remoteMatch?.etag ?: mutation.expectedEtag
                        val tombstoneHref = remoteMatch?.remoteHref ?: mutation.remoteHref
                        val tombstoneTask = (effectivePayload ?: TodoTask(
                            id = mutation.taskId,
                            uid = mutation.taskUid,
                            collectionId = tombstoneCollectionId,
                            summary = "",
                        )).copy(
                            id = mutation.taskId,
                            uid = mutation.taskUid,
                            collectionId = tombstoneCollectionId,
                            etag = tombstoneEtag,
                            remoteHref = tombstoneHref,
                        )
                        taskRepository.ensurePendingDeleteTombstone(tombstoneTask)
                        if (taskRepository.getTask(mutation.taskId)?.syncState == SyncState.PENDING_DELETE) {
                            try {
                                dataLayer.sendTaskMutation(
                                    WearTaskMutationPayload(
                                        operation = MutationOperation.DELETE.name,
                                        taskId = mutation.taskId,
                                        taskUid = mutation.taskUid,
                                        collectionId = tombstoneCollectionId,
                                        task = null,
                                        expectedEtag = tombstoneEtag,
                                        createdAtEpochMs = System.currentTimeMillis(),
                                    ),
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                                // Tombstone and DELETE outbox remain queued for the next relay sync.
                            }
                        }
                    } else {
                        val payloadForCheck = effectivePayload ?: currentLocalTask
                        val remoteMatch = candidates.firstOrNull { candidate ->
                            TaskSnapshotMatcher.isTaskReflectedInSnapshot(payloadForCheck, candidate)
                        }
                        if (remoteMatch != null && remoteMatch.collectionId.isNotBlank()) {
                            taskRepository.markMutationSynced(
                                taskId = mutation.taskId,
                                newEtag = remoteMatch.etag ?: mutation.expectedEtag,
                                newRemoteHref = remoteMatch.remoteHref ?: mutation.remoteHref,
                                newCollectionId = remoteMatch.collectionId,
                                expectedMutationSeqId = mutation.seqId,
                                expectedOperation = mutation.operation,
                            )
                        }
                    }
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

        return SyncOutcome.Success(
            syncedCollections = targetCollections.size,
            pulledTasks = snapshot.tasks.size,
            pushedMutations = pushedMutations,
        )
    }

    private fun resolveTaskUrlString(
        collectionUrl: String,
        task: TodoTask,
    ): String = collectionUrl.toHttpUrlOrNull()
        ?.let { calDavClient.resolveTaskUrl(it, task).toString() }
        ?: run {
            val remoteHref = task.remoteHref?.trim()?.takeIf { it.isNotEmpty() }
            remoteHref ?: "${collectionUrl.trimEnd('/')}/${task.uid.replace("/", "_")}.ics"
        }

    private suspend fun bestEffortRelaySnapshotAndConfig(config: SyncConfig) {
        val dataLayer = wearDataLayerClient ?: return
        if (!config.relayFallbackEnabled) return
        runCatching {
            dataLayer.pushSyncConfig(config)
            val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            val directories = settingsRepository.observeDirectories().first()
            dataLayer.publishTasksSnapshot(allTasks, directories)
        }
    }
}
