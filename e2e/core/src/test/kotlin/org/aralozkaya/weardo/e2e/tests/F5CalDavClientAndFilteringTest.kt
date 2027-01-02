package org.aralozkaya.weardo.e2e.tests

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.aralozkaya.weardo.e2e.harness.FakeCalDavServer
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.shared.caldav.CalDavAuthException
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.caldav.CalDavConflictException
import org.aralozkaya.weardo.shared.caldav.CalDavHttpException
import org.aralozkaya.weardo.shared.caldav.CalDavParseException
import org.aralozkaya.weardo.shared.caldav.IcsParseException
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * F5: CalDAV Client & Directory Capability Filtering (T1-F5-01..06, T2-F5-01..06, T3-04).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class F5CalDavClientAndFilteringTest {

    @get:Rule
    val calDavServer = FakeCalDavServer()

    private val testDispatcher = UnconfinedTestDispatcher()
    private val creds = CalDavCredentials("alice", "secret")
    private lateinit var client: CalDavClient

    @Before
    fun setUp() {
        calDavServer.configureStandardNextcloudCollections()
        client = CalDavClient(ioDispatcher = testDispatcher, allowInsecureHttp = true)
    }

    @Test
    fun t1_f5_01_discoverVTodoDirectoriesFiltersCapabilitiesCorrectly() = runTest(testDispatcher) {
        calDavServer.addCollection(
            FakeCalDavServer.CollectionConfig(
                path = "/dav/calendars/alice/omitted-compset/",
                displayName = "Omitted CompSet",
                isCalendar = true,
                supportedComponents = null,
            ),
        )
        calDavServer.setLatency(5L)
        val dirs = client.discoverVTodoDirectories(calDavServer.wellKnownUrl(), creds)
        calDavServer.setLatency(0L)

        val names = dirs.map { it.displayName }
        assertThat(names).containsExactly("Tasks Only", "Personal Mixed", "Shared Empty Tasks", "Omitted CompSet")
        assertThat(dirs.all { it.supportsVTodo }).isTrue()
        assertThat(dirs.first { it.url.endsWith("/omitted-compset/") }.supportsVTodo).isTrue()
        assertThat(dirs.any { it.url.endsWith("/events-only/") }).isFalse()
    }

    @Test
    fun t1_f5_02_fetchTasksMixedCollectionIngestsStrictlyVTodos() = runTest(testDispatcher) {
        val mixedPath = "/dav/calendars/alice/mixed/"
        calDavServer.seedRawResource(mixedPath, "evt1.ics", VTodoFixtureFactory.rawVEventIcs("evt-1", "Meet 1"))
        calDavServer.seedRawResource(mixedPath, "evt2.ics", VTodoFixtureFactory.rawVEventIcs("evt-2", "Meet 2"))
        calDavServer.seedTask(mixedPath, VTodoFixtureFactory.minimalTask(uid = "todo-1", summary = "Task 1"))
        calDavServer.seedTask(mixedPath, VTodoFixtureFactory.minimalTask(uid = "todo-2", summary = "Task 2"))

        val result = client.fetchTasks(calDavServer.url(mixedPath), creds)
        assertThat(result.tasks.map { it.uid }).containsExactly("todo-1", "todo-2")

        val reportRequest = calDavServer.recordedRequests.last { it.method == "REPORT" }
        assertThat(reportRequest.headers["Depth"]).isEqualTo("1")
        assertThat(reportRequest.body?.utf8()).contains("""<C:comp-filter name="VTODO"/>""")

        // Verify FakeCalDavServer also honors single-quoted comp-filter name='VTODO' (no VEVENT leakage)
        val xmlMediaType = "application/xml; charset=utf-8".toMediaType()
        val singleQuoteClient = okhttp3.OkHttpClient()
        val singleQuoteReq = okhttp3.Request.Builder()
            .url(calDavServer.url(mixedPath))
            .method(
                "REPORT",
                """<C:calendar-query xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav"><C:filter><C:comp-filter name='VCALENDAR'><C:comp-filter name='VTODO'/></C:comp-filter></C:filter></C:calendar-query>"""
                    .toRequestBody(xmlMediaType),
            )
            .header("Authorization", okhttp3.Credentials.basic("alice", "secret"))
            .header("Depth", "1")
            .build()
        singleQuoteClient.newCall(singleQuoteReq).execute().use { resp ->
            assertThat(resp.code).isEqualTo(207)
            val xml = resp.body.string()
            assertThat(xml).contains("BEGIN:VTODO")
            assertThat(xml).doesNotContain("BEGIN:VEVENT")
        }
    }

    @Test
    fun t1_f5_03_discoveryPopulatesTokensAndFetchPopulatesItemEtags() = runTest(testDispatcher) {
        val tasksPath = "/dav/calendars/alice/tasks-only/"
        calDavServer.seedTask(tasksPath, VTodoFixtureFactory.minimalTask(uid = "t-tok"), etag = "etag-77")

        val dirs = client.discoverVTodoDirectories(calDavServer.wellKnownUrl(), creds)
        val tasksDir = dirs.first { it.url.endsWith("/tasks-only/") }
        assertThat(tasksDir.ctag).isNotEmpty()
        assertThat(tasksDir.syncToken).isNotEmpty()

        val fetched = client.fetchTasks(tasksDir.url, creds)
        assertThat(fetched.items).hasSize(1)
        val item = fetched.items.single()
        assertThat(item.etag).isEqualTo("\"etag-77\"")
        assertThat(item.href).endsWith("/tasks-only/t-tok.ics")
        assertThat(item.task.etag).isEqualTo("\"etag-77\"")
        assertThat(item.task.remoteHref).endsWith("/tasks-only/t-tok.ics")

        // Verify PROPFIND Depth:1 on a collection URL returns 207 with collection + child resource
        val propfindReq = okhttp3.Request.Builder()
            .url(calDavServer.url(tasksPath))
            .method(
                "PROPFIND",
                """<D:propfind xmlns:D="DAV:"><D:prop><D:getetag/></D:prop></D:propfind>"""
                    .toRequestBody("application/xml; charset=utf-8".toMediaType()),
            )
            .header("Authorization", okhttp3.Credentials.basic("alice", "secret"))
            .header("Depth", "1")
            .build()
        okhttp3.OkHttpClient().newCall(propfindReq).execute().use { resp ->
            assertThat(resp.code).isEqualTo(207)
            val xml = resp.body.string()
            assertThat(xml).contains("/dav/calendars/alice/tasks-only/")
            assertThat(xml).contains("/dav/calendars/alice/tasks-only/t-tok.ics")
        }
    }

    @Test
    fun t1_f5_04_upsertNewTaskSendsIfNoneMatchStarAndReturnsEtag() = runTest(testDispatcher) {
        val tasksPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = calDavServer.url(tasksPath)
        val newTask = VTodoFixtureFactory.minimalTask(uid = "new-create", collectionId = collectionUrl, etag = null)

        val returnedEtag = client.upsertTask(collectionUrl, newTask, creds)
        assertThat(returnedEtag).startsWith("\"")
        assertThat(returnedEtag).endsWith("\"")

        val putReq = calDavServer.recordedRequests.last { it.method == "PUT" }
        assertThat(putReq.url.encodedPath).isEqualTo("/dav/calendars/alice/tasks-only/new-create.ics")
        assertThat(putReq.headers["If-None-Match"]).isEqualTo("*")
        assertThat(putReq.headers["If-Match"]).isNull()
    }

    @Test
    fun t1_f5_05_upsertExistingTaskSendsIfMatchAndRotatesEtag() = runTest(testDispatcher) {
        val tasksPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = calDavServer.url(tasksPath)
        val seeded = VTodoFixtureFactory.minimalTask(uid = "existing-1", collectionId = collectionUrl)
        calDavServer.seedTask(tasksPath, seeded, etag = "v1")

        val updatedEtag = client.upsertTask(
            collectionUrl,
            seeded.copy(summary = "Updated Title", etag = "\"v1\""),
            creds,
        )
        assertThat(updatedEtag).isNotEqualTo("\"v1\"")
        val putReq = calDavServer.recordedRequests.last { it.method == "PUT" }
        assertThat(putReq.headers["If-Match"]).isEqualTo("\"v1\"")
    }

    @Test
    fun t1_f5_06_deleteTaskSendsIfMatchAndRemovesServerResource() = runTest(testDispatcher) {
        val tasksPath = "/dav/calendars/alice/tasks-only/"
        val seeded = VTodoFixtureFactory.minimalTask(uid = "del-1")
        calDavServer.seedTask(tasksPath, seeded, etag = "v2")

        val taskUrl = calDavServer.url("${tasksPath}del-1.ics")
        client.deleteTask(taskUrl, "v2", creds)

        val deleteReq = calDavServer.recordedRequests.last { it.method == "DELETE" }
        assertThat(deleteReq.headers["If-Match"]).isEqualTo("\"v2\"")
        assertThat(calDavServer.getResource(tasksPath, "del-1.ics")).isNull()
    }

    @Test
    fun t2_f5_01_emptyOfVTodoCapableCollectionWithVEventsSucceedsWithZeroErrors() = runTest(testDispatcher) {
        val emptyPath = "/dav/calendars/alice/shared-empty/"
        repeat(3) { idx ->
            calDavServer.seedRawResource(
                emptyPath,
                "evt-$idx.ics",
                VTodoFixtureFactory.rawVEventIcs("evt-$idx", "Event $idx"),
            )
        }

        val dirs = client.discoverVTodoDirectories(calDavServer.wellKnownUrl(), creds)
        val sharedEmptyDir = dirs.firstOrNull { it.url.endsWith("/shared-empty/") }
        assertThat(sharedEmptyDir).isNotNull()
        assertThat(sharedEmptyDir!!.supportsVTodo).isTrue()

        val result = client.fetchTasks(sharedEmptyDir.url, creds)
        assertThat(result.tasks).isEmpty()
        assertThat(result.items).isEmpty()
    }

    @Test
    fun t2_f5_02_http401And403SurfaceTypedAuthFailure() = runTest(testDispatcher) {
        val wrongCreds = CalDavCredentials("alice", "wrong-password")
        val ex401 = runCatching {
            client.discoverVTodoDirectories(calDavServer.wellKnownUrl(), wrongCreds)
        }.exceptionOrNull()
        assertThat(ex401).isInstanceOf(CalDavAuthException::class.java)
        assertThat((ex401 as CalDavAuthException).statusCode).isEqualTo(401)

        calDavServer.rejectWithForbidden = true
        val ex403 = runCatching {
            client.fetchTasks(calDavServer.url("/dav/calendars/alice/tasks-only/"), creds)
        }.exceptionOrNull()
        assertThat(ex403).isInstanceOf(CalDavAuthException::class.java)
        assertThat((ex403 as CalDavAuthException).statusCode).isEqualTo(403)
    }

    @Test
    fun t2_f5_03_staleEtag412ThrowsCalDavConflictException() = runTest(testDispatcher) {
        val tasksPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = calDavServer.url(tasksPath)
        val task = VTodoFixtureFactory.minimalTask(uid = "conflict-1", collectionId = collectionUrl)
        calDavServer.seedTask(tasksPath, task, etag = "v2")

        val putEx = runCatching {
            client.upsertTask(collectionUrl, task.copy(etag = "\"v1\""), creds)
        }.exceptionOrNull()
        assertThat(putEx).isInstanceOf(CalDavConflictException::class.java)
        assertThat((putEx as CalDavConflictException).statusCode).isEqualTo(412)

        val deleteEx = runCatching {
            client.deleteTask(calDavServer.url("${tasksPath}conflict-1.ics"), "\"v1\"", creds)
        }.exceptionOrNull()
        assertThat(deleteEx).isInstanceOf(CalDavConflictException::class.java)
    }

    @Test
    fun t2_f5_04_server503AndTruncatedXmlSurfaceTypedExceptions() = runTest(testDispatcher) {
        val collectionUrl = calDavServer.url("/dav/calendars/alice/tasks-only/")
        calDavServer.enqueueStatus(503, "Service Unavailable")

        val ex503 = runCatching { client.fetchTasks(collectionUrl, creds) }.exceptionOrNull()
        assertThat(ex503).isInstanceOf(CalDavHttpException::class.java)
        assertThat((ex503 as CalDavHttpException).statusCode).isEqualTo(503)

        calDavServer.simulateMalformedXml(count = 1)
        val xmlEx = runCatching { client.fetchTasks(collectionUrl, creds) }.exceptionOrNull()
        assertThat(xmlEx).isInstanceOf(CalDavParseException::class.java)
    }

    @Test
    fun t2_f5_05_excludesVEventOnlyNonCalendarAndScheduleMailboxCollections() = runTest(testDispatcher) {
        calDavServer.addCollection(
            FakeCalDavServer.CollectionConfig(
                path = "/dav/calendars/alice/inbox/",
                displayName = "Schedule Inbox",
                isCalendar = true,
                isScheduleMailbox = true,
                supportedComponents = setOf("VTODO"),
            ),
        )

        val dirs = client.discoverVTodoDirectories(calDavServer.wellKnownUrl(), creds)
        val urls = dirs.map { it.url }
        assertThat(urls.any { it.endsWith("/events-only/") }).isFalse()
        assertThat(urls.any { it.endsWith("/non-calendar/") }).isFalse()
        assertThat(urls.any { it.endsWith("/inbox/") }).isFalse()

        // Non-200 OK <D:propstat> blocks must be ignored; omitted supported-calendar-component-set in 200 OK defaults supportsVTodo=true
        val mixedPropstatXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
              <D:response>
                <D:href>/dav/calendars/alice/ignored-404-compset/</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                    <D:displayname>Valid Calendar</D:displayname>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
                <D:propstat>
                  <D:prop>
                    <C:supported-calendar-component-set><C:comp name="VEVENT"/></C:supported-calendar-component-set>
                    <D:displayname>Stale 404 Name</D:displayname>
                  </D:prop>
                  <D:status>HTTP/1.1 404 Not Found</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>/dav/calendars/alice/not-ok-calendar/</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                    <D:displayname>Forbidden Calendar</D:displayname>
                  </D:prop>
                  <D:status>HTTP/1.1 403 Forbidden</D:status>
                </D:propstat>
              </D:response>
            </D:multistatus>
        """.trimIndent()
        calDavServer.enqueueStatus(207, mixedPropstatXml, methodFilter = "PROPFIND", depthFilter = "1")
        val homeDirs = client.discoverVTodoDirectories(calDavServer.calendarHomeUrl(), creds)
        assertThat(homeDirs).hasSize(1)
        assertThat(homeDirs.single().url).endsWith("/ignored-404-compset/")
        assertThat(homeDirs.single().displayName).isEqualTo("Valid Calendar")
        assertThat(homeDirs.single().supportsVTodo).isTrue()
    }

    @Test
    fun t2_f5_06_malformedIcsInside207ThrowsTypedIcsParseExceptionWithoutCrash() = runTest(testDispatcher) {
        val tasksPath = "/dav/calendars/alice/tasks-only/"
        calDavServer.seedTask(tasksPath, VTodoFixtureFactory.minimalTask(uid = "valid-1"))
        calDavServer.seedTask(tasksPath, VTodoFixtureFactory.minimalTask(uid = "valid-2"))
        calDavServer.seedRawResource(
            collectionPath = tasksPath,
            fileName = "corrupt.ics",
            rawIcs = VTodoFixtureFactory.loadIcsFixture("malformed.ics"),
            containsVTodo = true,
        )

        val ex = runCatching {
            client.fetchTasks(calDavServer.url(tasksPath), creds)
        }.exceptionOrNull()
        assertThat(ex).isInstanceOf(IcsParseException::class.java)
    }

    @Test
    fun t3_04_upsertAndFetchFull15FieldTaskOverMockWebServerRoundTripsLosslessly() = runTest(testDispatcher) {
        val tasksPath = "/dav/calendars/alice/tasks-only/"
        val collectionUrl = calDavServer.url(tasksPath)
        val richTask = VTodoFixtureFactory.fullTask(uid = "t3-04-rich", collectionId = collectionUrl)

        val newEtag = client.upsertTask(collectionUrl, richTask, creds)
        val fetched = client.fetchTasks(collectionUrl, creds)
        val roundTripped = fetched.tasks.single()

        assertThat(roundTripped.etag).isEqualTo(newEtag)
        assertThat(roundTripped.summary).isEqualTo(richTask.summary)
        assertThat(roundTripped.description).isEqualTo(richTask.description)
        assertThat(roundTripped.priority).isEqualTo(richTask.priority)
        assertThat(roundTripped.percentComplete).isEqualTo(richTask.percentComplete)
        assertThat(roundTripped.categories).isEqualTo(richTask.categories)
        assertThat(roundTripped.recurrenceRule).isEqualTo(richTask.recurrenceRule)
        assertThat(roundTripped.exDates).isEqualTo(richTask.exDates)
        assertThat(roundTripped.rDates).isEqualTo(richTask.rDates)
        assertThat(roundTripped.parentUid).isEqualTo(richTask.parentUid)
        assertThat(roundTripped.reminders).hasSize(2)
        assertThat(roundTripped.sequence).isEqualTo(richTask.sequence)
        assertThat(roundTripped.extraProperties).containsAtLeastEntriesIn(richTask.extraProperties)
    }
}
