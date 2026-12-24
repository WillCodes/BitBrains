package org.willcodes.bitbrains.core.api

import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PrTask

/** A task to create, on the pull request or attached to the comment [commentId]. */
internal data class NewTask(val text: String, val commentId: Long? = null) {
    init {
        require(text.isNotBlank()) { "A task needs text" }
    }
}

/** Pull request task endpoints. Every function returns a [BitbucketResult]; see [BitbucketApi] for conventions. */
internal interface TasksApi {
    /** Lists all tasks, resolved and unresolved. */
    suspend fun list(pr: PrId, page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<PrTask>>

    /** Creates a task; never creates a Bitbucket-pending task. */
    suspend fun create(pr: PrId, task: NewTask): BitbucketResult<PrTask>

    /** Replaces a task's text. */
    suspend fun edit(pr: PrId, taskId: Long, text: String): BitbucketResult<PrTask>

    /** Marks a task resolved; returns the updated task. */
    suspend fun resolve(pr: PrId, taskId: Long): BitbucketResult<PrTask>

    /** Marks a task unresolved; returns the updated task. */
    suspend fun reopen(pr: PrId, taskId: Long): BitbucketResult<PrTask>

    /** Deletes a task. */
    suspend fun delete(pr: PrId, taskId: Long): BitbucketResult<Unit>

    /**
     * Turns the comment [commentId] into a task ([task] true) or back into a plain comment, on servers where a task
     * is a comment with a flag; returns the updated comment, whose [Comment.task] says what it now is. Bitbucket
     * Cloud keeps tasks apart from comments, so there it is refused (`Rejected`, [UNSUPPORTED_FIELD]) without a request.
     */
    suspend fun setTask(pr: PrId, commentId: Long, task: Boolean): BitbucketResult<Comment>
}
