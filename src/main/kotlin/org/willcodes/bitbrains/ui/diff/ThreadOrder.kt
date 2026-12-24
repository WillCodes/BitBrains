package org.willcodes.bitbrains.ui.diff

import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.ui.diff.impl.DiffPosition
import org.willcodes.bitbrains.ui.diff.impl.PlacedThread
import org.willcodes.bitbrains.ui.diff.impl.ThreadNavigation

/** A thread to move to: the index of its file and its line (1-based) there. */
internal data class ThreadStop(val fileIndex: Int, val thread: EntityId, val line: Int)

/**
 * The order of "next thread" and "previous thread" over the new sides of a pull request's files, the diff's order:
 * the files in the order given, and in each file its threads at their lines, top to bottom.
 */
internal object ThreadOrder {
    /**
     * The first thread after line [line] (1-based, 0 before the first) of file [fileIndex] among [perFile] (each file's
     * threads at their lines), or null at the end. A [fileIndex] of -1 is before the first file.
     */
    fun next(perFile: List<List<NewSideThread>>, fileIndex: Int, line: Int): ThreadStop? =
        ThreadNavigation.next(order(perFile), DiffPosition(fileIndex, line, DiffSide.NEW))?.let { ThreadStop(it.fileIndex, it.threadId, it.line) }

    /** The last thread before line [line] of file [fileIndex], or null at the start. A [fileIndex] past the last file is after it. */
    fun previous(perFile: List<List<NewSideThread>>, fileIndex: Int, line: Int): ThreadStop? =
        ThreadNavigation.previous(order(perFile), DiffPosition(fileIndex, line, DiffSide.NEW))?.let { ThreadStop(it.fileIndex, it.threadId, it.line) }

    private fun order(perFile: List<List<NewSideThread>>) =
        ThreadNavigation.order(perFile.map { threads -> threads.map { PlacedThread(it.thread, DiffSide.NEW, it.line) } })
}
