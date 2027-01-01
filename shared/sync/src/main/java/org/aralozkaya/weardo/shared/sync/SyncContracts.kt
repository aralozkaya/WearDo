package org.aralozkaya.weardo.shared.sync

import kotlinx.serialization.Serializable

/**
 * Trigger reason for initiating a synchronization pass.
 */
@Serializable
enum class SyncTrigger {
    MANUAL_PULL_TO_REFRESH,
    PERIODIC,
    LOCAL_MUTATION,
    CONFIG_PUSH,
    COMPANION_RELAY,
}

/**
 * Outcome returned by [SyncCoordinator.syncNow].
 */
sealed interface SyncOutcome {
    data class Success(
        val syncedCollections: Int,
        val pulledTasks: Int,
        val pushedMutations: Int,
    ) : SyncOutcome

    data class PartialConflict(
        val conflictCount: Int,
        val message: String,
    ) : SyncOutcome

    data class Failure(
        val reason: String,
        val retryable: Boolean,
    ) : SyncOutcome
}

/**
 * Contract for synchronizing tasks and configuration across local storage, CalDAV/DAVx5,
 * and Wearable Data Layer. Full engine implementation lands in Milestone 2.
 */
interface SyncCoordinator {
    suspend fun syncNow(trigger: SyncTrigger): SyncOutcome
    suspend fun syncRelayRequest(request: WearSyncRequestPayload): SyncOutcome =
        syncNow(SyncTrigger.COMPANION_RELAY)
    suspend fun resolveConflictKeepLocal(taskId: String): SyncOutcome = syncNow(SyncTrigger.LOCAL_MUTATION)
    suspend fun resolveConflictAcceptServer(taskId: String): SyncOutcome = syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
    suspend fun <T> withSyncLock(block: suspend () -> T): T = block()
    fun schedulePeriodicSync(intervalMinutes: Int)
    fun cancelPeriodicSync()
}

/**
 * Optional callback invoked after a sync pass completes outside the coordinator mutex.
 */
fun interface PostSyncHook {
    suspend fun onSyncCompleted(trigger: SyncTrigger, outcome: SyncOutcome)
}

/**
 * Shared Wearable Data Layer capability and message/data paths between `:mobile` and `:wear`.
 */
object WearDataLayerContract {
    const val CAPABILITY_WATCH_INSTALLED = "wear_do_watch_installed"
    const val PATH_WATCH_PING = "/weardo/watch/ping"
    const val PATH_SYNC_CONFIG = "/weardo/sync_config"
    const val PATH_SYNC_REQUEST = "/weardo/sync_request"
    const val PATH_TASKS_SNAPSHOT = "/weardo/tasks_snapshot"
    const val PATH_TASK_MUTATION = "/weardo/task_mutation"
}

/**
 * Shared WorkManager unique work names, tags, and input keys for periodic/immediate sync.
 */
object WearSyncWorkConstants {
    const val WORK_NAME_PERIODIC_SYNC = "weardo_periodic_sync"
    const val WORK_NAME_ONE_TIME_SYNC = "weardo_immediate_sync"
    const val MIN_PERIODIC_INTERVAL_MINUTES = 15L
    const val KEY_SYNC_TRIGGER = "sync_trigger"
    const val TAG_SYNC_WORK = "weardo_sync"
}
