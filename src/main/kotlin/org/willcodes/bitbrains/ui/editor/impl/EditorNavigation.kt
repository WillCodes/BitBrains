package org.willcodes.bitbrains.ui.editor.impl

import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.ui.diff.NewSideThread
import org.willcodes.bitbrains.ui.diff.ThreadOrder

/** A thread to move to: the changed file it is on and its line, 1-based (in the editor when the file is open, else in the pull request's text). */
internal data class CommentTarget(val file: ChangedFile, val thread: EntityId, val line: Int)

/**
 * The order of "next comment" and "previous comment" in the editor, the diff's order ([ThreadOrder]): the pull
 * request's changed files in the order the pull request lists them, and in each file its threads at their lines, top
 * to bottom. The file open in the editor contributes the threads it shows, at their editor lines; other files the
 * threads they would show.
 */
internal object EditorNavigation {
    /**
     * The next ([forward]) or previous thread from line [line] (1-based) of [current], or null at the end. [stops] gives
     * each file's threads and lines. From a file the pull request does not change, "next" goes to the first thread and
     * "previous" to the last.
     */
    fun target(
        files: List<ChangedFile>,
        current: ChangedFile?,
        line: Int,
        forward: Boolean,
        stops: (ChangedFile) -> List<NewSideThread>,
    ): CommentTarget? {
        val perFile = files.map(stops)
        val index = current?.let(files::indexOf) ?: -1
        val (fileIndex, at) = when {
            index >= 0 -> index to line
            forward -> -1 to 0
            else -> files.size to 0
        }
        val found = (if (forward) ThreadOrder.next(perFile, fileIndex, at) else ThreadOrder.previous(perFile, fileIndex, at)) ?: return null
        return CommentTarget(files[found.fileIndex], found.thread, found.line)
    }
}
