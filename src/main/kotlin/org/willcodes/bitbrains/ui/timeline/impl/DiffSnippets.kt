package org.willcodes.bitbrains.ui.timeline.impl

import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.Hunk
import org.willcodes.bitbrains.core.model.HunkLine
import org.willcodes.bitbrains.core.model.UnifiedDiff
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.timeline.DiffSnippet
import org.willcodes.bitbrains.ui.timeline.SnippetLine

/**
 * Cuts the lines a code thread was written on out of a unified diff, with a few lines of context before them.
 *
 * The snippet is bounded: at most [CONTEXT_LINES] lines before the thread's lines and at most [MAX_ANCHOR_LINES] of
 * the thread's own lines (the last ones, where the thread sits), each line at most [MAX_LINE_LENGTH] characters, with
 * direction controls removed so code is never shown in a different order from what it is. Reading stops after
 * [MAX_DIFF_LINES] lines of diff.
 */
internal object DiffSnippets {
    const val CONTEXT_LINES: Int = 3
    const val MAX_ANCHOR_LINES: Int = 10
    const val MAX_LINE_LENGTH: Int = 1_000
    const val MAX_DIFF_LINES: Int = 200_000

    /**
     * The snippet of [anchor] in [diff], or null when the diff holds none of the anchor's last line (the line is not
     * part of any hunk, or the file is not in the diff).
     */
    fun snippet(diff: String, anchor: CommentAnchor): DiffSnippet? {
        val files = parse(diff)
        val file = files.firstOrNull { anchor.path in it.paths } ?: files.singleOrNull() ?: return null
        for (hunk in file.hunks) {
            val matching = hunk.indices.filter { hunk[it].lineOn(anchor.side) in anchor.lines.start..anchor.lines.end }
            if (matching.isEmpty() || hunk[matching.last()].lineOn(anchor.side) != anchor.lines.end) continue
            val last = matching.last()
            val from = maxOf(matching.first(), last - MAX_ANCHOR_LINES + 1)
            val start = maxOf(0, from - CONTEXT_LINES)
            val lines = hunk.subList(start, last + 1)
            return DiffSnippet(
                lines = lines.map { it.line },
                anchorFrom = from - start,
                anchorTo = last - start,
                oldStart = lines.first().oldCursor,
                newStart = lines.first().newCursor,
            )
        }
        return null
    }

    private class ParsedLine(val line: SnippetLine, val oldCursor: Int, val newCursor: Int) {
        fun lineOn(side: DiffSide): Int? = if (side == DiffSide.NEW) line.newLine else line.oldLine
    }

    private class ParsedFile(val paths: Set<String>, val hunks: List<List<ParsedLine>>)

    /** The files of [diff] as far as its first [MAX_DIFF_LINES] lines go; a hunk cut short keeps the lines it has. */
    private fun parse(diff: String): List<ParsedFile> =
        UnifiedDiff.read(withinLineCap(diff)).files.map { file ->
            ParsedFile(setOfNotNull(file.oldPath, file.newPath), file.hunks.map(::numbered))
        }

    private fun withinLineCap(diff: String): String {
        var end = -1
        repeat(MAX_DIFF_LINES) {
            end = diff.indexOf('\n', end + 1)
            if (end < 0) return diff
        }
        return diff.substring(0, end + 1)
    }

    /** The lines of [hunk] with their numbers on each side. */
    private fun numbered(hunk: Hunk): List<ParsedLine> {
        // An empty side starts one line early in unified diffs ("-0,0"): the next line it would take is the one after.
        var oldNext = if (hunk.oldCount == 0) hunk.oldStart + 1 else hunk.oldStart
        var newNext = if (hunk.newCount == 0) hunk.newStart + 1 else hunk.newStart
        return hunk.lines.map { line ->
            val text = clean(line.text)
            when (line.kind) {
                HunkLine.Kind.CONTEXT -> ParsedLine(SnippetLine(SnippetLine.Kind.CONTEXT, oldNext, newNext, text), oldNext++, newNext++)
                HunkLine.Kind.ADDED -> ParsedLine(SnippetLine(SnippetLine.Kind.ADDED, null, newNext, text), oldNext, newNext++)
                HunkLine.Kind.REMOVED -> ParsedLine(SnippetLine(SnippetLine.Kind.REMOVED, oldNext, null, text), oldNext++, newNext)
            }
        }
    }

    /** The text of a diff line without its marker, bounded and without direction controls. */
    private fun clean(text: String): String = OutsideText.withoutDirectionControls(text).take(MAX_LINE_LENGTH)
}
