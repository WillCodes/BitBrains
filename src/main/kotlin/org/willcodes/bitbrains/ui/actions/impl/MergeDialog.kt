package org.willcodes.bitbrains.ui.actions.impl

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.ui.actions.CheckState
import org.willcodes.bitbrains.ui.actions.MergeCheckRow
import org.willcodes.bitbrains.ui.actions.MergeChecksState
import org.willcodes.bitbrains.ui.actions.MergeProgress
import org.willcodes.bitbrains.ui.actions.MergeViewModel
import org.willcodes.bitbrains.ui.actions.UiActionsBundle
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.plainLabel
import org.willcodes.bitbrains.ui.text.withHtmlDisabled
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Window
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.Action
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import kotlin.coroutines.CoroutineContext

/** Collects flows into a dialog's components on the UI thread, with the dialog's own modality. */
internal class DialogBinder(private val scope: CoroutineScope, private val context: CoroutineContext) {
    fun <T> bind(flow: Flow<T>, render: (T) -> Unit) {
        scope.launch(context) { flow.collect { render(it) } }
    }
}

/**
 * Runs [bind] once this dialog is shown: its collectors then run with the dialog's modality, so they update it while it
 * is open and nothing they do runs under another modal dialog. A dialog without a window, as in a headless IDE, is
 * never shown.
 */
internal fun DialogWrapper.bindWhenShown(scope: CoroutineScope, bind: (DialogBinder) -> Unit) {
    val window: Window? = window
    window?.addWindowListener(object : WindowAdapter() {
        override fun windowOpened(e: WindowEvent) {
            bind(DialogBinder(scope, Dispatchers.EDT + ModalityState.current().asContextElement()))
        }
    })
}

/** The icon of a merge check line. */
internal fun checkIcon(row: MergeCheckRow): Icon = when (row.state) {
    CheckState.PASSED -> AllIcons.RunConfigurations.TestPassed
    CheckState.FAILED -> if (row.blocking) AllIcons.General.Error else AllIcons.General.Warning
    CheckState.WARNING -> AllIcons.General.Warning
    CheckState.PENDING -> AllIcons.RunConfigurations.TestNotRan
    CheckState.UNDECIDED -> AllIcons.RunConfigurations.TestUnknown
    CheckState.INFO -> AllIcons.General.Information
}

/** Between two merge check lines. */
private const val CHECK_GAP = 2

/** The longest text a merge check line shows; an app may write a longer one. */
private const val MAX_CHECK_TEXT = 120

/** Shows [text] in this label, shortened where it is very long, with all of it as the tooltip: a narrow view cuts off shorter ones too. */
private fun JBLabel.showShortened(text: String) {
    this.text = StringUtil.shortenTextWithEllipsis(text, MAX_CHECK_TEXT, 0)
    toolTipText = if (text.isEmpty()) null else OutsideText.html(text)
}

/** The merge checks as lines: icon and plain text each, the conflicting files below. */
internal fun checksPanel(rows: List<MergeCheckRow>, conflicts: List<String>): JComponent = JPanel(VerticalLayout(CHECK_GAP)).apply {
    isOpaque = false
    rows.forEach { row ->
        add(plainLabel().apply {
            showShortened(row.text)
            icon = checkIcon(row)
            if (row.blocking && row.state == CheckState.FAILED) foreground = NamedColorUtil.getErrorForeground()
        })
    }
    if (conflicts.isNotEmpty()) {
        add(plainLabel(UiActionsBundle.message("checks.conflicting.files")).apply { foreground = UIUtil.getContextHelpForeground() })
        conflicts.forEach { path ->
            add(plainLabel("    $path").apply {
                foreground = UIUtil.getContextHelpForeground()
                toolTipText = OutsideText.html(path)
            })
        }
    }
}

/**
 * The merge dialog: it names the pull request and its branches, shows the merge checks with what blocks, and asks for
 * the strategy, the commit message and whether to close the source branch; the merge's progress is at the end. "Merge"
 * is the confirmation. While Bitbucket merges, "Stop Waiting" closes the dialog without stopping the merge, whose
 * outcome is then reported as a notification. The dialog closes itself once the merge went through.
 */
internal class MergeDialog(
    project: Project,
    private val scope: CoroutineScope,
    private val vm: MergeViewModel,
) : DialogWrapper(project, true) {
    private val subject = plainLabel().apply { font = JBUI.Fonts.label().asBold() }
    private val branches = plainLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val strategies = ComboBox<MergeStrategy>().apply {
        renderer = StrategyRenderer()
    }
    private val strategiesNote = plainLabel(UiActionsBundle.message("merge.strategies.unknown")).apply { foreground = UIUtil.getContextHelpForeground() }
    private val message = JBTextArea(6, 60).withHtmlDisabled().apply {
        lineWrap = true
        wrapStyleWord = true
    }
    private val messageNote = plainLabel(UiActionsBundle.message("merge.message.none")).apply { foreground = UIUtil.getContextHelpForeground() }
    private val messageLeft = plainLabel(UiActionsBundle.message(if (vm.prefillsMessage) "merge.message.left" else "merge.message.empty")).apply { foreground = UIUtil.getContextHelpForeground() }
    private val readAgain = ActionLink(UiActionsBundle.message("action.read.again")) { vm.readAgain() }.apply { isVisible = false }
    private val refresh = ActionLink(UiActionsBundle.message("action.refresh")) { vm.refreshChecks() }.apply { isVisible = false }
    private val close = JBCheckBox(UiActionsBundle.message("merge.close.source"))

    /**
     * Never less tall than it once was, nor than most pull requests' checks need, so the fields below it do not move when a
     * line goes, or comes later than the others.
     */
    private val checks = object : JPanel(BorderLayout()) {
        private var tallest = 0

        override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
            tallest = maxOf(tallest, height, usualHeight())
            height = tallest
        }

        /** The height of [EXPECTED_CHECKS] lines in the font as it is. */
        private fun usualHeight(): Int = JPanel(VerticalLayout(CHECK_GAP)).apply {
            repeat(EXPECTED_CHECKS) { add(JBLabel("X", AllIcons.General.Information, JBLabel.LEFT)) }
        }.preferredSize.height
    }.apply { isOpaque = false }
    private val status = plainLabel()
    private val spinning = AnimatedIcon.Default()

    /** As large as the spinner, so the status beside it stays where it is when the spinner comes and goes. */
    private val notSpinning = EmptyIcon.create(spinning)
    private val spinner = JBLabel(notSpinning)

    /** Set while the dialog itself writes into a field, so the write is not taken for the user's input. */
    private var updating = false

    init {
        title = UiActionsBundle.message("merge.title")
        setOKButtonText(UiActionsBundle.message("merge.ok"))
        Disposer.register(disposable) { scope.cancel() }
        init()
        bindWhenShown(scope, ::bind)
    }

    // Public so the dialog's content can be had without its window.
    public override fun createCenterPanel(): JComponent {
        val messageScroll = JBScrollPane(message).apply { preferredSize = Dimension(JBUI.scale(520), JBUI.scale(120)) }
        val statusRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(spinner, BorderLayout.WEST)
            add(status, BorderLayout.CENTER)
            add(JPanel(HorizontalLayout(6)).apply {
                isOpaque = false
                add(readAgain)
                add(refresh)
            }, BorderLayout.EAST)
        }
        return JPanel(VerticalLayout(8)).apply {
            add(subject)
            add(branches)
            add(JBLabel(UiActionsBundle.message("merge.checks")).apply { font = JBUI.Fonts.label().asBold() })
            add(checks)
            add(JBLabel(UiActionsBundle.message("merge.strategy")))
            add(strategies)
            add(strategiesNote)
            add(JBLabel(UiActionsBundle.message("merge.message")))
            add(messageScroll)
            add(messageNote)
            add(messageLeft)
            add(close)
            add(statusRow)
        }
    }

    /** Takes the user's input and follows the view model, writing into the dialog through [ui]. */
    internal fun bind(ui: DialogBinder) {
        strategies.addActionListener { if (!updating) (strategies.selectedItem as? MergeStrategy)?.let(vm::selectStrategy) }
        message.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = typed()
            override fun removeUpdate(e: DocumentEvent) = typed()
            override fun changedUpdate(e: DocumentEvent) = typed()
        })
        close.addActionListener { if (!updating) vm.setCloseSourceBranch(close.isSelected) }

        ui.bind(vm.subject) { subject.text = it }
        ui.bind(vm.branches) { pair ->
            branches.text = pair?.let { (source, target) -> UiActionsBundle.message("merge.branches", source, target) }.orEmpty()
        }
        ui.bind(vm.strategies) { list ->
            quietly {
                strategies.removeAllItems()
                list.forEach(strategies::addItem)
                strategies.selectedItem = vm.strategy.value
            }
        }
        ui.bind(vm.strategiesUnknown) { strategiesNote.isVisible = it }
        ui.bind(vm.strategy) { quietly { strategies.selectedItem = it } }
        ui.bind(vm.message) { text -> if (message.text != text) quietly { message.text = text } }
        ui.bind(vm.messageUsed) { used ->
            message.isEnabled = used
            messageNote.isVisible = !used
        }
        ui.bind(vm.messageLeftToBitbucket) { messageLeft.isVisible = it }
        ui.bind(vm.closeSourceBranch) { quietly { close.isSelected = it } }
        ui.bind(vm.checks, ::showChecks)
        ui.bind(vm.blocked) { refreshStatus() }
        ui.bind(vm.needsReadAgain) { refreshStatus() }
        ui.bind(vm.refreshOffered) { refreshStatus() }
        ui.bind(vm.progress) { progress ->
            refreshStatus()
            if (progress == MergeProgress.Merged) close(OK_EXIT_CODE)
        }
    }

    private fun typed() {
        if (!updating) vm.setMessage(message.text)
    }

    private fun quietly(write: () -> Unit) {
        updating = true
        try {
            write()
        } finally {
            updating = false
        }
    }

    private fun showChecks(state: MergeChecksState) {
        refreshStatus()
        checks.removeAll()
        val content = JPanel(VerticalLayout(CHECK_GAP)).apply { isOpaque = false }
        when {
            state.view != null -> content.add(checksPanel(state.view.rows, state.view.conflicts))
            state.loading -> content.add(JBLabel(UiActionsBundle.message("checks.loading"), AnimatedIcon.Default(), JBLabel.LEFT))
        }
        state.error?.let { error ->
            content.add(plainLabel(error).apply { foreground = NamedColorUtil.getErrorForeground() })
            content.add(ActionLink(UiActionsBundle.message("action.retry")) { vm.refreshChecks() })
        }
        checks.add(content, BorderLayout.CENTER)
        checks.revalidate()
        checks.repaint()
        pack()
    }

    private fun refreshStatus() {
        val progress = vm.progress.value
        val merging = progress == MergeProgress.Merging || progress == MergeProgress.Verifying
        val offersRefresh = !merging && vm.refreshOffered.value
        refresh.isVisible = offersRefresh
        spinner.icon = if (merging || (offersRefresh && vm.checks.value.loading)) spinning else notSpinning
        val (text, error) = when (progress) {
            MergeProgress.Merging -> UiActionsBundle.message("merge.merging") to false
            MergeProgress.Verifying -> UiActionsBundle.message("merge.verifying") to false
            is MergeProgress.Failed -> progress.failure.message to progress.failure.isError
            MergeProgress.Merged -> UiActionsBundle.message("merge.merged") to false
            MergeProgress.Idle -> (vm.blocked.value ?: "") to (vm.blocked.value != null)
        }
        if (progress is MergeProgress.Failed) {
            status.text = text
            status.toolTipText = progress.failure.tooltip
        } else status.showShortened(text)
        readAgain.isVisible = !merging && vm.needsReadAgain.value
        status.foreground = if (error) NamedColorUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
        isOKActionEnabled = !merging && vm.blocked.value == null
        setCancelButtonText(UiActionsBundle.message(if (merging) "merge.stop.waiting" else "dialog.cancel"))
        strategies.isEnabled = !merging
        close.isEnabled = !merging
        message.isEnabled = !merging && vm.messageUsed.value
    }

    override fun doOKAction() {
        // The dialog stays open while Bitbucket merges and closes itself once it has.
        vm.merge()
    }

    override fun doCancelAction() {
        if (vm.progress.value == MergeProgress.Merging || vm.progress.value == MergeProgress.Verifying) vm.stopWaiting()
        super.doCancelAction()
    }

    override fun getPreferredFocusedComponent(): JComponent = strategies

    override fun createActions(): Array<Action> = arrayOf(okAction, cancelAction)

    private companion object {
        /** As many lines as checks rarely exceed: the server's own three, approvals, changes requested, builds and tasks. */
        const val EXPECTED_CHECKS = 7
    }
}

/** Names a merge strategy as Bitbucket does. */
private class StrategyRenderer : SimpleListCellRenderer<MergeStrategy>() {
    init {
        withHtmlDisabled()
    }

    override fun customize(list: JList<out MergeStrategy>, value: MergeStrategy?, index: Int, selected: Boolean, hasFocus: Boolean) {
        text = value?.let(MergeViewModel::strategyText).orEmpty()
    }
}
