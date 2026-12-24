package org.willcodes.bitbrains.core.drafts.impl

import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.drafts.CoreDraftsBundle
import org.willcodes.bitbrains.core.drafts.DRAFT_FIELD
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.core.model.FileDiff
import org.willcodes.bitbrains.core.model.HunkLine
import org.willcodes.bitbrains.core.model.UnifiedDiff

/**
 * A diff one of whose sides is the commit [base] ([baseIsOld]: its old side), asked for what it says about a file. Before it is
 * believed about any file it names, its lines are compared with a file as it is at [base]: a diff that runs the other
 * way, or between other commits, would move a position to a wrong line without anything looking amiss.
 */
internal class BaseDiff(private val session: PullRequestSession, private val base: String, private val baseIsOld: Boolean, text: String) {
    private val files: List<FileDiff>? = UnifiedDiff.parse(text)

    /** Whether the lines of a file showed the diff to have [base] on the side it should; null while none was compared. */
    private var confirmed: Boolean? = null

    /** What the diff says about the file that is at a path on its old side. */
    sealed interface Section {
        /** The file is the same on both sides. */
        data object Same : Section

        data class Changed(val file: FileDiff) : Section

        /** The diff cannot be read, or is not the one asked for. */
        data object Unusable : Section

        /** Whether the diff is the one asked for could not be told: the files could not be read, or not be compared. */
        data class Unread(val error: BitbucketError) : Section
    }

    /** The file at [path] on the old side; with [orRenamedTo], also the one renamed to [path] when the old side has none there. */
    suspend fun of(path: String, orRenamedTo: Boolean = false): Section {
        val files = files ?: return Section.Unusable
        val file = files.firstOrNull { it.oldPath == path }
            ?: files.firstOrNull { orRenamedTo && it.isRenamed && it.newPath == path }
            // A file only the new side has cannot be the one the position is in.
            ?: return if (files.any { it.newPath == path }) Section.Unusable else Section.Same
        val isRight = confirmed ?: when (val read = isRight(file, files)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return Section.Unread(read.error)
        }
        return if (isRight) Section.Changed(file) else Section.Unusable
    }

    /** Whether the diff has [base] on the side it should, as far as [asked] goes; a failure when that could not be told. */
    private suspend fun isRight(asked: FileDiff, files: List<FileDiff>): BitbucketResult<Boolean> {
        val withLines = (listOf(asked) + (files - asked)).filter { baseLines(it).isNotEmpty() }
        val comparable = withLines.filterNot { isSubmodule(it) || isPointer(it) }
        var unlike = 0
        for (file in comparable.take(FILES_ASKED)) {
            when (val content = session.fileContent(base, pathAtBase(file) ?: continue)) {
                is BitbucketResult.Success -> {
                    (content.value as? FileContent.Text)?.let { text -> return BitbucketResult.Success(holds(text.text, file).also { confirmed = it }) }
                    if (++unlike == FILES_TRIED) break
                }
                // Another file may be kept somewhere else; that says nothing about the diff.
                is BitbucketResult.Failure -> when {
                    content.error !is BitbucketError.NotFound -> return content
                    file == asked -> return BitbucketResult.Success(false)
                }
            }
        }
        // Too large, not text, not there, or kept somewhere else: that says nothing about the diff, one way or the other.
        if (withLines.isNotEmpty()) return BitbucketResult.Failure(uncheckable())
        // No line to compare anywhere: the file only has to be there, or not, as the diff says.
        val path = pathAtBase(asked)
        return when (val content = session.fileContent(base, path ?: asked.oldPath ?: return BitbucketResult.Success(false))) {
            is BitbucketResult.Success -> BitbucketResult.Success(path != null)
            is BitbucketResult.Failure -> if (content.error is BitbucketError.NotFound) BitbucketResult.Success(path == null) else content
        }
    }

    /** Whether [file] is the commit of another repository kept at a path, which no file at that path shows. */
    private fun isSubmodule(file: FileDiff): Boolean = file.hunks.all { hunk -> hunk.lines.all { SUBMODULE_LINE.matches(it.text.trimEnd('\r')) } }

    /** Whether [file] is kept in Git LFS: the diff shows where its content is, while the file at its path may be read as that content. */
    private fun isPointer(file: FileDiff): Boolean {
        val lines = file.hunks.flatMap { hunk -> hunk.lines.map { it.text.trimEnd('\r') } }
        return lines.any(POINTER_VERSION::matches) && lines.all { POINTER_VERSION.matches(it) || POINTER_LINE.matches(it) }
    }

    private fun pathAtBase(file: FileDiff): String? = if (baseIsOld) file.oldPath else file.newPath

    /** The lines of [file] at [base] the diff shows, by their number. */
    private fun baseLines(file: FileDiff): List<Pair<Int, String>> = file.hunks.flatMap { hunk ->
        val other = if (baseIsOld) HunkLine.Kind.ADDED else HunkLine.Kind.REMOVED
        val start = if (baseIsOld) hunk.oldStart else hunk.newStart
        hunk.lines.filter { it.kind != other }.mapIndexed { index, line -> start + index to line.text }
    }

    private fun holds(text: String, file: FileDiff): Boolean {
        val lines = text.split('\n')
        return baseLines(file).all { (number, line) -> lines.getOrNull(number - 1)?.let(::bare) == bare(line) }
    }

    private fun bare(line: String): String = line.removePrefix("\uFEFF").trimEnd('\r')

    companion object {
        /** Said when none of the files the diff names can be compared, which asking again does not change. */
        fun uncheckable(): BitbucketError = BitbucketError.Rejected(fieldErrors = mapOf(DRAFT_FIELD to CoreDraftsBundle.message("refusal.position.unchecked")))

        /** After how many files that are too large or not text no other is read to tell whether the diff is the one asked for. */
        private const val FILES_TRIED = 3

        /** How many files are asked for at most, with those that are not there. */
        private const val FILES_ASKED = 10

        private val SUBMODULE_LINE = Regex("Subproject commit [0-9a-f]+(-dirty)?")

        private val POINTER_VERSION = Regex("version https://git-lfs\\.github\\.com/spec/v\\d+")

        private val POINTER_LINE = Regex("(ext-\\d-\\S+ |oid )sha256:[0-9a-f]{64}|size \\d+")
    }
}
