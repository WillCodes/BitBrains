package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.openapi.project.Project
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.details.PullRequestCommentOpener

/** Shows a comment in its pull request's timeline: the timeline opens, focused, and scrolls to the comment's thread. */
internal class TimelineCommentOpener : PullRequestCommentOpener {
    override fun open(project: Project, key: ReviewKey, comment: EntityId) = TimelineFiles.getInstance(project).open(key, comment)
}
