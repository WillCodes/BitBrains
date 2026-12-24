package org.willcodes.bitbrains.core.api.impl

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.willcodes.bitbrains.core.api.CoreApiBundle
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.LOCAL_REFUSAL_FIELD_PREFIX
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpTimeoutException
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.net.ssl.SSLException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Turns Bitbucket's answers and transport failures into [BitbucketError]s.
 *
 * Bitbucket's error bodies are not uniform: `{type:"error", error:{message, detail?, fields?, code?}}`, the same
 * without `type` (Pipelines), `{code, message}`, plain text such as `Not Found`, or an empty or HTML body. Only
 * the short message is kept as [BitbucketError.serverMessage]; long or multi-line text is dropped, since a body
 * could echo submitted text.
 */
internal object ErrorMapping {
    private const val MAX_MESSAGE = 300
    private const val UNAUTHENTICATED_CREDENTIAL = "unauthenticated_identity"

    /** The error for a non-success [reply]; never called with a 2xx status. */
    fun fromReply(reply: HttpReply, now: Instant = Instant.now()): BitbucketError {
        val body = ErrorBody.parse(reply)
        return when (val status = reply.status) {
            400, 422 -> BitbucketError.Rejected(body.message, body.fields)
            401 -> BitbucketError.Unauthorized(body.message)
            403 -> BitbucketError.Forbidden(body.message, body.requiredScopes)
            404, 410 -> BitbucketError.NotFound(body.message, possiblyUnauthenticated = possiblyUnauthenticated(reply, body))
            409 -> BitbucketError.Conflict(body.message)
            429 -> BitbucketError.RateLimited(retryAfter(reply.header("Retry-After"), now), body.message)
            in 500..599 -> BitbucketError.Server(status, body.message)
            else -> BitbucketError.Unexpected(status, body.message)
        }
    }

    /**
     * Bitbucket answers 404 for a private repository when the request is not authenticated; it says so in the
     * `x-credential-type` header, and asks the user to "make sure you are authenticated" in the message.
     */
    private fun possiblyUnauthenticated(reply: HttpReply, body: ErrorBody): Boolean {
        val credential = reply.header("x-credential-type")
        if (credential != null) return credential.equals(UNAUTHENTICATED_CREDENTIAL, ignoreCase = true)
        return body.message?.contains("make sure you are authenticated", ignoreCase = true) == true
    }

    /** Parses `Retry-After` as seconds or as an HTTP date; null when absent or unreadable. */
    fun retryAfter(header: String?, now: Instant): Duration? {
        val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        value.toLongOrNull()?.let { return if (it >= 0) it.seconds else null }
        return try {
            val at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
            java.time.Duration.between(now, at).seconds.coerceAtLeast(0).seconds
        } catch (_: DateTimeParseException) {
            null
        }
    }

    /** The error for a request that got no response; the description names the kind of failure only. */
    fun fromException(e: IOException): BitbucketError.Network = BitbucketError.Network(
        when (e) {
            is HttpConnectTimeoutException -> CoreApiBundle.message("network.connect.timeout")
            is HttpTimeoutException -> CoreApiBundle.message("network.timeout")
            is InterruptedIOException -> CoreApiBundle.message("network.timeout")
            is UnknownHostException -> CoreApiBundle.message("network.unknown.host")
            is ConnectException -> CoreApiBundle.message("network.refused")
            is NoRouteToHostException -> CoreApiBundle.message("network.no.route")
            is SSLException -> CoreApiBundle.message("network.tls")
            else -> CoreApiBundle.message("network.failed")
        },
    )

    /** Whether [e] says that no connection was made (refused, unknown host, no answer to connecting), so nothing was sent. */
    fun neverConnected(e: IOException): Boolean = e is ConnectException || e is UnknownHostException || e is HttpConnectTimeoutException

    /** Keeps [text] when it is a short single line; drops it otherwise. */
    fun shortMessage(text: String?): String? {
        val trimmed = text?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.length > MAX_MESSAGE) return null
        if (trimmed.any { it == '\n' || it == '\r' || (it.isISOControl() && it != '\t') }) return null
        return trimmed
    }
}

/** What could be read from an error body. */
internal class ErrorBody(val message: String?, val fields: Map<String, String>, val requiredScopes: List<String>) {
    companion object {
        private val EMPTY = ErrorBody(null, emptyMap(), emptyList())

        fun parse(reply: HttpReply): ErrorBody {
            if (reply.body.isEmpty()) return EMPTY
            val text = reply.text()
            val trimmed = text.trimStart()
            if (!trimmed.startsWith("{")) {
                val isHtml = reply.header("Content-Type")?.contains("html", ignoreCase = true) == true || trimmed.startsWith("<")
                return if (isHtml) EMPTY else ErrorBody(ErrorMapping.shortMessage(text), emptyMap(), emptyList())
            }
            val root = try {
                BitbucketJson.json.parseToJsonElement(text) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return EMPTY
            return fromJson(root)
        }

        /** Reads an error object: `{error:{message, detail?, fields?}}`, or `{code, message}`. */
        fun fromJson(root: JsonObject): ErrorBody {
            val error = root["error"] as? JsonObject
            val message = (error?.get("message") ?: root["message"]).asText()
            val detail = error?.get("detail")
            val fields = (error?.get("fields") as? JsonObject)?.mapNotNull { (name, value) ->
                val text = when (value) {
                    is JsonArray -> value.mapNotNull { it.asText() }.joinToString("; ")
                    else -> value.asText()
                }
                // Names reserved for the plugin's own refusals are never taken from Bitbucket.
                ErrorMapping.shortMessage(text)?.takeUnless { name.startsWith(LOCAL_REFUSAL_FIELD_PREFIX) }?.let { name to it }
            }?.toMap().orEmpty()
            val required = ((detail as? JsonObject)?.get("required") as? JsonArray)?.mapNotNull { it.asText() }.orEmpty()
            return ErrorBody(ErrorMapping.shortMessage(message), fields, required)
        }

        private fun JsonElement?.asText(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    }
}
