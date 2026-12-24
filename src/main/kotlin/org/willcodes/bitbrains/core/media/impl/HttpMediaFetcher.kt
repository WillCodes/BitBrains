package org.willcodes.bitbrains.core.media.impl

import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.net.JdkProxyProvider
import com.intellij.util.net.ssl.CertificateManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.willcodes.bitbrains.core.media.ImageHostPolicy
import org.willcodes.bitbrains.core.media.MediaFetch
import org.willcodes.bitbrains.core.media.MediaFetcher
import org.willcodes.bitbrains.core.media.MediaRedirect
import org.willcodes.bitbrains.core.media.MediaRefusal
import org.willcodes.bitbrains.core.media.PublicAddressRules
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Authenticator
import java.net.PasswordAuthentication
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val LOG = Logger.getInstance("bitbrains.media")

/**
 * Fetches images with the JDK HTTP client, using the IDE's proxy and certificate settings.
 *
 * - Requests carry no credentials, no cookies (the client has no cookie handler) and no header that tells who asks:
 *   only `Accept` and the headers the JDK client always sends (`Host`, its own generic `User-Agent`, `Connection`,
 *   `Content-Length`). Only proxy challenges are answered, through the IDE's proxy authenticator, never a server's.
 * - Every URL, redirect targets included, must pass [PublicAddressRules] and the caller's policy; redirects are followed by hand, at most
 *   [maxRedirects] and at most the policy's [ImageHostPolicy.maxRedirects]. A redirect to an address the rules allow but
 *   the policy does not is not followed: it is refused as [MediaRefusal.REDIRECTS_ELSEWHERE] with its target and the
 *   redirects still left ([MediaRedirect]), so a caller can ask the user before going there. A redirect to an address
 *   the rules refuse is refused as [MediaRefusal.HOST_NOT_ALLOWED].
 * - The rules check host names, not the addresses names resolve to: the JDK client has no hook for that. A public name
 *   that resolves to a private or loopback address is therefore contacted, but only with TLS on port 443 and the
 *   server's certificate checked against the name, so no request reaches a server that cannot prove it is that name.
 * - A body longer than the caller's cap is refused: at once when `Content-Length` says so, otherwise when the bytes
 *   arrive. The whole fetch, redirects and body included, must finish within [deadline]; past it, or when the caller
 *   is cancelled, the exchange is aborted and its connection closed.
 * - Only PNG, JPEG and GIF files are returned: a response whose `Content-Type` names another kind of content is
 *   refused before its body is read, and a body that does not start as one of those files is refused.
 * - Each refusal says why ([MediaRefusal]).
 *
 * [clientBuilder], [proxyAuthenticator] and [addressRules] are replaced only in tests (loopback servers); the service never sets them.
 */
internal class HttpMediaFetcher(
    private val clientBuilder: () -> HttpClient.Builder = ::platformClientBuilder,
    private val proxyAuthenticator: () -> Authenticator? = { JdkProxyProvider.getInstance().authenticator },
    private val maxRedirects: Int = 3,
    private val deadline: Duration = Duration.ofSeconds(15),
    private val addressRules: (URI) -> Boolean = PublicAddressRules::permits,
) : MediaFetcher, AutoCloseable {
    private val clientLock = Any()
    private var client: HttpClient? = null
    private var closed = false

    private fun client(): HttpClient? = synchronized(clientLock) {
        if (closed) return null
        val existing = client
        if (existing != null) return existing
        val created = clientBuilder()
            .authenticator(ProxyChallengesOnly(proxyAuthenticator()))
            .followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(deadline)
            .build()
        client = created
        created
    }

    override suspend fun fetch(uri: URI, policy: ImageHostPolicy, maxBytes: Int): MediaFetch {
        val first = permitted(uri.toString(), policy) ?: return NOT_ALLOWED
        val http = client() ?: return MediaFetch.Failed
        return withTimeoutOrNull(deadline.toMillis()) { follow(http, first, policy, maxBytes) } ?: MediaFetch.Failed
    }

    private suspend fun follow(http: HttpClient, first: URI, policy: ImageHostPolicy, maxBytes: Int): MediaFetch {
        var current = first
        val limit = minOf(maxRedirects, policy.maxRedirects).coerceAtLeast(0)
        repeat(limit + 1) { followed ->
            val request = try {
                HttpRequest.newBuilder(current).timeout(deadline).header("Accept", ACCEPT).GET().build()
            } catch (_: IllegalArgumentException) {
                return NOT_ALLOWED
            }
            val response = try {
                http.sendAsync(request, BoundedBodyHandler(maxBytes)).awaitAborting()
            } catch (e: CancellationException) {
                throw e
            } catch (_: BodyTooLargeException) {
                return MediaFetch.Refused(MediaRefusal.TOO_LARGE)
            } catch (_: NotAnImageException) {
                return NOT_AN_IMAGE
            } catch (e: IOException) {
                LOG.debug("Image request failed: ${e.javaClass.simpleName}")
                return MediaFetch.Failed
            }
            when (val status = response.statusCode()) {
                in 200..299 -> return response.body()?.takeIf(ImageFiles::isPngJpegOrGif)?.let { MediaFetch.Bytes(it) } ?: NOT_AN_IMAGE
                301, 302, 303, 307, 308 -> {
                    val location = response.headers().firstValue("Location").orElse(null) ?: return NOT_FOUND
                    if (followed == limit) return NOT_FOUND
                    val target = resolve(current, location) ?: return NOT_ALLOWED
                    current = permitted(target, policy) ?: return elsewhere(target, redirectsLeft = limit - followed - 1)
                }
                408, 429 -> return MediaFetch.Failed
                else -> return if (status in 400..499) NOT_FOUND else MediaFetch.Failed
            }
        }
        return NOT_FOUND
    }

    /**
     * The refusal of a redirect to [target], which the caller's policy does not allow: [MediaRefusal.REDIRECTS_ELSEWHERE]
     * when the address rules allow it (so the caller may go there later), otherwise [MediaRefusal.HOST_NOT_ALLOWED].
     */
    private fun elsewhere(target: String, redirectsLeft: Int): MediaFetch {
        val uri = try {
            URI(target)
        } catch (_: Exception) {
            return NOT_ALLOWED
        }
        if (uri.rawFragment != null || !addressRules(uri) || !PublicAddressRules.permits(uri)) return NOT_ALLOWED
        return MediaFetch.Refused(MediaRefusal.REDIRECTS_ELSEWHERE, MediaRedirect(target, redirectsLeft))
    }

    /** [url] when both the address rules and the caller's [policy] allow it. */
    private fun permitted(url: String, policy: ImageHostPolicy): URI? = policy.allowed(url)?.takeIf(addressRules)

    private fun resolve(base: URI, location: String): String? = try {
        base.resolve(location).toString()
    } catch (_: Exception) {
        null
    }

    /** Stops the HTTP client and its threads; later fetches fail. */
    override fun close() {
        val open = synchronized(clientLock) {
            closed = true
            client.also { client = null }
        }
        open?.shutdownNow()
    }

    companion object {
        private const val ACCEPT = "image/png, image/jpeg, image/gif"
        private val NOT_ALLOWED = MediaFetch.Refused(MediaRefusal.HOST_NOT_ALLOWED)
        private val NOT_AN_IMAGE = MediaFetch.Refused(MediaRefusal.NOT_AN_IMAGE)
        private val NOT_FOUND = MediaFetch.Refused(MediaRefusal.NOT_FOUND)

        /** The JDK client builder with the IDE's proxy selector and certificate settings. */
        fun platformClientBuilder(): HttpClient.Builder = HttpClient.newBuilder()
            .proxy(JdkProxyProvider.getInstance().proxySelector)
            .sslContext(CertificateManager.getInstance().sslContext)
    }
}

/** The response body was longer than allowed; the download was stopped. */
private class BodyTooLargeException : IOException("image too large")

/** The response declared content that is not a PNG, JPEG or GIF image; the body was not read. */
private class NotAnImageException : IOException("not an image")

/** The image file kinds fetched, told apart by the bytes a file starts with and by the declared content type. */
private object ImageFiles {
    private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val GIF87 = "GIF87a".toByteArray(Charsets.US_ASCII)
    private val GIF89 = "GIF89a".toByteArray(Charsets.US_ASCII)

    /** Content types a PNG, JPEG or GIF file may be served with; generic binary types included, as file stores use them. */
    private val CONTENT_TYPES = setOf("image/png", "image/jpeg", "image/jpg", "image/pjpeg", "image/gif", "application/octet-stream", "binary/octet-stream")

    fun isPngJpegOrGif(bytes: ByteArray): Boolean = listOf(PNG, JPEG, GIF87, GIF89).any { bytes.startsWith(it) }

    /** False when [contentType] names content that cannot be a PNG, JPEG or GIF file; true when it is absent. */
    fun mayBeImage(contentType: String?): Boolean {
        if (contentType == null) return true
        return contentType.substringBefore(';').trim().lowercase() in CONTENT_TYPES
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
}

/** Waits for the future; on cancellation aborts the exchange (`cancel(true)` closes the connection). */
private suspend fun <T> CompletableFuture<T>.awaitAborting(): T = suspendCancellableCoroutine { continuation ->
    whenComplete { value, failure ->
        if (failure == null) continuation.resume(value)
        else continuation.resumeWithException((failure as? CompletionException)?.cause ?: failure)
    }
    continuation.invokeOnCancellation { cancel(true) }
}

/** Passes proxy challenges to the IDE's authenticator and declines every server challenge. */
private class ProxyChallengesOnly(private val delegate: Authenticator?) : Authenticator() {
    override fun getPasswordAuthentication(): PasswordAuthentication? {
        if (requestorType != RequestorType.PROXY) return null
        return delegate?.requestPasswordAuthenticationInstance(
            requestingHost, requestingSite, requestingPort, requestingProtocol, requestingPrompt, requestingScheme, requestingURL, requestorType,
        )
    }
}

/**
 * Bodies of successful responses up to [maxBytes]; refused at once when `Content-Length` is larger or `Content-Type`
 * names something other than an image file. Other responses need no body: it is not read.
 */
private class BoundedBodyHandler(private val maxBytes: Int) : HttpResponse.BodyHandler<ByteArray?> {
    override fun apply(info: HttpResponse.ResponseInfo): HttpResponse.BodySubscriber<ByteArray?> {
        if (info.statusCode() !in 200..299) return SkippedBody(null)
        if (!ImageFiles.mayBeImage(info.headers().firstValue("Content-Type").orElse(null))) return SkippedBody(NotAnImageException())
        val declared = info.headers().firstValueAsLong("Content-Length")
        if (declared.isPresent && declared.asLong > maxBytes) return SkippedBody(BodyTooLargeException())
        return BoundedBodySubscriber(maxBytes)
    }
}

/** Reads nothing: completes at once, with null or with [failure]. */
private class SkippedBody(private val failure: Throwable?) : HttpResponse.BodySubscriber<ByteArray?> {
    private val result = CompletableFuture<ByteArray?>()

    override fun getBody(): CompletionStage<ByteArray?> = result

    override fun onSubscribe(subscription: Flow.Subscription) {
        subscription.cancel()
        if (failure == null) result.complete(null) else result.completeExceptionally(failure)
    }

    override fun onNext(item: List<ByteBuffer>) {}

    override fun onError(throwable: Throwable) {
        result.completeExceptionally(throwable)
    }

    override fun onComplete() {
        result.complete(null)
    }
}

/** Collects a body up to a limit; past it the download is cancelled and the body refused. */
private class BoundedBodySubscriber(private val maxBytes: Int) : HttpResponse.BodySubscriber<ByteArray?> {
    private val result = CompletableFuture<ByteArray?>()
    private val buffer = ByteArrayOutputStream()
    private var subscription: Flow.Subscription? = null

    override fun getBody(): CompletionStage<ByteArray?> = result

    override fun onSubscribe(subscription: Flow.Subscription) {
        this.subscription = subscription
        subscription.request(Long.MAX_VALUE)
    }

    override fun onNext(item: List<ByteBuffer>) {
        if (result.isDone) return
        for (chunk in item) {
            if (buffer.size().toLong() + chunk.remaining() > maxBytes) {
                subscription?.cancel()
                result.completeExceptionally(BodyTooLargeException())
                return
            }
            val bytes = ByteArray(chunk.remaining())
            chunk.get(bytes)
            buffer.write(bytes)
        }
    }

    override fun onError(throwable: Throwable) {
        result.completeExceptionally(throwable)
    }

    override fun onComplete() {
        result.complete(buffer.toByteArray())
    }
}
