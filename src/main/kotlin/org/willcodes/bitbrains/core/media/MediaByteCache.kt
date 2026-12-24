package org.willcodes.bitbrains.core.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI

/** Why an image was refused. */
internal enum class MediaRefusal {
    /** The address, or an address it redirected to, is one the caller's policy or the [PublicAddressRules] refuse. */
    HOST_NOT_ALLOWED,

    /** Longer than the caller's byte cap. */
    TOO_LARGE,

    /** Not a PNG, JPEG or GIF file. */
    NOT_AN_IMAGE,

    /** The host has no image there: an error status, a redirect without a target, or too many redirects. */
    NOT_FOUND,

    /** The host redirects to an address the caller's policy does not allow but that may be fetched; see [MediaRedirect]. */
    REDIRECTS_ELSEWHERE,
}

/** A redirect that was not followed: to [target], with [redirectsLeft] more redirects allowed after it. */
internal data class MediaRedirect(val target: String, val redirectsLeft: Int)

/** What fetching an image gave. */
internal sealed interface MediaFetch {
    /** The image file's bytes, not yet decoded. */
    class Bytes(val bytes: ByteArray) : MediaFetch

    /**
     * Not an image the caller may use, for [reason]. Trying again will not help. For
     * [MediaRefusal.REDIRECTS_ELSEWHERE], [redirect] says where the host sent the request.
     */
    data class Refused(val reason: MediaRefusal, val redirect: MediaRedirect? = null) : MediaFetch

    /** No answer: the network, a timeout or a server error. Trying again later may help. */
    data object Failed : MediaFetch
}

/** Fetches the bytes of an image URL, without credentials; never sends a token. */
internal fun interface MediaFetcher {
    /** Fetches [uri], and any redirect target [policy] allows, refusing bodies longer than [maxBytes]. */
    suspend fun fetch(uri: URI, policy: ImageHostPolicy, maxBytes: Int): MediaFetch
}

/**
 * Image bytes by policy, URL and byte cap, fetched off the calling thread and kept for the most recently used images.
 * Each policy (by [ImageHostPolicy.name]) has its own part of the cache, of at most [capacity] images and
 * [maxTotalBytes] in all, so large images of one caller never evict another caller's.
 *
 * - A URL that the caller's policy or the [PublicAddressRules] refuse is never fetched, nor looked up.
 * - A refusal keeps its reason ([MediaRefusal]), so callers can say why an image is not shown.
 * - A result is only ever answered under the policy it was fetched under, so a policy never gets bytes that reached
 *   the cache through another policy's redirects, nor another policy's refusal.
 * - An image the host refused stays refused while it is cached; one that failed (network, timeout, server error) is
 *   asked for again once [retryFailedAfterMillis] have passed, so images appear after the IDE comes online, or at
 *   once when the caller asks to retry it (a user's explicit request).
 * - Concurrent requests for one image under one policy share a single fetch.
 */
internal class MediaByteCache(
    private val fetcher: MediaFetcher,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    private val retryFailedAfterMillis: Long = RETRY_FAILED_AFTER_MILLIS,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private sealed interface Entry {
        class Loaded(val bytes: ByteArray) : Entry
        class Refused(val result: MediaFetch.Refused) : Entry
        class Failed(val atMillis: Long) : Entry
    }

    /** One policy's part of the cache. */
    private class Part {
        val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
        var totalBytes = 0L
    }

    private val lock = Any()
    private val parts = HashMap<String, Part>()
    private val inFlight = HashMap<Pair<String, String>, CompletableDeferred<MediaFetch>>()

    /** How many images are cached under [policy], refused and failed ones included. */
    fun size(policy: ImageHostPolicy): Int = synchronized(lock) { parts[policy.name]?.entries?.size ?: 0 }

    /** The bytes of all images cached under [policy] together. */
    fun cachedBytes(policy: ImageHostPolicy): Long = synchronized(lock) { parts[policy.name]?.totalBytes ?: 0L }

    /** The bytes of the image at [url], cached or fetched; null when the URL is refused or the image cannot be had. */
    suspend fun load(url: String?, policy: ImageHostPolicy, maxBytes: Int): ByteArray? = (fetch(url, policy, maxBytes) as? MediaFetch.Bytes)?.bytes

    /**
     * The image at [url], cached or fetched: its bytes, a refusal with its reason (a URL [policy] or the address rules
     * refuse is refused as [MediaRefusal.HOST_NOT_ALLOWED] without a request), or [MediaFetch.Failed]. With
     * [retryFailed], a remembered failure is not answered: the image is fetched again.
     */
    suspend fun fetch(url: String?, policy: ImageHostPolicy, maxBytes: Int, retryFailed: Boolean = false): MediaFetch {
        if (url == null) return MediaFetch.Refused(MediaRefusal.HOST_NOT_ALLOWED)
        val uri = policy.allowed(url)?.takeIf(PublicAddressRules::permits) ?: return MediaFetch.Refused(MediaRefusal.HOST_NOT_ALLOWED)
        val cap = maxBytes.coerceIn(1, PublicImages.MAX_BYTES_LIMIT)
        // The cap and the redirect limit are part of the key: an image refused as too large, or after too many
        // redirects, for one caller may suit another.
        val key = "$cap ${policy.maxRedirects} $uri"
        val flight = policy.name to key
        var owner = false
        val pending: Deferred<MediaFetch> = synchronized(lock) {
            when (val cached = parts[policy.name]?.entries?.get(key)) {
                is Entry.Loaded -> return MediaFetch.Bytes(cached.bytes)
                is Entry.Refused -> return cached.result
                is Entry.Failed -> if (!retryFailed && nowMillis() - cached.atMillis < retryFailedAfterMillis) return MediaFetch.Failed
                null -> {}
            }
            inFlight[flight] ?: CompletableDeferred<MediaFetch>().also {
                inFlight[flight] = it
                owner = true
            }
        }
        if (!owner) return pending.await()
        var outcome: MediaFetch = MediaFetch.Failed
        try {
            val result = try {
                withContext(dispatcher) { fetcher.fetch(uri, policy, cap) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                MediaFetch.Failed
            }
            synchronized(lock) {
                val entry = when (result) {
                    is MediaFetch.Bytes -> Entry.Loaded(result.bytes)
                    is MediaFetch.Refused -> Entry.Refused(result)
                    MediaFetch.Failed -> Entry.Failed(nowMillis())
                }
                put(parts.getOrPut(policy.name) { Part() }, key, entry)
            }
            outcome = result
            return result
        } finally {
            // Waiters get the result; after a cancellation they get a failure and the next request fetches again.
            synchronized(lock) { inFlight.remove(flight) }?.complete(outcome)
        }
    }

    /** Stores [entry] in [part] and drops its least recently used entries beyond the limits. Call under the lock. */
    private fun put(part: Part, key: String, entry: Entry) {
        part.entries.put(key, entry)?.let { part.totalBytes -= it.weight() }
        part.totalBytes += entry.weight()
        val eldest = part.entries.entries.iterator()
        while ((part.entries.size > capacity || part.totalBytes > maxTotalBytes) && eldest.hasNext()) {
            part.totalBytes -= eldest.next().value.weight()
            eldest.remove()
        }
    }

    private fun Entry.weight(): Long = if (this is Entry.Loaded) bytes.size.toLong() else 0L

    companion object {
        /** Images kept in memory per policy. */
        const val DEFAULT_CAPACITY: Int = 300

        /** Bytes of image files kept in memory per policy, in all. */
        const val DEFAULT_MAX_TOTAL_BYTES: Long = 16L * 1024 * 1024

        /** How long a failed image is not asked for again. */
        const val RETRY_FAILED_AFTER_MILLIS: Long = 10 * 60 * 1000L
    }
}