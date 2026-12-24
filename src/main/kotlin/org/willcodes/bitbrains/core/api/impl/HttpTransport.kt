package org.willcodes.bitbrains.core.api.impl

import com.intellij.util.net.JdkProxyProvider
import com.intellij.util.net.ssl.CertificateManager
import kotlinx.coroutines.suspendCancellableCoroutine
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
import kotlin.time.toJavaDuration

/**
 * One HTTP request as the transport sends it. Headers may include the `Authorization` header, so [toString]
 * names only the method and the host, never the headers, the path or the body. A response body longer than
 * [maxBodyBytes] fails the request with [BodyTooLargeException]. [timeout] replaces the transport's own time for an answer.
 */
internal class HttpCall(
    val method: String,
    val uri: URI,
    val headers: List<Pair<String, String>>,
    val body: ByteArray? = null,
    val maxBodyBytes: Int = DEFAULT_MAX_BODY,
    val timeout: kotlin.time.Duration? = null,
) {
    /** The value of the header [name] (case-insensitive), or null. */
    fun header(name: String): String? = headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    override fun toString(): String = "HttpCall($method ${uri.host})"

    companion object {
        const val DEFAULT_MAX_BODY: Int = 8 * 1024 * 1024
    }
}

/** One HTTP response: status, headers with lower-case names, and the body bytes. */
internal class HttpReply(val status: Int, headers: Map<String, List<String>>, val body: ByteArray) {
    val headers: Map<String, List<String>> = headers.entries.associate { (name, values) -> name.lowercase() to values }

    /** The first value of the header [name] (case-insensitive), or null. */
    fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()

    /** The body decoded as UTF-8. */
    fun text(): String = body.toString(Charsets.UTF_8)

    override fun toString(): String = "HttpReply($status, ${body.size} bytes)"
}

/**
 * A host asked for credentials the transport does not give: a server challenge on a request without an
 * `Authorization` header (server challenges are never answered), or a proxy challenge the IDE has no credentials for.
 */
internal class AuthenticationRefusedException : IOException("authentication refused")

/** The response body was longer than the request allowed; the download was stopped. */
internal class BodyTooLargeException : IOException("response body too large")

/**
 * The request could not be built (for example a header value the HTTP client refuses). The message is fixed and
 * the original exception is not kept, because its message can contain a header value such as the token.
 */
internal class UnsendableRequestException : RuntimeException("request could not be built")

/**
 * Sends single HTTP requests. Implementations never follow redirects (the REST client decides whether and how to
 * follow each one), throw [IOException] for every failure to get a response, and abort the exchange when the
 * calling coroutine is cancelled.
 */
internal interface HttpTransport {
    /** Sends [call] and returns the response, whatever its status. Throws [IOException] when no response arrives. */
    suspend fun send(call: HttpCall): HttpReply
}

/**
 * The real transport: the JDK HTTP client configured with the IDE's proxy settings (proxy selector, and the proxy
 * authenticator answering proxy challenges only) and the IDE's certificate settings (the platform SSL context,
 * which trusts the certificates accepted in the IDE as well as the system ones). Redirects are never followed.
 *
 * The client is created on first use, which loads the certificate store, so callers must not send from the UI
 * thread; the REST client always sends from a background dispatcher. [clientBuilder] can be replaced in tests.
 */
internal class JdkHttpTransport(
    private val requestTimeout: Duration = Duration.ofSeconds(60),
    private val clientBuilder: () -> HttpClient.Builder = ::platformClientBuilder,
) : HttpTransport, AutoCloseable {
    private val started = lazy {
        clientBuilder().followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build()
    }
    private val client: HttpClient by started

    /** Stops the HTTP client and its threads, if it was ever started; requests still running fail. */
    override fun close() {
        if (started.isInitialized()) started.value.shutdownNow()
    }

    override suspend fun send(call: HttpCall): HttpReply {
        val request = try {
            val builder = HttpRequest.newBuilder(call.uri).timeout(call.timeout?.toJavaDuration() ?: requestTimeout)
            call.headers.forEach { (name, value) -> builder.header(name, value) }
            val publisher = call.body?.let { HttpRequest.BodyPublishers.ofByteArray(it) } ?: HttpRequest.BodyPublishers.noBody()
            builder.method(call.method, publisher).build()
        } catch (_: IllegalArgumentException) {
            throw UnsendableRequestException()
        } catch (_: IllegalStateException) {
            throw UnsendableRequestException()
        }
        val future = try {
            client.sendAsync(request, BoundedBodyHandler(call.maxBodyBytes))
        } catch (_: IllegalArgumentException) {
            throw UnsendableRequestException()
        }
        val response = try {
            future.awaitAborting()
        } catch (e: IOException) {
            // The HTTP client fails a challenged 401 or 407 it has no credentials for instead of returning it.
            if (generateSequence<Throwable>(e) { it.cause }.take(5).any { cause -> cause.stackTrace.any { it.className == AUTHENTICATION_FILTER } }) {
                throw AuthenticationRefusedException()
            }
            throw e
        }
        return HttpReply(response.statusCode(), response.headers().map(), response.body() ?: ByteArray(0))
    }

    companion object {
        private const val AUTHENTICATION_FILTER = "jdk.internal.net.http.AuthenticationFilter"

        /** The JDK client builder with the IDE's proxy and certificate settings. */
        fun platformClientBuilder(): HttpClient.Builder {
            val proxies = JdkProxyProvider.getInstance()
            return HttpClient.newBuilder()
                .proxy(proxies.proxySelector)
                .authenticator(ProxyOnlyAuthenticator(proxies.authenticator))
                .sslContext(CertificateManager.getInstance().sslContext)
                .connectTimeout(Duration.ofSeconds(20))
        }
    }
}

/**
 * Waits for the future without blocking; on cancellation calls `cancel(true)`, which makes the JDK client abort
 * the exchange (closing the connection), unlike `cancel(false)`. Failures are unwrapped from [CompletionException].
 */
internal suspend fun <T> CompletableFuture<T>.awaitAborting(): T = suspendCancellableCoroutine { continuation ->
    whenComplete { value, failure ->
        if (failure == null) {
            continuation.resume(value)
        } else {
            continuation.resumeWithException((failure as? CompletionException)?.cause ?: failure)
        }
    }
    continuation.invokeOnCancellation { cancel(true) }
}

/** Passes proxy challenges to the IDE's authenticator and declines every server challenge. */
internal class ProxyOnlyAuthenticator(private val delegate: Authenticator?) : Authenticator() {
    override fun getPasswordAuthentication(): PasswordAuthentication? {
        if (requestorType != RequestorType.PROXY) return null
        return delegate?.requestPasswordAuthenticationInstance(
            requestingHost, requestingSite, requestingPort, requestingProtocol, requestingPrompt, requestingScheme, requestingURL, requestorType,
        )
    }
}

/** Collects a response body up to a limit; past it the download is cancelled and the request fails. */
private class BoundedBodyHandler(private val maxBytes: Int) : HttpResponse.BodyHandler<ByteArray> {
    override fun apply(info: HttpResponse.ResponseInfo): HttpResponse.BodySubscriber<ByteArray> = BoundedBodySubscriber(maxBytes)
}

private class BoundedBodySubscriber(private val maxBytes: Int) : HttpResponse.BodySubscriber<ByteArray> {
    private val result = CompletableFuture<ByteArray>()
    private val buffer = ByteArrayOutputStream()
    private var subscription: Flow.Subscription? = null

    override fun getBody(): CompletionStage<ByteArray> = result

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
