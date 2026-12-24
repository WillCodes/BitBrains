package org.willcodes.bitbrains.ui.actions.impl

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.TooltipDescriptionProvider
import com.intellij.openapi.components.service
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.links.WebLinks
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.buttonName
import org.willcodes.bitbrains.git.GitActionIds
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.ui.actions.PullRequestActionDataKeys
import org.willcodes.bitbrains.ui.actions.PullRequestPermissions
import org.willcodes.bitbrains.ui.actions.ReviewActionRequest
import org.willcodes.bitbrains.ui.actions.ReviewActions
import org.willcodes.bitbrains.ui.actions.UiActionsBundle
import org.willcodes.bitbrains.ui.actions.UnsentDrafts
import org.willcodes.bitbrains.ui.actions.VerdictAction
import java.awt.datatransfer.StringSelection
import org.willcodes.bitbrains.ui.comment.CommentDataKeys
import org.willcodes.bitbrains.ui.review.ReviewWritings

/**
 * What a pull request action works on, read from its context: the review key (which every view showing a pull request
 * provides), the pull request as last read (from the context, else from its open session), the signed-in user of the
 * key's account, and what they may do.
 */
internal class PullRequestContext(
    val project: Project,
    val key: ReviewKey,
    val pullRequest: PullRequest?,
    val permissions: PullRequestPermissions,
    val busy: Boolean,
    val showsOutcome: Boolean,
    /** True when an action may be started: none runs, and no failed merge or decline is waiting to be read again. */
    val accepting: Boolean = !busy,
    /** The user's drafts of the pull request not published yet (comments and tasks), as its open session holds them. */
    val unsentDrafts: Int = 0,
    /** How many of [unsentDrafts] submitting the review posts: not those it leaves out, as an agent's not accepted yet. */
    val draftsToPost: Int = 0,
) {
    companion object {
        /** The drafts of [unsent] that submitting the review posts, by the rules the submit dialog follows. */
        private fun toPost(project: Project, key: ReviewKey, session: PullRequestSession?, unsent: List<Draft>): List<Draft> {
            if (unsent.isEmpty()) return emptyList()
            val heldBack = ReviewWritings.getInstance(project).find(key)?.drafts?.heldBack().orEmpty()
            return UnsentDrafts.toPost(unsent, heldBack, session?.comments?.value?.lastValue, session?.commentsCutShort == true)
        }

        fun of(e: AnActionEvent): PullRequestContext? {
            val project = e.project ?: return null
            val key = e.getData(GitDataKeys.REVIEW_KEY) ?: return null
            val session = project.service<PullRequestSessions>().find(key)
            val pr = session?.details?.value?.lastValue?.takeIf { it.id == key.pr } ?: e.getData(PullRequestActionDataKeys.PULL_REQUEST)?.takeIf { it.id == key.pr }
            val account = service<AccountRegistry>().find(key.account)
            val me = account?.user ?: session?.currentUser?.value
            val readiness = session?.mergeReadiness?.value?.lastValue
            val state = ReviewActions.getInstance(project).state(key).value
            val unsent = UnsentDrafts.of(session)
            return PullRequestContext(
                project = project,
                key = key,
                pullRequest = pr,
                permissions = PullRequestPermissions.of(pr, me, readiness, reopensDeclined = account?.capabilities?.reopenDeclined == true),
                busy = state.busy,
                showsOutcome = e.getData(PullRequestActionDataKeys.SHOWS_OUTCOME) == true,
                accepting = state.accepting,
                unsentDrafts = unsent.size,
                draftsToPost = toPost(project, key, session, unsent).size,
            )
        }
    }
}

/** A pull request action: hidden without a pull request in the context, updated off the UI thread. */
internal abstract class PullRequestAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    /** Whether the action is shown for [context], and whether it is enabled; see [update]. */
    protected abstract fun visible(context: PullRequestContext): Boolean

    /** Disabled, rather than refused when clicked, while the pull request cannot take an action. */
    protected open fun enabled(context: PullRequestContext): Boolean = context.accepting

    protected abstract fun perform(context: PullRequestContext)

    override fun update(e: AnActionEvent) {
        val context = PullRequestContext.of(e)
        e.presentation.isVisible = context != null && visible(context)
        e.presentation.isEnabled = context != null && visible(context) && enabled(context)
        e.presentation.text = named(e, name(context))
    }

    /** What the action is called for [context]. */
    protected open fun name(context: PullRequestContext?): String? = templatePresentation.text

    private fun named(e: AnActionEvent, name: String?): String? = if (e.isFromActionToolbar) name?.let(::buttonName) else name

    override fun actionPerformed(e: AnActionEvent) {
        val context = PullRequestContext.of(e) ?: return
        if (visible(context) && enabled(context)) perform(context)
    }
}

/** Changes the signed-in user's verdict; shown only where it is the change that makes sense from their current verdict. */
internal abstract class VerdictPullRequestAction(private val action: VerdictAction) : PullRequestAction() {
    override fun visible(context: PullRequestContext): Boolean = action in context.permissions.verdictActions

    override fun perform(context: PullRequestContext) {
        ReviewActions.getInstance(context.project).run(context.key, ReviewActionRequest.Verdict(action), notifyOutcome = !context.showsOutcome)
    }
}

internal class ApproveAction : VerdictPullRequestAction(VerdictAction.APPROVE)

internal class RemoveApprovalAction : VerdictPullRequestAction(VerdictAction.REMOVE_APPROVAL)

internal class RequestChangesAction : VerdictPullRequestAction(VerdictAction.REQUEST_CHANGES)

internal class RemoveChangeRequestAction : VerdictPullRequestAction(VerdictAction.REMOVE_CHANGE_REQUEST)

/** Opens the merge dialog, which names the pull request and asks before merging. */
internal class MergeAction : PullRequestAction() {
    override fun visible(context: PullRequestContext): Boolean = context.permissions.canMerge

    // The dialog offers reading the pull request again when the last merge's result is not known.
    override fun enabled(context: PullRequestContext): Boolean = !context.busy

    override fun perform(context: PullRequestContext) = showMergeDialog(context.project, context.key)
}

/** Asks, naming the pull request, whether to decline it, with an optional reason. */
internal class DeclineAction : PullRequestAction() {
    override fun visible(context: PullRequestContext): Boolean = context.permissions.canDecline

    override fun perform(context: PullRequestContext) {
        val subject = context.pullRequest?.let(MergeViewModelImpl::subjectOf) ?: "#${context.key.pr.number}"
        DeclineDialog.ask(context.project, context.key, subject, notifyOutcome = !context.showsOutcome)
    }
}

/**
 * Opens a declined pull request again. Shown only on a declined one whose server can do that; it takes nothing away, so
 * it does not ask first.
 */
internal class ReopenAction : PullRequestAction() {
    override fun visible(context: PullRequestContext): Boolean = context.permissions.canReopen

    override fun perform(context: PullRequestContext) {
        ReviewActions.getInstance(context.project).run(context.key, ReviewActionRequest.Reopen, notifyOutcome = !context.showsOutcome)
    }
}

/**
 * Changes an open pull request between draft and ready, for those who may edit it. It can be changed back, so it does not
 * ask first.
 */
internal abstract class DraftPullRequestAction(private val draft: Boolean) : PullRequestAction(), TooltipDescriptionProvider {
    override fun visible(context: PullRequestContext): Boolean =
        context.permissions.canEdit && context.pullRequest?.let { it.draft != draft } == true

    override fun perform(context: PullRequestContext) {
        ReviewActions.getInstance(context.project).run(context.key, ReviewActionRequest.SetDraft(draft), notifyOutcome = !context.showsOutcome)
    }
}

/** Marks a draft pull request as ready for review. */
internal class MarkReadyAction : DraftPullRequestAction(draft = false)

/** Turns an open pull request that is ready back into a draft. */
internal class ConvertToDraftAction : DraftPullRequestAction(draft = true)

/**
 * Opens the submit-review summary: drafts to publish, those kept back, and the verdict to end with. Shown only while
 * there are drafts not published yet, and named with how many of them it publishes, of how many when some stay; when all
 * of them are left out (as an agent's not accepted yet) it carries no number, and its description says so. As a button of a toolbar it has the
 * number of all of them beside its icon, and its tooltip says how many of those it sends. A verdict alone is given with
 * the verdict actions.
 */
internal class SubmitReviewAction : PullRequestAction(), TooltipDescriptionProvider {
    override fun visible(context: PullRequestContext): Boolean = context.permissions.open && context.unsentDrafts > 0

    override fun update(e: AnActionEvent) {
        super.update(e)
        val context = PullRequestContext.of(e)
        val all = context?.unsentDrafts ?: 0
        val sent = context?.draftsToPost ?: 0
        e.presentation.description = when (sent) {
            0 -> if (all == 0) templatePresentation.description else UiActionsBundle.message("submit.action.description.none", all)
            all -> UiActionsBundle.message("submit.action.description", sent)
            else -> UiActionsBundle.message("submit.action.description.some", sent, all)
        }
        val icon = templatePresentation.icon
        e.presentation.icon = if (icon != null && all > 0 && e.isFromActionToolbar) CountedIcon(icon, all) else icon
    }

    override fun name(context: PullRequestContext?): String? =
        context?.takeIf { it.draftsToPost > 0 }?.let {
            if (it.draftsToPost == it.unsentDrafts) UiActionsBundle.message("submit.action.text", it.draftsToPost)
            else UiActionsBundle.message("submit.action.text.some", it.draftsToPost, it.unsentDrafts)
        } ?: super.name(context)

    override fun perform(context: PullRequestContext) = showSubmitReviewDialog(context.project, context.key)
}

/** Opens the pull request's page on Bitbucket in the browser. */
internal class OpenInBrowserAction : PullRequestAction() {
    override fun visible(context: PullRequestContext): Boolean = true

    override fun enabled(context: PullRequestContext): Boolean = true

    override fun perform(context: PullRequestContext) = BrowserUtil.browse(WebLinks.of(context.key.account).pullRequest(context.key.pr))
}

/** Copies the address of the pull request's page on Bitbucket. */
internal class CopyLinkAction : PullRequestAction() {
    override fun visible(context: PullRequestContext): Boolean = true

    override fun enabled(context: PullRequestContext): Boolean = true

    override fun perform(context: PullRequestContext) = CopyPasteManager.getInstance().setContents(StringSelection(WebLinks.of(context.key.account).pullRequest(context.key.pr)))
}

/** An action on one published comment, from [PullRequestActionDataKeys.COMMENT] and the pull request's review key. */
internal abstract class CommentLinkAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = link(e) != null
    }

    /** The comment's address, or null without a published comment in the context. */
    protected fun link(e: AnActionEvent): String? {
        val key = e.getData(GitDataKeys.REVIEW_KEY) ?: return null
        val comment = e.getData(PullRequestActionDataKeys.COMMENT)
        if (comment != null) return if (comment.pending || comment.deleted) null else WebLinks.of(key.account).comment(comment.pullRequest, comment.id)
        // Run by a shortcut or by name: the comment the focus is in.
        val shown = e.getData(CommentDataKeys.COMMENT)?.comment?.takeIf(CommentLinkActions::hasPage)?.id as? EntityId.Comment ?: return null
        return WebLinks.of(key.account).comment(shown.pr, shown.commentId)
    }
}

/** Opens one comment on Bitbucket in the browser. */
internal class OpenCommentInBrowserAction : CommentLinkAction() {
    override fun actionPerformed(e: AnActionEvent) {
        link(e)?.let(BrowserUtil::browse)
    }
}

/** Copies the address of one comment on Bitbucket. */
internal class CopyCommentLinkAction : CommentLinkAction() {
    override fun actionPerformed(e: AnActionEvent) {
        link(e)?.let { CopyPasteManager.getInstance().setContents(StringSelection(it)) }
    }
}

/**
 * The branch actions of the git component (check out, open in worktree, update from target), looked up by id when
 * shown; they work on the pull request's review key in the context.
 */
internal class BranchActionsGroup : ActionGroup(), DumbAware {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun getChildren(e: AnActionEvent?): Array<AnAction> {
        val manager = ActionManager.getInstance()
        return listOf(GitActionIds.CHECKOUT_BRANCH, GitActionIds.OPEN_IN_WORKTREE, GitActionIds.UPDATE_FROM_TARGET)
            .mapNotNull(manager::getAction).toTypedArray()
    }
}
