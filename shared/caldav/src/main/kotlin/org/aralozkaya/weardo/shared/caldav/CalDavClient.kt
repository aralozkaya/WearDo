package org.aralozkaya.weardo.shared.caldav

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.EtagUtils
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TodoTask
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.IOException
import java.io.StringReader
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/**
 * Permissive-licensed RFC 4791 / RFC 5397 / RFC 6764 CalDAV HTTP client built on OkHttp
 * and Android-safe JDK DocumentBuilderFactory.
 */
class CalDavClient(
    baseClient: OkHttpClient = defaultOkHttpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val icsCodec: IcsCodec = IcsCodec,
    private val documentBuilderFactoryProvider: () -> DocumentBuilderFactory = {
        DocumentBuilderFactory.newInstance()
    },
) {
    private val httpClient: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    internal val configuredHttpClientForTesting: OkHttpClient
        get() = httpClient

    suspend fun discoverVTodoDirectories(
        principalOrHomeUrl: String,
        credentials: CalDavCredentials,
    ): List<CalDavDirectory> = withContext(ioDispatcher) {
        val startUrl = principalOrHomeUrl.toHttpUrlOrNull()
            ?: throw CalDavParseException("Invalid CalDAV URL: $principalOrHomeUrl")

        val homeUrl = resolveCalendarHomeUrl(startUrl, credentials)
        val propfindBody = PROPFIND_COLLECTIONS_BODY.toRequestBody(XML_MEDIA_TYPE)
        val xml = executeXmlDav(
            url = homeUrl,
            method = "PROPFIND",
            depth = "1",
            body = propfindBody,
            credentials = credentials,
        )

        parseDirectories(xml, homeUrl).filter { it.supportsVTodo }
    }

    suspend fun fetchTasks(
        collectionUrl: String,
        credentials: CalDavCredentials,
    ): CalDavFetchResult = withContext(ioDispatcher) {
        val targetUrl = collectionUrl.toHttpUrlOrNull()
            ?: throw CalDavParseException("Invalid collection URL: $collectionUrl")

        val reportBody = REPORT_VTODO_QUERY_BODY.toRequestBody(XML_MEDIA_TYPE)
        val xml = executeXmlDav(
            url = targetUrl,
            method = "REPORT",
            depth = "1",
            body = reportBody,
            credentials = credentials,
        )

        parseCalendarQueryResult(xml, targetUrl, collectionUrl)
    }

    suspend fun upsertTask(
        collectionUrl: String,
        task: TodoTask,
        credentials: CalDavCredentials,
    ): String = withContext(ioDispatcher) {
        val baseUrl = collectionUrl.toHttpUrlOrNull()
            ?: throw CalDavParseException("Invalid collection URL: $collectionUrl")

        val taskUrl = resolveTaskUrl(baseUrl, task)
        val icsPayload = icsCodec.exportTasks(listOf(task))
        val requestBody = icsPayload.toRequestBody(ICS_MEDIA_TYPE)

        val headers = mutableMapOf<String, String>()
        val normalizedEtag = EtagUtils.normalizeStrongEtag(task.etag)
        if (normalizedEtag != null) {
            headers["If-Match"] = normalizedEtag
        } else {
            headers["If-None-Match"] = "*"
        }

        val responseEtag = executeWithRedirects(
            initialUrl = taskUrl,
            method = "PUT",
            body = requestBody,
            headers = headers,
            credentials = credentials,
        ) { response ->
            when {
                response.code == 412 -> {
                    val detail = extractServerErrorDetail(response)
                    throw CalDavConflictException(
                        statusCode = 412,
                        message = appendErrorDetail("ETag mismatch while saving task ${task.uid}", detail),
                    )
                }
                response.code == 401 || response.code == 403 -> {
                    val detail = extractServerErrorDetail(response)
                    throw CalDavAuthException(
                        statusCode = response.code,
                        message = appendErrorDetail("Authentication failed (${response.code}) while saving task", detail),
                    )
                }
                response.code == 404 -> {
                    val detail = extractServerErrorDetail(response)
                    throw CalDavNotFoundException(
                        appendErrorDetail("Target collection/task not found (404): $taskUrl", detail),
                    )
                }
                !response.isSuccessful -> {
                    val detail = extractServerErrorDetail(response)
                    throw CalDavHttpException(
                        statusCode = response.code,
                        message = appendErrorDetail("PUT failed with HTTP ${response.code}", detail),
                    )
                }
                else -> EtagUtils.normalizeStrongEtag(response.header("ETag"))
            }
        }

        responseEtag ?: fetchEtagFallback(taskUrl, credentials) ?: ""
    }

    suspend fun deleteTask(
        taskUrl: String,
        etag: String?,
        credentials: CalDavCredentials,
    ) = withContext(ioDispatcher) {
        val targetUrl = taskUrl.toHttpUrlOrNull()
            ?: throw CalDavParseException("Invalid task URL: $taskUrl")

        val headers = mutableMapOf<String, String>()
        val normalizedEtag = EtagUtils.normalizeStrongEtag(etag)
        if (normalizedEtag != null) {
            headers["If-Match"] = normalizedEtag
        }

        executeWithRedirects(
            initialUrl = targetUrl,
            method = "DELETE",
            body = null,
            headers = headers,
            credentials = credentials,
        ) { response ->
            when {
                response.code == 412 -> {
                    val detail = extractServerErrorDetail(response)
                    throw CalDavConflictException(
                        statusCode = 412,
                        message = appendErrorDetail("ETag mismatch while deleting $taskUrl", detail),
                    )
                }
                response.code == 401 || response.code == 403 -> {
                    val detail = extractServerErrorDetail(response)
                    throw CalDavAuthException(
                        statusCode = response.code,
                        message = appendErrorDetail("Authentication failed (${response.code}) while deleting $taskUrl", detail),
                    )
                }
                response.code == 404 -> {
                    val detail = extractServerErrorDetail(response)
                    throw CalDavNotFoundException(
                        appendErrorDetail("Task not found (404): $taskUrl", detail),
                    )
                }
                !response.isSuccessful -> {
                    val detail = extractServerErrorDetail(response)
                    throw CalDavHttpException(
                        statusCode = response.code,
                        message = appendErrorDetail("DELETE failed with HTTP ${response.code}", detail),
                    )
                }
            }
        }
    }

    fun resolveTaskUrl(collectionUrl: HttpUrl, task: TodoTask): HttpUrl {
        val remoteHref = task.remoteHref?.trim()?.takeIf { it.isNotEmpty() }
        if (remoteHref != null) {
            collectionUrl.resolve(remoteHref)?.let { return it }
        }
        val cleanUid = task.uid.replace("/", "_")
        return collectionUrl.newBuilder()
            .apply {
                if (collectionUrl.encodedPathSegments.lastOrNull() == "") {
                    removePathSegment(collectionUrl.pathSize - 1)
                }
            }
            .addPathSegment("$cleanUid.ics")
            .build()
    }

    private fun fetchEtagFallback(taskUrl: HttpUrl, credentials: CalDavCredentials): String? {
        val headEtag = try {
            executeWithRedirects(
                initialUrl = taskUrl,
                method = "HEAD",
                body = null,
                headers = emptyMap(),
                credentials = credentials,
            ) { response ->
                if (response.isSuccessful) {
                    EtagUtils.normalizeStrongEtag(response.header("ETag"))
                } else {
                    null
                }
            }
        } catch (_: CalDavException) {
            null
        }
        if (headEtag != null) return headEtag

        return try {
            val xml = executeXmlDav(
                url = taskUrl,
                method = "PROPFIND",
                depth = "0",
                body = PROPFIND_ETAG_BODY.toRequestBody(XML_MEDIA_TYPE),
                credentials = credentials,
            )
            extractFirstGetEtag(xml)
        } catch (_: CalDavException) {
            null
        }
    }

    private fun resolveCalendarHomeUrl(
        startUrl: HttpUrl,
        credentials: CalDavCredentials,
    ): HttpUrl {
        val initialDoc = try {
            executeXmlDav(
                url = startUrl,
                method = "PROPFIND",
                depth = "0",
                body = PROPFIND_DISCOVERY_BODY.toRequestBody(XML_MEDIA_TYPE),
                credentials = credentials,
            )
        } catch (auth: CalDavAuthException) {
            throw auth
        } catch (ex: CalDavException) {
            if (ex is CalDavHttpException && ex.statusCode == 0) {
                throw ex
            }
            // If user entered root URL (e.g. https://cloud.example.com), try RFC 6764 /.well-known/caldav
            if (startUrl.encodedPath == "/" || startUrl.encodedPath.isEmpty()) {
                val wellKnown = startUrl.newBuilder().encodedPath("/.well-known/caldav").build()
                executeXmlDav(
                    url = wellKnown,
                    method = "PROPFIND",
                    depth = "0",
                    body = PROPFIND_DISCOVERY_BODY.toRequestBody(XML_MEDIA_TYPE),
                    credentials = credentials,
                )
            } else {
                // Direct calendar-home or collection fallback when server rejects Depth:0 discovery
                return startUrl
            }
        }

        val homeHref = extractFirstHrefInProp(initialDoc.doc, CALDAV_NS, "calendar-home-set")
        if (homeHref != null) {
            initialDoc.finalUrl.resolve(homeHref)?.let { return it }
        }

        val principalHref = extractFirstHrefInProp(initialDoc.doc, DAV_NS, "current-user-principal")
        if (principalHref != null) {
            val principalUrl = initialDoc.finalUrl.resolve(principalHref) ?: initialDoc.finalUrl
            val principalDoc = try {
                executeXmlDav(
                    url = principalUrl,
                    method = "PROPFIND",
                    depth = "0",
                    body = PROPFIND_HOME_SET_BODY.toRequestBody(XML_MEDIA_TYPE),
                    credentials = credentials,
                )
            } catch (auth: CalDavAuthException) {
                throw auth
            } catch (_: CalDavNotFoundException) {
                null
            }

            if (principalDoc != null) {
                val resolvedHome = extractFirstHrefInProp(principalDoc.doc, CALDAV_NS, "calendar-home-set")
                if (resolvedHome != null) {
                    principalDoc.finalUrl.resolve(resolvedHome)?.let { return it }
                }
            }
        }

        if (startUrl.encodedPath == "/" || startUrl.encodedPath.isEmpty()) {
            val wellKnown = startUrl.newBuilder().encodedPath("/.well-known/caldav").build()
            val wkResult = try {
                executeXmlDav(
                    url = wellKnown,
                    method = "PROPFIND",
                    depth = "0",
                    body = PROPFIND_DISCOVERY_BODY.toRequestBody(XML_MEDIA_TYPE),
                    credentials = credentials,
                )
            } catch (auth: CalDavAuthException) {
                throw auth
            } catch (http: CalDavHttpException) {
                if (http.statusCode == 0) throw http
                null
            } catch (_: CalDavException) {
                null
            }
            if (wkResult != null) {
                val wkHome = extractFirstHrefInProp(wkResult.doc, CALDAV_NS, "calendar-home-set")
                if (wkHome != null) {
                    wkResult.finalUrl.resolve(wkHome)?.let { return it }
                }
                val wkPrincipal = extractFirstHrefInProp(wkResult.doc, DAV_NS, "current-user-principal")
                if (wkPrincipal != null) {
                    val pUrl = wkResult.finalUrl.resolve(wkPrincipal) ?: wkResult.finalUrl
                    val pDoc = executeXmlDav(
                        url = pUrl,
                        method = "PROPFIND",
                        depth = "0",
                        body = PROPFIND_HOME_SET_BODY.toRequestBody(XML_MEDIA_TYPE),
                        credentials = credentials,
                    )
                    val resolved = extractFirstHrefInProp(pDoc.doc, CALDAV_NS, "calendar-home-set")
                    if (resolved != null) {
                        pDoc.finalUrl.resolve(resolved)?.let { return it }
                    }
                }
            }
        }

        return initialDoc.finalUrl
    }

    private data class XmlResult(
        val finalUrl: HttpUrl,
        val doc: Document,
    )

    private fun executeXmlDav(
        url: HttpUrl,
        method: String,
        depth: String,
        body: RequestBody,
        credentials: CalDavCredentials,
    ): XmlResult = executeWithRedirects(
        initialUrl = url,
        method = method,
        body = body,
        headers = mapOf("Depth" to depth),
        credentials = credentials,
    ) { response ->
        when {
            response.code == 401 || response.code == 403 -> {
                val detail = extractServerErrorDetail(response)
                throw CalDavAuthException(
                    statusCode = response.code,
                    message = appendErrorDetail(
                        "CalDAV authentication failed (${response.code}) at ${response.request.url}",
                        detail,
                    ),
                )
            }
            response.code == 404 -> {
                val detail = extractServerErrorDetail(response)
                throw CalDavNotFoundException(
                    appendErrorDetail("CalDAV resource not found (404): ${response.request.url}", detail),
                )
            }
            response.code != 207 && !response.isSuccessful -> {
                val detail = extractServerErrorDetail(response)
                throw CalDavHttpException(
                    statusCode = response.code,
                    message = appendErrorDetail("CalDAV $method failed with HTTP ${response.code}", detail),
                )
            }
        }
        val responseBody = response.body.string()
        if (responseBody.isBlank()) {
            throw CalDavParseException("Empty XML response from ${response.request.url}")
        }
        val doc = parseXml(responseBody)
        XmlResult(finalUrl = response.request.url, doc = doc)
    }

    private fun <T> executeWithRedirects(
        initialUrl: HttpUrl,
        method: String,
        body: RequestBody?,
        headers: Map<String, String>,
        credentials: CalDavCredentials,
        handler: (Response) -> T,
    ): T {
        var currentUrl = initialUrl
        val basicAuth = Credentials.basic(credentials.username, credentials.password, Charsets.UTF_8)

        for (hop in 0..MAX_REDIRECTS) {
            val requestBuilder = Request.Builder()
                .url(currentUrl)
                .method(method, body)

            for ((k, v) in headers) {
                requestBuilder.header(k, v)
            }

            if (shouldSendAuth(initialUrl, currentUrl)) {
                requestBuilder.header("Authorization", basicAuth)
            }

            try {
                httpClient.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.code in REDIRECT_CODES) {
                        if (hop == MAX_REDIRECTS) {
                            throw CalDavHttpException(
                                statusCode = response.code,
                                message = "Too many redirects (>$MAX_REDIRECTS) for $initialUrl",
                            )
                        }
                        val location = response.header("Location")
                            ?: throw CalDavHttpException(
                                statusCode = response.code,
                                message = "Redirect ${response.code} without Location header",
                            )
                        currentUrl = currentUrl.resolve(location)
                            ?: throw CalDavParseException("Invalid redirect Location: $location")
                    } else {
                        return handler(response)
                    }
                }
            } catch (ex: CalDavException) {
                throw ex
            } catch (ex: IOException) {
                throw CalDavHttpException(
                    statusCode = 0,
                    message = "Network error during CalDAV $method to $currentUrl: ${ex.message}",
                )
            }
        }
        throw CalDavHttpException(statusCode = 0, message = "Exceeded redirect limit")
    }

    internal fun shouldSendAuth(initialUrl: HttpUrl, targetUrl: HttpUrl): Boolean {
        if (!initialUrl.host.equals(targetUrl.host, ignoreCase = true)) return false
        val sameOrigin = initialUrl.scheme == targetUrl.scheme && initialUrl.port == targetUrl.port
        val safeHttpsUpgrade = initialUrl.scheme == "http" && targetUrl.isHttps
        return sameOrigin || safeHttpsUpgrade
    }

    private fun parseXml(xml: String): Document {
        return try {
            val builder = newSecureDocumentBuilder()
            builder.parse(InputSource(StringReader(xml)))
        } catch (ex: Exception) {
            throw CalDavParseException("Failed to parse CalDAV XML response: ${ex.message}", ex)
        }
    }

    private fun newSecureDocumentBuilder(): DocumentBuilder {
        val factory = documentBuilderFactoryProvider().apply {
            isNamespaceAware = true
        }
        try {
            factory.isExpandEntityReferences = false
        } catch (_: UnsupportedOperationException) {
            // Android Harmony DocumentBuilderFactoryImpl may not support this setter.
        } catch (_: AbstractMethodError) {
            // Older XML parser implementations may omit this JAXP method.
        }
        try {
            factory.isXIncludeAware = false
        } catch (_: UnsupportedOperationException) {
            // Android Harmony DocumentBuilderFactoryImpl inherits base JDK setXIncludeAware,
            // which throws UnsupportedOperationException ("Unknown" version "0.0").
        } catch (_: AbstractMethodError) {
            // Older XML parser implementations may omit setXIncludeAware.
        }
        val xercesFeatures = listOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
            "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
        )
        for ((feature, value) in xercesFeatures) {
            try {
                factory.setFeature(feature, value)
            } catch (_: ParserConfigurationException) {
                // Android Harmony DocumentBuilderFactoryImpl does not support all Xerces features.
            } catch (_: UnsupportedOperationException) {
                // Optional parser feature unsupported by platform XML implementation.
            } catch (_: AbstractMethodError) {
                // Older XML parser implementations may omit setFeature.
            }
        }
        return factory.newDocumentBuilder()
    }

    private fun parseDirectories(xml: XmlResult, homeUrl: HttpUrl): List<CalDavDirectory> {
        val responses = elementsByTagNameNs(xml.doc.documentElement, DAV_NS, "response")
        val directories = mutableListOf<CalDavDirectory>()

        for (responseEl in responses) {
            val hrefText = firstDirectChildText(responseEl, DAV_NS, "href")?.trim() ?: continue
            val resolvedUrl = homeUrl.resolve(hrefText)?.toString() ?: continue

            val okProps = okPropElements(responseEl)
            if (okProps.isEmpty()) continue

            var isCalendar = false
            var isScheduleMailbox = false
            var displayName: String? = null
            var ctag: String? = null
            var syncToken: String? = null
            var hasSupportedSetElement = false
            val supportedComponents = linkedSetOf<String>()

            for (propEl in okProps) {
                val resourceType = firstDirectChild(propEl, DAV_NS, "resourcetype")
                if (resourceType != null) {
                    if (firstDirectChild(resourceType, CALDAV_NS, "calendar") != null) {
                        isCalendar = true
                    }
                    if (firstDirectChild(resourceType, CALDAV_NS, "schedule-inbox") != null ||
                        firstDirectChild(resourceType, CALDAV_NS, "schedule-outbox") != null
                    ) {
                        isScheduleMailbox = true
                    }
                }

                firstDirectChildText(propEl, DAV_NS, "displayname")?.takeIf { it.isNotBlank() }?.let {
                    displayName = it.trim()
                }
                firstDirectChildText(propEl, CS_NS, "getctag")?.takeIf { it.isNotBlank() }?.let {
                    ctag = it.trim()
                }
                firstDirectChildText(propEl, DAV_NS, "sync-token")?.takeIf { it.isNotBlank() }?.let {
                    syncToken = it.trim()
                }

                val compSet = firstDirectChild(propEl, CALDAV_NS, "supported-calendar-component-set")
                if (compSet != null) {
                    hasSupportedSetElement = true
                    val comps = directChildren(compSet, CALDAV_NS, "comp")
                    for (comp in comps) {
                        val name = comp.getAttribute("name").trim().uppercase()
                        if (name.isNotEmpty()) {
                            supportedComponents.add(name)
                        }
                    }
                }
            }

            if (!isCalendar || isScheduleMailbox) {
                continue
            }

            // Per RFC 4791 §5.2.3: if <C:supported-calendar-component-set> is omitted on a
            // <C:calendar/> collection, all component types are supported.
            val supportsVTodo = if (!hasSupportedSetElement) {
                true
            } else {
                "VTODO" in supportedComponents
            }

            directories.add(
                CalDavDirectory(
                    url = resolvedUrl,
                    displayName = displayName ?: resolvedUrl.trimEnd('/').substringAfterLast('/'),
                    supportedComponents = supportedComponents,
                    ctag = ctag,
                    syncToken = syncToken,
                    supportsVTodo = supportsVTodo,
                ),
            )
        }

        return directories
    }

    private fun parseCalendarQueryResult(
        xml: XmlResult,
        targetUrl: HttpUrl,
        collectionId: String,
    ): CalDavFetchResult {
        val responses = elementsByTagNameNs(xml.doc.documentElement, DAV_NS, "response")
        val items = mutableListOf<CalDavFetchedTask>()
        val allTasks = mutableListOf<TodoTask>()

        for (responseEl in responses) {
            val hrefText = firstDirectChildText(responseEl, DAV_NS, "href")?.trim() ?: continue
            val resolvedHref = targetUrl.resolve(hrefText)?.toString() ?: hrefText
            val okProps = okPropElements(responseEl)
            if (okProps.isEmpty()) continue

            var etag: String? = null
            var calendarData: String? = null

            for (propEl in okProps) {
                firstDirectChildText(propEl, DAV_NS, "getetag")?.takeIf { it.isNotBlank() }?.let {
                    etag = EtagUtils.normalizeStrongEtag(it)
                }
                firstDirectChildText(propEl, CALDAV_NS, "calendar-data")?.takeIf { it.isNotBlank() }?.let {
                    calendarData = it
                }
            }

            val rawIcs = calendarData ?: continue
            val parsedTasks = try {
                icsCodec.parseTasks(rawIcs, defaultCollectionId = collectionId)
            } catch (ex: IcsParseException) {
                val uidHint = UID_HINT_REGEX.find(rawIcs)?.groupValues?.getOrNull(1)?.trim()
                val contextLabel = if (!uidHint.isNullOrBlank()) {
                    "$resolvedHref (UID=$uidHint)"
                } else {
                    resolvedHref
                }
                throw IcsParseException(
                    message = "Failed parsing task at $contextLabel: ${ex.message ?: "Invalid iCalendar payload"}",
                    cause = ex,
                )
            }
            for (parsed in parsedTasks) {
                val enriched = parsed.copy(
                    collectionId = collectionId,
                    etag = etag ?: parsed.etag,
                    remoteHref = resolvedHref,
                    syncState = SyncState.SYNCED,
                )
                allTasks.add(enriched)
                items.add(
                    CalDavFetchedTask(
                        task = enriched,
                        href = resolvedHref,
                        etag = etag,
                    ),
                )
            }
        }

        return CalDavFetchResult(
            collectionUrl = collectionId,
            tasks = allTasks,
            items = items,
        )
    }

    private fun extractFirstHrefInProp(doc: Document, ns: String, localName: String): String? {
        val responses = elementsByTagNameNs(doc.documentElement, DAV_NS, "response")
        for (responseEl in responses) {
            for (propEl in okPropElements(responseEl)) {
                val target = firstDirectChild(propEl, ns, localName) ?: continue
                val href = firstDirectChildText(target, DAV_NS, "href")?.trim()
                if (!href.isNullOrEmpty()) return href
            }
        }
        return null
    }

    private fun extractFirstGetEtag(xml: XmlResult): String? {
        val responses = elementsByTagNameNs(xml.doc.documentElement, DAV_NS, "response")
        for (responseEl in responses) {
            for (propEl in okPropElements(responseEl)) {
                val etag = firstDirectChildText(propEl, DAV_NS, "getetag")
                if (!etag.isNullOrBlank()) {
                    return EtagUtils.normalizeStrongEtag(etag)
                }
            }
        }
        return null
    }

    private fun okPropElements(responseEl: Element): List<Element> {
        val propstats = directChildren(responseEl, DAV_NS, "propstat")
        if (propstats.isEmpty()) {
            // Some minimal servers embed <prop> directly; handle defensively.
            return directChildren(responseEl, DAV_NS, "prop")
        }
        val okProps = mutableListOf<Element>()
        for (propstat in propstats) {
            val statusText = firstDirectChildText(propstat, DAV_NS, "status") ?: ""
            if (isHttp200Status(statusText)) {
                okProps.addAll(directChildren(propstat, DAV_NS, "prop"))
            }
        }
        return okProps
    }

    private fun isHttp200Status(statusLine: String): Boolean {
        val parts = statusLine.trim().split(Regex("\\s+"))
        return parts.size >= 2 && parts[1] == "200"
    }

    private fun elementsByTagNameNs(root: Element, ns: String, localName: String): List<Element> {
        val result = mutableListOf<Element>()
        val nodeList = root.getElementsByTagNameNS(ns, localName)
        for (i in 0 until nodeList.length) {
            val node = nodeList.item(i)
            if (node is Element) result.add(node)
        }
        if (result.isEmpty() && root.localName == localName && root.namespaceURI == ns) {
            result.add(root)
        }
        return result
    }

    private fun directChildren(parent: Element, ns: String, localName: String): List<Element> {
        val result = mutableListOf<Element>()
        var child: Node? = parent.firstChild
        while (child != null) {
            if (child is Element && child.localName == localName && (child.namespaceURI == ns || child.namespaceURI == null)) {
                result.add(child)
            }
            child = child.nextSibling
        }
        return result
    }

    private fun firstDirectChild(parent: Element, ns: String, localName: String): Element? =
        directChildren(parent, ns, localName).firstOrNull()

    private fun extractServerErrorDetail(response: Response): String? {
        val rawBody = runCatching { response.body.string() }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        if (rawBody.startsWith("<")) {
            val xmlDetail = runCatching {
                val doc = newSecureDocumentBuilder().parse(InputSource(StringReader(rawBody)))
                val root = doc.documentElement
                val messageNodes = root.getElementsByTagNameNS("*", "message")
                for (i in 0 until messageNodes.length) {
                    val text = cleanErrorSnippet(messageNodes.item(i)?.textContent)
                    if (text != null) return@runCatching text
                }
                val errorNodes = elementsByTagNameNs(root, DAV_NS, "error")
                for (errorEl in errorNodes) {
                    val childDetails = mutableListOf<String>()
                    var child: Node? = errorEl.firstChild
                    while (child != null) {
                        if (child is Element) {
                            val local = child.localName ?: child.nodeName
                            val childText = cleanErrorSnippet(child.textContent)
                            if (local != "exception" && childText != null) {
                                childDetails += childText
                            } else if (local != null && local != "exception") {
                                childDetails += local
                            }
                        }
                        child = child.nextSibling
                    }
                    if (childDetails.isNotEmpty()) {
                        return@runCatching cleanErrorSnippet(childDetails.joinToString("; "))
                    }
                    val directText = cleanErrorSnippet(errorEl.textContent)
                    if (directText != null) return@runCatching directText
                }
                null
            }.getOrNull()
            if (xmlDetail != null) return xmlDetail

            val stripped = cleanErrorSnippet(rawBody.replace(XML_TAG_REGEX, " "))
            if (stripped != null) return stripped
            return null
        }

        return cleanErrorSnippet(rawBody)
    }

    private fun cleanErrorSnippet(raw: String?): String? {
        val collapsed = raw?.replace(WHITESPACE_REGEX, " ")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (collapsed.length <= MAX_ERROR_DETAIL_CHARS) {
            collapsed
        } else {
            collapsed.substring(0, MAX_ERROR_DETAIL_CHARS - 3).trimEnd() + "..."
        }
    }

    private fun appendErrorDetail(base: String, detail: String?): String =
        if (detail.isNullOrBlank()) base else "$base: $detail"

    private fun firstDirectChildText(parent: Element, ns: String, localName: String): String? =
        firstDirectChild(parent, ns, localName)?.textContent

    companion object {
        private const val DAV_NS = "DAV:"
        private const val CALDAV_NS = "urn:ietf:params:xml:ns:caldav"
        private const val CS_NS = "http://calendarserver.org/ns/"
        private const val MAX_REDIRECTS = 5
        private const val MAX_ERROR_DETAIL_CHARS = 240
        private val REDIRECT_CODES = setOf(301, 302, 307, 308)
        private val UID_HINT_REGEX = Regex("""(?im)^UID:([^\r\n]+)$""")
        private val XML_TAG_REGEX = Regex("<[^>]+>")
        private val WHITESPACE_REGEX = Regex("\\s+")

        private fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()

        private val XML_MEDIA_TYPE = "application/xml; charset=utf-8".toMediaType()
        private val ICS_MEDIA_TYPE = "text/calendar; charset=utf-8".toMediaType()

        private val PROPFIND_DISCOVERY_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:propfind xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
              <D:prop>
                <D:current-user-principal/>
                <C:calendar-home-set/>
                <D:resourcetype/>
              </D:prop>
            </D:propfind>
        """.trimIndent()

        private val PROPFIND_HOME_SET_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:propfind xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
              <D:prop>
                <C:calendar-home-set/>
              </D:prop>
            </D:propfind>
        """.trimIndent()

        private val PROPFIND_COLLECTIONS_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:propfind xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav" xmlns:CS="http://calendarserver.org/ns/">
              <D:prop>
                <D:resourcetype/>
                <D:displayname/>
                <C:supported-calendar-component-set/>
                <CS:getctag/>
                <D:sync-token/>
              </D:prop>
            </D:propfind>
        """.trimIndent()

        private val PROPFIND_ETAG_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:propfind xmlns:D="DAV:">
              <D:prop>
                <D:getetag/>
              </D:prop>
            </D:propfind>
        """.trimIndent()

        private val REPORT_VTODO_QUERY_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <C:calendar-query xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
              <D:prop>
                <D:getetag/>
                <C:calendar-data/>
              </D:prop>
              <C:filter>
                <C:comp-filter name="VCALENDAR">
                  <C:comp-filter name="VTODO"/>
                </C:comp-filter>
              </C:filter>
            </C:calendar-query>
        """.trimIndent()
    }
}
