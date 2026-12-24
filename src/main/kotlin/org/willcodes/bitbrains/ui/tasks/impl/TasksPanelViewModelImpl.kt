package org.willcodes.bitbrains.ui.tasks.impl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.openTaskCount
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.tasks.TaskCommentContext
import org.willcodes.bitbrains.ui.tasks.TaskCounts
import org.willcodes.bitbrains.ui.tasks.TaskPanelRow
import org.willcodes.bitbrains.ui.tasks.TaskRow
import org.willcodes.bitbrains.ui.tasks.TaskWriting
import org.willcodes.bitbrains.ui.tasks.TasksPanelContent
import org.willcodes.bitbrains.ui.tasks.TasksPanelViewModel
import org.willcodes.bitbrains.ui.tasks.UiTasksBundle
import org.willcodes.bitbrains.ui.text.OutsideText

/**
 * [TasksPanelViewModel] over [writing], running in [scope]; [navigate] opens a jump target. Rows, comments and the count
 * all come from the session the writing uses now, so they agree after a newer session takes over.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class TasksPanelViewModelImpl(
    private val scope: CoroutineScope,
    override val key: ReviewKey,
    override val writing: TaskWriting,
    private val navigate: suspend (BitBrainsLink) -> Unit,
) : TasksPanelViewModel {
    init {
        writing.ensureLoaded()
    }

    override val content: StateFlow<TasksPanelContent> =
        combine(writing.tasks, writing.load, writing.session.flatMapLatest { it.comments }) { tasks, load, comments ->
            val items = comments.lastValue.orEmpty()
            TasksPanelContent(tasks.map { TaskPanelRow(it, contextOf(it, items)) }, load.loading && !load.loaded, load.failure)
        }.stateIn(scope, SharingStarted.Eagerly, TasksPanelContent.LOADING)

    override val openCount: StateFlow<Int?> = writing.session.flatMapLatest { it.openTaskCount() }.stateIn(scope, SharingStarted.Eagerly, null)

    override val draftCount: StateFlow<Int> = writing.session.flatMapLatest { TaskCounts.draftTaskCount(it) }.stateIn(scope, SharingStarted.Eagerly, 0)

    override fun tick(row: TaskPanelRow, resolved: Boolean) {
        if (row.task.resolved != resolved) writing.setResolved(row.task, resolved)
    }

    override fun jumpTarget(row: TaskPanelRow): BitBrainsLink {
        val task = row.task
        val comment = ownComment(task) ?: task.attachedTo ?: return BitBrainsLink.Item(task.id)
        val items = writing.session.value.comments.value.lastValue.orEmpty()
        val anchor = when (comment) {
            is EntityId.Comment -> currentAnchorOf(comment, items)
            is EntityId.Draft -> items.firstNotNullOfOrNull { (it as? ReviewComment.Drafted)?.draft?.takeIf { d -> d.entityId == comment }?.anchor }
            else -> null
        }
        return if (anchor != null) BitBrainsLink.FilePosition(key.pr, anchor.path, anchor.lines.start, anchor.side) else BitBrainsLink.Item(comment)
    }

    /** The comment or comment draft that is the task [task] itself, where tasks are comments. */
    private fun ownComment(task: TaskRow): EntityId? = when (val id = task.id) {
        is EntityId.Task -> if (writing.tasksAreComments) EntityId.Comment(id.pr, id.taskId) else null
        else -> id.takeIf { task.isCommentDraft }
    }

    override fun jump(row: TaskPanelRow) {
        val target = jumpTarget(row)
        scope.launch { navigate(target) }
    }

    override fun retry() = writing.reload()

    /** The comment [task] belongs to, as the panel names it; null on the pull request, or while its comment is not known. */
    private fun contextOf(task: TaskRow, items: List<ReviewComment>): TaskCommentContext? {
        val comment = task.attachedTo ?: return placeOf(task, items)
        return when (comment) {
            is EntityId.Comment -> {
                val published = publishedComments(items)[comment.commentId] ?: return null
                val anchor = anchorOf(published, items)
                TaskCommentContext(
                    firstLine = if (published.deleted) null else firstLine(published.content.raw),
                    path = anchor?.path ?: published.filePath,
                    line = anchor?.lines?.start,
                    isOutdated = isOutdated(published, items),
                )
            }
            is EntityId.Draft -> {
                val draft = items.firstNotNullOfOrNull { (it as? ReviewComment.Drafted)?.draft?.takeIf { d -> d.entityId == comment } } ?: return null
                TaskCommentContext(firstLine(draft.text), draft.anchor?.path, draft.anchor?.lines?.start, isDraft = true)
            }
            else -> null
        }
    }

    /** The file and line of a task that is itself the first comment of a thread on code; null for any other. */
    private fun placeOf(task: TaskRow, items: List<ReviewComment>): TaskCommentContext? {
        val comment = ownComment(task) ?: return null
        if (comment is EntityId.Draft) {
            val anchor = items.firstNotNullOfOrNull { (it as? ReviewComment.Drafted)?.draft?.takeIf { d -> d.entityId == comment } }?.anchor ?: return null
            return TaskCommentContext(firstLine = null, path = anchor.path, line = anchor.lines.start, isDraft = true, isTask = true)
        }
        val own = (comment as? EntityId.Comment)?.let { publishedComments(items)[it.commentId] } ?: return null
        val path = own.anchor?.path ?: own.filePath ?: return null
        return TaskCommentContext(firstLine = null, path = path, line = own.anchor?.lines?.start, isTask = true, isOutdated = isOutdated(own, items))
    }

    private fun publishedComments(items: List<ReviewComment>): Map<Long, Comment> =
        items.mapNotNull { (it as? ReviewComment.Published)?.comment }.associateBy { it.id }

    /** The anchor of [comment]'s thread: its own, or its root's for a reply that carries none. */
    private fun anchorOf(comment: Comment, items: List<ReviewComment>): CommentAnchor? = onCode(comment, items)?.anchor

    /** Whether the code [comment]'s thread is on has changed since. */
    private fun isOutdated(comment: Comment, items: List<ReviewComment>): Boolean = onCode(comment, items)?.outdated == true

    /** The comment that says where [comment]'s thread is on the code: itself or one it replies to; null off the code. */
    private fun onCode(comment: Comment, items: List<ReviewComment>): Comment? {
        val byId = publishedComments(items)
        var current = comment
        val seen = HashSet<Long>()
        while (current.anchor == null && seen.add(current.id)) current = current.parentId?.let(byId::get) ?: return null
        return current.takeIf { it.anchor != null }
    }

    /** The anchor of [comment]'s thread when the thread is on the current code (not outdated), so the diff shows it there. */
    private fun currentAnchorOf(comment: EntityId.Comment, items: List<ReviewComment>): CommentAnchor? =
        publishedComments(items)[comment.commentId]?.let { onCode(it, items) }?.takeUnless { it.outdated }?.anchor

    companion object {
        /** The most characters of a comment's first line the panel shows. */
        const val FIRST_LINE_LENGTH: Int = 80

        private const val ELLIPSIS = "\u2026"

        private val IMAGE = Regex("""!\[([^\]\n]*)]\([^)\n]*\)""")
        private val LINK = Regex("""(?<!!)\[([^\]\n]*)]\([^)\n]*\)""")
        private val LAYOUT = Regex("""\{:[^}\n]*}""")
        private val INVISIBLE = Regex("[\u200B\u200C\u200D\u2060\uFEFF]")

        /**
         * [text] (markdown) as it reads: an image becomes its description, or the word for an image when it has none; a
         * link becomes its text; layout attributes (`{: ... }`) and invisible joiners are left out.
         */
        fun readable(text: String): String {
            val image = UiTasksBundle.message("task.comment.image")
            return text
                .replace(IMAGE) { match -> match.groupValues[1].trim().ifEmpty { image } }
                .replace(LINK) { match -> match.groupValues[1] }
                .replace(LAYOUT, "")
                .replace(INVISIBLE, "")
        }

        /**
         * The first line of [text] that is not blank once read as [readable], as one line of plain text without
         * direction controls, cut to [FIRST_LINE_LENGTH] characters with an ellipsis; null when there is none.
         */
        fun firstLine(text: String): String? {
            val line = readable(text).lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
            val shown = OutsideText.line(line).trim()
            if (shown.isEmpty()) return null
            if (shown.length <= FIRST_LINE_LENGTH) return shown
            var end = FIRST_LINE_LENGTH - 1
            if (Character.isHighSurrogate(shown[end - 1])) end--
            return shown.substring(0, end).trimEnd() + ELLIPSIS
        }
    }
}
