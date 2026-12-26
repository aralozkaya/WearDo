package org.aralozkaya.weardo.e2e.crossapp.tests

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.crossapp.harness.CrossAppTestHarness
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `T4-07`: Concurrent Offline Phone & Watch Edits -> `HTTP 412` ETag Conflict Convergence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class T4_07ConcurrentOffline412ConflictTest {

    @get:Rule
    val harness = CrossAppTestHarness()

    @Test
    fun t4_07_concurrentOfflineEditsTrigger412AndConvergeAcrossPhoneAndWatch(): Unit = runBlocking {
        harness.server.configureStandardNextcloudCollections()
        val collectionPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = harness.server.url(collectionPath)
        val initial = VTodoFixtureFactory.minimalTask(
            uid = "project-brief",
            collectionId = collectionUrl,
            summary = "Project Brief",
        )
        harness.server.seedTask(collectionPath, initial, etag = "\"seed-0\"")

        val cfg = SyncConfig(
            mode = SyncMode.DIRECT_CALDAV,
            serverUrl = harness.server.wellKnownUrl(),
            username = "alice",
            password = "secret",
            selectedCollectionUrls = listOf(collectionUrl),
        )
        harness.phoneContainer.settingsRepository.updateSyncConfig { cfg }
        harness.watchContainer.settingsRepository.updateSyncConfig { cfg }

        // Both devices sync initial "seed-0"
        assertThat(harness.phoneContainer.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH))
            .isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(harness.watchContainer.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH))
            .isInstanceOf(SyncOutcome.Success::class.java)

        // Both go offline and edit the same task
        val phoneBase = harness.phoneContainer.taskRepository.getTask("project-brief")!!
        val watchBase = harness.watchContainer.taskRepository.getTask("project-brief")!!
        harness.phoneContainer.taskRepository.upsertLocalTask(phoneBase.copy(summary = "Project Brief - Phone Edit"))
        harness.watchContainer.taskRepository.upsertLocalTask(watchBase.copy(summary = "Project Brief - Watch Final"))

        // Phone syncs first -> server rotates ETag
        val phoneSync = harness.phoneContainer.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(phoneSync).isInstanceOf(SyncOutcome.Success::class.java)
        val phoneEtag = harness.phoneContainer.taskRepository.getTask("project-brief")!!.etag
        assertThat(phoneEtag).isNotEqualTo("seed-0")

        // Watch syncs next -> hits HTTP 412 Precondition Failed -> CONFLICT
        val watchConflict = harness.watchContainer.syncCoordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(watchConflict).isInstanceOf(SyncOutcome.PartialConflict::class.java)
        assertThat(harness.watchContainer.taskRepository.getTask("project-brief")?.syncState)
            .isEqualTo(SyncState.CONFLICT)

        // Watch resolves conflict keeping local -> pushes fresh ETag
        val watchResolved = harness.watchContainer.syncCoordinator.resolveConflictKeepLocal("project-brief")
        assertThat(watchResolved).isInstanceOf(SyncOutcome.Success::class.java)
        val watchAfter = harness.watchContainer.taskRepository.getTask("project-brief")!!
        assertThat(watchAfter.syncState).isEqualTo(SyncState.SYNCED)
        assertThat(watchAfter.summary).isEqualTo("Project Brief - Watch Final")
        assertThat(watchAfter.etag).isNotEqualTo(phoneEtag)

        // Phone pulls converged state -> both devices match and have empty outboxes
        val phoneFinalPull = harness.phoneContainer.syncCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(phoneFinalPull).isInstanceOf(SyncOutcome.Success::class.java)

        val phoneTasks = harness.phoneContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        val watchTasks = harness.watchContainer.taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(phoneTasks).hasSize(1)
        assertThat(watchTasks).hasSize(1)
        assertThat(phoneTasks.single().summary).isEqualTo("Project Brief - Watch Final")
        assertThat(phoneTasks.single().etag).isEqualTo(watchAfter.etag)
        assertThat(harness.phoneContainer.taskRepository.getPendingOperations()).isEmpty()
        assertThat(harness.watchContainer.taskRepository.getPendingOperations()).isEmpty()
    }
}
