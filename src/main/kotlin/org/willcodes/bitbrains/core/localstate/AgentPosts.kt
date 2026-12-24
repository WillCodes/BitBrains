package org.willcodes.bitbrains.core.localstate

import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import java.time.Duration
import java.time.Instant

/** What a recorded agent action names as its item. */
internal enum class AgentPostTarget { COMMENT, TASK, PULL_REQUEST }

/** What an agent did directly on Bitbucket, bypassing drafts, and what kind of item each action names. */
internal enum class AgentActionKind(val target: AgentPostTarget) {
    COMMENT(AgentPostTarget.COMMENT),
    RESOLVE_THREAD(AgentPostTarget.COMMENT),
    REOPEN_THREAD(AgentPostTarget.COMMENT),
    TASK(AgentPostTarget.TASK),
    RESOLVE_TASK(AgentPostTarget.TASK),
    REOPEN_TASK(AgentPostTarget.TASK),
    APPROVE(AgentPostTarget.PULL_REQUEST),
    REMOVE_APPROVAL(AgentPostTarget.PULL_REQUEST),
    REQUEST_CHANGES(AgentPostTarget.PULL_REQUEST),
    REMOVE_CHANGE_REQUEST(AgentPostTarget.PULL_REQUEST),
    MERGE(AgentPostTarget.PULL_REQUEST),
    DECLINE(AgentPostTarget.PULL_REQUEST),
    UPDATE_DETAILS(AgentPostTarget.PULL_REQUEST),
}

/**
 * One item or action an agent posted directly.
 *
 * - [item] is what [kind] acted on: the comment created, or the root comment of the resolved or reopened thread;
 *   the task created, resolved or reopened; or the pull request itself for the other kinds, which views and
 *   notifications match by kind and time.
 * - [clientName] is the MCP client's self-reported name, untrusted and for display only.
 */
internal data class AgentPost(
    val key: ReviewKey,
    val kind: AgentActionKind,
    val item: EntityId,
    val at: Instant,
    val clientName: String? = null,
) {
    init {
        require(item.pr == key.pr) { "The item belongs to the record's pull request" }
        val matches = when (kind.target) {
            AgentPostTarget.COMMENT -> item is EntityId.Comment
            AgentPostTarget.TASK -> item is EntityId.Task
            AgentPostTarget.PULL_REQUEST -> item is EntityId.PullRequest
        }
        require(matches) { "A ${kind.name.lowercase()} record names a ${kind.target.name.lowercase()}" }
    }
}

/**
 * The local record of what agents posted directly, so views can mark those items as written by an agent and
 * notifications can leave them out. An application service; kept across IDE restarts for a bounded time and
 * never sent to Bitbucket.
 *
 * Records of an account and pull request are read from disk on first use; every function suspends until they
 * are loaded, and [posts] then stays current.
 */
internal interface AgentPostLog {
    /** Records [post]; called by the agent tools right after Bitbucket accepted the item or action. */
    suspend fun record(post: AgentPost)

    /** Everything recorded for [key], oldest first, updated on every change. */
    suspend fun posts(key: ReviewKey): StateFlow<List<AgentPost>>

    /** True when an agent created [item], a comment or task, through [key]'s account. */
    suspend fun isAgentPosted(key: ReviewKey, item: EntityId): Boolean

    /**
     * True when an agent performed [kind] on [item] (the pull request, comment or task the kind names) through
     * [key]'s account within [tolerance] of [at]; used to match activity entries, which carry no id.
     */
    suspend fun isAgentAction(key: ReviewKey, kind: AgentActionKind, item: EntityId, at: Instant, tolerance: Duration = Duration.ofMinutes(2)): Boolean
}
