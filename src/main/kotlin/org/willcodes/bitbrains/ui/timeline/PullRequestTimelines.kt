package org.willcodes.bitbrains.ui.timeline

import com.intellij.openapi.project.Project
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.timeline.impl.TimelineFiles

/** Opens pull request timelines in editor tabs. */
internal object PullRequestTimelines {
    /**
     * Opens the timeline of [key]'s pull request in an editor tab, or selects its tab when one is already open; the tab
     * takes the focus when [focus] is true. Call on the UI thread.
     */
    fun open(project: Project, key: ReviewKey, focus: Boolean = true) {
        TimelineFiles.getInstance(project).open(key, focus)
    }
}
