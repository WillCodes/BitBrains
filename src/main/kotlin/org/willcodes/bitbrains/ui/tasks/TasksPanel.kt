package org.willcodes.bitbrains.ui.tasks

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.ReviewNavigator
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.tasks.impl.TaskViews
import org.willcodes.bitbrains.ui.tasks.impl.TasksPanelComponent
import org.willcodes.bitbrains.ui.tasks.impl.TasksPanelViewModelImpl
import javax.swing.JComponent

/**
 * The comment a task belongs to, as the tasks panel names it: the first line of its text ([firstLine], from outside:
 * already one line without direction controls, shown literally; null for a deleted comment), and the file and line of
 * an inline comment ([path], [line]). [isDraft] marks a comment draft. [isTask] says the comment is the task itself, so
 * only its place is named. [isOutdated] says the code it is on has changed since.
 */
internal data class TaskCommentContext(
    val firstLine: String?,
    val path: String? = null,
    val line: Int? = null,
    val isDraft: Boolean = false,
    val isTask: Boolean = false,
    val isOutdated: Boolean = false,
)

/** One row of the tasks panel: the task and the comment it belongs to (null on the pull request itself, or not loaded). */
internal data class TaskPanelRow(val task: TaskRow, val comment: TaskCommentContext?)

/**
 * What the tasks panel shows: its rows in creation order (published tasks, then drafts), whether the tasks are being
 * read, and the latest read's failure (plain text), if it failed.
 */
internal data class TasksPanelContent(val rows: List<TaskPanelRow>, val loading: Boolean, val failure: TaskOutcome.Failed?) {
    /** True when the tasks have been read and there are none. */
    val isEmpty: Boolean get() = rows.isEmpty() && !loading && failure == null

    companion object {
        val LOADING: TasksPanelContent = TasksPanelContent(emptyList(), loading = true, failure = null)
    }
}

/**
 * The tasks panel of one pull request, without Swing: all its tasks with their state, author and comment, the
 * open-task count, ticking a task off (resolving it) or on again (reopening it), and jumping to a task's comment.
 * Adding, editing and deleting go through [writing].
 */
internal interface TasksPanelViewModel {
    val key: ReviewKey

    val writing: TaskWriting

    val content: StateFlow<TasksPanelContent>

    /** The open-task count, as the list, the details and the merge checks show it; null while unknown. */
    val openCount: StateFlow<Int?>

    /** How many tasks are only drafts here and still to be published ([TaskCounts.draftTaskCount]). */
    val draftCount: StateFlow<Int>

    /** Resolves [row]'s task when [resolved], reopens it otherwise; nothing when it cannot be. */
    fun tick(row: TaskPanelRow, resolved: Boolean)

    /**
     * Where selecting [row] takes the user: the diff at the line of an inline comment the task belongs to (one still on
     * the current code), the comment in the timeline otherwise, and the task itself on the pull request when it belongs
     * to no comment.
     */
    fun jumpTarget(row: TaskPanelRow): BitBrainsLink

    /** Opens [jumpTarget] of [row] through the project's review navigator. */
    fun jump(row: TaskPanelRow)

    /** Reads the tasks again after a failure. */
    fun retry()
}

/** The tasks panel, a component any view of a pull request can place. */
internal object TasksPanel {
    /**
     * The view model of [key]'s tasks panel over [session] (held by the caller), running in [scope]; [navigate] opens a
     * jump target.
     */
    fun viewModel(
        project: Project,
        scope: CoroutineScope,
        key: ReviewKey,
        session: PullRequestSession,
        navigate: suspend (BitBrainsLink) -> Unit = { link -> project.service<ReviewNavigator>().navigate(link) },
    ): TasksPanelViewModel = TasksPanelViewModelImpl(scope, key, TaskWritings.getInstance(project).adopt(key, scope, session), navigate)

    /**
     * The panel of [key]'s tasks over [session] (held by the caller): a heading with the open-task count, one row per
     * task (a checkbox that resolves or reopens it, its text, author, state, Draft and Pending markers, and the comment it
     * belongs to), its edit, delete and publish controls, and a field to add a task on the pull request. Selecting a row
     * jumps to its comment. Shows loading, failed (with "Try Again") and empty states. Built on the UI thread; lives
     * while [scope] runs.
     */
    fun create(project: Project, scope: CoroutineScope, key: ReviewKey, session: PullRequestSession): JComponent =
        TasksPanelComponent.create(project, scope, viewModel(project, scope, key, session))

    /**
     * The view of [editor] for a place that has the room of a comment's: a field of several lines, with what can be
     * done and a failure under it. Enter starts another line. It takes the focus when the editor asks [opener]'s view to.
     */
    fun roomyEditor(scope: CoroutineScope, project: Project, editor: TaskEditorViewModel, opener: Any): JComponent =
        TaskViews.editor(scope, project, editor, opener, isRoomy = true)
}
