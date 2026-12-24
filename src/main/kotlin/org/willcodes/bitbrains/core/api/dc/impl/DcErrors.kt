package org.willcodes.bitbrains.core.api.dc.impl

import kotlinx.serialization.json.JsonObject
import org.willcodes.bitbrains.core.api.impl.BitbucketJson
import org.willcodes.bitbrains.core.api.impl.ErrorMapping
import org.willcodes.bitbrains.core.api.impl.HttpReply
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.LOCAL_REFUSAL_FIELD_PREFIX
import org.willcodes.bitbrains.core.model.RefusedAction
import java.time.Instant

/**
 * Turns Bitbucket Data Center's error answers into [BitbucketError]s.
 *
 * Its error body is `{errors:[{context, message, exceptionName}]}`. Only short single-line messages are kept as
 * [BitbucketError.serverMessage]. The status decides the kind; the exception name and the body are only hints
 * where one status has several meanings:
 * - 401 is also the answer for a missing permission, so only [refusesToken] turns it into `Unauthorized`;
 *   otherwise it is `Forbidden` and the account stays signed in.
 * - 409 is `Conflict` when the item was changed meanwhile (its version is out of date), and `Rejected` for every
 *   other refusal of the item's state (not open, merge vetoed, a comment with replies), carrying the server's text.
 */
internal object DcErrors {
    /** The error for a non-success [reply]; [identityRead] marks a read every valid token may make. */
    fun fromReply(reply: HttpReply, identityRead: Boolean, now: Instant = Instant.now()): BitbucketError {
        val body = DcErrorBody.parse(reply)
        return when (val status = reply.status) {
            400, 422 -> BitbucketError.Rejected(body.message, body.fields)
            401 -> if (refusesToken(reply, identityRead)) BitbucketError.Unauthorized(body.message) else BitbucketError.Forbidden(body.message)
            403 -> BitbucketError.Forbidden(body.message)
            404, 410 -> BitbucketError.NotFound(body.message)
            409 -> if (body.isStaleVersion) BitbucketError.Conflict(body.message) else BitbucketError.Rejected(body.vetoText ?: body.message)
            429 -> BitbucketError.RateLimited(ErrorMapping.retryAfter(reply.header("Retry-After"), now), body.message)
            in 500..599 -> BitbucketError.Server(status, body.message)
            else -> BitbucketError.Unexpected(status, body.message)
        }
    }

    /**
     * True when a 401 means the token itself was refused (expired, revoked or wrong), so the account must sign in
     * again: for [identityRead] (a read any valid token may make) whenever the answer is the server's own error, and
     * otherwise only when it names an authentication failure rather than a missing permission. A web page, an empty
     * answer or any other text may come from something in front of the server and says nothing about the token. How an
     * expired or revoked token is reported is not documented, so this rule is the one place to adjust once a real
     * answer has been seen.
     */
    fun refusesToken(reply: HttpReply, identityRead: Boolean): Boolean = !reply.isWebPage() && refusesToken(DcErrorBody.parse(reply), identityRead)

    /**
     * True when a 401 names neither a refused token nor a missing permission, so only a read every valid token may make
     * can tell which it is. A web page is not the server's own answer and says nothing about the token. An
     * [identityRead] is that read, so it leaves no doubt that asking once more could settle.
     */
    fun leavesTokenInDoubt(reply: HttpReply, identityRead: Boolean): Boolean {
        if (identityRead || reply.status != 401 || reply.isWebPage()) return false
        val body = DcErrorBody.parse(reply)
        return !refusesToken(body, identityRead = false) && !namesPermission(body)
    }

    private fun refusesToken(body: DcErrorBody, identityRead: Boolean): Boolean {
        if (identityRead) return body.isServerError
        val exception = body.exceptionName?.lowercase() ?: return false
        return !namesPermission(body) && AUTHENTICATION_HINTS.any { it in exception }
    }

    private fun namesPermission(body: DcErrorBody): Boolean {
        val exception = body.exceptionName?.lowercase() ?: return false
        return PERMISSION_HINTS.any { it in exception }
    }

    private val PERMISSION_HINTS = listOf("authoris", "authoriz", "permission")

    private val AUTHENTICATION_HINTS = listOf("authentication", "notauthenticated", "incorrectpassword", "expired", "token")
}

/** This result, a refusal for lack of permission saying that it was [action] that was refused. */
internal fun <T> BitbucketResult<T>.refusing(action: RefusedAction): BitbucketResult<T> {
    val error = (this as? BitbucketResult.Failure)?.error
    return if (error is BitbucketError.Forbidden) BitbucketResult.failure(error.copy(action = action)) else this
}

/** What could be read from a Data Center error body. */
internal class DcErrorBody(
    val message: String?,
    val fields: Map<String, String>,
    val exceptionName: String?,
    val isStaleVersion: Boolean,
    val vetoText: String?,
    /** Whether the body has the form of the server's own errors. */
    val isServerError: Boolean = false,
) {
    companion object {
        private val EMPTY = DcErrorBody(null, emptyMap(), null, false, null)

        /** The server's own form of error, naming none. */
        private val NAMELESS = DcErrorBody(null, emptyMap(), null, false, null, isServerError = true)

        fun parse(reply: HttpReply): DcErrorBody {
            if (reply.body.isEmpty()) return EMPTY
            val text = reply.text()
            if (!text.trimStart().startsWith("{")) return EMPTY
            val root = try {
                BitbucketJson.json.parseToJsonElement(text) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return EMPTY
            val dto = try {
                BitbucketJson.json.decodeFromJsonElement(DcErrorsDto.serializer(), root)
            } catch (_: Exception) {
                return EMPTY
            }
            val errors = root["errors"] as? kotlinx.serialization.json.JsonArray ?: return EMPTY
            val first = dto.errors.firstOrNull() ?: return NAMELESS
            val rawErrors = errors.firstOrNull() as? JsonObject
            // Field names reserved for the plugin's own refusals are never taken from the server.
            val fields = dto.errors.mapNotNull { error ->
                val context = error.context?.takeIf { it.isNotBlank() && !it.startsWith(LOCAL_REFUSAL_FIELD_PREFIX) } ?: return@mapNotNull null
                ErrorMapping.shortMessage(error.message)?.let { context to it }
            }.toMap()
            val exception = first.exceptionName
            val stale = exception?.contains("OutOfDate", ignoreCase = true) == true ||
                rawErrors?.containsKey("currentVersion") == true || rawErrors?.containsKey("expectedVersion") == true ||
                first.message?.let { STALE_TEXT.containsMatchIn(it) } == true
            val vetoes = dto.errors.flatMap { it.vetoes }.mapNotNull { ErrorMapping.shortMessage(it.summaryMessage) }
            val vetoText = vetoes.takeIf { it.isNotEmpty() }?.joinToString("; ")?.let(ErrorMapping::shortMessage)
            return DcErrorBody(ErrorMapping.shortMessage(first.message), fields, exception, stale, vetoText, isServerError = true)
        }

        private val STALE_TEXT = Regex("""out[- ]of[- ]date""", RegexOption.IGNORE_CASE)
    }
}
