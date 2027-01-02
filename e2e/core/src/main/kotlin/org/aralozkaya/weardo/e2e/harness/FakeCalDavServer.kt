package org.aralozkaya.weardo.e2e.harness

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Credentials
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.rules.ExternalResource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Stateful RFC 4791 / RFC 5397 / RFC 6764 CalDAV test server backed by `mockwebserver3` (`OkHttp 5.3.2`).
 * Supports principal/home discovery, Depth:1 directory capability enumeration, `REPORT calendar-query`
 * and `calendar-multiget`, `PUT`/`DELETE` with `If-None-Match` / `If-Match` / `412`, auth `401`/`403`,
 * redirect chains, and deterministic fault injection.
 */
class FakeCalDavServer(
    private val username: String = "alice",
    private val password: String = "secret",
) : ExternalResource(), AutoCloseable {

    data class CollectionConfig(
        val path: String,
        val displayName: String,
        val isCalendar: Boolean = true,
        val isScheduleMailbox: Boolean = false,
        val supportedComponents: Set<String>? = setOf("VTODO"),
        var ctag: String = "ctag-init",
        var syncToken: String = "sync-init",
    )

    data class ServerResource(
        val fileName: String,
        var rawIcs: String,
        var etag: String,
        var containsVTodo: Boolean,
        var containsVEvent: Boolean = false,
    )

    private val etagCounter = AtomicInteger(1)
    private val collectionRevisionCounter = AtomicInteger(1)
    private val collections = ConcurrentHashMap<String, CollectionConfig>()
    private val resourcesByCollection = ConcurrentHashMap<String, ConcurrentHashMap<String, ServerResource>>()
    private val forcedResponses = ArrayDeque<ForcedResponse>()
    private val _recordedRequests = CopyOnWriteArrayList<RecordedRequest>()

    @Volatile
    var requireAuth: Boolean = true

    @Volatile
    var rejectWithForbidden: Boolean = false

    @Volatile
    var redirectWellKnownToDav: Boolean = true

    @Volatile
    var redirectStatusCode: Int = 301

    @Volatile
    private var latencyMs: Long = 0L

    val server: MockWebServer = MockWebServer()
    val recordedRequests: List<RecordedRequest> get() = _recordedRequests.toList()

    private data class ForcedResponse(
        val methodFilter: String?,
        val depthFilter: String?,
        val response: MockResponse,
    )

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                _recordedRequests += request
                return handleRequest(request)
            }
        }
    }

    override fun before() {
        start()
    }

    override fun after() {
        close()
    }

    fun start() {
        server.start()
    }

    override fun close() {
        runCatching { server.close() }
    }

    fun url(path: String): String = server.url(path).toString()

    fun wellKnownUrl(): String = url("/.well-known/caldav")

    fun davRootUrl(): String = url("/dav/")

    fun calendarHomeUrl(): String = url("/dav/calendars/$username/")

    fun configureStandardNextcloudCollections() {
        clearCollections()
        addCollection(
            CollectionConfig(
                path = "/dav/calendars/$username/tasks-only/",
                displayName = "Tasks Only",
                supportedComponents = setOf("VTODO"),
                ctag = "ctag-tasks-1",
                syncToken = "http://weardo.test/ns/sync/tasks-1",
            ),
        )
        addCollection(
            CollectionConfig(
                path = "/dav/calendars/$username/mixed/",
                displayName = "Personal Mixed",
                supportedComponents = setOf("VEVENT", "VTODO"),
                ctag = "ctag-mixed-1",
                syncToken = "http://weardo.test/ns/sync/mixed-1",
            ),
        )
        addCollection(
            CollectionConfig(
                path = "/dav/calendars/$username/events-only/",
                displayName = "Holidays",
                supportedComponents = setOf("VEVENT"),
                ctag = "ctag-events-1",
                syncToken = "http://weardo.test/ns/sync/events-1",
            ),
        )
        addCollection(
            CollectionConfig(
                path = "/dav/calendars/$username/shared-empty/",
                displayName = "Shared Empty Tasks",
                supportedComponents = setOf("VEVENT", "VTODO"),
                ctag = "ctag-empty-1",
                syncToken = "http://weardo.test/ns/sync/empty-1",
            ),
        )
        addCollection(
            CollectionConfig(
                path = "/dav/calendars/$username/non-calendar/",
                displayName = "Attachments Folder",
                isCalendar = false,
                supportedComponents = null,
            ),
        )
    }

    fun clearCollections() {
        collections.clear()
        resourcesByCollection.clear()
    }

    fun addCollection(config: CollectionConfig) {
        val normalizedPath = normalizeDirPath(config.path)
        collections[normalizedPath] = config.copy(path = normalizedPath)
        resourcesByCollection.putIfAbsent(normalizedPath, ConcurrentHashMap())
    }

    fun seedTask(
        collectionPath: String,
        task: TodoTask,
        etag: String = nextEtag(),
        fileName: String = "${task.uid}.ics",
    ): ServerResource {
        val dir = normalizeDirPath(collectionPath)
        val rawIcs = IcsCodec.exportTasks(listOf(task.copy(etag = null)))
        val resource = ServerResource(
            fileName = fileName,
            rawIcs = rawIcs,
            etag = normalizeQuotedEtag(etag),
            containsVTodo = true,
            containsVEvent = false,
        )
        resourcesByCollection.computeIfAbsent(dir) { ConcurrentHashMap() }[fileName] = resource
        bumpCollectionTokens(dir)
        return resource
    }

    fun seedRawResource(
        collectionPath: String,
        fileName: String,
        rawIcs: String,
        etag: String = nextEtag(),
        containsVTodo: Boolean = rawIcs.contains("BEGIN:VTODO", ignoreCase = true),
        containsVEvent: Boolean = rawIcs.contains("BEGIN:VEVENT", ignoreCase = true),
    ): ServerResource {
        val dir = normalizeDirPath(collectionPath)
        val resource = ServerResource(
            fileName = fileName,
            rawIcs = rawIcs,
            etag = normalizeQuotedEtag(etag),
            containsVTodo = containsVTodo,
            containsVEvent = containsVEvent,
        )
        resourcesByCollection.computeIfAbsent(dir) { ConcurrentHashMap() }[fileName] = resource
        bumpCollectionTokens(dir)
        return resource
    }

    fun getResource(collectionPath: String, fileName: String): ServerResource? =
        resourcesByCollection[normalizeDirPath(collectionPath)]?.get(fileName)

    fun listResources(collectionPath: String): List<ServerResource> =
        resourcesByCollection[normalizeDirPath(collectionPath)]?.values?.toList().orEmpty()

    fun rotateServerResource(
        collectionPath: String,
        fileName: String,
        updatedTask: TodoTask,
        newEtag: String = nextEtag(),
    ): ServerResource = seedTask(
        collectionPath = collectionPath,
        task = updatedTask,
        etag = newEtag,
        fileName = fileName,
    )

    fun setLatency(ms: Long) {
        latencyMs = ms.coerceAtLeast(0L)
    }

    @Synchronized
    fun enqueueStatus(
        code: Int,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
        methodFilter: String? = null,
        depthFilter: String? = null,
    ) {
        val builder = MockResponse.Builder().code(code)
        headers.forEach { (k, v) -> builder.addHeader(k, v) }
        if (body.isNotEmpty()) {
            builder.body(body)
        }
        forcedResponses.addLast(ForcedResponse(methodFilter, depthFilter, builder.build()))
    }

    @Synchronized
    fun simulateMalformedXml(count: Int = 1, methodFilter: String? = null) {
        repeat(count) {
            enqueueStatus(
                code = 207,
                body = "<?xml version=\"1.0\"?><D:multistatus xmlns:D=\"DAV:\"><D:response><D:href>/broken",
                methodFilter = methodFilter,
            )
        }
    }

    @Synchronized
    private fun pollForcedResponse(method: String, depth: String?): MockResponse? {
        val idx = forcedResponses.indexOfFirst { forced ->
            (forced.methodFilter == null || forced.methodFilter.equals(method, ignoreCase = true)) &&
                (forced.depthFilter == null || forced.depthFilter == depth)
        }
        return if (idx >= 0) forcedResponses.removeAt(idx).response else null
    }

    private fun handleRequest(request: RecordedRequest): MockResponse {
        val delay = latencyMs
        if (delay > 0L) {
            Thread.sleep(delay)
        }
        val method = request.method.uppercase()
        pollForcedResponse(method, request.headers["Depth"])?.let { return it }

        val targetPath = request.url.encodedPath
        if (targetPath == "/.well-known/caldav" && redirectWellKnownToDav) {
            return MockResponse.Builder()
                .code(redirectStatusCode)
                .addHeader("Location", "/dav/")
                .build()
        }

        if (rejectWithForbidden) {
            return MockResponse.Builder().code(403).body("Forbidden").build()
        }

        if (requireAuth) {
            val expectedAuth = Credentials.basic(username, password)
            if (request.headers["Authorization"] != expectedAuth) {
                return MockResponse.Builder()
                    .code(401)
                    .addHeader("WWW-Authenticate", "Basic realm=\"WearDoTest\"")
                    .build()
            }
        }

        return when (method) {
            "PROPFIND" -> handlePropfind(targetPath, request.headers["Depth"] ?: "0")
            "REPORT" -> handleReport(targetPath, request.body?.utf8().orEmpty())
            "PUT" -> handlePut(targetPath, request)
            "DELETE" -> handleDelete(targetPath, request)
            "HEAD", "GET" -> handleGetOrHead(targetPath, includeBody = method == "GET")
            else -> MockResponse.Builder().code(405).build()
        }
    }

    private fun handlePropfind(path: String, depth: String): MockResponse {
        val normalized = normalizeDirPath(path)
        val homePath = "/dav/calendars/$username/"
        val principalPath = "/dav/principals/users/$username/"

        if (normalized == "/dav/" || normalized == "/.well-known/caldav/") {
            val xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>$normalized</D:href>
                    <D:propstat>
                      <D:prop>
                        <D:current-user-principal><D:href>$principalPath</D:href></D:current-user-principal>
                      </D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            return xml207(xml)
        }

        if (normalized == principalPath) {
            val xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>$principalPath</D:href>
                    <D:propstat>
                      <D:prop>
                        <C:calendar-home-set><D:href>$homePath</D:href></C:calendar-home-set>
                      </D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            return xml207(xml)
        }

        if (normalized == homePath) {
            if (depth == "0") {
                val xml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>$homePath</D:href>
                        <D:propstat>
                          <D:prop>
                            <C:calendar-home-set><D:href>$homePath</D:href></C:calendar-home-set>
                            <D:resourcetype><D:collection/></D:resourcetype>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                """.trimIndent()
                return xml207(xml)
            }

            val responses = StringBuilder()
            responses.append(
                """
                  <D:response>
                    <D:href>$homePath</D:href>
                    <D:propstat>
                      <D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                """.trimIndent(),
            )
            for (cfg in collections.values.sortedBy { it.path }) {
                responses.append('\n').append(buildCollectionPropfindResponse(cfg))
            }
            val xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav" xmlns:CS="http://calendarserver.org/ns/">
                $responses
                </D:multistatus>
            """.trimIndent()
            return xml207(xml)
        }

        val collectionCfg = collections[normalized]
        if (collectionCfg != null) {
            val responses = StringBuilder(buildCollectionPropfindResponse(collectionCfg))
            if (depth != "0") {
                val childItems = resourcesByCollection[normalized]?.values?.sortedBy { it.fileName }.orEmpty()
                for (res in childItems) {
                    responses.append('\n').append(
                        """
                          <D:response>
                            <D:href>${escapeXml("$normalized${res.fileName}")}</D:href>
                            <D:propstat>
                              <D:prop>
                                <D:resourcetype/>
                                <D:getetag>${escapeXml(res.etag)}</D:getetag>
                              </D:prop>
                              <D:status>HTTP/1.1 200 OK</D:status>
                            </D:propstat>
                          </D:response>
                        """.trimIndent(),
                    )
                }
            }
            val xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav" xmlns:CS="http://calendarserver.org/ns/">
                $responses
                </D:multistatus>
            """.trimIndent()
            return xml207(xml)
        }

        // Depth:0 on individual .ics resource for ETag fallback
        val split = splitResourcePath(path)
        if (split != null) {
            val resource = resourcesByCollection[split.first]?.get(split.second)
                ?: return MockResponse.Builder().code(404).build()
            val xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:">
                  <D:response>
                    <D:href>${escapeXml(path)}</D:href>
                    <D:propstat>
                      <D:prop>
                        <D:getetag>${escapeXml(resource.etag)}</D:getetag>
                      </D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            return xml207(xml)
        }

        return MockResponse.Builder().code(404).build()
    }

    private fun buildCollectionPropfindResponse(cfg: CollectionConfig): String {
        val resTypes = buildString {
            append("<D:collection/>")
            if (cfg.isCalendar) append("<C:calendar/>")
            if (cfg.isScheduleMailbox) append("<C:schedule-inbox/>")
        }
        val compSetXml = cfg.supportedComponents?.let { comps ->
            val inner = comps.joinToString("") { """<C:comp name="${escapeXml(it)}"/>""" }
            "<C:supported-calendar-component-set>$inner</C:supported-calendar-component-set>"
        }.orEmpty()
        return """
          <D:response>
            <D:href>${escapeXml(cfg.path)}</D:href>
            <D:propstat>
              <D:prop>
                <D:resourcetype>$resTypes</D:resourcetype>
                <D:displayname>${escapeXml(cfg.displayName)}</D:displayname>
                $compSetXml
                <CS:getctag>${escapeXml(cfg.ctag)}</CS:getctag>
                <D:sync-token>${escapeXml(cfg.syncToken)}</D:sync-token>
              </D:prop>
              <D:status>HTTP/1.1 200 OK</D:status>
            </D:propstat>
          </D:response>
        """.trimIndent()
    }

    private fun handleReport(path: String, requestBody: String): MockResponse {
        val dir = normalizeDirPath(path)
        if (!collections.containsKey(dir) && !resourcesByCollection.containsKey(dir)) {
            return MockResponse.Builder().code(404).build()
        }
        val items = resourcesByCollection[dir]?.values?.toList().orEmpty()
        val filterVTodo = VTODO_COMP_FILTER_REGEX.containsMatchIn(requestBody)
        val isMultiget = requestBody.contains("calendar-multiget", ignoreCase = true)

        val matched = when {
            isMultiget -> {
                val hrefRegex = Regex("<(?:[A-Za-z0-9_]+:)?href>([^<]+)</(?:[A-Za-z0-9_]+:)?href>")
                val requestedHrefs = hrefRegex.findAll(requestBody).map { it.groupValues[1].trim() }.toSet()
                items.filter { res -> "$dir${res.fileName}" in requestedHrefs || res.fileName in requestedHrefs }
            }
            filterVTodo -> items.filter { it.containsVTodo }
            else -> items
        }

        val responses = matched.joinToString("\n") { res ->
            """
              <D:response>
                <D:href>${escapeXml("$dir${res.fileName}")}</D:href>
                <D:propstat>
                  <D:prop>
                    <D:getetag>${escapeXml(res.etag)}</D:getetag>
                    <C:calendar-data>${escapeXml(res.rawIcs)}</C:calendar-data>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
            """.trimIndent()
        }
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
            $responses
            </D:multistatus>
        """.trimIndent()
        return xml207(xml)
    }

    private fun handlePut(path: String, request: RecordedRequest): MockResponse {
        val split = splitResourcePath(path) ?: return MockResponse.Builder().code(400).build()
        val (dir, fileName) = split
        if (!collections.containsKey(dir) && !resourcesByCollection.containsKey(dir)) {
            return MockResponse.Builder().code(404).build()
        }
        val store = resourcesByCollection.computeIfAbsent(dir) { ConcurrentHashMap() }
        val existing = store[fileName]

        val ifNoneMatch = request.headers["If-None-Match"]
        val ifMatch = request.headers["If-Match"]

        if (ifNoneMatch == "*" && existing != null) {
            return MockResponse.Builder().code(412).build()
        }
        if (ifMatch != null) {
            if (existing == null || normalizeQuotedEtag(ifMatch) != existing.etag) {
                return MockResponse.Builder().code(412).build()
            }
        }

        val rawIcs = request.body?.utf8().orEmpty()
        val newEtag = nextEtag()
        store[fileName] = ServerResource(
            fileName = fileName,
            rawIcs = rawIcs,
            etag = newEtag,
            containsVTodo = rawIcs.contains("BEGIN:VTODO", ignoreCase = true),
            containsVEvent = rawIcs.contains("BEGIN:VEVENT", ignoreCase = true),
        )
        bumpCollectionTokens(dir)

        val status = if (existing == null) 201 else 200
        return MockResponse.Builder()
            .code(status)
            .addHeader("ETag", newEtag)
            .build()
    }

    private fun handleDelete(path: String, request: RecordedRequest): MockResponse {
        val split = splitResourcePath(path) ?: return MockResponse.Builder().code(404).build()
        val (dir, fileName) = split
        val store = resourcesByCollection[dir] ?: return MockResponse.Builder().code(404).build()
        val existing = store[fileName] ?: return MockResponse.Builder().code(404).build()

        val ifMatch = request.headers["If-Match"]
        if (ifMatch != null && normalizeQuotedEtag(ifMatch) != existing.etag) {
            return MockResponse.Builder().code(412).build()
        }

        store.remove(fileName)
        bumpCollectionTokens(dir)
        return MockResponse.Builder().code(204).build()
    }

    private fun handleGetOrHead(path: String, includeBody: Boolean): MockResponse {
        val split = splitResourcePath(path) ?: return MockResponse.Builder().code(404).build()
        val resource = resourcesByCollection[split.first]?.get(split.second)
            ?: return MockResponse.Builder().code(404).build()
        val builder = MockResponse.Builder()
            .code(200)
            .addHeader("ETag", resource.etag)
            .addHeader("Content-Type", "text/calendar; charset=utf-8")
        if (includeBody) {
            builder.body(resource.rawIcs)
        }
        return builder.build()
    }

    private fun nextEtag(): String = "\"etag-${etagCounter.getAndIncrement()}\""

    private fun normalizeQuotedEtag(etag: String): String {
        val trimmed = etag.trim().removePrefix("W/").removePrefix("w/")
        return if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) trimmed else "\"$trimmed\""
    }

    private fun normalizeDirPath(path: String): String {
        val clean = if (path.startsWith("/")) path else "/$path"
        return if (clean.endsWith("/")) clean else "$clean/"
    }

    private fun splitResourcePath(path: String): Pair<String, String>? {
        val clean = if (path.startsWith("/")) path else "/$path"
        if (clean.endsWith("/")) return null
        val idx = clean.lastIndexOf('/')
        if (idx <= 0) return null
        val dir = clean.substring(0, idx + 1)
        val fileName = clean.substring(idx + 1)
        return dir to fileName
    }

    private fun bumpCollectionTokens(dir: String) {
        val cfg = collections[dir] ?: return
        val n = collectionRevisionCounter.getAndIncrement()
        cfg.ctag = "ctag-$n"
        cfg.syncToken = "http://weardo.test/ns/sync/$n"
    }

    private fun xml207(xml: String): MockResponse =
        MockResponse.Builder()
            .code(207)
            .addHeader("Content-Type", "application/xml; charset=utf-8")
            .body(xml.trimStart())
            .build()

    private fun escapeXml(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    companion object {
        private val VTODO_COMP_FILTER_REGEX = Regex(
            """<(?:[A-Za-z0-9_]+:)?comp-filter\b[^>]*\bname\s*=\s*(['"])VTODO\1""",
            RegexOption.IGNORE_CASE,
        )
    }
}
