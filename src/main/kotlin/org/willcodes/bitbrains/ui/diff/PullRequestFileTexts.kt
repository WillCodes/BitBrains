package org.willcodes.bitbrains.ui.diff

import com.intellij.openapi.util.text.StringUtil
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.ui.diff.impl.DiffBasis
import org.willcodes.bitbrains.ui.diff.impl.FileDiffContent
import org.willcodes.bitbrains.ui.diff.impl.FileDiffLoader

/**
 * The pull request's text of one changed file at a source commit, as the pull request's own diff shows it: the new
 * side read at that commit and the old side (the merge base with the destination) worked out from the diff. Line
 * separators are always `\n`, as in an editor's document, whatever the file uses in the repository.
 */
internal sealed interface PullRequestFileText {
    /**
     * Both texts: an added file has an empty [before]. [revision] is the source commit the new side was read at,
     * [destination] the destination commit the pull request showed then (its old side is the merge base with it),
     * null when not known.
     */
    data class Read(val before: String, val after: String, val revision: String, val destination: String? = null) : PullRequestFileText {
        /** The number of lines of the old side. */
        val beforeLines: Int get() = lineCount(before)

        /** The number of lines of the new side. */
        val afterLines: Int get() = lineCount(after)
    }

    /** The file is binary on either side. */
    data object Binary : PullRequestFileText

    /** The file or its diff is too large to show. */
    data object TooLarge : PullRequestFileText

    /** The file read does not match its diff: it changed while it was read, or the diff is not consistent. */
    data object Mismatch : PullRequestFileText

    /** Bitbucket's diff has no change for the file that matches it. */
    data object Unavailable : PullRequestFileText

    /** Reading failed with [error]; reading again may succeed. */
    data class Failed(val error: BitbucketError) : PullRequestFileText
}

/** Reads [PullRequestFileText]s through a pull request's session, as the pull request's diff reads its files. */
internal object PullRequestFileTexts {
    /**
     * The pull request's text of [file] at source commit [head]; [destination] gives the destination commit the pull
     * request shows now, recorded with the text. Network reads run in the session.
     */
    suspend fun load(
        session: PullRequestSession,
        file: ChangedFile,
        head: String,
        destination: suspend () -> String? = { null },
    ): PullRequestFileText = textOf(FileDiffLoader(session, { head }, destination).load(file, DiffBasis.WholePullRequest(head)), head)

    /** [content] read at [head], with its line separators made `\n`. */
    internal fun textOf(content: FileDiffContent, head: String): PullRequestFileText = when (content) {
        is FileDiffContent.Texts -> PullRequestFileText.Read(
            StringUtil.convertLineSeparators(content.before),
            StringUtil.convertLineSeparators(content.after),
            content.revision ?: head,
            content.destination,
        )
        FileDiffContent.Binary -> PullRequestFileText.Binary
        FileDiffContent.TooLarge -> PullRequestFileText.TooLarge
        FileDiffContent.Mismatch -> PullRequestFileText.Mismatch
        FileDiffContent.Unavailable -> PullRequestFileText.Unavailable
        is FileDiffContent.Failed -> PullRequestFileText.Failed(content.error)
    }

    /** The diff's view of [text], for placing threads by the diff's rules. */
    internal fun contentOf(text: PullRequestFileText): FileDiffContent = when (text) {
        is PullRequestFileText.Read -> FileDiffContent.Texts(text.before, text.after, text.revision, destination = text.destination)
        PullRequestFileText.Binary -> FileDiffContent.Binary
        PullRequestFileText.TooLarge -> FileDiffContent.TooLarge
        PullRequestFileText.Mismatch -> FileDiffContent.Mismatch
        PullRequestFileText.Unavailable -> FileDiffContent.Unavailable
        is PullRequestFileText.Failed -> FileDiffContent.Failed(text.error)
    }
}

private fun lineCount(text: String): Int = if (text.isEmpty()) 0 else text.count { it == '\n' } + if (text.endsWith('\n')) 0 else 1
