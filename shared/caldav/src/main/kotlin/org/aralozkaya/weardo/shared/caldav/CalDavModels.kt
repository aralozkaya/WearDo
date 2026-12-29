package org.aralozkaya.weardo.shared.caldav

import org.aralozkaya.weardo.shared.model.TodoTask

sealed class CalDavException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

class CalDavAuthException(
    val statusCode: Int,
    message: String,
    cause: Throwable? = null,
) : CalDavException(message, cause)

class CalDavConflictException(
    val statusCode: Int = 412,
    val currentEtag: String? = null,
    message: String = "CalDAV precondition failed (HTTP $statusCode)",
) : CalDavException(message)

class CalDavNotFoundException(
    message: String,
) : CalDavException(message)

class CalDavHttpException(
    val statusCode: Int,
    message: String,
) : CalDavException(message)

open class CalDavSecurityException(
    message: String,
) : CalDavException(message)

class CalDavRedirectOutsideCollectionException(
    message: String,
) : CalDavSecurityException(message)

open class CalDavParseException(
    message: String,
    cause: Throwable? = null,
) : CalDavException(message, cause)

data class CalDavFetchedTask(
    val task: TodoTask,
    val href: String,
    val etag: String?,
)

data class CalDavUpsertResult(
    val etag: String,
    val finalUrl: String,
)

data class CalDavFetchResult(
    val collectionUrl: String,
    val tasks: List<TodoTask>,
    val items: List<CalDavFetchedTask> = emptyList(),
    val ctag: String? = null,
    val syncToken: String? = null,
    val redirected: Boolean = false,
    val permanentRedirect: Boolean = false,
)

sealed interface CalDavTaskLookup {
    data object NotFound : CalDavTaskLookup
    data class Found(val fetched: CalDavFetchedTask) : CalDavTaskLookup
    data object AmbiguousOrNonTask : CalDavTaskLookup
}
