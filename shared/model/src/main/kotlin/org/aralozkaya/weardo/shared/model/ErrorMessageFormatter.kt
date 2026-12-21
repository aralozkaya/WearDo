package org.aralozkaya.weardo.shared.model

/**
 * Pure-Kotlin error message normalizer shared across CalDAV, sync, Phone, and Watch UI layers.
 * Ensures cryptic fragments (such as two-letter strings like "ro"), blank/null strings, and
 * control characters are turned into complete, diagnostic, user-readable messages.
 */
object ErrorMessageFormatter {
    private const val MAX_MESSAGE_LENGTH = 400
    private const val MIN_WORD_LENGTH = 3
    private const val MIN_DESCRIPTIVE_LENGTH = 4
    private const val DEFAULT_FALLBACK = "An unexpected error occurred."
    private val PLACEHOLDER_MESSAGES = setOf("null", "none", "error")

    fun normalizeUserError(rawMessage: String?, fallback: String): String {
        val cleanFallback = sanitizeRaw(fallback)?.takeUnless(::isPlaceholder) ?: DEFAULT_FALLBACK
        val normalizedRaw = sanitizeRaw(rawMessage)
        if (normalizedRaw == null || isPlaceholder(normalizedRaw)) {
            return capLength(cleanFallback)
        }
        if (isFragmentary(normalizedRaw)) {
            if (normalizedRaw.equals(cleanFallback, ignoreCase = true)) {
                return capLength(cleanFallback)
            }
            return capLength("$cleanFallback ($normalizedRaw)")
        }
        return capLength(normalizedRaw)
    }

    fun fromThrowable(throwable: Throwable, fallback: String): String {
        val cleanFallback = sanitizeRaw(fallback)?.takeUnless(::isPlaceholder) ?: DEFAULT_FALLBACK
        val typeName = throwable::class.simpleName?.takeIf { it.isNotBlank() } ?: "Exception"
        val raw = sanitizeRaw(throwable.message)
        val causeMsg = findUsefulCauseMessage(throwable)

        if (raw == null || isPlaceholder(raw)) {
            val detail = if (causeMsg != null) "$typeName: $causeMsg" else typeName
            return capLength("$cleanFallback ($detail)")
        }

        if (isFragmentary(raw)) {
            val detail = if (causeMsg != null && !raw.contains(causeMsg, ignoreCase = true)) {
                "$typeName: $raw; $causeMsg"
            } else {
                "$typeName: $raw"
            }
            return capLength("$cleanFallback ($detail)")
        }

        val combined = if (causeMsg != null && !raw.contains(causeMsg, ignoreCase = true)) {
            "$raw ($causeMsg)"
        } else {
            raw
        }
        return capLength(combined)
    }

    private fun findUsefulCauseMessage(throwable: Throwable): String? {
        val visited = HashSet<Throwable>(8)
        visited.add(throwable)
        var current = throwable.cause
        var depth = 0
        while (current != null && depth < 8 && visited.add(current)) {
            val msg = sanitizeRaw(current.message)
            if (msg != null && !isPlaceholder(msg)) {
                return msg
            }
            current = current.cause
            depth++
        }
        return null
    }

    private fun sanitizeRaw(raw: String?): String? {
        if (raw == null) return null
        val sb = StringBuilder(raw.length)
        var prevSpace = true
        for (ch in raw) {
            if (ch.isISOControl() || ch.isWhitespace()) {
                if (!prevSpace) {
                    sb.append(' ')
                    prevSpace = true
                }
            } else {
                sb.append(ch)
                prevSpace = false
            }
        }
        val trimmed = sb.toString().trim()
        return trimmed.ifEmpty { null }
    }

    private fun isPlaceholder(text: String): Boolean = text.lowercase() in PLACEHOLDER_MESSAGES

    private fun isFragmentary(text: String): Boolean =
        text.length < MIN_DESCRIPTIVE_LENGTH || !hasAlphabeticWord(text, MIN_WORD_LENGTH)

    private fun hasAlphabeticWord(text: String, minWordLength: Int): Boolean {
        var run = 0
        for (ch in text) {
            if (ch.isLetter()) {
                run++
                if (run >= minWordLength) return true
            } else {
                run = 0
            }
        }
        return false
    }

    private fun capLength(text: String, maxLength: Int = MAX_MESSAGE_LENGTH): String {
        if (text.length <= maxLength) return text
        val limit = (maxLength - 3).coerceAtLeast(1)
        val windowStart = (limit - 80).coerceAtLeast(1)
        var breakAt = -1
        for (i in limit downTo windowStart) {
            if (text[i].isWhitespace()) {
                breakAt = i
                break
            }
        }
        val cutIndex = if (breakAt > 0) breakAt else limit
        val prefix = text.substring(0, cutIndex).trimEnd()
        return "$prefix..."
    }
}
