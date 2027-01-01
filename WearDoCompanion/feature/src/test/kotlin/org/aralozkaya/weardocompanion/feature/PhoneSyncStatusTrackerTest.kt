package org.aralozkaya.weardocompanion.feature

import com.google.common.truth.Truth.assertThat
import org.aralozkaya.weardocompanion.feature.di.PhoneSyncStatusTracker
import org.junit.Test
import java.io.IOException

class PhoneSyncStatusTrackerTest {

    @Test
    fun clearingAnOlderEventDoesNotDismissTheLatestIdenticalStatus() {
        val tracker = PhoneSyncStatusTracker()
        assertThat(tracker.latestEvent.value).isNull()

        val first = tracker.recordStatus("Sync complete.")
        val second = tracker.recordStatus("Sync complete.")

        assertThat(second.id).isGreaterThan(first.id)
        assertThat(second.message).isEqualTo("Sync complete.")
        assertThat(second.isError).isFalse()
        tracker.clearEvent(first.id)
        assertThat(tracker.latestEvent.value).isEqualTo(second)
        tracker.clearEvent(second.id)
        assertThat(tracker.latestEvent.value).isNull()
    }

    @Test
    fun errorEventsPublishFallbackAndCauseDetails() {
        val tracker = PhoneSyncStatusTracker()
        val missingMessage = tracker.recordError(null, fallback = "Could not reach the watch.")

        assertThat(missingMessage.isError).isTrue()
        assertThat(missingMessage.message).isEqualTo("Could not reach the watch.")
        assertThat(tracker.latestEvent.value).isEqualTo(missingMessage)

        val failure = tracker.recordThrowable(IOException(null, IllegalStateException("Watch disconnected")))

        assertThat(failure.isError).isTrue()
        assertThat(failure.message).contains("Watch disconnected")
        assertThat(tracker.latestEvent.value).isEqualTo(failure)
        tracker.clearAll()
        assertThat(tracker.latestEvent.value).isNull()
    }
}
