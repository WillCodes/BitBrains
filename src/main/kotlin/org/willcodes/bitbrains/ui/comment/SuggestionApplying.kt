package org.willcodes.bitbrains.ui.comment

import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.core.model.PrId
import java.io.File

/**
 * The project's working copy as applying a suggestion needs it. Implementations read git and the file system; nothing
 * here writes to Bitbucket. [file] and [document] are called with read access.
 */
internal interface WorkingCopy {
    /** True when the branch checked out is the source branch of [pr]; false when another one is, or none is known. */
    fun isOnSourceBranch(pr: PrId): Boolean

    /** What the working copy has at [path] (relative to the repository root). */
    fun file(path: String): WorkingFile

    /** Shows the file at [path] at 1-based [line], when the user asks to see it. */
    fun show(path: String, line: Int)

    /** Signals that the answers above may have changed for [path]: the branch was switched, or that file's text changed. */
    fun changes(path: String): Flow<Unit>
}

/** A file of the working copy, as far as applying a suggestion to it goes. */
internal sealed interface WorkingFile {
    /** No such file, or a path that would lead outside the repository. */
    data object Missing : WorkingFile

    /** A file whose text cannot be changed here: too large, or not text. */
    data object NotText : WorkingFile

    /** The file's text. */
    data class Text(val document: Document) : WorkingFile
}

/** Paths of a repository's files, as comments and pull requests name them, kept inside the repository. */
internal object RepositoryPaths {
    /**
     * The file at [path] under the repository root [root], or null when the path could lead elsewhere: absolute, with a
     * drive, with `.` or `..` segments, or (after resolving links) outside the root.
     */
    fun inside(root: String, path: String): File? {
        if (path.isBlank() || path.startsWith('/') || path.startsWith('\\') || ':' in path || '\u0000' in path) return null
        if (path.split('/', '\\').any { it == ".." || it == "." || it.isEmpty() }) return null
        return try {
            val base = File(root).canonicalFile
            val file = File(base, path).canonicalFile
            file.takeIf { it.toPath().startsWith(base.toPath()) && it != base }
        } catch (e: java.io.IOException) {
            null
        }
    }

    /** The file at [path] under the repository root [root] as the IDE has it, or null when [inside] refuses the path or there is none. */
    fun fileIn(root: VirtualFile, path: String): VirtualFile? =
        if (inside(root.path, path) == null) null else root.findFileByRelativePath(path)?.takeIf { !it.isDirectory }
}

/** Whether a suggestion can be applied now, and why not when it cannot. Reasons are plain text, worded for display. */
internal sealed interface SuggestionCheck {
    /** Being checked. */
    data object Checking : SuggestionCheck

    /** It can be applied: the working copy's lines read as the comment's code did. */
    data class Ready(val path: String, val first: Int, val last: Int, val written: String) : SuggestionCheck

    /** It cannot be applied, because of [reason]. */
    data class Refused(val reason: String) : SuggestionCheck
}

/**
 * Applies code suggestions to the working copy as ordinary local changes: the comment's lines in the file are replaced
 * by the suggested text in one undoable command through the file's document, never committed, never pushed, and
 * nothing is sent to Bitbucket. Applying is offered only when it is safe: the comment is on lines of the new code and
 * not outdated, the pull request's source branch is checked out, the file exists and can be written, and its lines
 * still read as they did in the commit the comment was written on ([read] gives that commit's file, once per commit and
 * file; after a failure it is not read again for a while). All of that is checked again as the change is made.
 */
internal class SuggestionApplier(
    private val project: Project,
    private val pr: PrId,
    private val workingCopy: WorkingCopy,
    private val read: suspend (revision: String, path: String) -> BitbucketResult<FileContent>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val written = HashMap<Pair<String, String>, String?>()
    private val failedAt = HashMap<Pair<String, String>, Long>()
    private val reading = Mutex()

    /** Signals when applying to [path] should be checked again. */
    fun changes(path: String): Flow<Unit> = workingCopy.changes(path)

    /** Whether a suggestion of the comment in [thread] can be applied now. */
    suspend fun check(thread: CommentThreadViewModel): SuggestionCheck {
        val anchor = thread.anchor ?: return refused("suggestion.refused.no.lines")
        if (anchor.side != DiffSide.NEW) return refused("suggestion.refused.not.new.side")
        if (thread.isOutdated) return refused("suggestion.refused.outdated")
        if (!workingCopy.isOnSourceBranch(pr)) return refused("suggestion.refused.branch")
        val document = when (val file = readAction { workingCopy.file(anchor.path) }) {
            WorkingFile.Missing -> return refused("suggestion.refused.file.missing")
            WorkingFile.NotText -> return refused("suggestion.refused.not.text")
            is WorkingFile.Text -> file.document
        }
        val revision = thread.writtenOn?.source ?: return refused("suggestion.refused.unknown.commit")
        val original = writtenText(revision, anchor.path) ?: return refused("suggestion.refused.unreadable")
        val expected = Suggestions.linesOf(original, anchor.lines.start, anchor.lines.end) ?: return refused("suggestion.refused.lines.changed")
        val local = readAction { Suggestions.linesOf(document.immutableCharSequence, anchor.lines.start, anchor.lines.end) }
        if (local != expected) return refused("suggestion.refused.lines.changed")
        if (!document.isWritable) return refused("suggestion.refused.read.only")
        return SuggestionCheck.Ready(anchor.path, anchor.lines.start, anchor.lines.end, expected)
    }

    /** Whether the lines a suggestion in [thread] replaces can be read: lines of the new code, at the commit it was written on. */
    fun canReadReplaced(thread: CommentThreadViewModel): Boolean = applies(thread.anchor) && !thread.isOutdated && thread.writtenOn?.source != null

    /** The lines of code a suggestion in [thread] replaces, as they were written on; null when they cannot be read. */
    suspend fun replacedLines(thread: CommentThreadViewModel): String? {
        val anchor = thread.anchor ?: return null
        val revision = thread.writtenOn?.source ?: return null
        return writtenText(revision, anchor.path)?.let { Suggestions.linesOf(it, anchor.lines.start, anchor.lines.end) }
    }

    /**
     * Replaces the lines [ready] names with [suggestion]'s lines, on the UI thread, as one undoable command; an empty
     * suggestion removes the lines with their line break. Refused, changing nothing, when the branch, the file or its
     * lines are no longer as checked. Nothing is opened or selected: the user asks for the file with [show].
     */
    fun apply(ready: SuggestionCheck.Ready, suggestion: Suggestion): SuggestionCheck {
        if (suggestion.hidesCharacters) return refused("suggestion.refused.hidden.characters")
        if (suggestion.notShownAsWritten) return refused("suggestion.refused.not.as.written")
        recheck(ready)?.let { return it }
        var result: SuggestionCheck = ready
        WriteCommandAction.runWriteCommandAction(project, UiCommentBundle.message("suggestion.applied.command"), null, {
            // Checked again where nothing else can change the file or switch the branch meanwhile.
            val refusal = recheck(ready)
            if (refusal != null) {
                result = refusal
            } else {
                val document = (workingCopy.file(ready.path) as WorkingFile.Text).document
                replaceLines(document, ready.first, ready.last, suggestion.lines)
            }
        })
        return result
    }

    /** Whether [ready] is still so: a check that took its time may have been overtaken by a change. On the UI thread. */
    fun holds(ready: SuggestionCheck.Ready): Boolean = recheck(ready) == null

    /** Opens the file of [ready] at its first line, as the user asked. */
    fun show(ready: SuggestionCheck.Ready) = workingCopy.show(ready.path, ready.first)

    /** Why [ready] cannot be applied now, or null; called with read access. */
    private fun recheck(ready: SuggestionCheck.Ready): SuggestionCheck.Refused? {
        if (!workingCopy.isOnSourceBranch(pr)) return refused("suggestion.refused.branch")
        val document = when (val file = workingCopy.file(ready.path)) {
            WorkingFile.Missing -> return refused("suggestion.refused.file.missing")
            WorkingFile.NotText -> return refused("suggestion.refused.not.text")
            is WorkingFile.Text -> file.document
        }
        if (!document.isWritable) return refused("suggestion.refused.read.only")
        if (Suggestions.linesOf(document.immutableCharSequence, ready.first, ready.last) != ready.written) return refused("suggestion.refused.lines.changed")
        return null
    }

    /** The file at [path] as of [revision], read once; null when it cannot be read as text, or failed to be read lately. */
    private suspend fun writtenText(revision: String, path: String): String? = reading.withLock {
        val key = revision to path
        if (key in written) return@withLock written[key]
        failedAt[key]?.let { if (now() - it < RETRY_AFTER_MS) return@withLock null }
        val text = when (val result = read(revision, path)) {
            is BitbucketResult.Success -> (result.value as? FileContent.Text)?.text
            is BitbucketResult.Failure -> {
                // Not kept for good: reading again later may work.
                failedAt[key] = now()
                return@withLock null
            }
        }
        failedAt.remove(key)
        written[key] = text
        text
    }

    private fun refused(key: String): SuggestionCheck.Refused = SuggestionCheck.Refused(UiCommentBundle.message(key))

    companion object {
        /** How long after failing to read the comment's code it is not read again. */
        const val RETRY_AFTER_MS: Long = 60_000L

        /** True when [anchor] is where a suggestion can apply: lines of the new code. */
        fun applies(anchor: CommentAnchor?): Boolean = anchor != null && anchor.side == DiffSide.NEW

        /**
         * Replaces lines [first] to [last] (1-based) of [document] with [lines]; with no lines, removes them with their
         * line break (the one after them, or the one before them on the last line).
         */
        fun replaceLines(document: Document, first: Int, last: Int, lines: List<String>) {
            if (lines.isNotEmpty()) {
                document.replaceString(document.getLineStartOffset(first - 1), document.getLineEndOffset(last - 1), lines.joinToString("\n"))
                return
            }
            val (start, end) = when {
                last < document.lineCount -> document.getLineStartOffset(first - 1) to document.getLineStartOffset(last)
                first > 1 -> document.getLineEndOffset(first - 2) to document.getLineEndOffset(last - 1)
                else -> 0 to document.textLength
            }
            document.deleteString(start, end)
        }
    }
}
