package org.willcodes.bitbrains.core.api

import org.willcodes.bitbrains.core.account.BitbucketCredentials
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.LOCAL_REFUSAL_FIELD_PREFIX
import org.willcodes.bitbrains.core.model.ServerAddress

/**
 * The Bitbucket REST client for one account, grouped by area.
 *
 * Conventions for every operation in this package:
 * - Operations are `suspend` and safe to call from any thread; they never block the caller's thread.
 * - Failures are returned as [BitbucketResult.Failure] carrying a
 *   [org.willcodes.bitbrains.core.model.BitbucketError]; nothing is thrown except coroutine cancellation.
 * - Reads take [ReadOptions] to choose between the response cache, a conditional request, or a fresh read.
 * - Lists are paged: pass a [PageRequest] and follow [Page.next]; never compute page numbers.
 * - Only `core.data` and `core.sync` use this package.
 */
internal interface BitbucketApi {
    val pullRequests: PullRequestsApi
    val comments: CommentsApi
    val tasks: TasksApi
    val pipelines: PipelinesApi
    val repositories: RepositoriesApi
    val users: UsersApi
}

/** Creates REST clients. Registered as an application service by the REST client implementation. */
internal interface BitbucketApiFactory {
    /**
     * Returns a client that authenticates with [credentials], whose responses are cached under
     * [BitbucketCredentials.account]; creating it does no I/O and cannot fail. The client talks to
     * [BitbucketCredentials.server] only. For a server this plugin cannot talk to, every operation of the client
     * fails with [unsupportedServer] without sending anything.
     */
    fun create(credentials: BitbucketCredentials): BitbucketApi

    /**
     * Returns a client of [server] for checking a token before any account exists: it sends [token] to [server]
     * only, caches nothing and keeps the token only as long as the client is referenced. For a server this plugin
     * cannot talk to, every operation fails with [unsupportedServer] without sending anything.
     */
    fun createUncached(server: ServerAddress, token: String): BitbucketApi

    /**
     * Drops every cached response of [account]; its clients then read afresh. Caches are also cleared on their own
     * when an account is signed out or must sign in again. The default does nothing, for implementations without a
     * cache; an implementation that caches must override it.
     */
    fun clearCache(account: AccountId) {}
}

/**
 * The field of a refusal the client makes itself, without a request, when the account's server does not offer an
 * operation or the plugin cannot talk to that server; see [unsupportedOperation] and [unsupportedServer].
 */
internal const val UNSUPPORTED_FIELD: String = LOCAL_REFUSAL_FIELD_PREFIX + "server"

/** The refusal of an operation the account's server does not offer. */
internal fun unsupportedOperation(): BitbucketError.Rejected =
    BitbucketError.Rejected(fieldErrors = mapOf(UNSUPPORTED_FIELD to CoreApiBundle.message("refused.operation.unsupported")))

/** The refusal of every operation on a server the plugin cannot talk to yet. */
internal fun unsupportedServer(): BitbucketError.Rejected =
    BitbucketError.Rejected(fieldErrors = mapOf(UNSUPPORTED_FIELD to CoreApiBundle.message("refused.server.unsupported")))

/** How a read uses the response cache. */
internal enum class CachePolicy {
    /** Return a cached response without a request when one exists; otherwise read from Bitbucket. */
    PREFER_CACHE,

    /** Revalidate a cached response with a conditional request (`If-None-Match` / `If-Modified-Since`) where Bitbucket supports it. */
    REVALIDATE,

    /** Ignore the cache and read afresh; the fresh response replaces the cached one. Used by manual refresh. */
    BYPASS,
}

/**
 * Options for a read. [maxBytes], when set, is the largest body read; a larger answer is not read to its end and the
 * read fails with [BitbucketError.Unexpected] whose status is [TOO_LARGE_STATUS].
 */
internal data class ReadOptions(val cache: CachePolicy = CachePolicy.REVALIDATE, val maxBytes: Int? = null) {
    companion object {
        val DEFAULT = ReadOptions()
        val FRESH = ReadOptions(CachePolicy.BYPASS)

        /** The status of the failure of a read stopped at its [maxBytes] (HTTP's "content too large"). */
        const val TOO_LARGE_STATUS: Int = 413
    }
}
/** An opaque continuation token for the next page, copied from Bitbucket's `next` link. */
@JvmInline
internal value class PageCursor(val value: String)

/**
 * Which page to read: [cursor] null for the first page; [pageLength] null for the endpoint's default.
 * Implementations clamp [pageLength] to the endpoint's maximum.
 */
internal data class PageRequest(val pageLength: Int? = null, val cursor: PageCursor? = null) {
    init {
        require(pageLength == null || pageLength > 0) { "Page length must be positive" }
    }

    companion object {
        val FIRST = PageRequest()
    }
}

/**
 * One page of a list; [next] is null on the last page. [totalSize] is set only where Bitbucket reports it. [requests]
 * is how many requests reading this page made, for callers that keep to a request budget: more than one where the
 * server has no such list and it is put together from several reads. [cutShort] is true when the server ended the list
 * at a limit of its own: there may be more, which cannot be read.
 */
internal data class Page<out T>(
    val values: List<T>,
    val next: PageCursor? = null,
    val totalSize: Int? = null,
    val requests: Int = 1,
    val cutShort: Boolean = false,
) {
    val isLast: Boolean get() = next == null
}
