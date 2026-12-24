package org.willcodes.bitbrains.ui.review

import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.LineRange
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.comment.CommentEditorViewModel
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.tasks.TaskEditorViewModel

/** Whose drafts the triage view shows. */
internal enum class TriageFilter {
    /** Drafts the user wrote in the IDE. */
    MINE,

    /** Drafts an AI agent wrote through the agent tools. */
    AGENT,

    BOTH,
    ;

    fun accepts(draft: Draft): Boolean = when (this) {
        MINE -> !draft.isByAgent
        AGENT -> draft.isByAgent
        BOTH -> true
    }
}

/** Where a draft goes once published. Paths and comment text come from outside: show them literally. */
internal sealed interface DraftPlace {
    /** On the pull request itself. */
    data object PullRequest : DraftPlace

    /** On [lines] of the file [path], on the [side] of the diff. */
    data class Lines(val path: String, val lines: LineRange, val side: DiffSide) : DraftPlace

    /**
     * A reply in the thread of [comment] (published, or a comment draft when [isDraft]); [firstLine] is the start of
     * that comment's text as one line of plain text, null while unknown; [path] and [line] say where its thread is,
     * when on a file.
     */
    data class Reply(val comment: EntityId, val firstLine: String?, val isDraft: Boolean, val path: String? = null, val line: Int? = null) : DraftPlace

    /** A task on the comment [comment]; the other fields as for [Reply]. */
    data class OnComment(val comment: EntityId, val firstLine: String?, val isDraft: Boolean, val path: String? = null, val line: Int? = null) : DraftPlace
}

/** Why a draft cannot go where it was written for any more. */
internal enum class NotPlaceableReason {
    /** The lines it is on were changed or removed by a later commit. */
    LINES_GONE,

    /** The comment it replies to, or the task is on, was deleted. */
    COMMENT_GONE,
}

/** A change to one draft from the triage view, kept when it fails so it can be tried again. */
internal enum class TriageActionKind { ACCEPT, REJECT, UNMARK, PUBLISH, DISCARD, MOVE }

/** Where a draft stands. Texts are plain text, worded for display. */
internal sealed interface DraftCondition {
    /** It can go where it was written for; [moved] when it was moved to follow a later commit. */
    data class Placed(val moved: Boolean = false) : DraftCondition

    /** It cannot go where it was written for, for [reason]. */
    data class NotPlaceable(val reason: NotPlaceableReason) : DraftCondition

    /** It is being posted on Bitbucket, from here or by publishing several. */
    data object BeingPublished : DraftCondition

    /** [action] on it runs now. */
    data class Busy(val action: TriageActionKind) : DraftCondition

    /** [action] on it failed with [message] ([details] for a tooltip); nothing was lost, and it can be tried again. */
    data class Failed(val action: TriageActionKind, val message: String, val details: String? = null) : DraftCondition
}

/**
 * One unsent draft as the triage view shows it: [text] is its text from outside, to be shown literally (an agent's
 * text is untrusted); [beingEdited] when an editor of its text is open here or in another view of the pull request.
 */
internal data class TriageItem(
    val draft: Draft,
    val place: DraftPlace,
    val text: String,
    val condition: DraftCondition,
    val beingEdited: Boolean = false,
    /** Why it cannot be published on its own now, plain text; null when it can. */
    val whyNotPublish: String? = null,
    /** Why it cannot go where it was written for, also while [condition] reports something else; null when it can. */
    val notPlaceable: NotPlaceableReason? = null,
    /** Why it cannot be posted on the pull request itself now, plain text; null when it can, or while it is not offered. */
    val whyNotMove: String? = null,
    /** The lines its code is shown against: its own, or those of the thread it replies in or is a task on; null for none. */
    val codeAnchor: CommentAnchor? = null,
    /** The commit [codeAnchor] is on, when known; null for the pull request's latest source commit. */
    val codeRevision: String? = null,
    /** True when publishing it failed because its lines cannot be checked against the latest changes, now or later. */
    val isUncheckable: Boolean = false,
    /** Why the change that failed on it ([DraftCondition.Failed]) cannot be tried again now, plain text; null when it can, or none failed. */
    val whyNotRetry: String? = null,
) {
    val id: DraftId get() = draft.id
    val kind: DraftKind get() = draft.kind
    val triage: TriageState get() = draft.triage
    val isByAgent: Boolean get() = draft.isByAgent

    /** Whether it can be selected, to publish or discard it with others: not a rejected one. */
    val isSelectable: Boolean get() = triage != TriageState.REJECTED

    /** How many lines it is on, as far as its texts tell them apart: one, or more. */
    val lineCount: Int get() = lineCountOf(draft)

    /** True when it is offered to be posted on the pull request itself, as it cannot go where it was written for. */
    val canMoveToPullRequest: Boolean get() = notPlaceable != null || isUncheckable

    companion object {
        /** 1 for a draft on one line of a file, 2 for one on several. */
        fun lineCountOf(draft: Draft): Int = if (draft.anchor?.lines?.isSingleLine == false) 2 else 1
    }
}

/** How many drafts of each kind the triage view counts, over the drafts it shows. */
internal data class TriageCounts(val shown: Int, val accepted: Int, val rejected: Int, val unreviewed: Int, val notPlaceable: Int)

/** What the triage view shows. */
internal sealed interface TriageContent {
    /** The drafts are being read. */
    data object Loading : TriageContent

    /** The drafts could not be read: [message] (plain text), [details] for a tooltip; reading again may work. */
    data class Failed(val message: String, val details: String? = null) : TriageContent

    /**
     * The drafts the filter lets through, in the order they were written; [total] counts every unsent draft of the pull
     * request, so an empty [items] tells "no drafts" (total 0) from "none by these authors". [accepted] are the
     * accepted drafts that can be published now, whatever the filter shows: those [DraftTriageViewModel.publishAccepted]
     * publishes; [leftOut] says how many other accepted ones cannot, and why. [anyByAgent] is
     * true when an agent wrote any of the unsent drafts, shown or not.
     */
    data class Shown(val items: List<TriageItem>, val total: Int, val counts: TriageCounts, val accepted: List<Draft> = emptyList(), val anyByAgent: Boolean = false, val leftOut: Map<LeftOutReason, Int> = emptyMap()) : TriageContent {
        val acceptedTotal: Int get() = accepted.size
    }
}

/** Why an accepted draft is left out when the accepted ones are published. */
internal enum class LeftOutReason {
    LINES_GONE,
    COMMENT_GONE,

    /** Its lines cannot be compared with the latest changes. */
    UNCHECKABLE,
    BEING_EDITED,

    /** It replies to a draft that is not published with it. */
    REPLIES_TO_KEPT,
}

/** The code a draft is on, as far as the triage view shows it. */
internal sealed interface DraftCode {
    /** The draft is not on lines of a file. */
    data object None : DraftCode

    data object Loading : DraftCode

    /**
     * [lines] of the file from line [firstLine] on, as the draft was written on them; [marked] are the draft's own lines.
     * The text is from outside: show it literally.
     */
    data class Shown(val path: String, val side: DiffSide, val firstLine: Int, val lines: List<String>, val marked: LineRange) : DraftCode

    /** The code cannot be shown, for [reason] (plain text). */
    data class Unavailable(val reason: String) : DraftCode

    /** Reading the code failed with [message] (plain text); reading again may work. */
    data class Failed(val message: String, val details: String? = null) : DraftCode
}

/** The editor open on a draft's text: a comment editor, or a task editor. */
internal sealed interface TriageEditor {
    data class Comment(val editor: CommentEditorViewModel) : TriageEditor

    data class Task(val editor: TaskEditorViewModel) : TriageEditor
}

/**
 * Triaging the unsent drafts of one pull request, without Swing: every draft (comments, replies and tasks, by the user
 * or an agent) with where it goes, its text and where it stands, stepped through one at a time against its code.
 *
 * - Per draft: accept (keep for publishing), reject, edit, discard (the caller asks first), publish it alone (not a
 *   rejected one, nor an agent's that is not accepted), post it on the pull request itself when it cannot go where it was written for, and jump to its place. Each change is made once;
 *   a second request while one runs on the same draft does nothing. A failure is kept on the draft with
 *   [retry] until [dismiss], and nothing is lost.
 * - What is accepted, rejected or published is given as the view last showed it: when the draft says something else by
 *   then, nothing is done and that is kept on it as a failure, so nobody accepts or posts what they did not see.
 * - Several at once: select, then publish or discard the selected (a draft that changes is no longer selected); [publishAccepted] publishes the accepted drafts shown.
 *   They run as the pull request's one publishing or discarding at a time, which the review bar also shows.
 * - Live: follows the drafts store, the editors open in every view of the pull request, and the session (a closed pull
 *   request blocks publishing and editing; deleted comments make their replies unplaceable).
 */
internal interface DraftTriageViewModel {
    val key: ReviewKey

    val content: StateFlow<TriageContent>

    /** The names of the people of the pull request, for mentions in the drafts' texts. */
    val mentions: StateFlow<MentionDirectory>

    val filter: StateFlow<TriageFilter>

    fun setFilter(filter: TriageFilter)

    /** The draft shown now, stepped through with [next] and [previous]; null while none is shown. */
    val current: StateFlow<DraftId?>

    /** Shows [id]; nothing when it is not among the drafts shown. */
    fun show(id: DraftId)

    /** Shows the next draft; false at the last. */
    fun next(): Boolean

    /** Shows the previous draft; false at the first. */
    fun previous(): Boolean

    /** The code of the draft shown now. */
    val code: StateFlow<DraftCode>

    /** Reads the code of the draft shown now again, after a failure. */
    fun readCodeAgain()

    /** The editor open on the text of the draft shown now, or null. */
    val editor: StateFlow<TriageEditor?>

    /** The drafts selected among those shown, each only while it says what it said when it was selected and is not rejected. */
    val selected: StateFlow<Set<DraftId>>

    /**
     * How many drafts were taken out of the selection because they changed after they were selected; told until the
     * selection is changed or [dismissResult].
     */
    val unselectedAsChanged: StateFlow<Int>

    /** Selects or unselects [shown], the draft as the view showed it; a rejected one is not selected. */
    fun setSelected(shown: Draft, selected: Boolean)

    /** Selects or unselects the drafts [shown], as the view showed them, except rejected ones; the others stay as they are. */
    fun selectAll(shown: List<Draft>, selected: Boolean)

    /** Why nothing can be published or edited now (the pull request is closed), plain text; null when it can. */
    val blockedReason: StateFlow<String?>

    /** Why the drafts cannot be changed now (they cannot be saved, or another IDE window has them), plain text; or null. */
    val storeNotice: StateFlow<String?>

    /**
     * Where the changed text of a draft edited in this view is kept when the draft is gone (published or discarded
     * elsewhere), plain text; null while there is none, also once the user has closed what was kept.
     */
    val keptEditNotice: StateFlow<String?>

    /** Publishing or discarding several at once, as the review bar shows it. */
    val publishState: StateFlow<PublishAllState>

    val discardState: StateFlow<DiscardAllState>

    /** Marks [shown] accepted, kept for publishing; the draft after it is shown when it was the one shown, but not after one that is left to be posted on the pull request itself ([TriageItem.canMoveToPullRequest]). */
    fun accept(shown: Draft): Boolean

    /** Marks [shown] rejected, left out of publishing; the draft after it is shown when it was the one shown. */
    fun reject(shown: Draft): Boolean

    /** Takes the accepted or rejected mark off [shown]. */
    fun unmark(shown: Draft): Boolean

    /** Opens the editor of [id]'s text (shared with the other views of the pull request); null when it cannot be edited. */
    fun edit(id: DraftId): TriageEditor?

    /** Discards [id]; the caller has asked the user first. */
    fun discard(id: DraftId): Boolean

    /** Publishes [shown] on its own. */
    fun publish(shown: Draft): Boolean

    /**
     * Posts [shown], which cannot go where it was written for, on the pull request itself. When only the posting fails, it
     * stays a draft of the pull request itself, which [retry] publishes.
     */
    fun moveToPullRequest(shown: Draft): Boolean

    /**
     * Has the pull request read again from Bitbucket, so drafts whose lines a push changed show that without waiting for
     * anything else to notice; returns at once. For when the view comes in front of the user.
     */
    fun readPullRequestAgain()

    /** Runs the failed change of [shown] again, on what it says now; false when it may not be made now ([TriageItem.whyNotRetry]). */
    fun retry(shown: Draft): Boolean

    /** Forgets the failure shown on [id]. */
    fun dismiss(id: DraftId)

    /** The place [id] is shown at in the review; null when it is on the pull request itself, or not among the drafts. */
    fun jumpTarget(id: DraftId): BitBrainsLink?

    /** Opens [id]'s place in the review. */
    fun jump(id: DraftId)

    /** [id]'s text as written, to copy; null when it is not among the drafts. */
    fun textOf(id: DraftId): String?

    /**
     * Publishes the selected drafts among [shown], the drafts listed, each only while it says what it said when it was
     * selected; an agent's that the user has not accepted is left out and counted. False when none is selected or it
     * cannot start now.
     */
    fun publishSelected(shown: List<Draft>): Boolean

    /** Discards the selected drafts (the caller has asked first); false when none is selected or it cannot start now. */
    fun discardSelected(): Boolean

    /**
     * Discards the drafts of [shown] that were rejected and still are, saying what they said (the caller has asked first);
     * false when there are none or it cannot start now.
     */
    fun discardRejected(shown: List<Draft>): Boolean

    /**
     * Publishes the accepted drafts among [shown] ([TriageContent.Shown.accepted]), each only while it still is accepted;
     * false when there are none or it cannot start now.
     */
    fun publishAccepted(shown: List<Draft>): Boolean

    /** Publishes again what stopped at a failure. */
    fun resumePublishing(): Boolean

    /** A view has shown the current result of publishing several, so it need not be kept for another view. */
    fun resultShown()

    /** Clears a finished or failed result of publishing or discarding several. */
    fun dismissResult()

    /** Reads the drafts again after they could not be read. */
    fun reload()
}
