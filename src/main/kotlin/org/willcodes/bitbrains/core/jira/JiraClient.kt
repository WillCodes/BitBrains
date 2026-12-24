package org.willcodes.bitbrains.core.jira

/**
 * What a hover card shows of an issue. Every text is Jira's, written by other people: shown as text, never as markup.
 * [statusCategory] is Jira's colour group of the status (`new`, `indeterminate`, `done`), when given; [assignee] is the
 * display name, null when the issue is unassigned.
 */
internal data class JiraIssue(
    val key: IssueKey,
    val summary: String,
    val status: String?,
    val statusCategory: String?,
    val assignee: String?,
)

/** The account a Jira token belongs to, as the site reports it; [displayName] is shown when a connection is tested. */
internal data class JiraAccount(val displayName: String)

/** Why a Jira request failed. Messages never contain the token, the account's email or text from the response. */
internal sealed interface JiraError {
    /** The site refused the email and token (401). */
    data object Unauthorized : JiraError

    /** The account may not do this (403). */
    data object Forbidden : JiraError

    /** No such issue, or the account may not see it (404; Jira answers both the same way). */
    data object NotFound : JiraError

    /** Too many requests (429); [retryAfterSeconds] is the site's wait, when it gave one. */
    data class RateLimited(val retryAfterSeconds: Long?) : JiraError

    /**
     * The site answered with a redirect that was not followed: to another host, to an address that is not `https`,
     * or more than a few in a row. The token is never sent after such a redirect.
     */
    data object Redirected : JiraError

    /** No answer: the network, a proxy, a certificate or a timeout. */
    data object Network : JiraError

    /** The site failed (5xx). */
    data class Server(val status: Int) : JiraError

    /** Any other answer, including one that could not be read. */
    data object Unexpected : JiraError
}

/** The result of a Jira request. */
internal sealed interface JiraResult<out T> {
    data class Success<T>(val value: T) : JiraResult<T>

    data class Failure(val error: JiraError) : JiraResult<Nothing>
}

/**
 * Read-only access to one Jira Cloud site, with one account's email and API token. Requests go to the site's host
 * only; a redirect to another host is not followed. Every function suspends, never blocks the caller's thread, and
 * stops its request when the caller is cancelled. Failures are returned, not thrown.
 */
internal interface JiraClient {
    /** The site this client talks to. */
    val site: JiraSite

    /** The summary, status and assignee of the issue [key]. */
    suspend fun issue(key: IssueKey): JiraResult<JiraIssue>

    /** The account the token belongs to; used to test a connection. */
    suspend fun myself(): JiraResult<JiraAccount>
}
