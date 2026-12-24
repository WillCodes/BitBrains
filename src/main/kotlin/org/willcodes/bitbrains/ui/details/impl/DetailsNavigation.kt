package org.willcodes.bitbrains.ui.details.impl

import com.intellij.openapi.application.EDT
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.FileChangeStatus
import org.willcodes.bitbrains.ui.details.ChangedFileDiffRequest
import org.willcodes.bitbrains.ui.details.CommitSelection
import org.willcodes.bitbrains.ui.details.DiffLine
import org.willcodes.bitbrains.ui.details.FilesComparison
import org.willcodes.bitbrains.ui.toolwindow.PullRequestTabViewModel
import kotlin.coroutines.CoroutineContext

/**
 * Goes where a pull request tab is asked to go, once per request: a file position opens the pull request's diff at
 * that file and line ([openDiff]); a comment or comment draft is shown where the conversation is read
 * ([openComment]), and so is a task where a task is a comment. The pull request itself, or a task on it, needs nothing
 * more than the tab. Both are called in [ui].
 */
internal class DetailsNavigation(
    private val session: PullRequestSession,
    private val openDiff: (ChangedFileDiffRequest) -> Unit,
    private val openComment: (EntityId) -> Unit,
    private val ui: CoroutineContext = Dispatchers.EDT,
    private val changesWaitMillis: Long = CHANGES_WAIT_MILLIS,
) {
    /**
     * Follows [tab]'s requests while [scope] runs; a request shown already, by this view or an earlier one, is not shown
     * again, and a later request replaces one still waiting (as for the changed files), which is then not shown.
     */
    fun follow(scope: CoroutineScope, tab: PullRequestTabViewModel) {
        scope.launch {
            tab.navigationRequests.filterNotNull().collectLatest { request -> if (tab.take(request)) show(request.link) }
        }
    }

    /** Goes to [link]'s place. */
    suspend fun show(link: BitBrainsLink) {
        when (link) {
            is BitBrainsLink.FilePosition -> {
                val request = diffRequest(link)
                withContext(ui) { openDiff(request) }
            }
            is BitBrainsLink.Item -> when (val id = link.id) {
                is EntityId.Comment, is EntityId.Draft -> withContext(ui) { openComment(id) }
                is EntityId.Task ->
                    if (session.capabilities.tasksAreComments) withContext(ui) { openComment(EntityId.Comment(id.pr, id.taskId)) }
                is EntityId.PullRequest -> Unit
            }
            is BitBrainsLink.PullRequest -> Unit
        }
    }

    /**
     * The pull request's current diff of its changed files at [link]'s file, scrolled to its line. The changed files are
     * waited for a short while; without them (or for a path no changed file has) the file is shown on its own.
     */
    private suspend fun diffRequest(link: BitBrainsLink.FilePosition): ChangedFileDiffRequest {
        session.load(setOf(SessionPart.CHANGES))
        withTimeoutOrNull(changesWaitMillis) { session.changes.first { it.lastValue != null || it is LoadingState.Failed } }
        val files = session.changes.value.lastValue?.files.orEmpty()
        val file = fileOf(link.path, link.side, files)
        return ChangedFileDiffRequest(
            key = session.key,
            file = file,
            selection = CommitSelection.All,
            files = if (file in files) files else files + file,
            comparison = FilesComparison.WholePullRequest(session.details.value.lastValue?.source?.commitHash),
            reveal = link.line?.let { DiffLine(link.side, it) },
        )
    }

    companion object {
        private const val CHANGES_WAIT_MILLIS = 10_000L

        /** The changed file with [path] on [side] (or, failing that, on the other side), else a file of that path alone. */
        fun fileOf(path: String, side: DiffSide, files: List<ChangedFile>): ChangedFile {
            val onSide = files.firstOrNull { (if (side == DiffSide.OLD) it.oldPath else it.newPath) == path }
            return onSide ?: files.firstOrNull { it.oldPath == path || it.newPath == path } ?: ChangedFile(FileChangeStatus.MODIFIED, path, path)
        }
    }
}
