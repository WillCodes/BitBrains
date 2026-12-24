package org.willcodes.bitbrains.core.jira.impl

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

/**
 * One GET request to Jira. [headers] include the `Authorization` header, so [toString] names only the host, never the
 * headers or the path.
 */
internal class JiraRequest(val uri: URI, val headers: List<Pair<String, String>>) {
    override fun toString(): String = "JiraRequest(${uri.host})"
}

/** One answer from Jira: status, headers with lower-case names, and the body. */
internal class JiraReply(val status: Int, headers: Map<String, List<String>>, val body: ByteArray) {
    val headers: Map<String, List<String>> = headers.entries.associate { (name, values) -> name.lowercase() to values }

    /** The first value of the header [name] (case-insensitive), or null. */
    fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()

    override fun toString(): String = "JiraReply($status, ${body.size} bytes)"
}

/** The site challenged the request for credentials (a 401 the JDK client does not return); the challenge is never answered. */
internal class ChallengeRefusedException : IOException("authentication refused")

/**
 * Sends single requests to Jira. Implementations never follow redirects (the client decides), throw [IOException]
 * when no answer arrives, and abort the exchange when the calling coroutine is cancelled.
 */
internal interface JiraTransport {
    suspend fun send(request: JiraRequest): JiraReply
}

/**
 * The real transport: the JDK HTTP client with the IDE's proxy settings (proxy challenges answered by the IDE's proxy
 * authenticator, server challenges never) and certificate settings; redirects are never followed, and no cookies are
 * kept. Bodies longer than [maxBodyBytes] fail the request. The client is created on first use, which reads the
 * certificate store, so requests must not start on the UI thread.
 */
internal class JdkJiraTransport(
    private val requestTimeout: Duration = Duration.ofSeconds(20),
    private val maxBodyBytes: Int = 1024 * 1024,
    private val clientBuilder: () -> HttpClient.Builder = ::platformClientBuilder,
) : JiraTransport, AutoCloseable {
    private val started = lazy {
        clientBuilder().followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build()
    }
    private val client: HttpClient by started

    /** Stops the HTTP client and its threads, if it was ever started; requests still running fail. */
    override fun close() {
        if (started.isInitialized()) started.value.shutdownNow()
    }

    override suspend fun send(request: JiraRequest): JiraReply {
        val built = try {
            val builder = HttpRequest.newBuilder(request.uri).timeout(requestTimeout).GET()
            request.headers.forEach { (name, value) -> builder.header(name, value) }
            builder.build()
        } catch (_: IllegalArgumentException) {
            // The message could name a header value, such as the token: it is not kept.
            throw IOException("request could not be built")
        }
        val response = try {
            client.sendAsync(built, BoundedBody(maxBodyBytes)).awaitAborting()
        } catch (e: IOException) {
            // The JDK client fails a challenged 401 it has no credentials for instead of returning it.
            if (generateSequence<Throwable>(e) { it.cause }.take(5).any { cause -> cause.stackTrace.any { it.className == AUTHENTICATION_FILTER } }) {
                throw ChallengeRefusedException()
            }
            throw e
        }
        return JiraReply(response.statusCode(), response.headers().map(), response.body() ?: ByteArray(0))
    }

    companion object {
        private const val AUTHENTICATION_FILTER = "jdk.internal.net.http.AuthenticationFilter"

        /** The JDK client builder with the IDE's proxy and certificate settings. */
        fun platformClientBuilder(): HttpClient.Builder {
            val proxies = JdkProxyProvider.getInstance()
            return HttpClient.newBuilder()
                .proxy(proxies.proxySelector)
                .authenticator(ProxyOnly(proxies.authenticator))
                .sslContext(CertificateManager.getInstance().sslContext)
                .connectTimeout(Duration.ofSeconds(10))
        }
    }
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
private class ProxyOnly(private val delegate: Authenticator?) : Authenticator() {
    override fun getPasswordAuthentication(): PasswordAuthentication? {
        if (requestorType != RequestorType.PROXY) return null
        return delegate?.requestPasswordAuthenticationInstance(
            requestingHost, requestingSite, requestingPort, requestingProtocol, requestingPrompt, requestingScheme, requestingURL, requestorType,
        )
    }
}

private class BodyTooLargeException : IOException("response too large")

private class BoundedBody(private val maxBytes: Int) : HttpResponse.BodyHandler<ByteArray> {
    override fun apply(info: HttpResponse.ResponseInfo): HttpResponse.BodySubscriber<ByteArray> = object : HttpResponse.BodySubscriber<ByteArray> {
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
}
