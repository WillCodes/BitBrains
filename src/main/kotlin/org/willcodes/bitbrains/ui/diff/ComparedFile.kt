package org.willcodes.bitbrains.ui.diff

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.data.MAX_FILE_DIFF_BYTES
import org.willcodes.bitbrains.core.data.isTooLargeRead
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.ui.diff.impl.UnifiedPatch

/** One changed file of a comparison that belongs to no pull request, as a diff shows it. */
internal sealed interface ComparedFile {
    /** The two texts; an added file has an empty [before], a deleted one an empty [after]. */
    data class Texts(val before: String, val after: String) : ComparedFile

    /** The file is binary on either side. */
    data object Binary : ComparedFile

    /** The file or its diff is too large to show. */
    data object TooLarge : ComparedFile

    /** Bitbucket's diff has no change that fits the file, so nothing is shown rather than a guess. */
    data object Unavailable : ComparedFile

    data class Failed(val error: BitbucketError) : ComparedFile

    companion object {
        /**
         * Reads [file] through [diff], its unified diff, and [content], the file at a path on the new side. The old
         * text is the new one with the diff undone, so the merge base never has to be named.
         */
        suspend fun read(
            file: ChangedFile,
            diff: suspend () -> BitbucketResult<String>,
            content: suspend (path: String) -> BitbucketResult<FileContent>,
        ): ComparedFile {
            val read = when (val found = diff()) {
                is BitbucketResult.Success -> found.value
                is BitbucketResult.Failure -> return if (found.error.isTooLargeRead) TooLarge else Failed(found.error)
            }
            if (read.length > MAX_FILE_DIFF_BYTES) return TooLarge
            val patch = withContext(Dispatchers.Default) { UnifiedPatch.parse(read) }.firstOrNull { it.oldPath == file.oldPath && it.newPath == file.newPath }
                ?: return Unavailable
            if (patch.binary) return Binary
            val after = when (val path = patch.newPath) {
                null -> ""
                else -> when (val found = content(path)) {
                    is BitbucketResult.Failure -> return Failed(found.error)
                    is BitbucketResult.Success -> when (val text = found.value) {
                        is FileContent.Text -> text.text
                        FileContent.Binary -> return Binary
                        is FileContent.TooLarge -> return TooLarge
                    }
                }
            }
            val before = withContext(Dispatchers.Default) { UnifiedPatch.oldText(patch, after) } ?: return Unavailable
            return Texts(before, after.removePrefix("\uFEFF"))
        }
    }
}
