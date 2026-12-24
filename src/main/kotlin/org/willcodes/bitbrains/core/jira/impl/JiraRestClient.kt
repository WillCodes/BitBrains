package org.willcodes.bitbrains.core.jira.impl

import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.willcodes.bitbrains.core.jira.IssueKey
import org.willcodes.bitbrains.core.jira.JiraAccount
import org.willcodes.bitbrains.core.jira.JiraClient
import org.willcodes.bitbrains.core.jira.JiraError
import org.willcodes.bitbrains.core.jira.JiraIssue
import org.willcodes.bitbrains.core.jira.JiraResult
import org.willcodes.bitbrains.core.jira.JiraSite
import java.io.IOException
import java.net.URI
import java.util.Base64

private val LOG = Logger.getInstance("bitbrains.jira")

/**
 * Jira Cloud's REST API, version 3, read only:
 * - `GET /rest/api/3/issue/{key}?fields=summary,status,assignee` for an issue: `key`, `fields.summary`,
 *   `fields.status.name`, `fields.status.statusCategory.key` and `fields.assignee.displayName` (`assignee` is null when
 *   unassigned).
 * - `GET /rest/api/3/myself` to test a connection: `displayName`.
 *
 * Requests carry `Authorization: Basic` with [email] and [token], and `Accept: application/json`. They go to [site]
 * only: a redirect is followed only when it stays on the site's host over `https` (at most [MAX_REDIRECTS]); any other
 * redirect ends the request as [JiraError.Redirected] without contacting its target. Log lines name the endpoint, the
 * status and how long it took, never the token, the email, the issue key or text from the answer.
 */
internal class JiraRestClient(
    override val site: JiraSite,
    email: String,
    token: String,
    private val transport: JiraTransport,
    private val log: Logger = LOG,
) : JiraClient {
    private val authorization = "Basic " + Base64.getEncoder().encodeToString("$email:$token".toByteArray(Charsets.UTF_8))

    override suspend fun issue(key: IssueKey): JiraResult<JiraIssue> =
        get("issue", "/rest/api/3/issue/${key.value}?fields=summary,status,assignee") { json -> parseIssue(json, key) }

    override suspend fun myself(): JiraResult<JiraAccount> =
        get("myself", "/rest/api/3/myself") { json -> json.text("displayName")?.let(::JiraAccount) }

    private suspend fun <T> get(endpoint: String, pathAndQuery: String, parse: (JsonObject) -> T?): JiraResult<T> {
        val started = System.nanoTime()
        var uri = URI(site.address + pathAndQuery)
        repeat(MAX_REDIRECTS + 1) {
            val reply = try {
                transport.send(JiraRequest(uri, listOf("Authorization" to authorization, "Accept" to "application/json")))
            } catch (e: CancellationException) {
                throw e
            } catch (_: ChallengeRefusedException) {
                return finish(endpoint, started, 401, JiraResult.Failure(JiraError.Unauthorized))
            } catch (e: IOException) {
                log.debug("Jira $endpoint: no answer (${e.javaClass.simpleName})")
                return JiraResult.Failure(JiraError.Network)
            }
            when (reply.status) {
                in 200..299 -> {
                    val value = readJson(reply)?.let { json -> runCatching { parse(json) }.getOrNull() }
                    return finish(endpoint, started, reply.status, value?.let { JiraResult.Success(it) } ?: JiraResult.Failure(JiraError.Unexpected))
                }
                301, 302, 303, 307, 308 -> {
                    val next = reply.header("Location")?.let { location -> runCatching { uri.resolve(location.trim()) }.getOrNull() }
                    if (next == null || !site.owns(next) || next.rawFragment != null) {
                        return finish(endpoint, started, reply.status, JiraResult.Failure(JiraError.Redirected))
                    }
                    uri = next
                }
                else -> return finish(endpoint, started, reply.status, JiraResult.Failure(errorOf(reply)))
            }
        }
        return finish(endpoint, started, 0, JiraResult.Failure(JiraError.Redirected))
    }

    private fun <T> finish(endpoint: String, started: Long, status: Int, result: JiraResult<T>): JiraResult<T> {
        log.debug("Jira $endpoint: $status in ${(System.nanoTime() - started) / 1_000_000} ms")
        return result
    }

    private fun readJson(reply: JiraReply): JsonObject? = try {
        JSON.parseToJsonElement(reply.body.toString(Charsets.UTF_8)) as? JsonObject
    } catch (_: Exception) {
        null
    }

    private fun parseIssue(json: JsonObject, asked: IssueKey): JiraIssue? {
        // An issue moved to another project answers with its new key.
        val key = json.text("key")?.let(IssueKey::parse) ?: asked
        val fields = json["fields"] as? JsonObject ?: return null
        val status = fields["status"] as? JsonObject
        val assignee = fields["assignee"] as? JsonObject
        return JiraIssue(
            key = key,
            summary = fields.text("summary").orEmpty(),
            status = status?.text("name"),
            statusCategory = (status?.get("statusCategory") as? JsonObject)?.text("key"),
            assignee = assignee?.text("displayName"),
        )
    }

    private fun errorOf(reply: JiraReply): JiraError = when (reply.status) {
        401 -> JiraError.Unauthorized
        403 -> JiraError.Forbidden
        404 -> JiraError.NotFound
        429 -> JiraError.RateLimited(reply.header("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0 })
        in 500..599 -> JiraError.Server(reply.status)
        else -> JiraError.Unexpected
    }

    override fun toString(): String = "JiraRestClient(${site.host})"

    companion object {
        const val MAX_REDIRECTS: Int = 3
        private val JSON = Json { ignoreUnknownKeys = true }

        private fun JsonObject.text(name: String): String? {
            val value: JsonElement = this[name] ?: return null
            if (value === JsonNull || value !is JsonPrimitive || !value.isString) return null
            return value.content
        }
    }
}
