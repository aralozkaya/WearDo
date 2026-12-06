package org.aralozkaya.weardo.shared.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

interface SyncWorkScheduler {
    fun schedulePeriodicSync(intervalMinutes: Int)
    fun cancelPeriodicSync()
    fun enqueueImmediateSync(trigger: SyncTrigger)
}

class WorkManagerSyncScheduler(
    private val context: Context,
) : SyncWorkScheduler {
    private val appContext = context.applicationContext

    override fun schedulePeriodicSync(intervalMinutes: Int) {
        val safeMinutes = intervalMinutes.toLong()
            .coerceAtLeast(WearSyncWorkConstants.MIN_PERIODIC_INTERVAL_MINUTES)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<WearDoSyncWorker>(safeMinutes, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to SyncTrigger.PERIODIC.name))
            .addTag(WearSyncWorkConstants.TAG_SYNC_WORK)
            .build()

        WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
            WearSyncWorkConstants.WORK_NAME_PERIODIC_SYNC,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    override fun cancelPeriodicSync() {
        WorkManager.getInstance(appContext).cancelUniqueWork(WearSyncWorkConstants.WORK_NAME_PERIODIC_SYNC)
    }

    override fun enqueueImmediateSync(trigger: SyncTrigger) {
        val request = OneTimeWorkRequestBuilder<WearDoSyncWorker>()
            .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to trigger.name))
            .addTag(WearSyncWorkConstants.TAG_SYNC_WORK)
            .build()

        WorkManager.getInstance(appContext).enqueueUniqueWork(
            WearSyncWorkConstants.WORK_NAME_ONE_TIME_SYNC,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }
}

object WearDoSyncRuntime {
    @Volatile
    var coordinatorProvider: ((Context) -> SyncCoordinator)? = null

    @Volatile
    var postSyncHookProvider: ((Context) -> PostSyncHook?)? = null
}

class WearDoWorkerFactory(
    private val syncCoordinatorProvider: () -> SyncCoordinator,
    private val postSyncHookProvider: () -> PostSyncHook?,
) : WorkerFactory() {
    constructor(syncCoordinatorProvider: () -> SyncCoordinator) : this(
        syncCoordinatorProvider = syncCoordinatorProvider,
        postSyncHookProvider = { null },
    )

    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? {
        if (workerClassName == WearDoSyncWorker::class.java.name) {
            return WearDoSyncWorker(
                appContext = appContext,
                params = workerParameters,
                syncCoordinatorProvider = syncCoordinatorProvider,
                postSyncHookProvider = postSyncHookProvider,
            )
        }
        return null
    }
}

class WearDoSyncWorker : CoroutineWorker {
    private val syncCoordinatorProvider: () -> SyncCoordinator
    private val postSyncHookProvider: () -> PostSyncHook?

    constructor(
        appContext: Context,
        params: WorkerParameters,
    ) : super(appContext, params) {
        this.syncCoordinatorProvider = {
            WearDoSyncRuntime.coordinatorProvider?.invoke(appContext)
                ?: error("WearDoSyncRuntime.coordinatorProvider is not initialized.")
        }
        this.postSyncHookProvider = {
            WearDoSyncRuntime.postSyncHookProvider?.invoke(appContext)
        }
    }

    constructor(
        appContext: Context,
        params: WorkerParameters,
        syncCoordinatorProvider: () -> SyncCoordinator,
    ) : this(
        appContext = appContext,
        params = params,
        syncCoordinatorProvider = syncCoordinatorProvider,
        postSyncHookProvider = { null },
    )

    constructor(
        appContext: Context,
        params: WorkerParameters,
        syncCoordinatorProvider: () -> SyncCoordinator,
        postSyncHookProvider: () -> PostSyncHook?,
    ) : super(appContext, params) {
        this.syncCoordinatorProvider = syncCoordinatorProvider
        this.postSyncHookProvider = postSyncHookProvider
    }

    override suspend fun doWork(): Result {
        val triggerRaw = inputData.getString(WearSyncWorkConstants.KEY_SYNC_TRIGGER)
        val trigger = triggerRaw?.let { runCatching { SyncTrigger.valueOf(it) }.getOrNull() }
            ?: SyncTrigger.PERIODIC

        val outcome = syncCoordinatorProvider().syncNow(trigger)
        try {
            postSyncHookProvider()?.onSyncCompleted(trigger, outcome)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Best-effort post-sync hook must not alter worker result.
        }
        return when (outcome) {
            is SyncOutcome.Success,
            is SyncOutcome.PartialConflict -> Result.success()
            is SyncOutcome.Failure -> if (outcome.retryable) Result.retry() else Result.failure()
        }
    }
}
