package org.willcodes.bitbrains.ui.comment

import org.willcodes.bitbrains.core.agent.AgentMadeItems
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.impl.CommentThreadViewModelImpl
import org.willcodes.bitbrains.ui.comment.impl.DraftCommentViewModel
import org.willcodes.bitbrains.ui.comment.impl.PublishedCommentViewModel

/** Builds comment and thread view models from what a pull request session holds. */
internal object CommentThreads {
    /** Replies shown below a collapsed thread's "show more" control. */
    const val COLLAPSED_TRAILING_REPLIES: Int = 2

    /** A thread with more replies than this starts collapsed. */
    const val FOLD_THRESHOLD: Int = 3

    /**
     * The view model of a published [comment]. [mentions] names mentions, falling back to the names in Bitbucket's own
     * rendering of the comment; [byAgent] marks it as written by an agent, with the agent's name when known.
     */
    fun comment(comment: Comment, mentions: MentionDirectory = MentionDirectory.NONE, byAgent: CommentMarker.Agent? = null): CommentViewModel =
        PublishedCommentViewModel(comment, mentions.orElse(MentionDirectory.fromRenderedHtml(comment.content.html)), byAgent)

    /** The view model of a local comment [draft], written by [currentUser] (or by an agent on their behalf). */
    fun draft(draft: Draft, currentUser: User?, mentions: MentionDirectory = MentionDirectory.NONE): CommentViewModel =
        DraftCommentViewModel(draft, currentUser, mentions)

    /**
     * Groups [items] into threads, oldest first. A reply (at any depth) joins its root's thread; a reply whose parent is
     * missing starts a thread of its own. Task drafts and drafts that have been published (their published comment is
     * in the list instead) are left out. [agentName] gives the agent marker of a published comment an agent posted; by default, those agents posted through this IDE.
     * Mentions are named from [mentions], then from the authors of [items] and the current user.
     */
    fun build(
        items: List<ReviewComment>,
        currentUser: User?,
        mentions: MentionDirectory = MentionDirectory.NONE,
        agentName: (EntityId) -> CommentMarker.Agent? = { id -> AgentMadeItems.getInstanceOrNull()?.madeBy(id)?.let { CommentMarker.Agent(it.clientName) } },
    ): List<CommentThreadViewModel> {
        val authors = items.mapNotNull { (it as? ReviewComment.Published)?.comment?.author } + listOfNotNull(currentUser)
        @Suppress("NAME_SHADOWING")
        val mentions = mentions.orElse(MentionDirectory.of(authors.distinct()))
        val entries = items.mapNotNull { item ->
            when (item) {
                is ReviewComment.Published -> Entry(comment(item.comment, mentions, agentName(item.entityId)), item.comment.parentId?.let { EntityId.Comment(item.comment.pullRequest, it) }, item.comment)
                is ReviewComment.Drafted -> item.draft.takeIf { it.kind == DraftKind.COMMENT && !it.isPublished }
                    ?.let { Entry(draft(it, currentUser, mentions), it.parent, null) }
            }
        }
        val published = items.filterIsInstance<ReviewComment.Drafted>().mapNotNull { drafted ->
            drafted.draft.publishedAs?.let { drafted.draft.entityId to it }
        }.toMap<EntityId, EntityId>()
        val byId = entries.associateBy { it.view.id }

        fun parentOf(entry: Entry): Entry? = entry.parent?.let { byId[published[it] ?: it] }

        fun rootOf(entry: Entry): Entry {
            var current = entry
            val seen = HashSet<EntityId>()
            while (seen.add(current.view.id)) current = parentOf(current) ?: return current
            return entry
        }

        val groups = LinkedHashMap<EntityId, MutableList<Entry>>()
        entries.sortedBy { it.view.createdAt }.forEach { entry -> groups.getOrPut(rootOf(entry).view.id) { ArrayList() } += entry }
        return groups.values.map { group ->
            val root = group.first { it.view.id == rootOf(it).view.id }
            val replies = group.filter { it !== root }.map { it.view }
            val rootComment = root.comment
            CommentThreadViewModelImpl(
                root = root.view,
                replies = replies,
                anchor = rootComment?.anchor ?: (root.view as? DraftCommentViewModel)?.draft?.anchor,
                resolution = rootComment?.resolution?.let { ThreadResolution(it.user, it.resolvedOn) },
                isOutdated = rootComment?.outdated == true,
                writtenOn = rootComment?.let { comment ->
                    val source = comment.sourceRevision
                    val destination = comment.destinationRevision
                    if (source != null && destination != null) WrittenOn(source, destination) else null
                },
            )
        }.sortedBy { it.root.createdAt }
    }

    /** A thread of [root] and [replies] (in time order) with the given state, for owners that group comments themselves. */
    fun thread(
        root: CommentViewModel,
        replies: List<CommentViewModel>,
        anchor: CommentAnchor? = null,
        resolution: ThreadResolution? = null,
        isOutdated: Boolean = false,
        writtenOn: WrittenOn? = null,
    ): CommentThreadViewModel = CommentThreadViewModelImpl(root, replies, anchor, resolution, isOutdated, writtenOn)

    private class Entry(val view: CommentViewModel, val parent: EntityId?, val comment: Comment?)
}
