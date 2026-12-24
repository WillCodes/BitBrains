package org.willcodes.bitbrains.ui.tasks.impl

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.Wrapper
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.ui.comment.CommentActionSlot
import org.willcodes.bitbrains.ui.comment.CommentActions
import org.willcodes.bitbrains.ui.comment.CommentActionsContributor
import org.willcodes.bitbrains.ui.comment.CommentLook
import org.willcodes.bitbrains.ui.comment.CommentMarker
import org.willcodes.bitbrains.ui.comment.CommentOperation
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentViewModel
import org.willcodes.bitbrains.ui.comment.CommentWriting
import org.willcodes.bitbrains.ui.comment.IconControls
import org.willcodes.bitbrains.ui.comment.steadyLink
import org.willcodes.bitbrains.ui.tasks.TaskEditorKey
import org.willcodes.bitbrains.ui.tasks.TaskRow
import org.willcodes.bitbrains.ui.tasks.TaskTarget
import org.willcodes.bitbrains.ui.tasks.TaskWriting
import org.willcodes.bitbrains.ui.tasks.TaskWritings
import org.willcodes.bitbrains.ui.tasks.UiTasksBundle
import javax.swing.JComponent
import javax.swing.JPanel

/** Adds tasks to the comment views that write comments: [TaskCommentActions] for each pull request. */
internal class TaskCommentActionsContributor : CommentActionsContributor {
    override fun actions(project: Project, writing: CommentWriting): CommentActions =
        TaskCommentActions(project, held = { TaskWritings.getInstance(project).find(writing.key) }) { scope ->
            // The views hold the pull request's session; the task writing follows it from there.
            project.service<PullRequestSessions>().find(writing.key)?.let { session -> TaskWritings.getInstance(project).adopt(writing.key, scope, session) }
        }
}

/**
 * Tasks in the comment views, shown apart from the replies: an "Add task" control in the actions of each comment a task
 * can be attached to, and below each comment's body its tasks as rows of their own (a checkbox, the text, the state)
 * with the editor of a new task while it is open. [writing] gives the pull request's task writing, held while the
 * given scope runs, or null when the pull request has no open session.
 *
 * Where a task is a comment with a flag, the control instead makes the comment itself a task or a plain comment again,
 * and a comment that is a task has its checkbox below its body. Its tasks written as replies are the thread's replies,
 * so only task drafts have rows of their own there.
 */
internal class TaskCommentActions(
    private val project: Project,
    /** The task writing the views hold already, or null when none does. */
    private val held: () -> TaskWriting? = { null },
    private val writing: (CoroutineScope) -> TaskWriting?,
) : CommentActions {
    override fun create(slot: CommentActionSlot, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? = null

    override fun create(scope: CoroutineScope, slot: CommentActionSlot, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? {
        if (!takesTasks(comment)) return null
        return when (slot) {
            CommentActionSlot.ADD_TASK -> writing(scope)?.let {
                when {
                    !it.tasksAreComments -> addTaskControl(scope, it, comment.id)
                    converts(comment) -> convertControl(scope, it, comment)
                    else -> null
                }
            }
            CommentActionSlot.BELOW_BODY -> writing(scope)?.let { taskRows(scope, it, comment) }
            else -> null
        }
    }

    override fun operation(operation: CommentOperation, scope: CoroutineScope, thread: CommentThreadViewModel?, comment: CommentViewModel): (() -> Unit)? {
        if (operation != CommentOperation.ADD_TASK || !takesTasks(comment)) return null
        val writing = held() ?: return null
        val target = TaskTarget.OnComment(comment.id)
        if (!writing.canCreate(target)) return null
        if (!writing.tasksAreComments) return { writing.newTask(target).requestFocus(opener(scope)) }
        if (!converts(comment)) return null
        if (itself(writing.tasks.value, comment) != null || writing.actionState(comment.id).value.busy || writing.isBeingEdited(comment.id)) return null
        return { writing.convert(comment.id, true) }
    }

    /** Whether a task can belong to [comment]: a published comment (not deleted, not pending on Bitbucket) or a comment draft. */
    private fun takesTasks(comment: CommentViewModel): Boolean = when (comment.id) {
        is EntityId.Comment -> !comment.isDeleted && CommentMarker.BitbucketDraft !in comment.markers
        is EntityId.Draft -> true
        else -> false
    }

    /** Whether [comment] can itself be made a task, where tasks are comments: once it is on the server, not while a draft. */
    private fun converts(comment: CommentViewModel): Boolean = comment.id is EntityId.Comment

    /** The view of one comment, which takes the focus for the editors opened from it. */
    private fun opener(scope: CoroutineScope): Any = scope.coroutineContext.job

    private fun addTaskControl(scope: CoroutineScope, writing: TaskWriting, comment: EntityId): JComponent {
        val target = TaskTarget.OnComment(comment)
        val opener = opener(scope)
        val name = UiTasksBundle.message("action.add.task")
        val link = IconControls.button(IconControls.ADD_TASK, name) { writing.newTask(target).requestFocus(opener) }
        TaskViews.onUi(scope, combine(writing.blockedReason, writing.editors.map { TaskEditorKey.New(target) in it }) { blocked, open -> blocked to open }) { (blocked, open) ->
            link.isEnabled = blocked == null && !open && writing.canCreate(target)
            IconControls.describe(link, name, blocked)
        }
        return link
    }

    /** The row among [tasks] that is [comment] itself as a task: the published task, or the comment draft marked to become one. */
    private fun itself(tasks: List<TaskRow>, comment: CommentViewModel): TaskRow? = when (val id = comment.id) {
        is EntityId.Comment -> tasks.firstOrNull { it.id == EntityId.Task(id.pr, id.commentId) }
        is EntityId.Draft -> tasks.firstOrNull { it.id == id }
        else -> null
    }

    /**
     * Makes [comment] a task, or a plain comment again: a link named for what it does now. The comment shows as what it
     * is made at once.
     */
    private fun convertControl(scope: CoroutineScope, writing: TaskWriting, comment: CommentViewModel): JComponent {
        writing.ensureLoaded()
        fun isTask() = itself(writing.tasks.value, comment) != null
        val link = steadyLink("") { writing.convert(comment.id, !isTask()) }
        fun update() {
            val task = isTask()
            link.text = UiTasksBundle.message(if (task) "action.convert.to.comment" else "action.convert.to.task")
            link.isEnabled = !writing.actionState(comment.id).value.busy && !writing.isBeingEdited(comment.id) && writing.canCreate(TaskTarget.OnComment(comment.id))
            IconControls.describe(link, link.text, when {
                writing.blockedReason.value != null -> writing.blockedReason.value
                writing.isBeingEdited(comment.id) -> UiTasksBundle.message("action.while.editing")
                else -> UiTasksBundle.message(if (task) "action.convert.to.comment.tooltip" else "action.convert.to.task.tooltip")
            })
        }
        update()
        val changes = combine(writing.blockedReason, writing.tasks, writing.actionState(comment.id), writing.beingEdited(comment.id)) { _, _, _, _ -> }
        TaskViews.onUi(scope, changes) { update() }
        return link
    }

    /** The checkbox of [comment] while it is a task, and how converting it failed. */
    private fun ownState(scope: CoroutineScope, writing: TaskWriting, comment: CommentViewModel): JComponent {
        val holder = JPanel(TasksPanelComponent.orderedColumn(2)).apply {
            isOpaque = false
            isVisible = false
        }
        val shown = TaskViews.KeyedComponents<EntityId, TaskRow>(scope, holder) { child, task -> TaskViews.stateRow(child, writing, task) }
        TaskViews.onUi(scope, writing.tasks.map { itself(it, comment) }.distinctUntilChanged()) { task ->
            shown.show(listOfNotNull(task?.let { it.id to it }))
            holder.isVisible = task != null
        }
        return JPanel(VerticalLayout(2)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, CommentLook.FIELD_FRAME)
            add(holder)
            add(TaskViews.failureLine(scope, writing, comment.id, comment.draft))
        }
    }

    /**
     * The tasks of [on] and the editor of a new one; hidden while there are none. Only the rows of changed tasks
     * are built again, so an editor open in another row is left as it is.
     */
    private fun taskRows(scope: CoroutineScope, writing: TaskWriting, on: CommentViewModel): JComponent {
        val comment = on.id
        writing.ensureLoaded()
        val opener = opener(scope)
        // Rows stay in the order given: a row built again for a changed task takes its old place.
        val rows = JPanel(TasksPanelComponent.orderedColumn(2)).apply {
            isOpaque = false
            // The rows line up with the comment's text; the editor below them lines up with the reply field by itself.
            border = JBUI.Borders.empty(0, CommentLook.FIELD_FRAME)
        }
        val editorHolder = Wrapper().apply { isOpaque = false }
        val panel = JPanel(VerticalLayout(2)).apply {
            isOpaque = false
            isVisible = false
            add(rows)
            add(editorHolder)
        }
        val target = TaskTarget.OnComment(comment)
        val shownRows = TaskViews.KeyedComponents<EntityId, Pair<TaskRow, String?>>(scope, rows) { child, (task, _) ->
            TaskViews.row(child, project, writing, task, opener)
        }
        val rowsState = combine(
            writing.tasks.map { all -> if (writing.tasksAreComments) draftsOn(all, on) else TaskRows.of(all, comment) }.distinctUntilChanged(),
            writing.currentUser.map { it?.uuid }.distinctUntilChanged(),
        ) { tasks, me -> tasks.map { it.id to (it to me) } }
        var hasRows = false
        var hasEditor = false
        TaskViews.onUi(scope, rowsState) { items ->
            shownRows.show(items)
            hasRows = items.isNotEmpty()
            panel.isVisible = hasRows || hasEditor
        }
        var shownEditor: CoroutineScope? = null
        TaskViews.onUi(scope, writing.editors.map { it[TaskEditorKey.New(target)] }.distinctUntilChanged()) { editor ->
            shownEditor?.cancel()
            val child = scope.supervisedChildScope()
            shownEditor = child
            editorHolder.setContent(editor?.let { TaskViews.editor(child, project, it, opener) })
            hasEditor = editor != null
            panel.isVisible = hasRows || hasEditor
            panel.revalidate()
            panel.repaint()
        }
        if (!writing.tasksAreComments) return panel
        return JPanel(VerticalLayout(2)).apply {
            isOpaque = false
            add(ownState(scope, writing, on))
            add(panel)
        }
    }

    /** The task drafts among [tasks] on [comment]; a reply draft marked to become a task shows as the thread's reply it is. */
    private fun draftsOn(tasks: List<TaskRow>, comment: CommentViewModel): List<TaskRow> =
        TaskRows.of(tasks, comment.id).filter { it.isDraft && !it.isCommentDraft }
}
