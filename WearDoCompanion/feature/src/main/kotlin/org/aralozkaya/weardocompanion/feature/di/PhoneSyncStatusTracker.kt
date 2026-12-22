package org.aralozkaya.weardocompanion.feature.di

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.aralozkaya.weardo.shared.model.ErrorMessageFormatter
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

data class PhoneSyncStatusEvent(
    val id: Long,
    val message: String,
    val isError: Boolean = false,
)

class PhoneSyncStatusTracker {
    private val nextEventId = AtomicLong(1L)
    private val _latestEvent = MutableStateFlow<PhoneSyncStatusEvent?>(null)
    val latestEvent: StateFlow<PhoneSyncStatusEvent?> = _latestEvent.asStateFlow()

    fun recordStatus(message: String): PhoneSyncStatusEvent {
        val event = PhoneSyncStatusEvent(
            id = nextEventId.getAndIncrement(),
            message = message,
            isError = false,
        )
        _latestEvent.value = event
        return event
    }

    fun recordError(rawMessage: String?, fallback: String = "Sync failed."): PhoneSyncStatusEvent {
        val normalized = ErrorMessageFormatter.normalizeUserError(rawMessage, fallback)
        val event = PhoneSyncStatusEvent(
            id = nextEventId.getAndIncrement(),
            message = normalized,
            isError = true,
        )
        _latestEvent.value = event
        return event
    }

    fun recordThrowable(throwable: Throwable, fallback: String = "Sync failed."): PhoneSyncStatusEvent {
        val normalized = ErrorMessageFormatter.fromThrowable(throwable, fallback)
        val event = PhoneSyncStatusEvent(
            id = nextEventId.getAndIncrement(),
            message = normalized,
            isError = true,
        )
        _latestEvent.value = event
        return event
    }

    fun clearEvent(eventId: Long) {
        _latestEvent.update { current ->
            if (current?.id == eventId) null else current
        }
    }

    fun clearAll() {
        _latestEvent.value = null
    }
}

object PhoneSyncStatusTrackerRegistry {
    private val trackers = Collections.synchronizedMap(WeakHashMap<SyncCoordinator, PhoneSyncStatusTracker>())

    fun forCoordinator(coordinator: SyncCoordinator): PhoneSyncStatusTracker =
        synchronized(trackers) {
            trackers.getOrPut(coordinator) { PhoneSyncStatusTracker() }
        }
}
