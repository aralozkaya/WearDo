package org.aralozkaya.weardo.shared.model

/**
 * RFC 9110 §8.8.3 / RFC 7232 §2.3 ETag normalization & comparison helpers shared by CalDAV and local outbox.
 */
object EtagUtils {
    fun isWeakEtag(raw: String?): Boolean {
        val trimmed = raw?.trim() ?: return false
        return trimmed.startsWith("W/", ignoreCase = true)
    }

    /**
     * Normalizes an HTTP ETag while preserving any weak `W/` prefix as canonical `W/"..."`
     * and strong ETags as `"..."`. Explicitly preserves valid empty quoted ETags (`""` / `W/""`).
     * Returns `null` if [raw] is `null`, blank (unquoted), or `"*"`.
     */
    fun normalizeEtag(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed == "*") return null
        val isWeak = trimmed.startsWith("W/", ignoreCase = true)
        val opaque = if (isWeak) {
            trimmed.substring(2).trim()
        } else {
            trimmed
        }
        if (opaque.isEmpty()) return null
        val quoted = when {
            opaque.length >= 2 && opaque.startsWith('"') && opaque.endsWith('"') -> opaque
            opaque.startsWith('"') || opaque.endsWith('"') -> {
                val inner = opaque.removePrefix("\"").removeSuffix("\"")
                "\"$inner\""
            }
            else -> "\"$opaque\""
        }
        return if (isWeak) "W/$quoted" else quoted
    }

    /**
     * Normalizes an HTTP ETag for strong comparison / `If-Match` headers.
     * NEVER strips `W/` from a weak ETag to fabricate a strong ETag: returns `null` for weak ETags,
     * `null` for blank/unquoted or `"*"`, `"\"\""` for empty quoted strong ETag `""`, and `"..."`
     * for valid strong ETags.
     */
    fun normalizeStrongEtag(raw: String?): String? {
        if (isWeakEtag(raw)) return null
        return normalizeEtag(raw)
    }

    /**
     * Weak ETag comparison per RFC 9110 §8.8.3.2: compares normalized opaque tags ignoring `W/`.
     */
    fun etagsMatch(first: String?, second: String?): Boolean {
        val a = normalizeEtag(first)?.removePrefix("W/") ?: return false
        val b = normalizeEtag(second)?.removePrefix("W/") ?: return false
        return a == b
    }
}
