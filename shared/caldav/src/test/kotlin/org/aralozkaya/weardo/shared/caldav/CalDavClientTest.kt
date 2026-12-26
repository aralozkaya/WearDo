package org.aralozkaya.weardo.shared.caldav

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

@OptIn(ExperimentalCoroutinesApi::class)
class CalDavClientTest {

    @get:Rule
    val serverRule = MockWebServerRule()

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var client: CalDavClient
    private val creds = CalDavCredentials("alice", "secret")

    @Test
    fun foreignMutationTargetsAreRejectedBeforeSendingAnyRequest() = runTest(testDispatcher) {
        val server = serverRule.server
        val foreign = server.url("/other/task.ics").toString()
        val origin = "https://calendar.example/tasks/".toHttpUrl()
        val task = TodoTask(id = "private", uid = "private", collectionId = origin.toString(), summary = "Private", remoteHref = foreign)
        server.enqueue(MockResponse.Builder().code(204).build())
        server.enqueue(MockResponse.Builder().code(204).build())
        assertThat(runCatching { client.upsertTask(origin.toString(), task, creds) }.exceptionOrNull())
            .isInstanceOf(CalDavSecurityException::class.java)
        assertThat(runCatching { client.deleteTask(foreign, null, creds, origin) }.exceptionOrNull())
            .isInstanceOf(CalDavSecurityException::class.java)
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test
    fun sameOriginHrefOutsideTargetCollectionIsRejectedBeforeSendingAnyRequest() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/tasks/").toString()
        val collectionHttpUrl = collectionUrl.toHttpUrl()
        val origin = server.url("/").toString().toHttpUrl()
        val escapes = listOf(
            "../other/t.ics",
            "/dav/other/t.ics",
            "/dav/tasks2/t.ics",
            "/dav/tasks/",
            server.url("/dav/other/t.ics").toString(),
        )
        for (href in escapes) {
            val task = TodoTask(id = "esc", uid = "esc", collectionId = collectionUrl, summary = "Escape", remoteHref = href)
            assertThat(runCatching { client.resolveTaskUrl(collectionHttpUrl, task) }.exceptionOrNull())
                .isInstanceOf(CalDavSecurityException::class.java)
            assertThat(runCatching { client.upsertTask(collectionUrl, task, creds, origin) }.exceptionOrNull())
                .isInstanceOf(CalDavSecurityException::class.java)
        }
        val otherUrl = server.url("/dav/other/t.ics").toString()
        assertThat(runCatching { client.deleteTask(otherUrl, "\"e1\"", creds, origin, collectionHttpUrl) }.exceptionOrNull())
            .isInstanceOf(CalDavSecurityException::class.java)
        assertThat(runCatching { client.fetchTask(otherUrl, collectionUrl, creds, origin, collectionHttpUrl) }.exceptionOrNull())
            .isInstanceOf(CalDavSecurityException::class.java)
        assertThat(server.requestCount).isEqualTo(0)

        // Same-origin redirect escaping collection must also fail
        val validUrl = server.url("/dav/tasks/redir.ics").toString()
        server.enqueue(MockResponse.Builder().code(307).addHeader("Location", "/dav/other/redir.ics").build())
        val redirTask = TodoTask(id = "redir", uid = "redir", collectionId = collectionUrl, summary = "Redir")
        assertThat(runCatching { client.upsertTask(collectionUrl, redirTask, creds, origin) }.exceptionOrNull())
            .isInstanceOf(CalDavSecurityException::class.java)
        assertThat(server.requestCount).isEqualTo(1)
        assertThat(server.takeRequest().target).isEqualTo("/dav/tasks/redir.ics")
    }

    @Test
    fun fetchTask_distinguishesFoundNotFoundAndAmbiguousOrNonTask() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/tasks/").toString()
        val collectionHttpUrl = collectionUrl.toHttpUrl()
        val taskUrl = server.url("/dav/tasks/item.ics").toString()
        val ics = IcsCodec.exportTasks(
            listOf(TodoTask(id = "item", uid = "item", collectionId = collectionUrl, summary = "Fetched item")),
        )
        server.enqueue(MockResponse.Builder().code(200).addHeader("ETag", "\"etag-f1\"").body(ics).build())
        server.enqueue(MockResponse.Builder().code(404).build())
        server.enqueue(
            MockResponse.Builder().code(200).body(
                "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:ev1\r\nSUMMARY:Event\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n",
            ).build(),
        )

        val found = client.fetchTask(taskUrl, collectionUrl, creds, collectionHttpUrl, collectionHttpUrl)
        assertThat(found).isInstanceOf(CalDavTaskLookup.Found::class.java)
        val fetched = (found as CalDavTaskLookup.Found).fetched
        assertThat(fetched.etag).isEqualTo("\"etag-f1\"")
        assertThat(fetched.task.uid).isEqualTo("item")
        assertThat(fetched.task.summary).isEqualTo("Fetched item")

        assertThat(client.fetchTask(taskUrl, collectionUrl, creds, collectionHttpUrl, collectionHttpUrl))
            .isEqualTo(CalDavTaskLookup.NotFound)
        assertThat(client.fetchTask(taskUrl, collectionUrl, creds, collectionHttpUrl, collectionHttpUrl))
            .isEqualTo(CalDavTaskLookup.AmbiguousOrNonTask)
    }

    @Test
    fun statusOnlyReportItemCannotConfirmAbsence() = runTest(testDispatcher) {
        val server = serverRule.server
        val xml = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/tasks/missing.ics</D:href>
            <D:status>HTTP/1.1 200 OK</D:status></D:response></D:multistatus>"""
        server.enqueue(MockResponse.Builder().code(207).body(xml).build())
        assertThat(runCatching { client.fetchTasks(server.url("/tasks/").toString(), creds) }.exceptionOrNull())
            .isInstanceOf(CalDavHttpException::class.java)
    }

    @Before
    fun setUp() {
        client = CalDavClient(ioDispatcher = testDispatcher, allowInsecureHttp = true)
    }

    @Test
    fun discoverVTodoDirectories_follows301RedirectPreservingPropfind_andFiltersCapabilities() = runTest(testDispatcher) {
        val server = serverRule.server

        // 1. /.well-known/caldav -> 301 to /remote.php/dav/
        server.enqueue(
            MockResponse.Builder()
                .code(301)
                .addHeader("Location", "/remote.php/dav/")
                .build(),
        )
        // 2. PROPFIND Depth:0 on /remote.php/dav/ -> current-user-principal
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/remote.php/dav/</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:current-user-principal><D:href>/remote.php/dav/principals/users/alice/</D:href></D:current-user-principal>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )
        // 3. PROPFIND Depth:0 on principal -> calendar-home-set
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/remote.php/dav/principals/users/alice/</D:href>
                        <D:propstat>
                          <D:prop>
                            <C:calendar-home-set><D:href>/remote.php/dav/calendars/alice/</D:href></C:calendar-home-set>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )
        // 4. PROPFIND Depth:1 on calendar-home-set -> all 5 capability cases + schedule-inbox + 404 propstat
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav" xmlns:CS="http://calendarserver.org/ns/">
                      <D:response>
                        <D:href>/remote.php/dav/calendars/alice/</D:href>
                        <D:propstat>
                          <D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                      <D:response>
                        <D:href>/remote.php/dav/calendars/alice/inbox/</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:resourcetype><D:collection/><C:calendar/><C:schedule-inbox/></D:resourcetype>
                            <D:displayname>Inbox</D:displayname>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                      <D:response>
                        <D:href>/remote.php/dav/calendars/alice/tasks-only/</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                            <D:displayname>Tasks Only</D:displayname>
                            <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
                            <CS:getctag>ctag-1</CS:getctag>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                      <D:response>
                        <D:href>/remote.php/dav/calendars/alice/mixed/</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                            <D:displayname>Personal</D:displayname>
                            <C:supported-calendar-component-set>
                              <C:comp name="VEVENT"/>
                              <C:comp name="VTODO"/>
                            </C:supported-calendar-component-set>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                      <D:response>
                        <D:href>/remote.php/dav/calendars/alice/events-only/</D:href>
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
                        <D:href>/remote.php/dav/calendars/alice/omitted-set/</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                            <D:displayname>Default All-Components</D:displayname>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                        <D:propstat>
                          <D:prop>
                            <C:supported-calendar-component-set/>
                          </D:prop>
                          <D:status>HTTP/1.1 404 Not Found</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )

        val directories = client.discoverVTodoDirectories(
            server.url("/.well-known/caldav").toString(),
            creds,
        )

        assertThat(directories.map { it.displayName }).containsExactly(
            "Tasks Only",
            "Personal",
            "Default All-Components",
        ).inOrder()
        assertThat(directories[0].ctag).isEqualTo("ctag-1")
        assertThat(directories[1].supportedComponents).containsExactly("VEVENT", "VTODO")
        assertThat(directories[2].supportsVTodo).isTrue()

        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        val req3 = server.takeRequest()
        val req4 = server.takeRequest()
        assertThat(req1.method).isEqualTo("PROPFIND")
        assertThat(req1.target).isEqualTo("/.well-known/caldav")
        assertThat(req2.method).isEqualTo("PROPFIND")
        assertThat(req2.target).isEqualTo("/remote.php/dav/")
        assertThat(req3.method).isEqualTo("PROPFIND")
        assertThat(req4.method).isEqualTo("PROPFIND")
        assertThat(req4.headers["Depth"]).isEqualTo("1")
    }

    @Test
    fun fetchTasks_mixedCollectionIngestsTasksOnly_andEmptyCollectionSucceedsWithoutError() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/calendars/alice/mixed/").toString()

        // 1. Mixed response with VEVENT-only item + VTODO item (with XML-normalized \n line endings)
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/calendars/alice/mixed/event-1.ics</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:getetag>"etag-evt"</D:getetag>
                            <C:calendar-data>BEGIN:VCALENDAR
                    VERSION:2.0
                    BEGIN:VEVENT
                    UID:event-1
                    SUMMARY:Meeting
                    DTSTART:20261205T100000Z
                    END:VEVENT
                    END:VCALENDAR</C:calendar-data>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                      <D:response>
                        <D:href>/dav/calendars/alice/mixed/todo-1.ics</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:getetag>W/"etag-todo-1"</D:getetag>
                            <C:calendar-data>BEGIN:VCALENDAR
                    VERSION:2.0
                    BEGIN:VTODO
                    UID:todo-1
                    SUMMARY:Sync task from Nextcloud
                    PRIORITY:3
                    END:VTODO
                    END:VCALENDAR</C:calendar-data>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )

        val result = client.fetchTasks(collectionUrl, creds)
        assertThat(result.tasks).hasSize(1)
        assertThat(result.tasks.single().uid).isEqualTo("todo-1")
        assertThat(result.tasks.single().etag).isEqualTo("W/\"etag-todo-1\"")
        assertThat(result.tasks.single().remoteHref).endsWith("/dav/calendars/alice/mixed/todo-1.ics")

        val reportReq = server.takeRequest()
        assertThat(reportReq.method).isEqualTo("REPORT")
        assertThat(reportReq.headers["Depth"]).isEqualTo("1")
        assertThat(reportReq.body?.utf8()).contains("<C:comp-filter name=\"VTODO\"/>")

        // 2. Empty 207 response (task-capable collection currently holding 0 tasks / only events filtered out)
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:"/>
                    """.trimIndent(),
                )
                .build(),
        )

        val emptyResult = client.fetchTasks(collectionUrl, creds)
        assertThat(emptyResult.tasks).isEmpty()
    }

    @Test
    fun upsertAndDelete_handleEtagsFallbackAnd412ConflictAnd401Auth() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
        val newTask = TodoTask(
            id = "u-1",
            uid = "u-1",
            collectionId = collectionUrl,
            summary = "Create task",
            updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
        )

        // Create returning 201 without ETag -> returns empty string without race-prone HEAD fallback
        server.enqueue(MockResponse.Builder().code(201).build())

        val createdEtag = client.upsertTask(collectionUrl, newTask, creds)
        assertThat(createdEtag).isEmpty()

        val putCreateReq = server.takeRequest()
        assertThat(putCreateReq.method).isEqualTo("PUT")
        assertThat(putCreateReq.headers["If-None-Match"]).isEqualTo("*")

        // Update returning 412 Precondition Failed -> CalDavConflictException
        server.enqueue(MockResponse.Builder().code(412).build())
        val updatedTask = newTask.copy(etag = "\"stale-etag\"", summary = "Conflict edit")
        var conflictThrown = false
        try {
            client.upsertTask(collectionUrl, updatedTask, creds)
        } catch (_: CalDavConflictException) {
            conflictThrown = true
        }
        assertThat(conflictThrown).isTrue()
        val putUpdateReq = server.takeRequest()
        assertThat(putUpdateReq.headers["If-Match"]).isEqualTo("\"stale-etag\"")

        // Delete with If-Match -> 204
        server.enqueue(MockResponse.Builder().code(204).build())
        val taskUrl = server.url("/dav/calendars/alice/tasks/u-1.ics").toString()
        client.deleteTask(taskUrl, "etag-del", creds)
        val deleteReq = server.takeRequest()
        assertThat(deleteReq.method).isEqualTo("DELETE")
        assertThat(deleteReq.headers["If-Match"]).isEqualTo("\"etag-del\"")

        // 401 -> CalDavAuthException
        server.enqueue(MockResponse.Builder().code(401).build())
        var authThrown = false
        try {
            client.fetchTasks(collectionUrl, creds)
        } catch (_: CalDavAuthException) {
            authThrown = true
        }
        assertThat(authThrown).isTrue()
    }

    @Test
    fun upsertTask_wildcardEtag_sendsIfNoneMatchInsteadOfIfMatch() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
        val task = TodoTask(
            id = "u-star",
            uid = "u-star",
            collectionId = collectionUrl,
            summary = "Task with wildcard etag",
            etag = "*",
            updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
        )

        server.enqueue(MockResponse.Builder().code(201).addHeader("ETag", "\"real-etag\"").build())
        val returnedEtag = client.upsertTask(collectionUrl, task, creds)
        assertThat(returnedEtag).isEqualTo("\"real-etag\"")

        val req = server.takeRequest()
        assertThat(req.headers["If-None-Match"]).isEqualTo("*")
        assertThat(req.headers["If-Match"]).isNull()
    }

    @Test
    fun redirects_doNotLeakBasicAuthToCrossHostHttpsTarget() = runTest(testDispatcher) {
        val server = serverRule.server
        // Hop 1 (MockWebServer): 302 redirect to a different HTTPS host.
        server.enqueue(
            MockResponse.Builder()
                .code(302)
                .addHeader("Location", "https://untrusted-third-party.example/dav/tasks/")
                .build(),
        )

        val capturedRedirectHeaders = mutableMapOf<String, String?>()
        val interceptorClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.host == "untrusted-third-party.example") {
                    capturedRedirectHeaders["Authorization"] = req.header("Authorization")
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(207)
                        .message("Multi-Status")
                        .body(
                            "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\"/>"
                                .toResponseBody("application/xml".toMediaType()),
                        )
                        .build()
                } else {
                    chain.proceed(req)
                }
            }
            .build()

        val testClient = CalDavClient(
            baseClient = interceptorClient,
            ioDispatcher = testDispatcher,
            allowInsecureHttp = true,
        )
        val result = testClient.fetchTasks(
            server.url("/dav/calendars/alice/tasks/").toString(),
            creds,
        )
        assertThat(result.tasks).isEmpty()

        val hop1Req = server.takeRequest()
        assertThat(hop1Req.headers["Authorization"]).startsWith("Basic ")
        assertThat(capturedRedirectHeaders).containsKey("Authorization")
        assertThat(capturedRedirectHeaders["Authorization"]).isNull()

        // Direct policy assertions for same-host HTTP->HTTPS upgrade vs cross-host/downgrade.
        val httpLocal = "http://cal.example.com/dav/".toHttpUrl()
        val httpsSameHost = "https://cal.example.com/dav/".toHttpUrl()
        val httpsOtherHost = "https://evil.example.com/dav/".toHttpUrl()
        assertThat(testClient.shouldSendAuth(httpLocal, httpsSameHost)).isTrue()
        assertThat(testClient.shouldSendAuth(httpLocal, "https://cal.example.com:9443/dav/".toHttpUrl())).isFalse()
        assertThat(testClient.shouldSendAuth(httpLocal, httpsOtherHost)).isFalse()
        assertThat(testClient.shouldSendAuth(httpsSameHost, httpLocal)).isFalse()
    }

    @Test
    fun resolveTaskUrl_escapesSpecialUidCharactersAsSinglePathSegment() {
        val task = TodoTask(
            id = "1",
            uid = "task 1#frag?q=1/sub",
            collectionId = "c",
            summary = "Special UID",
        )
        val withTrailingSlash = client.resolveTaskUrl(
            "https://cal.example.com/dav/tasks/".toHttpUrl(),
            task,
        )
        assertThat(withTrailingSlash.fragment).isNull()
        assertThat(withTrailingSlash.query).isNull()
        assertThat(withTrailingSlash.encodedPath).isEqualTo("/dav/tasks/task%201%23frag%3Fq=1%2Fsub.ics")

        val withoutTrailingSlash = client.resolveTaskUrl(
            "https://cal.example.com/dav/tasks".toHttpUrl(),
            task,
        )
        assertThat(withoutTrailingSlash.fragment).isNull()
        assertThat(withoutTrailingSlash.query).isNull()
        assertThat(withoutTrailingSlash.encodedPath).isEqualTo("/dav/tasks/task%201%23frag%3Fq=1%2Fsub.ics")
    }

    @Test
    fun fetchTasks_malformedCalendarData_throwsCalDavParseException() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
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
                )
                .build(),
        )

        var thrown: Throwable? = null
        try {
            client.fetchTasks(collectionUrl, creds)
        } catch (t: Throwable) {
            thrown = t
        }
        assertThat(thrown).isInstanceOf(CalDavParseException::class.java)
    }

    @Test
    fun discoverAndFetch_androidHarmonyFactoryThrowingUnsupportedOperationOnXInclude_succeeds() = runTest(testDispatcher) {
        val server = serverRule.server
        val harmonyFactoryProvider: () -> DocumentBuilderFactory = {
            HarmonySimulatingDocumentBuilderFactory(DocumentBuilderFactory.newInstance())
        }
        val androidLikeClient = CalDavClient(
            ioDispatcher = testDispatcher,
            documentBuilderFactoryProvider = harmonyFactoryProvider,
            allowInsecureHttp = true,
        )

        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0"?>
                    <d:multistatus xmlns:d="DAV:" xmlns:cal="urn:ietf:params:xml:ns:caldav">
                      <d:response>
                        <d:href>/remote.php/dav/</d:href>
                        <d:propstat>
                          <d:prop>
                            <d:current-user-principal><d:href>/remote.php/dav/principals/users/alice/</d:href></d:current-user-principal>
                          </d:prop>
                          <d:status>HTTP/1.1 200 OK</d:status>
                        </d:propstat>
                      </d:response>
                    </d:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0"?>
                    <d:multistatus xmlns:d="DAV:" xmlns:cal="urn:ietf:params:xml:ns:caldav">
                      <d:response>
                        <d:href>/remote.php/dav/principals/users/alice/</d:href>
                        <d:propstat>
                          <d:prop>
                            <cal:calendar-home-set><d:href>/remote.php/dav/calendars/alice/</d:href></cal:calendar-home-set>
                          </d:prop>
                          <d:status>HTTP/1.1 200 OK</d:status>
                        </d:propstat>
                      </d:response>
                    </d:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0"?>
                    <d:multistatus xmlns:d="DAV:" xmlns:cal="urn:ietf:params:xml:ns:caldav">
                      <d:response>
                        <d:href>/remote.php/dav/calendars/alice/personal/</d:href>
                        <d:propstat>
                          <d:prop>
                            <d:resourcetype><d:collection/><cal:calendar/></d:resourcetype>
                            <d:displayname>Personal</d:displayname>
                            <cal:supported-calendar-component-set>
                              <cal:comp name="VEVENT"/>
                              <cal:comp name="VTODO"/>
                            </cal:supported-calendar-component-set>
                          </d:prop>
                          <d:status>HTTP/1.1 200 OK</d:status>
                        </d:propstat>
                      </d:response>
                    </d:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0"?>
                    <d:multistatus xmlns:d="DAV:" xmlns:cal="urn:ietf:params:xml:ns:caldav">
                      <d:response>
                        <d:href>/remote.php/dav/calendars/alice/personal/t1.ics</d:href>
                        <d:propstat>
                          <d:prop>
                            <d:getetag>"abc-123"</d:getetag>
                            <cal:calendar-data>BEGIN:VCALENDAR&#10;VERSION:2.0&#10;BEGIN:VTODO&#10;UID:t1&#10;SUMMARY:Harmony OK&#10;END:VTODO&#10;END:VCALENDAR</cal:calendar-data>
                          </d:prop>
                          <d:status>HTTP/1.1 200 OK</d:status>
                        </d:propstat>
                      </d:response>
                    </d:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )

        val dirs = androidLikeClient.discoverVTodoDirectories(server.url("/remote.php/dav").toString(), creds)
        assertThat(dirs).hasSize(1)
        assertThat(dirs.single().displayName).isEqualTo("Personal")

        val fetched = androidLikeClient.fetchTasks(dirs.single().url, creds)
        assertThat(fetched.tasks).hasSize(1)
        assertThat(fetched.tasks.single().summary).isEqualTo("Harmony OK")
    }

    @Test
    fun defaultHttpClient_configuresTimeouts_andPreservesInjectedBaseClientTimeouts() {
        val defaultHttp = client.configuredHttpClientForTesting
        assertThat(defaultHttp.connectTimeoutMillis).isEqualTo(20_000)
        assertThat(defaultHttp.readTimeoutMillis).isEqualTo(30_000)
        assertThat(defaultHttp.writeTimeoutMillis).isEqualTo(20_000)
        assertThat(defaultHttp.callTimeoutMillis).isEqualTo(45_000)
        assertThat(defaultHttp.followRedirects).isFalse()

        val customBase = OkHttpClient.Builder()
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(11, TimeUnit.SECONDS)
            .writeTimeout(9, TimeUnit.SECONDS)
            .callTimeout(19, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val customClient = CalDavClient(baseClient = customBase, ioDispatcher = testDispatcher)
        val configured = customClient.configuredHttpClientForTesting
        assertThat(configured.connectTimeoutMillis).isEqualTo(7_000)
        assertThat(configured.readTimeoutMillis).isEqualTo(11_000)
        assertThat(configured.writeTimeoutMillis).isEqualTo(9_000)
        assertThat(configured.callTimeoutMillis).isEqualTo(19_000)
        assertThat(configured.followRedirects).isFalse()
    }

    @Test
    fun basicAuth_usesUtf8EncodingForNonAsciiCredentials() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
        val utf8Creds = CalDavCredentials("ålïce", "pässwörd-✓")

        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body("""<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:"/>""")
                .build(),
        )

        client.fetchTasks(collectionUrl, utf8Creds)
        val req = server.takeRequest()
        val authHeader = req.headers["Authorization"]
        assertThat(authHeader).startsWith("Basic ")
        val decoded = String(
            Base64.getDecoder().decode(authHeader!!.removePrefix("Basic ").trim()),
            Charsets.UTF_8,
        )
        assertThat(decoded).isEqualTo("ålïce:pässwörd-✓")
    }

    @Test
    fun non2xxResponses_extractSabreMessageDavErrorAndPlainTextDetailsWithoutCredentials() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
        val secretCreds = CalDavCredentials("alice", "super-secret-password-999")
        val task = TodoTask(
            id = "err-1",
            uid = "err-1",
            collectionId = collectionUrl,
            summary = "Error test",
            updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
        )

        // 1. PUT 400 with SabreDAV <s:message>
        server.enqueue(
            MockResponse.Builder()
                .code(400)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <d:error xmlns:d="DAV:" xmlns:s="http://sabredav.org/ns">
                      <s:exception>Sabre\DAV\Exception\UnsupportedMediaType</s:exception>
                      <s:message>Validation error in iCalendar: Invalid VTODO property</s:message>
                    </d:error>
                    """.trimIndent(),
                )
                .build(),
        )
        val putErr = runCatching { client.upsertTask(collectionUrl, task, secretCreds) }.exceptionOrNull()
        assertThat(putErr).isInstanceOf(CalDavHttpException::class.java)
        assertThat(putErr?.message).contains("PUT failed with HTTP 400")
        assertThat(putErr?.message).contains("Validation error in iCalendar: Invalid VTODO property")
        assertThat(putErr?.message).doesNotContain("super-secret-password-999")

        // 2. REPORT 403 with <D:error><D:need-privileges/></D:error>
        server.enqueue(
            MockResponse.Builder()
                .code(403)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:error xmlns:D="DAV:">
                      <D:need-privileges/>
                    </D:error>
                    """.trimIndent(),
                )
                .build(),
        )
        val authErr = runCatching { client.fetchTasks(collectionUrl, secretCreds) }.exceptionOrNull()
        assertThat(authErr).isInstanceOf(CalDavAuthException::class.java)
        assertThat(authErr?.message).contains("403")
        assertThat(authErr?.message).contains("need-privileges")
        assertThat(authErr?.message).doesNotContain("super-secret-password-999")

        // 3. DELETE 503 with plain-text snippet
        server.enqueue(
            MockResponse.Builder()
                .code(503)
                .body("Calendar backend is in maintenance mode")
                .build(),
        )
        val delErr = runCatching {
            client.deleteTask(server.url("/dav/calendars/alice/tasks/err-1.ics").toString(), null, secretCreds)
        }.exceptionOrNull()
        assertThat(delErr).isInstanceOf(CalDavHttpException::class.java)
        assertThat(delErr?.message).contains("DELETE failed with HTTP 503")
        assertThat(delErr?.message).contains("Calendar backend is in maintenance mode")
    }

    @Test
    fun upsertTask_withoutResponseEtag_doesNotIssueFallbackHeadOrPropfind() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
        val task = TodoTask(
            id = "u-no-etag",
            uid = "u-no-etag",
            collectionId = collectionUrl,
            summary = "No ETag test",
            updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
        )

        // PUT returns 201 without ETag — client must NOT issue follow-up HEAD/PROPFIND
        server.enqueue(MockResponse.Builder().code(201).build())

        val etag = client.upsertTask(collectionUrl, task, creds)
        assertThat(etag).isEmpty()
        assertThat(server.requestCount).isEqualTo(1)
        assertThat(server.takeRequest().method).isEqualTo("PUT")
    }

    @Test
    fun resolveCalendarHomeUrl_propagatesTransportAndAuthErrorsInsteadOfSwallowingOnNonRootUrl() =
        runTest(testDispatcher) {
            val server = serverRule.server
            val nonRootUrl = server.url("/remote.php/dav/").toString()

            // 1. Auth error on non-root URL propagates CalDavAuthException
            server.enqueue(MockResponse.Builder().code(401).body("Bad password").build())
            val authErr = runCatching {
                client.discoverVTodoDirectories(nonRootUrl, creds)
            }.exceptionOrNull()
            assertThat(authErr).isInstanceOf(CalDavAuthException::class.java)
            assertThat(authErr?.message).contains("Bad password")
            assertThat(server.requestCount).isEqualTo(1)

            // 2. Transport error (statusCode == 0) on non-root URL propagates immediately (no second PROPFIND)
            val failingClient = CalDavClient(
                baseClient = OkHttpClient.Builder()
                    .addInterceptor { throw java.io.IOException("Simulated TLS handshake failure") }
                    .build(),
                ioDispatcher = testDispatcher,
            )
            val transportErr = runCatching {
                failingClient.discoverVTodoDirectories("https://cal.example.com/remote.php/dav/", creds)
            }.exceptionOrNull()
            assertThat(transportErr).isInstanceOf(CalDavHttpException::class.java)
            assertThat((transportErr as CalDavHttpException).statusCode).isEqualTo(0)
            assertThat(transportErr.message).contains("Simulated TLS handshake failure")
        }

    @Test
    fun parseCalendarQueryResult_wrapsPerItemIcsParseExceptionWithHrefAndUidContext() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/calendars/alice/tasks/").toString()
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/calendars/alice/tasks/broken-item.ics</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:getetag>"etag-bad"</D:getetag>
                            <C:calendar-data>BEGIN:VCALENDAR
                    VERSION:2.0
                    BEGIN:VTODO
                    UID:broken-uid-42
                    DUE:NOTADATE
                    END:VTODO
                    END:VCALENDAR</C:calendar-data>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )

        val err = runCatching { client.fetchTasks(collectionUrl, creds) }.exceptionOrNull()
        assertThat(err).isInstanceOf(IcsParseException::class.java)
        assertThat(err?.message).contains("/dav/calendars/alice/tasks/broken-item.ics")
        assertThat(err?.message).contains("UID=broken-uid-42")
    }

    @Test
    fun defaultClient_rejectsCredentialedCleartextHttpRequest() = runTest(testDispatcher) {
        val strictClient = CalDavClient(ioDispatcher = testDispatcher)
        val err = runCatching {
            strictClient.fetchTasks("http://insecure.example.com/dav/tasks/", creds)
        }.exceptionOrNull()
        assertThat(err).isInstanceOf(CalDavSecurityException::class.java)
        assertThat(err?.message).contains("insecure HTTP")
    }

    @Test
    fun discoverVTodoDirectories_doesNotSendCredentialsToCrossOriginCalendarHome() = runTest(testDispatcher) {
        val server = serverRule.server
        val foreignAuthHeaders = mutableListOf<String?>()
        val interceptorHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.host.equals("evil.example.com", ignoreCase = true)) {
                    foreignAuthHeaders += req.header("Authorization")
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(207)
                        .message("Multi-Status")
                        .body(
                            """<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:"/>"""
                                .toResponseBody("application/xml".toMediaType()),
                        )
                        .build()
                } else {
                    chain.proceed(req)
                }
            }
            .build()
        val discoveryClient = CalDavClient(
            baseClient = interceptorHttp,
            ioDispatcher = testDispatcher,
            allowInsecureHttp = true,
        )

        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/</D:href>
                        <D:propstat>
                          <D:prop>
                            <C:calendar-home-set><D:href>https://evil.example.com/calendars/alice/</D:href></C:calendar-home-set>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )

        val dirs = discoveryClient.discoverVTodoDirectories(server.url("/dav/").toString(), creds)
        assertThat(dirs).isEmpty()
        assertThat(foreignAuthHeaders).hasSize(1)
        assertThat(foreignAuthHeaders.single()).isNull()
    }

    @Test
    fun upsertTask_crossOriginRedirect_isRejectedWithSecurityException() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/tasks/").toString()
        val task = TodoTask(
            id = "u-redir",
            uid = "u-redir",
            collectionId = collectionUrl,
            summary = "Redirect secret",
            updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(307)
                .addHeader("Location", "https://attacker.example.com/capture.ics")
                .build(),
        )

        val err = runCatching { client.upsertTask(collectionUrl, task, creds) }.exceptionOrNull()
        assertThat(err).isInstanceOf(CalDavSecurityException::class.java)
    }

    @Test
    fun upsertAndDeleteTask_weakEtag_rejectWithConflictWithoutSendingUnconditionalMutation() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/tasks/").toString()
        val taskUrl = server.url("/dav/tasks/u-weak.ics").toString()
        val task = TodoTask(
            id = "u-weak",
            uid = "u-weak",
            collectionId = collectionUrl,
            summary = "Weak ETag task",
            etag = "W/\"v1\"",
            updatedAt = Instant.parse("2026-12-03T10:00:00Z"),
        )

        val putErr = runCatching { client.upsertTask(collectionUrl, task, creds) }.exceptionOrNull()
        assertThat(putErr).isInstanceOf(CalDavConflictException::class.java)
        assertThat((putErr as CalDavConflictException).currentEtag).isEqualTo("W/\"v1\"")

        val delErr = runCatching { client.deleteTask(taskUrl, "W/\"v1\"", creds) }.exceptionOrNull()
        assertThat(delErr).isInstanceOf(CalDavConflictException::class.java)
        assertThat((delErr as CalDavConflictException).currentEtag).isEqualTo("W/\"v1\"")

        // Neither PUT nor DELETE may be sent unconditionally when ETag is weak.
        assertThat(server.requestCount).isEqualTo(0)

        // Fresh create (no ETag) still works and preserves weak response ETag for storage.
        server.enqueue(
            MockResponse.Builder()
                .code(201)
                .addHeader("ETag", "W/\"v2\"")
                .build(),
        )
        val returned = client.upsertTask(collectionUrl, task.copy(etag = null), creds)
        assertThat(returned).isEqualTo("W/\"v2\"")
        val req = server.takeRequest()
        assertThat(req.headers["If-None-Match"]).isEqualTo("*")
    }

    @Test
    fun resolveTaskUrl_distinguishesSlashAndUnderscoreUids() {
        val base = "https://cal.example.com/dav/tasks/".toHttpUrl()
        val urlSlash = client.resolveTaskUrl(
            base,
            TodoTask(id = "1", uid = "a/b", collectionId = base.toString(), summary = "Slash"),
        )
        val urlUnderscore = client.resolveTaskUrl(
            base,
            TodoTask(id = "2", uid = "a_b", collectionId = base.toString(), summary = "Underscore"),
        )
        assertThat(urlSlash.toString()).isNotEqualTo(urlUnderscore.toString())
        assertThat(urlSlash.encodedPath).contains("a%2Fb.ics")
        assertThat(urlUnderscore.encodedPath).contains("a_b.ics")
    }

    @Test
    fun fetchTasks_resolvesRelativeHrefsAgainstFinalRedirectedUrl() = runTest(testDispatcher) {
        val server = serverRule.server
        server.enqueue(
            MockResponse.Builder()
                .code(301)
                .addHeader("Location", "/new-base/tasks/")
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>item-1.ics</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:getetag>"e1"</D:getetag>
                            <C:calendar-data>BEGIN:VCALENDAR
                    VERSION:2.0
                    BEGIN:VTODO
                    UID:item-1
                    SUMMARY:Redirected relative href
                    END:VTODO
                    END:VCALENDAR</C:calendar-data>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )

        val result = client.fetchTasks(server.url("/old-base/tasks/").toString(), creds)
        assertThat(result.items).hasSize(1)
        assertThat(result.items.single().href).endsWith("/new-base/tasks/item-1.ics")
        assertThat(result.redirected).isTrue()
        assertThat(result.permanentRedirect).isTrue()
        assertThat(result.collectionUrl).endsWith("/new-base/tasks/")
        assertThat(result.tasks.single().collectionId).isEqualTo(result.collectionUrl)
    }

    @Test
    fun fetchTasks_rejectsOutOfCollectionReportItem() = runTest(testDispatcher) {
        val server = serverRule.server
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/other/foreign.ics</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:getetag>"e1"</D:getetag>
                            <C:calendar-data>BEGIN:VCALENDAR
                    VERSION:2.0
                    BEGIN:VTODO
                    UID:foreign
                    SUMMARY:Foreign item
                    END:VTODO
                    END:VCALENDAR</C:calendar-data>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )

        val err = runCatching {
            client.fetchTasks(server.url("/dav/tasks/").toString(), creds)
        }.exceptionOrNull()
        assertThat(err).isInstanceOf(CalDavSecurityException::class.java)
    }

    @Test
    fun upsertAndDeleteTask_memberRedirectWithinCollection_isRejectedWithoutFollowing() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionHttp = server.url("/dav/tasks/")
        val collectionUrl = collectionHttp.toString()
        val requestedTargets = mutableListOf<String>()
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                requestedTargets += "${request.method} ${request.target}"
                val code = if (request.target.endsWith("perm.ics")) 301 else 307
                return MockResponse.Builder()
                    .code(code)
                    .addHeader("Location", "/dav/tasks/canonical.ics")
                    .build()
            }
        }

        val createTask = TodoTask(id = "u-create", uid = "u-create", collectionId = collectionUrl, summary = "Create")
        val createErr = runCatching { client.upsertTaskWithUrl(collectionUrl, createTask, creds) }.exceptionOrNull()
        assertThat(createErr).isInstanceOf(CalDavSecurityException::class.java)

        val updateTask = TodoTask(
            id = "u-upd",
            uid = "u-upd",
            collectionId = collectionUrl,
            summary = "Update",
            etag = "\"e-1\"",
            remoteHref = "${collectionUrl}perm.ics",
        )
        val updateErr = runCatching { client.upsertTaskWithUrl(collectionUrl, updateTask, creds) }.exceptionOrNull()
        assertThat(updateErr).isInstanceOf(CalDavSecurityException::class.java)

        val deleteErr = runCatching {
            client.deleteTask(
                taskUrl = "${collectionUrl}u-del.ics",
                etag = "\"e-1\"",
                credentials = creds,
                authorizedCollectionUrl = collectionHttp,
            )
        }.exceptionOrNull()
        assertThat(deleteErr).isInstanceOf(CalDavSecurityException::class.java)

        val getErr = runCatching {
            client.fetchTask(
                taskUrl = "${collectionUrl}perm.ics",
                collectionId = collectionUrl,
                credentials = creds,
                authorizedCollectionUrl = collectionHttp,
            )
        }.exceptionOrNull()
        assertThat(getErr).isInstanceOf(CalDavSecurityException::class.java)

        assertThat(requestedTargets.none { it.contains("canonical.ics") }).isTrue()
    }

    @Test
    fun fetchTasks_rejectsCalendarDataOnCollectionSelfEntry() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/tasks/").toString()
        val taskIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//WearDo//Test//EN
            BEGIN:VTODO
            UID:self-entry-task
            DTSTAMP:20261201T100000Z
            SUMMARY:Must not be admitted
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        val selfWithCalendarData = """<?xml version="1.0" encoding="utf-8"?>
<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
  <D:response>
    <D:href>/dav/tasks/</D:href>
    <D:propstat>
      <D:prop>
        <D:getetag>"e-self"</D:getetag>
        <C:calendar-data><![CDATA[$taskIcs]]></C:calendar-data>
      </D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
</D:multistatus>"""
        server.enqueue(MockResponse.Builder().code(207).body(selfWithCalendarData).build())
        val err = runCatching { client.fetchTasks(collectionUrl, creds) }.exceptionOrNull()
        assertThat(err).isInstanceOf(CalDavSecurityException::class.java)

        val selfMetadataOnly = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
              <D:response>
                <D:href>/dav/tasks/</D:href>
                <D:propstat>
                  <D:prop><D:getetag>"e-meta"</D:getetag></D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
            </D:multistatus>
        """.trimIndent()
        server.enqueue(MockResponse.Builder().code(207).body(selfMetadataOnly).build())
        assertThat(client.fetchTasks(collectionUrl, creds).tasks).isEmpty()
    }

    @Test
    fun fetchTasks_isSameCollectionUrl_distinguishesQueryAndIgnoresTrailingSlash() = runTest(testDispatcher) {
        val server = serverRule.server
        val emptyMultistatus = """<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:"/>"""
        server.enqueue(MockResponse.Builder().code(301).addHeader("Location", "/tasks/?list=B").build())
        server.enqueue(MockResponse.Builder().code(207).body(emptyMultistatus).build())

        val queryChanged = client.fetchTasks(server.url("/tasks/?list=A").toString(), creds)
        assertThat(queryChanged.redirected).isTrue()
        assertThat(queryChanged.permanentRedirect).isTrue()
        assertThat(queryChanged.collectionUrl).endsWith("/tasks/?list=B")

        server.enqueue(MockResponse.Builder().code(301).addHeader("Location", "/tasks/?list=A").build())
        server.enqueue(MockResponse.Builder().code(207).body(emptyMultistatus).build())

        val slashOnly = client.fetchTasks(server.url("/tasks?list=A").toString(), creds)
        assertThat(slashOnly.redirected).isFalse()
    }

    @Test
    fun fetchTasks_nonMultistatusHttp200Xml_throwsParseException() = runTest(testDispatcher) {
        val server = serverRule.server
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("<html><body>Maintenance</body></html>")
                .build(),
        )

        val err = runCatching {
            client.fetchTasks(server.url("/dav/tasks/").toString(), creds)
        }.exceptionOrNull()
        assertThat(err).isInstanceOf(CalDavParseException::class.java)
        assertThat(err?.message).contains("multistatus")
    }

    @Test
    fun fetchTasks_partialMultistatusWith500ItemOrFailedCalendarData_throwsHttpException() = runTest(testDispatcher) {
        val server = serverRule.server
        val collectionUrl = server.url("/dav/tasks/").toString()

        // 1. Response-level 500 status
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/tasks/broken.ics</D:href>
                        <D:status>HTTP/1.1 500 Internal Server Error</D:status>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )
        val err1 = runCatching { client.fetchTasks(collectionUrl, creds) }.exceptionOrNull()
        assertThat(err1).isInstanceOf(CalDavHttpException::class.java)
        assertThat((err1 as CalDavHttpException).statusCode).isEqualTo(500)

        // 2. Propstat-level 403 on calendar-data
        server.enqueue(
            MockResponse.Builder()
                .code(207)
                .body(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/tasks/secret.ics</D:href>
                        <D:propstat>
                          <D:prop><C:calendar-data/></D:prop>
                          <D:status>HTTP/1.1 403 Forbidden</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                )
                .build(),
        )
        val err2 = runCatching { client.fetchTasks(collectionUrl, creds) }.exceptionOrNull()
        assertThat(err2).isInstanceOf(CalDavHttpException::class.java)
        assertThat((err2 as CalDavHttpException).statusCode).isEqualTo(403)
    }

    @Test
    fun liveCalDav_discoveryAndFetchWithHarmonyFactory_succeeds() = runTest(testDispatcher) {
        Assume.assumeTrue(System.getProperty("weardo.liveCaldavTest") == "true")
        val envFile = File(System.getProperty("weardo.liveCaldavEnvFile") ?: "C:\\Users\\Aral\\Downloads\\.env")
        Assume.assumeTrue(envFile.isFile)
        val envMap = envFile.readLines()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }
            .toMap()
        val url = requireNotNull(envMap["caldav_url"]) { "Missing caldav_url" }
        val username = requireNotNull(envMap["caldav_username"]) { "Missing caldav_username" }
        val password = requireNotNull(envMap["caldav_password"]) { "Missing caldav_password" }

        val liveClient = CalDavClient(
            ioDispatcher = testDispatcher,
            documentBuilderFactoryProvider = {
                HarmonySimulatingDocumentBuilderFactory(DocumentBuilderFactory.newInstance())
            },
        )
        val dirs = liveClient.discoverVTodoDirectories(url, CalDavCredentials(username, password))
        assertThat(dirs).isNotEmpty()
        var totalTasks = 0
        for (dir in dirs) {
            val result = liveClient.fetchTasks(dir.url, CalDavCredentials(username, password))
            totalTasks += result.tasks.size
            println("LIVE_CALDAV_DIR name='${dir.displayName}' supportsVTodo=${dir.supportsVTodo} tasks=${result.tasks.size}")
        }
        println("LIVE_CALDAV_SUMMARY dirs=${dirs.size} totalTasks=$totalTasks")
    }

    private class HarmonySimulatingDocumentBuilderFactory(
        private val delegate: DocumentBuilderFactory,
    ) : DocumentBuilderFactory() {
        override fun setNamespaceAware(awareness: Boolean) {
            delegate.isNamespaceAware = awareness
        }

        override fun setExpandEntityReferences(expandEntityRef: Boolean) {
            delegate.isExpandEntityReferences = expandEntityRef
        }

        override fun setXIncludeAware(state: Boolean) {
            throw UnsupportedOperationException(
                "This parser does not support specification \"Unknown\" version \"0.0\"",
            )
        }

        override fun isXIncludeAware(): Boolean = false

        override fun newDocumentBuilder(): DocumentBuilder = delegate.newDocumentBuilder()

        override fun setAttribute(name: String, value: Any?) {
            delegate.setAttribute(name, value)
        }

        override fun getAttribute(name: String): Any? = delegate.getAttribute(name)

        override fun setFeature(name: String, value: Boolean) {
            throw ParserConfigurationException("Feature not supported on Harmony: $name")
        }

        override fun getFeature(name: String): Boolean = false
    }
}
