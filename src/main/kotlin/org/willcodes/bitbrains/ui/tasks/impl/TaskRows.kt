package org.willcodes.bitbrains.ui.tasks.impl

import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.ReviewTask
import org.willcodes.bitbrains.core.data.isOnGoneComment
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.TaskState
import org.willcodes.bitbrains.ui.tasks.TaskRow

/** Builds task rows from what a pull request session holds. Pure functions. */
internal object TaskRows {
    /**
     * The rows of [tasks]: published tasks in creation order, then the unpublished task drafts, and the comment drafts
     * among the comments [read] marked to become tasks themselves, in the order written. A
     * draft attached to a comment draft that has since been published (as [read] tells) is given as attached to the
     * comment it became. The comments are null while they were not read, when none is known to be gone; so it is for one not listed when they were [cutShort].
     */
    fun rows(tasks: List<ReviewTask>, read: List<ReviewComment>?, cutShort: Boolean): List<TaskRow> {
        val comments = read.orEmpty()
        val publishedAs = comments.mapNotNull { item ->
            val draft = (item as? ReviewComment.Drafted)?.draft ?: return@mapNotNull null
            draft.publishedAs?.let { draft.entityId to it }
        }.toMap<EntityId, EntityId>()
        val published = tasks.mapNotNull { (it as? ReviewTask.Published)?.task }.sortedBy { it.createdOn }.map { task ->
            TaskRow(
                id = task.entityId,
                text = task.content.raw,
                resolved = task.state == TaskState.RESOLVED,
                author = task.creator,
                createdAt = task.createdOn,
                attachedTo = task.commentId?.let { EntityId.Comment(task.pullRequest, it) },
                pending = task.pending,
                resolvedBy = task.resolvedBy,
            )
        }
        val drafted = (tasks.mapNotNull { (it as? ReviewTask.Drafted)?.draft }.filter { it.kind == DraftKind.TASK } + comments.mapNotNull { (it as? ReviewComment.Drafted)?.draft }.filter { it.asTask })
            .filter { !it.isPublished }
            .sortedBy { it.createdAt }
            .map { draft ->
                TaskRow(
                    id = draft.entityId,
                    text = draft.text,
                    resolved = false,
                    author = null,
                    createdAt = draft.createdAt,
                    attachedTo = draft.parent?.let { publishedAs[it] ?: it },
                    isDraft = true,
                    byAgent = draft.isByAgent,
                    isCommentDraft = draft.asTask,
                    posted = draft.postedComment != null,
                    draft = draft,
                    isCommentGone = draft.isOnGoneComment(read, cutShort),
                )
            }
        return published + drafted
    }

    /** The rows of [rows] that belong to the comment [comment] (a published comment or a comment draft). */
    fun of(rows: List<TaskRow>, comment: EntityId): List<TaskRow> = rows.filter { it.attachedTo == comment }
}
