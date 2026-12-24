package org.willcodes.bitbrains.ui.review

import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.draftsOnGoneComments
import org.willcodes.bitbrains.core.drafts.PublishFailure
import org.willcodes.bitbrains.core.drafts.AnchorStatus
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftPublisher
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.drafts.SetAsideDraftFile
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ReviewVerdict

/** Where publishing all drafts of a pull request stands. */
internal sealed interface PublishAllState {
    /** Nothing running, nothing to report. */
    data object Idle : PublishAllState

    /**
     * [done] of [total] drafts posted so far; the verdict, if any, comes after the last. [current] is the draft being
     * posted now, when one is.
     */
    data class Publishing(val done: Int, val total: Int, val current: DraftId? = null) : PublishAllState

    /**
     * Stopped at [failed], whose publish failed with [message] (plain text; [details] for a tooltip). The [published]
     * drafts before it are posted; it and the rest are kept as drafts, and publishing again resumes from it. With
     * [verdictFailed], every draft was posted and only the verdict failed. [selection] is the drafts asked for, as they
     * were shown then, when only some were ([ReviewDrafts.publishSelected]), so resuming publishes those again
     * ([Publishable.toResume]), not all; null for all. [elsewhere] of the published drafts are comments that ended up on
     * another commit than the one the user saw. [isUncheckable] when the lines of [failed] cannot be checked, now or later.
     * [outcome] is what is known of [failed] itself. [published] is null when an error nobody expected ended it all: then
     * how many were posted is not claimed.
     */
    data class Failed(
        val published: Int?,
        val failed: EntityId.Draft?,
        val message: String,
        val details: String? = null,
        val verdictFailed: Boolean = false,
        val selection: List<Draft>? = null,
        val elsewhere: Int = 0,
        val isUncheckable: Boolean = false,
        val outcome: PublishFailure = PublishFailure.NOT_PUBLISHED,
    ) : PublishAllState {
        /** What the user is told of it, plain text. */
        fun text(): String {
            val before = published?.takeIf { it > 0 }?.let { UiReviewBundle.message("review.publish.done", it) }
            val whole = when {
                published == null -> listOf(message)
                verdictFailed -> listOf(before, UiReviewBundle.message("review.publish.verdict.failed", message))
                outcome == PublishFailure.UNKNOWN -> listOf(before, UiReviewBundle.message("review.publish.unknown"), message)
                outcome == PublishFailure.NOT_A_TASK -> listOf(before, UiReviewBundle.message("review.publish.not.task"), message)
                else -> listOf(UiReviewBundle.message("review.publish.failed", published, message))
            }
            return (whole + elsewhereText(elsewhere)).filterNotNull().joinToString(". ") { it.removeSuffix(".") }
        }
    }

    /**
     * Every draft that could be was posted: [published] of them; [kept] were left as drafts (see [Publishable]). With
     * [verdictSkipped], a verdict was asked for but not applied, because drafts that should be published first are
     * still there (ones whose lines must be chosen again, ones replying to them, ones added meanwhile, or [changed]
     * ones). Of the kept, [changed] were held back because they were no longer what the user had been shown, or no longer
     * accepted; [notAccepted] were left out because an agent wrote them and the user has not accepted them; [lostLines]
     * were held back because the lines they were written for are gone, [lostMeanwhile] of them found so only while
     * publishing; [behind] because Bitbucket has not brought the pull request up to its branch yet, and [unlisted] because
     * Bitbucket did not list all comments, and the ones they belong to are not among those it did. [elsewhere] of the
     * published ones are comments that ended up on another commit than the one the user saw.
     */
    data class Finished(
        val published: Int,
        val kept: Int,
        val verdictSkipped: Boolean = false,
        val changed: Int = 0,
        val notAccepted: Int = 0,
        val lostLines: Int = 0,
        val lostMeanwhile: Int = 0,
        val behind: Int = 0,
        val elsewhere: Int = 0,
        val unlisted: Int = 0,
    ) : PublishAllState {
        /**
         * What the user is told of it, plain text: how many were published, how many are kept for reasons [keptMessage]
         * (the key of a message taking both counts) names, and how many were held back or left out for each other reason.
         */
        fun text(keptMessage: String): String {
            val others = kept - changed - notAccepted - lostLines - behind - unlisted
            return listOfNotNull(
                when {
                    published == 0 && kept == 0 && !verdictSkipped -> UiReviewBundle.message("review.publish.done.nothing")
                    verdictSkipped && published > 0 && kept > 0 -> UiReviewBundle.message("review.publish.done.and.kept", published, kept)
                    verdictSkipped || others <= 0 -> UiReviewBundle.message("review.publish.done", published)
                    else -> UiReviewBundle.message(keptMessage, published, others)
                },
                if (verdictSkipped) UiReviewBundle.message("review.publish.done.verdict.skipped") else null,
                changed.takeIf { it > 0 }?.let { UiReviewBundle.message("review.publish.done.changed", it) },
                notAccepted.takeIf { it > 0 }?.let { UiReviewBundle.message("review.publish.done.not.accepted", it) },
                linesText(),
            ).joinToString(". ")
        }

        /**
         * What is told of the drafts whose lines are gone, could not be checked yet, or are not where the user saw them, and
         * of those whose comment could not be found; null for none.
         */
        fun linesText(): String? = listOfNotNull(
            lostLines.takeIf { it > 0 }?.let { UiReviewBundle.message("review.publish.done.lost.lines", it) },
            behind.takeIf { it > 0 }?.let { UiReviewBundle.message("review.publish.done.behind", it) },
            unlisted.takeIf { it > 0 }?.let { UiReviewBundle.message("review.publish.done.unlisted", it) },
            elsewhereText(elsewhere),
        ).takeIf { it.isNotEmpty() }?.joinToString(". ")

        /** Whether [linesText] says something that was not known before publishing. */
        val hasNewsOfLines: Boolean get() = lostMeanwhile > 0 || behind > 0 || elsewhere > 0 || unlisted > 0
    }

    companion object {
        /** What is told of [count] comments posted that ended up on another commit than the one the user saw; null for none. */
        fun elsewhereText(count: Int): String? = count.takeIf { it > 0 }?.let { UiReviewBundle.message("review.publish.done.elsewhere", it) }
    }
}

/** Where discarding all drafts stands. */
internal sealed interface DiscardAllState {
    data object Idle : DiscardAllState

    data object Discarding : DiscardAllState

    /** [kept] drafts could not be discarded (being published, or their store refuses changes), for [message]. */
    data class Incomplete(val kept: Int, val message: String) : DiscardAllState
}

/** Where restoring or discarding a set-aside draft file stands. */
internal data class SetAsideActionState(val busy: Boolean = false, val message: String? = null, val failed: Boolean = false)

/**
 * The drafts of one pull request as a whole, without Swing: how many there are, publishing them all (one at a time, in
 * the order they were written with replies after what they reply to, stopping at the first failure, so the rest are kept and publishing again resumes),
 * discarding them all, and the draft files set aside that the user can restore or discard.
 *
 * Publishing all takes a [ReviewVerdict]: with one other than NONE it is applied after every draft was posted, so a
 * review can end with approve or request changes; nothing here offers one yet.
 */
internal interface ReviewDrafts {
    val key: ReviewKey

    /** The pull request's unpublished drafts, in the order they were written. */
    val drafts: StateFlow<List<Draft>>

    /** Why nothing can be published now (the pull request is closed), plain text; null when it can. */
    val blockedReason: StateFlow<String?>

    val publishState: StateFlow<PublishAllState>

    val discardState: StateFlow<DiscardAllState>

    /**
     * Posts every publishable draft (see [Publishable]) of [shown], the drafts as the user was shown them, one at a time,
     * each only while it still is what was shown ([DraftPublisher.publishShown]): one that changed since is held back
     * and counted ([PublishAllState.Finished.changed]), and so is one whose lines turn out to be gone, or whose comment Bitbucket did not list ([PublishAllState.Finished.unlisted]); the rest go on. A draft that is not among [shown] is never posted, nor is one an
     * agent wrote that was not accepted when shown. Then applies [verdict] when it is not NONE, every
     * draft was posted, none was held back for having changed and, read again from the store, nothing is left that should
     * be published first (drafts rejected
     * while triaging, and an agent's not accepted, do not count); otherwise the verdict is skipped ([PublishAllState.Finished.verdictSkipped]). A draft
     * open in an editor with changed text is left as it is and counted as kept. Returns false, doing nothing, while
     * publishing or discarding runs or when blocked; otherwise the state is [PublishAllState.Publishing] on return.
     */
    fun publishAll(shown: List<Draft>, verdict: ReviewVerdict = ReviewVerdict.NONE): Boolean

    /**
     * Posts the drafts [shown] the way [publishAll] posts every draft: one at a time, in the order written with replies
     * after what they reply to, each only while it is what was shown, stopping at the first failure with the rest kept
     * ([PublishAllState.Failed.selection] says which were asked for, so resuming posts those again). A draft an agent
     * wrote that was not accepted when shown is left out and counted, as by [publishAll]. Of [shown], drafts rejected while triaging (the user
     * clears the mark to publish one), drafts that cannot be placed (lines to choose again, or a reply or task on a
     * comment that was deleted), drafts open in an editor with changed text and replies to a draft that is neither
     * asked for nor published are left as they are and counted as kept. Returns false, doing nothing, for no drafts,
     * while publishing or discarding runs, or when blocked.
     */
    fun publishSelected(shown: List<Draft>): Boolean = false

    /**
     * Publishes again what stopped at a failure, with the drafts shown [now]: the drafts chosen then
     * ([Publishable.toResume]), or every draft when none were chosen. Returns false, doing nothing, when nothing stopped
     * at a draft or publishing cannot start now; when none of the chosen drafts is left, the failure is cleared.
     */
    fun resumePublishing(now: List<Draft>): Boolean {
        val failed = (publishState.value as? PublishAllState.Failed)?.takeIf { !it.verdictFailed } ?: return false
        val chosen = failed.selection ?: return publishAll(now)
        val left = Publishable.toResume(chosen, now)
        if (left.isEmpty()) dismiss()
        return publishSelected(left)
    }

    /**
     * Runs [work], a change to one draft started from a view, in this state's own scope, so closing the view does not
     * cut it off; the state is kept while it runs ([keepsState]). False, running nothing, when this state cannot run
     * work (the caller runs it itself).
     */
    fun runKept(work: suspend () -> Unit): Boolean = false

    /** The drafts open in an editor with changed text, which publishing all leaves as they are. */
    fun heldBack(): Set<DraftId> = emptySet()

    /**
     * The drafts that cannot be placed because the comment they reply to or are a task on is gone (as the comments were
     * last read); every publishing of several, publishing all included, leaves them as they are and counts them kept.
     */
    fun unplaceable(): Set<DraftId> = emptySet()

    /** Discards every draft (the caller asks the user first). Returns false while publishing or discarding runs. */
    fun discardAll(): Boolean

    /**
     * Discards the drafts [ids] (the caller asks the user first), replies before what they reply to; one that still has
     * a reply not discarded, that is open in an editor (changed or not), or that cannot change, is kept and counted
     * ([DiscardAllState.Incomplete]). Returns false,
     * doing nothing, for no drafts or while publishing or discarding runs.
     */
    fun discardSelected(ids: Set<DraftId>): Boolean = false

    /** Clears a finished or failed state. */
    fun dismiss()

    /** Draft files of this pull request set aside by the store (newer, unreadable, or earlier copies). */
    val setAside: StateFlow<List<SetAsideDraftFile>>

    fun setAsideState(file: SetAsideDraftFile): StateFlow<SetAsideActionState>

    /** Adds the drafts of [file] back (for files that [SetAsideDraftFile.canRestore]). */
    fun restore(file: SetAsideDraftFile)

    /** Deletes [file] (the caller asks the user first). */
    fun discard(file: SetAsideDraftFile)

    /**
     * True while this state must be kept even with no view open: from the click until the end of publishing all,
     * discarding all, or restoring or discarding a set-aside file, and while the last result of publishing all has
     * not been shown ([resultShown]).
     */
    val keepsState: StateFlow<Boolean>

    /** A view has shown the current result of publishing all. */
    fun resultShown()
}

/** Which drafts publishing all posts, and in which order. */
internal object Publishable {
    /**
     * Whether [draft] is left out of publishing all on its own account: rejected while triaging, with lines to choose
     * again, in [heldBack] (being edited), or in [unplaceable] (a reply or task on a comment that is gone).
     */
    private fun excludedItself(draft: Draft, heldBack: Set<DraftId>, unplaceable: Set<DraftId>): Boolean =
        draft.triage == TriageState.REJECTED || draft.anchorStatus == AnchorStatus.NEEDS_ATTENTION || draft.id in heldBack || draft.id in unplaceable

    /**
     * The drafts of [drafts] publishing all posts: those not excluded themselves (see [excludedItself]), not written by an
     * agent and still to be accepted by the user ([Draft.awaitsAcceptance]), and not replying,
     * directly or through other drafts, to a draft that is left out; a reply to a draft no longer listed (published, or
     * gone) is included, the publisher finds what that draft became.
     */
    fun included(drafts: List<Draft>, heldBack: Set<DraftId> = emptySet(), unplaceable: Set<DraftId> = emptySet()): List<Draft> {
        val byId = drafts.associateBy { it.id }
        val decided = HashMap<DraftId, Boolean>()
        fun include(draft: Draft, seen: Set<DraftId>): Boolean = decided.getOrPut(draft.id) {
            if (draft.awaitsAcceptance || excludedItself(draft, heldBack, unplaceable) || draft.id in seen) return@getOrPut false
            val parent = (draft.parent as? EntityId.Draft)?.draftId?.let(byId::get)
            parent == null || include(parent, seen + draft.id)
        }
        return drafts.filter { include(it, emptySet()) }
    }

    /**
     * Whether a verdict may follow [remaining] drafts: none is left that should be published first. Drafts rejected
     * while triaging, an agent's drafts the user has not accepted, drafts in [unplaceable] (replies and tasks on a comment that is gone, which can never be placed),
     * and replies to them (directly or through other drafts), do not count; any other draft does, such as one whose
     * lines must be chosen again.
     */
    fun allowsVerdict(remaining: List<Draft>, unplaceable: Set<DraftId> = emptySet()): Boolean {
        val byId = remaining.associateBy { it.id }
        fun underRejected(draft: Draft, seen: Set<DraftId>): Boolean {
            if (draft.triage == TriageState.REJECTED || draft.awaitsAcceptance || draft.id in unplaceable) return true
            if (draft.id in seen) return false
            val parent = (draft.parent as? EntityId.Draft)?.draftId?.let(byId::get) ?: return false
            return underRejected(parent, seen + draft.id)
        }
        return remaining.all { underRejected(it, emptySet()) }
    }

    /**
     * The drafts publishing all posts, in the order they were written, except that a reply comes right after the draft
     * it replies to when that was written later: each step takes the earliest written draft whose parent draft, if
     * included, is already taken.
     */
    fun order(drafts: List<Draft>, heldBack: Set<DraftId> = emptySet(), unplaceable: Set<DraftId> = emptySet()): List<Draft> =
        inOrder(included(drafts, heldBack, unplaceable))

    /**
     * The drafts of [selection] that publishing them posts: those not left out themselves (rejected while triaging, with
     * lines to choose again, in [heldBack] or in [unplaceable]), and that do not reply, directly or through other
     * drafts, to a draft of [drafts] left out (not selected, or left out itself).
     */
    fun includedOf(
        drafts: List<Draft>,
        selection: Set<DraftId>,
        heldBack: Set<DraftId> = emptySet(),
        unplaceable: Set<DraftId> = emptySet(),
    ): List<Draft> {
        val byId = drafts.associateBy { it.id }
        val decided = HashMap<DraftId, Boolean>()
        fun include(draft: Draft, seen: Set<DraftId>): Boolean = decided.getOrPut(draft.id) {
            if (draft.id !in selection || excludedItself(draft, heldBack, unplaceable) || draft.id in seen) return@getOrPut false
            val parent = (draft.parent as? EntityId.Draft)?.draftId?.let(byId::get)
            parent == null || include(parent, seen + draft.id)
        }
        return drafts.filter { include(it, emptySet()) }
    }

    /** The drafts of [selection] that publishing them posts ([includedOf]), in the order [order] uses. */
    fun orderOf(drafts: List<Draft>, selection: Set<DraftId>, heldBack: Set<DraftId> = emptySet(), unplaceable: Set<DraftId> = emptySet()): List<Draft> =
        inOrder(includedOf(drafts, selection, heldBack, unplaceable))

    /**
     * The drafts to publish when what was [asked] for before stopped at a failure and the user resumes it, out of [now]:
     * the same drafts, the user's own and accepted ones as they are now, but an agent's that is not accepted as it was
     * when asked for, so it is held back if it changed since.
     */
    fun toResume(asked: List<Draft>, now: List<Draft>): List<Draft> {
        val before = asked.associateBy { it.id }
        return now.mapNotNull { draft -> before[draft.id]?.let { if (draft.awaitsAcceptance) it else draft } }
    }

    /**
     * The drafts of [drafts] that are replies or tasks on a published comment that [comments] (the comments as read;
     * null while not read) no longer lists, or lists as deleted: they cannot be placed. One not listed is not known to be
     * gone when the comments were [cutShort].
     */
    fun onGoneComments(drafts: List<Draft>, comments: List<ReviewComment>?, cutShort: Boolean): Set<DraftId> =
        draftsOnGoneComments(drafts, comments, cutShort).mapTo(HashSet()) { it.id }

    private fun inOrder(included: List<Draft>): List<Draft> {
        val remaining = included.sortedWith(compareBy<Draft> { it.createdAt }.thenBy { it.id.value }).toMutableList()
        val ids = remaining.map { it.id }.toSet()
        val taken = HashSet<DraftId>()
        val ordered = ArrayList<Draft>(remaining.size)
        while (remaining.isNotEmpty()) {
            // A cycle cannot be written, but never loop: then the earliest goes.
            val next = remaining.firstOrNull { draft ->
                val parent = (draft.parent as? EntityId.Draft)?.draftId
                parent == null || parent !in ids || parent in taken
            } ?: remaining.first()
            remaining.remove(next)
            taken += next.id
            ordered += next
        }
        return ordered
    }
}
