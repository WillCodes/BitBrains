package org.willcodes.bitbrains.core.api.dc.impl

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.diagnostic.debug
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import org.willcodes.bitbrains.core.api.CachePolicy
import org.willcodes.bitbrains.core.api.CoreApiBundle
import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageCursor
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.api.impl.AccountState
import org.willcodes.bitbrains.core.api.impl.BitbucketJson
import org.willcodes.bitbrains.core.api.impl.BodyTooLargeException
import org.willcodes.bitbrains.core.api.impl.ErrorMapping
import org.willcodes.bitbrains.core.api.impl.HttpCall
import org.willcodes.bitbrains.core.api.impl.HttpReply
import org.willcodes.bitbrains.core.api.impl.HttpTransport
import org.willcodes.bitbrains.core.api.impl.RequestLimits
import org.willcodes.bitbrains.core.api.impl.RestClient
import org.willcodes.bitbrains.core.api.impl.UnreadableResponse
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.UnexpectedAnswer
import org.willcodes.bitbrains.core.model.map
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** The answer's content type without its parameters, in lower case; null when it names none. */
internal fun HttpReply.mediaType(): String? = header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

/** Whether the answer says it is a web page. */
internal fun HttpReply.isWebPage(): Boolean = mediaType().let { it == "text/html" || it == "application/xhtml+xml" }

/** What is wrong with an answer that should have been JSON; null when it does not say it is a web page. */
private fun webPageInstead(reply: HttpReply): UnexpectedAnswer? = UnexpectedAnswer.WEB_PAGE.takeIf { reply.isWebPage() && reply.body.isNotEmpty() }

/** File types whose contents are never a web page, so one that comes in their place is not the file. */
private val NEVER_WEB_PAGES = setOf(
    "bat", "c", "cpp", "cs", "css", "csv", "gif", "go", "gradle", "h", "java", "jpeg", "jpg", "json", "kt", "kts", "png", "properties", "py", "rb", "rs", "sh",
    "sql", "swift", "toml", "yaml", "yml",
)

/**
 * What is wrong with an answer that should have been the contents of the file at [path]. A repository may hold web
 * pages, and files that quote them, so an answer is refused only when it says it is a web page, is one from its first
 * character on, and the file's type can never be one.
 */
internal fun webPageInsteadOfFile(path: String, reply: HttpReply): UnexpectedAnswer? {
    if (!reply.isWebPage() || path.substringAfterLast('/').substringAfterLast('.', "").lowercase() !in NEVER_WEB_PAGES) return null
    val start = String(reply.body, 0, minOf(reply.body.size, 200), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n').lowercase()
    return UnexpectedAnswer.WEB_PAGE.takeIf { start.startsWith("<!doctype html") || start.startsWith("<html") }
}

/**
 * What the server said about one file's threads while the diff was from [target] (null when not known) to source head
 * [head]: the threads [examined], and those [orphaned].
 */
internal class FileOrphans(val head: String, val target: String?, val examined: Set<Long>, val orphaned: Set<Long>)

/**
 * A merge that was sent and not confirmed; [closesSourceBranch] when the source branch was to be deleted after it.
 * [lostAt] is when its answer was lost, on the client's clock; null when the server answered that it took the merge.
 */
internal class UnconfirmedMerge(val closesSourceBranch: Boolean, val lostAt: Long? = null)

/**
 * Whether the server still accepts a token, as last asked at [at] on the client's clock. The token is known only by its
 * [digest], so that it is not kept here.
 */
internal class TokenCheck(val digest: String, val at: Long, val refused: Boolean)

/**
 * What a Data Center client keeps per account beyond the shared cache, pacing and finished merges: the slug of the
 * user the token belongs to, once known, which the verdict endpoints need in their path, and the user names of the
 * users read so far, by slug, which reviewer writes and list filters need. [orphans] keeps which threads of a file the
 * server no longer places on a pull request's diff, so that this is asked again only when the diff changes.
 */
internal class DcAccountState(val shared: AccountState) {
    @Volatile
    var userSlug: String? = null

    val userNames: RecentMap<String, String> = RecentMap(2000)

    val orphans: RecentMap<Pair<PrId, String>, FileOrphans> = RecentMap(1000)

    /** Why the source branch of a finished merge was not deleted, by merge task id, until the merge's status is read. */
    val keptBranches: RecentMap<String, BitbucketError> = RecentMap(32)

    /** Merges sent whose answer did not say the pull request is merged, by merge task id, until it is known. */
    val unconfirmedMerges: RecentMap<String, UnconfirmedMerge> = RecentMap(32)

    /**
     * Pull requests whose last merge was not confirmed, until it is known to have ended, with whether their source
     * branch was to be deleted: a later merge may find that one done.
     */
    val mergesInDoubt: RecentMap<PrId, Boolean> = RecentMap(32)

    /** Held while the server is asked about the token, so that refusals arriving together ask once. */
    val tokenCheckLock: Mutex = Mutex()

    /** The last answer about the token; written holding [tokenCheckLock], except to forget it. */
    @Volatile
    var tokenCheck: TokenCheck? = null

    /**
     * Says whether the account is signed in on its server and may use what is kept. When it is again after it was not,
     * the last answer about its token is forgotten: it is about the token as it was before.
     */
    fun setUsable(usable: Boolean) {
        val cache = shared.cache ?: return
        if (usable && !cache.usable) tokenCheck = null
        cache.usable = usable
    }

    /** Forgets the answers kept for this account. */
    fun clear() {
        shared.cache?.clear()
        orphans.clear()
        tokenCheck = null
    }
}

/**
 * Sends requests to one Bitbucket Data Center server for one client.
 *
 * Credential rules:
 * - A request is sent only to a URL the server's own rule accepts ([ServerHost.isOwn]): its scheme, host and port,
 *   under its context path and REST prefix. Any other URL fails as `Unexpected` without being sent, so the token
 *   never leaves for another origin.
 * - Redirects are never followed: a 3xx answer fails the request as `Unexpected` and nothing is re-sent, so the
 *   token cannot be carried to wherever a redirect points.
 * - [token] is asked for once per request and held only in local variables. A token with anything but visible
 *   ASCII characters is refused as `Unauthorized` before any header is built.
 * - While [mayUse] is false nothing is sent, with or without a token: every request fails as `Unauthorized`.
 * - A 401 that means the token itself was refused (see [DcErrors.refusesToken]) is reported to [tokenRefused].
 *   One that does not say what it means is settled by a read every valid token may make, sent at most once in
 *   [TOKEN_CHECK_INTERVAL] per token: only when the server itself refuses that too is the token taken for refused.
 *
 * The server sends no validators (`ETag`, `Last-Modified`), so no conditional request is made: a read that asks to
 * revalidate reads afresh, and the cache serves only reads that prefer it. Lists are paged by `start` and `limit`;
 * a cursor is the next page's URL, which must again be one of the server's own.
 *
 * Every call runs on [dispatcher]; nothing but cancellation is thrown. Logging (category `bitbrains.api`) names the
 * method, the path template, the status and the duration only; no URL, header or body is logged.
 */
internal class DcRestClient(
    private val transport: HttpTransport,
    val host: ServerHost,
    private val token: suspend () -> String?,
    val state: DcAccountState,
    private val limits: RequestLimits = RequestLimits(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    val log: Logger = LOG,
    private val tokenRefused: suspend (sentToken: String) -> Unit = {},
    val nanoTime: () -> Long = System::nanoTime,
    private val mayUse: () -> Boolean = { true },
) {
    private val shared: AccountState get() = state.shared

    /**
     * Reads [url] as [options] says. [withToken] false sends no `Authorization` header (for reads the server answers
     * without one); [identityRead] marks a read every valid token may make, so a 401 there means the token was refused.
     * [refuse] names what is wrong with a successful answer that is not what was asked for (by default, a web page);
     * such an answer is never kept.
     */
    suspend fun read(
        url: URI,
        template: String,
        options: ReadOptions,
        accept: String = ACCEPT_JSON,
        store: Boolean = true,
        withToken: Boolean = true,
        identityRead: Boolean = false,
        refuse: (HttpReply) -> UnexpectedAnswer? = ::webPageInstead,
    ): BitbucketResult<HttpReply> = withContext(dispatcher) {
        readOnDispatcher(url, template, options, accept, store, withToken, identityRead, bodyLimit = null, refuse) {}
    }

    private suspend fun readOnDispatcher(
        url: URI,
        template: String,
        options: ReadOptions,
        accept: String,
        store: Boolean,
        withToken: Boolean,
        identityRead: Boolean,
        bodyLimit: Int?,
        refuse: (HttpReply) -> UnexpectedAnswer?,
        onTooLarge: () -> Unit,
    ): BitbucketResult<HttpReply> {
        if (!host.isOwn(url)) return notOwn(GET, template)
        // Answers read without the token are not kept: the cache holds what the account sees.
        val cache = shared.cache?.takeIf { store && withToken }
        val key = url.toString()
        val cached = cache?.get(key)
        if (cached != null && options.cache == CachePolicy.PREFER_CACHE) {
            if (cached.reply.body.size > (options.maxBytes ?: Int.MAX_VALUE)) return tooLargeFailure()
            log.debug { "GET $template served from cache" }
            return BitbucketResult.success(cached.reply)
        }
        val generation = cache?.generation ?: 0L
        val ceiling = if (accept == ACCEPT_JSON) limits.maxJsonBytes else limits.maxTextBytes
        val maxBytes = bodyLimit ?: options.maxBytes?.coerceIn(1, ceiling) ?: ceiling
        var tooLarge = false
        val result = exchange(GET, url, template, null, accept, maxBytes, withToken, identityRead) {
            tooLarge = true
            onTooLarge()
        }
        if (result is BitbucketResult.Success) {
            refuse(result.value)?.let { return refusedAnswer(GET, template, result.value, it) }
        }
        if (cache != null && result is BitbucketResult.Success) {
            if (result.value.body.size > maxBytes) return tooLargeFailure()
            cache.put(key, result.value, generation)
        }
        if (tooLarge && bodyLimit == null && options.maxBytes != null) return tooLargeFailure()
        return result
    }

    /** The failure for an answer that arrived but is not what was asked for; only its kind and media type are logged, never the answer. */
    private fun refusedAnswer(method: String, template: String, reply: HttpReply, answer: UnexpectedAnswer): BitbucketResult<Nothing> {
        val type = reply.mediaType()?.takeIf(MEDIA_TYPE::matches) ?: "no usable media type"
        log.info("$method $template refused: status ${reply.status} with an answer that is ${answer.name.lowercase().replace('_', ' ')} ($type)")
        return BitbucketResult.failure(BitbucketError.Unexpected(reply.status, answer = answer))
    }

    private fun tooLargeFailure(): BitbucketResult<Nothing> =
        BitbucketResult.failure(BitbucketError.Unexpected(status = ReadOptions.TOO_LARGE_STATUS))

    private fun notOwn(method: String, template: String): BitbucketResult<Nothing> {
        log.info("$method $template not sent: not a REST address of the account's server")
        return BitbucketResult.failure(BitbucketError.Unexpected())
    }

    /** Reads [url] as raw bytes, at most [maxBytes]; null when the answer is larger (the rest is not read). Never cached. */
    suspend fun readBytes(url: URI, template: String, options: ReadOptions, maxBytes: Int, refuse: (HttpReply) -> UnexpectedAnswer? = { null }): BitbucketResult<ByteArray?> = withContext(dispatcher) {
        val limit = maxBytes.coerceIn(1, limits.maxTextBytes)
        var tooLarge = false
        when (val result = readOnDispatcher(url, template, options, ACCEPT_FILE, store = false, withToken = true, identityRead = false, bodyLimit = limit, refuse) { tooLarge = true }) {
            is BitbucketResult.Success -> BitbucketResult.success(result.value.body.takeIf { it.size <= limit })
            is BitbucketResult.Failure -> if (tooLarge) BitbucketResult.success(null) else result
        }
    }

    /**
     * Whether a successful answer is the REST API's own: empty, or JSON. A page of HTML with status 200 comes from
     * something in front of the server (a sign-on proxy), so the write it answers did not happen.
     */
    private fun isRestAnswer(reply: HttpReply): Boolean = reply.body.isEmpty() || reply.header("Content-Type")?.contains("json", ignoreCase = true) == true

    /**
     * Sends a write; afterwards, whatever the outcome and even when cancelled, drops the cached reads it may have
     * changed. [timeout] is how long it may take in all, when that is longer than usual.
     */
    suspend fun write(method: String, url: URI, template: String, body: JsonElement? = null, timeout: Duration? = null): BitbucketResult<HttpReply> =
        withContext(dispatcher) {
            if (!host.isOwn(url)) return@withContext notOwn(method, template)
            val bytes = body?.toString()?.toByteArray(Charsets.UTF_8)
            try {
                val result = exchange(method, url, template, bytes, ACCEPT_JSON, limits.maxJsonBytes, withToken = true, identityRead = false, timeout = timeout)
                if (result is BitbucketResult.Success && !isRestAnswer(result.value)) {
                    log.info("$method $template failed: the answer was not the REST API's")
                    BitbucketResult.failure(BitbucketError.Unexpected(result.value.status, answer = webPageInstead(result.value)))
                } else {
                    result
                }
            } finally {
                invalidate(url)
            }
        }

    private suspend fun exchange(
        method: String,
        url: URI,
        template: String,
        body: ByteArray?,
        accept: String,
        maxBytes: Int,
        withToken: Boolean,
        identityRead: Boolean,
        timeout: Duration? = null,
        onRefused: () -> Unit = {},
        onTooLarge: () -> Unit = {},
    ): BitbucketResult<HttpReply> {
        val refused = { left: Duration ->
            log.debug { "$method $template refused while backing off" }
            BitbucketResult.failure(BitbucketError.RateLimited(left))
        }
        shared.throttle.remainingBackOff()?.let { return refused(it) }
        val secret = if (withToken) {
            val value = token() ?: return BitbucketResult.failure(BitbucketError.Unauthorized())
            if (!RestClient.isUsableToken(value)) {
                log.info("$method $template not sent: the token contains characters a token cannot have")
                return BitbucketResult.failure(BitbucketError.Unauthorized())
            }
            value
        } else {
            null
        }
        var tokenWasRefused = false
        var tokenInDoubt = false
        val result = shared.throttle.paced(refused) {
            // Checked after the wait for a slot, so nothing still waiting is sent once the server is not to be used.
            if (!mayUse()) return@paced BitbucketResult.failure(BitbucketError.Unauthorized())
            withTimeoutOrNull(timeout ?: limits.deadline) {
                exchangeOnce(method, url, template, body, accept, maxBytes, secret, identityRead, timeout, onTooLarge, { tokenInDoubt = true }) { tokenWasRefused = true }
            } ?: run {
                log.info("$method $template failed: deadline passed")
                BitbucketResult.failure(BitbucketError.Network(CoreApiBundle.message("network.timeout")))
            }
        }
        if (tokenWasRefused && secret != null) {
            onRefused()
            onTokenRefused(secret)
        }
        if (tokenInDoubt && secret != null && isTokenRefused(secret)) {
            return BitbucketResult.failure(BitbucketError.Unauthorized((result as? BitbucketResult.Failure)?.error?.serverMessage))
        }
        return result
    }

    /** Whether the server refuses [secret] on a read every valid token may make; an answer is good for a while. */
    private suspend fun isTokenRefused(secret: String): Boolean = state.tokenCheckLock.withLock {
        val digest = digestOf(secret)
        val last = state.tokenCheck
        if (last != null && last.digest == digest && nanoTime() - last.at < TOKEN_CHECK_INTERVAL.inWholeNanoseconds) return last.refused
        // Replaced meanwhile: the new token would be asked about, which says nothing about this one.
        if (token() != secret) return false
        var refused = false
        val answer = exchange(GET, tokenCheckUrl(), TOKEN_CHECK_TEMPLATE, null, ACCEPT_JSON, limits.maxJsonBytes, withToken = true, identityRead = true, onRefused = { refused = true })
        // Never sent, because the server is not to be used or the token is gone: that says nothing about the token.
        if (!refused && (answer as? BitbucketResult.Failure)?.error is BitbucketError.Unauthorized) return false
        log.info("a refusal did not say whether it was about the token: the token is ${if (refused) "refused" else "not refused"}")
        state.tokenCheck = TokenCheck(digest, nanoTime(), refused)
        refused
    }

    /** A read that every valid token may make and an anonymous request may not. */
    fun tokenCheckUrl(): URI = host.api("profile", "recent", "repos", query = listOf("limit" to "1"))

    private fun digestOf(secret: String): String =
        MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private suspend fun exchangeOnce(
        method: String,
        url: URI,
        template: String,
        body: ByteArray?,
        accept: String,
        maxBytes: Int,
        secret: String?,
        identityRead: Boolean,
        timeout: Duration?,
        onTooLarge: () -> Unit,
        onDoubt: () -> Unit,
        onRefused: () -> Unit,
    ): BitbucketResult<HttpReply> {
        val headers = mutableListOf("Accept" to accept, "User-Agent" to USER_AGENT)
        // Checked again right where the header is attached: the token goes only to the server's own REST URLs.
        if (secret != null && host.isOwn(url)) headers += "Authorization" to "Bearer $secret"
        if (body != null) headers += "Content-Type" to "application/json; charset=utf-8"
        val started = nanoTime()
        val reply = try {
            transport.send(HttpCall(method, url, headers, body, maxBytes, timeout))
        } catch (e: CancellationException) {
            throw e
        } catch (_: BodyTooLargeException) {
            log.info("$method $template failed: the answer was larger than allowed")
            onTooLarge()
            return BitbucketResult.failure(BitbucketError.Unexpected())
        } catch (e: IOException) {
            val error = ErrorMapping.fromException(e).copy(neverSent = ErrorMapping.neverConnected(e))
            log.info("$method $template failed: ${error.description}")
            return BitbucketResult.failure(error)
        } catch (e: Exception) {
            log.info("$method $template failed: ${e.javaClass.simpleName}")
            return BitbucketResult.failure(BitbucketError.Unexpected())
        }
        val millis = (nanoTime() - started) / 1_000_000
        log.debug { "$method $template -> ${reply.status} in ${millis}ms" }
        if (reply.status in 300..399) {
            log.info("$method $template failed: redirect not followed")
            return BitbucketResult.failure(BitbucketError.Unexpected(reply.status, answer = UnexpectedAnswer.REDIRECTED))
        }
        if (reply.status == 429) {
            val error = DcErrors.fromReply(reply, identityRead) as BitbucketError.RateLimited
            val wait = shared.throttle.onRateLimited(error.retryAfter)
            log.info("$method $template rate limited; backing off for ${wait.inWholeSeconds}s")
            return BitbucketResult.failure(error.copy(retryAfter = wait))
        }
        shared.throttle.onAnswered()
        if (reply.status in 200..299) return BitbucketResult.success(reply)
        if (reply.status >= 500) log.info("$method $template -> server error ${reply.status}")
        val error = DcErrors.fromReply(reply, identityRead && secret != null)
        if (error is BitbucketError.Unauthorized && secret != null) onRefused()
        if (secret != null && DcErrors.leavesTokenInDoubt(reply, identityRead)) onDoubt()
        return BitbucketResult.failure(error)
    }

    private suspend fun onTokenRefused(sentToken: String) {
        try {
            tokenRefused(sentToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("handling a refused token failed (${e.javaClass.simpleName})")
        }
    }

    /**
     * Drops cached reads a write to [url] may have changed: for a write under one pull request, everything cached for
     * that pull request and the repository's pull request list; for another write in a repository, everything cached
     * for the repository; for anything else, the whole cache. Paths are compared decoded and ignoring case, whatever
     * REST group they are under.
     */
    fun invalidate(url: URI) {
        val cache = shared.cache ?: return
        val segments = scopeOf(url.toString())
        if (segments == null || segments.size < 4 || segments[0] != "projects" || segments[2] != "repos") {
            cache.clear()
            return
        }
        val repoPrefix = segments.take(4).joinToString("/")
        val pullRequest = segments.getOrNull(5)?.takeIf { segments[4] == "pull-requests" && it.all(Char::isDigit) }
        if (pullRequest == null) {
            cache.removeIf { key -> scopeOf(key)?.joinToString("/")?.let { it == repoPrefix || it.startsWith("$repoPrefix/") } ?: true }
            return
        }
        val list = "$repoPrefix/pull-requests"
        val prPrefix = "$list/$pullRequest"
        cache.removeIf { key ->
            scopeOf(key)?.joinToString("/")?.let { it == list || it == prPrefix || it.startsWith("$prPrefix/") || it.startsWith("$prPrefix.") } ?: true
        }
    }

    /** The decoded, lower-case path segments of a REST URL after its group and version; null for anything else. */
    private fun scopeOf(text: String): List<String>? {
        val uri = host.parse(text)?.takeIf(host::isOwn) ?: return null
        val prefix = host.server.contextPath + "/rest/"
        val rest = uri.rawPath?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix) ?: return null
        val segments = rest.split('/').filter { it.isNotEmpty() }.map { URLDecoder.decode(it, StandardCharsets.UTF_8).lowercase() }
        return segments.drop(2)
    }

    /** Reads [url] and maps its JSON body with [map]; a body that cannot be mapped is `Unexpected`. */
    suspend fun <T> readJson(url: URI, template: String, options: ReadOptions, identityRead: Boolean = false, map: (JsonElement) -> T): BitbucketResult<T> =
        when (val result = read(url, template, options, identityRead = identityRead)) {
            is BitbucketResult.Success -> decodeReply(result.value, map)
            is BitbucketResult.Failure -> result
        }

    /**
     * Reads a raw diff, its file headers in git's form ([RawDiffs.normalize]). The server offers diffs as JSON too and
     * prefers that whenever anything but plain text is accepted, so exactly plain text is asked for, and an answer of
     * any other type is refused.
     */
    suspend fun readDiff(url: URI, template: String, options: ReadOptions): BitbucketResult<String> =
        when (val result = read(url, template, options, accept = ACCEPT_DIFF, refuse = ::notADiff)) {
            is BitbucketResult.Success -> withContext(dispatcher) { BitbucketResult.success(RawDiffs.normalize(result.value.text())) }
            is BitbucketResult.Failure -> result
        }

    /** What came in place of a raw diff; null for plain text, and for an answer that says it has no content. */
    private fun notADiff(reply: HttpReply): UnexpectedAnswer? = when {
        reply.mediaType() == ACCEPT_DIFF || (reply.status == 204 && reply.body.isEmpty()) -> null
        reply.isWebPage() -> UnexpectedAnswer.WEB_PAGE
        else -> UnexpectedAnswer.NOT_A_DIFF
    }

    /** Sends a write, allowing it [timeout] when that is longer than usual, and maps the JSON answer with [map]. */
    suspend fun <T> writeJson(method: String, url: URI, template: String, body: JsonElement?, timeout: Duration? = null, map: (JsonElement) -> T): BitbucketResult<T> =
        when (val result = write(method, url, template, body, timeout)) {
            is BitbucketResult.Success -> decodeReply(result.value, map)
            is BitbucketResult.Failure -> result
        }

    /** Sends a write whose answer carries nothing the caller needs. */
    suspend fun writeUnit(method: String, url: URI, template: String, body: JsonElement? = null): BitbucketResult<Unit> =
        when (val result = write(method, url, template, body)) {
            is BitbucketResult.Success -> BitbucketResult.success(Unit)
            is BitbucketResult.Failure -> result
        }

    /**
     * Reads one page of a list. The first page is [first] with the requested length clamped to [maxPageLength]; a later
     * page is the cursor's URL, which must be one of the server's own REST URLs. [item] returning null leaves an entry
     * out on purpose; an entry it cannot read is skipped and counted in the log. The cursor of the next page is this
     * page's URL with `start` set to the server's `nextPageStart`, unless the page says it is the last one. With
     * [mayEndAtLimit], for lists the server ends at a limit of its own without saying so, a last page that is full
     * counts as cut short.
     */
    suspend fun <T> readPage(
        page: PageRequest,
        maxPageLength: Int,
        template: String,
        options: ReadOptions,
        first: (Int?) -> URI,
        mayEndAtLimit: Boolean = false,
        item: (JsonElement) -> T?,
    ): BitbucketResult<Page<T>> {
        val url = page.cursor?.let { cursor ->
            host.parse(cursor.value)?.takeIf(host::isOwn) ?: return notOwn(GET, template)
        } ?: first((page.pageLength ?: DEFAULT_PAGE_LENGTH).coerceAtMost(maxPageLength))
        val reply = when (val result = read(url, template, options)) {
            is BitbucketResult.Success -> result.value
            is BitbucketResult.Failure -> return result
        }
        return when (val decoded = decodeReply(reply) { element -> pageOf(element, url, template, maxPageLength.takeIf { mayEndAtLimit }, item) }) {
            is BitbucketResult.Success -> BitbucketResult.success(decoded.value)
            is BitbucketResult.Failure -> decoded
        }
    }

    /**
     * Reads a list the server gives in one answer only, up to a limit of its own: it takes no `start`, so asking for a
     * next page would bring the same entries again. The page is cut short when the server says it is not the last one
     * or it is full.
     */
    suspend fun <T> readSinglePage(
        maxPageLength: Int,
        template: String,
        options: ReadOptions,
        first: (Int?) -> URI,
        item: (JsonElement) -> T?,
    ): BitbucketResult<Page<T>> =
        readPage(PageRequest(pageLength = maxPageLength), maxPageLength, template, options, first, mayEndAtLimit = true, item = item).map { page ->
            val cutShort = page.cutShort || page.next != null
            if (cutShort) log.info("GET $template: the server's limit cut the list short after ${page.values.size} entries")
            page.copy(next = null, cutShort = cutShort)
        }

    /**
     * The page in [element]. With [fullLength] a last page that is full is cut short: one with as many entries, readable
     * or not, as the limit the answer itself names (the server may allow less than was asked for), or else [fullLength].
     */
    private fun <T> pageOf(element: JsonElement, url: URI, template: String, fullLength: Int?, item: (JsonElement) -> T?): Page<T> {
        val root = element as? JsonObject ?: throw UnreadableResponse("page is not an object")
        val values = root["values"] as? JsonArray ?: throw UnreadableResponse("page without values")
        var skipped = 0
        val items = values.mapNotNull { entry ->
            try {
                item(entry)
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                skipped++
                null
            }
        }
        if (skipped > 0) log.info("GET $template: skipped $skipped entries that could not be read")
        val isLast = (root["isLastPage"] as? JsonPrimitive)?.booleanOrNull ?: true
        val nextStart = (root["nextPageStart"] as? JsonPrimitive)?.intOrNull
        val next = if (!isLast && nextStart != null && nextStart >= 0) PageCursor(withStart(url, nextStart).toString()) else null
        val limit = (root["limit"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: fullLength
        val endsFull = fullLength != null && next == null && limit != null && values.size >= limit
        return Page(items, next, cutShort = endsFull || (!isLast && next == null))
    }

    /** [url] with its `start` parameter set to [start], every other parameter kept in order. */
    private fun withStart(url: URI, start: Int): URI {
        val kept = url.rawQuery?.split('&')?.filter { it.isNotEmpty() && !it.startsWith("start=") }.orEmpty()
        val query = (kept + "start=$start").joinToString("&")
        val base = url.toString().substringBefore('?')
        return URI("$base?$query")
    }

    /**
     * Reads every page of a list, at most [maxItems] entries, stopping after as many pages as [maxItems] needs (plus
     * one). A list that goes on without saying where, or whose cursor repeats, fails as `Unexpected`: what was read
     * must not pass for the whole list.
     */
    suspend fun <T> readAll(
        maxPageLength: Int,
        template: String,
        options: ReadOptions,
        maxItems: Int = 5000,
        first: (Int?) -> URI,
        item: (JsonElement) -> T?,
    ): BitbucketResult<List<T>> = readAllCounted(maxPageLength, template, options, maxItems, first, item).map { it.values }

    /**
     * As [readAll], as one page whose [Page.requests] is how many pages were read, cut short when the list goes on
     * after [maxItems] entries.
     */
    suspend fun <T> readAllCounted(
        maxPageLength: Int,
        template: String,
        options: ReadOptions,
        maxItems: Int = 5000,
        first: (Int?) -> URI,
        item: (JsonElement) -> T?,
    ): BitbucketResult<Page<T>> {
        val all = mutableListOf<T>()
        var pages = 0
        val seen = HashSet<String>()
        val maxPages = (maxItems + maxPageLength - 1) / maxPageLength + 1
        var request = PageRequest(pageLength = maxPageLength)
        repeat(maxPages) {
            yield()
            val page = when (val result = readPage(request, maxPageLength, template, options, first, item = item)) {
                is BitbucketResult.Success -> result.value
                is BitbucketResult.Failure -> return result
            }
            pages++
            all += page.values
            val next = page.next
            if (all.size >= maxItems) {
                return BitbucketResult.success(Page(all.take(maxItems), requests = pages, cutShort = page.cutShort || all.size > maxItems || next != null))
            }
            if (page.cutShort || (next != null && !seen.add(next.value))) {
                log.info("GET $template: the list goes on, but its next page repeats or is not given")
                return BitbucketResult.failure(BitbucketError.Unexpected())
            }
            if (next == null) return BitbucketResult.success(Page(all, requests = pages))
            request = PageRequest(cursor = next)
        }
        log.info("GET $template: stopped after $maxPages pages")
        return BitbucketResult.success(Page(all.take(maxItems), requests = pages, cutShort = true))
    }

    /** Maps the JSON body of [reply] with [map]; a body that cannot be parsed or mapped is `Unexpected`. */
    suspend fun <T> decodeReply(reply: HttpReply, map: (JsonElement) -> T): BitbucketResult<T> = withContext(dispatcher) {
        try {
            BitbucketResult.success(map(BitbucketJson.json.parseToJsonElement(reply.text())))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("could not read a response (${e.javaClass.simpleName})")
            BitbucketResult.failure(BitbucketError.Unexpected(reply.status))
        }
    }

    companion object {
        private val LOG: Logger = Logger.getInstance("bitbrains.api")
        const val GET = "GET"
        const val ACCEPT_JSON = "application/json"

        /** Asked for with raw diffs: alone, because the server answers JSON when anything else is accepted as well. */
        const val ACCEPT_DIFF = "text/plain"

        /** Asked for with file contents, whose type depends on the file. */
        const val ACCEPT_FILE = "text/plain, */*"
        /** How long an answer about whether the token is still accepted is good for. */
        val TOKEN_CHECK_INTERVAL: Duration = 5.minutes

        /** What a media type looks like; anything else a header holds is not logged. */
        private val MEDIA_TYPE = Regex("""[a-z0-9!#$&^_.+-]{1,60}/[a-z0-9!#$&^_.+-]{1,80}""")

        const val TOKEN_CHECK_TEMPLATE = "GET /profile/recent/repos"
        private const val USER_AGENT = "BitBrains-IntelliJ"

        /** The page length asked for when the caller names none (the server's own default is 25). */
        const val DEFAULT_PAGE_LENGTH = 50
    }
}
