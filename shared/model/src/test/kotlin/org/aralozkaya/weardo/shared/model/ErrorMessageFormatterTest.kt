package org.aralozkaya.weardo.shared.model

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class ErrorMessageFormatterTest {

    @Test
    fun normalizeUserError_substitutesFallbackForNullBlankAndPlaceholders() {
        val fallback = "CalDAV sync failed."
        assertThat(ErrorMessageFormatter.normalizeUserError(null, fallback)).isEqualTo(fallback)
        assertThat(ErrorMessageFormatter.normalizeUserError("", fallback)).isEqualTo(fallback)
        assertThat(ErrorMessageFormatter.normalizeUserError("   \n\t\u0000  ", fallback)).isEqualTo(fallback)
        assertThat(ErrorMessageFormatter.normalizeUserError("null", fallback)).isEqualTo(fallback)
        assertThat(ErrorMessageFormatter.normalizeUserError("NULL", fallback)).isEqualTo(fallback)
        assertThat(ErrorMessageFormatter.normalizeUserError("none", fallback)).isEqualTo(fallback)
        assertThat(ErrorMessageFormatter.normalizeUserError("error", fallback)).isEqualTo(fallback)
        assertThat(ErrorMessageFormatter.normalizeUserError("Error", fallback)).isEqualTo(fallback)
    }

    @Test
    fun normalizeUserError_wrapsShortOrNonDescriptiveFragmentsWithDiagnosticDetail() {
        val fallback = "CalDAV sync failed"
        assertThat(ErrorMessageFormatter.normalizeUserError("ro", fallback))
            .isEqualTo("CalDAV sync failed (ro)")
        assertThat(ErrorMessageFormatter.normalizeUserError("404", fallback))
            .isEqualTo("CalDAV sync failed (404)")
        assertThat(ErrorMessageFormatter.normalizeUserError("a b", fallback))
            .isEqualTo("CalDAV sync failed (a b)")
    }

    @Test
    fun normalizeUserError_stripsControlCharsCollapsesWhitespaceAndPreservesFullReadableErrors() {
        val raw = "CalDAV\u0000 PUT failed\n  with   HTTP\t503: Service\u0007 Unavailable"
        assertThat(ErrorMessageFormatter.normalizeUserError(raw, "Fallback"))
            .isEqualTo("CalDAV PUT failed with HTTP 503: Service Unavailable")
    }

    @Test
    fun normalizeUserError_capsOnlyExtremeLengthsCleanly() {
        val mediumMessage = "CalDAV authentication failed (401): The Nextcloud app password was rejected for user alice."
        assertThat(ErrorMessageFormatter.normalizeUserError(mediumMessage, "Sync failed"))
            .isEqualTo(mediumMessage)

        val longMessage = (1..30).joinToString(" ") { "CalDAVServerErrorSegment$it" }
        val normalized = ErrorMessageFormatter.normalizeUserError(longMessage, "Sync failed")
        assertThat(normalized.length).isAtMost(400)
        assertThat(normalized).endsWith("...")
        assertThat(normalized).startsWith("CalDAVServerErrorSegment1")
    }

    @Test
    fun fromThrowable_preservesShortFragmentsTypeAndCauseDiagnostics() {
        val nullMsg = RuntimeException(null as String?)
        assertThat(ErrorMessageFormatter.fromThrowable(nullMsg, "Sync failed"))
            .isEqualTo("Sync failed (RuntimeException)")

        val twoLetter = IOException("ro")
        assertThat(ErrorMessageFormatter.fromThrowable(twoLetter, "Sync failed"))
            .isEqualTo("Sync failed (IOException: ro)")

        val withCause = IOException("ro", SocketTimeoutException("connect timed out"))
        assertThat(ErrorMessageFormatter.fromThrowable(withCause, "Sync failed"))
            .isEqualTo("Sync failed (IOException: ro; connect timed out)")

        val blankWithDeepCause = IllegalStateException("  ", IOException("TLS handshake failed"))
        assertThat(ErrorMessageFormatter.fromThrowable(blankWithDeepCause, "Sync failed"))
            .isEqualTo("Sync failed (IllegalStateException: TLS handshake failed)")

        val fullMessage = IllegalStateException("CalDAV server returned HTTP 502 Bad Gateway")
        assertThat(ErrorMessageFormatter.fromThrowable(fullMessage, "Sync failed"))
            .isEqualTo("CalDAV server returned HTTP 502 Bad Gateway")
    }
}
