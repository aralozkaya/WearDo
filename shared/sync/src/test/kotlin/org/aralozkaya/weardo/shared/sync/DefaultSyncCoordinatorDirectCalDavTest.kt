package org.aralozkaya.weardo.shared.sync

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.data.db.MutationOperation
import org.aralozkaya.weardo.shared.data.db.WearDoDatabase
import org.aralozkaya.weardo.shared.data.repository.DataStoreSettingsRepository
import org.aralozkaya.weardo.shared.data.repository.InMemoryCredentialStore
import org.aralozkaya.weardo.shared.data.repository.RoomTaskRepository
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class DefaultSyncCoordinatorDirectCalDavTest {

    @get:Rule
    val serverRule = MockWebServerRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var database: WearDoDatabase
    private lateinit var taskRepository: RoomTaskRepository
    private lateinit var settingsRepository: DataStoreSettingsRepository
    private lateinit var calDavClient: CalDavClient
    private lateinit var coordinator: DefaultSyncCoordinator

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, WearDoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        taskRepository = RoomTaskRepository(database, testDispatcher)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = TestScope(testDispatcher),
            produceFile = { File(tempFolder.newFolder(), "sync_prefs.preferences_pb") },
        )
        settingsRepository = DataStoreSettingsRepository(
            preferencesDataStore = dataStore,
            credentialStore = InMemoryCredentialStore(),
            directoryDao = database.directoryDao(),
            ioDispatcher = testDispatcher,
        )
        calDavClient = CalDavClient(ioDispatcher = testDispatcher, allowInsecureHttp = true)
        coordinator = DefaultSyncCoordinator(
            taskRepository = taskRepository,
            settingsRepository = settingsRepository,
            calDavClient = calDavClient,
            ioDispatcher = testDispatcher,
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun localOnly_returnsZeroCountsAndMakesNoHttpRequests() = runTest(testDispatcher) {
        val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isEqualTo(SyncOutcome.Success(0, 0, 0))
        assertThat(serverRule.server.requestCount).isEqualTo(0)
    }

    @Test
    fun directCalDav_discoversVTodoDirectories_handlesEmptyTodoCollection_andRoundTripsMutations() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val baseUrl = server.url("/dav/").toString()
            val mixedColUrl = server.url("/dav/calendars/alice/mixed/").toString()
            val emptyTodoColUrl = server.url("/dav/calendars/alice/empty-tasks/").toString()

            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = baseUrl,
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = emptyList(),
                )
            }

            // Local task created before first sync
            val localTask = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "local-1",
                    uid = "uid-local-1",
                    collectionId = mixedColUrl,
                    summary = "Buy milk",
                    priority = 2,
                    updatedAt = Instant.parse("2026-12-01T10:00:00Z"),
                ),
            )

            // 1. PROPFIND Depth:0 on /dav/
            server.enqueue(
                MockResponse.Builder().code(207).body(
                    """
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/</D:href>
                        <D:propstat>
                          <D:prop><C:calendar-home-set><D:href>/dav/calendars/alice/</D:href></C:calendar-home-set></D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                ).build(),
            )
            // 2. PROPFIND Depth:1 on /dav/calendars/alice/ -> events-only (excluded), mixed VEVENT+VTODO, empty VTODO
            server.enqueue(
                MockResponse.Builder().code(207).body(
                    """
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/calendars/alice/events/</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                            <D:displayname>Events Only</D:displayname>
                            <C:supported-calendar-component-set><C:comp name="VEVENT"/></C:supported-calendar-component-set>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                      <D:response>
                        <D:href>/dav/calendars/alice/mixed/</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                            <D:displayname>Mixed</D:displayname>
                            <C:supported-calendar-component-set><C:comp name="VEVENT"/><C:comp name="VTODO"/></C:supported-calendar-component-set>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                      <D:response>
                        <D:href>/dav/calendars/alice/empty-tasks/</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                            <D:displayname>Empty Tasks</D:displayname>
                            <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                ).build(),
            )
            // 3. PUT for localTask
            server.enqueue(MockResponse.Builder().code(201).addHeader("ETag", "\"etag-created-1\"").build())
            // 4. REPORT on emptyTodoColUrl (sorted before "Mixed" by displayName) -> empty multistatus
            server.enqueue(
                MockResponse.Builder().code(207).body(
                    """<D:multistatus xmlns:D="DAV:"/>""",
                ).build(),
            )
            // 5. REPORT on mixedColUrl -> returns localTask + remoteTask
            val remoteTaskIcs = IcsCodec.exportTasks(
                listOf(
                    TodoTask(
                        id = "uid-remote-2",
                        uid = "uid-remote-2",
                        collectionId = mixedColUrl,
                        summary = "Server task",
                        status = TaskStatus.IN_PROCESS,
                        percentComplete = 40,
                        updatedAt = Instant.parse("2026-12-01T11:00:00Z"),
                    ),
                ),
            )
            val pushedTaskIcs = IcsCodec.exportTasks(listOf(localTask))
            server.enqueue(
                MockResponse.Builder().code(207).body(
                    """
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/calendars/alice/mixed/uid-local-1.ics</D:href>
                        <D:propstat>
                          <D:prop><D:getetag>"etag-created-1"</D:getetag><C:calendar-data><![CDATA[$pushedTaskIcs]]></C:calendar-data></D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                      <D:response>
                        <D:href>/dav/calendars/alice/mixed/uid-remote-2.ics</D:href>
                        <D:propstat>
                          <D:prop><D:getetag>"etag-remote-2"</D:getetag><C:calendar-data><![CDATA[$remoteTaskIcs]]></C:calendar-data></D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                ).build(),
            )

            val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(outcome).isEqualTo(
                SyncOutcome.Success(syncedCollections = 2, pulledTasks = 2, pushedMutations = 1),
            )

            val storedDirs = settingsRepository.observeDirectories().first()
            assertThat(storedDirs.map { it.url }).containsExactly(mixedColUrl, emptyTodoColUrl)

            val tasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            assertThat(tasks).hasSize(2)
            val syncedLocal = tasks.first { it.uid == "uid-local-1" }
            assertThat(syncedLocal.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(syncedLocal.etag).isEqualTo("\"etag-created-1\"")

            val putReq = (0 until server.requestCount)
                .map { server.takeRequest() }
                .first { it.method == "PUT" }
            assertThat(putReq.headers["If-None-Match"]).isEqualTo("*")
        }

    @Test
    fun directCalDav_http412MarksConflictWithoutOverwritingLocalEdits() = runTest(testDispatcher) {
        val server = serverRule.server
        val colUrl = server.url("/dav/calendars/alice/tasks/").toString()

        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(colUrl),
            )
        }

        // Seed synced task then update locally
        taskRepository.applyRemoteSyncResult(
            collectionId = colUrl,
            remoteTasks = listOf(
                TodoTask(
                    id = "c1",
                    uid = "uid-c1",
                    collectionId = colUrl,
                    summary = "Original",
                    etag = "\"etag-1\"",
                    remoteHref = "${colUrl}uid-c1.ics",
                    syncState = SyncState.SYNCED,
                ),
            ),
        )
        taskRepository.upsertLocalTask(
            taskRepository.getTask("c1")!!.copy(summary = "Local edited version"),
        )

        // PUT -> 412 Precondition Failed
        server.enqueue(MockResponse.Builder().code(412).build())
        // REPORT -> server still has "Server newer version" with etag-2
        val serverVersionIcs = IcsCodec.exportTasks(
            listOf(
                TodoTask(
                    id = "c1",
                    uid = "uid-c1",
                    collectionId = colUrl,
                    summary = "Server newer version",
                    etag = "\"etag-2\"",
                ),
            ),
        )
        server.enqueue(
            MockResponse.Builder().code(207).body(
                """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/calendars/alice/tasks/uid-c1.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"etag-2"</D:getetag><C:calendar-data><![CDATA[$serverVersionIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
                """.trimIndent(),
            ).build(),
        )

        val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
        assertThat((outcome as SyncOutcome.PartialConflict).conflictCount).isEqualTo(1)

        val localAfter = taskRepository.getTask("c1")!!
        assertThat(localAfter.syncState).isEqualTo(SyncState.CONFLICT)
        assertThat(localAfter.summary).isEqualTo("Local edited version")
    }

    @Test
    fun directCalDav_401ReturnsNonRetryableFailure_and503ReturnsRetryableFailure() = runTest(testDispatcher) {
        val server = serverRule.server
        val colUrl = server.url("/dav/calendars/alice/tasks/").toString()

        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "bad",
                selectedCollectionUrls = listOf(colUrl),
            )
        }

        taskRepository.upsertLocalTask(
            TodoTask(
                id = "t-err",
                uid = "uid-err",
                collectionId = colUrl,
                summary = "Retry test",
            ),
        )

        // 1. 401 -> non-retryable
        server.enqueue(MockResponse.Builder().code(401).build())
        val authFailure = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(authFailure).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((authFailure as SyncOutcome.Failure).retryable).isFalse()

        // 2. 503 -> retryable + increments retryCount
        server.enqueue(MockResponse.Builder().code(503).build())
        val transientFailure = coordinator.syncNow(SyncTrigger.PERIODIC)
        assertThat(transientFailure).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((transientFailure as SyncOutcome.Failure).retryable).isTrue()
        assertThat(taskRepository.getPendingOperations().single().retryCount).isEqualTo(1)
    }

    @Test
    fun directCalDav_deleteSyncedTaskSendsIfMatchAndClearsTombstone() = runTest(testDispatcher) {
        val server = serverRule.server
        val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(colUrl),
            )
        }

        taskRepository.applyRemoteSyncResult(
            collectionId = colUrl,
            remoteTasks = listOf(
                TodoTask(
                    id = "del-1",
                    uid = "uid-del-1",
                    collectionId = colUrl,
                    summary = "Delete me",
                    etag = "\"etag-del\"",
                    remoteHref = "${colUrl}uid-del-1.ics",
                ),
            ),
        )
        taskRepository.deleteLocalTask("del-1")

        server.enqueue(MockResponse.Builder().code(204).build())
        server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())

        val outcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(outcome).isEqualTo(SyncOutcome.Success(1, 0, 1))
        assertThat(taskRepository.getTask("del-1")).isNull()
        assertThat(taskRepository.getPendingOperations()).isEmpty()

        val deleteReq = server.takeRequest()
        assertThat(deleteReq.method).isEqualTo("DELETE")
        assertThat(deleteReq.headers["If-Match"]).isEqualTo("\"etag-del\"")
    }

    @Test
    fun directCalDav_migratesOfflineLocalAndImportedTasksWithoutDuplication() = runTest(testDispatcher) {
        val server = serverRule.server
        val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(colUrl),
            )
        }

        val offlineTask = taskRepository.upsertLocalTask(
            TodoTask(
                id = "off-1",
                uid = "uid-off-1",
                collectionId = "local",
                summary = "Offline created",
                reminders = listOf(TaskReminder(id = "rem-off-1", offsetMinutes = -15)),
            ),
        )
        taskRepository.importTasks(
            tasks = listOf(
                TodoTask(
                    id = "uid-imp-1",
                    uid = "uid-imp-1",
                    collectionId = "local",
                    summary = "ICS imported",
                ),
            ),
            collectionId = "local",
        )

        server.enqueue(MockResponse.Builder().code(201).addHeader("ETag", "\"etag-off\"").build())
        server.enqueue(MockResponse.Builder().code(201).addHeader("ETag", "\"etag-imp\"").build())
        val offIcs = IcsCodec.exportTasks(listOf(offlineTask.copy(collectionId = colUrl)))
        val impIcs = IcsCodec.exportTasks(
            listOf(
                TodoTask(
                    id = "uid-imp-1",
                    uid = "uid-imp-1",
                    collectionId = colUrl,
                    summary = "ICS imported",
                ),
            ),
        )
        server.enqueue(
            MockResponse.Builder().code(207).body(
                """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/calendars/alice/tasks/uid-off-1.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"etag-off"</D:getetag><C:calendar-data><![CDATA[$offIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/dav/calendars/alice/tasks/uid-imp-1.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"etag-imp"</D:getetag><C:calendar-data><![CDATA[$impIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
                """.trimIndent(),
            ).build(),
        )

        val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 2, pushedMutations = 2))

        val all = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
        assertThat(all).hasSize(2)
        assertThat(all.all { it.collectionId == colUrl && it.syncState == SyncState.SYNCED }).isTrue()
        assertThat(all.first { it.uid == "uid-off-1" }.reminders).hasSize(1)
    }

    @Test
    fun directCalDav_subsequentSyncSkipsConflictWithoutLoop_andResolveKeepLocalUsesFreshServerEtag() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            taskRepository.applyRemoteSyncResult(
                collectionId = colUrl,
                remoteTasks = listOf(
                    TodoTask(
                        id = "c-loop",
                        uid = "uid-c-loop",
                        collectionId = colUrl,
                        summary = "Initial",
                        etag = "\"etag-1\"",
                        remoteHref = "${colUrl}uid-c-loop.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )
            taskRepository.upsertLocalTask(
                taskRepository.getTask("c-loop")!!.copy(summary = "Local edited version"),
            )

            val serverV2Ics = IcsCodec.exportTasks(
                listOf(
                    TodoTask(
                        id = "c-loop",
                        uid = "uid-c-loop",
                        collectionId = colUrl,
                        summary = "Server version",
                        etag = "\"etag-2\"",
                    ),
                ),
            )
            val reportV2Body = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/calendars/alice/tasks/uid-c-loop.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"etag-2"</D:getetag><C:calendar-data><![CDATA[$serverV2Ics]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()

            // First sync: PUT -> 412, REPORT -> v2
            server.enqueue(MockResponse.Builder().code(412).build())
            server.enqueue(MockResponse.Builder().code(207).body(reportV2Body).build())
            val firstOutcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask("c-loop")?.syncState).isEqualTo(SyncState.CONFLICT)

            // Second sync: must NOT PUT again (only REPORT enqueued) and must return Success (no infinite 412 loop)
            server.enqueue(MockResponse.Builder().code(207).body(reportV2Body).build())
            val secondOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(secondOutcome).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 1, pushedMutations = 0))
            assertThat(taskRepository.getTask("c-loop")?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getTask("c-loop")?.summary).isEqualTo("Local edited version")

            // Drain requests from first two syncs (PUT + REPORT + REPORT)
            repeat(3) { server.takeRequest() }

            // Now resolve conflict by keeping local: fetches latest ETag ("etag-2"), PUTs with If-Match: "etag-2", then REPORTs
            val localWinIcs = IcsCodec.exportTasks(
                listOf(
                    TodoTask(
                        id = "c-loop",
                        uid = "uid-c-loop",
                        collectionId = colUrl,
                        summary = "Local edited version",
                    ),
                ),
            )
            val reportV3Body = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/calendars/alice/tasks/uid-c-loop.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"etag-3"</D:getetag><C:calendar-data><![CDATA[$localWinIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            server.enqueue(MockResponse.Builder().code(207).body(reportV2Body).build())
            server.enqueue(MockResponse.Builder().code(204).addHeader("ETag", "\"etag-3\"").build())
            server.enqueue(MockResponse.Builder().code(207).body(reportV3Body).build())

            val resolvedOutcome = coordinator.resolveConflictKeepLocal("c-loop")
            assertThat(resolvedOutcome).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 1, pushedMutations = 1))

            val resolvedTask = taskRepository.getTask("c-loop")!!
            assertThat(resolvedTask.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(resolvedTask.summary).isEqualTo("Local edited version")
            assertThat(resolvedTask.etag).isEqualTo("\"etag-3\"")
            assertThat(taskRepository.getPendingOperations()).isEmpty()

            val reportReq = server.takeRequest()
            val putReq = server.takeRequest()
            assertThat(reportReq.method).isEqualTo("REPORT")
            assertThat(putReq.method).isEqualTo("PUT")
            assertThat(putReq.headers["If-Match"]).isEqualTo("\"etag-2\"")
        }

    @Test
    fun directCalDav_resolveConflictKeepLocalOnDelete_fetchesLatestEtagSendsDeleteAndRemovesLocalTask() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            taskRepository.applyRemoteSyncResult(
                collectionId = colUrl,
                remoteTasks = listOf(
                    TodoTask(
                        id = "del-c",
                        uid = "uid-del-c",
                        collectionId = colUrl,
                        summary = "Server updated before delete",
                        etag = "\"etag-1\"",
                        remoteHref = "${colUrl}uid-del-c.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )
            taskRepository.deleteLocalTask("del-c")

            val serverV2Ics = IcsCodec.exportTasks(
                listOf(
                    TodoTask(
                        id = "del-c",
                        uid = "uid-del-c",
                        collectionId = colUrl,
                        summary = "Server updated before delete",
                        etag = "\"etag-2\"",
                    ),
                ),
            )
            val reportV2Body = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/calendars/alice/tasks/uid-del-c.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"etag-2"</D:getetag><C:calendar-data><![CDATA[$serverV2Ics]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()

            // Initial sync: DELETE -> 412, REPORT -> v2
            server.enqueue(MockResponse.Builder().code(412).build())
            server.enqueue(MockResponse.Builder().code(207).body(reportV2Body).build())

            val conflictOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(conflictOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask("del-c")?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.DELETE)

            repeat(2) { server.takeRequest() }

            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
            val unversioned = reportV2Body.replace("""<D:getetag>"etag-2"</D:getetag>""", "")
            server.enqueue(MockResponse.Builder().code(207).body(unversioned).build())
            val unsafe = coordinator.resolveConflictKeepLocal("del-c")
            assertThat(unsafe).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat(server.takeRequest().method).isEqualTo("REPORT")
            assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.DELETE)

            // Resolve conflict keeping local deletion: REPORT -> DELETE (204) -> REPORT (empty)
            server.enqueue(MockResponse.Builder().code(207).body(reportV2Body).build())
            server.enqueue(MockResponse.Builder().code(204).build())
            server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())

            val resolvedOutcome = coordinator.resolveConflictKeepLocal("del-c")
            assertThat(resolvedOutcome).isEqualTo(
                SyncOutcome.Success(syncedCollections = 1, pulledTasks = 0, pushedMutations = 1),
            )
            assertThat(taskRepository.getTask("del-c")).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()

            val methods = (0 until 3).map { server.takeRequest() }
            assertThat(methods.map { it.method }).containsExactly("REPORT", "DELETE", "REPORT").inOrder()
            assertThat(methods[1].headers["If-Match"]).isEqualTo("\"etag-2\"")
        }

    @Test
    fun directCalDav_resolveConflictKeepLocalOnDelete_when404OrRepeated412_handlesCleanlyWithoutPut() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            taskRepository.applyRemoteSyncResult(
                collectionId = colUrl,
                remoteTasks = listOf(
                    TodoTask(
                        id = "del-404",
                        uid = "uid-del-404",
                        collectionId = colUrl,
                        summary = "Task",
                        etag = "\"etag-1\"",
                        remoteHref = "${colUrl}uid-del-404.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )
            taskRepository.deleteLocalTask("del-404")

            val serverV2Ics = IcsCodec.exportTasks(
                listOf(
                    TodoTask(
                        id = "del-404",
                        uid = "uid-del-404",
                        collectionId = colUrl,
                        summary = "Task",
                        etag = "\"etag-2\"",
                    ),
                ),
            )
            val reportV2Body = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/calendars/alice/tasks/uid-del-404.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"etag-2"</D:getetag><C:calendar-data><![CDATA[$serverV2Ics]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()

            // Initial 412 conflict
            server.enqueue(MockResponse.Builder().code(412).build())
            server.enqueue(MockResponse.Builder().code(207).body(reportV2Body).build())
            coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            repeat(2) { server.takeRequest() }

            // Repeated 412 during resolveConflictKeepLocal -> keeps CONFLICT & DELETE outbox
            server.enqueue(MockResponse.Builder().code(207).body(reportV2Body).build())
            server.enqueue(MockResponse.Builder().code(412).build())
            val secondConflict = coordinator.resolveConflictKeepLocal("del-404")
            assertThat(secondConflict).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask("del-404")?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.DELETE)
            repeat(2) { server.takeRequest() }

            // Next attempt: server returns 404 on DELETE -> finalizes local deletion cleanly without PUT
            server.enqueue(MockResponse.Builder().code(207).body(reportV2Body).build())
            server.enqueue(MockResponse.Builder().code(404).build())
            server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())

            val resolved = coordinator.resolveConflictKeepLocal("del-404")
            assertThat(resolved).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 0, pushedMutations = 1))
            assertThat(taskRepository.getTask("del-404")).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
            val methods = (0 until 3).map { server.takeRequest().method }
            assertThat(methods).containsExactly("REPORT", "DELETE", "REPORT").inOrder()
        }

    @Test
    fun postSyncHook_invokedOnSyncNowAndResolveConflict_isolatesNonCancellationErrors_andPropagatesCancellation() =
        runTest(testDispatcher) {
            val recorded = mutableListOf<Pair<SyncTrigger, SyncOutcome>>()
            var mode = "record"
            val hookedCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = calDavClient,
                ioDispatcher = testDispatcher,
                postSyncHook = PostSyncHook { trigger, outcome ->
                    when (mode) {
                        "throw_runtime" -> throw IllegalStateException("Hook boom")
                        "throw_cancel" -> throw CancellationException("Cancelled hook")
                        else -> recorded += trigger to outcome
                    }
                },
            )

            // 1. Normal syncNow (LOCAL_ONLY) invokes hook
            val localOutcome = hookedCoordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(localOutcome).isEqualTo(SyncOutcome.Success(0, 0, 0))
            assertThat(recorded).containsExactly(SyncTrigger.PERIODIC to localOutcome)

            // 2. Non-cancellation exception in hook does not alter syncNow outcome
            mode = "throw_runtime"
            val resilientOutcome = hookedCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(resilientOutcome).isEqualTo(SyncOutcome.Success(0, 0, 0))

            // 3. resolveConflictKeepLocal invokes hook with LOCAL_MUTATION
            mode = "record"
            val resolveOutcome = hookedCoordinator.resolveConflictKeepLocal("missing-id")
            assertThat(resolveOutcome).isEqualTo(SyncOutcome.Success(0, 0, 0))
            assertThat(recorded.last()).isEqualTo(SyncTrigger.LOCAL_MUTATION to resolveOutcome)

            // 4. CancellationException propagates
            mode = "throw_cancel"
            var caughtCancel: CancellationException? = null
            try {
                hookedCoordinator.syncNow(SyncTrigger.PERIODIC)
            } catch (ce: CancellationException) {
                caughtCancel = ce
            }
            assertThat(caughtCancel).isNotNull()
        }

    @Test
    fun directCalDav_resolveConflictAcceptServer_preservesConflictOnFailure_andReplacesOnSuccess() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            taskRepository.applyRemoteSyncResult(
                collectionId = colUrl,
                remoteTasks = listOf(
                    TodoTask(
                        id = "acc-1",
                        uid = "uid-acc-1",
                        collectionId = colUrl,
                        summary = "Initial",
                        etag = "\"etag-1\"",
                        remoteHref = "${colUrl}uid-acc-1.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )
            taskRepository.upsertLocalTask(
                taskRepository.getTask("acc-1")!!.copy(summary = "Conflicted Local"),
            )
            taskRepository.markMutationConflict("acc-1", "412")

            // 1. Server returns 503 during acceptServer -> Failure returned, CONFLICT & outbox preserved!
            server.enqueue(MockResponse.Builder().code(503).build())
            val failOutcome = coordinator.resolveConflictAcceptServer("acc-1")
            assertThat(failOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat(taskRepository.getTask("acc-1")?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getTask("acc-1")?.summary).isEqualTo("Conflicted Local")
            assertThat(taskRepository.getPendingOperations().map { it.taskId }).containsExactly("acc-1")

            // 2. Server returns 207 -> outbox cleared and server summary/etag applied
            val serverWinnerIcs = IcsCodec.exportTasks(
                listOf(
                    TodoTask(
                        id = "acc-1",
                        uid = "uid-acc-1",
                        collectionId = colUrl,
                        summary = "Server Winner",
                        etag = "\"etag-9\"",
                    ),
                ),
            )
            server.enqueue(
                MockResponse.Builder().code(207).body(
                    """
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/calendars/alice/tasks/uid-acc-1.ics</D:href>
                        <D:propstat>
                          <D:prop><D:getetag>"etag-9"</D:getetag><C:calendar-data><![CDATA[$serverWinnerIcs]]></C:calendar-data></D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                ).build(),
            )
            val okOutcome = coordinator.resolveConflictAcceptServer("acc-1")
            assertThat(okOutcome).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 1, pushedMutations = 0))
            val finalTask = taskRepository.getTask("acc-1")!!
            assertThat(finalTask.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(finalTask.summary).isEqualTo("Server Winner")
            assertThat(finalTask.etag).isEqualTo("\"etag-9\"")
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun directCalDav_malformedServerIcs_returnsNonRetryableFailureWithoutCrashing() = runTest(testDispatcher) {
        val server = serverRule.server
        val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(colUrl),
            )
        }
        server.enqueue(
            MockResponse.Builder().code(207).body(
                """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/calendars/alice/tasks/corrupt.ics</D:href>
                    <D:propstat>
                      <D:prop>
                        <D:getetag>"etag-bad"</D:getetag>
                        <C:calendar-data>CORRUPT</C:calendar-data>
                      </D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
                """.trimIndent(),
            ).build(),
        )

        val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((outcome as SyncOutcome.Failure).retryable).isFalse()
    }

    @Test
    fun resolveConflictAcceptServer_malformedServerIcs_preservesConflictAndReturnsNonRetryableFailure() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }
            taskRepository.applyRemoteSyncResult(
                collectionId = colUrl,
                remoteTasks = listOf(
                    TodoTask(
                        id = "acc-bad-1",
                        uid = "uid-acc-bad-1",
                        collectionId = colUrl,
                        summary = "Initial",
                        etag = "\"etag-1\"",
                        remoteHref = "${colUrl}uid-acc-bad-1.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )
            taskRepository.upsertLocalTask(
                taskRepository.getTask("acc-bad-1")!!.copy(summary = "Local Conflicted"),
            )
            taskRepository.markMutationConflict("acc-bad-1", "412")

            server.enqueue(
                MockResponse.Builder().code(207).body(
                    """
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/calendars/alice/tasks/uid-acc-bad-1.ics</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:getetag>"etag-bad"</D:getetag>
                            <C:calendar-data>CORRUPT</C:calendar-data>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                ).build(),
            )

            val outcome = coordinator.resolveConflictAcceptServer("acc-bad-1")
            assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((outcome as SyncOutcome.Failure).retryable).isFalse()
            assertThat(taskRepository.getTask("acc-bad-1")?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getTask("acc-bad-1")?.summary).isEqualTo("Local Conflicted")
            assertThat(taskRepository.getPendingOperations().map { it.taskId }).containsExactly("acc-bad-1")
        }

    @Test
    fun directCalDav_concurrentLocalEditAndDeleteDuringInFlightPut_preservesNewerMutations() = runBlocking {
        val server = serverRule.server
        val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(colUrl),
            )
        }

        // Scenario 1: Concurrent local Edit v2 arrives while Edit v1 PUT is in-flight
        val v1Task = taskRepository.upsertLocalTask(
            TodoTask(
                id = "inflight-edit-1",
                uid = "uid-inflight-edit-1",
                collectionId = colUrl,
                summary = "Edit v1",
                updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
            ),
        )
        val put1Arrived = CountDownLatch(1)
        val allowPut1Response = CountDownLatch(1)
        val putRequests = CopyOnWriteArrayList<Pair<String?, String>>()
        val deleteRequests = CopyOnWriteArrayList<String?>()
        val putCount = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.method) {
                    "PUT" -> {
                        val idx = putCount.incrementAndGet()
                        putRequests += request.headers["If-Match"] to (request.body?.utf8() ?: "")
                        if (idx == 1) {
                            put1Arrived.countDown()
                            allowPut1Response.await(5, TimeUnit.SECONDS)
                            MockResponse.Builder().code(201).addHeader("ETag", "\"etag-v1\"").build()
                        } else if (idx == 2) {
                            MockResponse.Builder().code(204).addHeader("ETag", "\"etag-v2\"").build()
                        } else {
                            MockResponse.Builder().code(204).addHeader("ETag", "\"etag-v3\"").build()
                        }
                    }
                    "REPORT" -> {
                        val bodyIcs = IcsCodec.exportTasks(
                            listOf(
                                v1Task.copy(
                                    summary = if (putCount.get() >= 2) "Edit v2" else "Edit v1",
                                    etag = if (putCount.get() >= 2) "\"etag-v2\"" else "\"etag-v1\"",
                                ),
                            ),
                        )
                        MockResponse.Builder().code(207).body(
                            """
                            <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                              <D:response>
                                <D:href>/dav/calendars/alice/tasks/uid-inflight-edit-1.ics</D:href>
                                <D:propstat>
                                  <D:prop><D:getetag>${if (putCount.get() >= 2) "\"etag-v2\"" else "\"etag-v1\""}</D:getetag><C:calendar-data><![CDATA[$bodyIcs]]></C:calendar-data></D:prop>
                                  <D:status>HTTP/1.1 200 OK</D:status>
                                </D:propstat>
                              </D:response>
                            </D:multistatus>
                            """.trimIndent(),
                        ).build()
                    }
                    "DELETE" -> {
                        deleteRequests += request.headers["If-Match"]
                        MockResponse.Builder().code(204).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }

        val sync1Deferred = async(Dispatchers.Default) {
            coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        }
        assertThat(put1Arrived.await(5, TimeUnit.SECONDS)).isTrue()

        // While PUT (Edit v1) is blocked on server, apply Edit v2 locally
        taskRepository.upsertLocalTask(
            taskRepository.getTask("inflight-edit-1")!!.copy(
                summary = "Edit v2",
                updatedAt = Instant.parse("2026-12-03T10:01:00Z"),
            ),
        )
        allowPut1Response.countDown()

        val outcome1 = withTimeout(5_000) { sync1Deferred.await() }
        assertThat(outcome1).isInstanceOf(SyncOutcome.Success::class.java)

        val afterSync1 = taskRepository.getTask("inflight-edit-1")!!
        assertThat(afterSync1.summary).isEqualTo("Edit v2")
        assertThat(afterSync1.syncState).isEqualTo(SyncState.PENDING_UPDATE)
        assertThat(afterSync1.etag).isEqualTo("\"etag-v1\"")

        // Second sync pushes Edit v2 with If-Match: "etag-v1"
        val outcome2 = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome2).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(putRequests).hasSize(2)
        assertThat(putRequests[1].first).isEqualTo("\"etag-v1\"")
        assertThat(putRequests[1].second).contains("Edit v2")
        assertThat(taskRepository.getTask("inflight-edit-1")?.syncState).isEqualTo(SyncState.SYNCED)

        // Scenario 2: Concurrent local delete arrives while Edit v3 PUT is in-flight
        taskRepository.upsertLocalTask(
            taskRepository.getTask("inflight-edit-1")!!.copy(
                summary = "Edit v3",
                updatedAt = Instant.parse("2026-12-03T10:02:00Z"),
            ),
        )
        val put3Arrived = CountDownLatch(1)
        val allowPut3Response = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.method) {
                    "PUT" -> {
                        put3Arrived.countDown()
                        allowPut3Response.await(5, TimeUnit.SECONDS)
                        MockResponse.Builder().code(204).addHeader("ETag", "\"etag-v3\"").build()
                    }
                    "REPORT" -> {
                        val v3Ics = IcsCodec.exportTasks(
                            listOf(v1Task.copy(summary = "Edit v3", etag = "\"etag-v3\"")),
                        )
                        val body = if (deleteRequests.isNotEmpty()) {
                            """<D:multistatus xmlns:D="DAV:"/>"""
                        } else {
                            """
                            <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                              <D:response>
                                <D:href>/dav/calendars/alice/tasks/uid-inflight-edit-1.ics</D:href>
                                <D:propstat>
                                  <D:prop><D:getetag>"etag-v3"</D:getetag><C:calendar-data><![CDATA[$v3Ics]]></C:calendar-data></D:prop>
                                  <D:status>HTTP/1.1 200 OK</D:status>
                                </D:propstat>
                              </D:response>
                            </D:multistatus>
                            """.trimIndent()
                        }
                        MockResponse.Builder().code(207).body(body).build()
                    }
                    "DELETE" -> {
                        deleteRequests += request.headers["If-Match"]
                        MockResponse.Builder().code(204).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }

        val sync3Deferred = async(Dispatchers.Default) {
            coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        }
        assertThat(put3Arrived.await(5, TimeUnit.SECONDS)).isTrue()
        taskRepository.deleteLocalTask("inflight-edit-1")
        allowPut3Response.countDown()

        withTimeout(5_000) { sync3Deferred.await() }
        val tombstoned = taskRepository.getTask("inflight-edit-1")!!
        assertThat(tombstoned.syncState).isEqualTo(SyncState.PENDING_DELETE)
        assertThat(tombstoned.etag).isEqualTo("\"etag-v3\"")

        val deleteSyncOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(deleteSyncOutcome).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 0, pushedMutations = 1))
        assertThat(deleteRequests).containsExactly("\"etag-v3\"")
        assertThat(taskRepository.getTask("inflight-edit-1")).isNull()
        assertThat(taskRepository.getPendingOperations()).isEmpty()
    }

    @Test
    fun resolveConflictKeepLocal_deleteConflict_concurrentImportDuringInFlightDelete_preservesReimportedTask() =
        runBlocking {
            val server = serverRule.server
            val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            taskRepository.applyRemoteSyncResult(
                collectionId = colUrl,
                remoteTasks = listOf(
                    TodoTask(
                        id = "del-cas-1",
                        uid = "uid-del-cas-1",
                        collectionId = colUrl,
                        summary = "Original remote",
                        etag = "\"etag-1\"",
                        remoteHref = "${colUrl}uid-del-cas-1.ics",
                        syncState = SyncState.SYNCED,
                    ),
                ),
            )
            taskRepository.deleteLocalTask("del-cas-1")

            val serverV2Ics = IcsCodec.exportTasks(
                listOf(
                    TodoTask(
                        id = "del-cas-1",
                        uid = "uid-del-cas-1",
                        collectionId = colUrl,
                        summary = "Server v2",
                        etag = "\"etag-2\"",
                    ),
                ),
            )
            val reportV2Body = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/calendars/alice/tasks/uid-del-cas-1.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"etag-2"</D:getetag><C:calendar-data><![CDATA[$serverV2Ics]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()

            // Initial sync triggers 412 conflict on DELETE
            server.enqueue(MockResponse.Builder().code(412).build())
            server.enqueue(MockResponse.Builder().code(207).body(reportV2Body).build())
            val conflictOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(conflictOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(taskRepository.getTask("del-cas-1")?.syncState).isEqualTo(SyncState.CONFLICT)

            val deleteArrived = CountDownLatch(1)
            val allowDeleteResponse = CountDownLatch(1)
            val putIfNoneMatchHeaders = CopyOnWriteArrayList<String?>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return when (request.method) {
                        "REPORT" -> MockResponse.Builder().code(207).body(reportV2Body).build()
                        "DELETE" -> {
                            deleteArrived.countDown()
                            allowDeleteResponse.await(5, TimeUnit.SECONDS)
                            MockResponse.Builder().code(204).build()
                        }
                        "PUT" -> {
                            putIfNoneMatchHeaders += request.headers["If-None-Match"]
                            // Return 503 so follow-up sync inside resolveConflictKeepLocal leaves task in PENDING_CREATE
                            MockResponse.Builder().code(503).build()
                        }
                        else -> MockResponse.Builder().code(404).build()
                    }
                }
            }

            val resolveDeferred = async(Dispatchers.Default) {
                coordinator.resolveConflictKeepLocal("del-cas-1")
            }
            assertThat(deleteArrived.await(5, TimeUnit.SECONDS)).isTrue()

            // While DELETE is in-flight, user re-imports the same UID into the collection
            taskRepository.importTasks(
                tasks = listOf(
                    TodoTask(
                        id = "uid-del-cas-1",
                        uid = "uid-del-cas-1",
                        collectionId = colUrl,
                        summary = "Reimported during delete",
                        updatedAt = Instant.parse("2026-12-03T11:00:00Z"),
                    ),
                ),
                collectionId = colUrl,
            )
            allowDeleteResponse.countDown()

            val resolveOutcome = withTimeout(5_000) { resolveDeferred.await() }
            assertThat(resolveOutcome).isInstanceOf(SyncOutcome.Failure::class.java)

            val preserved = taskRepository.getTask("del-cas-1")
            assertThat(preserved).isNotNull()
            assertThat(preserved!!.summary).isEqualTo("Reimported during delete")
            assertThat(preserved.syncState).isEqualTo(SyncState.PENDING_CREATE)
            assertThat(preserved.etag).isNull()
            assertThat(preserved.remoteHref).isNull()
            assertThat(putIfNoneMatchHeaders).containsExactly("*")
            val pending = taskRepository.getPendingOperations().single()
            assertThat(pending.operation).isEqualTo(MutationOperation.CREATE)
            assertThat(pending.expectedEtag).isNull()
        }

    @Test
    fun failedPutAfterLocalCancellationKeepsAccountBoundCleanup() = runBlocking {
        val server = serverRule.server
        val collection = server.url("/tasks/").toString()
        settingsRepository.updateSyncConfig {
            it.copy(mode = SyncMode.DIRECT_CALDAV, serverUrl = server.url("/").toString(), username = "alice",
                password = "secret", selectedCollectionUrls = listOf(collection))
        }
        taskRepository.upsertLocalTask(TodoTask("lost", "lost", "local", "Transient"))
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrived.countDown()
                release.await(5, TimeUnit.SECONDS)
                return MockResponse.Builder().code(500).build()
            }
        }
        val sync = async(Dispatchers.Default) { coordinator.syncNow(SyncTrigger.LOCAL_MUTATION) }
        assertThat(arrived.await(5, TimeUnit.SECONDS)).isTrue()
        taskRepository.deleteLocalTask("lost")
        release.countDown()
        assertThat(sync.await()).isInstanceOf(SyncOutcome.Failure::class.java)
        val cleanup = taskRepository.getPendingOperations().single()
        assertThat(cleanup.operation).isEqualTo(MutationOperation.DELETE)
        assertThat(cleanup.collectionId).isEqualTo(collection)
        assertThat(cleanup.remoteHref).isEqualTo(collection + "lost.ics")
        assertThat(cleanup.expectedEtag).isNull()
        assertThat(taskRepository.getTask("lost")?.syncState).isEqualTo(SyncState.PENDING_DELETE)
        val switch = runCatching { settingsRepository.updateSyncConfig { it.copy(username = "replacement") } }
        assertThat(switch.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun directCalDav_pendingCreate_deletedLocallyDuringInFlightPut_issuesDeleteAndDoesNotResurrectOnReport() =
        runBlocking {
            val server = serverRule.server
            val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            val created = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "u-create",
                    uid = "u-create",
                    collectionId = colUrl,
                    summary = "Transient task",
                    updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
                ),
            )

            val putArrived = CountDownLatch(1)
            val allowPutResponse = CountDownLatch(1)
            val deleteHeaders = CopyOnWriteArrayList<String?>()
            val deletedOnServer = AtomicInteger(0)

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return when (request.method) {
                        "PUT" -> {
                            putArrived.countDown()
                            allowPutResponse.await(5, TimeUnit.SECONDS)
                            MockResponse.Builder().code(201).addHeader("ETag", "\"etag-c1\"").build()
                        }
                        "DELETE" -> {
                            deleteHeaders += request.headers["If-Match"]
                            deletedOnServer.incrementAndGet()
                            MockResponse.Builder().code(204).build()
                        }
                        "REPORT" -> {
                            val body = if (deletedOnServer.get() > 0) {
                                """<D:multistatus xmlns:D="DAV:"/>"""
                            } else {
                                val ics = IcsCodec.exportTasks(listOf(created))
                                """
                                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                                  <D:response>
                                    <D:href>/dav/calendars/alice/tasks/u-create.ics</D:href>
                                    <D:propstat>
                                      <D:prop><D:getetag>"etag-c1"</D:getetag><C:calendar-data><![CDATA[$ics]]></C:calendar-data></D:prop>
                                      <D:status>HTTP/1.1 200 OK</D:status>
                                    </D:propstat>
                                  </D:response>
                                </D:multistatus>
                                """.trimIndent()
                            }
                            MockResponse.Builder().code(207).body(body).build()
                        }
                        else -> MockResponse.Builder().code(404).build()
                    }
                }
            }

            val syncDeferred = async(Dispatchers.Default) {
                coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            }
            assertThat(putArrived.await(5, TimeUnit.SECONDS)).isTrue()

            // Delete PENDING_CREATE locally while PUT is in-flight
            taskRepository.deleteLocalTask("u-create")
            assertThat(taskRepository.getTask("u-create")?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            val owner = settingsRepository.getSyncConfig()
            val switch = runCatching { settingsRepository.updateSyncConfig { it.copy(username = "replacement") } }
            allowPutResponse.countDown()
            assertThat(switch.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
            assertThat(settingsRepository.getSyncConfig().username).isEqualTo(owner.username)

            val outcome = withTimeout(5_000) { syncDeferred.await() }
            assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(deleteHeaders).containsExactly("\"etag-c1\"")
            assertThat(taskRepository.getTask("u-create")).isNull()
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().map { it.uid })
                .doesNotContain("u-create")
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun directCalDav_uidWithHash_encodesRemoteHrefSoDeleteAfterFailedReportUsesEncodedPath() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colUrl = server.url("/dav/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            taskRepository.upsertLocalTask(
                TodoTask(
                    id = "hash-id",
                    uid = "task#frag",
                    collectionId = colUrl,
                    summary = "Hash UID task",
                    updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
                ),
            )

            // Sync #1: PUT succeeds (201), REPORT fails with 500 so remoteHref comes solely from push path
            server.enqueue(MockResponse.Builder().code(201).addHeader("ETag", "\"etag-hash-1\"").build())
            server.enqueue(MockResponse.Builder().code(500).build())

            val firstSync = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(firstSync).isInstanceOf(SyncOutcome.Failure::class.java)

            val afterFirstPush = taskRepository.getTask("hash-id")!!
            assertThat(afterFirstPush.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(afterFirstPush.remoteHref).endsWith("/dav/tasks/task%23frag.ics")

            // Delete locally and sync #2 -> DELETE must target /dav/tasks/task%23frag.ics (NOT /dav/tasks/task)
            taskRepository.deleteLocalTask("hash-id")
            server.enqueue(MockResponse.Builder().code(204).build())
            server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())

            val secondSync = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(secondSync).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 0, pushedMutations = 1))
            assertThat(taskRepository.getTask("hash-id")).isNull()

            val putReq = server.takeRequest()
            val failedReportReq = server.takeRequest()
            val deleteReq = server.takeRequest()
            assertThat(putReq.method).isEqualTo("PUT")
            assertThat(putReq.target).isEqualTo("/dav/tasks/task%23frag.ics")
            assertThat(failedReportReq.method).isEqualTo("REPORT")
            assertThat(deleteReq.method).isEqualTo("DELETE")
            assertThat(deleteReq.target).isEqualTo("/dav/tasks/task%23frag.ics")
            assertThat(deleteReq.headers["If-Match"]).isEqualTo("\"etag-hash-1\"")
        }

    @Test
    fun inFlightReportCannotCommitAfterAccountReplacement() = runTest(testDispatcher) {
        val server = serverRule.server
        val collection = server.url("/dav/tasks/").toString()
        settingsRepository.updateSyncConfig {
            it.copy(mode = SyncMode.DIRECT_CALDAV, serverUrl = server.url("/dav/").toString(),
                username = "alice", password = "secret", selectedCollectionUrls = listOf(collection))
        }
        val task = TodoTask("alice", "alice", collection, "Private")
        taskRepository.applyRemoteSyncResult(collection, listOf(task))
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val body = IcsCodec.exportTasks(listOf(task))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                started.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
                return MockResponse.Builder().code(207).body("""
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response><D:href>/dav/tasks/alice.ics</D:href><D:propstat>
                        <D:prop><D:getetag>"a"</D:getetag><C:calendar-data><![CDATA[$body]]></C:calendar-data></D:prop>
                        <D:status>HTTP/1.1 200 OK</D:status>
                      </D:propstat></D:response>
                    </D:multistatus>
                """.trimIndent()).build()
            }
        }
        val sync = async(Dispatchers.Default) { coordinator.syncNow(SyncTrigger.PERIODIC) }
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
            settingsRepository.updateSyncConfig { it.copy(username = "bob") }
            assertThat(taskRepository.getTask(task.id)).isNull()
        } finally {
            resume.countDown()
        }
        assertThat(sync.await()).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
    }

    @Test
    fun pendingEditCannotBeAcceptedAsConflictOrSentUnderAnotherAccount() = runTest(testDispatcher) {
        val server = serverRule.server
        val collection = server.url("/dav/alice/tasks/").toString()
        settingsRepository.updateSyncConfig {
            it.copy(mode = SyncMode.DIRECT_CALDAV, serverUrl = server.url("/dav/").toString(),
                username = "alice", password = "secret", selectedCollectionUrls = listOf(collection))
        }
        taskRepository.upsertLocalTask(TodoTask("local-edit", "uid", collection, "Keep me"))
        val stale = coordinator.resolveConflictAcceptServer("local-edit")
        assertThat(stale).isInstanceOf(SyncOutcome.Failure::class.java)
        val switch = runCatching {
            settingsRepository.updateSyncConfig {
                it.copy(username = "bob", selectedCollectionUrls = listOf(server.url("/dav/bob/").toString()))
            }
        }
        assertThat(switch.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
        assertThat(settingsRepository.getSyncConfig().username).isEqualTo("alice")
        assertThat(taskRepository.getPendingOperations().single().taskId).isEqualTo("local-edit")
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test
    fun directCalDav_deferredDeleteWithoutOriginalValidator_keepsConflictWithoutSendingDelete() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val collection = server.url("/dav/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(collection),
                )
            }
            taskRepository.ensurePendingDeleteTombstone(
                TodoTask(id = "deferred", uid = "deferred", collectionId = collection, summary = "Deleted during PUT"),
            )
            server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())
            server.enqueue(MockResponse.Builder().code(500).build())

            val outcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(server.requestCount).isEqualTo(1)
            assertThat(server.takeRequest().method).isEqualTo("REPORT")
            assertThat(taskRepository.getTask("deferred")?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
        }

    @Test
    fun directCalDav_pendingCreateDeletedDuringPut_cleanupDelete500OnSync1_retriesAndDeletesOnSync2() =
        runBlocking {
            val server = serverRule.server
            val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            taskRepository.upsertLocalTask(
                TodoTask(
                    id = "u-ghost",
                    uid = "u-ghost",
                    collectionId = colUrl,
                    summary = "Transient ghost",
                    updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
                ),
            )

            val putArrived = CountDownLatch(1)
            val allowPutResponse = CountDownLatch(1)
            val deleteAttempt = AtomicInteger(0)
            val deleteIfMatches = CopyOnWriteArrayList<String?>()

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return when (request.method) {
                        "PUT" -> {
                            putArrived.countDown()
                            allowPutResponse.await(5, TimeUnit.SECONDS)
                            MockResponse.Builder().code(201).addHeader("ETag", "\"etag-ghost-1\"").build()
                        }
                        "DELETE" -> {
                            deleteIfMatches += request.headers["If-Match"]
                            if (deleteAttempt.incrementAndGet() == 1) {
                                MockResponse.Builder().code(500).build()
                            } else {
                                MockResponse.Builder().code(204).build()
                            }
                        }
                        "REPORT" -> MockResponse.Builder().code(207)
                            .body("""<D:multistatus xmlns:D="DAV:"/>""").build()
                        else -> MockResponse.Builder().code(404).build()
                    }
                }
            }

            val sync1 = async(Dispatchers.Default) {
                coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            }
            assertThat(putArrived.await(5, TimeUnit.SECONDS)).isTrue()

            taskRepository.deleteLocalTask("u-ghost")
            assertThat(taskRepository.getTask("u-ghost")?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            allowPutResponse.countDown()

            val firstOutcome = withTimeout(5_000) { sync1.await() }
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((firstOutcome as SyncOutcome.Failure).retryable).isTrue()
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().map { it.uid })
                .doesNotContain("u-ghost")
            val pendingAfterSync1 = taskRepository.getPendingOperations().single()
            assertThat(pendingAfterSync1.operation).isEqualTo(MutationOperation.DELETE)
            assertThat(pendingAfterSync1.expectedEtag).isEqualTo("\"etag-ghost-1\"")

            val secondOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(secondOutcome).isEqualTo(
                SyncOutcome.Success(syncedCollections = 1, pulledTasks = 0, pushedMutations = 1),
            )
            assertThat(deleteIfMatches).containsExactly("\"etag-ghost-1\"", "\"etag-ghost-1\"")
            assertThat(taskRepository.getTask("u-ghost")).isNull()
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().map { it.uid })
                .doesNotContain("u-ghost")
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun directCalDav_pendingCreateDeletedDuringPut_cleanupDelete412_doesNotResurrectOnSameSyncReport() =
        runBlocking {
            val server = serverRule.server
            val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            val created = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "u-ghost-412",
                    uid = "u-ghost-412",
                    collectionId = colUrl,
                    summary = "Ghost 412",
                    updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
                ),
            )

            val putArrived = CountDownLatch(1)
            val allowPutResponse = CountDownLatch(1)
            val deleteAttempt = AtomicInteger(0)

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return when (request.method) {
                        "PUT" -> {
                            putArrived.countDown()
                            allowPutResponse.await(5, TimeUnit.SECONDS)
                            MockResponse.Builder().code(201).addHeader("ETag", "\"etag-412-1\"").build()
                        }
                        "DELETE" -> {
                            if (deleteAttempt.incrementAndGet() == 1) {
                                MockResponse.Builder().code(412).build()
                            } else {
                                MockResponse.Builder().code(204).build()
                            }
                        }
                        "REPORT" -> {
                            val body = if (deleteAttempt.get() >= 2) {
                                """<D:multistatus xmlns:D="DAV:"/>"""
                            } else {
                                val ics = IcsCodec.exportTasks(listOf(created))
                                """
                                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                                  <D:response>
                                    <D:href>/dav/calendars/alice/tasks/u-ghost-412.ics</D:href>
                                    <D:propstat>
                                      <D:prop><D:getetag>"etag-412-2"</D:getetag><C:calendar-data><![CDATA[$ics]]></C:calendar-data></D:prop>
                                      <D:status>HTTP/1.1 200 OK</D:status>
                                    </D:propstat>
                                  </D:response>
                                </D:multistatus>
                                """.trimIndent()
                            }
                            MockResponse.Builder().code(207).body(body).build()
                        }
                        else -> MockResponse.Builder().code(404).build()
                    }
                }
            }

            val sync1 = async(Dispatchers.Default) {
                coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            }
            assertThat(putArrived.await(5, TimeUnit.SECONDS)).isTrue()

            taskRepository.deleteLocalTask("u-ghost-412")
            assertThat(taskRepository.getTask("u-ghost-412")?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            allowPutResponse.countDown()

            val firstOutcome = withTimeout(5_000) { sync1.await() }
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            // Same-sync REPORT must NOT resurrect u-ghost-412 into active tasks or mark it visible CONFLICT
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first().map { it.uid })
                .doesNotContain("u-ghost-412")
            assertThat(taskRepository.getTask("u-ghost-412")?.syncState).isEqualTo(SyncState.PENDING_DELETE)
            assertThat(taskRepository.getPendingOperations().single().operation).isEqualTo(MutationOperation.DELETE)

            // Sync #2 completes DELETE cleanly
            val secondOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(secondOutcome).isEqualTo(
                SyncOutcome.Success(syncedCollections = 1, pulledTasks = 0, pushedMutations = 1),
            )
            assertThat(taskRepository.getTask("u-ghost-412")).isNull()
            assertThat(taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()).isEmpty()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun directCalDav_neverAutomaticallyPublishesToDataLayer() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                    relayFallbackEnabled = true,
                )
            }

            var clearedConfigs = 0
            var pushedConfigs = 0
            var publishedSnapshots = 0
            val spyDataLayer = object : WearDataLayerClient {
                override suspend fun isWatchAppInstalled(): Boolean = true
                override suspend fun getConnectedNodes(): List<WearNodeInfo> = emptyList()
                override suspend fun clearSyncConfig(): Boolean {
                    clearedConfigs++
                    return true
                }
                override suspend fun pushSyncConfig(config: SyncConfig): Boolean {
                    pushedConfigs++
                    return true
                }
                override suspend fun readLatestSyncConfig(): SyncConfig? = null
                override suspend fun publishTasksSnapshot(snapshot: WearTasksSnapshotPayload): Boolean {
                    publishedSnapshots++
                    return true
                }
                override suspend fun readLatestTasksSnapshot(nodeId: String): WearTasksSnapshotPayload? = null
                override suspend fun sendSyncRequest(nodeId: String, request: WearSyncRequestPayload): Int = 0
                override suspend fun sendTaskMutation(nodeId: String, mutation: WearTaskMutationPayload): Int = 0
            }

            val emptyMultistatus = """<D:multistatus xmlns:D="DAV:"/>"""
            server.enqueue(MockResponse.Builder().code(207).body(emptyMultistatus).build())
            val watchCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = calDavClient,
                wearDataLayerClient = spyDataLayer,
                ioDispatcher = testDispatcher,
                enableOutboundRelay = false,
            )
            val watchOutcome = watchCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(watchOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(pushedConfigs).isEqualTo(0)
            assertThat(publishedSnapshots).isEqualTo(0)

            server.enqueue(MockResponse.Builder().code(207).body(emptyMultistatus).build())
            val phoneCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = calDavClient,
                wearDataLayerClient = spyDataLayer,
                ioDispatcher = testDispatcher,
                enableOutboundRelay = true,
            )
            val phoneOutcome = phoneCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(phoneOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(pushedConfigs).isEqualTo(0)
            assertThat(clearedConfigs).isEqualTo(2)
            assertThat(publishedSnapshots).isEqualTo(0)
        }

    @Test
    fun directCalDav_unexpectedExceptions_convertToNormalizedFailureReasons_andPropagateCancellation() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colUrl = server.url("/dav/calendars/alice/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = emptyList(),
                )
            }

            var throwMode = "none"
            val throwingClient = CalDavClient(
                baseClient = okhttp3.OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        when (throwMode) {
                            "short" -> throw IllegalStateException("ro")
                            "null_msg" -> throw RuntimeException(null as String?)
                            "cancel" -> throw CancellationException("User cancelled")
                            else -> chain.proceed(chain.request())
                        }
                    }
                    .build(),
                ioDispatcher = testDispatcher,
                allowInsecureHttp = true,
            )
            val resilientCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = settingsRepository,
                calDavClient = throwingClient,
                ioDispatcher = testDispatcher,
            )

            // 1. Unexpected IllegalStateException("ro") during resolveTargetCollections -> normalized Failure
            throwMode = "short"
            val discoveryFailure = resilientCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(discoveryFailure).isInstanceOf(SyncOutcome.Failure::class.java)
            val discoveryReason = (discoveryFailure as SyncOutcome.Failure).reason
            assertThat(discoveryReason).contains("CalDAV discovery failed")
            assertThat(discoveryReason).contains("IllegalStateException: ro")

            // 2. Unexpected RuntimeException(null) during mutation push & REPORT pull -> normalized Failure
            settingsRepository.updateSyncConfig { it.copy(selectedCollectionUrls = listOf(colUrl)) }
            taskRepository.upsertLocalTask(
                TodoTask(
                    id = "ex-1",
                    uid = "uid-ex-1",
                    collectionId = colUrl,
                    summary = "Conflict task",
                    syncState = SyncState.CONFLICT,
                ),
            )
            throwMode = "null_msg"
            val pushFailure = resilientCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(pushFailure).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((pushFailure as SyncOutcome.Failure).reason).contains("RuntimeException")

            // Mark ex-1 as CONFLICT so push skips it and REPORT pull path is exercised
            taskRepository.markMutationConflict("ex-1", "HTTP 412")
            val pullFailure = resilientCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertThat(pullFailure).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((pullFailure as SyncOutcome.Failure).reason).contains("RuntimeException")

            // 3. resolveConflictKeepLocal & resolveConflictAcceptServer convert unexpected RuntimeException("ro") cleanly
            throwMode = "short"
            val keepLocalFailure = resilientCoordinator.resolveConflictKeepLocal("ex-1")
            assertThat(keepLocalFailure).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((keepLocalFailure as SyncOutcome.Failure).reason).contains("IllegalStateException: ro")

            val acceptServerFailure = resilientCoordinator.resolveConflictAcceptServer("ex-1")
            assertThat(acceptServerFailure).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((acceptServerFailure as SyncOutcome.Failure).reason).contains("IllegalStateException: ro")

            // 4. CancellationException still propagates
            throwMode = "cancel"
            val cancelCaught = runCatching {
                resilientCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            }.exceptionOrNull()
            assertThat(cancelCaught).isInstanceOf(CancellationException::class.java)
        }

    @Test
    fun syncDirectCalDav_skipsQueuedMutationBelongingToDifferentServerOrigin() = runTest(testDispatcher) {
        val server = serverRule.server
        val currentCol = server.url("/dav/tasks/").toString()
        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(currentCol),
            )
        }
        val providerTask = taskRepository.upsertLocalTask(TodoTask("provider", "provider", "dmfs:42", "Provider"))
        val foreignTask = taskRepository.upsertLocalTask(
            TodoTask(
                id = "foreign-1",
                uid = "uid-foreign-1",
                collectionId = "https://other-account.example.com/dav/tasks/",
                summary = "Belongs to other server",
            ),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body("""<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:"/>""")
                .build(),
        )

        val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(server.requestCount).isEqualTo(1)
        assertThat(server.takeRequest().method).isEqualTo("REPORT")
        assertThat(taskRepository.getPendingOperations().any { it.taskId == providerTask.id }).isTrue()
        assertThat(taskRepository.getPendingOperations().any { it.taskId == foreignTask.id }).isTrue()
    }

    @Test
    fun directCalDav_cancelledStagedCreateAfterCrash_recoversMatchingServerCopy_andProtectsModifiedCopy() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colUrl = server.url("/dav/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            // 1. Matching server copy -> marks actionable CONFLICT without auto-deleting; Keep Local completes DELETE
            val matchingTask = taskRepository.upsertLocalTask(
                TodoTask(id = "c-match", uid = "c-match", collectionId = "local", summary = "Original staged"),
            )
            val matchSeq = taskRepository.getPendingOperations().single { it.taskId == matchingTask.id }.seqId
            val matchHref = "${colUrl}c-match.ics"
            assertThat(taskRepository.stagePendingCreate(matchingTask.id, matchSeq, colUrl, matchHref)).isTrue()
            taskRepository.deleteLocalTask(matchingTask.id)

            val matchIcs = IcsCodec.exportTasks(listOf(matchingTask.copy(collectionId = colUrl)))
            server.enqueue(MockResponse.Builder().code(200).addHeader("ETag", "\"etag-rec-1\"").body(matchIcs).build())
            server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())

            val matchOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(matchOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(server.takeRequest().method).isEqualTo("GET")
            assertThat(server.takeRequest().method).isEqualTo("REPORT")
            assertThat(taskRepository.getTask(matchingTask.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            val matchReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/tasks/c-match.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"etag-rec-1"</D:getetag><C:calendar-data><![CDATA[$matchIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            server.enqueue(MockResponse.Builder().code(207).body(matchReport).build())
            server.enqueue(MockResponse.Builder().code(204).build())
            server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())

            val keepOutcome = coordinator.resolveConflictKeepLocal(matchingTask.id)
            assertThat(keepOutcome).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 0, pushedMutations = 1))
            assertThat(server.takeRequest().method).isEqualTo("REPORT")
            val delReq = server.takeRequest()
            assertThat(delReq.method).isEqualTo("DELETE")
            assertThat(delReq.target).isEqualTo("/dav/tasks/c-match.ics")
            assertThat(delReq.headers["If-Match"]).isEqualTo("\"etag-rec-1\"")
            assertThat(server.takeRequest().method).isEqualTo("REPORT")
            assertThat(taskRepository.getTask(matchingTask.id)).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()

            // 2. Modified server copy -> marks CONFLICT without issuing DELETE
            val modTask = taskRepository.upsertLocalTask(
                TodoTask(id = "c-mod", uid = "c-mod", collectionId = "local", summary = "Original staged"),
            )
            val modSeq = taskRepository.getPendingOperations().single { it.taskId == modTask.id }.seqId
            val modHref = "${colUrl}c-mod.ics"
            assertThat(taskRepository.stagePendingCreate(modTask.id, modSeq, colUrl, modHref)).isTrue()
            taskRepository.deleteLocalTask(modTask.id)

            val modIcs = IcsCodec.exportTasks(listOf(modTask.copy(collectionId = colUrl, summary = "Modified on server")))
            server.enqueue(MockResponse.Builder().code(200).addHeader("ETag", "\"etag-mod-1\"").body(modIcs).build())
            server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())

            val modOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(modOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(server.takeRequest().method).isEqualTo("GET")
            assertThat(server.takeRequest().method).isEqualTo("REPORT")
            assertThat(taskRepository.getTask(modTask.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            taskRepository.markMutationSynced(modTask.id, newEtag = null, expectedOperation = MutationOperation.DELETE)

            // 3. 404 on server -> retires cleanly with no DELETE
            val goneTask = taskRepository.upsertLocalTask(
                TodoTask(id = "c-gone", uid = "c-gone", collectionId = "local", summary = "Never reached server"),
            )
            val goneSeq = taskRepository.getPendingOperations().single { it.taskId == goneTask.id }.seqId
            val goneHref = "${colUrl}c-gone.ics"
            assertThat(taskRepository.stagePendingCreate(goneTask.id, goneSeq, colUrl, goneHref)).isTrue()
            taskRepository.deleteLocalTask(goneTask.id)

            server.enqueue(MockResponse.Builder().code(404).build())
            server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())

            val goneOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(goneOutcome).isEqualTo(SyncOutcome.Success(syncedCollections = 1, pulledTasks = 0, pushedMutations = 1))
            assertThat(server.takeRequest().method).isEqualTo("GET")
            assertThat(server.takeRequest().method).isEqualTo("REPORT")
            assertThat(taskRepository.getTask(goneTask.id)).isNull()
            assertThat(taskRepository.getPendingOperations()).isEmpty()
        }

    @Test
    fun directCalDav_rejectsTaskHrefOutsideSelectedCollection() = runTest(testDispatcher) {
        val server = serverRule.server
        val colA = server.url("/dav/colA/").toString()
        val otherHref = server.url("/dav/colB/escape.ics").toString()
        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(colA),
            )
        }
        taskRepository.upsertLocalTask(
            TodoTask(
                id = "esc-1",
                uid = "esc-1",
                collectionId = colA,
                summary = "Must not escape",
                remoteHref = otherHref,
            ),
        )

        val outcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((outcome as SyncOutcome.Failure).retryable).isFalse()
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test
    fun directCalDav_stagedDeleteConflict_staysBoundToStagedCollectionAndHrefAfterCalendarSwitch() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colA = server.url("/dav/colA/").toString()
            val colB = server.url("/dav/colB/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colA),
                )
            }
            val dirtyA = taskRepository.upsertLocalTask(
                TodoTask(id = "dirty-a", uid = "u-bound", collectionId = colA, summary = "Dirty in A", etag = "\"e-dirty\""),
            )
            val draft = taskRepository.upsertLocalTask(
                TodoTask(id = "draft-local", uid = "u-bound", collectionId = "local", summary = "Draft"),
            )
            val draftSeq = taskRepository.getPendingOperations().single { it.taskId == draft.id }.seqId
            val stagedHref = "${colA}u-bound.ics"
            assertThat(taskRepository.stagePendingCreate(draft.id, draftSeq, colA, stagedHref)).isTrue()
            taskRepository.deleteLocalTask(draft.id)
            assertThat(taskRepository.getTask(draft.id)?.collectionId).isEqualTo("local")
            assertThat(taskRepository.getTask(draft.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            // Switch selected calendar to colB: neither Keep Local nor Accept Server may redirect to colB
            settingsRepository.updateSyncConfig { it.copy(selectedCollectionUrls = listOf(colB)) }
            val keepAfterSwitch = coordinator.resolveConflictKeepLocal(draft.id)
            assertThat(keepAfterSwitch).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((keepAfterSwitch as SyncOutcome.Failure).retryable).isFalse()
            assertThat((keepAfterSwitch).reason).contains("no longer selected")

            val acceptAfterSwitch = coordinator.resolveConflictAcceptServer(draft.id)
            assertThat(acceptAfterSwitch).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((acceptAfterSwitch as SyncOutcome.Failure).retryable).isFalse()
            assertThat((acceptAfterSwitch).reason).contains("no longer selected")
            assertThat(server.requestCount).isEqualTo(0)

            // With colA selected again, Keep Local must delete only stagedHref and leave existing.ics untouched
            settingsRepository.updateSyncConfig { it.copy(selectedCollectionUrls = listOf(colA)) }
            val existingIcs = IcsCodec.exportTasks(listOf(dirtyA.copy(summary = "Existing in A")))
            val stagedIcs = IcsCodec.exportTasks(listOf(draft.copy(collectionId = colA, summary = "Staged in A")))
            val reportBoth = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/colA/existing.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-existing"</D:getetag><C:calendar-data><![CDATA[$existingIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/dav/colA/u-bound.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-staged"</D:getetag><C:calendar-data><![CDATA[$stagedIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            server.enqueue(MockResponse.Builder().code(207).body(reportBoth).build())
            server.enqueue(MockResponse.Builder().code(204).build())
            // Follow-up sync: dirty-a fails with 404/412 so we only verify the DELETE sent by resolveConflictKeepLocal
            server.enqueue(MockResponse.Builder().code(500).build())

            coordinator.resolveConflictKeepLocal(draft.id)
            assertThat(server.takeRequest().method).isEqualTo("REPORT")
            val deleteReq = server.takeRequest()
            assertThat(deleteReq.method).isEqualTo("DELETE")
            assertThat(deleteReq.target).isEqualTo("/dav/colA/u-bound.ics")
            assertThat(deleteReq.headers["If-Match"]).isEqualTo("\"e-staged\"")
        }

    @Test
    fun directCalDav_createRejectedWith412_clearsStagedFlagSoLocalDeleteRemovesDraft() = runTest(testDispatcher) {
        val server = serverRule.server
        val colUrl = server.url("/dav/tasks/").toString()
        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(colUrl),
            )
        }
        val draft = taskRepository.upsertLocalTask(
            TodoTask(id = "collide-412", uid = "collide-412", collectionId = "local", summary = "Colliding draft"),
        )
        server.enqueue(MockResponse.Builder().code(412).build())
        server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())

        val outcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
        assertThat(taskRepository.getTask(draft.id)?.syncState).isEqualTo(SyncState.CONFLICT)
        assertThat(taskRepository.getPendingOperations().single().attemptedCreateHref).isNull()

        // Deleting the draft after confirmed 412 rejection must remove it locally without queueing DELETE.
        taskRepository.deleteLocalTask(draft.id)
        assertThat(taskRepository.getTask(draft.id)).isNull()
        assertThat(taskRepository.getPendingOperations()).isEmpty()
    }

    @Test
    fun directCalDav_reportRedirect_acceptsPermanent301AndRejectsTemporary302() = runTest(testDispatcher) {
        val server = serverRule.server
        val oldCol = server.url("/old/tasks/").toString()
        val newCol = server.url("/new/tasks/").toString()
        val cached = TodoTask(id = "keep-me", uid = "keep-me", collectionId = oldCol, summary = "Cached task")
        taskRepository.applyRemoteSyncResult(oldCol, listOf(cached))

        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(oldCol),
            )
        }

        // 302 redirect must be rejected without replacing oldCol's cached task
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/new/tasks/").build())
        server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())
        val tempOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
        assertThat(tempOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((tempOutcome as SyncOutcome.Failure).retryable).isFalse()
        assertThat(taskRepository.getTask(cached.id)).isNotNull()

        // Permanent 301 redirect updates canonical collection URL so fetched tasks remain editable
        val movedIcs = IcsCodec.exportTasks(listOf(TodoTask(id = "moved", uid = "moved", collectionId = newCol, summary = "Moved")))
        val movedReport = """
            <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
              <D:response>
                <D:href>moved.ics</D:href>
                <D:propstat>
                  <D:prop><D:getetag>"e-m1"</D:getetag><C:calendar-data><![CDATA[$movedIcs]]></C:calendar-data></D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
            </D:multistatus>
        """.trimIndent()
        server.enqueue(MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build())
        server.enqueue(MockResponse.Builder().code(207).body(movedReport).build())

        val permOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
        assertThat(permOutcome).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(newCol)
        val fetchedTask = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            .single { it.uid == "moved" }
        assertThat(fetchedTask.collectionId).isEqualTo(newCol)

        taskRepository.upsertLocalTask(fetchedTask.copy(summary = "Edited after 301"))
        server.enqueue(MockResponse.Builder().code(204).addHeader("ETag", "\"e-m2\"").build())
        server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())
        val editOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(editOutcome).isInstanceOf(SyncOutcome.Success::class.java)
    }

    @Test
    fun directCalDav_memberRedirectWithinCollection_refusesConditionalWriteAndDoesNotTouchRedirectTarget() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colUrl = server.url("/dav/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            val touchedTarget = CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.target == "/dav/tasks/other-task.ics") {
                        touchedTarget += "${request.method} ${request.target}"
                        return MockResponse.Builder().code(204).addHeader("ETag", "\"etag-clobbered\"").build()
                    }
                    return when (request.method) {
                        "PUT", "DELETE" -> {
                            val code = if (request.target.endsWith("perm.ics")) 301 else 307
                            MockResponse.Builder()
                                .code(code)
                                .addHeader("Location", "/dav/tasks/other-task.ics")
                                .build()
                        }
                        "REPORT" -> MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build()
                        else -> MockResponse.Builder().code(404).build()
                    }
                }
            }

            // 1. UPDATE redirected inside collection
            val existing = TodoTask(
                id = "redir-upd",
                uid = "redir-upd",
                collectionId = colUrl,
                summary = "Original",
                etag = "\"e-same\"",
                remoteHref = "${colUrl}redir-upd.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(colUrl, listOf(existing))
            taskRepository.upsertLocalTask(existing.copy(summary = "Edited"))
            val updOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(updOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((updOutcome as SyncOutcome.Failure).retryable).isFalse()

            // 2. DELETE redirected inside collection
            taskRepository.deleteLocalTask(existing.id)
            val delOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(delOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((delOutcome as SyncOutcome.Failure).retryable).isFalse()

            // 3. CREATE redirected inside collection
            taskRepository.markMutationSynced(existing.id, newEtag = null, expectedOperation = MutationOperation.DELETE)
            taskRepository.upsertLocalTask(
                TodoTask(id = "redir-create", uid = "redir-create", collectionId = colUrl, summary = "Create", remoteHref = "${colUrl}perm.ics"),
            )
            val createOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(createOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((createOutcome as SyncOutcome.Failure).retryable).isFalse()

            assertThat(touchedTarget).isEmpty()
        }

    @Test
    fun directCalDav_unusableExplicitSelection_failsWithoutFallbackToOtherCollection() = runTest(testDispatcher) {
        val server = serverRule.server
        val fallbackCol = server.url("/dav/unselected/").toString()
        settingsRepository.saveDirectories(
            listOf(CalDavDirectory(fallbackCol, "Unselected", setOf("VTODO"), supportsVTodo = true)),
        )
        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf("https://other-origin.example/dav/tasks/"),
            )
        }
        taskRepository.upsertLocalTask(TodoTask(id = "u-unassigned", uid = "u-unassigned", collectionId = "local", summary = "Stay local"))

        val outcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
        assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((outcome as SyncOutcome.Failure).retryable).isFalse()
        assertThat(server.requestCount).isEqualTo(0)
        assertThat(taskRepository.getPendingOperations().single().collectionId).isEqualTo("local")
    }

    @Test
    fun directCalDav_permanent301ReportRedirect_migratesDirtyTaskAndPushesToNewUrl() = runTest(testDispatcher) {
        val server = serverRule.server
        val oldCol = server.url("/old/tasks/").toString()
        val newCol = server.url("/new/tasks/").toString()
        val existing = TodoTask(
            id = "move-dirty",
            uid = "u-move-dirty",
            collectionId = oldCol,
            summary = "Original",
            etag = "\"e-1\"",
            remoteHref = "${oldCol}u-move-dirty.ics",
            syncState = SyncState.SYNCED,
        )
        taskRepository.applyRemoteSyncResult(oldCol, listOf(existing))
        taskRepository.upsertLocalTask(existing.copy(summary = "Local edit before move"))

        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(oldCol),
            )
        }

        // First sync: PUT to oldCol fails with 301-aware transient 503? No, use a clean pull first, then dirty edit,
        // or return 301 on PUT? Better: simulate dirty task created after selection change? No: PUT gets 503? Wait:
        // pull fails if PUT returns 503. Instead, intercept PUT as 307/301? No, just seed dirty task and have
        // REPORT return 301 -> newCol via a second pull: PUT succeeds or simulate clean redirect then check.
        val movedIcs = IcsCodec.exportTasks(listOf(existing.copy(collectionId = newCol, summary = "Original")))
        val movedReport = """
            <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
              <D:response>
                <D:href>u-move-dirty.ics</D:href>
                <D:propstat>
                  <D:prop><D:getetag>"e-1"</D:getetag><C:calendar-data><![CDATA[$movedIcs]]></C:calendar-data></D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
            </D:multistatus>
        """.trimIndent()
        val putTargets = CopyOnWriteArrayList<String>()
        val reportCount = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                "REPORT" -> {
                    if (request.target == "/old/tasks/") {
                        MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                    } else {
                        reportCount.incrementAndGet()
                        MockResponse.Builder().code(207).body(movedReport).build()
                    }
                }
                "PUT" -> {
                    putTargets += request.target
                    MockResponse.Builder().code(204).addHeader("ETag", "\"e-2\"").build()
                }
                else -> MockResponse.Builder().code(404).build()
            }
        }

        // First push happens on oldCol; pull discovers 301 -> newCol and migrates task + selection.
        assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(newCol)
        val migratedTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            .filter { it.uid == "u-move-dirty" }
        assertThat(migratedTasks).hasSize(1)
        assertThat(migratedTasks.single().collectionId).isEqualTo(newCol)
        assertThat(migratedTasks.single().remoteHref).isEqualTo("${newCol}u-move-dirty.ics")

        // Verify next edit pushes directly to newCol without duplicating rows.
        taskRepository.upsertLocalTask(migratedTasks.single().copy(summary = "Edited on new URL"))
        assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
        assertThat(putTargets.last()).isEqualTo("/new/tasks/u-move-dirty.ics")
    }

    @Test
    fun directCalDav_calendarMoveRedirectsPutAndReport_discoversMoveViaReportAndPushesVerifiedEdit() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            val existing = TodoTask(
                id = "move-put-redir",
                uid = "u-move",
                collectionId = oldCol,
                summary = "Before move",
                etag = "\"e-1\"",
                remoteHref = "${oldCol}u-move.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(oldCol, listOf(existing))
            taskRepository.upsertLocalTask(existing.copy(summary = "Edited before move"))

            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(oldCol),
                )
            }

            val movedIcs = IcsCodec.exportTasks(listOf(existing.copy(collectionId = newCol, summary = "Before move")))
            val updatedIcs = IcsCodec.exportTasks(listOf(existing.copy(collectionId = newCol, summary = "Edited before move", etag = "\"e-2\"")))
            val movedReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-move.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-1"</D:getetag><C:calendar-data><![CDATA[$movedIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val updatedReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-move.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-2"</D:getetag><C:calendar-data><![CDATA[$updatedIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val putTargets = CopyOnWriteArrayList<String>()
            val reportTargets = CopyOnWriteArrayList<String>()
            val putCompleted = AtomicInteger(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PUT" -> {
                        putTargets += request.target
                        if (request.target == "/old/tasks/u-move.ics") {
                            MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/u-move.ics").build()
                        } else {
                            putCompleted.incrementAndGet()
                            MockResponse.Builder().code(204).addHeader("ETag", "\"e-2\"").build()
                        }
                    }
                    "REPORT" -> {
                        reportTargets += request.target
                        if (request.target == "/old/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                        } else {
                            val body = if (putCompleted.get() > 0) updatedReport else movedReport
                            MockResponse.Builder().code(207).body(body).build()
                        }
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            val outcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(newCol)
            // Must NOT automatically PUT to /new/tasks/ after redirect without explicit user confirmation.
            assertThat(putTargets).containsExactly("/old/tasks/u-move.ics")
            assertThat(reportTargets).contains("/old/tasks/")
            assertThat(reportTargets).contains("/new/tasks/")
            val conflicted = taskRepository.getTask("move-put-redir")!!
            assertThat(conflicted.collectionId).isEqualTo(newCol)
            assertThat(conflicted.remoteHref).isEqualTo("${newCol}u-move.ics")
            assertThat(conflicted.syncState).isEqualTo(SyncState.CONFLICT)

            // Explicit Keep Local against /new/tasks/ now succeeds and pushes the edit.
            val resolved = coordinator.resolveConflictKeepLocal("move-put-redir")
            assertThat(resolved).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/old/tasks/u-move.ics", "/new/tasks/u-move.ics").inOrder()
            val synced = taskRepository.getTask("move-put-redir")!!
            assertThat(synced.collectionId).isEqualTo(newCol)
            assertThat(synced.etag).isEqualTo("\"e-2\"")
            assertThat(synced.syncState).isEqualTo(SyncState.SYNCED)
        }

    @Test
    fun directCalDav_calendarMoveWithReusedFilenameAndSameEtag_marksConflictInsteadOfModifyingReplacement() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            val oldTask = TodoTask(
                id = "old-slot",
                uid = "uid-old",
                collectionId = oldCol,
                summary = "Original task",
                etag = "\"e-same\"",
                remoteHref = "${oldCol}slot.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(oldCol, listOf(oldTask))
            taskRepository.upsertLocalTask(oldTask.copy(summary = "Local edit on old task"))

            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(oldCol),
                )
            }

            val replacementTask = TodoTask(
                id = "replacement-slot",
                uid = "uid-replacement",
                collectionId = newCol,
                summary = "Replacement owner",
                etag = "\"e-same\"",
                remoteHref = "${newCol}slot.ics",
            )
            val replacementIcs = IcsCodec.exportTasks(listOf(replacementTask))
            val movedReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>slot.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-same"</D:getetag><C:calendar-data><![CDATA[$replacementIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val writeTargetsToNewSlot = CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PUT", "DELETE" -> {
                        if (request.target == "/new/tasks/slot.ics") {
                            writeTargetsToNewSlot += "${request.method} ${request.target}"
                            MockResponse.Builder().code(204).addHeader("ETag", "\"e-clobbered\"").build()
                        } else {
                            MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/slot.ics").build()
                        }
                    }
                    "REPORT" -> {
                        if (request.target == "/old/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                        } else {
                            MockResponse.Builder().code(207).body(movedReport).build()
                        }
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(writeTargetsToNewSlot).isEmpty()
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(newCol)

            val allTasks = taskRepository.observeTasks(TaskFilter(includeCompleted = true)).first()
            val conflicted = allTasks.single { it.uid == "uid-old" }
            assertThat(conflicted.collectionId).isEqualTo(newCol)
            assertThat(conflicted.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(conflicted.etag).isNull()
            assertThat(conflicted.remoteHref).isNull()
            val pendingMut = taskRepository.getPendingOperations().single { it.taskId == conflicted.id }
            assertThat(pendingMut.expectedEtag).isNull()
            assertThat(pendingMut.remoteHref).isNull()

            val importedReplacement = allTasks.single { it.uid == "uid-replacement" }
            assertThat(importedReplacement.collectionId).isEqualTo(newCol)
            assertThat(importedReplacement.remoteHref).isEqualTo("${newCol}slot.ics")
            assertThat(importedReplacement.syncState).isEqualTo(SyncState.SYNCED)
        }

    @Test
    fun directCalDav_moveDiscoveryProbe503_returnsRetryableFailure() = runTest(testDispatcher) {
        val server = serverRule.server
        val oldCol = server.url("/old/tasks/").toString()
        val existing = TodoTask(
            id = "probe-503",
            uid = "u-probe-503",
            collectionId = oldCol,
            summary = "Original",
            etag = "\"e-1\"",
            remoteHref = "${oldCol}u-probe-503.ics",
            syncState = SyncState.SYNCED,
        )
        taskRepository.applyRemoteSyncResult(oldCol, listOf(existing))
        taskRepository.upsertLocalTask(existing.copy(summary = "Edited"))

        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(oldCol),
            )
        }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                "PUT" -> MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/u-probe-503.ics").build()
                "REPORT" -> MockResponse.Builder().code(503).build()
                else -> MockResponse.Builder().code(404).build()
            }
        }

        val outcome = coordinator.syncNow(SyncTrigger.PERIODIC)
        assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
        assertThat((outcome as SyncOutcome.Failure).retryable).isTrue()
        assertThat(taskRepository.getPendingOperations()).hasSize(1)
    }

    @Test
    fun directCalDav_conflictBeforeCalendarMove_preservesConflictCountAcrossRedirectRetry() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            val taskA = TodoTask(
                id = "task-a",
                uid = "u-a",
                collectionId = oldCol,
                summary = "Task A",
                etag = "\"e-a1\"",
                remoteHref = "${oldCol}u-a.ics",
                syncState = SyncState.SYNCED,
            )
            val taskB = TodoTask(
                id = "task-b",
                uid = "u-b",
                collectionId = oldCol,
                summary = "Task B",
                etag = "\"e-b1\"",
                remoteHref = "${oldCol}u-b.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(oldCol, listOf(taskA, taskB))
            taskRepository.upsertLocalTask(taskA.copy(summary = "Task A edited"))
            taskRepository.upsertLocalTask(taskB.copy(summary = "Task B edited"))

            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(oldCol),
                )
            }

            val movedBIcs = IcsCodec.exportTasks(listOf(taskB.copy(collectionId = newCol, summary = "Task B")))
            val updatedBIcs = IcsCodec.exportTasks(listOf(taskB.copy(collectionId = newCol, summary = "Task B edited", etag = "\"e-b2\"")))
            val movedReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-b.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-b1"</D:getetag><C:calendar-data><![CDATA[$movedBIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val updatedReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-b.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-b2"</D:getetag><C:calendar-data><![CDATA[$updatedBIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val putBCompleted = AtomicInteger(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PUT" -> when (request.target) {
                        "/old/tasks/u-a.ics" -> MockResponse.Builder().code(412).build()
                        "/old/tasks/u-b.ics" -> MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/u-b.ics").build()
                        "/new/tasks/u-b.ics" -> {
                            putBCompleted.incrementAndGet()
                            MockResponse.Builder().code(204).addHeader("ETag", "\"e-b2\"").build()
                        }
                        else -> MockResponse.Builder().code(404).build()
                    }
                    "REPORT" -> {
                        if (request.target == "/old/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                        } else {
                            MockResponse.Builder().code(207).body(if (putBCompleted.get() > 0) updatedReport else movedReport).build()
                        }
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            val outcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat((outcome as SyncOutcome.PartialConflict).conflictCount).isEqualTo(2)
            assertThat(taskRepository.getTask("task-a")?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getTask("task-b")?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(putBCompleted.get()).isEqualTo(0)
        }

    @Test
    fun directCalDav_calendarMove_accountSwitchAfterMigration_doesNotRewriteSuccessorSelection() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(oldCol),
                )
            }
            val started = CountDownLatch(1)
            val resume = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> {
                        if (request.target == "/old/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                        } else {
                            started.countDown()
                            check(resume.await(10, TimeUnit.SECONDS))
                            MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build()
                        }
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            var migrationRan = false
            val trackingTaskRepo = object : org.aralozkaya.weardo.shared.data.repository.TaskRepository by taskRepository {
                override suspend fun migrateCollectionUrls(
                    migrations: List<org.aralozkaya.weardo.shared.data.repository.CollectionMigration>,
                ) {
                    migrationRan = true
                    taskRepository.migrateCollectionUrls(migrations)
                }
            }
            val racingCoordinator = DefaultSyncCoordinator(
                taskRepository = trackingTaskRepo,
                settingsRepository = settingsRepository,
                calDavClient = calDavClient,
                ioDispatcher = testDispatcher,
            )

            val sync = async(Dispatchers.Default) { racingCoordinator.syncNow(SyncTrigger.PERIODIC) }
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
                settingsRepository.updateSyncConfig {
                    it.copy(
                        username = "bob",
                        password = "bob-secret",
                        selectedCollectionUrls = listOf(oldCol),
                    )
                }
            } finally {
                resume.countDown()
            }

            val outcome = sync.await()
            assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat(migrationRan).isFalse()
            val current = settingsRepository.getSyncConfig()
            assertThat(current.username).isEqualTo("bob")
            assertThat(current.selectedCollectionUrls).containsExactly(oldCol)
        }

    @Test
    fun directCalDav_conflictResolution_sameAccountDeselectsCalendarDuringReport_refusesMoveWithoutRekeyingOrWriting() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val otherCol = server.url("/other/tasks/").toString()
            for (useKeepLocal in listOf(true, false)) {
                val taskId = if (useKeepLocal) "desel-keep" else "desel-accept"
                val task = TodoTask(
                    id = taskId,
                    uid = taskId,
                    collectionId = oldCol,
                    summary = "Conflicted task",
                    etag = "\"e-1\"",
                    remoteHref = "${oldCol}$taskId.ics",
                    syncState = SyncState.SYNCED,
                )
                taskRepository.applyRemoteSyncResult(oldCol, listOf(task))
                taskRepository.upsertLocalTask(task.copy(summary = "Local edit"))
                taskRepository.markMutationConflict(task.id, "412 conflict")
                settingsRepository.updateSyncConfig {
                    it.copy(
                        mode = SyncMode.DIRECT_CALDAV,
                        serverUrl = server.url("/").toString(),
                        username = "alice",
                        password = "secret",
                        selectedCollectionUrls = listOf(oldCol),
                    )
                }

                val started = CountDownLatch(1)
                val resume = CountDownLatch(1)
                val writesToNew = CopyOnWriteArrayList<String>()
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                        "REPORT" -> {
                            if (request.target == "/old/tasks/") {
                                MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                            } else {
                                started.countDown()
                                check(resume.await(10, TimeUnit.SECONDS))
                                MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build()
                            }
                        }
                        "PUT", "DELETE" -> {
                            if (request.target.startsWith("/new/tasks/")) {
                                writesToNew += "${request.method} ${request.target}"
                            }
                            MockResponse.Builder().code(204).addHeader("ETag", "\"e-2\"").build()
                        }
                        else -> MockResponse.Builder().code(404).build()
                    }
                }

                val call = async(Dispatchers.Default) {
                    if (useKeepLocal) coordinator.resolveConflictKeepLocal(task.id)
                    else coordinator.resolveConflictAcceptServer(task.id)
                }
                // Move wait off Room's TransactionExecutor thread (UnconfinedTestDispatcher may resume here after Room calls).
                kotlinx.coroutines.withContext(Dispatchers.Default) {
                    try {
                        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
                        settingsRepository.updateSyncConfig {
                            it.copy(selectedCollectionUrls = listOf(otherCol))
                        }
                    } finally {
                        resume.countDown()
                    }
                }

                val outcome = call.await()
                assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
                assertThat((outcome as SyncOutcome.Failure).retryable).isTrue()
                assertThat(writesToNew).isEmpty()
                assertThat(taskRepository.getTask(task.id)?.collectionId).isEqualTo(oldCol)
                assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(otherCol)
            }
        }

    @Test
    fun directCalDav_conflictResolution_invalidServerUrl_failsClosedWithoutSendingCredentials() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colUrl = server.url("/dav/tasks/").toString()
            val task = TodoTask(
                id = "invalid-srv",
                uid = "invalid-srv",
                collectionId = colUrl,
                summary = "Task",
                etag = "\"e-1\"",
                remoteHref = "${colUrl}invalid-srv.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(colUrl, listOf(task))
            taskRepository.upsertLocalTask(task.copy(summary = "Local edit"))
            taskRepository.markMutationConflict(task.id, "412 conflict")
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = "not a valid url",
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            val keepOutcome = coordinator.resolveConflictKeepLocal(task.id)
            assertThat(keepOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((keepOutcome as SyncOutcome.Failure).retryable).isFalse()

            val acceptOutcome = coordinator.resolveConflictAcceptServer(task.id)
            assertThat(acceptOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((acceptOutcome as SyncOutcome.Failure).retryable).isFalse()
            assertThat(server.requestCount).isEqualTo(0)
        }

    @Test
    fun directCalDav_interruptedMigrationAfterSettingsCommit_recoversWithoutAnotherRedirect() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            val existing = TodoTask(
                id = "int-move",
                uid = "u-int",
                collectionId = oldCol,
                summary = "Original",
                etag = "\"e-1\"",
                remoteHref = "${oldCol}u-int.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(oldCol, listOf(existing))
            taskRepository.upsertLocalTask(existing.copy(summary = "Edited before move"))
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(oldCol),
                )
            }

            val movedIcs = IcsCodec.exportTasks(listOf(existing.copy(collectionId = newCol, summary = "Original")))
            val updatedIcs = IcsCodec.exportTasks(listOf(existing.copy(collectionId = newCol, summary = "Edited before move", etag = "\"e-2\"")))
            val movedReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-int.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-1"</D:getetag><C:calendar-data><![CDATA[$movedIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val updatedReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-int.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-2"</D:getetag><C:calendar-data><![CDATA[$updatedIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PUT" -> MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/u-int.ics").build()
                    "REPORT" -> {
                        if (request.target == "/old/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                        } else {
                            MockResponse.Builder().code(207).body(movedReport).build()
                        }
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            val crashingRepo = object : org.aralozkaya.weardo.shared.data.repository.TaskRepository by taskRepository {
                override suspend fun migrateCollectionUrls(
                    migrations: List<org.aralozkaya.weardo.shared.data.repository.CollectionMigration>,
                ) {
                    throw RuntimeException("Simulated crash before Room migration")
                }
            }
            val crashingCoordinator = DefaultSyncCoordinator(
                taskRepository = crashingRepo,
                settingsRepository = settingsRepository,
                calDavClient = calDavClient,
                ioDispatcher = testDispatcher,
            )

            val firstOutcome = crashingCoordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(newCol)
            assertThat(settingsRepository.getPendingCollectionMoves().map { it.oldUrl to it.newUrl }).containsExactly(
                oldCol to newCol,
            )
            assertThat(taskRepository.getTask("int-move")?.collectionId).isEqualTo(oldCol)

            // Sync #2: /old/tasks/ no longer redirects (returns 404); replay heals from /new/tasks/.
            val putCompleted = AtomicInteger(0)
            val putTargets = CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> {
                        if (request.target == "/new/tasks/") {
                            val body = if (putCompleted.get() > 0) updatedReport else movedReport
                            MockResponse.Builder().code(207).body(body).build()
                        } else {
                            MockResponse.Builder().code(404).build()
                        }
                    }
                    "PUT" -> {
                        putTargets += request.target
                        putCompleted.incrementAndGet()
                        MockResponse.Builder().code(204).addHeader("ETag", "\"e-2\"").build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            val secondOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(secondOutcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(settingsRepository.getPendingCollectionMoves()).isEmpty()
            assertThat(putTargets).isEmpty()
            val migrated = taskRepository.getTask("int-move")!!
            assertThat(migrated.collectionId).isEqualTo(newCol)
            assertThat(migrated.syncState).isEqualTo(SyncState.CONFLICT)

            val resolved = coordinator.resolveConflictKeepLocal("int-move")
            assertThat(resolved).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/new/tasks/u-int.ics")
            assertThat(taskRepository.getTask("int-move")?.etag).isEqualTo("\"e-2\"")
            assertThat(taskRepository.getTask("int-move")?.syncState).isEqualTo(SyncState.SYNCED)
        }

    @Test
    fun directCalDav_acceptServer_editDuringPendingMoveReplay_preservesPreReplayPreconditionsAndRejects() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            val original = TodoTask(
                id = "accept-race",
                uid = "u-accept-race",
                collectionId = oldCol,
                summary = "Server V1",
                etag = "\"e-1\"",
                remoteHref = "${oldCol}u-accept-race.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(oldCol, listOf(original))
            taskRepository.upsertLocalTask(original.copy(summary = "Local V1"))
            taskRepository.markMutationConflict(original.id, "412 conflict")
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(oldCol),
                )
            }
            settingsRepository.commitCollectionMove(
                oldUrl = oldCol,
                newUrl = newCol,
                canApply = { true },
                transform = { it.copy(selectedCollectionUrls = listOf(newCol)) },
            )

            val otherEtagIcs = IcsCodec.exportTasks(
                listOf(original.copy(collectionId = newCol, summary = "Server V2", etag = "\"e-other\"")),
            )
            val otherEtagReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-accept-race.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-other"</D:getetag><C:calendar-data><![CDATA[$otherEtagIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val started = CountDownLatch(1)
            val resume = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> {
                        if (request.target == "/new/tasks/") {
                            started.countDown()
                            check(resume.await(10, TimeUnit.SECONDS))
                            MockResponse.Builder().code(207).body(otherEtagReport).build()
                        } else {
                            MockResponse.Builder().code(404).build()
                        }
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            val call = async(Dispatchers.Default) { coordinator.resolveConflictAcceptServer(original.id) }
            kotlinx.coroutines.withContext(Dispatchers.Default) {
                try {
                    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
                    val latest = taskRepository.getTask(original.id)!!
                    taskRepository.upsertLocalTask(latest.copy(summary = "User V2 edit"))
                } finally {
                    resume.countDown()
                }
            }

            val outcome = call.await()
            assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((outcome as SyncOutcome.Failure).retryable).isTrue()
            assertThat(taskRepository.getTask(original.id)?.summary).isEqualTo("User V2 edit")
        }

    @Test
    fun directCalDav_emptySelection_interruptedMigration_recoversCachedDirectoryViaMoveJournal() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            val existing = TodoTask(
                id = "auto-move",
                uid = "u-auto",
                collectionId = oldCol,
                summary = "Original",
                etag = "\"e-1\"",
                remoteHref = "${oldCol}u-auto.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(oldCol, listOf(existing))
            taskRepository.upsertLocalTask(existing.copy(summary = "Edited auto"))
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = emptyList(),
                )
            }
            settingsRepository.saveDirectories(
                listOf(CalDavDirectory(oldCol, "Old Auto", setOf("VTODO"), supportsVTodo = true)),
            )

            val movedIcs = IcsCodec.exportTasks(listOf(existing.copy(collectionId = newCol, summary = "Original")))
            val updatedIcs = IcsCodec.exportTasks(listOf(existing.copy(collectionId = newCol, summary = "Edited auto", etag = "\"e-2\"")))
            val movedReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-auto.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-1"</D:getetag><C:calendar-data><![CDATA[$movedIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val updatedReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-auto.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-2"</D:getetag><C:calendar-data><![CDATA[$updatedIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PUT" -> MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/u-auto.ics").build()
                    "REPORT" -> {
                        if (request.target == "/old/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                        } else {
                            MockResponse.Builder().code(207).body(movedReport).build()
                        }
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }
            val crashingRepo = object : org.aralozkaya.weardo.shared.data.repository.TaskRepository by taskRepository {
                override suspend fun migrateCollectionUrls(
                    migrations: List<org.aralozkaya.weardo.shared.data.repository.CollectionMigration>,
                ) {
                    throw RuntimeException("Simulated crash before Room migration")
                }
            }
            val crashingCoordinator = DefaultSyncCoordinator(
                taskRepository = crashingRepo,
                settingsRepository = settingsRepository,
                calDavClient = calDavClient,
                ioDispatcher = testDispatcher,
            )

            assertThat(crashingCoordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).isEmpty()
            assertThat(settingsRepository.getPendingCollectionMoves().map { it.oldUrl to it.newUrl }).containsExactly(
                oldCol to newCol,
            )

            // Sync #2: /old/tasks/ returns 404; empty-selection path resolves cached directory via move journal.
            val putCompleted = AtomicInteger(0)
            val putTargets = CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> {
                        if (request.target == "/new/tasks/") {
                            val body = if (putCompleted.get() > 0) updatedReport else movedReport
                            MockResponse.Builder().code(207).body(body).build()
                        } else {
                            MockResponse.Builder().code(404).build()
                        }
                    }
                    "PUT" -> {
                        putTargets += request.target
                        putCompleted.incrementAndGet()
                        MockResponse.Builder().code(204).addHeader("ETag", "\"e-2\"").build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(settingsRepository.getPendingCollectionMoves()).isEmpty()
            assertThat(putTargets).isEmpty()
            assertThat(settingsRepository.observeDirectories().first().map { it.url }).containsExactly(newCol)
            assertThat(taskRepository.getTask("auto-move")?.collectionId).isEqualTo(newCol)
            assertThat(taskRepository.getTask("auto-move")?.syncState).isEqualTo(SyncState.CONFLICT)

            assertThat(coordinator.resolveConflictKeepLocal("auto-move")).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/new/tasks/u-auto.ics")
            assertThat(taskRepository.getTask("auto-move")?.etag).isEqualTo("\"e-2\"")
        }

    @Test
    fun directCalDav_chainedRedirectDuringReplay_keepsOriginalSourceRecoverableAfterCrash() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colA = server.url("/a/tasks/").toString()
            val colB = server.url("/b/tasks/").toString()
            val colC = server.url("/c/tasks/").toString()
            val existing = TodoTask(
                id = "chain-move",
                uid = "u-chain",
                collectionId = colA,
                summary = "Original",
                etag = "\"e-1\"",
                remoteHref = "${colA}u-chain.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(colA, listOf(existing))
            taskRepository.upsertLocalTask(existing.copy(summary = "Edited across chain"))
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colA),
                )
            }
            // Simulate interrupted A -> B move (selection already updated to B, Room still in A).
            settingsRepository.commitCollectionMove(
                oldUrl = colA,
                newUrl = colB,
                canApply = { true },
                transform = { it.copy(selectedCollectionUrls = listOf(colB)) },
            )

            val movedCIcs = IcsCodec.exportTasks(listOf(existing.copy(collectionId = colC, summary = "Original")))
            val updatedCIcs = IcsCodec.exportTasks(listOf(existing.copy(collectionId = colC, summary = "Edited across chain", etag = "\"e-2\"")))
            val movedCReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-chain.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-1"</D:getetag><C:calendar-data><![CDATA[$movedCIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val updatedCReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-chain.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-2"</D:getetag><C:calendar-data><![CDATA[$updatedCIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()

            // Sync #2: replay REPORT B -> 301 C -> 207; allow B->C migration, crash before A->C migration.
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> when (request.target) {
                        "/b/tasks/" -> MockResponse.Builder().code(301).addHeader("Location", "/c/tasks/").build()
                        "/c/tasks/" -> MockResponse.Builder().code(207).body(movedCReport).build()
                        else -> MockResponse.Builder().code(404).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }
            val partialCrashRepo = object : org.aralozkaya.weardo.shared.data.repository.TaskRepository by taskRepository {
                override suspend fun migrateCollectionUrls(
                    migrations: List<org.aralozkaya.weardo.shared.data.repository.CollectionMigration>,
                ) {
                    if (migrations.any { it.oldCollectionId == colA }) {
                        throw RuntimeException("Crash before A->C migration")
                    }
                    taskRepository.migrateCollectionUrls(migrations)
                }
            }
            val partialCrashCoordinator = DefaultSyncCoordinator(
                taskRepository = partialCrashRepo,
                settingsRepository = settingsRepository,
                calDavClient = calDavClient,
                ioDispatcher = testDispatcher,
            )

            assertThat(partialCrashCoordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(colC)
            assertThat(settingsRepository.getPendingCollectionMoves().map { it.oldUrl to it.newUrl }).contains(
                colA to colC,
            )

            // Sync #3: both A and B return 404; composed A -> C move recovers cleanly from C.
            val putCompleted = AtomicInteger(0)
            val putTargets = CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> {
                        if (request.target == "/c/tasks/") {
                            val body = if (putCompleted.get() > 0) updatedCReport else movedCReport
                            MockResponse.Builder().code(207).body(body).build()
                        } else {
                            MockResponse.Builder().code(404).build()
                        }
                    }
                    "PUT" -> {
                        putTargets += request.target
                        putCompleted.incrementAndGet()
                        MockResponse.Builder().code(204).addHeader("ETag", "\"e-2\"").build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(settingsRepository.getPendingCollectionMoves()).isEmpty()
            assertThat(putTargets).isEmpty()
            assertThat(taskRepository.getTask("chain-move")?.collectionId).isEqualTo(colC)
            assertThat(taskRepository.getTask("chain-move")?.syncState).isEqualTo(SyncState.CONFLICT)

            assertThat(coordinator.resolveConflictKeepLocal("chain-move")).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/c/tasks/u-chain.ics")
            val finalTask = taskRepository.getTask("chain-move")!!
            assertThat(finalTask.collectionId).isEqualTo(colC)
            assertThat(finalTask.etag).isEqualTo("\"e-2\"")
            assertThat(finalTask.syncState).isEqualTo(SyncState.SYNCED)
        }

    @Test
    fun directCalDav_retriedStagedCreateRejectedWith412_preservesStagingMarker() = runTest(testDispatcher) {
        val server = serverRule.server
        val colUrl = server.url("/dav/tasks/").toString()
        settingsRepository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = server.url("/dav/").toString(),
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(colUrl),
            )
        }
        val draft = taskRepository.upsertLocalTask(
            TodoTask(id = "retry-412", uid = "retry-412", collectionId = "local", summary = "Uncertain prior create"),
        )
        val seq = taskRepository.getPendingOperations().single { it.taskId == draft.id }.seqId
        val stagedHref = "${colUrl}retry-412.ics"
        assertThat(taskRepository.stagePendingCreate(draft.id, seq, colUrl, stagedHref)).isTrue()

        server.enqueue(MockResponse.Builder().code(412).build())
        server.enqueue(MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build())

        val outcome = coordinator.syncNow(SyncTrigger.PERIODIC)
        assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
        assertThat(taskRepository.getTask(draft.id)?.syncState).isEqualTo(SyncState.CONFLICT)
        assertThat(taskRepository.getPendingOperations().single().attemptedCreateHref).isEqualTo(stagedHref)

        // Deleting the draft after an uncertain retry must keep a DELETE tombstone rather than dropping locally.
        taskRepository.deleteLocalTask(draft.id)
        val cleanup = taskRepository.getPendingOperations().single { it.taskId == draft.id }
        assertThat(cleanup.operation).isEqualTo(MutationOperation.DELETE)
        assertThat(cleanup.collectionId).isEqualTo(colUrl)
        assertThat(cleanup.remoteHref).isEqualTo(stagedHref)
    }

    @Test
    fun directCalDav_keepLocal_discoversCalendarMoveWithDirtyDestinationCollision_abortsWithoutRemoteWrite() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            val oldTask = TodoTask(
                id = "kl-old",
                uid = "u-kl-dup",
                collectionId = oldCol,
                summary = "Server V1",
                etag = "\"e-1\"",
                remoteHref = "${oldCol}u-kl-dup.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(oldCol, listOf(oldTask))
            taskRepository.upsertLocalTask(oldTask.copy(summary = "Old dirty conflict edit"))
            taskRepository.markMutationConflict(oldTask.id, "412 conflict")

            // A different dirty local task with the same UID already lives in the destination calendar.
            val destDirty = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "kl-dest",
                    uid = "u-kl-dup",
                    collectionId = newCol,
                    summary = "Destination dirty edit",
                ),
            )

            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(oldCol),
                )
            }

            val movedIcs = IcsCodec.exportTasks(
                listOf(oldTask.copy(collectionId = newCol, summary = "Server V1")),
            )
            val movedReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-kl-dup.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-1"</D:getetag><C:calendar-data><![CDATA[$movedIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val writeMethods = CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "PUT" || request.method == "DELETE") {
                        writeMethods += "${request.method} ${request.target}"
                    }
                    return when (request.method) {
                        "REPORT" -> when (request.target) {
                            "/old/tasks/" -> MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                            "/new/tasks/" -> MockResponse.Builder().code(207).body(movedReport).build()
                            else -> MockResponse.Builder().code(404).build()
                        }
                        else -> MockResponse.Builder().code(404).build()
                    }
                }
            }

            val outcome = coordinator.resolveConflictKeepLocal(oldTask.id)
            assertThat(outcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((outcome as SyncOutcome.Failure).retryable).isFalse()
            assertThat(writeMethods).isEmpty()

            val preservedOld = taskRepository.getTask(oldTask.id)!!
            assertThat(preservedOld.collectionId).isEqualTo(oldCol)
            assertThat(preservedOld.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(preservedOld.summary).isEqualTo("Old dirty conflict edit")
            assertThat(taskRepository.getPendingOperations().single { it.taskId == oldTask.id }.collectionId).isEqualTo(oldCol)

            val preservedDest = taskRepository.getTask(destDirty.id)!!
            assertThat(preservedDest.collectionId).isEqualTo(newCol)
            assertThat(preservedDest.summary).isEqualTo("Destination dirty edit")
            assertThat(taskRepository.getPendingOperations().any { it.taskId == destDirty.id }).isTrue()
        }

    @Test
    fun directCalDav_replayPendingMoves_cyclicSwapWithFeeders_migratesEachSourceToItsIntendedDestination() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colP = server.url("/p/tasks/").toString()
            val colQ = server.url("/q/tasks/").toString()
            val colR = server.url("/r/tasks/").toString()
            val colS = server.url("/s/tasks/").toString()

            val taskP = TodoTask(id = "cyc-p", uid = "u-cyc-p", collectionId = colP, summary = "P", etag = "\"ep-1\"", remoteHref = "${colP}p.ics")
            val taskQ = TodoTask(id = "cyc-q", uid = "u-cyc-q", collectionId = colQ, summary = "Q", etag = "\"eq-1\"", remoteHref = "${colQ}q.ics")
            val taskR = TodoTask(id = "cyc-r", uid = "u-cyc-r", collectionId = colR, summary = "R", etag = "\"er-1\"", remoteHref = "${colR}r.ics")
            val taskS = TodoTask(id = "cyc-s", uid = "u-cyc-s", collectionId = colS, summary = "S", etag = "\"es-1\"", remoteHref = "${colS}s.ics")
            taskRepository.applyRemoteSyncResult(colP, listOf(taskP))
            taskRepository.applyRemoteSyncResult(colQ, listOf(taskQ))
            taskRepository.applyRemoteSyncResult(colR, listOf(taskR))
            taskRepository.applyRemoteSyncResult(colS, listOf(taskS))
            taskRepository.upsertLocalTask(taskP.copy(summary = "P edited"))
            taskRepository.upsertLocalTask(taskQ.copy(summary = "Q edited"))
            taskRepository.upsertLocalTask(taskR.copy(summary = "R edited"))
            taskRepository.upsertLocalTask(taskS.copy(summary = "S edited"))

            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colP, colR),
                )
            }
            settingsRepository.commitCollectionMove(colP, colQ, canApply = { true }, transform = { it })
            settingsRepository.commitCollectionMove(colR, colS, canApply = { true }, transform = { it })
            settingsRepository.commitCollectionMove(colQ, colR, canApply = { true }, transform = { it })
            settingsRepository.commitCollectionMove(colS, colP, canApply = { true }, transform = { it })

            fun reportFor(tasks: List<TodoTask>): String {
                val responses = tasks.joinToString("\n") { t ->
                    val ics = IcsCodec.exportTasks(listOf(t))
                    val href = t.remoteHref!!.substringAfterLast('/')
                    """
                  <D:response>
                    <D:href>$href</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>${t.etag}</D:getetag><C:calendar-data><![CDATA[$ics]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                    """.trimIndent()
                }
                return """<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">$responses</D:multistatus>"""
            }

            val putTargets = CopyOnWriteArrayList<String>()
            val rPutTargets = mutableSetOf<String>()
            val pPutTargets = mutableSetOf<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PUT" -> {
                        putTargets += request.target
                        when {
                            request.target.startsWith("/r/tasks/") -> synchronized(rPutTargets) { rPutTargets += request.target }
                            request.target.startsWith("/p/tasks/") -> synchronized(pPutTargets) { pPutTargets += request.target }
                        }
                        MockResponse.Builder().code(204).addHeader("ETag", "\"updated\"").build()
                    }
                    "REPORT" -> when (request.target) {
                        "/r/tasks/" -> {
                            val rTasks = listOf(
                                taskP.copy(
                                    collectionId = colR,
                                    remoteHref = "${colR}p.ics",
                                    etag = if ("/r/tasks/p.ics" in synchronized(rPutTargets) { rPutTargets.toSet() }) "\"updated\"" else taskP.etag,
                                ),
                                taskQ.copy(
                                    collectionId = colR,
                                    remoteHref = "${colR}q.ics",
                                    etag = if ("/r/tasks/q.ics" in synchronized(rPutTargets) { rPutTargets.toSet() }) "\"updated\"" else taskQ.etag,
                                ),
                            )
                            MockResponse.Builder().code(207).body(reportFor(rTasks)).build()
                        }
                        "/p/tasks/" -> {
                            val pTasks = listOf(
                                taskR.copy(
                                    collectionId = colP,
                                    remoteHref = "${colP}r.ics",
                                    etag = if ("/p/tasks/r.ics" in synchronized(pPutTargets) { pPutTargets.toSet() }) "\"updated\"" else taskR.etag,
                                ),
                                taskS.copy(
                                    collectionId = colP,
                                    remoteHref = "${colP}s.ics",
                                    etag = if ("/p/tasks/s.ics" in synchronized(pPutTargets) { pPutTargets.toSet() }) "\"updated\"" else taskS.etag,
                                ),
                            )
                            MockResponse.Builder().code(207).body(reportFor(pTasks)).build()
                        }
                        else -> MockResponse.Builder().code(404).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            val outcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(settingsRepository.getPendingCollectionMoves()).isEmpty()
            assertThat(putTargets).isEmpty()
            assertThat(taskRepository.getTask("cyc-p")?.collectionId).isEqualTo(colR)
            assertThat(taskRepository.getTask("cyc-q")?.collectionId).isEqualTo(colR)
            assertThat(taskRepository.getTask("cyc-r")?.collectionId).isEqualTo(colP)
            assertThat(taskRepository.getTask("cyc-s")?.collectionId).isEqualTo(colP)
            for (id in listOf("cyc-p", "cyc-q", "cyc-r", "cyc-s")) {
                assertThat(taskRepository.getTask(id)?.syncState).isEqualTo(SyncState.CONFLICT)
                assertThat(coordinator.resolveConflictKeepLocal(id)).isInstanceOf(SyncOutcome.Success::class.java)
            }
            assertThat(putTargets).containsExactly(
                "/r/tasks/p.ics",
                "/r/tasks/q.ics",
                "/p/tasks/r.ics",
                "/p/tasks/s.ics",
            )
        }

    @Test
    fun directCalDav_replayPendingMoves_nestedRedirectRefreshesMoveGraphForRemainingEntries() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colA = server.url("/a/tasks/").toString()
            val colB = server.url("/b/tasks/").toString()
            val colC = server.url("/c/tasks/").toString()
            val colD = server.url("/d/tasks/").toString()
            val colX = server.url("/x/tasks/").toString()
            val colY = server.url("/y/tasks/").toString()

            val taskB = TodoTask(
                id = "refresh-b",
                uid = "u-refresh-b",
                collectionId = colB,
                summary = "Original B",
                etag = "\"eb-1\"",
                remoteHref = "${colB}u-refresh-b.ics",
            )
            taskRepository.applyRemoteSyncResult(colB, listOf(taskB))
            taskRepository.upsertLocalTask(taskB.copy(summary = "Edited B"))

            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colC),
                )
            }
            // Journal has A->C, B->C, plus a deselected X->Y that must stay untouched.
            settingsRepository.commitCollectionMove(colA, colC, canApply = { true }, transform = { it })
            settingsRepository.commitCollectionMove(colB, colC, canApply = { true }, transform = { it })
            settingsRepository.commitCollectionMove(colX, colY, canApply = { true }, transform = { it })

            val movedDIcs = IcsCodec.exportTasks(listOf(taskB.copy(collectionId = colD, remoteHref = "${colD}u-refresh-b.ics")))
            val updatedDIcs = IcsCodec.exportTasks(
                listOf(taskB.copy(collectionId = colD, summary = "Edited B", etag = "\"eb-2\"", remoteHref = "${colD}u-refresh-b.ics")),
            )
            val movedDReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-refresh-b.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"eb-1"</D:getetag><C:calendar-data><![CDATA[$movedDIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val updatedDReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-refresh-b.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"eb-2"</D:getetag><C:calendar-data><![CDATA[$updatedDIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()

            val putTargets = CopyOnWriteArrayList<String>()
            val requestedTargets = CopyOnWriteArrayList<String>()
            val putDone = AtomicInteger(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestedTargets += "${request.method} ${request.target}"
                    return when (request.method) {
                        "REPORT" -> when (request.target) {
                            "/c/tasks/" -> MockResponse.Builder().code(301).addHeader("Location", "/d/tasks/").build()
                            "/d/tasks/" -> {
                                val body = if (putDone.get() > 0) updatedDReport else movedDReport
                                MockResponse.Builder().code(207).body(body).build()
                            }
                            else -> MockResponse.Builder().code(404).build()
                        }
                        "PUT" -> {
                            putTargets += request.target
                            putDone.incrementAndGet()
                            MockResponse.Builder().code(204).addHeader("ETag", "\"eb-2\"").build()
                        }
                        else -> MockResponse.Builder().code(404).build()
                    }
                }
            }

            val outcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(putTargets).isEmpty()
            assertThat(requestedTargets.none { it.contains("/y/tasks/") }).isTrue()
            val migratedB = taskRepository.getTask("refresh-b")!!
            assertThat(migratedB.collectionId).isEqualTo(colD)
            assertThat(migratedB.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(colD)
            assertThat(settingsRepository.getPendingCollectionMoves().map { it.oldUrl to it.newUrl }).containsExactly(
                colX to colY,
            )
            assertThat(coordinator.resolveConflictKeepLocal("refresh-b")).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/d/tasks/u-refresh-b.ics")
            assertThat(taskRepository.getTask("refresh-b")?.etag).isEqualTo("\"eb-2\"")
            assertThat(taskRepository.getTask("refresh-b")?.syncState).isEqualTo(SyncState.SYNCED)
        }

    @Test
    fun directCalDav_unstagedCreateOnMovedCalendar_becomesConflictAndDoesNotAutoUpload() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            val draft = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "draft-move",
                    uid = "u-draft-move",
                    collectionId = oldCol,
                    summary = "Unstaged draft on old",
                ),
            )
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(oldCol),
                )
            }
            val putTargets = CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PUT" -> {
                        putTargets += request.target
                        MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/u-draft-move.ics").build()
                    }
                    "REPORT" -> when (request.target) {
                        "/old/tasks/" -> MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                        "/new/tasks/" -> MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build()
                        else -> MockResponse.Builder().code(404).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            val outcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            // Must NOT have been PUT to /new/tasks/ automatically after the redirect!
            assertThat(putTargets.none { it.startsWith("/new/tasks/") }).isTrue()
            val after = taskRepository.getTask(draft.id)!!
            assertThat(after.syncState).isEqualTo(SyncState.CONFLICT)
        }

    @Test
    fun directCalDav_collidingDirtyTaskAfterRedirect_remainsResolvableOnceDestinationCleared() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            val srcTask = TodoTask(
                id = "coll-src",
                uid = "u-coll-res",
                collectionId = oldCol,
                summary = "Server V1",
                etag = "\"e-1\"",
                remoteHref = "${oldCol}u-coll-res.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(oldCol, listOf(srcTask))
            taskRepository.upsertLocalTask(srcTask.copy(summary = "Old dirty edit"))
            taskRepository.markMutationConflict(srcTask.id, "412 conflict")

            val dstDirty = taskRepository.upsertLocalTask(
                TodoTask(
                    id = "coll-dst",
                    uid = "u-coll-res",
                    collectionId = newCol,
                    summary = "Dest dirty edit",
                ),
            )
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(oldCol),
                )
            }
            val movedIcs = IcsCodec.exportTasks(listOf(srcTask.copy(collectionId = newCol, remoteHref = "${newCol}u-coll-res.ics")))
            val updatedIcs = IcsCodec.exportTasks(
                listOf(srcTask.copy(collectionId = newCol, summary = "Old dirty edit", etag = "\"e-2\"", remoteHref = "${newCol}u-coll-res.ics")),
            )
            val movedReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-coll-res.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-1"</D:getetag><C:calendar-data><![CDATA[$movedIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val updatedReport = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>u-coll-res.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-2"</D:getetag><C:calendar-data><![CDATA[$updatedIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()

            val putTargets = CopyOnWriteArrayList<String>()
            val putDone = AtomicInteger(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> when (request.target) {
                        "/old/tasks/" -> MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                        "/new/tasks/" -> MockResponse.Builder().code(207).body(if (putDone.get() > 0) updatedReport else movedReport).build()
                        else -> MockResponse.Builder().code(404).build()
                    }
                    "PUT" -> {
                        putTargets += request.target
                        putDone.incrementAndGet()
                        MockResponse.Builder().code(204).addHeader("ETag", "\"e-2\"").build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // First Keep Local discovers redirect, records deferred migration, and refuses write while dstDirty exists.
            val blocked = coordinator.resolveConflictKeepLocal(srcTask.id)
            assertThat(blocked).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((blocked as SyncOutcome.Failure).retryable).isFalse()
            assertThat(putTargets).isEmpty()
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(newCol)
            assertThat(taskRepository.getDeferredCollectionMigration(srcTask.id)?.newCollectionId).isEqualTo(newCol)

            // Resolve destination dirty task so it becomes SYNCED.
            val dstOp = taskRepository.getPendingOperations().single { it.taskId == dstDirty.id }
            taskRepository.markMutationSynced(dstDirty.id, newEtag = "\"e-1\"", expectedMutationSeqId = dstOp.seqId)

            // Even though oldCol is no longer in selectedCollectionUrls, Keep Local MUST now resolve cleanly!
            val resolved = coordinator.resolveConflictKeepLocal(srcTask.id)
            assertThat(resolved).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/new/tasks/u-coll-res.ics")
            assertThat(taskRepository.getDeferredCollectionMigration(srcTask.id)).isNull()
            val finalTask = taskRepository.getTask(srcTask.id)!!
            assertThat(finalTask.collectionId).isEqualTo(newCol)
            assertThat(finalTask.syncState).isEqualTo(SyncState.SYNCED)
        }

    @Test
    fun directCalDav_cyclicReplayCrashAfterRoomCommit_doesNotSwapBackOnNextSync() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colP = server.url("/p/tasks/").toString()
            val colR = server.url("/r/tasks/").toString()
            val taskP = TodoTask(id = "crr-p", uid = "u-crr-p", collectionId = colP, summary = "P", etag = "\"ep-1\"", remoteHref = "${colP}p.ics")
            val taskR = TodoTask(id = "crr-r", uid = "u-crr-r", collectionId = colR, summary = "R", etag = "\"er-1\"", remoteHref = "${colR}r.ics")
            taskRepository.applyRemoteSyncResult(colP, listOf(taskP))
            taskRepository.applyRemoteSyncResult(colR, listOf(taskR))
            taskRepository.upsertLocalTask(taskP.copy(summary = "P edited"))
            taskRepository.upsertLocalTask(taskR.copy(summary = "R edited"))
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colP, colR),
                )
            }
            settingsRepository.saveDirectories(
                listOf(
                    CalDavDirectory(colP, "Cal P", setOf("VTODO"), supportsVTodo = true),
                    CalDavDirectory(colR, "Cal R", setOf("VTODO"), supportsVTodo = true),
                ),
            )
            // Seed a cyclic move journal P -> R, R -> P via intermediate Q and S.
            val colQ = server.url("/q/tasks/").toString()
            val colS = server.url("/s/tasks/").toString()
            settingsRepository.commitCollectionMove(colP, colQ, canApply = { true }, transform = { it })
            settingsRepository.commitCollectionMove(colR, colS, canApply = { true }, transform = { it })
            settingsRepository.commitCollectionMove(colQ, colR, canApply = { true }, transform = { it })
            settingsRepository.commitCollectionMove(colS, colP, canApply = { true }, transform = { it })

            fun reportFor(t: TodoTask): String {
                val ics = IcsCodec.exportTasks(listOf(t))
                val href = t.remoteHref!!.substringAfterLast('/')
                return """<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav"><D:response><D:href>$href</D:href><D:propstat><D:prop><D:getetag>${t.etag}</D:getetag><C:calendar-data><![CDATA[$ics]]></C:calendar-data></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>"""
            }

            val putTargets = CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PUT" -> {
                        putTargets += request.target
                        MockResponse.Builder().code(204).addHeader("ETag", "\"updated\"").build()
                    }
                    "REPORT" -> when (request.target) {
                        "/r/tasks/" -> MockResponse.Builder().code(207).body(
                            reportFor(taskP.copy(collectionId = colR, remoteHref = "${colR}p.ics", etag = if ("/r/tasks/p.ics" in putTargets) "\"updated\"" else taskP.etag)),
                        ).build()
                        "/p/tasks/" -> MockResponse.Builder().code(207).body(
                            reportFor(taskR.copy(collectionId = colP, remoteHref = "${colP}r.ics", etag = if ("/p/tasks/r.ics" in putTargets) "\"updated\"" else taskR.etag)),
                        ).build()
                        else -> MockResponse.Builder().code(404).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // Crash right before clearing the pending-move journal (after Room commit already succeeded!).
            val crashOnClearSettings = object : org.aralozkaya.weardo.shared.data.repository.SettingsRepository by settingsRepository {
                override suspend fun clearPendingCollectionMoves(
                    moves: List<org.aralozkaya.weardo.shared.data.repository.PendingCollectionMove>,
                ) {
                    throw RuntimeException("Simulated crash before clearing move journal")
                }
            }
            val crashingCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = crashOnClearSettings,
                calDavClient = calDavClient,
                ioDispatcher = testDispatcher,
            )
            assertThat(crashingCoordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat(settingsRepository.getPendingCollectionMoves()).isNotEmpty()
            assertThat(taskRepository.getTask("crr-p")?.collectionId).isEqualTo(colR)
            assertThat(taskRepository.getTask("crr-r")?.collectionId).isEqualTo(colP)

            // Retry sync MUST recognize applied moveIds, NOT swap rows back, clear journal, and NOT auto-PUT.
            val retryOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(retryOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(settingsRepository.getPendingCollectionMoves()).isEmpty()
            assertThat(taskRepository.getTask("crr-p")?.collectionId).isEqualTo(colR)
            assertThat(taskRepository.getTask("crr-r")?.collectionId).isEqualTo(colP)
            assertThat(putTargets).isEmpty()
            assertThat(coordinator.resolveConflictKeepLocal("crr-p")).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(coordinator.resolveConflictKeepLocal("crr-r")).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/r/tasks/p.ics", "/p/tasks/r.ics")
        }

    @Test
    fun directCalDav_directorySaveSkippedDueToConcurrentConfigChange_keepsJournalAndRecoversOnRetry() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            val existing = TodoTask(
                id = "dir-skip",
                uid = "u-dir-skip",
                collectionId = oldCol,
                summary = "Original",
                etag = "\"e-1\"",
                remoteHref = "${oldCol}u-dir-skip.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(oldCol, listOf(existing))
            taskRepository.upsertLocalTask(existing.copy(summary = "Edited"))
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = emptyList(),
                )
            }
            settingsRepository.saveDirectories(
                listOf(CalDavDirectory(oldCol, "Old", setOf("VTODO"), supportsVTodo = true)),
            )
            settingsRepository.commitCollectionMove(oldCol, newCol, canApply = { true }, transform = { it })

            val movedIcs = IcsCodec.exportTasks(listOf(existing.copy(collectionId = newCol, remoteHref = "${newCol}u-dir-skip.ics")))
            val updatedIcs = IcsCodec.exportTasks(
                listOf(existing.copy(collectionId = newCol, summary = "Edited", etag = "\"e-2\"", remoteHref = "${newCol}u-dir-skip.ics")),
            )
            val putDone = AtomicInteger(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> when (request.target) {
                        "/new/tasks/" -> {
                            val ics = if (putDone.get() > 0) updatedIcs else movedIcs
                            val etag = if (putDone.get() > 0) "\"e-2\"" else "\"e-1\""
                            val body = """<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav"><D:response><D:href>u-dir-skip.ics</D:href><D:propstat><D:prop><D:getetag>$etag</D:getetag><C:calendar-data><![CDATA[$ics]]></C:calendar-data></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>"""
                            MockResponse.Builder().code(207).body(body).build()
                        }
                        else -> MockResponse.Builder().code(404).build()
                    }
                    "PUT" -> {
                        putDone.incrementAndGet()
                        MockResponse.Builder().code(204).addHeader("ETag", "\"e-2\"").build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // Simulate concurrent config change making saveDirectoriesFor return false on first attempt.
            val skipDirSettings = object : org.aralozkaya.weardo.shared.data.repository.SettingsRepository by settingsRepository {
                override suspend fun saveDirectoriesFor(
                    config: SyncConfig,
                    directories: List<CalDavDirectory>,
                    appliedMoveIds: Collection<String>,
                ): Boolean = false
            }
            val firstCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = skipDirSettings,
                calDavClient = calDavClient,
                ioDispatcher = testDispatcher,
            )
            val first = firstCoordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(first).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((first as SyncOutcome.Failure).retryable).isTrue()
            // Move journal MUST be retained and directory cache still holds oldCol.
            assertThat(settingsRepository.getPendingCollectionMoves().map { it.oldUrl to it.newUrl })
                .containsExactly(oldCol to newCol)
            assertThat(settingsRepository.observeDirectories().first().map { it.url }).containsExactly(oldCol)

            // Retry with normal settings: finishes directory cache update without re-running migration, clears journal.
            var migrationCalls = 0
            val countingRepo = object : org.aralozkaya.weardo.shared.data.repository.TaskRepository by taskRepository {
                override suspend fun migrateCollectionUrls(
                    migrations: List<org.aralozkaya.weardo.shared.data.repository.CollectionMigration>,
                ) {
                    migrationCalls++
                    taskRepository.migrateCollectionUrls(migrations)
                }
            }
            val retryCoordinator = DefaultSyncCoordinator(
                taskRepository = countingRepo,
                settingsRepository = settingsRepository,
                calDavClient = calDavClient,
                ioDispatcher = testDispatcher,
            )
            val second = retryCoordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(second).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(migrationCalls).isEqualTo(0)
            assertThat(settingsRepository.observeDirectories().first().map { it.url }).containsExactly(newCol)
            assertThat(settingsRepository.getPendingCollectionMoves()).isEmpty()
            assertThat(taskRepository.getTask("dir-skip")?.collectionId).isEqualTo(newCol)
            assertThat(taskRepository.getTask("dir-skip")?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(coordinator.resolveConflictKeepLocal("dir-skip")).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(taskRepository.getTask("dir-skip")?.syncState).isEqualTo(SyncState.SYNCED)
        }

    @Test
    fun directCalDav_keepLocal_onRedirectWithoutCollision_persistsMoveAndRequiresConfirmationBeforeWriting() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            val task = TodoTask(
                id = "kl-redir-confirm",
                uid = "u-kl-redir",
                collectionId = oldCol,
                summary = "Server V1",
                etag = "\"e-1\"",
                remoteHref = "${oldCol}u-kl-redir.ics",
                syncState = SyncState.SYNCED,
            )
            taskRepository.applyRemoteSyncResult(oldCol, listOf(task))
            taskRepository.upsertLocalTask(task.copy(summary = "Local edit"))
            taskRepository.markMutationConflict(task.id, "412 conflict")
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(oldCol),
                )
            }
            val movedIcs = IcsCodec.exportTasks(listOf(task.copy(collectionId = newCol, remoteHref = "${newCol}u-kl-redir.ics")))
            val updatedIcs = IcsCodec.exportTasks(
                listOf(task.copy(collectionId = newCol, summary = "Local edit", etag = "\"e-2\"", remoteHref = "${newCol}u-kl-redir.ics")),
            )
            val putTargets = CopyOnWriteArrayList<String>()
            val putDone = AtomicInteger(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> when (request.target) {
                        "/old/tasks/" -> MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                        "/new/tasks/" -> {
                            val ics = if (putDone.get() > 0) updatedIcs else movedIcs
                            val etag = if (putDone.get() > 0) "\"e-2\"" else "\"e-1\""
                            val body = """<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav"><D:response><D:href>u-kl-redir.ics</D:href><D:propstat><D:prop><D:getetag>$etag</D:getetag><C:calendar-data><![CDATA[$ics]]></C:calendar-data></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>"""
                            MockResponse.Builder().code(207).body(body).build()
                        }
                        else -> MockResponse.Builder().code(404).build()
                    }
                    "PUT" -> {
                        putTargets += request.target
                        putDone.incrementAndGet()
                        MockResponse.Builder().code(204).addHeader("ETag", "\"e-2\"").build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // First Keep Local discovers redirect: persists move, keeps CONFLICT, and performs NO remote writes.
            val first = coordinator.resolveConflictKeepLocal(task.id)
            assertThat(first).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((first as SyncOutcome.Failure).retryable).isFalse()
            assertThat(putTargets).isEmpty()
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(newCol)
            assertThat(taskRepository.getTask(task.id)?.collectionId).isEqualTo(newCol)
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.CONFLICT)

            // Explicit retry against the moved calendar succeeds and writes to /new/tasks/.
            val second = coordinator.resolveConflictKeepLocal(task.id)
            assertThat(second).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/new/tasks/u-kl-redir.ics")
            assertThat(taskRepository.getTask(task.id)?.syncState).isEqualTo(SyncState.SYNCED)
        }

    @Test
    fun directCalDav_cyclicReplayCrashAfterDirectorySave_preservesDirectoryNameUrlPairingAndOrder() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colP = server.url("/p/tasks/").toString()
            val colQ = server.url("/q/tasks/").toString()
            val colR = server.url("/r/tasks/").toString()
            val colS = server.url("/s/tasks/").toString()
            val taskP = TodoTask(id = "cdir-p", uid = "u-cdir-p", collectionId = colP, summary = "P", etag = "\"ep-1\"", remoteHref = "${colP}p.ics")
            val taskR = TodoTask(id = "cdir-r", uid = "u-cdir-r", collectionId = colR, summary = "R", etag = "\"er-1\"", remoteHref = "${colR}r.ics")
            taskRepository.applyRemoteSyncResult(colP, listOf(taskP))
            taskRepository.applyRemoteSyncResult(colR, listOf(taskR))
            taskRepository.upsertLocalTask(taskP.copy(summary = "P edited"))
            taskRepository.upsertLocalTask(taskR.copy(summary = "R edited"))
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = emptyList(),
                )
            }
            settingsRepository.saveDirectories(
                listOf(
                    CalDavDirectory(colP, "Cal P", setOf("VTODO"), supportsVTodo = true),
                    CalDavDirectory(colR, "Cal R", setOf("VTODO"), supportsVTodo = true),
                ),
            )
            settingsRepository.commitCollectionMove(colP, colQ, canApply = { true }, transform = { it })
            settingsRepository.commitCollectionMove(colR, colS, canApply = { true }, transform = { it })
            settingsRepository.commitCollectionMove(colQ, colR, canApply = { true }, transform = { it })
            settingsRepository.commitCollectionMove(colS, colP, canApply = { true }, transform = { it })

            fun reportFor(t: TodoTask): String {
                val ics = IcsCodec.exportTasks(listOf(t))
                val href = t.remoteHref!!.substringAfterLast('/')
                return """<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav"><D:response><D:href>$href</D:href><D:propstat><D:prop><D:getetag>${t.etag}</D:getetag><C:calendar-data><![CDATA[$ics]]></C:calendar-data></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>"""
            }

            val putTargets = CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PUT" -> {
                        putTargets += request.target
                        MockResponse.Builder().code(204).addHeader("ETag", "\"updated\"").build()
                    }
                    "REPORT" -> when (request.target) {
                        "/r/tasks/" -> MockResponse.Builder().code(207).body(
                            reportFor(taskP.copy(collectionId = colR, remoteHref = "${colR}p.ics", etag = if ("/r/tasks/p.ics" in putTargets) "\"updated\"" else taskP.etag)),
                        ).build()
                        "/p/tasks/" -> MockResponse.Builder().code(207).body(
                            reportFor(taskR.copy(collectionId = colP, remoteHref = "${colP}r.ics", etag = if ("/p/tasks/r.ics" in putTargets) "\"updated\"" else taskR.etag)),
                        ).build()
                        else -> MockResponse.Builder().code(404).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // Crash AFTER both Room migration AND directory cache save committed (only journal clear fails).
            val crashOnClearSettings = object : org.aralozkaya.weardo.shared.data.repository.SettingsRepository by settingsRepository {
                override suspend fun clearPendingCollectionMoves(
                    moves: List<org.aralozkaya.weardo.shared.data.repository.PendingCollectionMove>,
                ) {
                    throw RuntimeException("Crash after directory save before journal clear")
                }
            }
            val crashingCoordinator = DefaultSyncCoordinator(
                taskRepository = taskRepository,
                settingsRepository = crashOnClearSettings,
                calDavClient = calDavClient,
                ioDispatcher = testDispatcher,
            )
            assertThat(crashingCoordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Failure::class.java)
            val dirsAfterCrash = settingsRepository.observeDirectories().first().associate { it.displayName to it.url }
            assertThat(dirsAfterCrash).containsExactlyEntriesIn(mapOf("Cal P" to colR, "Cal R" to colP))
            assertThat(settingsRepository.getPendingCollectionMoves()).isNotEmpty()

            // Replay MUST NOT swap directory name↔URL pairing back to (Cal P -> P, Cal R -> R) or auto-PUT.
            val retry = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(retry).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(settingsRepository.getPendingCollectionMoves()).isEmpty()
            val dirsAfterReplay = settingsRepository.observeDirectories().first().associate { it.displayName to it.url }
            assertThat(dirsAfterReplay).containsExactlyEntriesIn(mapOf("Cal P" to colR, "Cal R" to colP))
            assertThat(putTargets).isEmpty()
            assertThat(coordinator.resolveConflictKeepLocal("cdir-p")).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(coordinator.resolveConflictKeepLocal("cdir-r")).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/r/tasks/p.ics", "/p/tasks/r.ics")
        }

    @Test
    fun directCalDav_permanent301ReportRedirect_gatesFutureUnassignedLocalCreatesUntilConfirmed() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(oldCol),
                )
            }

            val putTargets = CopyOnWriteArrayList<String>()
            val storedByPath = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> {
                        if (request.target == "/old/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                        } else {
                            val responses = storedByPath.entries.joinToString("\n") { (path, etagAndIcs) ->
                                """
                                <D:response>
                                  <D:href>$path</D:href>
                                  <D:propstat>
                                    <D:prop><D:getetag>${etagAndIcs.first}</D:getetag><C:calendar-data><![CDATA[${etagAndIcs.second}]]></C:calendar-data></D:prop>
                                    <D:status>HTTP/1.1 200 OK</D:status>
                                  </D:propstat>
                                </D:response>
                                """.trimIndent()
                            }
                            MockResponse.Builder()
                                .code(207)
                                .body("""<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">$responses</D:multistatus>""")
                                .build()
                        }
                    }
                    "PUT" -> {
                        putTargets += request.target
                        val etag = "\"e-created-${putTargets.size}\""
                        storedByPath[request.target] = etag to (request.body?.utf8().orEmpty())
                        MockResponse.Builder().code(201).addHeader("ETag", etag).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // Sync #1 accepts permanent redirect oldCol -> newCol and records newCol as unconfirmed.
            val firstOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(newCol)
            assertThat(settingsRepository.getRedirectedCollectionUrls()).containsExactly(newCol)

            // Sync #2: a new unassigned "local" create MUST be held pending & retryable instead of silently PUT to newCol.
            val local1 = taskRepository.upsertLocalTask(
                TodoTask(id = "local-after-301-1", uid = "u-local-301-1", collectionId = "local", summary = "Unassigned 1"),
            )
            val gatedOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(gatedOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((gatedOutcome as SyncOutcome.Failure).retryable).isFalse()
            assertThat(putTargets).isEmpty()
            assertThat(taskRepository.getTask(local1.id)?.syncState).isEqualTo(SyncState.PENDING_CREATE)
            assertThat(taskRepository.getPendingOperations().single { it.taskId == local1.id }.lastError).isNotEmpty()

            // Explicit Keep Local confirmation pushes local1 to newCol.
            val confirmedOutcome = coordinator.resolveConflictKeepLocal(local1.id)
            assertThat(confirmedOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/new/tasks/u-local-301-1.ics")
            assertThat(taskRepository.getTask(local1.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getTask(local1.id)?.collectionId).isEqualTo(newCol)

            // Queue local2 BEFORE confirming newCol so it is held pending; confirmation alone must allow it to sync.
            val local2 = taskRepository.upsertLocalTask(
                TodoTask(id = "local-after-301-2", uid = "u-local-301-2", collectionId = "local", summary = "Unassigned 2"),
            )
            val gatedLocal2 = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(gatedLocal2).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((gatedLocal2 as SyncOutcome.Failure).retryable).isFalse()
            assertThat(putTargets).containsExactly("/new/tasks/u-local-301-1.ics")
            assertThat(taskRepository.getTask(local2.id)?.syncState).isEqualTo(SyncState.PENDING_CREATE)

            settingsRepository.confirmRedirectedCollections(listOf(newCol))
            assertThat(settingsRepository.getRedirectedCollectionUrls()).isEmpty()
            val afterConfirmOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(afterConfirmOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/new/tasks/u-local-301-1.ics", "/new/tasks/u-local-301-2.ics")
            assertThat(taskRepository.getTask(local2.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getTask(local2.id)?.collectionId).isEqualTo(newCol)
        }

    @Test
    fun directCalDav_twoCalendarsWithRedirectedDefault_blocksUnassignedCreatesWithoutSwitchingToSecondCalendar() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colA1 = server.url("/a1/tasks/").toString()
            val colA2 = server.url("/a2/tasks/").toString()
            val colB = server.url("/b/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colA1, colB),
                )
            }

            val putTargets = CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> {
                        if (request.target == "/a1/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/a2/tasks/").build()
                        } else {
                            MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build()
                        }
                    }
                    "PUT" -> {
                        putTargets += request.target
                        MockResponse.Builder().code(201).addHeader("ETag", "\"e-created\"").build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // Sync #1 redirects the default calendar /a1/tasks/ -> /a2/tasks/ while /b/tasks/ remains selected.
            val firstOutcome = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(firstOutcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(colA2, colB).inOrder()
            assertThat(settingsRepository.getRedirectedCollectionUrls()).containsExactly(colA2)

            // Sync #2: unassigned "local" create must NOT silently upload to /b/tasks/.
            val local = taskRepository.upsertLocalTask(
                TodoTask(id = "local-two-cal", uid = "u-local-two-cal", collectionId = "local", summary = "Unassigned"),
            )
            val gatedOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(gatedOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((gatedOutcome as SyncOutcome.Failure).retryable).isFalse()
            assertThat(putTargets).isEmpty()
            val pendingLocal = taskRepository.getTask(local.id)!!
            assertThat(pendingLocal.collectionId).isEqualTo("local")
            assertThat(pendingLocal.syncState).isEqualTo(SyncState.PENDING_CREATE)
        }

    @Test
    fun directCalDav_autoDiscoveryRedirectMarkers_preservedAcrossUnrelatedSettingsUpdates() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val oldCol = server.url("/old/tasks/").toString()
            val newCol = server.url("/new/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = emptyList(),
                )
            }

            val putTargets = CopyOnWriteArrayList<String>()
            val storedByPath = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PROPFIND" -> {
                        if (request.target == "/dav/") {
                            MockResponse.Builder().code(207).body(
                                """
                                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                                  <D:response>
                                    <D:href>/dav/</D:href>
                                    <D:propstat>
                                      <D:prop><C:calendar-home-set><D:href>/dav/home/</D:href></C:calendar-home-set></D:prop>
                                      <D:status>HTTP/1.1 200 OK</D:status>
                                    </D:propstat>
                                  </D:response>
                                </D:multistatus>
                                """.trimIndent(),
                            ).build()
                        } else {
                            MockResponse.Builder().code(207).body(
                                """
                                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                                  <D:response>
                                    <D:href>/old/tasks/</D:href>
                                    <D:propstat>
                                      <D:prop>
                                        <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                                        <D:displayname>Tasks</D:displayname>
                                        <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
                                      </D:prop>
                                      <D:status>HTTP/1.1 200 OK</D:status>
                                    </D:propstat>
                                  </D:response>
                                </D:multistatus>
                                """.trimIndent(),
                            ).build()
                        }
                    }
                    "REPORT" -> {
                        if (request.target == "/old/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                        } else {
                            val responses = storedByPath.entries.joinToString("\n") { (path, etagAndIcs) ->
                                """
                                <D:response>
                                  <D:href>$path</D:href>
                                  <D:propstat>
                                    <D:prop><D:getetag>${etagAndIcs.first}</D:getetag><C:calendar-data><![CDATA[${etagAndIcs.second}]]></C:calendar-data></D:prop>
                                    <D:status>HTTP/1.1 200 OK</D:status>
                                  </D:propstat>
                                </D:response>
                                """.trimIndent()
                            }
                            MockResponse.Builder()
                                .code(207)
                                .body("""<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">$responses</D:multistatus>""")
                                .build()
                        }
                    }
                    "PUT" -> {
                        putTargets += request.target
                        val etag = "\"e-auto-${putTargets.size}\""
                        storedByPath[request.target] = etag to (request.body?.utf8().orEmpty())
                        MockResponse.Builder().code(201).addHeader("ETag", etag).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // Sync #1 discovers oldCol automatically and follows permanent redirect to newCol.
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).isEmpty()
            assertThat(settingsRepository.getRedirectedCollectionUrls()).containsExactly(newCol)

            // Unrelated settings update keeping automatic discovery empty must preserve the redirect marker.
            settingsRepository.updateSyncConfig { it.copy(periodicIntervalMinutes = 60) }
            assertThat(settingsRepository.getRedirectedCollectionUrls()).containsExactly(newCol)

            // Next unassigned "local" create must still be held pending until explicitly confirmed.
            val local = taskRepository.upsertLocalTask(
                TodoTask(id = "local-auto-301", uid = "u-local-auto-301", collectionId = "local", summary = "Auto local"),
            )
            val gatedOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(gatedOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((gatedOutcome as SyncOutcome.Failure).retryable).isFalse()
            assertThat(putTargets).isEmpty()
            assertThat(taskRepository.getTask(local.id)?.syncState).isEqualTo(SyncState.PENDING_CREATE)

            // Explicit confirmation alone unblocks automatic sync to newCol.
            settingsRepository.confirmRedirectedCollections(listOf(newCol))
            val afterConfirm = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(afterConfirm).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/new/tasks/u-local-auto-301.ics")
            assertThat(taskRepository.getTask(local.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getTask(local.id)?.collectionId).isEqualTo(newCol)
        }

    @Test
    fun directCalDav_autoDiscoveryRedirectMarker_retainedAcrossTemporaryExplicitSelectionExcludingMovedCalendar() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val newCol = server.url("/new/tasks/").toString()
            val otherCol = server.url("/other/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = emptyList(),
                )
            }

            val putTargets = CopyOnWriteArrayList<String>()
            val storedByPath = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PROPFIND" -> {
                        if (request.target == "/dav/") {
                            MockResponse.Builder().code(207).body(
                                """
                                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                                  <D:response>
                                    <D:href>/dav/</D:href>
                                    <D:propstat>
                                      <D:prop><C:calendar-home-set><D:href>/dav/home/</D:href></C:calendar-home-set></D:prop>
                                      <D:status>HTTP/1.1 200 OK</D:status>
                                    </D:propstat>
                                  </D:response>
                                </D:multistatus>
                                """.trimIndent(),
                            ).build()
                        } else {
                            MockResponse.Builder().code(207).body(
                                """
                                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                                  <D:response>
                                    <D:href>/old/tasks/</D:href>
                                    <D:propstat>
                                      <D:prop>
                                        <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                                        <D:displayname>Tasks</D:displayname>
                                        <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
                                      </D:prop>
                                      <D:status>HTTP/1.1 200 OK</D:status>
                                    </D:propstat>
                                  </D:response>
                                </D:multistatus>
                                """.trimIndent(),
                            ).build()
                        }
                    }
                    "REPORT" -> {
                        if (request.target == "/old/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/new/tasks/").build()
                        } else {
                            val responses = storedByPath.entries.joinToString("\n") { (path, etagAndIcs) ->
                                """
                                <D:response>
                                  <D:href>$path</D:href>
                                  <D:propstat>
                                    <D:prop><D:getetag>${etagAndIcs.first}</D:getetag><C:calendar-data><![CDATA[${etagAndIcs.second}]]></C:calendar-data></D:prop>
                                    <D:status>HTTP/1.1 200 OK</D:status>
                                  </D:propstat>
                                </D:response>
                                """.trimIndent()
                            }
                            MockResponse.Builder()
                                .code(207)
                                .body("""<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">$responses</D:multistatus>""")
                                .build()
                        }
                    }
                    "PUT" -> {
                        putTargets += request.target
                        val etag = "\"e-ret-${putTargets.size}\""
                        storedByPath[request.target] = etag to (request.body?.utf8().orEmpty())
                        MockResponse.Builder().code(201).addHeader("ETag", etag).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // Auto-discovery follows permanent redirect /old/tasks/ -> /new/tasks/.
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(settingsRepository.getRedirectedCollectionUrls()).containsExactly(newCol)

            // Temporarily select a different explicit calendar omitting newCol, then return to auto-discovery.
            settingsRepository.updateSyncConfig { it.copy(selectedCollectionUrls = listOf(otherCol)) }
            settingsRepository.updateSyncConfig { it.copy(selectedCollectionUrls = emptyList()) }
            assertThat(settingsRepository.getRedirectedCollectionUrls()).containsExactly(newCol)

            // Next unassigned "local" create must still be held pending until explicitly confirmed.
            val local = taskRepository.upsertLocalTask(
                TodoTask(id = "local-ret-301", uid = "u-local-ret-301", collectionId = "local", summary = "Retained marker"),
            )
            val gatedOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(gatedOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((gatedOutcome as SyncOutcome.Failure).retryable).isFalse()
            assertThat(putTargets).isEmpty()
            assertThat(taskRepository.getTask(local.id)?.syncState).isEqualTo(SyncState.PENDING_CREATE)

            settingsRepository.confirmRedirectedCollections(listOf(newCol))
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/new/tasks/u-local-ret-301.ics")
        }

    @Test
    fun directCalDav_twoCalendarsRedirectSortingDefaultAfterSecond_preservesLogicalDefaultAndBlocksUnassignedCreates() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colA = server.url("/a/tasks/").toString()
            val colB = server.url("/b/tasks/").toString()
            val colZ = server.url("/z/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colA, colB),
                )
            }

            val putTargets = CopyOnWriteArrayList<String>()
            val storedByPath = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> {
                        if (request.target == "/a/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/z/tasks/").build()
                        } else {
                            val responses = storedByPath.entries
                                .filter { it.key.startsWith(request.target) }
                                .joinToString("\n") { (path, etagAndIcs) ->
                                    """
                                    <D:response>
                                      <D:href>$path</D:href>
                                      <D:propstat>
                                        <D:prop><D:getetag>${etagAndIcs.first}</D:getetag><C:calendar-data><![CDATA[${etagAndIcs.second}]]></C:calendar-data></D:prop>
                                        <D:status>HTTP/1.1 200 OK</D:status>
                                      </D:propstat>
                                    </D:response>
                                    """.trimIndent()
                                }
                            MockResponse.Builder()
                                .code(207)
                                .body("""<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">$responses</D:multistatus>""")
                                .build()
                        }
                    }
                    "PUT" -> {
                        putTargets += request.target
                        val etag = "\"e-sort-${putTargets.size}\""
                        storedByPath[request.target] = etag to (request.body?.utf8().orEmpty())
                        MockResponse.Builder().code(201).addHeader("ETag", etag).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // /a/tasks/ redirects to /z/tasks/, which sorts AFTER /b/tasks/ in selectedCollectionUrls.
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls).containsExactly(colB, colZ).inOrder()
            assertThat(settingsRepository.getRedirectedCollectionUrls()).containsExactly(colZ)
            assertThat(settingsRepository.getDefaultCollectionUrl()).isEqualTo(colZ)

            // Unassigned "local" create must NOT silently upload to /b/tasks/.
            val local = taskRepository.upsertLocalTask(
                TodoTask(id = "local-sort-301", uid = "u-local-sort-301", collectionId = "local", summary = "Logical default"),
            )
            val gatedOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(gatedOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((gatedOutcome as SyncOutcome.Failure).retryable).isFalse()
            assertThat(putTargets).isEmpty()
            assertThat(taskRepository.getTask(local.id)?.syncState).isEqualTo(SyncState.PENDING_CREATE)

            // Confirming /z/tasks/ uploads to the preserved logical default /z/tasks/, NOT /b/tasks/.
            settingsRepository.confirmRedirectedCollections(listOf(colZ))
            val afterConfirm = coordinator.syncNow(SyncTrigger.PERIODIC)
            assertThat(afterConfirm).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/z/tasks/u-local-sort-301.ics")
            assertThat(taskRepository.getTask(local.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getTask(local.id)?.collectionId).isEqualTo(colZ)
        }

    @Test
    fun directCalDav_keepLocalOnStagedCreateConflict_refusesToOverwriteSameUidAtDifferentResourceUrl() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colUrl = server.url("/dav/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colUrl),
                )
            }

            val uid = "u-dup-diff-href"
            val stagedHref = "${colUrl}$uid.ics"
            val local = taskRepository.upsertLocalTask(
                TodoTask(id = "dup-diff-href", uid = uid, collectionId = "local", summary = "Local draft"),
            )
            val seq = taskRepository.getPendingOperations().single { it.taskId == local.id }.seqId
            assertThat(taskRepository.stageCalDavCreate(local.id, seq, colUrl, stagedHref)).isTrue()
            taskRepository.markMutationConflict(local.id, "Prior 412 conflict")

            val otherIcs = IcsCodec.exportTasks(
                listOf(TodoTask(id = "other-copy", uid = uid, collectionId = colUrl, summary = "Other client copy")),
            )
            val reportBody = """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/tasks/other-client-copy.ics</D:href>
                    <D:propstat>
                      <D:prop><D:getetag>"e-other-1"</D:getetag><C:calendar-data><![CDATA[$otherIcs]]></C:calendar-data></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            val putTargets = CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> MockResponse.Builder().code(207).body(reportBody).build()
                    "PUT" -> {
                        putTargets += request.target
                        MockResponse.Builder().code(204).addHeader("ETag", "\"e-overwrite\"").build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            val outcome = coordinator.resolveConflictKeepLocal(local.id)
            assertThat(outcome).isInstanceOf(SyncOutcome.PartialConflict::class.java)
            assertThat(putTargets).isEmpty()
            assertThat(taskRepository.getTask(local.id)?.syncState).isEqualTo(SyncState.CONFLICT)
            assertThat(taskRepository.getPendingOperations().single { it.taskId == local.id }.attemptedCreateHref)
                .isEqualTo(stagedHref)
        }

    @Test
    fun directCalDav_selectionChangeExcludingUnconfirmedRedirectedDefault_keepsUnassignedCreatesBlockedUntilConfirmed() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colA = server.url("/a/tasks/").toString()
            val colB = server.url("/b/tasks/").toString()
            val colZ = server.url("/z/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colA, colB),
                )
            }

            val putTargets = CopyOnWriteArrayList<String>()
            val storedByPath = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> {
                        if (request.target == "/a/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/z/tasks/").build()
                        } else {
                            val responses = storedByPath.entries
                                .filter { it.key.startsWith(request.target) }
                                .joinToString("\n") { (path, etagAndIcs) ->
                                    """
                                    <D:response>
                                      <D:href>$path</D:href>
                                      <D:propstat>
                                        <D:prop><D:getetag>${etagAndIcs.first}</D:getetag><C:calendar-data><![CDATA[${etagAndIcs.second}]]></C:calendar-data></D:prop>
                                        <D:status>HTTP/1.1 200 OK</D:status>
                                      </D:propstat>
                                    </D:response>
                                    """.trimIndent()
                                }
                            MockResponse.Builder()
                                .code(207)
                                .body("""<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">$responses</D:multistatus>""")
                                .build()
                        }
                    }
                    "PUT" -> {
                        putTargets += request.target
                        val etag = "\"e-excl-${putTargets.size}\""
                        storedByPath[request.target] = etag to (request.body?.utf8().orEmpty())
                        MockResponse.Builder().code(201).addHeader("ETag", etag).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // /a/tasks/ redirects to /z/tasks/, recording /z/tasks/ as the unconfirmed default.
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(settingsRepository.getDefaultCollectionUrl()).isEqualTo(colZ)
            assertThat(settingsRepository.getRedirectedCollectionUrls()).containsExactly(colZ)

            // User changes selected collections to omit /z/tasks/ without confirming the redirect.
            settingsRepository.updateSyncConfig { it.copy(selectedCollectionUrls = listOf(colB)) }
            assertThat(settingsRepository.getDefaultCollectionUrl()).isEqualTo(colZ)
            assertThat(settingsRepository.getRedirectedCollectionUrls()).containsExactly(colZ)

            // Unassigned "local" create must remain blocked instead of uploading to /b/tasks/.
            val local = taskRepository.upsertLocalTask(
                TodoTask(id = "local-excl-301", uid = "u-local-excl-301", collectionId = "local", summary = "Hold me"),
            )
            val gatedOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(gatedOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((gatedOutcome as SyncOutcome.Failure).retryable).isFalse()
            assertThat(putTargets).isEmpty()
            assertThat(taskRepository.getTask(local.id)?.syncState).isEqualTo(SyncState.PENDING_CREATE)

            // Confirming /z/tasks/ clears the omitted default and unblocks syncing to /b/tasks/.
            settingsRepository.confirmRedirectedCollections(listOf(colZ))
            assertThat(settingsRepository.getDefaultCollectionUrl()).isNull()
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/b/tasks/u-local-excl-301.ics")
            assertThat(taskRepository.getTask(local.id)?.syncState).isEqualTo(SyncState.SYNCED)
            assertThat(taskRepository.getTask(local.id)?.collectionId).isEqualTo(colB)
        }

    @Test
    fun directCalDav_concurrentSelectionChangeAddingEarlierCalendarDuringReportRedirect_retainsNewLogicalDefault() =
        runBlocking {
            val server = serverRule.server
            val col0 = server.url("/0/tasks/").toString()
            val colA = server.url("/a/tasks/").toString()
            val colB = server.url("/b/tasks/").toString()
            val colC = server.url("/c/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colA, colB),
                )
            }

            val reportArrived = CountDownLatch(1)
            val allowReportResponse = CountDownLatch(1)
            val putTargets = CopyOnWriteArrayList<String>()
            val storedByPath = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> {
                        if (request.target == "/a/tasks/") {
                            reportArrived.countDown()
                            check(allowReportResponse.await(5, TimeUnit.SECONDS))
                            MockResponse.Builder().code(301).addHeader("Location", "/c/tasks/").build()
                        } else {
                            val responses = storedByPath.entries
                                .filter { it.key.startsWith(request.target) }
                                .joinToString("\n") { (path, etagAndIcs) ->
                                    """
                                    <D:response>
                                      <D:href>$path</D:href>
                                      <D:propstat>
                                        <D:prop><D:getetag>${etagAndIcs.first}</D:getetag><C:calendar-data><![CDATA[${etagAndIcs.second}]]></C:calendar-data></D:prop>
                                        <D:status>HTTP/1.1 200 OK</D:status>
                                      </D:propstat>
                                    </D:response>
                                    """.trimIndent()
                                }
                            MockResponse.Builder()
                                .code(207)
                                .body("""<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">$responses</D:multistatus>""")
                                .build()
                        }
                    }
                    "PUT" -> {
                        putTargets += request.target
                        val etag = "\"e-race-${putTargets.size}\""
                        storedByPath[request.target] = etag to (request.body?.utf8().orEmpty())
                        MockResponse.Builder().code(201).addHeader("ETag", etag).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            val syncDeferred = async(Dispatchers.Default) {
                coordinator.syncNow(SyncTrigger.PERIODIC)
            }
            assertThat(reportArrived.await(5, TimeUnit.SECONDS)).isTrue()

            // While REPORT for /a/tasks/ is suspended, add /0/tasks/ so it becomes the new logical default.
            settingsRepository.updateSyncConfig {
                it.copy(selectedCollectionUrls = listOf(col0, colA, colB))
            }
            allowReportResponse.countDown()

            val outcome = withTimeout(5_000) { syncDeferred.await() }
            assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls)
                .containsExactly(col0, colB, colC)
                .inOrder()
            assertThat(settingsRepository.getRedirectedCollectionUrls()).containsExactly(colC)
            assertThat(settingsRepository.getDefaultCollectionUrl()).isEqualTo(col0)

            // Unassigned create must publish to /0/tasks/ immediately without waiting for /c/tasks/ confirmation.
            val local1 = taskRepository.upsertLocalTask(
                TodoTask(id = "local-race-1", uid = "u-local-race-1", collectionId = "local", summary = "Before confirm"),
            )
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/0/tasks/u-local-race-1.ics")
            assertThat(taskRepository.getTask(local1.id)?.collectionId).isEqualTo(col0)

            // After confirming /c/tasks/, unassigned creates must still publish to /0/tasks/.
            settingsRepository.confirmRedirectedCollections(listOf(colC))
            val local2 = taskRepository.upsertLocalTask(
                TodoTask(id = "local-race-2", uid = "u-local-race-2", collectionId = "local", summary = "After confirm"),
            )
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/0/tasks/u-local-race-1.ics", "/0/tasks/u-local-race-2.ics").inOrder()
            assertThat(taskRepository.getTask(local2.id)?.collectionId).isEqualTo(col0)
        }

    @Test
    fun directCalDav_nonDefaultCalendarRedirectsBeforeImplicitDefault_preservesImplicitDefault() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val colA = server.url("/a/tasks/").toString()
            val colB = server.url("/b/tasks/").toString()
            val colC = server.url("/c/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(colB, colC),
                )
            }

            val putTargets = CopyOnWriteArrayList<String>()
            val storedByPath = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> {
                        if (request.target == "/c/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/a/tasks/").build()
                        } else {
                            val responses = storedByPath.entries
                                .filter { it.key.startsWith(request.target) }
                                .joinToString("\n") { (path, etagAndIcs) ->
                                    """
                                    <D:response>
                                      <D:href>$path</D:href>
                                      <D:propstat>
                                        <D:prop><D:getetag>${etagAndIcs.first}</D:getetag><C:calendar-data><![CDATA[${etagAndIcs.second}]]></C:calendar-data></D:prop>
                                        <D:status>HTTP/1.1 200 OK</D:status>
                                      </D:propstat>
                                    </D:response>
                                    """.trimIndent()
                                }
                            MockResponse.Builder()
                                .code(207)
                                .body("""<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">$responses</D:multistatus>""")
                                .build()
                        }
                    }
                    "PUT" -> {
                        putTargets += request.target
                        val etag = "\"e-imp-${putTargets.size}\""
                        storedByPath[request.target] = etag to (request.body?.utf8().orEmpty())
                        MockResponse.Builder().code(201).addHeader("ETag", etag).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // /c/tasks/ (non-default) redirects to /a/tasks/, which sorts before /b/tasks/.
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(settingsRepository.getSyncConfig().selectedCollectionUrls)
                .containsExactly(colA, colB)
                .inOrder()
            assertThat(settingsRepository.getRedirectedCollectionUrls()).containsExactly(colA)
            assertThat(settingsRepository.getDefaultCollectionUrl()).isEqualTo(colB)

            // Unassigned create must publish to /b/tasks/ immediately without waiting for /a/tasks/ confirmation.
            val local1 = taskRepository.upsertLocalTask(
                TodoTask(id = "local-imp-1", uid = "u-local-imp-1", collectionId = "local", summary = "Before confirm"),
            )
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/b/tasks/u-local-imp-1.ics")
            assertThat(taskRepository.getTask(local1.id)?.collectionId).isEqualTo(colB)

            // After confirming /a/tasks/, unassigned creates must still publish to /b/tasks/.
            settingsRepository.confirmRedirectedCollections(listOf(colA))
            val local2 = taskRepository.upsertLocalTask(
                TodoTask(id = "local-imp-2", uid = "u-local-imp-2", collectionId = "local", summary = "After confirm"),
            )
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/b/tasks/u-local-imp-1.ics", "/b/tasks/u-local-imp-2.ics").inOrder()
            assertThat(taskRepository.getTask(local2.id)?.collectionId).isEqualTo(colB)
        }

    @Test
    fun directCalDav_mixedOriginSelectionRedirect_ignoresForeignOriginWhenResolvingDefault() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val foreignCol = "http://a.example/foreign/"
            val colB = server.url("/b/tasks/").toString()
            val colC = server.url("/c/tasks/").toString()
            val colZ = server.url("/z/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = listOf(foreignCol, colB, colC),
                )
            }

            val putTargets = CopyOnWriteArrayList<String>()
            val storedByPath = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "REPORT" -> {
                        if (request.target == "/b/tasks/") {
                            MockResponse.Builder().code(301).addHeader("Location", "/z/tasks/").build()
                        } else {
                            val responses = storedByPath.entries
                                .filter { it.key.startsWith(request.target) }
                                .joinToString("\n") { (path, etagAndIcs) ->
                                    """
                                    <D:response>
                                      <D:href>$path</D:href>
                                      <D:propstat>
                                        <D:prop><D:getetag>${etagAndIcs.first}</D:getetag><C:calendar-data><![CDATA[${etagAndIcs.second}]]></C:calendar-data></D:prop>
                                        <D:status>HTTP/1.1 200 OK</D:status>
                                      </D:propstat>
                                    </D:response>
                                    """.trimIndent()
                                }
                            MockResponse.Builder()
                                .code(207)
                                .body("""<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">$responses</D:multistatus>""")
                                .build()
                        }
                    }
                    "PUT" -> {
                        putTargets += request.target
                        val etag = "\"e-mix-${putTargets.size}\""
                        storedByPath[request.target] = etag to (request.body?.utf8().orEmpty())
                        MockResponse.Builder().code(201).addHeader("ETag", etag).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // /b/tasks/ (the first same-origin calendar) redirects to /z/tasks/, ignoring http://a.example/foreign/.
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(settingsRepository.getRedirectedCollectionUrls()).containsExactly(colZ)
            assertThat(settingsRepository.getDefaultCollectionUrl()).isEqualTo(colZ)

            // Unassigned create must remain blocked rather than publishing to /c/tasks/ or /z/tasks/.
            val local = taskRepository.upsertLocalTask(
                TodoTask(id = "local-mix-1", uid = "u-local-mix-1", collectionId = "local", summary = "Hold mix"),
            )
            val gatedOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertThat(gatedOutcome).isInstanceOf(SyncOutcome.Failure::class.java)
            assertThat((gatedOutcome as SyncOutcome.Failure).retryable).isFalse()
            assertThat(putTargets).isEmpty()

            // Confirming /z/tasks/ publishes to /z/tasks/, NOT /c/tasks/.
            settingsRepository.confirmRedirectedCollections(listOf(colZ))
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(putTargets).containsExactly("/z/tasks/u-local-mix-1.ics")
            assertThat(taskRepository.getTask(local.id)?.collectionId).isEqualTo(colZ)
        }

    @Test
    fun directCalDav_autoDiscoveryFreshAndCachedOrder_matchesForEmojiAndFullwidthDisplayNames() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val fullwidthCol = server.url("/fullwidth/tasks/").toString()
            settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = server.url("/dav/").toString(),
                    username = "alice",
                    password = "secret",
                    selectedCollectionUrls = emptyList(),
                )
            }

            val propfindCount = AtomicInteger(0)
            val putTargets = CopyOnWriteArrayList<String>()
            val storedByPath = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PROPFIND" -> {
                        propfindCount.incrementAndGet()
                        if (request.target == "/dav/") {
                            MockResponse.Builder().code(207).body(
                                """
                                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                                  <D:response>
                                    <D:href>/dav/</D:href>
                                    <D:propstat>
                                      <D:prop><C:calendar-home-set><D:href>/dav/home/</D:href></C:calendar-home-set></D:prop>
                                      <D:status>HTTP/1.1 200 OK</D:status>
                                    </D:propstat>
                                  </D:response>
                                </D:multistatus>
                                """.trimIndent(),
                            ).build()
                        } else {
                            // U+1F600 emoji precedes U+FF21 fullwidth A in UTF-16, but follows it in UTF-8/code point order.
                            MockResponse.Builder().code(207).body(
                                """
                                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                                  <D:response>
                                    <D:href>/emoji/tasks/</D:href>
                                    <D:propstat>
                                      <D:prop>
                                        <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                                        <D:displayname>😀 Tasks</D:displayname>
                                        <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
                                      </D:prop>
                                      <D:status>HTTP/1.1 200 OK</D:status>
                                    </D:propstat>
                                  </D:response>
                                  <D:response>
                                    <D:href>/fullwidth/tasks/</D:href>
                                    <D:propstat>
                                      <D:prop>
                                        <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                                        <D:displayname>Ａ Tasks</D:displayname>
                                        <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
                                      </D:prop>
                                      <D:status>HTTP/1.1 200 OK</D:status>
                                    </D:propstat>
                                  </D:response>
                                </D:multistatus>
                                """.trimIndent(),
                            ).build()
                        }
                    }
                    "REPORT" -> {
                        val responses = storedByPath.entries
                            .filter { it.key.startsWith(request.target) }
                            .joinToString("\n") { (path, etagAndIcs) ->
                                """
                                <D:response>
                                  <D:href>$path</D:href>
                                  <D:propstat>
                                    <D:prop><D:getetag>${etagAndIcs.first}</D:getetag><C:calendar-data><![CDATA[${etagAndIcs.second}]]></C:calendar-data></D:prop>
                                    <D:status>HTTP/1.1 200 OK</D:status>
                                  </D:propstat>
                                </D:response>
                                """.trimIndent()
                            }
                        MockResponse.Builder()
                            .code(207)
                            .body("""<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">$responses</D:multistatus>""")
                            .build()
                    }
                    "PUT" -> {
                        putTargets += request.target
                        val etag = "\"e-uni-${putTargets.size}\""
                        storedByPath[request.target] = etag to (request.body?.utf8().orEmpty())
                        MockResponse.Builder().code(201).addHeader("ETag", etag).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }

            // Sync #1 uses freshly discovered directories.
            val local1 = taskRepository.upsertLocalTask(
                TodoTask(id = "local-uni-1", uid = "u-local-uni-1", collectionId = "local", summary = "Fresh"),
            )
            assertThat(coordinator.syncNow(SyncTrigger.PERIODIC)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(propfindCount.get()).isEqualTo(2)
            assertThat(putTargets).containsExactly("/fullwidth/tasks/u-local-uni-1.ics")
            assertThat(taskRepository.getTask(local1.id)?.collectionId).isEqualTo(fullwidthCol)

            // Sync #2 uses cached Room directories and must select the exact same calendar.
            val local2 = taskRepository.upsertLocalTask(
                TodoTask(id = "local-uni-2", uid = "u-local-uni-2", collectionId = "local", summary = "Cached"),
            )
            assertThat(coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)).isInstanceOf(SyncOutcome.Success::class.java)
            assertThat(propfindCount.get()).isEqualTo(2)
            assertThat(putTargets)
                .containsExactly("/fullwidth/tasks/u-local-uni-1.ics", "/fullwidth/tasks/u-local-uni-2.ics")
                .inOrder()
            assertThat(taskRepository.getTask(local2.id)?.collectionId).isEqualTo(fullwidthCol)
        }

    @Test
    fun calDavUrlUtils_matchesOkHttpHttpUrlOriginCanonicalization() {
        val pairs = listOf(
            "https://bücher.example/dav/" to "https://xn--bcher-kva.example/tasks/",
            "https://BÜCHER.EXAMPLE/dav/" to "https://xn--bcher-kva.example/tasks/",
            "https://b%C3%BCcher.example/dav/" to "https://xn--bcher-kva.example/tasks/",
            "https://bücher.example:443/dav/" to "https://xn--bcher-kva.example/tasks/",
            "https://bücher.example/" to "https://bücher.example:8443/",
            "https://[2001:db8:0::1]/dav/" to "https://[2001:db8::1]/tasks/",
            "https://[2001:0DB8:0000:0000:0000:0000:0000:0001]:443/a/" to "https://[2001:db8::1]/b/",
            "https://[2001:db8::1]/" to "https://[2001:db8::1]:8443/",
            "http://[::1]/" to "http://[0:0:0:0:0:0:0:1]:80/",
            "http://[::ffff:127.0.0.1]/" to "http://127.0.0.1/",
            "http://[::ffff:c000:0280]/" to "http://192.0.2.128/",
            "http://bücher.example/" to "https://bücher.example/",
            "https://[1:2:3:4:5:6:7::8]/" to "https://[1:2:3:4:5:6:7::8]/",
            "https://[1:2:3:4:5:6:7:8::]/" to "https://[1:2:3:4:5:6:7:8::]/",
            "https://[1:2:3:4:5:6:7::]/" to "https://[1:2:3:4:5:6:7:0]/",
            "https://[1:2:3:4:5:6:192.0.2.1]/" to "https://[1:2:3:4:5:6:c000:0201]/",
            "https://[1:2:3:4:5:6::192.0.2.1]/" to "https://[1:2:3:4:5:6::192.0.2.1]/",
        )
        for ((left, right) in pairs) {
            val leftUrl = try {
                left.toHttpUrlOrNull()
            } catch (_: ArrayIndexOutOfBoundsException) {
                null
            }
            val rightUrl = try {
                right.toHttpUrlOrNull()
            } catch (_: ArrayIndexOutOfBoundsException) {
                null
            }
            val okHttpSameOrigin = leftUrl != null && rightUrl != null &&
                leftUrl.scheme.equals(rightUrl.scheme, ignoreCase = true) &&
                leftUrl.host.equals(rightUrl.host, ignoreCase = true) &&
                leftUrl.port == rightUrl.port
            assertThat(org.aralozkaya.weardo.shared.model.CalDavUrlUtils.isSameOrigin(left, right))
                .isEqualTo(okHttpSameOrigin)
        }
    }
}
