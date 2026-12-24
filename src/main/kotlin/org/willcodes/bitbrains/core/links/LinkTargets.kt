package org.willcodes.bitbrains.core.links

import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.ReviewTask
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.loaded
import org.willcodes.bitbrains.core.data.stateOf
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PrId

/** The kind of item a link named that no longer exists. */
internal enum class MissingItem {
    PULL_REQUEST,
    COMMENT,
    TASK,
    DRAFT,
    ;

    /** A sentence saying what is missing, for the user, naming the pull request by [number]. */
    @Nls
    fun message(number: Long): String = when (this) {
        PULL_REQUEST -> CoreLinksBundle.message("missing.pull.request", number.toString())
        COMMENT -> CoreLinksBundle.message("missing.comment", number.toString())
        TASK -> CoreLinksBundle.message("missing.task", number.toString())
        DRAFT -> CoreLinksBundle.message("missing.draft", number.toString())
    }
}

/** Where a link leads once its item has been looked up. */
internal sealed interface LinkTarget {
    /** The place for the pull request's tab to show. */
    val place: BitBrainsLink

    /** The item exists (or could not be checked); [place] is where it is shown. */
    data class Found(override val place: BitBrainsLink) : LinkTarget

    /** The item named is gone: [place] is the pull request itself, and [item] says what is missing. */
    data class Missing(val item: MissingItem, override val place: BitBrainsLink) : LinkTarget
}

/** What a draft id points at for the account a link is followed through; see `DraftStore.resolve`. */
internal fun interface DraftTargets {
    /** The published comment or task once published, the draft itself before, or null when unknown or discarded. */
    suspend fun resolve(id: EntityId.Draft): EntityId?
}

/**
 * Turns a link into the place a pull request's tab shows, by reading the pull request's session; reads only.
 *
 * - A comment on a line opens the diff at that line; a comment on a file opens that file; any other comment
 *   (general, or on lines that are outdated) is shown where the conversation is read.
 * - A task opens its comment as above; a task on the pull request itself opens the pull request, where its tasks are
 *   listed. Where tasks are comments, a task is the comment with the same id and opens as that comment.
 * - A draft opens where it is shown: a draft on lines at those lines, a reply or a task where its comment is, a
 *   general comment draft where the conversation is read. A published draft opens the item it became.
 * - An item that no longer exists, a deleted comment or a draft of another account included, gives [LinkTarget.Missing];
 *   so does a pull request already known to be gone (the pull request itself is not waited for).
 * - When a part cannot be read in time (or fails), the link is passed on unchanged, so the view still tries it.
 */
internal object LinkTargets {
    /** How long each part of the session is waited for. */
    const val WAIT_MILLIS: Long = 10_000

    /** Resolves [link] in [session], looking drafts up through [drafts]; parts are waited for at most [waitMillis] each. */
    suspend fun resolve(session: PullRequestSession, link: BitBrainsLink, drafts: DraftTargets, waitMillis: Long = WAIT_MILLIS): LinkTarget =
        Resolution(session, drafts, waitMillis).resolve(link)

    private class Resolution(private val session: PullRequestSession, private val drafts: DraftTargets, private val waitMillis: Long) {
        private val pr: PrId get() = session.id
        private val pullRequest: BitBrainsLink get() = BitBrainsLink.PullRequest(pr)

        suspend fun resolve(link: BitBrainsLink): LinkTarget = when (link) {
            is BitBrainsLink.PullRequest -> pullRequestTarget(link)
            is BitBrainsLink.FilePosition -> LinkTarget.Found(link)
            is BitBrainsLink.Item -> when (val id = link.id) {
                is EntityId.PullRequest -> pullRequestTarget(BitBrainsLink.PullRequest(id.pr))
                is EntityId.Comment -> comment(id, MissingItem.COMMENT)
                is EntityId.Task -> task(id, MissingItem.TASK)
                is EntityId.Draft -> draft(id)
            }
        }

        /** The pull request itself is not waited for: its tab reads it and shows a failure to read it on its own. */
        private fun pullRequestTarget(link: BitBrainsLink.PullRequest): LinkTarget {
            val state = session.details.value
            return if (state is LoadingState.Failed && state.lastValue == null && state.error is BitbucketError.NotFound) {
                LinkTarget.Missing(MissingItem.PULL_REQUEST, link)
            } else {
                LinkTarget.Found(link)
            }
        }

        private suspend fun comment(id: EntityId.Comment, missing: MissingItem): LinkTarget {
            val items = comments() ?: return LinkTarget.Found(BitBrainsLink.Item(id))
            val published = publishedComments(items)
            val comment = published[id.commentId]?.takeUnless { it.deleted } ?: return LinkTarget.Missing(missing, pullRequest)
            return LinkTarget.Found(placeOf(comment, published) ?: BitBrainsLink.Item(id))
        }

        private suspend fun task(id: EntityId.Task, missing: MissingItem): LinkTarget {
            if (session.capabilities.tasksAreComments) return comment(EntityId.Comment(pr, id.taskId), missing)
            val tasks = settled(SessionPart.TASKS).lastValue as? List<*> ?: return LinkTarget.Found(BitBrainsLink.Item(id))
            val task = tasks.firstNotNullOfOrNull { (it as? ReviewTask.Published)?.task?.takeIf { t -> t.id == id.taskId } }
                ?: return LinkTarget.Missing(missing, pullRequest)
            val commentId = task.commentId ?: return LinkTarget.Found(pullRequest)
            return when (val target = comment(EntityId.Comment(pr, commentId), MissingItem.COMMENT)) {
                is LinkTarget.Found -> target
                // The task is still listed with the pull request even when its comment went.
                is LinkTarget.Missing -> LinkTarget.Found(pullRequest)
            }
        }

        private suspend fun draft(id: EntityId.Draft): LinkTarget = when (val now = drafts.resolve(id)) {
            null -> LinkTarget.Missing(MissingItem.DRAFT, pullRequest)
            is EntityId.Comment -> comment(now, MissingItem.COMMENT)
            is EntityId.Task -> task(now, MissingItem.TASK)
            is EntityId.Draft -> LinkTarget.Found(draftPlace(now, mutableSetOf()) ?: BitBrainsLink.Item(id))
            is EntityId.PullRequest -> LinkTarget.Found(pullRequest)
        }

        /** Where the unpublished draft [id] is shown; null when it is not among the session's drafts. */
        private suspend fun draftPlace(id: EntityId.Draft, seen: MutableSet<EntityId.Draft>): BitBrainsLink? {
            if (!seen.add(id)) return null
            val draft = findDraft(id) ?: return null
            draft.anchor?.let { return BitBrainsLink.FilePosition(pr, it.path, it.lines.start, it.side) }
            return when (val parent = draft.parent) {
                is EntityId.Comment -> (comment(parent, MissingItem.COMMENT) as? LinkTarget.Found)?.place ?: BitBrainsLink.Item(id)
                is EntityId.Draft -> when (val parentNow = drafts.resolve(parent)) {
                    is EntityId.Comment -> (comment(parentNow, MissingItem.COMMENT) as? LinkTarget.Found)?.place ?: BitBrainsLink.Item(id)
                    is EntityId.Draft -> draftPlace(parentNow, seen) ?: BitBrainsLink.Item(id)
                    else -> BitBrainsLink.Item(id)
                }
                else -> if (draft.kind == DraftKind.TASK) pullRequest else BitBrainsLink.Item(id)
            }
        }

        private suspend fun findDraft(id: EntityId.Draft): Draft? {
            comments()?.firstNotNullOfOrNull { (it as? ReviewComment.Drafted)?.draft?.takeIf { d -> d.entityId == id } }?.let { return it }
            val tasks = settled(SessionPart.TASKS).lastValue as? List<*> ?: return null
            return tasks.firstNotNullOfOrNull { (it as? ReviewTask.Drafted)?.draft?.takeIf { d -> d.entityId == id } }
        }

        private suspend fun comments(): List<ReviewComment>? {
            settled(SessionPart.COMMENTS)
            return session.comments.value.lastValue
        }

        /** The state of [part] once it has loaded, or as it stands when that takes longer than allowed. */
        private suspend fun settled(part: SessionPart): LoadingState<*> {
            withTimeoutOrNull(waitMillis) { session.loaded(part) }
            return session.stateOf(part).value
        }

        private fun publishedComments(items: List<ReviewComment>): Map<Long, Comment> =
            items.mapNotNull { (it as? ReviewComment.Published)?.comment }.associateBy { it.id }

        /** The diff place of [comment]'s thread: its root's lines (when current) or file; null for any other thread. */
        private fun placeOf(comment: Comment, byId: Map<Long, Comment>): BitBrainsLink? {
            var root = comment
            val seen = HashSet<Long>()
            while (root.anchor == null && root.filePath == null && seen.add(root.id)) root = root.parentId?.let(byId::get) ?: break
            val anchor = root.anchor
            return when {
                anchor != null && !root.outdated -> BitBrainsLink.FilePosition(pr, anchor.path, anchor.lines.start, anchor.side)
                anchor == null && root.filePath != null -> root.filePath?.let { BitBrainsLink.FilePosition(pr, it) }
                else -> null
            }
        }
    }
}
