package org.willcodes.bitbrains.ui.comment.impl

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import org.willcodes.bitbrains.ui.comment.CommentDataKeys
import org.willcodes.bitbrains.ui.comment.CommentOperation

/**
 * Does [operation] on the comment the focus is in, as the comment's own control does; hidden outside a comment, and
 * disabled while it cannot be done. For the keyboard, as a comment's controls show only under the pointer.
 */
internal abstract class CommentOperationAction(private val operation: CommentOperation) : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val comment = e.getData(CommentDataKeys.COMMENT)
        e.presentation.isVisible = comment != null
        e.presentation.isEnabled = comment?.operation(operation) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.getData(CommentDataKeys.COMMENT)?.operation(operation)?.invoke()
    }
}

internal class ReplyToCommentAction : CommentOperationAction(CommentOperation.REPLY)

internal class EditCommentAction : CommentOperationAction(CommentOperation.EDIT)

/** Deletes a comment or discards a draft, after the one question its control asks. */
internal class DeleteCommentAction : CommentOperationAction(CommentOperation.DELETE)

internal class ResolveThreadAction : CommentOperationAction(CommentOperation.RESOLVE)

internal class ReopenThreadAction : CommentOperationAction(CommentOperation.REOPEN)

internal class PublishCommentDraftAction : CommentOperationAction(CommentOperation.PUBLISH)

internal class AddTaskToCommentAction : CommentOperationAction(CommentOperation.ADD_TASK)

/** Starts a new comment on the pull request in the view the focus is in. */
internal class NewCommentAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val actions = e.getData(CommentDataKeys.ACTIONS)
        e.presentation.isVisible = actions != null
        e.presentation.isEnabled = actions?.newComment() != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.getData(CommentDataKeys.ACTIONS)?.newComment()?.invoke()
    }
}
