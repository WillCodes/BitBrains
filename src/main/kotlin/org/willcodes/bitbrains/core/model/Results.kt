package org.willcodes.bitbrains.core.model

import kotlin.time.Duration

/** The prefix of the field names of refusals the plugin makes itself, before sending anything to Bitbucket. */
internal const val LOCAL_REFUSAL_FIELD_PREFIX: String = "bitbrains."

/**
 * Every way a Bitbucket operation can fail, as seen above the REST client. No layer above it sees raw HTTP.
 *
 * [serverMessage] is Bitbucket's own message when it sent one. It is untrusted text for display or
 * diagnosis only, never contains credentials, and is never used to decide behaviour.
 */
internal sealed interface BitbucketError {
    val serverMessage: String?

    /** The token is missing, invalid, expired or revoked: the user must sign in again. */
    data class Unauthorized(override val serverMessage: String? = null) : BitbucketError

    /**
     * The token lacks a permission or scope; [requiredScopes] lists what Bitbucket asked for, when it said. [action] is
     * what was refused, where more can be said about it than that it is not allowed.
     */
    data class Forbidden(
        override val serverMessage: String? = null,
        val requiredScopes: List<String> = emptyList(),
        val action: RefusedAction? = null,
    ) : BitbucketError

    /**
     * The resource does not exist or cannot be seen. Bitbucket answers 404 rather than 401 for a private
     * repository without valid credentials; [possiblyUnauthenticated] is true when that may be the cause.
     */
    data class NotFound(override val serverMessage: String? = null, val possiblyUnauthenticated: Boolean = false) : BitbucketError

    /** Too many requests; retry after [retryAfter] when Bitbucket said how long. */
    data class RateLimited(val retryAfter: Duration? = null, override val serverMessage: String? = null) : BitbucketError

    /** The change conflicts with the current state, such as resolving an already resolved comment. */
    data class Conflict(override val serverMessage: String? = null) : BitbucketError

    /**
     * Bitbucket refused the request as invalid for the item's state or input, such as merging a closed or
     * conflicting pull request, or an out-of-range comment position. [fieldErrors] maps field names to messages.
     *
     * Field names starting with [LOCAL_REFUSAL_FIELD_PREFIX] are reserved for input the plugin refuses itself
     * before sending; the REST client never reports one from Bitbucket.
     */
    data class Rejected(override val serverMessage: String? = null, val fieldErrors: Map<String, String> = emptyMap()) : BitbucketError {
        /** True when the plugin refused this itself, before sending: every field is a reserved local one. */
        val isLocalRefusal: Boolean
            get() = serverMessage == null && fieldErrors.isNotEmpty() && fieldErrors.keys.all { it.startsWith(LOCAL_REFUSAL_FIELD_PREFIX) }
    }

    /**
     * No response: offline, DNS, TLS, proxy or timeout. [description] names the failure without request details.
     * [neverSent] is true when it is certain that no connection was made, so the request cannot have had an effect.
     */
    data class Network(val description: String? = null, val neverSent: Boolean = false) : BitbucketError {
        override val serverMessage: String? get() = null
    }

    /** Bitbucket failed (5xx). */
    data class Server(val status: Int, override val serverMessage: String? = null) : BitbucketError

    /** Anything else, including a response that could not be read; [answer] says what came instead, when that is known. */
    data class Unexpected(val status: Int? = null, override val serverMessage: String? = null, val answer: UnexpectedAnswer? = null) : BitbucketError
}

/** An action whose refusal has reasons of its own. */
internal enum class RefusedAction {
    MERGE,

    /** Editing, deleting or resolving a comment or task. */
    CHANGE_COMMENT,
}

/** What came back in place of the answer asked for. */
internal enum class UnexpectedAnswer {
    /** A diff was asked for and something else came. */
    NOT_A_DIFF,

    /** A web page, as a sign-in or proxy page in front of the server sends. */
    WEB_PAGE,

    /** The request was sent on to another address, as to a sign-in page; it was not followed. */
    REDIRECTED,
}

/**
 * The single failure convention for Bitbucket work in this plugin: operations return a [BitbucketResult]
 * instead of throwing. A [Failure] carries a [BitbucketError]; programming errors still throw, and coroutine
 * cancellation always propagates as `CancellationException`, never as a failure.
 */
internal sealed interface BitbucketResult<out T> {
    data class Success<out T>(val value: T) : BitbucketResult<T>

    data class Failure(val error: BitbucketError) : BitbucketResult<Nothing>

    companion object {
        fun <T> success(value: T): BitbucketResult<T> = Success(value)

        fun failure(error: BitbucketError): BitbucketResult<Nothing> = Failure(error)
    }
}

/** The value, or null on failure. */
internal fun <T> BitbucketResult<T>.getOrNull(): T? = (this as? BitbucketResult.Success)?.value

/** The error, or null on success. */
internal fun BitbucketResult<*>.errorOrNull(): BitbucketError? = (this as? BitbucketResult.Failure)?.error

/** The value, or the result of [onFailure] for the error. */
internal inline fun <T> BitbucketResult<T>.getOrElse(onFailure: (BitbucketError) -> T): T = when (this) {
    is BitbucketResult.Success -> value
    is BitbucketResult.Failure -> onFailure(error)
}

/** Transforms a success; a failure passes through unchanged. */
internal inline fun <T, R> BitbucketResult<T>.map(transform: (T) -> R): BitbucketResult<R> = when (this) {
    is BitbucketResult.Success -> BitbucketResult.Success(transform(value))
    is BitbucketResult.Failure -> this
}

/** Chains another operation after a success; a failure passes through unchanged. */
internal inline fun <T, R> BitbucketResult<T>.andThen(next: (T) -> BitbucketResult<R>): BitbucketResult<R> = when (this) {
    is BitbucketResult.Success -> next(value)
    is BitbucketResult.Failure -> this
}

/** Runs [action] on success and returns the result unchanged. */
internal inline fun <T> BitbucketResult<T>.onSuccess(action: (T) -> Unit): BitbucketResult<T> {
    if (this is BitbucketResult.Success) action(value)
    return this
}

/** Runs [action] on failure and returns the result unchanged. */
internal inline fun <T> BitbucketResult<T>.onFailure(action: (BitbucketError) -> Unit): BitbucketResult<T> {
    if (this is BitbucketResult.Failure) action(error)
    return this
}
