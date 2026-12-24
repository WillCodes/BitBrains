package org.willcodes.bitbrains.ui.timeline

import com.intellij.openapi.actionSystem.DataKey

/** Data the timeline view provides to actions invoked inside it. */
internal object PullRequestTimelineDataKeys {
    /** The view model of the timeline the action was invoked in. */
    val VIEW_MODEL: DataKey<PullRequestTimelineViewModel> = DataKey.create("BitBrains.PullRequestTimelineViewModel")
}
