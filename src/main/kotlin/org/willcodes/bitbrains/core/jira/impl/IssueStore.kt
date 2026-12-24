package org.willcodes.bitbrains.core.jira.impl

import com.intellij.openapi.progress.ProcessCanceledException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import org.willcodes.bitbrains.core.jira.IssueKey
import org.willcodes.bitbrains.core.jira.IssueLookup
import org.willcodes.bitbrains.core.jira.JiraClient
import org.willcodes.bitbrains.core.jira.JiraError
import org.willcodes.bitbrains.core.jira.JiraIssueCache
import org.willcodes.bitbrains.core.jira.JiraResult

/**
 * The issue cache's behaviour, with its parts replaceable in tests: requests run in [scope] through the client that
 * [client] gives (null: not set up), [now] gives monotonic milliseconds. See [JiraIssueCache] for the rules.
 *
 * Entries are kept per site and key, at most [maxEntries], the least recently used dropped first.
 */
internal class IssueStore(
    private val scope: CoroutineScope,
    private val client: suspend () -> JiraClient?,
    private val now: () -> Long,
    private val maxEntries: Int = 500,
) : JiraIssueCache {
    private class Entry(val lookup: IssueLookup, val expiresAt: Long)

    private class InFlight(val request: Deferred<IssueLookup>) {
        var waiters = 0
    }

    private val lock = Any()
    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>): Boolean = size > maxEntries
    }
    private val inFlight = HashMap<String, InFlight>()

    // Site host to the time its rate-limit wait ends.
    private val blockedUntil = HashMap<String, Long>()

    // The host the cached entries belong to, so peeking without a client still finds them.
    @Volatile
    private var lastHost: String? = null

    override fun cached(key: IssueKey): IssueLookup? {
        val host = lastHost ?: return null
        return fresh(id(host, key))
    }

    override suspend fun lookup(key: IssueKey): IssueLookup {
        val jira = try {
            client()
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The credential store or a service could not be read: shown as unavailable, never as an error.
            return IssueLookup.Unavailable(JiraError.Unexpected)
        } ?: return IssueLookup.Unavailable(null)
        val host = jira.site.host
        lastHost = host
        val id = id(host, key)
        fresh(id)?.let { return it }
        synchronized(lock) {
            blockedUntil[host]?.let { until ->
                if (until > now()) return IssueLookup.Unavailable(JiraError.RateLimited(null))
                blockedUntil.remove(host)
            }
        }
        val flight = synchronized(lock) {
            inFlight.getOrPut(id) { InFlight(scope.async(start = CoroutineStart.LAZY) { fetch(jira, key, id) }) }.also { it.waiters++ }
        }
        flight.request.start()
        try {
            return flight.request.await()
        } finally {
            synchronized(lock) {
                flight.waiters--
                if (flight.waiters == 0 && !flight.request.isCompleted) {
                    // Nobody waits any more: the request stops.
                    flight.request.cancel()
                    if (inFlight[id] === flight) inFlight.remove(id)
                }
            }
        }
    }

    override fun clear() {
        synchronized(lock) {
            entries.clear()
            blockedUntil.clear()
        }
    }

    private suspend fun fetch(jira: JiraClient, key: IssueKey, id: String): IssueLookup {
        // This request's own job: its in-flight entry is removed only while it is still this request's.
        val self = currentCoroutineContext()[Job]
        val lookup = try {
            when (val result = jira.issue(key)) {
                is JiraResult.Success -> IssueLookup.Found(result.value)
                is JiraResult.Failure -> IssueLookup.Unavailable(result.error)
            }
        } catch (e: CancellationException) {
            removeOwn(id, self)
            throw e
        } catch (_: Exception) {
            IssueLookup.Unavailable(JiraError.Unexpected)
        }
        val at = now()
        synchronized(lock) {
            entries[id] = Entry(lookup, at + keepFor(lookup))
            val error = (lookup as? IssueLookup.Unavailable)?.error
            if (error is JiraError.RateLimited) {
                blockedUntil[jira.site.host] = at + rateLimitWait(error)
            }
            if (inFlight[id]?.request === self) inFlight.remove(id)
        }
        return lookup
    }

    private fun removeOwn(id: String, self: Job?) {
        synchronized(lock) { if (inFlight[id]?.request === self) inFlight.remove(id) }
    }

    private fun fresh(id: String): IssueLookup? = synchronized(lock) {
        val entry = entries[id] ?: return null
        if (entry.expiresAt <= now()) {
            entries.remove(id)
            null
        } else {
            entry.lookup
        }
    }

    private fun id(host: String, key: IssueKey) = "$host/${key.value}"

    companion object {
        const val FOUND_MILLIS: Long = 5 * 60_000
        const val REFUSED_MILLIS: Long = 2 * 60_000
        const val FAILED_MILLIS: Long = 30_000
        const val DEFAULT_RATE_LIMIT_MILLIS: Long = 60_000
        const val MAX_RATE_LIMIT_MILLIS: Long = 10 * 60_000

        fun keepFor(lookup: IssueLookup): Long = when (lookup) {
            is IssueLookup.Found -> FOUND_MILLIS
            is IssueLookup.Unavailable -> when (val error = lookup.error) {
                JiraError.NotFound, JiraError.Forbidden, JiraError.Unauthorized, JiraError.Redirected -> REFUSED_MILLIS
                is JiraError.RateLimited -> rateLimitWait(error)
                else -> FAILED_MILLIS
            }
        }

        fun rateLimitWait(error: JiraError.RateLimited): Long =
            error.retryAfterSeconds?.let { (it.coerceIn(1, MAX_RATE_LIMIT_MILLIS / 1000)) * 1000 } ?: DEFAULT_RATE_LIMIT_MILLIS
    }
}
