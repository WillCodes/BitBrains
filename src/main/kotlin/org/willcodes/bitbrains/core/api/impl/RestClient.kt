package org.willcodes.bitbrains.core.api.impl

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.diagnostic.debug
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.willcodes.bitbrains.core.api.CachePolicy
import org.willcodes.bitbrains.core.api.CoreApiBundle
import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageCursor
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.api.unsupportedServer
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.ServerAddress
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What the REST client keeps per account: the response cache (none for an uncached client), the request pacing and
 * the outcomes of merges Bitbucket finished at once.
 */
internal class AccountState(
    val cache: ResponseCache?,
    val throttle: RequestThrottle,
    val completedMerges: CompletedMerges = CompletedMerges(),
)

/** How long a request may take in all, body included, and how large an answer may be. */
internal data class RequestLimits(
    val deadline: Duration = 120.seconds,
    val maxJsonBytes: Int = 8 * 1024 * 1024,
    val maxTextBytes: Int = 32 * 1024 * 1024,
)

/**
 * Sends requests to Bitbucket for one client: attaches the token, follows redirects safely, paces requests,
 * uses and maintains the response cache, and maps every failure to a [BitbucketError].
 *
 * Credential rules:
 * - The client is for Bitbucket Cloud: when [server] is any other server, every request fails with
 *   `Rejected` before the token is asked for, so that server's token never goes to the Cloud API host.
 * - [token] is asked for once per request and held only in local variables until the request is done. A token
 *   with anything but visible ASCII characters is refused as `Unauthorized` before any header is built.
 * - The `Authorization` header is attached only when the URL being requested is `https` on exactly the API host.
 * - Redirects are never followed by the transport. A redirect of a read is re-issued here, with the token only if
 *   its target is on the API host; a non-https target fails the request. Writes do not follow redirects.
 * - URLs from response data (`next` links) are requested only when they are API URLs.
 * - An error answer from another host (a redirect target) is `Unexpected` and changes no account state.
 *
 * Every call runs on [dispatcher], never on the caller's thread, and no exception other than cancellation
 * leaves it: anything unforeseen becomes `Unexpected`, and only the exception's class name is logged.
 *
 * Logging (category `bitbrains.api`): debug lines with method, path template, status and duration; info lines for
 * rate limiting, server errors and failures, naming the kind of failure only. No URL, header or body is logged.
 */
internal class RestClient(
    private val transport: HttpTransport,
    private val token: suspend () -> String?,
    private val state: AccountState,
    private val nanoTime: () -> Long = System::nanoTime,
    private val limits: RequestLimits = RequestLimits(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val log: Logger = LOG,
    private val tokenRefused: suspend (sentToken: String) -> Unit = {},
    private val server: ServerAddress,
) {
    /** The account's merges that Bitbucket finished at once, shared by every client of the account. */
    val completedMerges: CompletedMerges get() = state.completedMerges

    /**
     * Reads [url] as [options] says, using and refreshing the account's response cache; with [store] false the
     * answer is not kept (used for large, short-lived bodies such as step logs).
     */
    suspend fun read(
        url: URI,
        template: String,
        options: ReadOptions,
        accept: String = ACCEPT_JSON,
        store: Boolean = true,
    ): BitbucketResult<HttpReply> = withContext(dispatcher) {
        readOnDispatcher(url, template, options, accept, store)
    }

    private suspend fun readOnDispatcher(
        url: URI,
        template: String,
        options: ReadOptions,
        accept: String,
        store: Boolean,
        bodyLimit: Int? = null,
        onTooLarge: () -> Unit = {},
    ): BitbucketResult<HttpReply> {
        if (!ApiHost.isApiUrl(url)) return BitbucketResult.failure(BitbucketError.Unexpected())
        val cache = state.cache?.takeIf { store }
        val key = url.toString()
        val cached = cache?.get(key)
        if (cached != null && options.cache == CachePolicy.PREFER_CACHE) {
            // A cached answer larger than this read's limit is as large as a new one would be.
            if (cached.reply.body.size > (options.maxBytes ?: Int.MAX_VALUE)) return tooLargeFailure()
            log.debug { "GET $template served from cache" }
            return BitbucketResult.success(cached.reply)
        }
        val generation = cache?.generation ?: 0L
        val conditional = cached?.takeIf { options.cache == CachePolicy.REVALIDATE && (it.etag != null || it.lastModified != null) }
        val ceiling = if (accept == ACCEPT_TEXT) limits.maxTextBytes else limits.maxJsonBytes
        val maxBytes = bodyLimit ?: options.maxBytes?.coerceIn(1, ceiling) ?: ceiling
        var tooLarge = false
        val result = exchange(GET, url, template, null, accept, conditional, maxBytes) {
            tooLarge = true
            onTooLarge()
        }
        if (cache != null && result is BitbucketResult.Success) {
            // A cached answer larger than this read's limit is not served the next time either.
            if (result.value.body.size > maxBytes) return tooLargeFailure()
            cache.put(key, result.value, generation)
        }
        if (tooLarge && bodyLimit == null && options.maxBytes != null) return tooLargeFailure()
        return result
    }

    /** The answer to a read whose body is over the limit its options set. */
    private fun tooLargeFailure(): BitbucketResult<Nothing> =
        BitbucketResult.failure(BitbucketError.Unexpected(status = ReadOptions.TOO_LARGE_STATUS))

    /**
     * Reads [url] as raw bytes, at most [maxBytes] of them (and never more than text reads allow); the result is
     * null when the answer is larger, in which case the rest of it is not read.
     */
    suspend fun readBytes(url: URI, template: String, options: ReadOptions, maxBytes: Int): BitbucketResult<ByteArray?> = withContext(dispatcher) {
        val limit = maxBytes.coerceIn(1, limits.maxTextBytes)
        var tooLarge = false
        // Bodies read this way (files at a commit) are not kept in the shared response cache, where they would push out
        // the much smaller answers the rest of the plugin reads again and again.
        when (val result = readOnDispatcher(url, template, options, ACCEPT_TEXT, store = false, bodyLimit = limit) { tooLarge = true }) {
            is BitbucketResult.Success -> BitbucketResult.success(result.value.body.takeIf { it.size <= limit })
            is BitbucketResult.Failure -> if (tooLarge) BitbucketResult.success(null) else result
        }
    }

    /**
     * Sends a write ([method] with an optional JSON [body]). Afterwards, whatever the outcome and even when
     * cancelled, drops the cached reads it may have changed.
     */
    suspend fun write(method: String, url: URI, template: String, body: JsonElement? = null): BitbucketResult<HttpReply> =
        withContext(dispatcher) {
            if (!ApiHost.isApiUrl(url)) return@withContext BitbucketResult.failure(BitbucketError.Unexpected())
            val bytes = body?.toString()?.toByteArray(Charsets.UTF_8)
            try {
                exchange(method, url, template, bytes, ACCEPT_JSON, null, limits.maxJsonBytes)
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
        conditional: CachedResponse?,
        maxBytes: Int,
        onTooLarge: () -> Unit = {},
    ): BitbucketResult<HttpReply> {
        val refused = { left: Duration ->
            log.debug { "$method $template refused while backing off" }
            BitbucketResult.failure(BitbucketError.RateLimited(left))
        }
        // This client speaks to Bitbucket Cloud only: the token of an account on another server never leaves here.
        if (server != ServerAddress.Cloud) {
            log.info("$method $template not sent: the account is not on Bitbucket Cloud")
            return BitbucketResult.failure(unsupportedServer())
        }
        state.throttle.remainingBackOff()?.let { return refused(it) }
        val secret = token() ?: return BitbucketResult.failure(BitbucketError.Unauthorized())
        if (!isUsableToken(secret)) {
            log.info("$method $template not sent: the token contains characters a token cannot have")
            return BitbucketResult.failure(BitbucketError.Unauthorized())
        }
        var tokenWasRefused = false
        val result = state.throttle.paced(refused) {
            withTimeoutOrNull(limits.deadline) {
                exchangePaced(method, url, template, body, accept, conditional, maxBytes, secret, onTooLarge) { tokenWasRefused = true }
            } ?: run {
                log.info("$method $template failed: deadline passed")
                BitbucketResult.failure(BitbucketError.Network(CoreApiBundle.message("network.timeout")))
            }
        }
        // Outside the deadline and the in-flight permit: the owner of the token may take its time (a credential
        // store, a lock) without holding up other requests or failing this one.
        if (tokenWasRefused) onTokenRefused(secret)
        return result
    }

    private suspend fun exchangePaced(
        method: String,
        url: URI,
        template: String,
        body: ByteArray?,
        accept: String,
        conditional: CachedResponse?,
        maxBytes: Int,
        secret: String,
        onTooLarge: () -> Unit,
        onRefused: () -> Unit,
    ): BitbucketResult<HttpReply> {
        var target = url
        var hops = 0
        while (true) {
            val onApiHost = ApiHost.isApiHost(target)
            val headers = mutableListOf("Accept" to accept, "User-Agent" to USER_AGENT)
            if (onApiHost) headers += "Authorization" to "Bearer $secret"
            if (body != null) headers += "Content-Type" to "application/json; charset=utf-8"
            if (onApiHost) {
                // What was read before is the API host's to know, and only its "not modified" is taken for an answer.
                conditional?.etag?.let { headers += "If-None-Match" to it }
                conditional?.lastModified?.let { headers += "If-Modified-Since" to it }
            }
            val started = nanoTime()
            val reply = try {
                transport.send(HttpCall(method, target, headers, body, maxBytes))
            } catch (e: CancellationException) {
                throw e
            } catch (e: BodyTooLargeException) {
                log.info("$method $template failed: the answer was larger than allowed")
                onTooLarge()
                return BitbucketResult.failure(BitbucketError.Unexpected())
            } catch (e: AuthenticationRefusedException) {
                if (onApiHost) {
                    log.info("$method $template failed: credentials were asked for")
                    return BitbucketResult.failure(ErrorMapping.fromException(e))
                }
                log.info("$method $template failed: another host asked for credentials")
                return BitbucketResult.failure(BitbucketError.Unexpected())
            } catch (e: IOException) {
                val error = ErrorMapping.fromException(e)
                log.info("$method $template failed: ${error.description}")
                return BitbucketResult.failure(error)
            } catch (e: Exception) {
                log.info("$method $template failed: ${e.javaClass.simpleName}")
                return BitbucketResult.failure(BitbucketError.Unexpected())
            }
            val millis = (nanoTime() - started) / 1_000_000
            log.debug { "$method $template -> ${reply.status} in ${millis}ms${if (hops > 0) " (after $hops redirects)" else ""}" }

            if (reply.status in REDIRECTS) {
                val next = redirectTarget(method, target, reply, ++hops) ?: return BitbucketResult.failure(BitbucketError.Unexpected(reply.status))
                log.debug { "$method $template redirected to ${if (ApiHost.isApiHost(next)) "the API host" else "another host, without credentials"}" }
                target = next
                continue
            }
            if (!onApiHost) {
                // Answers from other hosts say nothing about the account: only a success is used.
                return if (reply.status in 200..299) BitbucketResult.success(reply) else BitbucketResult.failure(BitbucketError.Unexpected(reply.status))
            }
            if (reply.status == 304 && conditional != null) {
                state.throttle.onAnswered()
                return BitbucketResult.success(conditional.reply)
            }
            if (reply.status == 429) {
                val error = ErrorMapping.fromReply(reply) as BitbucketError.RateLimited
                val wait = state.throttle.onRateLimited(error.retryAfter)
                log.info("$method $template rate limited; backing off for ${wait.inWholeSeconds}s")
                return BitbucketResult.failure(error.copy(retryAfter = wait))
            }
            state.throttle.onAnswered()
            if (reply.status in 200..299) return BitbucketResult.success(reply)
            if (reply.status == 401) onRefused()
            if (reply.status >= 500) log.info("$method $template -> server error ${reply.status}")
            return BitbucketResult.failure(ErrorMapping.fromReply(reply))
        }
    }

    /**
     * Called on every 401 from the API host with the token that request carried, so its owner can stop using it.
     * Answers from other hosts never get here. Runs after the request's deadline and in-flight permit are released,
     * before the result is returned. The token is passed on only; it is not logged or kept.
     */
    private suspend fun onTokenRefused(sentToken: String) {
        try {
            tokenRefused(sentToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("handling a refused token failed (${e.javaClass.simpleName})")
        }
    }

    /** Where a redirect of a read leads; null when it must not be followed (a write, too many hops, no https target). */
    private fun redirectTarget(method: String, from: URI, reply: HttpReply, hops: Int): URI? {
        if (method != GET || hops > MAX_REDIRECTS) return null
        val location = reply.header("Location")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val next = try {
            from.resolve(URI(location))
        } catch (_: URISyntaxException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        return next.takeIf { it.isAbsolute && it.scheme.equals("https", ignoreCase = true) && it.host != null }
    }

    /**
     * Drops cached reads a write to [url] may have changed: for a write under one pull request, everything cached
     * for that pull request and the repository's pull request lists; for another write in a repository, everything
     * cached for the repository; for anything else, the whole cache. Paths are compared decoded and ignoring case.
     */
    fun invalidate(url: URI) {
        val cache = state.cache ?: return
        val segments = pathOf(url.toString())?.split('/')?.filter { it.isNotEmpty() }
        if (segments == null || segments.size < 4 || segments[0] != "repositories") {
            cache.clear()
            return
        }
        val repoPrefix = "/repositories/${segments[1]}/${segments[2]}"
        val pullRequest = segments.getOrNull(4)?.takeIf { segments[3] == "pullrequests" && it.all(Char::isDigit) }
        if (pullRequest == null) {
            cache.removeIf { key -> pathOf(key)?.let { it == repoPrefix || it.startsWith("$repoPrefix/") } ?: true }
            return
        }
        val prPrefix = "$repoPrefix/pullrequests/$pullRequest"
        val list = "$repoPrefix/pullrequests"
        cache.removeIf { key -> pathOf(key)?.let { it == list || it == prPrefix || it.startsWith("$prPrefix/") } ?: true }
    }

    /** The decoded, lower-case path of a cached URL relative to the API base; null when it is not an API URL. */
    private fun pathOf(key: String): String? {
        val uri = ApiHost.parse(key)?.takeIf(ApiHost::isApiUrl) ?: return null
        return (uri.path ?: return null).removePrefix(ApiHost.BASE_PATH).lowercase().trimEnd('/')
    }

    /** Reads [url] and maps the JSON body with [map]; a body that cannot be mapped is an `Unexpected` failure. */
    suspend fun <T> readJson(url: URI, template: String, options: ReadOptions, map: (JsonElement) -> T): BitbucketResult<T> =
        when (val result = read(url, template, options)) {
            is BitbucketResult.Success -> decodeReply(result.value, map)
            is BitbucketResult.Failure -> result
        }

    /** Reads a text body (diffs, logs). */
    suspend fun readText(url: URI, template: String, options: ReadOptions, store: Boolean = true): BitbucketResult<String> =
        when (val result = read(url, template, options, accept = ACCEPT_TEXT, store = store)) {
            is BitbucketResult.Success -> withContext(dispatcher) { BitbucketResult.success(result.value.text()) }
            is BitbucketResult.Failure -> result
        }

    /** Sends a write and maps the JSON answer with [map]. */
    suspend fun <T> writeJson(method: String, url: URI, template: String, body: JsonElement?, map: (JsonElement) -> T): BitbucketResult<T> =
        when (val result = write(method, url, template, body)) {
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
     * Reads one page of a list. The first page is [first] with the requested page length clamped to [maxPageLength];
     * a later page is the cursor's URL as Bitbucket gave it, which must be an API URL. Entries that cannot be read
     * are skipped and counted in the log; a `next` link that is not an API URL fails the read as `Unexpected`.
     */
    suspend fun <T> readPage(
        page: PageRequest,
        maxPageLength: Int,
        template: String,
        options: ReadOptions,
        first: (Int?) -> URI,
        item: (JsonElement) -> T?,
    ): BitbucketResult<Page<T>> {
        val url = page.cursor?.let { cursor ->
            ApiHost.parse(cursor.value)?.takeIf(ApiHost::isApiUrl) ?: return BitbucketResult.failure(BitbucketError.Unexpected())
        } ?: first(page.pageLength?.coerceAtMost(maxPageLength))
        val reply = when (val result = read(url, template, options)) {
            is BitbucketResult.Success -> result.value
            is BitbucketResult.Failure -> return result
        }
        return decodeReply(reply) { element -> pageOf(element, template, item) }.let { decoded ->
            when (decoded) {
                is BitbucketResult.Success -> decoded.value
                is BitbucketResult.Failure -> decoded
            }
        }
    }

    private fun <T> pageOf(element: JsonElement, template: String, item: (JsonElement) -> T?): BitbucketResult<Page<T>> {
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
        val nextText = (root["next"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val next = nextText?.let { text ->
            val uri = ApiHost.parse(text)?.takeIf(ApiHost::isApiUrl)
            if (uri == null) {
                log.info("GET $template: refused a next-page link that is not an API URL")
                return BitbucketResult.failure(BitbucketError.Unexpected())
            }
            PageCursor(uri.toString())
        }
        val size = (root["size"] as? JsonPrimitive)?.intOrNull
        return BitbucketResult.success(Page(items, next, size))
    }

    /**
     * Reads every page of a list, at most [maxItems] entries. Stops after as many pages as [maxItems] needs (plus
     * one). A `next` link that repeats fails the read as `Unexpected`: what was read must not pass for the whole list.
     */
    suspend fun <T> readAll(
        maxPageLength: Int,
        template: String,
        options: ReadOptions,
        maxItems: Int = 5000,
        first: (Int?) -> URI,
        item: (JsonElement) -> T?,
    ): BitbucketResult<List<T>> {
        val all = mutableListOf<T>()
        val seen = HashSet<String>()
        val maxPages = (maxItems + maxPageLength - 1) / maxPageLength + 1
        var request = PageRequest(pageLength = maxPageLength)
        repeat(maxPages) {
            yield()
            val page = when (val result = readPage(request, maxPageLength, template, options, first, item)) {
                is BitbucketResult.Success -> result.value
                is BitbucketResult.Failure -> return result
            }
            all += page.values
            val next = page.next
            if (next == null || all.size >= maxItems) return BitbucketResult.success(all.take(maxItems))
            if (!seen.add(next.value)) {
                log.info("GET $template: the next-page link repeats")
                return BitbucketResult.failure(BitbucketError.Unexpected())
            }
            request = PageRequest(cursor = next)
        }
        log.info("GET $template: stopped after $maxPages pages")
        return BitbucketResult.success(all.take(maxItems))
    }

    /**
     * Maps the JSON body of [reply] with [map] on the client's dispatcher; a body that cannot be parsed or mapped
     * (any exception but cancellation) is an `Unexpected` failure.
     */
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
        const val ACCEPT_TEXT = "text/plain, */*"
        private const val USER_AGENT = "BitBrains-IntelliJ"
        private const val MAX_REDIRECTS = 5
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)

        /** True when [token] has only visible ASCII characters, the only ones an API token has. */
        fun isUsableToken(token: String): Boolean = token.isNotEmpty() && token.all { it in '!'..'~' }
    }
}
