package org.aralozkaya.weardo.e2e.tests

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.aralozkaya.weardo.e2e.harness.FakeCalDavServer
import org.aralozkaya.weardo.e2e.harness.InMemoryE2eStorageRule
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.data.repository.InMemoryCredentialStore
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets

/**
 * F6: Offline-First Local Storage & Settings (T1-F6-01..06, T2-F6-01..06, T3-07).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class F6OfflineStorageAndSettingsTest {

    @get:Rule
    val storageRule = InMemoryE2eStorageRule()

    @get:Rule
    val calDavServer = FakeCalDavServer()

    @Test
    fun t1_f6_01_upsertLocalTaskOfflinePersistsPendingCreateAndEmitsOnFlow() = runTest(storageRule.dispatcher) {
        val task = VTodoFixtureFactory.minimalTask(uid = "offline-1", summary = "Write Tests")
        val saved = storageRule.taskRepository.upsertLocalTask(task)

        assertThat(saved.syncState).isEqualTo(SyncState.PENDING_CREATE)
        val observed = storageRule.taskRepository.observeTasks().first()
        assertThat(observed).hasSize(1)
        assertThat(observed.single().uid).isEqualTo("offline-1")
    }

    @Test
    fun t1_f6_02_toggleCompleteTransitionsStatusCompletedAtAndQueuesOutbox() = runTest(storageRule.dispatcher) {
        val task = VTodoFixtureFactory.minimalTask(uid = "toggle-1")
        storageRule.taskRepository.upsertLocalTask(task)

        val completed = storageRule.taskRepository.toggleComplete(task.id)!!
        assertThat(completed.status).isEqualTo(TaskStatus.COMPLETED)
        assertThat(completed.completedAt).isEqualTo(VTodoFixtureFactory.DEFAULT_NOW)
        assertThat(completed.percentComplete).isEqualTo(100)
        assertThat(storageRule.taskRepository.getPendingOperations()).hasSize(1)

        val reopened = storageRule.taskRepository.toggleComplete(task.id)!!
        assertThat(reopened.status).isEqualTo(TaskStatus.NEEDS_ACTION)
        assertThat(reopened.completedAt).isNull()
        assertThat(reopened.percentComplete).isEqualTo(0)
    }

    @Test
    fun t1_f6_03_observeSubtasksEmitsExactChildrenMatchingParentUid() = runTest(storageRule.dispatcher) {
        val parent = VTodoFixtureFactory.minimalTask(uid = "parent-uid")
        val childA = VTodoFixtureFactory.subtask(uid = "child-a", parentUid = parent.uid)
        val childB = VTodoFixtureFactory.subtask(uid = "child-b", parentUid = parent.uid)
        val unrelated = VTodoFixtureFactory.subtask(uid = "other-child", parentUid = "different-parent")

        storageRule.taskRepository.upsertLocalTask(parent)
        storageRule.taskRepository.upsertLocalTask(childA)
        storageRule.taskRepository.upsertLocalTask(childB)
        storageRule.taskRepository.upsertLocalTask(unrelated)

        val children = storageRule.taskRepository.observeSubtasks(parent.uid).first()
        assertThat(children.map { it.uid }).containsExactly("child-a", "child-b")
    }

    @Test
    fun t1_f6_04_deleteSyncedTaskHidesFromActiveQueriesAndRetainsDeleteTombstone() = runTest(storageRule.dispatcher) {
        val synced = VTodoFixtureFactory.minimalTask(
            uid = "synced-del",
            collectionId = "col-1",
            etag = "\"v1\"",
            syncState = SyncState.SYNCED,
        )
        storageRule.taskRepository.applyRemoteSyncResult("col-1", listOf(synced))
        storageRule.taskRepository.deleteLocalTask(synced.id)

        assertThat(storageRule.taskRepository.observeTasks().first()).isEmpty()
        val pending = storageRule.taskRepository.getPendingOperations()
        assertThat(pending).hasSize(1)
        assertThat(pending.single().operation).isEqualTo(MutationOperation.DELETE)
        assertThat(pending.single().expectedEtag).isEqualTo("\"v1\"")
    }

    @Test
    fun t1_f6_05_syncConfigAndAppSettingsPersistAcrossRecreatedRepository() = runTest(storageRule.dispatcher) {
        storageRule.settingsRepository.updateSyncConfig {
            SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = "https://cloud.example.com/dav/",
                username = "alice",
                password = "app-password",
                selectedCollectionUrls = listOf("https://cloud.example.com/dav/tasks/"),
                periodicIntervalMinutes = 45,
                relayFallbackEnabled = false,
            )
        }
        storageRule.settingsRepository.updateAppSettings {
            AppSettings(
                themeMode = ThemeMode.DARK,
                useDynamicColor = false,
                showCompletedTasks = false,
                sortOrder = TaskSortOrder.PRIORITY,
                defaultPriority = 2,
                defaultReminderMinutes = 30,
                compactWatchCards = true,
                hapticsEnabled = false,
            )
        }

        val recreated = storageRule.recreateSettingsRepositoryAcrossRestart()
        val loadedSync = recreated.observeSyncConfig().first()
        val loadedSettings = recreated.observeAppSettings().first()

        assertThat(loadedSync.mode).isEqualTo(SyncMode.DIRECT_CALDAV)
        assertThat(loadedSync.serverUrl).isEqualTo("https://cloud.example.com/dav/")
        assertThat(loadedSync.username).isEqualTo("alice")
        assertThat(loadedSync.password).isEqualTo("app-password")
        assertThat(loadedSync.selectedCollectionUrls).containsExactly("https://cloud.example.com/dav/tasks/")
        assertThat(loadedSync.periodicIntervalMinutes).isEqualTo(45)
        assertThat(loadedSync.relayFallbackEnabled).isFalse()

        assertThat(loadedSettings.themeMode).isEqualTo(ThemeMode.DARK)
        assertThat(loadedSettings.useDynamicColor).isFalse()
        assertThat(loadedSettings.showCompletedTasks).isFalse()
        assertThat(loadedSettings.sortOrder).isEqualTo(TaskSortOrder.PRIORITY)
        assertThat(loadedSettings.defaultPriority).isEqualTo(2)
        assertThat(loadedSettings.defaultReminderMinutes).isEqualTo(30)
        assertThat(loadedSettings.compactWatchCards).isTrue()
        assertThat(loadedSettings.hapticsEnabled).isFalse()
    }

    @Test
    fun t1_f6_06_credentialsProtectedOutsidePlainPreferencesDataStore() = runTest(storageRule.dispatcher) {
        val secretPassword = "super-secret-caldav-password-987"
        storageRule.settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = "https://cloud.example.com",
                username = "alice",
                password = secretPassword,
            )
        }

        assertThat(storageRule.credentialStore.getCredentials())
            .isEqualTo(
                CalDavCredentials("alice", secretPassword, serverUrl = "https://cloud.example.com"),
            )
        val rawPrefsContent = storageRule.dataStoreFile.readBytes().toString(StandardCharsets.ISO_8859_1)
        assertThat(rawPrefsContent).doesNotContain(secretPassword)

        val standaloneCredStore = InMemoryCredentialStore()
        standaloneCredStore.saveCredentials(CalDavCredentials("bob", "pw-2"))
        assertThat(standaloneCredStore.observeCredentials().first()?.password).isEqualTo("pw-2")
        standaloneCredStore.clearCredentials()
        assertThat(standaloneCredStore.getCredentials()).isNull()
    }

    @Test
    fun t2_f6_01_applyRemoteSyncResultProtectsPendingLocalEditAndMarksConflictCleanly() = runTest(storageRule.dispatcher) {
        val collectionId = "col-1"
        val remoteUpdateTarget = VTodoFixtureFactory.minimalTask(
            uid = "conflict-task",
            collectionId = collectionId,
            summary = "Initial Summary",
            etag = "\"v1\"",
        )
        val remoteDeleteTarget = VTodoFixtureFactory.minimalTask(
            uid = "pending-del-task",
            collectionId = collectionId,
            summary = "To Delete Locally",
            etag = "\"v1-del\"",
        )
        val remoteRemovedTask = VTodoFixtureFactory.minimalTask(
            uid = "removed-on-server",
            collectionId = collectionId,
            summary = "Server Deleted",
            etag = "\"v1-rem\"",
        )
        val remoteConflictTask = VTodoFixtureFactory.minimalTask(
            uid = "existing-conflict",
            collectionId = collectionId,
            summary = "Base Conflict",
            etag = "\"v1-conf\"",
        )

        storageRule.taskRepository.applyRemoteSyncResult(
            collectionId,
            listOf(remoteUpdateTarget, remoteDeleteTarget, remoteRemovedTask, remoteConflictTask),
        )

        // 1. Repeated UPDATEs on a SYNCED task coalesce into a single UPDATE outbox entry
        storageRule.taskRepository.upsertLocalTask(remoteUpdateTarget.copy(summary = "Local Edit 1"))
        storageRule.taskRepository.upsertLocalTask(remoteUpdateTarget.copy(summary = "Local Offline Edit"))

        // 2. Repeated edits on a new PENDING_CREATE task coalesce into a single CREATE outbox entry
        val localCreate = VTodoFixtureFactory.minimalTask(
            uid = "pending-create-task",
            collectionId = collectionId,
            summary = "Created Offline v1",
            etag = null,
        )
        storageRule.taskRepository.upsertLocalTask(localCreate)
        storageRule.taskRepository.upsertLocalTask(localCreate.copy(summary = "Created Offline v2"))

        // 3. PENDING_DELETE and CONFLICT states
        storageRule.taskRepository.deleteLocalTask(remoteDeleteTarget.id)
        storageRule.taskRepository.upsertLocalTask(remoteConflictTask.copy(summary = "Local Conflict Edit"))
        storageRule.taskRepository.markMutationConflict(remoteConflictTask.id, "412 Precondition Failed")

        val pendingBeforeSync = storageRule.taskRepository.getPendingOperations()
        assertThat(pendingBeforeSync).hasSize(4)
        val updateOp = pendingBeforeSync.single { it.taskUid == "conflict-task" }
        assertThat(updateOp.operation).isEqualTo(MutationOperation.UPDATE)
        assertThat(updateOp.payload?.summary).isEqualTo("Local Offline Edit")
        val createOp = pendingBeforeSync.single { it.taskUid == "pending-create-task" }
        assertThat(createOp.operation).isEqualTo(MutationOperation.CREATE)
        assertThat(createOp.payload?.summary).isEqualTo("Created Offline v2")

        // 4. applyRemoteSyncResult with deleteMissingSyncedTasks=true:
        //    - deletes SYNCED task missing from remoteTasks ("removed-on-server")
        //    - protects PENDING_CREATE, PENDING_UPDATE, PENDING_DELETE, CONFLICT from overwrite AND deletion
        storageRule.taskRepository.applyRemoteSyncResult(
            collectionId = collectionId,
            remoteTasks = listOf(
                remoteUpdateTarget.copy(summary = "Remote Server Edit", etag = "\"v2\""),
                localCreate.copy(summary = "Remote Same UID", etag = "\"v9\""),
                remoteDeleteTarget.copy(summary = "Remote Restored", etag = "\"v2-del\""),
                remoteConflictTask.copy(summary = "Remote Conflict Winner", etag = "\"v2-conf\""),
            ),
            deleteMissingSyncedTasks = true,
        )

        assertThat(storageRule.taskRepository.getTask(remoteRemovedTask.id)).isNull()

        val activeTasks = storageRule.taskRepository.observeTasks().first()
        assertThat(activeTasks.map { it.uid }).containsExactly(
            "conflict-task",
            "pending-create-task",
            "existing-conflict",
        )
        val protectedUpdate = storageRule.taskRepository.getTask(remoteUpdateTarget.id)!!
        assertThat(protectedUpdate.summary).isEqualTo("Local Offline Edit")
        assertThat(protectedUpdate.syncState).isEqualTo(SyncState.PENDING_UPDATE)

        val protectedCreate = storageRule.taskRepository.getTask(localCreate.id)!!
        assertThat(protectedCreate.summary).isEqualTo("Created Offline v2")
        assertThat(protectedCreate.syncState).isEqualTo(SyncState.PENDING_CREATE)

        val protectedDelete = storageRule.taskRepository.getTask(remoteDeleteTarget.id)!!
        assertThat(protectedDelete.syncState).isEqualTo(SyncState.PENDING_DELETE)

        val protectedConflict = storageRule.taskRepository.getTask(remoteConflictTask.id)!!
        assertThat(protectedConflict.syncState).isEqualTo(SyncState.CONFLICT)
        assertThat(protectedConflict.summary).isEqualTo("Local Conflict Edit")

        // Also test deleteMissingSyncedTasks=true when protected tasks are absent from remoteTasks
        storageRule.taskRepository.applyRemoteSyncResult(
            collectionId = collectionId,
            remoteTasks = emptyList(),
            deleteMissingSyncedTasks = true,
        )
        assertThat(storageRule.taskRepository.getTask(remoteUpdateTarget.id)).isNotNull()
        assertThat(storageRule.taskRepository.getTask(localCreate.id)).isNotNull()
        assertThat(storageRule.taskRepository.getTask(remoteDeleteTarget.id)).isNotNull()
        assertThat(storageRule.taskRepository.getTask(remoteConflictTask.id)).isNotNull()
    }

    @Test
    fun t2_f6_02_deletingUnsyncedPendingCreateEmitsZeroDeleteTombstones() = runTest(storageRule.dispatcher) {
        val localOnly = VTodoFixtureFactory.minimalTask(uid = "unsynced-1", etag = null)
        storageRule.taskRepository.upsertLocalTask(localOnly)
        storageRule.taskRepository.deleteLocalTask(localOnly.id)

        assertThat(storageRule.taskRepository.getTask(localOnly.id)).isNull()
        assertThat(storageRule.taskRepository.observeTasks().first()).isEmpty()
        assertThat(storageRule.taskRepository.getPendingOperations()).isEmpty()
    }

    @Test
    fun t2_f6_03_emptyRepositoryFlowsEmitEmptyAndNullCleanly() = runTest(storageRule.dispatcher) {
        assertThat(storageRule.taskRepository.observeTasks().first()).isEmpty()
        assertThat(storageRule.taskRepository.observeTask("missing-id").first()).isNull()
        assertThat(storageRule.taskRepository.observeSubtasks("missing-parent").first()).isEmpty()
    }

    @Test
    fun t2_f6_04_bulkImport250TasksWith5RemindersEachSucceedsAtomically() = runTest(storageRule.dispatcher) {
        val bulk = (1..250).map { i ->
            val uid = "bulk-$i"
            VTodoFixtureFactory.minimalTask(uid = uid, collectionId = "bulk-col").copy(
                reminders = (0 until 5).map { r ->
                    TaskReminder(id = "$uid-rem-$r", offsetMinutes = -(r + 1) * 5)
                },
            )
        }

        val count = storageRule.taskRepository.importTasks(bulk, "bulk-col")
        assertThat(count).isEqualTo(250)

        val stored = storageRule.taskRepository.observeTasks().first()
        assertThat(stored).hasSize(250)
        assertThat(stored.sumOf { it.reminders.size }).isEqualTo(1250)
    }

    @Test
    fun t2_f6_05_settingsRepositoryClampsPeriodicIntervalAndDefaultPriority() = runTest(storageRule.dispatcher) {
        for ((input, expected) in listOf(0 to 15, 14 to 15, 15 to 15, 1440 to 1440)) {
            storageRule.settingsRepository.updateSyncConfig { it.copy(periodicIntervalMinutes = input) }
            assertThat(storageRule.settingsRepository.getSyncConfig().periodicIntervalMinutes).isEqualTo(expected)
        }
        for ((input, expected) in listOf(-1 to 0, 0 to 0, 9 to 9, 10 to 9)) {
            storageRule.settingsRepository.updateAppSettings { it.copy(defaultPriority = input) }
            assertThat(storageRule.settingsRepository.getAppSettings().defaultPriority).isEqualTo(expected)
        }
    }

    @Test
    fun t2_f6_06_longSummarySqlCharactersAndSelfParentHandledSafely() = runTest(storageRule.dispatcher) {
        val longSummary = "S".repeat(2000)
        val sqlInjection = "' OR 1=1; DROP TABLE tasks; --"

        val longTask = VTodoFixtureFactory.minimalTask(uid = "long-1", summary = longSummary)
            .copy(parentUid = "long-1")
        val sqlTask = VTodoFixtureFactory.minimalTask(uid = "sql-1", summary = sqlInjection)

        val savedLong = storageRule.taskRepository.upsertLocalTask(longTask)
        val savedSql = storageRule.taskRepository.upsertLocalTask(sqlTask)

        assertThat(savedLong.summary).hasLength(2000)
        assertThat(savedLong.parentUid).isNull()
        assertThat(savedSql.summary).isEqualTo(sqlInjection)
        assertThat(storageRule.taskRepository.observeSubtasks("long-1").first()).isEmpty()
    }

    @Test
    fun t3_07_directoryDiscoveryFilteringSavesDirectoriesAndHandlesEmptyVTodoCollection() = runTest(storageRule.dispatcher) {
        calDavServer.configureStandardNextcloudCollections()
        val tasksOnlyPath = "/dav/calendars/alice/tasks-only/"
        val emptyCapablePath = "/dav/calendars/alice/shared-empty/"
        val eventsOnlyPath = "/dav/calendars/alice/events-only/"

        calDavServer.seedTask(tasksOnlyPath, VTodoFixtureFactory.minimalTask(uid = "dir-task-1"))
        calDavServer.seedRawResource(emptyCapablePath, "evt.ics", VTodoFixtureFactory.rawVEventIcs("evt-only"))
        calDavServer.seedRawResource(eventsOnlyPath, "hol.ics", VTodoFixtureFactory.rawVEventIcs("hol-1"))

        val client = CalDavClient(ioDispatcher = storageRule.dispatcher, allowInsecureHttp = true)
        val creds = CalDavCredentials("alice", "secret")
        val dirs = client.discoverVTodoDirectories(calDavServer.wellKnownUrl(), creds)

        storageRule.settingsRepository.saveDirectories(dirs)
        val persistedDirs = storageRule.settingsRepository.observeDirectories().first()
        assertThat(persistedDirs.any { it.url.endsWith("/events-only/") }).isFalse()
        assertThat(persistedDirs.any { it.url.endsWith("/shared-empty/") }).isTrue()

        for (dir in persistedDirs) {
            val fetch = client.fetchTasks(dir.url, creds)
            storageRule.taskRepository.applyRemoteSyncResult(dir.url, fetch.tasks)
        }

        val allStored = storageRule.taskRepository.observeTasks().first()
        assertThat(allStored.map { it.uid }).containsExactly("dir-task-1")
    }
}
