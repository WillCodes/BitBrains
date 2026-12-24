package org.willcodes.bitbrains.ui.tasks

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.ReviewTask
import org.willcodes.bitbrains.core.data.openTaskCount
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey

/**
 * The open-task count of a pull request, as the list, the details view and the merge checks show it: unresolved tasks
 * on Bitbucket, not counting local drafts or Bitbucket-pending tasks. The list reads it from its rows
 * ([PullRequest.taskCount]); a view of an open pull request reads it from the session, which follows every task change.
 */
internal object TaskCounts {
    /**
     * The open-task count of [key]'s pull request while it has an open session (it creates none), following its tasks
     * and details; null while unknown or without a session.
     */
    fun openTaskCount(project: Project, key: ReviewKey): Flow<Int?> = openTaskCount(project.service<PullRequestSessions>(), key)

    /** Like the other [openTaskCount], over [sessions]; follows a newer session of [key] that replaces the open one. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun openTaskCount(sessions: PullRequestSessions, key: ReviewKey): Flow<Int?> =
        sessions.open.map { open -> if (key in open) sessions.find(key) else null }
            .distinctUntilChanged { a, b -> a === b }
            .flatMapLatest { session -> session?.openTaskCount() ?: flowOf(null) }
            .distinctUntilChanged()

    /** The open-task count of [session]'s pull request, following its tasks and details; null while unknown. */
    fun openTaskCount(session: PullRequestSession): Flow<Int?> = session.openTaskCount()

    /**
     * How many tasks of [session]'s pull request are only drafts here and still to be published, the user's and agents',
     * tasks of their own and comments that become one: not a rejected one, nor one whose comment is posted already.
     * Follows each one written, marked, published or discarded.
     */
    fun draftTaskCount(session: PullRequestSession): Flow<Int> =
        combine(session.tasks, session.comments) { tasks, comments -> draftTaskCount(tasks.lastValue, comments.lastValue) }.distinctUntilChanged()

    /** [draftTaskCount] of what [session] holds now. */
    fun draftTaskCountNow(session: PullRequestSession): Int = draftTaskCount(session.tasks.value.lastValue, session.comments.value.lastValue)

    private fun draftTaskCount(tasks: List<ReviewTask>?, comments: List<ReviewComment>?): Int =
        tasks.orEmpty().count { it is ReviewTask.Drafted && it.draft.kind == DraftKind.TASK && it.draft.isToPublish() } +
            comments.orEmpty().count { it is ReviewComment.Drafted && it.draft.asTask && it.draft.isToPublish() }

    private fun Draft.isToPublish(): Boolean = !isPublished && postedComment == null && triage != TriageState.REJECTED

    /**
     * What the header over a pull request's tasks says, short enough for its row: the open ones on Bitbucket ([text]),
     * and the [drafts] beside them or, where there are no open ones, instead of them. Null while [open] is unknown.
     */
    fun headerText(open: Int?, drafts: Int): String? = when {
        open == null -> null
        drafts <= 0 -> text(open, showNone = true)
        open <= 0 -> UiTasksBundle.message("header.drafts", drafts)
        else -> UiTasksBundle.message("header.open.and.drafts", open, drafts)
    }

    /** [headerText] in full words, a line each, where that is shortened; empty otherwise. */
    fun headerDetails(open: Int?, drafts: Int): List<String> =
        if (open == null || drafts <= 0) emptyList() else listOfNotNull(text(open, showNone = true), UiTasksBundle.message("header.drafts.full", drafts))

    /** The open-task count a list row shows for [pullRequest], from the list's own data. */
    fun openTaskCount(pullRequest: PullRequest): Int = pullRequest.taskCount

    /**
     * The count as a short text: "1 open task", "3 open tasks"; for none, "No open tasks" when [showNone], otherwise
     * null; null while unknown.
     */
    fun text(count: Int?, showNone: Boolean = false): String? = when {
        count == null -> null
        count <= 0 -> if (showNone) UiTasksBundle.message("count.none") else null
        else -> UiTasksBundle.message("count.open", count)
    }
}
