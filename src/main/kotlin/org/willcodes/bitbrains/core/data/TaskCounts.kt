package org.willcodes.bitbrains.core.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import org.willcodes.bitbrains.core.model.PrTask
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.TaskState

/**
 * True when this task counts as open on Bitbucket: unresolved and not a Bitbucket-pending task (which only its author
 * sees). The same rule as Bitbucket's own task count on a pull request, which its merge check reads.
 */
internal val PrTask.isOpen: Boolean get() = state == TaskState.UNRESOLVED && !pending

/**
 * The number of open tasks ([isOpen]) of a pull request, or null while it is not known. Local drafts are not on
 * Bitbucket and do not block a merge, so they never count.
 *
 * - From [tasks] once they have been read ([everLoaded], or loaded now), also while a reload runs or after it failed.
 * - Otherwise (tasks not read yet) from the count in [details].
 */
internal fun openTaskCount(
    details: LoadingState<PullRequest>,
    tasks: LoadingState<List<ReviewTask>>,
    everLoaded: Boolean = false,
): Int? {
    val shown = tasks.lastValue
    val published = shown.orEmpty().mapNotNull { (it as? ReviewTask.Published)?.task }
    // Published tasks come only from a read, so showing any means the tasks were read.
    val tasksRead = tasks is LoadingState.Loaded || (everLoaded && shown != null) || published.isNotEmpty()
    return if (tasksRead) published.count { it.isOpen } else details.lastValue?.taskCount
}

/**
 * The open-task count of this session's pull request ([openTaskCount]), following its details and tasks; repeats no
 * value. Once the tasks have loaded the count comes from them, also while they reload. The list's rows read the same
 * number from [PullRequest.taskCount].
 */
internal fun PullRequestSession.openTaskCount(): Flow<Int?> = flow {
    var everLoaded = false
    emitAll(
        combine(details, tasks) { details, tasks ->
            if (tasks is LoadingState.Loaded) everLoaded = true
            openTaskCount(details, tasks, everLoaded)
        },
    )
}.distinctUntilChanged()
