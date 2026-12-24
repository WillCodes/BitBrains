package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.openapi.project.Project
import org.willcodes.bitbrains.ui.details.ChangedFileDiffRequest
import org.willcodes.bitbrains.ui.details.DiffLine
import org.willcodes.bitbrains.ui.details.PullRequestDiffOpener

/** A thread's file to open in the diff: [request] names the file and comparison, and [line] is the thread's line, when it has one to show. */
internal data class TimelineDiffTarget(val request: ChangedFileDiffRequest, val line: DiffLine?)

/** Hands a code thread's file to the registered diff opener. */
internal object TimelineDiffOpening {
    /** The request given to the diff opener for [target]: its file, scrolled to its line when it has one. */
    fun request(target: TimelineDiffTarget): ChangedFileDiffRequest = target.request.copy(reveal = target.line)

    /** Opens [target]'s file in the diff and focuses it; on the UI thread. */
    fun open(project: Project, target: TimelineDiffTarget) {
        PullRequestDiffOpener.get().open(project, request(target), focus = true)
    }
}
