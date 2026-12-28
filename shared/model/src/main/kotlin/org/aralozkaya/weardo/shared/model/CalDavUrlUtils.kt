package org.aralozkaya.weardo.shared.model

import java.net.IDN
import java.net.URI

/**
 * Pure-Kotlin helpers for CalDAV origin comparison and cross-platform (Kotlin/SQLite UTF-8)
 * directory ordering.
 */
object CalDavUrlUtils {
    private data class ParsedOrigin(
        val scheme: String,
        val host: String,
        val port: Int,
    )

    private fun parseOrigin(rawUrl: String): ParsedOrigin? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        val defaultPort = when (scheme) {
            "http" -> 80
            "https" -> 443
            else -> return null
        }
        val rawHost = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val normalizedHost = if (rawHost.startsWith("[") && rawHost.endsWith("]")) {
            rawHost.lowercase()
        } else {
            try {
                IDN.toASCII(rawHost).lowercase()
            } catch (_: Exception) {
                return null
            }
        }
        val effectivePort = if (uri.port != -1) uri.port else defaultPort
        if (effectivePort !in 1..65535) return null
        return ParsedOrigin(scheme = scheme, host = normalizedHost, port = effectivePort)
    }

    /**
     * Returns true iff both [expectedUrl] and [candidateUrl] are valid `http`/`https` URLs
     * sharing the exact same scheme, normalized host, and effective port.
     */
    fun isSameOrigin(expectedUrl: String, candidateUrl: String): Boolean {
        val expected = parseOrigin(expectedUrl) ?: return false
        val candidate = parseOrigin(candidateUrl) ?: return false
        return expected == candidate
    }

    /**
     * Compares two strings by Unicode scalar value (code point) order, which matches SQLite's
     * UTF-8 `BINARY` collation even for supplementary characters such as emoji vs fullwidth text.
     */
    fun compareCodePoints(a: String, b: String): Int {
        var i = 0
        var j = 0
        val lenA = a.length
        val lenB = b.length
        while (i < lenA && j < lenB) {
            val cpA = a.codePointAt(i)
            val cpB = b.codePointAt(j)
            if (cpA != cpB) return cpA.compareTo(cpB)
            i += Character.charCount(cpA)
            j += Character.charCount(cpB)
        }
        return (lenA - i).compareTo(lenB - j)
    }

    fun <T> compareDirectories(
        nameOf: (T) -> String,
        urlOf: (T) -> String,
    ): Comparator<T> = Comparator { a, b ->
        val nameCmp = compareCodePoints(nameOf(a), nameOf(b))
        if (nameCmp != 0) nameCmp else compareCodePoints(urlOf(a), urlOf(b))
    }

    val DIRECTORY_COMPARATOR: Comparator<CalDavDirectory> =
        compareDirectories(nameOf = { it.displayName }, urlOf = { it.url })
}
