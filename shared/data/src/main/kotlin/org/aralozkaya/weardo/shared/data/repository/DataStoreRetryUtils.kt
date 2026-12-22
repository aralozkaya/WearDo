package org.aralozkaya.weardo.shared.data.repository

import androidx.datastore.core.DataStore
import kotlinx.coroutines.delay
import java.io.IOException
import java.nio.file.AccessDeniedException

internal object DataStoreRetryUtils {
    private const val MAX_MOVE_RETRY_ATTEMPTS = 8
    private const val RETRY_BASE_DELAY_MS = 15L

    suspend fun <T> DataStore<T>.updateDataWithMoveRetry(
        transform: suspend (T) -> T,
    ): T {
        for (attempt in 1..MAX_MOVE_RETRY_ATTEMPTS) {
            try {
                return updateData(transform)
            } catch (ex: IOException) {
                if (!ex.hasAccessDeniedInChain() || attempt == MAX_MOVE_RETRY_ATTEMPTS) {
                    throw ex
                }
                delay(RETRY_BASE_DELAY_MS * attempt)
            }
        }
        error("Unreachable")
    }

    fun Throwable.hasAccessDeniedInChain(): Boolean {
        var current: Throwable? = this
        var depth = 0
        while (current != null && depth < 16) {
            if (current is AccessDeniedException) return true
            current = current.cause
            depth++
        }
        return false
    }
}
