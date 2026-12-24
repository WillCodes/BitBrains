package org.willcodes.bitbrains.ui.tasks.impl

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.ListLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.Wrapper
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.drafts.DraftAuthor
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.ui.comment.CommentLook
import org.willcodes.bitbrains.ui.comment.LineLayout
import org.willcodes.bitbrains.ui.comment.PromptField
import org.willcodes.bitbrains.ui.comment.ShrinkingRow
import org.willcodes.bitbrains.ui.comment.UiCommentBundle
import org.willcodes.bitbrains.ui.comment.agentText
import org.willcodes.bitbrains.ui.comment.fullTextTooltip
import org.willcodes.bitbrains.ui.comment.showing
import org.willcodes.bitbrains.ui.details.CollapsibleSection
import org.willcodes.bitbrains.ui.details.FoldingSection
import org.willcodes.bitbrains.ui.details.SectionStatus
import org.willcodes.bitbrains.ui.tasks.TaskCounts
import org.willcodes.bitbrains.ui.tasks.TaskEditorKey
import org.willcodes.bitbrains.ui.tasks.TaskEditorViewModel
import org.willcodes.bitbrains.ui.tasks.TaskPanelRow
import org.willcodes.bitbrains.ui.tasks.TaskRow
import org.willcodes.bitbrains.ui.tasks.TaskTarget
import org.willcodes.bitbrains.ui.tasks.TaskWriting
import org.willcodes.bitbrains.ui.tasks.TasksPanelContent
import org.willcodes.bitbrains.ui.tasks.TasksPanelViewModel
import org.willcodes.bitbrains.ui.tasks.UiTasksBundle
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.plainLabel
import org.willcodes.bitbrains.ui.text.tooltipText
import org.willcodes.bitbrains.ui.text.withHtmlDisabled
import javax.swing.JComponent
import javax.swing.JPanel

/** The Swing side of [org.willcodes.bitbrains.ui.tasks.TasksPanel]: renders the view model's state and forwards input. */
internal object TasksPanelComponent {
    private const val GAP = 4

    /** The client property naming the task a row shows, for finding rows. */
    const val ROW_TASK_PROPERTY: String = "bitbrains.tasks.row"

    fun create(project: Project, scope: CoroutineScope, vm: TasksPanelViewModel): JComponent {
        val section = CollapsibleSection(FoldingSection.TASKS, UiTasksBundle.message("panel.title"))
        TaskViews.onUi(scope, combine(vm.content, vm.openCount, vm.draftCount) { content, open, drafts -> Triple(content.rows.size.takeUnless { it == 0 && content.loading }, open, drafts) }.distinctUntilChanged()) { (number, open, drafts) ->
            // Ticked once every task is resolved: not while one is open, nor while one is still to be published.
            val icon = AllIcons.Actions.Checked.takeIf { open == 0 && drafts == 0 }
            section.describe(number, TaskCounts.headerText(open, drafts)?.let { SectionStatus(it, icon, SectionStatus.Severity.NORMAL, TaskCounts.headerDetails(open, drafts)) })
        }
        // Rows stay in the order given: a row built again for a changed task takes its old place.
        val rows = JPanel(orderedColumn(2)).apply { isOpaque = false }
        val status = Wrapper().apply { isOpaque = false }
        val opener = scope.coroutineContext.job
        // Only the rows of changed tasks are built again, so an editor open in another row keeps its focus and caret.
        val shownRows = TaskViews.KeyedComponents<EntityId, Pair<TaskPanelRow, String?>>(scope, rows) { child, (row, _) ->
            row(child, project, vm, row, opener)
        }
        val rowsState = combine(vm.content.map { it.rows }.distinctUntilChanged(), vm.writing.currentUser.map { it?.uuid }.distinctUntilChanged()) { content, me ->
            content.map { it.task.id to (it to me) }
        }
        TaskViews.onUi(scope, rowsState) { items -> shownRows.show(items) }
        TaskViews.onUi(scope, vm.content.map { Triple(it.loading, it.failure, it.isEmpty) }.distinctUntilChanged()) {
            status.setContent(status(vm, vm.content.value))
            status.revalidate()
            status.repaint()
        }
        section.setContent(JPanel(VerticalLayout(GAP * 2)).apply {
            isOpaque = false
            add(status)
            add(rows)
            add(orphaned(scope, project, vm, opener))
            add(newTask(scope, project, vm, onAsked = section::reveal))
        })
        return section.component
    }

    /**
     * The editors of new tasks whose comment is gone and of tasks that are gone themselves, each with its text under a
     * line saying so, for the user to copy the text and close it; nothing can be sent from them.
     */
    private fun orphaned(scope: CoroutineScope, project: Project, vm: TasksPanelViewModel, opener: Any): JComponent {
        val panel = JPanel(orderedColumn(GAP)).apply { isOpaque = false }
        val shown = TaskViews.KeyedComponents<TaskEditorKey, TaskEditorViewModel>(scope, panel) { child, editor ->
            JPanel(VerticalLayout(GAP)).apply {
                isOpaque = false
                val why = UiTasksBundle.message(if (editor.key is TaskEditorKey.Edit) "panel.orphaned.edit" else "panel.orphaned")
                add(plainLabel(why).apply {
                    foreground = NamedColorUtil.getErrorForeground()
                    toolTipText = plainText(why)
                })
                add(TaskViews.editor(child, project, editor, opener, sendable = false))
            }
        }
        val state = combine(vm.writing.orphaned, vm.writing.editors) { keys, editors -> keys.mapNotNull { key -> editors[key]?.let { key to it } } }
        TaskViews.onUi(scope, state.distinctUntilChanged()) { items -> shown.show(items) }
        return panel
    }

    /** The loading line, the failure with "Try Again", or the empty text; null when the rows say it all. */
    private fun status(vm: TasksPanelViewModel, content: TasksPanelContent): JComponent? = when {
        content.failure != null -> {
            val message = plainLabel(content.failure.message).apply {
                foreground = NamedColorUtil.getErrorForeground()
                toolTipText = fullTextTooltip(content.failure.message, content.failure.details?.let { plainText(it) })
            }
            ShrinkingRow(JBUI.scale(GAP), listOf(message, ActionLink(UiTasksBundle.message("action.retry")) { vm.retry() }), shrinking = listOf(message))
        }
        content.loading -> JBLabel(UiTasksBundle.message("panel.loading"), AnimatedIcon.Default(), JBLabel.LEFT)
        content.isEmpty -> plainLabel(UiTasksBundle.message("panel.empty")).apply { foreground = UIUtil.getContextHelpForeground() }
        else -> null
    }

    /** A column that lays its components out in their order in the panel, [gap] apart, each as wide as the column. */
    fun orderedColumn(gap: Int): ListLayout = ListLayout.vertical(gap, ListLayout.Alignment.START, ListLayout.GrowPolicy.GROW)

    /**
     * One task: its row with, under its text and lined up with it, who created it and the comment it belongs to, which
     * jumps there when clicked; greyed and marked when the code it is on has changed since, as that comment is.
     */
    private fun row(scope: CoroutineScope, project: Project, vm: TasksPanelViewModel, row: TaskPanelRow, opener: Any): JComponent {
        val who = buildList {
            authorText(row.task, vm.writing.currentUser.value)?.let { add(secondary(it)) }
            if (row.task.resolved) {
                add(secondary(row.task.resolvedBy?.let { UiTasksBundle.message("task.resolved.by", OutsideText.line(it.displayName)) } ?: UiTasksBundle.message("task.resolved")))
            }
        }
        // The line is as tall without a link as with one, so rows look alike.
        val height = link("") {}.apply { text = UiTasksBundle.message("task.go.to.source") }.preferredSize.height
        val details = JPanel(LineLayout(JBUI.scale(GAP * 2)) { height }).apply {
            isOpaque = false
            putClientProperty(TaskViews.PART_PROPERTY, PART_DETAILS)
            who.forEach(::add)
            if (hasSource(row)) add(jumpLink(vm, row))
        }
        val outdated = row.comment?.isOutdated == true
        val tag = if (outdated) CommentLook.outdatedTag(UiCommentBundle.message("thread.outdated"), UiCommentBundle.message("thread.outdated.tooltip")) else null
        // An agent's draft names the agent under its text; a published task names the account there, so it needs the marker.
        return TaskViews.row(scope, project, vm.writing, row.task, opener, trailing = tag, below = details, outdated = outdated, marksAgent = row.task.author != null).apply {
            putClientProperty(ROW_TASK_PROPERTY, row.task.id)
        }
    }

    /**
     * Who wrote [task], in one line without direction controls: its creator; for a draft, the user, whom [me] names once
     * known, or the agent, by its name when it gave one.
     */
    fun authorText(task: TaskRow, me: User?): String? {
        val by = task.draft?.author
        return when {
            task.author != null -> OutsideText.line(task.author.displayName)
            by is DraftAuthor.Agent || task.byAgent -> agentText((by as? DraftAuthor.Agent)?.clientName)
            task.isDraft -> me?.let { OutsideText.line(it.displayName) }?.takeIf { it.isNotBlank() } ?: UiTasksBundle.message("task.author.you")
            else -> null
        }
    }

    /** [TaskViews.PART_PROPERTY] of the line under a task's text: its comment, author and resolver. */
    const val PART_DETAILS: String = "details"

    /** Whether [row]'s task belongs somewhere in particular: on code or on a comment, not on the pull request itself. */
    fun hasSource(row: TaskPanelRow): Boolean = row.task.attachedTo != null || row.comment?.path != null

    /** Where [row]'s task belongs, in words. Its parts from outside are one line each. */
    fun jumpText(row: TaskPanelRow): String {
        val comment = row.comment
        return when {
            comment != null && comment.isTask && comment.path != null ->
                if (comment.line != null) UiTasksBundle.message("task.on.line", OutsideText.line(comment.path), comment.line) else OutsideText.line(comment.path)
            row.task.attachedTo == null -> UiTasksBundle.message("task.on.pull.request")
            comment == null -> UiTasksBundle.message("task.on.comment.unknown")
            comment.firstLine == null -> UiTasksBundle.message("task.on.comment.deleted")
            comment.path != null && comment.line != null -> UiTasksBundle.message("task.on.inline.comment", OutsideText.line(comment.path), comment.line, comment.firstLine)
            comment.path != null -> UiTasksBundle.message("task.on.file.comment", OutsideText.line(comment.path), comment.firstLine)
            else -> UiTasksBundle.message("task.on.comment", comment.firstLine)
        }
    }

    /** A link that jumps to where the task belongs, which its tooltip names; that text comes from outside and is never read as markup. */
    private fun jumpLink(vm: TasksPanelViewModel, row: TaskPanelRow): JComponent =
        link(UiTasksBundle.message("task.go.to.source")) { vm.jump(row) }.apply { toolTipText = tooltipText(jumpText(row)) { (shown) -> shown } }

    /** A link showing [text] (which may come from outside) literally, running [action] when clicked. */
    fun link(text: String, action: () -> Unit): ActionLink =
        // HTML is turned off before the text is set, so no markup view is ever made from it.
        ActionLink().withHtmlDisabled().apply {
            this.text = text
            addActionListener { action() }
        }

    private fun secondary(text: String): JComponent = plainLabel(text).apply { foreground = UIUtil.getContextHelpForeground() }

    /** Opens the editor of a new task on the pull request, which takes the focus where the pull request's tasks are listed. */
    fun openNewTask(writing: TaskWriting) = writing.newTask(TaskTarget.PullRequest).requestFocus(TaskTarget.PullRequest)

    /**
     * A field inviting a new task on the pull request, which opens its editor when pressed or on Enter or Space; the
     * editor while it is open; the reason while the pull request is closed. [onAsked] is told when that editor is asked to
     * take the focus, before it does.
     */
    private fun newTask(scope: CoroutineScope, project: Project, vm: TasksPanelViewModel, onAsked: () -> Unit): JComponent {
        val holder = Wrapper().apply { isOpaque = false }
        val key = TaskEditorKey.New(TaskTarget.PullRequest)
        val prompt = UiTasksBundle.message("panel.new.placeholder")
        var shown: CoroutineScope? = null
        val state = combine(vm.writing.editors.map { it[key] }.distinctUntilChanged(), vm.writing.blockedReason) { editor, blocked -> editor to blocked }
        scope.showing(vm.writing.editor(key) to vm.writing.blockedReason.value, state) { (editor, blocked) ->
            shown?.cancel()
            val child = scope.supervisedChildScope()
            shown = child
            // Followed before the field does, which can only take the focus where it shows.
            editor?.let { opened -> TaskViews.onUi(child, opened.focusRequest) { if (it === TaskTarget.PullRequest) onAsked() } }
            holder.setContent(
                when {
                    editor != null -> TaskViews.editor(child, project, editor, TaskTarget.PullRequest, hint = prompt)
                    blocked != null -> plainLabel(blocked).apply { foreground = UIUtil.getContextHelpForeground() }
                    else -> TaskViews.closed(PromptField(prompt) { openNewTask(vm.writing) })
                },
            )
            holder.revalidate()
            holder.repaint()
        }
        return holder
    }
}
