package org.willcodes.bitbrains.ui.review

import com.intellij.collaboration.ui.CollaborationToolsUIUtil
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.SetAsideDraftFile
import org.willcodes.bitbrains.core.drafts.SetAsideReason
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.ui.comment.CommentLook
import org.willcodes.bitbrains.ui.comment.LineLayout
import org.willcodes.bitbrains.ui.comment.ShrinkingRow
import org.willcodes.bitbrains.ui.comment.fullTextTooltip
import org.willcodes.bitbrains.ui.review.impl.BatchStatusRow
import org.willcodes.bitbrains.ui.review.impl.TriageLook
import org.willcodes.bitbrains.ui.review.impl.discardLink
import org.willcodes.bitbrains.ui.review.impl.show
import org.willcodes.bitbrains.ui.text.plainLabel
import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The bar above a review's comments: how many drafts there are and, at the right, "Discard All" as a link (which asks
 * first), "Publish All" and, as the main one, "Triage"; on a line of its own the progress and outcome of publishing (a failure names why, and the
 * button then resumes); and the draft files set aside, each with "Restore" (earlier copies) and "Discard" (which asks
 * first). Hidden while there is nothing to show.
 */
internal object ReviewBar {
    private const val GAP = TriageLook.GAP

    fun create(scope: CoroutineScope, project: Project, model: ReviewDrafts): JComponent {
        val count = CollaborationToolsUIUtil.createTagLabel(UiReviewBundle.message("review.drafts.tag"))
        val countText = plainLabel()
        val triage = JButton(UiReviewBundle.message("triage.open")).apply {
            isOpaque = false
            putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
            toolTipText = UiReviewBundle.message("triage.open.tooltip")
            addActionListener { DraftTriageTabs.getInstance(project).open(model.key) }
        }
        val publish = JButton(UiReviewBundle.message("review.publish.all")).apply { isOpaque = false }
        // The drafts as this bar last showed them: publishing is about those, not about what they are by the click.
        var shown = emptyList<Draft>()
        publish.addActionListener {
            // Resuming publishing some drafts publishes those again, not every draft.
            val resumes = (model.publishState.value as? PublishAllState.Failed)?.verdictFailed == false
            if (resumes) model.resumePublishing(shown) else model.publishAll(shown)
        }
        val discard = discardLink(UiReviewBundle.message("review.discard.all")) { event ->
            if (confirm(project, event.source as? JComponent, model.drafts.value.size)) model.discardAll()
        }.apply { border = JBUI.Borders.emptyRight(CommentLook.FIELD_FRAME) }
        val dismiss = ActionLink(UiReviewBundle.message("review.dismiss")) { model.dismiss() }.apply { isVisible = false }
        val row = JPanel(BorderLayout(JBUI.scale(GAP), 0)).apply {
            isOpaque = false
            add(JPanel(LineLayout(JBUI.scale(GAP), countText)).apply {
                isOpaque = false
                add(count)
                add(countText)
            }, BorderLayout.CENTER)
            add(JPanel(LineLayout(JBUI.scale(TriageLook.BUTTON_GAP))).apply {
                isOpaque = false
                add(discard)
                add(publish)
                add(triage)
            }, BorderLayout.EAST)
        }
        val statusRow = BatchStatusRow(dismiss)
        val setAsideRows = JPanel(VerticalLayout(GAP / 2)).apply { isOpaque = false }
        val panel = JPanel(VerticalLayout(GAP / 2)).apply {
            isOpaque = false
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(TriageLook.LINE), JBUI.Borders.empty(GAP / 2, 0, GAP, 0))
            add(row)
            add(statusRow)
            add(setAsideRows)
            isVisible = false
        }

        val state = combine(model.drafts, model.publishState, model.discardState, model.blockedReason) { drafts, publishing, discarding, blocked ->
            BarState(drafts, Publishable.included(drafts, unplaceable = model.unplaceable()).size, publishing, discarding, blocked)
        }
        scope.onUi(state) { bar ->
            if (bar.publish is PublishAllState.Finished || bar.publish is PublishAllState.Failed) model.resultShown()
            val busy = bar.publish is PublishAllState.Publishing || bar.discard is DiscardAllState.Discarding
            shown = bar.drafts
            val any = bar.drafts.isNotEmpty()
            countText.text = UiReviewBundle.message("review.drafts.count", bar.drafts.size)
            countText.toolTipText = plainText(countText.text)
            val resumable = bar.publish is PublishAllState.Failed && !bar.publish.verdictFailed
            publish.text = UiReviewBundle.message(if (resumable) "review.publish.resume" else "review.publish.all")
            // A choice that stopped can be resumed whatever publishing all would post.
            val chosen = resumable && bar.publish.selection != null
            publish.isEnabled = !busy && bar.blocked == null && (bar.publishable > 0 || chosen)
            publish.toolTipText = when {
                bar.blocked != null -> bar.blocked
                bar.publishable == 0 && bar.notAccepted > 0 -> UiReviewBundle.message("review.publish.not.accepted", bar.notAccepted)
                bar.publishable == 0 -> UiReviewBundle.message("review.publish.nothing")
                bar.drafts.any { it.isByAgent } -> UiReviewBundle.message("review.publish.all.tooltip")
                else -> UiReviewBundle.message("review.publish.all.tooltip.own")
            }
            discard.show(isShown = true, isUsable = !busy)
            val (text, error, details) = statusText(bar)
            statusRow.show(text, busy, error, details)
            dismiss.isVisible = !busy && (bar.publish is PublishAllState.Failed || bar.publish is PublishAllState.Finished || bar.discard is DiscardAllState.Incomplete)
            row.isVisible = any
            panel.isVisible = row.isVisible || statusRow.isVisible || setAsideRows.componentCount > 0
            panel.revalidate()
            panel.repaint()
        }
        scope.onUi(model.setAside) { files ->
            setAsideRows.removeAll()
            files.forEach { setAsideRows.add(setAsideRow(scope, project, model, it)) }
            panel.isVisible = row.isVisible || statusRow.isVisible || files.isNotEmpty()
            panel.revalidate()
            panel.repaint()
        }
        return panel
    }

    private data class BarState(
        val drafts: List<Draft>,
        val publishable: Int,
        val publish: PublishAllState,
        val discard: DiscardAllState,
        val blocked: String?,
    ) {
        /** The drafts by an agent that publishing all leaves out until the user accepts them. */
        val notAccepted: Int get() = drafts.count { it.awaitsAcceptance }
    }

    /** The status text of [bar], whether it reports a failure, and details for its tooltip. */
    private fun statusText(bar: BarState): Triple<String, Boolean, String?> = when (val publishing = bar.publish) {
        is PublishAllState.Publishing -> Triple(UiReviewBundle.message("review.publish.progress", publishing.done + 1, publishing.total), false, null)
        is PublishAllState.Failed -> Triple(
            publishing.text(),
            true,
            publishing.details,
        )
        is PublishAllState.Finished -> Triple(
            publishing.text("review.publish.done.kept"),
            false,
            null,
        )
        PublishAllState.Idle -> when (val discarding = bar.discard) {
            DiscardAllState.Discarding -> Triple(UiReviewBundle.message("review.discarding"), false, null)
            is DiscardAllState.Incomplete -> Triple(discarding.message, true, null)
            DiscardAllState.Idle -> Triple(
                when {
                    bar.drafts.isEmpty() -> ""
                    bar.blocked != null -> bar.blocked
                    bar.notAccepted > 0 -> UiReviewBundle.message("review.publish.not.accepted", bar.notAccepted)
                    else -> ""
                },
                false,
                null,
            )
        }
    }

    private fun setAsideRow(scope: CoroutineScope, project: Project, model: ReviewDrafts, file: SetAsideDraftFile): JComponent {
        val text = plainLabel(reasonText(file.reason)).apply {
            foreground = UIUtil.getContextHelpForeground()
            toolTipText = fullTextTooltip(reasonText(file.reason), plainText(file.keptAt))
        }
        val restore = ActionLink(UiReviewBundle.message("review.set.aside.restore")) { model.restore(file) }.apply {
            isVisible = file.canRestore
            toolTipText = UiReviewBundle.message("review.set.aside.restore.tooltip")
        }
        val discard = ActionLink(UiReviewBundle.message("review.set.aside.discard")) { event ->
            val parent = event.source as? JComponent
            val builder = MessageDialogBuilder.yesNo(UiReviewBundle.message("review.set.aside.discard.title"), UiReviewBundle.message("review.set.aside.discard.message"))
                .yesText(UiReviewBundle.message("review.set.aside.discard.yes"))
                .noText(UiReviewBundle.message("review.cancel"))
            if (if (parent != null) builder.ask(parent) else builder.ask(project)) model.discard(file)
        }.apply { isVisible = file.canDiscard }
        val outcome = plainLabel().apply { isVisible = false }
        val row = ShrinkingRow(JBUI.scale(GAP), listOf(text, restore, discard, outcome), shrinking = listOf(text, outcome))
        scope.onUi(model.setAsideState(file)) { state ->
            restore.show(file.canRestore, isUsable = !state.busy)
            discard.show(file.canDiscard, isUsable = !state.busy)
            outcome.text = state.message.orEmpty()
            outcome.toolTipText = fullTextTooltip(outcome.text)
            outcome.foreground = if (state.failed) NamedColorUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
            outcome.isVisible = state.message != null
        }
        return row
    }

    /** What a set-aside entry says about why the drafts are not in use. */
    fun reasonText(reason: SetAsideReason): String = when (reason) {
        SetAsideReason.EARLIER_COPY -> UiReviewBundle.message("review.set.aside.earlier")
        SetAsideReason.NEWER_FORMAT -> UiReviewBundle.message("review.set.aside.newer")
        SetAsideReason.UNREADABLE -> UiReviewBundle.message("review.set.aside.unreadable")
        SetAsideReason.INACCESSIBLE -> UiReviewBundle.message("review.set.aside.inaccessible")
        SetAsideReason.OPEN_ELSEWHERE -> UiReviewBundle.message("review.set.aside.elsewhere")
    }

    private fun confirm(project: Project, parent: JComponent?, count: Int): Boolean {
        val builder = MessageDialogBuilder.yesNo(UiReviewBundle.message("review.discard.all.title"), UiReviewBundle.message("review.discard.all.message", count))
            .yesText(UiReviewBundle.message("review.discard.all.yes"))
            .noText(UiReviewBundle.message("review.cancel"))
        return if (parent != null) builder.ask(parent) else builder.ask(project)
    }

    private fun <T> CoroutineScope.onUi(flow: Flow<T>, show: (T) -> Unit) {
        launch(Dispatchers.EDT + ModalityState.any().asContextElement()) { flow.collect { show(it) } }
    }
}
