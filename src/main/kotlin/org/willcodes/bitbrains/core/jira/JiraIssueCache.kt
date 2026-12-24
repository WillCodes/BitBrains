package org.willcodes.bitbrains.core.jira

import com.intellij.openapi.components.service

/** What is known about an issue for its hover card. */
internal sealed interface IssueLookup {
    data class Found(val issue: JiraIssue) : IssueLookup

    /** The issue could not be read: [error] says why, or is null when Jira is not set up or has no token. */
    data class Unavailable(val error: JiraError?) : IssueLookup
}

/**
 * Issues read from the configured Jira site, fetched when first asked for and kept for a while. An application
 * service.
 *
 * - A lookup never runs on the caller's thread for its request, and stops when its caller is cancelled; a request
 *   several callers wait for stops when the last of them is cancelled.
 * - Concurrent lookups of one issue share one request.
 * - An issue that was read is kept for a few minutes; a failure for less, so a fix on the site shows soon. After a
 *   rate-limit answer no request goes to the site until its wait is over.
 * - Without a connection nothing is requested: the lookup is [IssueLookup.Unavailable] with no error.
 */
internal interface JiraIssueCache {
    /** What is already known about [key] and still fresh, without any request; null when nothing is. */
    fun cached(key: IssueKey): IssueLookup?

    /** The issue [key], from the cache or the site. Never throws, except for the caller's cancellation. */
    suspend fun lookup(key: IssueKey): IssueLookup

    /** Forgets every issue, for example after the connection changed. */
    fun clear()

    companion object {
        fun getInstance(): JiraIssueCache = service()
    }
}
