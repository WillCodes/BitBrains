package org.willcodes.bitbrains.core.model

import java.time.Instant

internal enum class TaskState { UNRESOLVED, RESOLVED }

/**
 * A pull request task, either on the pull request itself or attached to a comment ([commentId]).
 * [pending] marks a Bitbucket-side draft task, visible only to its author.
 */
internal data class PrTask(
    val id: Long,
    val pullRequest: PrId,
    val content: RichText,
    val state: TaskState,
    val creator: User,
    val createdOn: Instant,
    val updatedOn: Instant? = null,
    val resolvedOn: Instant? = null,
    val resolvedBy: User? = null,
    val commentId: Long? = null,
    val pending: Boolean = false,
) {
    init {
        require(id > 0) { "Task ids are positive" }
        require(state == TaskState.RESOLVED || (resolvedOn == null && resolvedBy == null)) { "An unresolved task has no resolution" }
    }

    val entityId: EntityId.Task get() = EntityId.Task(pullRequest, id)
    val isResolved: Boolean get() = state == TaskState.RESOLVED
}
