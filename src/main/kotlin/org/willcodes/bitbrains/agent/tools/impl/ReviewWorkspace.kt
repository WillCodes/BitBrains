package org.willcodes.bitbrains.agent.tools.impl

import org.willcodes.bitbrains.core.data.MergeReadiness
import org.willcodes.bitbrains.core.data.PullRequestChanges
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.ReviewTask
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftAuthor
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.NavigationOutcome
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.RepoRef

/*
 * Everything an agent tool can do to a review, and nothing more. Tools see only these interfaces: they can read a
 * pull request, write, change and delete local drafts marked as an agent's and open places in the IDE. Only tools that
 * act on Bitbucket are handed an [OutwardWorkspace], whose [OutwardAccess] asks the outward gateway for their own
 * action; only the gateway can act on Bitbucket, and only when the user allowed that action and, unless they chose not
 * to be asked, confirmed it. Nothing reads or changes settings or accounts. The one implementation is
 * SessionReviewWorkspace.
 */

/** The repository and account the project's pull request list shows: the only pull requests tools can reach. */
internal data class ReviewTarget(val account: AccountId, val repository: RepoRef)

/** The pull requests loaded in the project's list ([items], in list order) and whether Bitbucket has more. */
internal data class ListedPullRequests(val items: List<PullRequest>, val hasMore: Boolean)

/** One project's review state, as tools may use it. Every failure is a [ToolRefusal] worded for the agent. */
internal interface ReviewWorkspace {
    /** Where tools operate; a refusal saying what the user must do when the project shows no repository or account. */
    fun target(): ReviewTarget

    /** The list's pull requests, with at least [wanted] loaded when Bitbucket has that many (a few pages at most). */
    suspend fun listedPullRequests(wanted: Int): ListedPullRequests

    /** Runs [block] with pull request [number] of the target repository; refuses when it does not exist. */
    suspend fun <T> withPullRequest(number: Long, block: suspend (PullRequestAccess) -> T): T

    /** A ready-made link to [link]'s place, for the agent to show the user. */
    fun link(link: BitBrainsLink): String

    /** Opens [link] in this project's window; only navigates. */
    suspend fun open(link: BitBrainsLink): NavigationOutcome
}

/** Reading one pull request, and the agent's drafts on it. */
internal interface PullRequestAccess {
    val id: PrId

    suspend fun details(): PullRequest

    /** Published comments and local drafts (of every author) in the order the session shows them. */
    suspend fun comments(): List<ReviewComment>

    /** Published tasks and local task drafts. */
    suspend fun tasks(): List<ReviewTask>

    /** False where the pull request's server shows no builds: [statuses] is then not worth asking for. */
    val showsBuilds: Boolean get() = true

    suspend fun statuses(): List<BuildStatus>

    suspend fun mergeReadiness(): MergeReadiness

    suspend fun changes(): PullRequestChanges

    /** The unified diff of [file], one of [changes]' files. */
    suspend fun fileDiff(file: ChangedFile): String

    val drafts: AgentDrafts
}

/** The workspace handed to tools that act on Bitbucket, and to them only. */
internal interface OutwardWorkspace : ReviewWorkspace {
    /**
     * This workspace for one call: [stillAllowed] throws a [ToolRefusal] once the user no longer allows the tool, and is
     * asked immediately before a draft is added, changed or deleted and before anything is opened in the IDE.
     */
    fun guardedBy(stillAllowed: () -> Unit): OutwardWorkspace

    /** Like [withPullRequest], with access that can ask for an action on Bitbucket. */
    suspend fun <T> withOutwardPullRequest(number: Long, block: suspend (OutwardAccess) -> T): T
}

/** A pull request as a tool that acts on Bitbucket reaches it. */
internal interface OutwardAccess : PullRequestAccess {
    /**
     * Asks the outward gateway to carry out [action] for [caller], as the tool whose switch is [tool]: refused unless
     * [action] is that tool's own and the user allowed it, and asked for in an IDE prompt unless they chose not to be
     * asked.
     */
    suspend fun act(tool: org.willcodes.bitbrains.core.settings.OutwardTool, action: OutwardAction, caller: org.willcodes.bitbrains.core.agent.AgentToolCaller): OutwardDone
}

/** A draft to add as an agent: see [Draft] for the fields. */
internal data class AgentDraftRequest(
    val kind: DraftKind,
    val text: String,
    val anchor: CommentAnchor? = null,
    val parent: EntityId? = null,
    val baseCommit: String? = null,
)

/**
 * Local drafts written by agents. Every draft added here is marked [DraftAuthor.Agent], so the user sees who wrote it
 * and triages it before anything is published; only drafts marked so can be changed or deleted here.
 */
internal interface AgentDrafts {
    suspend fun add(request: AgentDraftRequest, author: DraftAuthor.Agent): Draft

    /** The unpublished draft [id] of this pull request, of any author, as the draft store holds it now; null when there is none. */
    suspend fun find(id: EntityId.Draft): Draft?

    /** Replaces the text of the agent's draft [id]. */
    suspend fun edit(id: EntityId.Draft, text: String): Draft

    /** Deletes the agent's draft [id]. */
    suspend fun discard(id: EntityId.Draft)
}
