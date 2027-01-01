package org.aralozkaya.weardo.shared.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.aralozkaya.weardo.shared.caldav.CalDavAuthException
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.caldav.CalDavConflictException
import org.aralozkaya.weardo.shared.caldav.CalDavException
import org.aralozkaya.weardo.shared.caldav.CalDavFetchResult
import org.aralozkaya.weardo.shared.caldav.CalDavNotFoundException
import org.aralozkaya.weardo.shared.caldav.CalDavParseException
import org.aralozkaya.weardo.shared.caldav.CalDavRedirectOutsideCollectionException
import org.aralozkaya.weardo.shared.caldav.CalDavSecurityException
import org.aralozkaya.weardo.shared.caldav.CalDavTaskLookup
import org.aralozkaya.weardo.shared.caldav.IcsParseException
import android.util.Log
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.data.repository.CollectionMigration
import org.aralozkaya.weardo.shared.data.repository.PendingCollectionMove
import org.aralozkaya.weardo.shared.data.repository.PendingMutation
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.StageRecreationResult
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.aralozkaya.weardo.shared.model.CalDavUrlUtils
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
import org.aralozkaya.weardo.shared.model.EtagUtils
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
    private val enableOutboundRelay: Boolean = true,
) : SyncCoordinator {

    private val syncMutex = Mutex()

    override suspend fun <T> withSyncLock(block: suspend () -> T): T = syncMutex.withLock {
        block()
    }

    private suspend fun withSyncAccount(block: suspend () -> SyncOutcome): SyncOutcome =
        syncMutex.withLock { settingsRepository.withAccountScope(block) }

    override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome =
        runSync(trigger, null)

    override suspend fun syncRelayRequest(request: WearSyncRequestPayload): SyncOutcome =
        runSync(SyncTrigger.COMPANION_RELAY, request.requestId)

    private suspend fun runSync(trigger: SyncTrigger, requestId: String?): SyncOutcome = withContext(ioDispatcher) {
        val outcome = withSyncAccount {
            syncNowInternal(trigger, requestId)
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

    private suspend fun syncNowInternal(trigger: SyncTrigger, requestId: String? = null): SyncOutcome {
        return try {
            val config = settingsRepository.getSyncConfig()
            val shouldClear = !enableOutboundRelay || !config.relayFallbackEnabled ||
                config.mode == SyncMode.LOCAL_ONLY || config.mode == SyncMode.DIRECT_CALDAV
            val canPublish = enableOutboundRelay && config.relayFallbackEnabled && (
                config.mode == SyncMode.DAVX5_PROVIDER ||
                    config.mode == SyncMode.DAVX5_RELAY ||
                    (config.mode == SyncMode.LOCAL_ONLY && trigger == SyncTrigger.COMPANION_RELAY)
            )
            val withdrawal = if (enableOutboundRelay && shouldClear && !canPublish) {
                settingsRepository.pendingRelayWithdrawal()
            } else {
                null
            }
            // A headless coordinator cannot remove retained items. Leave any token for
            // a transport-equipped sync without turning unrelated local work into a retry loop.
            val cleanupFailed = shouldClear && !clearRetainedConfig()
            if (!cleanupFailed && withdrawal != null) settingsRepository.confirmRelayWithdrawal(withdrawal)
            val result = when (config.mode) {
                SyncMode.LOCAL_ONLY -> {
                    if (trigger == SyncTrigger.COMPANION_RELAY) bestEffortRelaySnapshotAndConfig(config, null, requestId)
                    SyncOutcome.Success(syncedCollections = 0, pulledTasks = 0, pushedMutations = 0)
                }
                SyncMode.DIRECT_CALDAV -> syncDirectCalDav(config)
                SyncMode.DAVX5_PROVIDER,
                SyncMode.DAVX5_RELAY -> syncDavx5Provider(config, requestId)
                SyncMode.COMPANION_RELAY -> syncViaCompanionRelay(trigger)
            }
            if (wearDataLayerClient != null && withdrawal != null && cleanupFailed && result is SyncOutcome.Success) {
                SyncOutcome.Failure("Could not remove previously shared watch data. Retry sync.", retryable = true)
            } else result
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            failureFromException(ex, "Sync failed.", retryable = true)
        }
    }

    override suspend fun resolveConflictKeepLocal(taskId: String): SyncOutcome = withContext(ioDispatcher) {
        val outcome = withSyncAccount {
            try {
                var config = settingsRepository.getSyncConfig()
                var task = taskRepository.getTask(taskId)
                    ?: return@withSyncAccount syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                var pendingForTask = taskRepository.getPendingOperations().filter { it.taskId == taskId }
                var pendingDelete = pendingForTask.lastOrNull { it.operation == MutationOperation.DELETE }
                var isDeleteConflict = task.syncState == SyncState.PENDING_DELETE || pendingDelete != null

                if (config.mode == SyncMode.DIRECT_CALDAV) {
                    val serverUrl = config.serverUrl.trim()
                    if (serverUrl.isEmpty()) {
                        return@withSyncAccount SyncOutcome.Failure(
                            reason = "CalDAV server URL is not configured.",
                            retryable = false,
                        )
                    }
                    val serverHttpUrl = serverUrl.toHttpUrlOrNull()
                        ?: return@withSyncAccount SyncOutcome.Failure(
                            reason = "Invalid CalDAV server URL: $serverUrl",
                            retryable = false,
                        )
                    val credentials = CalDavCredentials(config.username, config.password)
                    var targetCollections = try {
                        resolveTargetCollections(config, serverUrl, credentials)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (auth: CalDavAuthException) {
                        return@withSyncAccount failureFromException(auth, "Authentication failed.", retryable = false)
                    } catch (sec: CalDavSecurityException) {
                        return@withSyncAccount failureFromException(sec, "Insecure CalDAV configuration.", retryable = false)
                    } catch (parse: IcsParseException) {
                        return@withSyncAccount failureFromException(parse, "Malformed iCalendar response.", retryable = false)
                    } catch (parse: CalDavParseException) {
                        return@withSyncAccount failureFromException(parse, "Malformed CalDAV response.", retryable = false)
                    } catch (ex: CalDavException) {
                        return@withSyncAccount failureFromException(ex, "CalDAV discovery failed.", retryable = true)
                    } catch (ex: Exception) {
                        return@withSyncAccount failureFromException(ex, "CalDAV discovery failed.", retryable = true)
                    }

                    val preReplayDeferred = taskRepository.getDeferredCollectionMigration(task.id)
                    val preReplayCollection = preReplayDeferred?.newCollectionId
                        ?: (if (isDeleteConflict) pendingDelete?.collectionId else pendingForTask.lastOrNull { it.operation != MutationOperation.DELETE }?.collectionId)
                            ?.takeUnless { it == "local" }
                        ?: task.collectionId.takeUnless { it == "local" }
                    when (val replay = replayPendingCollectionMoves(config, credentials, serverHttpUrl, targetCollections)) {
                        is PendingMoveReplayResult.Failed -> return@withSyncAccount replay.outcome
                        is PendingMoveReplayResult.Completed -> {
                            config = replay.config
                            if (replay.replayedAny) {
                                task = taskRepository.getTask(taskId)
                                    ?: return@withSyncAccount syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                                pendingForTask = taskRepository.getPendingOperations().filter { it.taskId == taskId }
                                pendingDelete = pendingForTask.lastOrNull { it.operation == MutationOperation.DELETE }
                                isDeleteConflict = task.syncState == SyncState.PENDING_DELETE || pendingDelete != null
                                val postReplayDeferred = taskRepository.getDeferredCollectionMigration(task.id)
                                val postReplayCollection = postReplayDeferred?.newCollectionId
                                    ?: (if (isDeleteConflict) pendingDelete?.collectionId else pendingForTask.lastOrNull { it.operation != MutationOperation.DELETE }?.collectionId)
                                        ?.takeUnless { it == "local" }
                                    ?: task.collectionId.takeUnless { it == "local" }
                                if ((preReplayCollection != null && postReplayCollection != preReplayCollection) ||
                                    postReplayDeferred != preReplayDeferred
                                ) {
                                    return@withSyncAccount SyncOutcome.Failure(
                                        reason = "Calendar moved to ${postReplayCollection ?: task.collectionId}. Review the task and retry conflict resolution.",
                                        retryable = false,
                                    )
                                }
                                targetCollections = resolveTargetCollections(config, serverUrl, credentials)
                            }
                        }
                    }

                    var pendingUpdate = pendingForTask.lastOrNull { it.operation != MutationOperation.DELETE }
                    val deferredMigration = taskRepository.getDeferredCollectionMigration(task.id)
                    val collectionUrl = deferredMigration?.newCollectionId
                        ?: (if (isDeleteConflict) pendingDelete?.collectionId else pendingUpdate?.collectionId)
                            ?.takeUnless { it == "local" }
                        ?: task.collectionId.takeUnless { it == "local" }
                        ?: resolveExplicitDefaultCollection(targetCollections)
                        ?: return@withSyncAccount if (targetCollections.isEmpty()) {
                            syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                        } else {
                            SyncOutcome.Failure(
                                reason = "Default calendar moved via redirect. Confirm the destination calendar before syncing unassigned tasks.",
                                retryable = false,
                            )
                        }

                    if (collectionUrl !in targetCollections) {
                        return@withSyncAccount SyncOutcome.Failure("The task collection is no longer selected.", retryable = false)
                    }
                    val preMoveHref = (if (isDeleteConflict) pendingDelete?.remoteHref else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: task.remoteHref
                    var stagedMutation = pendingUpdate
                    var wasPreviouslyStaged = pendingUpdate?.attemptedCreateHref != null
                    var isNewCreateAttempt = false
                    try {
                        val fetchResult = calDavClient.fetchTasks(
                            collectionUrl = collectionUrl,
                            credentials = credentials,
                            authorizedOrigin = serverHttpUrl,
                        )
                        val effectiveCollectionUrl = validateReportResult(
                            requestedCollectionUrl = collectionUrl,
                            fetchResult = fetchResult,
                            serverHttpUrl = serverHttpUrl,
                            targetCollections = targetCollections,
                        )
                        if (effectiveCollectionUrl != collectionUrl) {
                            persistCanonicalCollectionRedirect(
                                config = config,
                                oldUrl = collectionUrl,
                                newUrl = effectiveCollectionUrl,
                                verifiedMembers = fetchResult.tasks,
                            ) ?: return@withSyncAccount SyncOutcome.Failure(
                                reason = "CalDAV selection changed while resolving redirect.",
                                retryable = true,
                            )
                            return@withSyncAccount SyncOutcome.Failure(
                                reason = "Calendar moved to $effectiveCollectionUrl. Review the task and retry conflict resolution.",
                                retryable = false,
                            )
                        }
                        if (deferredMigration != null) {
                            val resolved = taskRepository.resolveDeferredCollectionMigration(
                                taskId = task.id,
                                targetCollectionId = effectiveCollectionUrl,
                                rebaseHref = { href ->
                                    rebaseCollectionHref(deferredMigration.oldCollectionId, effectiveCollectionUrl, href)
                                },
                                verifiedMembers = fetchResult.tasks,
                            )
                            if (!resolved) {
                                return@withSyncAccount SyncOutcome.Failure(
                                    reason = "Task conflicts with an existing local change in the moved calendar.",
                                    retryable = false,
                                )
                            }
                            task = taskRepository.getTask(taskId)
                                ?: return@withSyncAccount syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                            pendingForTask = taskRepository.getPendingOperations().filter { it.taskId == taskId }
                            pendingDelete = pendingForTask.lastOrNull { it.operation == MutationOperation.DELETE }
                            pendingUpdate = pendingForTask.lastOrNull { it.operation != MutationOperation.DELETE }
                            isDeleteConflict = task.syncState == SyncState.PENDING_DELETE || pendingDelete != null
                        }
                        val latestServerTasks = fetchResult.tasks
                        val expectedHref = if (isDeleteConflict) {
                            val rawHref = pendingDelete?.remoteHref?.takeIf { it.isNotBlank() }
                                ?: task.remoteHref?.takeIf { it.isNotBlank() }
                                ?: preMoveHref?.takeIf { it.isNotBlank() }
                            if (deferredMigration != null || effectiveCollectionUrl != collectionUrl) {
                                rebaseCollectionHref(
                                    deferredMigration?.oldCollectionId ?: collectionUrl,
                                    effectiveCollectionUrl,
                                    rawHref,
                                )
                            } else {
                                rawHref
                            }
                        } else {
                            null
                        }
                        val expectedResolvedUrl = expectedHref?.let {
                            resolveTaskUrlString(effectiveCollectionUrl, task.copy(remoteHref = it))
                        }
                        val serverMatch = latestServerTasks.firstOrNull { candidate ->
                            candidate.uid == task.uid &&
                                candidate.recurrenceId.orEmpty() == task.recurrenceId.orEmpty() &&
                                (expectedResolvedUrl == null || candidate.remoteHref?.let {
                                    resolveTaskUrlString(effectiveCollectionUrl, candidate.copy(remoteHref = it))
                                } == expectedResolvedUrl)
                        }
                        if (isDeleteConflict) {
                            if (serverMatch != null) {
                                val candidateHref = serverMatch.remoteHref?.takeIf { it.isNotBlank() }
                                    ?: expectedHref
                                val targetUrl = resolveTaskUrlString(
                                    collectionUrl = effectiveCollectionUrl,
                                    task = task.copy(remoteHref = candidateHref),
                                )
                                val latestEtag = EtagUtils.normalizeStrongEtag(serverMatch.etag)
                                    ?: return@withSyncAccount SyncOutcome.Failure(
                                        reason = "Cannot delete without a strong ETag for the current server task.",
                                        retryable = false,
                                    )
                                try {
                                    calDavClient.deleteTask(
                                        taskUrl = targetUrl,
                                        etag = latestEtag,
                                        credentials = credentials,
                                        authorizedOrigin = serverHttpUrl,
                                        authorizedCollectionUrl = effectiveCollectionUrl.toHttpUrlOrNull(),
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
                            val rebasedTaskHref = if (deferredMigration != null || effectiveCollectionUrl != collectionUrl) {
                                rebaseCollectionHref(
                                    deferredMigration?.oldCollectionId ?: collectionUrl,
                                    effectiveCollectionUrl,
                                    task.remoteHref?.takeIf { it.isNotBlank() } ?: preMoveHref,
                                )
                            } else {
                                task.remoteHref
                            }
                            val isCreateConflict = pendingUpdate?.operation == MutationOperation.CREATE ||
                                task.syncState == SyncState.PENDING_CREATE
                            if (isCreateConflict && serverMatch != null) {
                                val reason = "A task with UID ${task.uid} already exists on the server. Remove the duplicate or accept the server version."
                                taskRepository.markMutationConflict(
                                    taskId = task.id,
                                    errorMessage = reason,
                                    expectedMutation = stagedMutation,
                                    clearStagedCreate = !wasPreviouslyStaged,
                                )
                                return@withSyncAccount SyncOutcome.PartialConflict(
                                    conflictCount = 1,
                                    message = reason,
                                )
                            }
                            val pushedTask = pendingUpdate?.payload ?: task
                            val taskForPush = pushedTask.copy(
                                collectionId = effectiveCollectionUrl,
                                etag = serverMatch?.etag,
                                remoteHref = serverMatch?.remoteHref ?: rebasedTaskHref,
                            )
                            val isNewCreate = pendingUpdate?.operation == MutationOperation.CREATE && serverMatch == null
                            isNewCreateAttempt = isNewCreate
                            val resolvedHref = resolveTaskUrlString(effectiveCollectionUrl, taskForPush)
                            if (isNewCreate) {
                                if (!taskRepository.stageCalDavCreate(task.id, pendingUpdate.seqId, effectiveCollectionUrl, resolvedHref)) {
                                    return@withSyncAccount syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                                }
                                stagedMutation = pendingUpdate.copy(collectionId = effectiveCollectionUrl, attemptedCreateHref = resolvedHref)
                            }
                            val (normalizedNewEtag, effectiveHref, cancelledNewCreate) = settingsRepository.withRemoteWrite {
                                val upsertResult = calDavClient.upsertTaskWithUrl(
                                    collectionUrl = effectiveCollectionUrl,
                                    task = taskForPush,
                                    credentials = credentials,
                                    authorizedOrigin = serverHttpUrl,
                                )
                                val newEtag = upsertResult.etag.ifBlank { null }
                                val finalHref = upsertResult.finalUrl
                                val cancelled = withContext(NonCancellable) {
                                    taskRepository.markMutationSynced(
                                        taskId = task.id,
                                        newEtag = newEtag,
                                        newRemoteHref = finalHref,
                                        newCollectionId = effectiveCollectionUrl,
                                        expectedMutationSeqId = pendingUpdate?.seqId,
                                        expectedOperation = pendingUpdate?.operation,
                                    )
                                    if (!isNewCreate) {
                                        false
                                    } else {
                                        val remaining = taskRepository.getTask(task.id)
                                        if (remaining == null) {
                                            taskRepository.ensurePendingDeleteTombstone(
                                                taskForPush.copy(
                                                    collectionId = effectiveCollectionUrl,
                                                    etag = newEtag,
                                                    remoteHref = finalHref,
                                                ),
                                            )
                                            true
                                        } else {
                                            remaining.syncState == SyncState.PENDING_DELETE ||
                                                taskRepository.getPendingOperations().any {
                                                    it.taskId == task.id && it.operation == MutationOperation.DELETE
                                                }
                                        }
                                    }
                                }
                                Triple(newEtag, finalHref, cancelled)
                            }
                            currentCoroutineContext().ensureActive()
                            if (cancelledNewCreate) {
                                val strongNewEtag = EtagUtils.normalizeStrongEtag(normalizedNewEtag)
                                if (strongNewEtag != null) {
                                    try {
                                        calDavClient.deleteTask(
                                            taskUrl = effectiveHref,
                                            etag = strongNewEtag,
                                            credentials = credentials,
                                            authorizedOrigin = serverHttpUrl,
                                            authorizedCollectionUrl = effectiveCollectionUrl.toHttpUrlOrNull(),
                                        )
                                        taskRepository.markMutationSynced(
                                            taskId = task.id,
                                            newEtag = null,
                                            expectedOperation = MutationOperation.DELETE,
                                        )
                                    } catch (_: CalDavNotFoundException) {
                                        taskRepository.markMutationSynced(
                                            taskId = task.id,
                                            newEtag = null,
                                            expectedOperation = MutationOperation.DELETE,
                                        )
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (conflict: CalDavConflictException) {
                                        return@withSyncAccount SyncOutcome.PartialConflict(
                                            conflictCount = 1,
                                            message = ErrorMessageFormatter.fromThrowable(conflict, "Precondition failed (HTTP 412)."),
                                        )
                                    }
                                }
                            } else if (taskRepository.getTask(task.id)?.syncState == SyncState.CONFLICT) {
                                return@withSyncAccount SyncOutcome.PartialConflict(
                                    conflictCount = 1,
                                    message = "Task conflicts with an existing local change in the destination collection.",
                                )
                            }
                            when (val outcome = syncNowInternal(SyncTrigger.LOCAL_MUTATION)) {
                                is SyncOutcome.Success -> outcome.copy(pushedMutations = outcome.pushedMutations + 1)
                                else -> outcome
                            }
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (conflict: CalDavConflictException) {
                        val msg = ErrorMessageFormatter.fromThrowable(conflict, "Precondition failed (HTTP 412).")
                        taskRepository.markMutationConflict(
                            taskId = task.id,
                            errorMessage = msg,
                            expectedMutation = stagedMutation,
                            clearStagedCreate = isNewCreateAttempt && !wasPreviouslyStaged,
                        )
                        SyncOutcome.PartialConflict(conflictCount = 1, message = msg)
                    } catch (auth: CalDavAuthException) {
                        failureFromException(auth, "Authentication failed while resolving conflict.", retryable = false)
                    } catch (sec: CalDavSecurityException) {
                        failureFromException(sec, "Insecure CalDAV request rejected.", retryable = false)
                    } catch (parse: IcsParseException) {
                        failureFromException(parse, "Malformed iCalendar response while resolving conflict.", retryable = false)
                    } catch (parse: CalDavParseException) {
                        failureFromException(parse, "Malformed CalDAV response while resolving conflict.", retryable = false)
                    } catch (ex: CalDavException) {
                        failureFromException(ex, "Failed resolving conflict for ${task.uid}.", retryable = true)
                    } catch (ex: Exception) {
                        failureFromException(ex, "Failed resolving conflict for ${task.uid}.", retryable = true)
                    }
                } else if (config.mode == SyncMode.DAVX5_PROVIDER || config.mode == SyncMode.DAVX5_RELAY) {
                    val bridge = dmfsTasksBridge ?: return@withSyncAccount SyncOutcome.Failure(
                        reason = "DAVx5 org.dmfs.tasks bridge is not configured.",
                        retryable = false,
                    )
                    when (bridge.checkAvailability()) {
                        DmfsAvailability.ProviderMissing -> return@withSyncAccount SyncOutcome.Failure(
                            reason = "DAVx5 task provider (org.dmfs.tasks) is not installed on this device.",
                            retryable = false,
                        )
                        DmfsAvailability.PermissionDenied -> return@withSyncAccount SyncOutcome.Failure(
                            reason = "Missing org.dmfs.permission.READ_TASKS / WRITE_TASKS permission.",
                            retryable = false,
                        )
                        DmfsAvailability.Available -> Unit
                    }
                    val pendingUpdate = pendingForTask.lastOrNull { it.operation != MutationOperation.DELETE }
                    val targetCollectionId = (if (isDeleteConflict) pendingDelete?.collectionId else pendingUpdate?.collectionId)
                        ?.takeUnless { it == "local" }
                        ?: task.collectionId
                    if (targetCollectionId != "local" &&
                        !targetCollectionId.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX)
                    ) {
                        return@withSyncAccount SyncOutcome.Failure(
                            reason = "Queued mutation belongs to a different provider.",
                            retryable = false,
                        )
                    }
                    var activeStagedMutation: PendingMutation? = null
                    var activeCreateWasPreviouslyStaged = false
                    var isActiveCreateAttempt = false
                    try {
                        if (isDeleteConflict) {
                            val resolvedCol = if (targetCollectionId == "local") {
                                bridge.resolveTargetCollectionId("local")
                            } else {
                                targetCollectionId
                            }
                            if (resolvedCol == null) {
                                return@withSyncAccount SyncOutcome.Failure(
                                    reason = "Target DAVx5 task list is unavailable or disabled.",
                                    retryable = false,
                                )
                            }
                            val rawExpectedHref = pendingDelete?.remoteHref?.takeIf { it.isNotBlank() }
                                ?: task.remoteHref?.takeIf { it.isNotBlank() }
                            if (rawExpectedHref == null) {
                                val probe = bridge.fetchAllTasks()
                                val collectionTasks = probe.tasksByCollectionId[resolvedCol]
                                    ?: return@withSyncAccount SyncOutcome.Failure(
                                        reason = "Target DAVx5 task list is unavailable or disabled.",
                                        retryable = false,
                                    )
                                val matchingRow = collectionTasks.firstOrNull {
                                    it.uid == task.uid &&
                                        it.recurrenceId.orEmpty() == task.recurrenceId.orEmpty()
                                }
                                if (matchingRow != null) {
                                    return@withSyncAccount SyncOutcome.PartialConflict(
                                        conflictCount = 1,
                                        message = "Cannot safely delete DAVx5 task ${task.uid} without verifying create ownership. Accept the provider version or delete it directly in DAVx5.",
                                    )
                                }
                            } else {
                                when (bridge.deleteTaskResult(task.uid, resolvedCol, rawExpectedHref)) {
                                    DmfsDeleteResult.DELETED,
                                    DmfsDeleteResult.ALREADY_ABSENT,
                                    DmfsDeleteResult.REPLACED -> Unit
                                    DmfsDeleteResult.FAILED -> {
                                        return@withSyncAccount SyncOutcome.Failure(
                                            reason = "DAVx5 provider failed to delete task ${task.uid}.",
                                            retryable = true,
                                        )
                                    }
                                }
                            }
                            taskRepository.markMutationSynced(
                                taskId = task.id,
                                newEtag = null,
                                expectedMutationSeqId = pendingDelete?.seqId,
                                expectedOperation = pendingDelete?.operation ?: MutationOperation.DELETE,
                            )
                            when (val nextOutcome = syncNowInternal(SyncTrigger.LOCAL_MUTATION)) {
                                is SyncOutcome.Success -> nextOutcome.copy(pushedMutations = nextOutcome.pushedMutations + 1)
                                else -> nextOutcome
                            }
                        } else {
                            val isCreateConflict = pendingUpdate?.operation == MutationOperation.CREATE ||
                                task.syncState == SyncState.PENDING_CREATE
                            val wasPreviouslyStaged = pendingUpdate?.attemptedCreateHref != null
                            var stagedMutation = pendingUpdate
                            var effectiveOperation = pendingUpdate?.operation
                            val stagedCollectionId = if (targetCollectionId == "local") {
                                bridge.resolveTargetCollectionId("local") ?: "local"
                            } else {
                                targetCollectionId
                            }
                            if (isCreateConflict) {
                                isActiveCreateAttempt = true
                                activeCreateWasPreviouslyStaged = wasPreviouslyStaged
                                activeStagedMutation = pendingUpdate
                            }
                            if (isCreateConflict &&
                                pendingUpdate != null &&
                                stagedCollectionId.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX)
                            ) {
                                if (!taskRepository.stagePendingCreate(task.id, pendingUpdate.seqId, stagedCollectionId, attemptedHref = "")) {
                                    return@withSyncAccount syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                                }
                                stagedMutation = pendingUpdate.copy(collectionId = stagedCollectionId, attemptedCreateHref = "")
                                activeStagedMutation = stagedMutation
                            }
                            val pushedTask = pendingUpdate?.payload ?: task
                            val targetTask = pushedTask.copy(
                                collectionId = stagedCollectionId,
                                remoteHref = pendingUpdate?.remoteHref?.takeIf { it.isNotBlank() }
                                    ?: pushedTask.remoteHref
                                    ?: task.remoteHref,
                            )
                            var upsertResult = (if (isCreateConflict) {
                                bridge.createTaskWithCollection(targetTask)
                            } else {
                                val expectedRemoteHref = pendingUpdate?.remoteHref?.takeIf { it.isNotBlank() }
                                    ?: task.remoteHref?.takeIf { it.isNotBlank() }
                                bridge.updateTaskWithCollection(targetTask, expectedRemoteHref)
                            }) ?: run {
                                val reason = "Target DAVx5 task list is unavailable or disabled."
                                if (isActiveCreateAttempt) {
                                    val retiredCancelled = withContext(NonCancellable) {
                                        taskRepository.recordNoWriteCreateFailure(
                                            taskId = task.id,
                                            expectedMutation = activeStagedMutation,
                                            errorMessage = reason,
                                            wasPreviouslyStaged = activeCreateWasPreviouslyStaged,
                                            incrementRetry = false,
                                        )
                                    }
                                    if (retiredCancelled) {
                                        return@withSyncAccount syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                                    }
                                }
                                return@withSyncAccount SyncOutcome.Failure(
                                    reason = reason,
                                    retryable = false,
                                )
                            }
                            if (isCreateConflict && !upsertResult.created) {
                                val reason = "A task with UID ${task.uid} already exists in DAVx5. Remove the duplicate or accept the provider version."
                                val retiredCancelled = withContext(NonCancellable) {
                                    taskRepository.recordRejectedCreateAttempt(
                                        taskId = task.id,
                                        expectedMutation = stagedMutation,
                                        errorMessage = reason,
                                        wasPreviouslyStaged = wasPreviouslyStaged,
                                    )
                                }
                                if (retiredCancelled) {
                                    return@withSyncAccount syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                                }
                                return@withSyncAccount SyncOutcome.PartialConflict(
                                    conflictCount = 1,
                                    message = reason,
                                )
                            }
                            if (!isCreateConflict && upsertResult.replaced) {
                                if (upsertResult.rowId.isNotBlank()) {
                                    return@withSyncAccount SyncOutcome.PartialConflict(
                                        conflictCount = 1,
                                        message = "Original DAVx5 task row for ${task.uid} was replaced or removed.",
                                    )
                                }
                                if (pendingUpdate != null &&
                                    stagedCollectionId.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX)
                                ) {
                                    when (taskRepository.stagePendingRecreation(task.id, pendingUpdate.seqId, stagedCollectionId)) {
                                        StageRecreationResult.STAGED -> Unit
                                        StageRecreationResult.NOT_STAGED -> {
                                            return@withSyncAccount syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                                        }
                                        StageRecreationResult.DESTINATION_OCCUPIED -> {
                                            val reason = "Task conflicts with an existing local change in the destination collection."
                                            taskRepository.markMutationConflict(
                                                taskId = task.id,
                                                errorMessage = reason,
                                                expectedMutation = pendingUpdate,
                                            )
                                            return@withSyncAccount SyncOutcome.PartialConflict(
                                                conflictCount = 1,
                                                message = reason,
                                            )
                                        }
                                    }
                                    stagedMutation = pendingUpdate.copy(
                                        collectionId = stagedCollectionId,
                                        operation = MutationOperation.CREATE,
                                        remoteHref = null,
                                        attemptedCreateHref = "",
                                    )
                                    effectiveOperation = MutationOperation.CREATE
                                    isActiveCreateAttempt = true
                                    activeCreateWasPreviouslyStaged = false
                                    activeStagedMutation = stagedMutation
                                }
                                val recreated = bridge.createTaskWithCollection(targetTask.copy(remoteHref = null))
                                    ?: run {
                                        val reason = "Target DAVx5 task list is unavailable or disabled."
                                        if (isActiveCreateAttempt) {
                                            val retiredCancelled = withContext(NonCancellable) {
                                                taskRepository.recordNoWriteCreateFailure(
                                                    taskId = task.id,
                                                    expectedMutation = activeStagedMutation,
                                                    errorMessage = reason,
                                                    wasPreviouslyStaged = activeCreateWasPreviouslyStaged,
                                                    incrementRetry = false,
                                                )
                                            }
                                            if (retiredCancelled) {
                                                return@withSyncAccount syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                                            }
                                        }
                                        return@withSyncAccount SyncOutcome.Failure(
                                            reason = reason,
                                            retryable = false,
                                        )
                                    }
                                if (!recreated.created) {
                                    val reason = "Original DAVx5 task row for ${task.uid} was replaced or removed."
                                    val retiredCancelled = withContext(NonCancellable) {
                                        taskRepository.recordRejectedCreateAttempt(
                                            taskId = task.id,
                                            expectedMutation = stagedMutation,
                                            errorMessage = reason,
                                            wasPreviouslyStaged = false,
                                        )
                                    }
                                    if (retiredCancelled) {
                                        return@withSyncAccount syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                                    }
                                    return@withSyncAccount SyncOutcome.PartialConflict(
                                        conflictCount = 1,
                                        message = reason,
                                    )
                                }
                                upsertResult = recreated
                            }
                            val resolvedHref = "${DmfsTasksContract.TASKS_URI}/${upsertResult.rowId}"
                            val cancelledNewInsert = withContext(NonCancellable) {
                                if (upsertResult.remindersVerified) {
                                    taskRepository.markMutationSynced(
                                        taskId = task.id,
                                        newEtag = targetTask.etag,
                                        newRemoteHref = resolvedHref,
                                        newCollectionId = upsertResult.collectionId,
                                        expectedMutationSeqId = pendingUpdate?.seqId,
                                        expectedOperation = effectiveOperation,
                                    )
                                } else {
                                    val reason = upsertResult.reminderVerificationError
                                        ?: "DAVx5 did not store the absolute reminders."
                                    taskRepository.recordCommittedProviderWriteForRetry(
                                        taskId = task.id,
                                        collectionId = upsertResult.collectionId,
                                        remoteHref = resolvedHref,
                                        errorMessage = reason,
                                    )
                                }
                                if (!upsertResult.created) {
                                    false
                                } else {
                                    val remaining = taskRepository.getTask(task.id)
                                    if (remaining == null) {
                                        taskRepository.ensurePendingDeleteTombstone(
                                            targetTask.copy(
                                                collectionId = upsertResult.collectionId,
                                                remoteHref = resolvedHref,
                                            ),
                                        )
                                        true
                                    } else {
                                        remaining.syncState == SyncState.PENDING_DELETE ||
                                            taskRepository.getPendingOperations().any {
                                                it.taskId == task.id && it.operation == MutationOperation.DELETE
                                            }
                                    }
                                }
                            }
                            currentCoroutineContext().ensureActive()
                            if (cancelledNewInsert) {
                                when (bridge.deleteTaskResult(task.uid, upsertResult.collectionId, resolvedHref)) {
                                    DmfsDeleteResult.DELETED,
                                    DmfsDeleteResult.ALREADY_ABSENT,
                                    DmfsDeleteResult.REPLACED -> {
                                        taskRepository.markMutationSynced(
                                            taskId = task.id,
                                            newEtag = null,
                                            expectedOperation = MutationOperation.DELETE,
                                        )
                                    }
                                    DmfsDeleteResult.FAILED -> {
                                        val reason = "DAVx5 provider failed to delete cancelled task ${task.uid}."
                                        val pendingDeleteSeqId = taskRepository.getPendingOperations()
                                            .lastOrNull {
                                                it.taskId == task.id && it.operation == MutationOperation.DELETE
                                            }?.seqId
                                        if (pendingDeleteSeqId != null) {
                                            taskRepository.markMutationRetry(pendingDeleteSeqId, reason)
                                        }
                                        return@withSyncAccount SyncOutcome.Failure(reason = reason, retryable = true)
                                    }
                                }
                            }
                            if (!upsertResult.remindersVerified && !cancelledNewInsert) {
                                val reason = upsertResult.reminderVerificationError
                                    ?: "DAVx5 did not store the absolute reminders."
                                return@withSyncAccount SyncOutcome.Failure(reason = reason, retryable = true)
                            }
                            if (!cancelledNewInsert && taskRepository.getTask(task.id)?.syncState == SyncState.CONFLICT) {
                                return@withSyncAccount SyncOutcome.PartialConflict(
                                    conflictCount = 1,
                                    message = "Task conflicts with an existing local change in the destination collection.",
                                )
                            }
                            when (val nextOutcome = syncNowInternal(SyncTrigger.LOCAL_MUTATION)) {
                                is SyncOutcome.Success -> nextOutcome.copy(pushedMutations = nextOutcome.pushedMutations + 1)
                                else -> nextOutcome
                            }
                        }
                    } catch (ex: DmfsBatchTooLargeException) {
                        val reason = checkNotNull(ex.message)
                        if (isActiveCreateAttempt) {
                            val retiredCancelled = withContext(NonCancellable) {
                                taskRepository.recordNoWriteCreateFailure(
                                    taskId = task.id,
                                    expectedMutation = activeStagedMutation,
                                    errorMessage = reason,
                                    wasPreviouslyStaged = activeCreateWasPreviouslyStaged,
                                    incrementRetry = false,
                                )
                            }
                            if (retiredCancelled) {
                                return@withSyncAccount syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                            }
                        }
                        SyncOutcome.Failure(reason, retryable = false)
                    } catch (ex: DmfsAlarmPreflightException) {
                        val reason = ex.message?.takeIf { it.isNotBlank() }
                            ?: "Could not read DAVx5 alarms before writing task."
                        if (isActiveCreateAttempt) {
                            val retiredCancelled = withContext(NonCancellable) {
                                taskRepository.recordNoWriteCreateFailure(
                                    taskId = task.id,
                                    expectedMutation = activeStagedMutation,
                                    errorMessage = reason,
                                    wasPreviouslyStaged = activeCreateWasPreviouslyStaged,
                                    incrementRetry = false,
                                    retryable = ex.retryable,
                                )
                            }
                            if (retiredCancelled) {
                                return@withSyncAccount syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                            }
                        }
                        SyncOutcome.Failure(
                            reason = reason,
                            retryable = ex.retryable,
                        )
                    } catch (_: SecurityException) {
                        SyncOutcome.Failure(
                            reason = "Permission denied writing to org.dmfs.tasks provider.",
                            retryable = false,
                        )
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        failureFromException(ex, "Failed resolving conflict in DAVx5 provider.", retryable = true)
                    }
                } else if (config.mode == SyncMode.COMPANION_RELAY) {
                    if (isDeleteConflict) {
                        val dataLayer = wearDataLayerClient ?: return@withSyncAccount SyncOutcome.Failure(
                            reason = "Wear Data Layer client is unavailable.",
                            retryable = false,
                        )
                        val peer = dataLayer.getConnectedNodes().singleOrNull()
                            ?: return@withSyncAccount SyncOutcome.Failure(
                                reason = "Relay sync requires exactly one connected companion.",
                                retryable = true,
                            )
                        val snapshot = dataLayer.requestSnapshot(peer.id, SyncTrigger.MANUAL_PULL_TO_REFRESH)
                            ?: return@withSyncAccount SyncOutcome.Failure(
                                reason = "No tasks snapshot received from companion relay.",
                                retryable = true,
                            )
                        val targetCollectionId = pendingDelete?.collectionId
                            ?.takeUnless { it.isBlank() || it == "local" }
                            ?: task.collectionId.ifBlank { "local" }
                        val remoteMatch = if (targetCollectionId != "local") {
                            val collectionMatches = snapshot.tasks.filter {
                                it.collectionId == targetCollectionId &&
                                    it.uid == task.uid &&
                                    it.recurrenceId.orEmpty() == task.recurrenceId.orEmpty()
                            }
                            if (collectionMatches.size > 1) {
                                return@withSyncAccount SyncOutcome.Failure(
                                    reason = "Multiple relay tasks matched this conflict in collection $targetCollectionId.",
                                    retryable = false,
                                )
                            }
                            collectionMatches.singleOrNull()
                        } else {
                            val nonLocalMatches = snapshot.tasks.filter {
                                it.collectionId.isNotBlank() &&
                                    it.collectionId != "local" &&
                                    it.uid == task.uid &&
                                    it.recurrenceId.orEmpty() == task.recurrenceId.orEmpty()
                            }
                            val localMatches = snapshot.tasks.filter {
                                it.collectionId.ifBlank { "local" } == "local" &&
                                    it.uid == task.uid &&
                                    it.recurrenceId.orEmpty() == task.recurrenceId.orEmpty()
                            }
                            val candidates = nonLocalMatches + localMatches
                            if (candidates.size > 1) {
                                return@withSyncAccount SyncOutcome.Failure(
                                    reason = "Task matched multiple collections in relay snapshot; cannot resolve deletion unambiguously.",
                                    retryable = false,
                                )
                            }
                            candidates.singleOrNull()
                        }
                        if (remoteMatch == null) {
                            val collectionComplete = targetCollectionId in snapshot.completeCollectionIds ||
                                (targetCollectionId == "local" && snapshot.fullDavx5Inventory)
                            if (!collectionComplete) {
                                if (snapshot.fullDavx5Inventory &&
                                    targetCollectionId.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX)
                                ) {
                                    return@withSyncAccount SyncOutcome.Failure(
                                        reason = "The companion no longer lists the task collection. Accept the server version to clear this conflict.",
                                        retryable = false,
                                    )
                                }
                                return@withSyncAccount SyncOutcome.Failure(
                                    reason = "Waiting for a complete companion snapshot.",
                                    retryable = true,
                                )
                            }
                            taskRepository.markMutationSynced(
                                taskId = task.id,
                                newEtag = null,
                                expectedMutationSeqId = pendingDelete?.seqId,
                                expectedOperation = pendingDelete?.operation ?: MutationOperation.DELETE,
                            )
                            syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                        } else {
                            val rebased = taskRepository.rebasePendingDeleteForConflictResolution(
                                taskId = task.id,
                                expectedMutationSeqId = pendingDelete?.seqId,
                                newEtag = remoteMatch.etag,
                                newCollectionId = remoteMatch.collectionId.takeIf { it.isNotBlank() } ?: targetCollectionId,
                                newRemoteHref = remoteMatch.remoteHref,
                            )
                            if (!rebased) {
                                return@withSyncAccount SyncOutcome.Failure(
                                    reason = "Task was modified locally while fetching relay snapshot. Please retry.",
                                    retryable = true,
                                )
                            }
                            syncNowInternal(SyncTrigger.LOCAL_MUTATION)
                        }
                    } else {
                        taskRepository.upsertLocalTask(task)
                        syncNowInternal(SyncTrigger.LOCAL_MUTATION)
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
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                failureFromException(ex, "Failed resolving conflict.", retryable = true)
            }
        }
        invokePostSyncHook(SyncTrigger.LOCAL_MUTATION, outcome)
        outcome
    }

    override suspend fun resolveConflictAcceptServer(taskId: String): SyncOutcome = withContext(ioDispatcher) {
        val outcome = withSyncAccount {
            try {
                val config = settingsRepository.getSyncConfig()
                val task = taskRepository.getTask(taskId)
                if (task?.syncState != SyncState.CONFLICT) {
                    return@withSyncAccount SyncOutcome.Failure("This conflict is no longer current.", retryable = false)
                }
                when (config.mode) {
                    SyncMode.LOCAL_ONLY -> SyncOutcome.Failure("No server is configured.", retryable = false)
                    SyncMode.DIRECT_CALDAV -> resolveConflictAcceptServerDirectCalDav(config, task)
                    SyncMode.DAVX5_PROVIDER,
                    SyncMode.DAVX5_RELAY -> resolveConflictAcceptServerDavx5(config, task)
                    SyncMode.COMPANION_RELAY -> resolveConflictAcceptServerRelay(task)
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                failureFromException(ex, "Failed accepting server version.", retryable = true)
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
        val serverHttpUrl = serverUrl.toHttpUrlOrNull()
            ?: return SyncOutcome.Failure(
                reason = "Invalid CalDAV server URL: $serverUrl",
                retryable = false,
            )
        val credentials = CalDavCredentials(config.username, config.password)
        var activeConfig = config
        var activeTask = task
        val expectedUpdatedAt = activeTask.updatedAt
        var pendingForTask = taskRepository.getPendingOperations().filter { it.taskId == activeTask.id }
        var pendingDelete = pendingForTask.lastOrNull { it.operation == MutationOperation.DELETE }
        val expectedMutationSeqIds = pendingForTask.map { it.seqId }.toSet()

        var targetCollections = try {
            resolveTargetCollections(activeConfig, serverUrl, credentials)
        } catch (ex: CancellationException) {
            throw ex
        } catch (auth: CalDavAuthException) {
            return failureFromException(auth, "Authentication failed.", retryable = false)
        } catch (sec: CalDavSecurityException) {
            return failureFromException(sec, "Insecure CalDAV configuration.", retryable = false)
        } catch (parse: IcsParseException) {
            return failureFromException(parse, "Malformed iCalendar response.", retryable = false)
        } catch (parse: CalDavParseException) {
            return failureFromException(parse, "Malformed CalDAV response.", retryable = false)
        } catch (ex: CalDavException) {
            return failureFromException(ex, "CalDAV discovery failed.", retryable = true)
        } catch (ex: Exception) {
            return failureFromException(ex, "CalDAV discovery failed.", retryable = true)
        }

        val preReplayDeferred = taskRepository.getDeferredCollectionMigration(activeTask.id)
        val preReplayCollection = preReplayDeferred?.newCollectionId
            ?: (pendingDelete?.collectionId ?: pendingForTask.lastOrNull()?.collectionId)
                ?.takeUnless { it == "local" }
            ?: activeTask.collectionId.takeUnless { it == "local" }
        when (val replay = replayPendingCollectionMoves(activeConfig, credentials, serverHttpUrl, targetCollections)) {
            is PendingMoveReplayResult.Failed -> return replay.outcome
            is PendingMoveReplayResult.Completed -> {
                activeConfig = replay.config
                if (replay.replayedAny) {
                    val refreshed = taskRepository.getTask(task.id)
                    if (refreshed?.syncState != SyncState.CONFLICT) {
                        return SyncOutcome.Failure("This conflict is no longer current.", retryable = false)
                    }
                    activeTask = refreshed
                    pendingForTask = taskRepository.getPendingOperations().filter { it.taskId == activeTask.id }
                    pendingDelete = pendingForTask.lastOrNull { it.operation == MutationOperation.DELETE }
                    val refreshedSeqIds = pendingForTask.map { it.seqId }.toSet()
                    if (refreshed.updatedAt != expectedUpdatedAt || refreshedSeqIds != expectedMutationSeqIds) {
                        return SyncOutcome.Failure(
                            reason = "Task was modified locally while fetching the server version. Please retry.",
                            retryable = true,
                        )
                    }
                    val postReplayDeferred = taskRepository.getDeferredCollectionMigration(activeTask.id)
                    val postReplayCollection = postReplayDeferred?.newCollectionId
                        ?: (pendingDelete?.collectionId ?: pendingForTask.lastOrNull()?.collectionId)
                            ?.takeUnless { it == "local" }
                        ?: activeTask.collectionId.takeUnless { it == "local" }
                    if ((preReplayCollection != null && postReplayCollection != preReplayCollection) ||
                        postReplayDeferred != preReplayDeferred
                    ) {
                        return SyncOutcome.Failure(
                            reason = "Calendar moved to ${postReplayCollection ?: activeTask.collectionId}. Review the task and retry conflict resolution.",
                            retryable = false,
                        )
                    }
                    targetCollections = resolveTargetCollections(activeConfig, serverUrl, credentials)
                }
            }
        }

        val deferredMigration = taskRepository.getDeferredCollectionMigration(activeTask.id)
        val collectionUrl = deferredMigration?.newCollectionId
            ?: (pendingDelete?.collectionId ?: pendingForTask.lastOrNull()?.collectionId)
                ?.takeUnless { it == "local" }
            ?: activeTask.collectionId.takeUnless { it == "local" }
            ?: resolveExplicitDefaultCollection(targetCollections)
            ?: return if (targetCollections.isEmpty()) {
                SyncOutcome.Success(syncedCollections = 0, pulledTasks = 0, pushedMutations = 0)
            } else {
                SyncOutcome.Failure(
                    reason = "Default calendar moved via redirect. Confirm the destination calendar before syncing unassigned tasks.",
                    retryable = false,
                )
            }

        if (collectionUrl !in targetCollections) {
            return SyncOutcome.Failure("The task collection is no longer selected.", retryable = false)
        }
        val fetchResult = try {
            calDavClient.fetchTasks(
                collectionUrl = collectionUrl,
                credentials = credentials,
                authorizedOrigin = serverHttpUrl,
            )
        } catch (ex: CancellationException) {
            throw ex
        } catch (auth: CalDavAuthException) {
            return failureFromException(auth, "Authentication failed while fetching tasks.", retryable = false)
        } catch (sec: CalDavSecurityException) {
            return failureFromException(sec, "Insecure CalDAV request rejected.", retryable = false)
        } catch (parse: IcsParseException) {
            return failureFromException(parse, "Malformed iCalendar response while fetching tasks.", retryable = false)
        } catch (parse: CalDavParseException) {
            return failureFromException(parse, "Malformed CalDAV response while fetching tasks.", retryable = false)
        } catch (ex: CalDavException) {
            return failureFromException(ex, "Failed fetching tasks from $collectionUrl.", retryable = true)
        } catch (ex: Exception) {
            return failureFromException(ex, "Failed fetching tasks from $collectionUrl.", retryable = true)
        }

        val effectiveCollectionUrl = try {
            validateReportResult(
                requestedCollectionUrl = collectionUrl,
                fetchResult = fetchResult,
                serverHttpUrl = serverHttpUrl,
                targetCollections = targetCollections,
            )
        } catch (sec: CalDavSecurityException) {
            return failureFromException(sec, "Insecure CalDAV REPORT redirect rejected.", retryable = false)
        }
        if (effectiveCollectionUrl != collectionUrl) {
            persistCanonicalCollectionRedirect(
                config = activeConfig,
                oldUrl = collectionUrl,
                newUrl = effectiveCollectionUrl,
                verifiedMembers = fetchResult.tasks,
            ) ?: return SyncOutcome.Failure(
                reason = "CalDAV selection changed while resolving redirect.",
                retryable = true,
            )
            return SyncOutcome.Failure(
                reason = "Calendar moved to $effectiveCollectionUrl. Review the task and retry conflict resolution.",
                retryable = false,
            )
        }
        val currentPendingDelete = pendingDelete
        val expectedResolvedUrl = if (currentPendingDelete != null) {
            val rawHref = currentPendingDelete.remoteHref?.takeIf { it.isNotBlank() }
                ?: activeTask.remoteHref?.takeIf { it.isNotBlank() }
            val expectedHref = if (deferredMigration != null || effectiveCollectionUrl != collectionUrl) {
                rebaseCollectionHref(
                    deferredMigration?.oldCollectionId ?: collectionUrl,
                    effectiveCollectionUrl,
                    rawHref,
                )
            } else {
                rawHref
            }
            try {
                expectedHref?.let { resolveTaskUrlString(effectiveCollectionUrl, activeTask.copy(remoteHref = it)) }
            } catch (sec: CalDavSecurityException) {
                return failureFromException(sec, "Insecure CalDAV task href rejected.", retryable = false)
            }
        } else {
            null
        }
        val remoteMatch = try {
            fetchResult.tasks.firstOrNull { candidate ->
                candidate.uid == activeTask.uid &&
                    candidate.recurrenceId.orEmpty() == activeTask.recurrenceId.orEmpty() &&
                    (expectedResolvedUrl == null || candidate.remoteHref?.let {
                        resolveTaskUrlString(effectiveCollectionUrl, candidate.copy(remoteHref = it))
                    } == expectedResolvedUrl)
            }
        } catch (sec: CalDavSecurityException) {
            return failureFromException(sec, "Insecure CalDAV task href rejected.", retryable = false)
        }
        val accepted = taskRepository.acceptServerConflictResolution(
            taskId = activeTask.id,
            expectedUpdatedAt = expectedUpdatedAt,
            expectedMutationSeqIds = expectedMutationSeqIds,
            collectionId = effectiveCollectionUrl,
            remoteTask = remoteMatch,
        )
        if (!accepted) {
            val latest = taskRepository.getTask(activeTask.id)
            if (deferredMigration != null && latest?.updatedAt == expectedUpdatedAt) {
                return SyncOutcome.Failure(
                    reason = "Task conflicts with an existing local change in the moved calendar.",
                    retryable = false,
                )
            }
            return SyncOutcome.Failure(
                reason = "Task was modified locally while fetching the server version. Please retry.",
                retryable = true,
            )
        }
        taskRepository.applyRemoteSyncResult(
            collectionId = effectiveCollectionUrl,
            remoteTasks = fetchResult.tasks,
            deleteMissingSyncedTasks = true,
        )

        // Accept Server resolves this collection. Refresh unrelated lists during the next sync.
        return SyncOutcome.Success(
            syncedCollections = 1,
            pulledTasks = fetchResult.tasks.size,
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
        val expectedUpdatedAt = task.updatedAt
        val pendingForTask = taskRepository.getPendingOperations().filter { it.taskId == task.id }
        val pendingDelete = pendingForTask.lastOrNull { it.operation == MutationOperation.DELETE }
        val expectedMutationSeqIds = pendingForTask.map { it.seqId }.toSet()
        val effectiveCollectionId = (pendingDelete?.collectionId ?: pendingForTask.lastOrNull()?.collectionId)
            ?.takeUnless { it == "local" }
            ?: task.collectionId
        val fetched = try {
            fetchProviderTasks(bridge)
        } catch (_: SecurityException) {
            return SyncOutcome.Failure(
                reason = "Permission denied reading from org.dmfs.tasks provider.",
                retryable = false,
            )
        }

        if (effectiveCollectionId != "local" && effectiveCollectionId !in fetched.tasksByCollectionId) {
            return SyncOutcome.Failure("The task list is unavailable.", retryable = true)
        }
        val remoteEntry = if (effectiveCollectionId != "local") {
            val collectionMatches = fetched.tasksByCollectionId[effectiveCollectionId]
                .orEmpty()
                .filter {
                    it.uid == task.uid && it.recurrenceId.orEmpty() == task.recurrenceId.orEmpty()
                }
                .map { effectiveCollectionId to it }
            if (collectionMatches.size > 1) {
                return SyncOutcome.Failure(
                    reason = "Multiple server tasks matched this conflict in collection $effectiveCollectionId.",
                    retryable = false,
                )
            }
            collectionMatches.singleOrNull()
        } else {
            val crossCollectionMatches = fetched.tasksByCollectionId.entries.flatMap { (colId, tasks) ->
                tasks.filter {
                    it.uid == task.uid && it.recurrenceId.orEmpty() == task.recurrenceId.orEmpty()
                }.map { colId to it }
            }
            if (crossCollectionMatches.size > 1) {
                return SyncOutcome.Failure(
                    reason = "Task matched multiple DAVx5 collections; cannot accept server version unambiguously.",
                    retryable = false,
                )
            }
            crossCollectionMatches.singleOrNull()
        }
        if (remoteEntry != null && !fetched.alarmsReadable) {
            return SyncOutcome.Failure("Could not verify provider reminders.", retryable = true)
        }
        val accepted = taskRepository.acceptServerConflictResolution(
            taskId = task.id,
            expectedUpdatedAt = expectedUpdatedAt,
            expectedMutationSeqIds = expectedMutationSeqIds,
            collectionId = remoteEntry?.first ?: effectiveCollectionId,
            remoteTask = remoteEntry?.second,
        )
        if (!accepted) {
            return SyncOutcome.Failure(
                reason = "Task was modified locally while fetching from DAVx5. Please retry.",
                retryable = true,
            )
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
        bestEffortRelaySnapshotAndConfig(config, fetched)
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
        val peer = dataLayer.getConnectedNodes().singleOrNull()
            ?: return SyncOutcome.Failure("Relay sync requires exactly one connected companion.", retryable = true)
        val expectedUpdatedAt = task.updatedAt
        val expectedMutationSeqIds = taskRepository.getPendingOperations()
            .filter { it.taskId == task.id }
            .map { it.seqId }
            .toSet()
        val snapshot = dataLayer.requestSnapshot(peer.id, SyncTrigger.MANUAL_PULL_TO_REFRESH)
            ?: return SyncOutcome.Failure(
                reason = "No tasks snapshot received from companion relay.",
                retryable = true,
            )

        val remoteMatch = if (task.collectionId != "local") {
            val collectionMatches = snapshot.tasks.filter {
                it.collectionId == task.collectionId &&
                    it.uid == task.uid &&
                    it.recurrenceId.orEmpty() == task.recurrenceId.orEmpty()
            }
            if (collectionMatches.size > 1) {
                return SyncOutcome.Failure(
                    reason = "Multiple relay tasks matched this conflict in collection ${task.collectionId}.",
                    retryable = false,
                )
            }
            collectionMatches.singleOrNull()
        } else {
            val nonLocalMatches = snapshot.tasks.filter {
                it.collectionId.isNotBlank() &&
                    it.collectionId != "local" &&
                    it.uid == task.uid &&
                    it.recurrenceId.orEmpty() == task.recurrenceId.orEmpty()
            }
            val localMatches = snapshot.tasks.filter {
                it.collectionId.ifBlank { "local" } == "local" &&
                    it.uid == task.uid &&
                    it.recurrenceId.orEmpty() == task.recurrenceId.orEmpty()
            }
            val candidates = nonLocalMatches + localMatches
            if (candidates.size > 1) {
                return SyncOutcome.Failure(
                    reason = "Task matched multiple collections in relay snapshot; cannot accept server version unambiguously.",
                    retryable = false,
                )
            }
            candidates.singleOrNull()
        }
        val withdrawn = snapshot.fullDavx5Inventory &&
            task.collectionId.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX) &&
            snapshot.tasks.none { it.collectionId == task.collectionId }
        if (remoteMatch == null && !withdrawn && task.collectionId !in snapshot.completeCollectionIds) {
            return SyncOutcome.Failure("Waiting for a complete companion snapshot.", retryable = true)
        }
        // Match the direct DAVx5 rule: an incomplete reminder read cannot adopt a task with unverified reminders,
        // but authoritative absence (e.g. a withdrawn list) can still be accepted.
        if (remoteMatch != null && (!snapshot.alarmsReadable || snapshot.hasUnverifiedActiveReminders(remoteMatch))) {
            return SyncOutcome.Failure("Could not verify provider reminders.", retryable = true)
        }
        val acceptedRemote = remoteMatch?.let { snapshot.retainAbsoluteReminders(it, task) }
        val accepted = taskRepository.acceptServerConflictResolution(
            taskId = task.id,
            expectedUpdatedAt = expectedUpdatedAt,
            expectedMutationSeqIds = expectedMutationSeqIds,
            collectionId = remoteMatch?.collectionId?.takeIf { it.isNotBlank() } ?: task.collectionId,
            remoteTask = acceptedRemote,
        )
        if (!accepted) {
            return SyncOutcome.Failure(
                reason = "Task was modified locally while fetching relay snapshot. Please retry.",
                retryable = true,
            )
        }
        val targetCollections = applyRelaySnapshot(snapshot)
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

    private suspend fun syncDirectCalDav(
        config: SyncConfig,
        allowRedirectRetry: Boolean = true,
        priorPushedCount: Int = 0,
        priorConflictCount: Int = 0,
        priorConflictMessage: String? = null,
    ): SyncOutcome {
        return try {
            val serverUrl = config.serverUrl.trim()
            if (serverUrl.isEmpty()) {
                return SyncOutcome.Failure(
                    reason = "CalDAV server URL is not configured.",
                    retryable = false,
                )
            }
            val serverHttpUrl = serverUrl.toHttpUrlOrNull()
                ?: return SyncOutcome.Failure(
                    reason = "Invalid CalDAV server URL: $serverUrl",
                    retryable = false,
                )
            val credentials = CalDavCredentials(
                username = config.username,
                password = config.password,
            )

            var targetCollections = try {
                resolveTargetCollections(config, serverUrl, credentials)
            } catch (ex: CancellationException) {
                throw ex
            } catch (auth: CalDavAuthException) {
                return failureFromException(auth, "Authentication failed.", retryable = false)
            } catch (sec: CalDavSecurityException) {
                return failureFromException(sec, "Insecure CalDAV configuration.", retryable = false)
            } catch (parse: IcsParseException) {
                return failureFromException(parse, "Malformed iCalendar response.", retryable = false)
            } catch (parse: CalDavParseException) {
                return failureFromException(parse, "Malformed CalDAV response.", retryable = false)
            } catch (ex: CalDavException) {
                return failureFromException(ex, "CalDAV discovery failed.", retryable = true)
            } catch (ex: Exception) {
                return failureFromException(ex, "CalDAV discovery failed.", retryable = true)
            }

            if (targetCollections.isEmpty()) {
                return if (priorConflictCount > 0) {
                    SyncOutcome.PartialConflict(
                        conflictCount = priorConflictCount,
                        message = priorConflictMessage ?: "$priorConflictCount task(s) had server ETag conflicts (HTTP 412).",
                    )
                } else {
                    SyncOutcome.Success(syncedCollections = 0, pulledTasks = 0, pushedMutations = priorPushedCount)
                }
            }

            var activeConfig = config
            var pushedCount = priorPushedCount
            var conflictCount = priorConflictCount
            var lastConflictMessage: String? = priorConflictMessage
            when (val replay = replayPendingCollectionMoves(activeConfig, credentials, serverHttpUrl, targetCollections)) {
                is PendingMoveReplayResult.Failed -> return replay.outcome
                is PendingMoveReplayResult.Completed -> {
                    activeConfig = replay.config
                    if (replay.conflictedCount > 0) {
                        conflictCount += replay.conflictedCount
                        if (lastConflictMessage == null) {
                            lastConflictMessage = "Calendar moved; verify task before syncing."
                        }
                    }
                    if (replay.replayedAny) {
                        targetCollections = resolveTargetCollections(activeConfig, serverUrl, credentials)
                    }
                }
            }
            val defaultCollectionUrl = resolveAssignableDefaultCollection(targetCollections)
            var blockedRedirectReason: String? = null

            val pendingMutations = taskRepository.getPendingOperations()
            for (mutation in pendingMutations) {
                val currentTask = taskRepository.getTask(mutation.taskId)
                if (currentTask?.syncState == SyncState.CONFLICT) {
                    continue
                }
                val isHttpCollection = mutation.collectionId.startsWith("http://", ignoreCase = true) ||
                    mutation.collectionId.startsWith("https://", ignoreCase = true)
                val collectionUrl = if (isHttpCollection) {
                    val mutUrl = mutation.collectionId.toHttpUrlOrNull()
                    if (mutUrl == null || !isSameOrigin(serverHttpUrl, mutUrl) || mutation.collectionId !in targetCollections) {
                        // Never push a queued mutation belonging to another server/account origin.
                        taskRepository.markMutationRetry(
                            mutation.seqId,
                            "Queued mutation belongs to a different CalDAV account.",
                        )
                        continue
                    }
                    mutation.collectionId
                } else if (mutation.collectionId == "local") {
                    defaultCollectionUrl ?: run {
                        val reason = "Default calendar moved via redirect. Confirm the destination calendar before syncing unassigned tasks."
                        taskRepository.markMutationRetry(mutation.seqId, reason)
                        blockedRedirectReason = blockedRedirectReason ?: reason
                        continue
                    }
                } else {
                    taskRepository.markMutationRetry(mutation.seqId, "Queued mutation belongs to a different provider.")
                    continue
                }

                var stagedMutation = mutation
                val wasPreviouslyStaged = mutation.attemptedCreateHref != null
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
                            val resolvedHref = resolveTaskUrlString(collectionUrl, taskForPush)
                            if (mutation.operation == MutationOperation.CREATE) {
                                if (!taskRepository.stageCalDavCreate(mutation.taskId, mutation.seqId, collectionUrl, resolvedHref)) {
                                    continue
                                }
                                stagedMutation = mutation.copy(collectionId = collectionUrl, attemptedCreateHref = resolvedHref)
                            }
                            val (normalizedNewEtag, effectiveHref, cancelledCreate) = settingsRepository.withRemoteWrite {
                                val upsertResult = calDavClient.upsertTaskWithUrl(
                                    collectionUrl = collectionUrl,
                                    task = taskForPush,
                                    credentials = credentials,
                                    authorizedOrigin = serverHttpUrl,
                                )
                                val normalizedNewEtag = upsertResult.etag.ifBlank { null }
                                val finalHref = upsertResult.finalUrl
                                val cancelledCreate = withContext(NonCancellable) {
                                    taskRepository.markMutationSynced(
                                        taskId = mutation.taskId,
                                        newEtag = normalizedNewEtag,
                                        newRemoteHref = finalHref,
                                        newCollectionId = collectionUrl,
                                        expectedMutationSeqId = mutation.seqId,
                                        expectedOperation = mutation.operation,
                                    )
                                    val remaining = taskRepository.getTask(mutation.taskId)
                                    if (remaining == null) {
                                        val tombstoneTask = taskForPush.copy(
                                            collectionId = collectionUrl,
                                            etag = normalizedNewEtag,
                                            remoteHref = finalHref,
                                        )
                                        // Persist tombstone BEFORE awaiting remote cleanup so CancellationException
                                        // or process death cannot lose the pending delete.
                                        taskRepository.ensurePendingDeleteTombstone(tombstoneTask)
                                        true
                                    } else {
                                        val hasPendingDelete = remaining.syncState == SyncState.PENDING_DELETE ||
                                            taskRepository.getPendingOperations().any {
                                                it.taskId == mutation.taskId && it.operation == MutationOperation.DELETE
                                            }
                                        mutation.operation == MutationOperation.CREATE && hasPendingDelete
                                    }
                                }
                                Triple(normalizedNewEtag, finalHref, cancelledCreate)
                            }
                            currentCoroutineContext().ensureActive()
                            if (cancelledCreate) {
                                val strongNewEtag = EtagUtils.normalizeStrongEtag(normalizedNewEtag)
                                if (strongNewEtag == null) {
                                    // Server omitted ETag or returned a weak ETag on PUT: do NOT issue an unconditional DELETE.
                                    // Keep the tombstone queued so a later sync validates the remote version and deletes safely with ETag.
                                    continue
                                }
                                var cleanupConflict = false
                                try {
                                    calDavClient.deleteTask(
                                        taskUrl = effectiveHref,
                                        etag = strongNewEtag,
                                        credentials = credentials,
                                        authorizedOrigin = serverHttpUrl,
                                        authorizedCollectionUrl = collectionUrl.toHttpUrlOrNull(),
                                    )
                                    taskRepository.markMutationSynced(
                                        taskId = mutation.taskId,
                                        newEtag = null,
                                        expectedOperation = MutationOperation.DELETE,
                                    )
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: CalDavNotFoundException) {
                                    // Already removed remotely.
                                    taskRepository.markMutationSynced(
                                        taskId = mutation.taskId,
                                        newEtag = null,
                                        expectedOperation = MutationOperation.DELETE,
                                    )
                                } catch (conflict: CalDavConflictException) {
                                    conflictCount++
                                    lastConflictMessage = ErrorMessageFormatter.fromThrowable(
                                        conflict,
                                        "Precondition failed (HTTP 412).",
                                    )
                                    cleanupConflict = true
                                } catch (auth: CalDavAuthException) {
                                    return failureFromException(
                                        auth,
                                        "Authentication failed during sync push.",
                                        retryable = false,
                                    )
                                } catch (sec: CalDavSecurityException) {
                                    return failureFromException(
                                        sec,
                                        "Insecure CalDAV request rejected.",
                                        retryable = false,
                                    )
                                } catch (parse: IcsParseException) {
                                    return failureFromException(
                                        parse,
                                        "Malformed iCalendar payload during sync push.",
                                        retryable = false,
                                    )
                                } catch (parse: CalDavParseException) {
                                    return failureFromException(
                                        parse,
                                        "Malformed CalDAV payload during sync push.",
                                        retryable = false,
                                    )
                                } catch (ex: Exception) {
                                    return failureFromException(
                                        ex,
                                        "Failed deleting cancelled task ${mutation.taskUid}.",
                                        retryable = true,
                                    )
                                }
                                if (!cleanupConflict) {
                                    pushedCount++
                                }
                            } else if (taskRepository.getTask(mutation.taskId)?.syncState == SyncState.CONFLICT) {
                                conflictCount++
                                lastConflictMessage = "Task conflicts with an existing local change in the destination collection."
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
                            // A later REPORT or GET cannot prove ownership of a staged CREATE whose response was lost.
                            // Auto-retire only when confirmed absent (404/410); otherwise keep an actionable conflict.
                            val strongExpectedEtag = EtagUtils.normalizeStrongEtag(mutation.expectedEtag)
                            val authorizedCollection = collectionUrl.toHttpUrlOrNull()
                            if (strongExpectedEtag == null) {
                                val stagedPayload = mutation.payload?.takeIf { !mutation.attemptedCreateHref.isNullOrBlank() }
                                if (stagedPayload != null) {
                                    val lookup = calDavClient.fetchTask(
                                        taskUrl = targetUrl,
                                        collectionId = collectionUrl,
                                        credentials = credentials,
                                        authorizedOrigin = serverHttpUrl,
                                        authorizedCollectionUrl = authorizedCollection,
                                    )
                                    if (lookup == CalDavTaskLookup.NotFound) {
                                        taskRepository.markMutationSynced(
                                            taskId = mutation.taskId,
                                            newEtag = null,
                                            expectedMutationSeqId = mutation.seqId,
                                            expectedOperation = mutation.operation,
                                        )
                                        pushedCount++
                                        continue
                                    }
                                }
                                val reason = "Cannot safely delete the remote task without its original strong ETag."
                                if (taskRepository.markMutationConflict(mutation.taskId, reason, mutation)) {
                                    conflictCount++
                                    lastConflictMessage = reason
                                }
                                continue
                            }
                            try {
                                calDavClient.deleteTask(
                                    taskUrl = targetUrl,
                                    etag = strongExpectedEtag,
                                    credentials = credentials,
                                    authorizedOrigin = serverHttpUrl,
                                    authorizedCollectionUrl = authorizedCollection,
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
                    val conflictMsg = ErrorMessageFormatter.fromThrowable(conflict, "Precondition failed (HTTP 412).")
                    if (taskRepository.markMutationConflict(
                            taskId = mutation.taskId,
                            errorMessage = conflictMsg,
                            expectedMutation = stagedMutation,
                            clearStagedCreate = mutation.operation == MutationOperation.CREATE && !wasPreviouslyStaged,
                        )
                    ) {
                        conflictCount++
                        lastConflictMessage = conflictMsg
                    }
                } catch (auth: CalDavAuthException) {
                    return failureFromException(auth, "Authentication failed during sync push.", retryable = false)
                } catch (redirectEx: CalDavRedirectOutsideCollectionException) {
                    if (!allowRedirectRetry) {
                        return failureFromException(redirectEx, "Insecure CalDAV request rejected.", retryable = false)
                    }
                    val probeResult = try {
                        calDavClient.fetchTasks(
                            collectionUrl = collectionUrl,
                            credentials = credentials,
                            authorizedOrigin = serverHttpUrl,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (auth: CalDavAuthException) {
                        return failureFromException(auth, "Authentication failed while fetching tasks.", retryable = false)
                    } catch (sec: CalDavSecurityException) {
                        return failureFromException(sec, "Insecure CalDAV request rejected.", retryable = false)
                    } catch (parse: IcsParseException) {
                        return failureFromException(parse, "Malformed iCalendar response while fetching tasks.", retryable = false)
                    } catch (parse: CalDavParseException) {
                        return failureFromException(parse, "Malformed CalDAV response while fetching tasks.", retryable = false)
                    } catch (ex: CalDavException) {
                        return failureFromException(ex, "Failed fetching tasks from $collectionUrl.", retryable = true)
                    } catch (ex: Exception) {
                        return failureFromException(ex, "Failed fetching tasks from $collectionUrl.", retryable = true)
                    }
                    val effectiveCollectionUrl = try {
                        validateReportResult(
                            requestedCollectionUrl = collectionUrl,
                            fetchResult = probeResult,
                            serverHttpUrl = serverHttpUrl,
                            targetCollections = targetCollections,
                        )
                    } catch (_: CalDavSecurityException) {
                        return failureFromException(redirectEx, "Insecure CalDAV request rejected.", retryable = false)
                    }
                    if (effectiveCollectionUrl == collectionUrl) {
                        return failureFromException(redirectEx, "Insecure CalDAV request rejected.", retryable = false)
                    }
                    val dirtyInOld = taskRepository.getPendingOperations()
                        .filter { it.collectionId == collectionUrl }
                        .map { it.taskId }
                        .distinct()
                        .filter { taskRepository.getTask(it)?.syncState != SyncState.CONFLICT }
                        .toSet()
                    val updatedConfig = persistCanonicalCollectionRedirect(
                        config = activeConfig,
                        oldUrl = collectionUrl,
                        newUrl = effectiveCollectionUrl,
                        verifiedMembers = probeResult.tasks,
                    ) ?: return failureFromException(
                        redirectEx,
                        "CalDAV selection changed while resolving redirect.",
                        retryable = true,
                    )
                    val newlyConflicted = dirtyInOld.count {
                        taskRepository.getTask(it)?.syncState == SyncState.CONFLICT
                    }
                    activeConfig = updatedConfig
                    taskRepository.applyRemoteSyncResult(
                        collectionId = effectiveCollectionUrl,
                        remoteTasks = probeResult.tasks,
                        deleteMissingSyncedTasks = true,
                    )
                    return syncDirectCalDav(
                        config = activeConfig,
                        allowRedirectRetry = false,
                        priorPushedCount = pushedCount,
                        priorConflictCount = conflictCount + newlyConflicted,
                        priorConflictMessage = lastConflictMessage ?: "Calendar moved; verify task before syncing.",
                    )
                } catch (sec: CalDavSecurityException) {
                    return failureFromException(sec, "Insecure CalDAV request rejected.", retryable = false)
                } catch (parse: IcsParseException) {
                    return failureFromException(parse, "Malformed iCalendar payload during sync push.", retryable = false)
                } catch (parse: CalDavParseException) {
                    return failureFromException(parse, "Malformed CalDAV payload during sync push.", retryable = false)
                } catch (ex: CalDavException) {
                    val failure = failureFromException(ex, "Failed pushing mutation ${mutation.taskUid}.", retryable = true)
                    taskRepository.markMutationRetry(mutation.seqId, failure.reason)
                    return failure
                } catch (ex: Exception) {
                    val failure = failureFromException(ex, "Failed pushing mutation ${mutation.taskUid}.", retryable = true)
                    taskRepository.markMutationRetry(mutation.seqId, failure.reason)
                    return failure
                }
            }

            var pulledTasks = 0
            for (collectionUrl in targetCollections) {
                try {
                    val fetchResult = calDavClient.fetchTasks(
                        collectionUrl = collectionUrl,
                        credentials = credentials,
                        authorizedOrigin = serverHttpUrl,
                    )
                    val effectiveCollectionUrl = validateReportResult(
                        requestedCollectionUrl = collectionUrl,
                        fetchResult = fetchResult,
                        serverHttpUrl = serverHttpUrl,
                        targetCollections = targetCollections,
                    )
                    if (effectiveCollectionUrl != collectionUrl) {
                        val dirtyInOld = taskRepository.getPendingOperations()
                            .filter { it.collectionId == collectionUrl }
                            .map { it.taskId }
                            .distinct()
                            .filter { taskRepository.getTask(it)?.syncState != SyncState.CONFLICT }
                            .toSet()
                        val updatedConfig = persistCanonicalCollectionRedirect(
                            config = activeConfig,
                            oldUrl = collectionUrl,
                            newUrl = effectiveCollectionUrl,
                            verifiedMembers = fetchResult.tasks,
                        ) ?: return SyncOutcome.Failure(
                            reason = "CalDAV selection changed while resolving redirect.",
                            retryable = true,
                        )
                        val newlyConflicted = dirtyInOld.count {
                            taskRepository.getTask(it)?.syncState == SyncState.CONFLICT
                        }
                        if (newlyConflicted > 0) {
                            conflictCount += newlyConflicted
                            if (lastConflictMessage == null) {
                                lastConflictMessage = "Calendar moved; verify task before syncing."
                            }
                        }
                        activeConfig = updatedConfig
                    }
                    taskRepository.applyRemoteSyncResult(
                        collectionId = effectiveCollectionUrl,
                        remoteTasks = fetchResult.tasks,
                        deleteMissingSyncedTasks = true,
                    )
                    pulledTasks += fetchResult.tasks.size
                } catch (ex: CancellationException) {
                    throw ex
                } catch (auth: CalDavAuthException) {
                    return failureFromException(auth, "Authentication failed while fetching tasks.", retryable = false)
                } catch (sec: CalDavSecurityException) {
                    return failureFromException(sec, "Insecure CalDAV request rejected.", retryable = false)
                } catch (parse: IcsParseException) {
                    return failureFromException(parse, "Malformed iCalendar response while fetching tasks.", retryable = false)
                } catch (parse: CalDavParseException) {
                    return failureFromException(parse, "Malformed CalDAV response while fetching tasks.", retryable = false)
                } catch (ex: CalDavException) {
                    return failureFromException(ex, "Failed fetching tasks from $collectionUrl.", retryable = true)
                } catch (ex: Exception) {
                    return failureFromException(ex, "Failed fetching tasks from $collectionUrl.", retryable = true)
                }
            }

            if (conflictCount > 0) {
                SyncOutcome.PartialConflict(
                    conflictCount = conflictCount,
                    message = lastConflictMessage ?: "$conflictCount task(s) had server ETag conflicts (HTTP 412).",
                )
            } else if (blockedRedirectReason != null) {
                SyncOutcome.Failure(
                    reason = blockedRedirectReason,
                    retryable = false,
                )
            } else {
                SyncOutcome.Success(
                    syncedCollections = targetCollections.size,
                    pulledTasks = pulledTasks,
                    pushedMutations = pushedCount,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            failureFromException(ex, "CalDAV sync failed.", retryable = true)
        }
    }

    private suspend fun resolveTargetCollections(
        config: SyncConfig,
        serverUrl: String,
        credentials: CalDavCredentials,
    ): List<String> {
        return try {
            val serverHttpUrl = serverUrl.toHttpUrlOrNull()
                ?: throw CalDavSecurityException("Invalid CalDAV server URL: $serverUrl")
            fun belongsToConfiguredOrigin(url: String): Boolean {
                val parsed = url.toHttpUrlOrNull() ?: return false
                return isSameOrigin(serverHttpUrl, parsed)
            }
            if (config.selectedCollectionUrls.isNotEmpty()) {
                val matchingSelected = config.selectedCollectionUrls.filter(::belongsToConfiguredOrigin).distinct()
                if (matchingSelected.isEmpty()) {
                    throw CalDavSecurityException(
                        "Selected CalDAV collection(s) do not belong to the configured server origin.",
                    )
                }
                return matchingSelected
            }
            val cachedVTodo = settingsRepository.observeDirectories().first()
                .filter { it.supportsVTodo && belongsToConfiguredOrigin(it.url) }
                .sortedWith(CalDavUrlUtils.DIRECTORY_COMPARATOR)
                .map { it.url }
            if (cachedVTodo.isNotEmpty()) {
                val pendingMoves = settingsRepository.getPendingCollectionMoves()
                return if (pendingMoves.isEmpty()) {
                    cachedVTodo.distinct()
                } else {
                    val directoryAppliedIds = taskRepository.getDirectoryAppliedCollectionMoveIds(
                        pendingMoves.mapNotNull { it.moveId.takeIf { id -> id.isNotBlank() } },
                    )
                    val moveByOldUrl = pendingMoves
                        .filter {
                            belongsToConfiguredOrigin(it.newUrl) &&
                                (it.moveId.isBlank() || it.moveId !in directoryAppliedIds)
                        }
                        .associate { it.oldUrl to it.newUrl }
                    cachedVTodo.map { moveByOldUrl[it] ?: it }.distinct()
                }
            }
            val discovered = calDavClient.discoverVTodoDirectories(
                principalOrHomeUrl = serverUrl,
                credentials = credentials,
                authorizedOrigin = serverHttpUrl,
            )
            settingsRepository.saveDirectoriesFor(config, discovered)
            discovered.filter { it.supportsVTodo }.sortedWith(CalDavUrlUtils.DIRECTORY_COMPARATOR).map { it.url }.distinct()
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: CalDavException) {
            throw ex
        } catch (ex: Exception) {
            throw IllegalStateException(
                ErrorMessageFormatter.fromThrowable(ex, "CalDAV discovery failed."),
                ex,
            )
        }
    }

    private suspend fun syncDavx5Provider(config: SyncConfig, requestId: String?): SyncOutcome {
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
        var conflictCount = 0
        var lastConflictMessage: String? = null
        val unresolvedPushedUids = mutableMapOf<String, String>()
        // A task the provider cannot accept atomically stays queued without withholding unrelated work.
        var blockedFailure: SyncOutcome.Failure? = null
        val blockedTaskIds = mutableSetOf<String>()
        val unverifiedReminderTaskRefs = mutableSetOf<WearTaskRef>()
        val pending = taskRepository.getPendingOperations()
        for (mutation in pending) {
            if (mutation.taskId in blockedTaskIds) continue
            if (mutation.collectionId != "local" &&
                !mutation.collectionId.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX)
            ) {
                taskRepository.markMutationRetry(mutation.seqId, "Queued mutation belongs to a different provider.")
                continue
            }
            val currentTask = taskRepository.getTask(mutation.taskId)
            if (currentTask?.syncState == SyncState.CONFLICT) {
                continue
            }
            var activeStagedMutation: PendingMutation? = null
            var activeCreateWasPreviouslyStaged = false
            var isActiveCreateAttempt = false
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
                        val effectivePayload = if (
                            payload.collectionId == "local" &&
                            mutation.collectionId.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX) &&
                            (mutation.attemptedCreateHref != null || !mutation.remoteHref.isNullOrBlank())
                        ) {
                            payload.copy(collectionId = mutation.collectionId)
                        } else {
                            payload
                        }
                        if (effectivePayload.collectionId != mutation.collectionId) {
                            taskRepository.markMutationRetry(mutation.seqId, "Task and queued collection differ.")
                            continue
                        }
                        var stagedMutation = mutation
                        val wasPreviouslyStaged = mutation.attemptedCreateHref != null
                        val upsertResult = if (mutation.operation == MutationOperation.CREATE) {
                            isActiveCreateAttempt = true
                            activeCreateWasPreviouslyStaged = wasPreviouslyStaged
                            activeStagedMutation = mutation
                            val stagedCollectionId = if (effectivePayload.collectionId == "local") {
                                bridge.resolveTargetCollectionId("local") ?: "local"
                            } else {
                                effectivePayload.collectionId
                            }
                            if (stagedCollectionId.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX)) {
                                if (!taskRepository.stagePendingCreate(mutation.taskId, mutation.seqId, stagedCollectionId, attemptedHref = "")) {
                                    continue
                                }
                                stagedMutation = mutation.copy(collectionId = stagedCollectionId, attemptedCreateHref = "")
                                activeStagedMutation = stagedMutation
                            }
                            val payloadForBridge = if (stagedCollectionId != effectivePayload.collectionId) {
                                effectivePayload.copy(collectionId = stagedCollectionId)
                            } else {
                                effectivePayload
                            }
                            bridge.createTaskWithCollection(payloadForBridge)
                        } else {
                            val expectedRemoteHref = mutation.remoteHref?.takeIf { it.isNotBlank() }
                                ?: effectivePayload.remoteHref?.takeIf { it.isNotBlank() }
                                ?: currentTask?.remoteHref?.takeIf { it.isNotBlank() }
                            bridge.updateTaskWithCollection(effectivePayload, expectedRemoteHref)
                        }
                        if (upsertResult != null) {
                            if (upsertResult.replaced) {
                                val reason = "Original DAVx5 task row for ${mutation.taskUid} was replaced or removed."
                                if (taskRepository.markMutationConflict(mutation.taskId, reason, stagedMutation)) {
                                    conflictCount++
                                    lastConflictMessage = reason
                                }
                                continue
                            }
                            val rowId = upsertResult.rowId
                            val resolvedCollectionId = upsertResult.collectionId
                            val resolvedHref = "${DmfsTasksContract.TASKS_URI}/$rowId"
                            if (mutation.operation == MutationOperation.CREATE && !upsertResult.created) {
                                val cancelledDelete = withContext(NonCancellable) {
                                    val remaining = taskRepository.getTask(mutation.taskId)
                                    val pendingDelete = taskRepository.getPendingOperations()
                                        .lastOrNull {
                                            it.taskId == mutation.taskId && it.operation == MutationOperation.DELETE
                                        }
                                    when {
                                        remaining == null -> {
                                            if (!wasPreviouslyStaged) {
                                                taskRepository.markMutationSynced(
                                                    taskId = mutation.taskId,
                                                    newEtag = null,
                                                    expectedMutationSeqId = mutation.seqId,
                                                    expectedOperation = mutation.operation,
                                                )
                                            }
                                            true to null
                                        }
                                        pendingDelete != null -> {
                                            if (!wasPreviouslyStaged) {
                                                taskRepository.markMutationSynced(
                                                    taskId = mutation.taskId,
                                                    newEtag = null,
                                                    expectedMutationSeqId = pendingDelete.seqId,
                                                    expectedOperation = MutationOperation.DELETE,
                                                )
                                            }
                                            true to pendingDelete
                                        }
                                        else -> false to null
                                    }
                                }
                                if (cancelledDelete.first) {
                                    if (wasPreviouslyStaged) {
                                        val reason = "Cannot safely delete DAVx5 task ${mutation.taskUid} without verifying create ownership."
                                        if (taskRepository.markMutationConflict(
                                                taskId = mutation.taskId,
                                                errorMessage = reason,
                                                expectedMutation = cancelledDelete.second,
                                            )
                                        ) {
                                            conflictCount++
                                            lastConflictMessage = reason
                                        }
                                    }
                                } else {
                                    val reason = "A task with UID ${mutation.taskUid} already exists in DAVx5 list $resolvedCollectionId."
                                    if (taskRepository.markMutationConflict(
                                            taskId = mutation.taskId,
                                            errorMessage = reason,
                                            expectedMutation = stagedMutation,
                                            clearStagedCreate = !wasPreviouslyStaged,
                                        )
                                    ) {
                                        conflictCount++
                                        lastConflictMessage = reason
                                    }
                                }
                                continue
                            }
                            val cancelledCreate = withContext(NonCancellable) {
                                if (upsertResult.remindersVerified) {
                                    taskRepository.markMutationSynced(
                                        taskId = mutation.taskId,
                                        newEtag = effectivePayload.etag,
                                        newRemoteHref = resolvedHref,
                                        newCollectionId = resolvedCollectionId,
                                        expectedMutationSeqId = mutation.seqId,
                                        expectedOperation = mutation.operation,
                                    )
                                } else {
                                    val reason = upsertResult.reminderVerificationError
                                        ?: "DAVx5 did not store the absolute reminders."
                                    taskRepository.recordCommittedProviderWriteForRetry(
                                        taskId = mutation.taskId,
                                        collectionId = resolvedCollectionId,
                                        remoteHref = resolvedHref,
                                        errorMessage = reason,
                                    )
                                }
                                val remaining = taskRepository.getTask(mutation.taskId)
                                if (remaining == null) {
                                    unresolvedPushedUids.remove(mutation.taskId)
                                    val tombstoneTask = effectivePayload.copy(
                                        collectionId = resolvedCollectionId,
                                        remoteHref = resolvedHref,
                                    )
                                    // Persist tombstone BEFORE awaiting cleanup delete so CancellationException
                                    // cannot drop the pending delete.
                                    taskRepository.ensurePendingDeleteTombstone(tombstoneTask)
                                    true
                                } else {
                                    val hasPendingDelete = remaining.syncState == SyncState.PENDING_DELETE ||
                                        taskRepository.getPendingOperations().any {
                                            it.taskId == mutation.taskId && it.operation == MutationOperation.DELETE
                                        }
                                    mutation.operation == MutationOperation.CREATE && hasPendingDelete
                                }
                            }
                            currentCoroutineContext().ensureActive()
                            if (cancelledCreate) {
                                try {
                                    when (bridge.deleteTaskResult(mutation.taskUid, resolvedCollectionId, resolvedHref)) {
                                        DmfsDeleteResult.DELETED,
                                        DmfsDeleteResult.ALREADY_ABSENT,
                                        DmfsDeleteResult.REPLACED -> {
                                            // REPLACED: the created row is gone; keep the newer resource that reuses its UID.
                                            taskRepository.markMutationSynced(
                                                taskId = mutation.taskId,
                                                newEtag = null,
                                                expectedOperation = MutationOperation.DELETE,
                                            )
                                        }
                                        DmfsDeleteResult.FAILED -> {
                                            val reason = "DAVx5 provider failed to delete cancelled task ${mutation.taskUid}."
                                            val pendingDeleteSeqId = taskRepository.getPendingOperations()
                                                .lastOrNull {
                                                    it.taskId == mutation.taskId &&
                                                        it.operation == MutationOperation.DELETE
                                                }?.seqId
                                            if (pendingDeleteSeqId != null) {
                                                taskRepository.markMutationRetry(pendingDeleteSeqId, reason)
                                            }
                                            blockedTaskIds += mutation.taskId
                                            blockedFailure = mergeBlockedFailure(
                                                blockedFailure,
                                                SyncOutcome.Failure(reason = reason, retryable = true),
                                            )
                                            continue
                                        }
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: SecurityException) {
                                    return SyncOutcome.Failure(
                                        reason = "Permission denied writing to org.dmfs.tasks provider.",
                                        retryable = false,
                                    )
                                } catch (ex: Exception) {
                                    return failureFromException(
                                        ex,
                                        "Failed deleting cancelled task from DAVx5 provider.",
                                        retryable = true,
                                    )
                                }
                            }
                            if (!upsertResult.remindersVerified && !cancelledCreate) {
                                val reason = upsertResult.reminderVerificationError
                                    ?: "DAVx5 did not store the absolute reminders."
                                unverifiedReminderTaskRefs += WearTaskRef.of(
                                    effectivePayload.copy(collectionId = resolvedCollectionId),
                                )
                                blockedTaskIds += mutation.taskId
                                blockedFailure = mergeBlockedFailure(
                                    blockedFailure,
                                    SyncOutcome.Failure(reason = reason, retryable = true),
                                )
                                continue
                            }
                            if (!cancelledCreate && taskRepository.getTask(mutation.taskId)?.syncState == SyncState.CONFLICT) {
                                conflictCount++
                                lastConflictMessage = "Task conflicts with an existing local change in the destination collection."
                                continue
                            }
                            pushedCount++
                        } else {
                            val reason = "Target DAVx5 task list is unavailable or disabled."
                            if (isActiveCreateAttempt) {
                                val retiredCancelled = withContext(NonCancellable) {
                                    taskRepository.recordNoWriteCreateFailure(
                                        taskId = mutation.taskId,
                                        expectedMutation = activeStagedMutation ?: mutation,
                                        errorMessage = reason,
                                        wasPreviouslyStaged = activeCreateWasPreviouslyStaged,
                                        incrementRetry = true,
                                    )
                                }
                                if (retiredCancelled) continue
                            } else {
                                taskRepository.markMutationRetry(mutation.seqId, reason)
                            }
                            blockedTaskIds += mutation.taskId
                            blockedFailure = mergeBlockedFailure(
                                blockedFailure,
                                SyncOutcome.Failure(reason = reason, retryable = false),
                            )
                        }
                    }
                    MutationOperation.DELETE -> {
                        val targetRemoteHref = if (mutation.remoteHref == null && mutation.attemptedCreateHref != null) {
                            val stagedPayload = mutation.payload
                            if (stagedPayload == null ||
                                !mutation.collectionId.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX)
                            ) {
                                val reason = "Cannot safely verify cancelled DAVx5 create without its staged payload."
                                if (taskRepository.markMutationConflict(mutation.taskId, reason, mutation)) {
                                    conflictCount++
                                    lastConflictMessage = reason
                                }
                                continue
                            }
                            val probe = bridge.fetchAllTasks()
                            val collectionTasks = probe.tasksByCollectionId[mutation.collectionId]
                            if (collectionTasks == null) {
                                val reason = "Target DAVx5 task list is unavailable or disabled."
                                taskRepository.markMutationRetry(mutation.seqId, reason)
                                blockedTaskIds += mutation.taskId
                                blockedFailure = mergeBlockedFailure(
                                    blockedFailure,
                                    SyncOutcome.Failure(reason = reason, retryable = false),
                                )
                                continue
                            }
                            val matches = collectionTasks.filter {
                                it.uid == mutation.taskUid &&
                                    it.recurrenceId.orEmpty() == stagedPayload.recurrenceId.orEmpty()
                            }
                            if (matches.isEmpty()) {
                                taskRepository.markMutationSynced(
                                    taskId = mutation.taskId,
                                    newEtag = null,
                                    expectedMutationSeqId = mutation.seqId,
                                    expectedOperation = mutation.operation,
                                )
                                pushedCount++
                                continue
                            }
                            // Cannot distinguish a crash-interrupted create from a pre-existing colliding row without ownership evidence.
                            val reason = "Cannot safely delete DAVx5 task ${mutation.taskUid} without verifying create ownership."
                            if (taskRepository.markMutationConflict(mutation.taskId, reason, mutation)) {
                                conflictCount++
                                lastConflictMessage = reason
                            }
                            continue
                        } else {
                            mutation.remoteHref
                        }
                        when (bridge.deleteTaskResult(mutation.taskUid, mutation.collectionId, targetRemoteHref)) {
                            DmfsDeleteResult.DELETED,
                            DmfsDeleteResult.ALREADY_ABSENT,
                            // The deleted resource no longer exists. Retire its intent and pull the replacement
                            // as a new server version instead of deleting it or retrying forever.
                            DmfsDeleteResult.REPLACED -> {
                                taskRepository.markMutationSynced(
                                    taskId = mutation.taskId,
                                    newEtag = null,
                                    expectedMutationSeqId = mutation.seqId,
                                    expectedOperation = mutation.operation,
                                )
                                pushedCount++
                            }
                            DmfsDeleteResult.FAILED -> {
                                val reason = "DAVx5 provider failed to delete task ${mutation.taskUid}."
                                taskRepository.markMutationRetry(mutation.seqId, reason)
                                blockedTaskIds += mutation.taskId
                                blockedFailure = mergeBlockedFailure(
                                    blockedFailure,
                                    SyncOutcome.Failure(reason = reason, retryable = true),
                                )
                            }
                        }
                    }
                }
            } catch (ex: DmfsBatchTooLargeException) {
                val reason = checkNotNull(ex.message)
                if (isActiveCreateAttempt) {
                    val retiredCancelled = withContext(NonCancellable) {
                        taskRepository.recordNoWriteCreateFailure(
                            taskId = mutation.taskId,
                            expectedMutation = activeStagedMutation ?: mutation,
                            errorMessage = reason,
                            wasPreviouslyStaged = activeCreateWasPreviouslyStaged,
                            incrementRetry = true,
                        )
                    }
                    if (retiredCancelled) continue
                } else {
                    taskRepository.markMutationRetry(mutation.seqId, reason)
                }
                blockedTaskIds += mutation.taskId
                blockedFailure = mergeBlockedFailure(
                    blockedFailure,
                    SyncOutcome.Failure(reason, retryable = false),
                )
            } catch (ex: DmfsAlarmPreflightException) {
                val reason = ex.message?.takeIf { it.isNotBlank() }
                    ?: "Could not read DAVx5 alarms before writing task."
                if (isActiveCreateAttempt) {
                    val retiredCancelled = withContext(NonCancellable) {
                        taskRepository.recordNoWriteCreateFailure(
                            taskId = mutation.taskId,
                            expectedMutation = activeStagedMutation ?: mutation,
                            errorMessage = reason,
                            wasPreviouslyStaged = activeCreateWasPreviouslyStaged,
                            incrementRetry = true,
                            retryable = ex.retryable,
                        )
                    }
                    if (retiredCancelled) continue
                } else {
                    taskRepository.markMutationRetry(mutation.seqId, reason)
                }
                if (mutation.collectionId.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX)) {
                    val recId = (mutation.payload ?: currentTask)?.recurrenceId.orEmpty()
                    unverifiedReminderTaskRefs += WearTaskRef(mutation.collectionId, mutation.taskUid, recId)
                }
                blockedTaskIds += mutation.taskId
                blockedFailure = mergeBlockedFailure(
                    blockedFailure,
                    SyncOutcome.Failure(reason = reason, retryable = ex.retryable),
                )
            } catch (_: SecurityException) {
                return SyncOutcome.Failure(
                    reason = "Permission denied writing to org.dmfs.tasks provider.",
                    retryable = false,
                )
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                val failure = failureFromException(
                    ex,
                    "Failed syncing mutation to DAVx5 provider.",
                    retryable = true,
                )
                taskRepository.markMutationRetry(mutation.seqId, failure.reason)
                return failure
            }
        }

        val fetched = try {
            fetchProviderTasks(bridge)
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

        bestEffortRelaySnapshotAndConfig(config, fetched, requestId, unverifiedReminderTaskRefs)

        blockedFailure?.let { return it }
        if (conflictCount > 0) {
            return SyncOutcome.PartialConflict(
                conflictCount = conflictCount,
                message = lastConflictMessage ?: "$conflictCount task(s) had DAVx5 sync conflicts.",
            )
        }
        return SyncOutcome.Success(
            syncedCollections = fetched.tasksByCollectionId.size,
            pulledTasks = pulledCount,
            pushedMutations = pushedCount,
        )
    }

    private suspend fun fetchProviderTasks(bridge: DmfsTasksBridge): DmfsFetchResult {
        val fetched = bridge.fetchAllTasks()
        // Inactive tasks have no scheduled alarm rows. Preserve their reminders for reopening.
        val cached = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            .associateBy { Triple(it.collectionId, it.uid, it.recurrenceId.orEmpty()) }
        return fetched.copy(tasksByCollectionId = fetched.tasksByCollectionId.mapValues { (collection, tasks) ->
            tasks.map { task ->
                val existing = cached[Triple(collection, task.uid, task.recurrenceId.orEmpty())] ?: return@map task
                val active = ReminderTriggerCalculator.isTaskEligibleForReminders(task)
                if (existing.remoteHref != null && existing.remoteHref != task.remoteHref) return@map task
                val reopened = active && (existing.pendingAlarmRestore ||
                    !ReminderTriggerCalculator.isTaskEligibleForReminders(existing))
                if (fetched.alarmsReadable && active && !reopened) {
                    return@map task
                }
                val missing = task.missingAbsoluteReminders(existing)
                if (missing.isEmpty()) return@map task
                var restoreFailed = false
                if (active && fetched.alarmsReadable && existing.syncState == SyncState.SYNCED) {
                    // A refused repair stays pending and must not withhold the authoritative read.
                    try {
                        bridge.restoreReopenedAlarms(task, missing)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (ex: Exception) {
                        Log.w("DefaultSyncCoordinator", "Could not restore reopened task alarms.", ex)
                        restoreFailed = true
                    }
                }
                task.copy(
                    reminders = task.reminders + missing,
                    pendingAlarmRestore = reopened && (!fetched.alarmsReadable || restoreFailed),
                )
            }
        })
    }

    private suspend fun syncViaCompanionRelay(trigger: SyncTrigger): SyncOutcome {
        val dataLayer = wearDataLayerClient ?: return SyncOutcome.Failure(
            reason = "Wear Data Layer client is unavailable.",
            retryable = false,
        )

        val peer = dataLayer.getConnectedNodes().singleOrNull()
            ?: return SyncOutcome.Failure("Relay sync requires exactly one connected companion.", retryable = true)

        var pushedMutations = 0
        var relayConflicts = 0
        var lastRelayConflictMessage: String? = null
        val deliveredMutations = mutableListOf<Triple<PendingMutation, TodoTask?, WearTaskMutationReceipt>>()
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
            if (mutation.operation == MutationOperation.CREATE &&
                !taskRepository.stagePendingCreate(mutation.taskId, mutation.seqId, mutation.collectionId, attemptedHref = "")
            ) {
                continue
            }
            val receipt = dataLayer.sendTaskMutationWithReceipt(
                peer.id,
                WearTaskMutationPayload(
                    operation = mutation.operation.name,
                    taskId = mutation.taskId,
                    taskUid = mutation.taskUid,
                    collectionId = mutation.collectionId,
                    task = effectivePayload,
                    expectedEtag = mutation.expectedEtag,
                    createdAtEpochMs = mutation.createdAt.toEpochMilli(),
                    mutationSeqId = mutation.seqId,
                ),
            )
            if (receipt != null) {
                if (receipt.conflict) {
                    val conflictMessage = receipt.conflictReason?.takeIf { it.isNotBlank() }
                        ?: "Companion rejected stale mutation due to ETag mismatch."
                    if (taskRepository.markMutationConflict(mutation.taskId, conflictMessage, mutation)) {
                        relayConflicts++
                        lastRelayConflictMessage = conflictMessage
                    }
                    continue
                }
                deliveredMutations += Triple(mutation, effectivePayload, receipt)
                pushedMutations++
            } else {
                taskRepository.markMutationRetry(mutation.seqId, "Relay node did not acknowledge mutation.")
                return SyncOutcome.Failure(
                    reason = "Failed to relay pending task mutation via Wearable Data Layer.",
                    retryable = true,
                )
            }
        }

        val snapshot = dataLayer.requestSnapshot(peer.id, trigger)
            ?: return SyncOutcome.Failure(
                reason = "No tasks snapshot received from companion relay.",
                retryable = true,
            )

        var withdrawnDeletes = 0
        val withdrawnMessage = "The companion no longer lists the task collection. Deletion could not be verified."
        for ((mutation, effectivePayload, receipt) in deliveredMutations) {
            when (mutation.operation) {
                MutationOperation.DELETE -> {
                    val stillInSnapshot = snapshot.tasks.any { remote ->
                        remote.uid == mutation.taskUid &&
                            (remote.collectionId == mutation.collectionId ||
                                (mutation.collectionId == "local" && !snapshot.fullDavx5Inventory))
                    }
                    // Only deliveredMutations have a byte-for-byte DELETE receipt including UID and seqId.
                    // A complete provider inventory can confirm a cancelled create with no assigned list.
                    val confirmed = mutation.collectionId in snapshot.completeCollectionIds ||
                        (mutation.collectionId == "local" && snapshot.fullDavx5Inventory)
                    if (!stillInSnapshot && !confirmed && snapshot.fullDavx5Inventory &&
                        mutation.collectionId.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX) &&
                        taskRepository.markMutationConflict(mutation.taskId, withdrawnMessage, mutation)
                    ) {
                        withdrawnDeletes++
                    } else if (!stillInSnapshot && confirmed) {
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
                    val committedCollectionId = receipt.committedCollectionId?.takeIf { it.isNotBlank() }
                    val committedRemoteHref = receipt.committedRemoteHref?.takeIf { it.isNotBlank() }
                    val candidates = when {
                        committedCollectionId != null -> snapshot.tasks.filter { remote ->
                            remote.uid == mutation.taskUid &&
                                remote.collectionId == committedCollectionId &&
                                (committedRemoteHref == null || remote.remoteHref == committedRemoteHref)
                        }
                        mutation.collectionId == "local" -> {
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
                        }
                        else -> snapshot.tasks.filter { remote ->
                            remote.uid == mutation.taskUid &&
                                remote.collectionId == mutation.collectionId &&
                                (committedRemoteHref == null || remote.remoteHref == committedRemoteHref)
                        }
                    }
                    val pendingDelete = taskRepository.getPendingOperations()
                        .lastOrNull { it.taskId == mutation.taskId && it.operation == MutationOperation.DELETE }
                    val isCancelledCreate = currentLocalTask == null ||
                        (mutation.operation == MutationOperation.CREATE &&
                            (currentLocalTask.syncState == SyncState.PENDING_DELETE || pendingDelete != null))
                    if (isCancelledCreate) {
                        // A UID match in another list cannot establish ownership of this create.
                        val tombstoneCollectionId = pendingDelete?.collectionId?.takeUnless { it == "local" }
                            ?: committedCollectionId
                            ?: pendingDelete?.collectionId
                            ?: mutation.collectionId
                        val tombstoneEtag = pendingDelete?.expectedEtag ?: receipt.committedEtag ?: mutation.expectedEtag
                        val tombstoneHref = pendingDelete?.remoteHref ?: committedRemoteHref ?: mutation.remoteHref
                        if (currentLocalTask == null) {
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
                        }
                        if (taskRepository.getTask(mutation.taskId)?.syncState == SyncState.PENDING_DELETE || pendingDelete != null) {
                            try {
                                dataLayer.sendTaskMutationWithReceipt(
                                    peer.id,
                                    WearTaskMutationPayload(
                                        operation = MutationOperation.DELETE.name,
                                        taskId = mutation.taskId,
                                        taskUid = mutation.taskUid,
                                        collectionId = tombstoneCollectionId,
                                        task = null,
                                        expectedEtag = tombstoneEtag,
                                        createdAtEpochMs = System.currentTimeMillis(),
                                        mutationSeqId = pendingDelete?.seqId ?: mutation.seqId,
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
                        val matchingCandidates = candidates.filter { candidate ->
                            snapshot.reflects(payloadForCheck, candidate, mutationCommitted = true)
                        }
                        val remoteMatch = matchingCandidates.singleOrNull()
                        if (remoteMatch != null && remoteMatch.collectionId.isNotBlank()) {
                            taskRepository.markMutationSynced(
                                taskId = mutation.taskId,
                                newEtag = remoteMatch.etag ?: receipt.committedEtag ?: mutation.expectedEtag,
                                newRemoteHref = remoteMatch.remoteHref ?: committedRemoteHref ?: mutation.remoteHref,
                                newCollectionId = remoteMatch.collectionId,
                                expectedMutationSeqId = mutation.seqId,
                                expectedOperation = mutation.operation,
                            )
                        }
                    }
                }
            }
        }

        val targetCollections = applyRelaySnapshot(snapshot)
        val totalConflicts = relayConflicts + withdrawnDeletes
        if (totalConflicts > 0) {
            val message = when {
                withdrawnDeletes > 0 && relayConflicts > 0 ->
                    "$withdrawnMessage ${lastRelayConflictMessage.orEmpty()}".trim()
                withdrawnDeletes > 0 -> withdrawnMessage
                else -> lastRelayConflictMessage ?: "Companion rejected stale mutation due to ETag mismatch."
            }
            return SyncOutcome.PartialConflict(totalConflicts, message)
        }
        return SyncOutcome.Success(
            syncedCollections = targetCollections.size,
            pulledTasks = snapshot.tasks.size,
            pushedMutations = pushedMutations,
        )
    }

    // Message delivery precedes DataItem publication. Allow a bounded wait for the response.
    private suspend fun WearDataLayerClient.requestSnapshot(
        nodeId: String,
        trigger: SyncTrigger,
    ): WearTasksSnapshotPayload? {
        val requestId = java.util.UUID.randomUUID().toString()
        val request = WearSyncRequestPayload(trigger, System.currentTimeMillis(), requestId = requestId)
        if (sendSyncRequest(nodeId, request) != 1) return null
        repeat(6) { attempt ->
            if (attempt > 0) delay(100L shl (attempt - 1))
            val candidate = readLatestTasksSnapshot(nodeId) ?: return@repeat
            if (candidate.requestId == requestId) return candidate
        }
        return null
    }

    private suspend fun applyRelaySnapshot(snapshot: WearTasksSnapshotPayload): Set<String> {
        if (snapshot.fullDavx5Inventory || snapshot.directories.isNotEmpty()) {
            settingsRepository.saveDirectories(snapshot.directories)
        }
        val grouped = snapshot.tasksForReconciliation(taskRepository).groupBy { it.collectionId.ifBlank { "local" } }
        val withdrawn = if (snapshot.fullDavx5Inventory) {
            taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                .map { it.collectionId }
                .filter { it.startsWith(ContentResolverDmfsTasksBridge.COLLECTION_PREFIX) }
                .toSet() - snapshot.completeCollectionIds - grouped.keys
        } else emptySet()
        val collections = grouped.keys + snapshot.completeCollectionIds + withdrawn
        for (collectionId in collections) {
            taskRepository.applyRemoteSyncResult(
                collectionId = collectionId,
                remoteTasks = grouped[collectionId].orEmpty(),
                deleteMissingSyncedTasks = collectionId in snapshot.completeCollectionIds || collectionId in withdrawn,
            )
        }
        return (collections + snapshot.directories.map { it.url }) - "local"
    }

    private fun validateReportResult(
        requestedCollectionUrl: String,
        fetchResult: CalDavFetchResult,
        serverHttpUrl: HttpUrl,
        targetCollections: List<String>,
    ): String {
        if (!fetchResult.redirected) return requestedCollectionUrl
        val finalHttp = fetchResult.collectionUrl.toHttpUrlOrNull()
        val sameOrigin = finalHttp != null && isSameOrigin(serverHttpUrl, finalHttp)
        if (!fetchResult.permanentRedirect || !sameOrigin || fetchResult.collectionUrl in targetCollections) {
            throw CalDavSecurityException(
                "Refusing CalDAV REPORT redirect from $requestedCollectionUrl to ${fetchResult.collectionUrl}.",
            )
        }
        return fetchResult.collectionUrl
    }

    private fun rebaseCollectionHref(oldUrl: String, newUrl: String, href: String?): String? {
        if (href.isNullOrBlank()) return null
        val oldHttp = oldUrl.toHttpUrlOrNull() ?: return href
        val newHttp = newUrl.toHttpUrlOrNull() ?: return href
        val oldBase = if (oldHttp.encodedPath.endsWith("/")) oldHttp else oldHttp.newBuilder().addPathSegment("").build()
        val hrefHttp = oldBase.resolve(href) ?: href.toHttpUrlOrNull() ?: return href
        if (calDavClient.isWithinCollection(newHttp, hrefHttp)) return hrefHttp.toString()
        if (!calDavClient.isWithinCollection(oldHttp, hrefHttp)) return href
        val oldPrefix = oldHttp.encodedPath.let { if (it.endsWith("/")) it else "$it/" }
        val newPrefix = newHttp.encodedPath.let { if (it.endsWith("/")) it else "$it/" }
        val suffix = hrefHttp.encodedPath.removePrefix(oldPrefix)
        val rebased = newHttp.newBuilder()
            .encodedPath(newPrefix + suffix)
            .encodedQuery(hrefHttp.encodedQuery)
            .build()
        return if (calDavClient.isWithinCollection(newHttp, rebased)) rebased.toString() else href
    }

    private sealed interface PendingMoveReplayResult {
        data class Completed(
            val config: SyncConfig,
            val replayedAny: Boolean,
            val conflictedCount: Int = 0,
        ) : PendingMoveReplayResult
        data class Failed(val outcome: SyncOutcome.Failure) : PendingMoveReplayResult
    }

    private suspend fun replayPendingCollectionMoves(
        config: SyncConfig,
        credentials: CalDavCredentials,
        serverHttpUrl: HttpUrl,
        targetCollections: List<String>,
    ): PendingMoveReplayResult {
        var activeConfig = config
        var activeTargets = targetCollections
        var replayedAny = false
        val verifiedByTarget = LinkedHashMap<String, List<TodoTask>>()
        var latestApplicableMoves: List<PendingCollectionMove> = emptyList()

        // Step A: finish directory cache updates and journal cleanup for already-committed moves
        // BEFORE probing any target collections so cyclic swaps can never be reapplied.
        val initialMoves = settingsRepository.getPendingCollectionMoves()
        val initialApplicable = initialMoves.filter { move ->
            move.oldUrl.isNotBlank() &&
                move.newUrl.isNotBlank() &&
                move.oldUrl != move.newUrl &&
                move.newUrl in activeTargets &&
                move.newUrl.toHttpUrlOrNull()?.let { isSameOrigin(serverHttpUrl, it) } == true
        }
        val alreadyAppliedIds = taskRepository.getAppliedCollectionMoveIds(
            initialApplicable.mapNotNull { it.moveId.takeIf { id -> id.isNotBlank() } },
        ).toMutableSet()
        val alreadyApplied = initialApplicable.filter { it.moveId.isNotBlank() && it.moveId in alreadyAppliedIds }
        if (alreadyApplied.isNotEmpty()) {
            val directoryAppliedIds = taskRepository.getDirectoryAppliedCollectionMoveIds(
                alreadyApplied.map { it.moveId },
            )
            val needingDirRemap = alreadyApplied.filter { it.moveId !in directoryAppliedIds }
            if (needingDirRemap.isNotEmpty()) {
                val moveIdsToMark = needingDirRemap.map { it.moveId }.distinct()
                val appliedMap = needingDirRemap.associate { it.oldUrl to it.newUrl }
                val directories = settingsRepository.observeDirectories().first()
                if (directories.any { it.url in appliedMap }) {
                    val updated = directories
                        .map { dir -> appliedMap[dir.url]?.let { dir.copy(url = it) } ?: dir }
                        .distinctBy { it.url }
                    if (!settingsRepository.saveDirectoriesFor(activeConfig, updated, appliedMoveIds = moveIdsToMark)) {
                        return PendingMoveReplayResult.Failed(
                            SyncOutcome.Failure(
                                reason = "CalDAV configuration changed while updating cached directories.",
                                retryable = true,
                            ),
                        )
                    }
                } else {
                    taskRepository.markCollectionMoveDirectoriesApplied(moveIdsToMark)
                }
            }
            settingsRepository.clearPendingCollectionMoves(alreadyApplied)
            replayedAny = true
        }

        // Step B: probe and atomically migrate remaining unapplied moves.
        while (true) {
            val moves = settingsRepository.getPendingCollectionMoves()
            latestApplicableMoves = moves.filter { move ->
                move.oldUrl.isNotBlank() &&
                    move.newUrl.isNotBlank() &&
                    move.oldUrl != move.newUrl &&
                    move.newUrl in activeTargets &&
                    (move.moveId.isBlank() || move.moveId !in alreadyAppliedIds) &&
                    move.newUrl.toHttpUrlOrNull()?.let { isSameOrigin(serverHttpUrl, it) } == true
            }
            val nextTarget = latestApplicableMoves
                .map { it.newUrl }
                .firstOrNull { it !in verifiedByTarget }
                ?: break

            val fetchResult = try {
                calDavClient.fetchTasks(
                    collectionUrl = nextTarget,
                    credentials = credentials,
                    authorizedOrigin = serverHttpUrl,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (auth: CalDavAuthException) {
                return PendingMoveReplayResult.Failed(
                    failureFromException(auth, "Authentication failed while replaying calendar move.", retryable = false),
                )
            } catch (sec: CalDavSecurityException) {
                return PendingMoveReplayResult.Failed(
                    failureFromException(sec, "Insecure CalDAV request rejected while replaying calendar move.", retryable = false),
                )
            } catch (parse: IcsParseException) {
                return PendingMoveReplayResult.Failed(
                    failureFromException(parse, "Malformed iCalendar response while replaying calendar move.", retryable = false),
                )
            } catch (parse: CalDavParseException) {
                return PendingMoveReplayResult.Failed(
                    failureFromException(parse, "Malformed CalDAV response while replaying calendar move.", retryable = false),
                )
            } catch (ex: CalDavException) {
                return PendingMoveReplayResult.Failed(
                    failureFromException(ex, "Failed replaying calendar move to $nextTarget.", retryable = true),
                )
            } catch (ex: Exception) {
                return PendingMoveReplayResult.Failed(
                    failureFromException(ex, "Failed replaying calendar move to $nextTarget.", retryable = true),
                )
            }
            val effectiveUrl = try {
                validateReportResult(
                    requestedCollectionUrl = nextTarget,
                    fetchResult = fetchResult,
                    serverHttpUrl = serverHttpUrl,
                    targetCollections = activeTargets,
                )
            } catch (sec: CalDavSecurityException) {
                return PendingMoveReplayResult.Failed(
                    failureFromException(sec, "Insecure CalDAV REPORT redirect rejected.", retryable = false),
                )
            }
            if (effectiveUrl != nextTarget) {
                activeConfig = commitCanonicalCollectionRedirectConfig(
                    config = activeConfig,
                    oldUrl = nextTarget,
                    newUrl = effectiveUrl,
                ) ?: return PendingMoveReplayResult.Failed(
                    SyncOutcome.Failure("CalDAV selection changed while resolving redirect.", retryable = true),
                )
                activeTargets = activeTargets.map { if (it == nextTarget) effectiveUrl else it }.distinct()
                verifiedByTarget[effectiveUrl] = fetchResult.tasks
            } else {
                verifiedByTarget[nextTarget] = fetchResult.tasks
            }
        }

        if (latestApplicableMoves.isEmpty()) {
            return PendingMoveReplayResult.Completed(activeConfig, replayedAny = replayedAny)
        }

        val migrations = latestApplicableMoves.map { move ->
            CollectionMigration(
                oldCollectionId = move.oldUrl,
                newCollectionId = move.newUrl,
                rebaseHref = { href -> rebaseCollectionHref(move.oldUrl, move.newUrl, href) },
                verifiedMembers = verifiedByTarget[move.newUrl].orEmpty(),
                moveId = move.moveId.takeIf { it.isNotBlank() },
            )
        }
        val oldCollectionIds = migrations.map { it.oldCollectionId }.toSet()
        val dirtyTaskIdsBefore = taskRepository.getPendingOperations()
            .filter { it.collectionId in oldCollectionIds }
            .map { it.taskId }
            .distinct()
            .filter { taskRepository.getTask(it)?.syncState != SyncState.CONFLICT }
            .toSet()
        taskRepository.migrateCollectionUrls(migrations)
        val replayConflicted = dirtyTaskIdsBefore.count {
            taskRepository.getTask(it)?.syncState == SyncState.CONFLICT
        }

        val moveByOld = latestApplicableMoves.associate { it.oldUrl to it.newUrl }
        val stepBMoveIds = latestApplicableMoves.mapNotNull { it.moveId.takeIf { id -> id.isNotBlank() } }.distinct()
        val directories = settingsRepository.observeDirectories().first()
        if (directories.any { it.url in moveByOld }) {
            val updated = directories
                .map { dir -> moveByOld[dir.url]?.let { dir.copy(url = it) } ?: dir }
                .distinctBy { it.url }
            if (!settingsRepository.saveDirectoriesFor(activeConfig, updated, appliedMoveIds = stepBMoveIds)) {
                return PendingMoveReplayResult.Failed(
                    SyncOutcome.Failure(
                        reason = "CalDAV configuration changed while updating cached directories.",
                        retryable = true,
                    ),
                )
            }
        } else if (stepBMoveIds.isNotEmpty()) {
            taskRepository.markCollectionMoveDirectoriesApplied(stepBMoveIds)
        }
        settingsRepository.clearPendingCollectionMoves(latestApplicableMoves)
        return PendingMoveReplayResult.Completed(activeConfig, replayedAny = true, conflictedCount = replayConflicted)
    }

    private suspend fun resolveAssignableDefaultCollection(targetCollections: List<String>): String? {
        val redirectedCollections = settingsRepository.getRedirectedCollectionUrls()
        val storedDefault = settingsRepository.getDefaultCollectionUrl()
        return when {
            storedDefault != null && storedDefault in redirectedCollections -> null
            storedDefault != null && storedDefault in targetCollections -> storedDefault
            else -> targetCollections.firstOrNull()?.takeUnless { it in redirectedCollections }
        }
    }

    private suspend fun resolveExplicitDefaultCollection(targetCollections: List<String>): String? {
        val redirectedCollections = settingsRepository.getRedirectedCollectionUrls()
        val storedDefault = settingsRepository.getDefaultCollectionUrl()
        return when {
            storedDefault != null && storedDefault in targetCollections -> storedDefault
            storedDefault != null && storedDefault in redirectedCollections -> null
            else -> targetCollections.firstOrNull()
        }
    }

    private suspend fun commitCanonicalCollectionRedirectConfig(
        config: SyncConfig,
        oldUrl: String,
        newUrl: String,
        moveId: String = java.util.UUID.randomUUID().toString(),
    ): SyncConfig? {
        val expectsSelected = oldUrl in config.selectedCollectionUrls
        fun isAuthorized(current: SyncConfig): Boolean {
            val sameAccount = current.mode == config.mode &&
                current.serverUrl == config.serverUrl &&
                current.username == config.username &&
                current.password == config.password
            if (!sameAccount) return false
            return if (expectsSelected) {
                oldUrl in current.selectedCollectionUrls
            } else {
                current.selectedCollectionUrls.isEmpty()
            }
        }
        // Persist selection change AND pending move marker atomically before mutating Room so an
        // interrupted migration replays deterministically from newUrl without needing another redirect.
        return settingsRepository.commitCollectionMove(
            oldUrl = oldUrl,
            newUrl = newUrl,
            canApply = ::isAuthorized,
            transform = { current ->
                if (expectsSelected) {
                    current.copy(
                        selectedCollectionUrls = current.selectedCollectionUrls
                            .map { if (it == oldUrl) newUrl else it }
                            .distinct()
                            .sorted(),
                    )
                } else {
                    current
                }
            },
            moveId = moveId,
        )
    }

    private suspend fun persistCanonicalCollectionRedirect(
        config: SyncConfig,
        oldUrl: String,
        newUrl: String,
        verifiedMembers: List<TodoTask>,
    ): SyncConfig? {
        val moveId = java.util.UUID.randomUUID().toString()
        val updatedConfig = commitCanonicalCollectionRedirectConfig(
            config = config,
            oldUrl = oldUrl,
            newUrl = newUrl,
            moveId = moveId,
        ) ?: return null
        taskRepository.migrateCollectionUrls(
            listOf(
                CollectionMigration(
                    oldCollectionId = oldUrl,
                    newCollectionId = newUrl,
                    rebaseHref = { href -> rebaseCollectionHref(oldUrl, newUrl, href) },
                    verifiedMembers = verifiedMembers,
                    moveId = moveId,
                ),
            ),
        )
        val directories = settingsRepository.observeDirectories().first()
        if (directories.any { it.url == oldUrl }) {
            val updated = directories
                .map { if (it.url == oldUrl) it.copy(url = newUrl) else it }
                .distinctBy { it.url }
            if (!settingsRepository.saveDirectoriesFor(updatedConfig, updated, appliedMoveIds = listOf(moveId))) {
                return null
            }
        } else {
            taskRepository.markCollectionMoveDirectoriesApplied(listOf(moveId))
        }
        settingsRepository.clearPendingCollectionMoves(listOf(PendingCollectionMove(oldUrl, newUrl, moveId)))
        return updatedConfig
    }

    private fun isSameOrigin(expected: HttpUrl, actual: HttpUrl): Boolean =
        expected.scheme.equals(actual.scheme, ignoreCase = true) &&
            expected.host.equals(actual.host, ignoreCase = true) &&
            expected.port == actual.port

    private fun resolveTaskUrlString(
        collectionUrl: String,
        task: TodoTask,
    ): String = collectionUrl.toHttpUrlOrNull()
        ?.let { calDavClient.resolveTaskUrl(it, task).toString() }
        ?: run {
            val remoteHref = task.remoteHref?.trim()?.takeIf { it.isNotEmpty() }
            remoteHref ?: "${collectionUrl.trimEnd('/')}/${URLEncoder.encode(task.uid, StandardCharsets.UTF_8.name())}.ics"
        }

    private fun mergeBlockedFailure(
        current: SyncOutcome.Failure?,
        next: SyncOutcome.Failure,
    ): SyncOutcome.Failure = when {
        current == null -> next
        !current.retryable && next.retryable -> next
        else -> current
    }

    private fun failureFromException(
        ex: Throwable,
        fallback: String,
        retryable: Boolean,
    ): SyncOutcome.Failure = SyncOutcome.Failure(
        reason = ErrorMessageFormatter.fromThrowable(ex, fallback),
        retryable = retryable,
    )

    private suspend fun clearRetainedConfig(): Boolean {
        val dataLayer = wearDataLayerClient ?: return false
        suspend fun clear(action: suspend () -> Boolean): Boolean = try {
            action()
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            Log.w("DefaultSyncCoordinator", "Could not clear retained watch data.", ex)
            false
        }
        val tasksCleared = clear(dataLayer::clearTasksSnapshot)
        val configCleared = clear(dataLayer::clearSyncConfig)
        return tasksCleared && configCleared
    }

    private suspend fun bestEffortRelaySnapshotAndConfig(
        config: SyncConfig,
        fetched: DmfsFetchResult?,
        requestId: String? = null,
        extraUnverifiedReminders: Set<WearTaskRef> = emptySet(),
    ) {
        // Publish provider evidence only. Cached recovery reminders travel as explicit unverified markers.
        val providerTasks = fetched?.providerTasks
        val alarmsReadable = fetched?.alarmsReadable ?: true
        if (!enableOutboundRelay || !config.relayFallbackEnabled) return
        val dataLayer = wearDataLayerClient ?: return
        settingsRepository.withRelayConsent(config) {
            if (config.mode == SyncMode.DAVX5_PROVIDER || config.mode == SyncMode.DAVX5_RELAY) {
                try {
                    dataLayer.pushSyncConfig(config.copy(password = ""))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    Log.w("DefaultSyncCoordinator", "Failed pushing sync config to Wear Data Layer.", ex)
                }
            }
            try {
                // Publish coverage and content from one provider read. Room can contain pending edits and deletes.
                val complete = providerTasks?.keys ?: setOf("local")
                val tasks = providerTasks?.values?.flatten()
                    ?: taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
                        .filter { it.collectionId.ifBlank { "local" } == "local" }
                val directories = if (providerTasks == null) emptyList() else settingsRepository.observeDirectories().first()
                    .filter { it.url in complete }
                // A reopened task can still be missing its alarm in the pre-repair provider read.
                val unverified = mutableSetOf<WearTaskRef>()
                if (fetched != null) {
                    val raw = tasks.associateBy(WearTaskRef::of)
                    for (ref in extraUnverifiedReminders) {
                        if (ref in raw) unverified += ref
                    }
                    for (local in fetched.tasksByCollectionId.values.flatten()) {
                        val ref = WearTaskRef.of(local)
                        if (!ReminderTriggerCalculator.isTaskEligibleForReminders(local) ||
                            local.reminders != raw[ref]?.reminders
                        ) unverified += ref
                    }
                }
                val published = dataLayer.publishTasksSnapshot(
                    WearTasksSnapshotPayload(
                        tasks = tasks,
                        directories = directories,
                        generatedAtEpochMs = System.currentTimeMillis(),
                        completeCollectionIds = complete,
                        requestId = requestId,
                        fullDavx5Inventory = providerTasks != null,
                        alarmsReadable = alarmsReadable,
                        absoluteRemindersUnverified = unverified,
                    ),
                )
                if (!published) {
                    Log.w("DefaultSyncCoordinator", "Failed publishing tasks snapshot to Wear Data Layer.")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                Log.w("DefaultSyncCoordinator", "Failed publishing tasks snapshot to Wear Data Layer.", ex)
            }
        }
    }
}
