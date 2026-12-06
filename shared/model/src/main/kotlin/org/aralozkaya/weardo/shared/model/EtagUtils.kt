package org.aralozkaya.weardo.shared.model

/**
 * RFC 7232 §2.3 ETag normalization & comparison helpers shared by CalDAV and local outbox.
 */
object EtagUtils {
    fun isWeakEtag(raw: String?): Boolean {
        val trimmed = raw?.trim() ?: return false
        return trimmed.startsWith("W/", ignoreCase = false) || trimmed.startsWith("w/", ignoreCase = false)
    }

    /**
     * Normalizes an HTTP ETag for strong comparison / If-Match headers:
     * trims whitespace, strips any `W/` weak indicator, and ensures enclosing quotes.
     * Returns null if [raw] is null, blank, or `"*"`.
     */
    fun normalizeStrongEtag(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed == "*") return null
        val withoutWeak = if (trimmed.startsWith("W/", ignoreCase = true)) {
            trimmed.substring(2).trim()
        } else {
            trimmed
        }
        if (withoutWeak.isEmpty()) return null
        val unquoted = withoutWeak.removePrefix("\"").removeSuffix("\"").trim()
        if (unquoted.isEmpty()) return null
        return "\"$unquoted\""
    }

    fun etagsMatch(first: String?, second: String?): Boolean {
        val a = normalizeStrongEtag(first) ?: return false
        val b = normalizeStrongEtag(second) ?: return false
        return a == b
    }
}
