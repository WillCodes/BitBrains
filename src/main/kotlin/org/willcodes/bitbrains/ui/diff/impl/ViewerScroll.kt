package org.willcodes.bitbrains.ui.diff.impl

import com.intellij.diff.FrameDiffTool
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer
import com.intellij.diff.tools.util.side.OnesideTextDiffViewer
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer
import com.intellij.diff.util.DiffUtil
import com.intellij.diff.util.Side
import com.intellij.openapi.editor.Editor
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.LineRange
import org.willcodes.bitbrains.ui.details.DiffLine

/** Scrolls a text diff viewer to a line of one side, in side-by-side, unified and one-sided viewers. */
internal object ViewerScroll {
    /** Scrolls [viewer] to [line]; does nothing for viewers that show no text. Call on the EDT. */
    fun scroll(viewer: FrameDiffTool.DiffViewer, line: DiffLine) {
        val index = line.line - 1
        val side = line.side.toSide()
        when (viewer) {
            is TwosideTextDiffViewer -> {
                val editor = viewer.getEditor(side)
                if (index < editor.document.lineCount) DiffUtil.scrollEditor(editor, index, false)
            }
            is UnifiedDiffViewer -> {
                val oneside = viewer.transferLineToOneside(side, index)
                if (oneside >= 0 && oneside < viewer.editor.document.lineCount) DiffUtil.scrollEditor(viewer.editor, oneside, false)
            }
            is OnesideTextDiffViewer -> {
                if (index < viewer.editor.document.lineCount) DiffUtil.scrollEditor(viewer.editor, index, false)
            }
        }
    }

    /** The text editors of [viewer]; none for a viewer that shows no text. */
    fun editors(viewer: FrameDiffTool.DiffViewer): List<Editor> = when (viewer) {
        is TwosideTextDiffViewer -> viewer.editors
        is UnifiedDiffViewer -> listOf(viewer.editor)
        is OnesideTextDiffViewer -> listOf(viewer.editor)
        else -> emptyList()
    }

    /**
     * The side and 1-based lines of [editor]'s selection (the caret's line without one), one of [viewer]'s [editors],
     * or null unless every line of it is on the same side, in order without gaps (a unified editor interleaves the
     * sides). A selection ending at the start of a line leaves that line out.
     */
    fun selectedLines(viewer: FrameDiffTool.DiffViewer, editor: Editor): Pair<DiffSide, LineRange>? {
        if (editors(viewer).none { it === editor }) return null
        val document = editor.document
        val selection = editor.selectionModel
        val first: Int
        val last: Int
        if (selection.hasSelection()) {
            first = document.getLineNumber(selection.selectionStart)
            val end = document.getLineNumber(selection.selectionEnd)
            last = if (end > first && document.getLineStartOffset(end) == selection.selectionEnd) end - 1 else end
        } else {
            first = editor.caretModel.logicalPosition.line
            last = first
        }
        val located = (first..last).map { location(viewer, editor, it) ?: return null }
        val (side, start) = located.first()
        if (located.withIndex().any { (index, it) -> it.first != side || it.second != start + index }) return null
        return side to LineRange(start + 1, start + located.size)
    }

    /** The side and 0-based line shown at [editor]'s line [index]. */
    private fun location(viewer: FrameDiffTool.DiffViewer, editor: Editor, index: Int): Pair<DiffSide, Int>? = when (viewer) {
        is TwosideTextDiffViewer -> Side.entries.firstOrNull { viewer.getEditor(it) === editor }?.let { it.toDiffSide() to index }
        is UnifiedDiffViewer -> {
            val onNew = viewer.transferLineFromOneside(Side.RIGHT, index)
            val onOld = viewer.transferLineFromOneside(Side.LEFT, index)
            // A line both sides share is commented on its new side, as the gutter does.
            if (onNew >= 0) DiffSide.NEW to onNew else if (onOld >= 0) DiffSide.OLD to onOld else null
        }
        is OnesideTextDiffViewer -> viewer.side.toDiffSide() to index
        else -> null
    }

    /** The line and side of the caret of [editor], one of [viewer]'s [editors], or null when it is none of them. */
    fun caretIn(viewer: FrameDiffTool.DiffViewer, editor: Editor): DiffLine? = when (viewer) {
        is TwosideTextDiffViewer -> Side.entries.firstOrNull { viewer.getEditor(it) === editor }?.let { side ->
            DiffLine(side.toDiffSide(), editor.caretModel.logicalPosition.line + 1)
        }
        else -> if (editors(viewer).any { it === editor }) caret(viewer) else null
    }

    /** The line and side of the caret in [viewer], or null for a viewer that shows no text. */
    fun caret(viewer: FrameDiffTool.DiffViewer): DiffLine? = when (viewer) {
        is TwosideTextDiffViewer -> {
            val side = viewer.currentSide
            DiffLine(side.toDiffSide(), viewer.getEditor(side).caretModel.logicalPosition.line + 1)
        }
        is UnifiedDiffViewer -> {
            val line = viewer.editor.caretModel.logicalPosition.line
            val onNew = viewer.transferLineFromOneside(Side.RIGHT, line)
            if (onNew >= 0) DiffLine(DiffSide.NEW, onNew + 1)
            else viewer.transferLineFromOneside(Side.LEFT, line).takeIf { it >= 0 }?.let { DiffLine(DiffSide.OLD, it + 1) }
        }
        is OnesideTextDiffViewer -> DiffLine(viewer.side.toDiffSide(), viewer.editor.caretModel.logicalPosition.line + 1)
        else -> null
    }
}
