package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.diff.util.Range

/** Where a line of the pull request's text is in the editor: [line] (0-based), and whether local edits changed it. */
internal data class MappedLine(val line: Int, val editedLocally: Boolean)

/**
 * Maps lines between the pull request's version of a file and the editor's document, given the local changes as
 * ranges ([Range.start1]..[Range.end1] in the pull request's text, [Range.start2]..[Range.end2] in the document,
 * 0-based, ends exclusive, sorted and not overlapping), as the platform's document tracking reports them.
 */
internal class LineMapping(ranges: List<Range>) {
    private val ranges: List<Range> = ranges.sortedBy { it.start1 }

    /** True when there are no local changes. */
    val isIdentity: Boolean get() = ranges.isEmpty()

    /**
     * Where line [line] (0-based) of the pull request's text is in the document. A line local edits did not touch moves
     * by the lines added or removed above it. A line that was edited or deleted locally goes to the nearest line that
     * is there instead: the line now at its place in the changed block, or for a deleted block the line above it (the
     * first line when none is), and is marked as edited.
     */
    fun toDocument(line: Int): MappedLine {
        var shift = 0
        for (range in ranges) {
            if (line < range.start1) break
            if (line >= range.end1) {
                shift = range.end2 - range.end1
                continue
            }
            val replaced = range.end2 - range.start2
            val target = if (replaced > 0) range.start2 + minOf(line - range.start1, replaced - 1) else maxOf(range.start2 - 1, 0)
            return MappedLine(target, editedLocally = true)
        }
        return MappedLine(line + shift, editedLocally = false)
    }

    /** Whether local edits touched any line of [first]..[last] (0-based, inclusive) of the pull request's text. */
    fun edited(first: Int, last: Int): Boolean = ranges.any { it.start1 <= last && it.end1 > first }

    /**
     * The line of the pull request's text that document line [line] (0-based) is, or null when the line was added or
     * changed locally and so is not in the pull request.
     */
    fun toPullRequest(line: Int): Int? {
        var shift = 0
        for (range in ranges) {
            if (line < range.start2) break
            if (line >= range.end2) {
                shift = range.end1 - range.end2
                continue
            }
            return null
        }
        return line + shift
    }

    /**
     * Where the boundary before line [line] (0-based; the text's line count for its end) of the pull request's text is
     * in the document. A boundary inside a locally changed block goes to that block's start in the document when
     * [atStart], else to its end, so a block of the pull request's changes widens over local edits rather than
     * shrinking.
     */
    fun boundaryToDocument(line: Int, atStart: Boolean): Int {
        var shift = 0
        for (range in ranges) {
            if (line <= range.start1) break
            if (line >= range.end1) {
                shift = range.end2 - range.end1
                continue
            }
            return if (atStart) range.start2 else range.end2
        }
        return line + shift
    }
}
