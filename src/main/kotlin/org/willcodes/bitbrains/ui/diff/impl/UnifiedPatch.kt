package org.willcodes.bitbrains.ui.diff.impl

import org.willcodes.bitbrains.core.model.FileDiff
import org.willcodes.bitbrains.core.model.HunkLine
import org.willcodes.bitbrains.core.model.UnifiedDiff

/** Reads unified git diffs as Bitbucket returns them, and rebuilds a file's old text from its new text. */
internal object UnifiedPatch {
    /**
     * The file sections of [diff], in order. Text that is not part of a file section is ignored; a file with a hunk
     * that cannot be read whole is [FileDiff.broken].
     */
    fun parse(diff: String): List<FileDiff> = UnifiedDiff.read(diff).files

    /**
     * The old text of the file [patch] changed, rebuilt from its [newText] by undoing the hunks; null when the hunks do
     * not fit [newText] (the file is not the one the diff was made from, or the diff is inconsistent). Lines are
     * compared ignoring a trailing carriage return. A byte-order mark at the start of the file is ignored on both
     * sides, and the old text is returned without one. An added file's old text is empty.
     */
    fun oldText(patch: FileDiff, newText: String): String? {
        if (patch.binary || patch.broken) return null
        if (patch.isAdded) return ""
        val text = newText.removePrefix(BOM)
        val newEndsWithNewline = text.isEmpty() || text.endsWith('\n')
        val newLines = if (text.isEmpty()) emptyList() else text.removeSuffix("\n").split('\n')
        val old = ArrayList<String>(newLines.size)
        var position = 0
        var oldLacksNewline = false
        var newLacksNewline = false
        for (hunk in patch.hunks) {
            val begin = if (hunk.newCount == 0) hunk.newStart else hunk.newStart - 1
            if (begin < position || begin > newLines.size) return null
            while (position < begin) old += newLines[position++]
            // The hunk must start on the old side where its header says.
            if (old.size != (if (hunk.oldCount == 0) hunk.oldStart else hunk.oldStart - 1)) return null
            var oldSeen = 0
            var newSeen = 0
            for (line in hunk.lines) {
                // A removed line keeps the carriage return it had in the diff, as the file's own lines do.
                val lineText = line.text + if (line.carriageReturn) "\r" else ""
                when (line.kind) {
                    HunkLine.Kind.CONTEXT -> {
                        if (position >= newLines.size || !sameLine(newLines[position], lineText, position == 0)) return null
                        old += newLines[position++]
                        oldSeen++
                        newSeen++
                        if (line.noNewlineAfter) { oldLacksNewline = true; newLacksNewline = true }
                    }
                    HunkLine.Kind.REMOVED -> {
                        old += if (old.isEmpty()) lineText.removePrefix(BOM) else lineText
                        oldSeen++
                        if (line.noNewlineAfter) oldLacksNewline = true
                    }
                    HunkLine.Kind.ADDED -> {
                        if (position >= newLines.size || !sameLine(newLines[position], lineText, position == 0)) return null
                        position++
                        newSeen++
                        if (line.noNewlineAfter) newLacksNewline = true
                    }
                }
            }
            if (oldSeen != hunk.oldCount || newSeen != hunk.newCount) return null
        }
        while (position < newLines.size) old += newLines[position++]
        if (old.isEmpty()) return ""
        val oldEndsWithNewline = when {
            oldLacksNewline -> false
            newLacksNewline -> true
            newLines.isEmpty() -> true
            else -> newEndsWithNewline
        }
        return old.joinToString("\n") + if (oldEndsWithNewline) "\n" else ""
    }

    private fun sameLine(a: String, b: String, first: Boolean): Boolean {
        val diffLine = if (first) b.removePrefix(BOM) else b
        return a.removeSuffix("\r") == diffLine.removeSuffix("\r")
    }

    private const val BOM = "\uFEFF"
}
