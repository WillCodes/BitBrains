package org.willcodes.bitbrains.ui.toolwindow

import org.willcodes.bitbrains.core.model.ReviewKey

/** A file whose editor tab shows a pull request, such as its timeline or its diff. */
internal interface PullRequestEditorFile {
    /** The pull request shown, and the account it is read through. */
    val key: ReviewKey
}
