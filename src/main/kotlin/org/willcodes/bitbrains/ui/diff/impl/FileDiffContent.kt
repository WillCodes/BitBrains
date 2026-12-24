package org.willcodes.bitbrains.ui.diff.impl

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.data.MAX_FILE_CONTENT_BYTES
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.isTooLargeRead
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.FileChangeStatus
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.core.model.FileDiff
import org.willcodes.bitbrains.ui.details.FilesComparison

/** Which code a diff compares, and so where its content comes from. */
internal sealed interface DiffBasis {
    /** The commit whose files are on the new side, when known. */
    val newRevision: String?

    /** The pull request's own diff: its source head against the merge base with the target. */
    data class WholePullRequest(val sourceHead: String?) : DiffBasis {
        override val newRevision: String? get() = sourceHead
    }

    /** One commit against its first parent. */
    data class SingleCommit(val commit: String) : DiffBasis {
        override val newRevision: String get() = commit
    }

    /** Straight from commit [from] to commit [to]. */
    data class Between(val from: String, val to: String) : DiffBasis {
        override val newRevision: String get() = to
    }

    /**
     * The diff the pull request showed when its source was at [source] and its destination at [destination], the
     * code a comment was written on: from their merge base to [source]. [side] is the side the comment is on, which
     * says whether its path is the new or the old path of the change shown.
     */
    data class AsOf(val source: String, val destination: String, val side: DiffSide = DiffSide.NEW) : DiffBasis {
        override val newRevision: String get() = source
    }

    companion object {
        fun of(comparison: FilesComparison): DiffBasis = when (comparison) {
            is FilesComparison.WholePullRequest -> WholePullRequest(comparison.sourceHead)
            is FilesComparison.SingleCommit -> SingleCommit(comparison.commit)
            is FilesComparison.Between -> Between(comparison.from, comparison.to)
            is FilesComparison.AsOf -> AsOf(comparison.source, comparison.destination, comparison.side)
        }
    }
}

/** What one file's diff shows. */
internal sealed interface FileDiffContent {
    /**
     * The two texts compared; an added file has an empty [before], a deleted one an empty [after]. [revision] is the
     * commit the new side was read at (for a deleted file, the commit it was deleted in), null when not known.
     * [change] is the change that was found, with its own paths, when the file was named only by a comment's path.
     * [destination] is, for the pull request's own diff, the destination commit the pull request showed when the
     * text was read (its old side is the merge base with it), null otherwise or when not known.
     */
    data class Texts(
        val before: String,
        val after: String,
        val revision: String? = null,
        val change: ChangedFile? = null,
        val destination: String? = null,
    ) : FileDiffContent {
        /** The number of lines of the old side. */
        val beforeLines: Int get() = lineCount(before)

        /** The number of lines of the new side. */
        val afterLines: Int get() = lineCount(after)

        private fun lineCount(text: String): Int = if (text.isEmpty()) 0 else text.count { it == '\n' } + if (text.endsWith('\n')) 0 else 1
    }

    /** The file is binary on either side. */
    data object Binary : FileDiffContent

    /** The file or its diff is too large to show. */
    data object TooLarge : FileDiffContent

    /** The file read does not match its diff: it changed while it was read, or the diff is not consistent. */
    data object Mismatch : FileDiffContent

    /** Bitbucket's diff has no change for the file that matches it, so the diff cannot be shown. */
    data object Unavailable : FileDiffContent

    /** Reading failed with [error]. */
    data class Failed(val error: BitbucketError) : FileDiffContent
}

/**
 * Reads what a file's diff shows through the session: the file's unified diff for the basis, the file's text on the
 * new side, and from those the old side's text (the hunks undone), so the merge base never has to be named. Network
 * reads run in the session; undoing the hunks runs on a background dispatcher.
 *
 * The file's change in the diff must match the file: the same old and new paths, added only when the file is added
 * and deleted only when it is deleted. Bitbucket's diff of one path loses a rename (it then shows an add or a
 * delete), so a renamed file is read with both its paths. Without a matching change the diff is
 * [FileDiffContent.Unavailable], never a guess.
 */
internal class FileDiffLoader(
    private val session: PullRequestSession,
    /** The pull request's current source head, waited for when the basis does not name it. */
    private val currentHead: suspend () -> String?,
    /** The pull request's current destination commit, recorded with the text of its own diff. */
    private val currentDestination: suspend () -> String? = { null },
) {
    suspend fun load(file: ChangedFile, basis: DiffBasis): FileDiffContent {
        val path = file.newPath ?: file.oldPath ?: return FileDiffContent.Unavailable
        val revision = basis.newRevision ?: currentHead() ?: return FileDiffContent.Failed(BitbucketError.Unexpected())
        // Noted before the diff is read, as the head is: a later move of the destination is a later diff.
        val destination = if (basis is DiffBasis.WholePullRequest) currentDestination() else null
        val patch = when (val found = findPatch(file, basis, path)) {
            is Found.Patch -> found.patch
            is Found.Content -> return found.content
        }
        if (patch.binary) return FileDiffContent.Binary
        val newPath = patch.newPath
        val after = if (newPath == null) {
            ""
        } else {
            when (val read = session.fileContent(revision, newPath)) {
                is BitbucketResult.Failure -> return FileDiffContent.Failed(read.error)
                is BitbucketResult.Success -> when (val content = read.value) {
                    is FileContent.Text -> content.text
                    FileContent.Binary -> return FileDiffContent.Binary
                    is FileContent.TooLarge -> return FileDiffContent.TooLarge
                }
            }
        }
        val before = withContext(Dispatchers.Default) { UnifiedPatch.oldText(patch, after) } ?: return FileDiffContent.Mismatch
        val change = if (basis is DiffBasis.AsOf) changeOf(patch) else null
        return FileDiffContent.Texts(before, after.removePrefix("\uFEFF"), revision, change, destination)
    }

    private sealed interface Found {
        data class Patch(val patch: FileDiff) : Found
        data class Content(val content: FileDiffContent) : Found
    }

    private suspend fun findPatch(file: ChangedFile, basis: DiffBasis, path: String): Found {
        val paths = listOfNotNull(file.oldPath, file.newPath).distinct().ifEmpty { listOf(path) }
        val own = when (val read = readDiff(basis, paths)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return Found.Content(failure(read.error))
        }
        if (own.length > MAX_DIFF_CHARS) return Found.Content(FileDiffContent.TooLarge)
        val patch = withContext(Dispatchers.Default) { pick(UnifiedPatch.parse(own), file, basis) }
        return if (patch != null) Found.Patch(patch) else Found.Content(FileDiffContent.Unavailable)
    }

    private fun failure(error: BitbucketError): FileDiffContent =
        if (error.isTooLargeRead) FileDiffContent.TooLarge else FileDiffContent.Failed(error)

    private suspend fun readDiff(basis: DiffBasis, paths: List<String>): BitbucketResult<String> = when (basis) {
        is DiffBasis.WholePullRequest -> session.diff(paths)
        is DiffBasis.SingleCommit -> session.commitDiff(basis.commit, paths)
        is DiffBasis.Between -> session.diffBetween(basis.from, basis.to, paths)
        is DiffBasis.AsOf -> session.diffAsOf(basis.source, basis.destination, paths)
    }

    companion object {
        /** The longest one file's diff that is shown. */
        const val MAX_DIFF_CHARS: Int = 2 * MAX_FILE_CONTENT_BYTES

        /**
         * The change of [file] among [patches]: the one with the same paths, so added or deleted exactly when the file
         * is. For the code a comment was written on, where only the comment's path is known, that exact change is
         * preferred, then the change whose path on the comment's side is that path (the new path for a comment on the
         * new side, the old path for one on the old side); never a change that only has it on the other side.
         */
        fun pick(patches: List<FileDiff>, file: ChangedFile, basis: DiffBasis): FileDiff? {
            patches.firstOrNull { it.oldPath == file.oldPath && it.newPath == file.newPath }?.let { return it }
            if (basis !is DiffBasis.AsOf) return null
            val path = file.newPath ?: file.oldPath ?: return null
            return patches.firstOrNull { (if (basis.side == DiffSide.NEW) it.newPath else it.oldPath) == path }
        }

        /** The change [patch] makes, with its own paths. */
        fun changeOf(patch: FileDiff): ChangedFile {
            val status = when {
                patch.oldPath == null -> FileChangeStatus.ADDED
                patch.newPath == null -> FileChangeStatus.REMOVED
                patch.oldPath != patch.newPath -> FileChangeStatus.RENAMED
                else -> FileChangeStatus.MODIFIED
            }
            return ChangedFile(status, patch.oldPath, patch.newPath)
        }
    }
}