package org.willcodes.bitbrains.ui.diff.impl

import com.intellij.diff.comparison.ComparisonManager
import com.intellij.diff.comparison.ComparisonPolicy
import com.intellij.openapi.progress.DumbProgressIndicator
import org.willcodes.bitbrains.core.model.DiffSide

/**
 * The order in which a file's diff shows the lines of its two sides: a line of the old side stands beside the new
 * side's line it was kept as or replaced by (a removed block just above the new line that follows it), so threads on
 * either side can be visited top to bottom as the diff shows them. On one row the old side comes first.
 */
internal class DiffRows(changes: List<Change>) {
    /**
     * One changed block: old lines [oldStart] until [oldEnd] stand in place of new lines [newStart] until [newEnd]
     * (0-based, ends excluded; an empty side has start and end equal).
     */
    data class Change(val oldStart: Int, val oldEnd: Int, val newStart: Int, val newEnd: Int)

    private val changes: List<Change> = changes.sortedBy { it.oldStart }

    /**
     * Where [line] (1-based; 0 is before the first line) of [side] stands in the diff: a larger rank is further down.
     * The old side's line on a row ranks just before the new side's line on it.
     */
    fun rank(side: DiffSide, line: Int): Int = if (side == DiffSide.NEW) plain(DiffSide.NEW, line) else oldRank(line)

    private fun oldRank(line: Int): Int {
        if (line <= 0) return 0
        val index = line - 1
        var delta = 0
        for (change in changes) {
            if (index < change.oldStart) break
            if (index < change.oldEnd) {
                val lastNew = maxOf(change.newEnd - change.newStart - 1, 0)
                return plain(DiffSide.OLD, change.newStart + minOf(index - change.oldStart, lastNew) + 1)
            }
            delta = change.newEnd - change.oldEnd
        }
        return plain(DiffSide.OLD, index + delta + 1)
    }

    companion object {
        /** Ranks by line alone, the old side first: for a file whose changes are not known. */
        val NONE: DiffRows = DiffRows(emptyList())

        /** The rank of [line] of [side] when the lines of both sides are taken as the same rows. */
        fun plain(side: DiffSide, line: Int): Int = 2 * line + if (side == DiffSide.NEW) 1 else 0

        /** The rows of the diff from [before] to [after], compared line by line as the diff viewer compares them. */
        fun of(before: String, after: String): DiffRows = DiffRows(
            ComparisonManager.getInstance().compareLines(before, after, ComparisonPolicy.DEFAULT, DumbProgressIndicator.INSTANCE).map {
                Change(it.startLine1, it.endLine1, it.startLine2, it.endLine2)
            },
        )
    }
}
