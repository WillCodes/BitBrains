package org.willcodes.bitbrains.ui.comment.impl

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import org.willcodes.bitbrains.core.model.LoggedFailure
import org.willcodes.bitbrains.ui.comment.CommentActionSlot
import org.willcodes.bitbrains.ui.comment.CommentActions
import org.willcodes.bitbrains.ui.comment.CommentActionsContributor
import org.willcodes.bitbrains.ui.comment.CommentOperation
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentViewModel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * The controls of [primary] followed by those of [others] in each slot: side by side in a comment's header and a
 * thread's status line, one below the other below a body or a thread. Editing in place is [primary]'s alone.
 */
internal class CombinedCommentActions(
    private val primary: CommentActions,
    private val others: List<CommentActions>,
) : CommentActions {
    override fun create(slot: CommentActionSlot, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? =
        combine(slot, listOfNotNull(primary.create(slot, thread, comment)) + others.mapNotNull { guarded(it) { create(slot, thread, comment) } })

    override fun create(scope: CoroutineScope, slot: CommentActionSlot, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? =
        combine(slot, listOfNotNull(primary.create(scope, slot, thread, comment)) + others.mapNotNull { guarded(it) { create(scope, slot, thread, comment) } })

    override fun reply(scope: CoroutineScope, thread: CommentThreadViewModel, source: JComponent): JComponent? {
        val own = primary.reply(scope, thread, source) ?: return null
        val slot = CommentActionSlot.REPLY
        return combine(slot, listOf(own) + others.mapNotNull { guarded(it) { create(scope, slot, thread, thread.root) } })
    }

    override fun editing(comment: CommentViewModel): Flow<Boolean>? = primary.editing(comment)

    override fun editor(scope: CoroutineScope, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? =
        primary.editor(scope, thread, comment)

    override fun operation(operation: CommentOperation, scope: CoroutineScope, thread: CommentThreadViewModel?, comment: CommentViewModel): (() -> Unit)? =
        primary.operation(operation, scope, thread, comment)
            ?: others.firstNotNullOfOrNull { other -> guarded(other) { operation(operation, scope, thread, comment) } }

    override fun replacedLines(thread: CommentThreadViewModel?, comment: CommentViewModel): (suspend () -> String?)? =
        primary.replacedLines(thread, comment) ?: others.firstNotNullOfOrNull { other -> guarded(other) { replacedLines(thread, comment) } }

    override fun newComment(): (() -> Unit)? = primary.newComment()

    private fun combine(slot: CommentActionSlot, controls: List<JComponent>): JComponent? = when (controls.size) {
        0 -> null
        1 -> controls.single()
        else -> {
            val vertical = slot == CommentActionSlot.REPLY || slot == CommentActionSlot.BELOW_BODY
            JPanel(if (vertical) VerticalLayout(GAP) else HorizontalLayout(LINK_GAP, SwingConstants.CENTER)).apply {
                isOpaque = false
                controls.forEach(::add)
            }
        }
    }

    companion object {
        private const val GAP = 4

        /** Space between the controls of a header row: the same as between the links of one group. */
        private const val LINK_GAP = 4

        /** [primary] alone when there are no [others], otherwise the two combined. */
        fun of(primary: CommentActions, others: List<CommentActions>): CommentActions =
            if (others.isEmpty()) primary else CombinedCommentActions(primary, others)

        private val LOG = logger<CombinedCommentActions>()

        /**
         * What each registered [CommentActionsContributor] gives through [give]; none while no application runs. A
         * contributor that fails is left out, so the comments still show with the others' controls.
         */
        fun contributed(give: (CommentActionsContributor) -> CommentActions?): List<CommentActions> {
            if (ApplicationManager.getApplication() == null) return emptyList()
            return CommentActionsContributor.EP_NAME.extensionList.mapNotNull { contributor -> guarded(contributor) { give(this) } }
        }

        /** [block] run on [source]; null, logged, when it fails other than by being cancelled. */
        private fun <S : Any, T> guarded(source: S, block: S.() -> T?): T? = try {
            source.block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            if (e is ControlFlowException) throw e
            LOG.warn("Comment controls of ${source.javaClass.name} failed and are left out", LoggedFailure(e))
            null
        } catch (e: LinkageError) {
            // Whole: its message is the class or method missing in this IDE, never text from outside.
            LOG.warn("Comment controls of ${source.javaClass.name} failed and are left out", e)
            null
        }
    }
}
