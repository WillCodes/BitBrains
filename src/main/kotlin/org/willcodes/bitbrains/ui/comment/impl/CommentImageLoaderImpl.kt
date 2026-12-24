package org.willcodes.bitbrains.ui.comment.impl

import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.willcodes.bitbrains.core.media.ApprovedImageHosts
import org.willcodes.bitbrains.core.media.ImageHostPolicy
import org.willcodes.bitbrains.core.media.MediaFetch
import org.willcodes.bitbrains.core.media.MediaRefusal
import org.willcodes.bitbrains.ui.comment.CommentImageLoader
import org.willcodes.bitbrains.ui.comment.ImageApproval
import org.willcodes.bitbrains.ui.comment.ImageRoute
import org.willcodes.bitbrains.ui.comment.ImageLoadResult
import org.willcodes.bitbrains.ui.comment.ImagePolicy
import org.willcodes.bitbrains.ui.comment.ImageRefusal
import org.willcodes.bitbrains.ui.comment.ImageTransport
import org.willcodes.bitbrains.ui.comment.SafeLinks
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.IOException
import java.time.Duration
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlin.coroutines.cancellation.CancellationException

private val LOG = Logger.getInstance("bitbrains.ui.comment")

/**
 * Loads comment images through [transport] under [policy], decoding in memory on [dispatcher]. Only PNG, JPEG and GIF
 * are decoded. The size is read from the image header first, so an image over the pixel limits is refused without
 * being decoded; a decoded image is kept as 4-byte ARGB pixels whatever its file stored.
 *
 * Keeps the most recent results of fetching so an image is not requested again on every view: at most [cacheSize]
 * entries, and loaded images totalling at most [cacheBytes] bytes. A failure to read is kept only for [retryAfter]
 * (measured by [nanoTime]), after which the image is tried again. Concurrent loads of one address share one fetch.
 * A refusal made before any request (not https, a host that may not be contacted) is not kept, so an image refused
 * until the user approves it loads once approved. A loaded image is kept under its own address, whichever way it
 * was approved; other results are kept per address and approval. An explicit retry skips a remembered failure.
 */
internal class CommentImageLoaderImpl(
    private val transport: ImageTransport,
    private val policy: ImagePolicy = ImagePolicy(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val cacheSize: Int = 64,
    private val cacheBytes: Long = 64L * 1024 * 1024,
    private val retryAfter: Duration = Duration.ofMinutes(1),
    private val nanoTime: () -> Long = System::nanoTime,
) : CommentImageLoader {
    private class Entry(val result: ImageLoadResult, val storedAt: Long)

    // Access order, so the least recently used entries are dropped first. Guarded by itself, as is everything below.
    private val cache = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private val inFlight = HashMap<String, CompletableDeferred<ImageLoadResult>>()
    private var cachedBytes = 0L

    override fun cached(url: String): BufferedImage? =
        synchronized(cache) { (cache[url]?.result as? ImageLoadResult.Loaded)?.image }

    override suspend fun load(url: String, approval: ImageApproval, retry: Boolean): ImageLoadResult {
        if (SafeLinks.httpsUrl(url) != url) return ImageLoadResult.Refused(ImageRefusal.NOT_HTTPS)
        val (address, hosts) = fetchFor(url, approval) ?: return ImageLoadResult.Refused(ImageRefusal.HOST_NOT_ALLOWED)
        // A loaded image is kept under its own address, however it was approved; other results under the way it was
        // fetched, since a click and the setting may end differently (a redirect to another host, for one).
        val resultKey = "$url\n${approvalKey(approval)}"
        while (true) {
            val shared: CompletableDeferred<ImageLoadResult>
            val owner: Boolean
            synchronized(cache) {
                (cache[url]?.result as? ImageLoadResult.Loaded)?.let { return it }
                current(resultKey, retry)?.let { return it }
                val running = inFlight[resultKey]
                owner = running == null
                shared = running ?: CompletableDeferred<ImageLoadResult>().also { inFlight[resultKey] = it }
            }
            if (!owner) {
                try {
                    return shared.await()
                } catch (_: Throwable) {
                    // The load this caller waited for ended without a result, usually cancelled with its own caller:
                    // start another unless this caller is cancelled too.
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            try {
                val result = withContext(dispatcher) { fetchAndDecode(address, hosts, retry) }
                synchronized(cache) {
                    store(if (result is ImageLoadResult.Loaded) url else resultKey, result)
                    inFlight.remove(resultKey)
                }
                shared.complete(result)
                return result
            } catch (e: Throwable) {
                synchronized(cache) { inFlight.remove(resultKey) }
                shared.completeExceptionally(e)
                throw e
            }
        }
    }

    private fun approvalKey(approval: ImageApproval): String = when (approval) {
        ImageApproval.None -> "none"
        ImageApproval.AnyHost -> "any"
        is ImageApproval.Clicked -> approval.via?.let { "via ${it.redirectsLeft} ${it.target}" } ?: "clicked"
    }

    /**
     * The cached result under [key] while it is valid; a failure to read is not answered once [retryAfter] has passed
     * or when [retry] is set. Must hold the cache lock.
     */
    private fun current(key: String, retry: Boolean): ImageLoadResult? {
        val entry = cache[key] ?: return null
        val expired = entry.result == UNAVAILABLE && (retry || nanoTime() - entry.storedAt >= retryAfter.toNanos())
        if (!expired) return entry.result
        cache.remove(key)
        return null
    }

    /** Must hold the cache lock. */
    private fun store(url: String, result: ImageLoadResult) {
        cache.put(url, Entry(result, nanoTime()))?.let { cachedBytes -= bytesOf(it.result) }
        cachedBytes += bytesOf(result)
        val entries = cache.entries.iterator()
        while (entries.hasNext() && cache.size > 1 && (cache.size > cacheSize || cachedBytes > cacheBytes)) {
            cachedBytes -= bytesOf(entries.next().value.result)
            entries.remove()
        }
    }

    private fun bytesOf(result: ImageLoadResult): Long =
        if (result is ImageLoadResult.Loaded) result.image.width.toLong() * result.image.height * BYTES_PER_PIXEL else 0L

    /**
     * The address fetched for the `https` image [url] and the host policy it is fetched under, or null when it may not
     * be fetched: Bitbucket's own hosts under [ImagePolicy.hosts]; another host only when approved, under the policy
     * for its own host (or for an approved redirect's target, which is then fetched instead), or [ImagePolicy.anyHost].
     */
    private fun fetchFor(url: String, approval: ImageApproval): Pair<String, ImageHostPolicy>? {
        if (policy.hosts.allowed(url) != null) return url to policy.hosts
        if (ImagePolicy.isBitbucketImage(url)) return null
        return when (approval) {
            ImageApproval.None -> null
            ImageApproval.AnyHost -> policy.anyHost.takeIf { it.allowed(url) != null }?.let { url to it }
            is ImageApproval.Clicked -> {
                val route = approval.via
                val address = route?.target ?: url
                if (SafeLinks.httpsUrl(address) != address) return null
                val hosts = policy.otherHosts(address, route?.redirectsLeft ?: ApprovedImageHosts.MAX_REDIRECTS) ?: return null
                hosts.takeIf { it.allowed(address) != null }?.let { address to it }
            }
        }
    }

    private suspend fun fetchAndDecode(url: String, hosts: ImageHostPolicy, retry: Boolean): ImageLoadResult {
        val request = policy.request(url, hosts, retry)
        val fetched = try {
            withTimeoutOrNull(request.timeout.toMillis()) { transport.fetch(request) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.debug("Image transport failed: ${e.javaClass.name}")
            null
        }
        return when (fetched) {
            null, MediaFetch.Failed -> UNAVAILABLE
            is MediaFetch.Refused -> ImageLoadResult.Refused(refusalOf(fetched.reason), fetched.redirect?.let { ImageRoute(it.target, it.redirectsLeft) })
            is MediaFetch.Bytes ->
                if (fetched.bytes.size > policy.maxBytes) ImageLoadResult.Refused(ImageRefusal.TOO_MANY_BYTES) else decode(fetched.bytes)
        }
    }

    private fun refusalOf(reason: MediaRefusal): ImageRefusal = when (reason) {
        MediaRefusal.HOST_NOT_ALLOWED -> ImageRefusal.HOST_NOT_ALLOWED
        MediaRefusal.TOO_LARGE -> ImageRefusal.TOO_MANY_BYTES
        MediaRefusal.NOT_AN_IMAGE -> ImageRefusal.NOT_AN_IMAGE
        MediaRefusal.NOT_FOUND -> ImageRefusal.NOT_FOUND
        MediaRefusal.REDIRECTS_ELSEWHERE -> ImageRefusal.REDIRECTS_ELSEWHERE
    }

    private fun decode(bytes: ByteArray): ImageLoadResult {
        try {
            MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { stream ->
                val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull { it.formatName.lowercase() in DECODED_FORMATS }
                    ?: return ImageLoadResult.Refused(ImageRefusal.NOT_AN_IMAGE)
                try {
                    reader.setInput(stream, true, true)
                    val width = reader.getWidth(0)
                    val height = reader.getHeight(0)
                    if (width <= 0 || height <= 0) return ImageLoadResult.Refused(ImageRefusal.NOT_AN_IMAGE)
                    if (width > policy.maxSide || height > policy.maxSide || width.toLong() * height > policy.maxPixels) {
                        return ImageLoadResult.Refused(ImageRefusal.TOO_MANY_PIXELS)
                    }
                    val image = reader.read(0) ?: return ImageLoadResult.Refused(ImageRefusal.NOT_AN_IMAGE)
                    return ImageLoadResult.Loaded(toArgb(image))
                } finally {
                    reader.dispose()
                }
            }
        } catch (e: IOException) {
            return ImageLoadResult.Refused(ImageRefusal.NOT_AN_IMAGE)
        } catch (e: RuntimeException) {
            // Decoders throw unchecked exceptions on malformed input.
            LOG.debug("Image could not be decoded: ${e.javaClass.name}")
            return ImageLoadResult.Refused(ImageRefusal.NOT_AN_IMAGE)
        }
    }

    /** [image] with 4-byte pixels, so the memory it takes is known whatever the file stored (16-bit channels, ...). */
    private fun toArgb(image: BufferedImage): BufferedImage {
        if (image.type == BufferedImage.TYPE_INT_ARGB) return image
        val converted = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB)
        val graphics = converted.createGraphics()
        try {
            graphics.drawImage(image, 0, 0, null)
        } finally {
            graphics.dispose()
        }
        return converted
    }

    private companion object {
        val UNAVAILABLE = ImageLoadResult.Refused(ImageRefusal.UNAVAILABLE)
        val DECODED_FORMATS = setOf("png", "jpeg", "jpg", "gif")
        const val BYTES_PER_PIXEL = 4L
    }
}
