package org.willcodes.bitbrains.ui.actions

import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.data.MergeReadiness
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.MergeCheckKind
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.User

/** Ids of the pull request actions, so other views can place them without depending on their classes. */
internal object PullRequestActionIds {
    const val APPROVE: String = "BitBrains.Actions.Approve"
    const val REMOVE_APPROVAL: String = "BitBrains.Actions.RemoveApproval"
    const val REQUEST_CHANGES: String = "BitBrains.Actions.RequestChanges"
    const val REMOVE_CHANGE_REQUEST: String = "BitBrains.Actions.RemoveChangeRequest"
    const val SUBMIT_REVIEW: String = "BitBrains.Actions.SubmitReview"

    /** Goes through the drafts one by one; the review component's own. */
    const val TRIAGE_DRAFTS: String = "BitBrains.Review.TriageDrafts"
    const val MERGE: String = "BitBrains.Actions.Merge"
    const val DECLINE: String = "BitBrains.Actions.Decline"
    const val REOPEN: String = "BitBrains.Actions.Reopen"
    const val MARK_READY: String = "BitBrains.Actions.MarkReady"
    const val CONVERT_TO_DRAFT: String = "BitBrains.Actions.ConvertToDraft"
    const val OPEN_IN_BROWSER: String = "BitBrains.Actions.OpenInBrowser"
    const val COPY_LINK: String = "BitBrains.Actions.CopyLink"

    /**
     * Opens one comment on Bitbucket in the browser; needs [PullRequestActionDataKeys.COMMENT] (a published comment)
     * and the pull request's review key in the action's context. Another view places it by this id.
     */
    const val OPEN_COMMENT_IN_BROWSER: String = "BitBrains.Actions.OpenCommentInBrowser"

    /** Copies the address of one comment on Bitbucket; needs the same as [OPEN_COMMENT_IN_BROWSER]. */
    const val COPY_COMMENT_LINK: String = "BitBrains.Actions.CopyCommentLink"

    /** The review actions shown in the details view's header: verdicts and decline, submit review, the links. */
    const val REVIEW_GROUP: String = "BitBrains.Actions.Review"

    /** The unpublished drafts as one control, named with how many there are: go through them, or submit the review. */
    const val DRAFTS_GROUP: String = "BitBrains.Actions.Drafts"

    /** The pull request list's context menu. */
    const val LIST_POPUP: String = "BitBrains.Actions.ListPopup"

    /** The branch actions shown on the details view's branches line: check out, open in worktree, update from target. */
    const val BRANCH_GROUP: String = "BitBrains.Actions.Branch"
}

/**
 * Data the pull request actions read from their context, besides the pull request's review key (the git component's
 * `GitDataKeys.REVIEW_KEY`, which every view showing a pull request provides).
 */
internal object PullRequestActionDataKeys {
    /** The pull request as the view last read it, for the actions' presentation; the actions read it afresh when needed. */
    val PULL_REQUEST: DataKey<PullRequest> = DataKey.create("BitBrains.Actions.PullRequest")

    /**
     * A published comment of the pull request, for [PullRequestActionIds.OPEN_COMMENT_IN_BROWSER] and
     * [PullRequestActionIds.COPY_COMMENT_LINK].
     */
    val COMMENT: DataKey<Comment> = DataKey.create("BitBrains.Actions.Comment")

    /**
     * True where the view shows the outcome of an action itself (the details view); elsewhere, such as in the list's
     * context menu, the outcome is reported as a notification.
     */
    val SHOWS_OUTCOME: DataKey<Boolean> = DataKey.create("BitBrains.Actions.ShowsOutcome")
}

/** A change of the signed-in user's own verdict. */
internal enum class VerdictAction(val sets: ReviewVerdict) {
    APPROVE(ReviewVerdict.APPROVED),
    REMOVE_APPROVAL(ReviewVerdict.NONE),
    REQUEST_CHANGES(ReviewVerdict.CHANGES_REQUESTED),
    REMOVE_CHANGE_REQUEST(ReviewVerdict.NONE),
    ;

    @get:Nls
    val text: String
        get() = when (this) {
            APPROVE -> UiActionsBundle.message("verdict.approve")
            REMOVE_APPROVAL -> UiActionsBundle.message("verdict.remove.approval")
            REQUEST_CHANGES -> UiActionsBundle.message("verdict.request.changes")
            REMOVE_CHANGE_REQUEST -> UiActionsBundle.message("verdict.remove.change.request")
        }
}

/**
 * What the signed-in user may do with a pull request, as far as Bitbucket allows it.
 *
 * - Verdicts: Bitbucket lets anyone who can see an open pull request approve or request changes, its author included
 *   and whether or not they were asked to review; so they are offered on every open pull request, each as the
 *   change that makes sense from the user's current [verdict].
 * - Merge needs write access to the repository; decline and editing are for the author and for those with write
 *   access. [mayWrite] is what Bitbucket's permission check says, or null while it is not known: then the action is
 *   offered and Bitbucket's own answer is shown.
 * - Reopening is offered on a declined pull request where its server can reopen one, to those who may decline.
 * - Nothing else is offered on a closed pull request.
 */
internal data class PullRequestPermissions(
    val open: Boolean,
    val isAuthor: Boolean,
    val verdict: ReviewVerdict,
    val mayWrite: Boolean?,
    val reopenable: Boolean = false,
) {
    /** The verdict changes offered, in display order. */
    val verdictActions: List<VerdictAction>
        get() = if (!open) emptyList() else when (verdict) {
            ReviewVerdict.NONE -> listOf(VerdictAction.APPROVE, VerdictAction.REQUEST_CHANGES)
            ReviewVerdict.APPROVED -> listOf(VerdictAction.REMOVE_APPROVAL, VerdictAction.REQUEST_CHANGES)
            ReviewVerdict.CHANGES_REQUESTED -> listOf(VerdictAction.APPROVE, VerdictAction.REMOVE_CHANGE_REQUEST)
        }

    val canMerge: Boolean get() = open && mayWrite != false

    val canDecline: Boolean get() = open && (isAuthor || mayWrite != false)

    val canEdit: Boolean get() = open && (isAuthor || mayWrite != false)

    val canReopen: Boolean get() = reopenable && (isAuthor || mayWrite != false)

    companion object {
        /** Nothing allowed: the pull request is not known yet. */
        val NONE: PullRequestPermissions = PullRequestPermissions(open = false, isAuthor = false, verdict = ReviewVerdict.NONE, mayWrite = false)

        /**
         * The permissions of [me] on [pr]; [readiness] gives Bitbucket's permission check when it has been read, and
         * [reopensDeclined] whether the pull request's server can reopen a declined one.
         */
        fun of(pr: PullRequest?, me: User?, readiness: MergeReadiness?, reopensDeclined: Boolean = false): PullRequestPermissions {
            if (pr == null) return NONE
            return PullRequestPermissions(
                open = pr.state == PullRequestState.OPEN,
                isAuthor = me != null && me.uuid == pr.author.uuid,
                verdict = me?.let(pr::verdictOf) ?: ReviewVerdict.NONE,
                // Not known while the server has not decided it.
                mayWrite = readiness?.checks?.firstOrNull { it.kind == MergeCheckKind.USER_PERMISSION }?.takeIf { it.status.decided }?.passed,
                reopenable = reopensDeclined && pr.state == PullRequestState.DECLINED,
            )
        }
    }
}

/** An action that changes a pull request on Bitbucket. */
internal sealed interface ReviewActionRequest {
    /** The action's name for display. */
    @get:Nls
    val text: String

    data class Verdict(val action: VerdictAction) : ReviewActionRequest {
        override val text: String get() = action.text
    }

    /** Merges with [strategy]; [message] null leaves the commit message to Bitbucket. */
    data class Merge(val strategy: MergeStrategy, val message: String?, val closeSourceBranch: Boolean) : ReviewActionRequest {
        override val text: String get() = UiActionsBundle.message("request.merge")
    }

    data class Decline(val reason: String?) : ReviewActionRequest {
        override val text: String get() = UiActionsBundle.message("request.decline")
    }

    /** Opens a declined pull request again. */
    data object Reopen : ReviewActionRequest {
        override val text: String get() = UiActionsBundle.message("request.reopen")
    }

    /** Turns a ready pull request into a [draft], or marks a draft as ready for review. */
    data class SetDraft(val draft: Boolean) : ReviewActionRequest {
        override val text: String get() = UiActionsBundle.message(if (draft) "request.convert.to.draft" else "request.mark.ready")
    }
}

/**
 * Why [request] failed: [message] for the user and [details] for a tooltip, both plain text. With [outcomeUnknown],
 * Bitbucket has not said whether the change happened (a merge still running when the wait ended).
 *
 * [next] says what is offered. A failed merge or decline may still have happened (the answer was lost, or the merge
 * was still running), so it may be sent again only once the pull request was read again and is still open and not
 * being merged; until then the pull request is read again instead. One that turned out closed another way is settled:
 * it can only be dismissed. So is a merge the server [accepted] without having merged the pull request yet.
 */
internal data class ActionFailure(
    val request: ReviewActionRequest,
    @Nls val message: String,
    val details: String,
    val outcomeUnknown: Boolean = false,
    val next: FailureNext = FailureNext.RETRY,
    val accepted: Boolean = false,
) {
    /** Whether something went wrong, as opposed to a change that may still happen. */
    val isError: Boolean get() = !outcomeUnknown && !accepted

    /** The whole [message] with [details], for the tooltip of a line that may be cut off. */
    val tooltip: String get() = listOf(message, details).filter { it.isNotBlank() }.joinToString(" ")

    /** Whether sending the action again is offered. */
    val retryable: Boolean get() = next == FailureNext.RETRY

    /** Whether the result is not known yet, so the pull request must be read again before anything is sent. */
    val needsReadAgain: Boolean get() = next == FailureNext.READ_AGAIN
}

/** What a failure offers: sending the action again, reading the pull request again, or only dismissing it. */
internal enum class FailureNext { RETRY, READ_AGAIN, DISMISS }

/**
 * The actions of one pull request: the one running, the last that finished, and the last failure, until dismissed.
 * While [verifying], a merge or decline that failed waits for the pull request to be read again before anything else
 * may be sent. With [agent], the action is that agent's, not the views' own: its request shows only its kind.
 */
internal data class ActionRunState(
    val running: ReviewActionRequest? = null,
    val done: ReviewActionRequest? = null,
    val failure: ActionFailure? = null,
    val verifying: Boolean = false,
    val agent: String? = null,
) {
    val busy: Boolean get() = running != null || verifying

    /** True when nothing is running and nothing is left to show. */
    val idle: Boolean get() = running == null && done == null && failure == null && !verifying

    /** True when a failed merge or decline may have happened and is not settled yet: nothing more may be sent. */
    val unclear: Boolean get() = verifying || failure?.needsReadAgain == true

    /** True when an action may be started now. */
    val accepting: Boolean get() = !busy && !unclear
}

/**
 * Sends the actions that change a pull request (verdicts, merge, decline, reopen, draft or ready), each once: one action at a time
 * per pull request, off the UI thread with progress, through the pull request's session, whose flows then show the change.
 * They run in the project's scope, so closing the view that started one does not stop it. After a merge, a decline or
 * a reopening the pull request list refreshes; after a change between draft and ready its row changes in place. A
 * merge that left the source branch although it was asked to delete it says so once, as a notification. A failure is kept as plain text until retried or dismissed. A project service.
 */
internal interface ReviewActions {
    /** The actions of [key]'s pull request. */
    fun state(key: ReviewKey): StateFlow<ActionRunState>

    /**
     * Sends [request] for [key]'s pull request. Returns false, sending nothing, while another action of it runs. With
     * [notifyOutcome] the outcome is also reported as a notification, for actions started where no view shows it.
     */
    fun run(key: ReviewKey, request: ReviewActionRequest, notifyOutcome: Boolean = false): Boolean

    /**
     * Sends the failed action again; false when there is none or an action runs. For a merge or decline whose result
     * is not known, it reads the pull request again instead, and the action is offered again once it is still open.
     */
    fun retry(key: ReviewKey): Boolean

    /** Forgets the last failure and the last finished action. */
    fun dismiss(key: ReviewKey)

    /** Reports the outcome of the running action as a notification: the view that showed it stopped waiting. */
    fun notifyWhenDone(key: ReviewKey)

    companion object {
        fun getInstance(project: Project): ReviewActions = project.service()
    }
}
