package org.willcodes.bitbrains.ui.actions.impl

import com.intellij.icons.AllIcons
import com.intellij.ide.ActivityTracker
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.HtmlBuilder
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import org.willcodes.bitbrains.compat.collab.bind
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.MergeReadiness
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.ui.actions.ActionRunState
import org.willcodes.bitbrains.ui.actions.CheckState
import org.willcodes.bitbrains.ui.actions.FailureNext
import org.willcodes.bitbrains.ui.actions.MergeAvailability
import org.willcodes.bitbrains.ui.actions.MergeCheckRow
import org.willcodes.bitbrains.ui.actions.MergeChecksView
import org.willcodes.bitbrains.ui.actions.MergeDecision
import org.willcodes.bitbrains.ui.actions.PullRequestActionDataKeys
import org.willcodes.bitbrains.ui.actions.PullRequestActionIds
import org.willcodes.bitbrains.ui.actions.PullRequestPermissions
import org.willcodes.bitbrains.ui.actions.ReviewActionRequest
import org.willcodes.bitbrains.ui.actions.ReviewActions
import org.willcodes.bitbrains.ui.actions.UiActionsBundle
import org.willcodes.bitbrains.ui.actions.UnsentDrafts
import org.willcodes.bitbrains.ui.comment.ShrinkingRow
import org.willcodes.bitbrains.ui.comment.fullTextTooltip
import org.willcodes.bitbrains.ui.details.CollapsibleSection
import org.willcodes.bitbrains.ui.details.DetailsSlot
import org.willcodes.bitbrains.ui.details.DetailsSlotContext
import org.willcodes.bitbrains.ui.details.FoldingSection
import org.willcodes.bitbrains.ui.details.PullRequestDetailsSlotProvider
import org.willcodes.bitbrains.ui.details.SectionStatus
import org.willcodes.bitbrains.ui.icons.ReviewIcons
import org.willcodes.bitbrains.ui.review.DraftTriageTabs
import org.willcodes.bitbrains.ui.tasks.TaskCounts
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.plainLabel
import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants

/** The toolbar place of the actions in the details view. */
internal const val DETAILS_PLACE: String = "BitBrains.Details"

/**
 * Fills the details view's slots: the review actions with the user's own verdict and the last action's outcome, the
 * branch actions, the merge checks, and the bottom's draft and merge buttons. [updateToolbars] has toolbars look at their
 * actions again, which they otherwise do only after some activity.
 */
internal class ActionsDetailsSlots(
    private val updateToolbars: () -> Unit = { ActivityTracker.getInstance().inc() },
    private val openTriage: (Project, ReviewKey) -> Unit = { project, key -> DraftTriageTabs.getInstance(project).open(key) },
) : PullRequestDetailsSlotProvider {
    override fun create(slot: DetailsSlot, scope: CoroutineScope, context: DetailsSlotContext): JComponent? = when (slot) {
        DetailsSlot.REVIEW_ACTIONS -> reviewActions(scope, context)
        DetailsSlot.BRANCH_ACTIONS -> toolbar(PullRequestActionIds.BRANCH_GROUP, ActionHost(context))
        DetailsSlot.MERGE_CHECKS -> mergeChecks(scope, context)
        DetailsSlot.BOTTOM_ACTIONS -> bottomActions(scope, context)
        else -> null
    }

    /**
     * The view's bottom actions: at the left end how many drafts there are, a link that opens them in Triage, whatever
     * the state of the pull request; at the right one, on an open pull request, what speaks against merging, then the button that changes
     * between draft and ready, then Merge, which is always the last one at the right.
     *
     * Merge is the view's default (blue) button except on a draft the user can mark as ready, where that is. It is
     * enabled only when the pull request can be merged, with the reason as its tooltip when it cannot. It opens the merge
     * dialog, which asks before merging. What speaks against a merge that can still be made stands before the buttons as
     * a warning: the text of a single one, or how many there are, with all of them in the tooltip; where the view is too
     * narrow for that, only their number shows beside the icon, and the buttons stay whole.
     */
    private fun bottomActions(scope: CoroutineScope, context: DetailsSlotContext): JComponent {
        val merge = JButton(UiActionsBundle.message("details.merge")).apply {
            putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
            addActionListener { showMergeDialog(context.project, context.key) }
        }
        val draft = DraftButton(context)
        val warning = WarningLabel()
        val drafts = DraftsLink { openTriage(context.project, context.key) }
        val buttons = JPanel(HorizontalLayout(8, SwingConstants.CENTER)).apply {
            isOpaque = false
            isVisible = false
            add(draft.button)
            add(merge)
        }
        val row = BottomRow(drafts, warning, buttons).apply { isVisible = false }
        val session = context.session
        session.load(setOf(SessionPart.MERGE_READINESS))
        val state = combine(
            session.details,
            session.mergeReadiness,
            ReviewActions.getInstance(context.project).state(context.key),
            session.statuses,
            taskNumbers(session),
        ) { details, readiness, actions, statuses, (openTasks, draftTasks) ->
            val pr = details.lastValue?.takeIf { it.id == context.key.pr }
            BottomState(
                merge = MergeAvailability.of(pr, readiness, actions, session.capabilities, statuses.lastValue.takeIf { context.viewModel.showsBuilds }, openTasks, draftTasks),
                draftChange = pr?.takeIf { mayChangeDraft(context, it, readiness) }?.let { if (it.draft) DraftChange.MARK_READY else DraftChange.CONVERT_TO_DRAFT },
                accepting = actions.accepting,
            )
        }
        scope.bind(state) { (availability, draftChange, accepting) ->
            draft.show(draftChange, accepting)
            merge.putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, draftChange != DraftChange.MARK_READY)
            merge.repaint()
            buttons.isVisible = availability.shown
            row.isVisible = buttons.isVisible || drafts.isVisible
            merge.isEnabled = availability.enabled
            // The reason may name a merge check Bitbucket reported, so it is shown literally.
            merge.toolTipText = OutsideText.html(availability.reason ?: UiActionsBundle.message("details.merge.tooltip"))
            warning.isVisible = availability.warnings.isNotEmpty()
            warning.show(
                availability.warnings.singleOrNull()?.takeIf { it.length <= MAX_WARNING_TEXT } ?: UiActionsBundle.message("details.merge.warnings", availability.warnings.size),
                availability.warnings.size,
            )
            warning.toolTipText = warningsTooltip(availability.warnings)
        }
        scope.bind(UnsentDrafts.numbers(session)) { numbers ->
            drafts.show(numbers.all)
            row.isVisible = buttons.isVisible || drafts.isVisible
        }
        return row
    }

    /** All of [warnings], a line each, shown literally as they may name a check from outside. */
    private fun warningsTooltip(warnings: List<String>): String? {
        if (warnings.isEmpty()) return null
        val lines = listOf(UiActionsBundle.message("details.merge.warnings.tooltip")) + warnings
        return HtmlBuilder().appendWithSeparators(HtmlChunk.br(), lines.map(HtmlChunk::text)).wrapWith(HtmlChunk.html()).toString()
    }

    private fun reviewActions(scope: CoroutineScope, context: DetailsSlotContext): JComponent {
        val host = ActionHost(context)
        val verdict = plainLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        val outcome = OutcomeRow(context)
        host.add(JPanel(VerticalLayout(4)).apply {
            isOpaque = false
            add(JPanel(HorizontalLayout(8)).apply {
                isOpaque = false
                add(toolbar(PullRequestActionIds.REVIEW_GROUP, host))
                add(verdict)
            })
            add(outcome.component)
        }, BorderLayout.CENTER)

        val me = service<AccountRegistry>().find(context.key.account)?.user
        scope.bind(combine(context.session.details, context.session.currentUser) { details, user -> details.lastValue to (me ?: user) }) { (pr, user) ->
            val mine = user?.let { pr?.verdictOf(it) }
            verdict.text = when (mine) {
                ReviewVerdict.APPROVED -> UiActionsBundle.message("details.verdict.approved")
                ReviewVerdict.CHANGES_REQUESTED -> UiActionsBundle.message("details.verdict.changes")
                else -> ""
            }
            verdict.icon = when (mine) {
                ReviewVerdict.APPROVED -> ReviewIcons.APPROVED
                ReviewVerdict.CHANGES_REQUESTED -> ReviewIcons.CHANGES_REQUESTED
                else -> null
            }
        }
        scope.bind(ReviewActions.getInstance(context.project).state(context.key), outcome::show)
        // The number of drafts beside the icon, and how many of them the tooltip says are sent, follow the drafts.
        scope.bind(UnsentDrafts.numbers(context.session)) { updateToolbars() }
        return host
    }

    private fun mergeChecks(scope: CoroutineScope, context: DetailsSlotContext): JComponent {
        val section = CollapsibleSection(FoldingSection.MERGE_CHECKS, UiActionsBundle.message("merge.checks"))
        val session = context.session
        session.load(setOf(SessionPart.MERGE_READINESS))
        scope.bind(combine(session.details, session.mergeReadiness, session.statuses, taskNumbers(session)) { details, readiness, statuses, (openTasks, draftTasks) ->
            val pr = details.lastValue
            val ready = readiness.lastValue
            if (pr == null || ready == null || pr.state != PullRequestState.OPEN) null
            else shownChecks(pr, ready, statuses.lastValue.takeIf { context.viewModel.showsBuilds }, openTasks, session.capabilities, draftTasks)
        }) { shown ->
            shown?.let { (view, status) ->
                section.describe(view.rows.size, status)
                section.setContent(checksPanel(view.rows, view.conflicts))
            }
            section.component.isVisible = shown != null
        }
        section.component.isVisible = false
        return section.component
    }

    /** How many tasks of [session]'s pull request are open, null while unknown, and how many are drafts. */
    private fun taskNumbers(session: PullRequestSession): Flow<Pair<Int?, Int>> = combine(TaskCounts.openTaskCount(session), TaskCounts.draftTaskCount(session)) { open, drafts -> open to drafts }

    /** The merge checks as the details view shows them: the lines of [view], and [status] in the header. */
    internal data class ShownChecks(val view: MergeChecksView, val status: SectionStatus)

    /**
     * What the merge checks of [pr] show. The tasks panel beside them shows the open tasks, so no line repeats those; the
     * header counts them, and a line warns of the tasks that are only drafts, as the warning beside the Merge button does. What the plugin's own rules hold the merge back
     * for comes first, in place of the line that only informs of the same.
     */
    internal fun shownChecks(pr: PullRequest, readiness: MergeReadiness, statuses: List<BuildStatus>?, openTasks: Int?, capabilities: ServerCapabilities, draftTasks: Int = 0): ShownChecks {
        val ownRule = MergeDecision.ownRuleBroken(pr, capabilities)
        fun view(withTasks: Boolean): MergeChecksView {
            val view = MergeChecksView.of(pr, readiness, statuses, openTasks, withTasks, capabilities, draftTasks)
            if (ownRule == null) return view
            val changes = pr.participants.count { it.verdict == ReviewVerdict.CHANGES_REQUESTED }
            val same = if (changes > 0) UiActionsBundle.message("checks.changes.requested", changes) else UiActionsBundle.message("checks.approvals", 0)
            val others = view.rows.filterNot { it.state == CheckState.INFO && it.text == same }
            return view.copy(rows = listOf(MergeCheckRow(ownRule, CheckState.FAILED, blocking = true)) + others)
        }
        return ShownChecks(view(withTasks = false), checksStatus(view(withTasks = true)))
    }

    /**
     * What the header of the merge checks says about [view]: how many block the merge, warn, or are not decided yet, with
     * the icon and colour of the worst, and those lines as its details.
     */
    private fun checksStatus(view: MergeChecksView): SectionStatus {
        val blocking = view.blockers.map { it.text }
        val warnings = view.warnings.map { it.text }
        // One that is not decided yet and blocks keeps Merge off until it is.
        val (awaited, pending) = view.rows.filter { it.state == CheckState.PENDING || it.state == CheckState.UNDECIDED }.partition { it.blocking }
        val counts = listOfNotNull(
            blocking.size.takeIf { it > 0 }?.let { UiActionsBundle.message("merge.checks.blocking", it) },
            awaited.size.takeIf { it > 0 }?.let { UiActionsBundle.message("merge.checks.blocking.undecided", it) },
            warnings.size.takeIf { it > 0 }?.let { UiActionsBundle.message("merge.checks.warnings", it) },
            pending.size.takeIf { it > 0 }?.let { UiActionsBundle.message("merge.checks.pending", it) },
        )
        val severity = when {
            blocking.isNotEmpty() -> SectionStatus.Severity.ERROR
            warnings.isNotEmpty() || awaited.isNotEmpty() -> SectionStatus.Severity.WARNING
            else -> SectionStatus.Severity.NORMAL
        }
        return SectionStatus(
            text = counts.joinToString(", ").ifEmpty { UiActionsBundle.message("merge.checks.no.problems") },
            icon = when {
                severity == SectionStatus.Severity.ERROR -> AllIcons.General.Error
                severity == SectionStatus.Severity.WARNING -> AllIcons.General.Warning
                pending.isNotEmpty() -> null
                else -> ReviewIcons.CHECKS_PASSED
            },
            severity = severity,
            details = blocking + awaited.map { it.text } + warnings + pending.map { it.text },
        )
    }

    private fun toolbar(groupId: String, target: JComponent): JComponent {
        val group = ActionManager.getInstance().getAction(groupId) as? ActionGroup ?: return JPanel()
        val toolbar = ActionManager.getInstance().createActionToolbar(DETAILS_PLACE, group, true)
        toolbar.targetComponent = target
        toolbar.component.isOpaque = false
        toolbar.component.border = JBUI.Borders.empty()
        return toolbar.component
    }
}

/** The longest text of a single warning shown before the Merge button; the narrow bar has no room for more. */
private const val MAX_WARNING_TEXT = 40

/** What the draft button does: open a draft for review, or turn a pull request that is ready back into a draft. */
private enum class DraftChange(val draft: Boolean, val text: String, val tooltip: String) {
    MARK_READY(draft = false, "details.mark.ready", "details.mark.ready.tooltip"),
    CONVERT_TO_DRAFT(draft = true, "details.convert.to.draft", "details.convert.to.draft.tooltip"),
}

/** What the bottom of the details view shows; [draftChange] is null for those who may not edit the pull request. */
private data class BottomState(val merge: MergeAvailability, val draftChange: DraftChange?, val accepting: Boolean)

/**
 * The one button that changes an open pull request between draft and ready, named for what it does to the one shown.
 * "Mark as Ready for Review" is the view's default (blue) button, as a draft cannot be merged; "Convert to Draft" never
 * is. It is off while another action of the pull request runs or is unclear.
 */
private class DraftButton(context: DetailsSlotContext) {
    private var change: DraftChange? = null

    val button: JButton = JButton().apply {
        isVisible = false
        addActionListener {
            change?.let { ReviewActions.getInstance(context.project).run(context.key, ReviewActionRequest.SetDraft(it.draft)) }
        }
    }

    /** Offers [change], or nothing when it is null; [enabled] is false while it has to wait. */
    fun show(change: DraftChange?, enabled: Boolean) {
        this.change = change
        button.isVisible = change != null
        button.isEnabled = enabled
        if (change == null) return
        button.putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, change == DraftChange.MARK_READY)
        button.text = UiActionsBundle.message(change.text)
        button.toolTipText = UiActionsBundle.message(change.tooltip)
        button.repaint()
    }
}

/**
 * Whether the signed-in user may change [pr] between draft and ready. [readiness] says what they may do: for anyone but
 * the author the answer is no until it was read, so the button does not show and vanish again; when it cannot be read
 * they may try.
 */
private fun mayChangeDraft(context: DetailsSlotContext, pr: PullRequest, readiness: LoadingState<MergeReadiness>): Boolean {
    val me = service<AccountRegistry>().find(context.key.account)?.user ?: context.session.currentUser.value
    val permissions = PullRequestPermissions.of(pr, me, readiness.lastValue)
    val known = readiness.lastValue != null || readiness is LoadingState.Failed
    return permissions.canEdit && (known || permissions.isAuthor)
}

/** Gives the actions inside it the pull request's review key, the pull request as last read, and that the view shows outcomes. */
private class ActionHost(private val context: DetailsSlotContext) : JPanel(BorderLayout()), UiDataProvider {
    init {
        isOpaque = false
    }

    override fun uiDataSnapshot(sink: DataSink) {
        sink[GitDataKeys.REVIEW_KEY] = context.key
        sink[PullRequestActionDataKeys.SHOWS_OUTCOME] = true
        context.session.details.value.lastValue?.let { sink[PullRequestActionDataKeys.PULL_REQUEST] = it }
    }
}

/** The running action, or the last failure with retry and dismiss, as plain text; where it is narrow the text is cut, never the links. */
private class OutcomeRow(private val context: DetailsSlotContext) {
    private val spinner = JBLabel(AnimatedIcon.Default())
    private val text = plainLabel()
    private val retry = ActionLink(UiActionsBundle.message("action.retry")) { actions().retry(context.key) }
    private val dismiss = ActionLink(UiActionsBundle.message("action.dismiss")) { actions().dismiss(context.key) }
    val component: JComponent = ShrinkingRow(JBUI.scale(6), listOf(spinner, text, retry, dismiss), shrinking = listOf(text)).apply { isVisible = false }

    private fun actions() = ReviewActions.getInstance(context.project)

    fun show(state: ActionRunState) {
        val running = state.running
        val failure = state.failure
        spinner.isVisible = state.busy
        // A settled failure (closed another way) offers neither: there is nothing to send or read.
        retry.isVisible = failure != null && !state.busy && failure.next != FailureNext.DISMISS
        retry.text = UiActionsBundle.message(if (failure?.needsReadAgain == true) "action.read.again" else "action.retry")
        // A merge or decline whose result is not known stays shown until the pull request was read again.
        dismiss.isVisible = failure != null && !state.busy && !state.unclear
        val agent = state.agent
        when {
            state.verifying && running != null && agent != null -> {
                text.text = UiActionsBundle.message("details.verifying.agent", running.text, agent)
                text.foreground = UIUtil.getContextHelpForeground()
            }
            running != null && agent != null -> {
                text.text = UiActionsBundle.message("details.running.agent", running.text, agent)
                text.foreground = UIUtil.getContextHelpForeground()
            }
            failure != null && agent != null -> {
                val key = if (failure.needsReadAgain || failure.accepted) "details.failed.agent.unknown" else "details.failed.agent"
                text.text = UiActionsBundle.message(key, failure.request.text, agent, failure.message)
                text.foreground = if (failure.accepted) UIUtil.getContextHelpForeground() else NamedColorUtil.getErrorForeground()
            }
            state.verifying && running != null -> {
                text.text = UiActionsBundle.message("details.verifying", running.text)
                text.foreground = UIUtil.getContextHelpForeground()
            }
            running != null -> {
                text.text = UiActionsBundle.message("details.running", running.text)
                text.foreground = UIUtil.getContextHelpForeground()
            }
            failure != null -> {
                text.text = UiActionsBundle.message(if (failure.accepted) "details.accepted" else "details.failed", failure.request.text, failure.message)
                text.foreground = if (failure.accepted) UIUtil.getContextHelpForeground() else NamedColorUtil.getErrorForeground()
            }
            else -> text.text = ""
        }
        text.toolTipText = fullTextTooltip(text.text, failure?.details?.takeIf { running == null || state.verifying })
        component.isVisible = state.busy || failure != null
        component.revalidate()
        component.repaint()
    }
}
