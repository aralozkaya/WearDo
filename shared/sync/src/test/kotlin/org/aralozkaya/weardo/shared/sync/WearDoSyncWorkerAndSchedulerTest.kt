package org.aralozkaya.weardo.shared.sync

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class WearDoSyncWorkerAndSchedulerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val config = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
    }

    @Test
    fun schedulePeriodicSync_clampsIntervalToMinimum15Minutes_andCancelTransitionsToCancelled() {
        val scheduler = WorkManagerSyncScheduler(context)
        scheduler.schedulePeriodicSync(intervalMinutes = 5)

        val workManager = WorkManager.getInstance(context)
        val infos = workManager.getWorkInfosForUniqueWork(WearSyncWorkConstants.WORK_NAME_PERIODIC_SYNC).get()
        assertThat(infos).hasSize(1)
        val info = infos.single()
        assertThat(info.state).isEqualTo(WorkInfo.State.ENQUEUED)
        assertThat(info.periodicityInfo?.repeatIntervalMillis)
            .isEqualTo(TimeUnit.MINUTES.toMillis(15))

        scheduler.cancelPeriodicSync()
        val afterCancel = workManager.getWorkInfosForUniqueWork(WearSyncWorkConstants.WORK_NAME_PERIODIC_SYNC).get()
        assertThat(afterCancel.single().state).isEqualTo(WorkInfo.State.CANCELLED)
    }

    @Test
    fun worker_mapsSyncOutcomesToWorkResults() = runTest {
        assertThat(runWorkerWithOutcome(SyncOutcome.Success(1, 2, 3))).isEqualTo(ListenableWorker.Result.success())
        assertThat(runWorkerWithOutcome(SyncOutcome.PartialConflict(1, "412"))).isEqualTo(ListenableWorker.Result.success())
        assertThat(runWorkerWithOutcome(SyncOutcome.Failure("timeout", retryable = true))).isEqualTo(ListenableWorker.Result.retry())
        assertThat(runWorkerWithOutcome(SyncOutcome.Failure("401", retryable = false))).isEqualTo(ListenableWorker.Result.failure())
    }

    @Test
    fun worker_invokesPostSyncHookProvider_andPreservesResultWhenHookThrows() = runTest {
        val invoked = mutableListOf<Pair<SyncTrigger, SyncOutcome>>()
        val fakeCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome = SyncOutcome.Success(1, 3, 2)
            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }
        val worker = TestListenableWorkerBuilder<WearDoSyncWorker>(context)
            .setWorkerFactory(
                WearDoWorkerFactory(
                    syncCoordinatorProvider = { fakeCoordinator },
                    postSyncHookProvider = {
                        PostSyncHook { trigger, outcome ->
                            invoked += trigger to outcome
                        }
                    },
                ),
            )
            .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to SyncTrigger.PERIODIC.name))
            .build()

        val result = worker.doWork()
        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(invoked).containsExactly(SyncTrigger.PERIODIC to SyncOutcome.Success(1, 3, 2))

        val throwingWorker = TestListenableWorkerBuilder<WearDoSyncWorker>(context)
            .setWorkerFactory(
                WearDoWorkerFactory(
                    syncCoordinatorProvider = { fakeCoordinator },
                    postSyncHookProvider = {
                        PostSyncHook { _, _ -> throw IllegalStateException("Hook failure") }
                    },
                ),
            )
            .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to SyncTrigger.MANUAL_PULL_TO_REFRESH.name))
            .build()
        assertThat(throwingWorker.doWork()).isEqualTo(ListenableWorker.Result.success())
    }

    private suspend fun runWorkerWithOutcome(outcome: SyncOutcome): ListenableWorker.Result {
        val fakeCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome = outcome
            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }
        val worker = TestListenableWorkerBuilder<WearDoSyncWorker>(context)
            .setWorkerFactory(WearDoWorkerFactory { fakeCoordinator })
            .setInputData(workDataOf(WearSyncWorkConstants.KEY_SYNC_TRIGGER to SyncTrigger.MANUAL_PULL_TO_REFRESH.name))
            .build()
        return worker.doWork()
    }
}
