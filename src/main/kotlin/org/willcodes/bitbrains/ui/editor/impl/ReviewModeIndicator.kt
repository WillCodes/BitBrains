package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomizedDataContext
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.InspectionWidgetActionProvider
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.awt.RelativePoint
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.ui.actions.PullRequestActionIds
import org.willcodes.bitbrains.ui.actions.UnsentDrafts
import org.willcodes.bitbrains.ui.editor.UiEditorBundle
import java.awt.event.MouseEvent
import javax.swing.Icon

/**
 * Puts the review mode indicator at the editor's top right, beside the inspection results, as the reader mode
 * indicator is: in each main editor of a file the current branch's pull request changes, with review mode on or off.
 */
internal class ReviewModeIndicatorProvider : InspectionWidgetActionProvider {
    override fun createAction(editor: Editor): AnAction? {
        if (editor.editorKind != EditorKind.MAIN_EDITOR) return null
        val project = editor.project ?: return null
        if (project.isDefault) return null
        return ReviewModeIndicator(editor)
    }
}

/**
 * The review mode indicator of [editor]: "Review" with the mode as its text, shown while the editor shows a pull
 * request's review of its file and, with review mode off, while the branch has a pull request. A click opens its menu: review mode on or off, unresolved comments only, the previous
 * and next comment, updating the project when the review needs it, and, while the pull request ([reviewed]) has drafts
 * not published yet, how many and what can be done with them. Unresolved comments are a choice only while
 * [offersUnresolved] says that the server's comments can be resolved; that mode, chosen before, then counts as all comments.
 */
internal class ReviewModeIndicator(
    private val editor: Editor,
    private val reviewed: () -> ReviewKey? = { editor.project?.let { EditorReviewService.getInstance(it).pullRequestOf(editor) } },
    private val offersUnresolved: () -> Boolean = { editor.project?.let(::threadsResolveIn) ?: true },
) : DumbAwareAction() {
    /** The mode [project]'s editors show, as the menu offers it. */
    private fun modeOf(project: Project): ReviewMode =
        ProjectReviewModeStore.getInstance(project).mode.value.let { if (it == ReviewMode.UNRESOLVED && !offersUnresolved()) ReviewMode.ALL else it }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val project = editor.project
        val shown = project != null && !project.isDisposed && EditorReviewService.getInstance(project).let { it.hasTarget() && it.offersIndicator(editor) }
        e.presentation.isEnabledAndVisible = shown
        if (!shown) return
        val mode = modeOf(project ?: return)
        e.presentation.text = text(mode)
        e.presentation.description = UiEditorBundle.message("indicator.tooltip")
        e.presentation.icon = ICON
        e.presentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val group = menu()
        val popup = JBPopupFactory.getInstance().createActionGroupPopup(null, group, contextOf(e.dataContext), JBPopupFactory.ActionSelectionAid.MNEMONICS, true)
        val component = e.inputEvent?.component
        when {
            component != null -> popup.showUnderneathOf(component)
            e.inputEvent is MouseEvent -> popup.show(RelativePoint(e.inputEvent as MouseEvent))
            else -> popup.showInBestPositionFor(e.dataContext)
        }
    }

    /** [context] naming the pull request too: with review mode off the editor itself does not. */
    fun contextOf(context: DataContext): DataContext {
        val key = reviewed() ?: return context
        return CustomizedDataContext.withSnapshot(context) { sink -> sink[GitDataKeys.REVIEW_KEY] = key }
    }

    /** How many drafts of the pull request are not published yet, as far as it is open anywhere; it is not read for this. */
    private fun unsentDrafts(): Int {
        val project = editor.project ?: return 0
        val key = reviewed() ?: return 0
        return UnsentDrafts.of(project.service<PullRequestSessions>().find(key)).size
    }

    /** The indicator's menu, for [editor]. */
    fun menu(): DefaultActionGroup = DefaultActionGroup().apply {
        add(ModeChoice(ReviewMode.ALL))
        if (offersUnresolved()) add(ModeChoice(ReviewMode.UNRESOLVED))
        add(ModeChoice(ReviewMode.OFF))
        add(Separator.getInstance())
        ActionManager.getInstance().getAction(PREVIOUS_ACTION)?.let(::add)
        ActionManager.getInstance().getAction(NEXT_ACTION)?.let(::add)
        add(UpdateProject())
        // Last, so the entries before them are always in the same places.
        val drafts = unsentDrafts()
        if (drafts > 0) {
            add(Separator.create(UnsentDrafts.text(drafts)))
            DRAFT_ACTIONS.mapNotNull(ActionManager.getInstance()::getAction).forEach(::add)
        }
    }

    /** One review mode, chosen in the menu; the current one is ticked. */
    private inner class ModeChoice(private val mode: ReviewMode) : DumbAwareToggleAction(choiceText(mode)) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

        override fun isSelected(e: AnActionEvent): Boolean = editor.project?.let { modeOf(it) == mode } ?: false

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            val project = editor.project ?: return
            if (state) ProjectReviewModeStore.getInstance(project).set(mode)
        }
    }

    /** Updates the project's code, offered while the review shown needs it. */
    private inner class UpdateProject : DumbAwareAction(UiEditorBundle.message("indicator.update")) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            val project = editor.project
            e.presentation.isEnabledAndVisible = project != null && EditorReviewService.getInstance(project).updateRequired(editor)
        }

        override fun actionPerformed(e: AnActionEvent) {
            val project = editor.project ?: return
            (editor as? EditorEx)?.let { EditorReviewService.getInstance(project).updateFrom(it) }
        }
    }

    companion object {
        /** The indicator's icon, the same in every mode: its text names the mode. */
        val ICON: Icon get() = AllIcons.Toolwindows.ToolWindowMessages

        const val PREVIOUS_ACTION: String = "BitBrains.Editor.PreviousComment"
        const val NEXT_ACTION: String = "BitBrains.Editor.NextComment"

        /** What can be done with the drafts: going through them, and submitting the review. */
        val DRAFT_ACTIONS: List<String> = listOf(PullRequestActionIds.TRIAGE_DRAFTS, PullRequestActionIds.SUBMIT_REVIEW)

        /** Whether comment threads can be resolved on the server of [project]'s repository; so while no account is known. */
        private fun threadsResolveIn(project: Project): Boolean {
            val account = project.service<RepositoryResolver>().target.value?.account ?: return true
            return service<AccountRegistry>().find(account)?.capabilities?.threadResolve ?: true
        }

        /** The indicator's text in [mode]. */
        fun text(mode: ReviewMode): String = when (mode) {
            ReviewMode.ALL -> UiEditorBundle.message("indicator.all")
            ReviewMode.UNRESOLVED -> UiEditorBundle.message("indicator.unresolved")
            ReviewMode.OFF -> UiEditorBundle.message("indicator.off")
        }

        private fun choiceText(mode: ReviewMode): String = when (mode) {
            ReviewMode.ALL -> UiEditorBundle.message("indicator.choice.all")
            ReviewMode.UNRESOLVED -> UiEditorBundle.message("indicator.choice.unresolved")
            ReviewMode.OFF -> UiEditorBundle.message("indicator.choice.off")
        }
    }
}
