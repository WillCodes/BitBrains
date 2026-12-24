package org.willcodes.bitbrains.core.drafts.impl

import org.willcodes.bitbrains.core.drafts.AnchorRemapper
import org.willcodes.bitbrains.core.drafts.RemapResult
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.Hunk
import org.willcodes.bitbrains.core.model.HunkLine
import org.willcodes.bitbrains.core.model.LineRange
import org.willcodes.bitbrains.core.model.UnifiedDiff

/**
 * Moves an anchor through the unified diff of its file, never guessing.
 *
 * The diff runs from the revision the anchor was written against (its old side) to the new revision (its new
 * side), and the anchor's line numbers are line numbers of that old side, whichever [CommentAnchor.side] the
 * anchor has; the side is kept as it is.
 *
 * - A blank diff means the file did not change: the anchor is placed unchanged.
 * - A diff that cannot be read, or that holds no file section or more than one, loses the anchor, as do a deleted
 *   file, an added file and a binary change.
 * - A line inside a hunk's old range keeps its place only when the hunk line is unchanged context, and then takes
 *   that line's number on the new side; a removed or replaced line loses the anchor.
 * - A line between hunks moves by the net number of lines (added minus removed) of every hunk before it.
 * - The mapped lines must be consecutive in the new file: a line inserted between two anchored lines loses the
 *   anchor.
 * - The placed anchor is on the new path of the file, so a rename moves the path.
 */
internal class AnchorRemapperImpl : AnchorRemapper {
    override fun remap(anchor: CommentAnchor, fileDiff: String): RemapResult {
        if (fileDiff.isBlank()) return RemapResult.Placed(anchor)
        val file = UnifiedDiff.parse(fileDiff)?.singleOrNull() ?: return RemapResult.Lost
        val newPath = file.newPath ?: return RemapResult.Lost
        if (file.binary || file.isAdded || !HunkLines.inOrder(file.hunks)) return RemapResult.Lost

        val first = HunkLines.mapLine(anchor.lines.start, file.hunks) ?: return RemapResult.Lost
        var last = first
        for (line in anchor.lines.start + 1..anchor.lines.end) {
            val mapped = HunkLines.mapLine(line, file.hunks) ?: return RemapResult.Lost
            if (mapped != last + 1) return RemapResult.Lost
            last = mapped
        }
        return try {
            RemapResult.Placed(CommentAnchor(newPath, anchor.side, LineRange(first, last)))
        } catch (e: IllegalArgumentException) {
            RemapResult.Lost
        }
    }
}

/** Follows single lines through the hunks of one file, from its old side to its new side. */
internal object HunkLines {
    /** The last old line a hunk covers; for a hunk without old lines, the line it comes after. */
    private fun lastOldLine(hunk: Hunk): Int = if (hunk.oldCount == 0) hunk.oldStart else hunk.oldStart + hunk.oldCount - 1

    /** Whether [hunks] follow one another on the old side, as those of a sound diff do. */
    fun inOrder(hunks: List<Hunk>): Boolean {
        var previousLast = -1
        for (hunk in hunks) {
            if (hunk.oldStart <= previousLast) return false
            previousLast = lastOldLine(hunk)
        }
        return true
    }

    /** The new-side number of old [line], or null when the line was removed or changed. */
    fun mapLine(line: Int, hunks: List<Hunk>): Int? {
        var net = 0
        for (hunk in hunks) {
            if (line > lastOldLine(hunk)) {
                net += hunk.newCount - hunk.oldCount
                continue
            }
            if (hunk.oldCount == 0 || line < hunk.oldStart) break
            return mapInside(line, hunk)
        }
        return line + net
    }

    private fun mapInside(line: Int, hunk: Hunk): Int? {
        var oldLine = hunk.oldStart
        var newLine = hunk.newStart
        for (hunkLine in hunk.lines) {
            when (hunkLine.kind) {
                HunkLine.Kind.CONTEXT -> {
                    if (oldLine == line) return newLine
                    oldLine++
                    newLine++
                }
                HunkLine.Kind.REMOVED -> {
                    if (oldLine == line) return null
                    oldLine++
                }
                HunkLine.Kind.ADDED -> newLine++
            }
        }
        return null
    }
}
