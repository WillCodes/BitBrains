@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.willcodes.bitbrains.ui.actions.impl

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.HtmlBuilder
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.ui.actions.ReviewActionRequest
import org.willcodes.bitbrains.ui.actions.ReviewActions
import org.willcodes.bitbrains.ui.actions.SubmitItem
import org.willcodes.bitbrains.ui.actions.SubmitOutcome
import org.willcodes.bitbrains.ui.actions.SubmitReviewViewModel
import org.willcodes.bitbrains.ui.actions.SubmitVerdict
import org.willcodes.bitbrains.ui.actions.UiActionsBundle
import org.willcodes.bitbrains.ui.comment.LineLayout
import org.willcodes.bitbrains.ui.review.DraftTriageTabs
import org.willcodes.bitbrains.ui.review.ReviewWritings
import org.willcodes.bitbrains.ui.tasks.TaskWritings
import org.willcodes.bitbrains.ui.text.plainLabel
import org.willcodes.bitbrains.ui.text.withHtmlDisabled
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.ButtonGroup
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable

/** The project's scope for the action dialogs; each dialog runs in a child of it, ended when the dialog closes. */
@Service(Service.Level.PROJECT)
internal class ActionDialogScope(val scope: CoroutineScope) {
    companion object {
        fun child(project: Project): CoroutineScope = project.service<ActionDialogScope>().scope.supervisedChildScope()
    }
}

/** Opens the merge dialog for [key]'s pull request. */
internal fun showMergeDialog(project: Project, key: ReviewKey) {
    val scope = ActionDialogScope.child(project)
    val session = project.service<PullRequestSessions>().acquire(key, scope)
    val server = service<AccountRegistry>().find(key.account)?.capabilities ?: ServerCapabilities.CLOUD
    val vm = MergeViewModelImpl(scope, session, ReviewActions.getInstance(project), server.buildStatuses, server.knownMergeMessage)
    MergeDialog(project, scope, vm).show()
}

/** Opens the submit-review dialog for [key]'s pull request. */
internal fun showSubmitReviewDialog(project: Project, key: ReviewKey) {
    val scope = ActionDialogScope.child(project)
    SubmitReviewDialog(project, scope, submitReviewViewModel(project, key, scope)) {
        DraftTriageTabs.getInstance(project).open(key)
    }.show()
}

/**
 * What the submit-review dialog of [key]'s pull request shows, held for as long as [scope] runs. It follows everything
 * that decides what is sent: the drafts, the editors open on them, and the comments that drafts are replies to.
 */
internal fun submitReviewViewModel(project: Project, key: ReviewKey, scope: CoroutineScope): SubmitReviewViewModel {
    val session = project.service<PullRequestSessions>().acquire(key, scope)
    val writing = ReviewWritings.getInstance(project).adopt(key, scope, session)
    val comments = writing.comments.editors.flatMapLatest { open ->
        if (open.isEmpty()) flowOf(Unit) else combine(open.values.map { editor -> combine(editor.text, editor.status) { _, _ -> } }) { }
    }
    // Task drafts open in a task editor are kept back too, so their editors are followed as well.
    val tasks = TaskWritings.getInstance(project).find(key)?.editors?.flatMapLatest { open ->
        if (open.isEmpty()) flowOf(Unit) else combine(open.values.map { editor -> combine(editor.text, editor.status) { _, _ -> } }) { }
    } ?: flowOf(Unit)
    val changes = combine(comments, tasks, session.comments) { _, _, _ -> }
    return SubmitReviewViewModel(scope, writing.drafts, ReviewActions.getInstance(project), changes)
}

/**
 * Asks to decline a pull request, naming it, with an optional reason. Declining is sent when the user confirms, and
 * its outcome shown where the action was started (in the view, or as a notification). When it cannot be sent because
 * another action of the pull request runs, the dialog stays open with the typed reason and says why.
 */
internal class DeclineDialog(
    project: Project,
    private val subject: String,
    private val send: (String?) -> Boolean,
) : DialogWrapper(project, true) {
    private val reason = JBTextArea(4, 50).withHtmlDisabled().apply {
        lineWrap = true
        wrapStyleWord = true
    }

    /** The reason typed, or null when none. */
    val reasonText: String? get() = reason.text.trim().ifEmpty { null }

    init {
        title = UiActionsBundle.message("decline.title")
        setOKButtonText(UiActionsBundle.message("decline.ok"))
        init()
    }

    // Public so the dialog's content can be had without its window.
    public override fun createCenterPanel(): JComponent = JPanel(VerticalLayout(8)).apply {
        add(plainLabel(UiActionsBundle.message("decline.question", subject)))
        add(JBLabel(UiActionsBundle.message("decline.reason")))
        add(JBScrollPane(reason).apply { preferredSize = Dimension(JBUI.scale(420), JBUI.scale(90)) })
    }

    override fun getPreferredFocusedComponent(): JComponent = reason

    override fun doOKAction() {
        if (confirm()) super.doOKAction()
    }

    /** Sends the decline; false, keeping the dialog and its text, when another action runs. */
    fun confirm(): Boolean {
        if (send(reasonText)) return true
        setErrorText(UiActionsBundle.message("decline.busy"))
        return false
    }

    companion object {
        /** Asks to decline [key]'s pull request and sends it when confirmed. */
        fun ask(project: Project, key: ReviewKey, subject: String, notifyOutcome: Boolean) {
            DeclineDialog(project, subject) { reason ->
                ReviewActions.getInstance(project).run(key, ReviewActionRequest.Decline(reason), notifyOutcome)
            }.show()
        }
    }
}

/**
 * Submitting a review: the drafts to be published and those kept back with why, the verdict to end with, and the
 * outcome; when the verdict was skipped or failed, it offers to apply it alone. The button named for what will be sent
 * is the confirmation; it is off when that is nothing. A verdict that the drafts kept back stand in the way of is not in
 * its name, and is said to be left out before anything is sent.
 */
internal class SubmitReviewDialog(
    project: Project,
    private val scope: CoroutineScope,
    private val vm: SubmitReviewViewModel,
    /** Opens the triage view of the drafts; the dialog closes first. */
    private val openTriage: (() -> Unit)? = null,
) : DialogWrapper(project, true) {
    private val list = SubmitList().apply { isOpaque = false }
    private val verdicts = SubmitVerdict.entries.associateWith { JBRadioButton(it.text) }

    /** Says that the chosen verdict will not be applied; its line is always there, so what is below it stays in place. */
    private val withoutVerdict = plainLabel(NOTHING_TO_SAY).apply { foreground = NamedColorUtil.getErrorForeground() }
    private val status = plainLabel()
    private val spinner = JBLabel(AnimatedIcon.Default()).apply { isVisible = false }
    private val applyAlone = ActionLink("") {
        if (vm.applyVerdictAlone()) close(OK_EXIT_CODE)
    }.apply { isVisible = false }

    /** The drafts as this dialog last showed them: submitting is about those. */
    private var shown: List<SubmitItem> = emptyList()

    init {
        title = UiActionsBundle.message("submit.title")
        refreshSubmit()
        Disposer.register(disposable) { scope.cancel() }
        val group = ButtonGroup()
        verdicts.forEach { (verdict, button) ->
            group.add(button)
            button.addActionListener { if (button.isSelected) vm.choose(verdict) }
        }
        init()
        bindWhenShown(scope, ::bind)
    }

    /** Follows the view model, writing into the dialog through [ui]. */
    internal fun bind(ui: DialogBinder) {
        ui.bind(vm.items, ::showItems)
        ui.bind(vm.verdict) {
            verdicts[it]?.isSelected = true
            refreshSubmit()
        }
        ui.bind(vm.outcome) { refreshStatus() }
        ui.bind(vm.blocked) { refreshStatus() }
        ui.bind(vm.verdictToApplyAlone) { refreshStatus() }
    }

    // Public so the dialog's content can be had without its window.
    public override fun createCenterPanel(): JComponent = JPanel(VerticalLayout(8)).apply {
        add(JBScrollPane(list).apply {
            preferredSize = Dimension(JBUI.scale(520), JBUI.scale(200))
            border = JBUI.Borders.empty()
            // The lines are shortened to the width there is.
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        })
        openTriage?.let { open ->
            add(ActionLink(UiActionsBundle.message("submit.triage")) {
                close(CANCEL_EXIT_CODE)
                open()
            })
        }
        add(JBLabel(UiActionsBundle.message("submit.verdict")))
        verdicts.values.forEach(::add)
        add(withoutVerdict)
        add(JPanel(VerticalLayout(4)).apply {
            isOpaque = false
            add(spinner)
            add(status)
            add(applyAlone)
        })
    }

    private fun showItems(items: List<SubmitItem>) {
        shown = items
        list.removeAll()
        val published = items.filter { it.kept == null }
        val kept = items.filter { it.kept != null }
        list.add(plainLabel(UiActionsBundle.message("submit.published.header", published.size)).apply { font = JBUI.Fonts.label().asBold() })
        if (published.isEmpty() && SubmitReviewViewModel.allowsVerdict(items)) list.add(plainLabel(UiActionsBundle.message("submit.nothing")).apply { foreground = UIUtil.getContextHelpForeground() })
        published.forEach { list.add(draftLine(it)) }
        if (kept.isNotEmpty()) {
            list.add(plainLabel(UiActionsBundle.message("submit.kept.header", kept.size)).apply { font = JBUI.Fonts.label().asBold() })
            kept.forEach { list.add(draftLine(it)) }
        }
        list.revalidate()
        list.repaint()
        refreshSubmit()
    }

    /** [item] on one line, cut short when there is no room for it, but never why it is kept back; the tooltip has more of it. */
    private fun draftLine(item: SubmitItem): JComponent {
        val text = plainLabel(item.label)
        val why = item.kept?.let { plainLabel(UiActionsBundle.message("submit.kept.why", it.text)) }
        val lines = item.tooltip.lines().map(HtmlChunk::text)
        val whole = HtmlBuilder().appendWithSeparators(HtmlChunk.br(), lines).wrapWith(HtmlChunk.html()).toString()
        return JPanel(LineLayout(JBUI.scale(4), shrinking = text)).apply {
            isOpaque = false
            listOfNotNull(text, why).forEach { part ->
                part.toolTipText = whole
                if (item.kept != null) part.foreground = UIUtil.getContextHelpForeground()
                add(part)
            }
        }
    }

    /** Names the button for what submitting does now, with the drafts really sent; off when that is nothing. It keeps its name while they are sent. */
    private fun refreshSubmit() {
        val publishing = vm.outcome.value is SubmitOutcome.Publishing
        val drafts = shown.count { it.kept == null }
        val chosen = vm.verdict.value
        val isLeftOut = vm.leavesVerdictOut(shown)
        val verdict = if (isLeftOut) SubmitVerdict.COMMENT else chosen
        if (!publishing) {
            setOKButtonText(verdict.submitText(drafts))
            // Once it was left out, the outcome says so.
            val note = if (isLeftOut && vm.outcome.value !is SubmitOutcome.VerdictSkipped) chosen.leftOutText(SubmitReviewViewModel.inTheWayOfVerdict(shown)) else null
            withoutVerdict.text = note ?: NOTHING_TO_SAY
            withoutVerdict.toolTipText = note?.let(::plainText)
        }
        isOKActionEnabled = !publishing && vm.blocked.value == null && (drafts > 0 || verdict != SubmitVerdict.COMMENT)
    }

    private fun refreshStatus() {
        val outcome = vm.outcome.value
        val publishing = outcome is SubmitOutcome.Publishing
        spinner.isVisible = publishing
        val (text, error) = when (outcome) {
            SubmitOutcome.Idle -> (vm.blocked.value ?: "") to (vm.blocked.value != null)
            is SubmitOutcome.Publishing -> UiActionsBundle.message("submit.publishing", outcome.done, outcome.total) to false
            is SubmitOutcome.Done -> withHeldBack(doneText(outcome), outcome.changed, outcome.linesNews) to outcome.hasNews
            is SubmitOutcome.VerdictSkipped -> withHeldBack(UiActionsBundle.message(if (outcome.wasLeftOut) "submit.verdict.was.left.out" else "submit.verdict.skipped", outcome.published, outcome.kept), outcome.changed, outcome.linesNews) to true
            is SubmitOutcome.VerdictFailed -> UiActionsBundle.message("submit.verdict.failed", outcome.published, outcome.message) to true
            is SubmitOutcome.Failed -> outcome.text to true
        }
        status.text = text
        status.toolTipText = text.takeIf { it.isNotEmpty() }?.let(::plainText)
        status.foreground = if (error) NamedColorUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
        val alone = vm.verdictToApplyAlone.value
        applyAlone.isVisible = alone != null && !publishing
        applyAlone.text = alone?.let { UiActionsBundle.message("submit.apply.verdict.alone", it.text) }.orEmpty()
        refreshSubmit()
        verdicts.values.forEach { it.isEnabled = !publishing }
        // Drafts held back only while publishing are told here, so the dialog stays until the user has seen it.
        if (outcome is SubmitOutcome.Done && !outcome.hasNews) {
            vm.dismiss()
            close(OK_EXIT_CODE)
        }
    }

    /** Whether it says something the list of drafts did not say before. */
    private val SubmitOutcome.Done.hasNews: Boolean get() = changed > 0 || linesNews != null

    private fun doneText(outcome: SubmitOutcome.Done): String = listOfNotNull(
        if (outcome.published == 0 && outcome.kept == 0) UiActionsBundle.message("submit.done.nothing") else UiActionsBundle.message("submit.done", outcome.published),
        outcome.kept.takeIf { it > 0 && outcome.published > 0 }?.let { UiActionsBundle.message("submit.kept", it) },
    ).joinToString(" ")

    private fun withHeldBack(text: String, changed: Int, linesNews: String?): String =
        listOfNotNull(text, changed.takeIf { it > 0 }?.let { UiActionsBundle.message("submit.changed", it) }, linesNews).joinToString(" ")

    override fun doCancelAction() {
        // Told here already, so it is not told again elsewhere.
        if (vm.outcome.value is SubmitOutcome.Done) vm.dismiss()
        super.doCancelAction()
    }

    override fun doOKAction() {
        // Stays open while publishing; closes itself when everything went out.
        vm.submit(shown)
    }

    private companion object {
        /** An empty line, as high as one with text. */
        const val NOTHING_TO_SAY = " "
    }

    /** The lines of the drafts, as wide as the view that scrolls them. */
    private class SubmitList : JPanel(VerticalLayout(2)), Scrollable {
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

        override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(16)

        override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = visibleRect.height

        override fun getScrollableTracksViewportWidth(): Boolean = true

        override fun getScrollableTracksViewportHeight(): Boolean = false
    }
}
