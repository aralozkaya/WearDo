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
    private val allowInsecureHttp: Boolean = false,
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
        authorizedOrigin: HttpUrl? = null,
    ): List<CalDavDirectory> = withContext(ioDispatcher) {
        val startUrl = principalOrHomeUrl.toHttpUrlOrNull()
            ?: throw CalDavParseException("Invalid CalDAV URL: $principalOrHomeUrl")
        val trustedOrigin = authorizedOrigin ?: startUrl

        val homeUrl = resolveCalendarHomeUrl(startUrl, credentials, trustedOrigin)
        val propfindBody = PROPFIND_COLLECTIONS_BODY.toRequestBody(XML_MEDIA_TYPE)
        val xml = executeXmlDav(
            url = homeUrl,
            method = "PROPFIND",
            depth = "1",
            body = propfindBody,
            credentials = credentials,
            authorizedOrigin = trustedOrigin,
        )

        parseDirectories(xml).filter { it.supportsVTodo }
    }

    suspend fun fetchTasks(
        collectionUrl: String,
        credentials: CalDavCredentials,
        authorizedOrigin: HttpUrl? = null,
    ): CalDavFetchResult = withContext(ioDispatcher) {
        val targetUrl = collectionUrl.toHttpUrlOrNull()
            ?: throw CalDavParseException("Invalid collection URL: $collectionUrl")
        val trustedOrigin = authorizedOrigin ?: targetUrl

        val reportBody = REPORT_VTODO_QUERY_BODY.toRequestBody(XML_MEDIA_TYPE)
        val xml = executeXmlDav(
            url = targetUrl,
            method = "REPORT",
            depth = "1",
            body = reportBody,
            credentials = credentials,
            authorizedOrigin = trustedOrigin,
        )

        parseCalendarQueryResult(xml, targetUrl, collectionUrl)
    }

    suspend fun fetchTask(
        taskUrl: String,
        collectionId: String,
        credentials: CalDavCredentials,
        authorizedOrigin: HttpUrl? = null,
        authorizedCollectionUrl: HttpUrl? = null,
    ): CalDavTaskLookup = withContext(ioDispatcher) {
        val targetUrl = taskUrl.toHttpUrlOrNull()
            ?: throw CalDavParseException("Invalid task URL: $taskUrl")
        val trustedOrigin = authorizedOrigin ?: targetUrl
        if (authorizedCollectionUrl != null && !isWithinCollection(authorizedCollectionUrl, targetUrl)) {
            throw CalDavSecurityException(
                "Refusing CalDAV GET outside target collection $authorizedCollectionUrl: $targetUrl",
            )
        }

        executeWithRedirects(
            initialUrl = targetUrl,
            method = "GET",
            body = null,
            headers = emptyMap(),
            credentials = credentials,
            authorizedOrigin = trustedOrigin,
            authorizedCollectionUrl = authorizedCollectionUrl,
            allowRedirects = false,
        ) { response ->
            when {
                response.code == 404 || response.code == 410 -> CalDavTaskLookup.NotFound
                response.code == 401 || response.code == 403 -> {
                    val detail = extractServerErrorDetail(response)
                    throw CalDavAuthException(
                        statusCode = response.code,
                        message = appendErrorDetail("Authentication failed (${response.code}) while fetching $taskUrl", detail),
                    )
                }
                !response.isSuccessful -> {
                    val detail = extractServerErrorDetail(response)
                    throw CalDavHttpException(
                        statusCode = response.code,
                        message = appendErrorDetail("GET failed with HTTP ${response.code}", detail),
                    )
                }
                else -> {
                    val etag = EtagUtils.normalizeEtag(response.header("ETag"))
                    val body = response.body.string()
                    val finalUrl = response.request.url.toString()
                    val parsed = runCatching {
                        icsCodec.parseTasks(body, defaultCollectionId = collectionId)
                    }.getOrNull()
                    val single = parsed?.singleOrNull()
                    if (single != null) {
                        val enriched = single.copy(
                            collectionId = collectionId,
                            etag = etag ?: single.etag,
                            remoteHref = finalUrl,
                            syncState = SyncState.SYNCED,
                        )
                        CalDavTaskLookup.Found(
                            CalDavFetchedTask(
                                task = enriched,
                                href = finalUrl,
                                etag = etag,
                            ),
                        )
                    } else {
                        CalDavTaskLookup.AmbiguousOrNonTask
                    }
                }
            }
        }
    }

    suspend fun upsertTask(
        collectionUrl: String,
        task: TodoTask,
        credentials: CalDavCredentials,
        authorizedOrigin: HttpUrl? = null,
    ): String = upsertTaskWithUrl(
        collectionUrl = collectionUrl,
        task = task,
        credentials = credentials,
        authorizedOrigin = authorizedOrigin,
    ).etag

    suspend fun upsertTaskWithUrl(
        collectionUrl: String,
        task: TodoTask,
        credentials: CalDavCredentials,
        authorizedOrigin: HttpUrl? = null,
    ): CalDavUpsertResult = withContext(ioDispatcher) {
        val baseUrl = collectionUrl.toHttpUrlOrNull()
            ?: throw CalDavParseException("Invalid collection URL: $collectionUrl")
        val trustedOrigin = authorizedOrigin ?: baseUrl

        val taskUrl = resolveTaskUrl(baseUrl, task)
        val icsPayload = icsCodec.exportTasks(listOf(task))
        val requestBody = icsPayload.toRequestBody(ICS_MEDIA_TYPE)

        val headers = mutableMapOf<String, String>()
        val normalizedEtag = EtagUtils.normalizeEtag(task.etag)
        val strongEtag = EtagUtils.normalizeStrongEtag(task.etag)
        if (normalizedEtag != null && strongEtag == null) {
            throw CalDavConflictException(
                statusCode = 412,
                currentEtag = normalizedEtag,
                message = "Weak ETag $normalizedEtag cannot enforce If-Match precondition while saving task ${task.uid}.",
            )
        }
        if (strongEtag != null) {
            headers["If-Match"] = strongEtag
        } else {
            // True create with no prior ETag.
            headers["If-None-Match"] = "*"
        }

        executeWithRedirects(
            initialUrl = taskUrl,
            method = "PUT",
            body = requestBody,
            headers = headers,
            credentials = credentials,
            authorizedOrigin = trustedOrigin,
            authorizedCollectionUrl = baseUrl,
            allowRedirects = false,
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
                else -> CalDavUpsertResult(
                    etag = EtagUtils.normalizeEtag(response.header("ETag")) ?: "",
                    finalUrl = response.request.url.toString(),
                )
            }
        }
    }

    suspend fun deleteTask(
        taskUrl: String,
        etag: String?,
        credentials: CalDavCredentials,
        authorizedOrigin: HttpUrl? = null,
        authorizedCollectionUrl: HttpUrl? = null,
    ) = withContext(ioDispatcher) {
        val targetUrl = taskUrl.toHttpUrlOrNull()
            ?: throw CalDavParseException("Invalid task URL: $taskUrl")
        val trustedOrigin = authorizedOrigin ?: targetUrl
        if (authorizedCollectionUrl != null && !isWithinCollection(authorizedCollectionUrl, targetUrl)) {
            throw CalDavSecurityException(
                "Refusing CalDAV DELETE outside target collection $authorizedCollectionUrl: $targetUrl",
            )
        }

        val headers = mutableMapOf<String, String>()
        val normalizedEtag = EtagUtils.normalizeEtag(etag)
        val strongEtag = EtagUtils.normalizeStrongEtag(etag)
        if (normalizedEtag != null && strongEtag == null) {
            throw CalDavConflictException(
                statusCode = 412,
                currentEtag = normalizedEtag,
                message = "Weak ETag $normalizedEtag cannot enforce If-Match precondition while deleting $taskUrl.",
            )
        }
        if (strongEtag != null) {
            headers["If-Match"] = strongEtag
        }

        executeWithRedirects(
            initialUrl = targetUrl,
            method = "DELETE",
            body = null,
            headers = headers,
            credentials = credentials,
            authorizedOrigin = trustedOrigin,
            authorizedCollectionUrl = authorizedCollectionUrl,
            allowRedirects = false,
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

    internal fun isSameCollectionUrl(a: HttpUrl, b: HttpUrl): Boolean =
        a.hasSameOriginAs(b) &&
            a.encodedPath.trimEnd('/') == b.encodedPath.trimEnd('/') &&
            a.encodedQuery == b.encodedQuery

    fun isWithinCollection(collectionUrl: HttpUrl, resourceUrl: HttpUrl): Boolean {
        if (!collectionUrl.hasSameOriginAs(resourceUrl)) return false
        val prefix = collectionUrl.encodedPath.let { if (it.endsWith("/")) it else "$it/" }
        val targetPath = resourceUrl.encodedPath
        return targetPath.startsWith(prefix) && targetPath.length > prefix.length
    }

    fun resolveTaskUrl(collectionUrl: HttpUrl, task: TodoTask): HttpUrl {
        val remoteHref = task.remoteHref?.trim()?.takeIf { it.isNotEmpty() }
        if (remoteHref != null) {
            val baseForRelative = if (collectionUrl.encodedPath.endsWith("/")) {
                collectionUrl
            } else {
                collectionUrl.newBuilder().addPathSegment("").build()
            }
            val resolved = baseForRelative.resolve(remoteHref)
                ?: throw CalDavParseException("Invalid task href '$remoteHref' for collection $collectionUrl")
            if (!isWithinCollection(collectionUrl, resolved)) {
                throw CalDavSecurityException(
                    "Refusing CalDAV task href outside target collection $collectionUrl: $resolved",
                )
            }
            return resolved
        }
        return collectionUrl.newBuilder()
            .apply {
                if (collectionUrl.encodedPathSegments.lastOrNull() == "") {
                    removePathSegment(collectionUrl.pathSize - 1)
                }
            }
            .addPathSegment("${task.uid}.ics")
            .build()
    }

    private fun resolveCalendarHomeUrl(
        startUrl: HttpUrl,
        credentials: CalDavCredentials,
        authorizedOrigin: HttpUrl,
    ): HttpUrl {
        val initialDoc = try {
            executeXmlDav(
                url = startUrl,
                method = "PROPFIND",
                depth = "0",
                body = PROPFIND_DISCOVERY_BODY.toRequestBody(XML_MEDIA_TYPE),
                credentials = credentials,
                authorizedOrigin = authorizedOrigin,
            )
        } catch (auth: CalDavAuthException) {
            throw auth
        } catch (sec: CalDavSecurityException) {
            throw sec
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
                    authorizedOrigin = authorizedOrigin,
                )
            } else {
                // Direct calendar-home or collection fallback when server rejects Depth:0 discovery
                return startUrl
            }
        }

        requireMultistatusRoot(initialDoc.doc, "discovery at ${initialDoc.finalUrl}")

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
                    authorizedOrigin = authorizedOrigin,
                )
            } catch (auth: CalDavAuthException) {
                throw auth
            } catch (sec: CalDavSecurityException) {
                throw sec
            } catch (_: CalDavNotFoundException) {
                null
            }

            if (principalDoc != null) {
                requireMultistatusRoot(principalDoc.doc, "principal lookup at ${principalDoc.finalUrl}")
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
                    authorizedOrigin = authorizedOrigin,
                )
            } catch (auth: CalDavAuthException) {
                throw auth
            } catch (sec: CalDavSecurityException) {
                throw sec
            } catch (http: CalDavHttpException) {
                if (http.statusCode == 0) throw http
                null
            } catch (_: CalDavException) {
                null
            }
            if (wkResult != null) {
                requireMultistatusRoot(wkResult.doc, ".well-known discovery at ${wkResult.finalUrl}")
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
                        authorizedOrigin = authorizedOrigin,
                    )
                    requireMultistatusRoot(pDoc.doc, "well-known principal lookup at ${pDoc.finalUrl}")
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
        val redirected: Boolean = false,
        val permanentRedirect: Boolean = false,
    )

    private data class RedirectedResult<T>(
        val value: T,
        val redirected: Boolean,
        val allPermanent: Boolean,
    )

    private fun executeXmlDav(
        url: HttpUrl,
        method: String,
        depth: String,
        body: RequestBody,
        credentials: CalDavCredentials,
        authorizedOrigin: HttpUrl = url,
    ): XmlResult {
        val tracked = executeWithRedirectsTracked(
            initialUrl = url,
            method = method,
            body = body,
            headers = mapOf("Depth" to depth),
            credentials = credentials,
            authorizedOrigin = authorizedOrigin,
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
            response.request.url to doc
        }
        return XmlResult(
            finalUrl = tracked.value.first,
            doc = tracked.value.second,
            redirected = tracked.redirected,
            permanentRedirect = tracked.redirected && tracked.allPermanent,
        )
    }

    private fun <T> executeWithRedirects(
        initialUrl: HttpUrl,
        method: String,
        body: RequestBody?,
        headers: Map<String, String>,
        credentials: CalDavCredentials,
        authorizedOrigin: HttpUrl = initialUrl,
        authorizedCollectionUrl: HttpUrl? = null,
        allowRedirects: Boolean = true,
        handler: (Response) -> T,
    ): T = executeWithRedirectsTracked(
        initialUrl = initialUrl,
        method = method,
        body = body,
        headers = headers,
        credentials = credentials,
        authorizedOrigin = authorizedOrigin,
        authorizedCollectionUrl = authorizedCollectionUrl,
        allowRedirects = allowRedirects,
        handler = handler,
    ).value

    private fun <T> executeWithRedirectsTracked(
        initialUrl: HttpUrl,
        method: String,
        body: RequestBody?,
        headers: Map<String, String>,
        credentials: CalDavCredentials,
        authorizedOrigin: HttpUrl = initialUrl,
        authorizedCollectionUrl: HttpUrl? = null,
        allowRedirects: Boolean = true,
        handler: (Response) -> T,
    ): RedirectedResult<T> {
        var currentUrl = initialUrl
        var redirected = false
        var allPermanent = true
        val basicAuth = Credentials.basic(credentials.username, credentials.password, Charsets.UTF_8)
        val isMutating = method.equals("PUT", ignoreCase = true) ||
            method.equals("DELETE", ignoreCase = true) ||
            method.equals("POST", ignoreCase = true) ||
            method.equals("PATCH", ignoreCase = true)

        for (hop in 0..MAX_REDIRECTS) {
            val sendAuth = shouldSendAuth(authorizedOrigin, currentUrl)
            if (isMutating && !currentUrl.hasSameOriginAs(authorizedOrigin)) {
                throw CalDavSecurityException("Refusing cross-origin $method request to ${currentUrl.host}.")
            }
            if (authorizedCollectionUrl != null && !isWithinCollection(authorizedCollectionUrl, currentUrl)) {
                throw CalDavSecurityException(
                    "Refusing CalDAV $method outside target collection $authorizedCollectionUrl: $currentUrl",
                )
            }
            if (sendAuth && !currentUrl.isHttps && !allowInsecureHttp) {
                throw CalDavSecurityException(
                    "Refusing to send credentials over insecure HTTP (${currentUrl.scheme}://${currentUrl.host}). Use HTTPS.",
                )
            }

            val requestBuilder = Request.Builder()
                .url(currentUrl)
                .method(method, body)

            for ((k, v) in headers) {
                requestBuilder.header(k, v)
            }

            if (sendAuth) {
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
                        val nextUrl = currentUrl.resolve(location)
                            ?: throw CalDavParseException("Invalid redirect Location: $location")
                        if (currentUrl.isHttps && !nextUrl.isHttps && !allowInsecureHttp) {
                            throw CalDavSecurityException(
                                "Refusing HTTPS-to-HTTP redirect downgrade to ${nextUrl.host}.",
                            )
                        }
                        if (isMutating && !nextUrl.hasSameOriginAs(authorizedOrigin)) {
                            throw CalDavSecurityException(
                                "Refusing cross-origin redirect for $method request to ${nextUrl.host}.",
                            )
                        }
                        if (authorizedCollectionUrl != null && !isWithinCollection(authorizedCollectionUrl, nextUrl)) {
                            val message = "Refusing CalDAV $method redirect outside target collection $authorizedCollectionUrl: $nextUrl"
                            if ((response.code == 301 || response.code == 308) && nextUrl.hasSameOriginAs(authorizedOrigin)) {
                                throw CalDavRedirectOutsideCollectionException(message)
                            }
                            throw CalDavSecurityException(message)
                        }
                        if (!allowRedirects) {
                            throw CalDavSecurityException(
                                "Refusing CalDAV $method redirect from $currentUrl to $nextUrl.",
                            )
                        }
                        redirected = true
                        if (response.code != 301 && response.code != 308) {
                            allPermanent = false
                        }
                        currentUrl = nextUrl
                    } else {
                        return RedirectedResult(
                            value = handler(response),
                            redirected = redirected,
                            allPermanent = allPermanent,
                        )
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

    private fun HttpUrl.hasSameOriginAs(other: HttpUrl): Boolean =
        scheme == other.scheme && host == other.host && port == other.port

    internal fun shouldSendAuth(authorizedOrigin: HttpUrl, targetUrl: HttpUrl): Boolean {
        if (!authorizedOrigin.host.equals(targetUrl.host, ignoreCase = true)) return false
        val sameOrigin = authorizedOrigin.scheme == targetUrl.scheme && authorizedOrigin.port == targetUrl.port
        val safeHttpsUpgrade = authorizedOrigin.scheme == "http" && authorizedOrigin.port == 80 &&
            targetUrl.isHttps && targetUrl.port == 443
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

    private fun requireMultistatusRoot(doc: Document, context: String) {
        val root = doc.documentElement
            ?: throw CalDavParseException("Empty XML document for $context")
        val isMultistatus = root.localName.equals("multistatus", ignoreCase = true) &&
            root.namespaceURI == DAV_NS
        if (!isMultistatus) {
            throw CalDavParseException(
                "Expected WebDAV <multistatus> response for $context, got <${root.tagName}>",
            )
        }
    }

    private fun parseDirectories(xml: XmlResult): List<CalDavDirectory> {
        requireMultistatusRoot(xml.doc, "directory listing at ${xml.finalUrl}")
        val responses = elementsByTagNameNs(xml.doc.documentElement, DAV_NS, "response")
        val directories = mutableListOf<CalDavDirectory>()

        for (responseEl in responses) {
            val hrefText = firstDirectChildText(responseEl, DAV_NS, "href")?.trim() ?: continue
            val resolvedUrl = xml.finalUrl.resolve(hrefText)?.toString() ?: continue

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
        requireMultistatusRoot(xml.doc, "calendar-query at ${xml.finalUrl}")
        val responses = elementsByTagNameNs(xml.doc.documentElement, DAV_NS, "response")
        val items = mutableListOf<CalDavFetchedTask>()
        val allTasks = mutableListOf<TodoTask>()

        val sameCollection = isSameCollectionUrl(targetUrl, xml.finalUrl)
        val effectiveCollectionId = if (sameCollection) collectionId else xml.finalUrl.toString()
        val normalizedCollectionPath = targetUrl.encodedPath.trimEnd('/')
        val normalizedFinalCollectionPath = xml.finalUrl.encodedPath.trimEnd('/')

        for (responseEl in responses) {
            val hrefText = firstDirectChildText(responseEl, DAV_NS, "href")?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw CalDavParseException("Missing resource href in CalDAV REPORT.")
            val resolvedHttpUrl = xml.finalUrl.resolve(hrefText)
                ?: throw CalDavParseException("Invalid resource href in CalDAV REPORT.")
            val resolvedHref = resolvedHttpUrl.toString()
            val path = resolvedHttpUrl.encodedPath.trimEnd('/')
            val isCollectionSelf = (resolvedHttpUrl.hasSameOriginAs(targetUrl) && path == normalizedCollectionPath) ||
                (resolvedHttpUrl.hasSameOriginAs(xml.finalUrl) && path == normalizedFinalCollectionPath)
            if (!isCollectionSelf && !isWithinCollection(xml.finalUrl, resolvedHttpUrl)) {
                throw CalDavSecurityException(
                    "Refusing CalDAV REPORT item outside collection ${xml.finalUrl}: $resolvedHref",
                )
            }

            val responseStatusText = firstDirectChildText(responseEl, DAV_NS, "status")
            if (!responseStatusText.isNullOrBlank()) {
                val statusCode = parseHttpStatusCode(responseStatusText)
                if (statusCode == null || statusCode !in 200..299) {
                    throw CalDavHttpException(
                        statusCode = statusCode ?: 500,
                        message = "Incomplete CalDAV REPORT response: item $resolvedHref returned status ${statusCode ?: responseStatusText.trim()}",
                    )
                }
            }

            val propstats = directChildren(responseEl, DAV_NS, "propstat")
            for (propstat in propstats) {
                val statusText = firstDirectChildText(propstat, DAV_NS, "status") ?: ""
                val statusCode = parseHttpStatusCode(statusText)
                if (statusCode != null && statusCode !in 200..299) {
                    val hasCalendarDataProp = directChildren(propstat, DAV_NS, "prop").any { prop ->
                        firstDirectChild(prop, CALDAV_NS, "calendar-data") != null
                    }
                    if (hasCalendarDataProp && !isCollectionSelf) {
                        throw CalDavHttpException(
                            statusCode = statusCode,
                            message = "Failed to retrieve calendar-data for $resolvedHref (HTTP $statusCode)",
                        )
                    }
                }
            }

            val okProps = okPropElements(responseEl)
            if (okProps.isEmpty()) {
                if (!isCollectionSelf) {
                    throw CalDavHttpException(
                        statusCode = 500,
                        message = "Incomplete CalDAV REPORT response: missing 200 OK propstat for $resolvedHref",
                    )
                }
                continue
            }

            var etag: String? = null
            var calendarData: String? = null

            for (propEl in okProps) {
                firstDirectChildText(propEl, DAV_NS, "getetag")?.takeIf { it.isNotBlank() }?.let {
                    etag = EtagUtils.normalizeEtag(it)
                }
                firstDirectChildText(propEl, CALDAV_NS, "calendar-data")?.takeIf { it.isNotBlank() }?.let {
                    calendarData = it
                }
            }

            if (isCollectionSelf) {
                if (calendarData != null) {
                    throw CalDavSecurityException(
                        "Refusing CalDAV REPORT calendar-data on collection self entry $resolvedHref.",
                    )
                }
                continue
            }
            val rawIcs = calendarData ?: throw CalDavParseException(
                "Incomplete CalDAV REPORT response: missing calendar-data for $resolvedHref",
            )
            val parsedTasks = try {
                icsCodec.parseTasks(rawIcs, defaultCollectionId = effectiveCollectionId)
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
                    collectionId = effectiveCollectionId,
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
            collectionUrl = effectiveCollectionId,
            tasks = allTasks,
            items = items,
            redirected = !sameCollection,
            permanentRedirect = !sameCollection && xml.permanentRedirect,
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

    private fun parseHttpStatusCode(statusLine: String): Int? {
        val parts = statusLine.trim().split(Regex("\\s+"))
        return parts.getOrNull(1)?.toIntOrNull()
    }

    private fun isHttp200Status(statusLine: String): Boolean =
        parseHttpStatusCode(statusLine) == 200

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
