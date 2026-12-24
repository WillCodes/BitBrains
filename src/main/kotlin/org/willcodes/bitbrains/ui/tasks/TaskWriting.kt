package org.willcodes.bitbrains.ui.tasks

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.MentionSource
import org.willcodes.bitbrains.ui.comment.SubmitChoices
import org.willcodes.bitbrains.ui.comment.SubmitMode
import java.time.Instant

/** What a write of a task ended with. The texts of [Failed] are plain text, worded for display. */
internal sealed interface TaskOutcome {
    data object Done : TaskOutcome

    /** Nothing was written: [message] says why, [details] is the technical line, if any. */
    data class Failed(
        val message: String,
        val details: String? = null,
        /** The text from outside the task has now, when saving again replaces it: shown with [message], which says so. */
        val newer: String? = null,
    ) : TaskOutcome

    companion object {
        /** The failure for a data-layer [error], worded by [ErrorText], led by [lead] when given. */
        fun of(error: BitbucketError, lead: String? = null): Failed {
            val message = ErrorText.message(error)
            return Failed(if (lead == null) message else "$lead $message", ErrorText.details(error))
        }
    }
}

/** Where a new task goes: on the pull request itself, or attached to a comment (published, or a comment draft). */
internal sealed interface TaskTarget {
    data object PullRequest : TaskTarget

    /** On the comment [comment]: an [EntityId.Comment], or an [EntityId.Draft] of a comment draft. */
    data class OnComment(val comment: EntityId) : TaskTarget {
        init {
            require(comment is EntityId.Comment || comment is EntityId.Draft) { "Tasks are attached to comments" }
        }
    }
}

/**
 * One task as views show it, published or a local draft. [text] is the task's text as written (from outside when
 * published: show it literally). [author] is who created it (null for a draft: the user, or an agent when
 * [byAgent]). [attachedTo] is the comment it belongs to (published, or a comment draft; a draft parent that has
 * since been published is given as the comment it became), null when it is on the pull request itself. [isCommentDraft]
 * says the row is a comment draft that becomes a task itself, and [posted] that its comment is on Bitbucket already and
 * only has to be made the task. [draft] is, for a draft, the draft as shown here, which publishing it from here is about, and [isCommentGone]
 * says that the comment it was to go on was deleted, so it cannot be published there.
 */
internal data class TaskRow(
    val id: EntityId,
    val text: String,
    val resolved: Boolean,
    val author: User?,
    val createdAt: Instant,
    val attachedTo: EntityId? = null,
    val isDraft: Boolean = false,
    val pending: Boolean = false,
    val byAgent: Boolean = false,
    val resolvedBy: User? = null,
    val isCommentDraft: Boolean = false,
    val posted: Boolean = false,
    val draft: Draft? = null,
    val isCommentGone: Boolean = false,
) {
    init {
        require(id is EntityId.Task || id is EntityId.Draft) { "A task row is a task or a task draft" }
    }
}

/** Identifies an open task editor; editors are kept per pull request outside any view, so their text survives a rebuild. */
internal sealed interface TaskEditorKey {
    /** A new task on [target]. */
    data class New(val target: TaskTarget) : TaskEditorKey

    /**
     * A new text for the task or task draft [task]; [inTriage] for the draft triage view's own editor, which is apart
     * from one opened elsewhere, as only its saving keeps the draft's acceptance.
     */
    data class Edit(val task: EntityId, val inTriage: Boolean = false) : TaskEditorKey
}

/** Where a task editor is in its work. */
internal sealed interface TaskEditorStatus {
    data object Editing : TaskEditorStatus

    /** [text] is being sent ([mode] null for an edit); nothing else is taken meanwhile. */
    data class Sending(val text: String, val mode: SubmitMode?) : TaskEditorStatus

    /** The latest submission failed; the text is kept and [TaskEditorViewModel.retry] sends it again. */
    data class Failed(val failure: TaskOutcome.Failed, val mode: SubmitMode?) : TaskEditorStatus
}

/**
 * The state of one task editor, without Swing. A submission is taken only while nothing is being sent, so a task is
 * never sent twice; on failure the text stays for another try. The editor closes once its text is written.
 */
internal interface TaskEditorViewModel {
    val key: TaskEditorKey

    val text: MutableStateFlow<String>

    /** What completing a mention in the text offers and writes. */
    val mentions: MentionSource

    /** The ways the text can be sent, as for a comment ([SubmitChoices]); empty for an edit that only saves. */
    val modes: List<SubmitMode>

    val status: StateFlow<TaskEditorStatus>

    /** Why the text can be kept but not be posted now ([SubmitMode.POST]), such as another text than the one the user accepted of an agent's draft; or null. */
    val whyNotPost: StateFlow<String?> get() = MutableStateFlow(null)

    /** True while the text is not blank, nothing is being sent and nothing blocks writing. */
    val canSubmit: StateFlow<Boolean>

    /** Sends the text as [mode] (the default when null); false, doing nothing, when it cannot be sent now. */
    fun submit(mode: SubmitMode? = null): Boolean

    /** Sends the text again the way the failed submission did; false when there is no failure to retry. */
    fun retry(): Boolean

    /** True when closing now would lose text the user wrote. */
    val wouldLoseText: Boolean

    /** Closes the editor without sending, dropping its text; nothing while sending. */
    fun close()

    val closed: StateFlow<Boolean>

    /**
     * The view that should take the keyboard focus: the [requestFocus] opener whose request no view has taken yet, or
     * null. The same editor may be shown in several views; only the opener's takes the focus, and only once.
     */
    val focusRequest: StateFlow<Any?>

    /** Asks the view of [opener] (the code that opened or showed the editor) to take the keyboard focus. */
    fun requestFocus(opener: Any)

    /** Takes the pending focus request when it is [opener]'s; true when that view should take the focus now. */
    fun takeFocusRequest(opener: Any): Boolean
}

/** The one-step actions on a task: resolving or reopening it, deleting it, publishing it, and making a comment one. */
internal enum class TaskOperation { TOGGLE, DELETE, PUBLISH, CONVERT }

/**
 * Whether a one-step action on a task runs, and which ([running], so its control can show it), and how the last one
 * failed.
 */
internal data class TaskActionState(
    val busy: Boolean = false,
    val failure: TaskOutcome.Failed? = null,
    val running: TaskOperation? = null,
) {
    companion object {
        val IDLE: TaskActionState = TaskActionState()
    }
}

/** How far the pull request's tasks have loaded. [failure] is the latest load's error, plain text, while it failed. */
internal data class TasksLoad(val loading: Boolean, val loaded: Boolean, val failure: TaskOutcome.Failed? = null)

/**
 * Writing tasks on one pull request, without Swing: its tasks as rows (published and drafts), who may do what, the open
 * editors and the one-step actions with their progress and failures.
 *
 * - Creating, editing, resolving, reopening and deleting go through the session, drafts through the drafts store, and
 *   the session's tasks show the result, as for every view.
 * - Each write is sent once; a failure keeps the text (or the action) for "Try Again". A task changed or deleted
 *   elsewhere meanwhile has the tasks read again.
 * - Bitbucket says nothing about permissions ahead of a write, so controls are offered as Bitbucket allows them in
 *   general (editing and deleting to a task's creator, resolving to everyone) and a refusal is shown as a failure.
 * - While the pull request is merged or declined nothing can be written, with [blockedReason] saying why; drafts can
 *   still be discarded.
 */
internal interface TaskWriting {
    val key: ReviewKey

    /** The session the tasks are read and written through now; a newer session of the pull request takes over. */
    val session: StateFlow<PullRequestSession>

    val currentUser: StateFlow<User?>

    /** Why nothing can be written on the pull request now (it is merged or declined), or null. Plain text. */
    val blockedReason: StateFlow<String?>

    /** Every task of the pull request in creation order: published ones, then drafts in the order written. */
    val tasks: StateFlow<List<TaskRow>>

    val load: StateFlow<TasksLoad>

    /** Has the tasks loaded when they have not been yet; returns at once. */
    fun ensureLoaded()

    /** Reads the tasks again (after a failure), bypassing the response cache. */
    fun reload()

    val editors: StateFlow<Map<TaskEditorKey, TaskEditorViewModel>>

    /** Whether new tasks are saved as drafts unless the user chooses otherwise (the comment setting). */
    val draftsByDefault: Boolean

    fun canCreate(target: TaskTarget): Boolean

    fun canEdit(task: TaskRow): Boolean

    fun canDelete(task: TaskRow): Boolean

    /** Whether the text of [item], a task or a comment, is open in an editor, here or (where a task is a comment) on its comment. */
    fun beingEdited(item: EntityId): Flow<Boolean>

    /** Whether it is now; see [beingEdited]. */
    fun isBeingEdited(item: EntityId): Boolean

    /** Whether [task] can be resolved or reopened here. */
    fun canToggle(task: TaskRow): Boolean

    fun canPublish(task: TaskRow): Boolean

    /** Why [task] cannot be published now (it was rejected, an agent wrote it and it is not accepted, its comment is still a draft, the pull request is closed), or null. */
    fun whyNotPublish(task: TaskRow): String?

    /** The editor of a new task on [target], opened when it is not open yet. */
    fun newTask(target: TaskTarget): TaskEditorViewModel

    /**
     * The editor of [task]'s text, opened with its text when it is not open yet. Saving a draft that was accepted
     * takes the acceptance back, unless [inTriage] (the draft triage view's own editor).
     */
    fun edit(task: TaskRow, inTriage: Boolean = false): TaskEditorViewModel

    /** The open editor of [key], or null. */
    fun editor(key: TaskEditorKey): TaskEditorViewModel? = editors.value[key]

    /** Resolves ([resolved]) or reopens [task]. */
    fun setResolved(task: TaskRow, resolved: Boolean)

    /** Deletes a task or discards a task draft; the caller has confirmed with the user first. */
    fun delete(task: TaskRow)

    /** Publishes the task draft [task] on its own. */
    fun publish(task: TaskRow)

    /** Whether a task is a comment with a flag on the pull request's server, so a comment is made a task itself. */
    val tasksAreComments: Boolean get() = session.value.capabilities.tasksAreComments

    /**
     * Makes the published comment or comment draft [comment] a task ([task]), or a plain comment again; only where
     * [tasksAreComments]. A draft becomes one once it is published. A published comment shows in [tasks] as what it is
     * made at once, and as it was again if that fails; its progress is the [actionState] of [comment].
     */
    fun convert(comment: EntityId, task: Boolean) = Unit

    /** The state of the one-step actions on [task] (a task or task draft id, or a comment being converted). */
    fun actionState(task: EntityId): StateFlow<TaskActionState>

    /**
     * Runs the failed action on [task] again; nothing when none failed. Publishing a draft again takes [shown], the draft
     * as the view shows it now, and posts it only while it still says that; without it, the draft as it was shown the
     * first time.
     */
    fun retry(task: EntityId, shown: Draft? = null)

    /** Forgets the failure shown for [task]. */
    fun dismiss(task: EntityId)

    /** True while a write runs (an editor sending or a one-step action), counted from the click. */
    val running: StateFlow<Boolean>

    /** True when an open editor holds text the user would lose, or is sending. */
    fun holdsText(): Boolean

    /** The task drafts open in an edit editor with changed text, or being saved from one. */
    fun draftsBeingEdited(): Set<DraftId>

    /**
     * The editors holding text whose item is gone, so no view of that item shows them any more: of a new task whose
     * comment is (deleted, or a comment draft discarded), and of a task that is or that is a plain comment again. They
     * are shown where the user can still see the text and close them; nothing can be sent from them.
     */
    val orphaned: StateFlow<Set<TaskEditorKey>>
}
