package org.willcodes.bitbrains.ui.tasks.impl

import com.intellij.collaboration.ui.CollaborationToolsUIUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.ListLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.Wrapper
import com.intellij.ui.hover.HoverStateListener
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.ui.comment.CommentLook
import org.willcodes.bitbrains.ui.comment.FieldRow
import org.willcodes.bitbrains.ui.comment.IconControls
import org.willcodes.bitbrains.ui.comment.LineLayout
import org.willcodes.bitbrains.ui.comment.SubmitButton
import org.willcodes.bitbrains.ui.comment.TextBeforeEdit
import org.willcodes.bitbrains.ui.comment.WrittenKind
import org.willcodes.bitbrains.ui.comment.showing
import org.willcodes.bitbrains.ui.tasks.TaskActionState
import org.willcodes.bitbrains.ui.tasks.TaskEditorKey
import org.willcodes.bitbrains.ui.tasks.TaskEditorStatus
import org.willcodes.bitbrains.ui.tasks.TaskEditorViewModel
import org.willcodes.bitbrains.ui.tasks.TaskOperation
import org.willcodes.bitbrains.ui.tasks.TaskRow
import org.willcodes.bitbrains.ui.tasks.TaskWriting
import org.willcodes.bitbrains.ui.tasks.UiTasksBundle
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.plainLabel
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * The Swing pieces shared by the tasks panel and the task rows under comments: a task row (a checkbox, its text shown
 * literally, its markers and controls) and a task editor. Every text from outside is shown as plain text.
 */
internal object TaskViews {
    private const val GAP = 4

    /** Space between a field and the row under it, as in a comment's editor. */
    private const val ROW_GAP = 8

    /** The client property naming the part of a task row a component is, for finding it. */
    const val PART_PROPERTY: String = "bitbrains.tasks.part"

    /** [PART_PROPERTY] of a row's checkbox column, text column and controls. */
    const val PART_CHECKBOX: String = "checkbox"
    const val PART_TEXT: String = "text"
    const val PART_CONTROLS: String = "controls"

    /** [PART_PROPERTY] of a row's edit, delete and publish controls. */
    const val PART_EDIT: String = "edit"
    const val PART_PUBLISH: String = "publish"
    const val PART_DELETE: String = "delete"

    /**
     * The row of [task], highlighted while the pointer is over it: a checkbox that resolves or reopens it (off for
     * drafts and where the pull request rules it out, with the reason as tooltip); a column with its text (cut to the
     * room there is, the full text as tooltip; replaced by its editor while it is edited), the Draft, Pending and Agent
     * markers and [trailing] right after the text, [below] under the text, and the failure of the last action; and at the
     * right its edit, delete and publish controls, in that order, all icons, hidden while it is edited so the editor has
     * the row to itself. The checkbox, the text and the controls are centred on one line. What the user pressed shows
     * a busy icon in its place while the action runs. Deleting asks once. [opener] is the view the row is in: its edit control has that
     * view take the focus. An [outdated] one is on the background of a thread whose code has changed. Without [marksAgent]
     * there is no Agent marker, for a row that names the agent [below].
     */
    fun row(
        scope: CoroutineScope,
        project: Project,
        writing: TaskWriting,
        task: TaskRow,
        opener: Any,
        trailing: JComponent? = null,
        below: JComponent? = null,
        outdated: Boolean = false,
        marksAgent: Boolean = true,
    ): JComponent {
        val checkbox = checkbox(scope, writing, task)
        val text = plainLabel(OutsideText.line(task.text)).apply {
            toolTipText = OutsideText.html(OutsideText.block(task.text))
            if (task.resolved) foreground = UIUtil.getContextHelpForeground()
        }
        val line = JBUI.scale(IconControls.SIZE)
        val shownText = JPanel(LineLayout(JBUI.scale(GAP * 2), text) { line }).apply {
            isOpaque = false
            add(text)
            markers(task, marksAgent).forEach(::add)
            trailing?.let(::add)
        }
        val body = Wrapper(shownText).apply { isOpaque = false }
        val column = JPanel(ListLayout.vertical(2, ListLayout.Alignment.START, ListLayout.GrowPolicy.GROW)).apply {
            isOpaque = false
            putClientProperty(PART_PROPERTY, PART_TEXT)
            add(body)
            below?.let(::add)
            add(failureLine(scope, writing, task.id, task.draft))
        }
        val controls = controls(scope, writing, task, opener, project)
        // While the text is edited, the checkbox is centred on the field, which is taller than the text.
        fun firstLine(): Int = (body.targetComponent as? TaskEditorPanel)?.lineHeight ?: line
        val row = HoverRow(if (outdated) CommentLook.OUTDATED_BACKGROUND else null).apply {
            add(onFirstLine(checkbox, ::firstLine).apply { putClientProperty(PART_PROPERTY, PART_CHECKBOX) }, BorderLayout.WEST)
            add(column, BorderLayout.CENTER)
            controls?.let { add(onFirstLine(it, ::firstLine).apply { putClientProperty(PART_PROPERTY, PART_CONTROLS) }, BorderLayout.EAST) }
        }
        // The edit editor takes the text's place while it is open.
        var shown: CoroutineScope? = null
        scope.showing(writing.editor(TaskEditorKey.Edit(task.id)), writing.editors.map { it[TaskEditorKey.Edit(task.id)] }.distinctUntilChanged()) { editor ->
            shown?.cancel()
            val child = scope.supervisedChildScope()
            shown = child
            body.setContent(editor?.let { editor(child, project, it, opener) } ?: shownText)
            body.revalidate()
            body.repaint()
        }
        return row
    }

    /**
     * The state of [task] below the comment that is the task itself, whose text, author and controls the comment shows:
     * its checkbox and who resolved it, with the failure of the last change; for a draft, that it becomes
     * a task when published, or that its comment is there and only that is left.
     */
    fun stateRow(scope: CoroutineScope, writing: TaskWriting, task: TaskRow): JComponent {
        if (task.isDraft) {
            return plainLabel(UiTasksBundle.message(if (task.posted) "task.when.marked" else "task.when.published")).apply {
                foreground = NamedColorUtil.getInactiveTextColor()
                font = JBUI.Fonts.smallFont()
            }
        }
        val resolver = task.resolvedBy?.let { plainText(it.displayName) }?.takeIf { task.resolved && it.isNotEmpty() }
        val label = plainLabel(if (resolver != null) UiTasksBundle.message("task.resolved.by", resolver) else UiTasksBundle.message("task.resolved")).apply {
            if (!task.resolved) foreground = UIUtil.getContextHelpForeground()
        }
        val height = JBUI.scale(IconControls.SIZE)
        return JPanel(VerticalLayout(0)).apply {
            isOpaque = false
            add(JPanel(LineLayout(JBUI.scale(GAP * 2), label) { height }).apply {
                isOpaque = false
                add(checkbox(scope, writing, task))
                add(label)
            })
            add(failureLine(scope, writing, task.id, task.draft))
        }
    }

    /**
     * The checkbox that resolves or reopens [task]: off for drafts and where the pull request rules it out, with the
     * reason as tooltip.
     */
    private fun checkbox(scope: CoroutineScope, writing: TaskWriting, task: TaskRow): TaskCheckBox {
        val checkbox = TaskCheckBox().apply {
            isSelected = task.resolved
            accessibleContext.accessibleName = UiTasksBundle.message(if (task.resolved) "task.reopen" else "task.resolve")
            addActionListener {
                // Refused here (the pull request closed meanwhile): the task is shown as it is again.
                if (writing.canToggle(task)) writing.setResolved(task, isSelected) else isSelected = task.resolved
            }
        }
        // Where a task is a comment, one just made a task is not resolved before the server has it as one.
        val converting = (task.id as? EntityId.Task)?.takeIf { writing.tasksAreComments }?.let { writing.actionState(EntityId.Comment(it.pr, it.taskId)) }
        val state = writing.actionState(task.id)
        fun update(shown: TaskActionState) {
            checkbox.busy = shown.running == TaskOperation.TOGGLE
            // A failed change shows the task as it is again; a successful one shows in the row built for the changed task.
            if (shown.failure != null) checkbox.isSelected = task.resolved
            checkbox.isEnabled = !shown.busy && writing.canToggle(task)
            checkbox.toolTipText = when {
                writing.canToggle(task) -> UiTasksBundle.message(if (task.resolved) "task.reopen" else "task.resolve")
                task.isDraft -> UiTasksBundle.message("task.draft.not.resolvable")
                task.pending -> UiTasksBundle.message("task.pending.not.resolvable")
                else -> writing.blockedReason.value
            }
        }
        update(state.value)
        onUi(scope, combine(writing.blockedReason, state, converting ?: MutableStateFlow(null)) { _, shown, _ -> shown }) { update(it) }
        return checkbox
    }

    /** The markers of [task]: Draft, Pending (on Bitbucket, visible only to its author) and, with [marksAgent], Agent. */
    fun markers(task: TaskRow, marksAgent: Boolean = true): List<JComponent> = buildList {
        if (task.isDraft) add(tag("task.marker.draft", "task.marker.draft.tooltip"))
        if (task.pending) add(tag("task.marker.pending", "task.marker.pending.tooltip"))
        if (task.byAgent && marksAgent) add(plainLabel(UiTasksBundle.message("task.marker.agent")).apply {
            foreground = NamedColorUtil.getInactiveTextColor()
            font = JBUI.Fonts.smallFont()
            toolTipText = UiTasksBundle.message("task.marker.agent.tooltip")
        })
    }

    private fun tag(key: String, tooltip: String): JComponent = CollaborationToolsUIUtil.createTagLabel(UiTasksBundle.message(key)).apply {
        toolTipText = UiTasksBundle.message(tooltip)
    }

    /**
     * Edit, delete (or discard) and publish for the tasks the user may change, as icons with their names as tooltips, in
     * the order of a comment's; null when there are none. Hidden while the task is edited.
     */
    private fun controls(scope: CoroutineScope, writing: TaskWriting, task: TaskRow, opener: Any, project: Project): JComponent? {
        val mayEdit = task.id is EntityId.Draft || task.author?.let { author -> writing.currentUser.value?.let { sameUser(it.uuid, author.uuid) } } == true
        val editName = UiTasksBundle.message("action.edit")
        val publishName = UiTasksBundle.message("action.publish")
        val deleteName = UiTasksBundle.message(if (task.isDraft) "action.discard" else "action.delete")
        // The same icon controls as a comment's header, so both rows look and behave alike.
        val edit = if (mayEdit && !task.pending) IconControls.button(IconControls.EDIT, editName) { writing.edit(task).requestFocus(opener) } else null
        val publish = if (task.isDraft) IconControls.button(IconControls.PUBLISH, publishName) { writing.publish(task) } else null
        val delete = if (mayEdit) {
            IconControls.button(IconControls.DELETE, deleteName) { control -> if (confirmDelete(project, task.isDraft, control)) writing.delete(task) }
        } else null
        val buttons = listOfNotNull(edit, delete, publish)
        if (buttons.isEmpty()) return null
        val panel = JPanel(HorizontalLayout(IconControls.GAP, SwingConstants.CENTER)).apply {
            isOpaque = false
            buttons.forEach(::add)
        }
        edit?.putClientProperty(PART_PROPERTY, PART_EDIT)
        publish?.putClientProperty(PART_PROPERTY, PART_PUBLISH)
        delete?.putClientProperty(PART_PROPERTY, PART_DELETE)
        val state = writing.actionState(task.id)
        fun update(action: TaskActionState) {
            val why = writing.blockedReason.value ?: UiTasksBundle.message("action.while.editing")
            // The editor has the row to itself; the controls come back when it closes.
            panel.isVisible = writing.editor(TaskEditorKey.Edit(task.id)) == null
            edit?.isEnabled = writing.canEdit(task)
            edit?.let { IconControls.describe(it, editName, if (writing.canEdit(task)) null else writing.blockedReason.value) }
            delete?.busy = action.running == TaskOperation.DELETE
            delete?.isEnabled = !action.busy && writing.canDelete(task)
            delete?.let { IconControls.describe(it, deleteName, if (writing.canDelete(task)) null else why) }
            publish?.busy = action.running == TaskOperation.PUBLISH
            publish?.isEnabled = !action.busy && writing.canPublish(task)
            publish?.let { IconControls.describe(it, publishName, writing.whyNotPublish(task)) }
            panel.parent?.revalidate()
        }
        update(state.value)
        // Where a task is a comment, its row shows while the comment is still being made one, and can be changed after that.
        val conversion = (task.id as? EntityId.Task)?.takeIf { writing.tasksAreComments }?.let { writing.actionState(EntityId.Comment(it.pr, it.taskId)) } ?: state
        onUi(scope, combine(writing.blockedReason, state, writing.editors, writing.beingEdited(task.id), conversion) { _, action, _, _, _ -> action }) { update(it) }
        return panel
    }

    /** [component] at the top of a column, centred on the row's first line, which is [height] tall. */
    private fun onFirstLine(component: JComponent, height: () -> Int): JComponent = JPanel(BorderLayout()).apply {
        isOpaque = false
        add(JPanel(LineLayout(0, height = height)).apply {
            isOpaque = false
            add(component)
        }, BorderLayout.NORTH)
    }

    /**
     * A row that is highlighted, in the theme's hover colour, while the pointer is over it or any of its parts. Its
     * parts are laid out as in a [BorderLayout]. It is on [usual] otherwise, or on nothing of its own.
     */
    class HoverRow(private val usual: Color? = null) : JPanel(BorderLayout(JBUI.scale(GAP), 0)) {
        /** True while the row shows as hovered. */
        var hovered: Boolean = false
            set(value) {
                if (field == value) return
                field = value
                showBackground()
                repaint()
            }

        private fun showBackground() {
            background = if (hovered) JBUI.CurrentTheme.List.Hover.background(true) else usual
            isOpaque = hovered || usual != null
        }

        init {
            showBackground()
            // No side inset: the checkbox lines up with the panel's heading and its field for a new task.
            border = JBUI.Borders.empty(2, 0)
            object : HoverStateListener() {
                override fun hoverChanged(component: Component, hovered: Boolean) {
                    (component as? HoverRow)?.hovered = hovered
                }
            }.addTo(this)
        }
    }

    /**
     * How the last action on [target], a draft shown as [shown] or an item on Bitbucket, failed, plain text, with "Try
     * again" and a way to dismiss it; hidden otherwise.
     */
    fun failureLine(scope: CoroutineScope, writing: TaskWriting, target: EntityId, shown: Draft? = null): JComponent {
        val error = plainLabel().apply { foreground = NamedColorUtil.getErrorForeground() }
        val panel = JPanel(LineLayout(JBUI.scale(GAP * 2), error)).apply {
            isOpaque = false
            add(error)
            add(ActionLink(UiTasksBundle.message("action.retry")) { writing.retry(target, shown) })
            add(ActionLink(UiTasksBundle.message("action.dismiss")) { writing.dismiss(target) })
        }
        scope.showing(writing.actionState(target).value, writing.actionState(target)) { state ->
            panel.isVisible = state.failure != null
            error.text = state.failure?.message.orEmpty()
            error.toolTipText = (state.failure?.details ?: state.failure?.message)?.let { plainText(it) }
        }
        return panel
    }

    /**
     * The editor of a task: a field (Enter sends with the main action, Escape cancels, `@` offers people), under it
     * at the right Cancel as a link, a busy icon in its place while sending, and the one button that sends
     * ([SubmitButton]), shown from the start and off while there is nothing to send; a failure under them with "Try Again"
     * keeps the text. Cancelling closes it without asking. The field shows the editor's text as it changes, also from another view of
     * the same editor. Takes the focus only when the editor asks [opener]'s view to (the view it was opened from), once.
     * Without [sendable] (its comment is gone) nothing can be sent: the text can only be selected, copied and closed. The
     * field shows [hint] while it is empty. A [isRoomy] one has the room of a comment's; there Enter starts another line.
     */
    fun editor(
        scope: CoroutineScope,
        project: Project,
        editor: TaskEditorViewModel,
        opener: Any,
        sendable: Boolean = true,
        hint: String = UiTasksBundle.message("editor.placeholder"),
        isRoomy: Boolean = false,
    ): JComponent {
        val field = TaskTextField(scope, project, editor, sendable, hint, isRoomy)
        val cancel = ActionLink(UiTasksBundle.message("editor.cancel")) { editor.close() }
        val spinner = JBLabel(AnimatedIcon.Default()).apply { isVisible = false }
        val send = SubmitButton.create(scope, WrittenKind.TASK, editor.modes, editor.canSubmit, editor.whyNotPost) { editor.submit(it) }
        val error = plainLabel().apply { foreground = NamedColorUtil.getErrorForeground() }
        val failure = JPanel(LineLayout(JBUI.scale(GAP * 2), error)).apply {
            isOpaque = false
            isVisible = false
            add(error)
            add(ActionLink(UiTasksBundle.message("action.retry")) { editor.retry() })
        }
        // What the task says now, when saving replaces it: the message, that text, and saving over it.
        val changed = JPanel(VerticalLayout(GAP)).apply {
            isOpaque = false
            isVisible = false
        }
        scope.showing(editor.status.value, editor.status) { status ->
            val sending = status is TaskEditorStatus.Sending
            field.isEditable = !sending && sendable
            cancel.isVisible = !sending
            spinner.isVisible = sending
            val failed = status as? TaskEditorStatus.Failed
            val newer = failed?.failure?.newer
            failure.isVisible = failed != null && newer == null
            changed.removeAll()
            if (failed != null && newer != null) {
                changed.add(plainLabel(failed.failure.message).apply {
                    foreground = NamedColorUtil.getErrorForeground()
                    toolTipText = plainText(failed.failure.message)
                })
                changed.add(TextBeforeEdit.shown(newer))
                changed.add(ActionLink(UiTasksBundle.message("action.overwrite")) { editor.retry() })
            }
            changed.isVisible = newer != null
            error.text = failed?.failure?.message.orEmpty()
            error.toolTipText = (failed?.failure?.details ?: failed?.failure?.message)?.let { plainText(it) }
        }
        onUi(scope, editor.focusRequest) { requested ->
            if (requested != null && requested === opener && editor.takeFocusRequest(opener)) field.focus()
        }
        return TaskEditorPanel(field, FieldRow(cancel = cancel, buttons = listOfNotNull(spinner, send.takeIf { sendable }))).apply {
            add(failure)
            add(changed)
        }
    }

    /**
     * [prompt], the closed field of a new task, as tall as the [editor] it opens: with the row under the field left
     * free, so opening it moves nothing and its buttons are in view where the field is.
     */
    fun closed(prompt: JComponent): JComponent = TaskEditorPanel(prompt, FieldRow())

    /** A field, [text], with [row] under it; [lineHeight] is how tall the field is. */
    private class TaskEditorPanel(private val text: JComponent, row: JComponent) : JPanel(ListLayout.vertical(ROW_GAP, ListLayout.Alignment.START, ListLayout.GrowPolicy.GROW)) {
        init {
            isOpaque = false
            row.putClientProperty(PART_PROPERTY, PART_EDITOR_ROW)
            add(text)
            add(row)
        }

        val lineHeight: Int get() = text.preferredSize.height
    }

    /** [PART_PROPERTY] of the row under an editor's field. */
    const val PART_EDITOR_ROW: String = "editor.row"

    private fun confirmDelete(project: Project, isDraft: Boolean, parent: JComponent?): Boolean {
        val builder = if (isDraft) {
            MessageDialogBuilder.yesNo(UiTasksBundle.message("confirm.discard.title"), UiTasksBundle.message("confirm.discard.message"))
                .yesText(UiTasksBundle.message("confirm.discard.yes"))
        } else {
            MessageDialogBuilder.yesNo(UiTasksBundle.message("confirm.delete.title"), UiTasksBundle.message("confirm.delete.message"))
                .yesText(UiTasksBundle.message("confirm.delete.yes"))
        }.noText(UiTasksBundle.message("confirm.no"))
        return if (parent != null) builder.ask(parent) else builder.ask(project)
    }

    private fun sameUser(a: String, b: String): Boolean = a.trim().trim('{', '}').equals(b.trim().trim('{', '}'), ignoreCase = true)

    /**
     * Shows one component per key in [panel], in the order given: a component is built (in a child scope of [scope])
     * only for a new key or a changed value, and the others stay as they are, so an editor in them keeps its focus and
     * caret. Removed or rebuilt components have their scope ended.
     */
    class KeyedComponents<K, V>(
        private val scope: CoroutineScope,
        private val panel: JPanel,
        private val build: (CoroutineScope, V) -> JComponent,
    ) {
        private class Shown<V>(val value: V, val component: JComponent, val scope: CoroutineScope)

        private val shown = HashMap<K, Shown<V>>()

        /** Shows [items] (key and value), on the UI thread. */
        fun show(items: List<Pair<K, V>>) {
            val keys = items.mapTo(HashSet()) { it.first }
            shown.keys.filter { it !in keys }.forEach { key -> shown.remove(key)?.let { gone -> gone.scope.cancel(); panel.remove(gone.component) } }
            items.forEachIndexed { index, (key, value) ->
                val current = shown[key]
                val component = if (current != null && current.value == value) {
                    current.component
                } else {
                    current?.let { old -> old.scope.cancel(); panel.remove(old.component) }
                    val child = scope.supervisedChildScope()
                    build(child, value).also { shown[key] = Shown(value, it, child) }
                }
                if (index < panel.componentCount && panel.getComponent(index) === component) return@forEachIndexed
                if (component.parent === panel) panel.remove(component)
                panel.add(component, index)
            }
            panel.revalidate()
            panel.repaint()
        }
    }

    /** Shows each value of [flow] on the UI thread, whatever dialogs are open, while [scope] runs. */
    fun <T> onUi(scope: CoroutineScope, flow: Flow<T>, show: (T) -> Unit) {
        scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) { flow.collect { show(it) } }
    }
}
