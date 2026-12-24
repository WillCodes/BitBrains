package org.willcodes.bitbrains.ui.comment.impl

import com.intellij.collaboration.ui.codereview.comment.CodeReviewCommentUIUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.Wrapper
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.ui.comment.CommentActionSlot
import org.willcodes.bitbrains.ui.comment.CommentActionState
import org.willcodes.bitbrains.ui.comment.CommentActions
import org.willcodes.bitbrains.ui.comment.CommentAvatars
import org.willcodes.bitbrains.ui.comment.CommentEditorViewModel
import org.willcodes.bitbrains.ui.comment.CommentLook
import org.willcodes.bitbrains.ui.comment.CommentMarker
import org.willcodes.bitbrains.ui.comment.CommentOperation
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentViewModel
import org.willcodes.bitbrains.ui.comment.CommentWriting
import org.willcodes.bitbrains.ui.comment.EditorKey
import org.willcodes.bitbrains.ui.comment.FieldRow
import org.willcodes.bitbrains.ui.comment.IconControls
import org.willcodes.bitbrains.ui.comment.LineLayout
import org.willcodes.bitbrains.ui.comment.PromptField
import org.willcodes.bitbrains.ui.comment.UiCommentBundle
import org.willcodes.bitbrains.ui.comment.showing
import org.willcodes.bitbrains.ui.text.plainLabel
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The Swing controls of [CommentWriting] in the comment action slots. What may be done is decided by [writing]; a
 * control the pull request's state rules out is shown disabled with the reason as its tooltip, and one the user may
 * never use (someone else's comment) is not shown.
 *
 * Every control in a comment's header is an icon ([IconControls]: edit, delete or discard, publish, resolve or
 * reopen), with its name as tooltip and accessible name, so the row reads as one group with the icons other
 * components add there. The control of an action that runs shows a busy icon in place of its own; a failure shows below
 * the comment's body, with "Try Again" and "Dismiss". Deleting or discarding asks once.
 */
internal class CommentWritingActions(
    private val project: Project,
    private val writing: CommentWriting,
    private val avatars: CommentAvatars,
) : CommentActions {
    override fun create(slot: CommentActionSlot, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? = null

    override fun create(scope: CoroutineScope, slot: CommentActionSlot, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? =
        when (slot) {
            CommentActionSlot.EDIT -> followingUser(scope, comment) { child -> editControl(child, comment) }
            CommentActionSlot.DELETE -> followingUser(scope, comment) { child -> deleteControl(child, comment) }
            CommentActionSlot.PUBLISH -> if (comment.id is EntityId.Draft) publishControl(scope, comment) else null
            CommentActionSlot.RESOLVE -> thread?.let { resolveControl(scope, it) }
            CommentActionSlot.REPLY -> thread?.let { replyControl(scope, it, null) }
            CommentActionSlot.BELOW_BODY ->
                if (comment.id is EntityId.Draft || comment.id is EntityId.Comment) failureLine(scope, comment.id, comment.draft) else null
            CommentActionSlot.ADD_TASK, CommentActionSlot.MORE -> null
        }

    override fun reply(scope: CoroutineScope, thread: CommentThreadViewModel, source: JComponent): JComponent? = replyControl(scope, thread, source)

    override fun editing(comment: CommentViewModel): Flow<Boolean> = writing.editors.map { EditorKey.Edit(comment.id) in it }

    override fun editor(scope: CoroutineScope, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? =
        writing.editor(EditorKey.Edit(comment.id))?.let { editor ->
            CommentEditorComponent.create(scope, project, editor, avatars, writing.currentUser.value, focusOwner = this)
        }

    override fun operation(operation: CommentOperation, scope: CoroutineScope, thread: CommentThreadViewModel?, comment: CommentViewModel): (() -> Unit)? {
        if (operation != CommentOperation.REPLY && writing.actionState(if (operation.onThread) thread?.id ?: comment.id else comment.id).value.busy) return null
        return when (operation) {
            CommentOperation.REPLY -> thread?.takeIf { takesReplies(it) && writing.canReply(it) }?.let { { writing.reply(it).requestFocus(this) } }
            CommentOperation.EDIT ->
                if (!isMine(comment) || CommentMarker.BitbucketDraft in comment.markers || !writing.canEdit(comment)) null
                else ({ writing.edit(comment).requestFocus(this) })
            CommentOperation.DELETE ->
                if (!isMine(comment) || !writing.canDelete(comment)) null
                else ({ if (confirmDelete(comment.id is EntityId.Draft, null)) writing.delete(comment) })
            CommentOperation.RESOLVE, CommentOperation.REOPEN -> thread
                ?.takeIf { resolvable(it) && writing.canResolve(it) && (it.resolution == null) == (operation == CommentOperation.RESOLVE) }
                ?.let { { writing.resolve(it, operation == CommentOperation.RESOLVE) } }
            CommentOperation.PUBLISH ->
                if (comment.id !is EntityId.Draft || !writing.canPublish(comment)) null else ({ writing.publish(comment) })
            CommentOperation.ADD_TASK -> null
        }
    }

    private val CommentOperation.onThread: Boolean get() = this == CommentOperation.RESOLVE || this == CommentOperation.REOPEN

    // The pull request's own field takes the focus, which another instance of this may have made.
    override fun newComment(): (() -> Unit)? = if (writing.blockedReason.value != null) null else ({ writing.newGeneral().requestFocus(EditorKey.NewGeneral) })

    /** Whether [thread] starts with a comment that can be replied to at all: a published one. */
    private fun takesReplies(thread: CommentThreadViewModel): Boolean =
        thread.root.id is EntityId.Comment && CommentMarker.BitbucketDraft !in thread.root.markers

    /** Whether [thread] is one that can be resolved at all, on this server. */
    private fun resolvable(thread: CommentThreadViewModel): Boolean = writing.resolvesThreads && takesReplies(thread) && !thread.root.isDeleted

    /** Whether [comment] can be the user's: a draft, or a comment not deleted (whose author is checked once known). */
    private fun mayBeMine(comment: CommentViewModel): Boolean =
        comment.id is EntityId.Draft || (comment.id is EntityId.Comment && !comment.isDeleted)

    /**
     * The control of [comment] that [build] makes, made again when the signed-in user becomes known or changes; null for
     * a comment that cannot be the user's.
     */
    private fun followingUser(scope: CoroutineScope, comment: CommentViewModel, build: (CoroutineScope) -> JComponent?): JComponent? {
        if (!mayBeMine(comment)) return null
        val holder = Wrapper().apply { isOpaque = false }
        var shown: CoroutineScope? = null
        scope.showing(writing.currentUser.value?.uuid, writing.currentUser.map { it?.uuid }.distinctUntilChanged()) {
            shown?.cancel()
            val child = scope.supervisedChildScope()
            shown = child
            holder.setContent(build(child))
            holder.isVisible = holder.targetComponent != null
            holder.revalidate()
            holder.repaint()
        }
        return holder
    }

    /** Whether [comment] is one the user may ever edit or delete: their own published comment, or a local draft. */
    private fun isMine(comment: CommentViewModel): Boolean = when (comment.id) {
        is EntityId.Draft -> true
        is EntityId.Comment -> !comment.isDeleted && comment.author?.uuid?.let { uuid ->
            writing.currentUser.value?.uuid?.let { it.trim('{', '}').equals(uuid.trim('{', '}'), ignoreCase = true) }
        } == true
        else -> false
    }

    /** Runs [update] now and again whenever what may be done with [target], or what is being done, changes. */
    private fun following(scope: CoroutineScope, target: EntityId, update: (CommentActionState) -> Unit) {
        val state = writing.actionState(target)
        val changes = combine(writing.blockedReason, state, writing.beingEdited(target), writing.currentUser) { _, action, _, _ -> action }
        update(state.value)
        scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) { changes.collect { update(it) } }
    }

    /** Why nothing can be done with a comment now, when it is for the pull request's state or for an edit under way. */
    private fun whyNot(): String = writing.blockedReason.value ?: UiCommentBundle.message("action.while.editing")

    private fun editControl(scope: CoroutineScope, comment: CommentViewModel): JComponent? {
        if (!isMine(comment) || CommentMarker.BitbucketDraft in comment.markers) return null
        val name = UiCommentBundle.message("action.edit")
        val button = IconControls.button(IconControls.EDIT, name) { writing.edit(comment).requestFocus(this) }
        following(scope, comment.id) {
            val editing = writing.editor(EditorKey.Edit(comment.id)) != null
            button.isEnabled = !editing && writing.canEdit(comment)
            IconControls.describe(button, name, if (writing.canEdit(comment)) null else writing.blockedReason.value)
        }
        return button
    }

    private fun deleteControl(scope: CoroutineScope, comment: CommentViewModel): JComponent? {
        if (!isMine(comment)) return null
        val isDraft = comment.id is EntityId.Draft
        val name = UiCommentBundle.message(if (isDraft) "action.discard" else "action.delete")
        val button = IconControls.button(IconControls.DELETE, name) { control -> if (confirmDelete(isDraft, control)) writing.delete(comment) }
        // Not while the text is being edited: the edit would be lost.
        following(scope, comment.id) { state ->
            button.busy = state.running == CommentOperation.DELETE
            button.isEnabled = !state.busy && writing.canDelete(comment)
            IconControls.describe(button, name, if (writing.canDelete(comment)) null else whyNot())
        }
        return button
    }

    private fun publishControl(scope: CoroutineScope, comment: CommentViewModel): JComponent {
        val name = UiCommentBundle.message("action.publish")
        val button = IconControls.button(IconControls.PUBLISH, name) { writing.publish(comment) }
        // Not while the text is being edited: the stored text would be posted.
        following(scope, comment.id) { state ->
            button.busy = state.running == CommentOperation.PUBLISH
            button.isEnabled = !state.busy && writing.canPublish(comment)
            IconControls.describe(button, name, writing.whyNotPublish(comment))
        }
        return button
    }

    private fun resolveControl(scope: CoroutineScope, thread: CommentThreadViewModel): JComponent? {
        if (!resolvable(thread)) return null
        val resolved = thread.resolution != null
        val name = CodeReviewCommentUIUtil.getResolveToggleActionText(resolved)
        val button = IconControls.button(if (resolved) IconControls.REOPEN else IconControls.RESOLVE, name, primary = true) { writing.resolve(thread, !resolved) }
        following(scope, thread.id) { state ->
            button.busy = state.running == CommentOperation.RESOLVE || state.running == CommentOperation.REOPEN
            button.isEnabled = !state.busy && writing.canResolve(thread)
            IconControls.describe(button, name, if (writing.canResolve(thread)) null else writing.blockedReason.value)
        }
        return button
    }

    /**
     * The end of a thread: a field inviting a reply, which opens the reply editor when clicked or on Enter; the editor
     * while it is open. Nothing on a thread no one can reply to here (a draft's, or on a closed pull request). [source],
     * when given, is at the left end of the row under the field in each case, also where there is no field.
     */
    private fun replyControl(scope: CoroutineScope, thread: CommentThreadViewModel, source: JComponent?): JComponent? {
        if (!takesReplies(thread)) return null
        val holder = Wrapper().apply { isOpaque = false }
        var shown: CoroutineScope? = null
        val state = combine(writing.editors.map { it[EditorKey.Reply(thread.id)] }.distinctUntilChanged(), writing.blockedReason) { editor, blocked -> editor to blocked }
        scope.onUi(holder, state) { (editor, blocked) ->
            shown?.cancel()
            val child = scope.supervisedChildScope()
            shown = child
            holder.setContent(
                when {
                    editor != null -> CommentEditorComponent.create(
                        child, project, editor, avatars, writing.currentUser.value, focusOwner = this,
                        place = CommentEditorComponent.Place(lines = 1, hint = UiCommentBundle.message("action.reply.placeholder"), source = source),
                    )
                    blocked == null && writing.canReply(thread) -> CommentEditorComponent.closed(replyField(thread), source)
                    else -> source?.let { FieldRow(listOf(it)) }
                },
            )
            holder.isVisible = holder.targetComponent != null
            holder.revalidate()
            holder.repaint()
        }
        return holder
    }

    /** See [org.willcodes.bitbrains.ui.comment.CommentComponents.newCommentField]. */
    fun newCommentField(scope: CoroutineScope): JComponent {
        val holder = Wrapper().apply { isOpaque = false }
        var shown: CoroutineScope? = null
        val state = combine(writing.editors.map { it[EditorKey.NewGeneral] }.distinctUntilChanged(), writing.blockedReason) { editor, blocked -> editor to blocked }
        scope.onUi(holder, state) { (editor, blocked) ->
            shown?.cancel()
            val child = scope.supervisedChildScope()
            shown = child
            holder.setContent(
                when {
                    editor != null -> CommentEditorComponent.create(
                        child, project, editor, avatars, writing.currentUser.value, focusOwner = EditorKey.NewGeneral,
                        place = CommentEditorComponent.Place(lines = 1, hint = UiCommentBundle.message("action.new.placeholder")),
                    )
                    blocked == null -> PromptField(UiCommentBundle.message("action.new.placeholder")) {
                        writing.newGeneral().requestFocus(EditorKey.NewGeneral)
                    }
                    else -> null
                },
            )
            holder.isVisible = holder.targetComponent != null
            holder.revalidate()
            holder.repaint()
        }
        return holder
    }

    /** See [org.willcodes.bitbrains.ui.comment.CommentComponents.orphanedEditors]. */
    fun orphanedEditors(scope: CoroutineScope): JComponent {
        val panel = JPanel(VerticalLayout(EDITOR_GAP)).apply {
            isOpaque = false
            isVisible = false
        }
        // One already shown is left as it is, with its caret, when another joins or leaves.
        val shown = LinkedHashMap<CommentEditorViewModel, Pair<CoroutineScope, JComponent>>()
        val state = combine(writing.orphaned, writing.editors) { keys, editors -> keys.mapNotNull { editors[it] } }.distinctUntilChanged()
        scope.onUi(panel, state) { editors ->
            (shown.keys - editors.toSet()).forEach { gone ->
                shown.remove(gone)?.let { (child, view) ->
                    child.cancel()
                    panel.remove(view)
                }
            }
            for (editor in editors) if (editor !in shown) {
                val child = scope.supervisedChildScope()
                val view = CommentEditorComponent.create(child, project, editor, avatars, writing.currentUser.value, focusOwner = this)
                shown[editor] = child to view
                panel.add(view)
            }
            panel.isVisible = editors.isNotEmpty()
            panel.revalidate()
            panel.repaint()
        }
        return panel
    }

    private fun replyField(thread: CommentThreadViewModel): JComponent =
        PromptField(UiCommentBundle.message("action.reply.placeholder")) { writing.reply(thread).requestFocus(this) }

    /**
     * How the last action on [target], a draft shown as [shown] or an item on Bitbucket, failed, plain text, with "Try
     * again" and "Dismiss" as icons; hidden otherwise.
     */
    private fun failureLine(scope: CoroutineScope, target: EntityId, shown: Draft?): JComponent {
        val error = plainLabel().apply { foreground = NamedColorUtil.getErrorForeground() }
        val panel = JPanel(LineLayout(JBUI.scale(IconControls.GAP), error)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, CommentLook.FIELD_FRAME)
            add(error)
            add(IconControls.button(IconControls.RETRY, UiCommentBundle.message("editor.retry")) { writing.retry(target, shown) })
            add(IconControls.button(IconControls.DISMISS, UiCommentBundle.message("action.dismiss")) { writing.dismiss(target) })
        }
        scope.showing(writing.actionState(target).value, writing.actionState(target)) { state ->
            panel.isVisible = state.failure != null
            error.text = state.failure?.message.orEmpty()
            error.toolTipText = (state.failure?.details ?: state.failure?.message)?.let { plainText(it) }
        }
        return panel
    }

    /** The one question before deleting a comment or discarding a draft. */
    private fun confirmDelete(isDraft: Boolean, parent: JComponent?): Boolean {
        val builder = if (isDraft) {
            MessageDialogBuilder.yesNo(UiCommentBundle.message("action.discard.confirm.title"), UiCommentBundle.message("action.discard.confirm.message"))
                .yesText(UiCommentBundle.message("action.discard.confirm.yes"))
        } else {
            MessageDialogBuilder.yesNo(UiCommentBundle.message("action.delete.confirm.title"), UiCommentBundle.message("action.delete.confirm.message"))
                .yesText(UiCommentBundle.message("action.delete.confirm.yes"))
        }.noText(UiCommentBundle.message("action.confirm.no"))
        return if (parent != null) builder.ask(parent) else builder.ask(project)
    }

    private fun <T> CoroutineScope.onUi(component: JComponent, flow: Flow<T>, show: (T) -> Unit) {
        launch(Dispatchers.EDT + ModalityState.any().asContextElement()) { flow.collect { show(it) } }
    }

    private companion object {
        /** Space between editors one above another. */
        const val EDITOR_GAP = 12
    }
}
