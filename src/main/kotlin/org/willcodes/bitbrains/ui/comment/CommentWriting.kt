package org.willcodes.bitbrains.ui.comment

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User

/**
 * The session writes go through: the one the pull request's views show now ([session]), and a way to run a write with
 * the current session held for its duration, so a view closing meanwhile does not end it.
 */
internal interface SessionAccess {
    val session: StateFlow<PullRequestSession>

    /** Runs [block] with the current session held. */
    suspend fun <T> withSession(block: suspend (PullRequestSession) -> T): T
}

/**
 * Identifies an open comment editor. Editors are kept per pull request outside any view, so a view rebuilt (after a live
 * update, a new session or a new diff viewer) shows the same editor with its text.
 */
internal sealed interface EditorKey {
    /** A reply to the thread [thread]. */
    data class Reply(val thread: EntityId) : EditorKey

    /**
     * A new text for the comment or draft [comment]; [inTriage] for the draft triage view's own editor, which is apart
     * from one opened elsewhere, as only its saving keeps the draft's acceptance.
     */
    data class Edit(val comment: EntityId, val inTriage: Boolean = false) : EditorKey

    /** A new comment on the pull request itself. */
    data object NewGeneral : EditorKey

    /** A new comment on [anchor]'s lines. */
    data class NewInline(val anchor: CommentAnchor) : EditorKey
}

/**
 * Whether a one-step action on a comment or thread (delete, resolve, publish) runs, and which ([running], so its control
 * can show it), and how the last one failed.
 */
internal data class CommentActionState(
    val busy: Boolean = false,
    val failure: WriteOutcome.Failed? = null,
    val running: CommentOperation? = null,
) {
    companion object {
        val IDLE: CommentActionState = CommentActionState()
    }
}

/** A one-step action on a comment or thread, kept so a failed one can be tried again. */
internal sealed interface CommentAction {
    val target: EntityId

    /** What the user asked for. */
    val operation: CommentOperation

    data class Delete(override val target: EntityId) : CommentAction {
        override val operation: CommentOperation get() = CommentOperation.DELETE
    }

    data class Resolve(override val target: EntityId, val resolved: Boolean) : CommentAction {
        override val operation: CommentOperation get() = if (resolved) CommentOperation.RESOLVE else CommentOperation.REOPEN
    }

    /** Making a comment that was posted to be a task one, which could not be done along with posting it. */
    data class MakeTask(override val target: EntityId) : CommentAction {
        override val operation: CommentOperation get() = CommentOperation.ADD_TASK
    }

    /** Publishes the draft [target] as it was shown, [shown], and only while it still says that. */
    data class Publish(override val target: EntityId, val shown: Draft) : CommentAction {
        override val operation: CommentOperation get() = CommentOperation.PUBLISH
    }
}

/**
 * Writing comments on one pull request through one session, without Swing: who may do what, the open editors (kept by
 * [EditorKey], so their text survives views rebuilt by live updates), and the one-step actions with their progress and
 * failures. Posting goes through the session, drafts through the drafts store; the session's comments flow shows
 * the result, as for every view. Every failure is plain text with a way to try again; a comment changed or deleted
 * elsewhere meanwhile has its thread read again, and an edit keeps the user's text.
 */
internal interface CommentWriting {
    val key: ReviewKey

    /** The signed-in user, or null while unknown. */
    val currentUser: StateFlow<User?>

    /** Why nothing can be written on the pull request now (it is merged or declined), or null. Plain text. */
    val blockedReason: StateFlow<String?>

    /** The editors open now. */
    val editors: StateFlow<Map<EditorKey, CommentEditorViewModel>>

    /**
     * The edit editors holding changed text whose comment or draft is gone, so no comment view shows them any more. They
     * say so, can send nothing, and are shown where the user can still see the text and close them
     * ([CommentComponents.orphanedEditors]).
     */
    val orphaned: StateFlow<Set<EditorKey>> get() = MutableStateFlow(emptySet())

    /** Whether new comments are saved as drafts unless the user chooses otherwise (the setting). */
    val draftsByDefault: Boolean

    fun canReply(thread: CommentThreadViewModel): Boolean

    fun canEdit(comment: CommentViewModel): Boolean

    fun canDelete(comment: CommentViewModel): Boolean

    /** Whether the text of [item] is open in an editor, here or in the task list. */
    fun beingEdited(item: EntityId): Flow<Boolean>

    /** Whether threads can be resolved on the pull request's server at all; where not, no control for it is shown. */
    val resolvesThreads: Boolean get() = true

    fun canResolve(thread: CommentThreadViewModel): Boolean

    /** True for a local draft that can be published on its own now; see [whyNotPublish]. */
    fun canPublish(comment: CommentViewModel): Boolean

    /** Why the draft [comment] cannot be published now (it was rejected, an agent wrote it and it is not accepted, it is being edited, the pull request is closed), or null. */
    fun whyNotPublish(comment: CommentViewModel): String?

    /** The reply editor of [thread], opened when it is not open yet. */
    fun reply(thread: CommentThreadViewModel): CommentEditorViewModel

    /**
     * The editor of [comment]'s text, opened with its text when it is not open yet. Saving a draft that was accepted
     * takes the acceptance back, unless [inTriage] (the draft triage view's own editor).
     */
    fun edit(comment: CommentViewModel, inTriage: Boolean = false): CommentEditorViewModel

    /** The editor of a new comment on the pull request, opened when it is not open yet. */
    fun newGeneral(): CommentEditorViewModel

    /**
     * The editor of a new comment on [anchor]'s lines of the text the user saw: read at source commit [baseCommit] and,
     * for the old side, against destination commit [destination]. Opened when it is not open yet. A post is refused,
     * keeping the text, when the pull request no longer has those commits once its details are read again. A posted
     * comment is listed in [posted] until [forgetPosted]; [onDrafted] gets the draft once one is saved. On the new
     * side, [commentedLines] gives the anchor's lines as they read now (separated by `\n`), and the editor offers to
     * insert a code suggestion prefilled with them; it is read when the user asks for one, and the editor that opens
     * first keeps it.
     */
    fun newInline(
        anchor: CommentAnchor,
        baseCommit: String,
        destination: String?,
        onDrafted: (EntityId.Draft) -> Unit = {},
        commentedLines: (() -> String?)? = null,
    ): CommentEditorViewModel

    /** Inline comments posted from an editor here, with their lines, until a view says it shows them ([forgetPosted]). */
    val posted: StateFlow<Map<EntityId, CommentAnchor>>

    /** Stops listing [ids] in [posted]: a view shows their threads now. */
    fun forgetPosted(ids: Set<EntityId>)

    /** True while a write runs: an editor sending or a one-step action. */
    val running: StateFlow<Boolean>

    /** True when an open editor holds text the user would lose, or is sending. */
    fun holdsText(): Boolean

    /** The open editor of [key], or null. */
    fun editor(key: EditorKey): CommentEditorViewModel? = editors.value[key]

    /** Deletes a published comment or discards a draft; the caller has confirmed with the user first. */
    fun delete(comment: CommentViewModel)

    /** Resolves ([resolved]) or reopens [thread]. */
    fun resolve(thread: CommentThreadViewModel, resolved: Boolean)

    /** Publishes the local draft [comment] on its own. */
    fun publish(comment: CommentViewModel)

    /** The state of the one-step actions on [target] (a comment, draft or thread id). */
    fun actionState(target: EntityId): StateFlow<CommentActionState>

    /**
     * Runs the failed action on [target] again; nothing when none failed. Publishing a draft again takes [shown], the
     * draft as the view shows it now, and posts it only while it still says that; without it, the draft as it was shown
     * the first time.
     */
    fun retry(target: EntityId, shown: Draft? = null)

    /** Forgets the failure shown for [target]. */
    fun dismiss(target: EntityId)

}
