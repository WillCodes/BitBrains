package org.willcodes.bitbrains.ui.actions.impl

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.ui.actions.PullRequestActionDataKeys
import org.willcodes.bitbrains.ui.actions.UiActionsBundle
import org.willcodes.bitbrains.ui.comment.CommentActionSlot
import org.willcodes.bitbrains.ui.comment.CommentActions
import org.willcodes.bitbrains.ui.comment.CommentActionsContributor
import org.willcodes.bitbrains.ui.comment.CommentMarker
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentViewModel
import org.willcodes.bitbrains.ui.comment.CommentWriting
import org.willcodes.bitbrains.ui.comment.IconControls
import javax.swing.JComponent

/** Id of the group of a published comment's link actions: open it on Bitbucket, copy its address. */
internal const val COMMENT_LINKS_GROUP_ID: String = "BitBrains.Actions.CommentLinks"

/** Adds a published comment's link actions to the comment views (the timeline and the diff). */
internal class CommentLinkActionsContributor : CommentActionsContributor {
    override fun actions(project: Project, writing: CommentWriting): CommentActions =
        CommentLinkActions(project, writing.key) { id -> project.service<PullRequestSessions>().find(writing.key)?.let { publishedComment(it.comments.value.lastValue, id) } }
}

/**
 * A "More options" control in the header of each published comment, opening a menu with the comment's link actions; the
 * actions find the comment in their context ([PullRequestActionDataKeys.COMMENT]). Drafts, comments still pending on
 * Bitbucket and deleted comments have no page of their own and get no control. [comment] finds the comment as last read.
 */
internal class CommentLinkActions(
    private val project: Project,
    private val key: ReviewKey,
    private val comment: (EntityId.Comment) -> Comment?,
) : CommentActions {
    override fun create(slot: CommentActionSlot, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? {
        if (slot != CommentActionSlot.MORE || !hasPage(comment)) return null
        val id = comment.id as? EntityId.Comment ?: return null
        val name = UiActionsBundle.message("comment.links")
        return IconControls.button(IconControls.MORE, name) { source ->
            val group = ActionManager.getInstance().getAction(COMMENT_LINKS_GROUP_ID) as? ActionGroup ?: return@button
            val data = dataFor(id) ?: return@button
            JBPopupFactory.getInstance()
                .createActionGroupPopup(null, group, data, JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false)
                .showUnderneathOf(source)
        }
    }

    /** The context the link actions read for the comment [id]; null when the comment is not (or no longer) known. */
    fun dataFor(id: EntityId.Comment): DataContext? {
        val found = comment(id)?.takeIf { it.id == id.commentId && it.pullRequest == key.pr } ?: return null
        return SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(GitDataKeys.REVIEW_KEY, key)
            .add(PullRequestActionDataKeys.COMMENT, found)
            .build()
    }

    companion object {
        /** Whether [comment] has a page of its own on Bitbucket. */
        fun hasPage(comment: CommentViewModel): Boolean =
            comment.id is EntityId.Comment && !comment.isDeleted && CommentMarker.BitbucketDraft !in comment.markers
    }
}

/** The published comment [id] among [items], or null. */
internal fun publishedComment(items: List<ReviewComment>?, id: EntityId.Comment): Comment? =
    items?.firstNotNullOfOrNull { (it as? ReviewComment.Published)?.comment?.takeIf { comment -> comment.id == id.commentId } }
