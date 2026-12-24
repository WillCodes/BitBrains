package org.willcodes.bitbrains.core.drafts

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.InstantSerializer
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.ReviewKey
import java.time.Instant

@Serializable
internal enum class DraftKind { COMMENT, TASK }

/** Who wrote a draft: the user in the IDE, or an AI agent through the agent tools. */
@Serializable
internal sealed interface DraftAuthor {
    @Serializable
    @SerialName("user")
    data object User : DraftAuthor

    /** An agent; [clientName] is the MCP client's self-reported name, untrusted and for display only. */
    @Serializable
    @SerialName("agent")
    data class Agent(val clientName: String? = null) : DraftAuthor
}

/** The user's decision on a draft while triaging: only accepted drafts are published by "publish accepted". */
@Serializable
internal enum class TriageState { UNREVIEWED, ACCEPTED, REJECTED }

/** Whether a draft's anchor still points at the code it was written for. */
@Serializable
internal enum class AnchorStatus {
    /** On the lines it was written for. */
    PLACED,

    /** Moved automatically after the pull request changed. */
    REMAPPED,

    /** Its lines no longer exist; the user must place it again before it can be published. */
    NEEDS_ATTENTION,
}

/**
 * A local draft comment or task, visible only in this IDE until published.
 *
 * - A draft belongs to one account and pull request ([key]); another account never sees it.
 * - A comment draft is general, inline ([anchor]) or a reply to [parent]; a task draft is on the pull request,
 *   or attached to the comment [parent].
 * - [parent] is a published comment ([EntityId.Comment]) or a comment draft of the same account and pull
 *   request ([EntityId.Draft]; never a task draft, which the store enforces when adding). A draft parent keeps its
 *   draft id here after it is published; readers find the published comment through [DraftStore.resolve].
 * - [baseCommit] is the source commit the [anchor] refers to, in the 12-character short form Bitbucket reports
 *   for pull request branches (compare with [CommitHashes.sameCommit]), for re-mapping when the pull request changes.
 *   A stored draft with an anchor but no base commit cannot be re-mapped and is flagged for the user.
 * - [publishedAs] is set on the copy [DraftStore.markPublished] returns: the comment or task it became. The store
 *   then keeps only that mapping, so the draft's [entityId] keeps resolving to that item.
 * - [asTask] marks a comment draft to become a task itself, where a task is a comment with a flag: publishing it posts
 *   the comment and then makes that comment a task. The mark says so whatever the text becomes.
 * - [postedComment] is the published comment such a draft already became, while making it a task is still to be done:
 *   all that is left to send, so the draft's content cannot change any more and is never posted again.
 * - [formatVersion] is the persisted format the draft was written in ([formatOf]); readers migrate older versions and
 *   leave newer ones untouched.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class Draft(
    val id: DraftId,
    val account: AccountId,
    val pullRequest: PrId,
    val kind: DraftKind,
    val text: String,
    val author: DraftAuthor,
    @Serializable(with = InstantSerializer::class) val createdAt: Instant,
    @Serializable(with = InstantSerializer::class) val updatedAt: Instant,
    val anchor: CommentAnchor? = null,
    val parent: EntityId? = null,
    val baseCommit: String? = null,
    val anchorStatus: AnchorStatus = AnchorStatus.PLACED,
    val triage: TriageState = TriageState.UNREVIEWED,
    val publishedAs: EntityId? = null,
    val asTask: Boolean = false,
    val postedComment: Long? = null,
    @EncodeDefault val formatVersion: Int = CURRENT_FORMAT,
) {
    init {
        require(text.isNotBlank()) { "A draft needs text" }
        checkPosition(kind, anchor, parent, pullRequest)
        require(parent != EntityId.Draft(pullRequest, id)) { "A draft cannot be its own parent" }
        require(baseCommit == null || CommitHashes.isValid(baseCommit)) { "Invalid base commit" }
        require(publishedAs == null || publishedAs.pr == pullRequest) { "A draft is published on its own pull request" }
        require(
            publishedAs == null ||
                (kind == DraftKind.COMMENT && publishedAs is EntityId.Comment) ||
                (kind == DraftKind.TASK && publishedAs is EntityId.Task),
        ) { "A draft is published as an item of its own kind" }
        require(!asTask || kind == DraftKind.COMMENT) { "Only a comment draft is marked to become a task" }
        require(postedComment == null || asTask) { "Only a draft that is still to become a task keeps its posted comment" }
        require(!updatedAt.isBefore(createdAt)) { "A draft cannot be updated before it was created" }
        require(formatVersion >= 1) { "Format versions start at 1" }
    }

    val key: ReviewKey get() = ReviewKey(account, pullRequest)
    val entityId: EntityId.Draft get() = EntityId.Draft(pullRequest, id)
    val isPublished: Boolean get() = publishedAs != null
    val isByAgent: Boolean get() = author is DraftAuthor.Agent

    /** True when [parent] is another draft rather than a published comment. */
    val hasDraftParent: Boolean get() = parent is EntityId.Draft

    /** True for a draft an agent wrote that the user has neither accepted nor rejected: never published along with all others. */
    val awaitsAcceptance: Boolean get() = isByAgent && triage == TriageState.UNREVIEWED

    /**
     * True for a draft an agent wrote that the user has not accepted as it is now: nothing of it is sent to Bitbucket,
     * whoever asks, also when its comment is posted already and only has to be made a task. Never true for the user's own.
     */
    val needsAcceptance: Boolean get() = isByAgent && triage != TriageState.ACCEPTED

    /** True for a draft the user rejected, which nothing publishes while it is; not once its comment is posted already. */
    val isWithheld: Boolean get() = triage == TriageState.REJECTED && postedComment == null

    /**
     * Whether this draft still says what it said when it was shown as [shown]: the same kind, text, parent and mark to
     * become a task, at the same position. The user's own draft that was only moved to follow a later commit
     * ([AnchorStatus.REMAPPED]) still does; an agent's that moved does not. The triage decision is not compared.
     */
    fun saysSameAs(shown: Draft): Boolean =
        id == shown.id && account == shown.account && pullRequest == shown.pullRequest &&
            kind == shown.kind && text == shown.text && parent == shown.parent && asTask == shown.asTask &&
            (anchor == shown.anchor || (!isByAgent && anchor != null && shown.anchor != null && anchorStatus == AnchorStatus.REMAPPED))

    companion object {
        /** The persisted format of a draft without a mark to become a task. */
        const val CURRENT_FORMAT: Int = 1

        /**
         * The persisted format of a draft marked to become a task ([asTask]): a version of the plugin that does not know
         * the mark leaves such a draft untouched instead of publishing it as a plain comment.
         */
        const val TASK_MARK_FORMAT: Int = 2

        /** The format a draft is written in, by whether it is marked to become a task. */
        fun formatOf(asTask: Boolean): Int = if (asTask) TASK_MARK_FORMAT else CURRENT_FORMAT
    }
}

/**
 * A draft to add; the store assigns the id and timestamps. See [Draft] for the meaning of each field. A draft with
 * an [anchor] must say which source commit the position was chosen on ([baseCommit]), so it is never guessed.
 */
internal data class NewDraft(
    val key: ReviewKey,
    val kind: DraftKind,
    val text: String,
    val author: DraftAuthor,
    val anchor: CommentAnchor? = null,
    val parent: EntityId? = null,
    val baseCommit: String? = null,
    val asTask: Boolean = false,
) {
    init {
        require(text.isNotBlank()) { "A draft needs text" }
        checkPosition(kind, anchor, parent, key.pr)
        require(!asTask || kind == DraftKind.COMMENT) { "Only a comment draft is marked to become a task" }
        require(baseCommit == null || CommitHashes.isValid(baseCommit)) { "Invalid base commit" }
        require(anchor == null || baseCommit != null) { "A positioned draft needs the commit its position refers to" }
    }
}

private fun checkPosition(kind: DraftKind, anchor: CommentAnchor?, parent: EntityId?, pr: PrId) {
    require(parent == null || parent is EntityId.Comment || parent is EntityId.Draft) { "A parent is a comment or a draft" }
    require(parent == null || parent.pr == pr) { "A parent belongs to the same pull request" }
    require(anchor == null || parent == null) { "A reply takes its parent's position" }
    require(kind == DraftKind.COMMENT || anchor == null) { "Task drafts have no position" }
}
