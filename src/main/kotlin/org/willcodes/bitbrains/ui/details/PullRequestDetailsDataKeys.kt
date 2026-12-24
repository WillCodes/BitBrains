package org.willcodes.bitbrains.ui.details

import com.intellij.openapi.actionSystem.DataKey
import org.willcodes.bitbrains.core.model.ChangedFile

/** Data the details view provides to actions invoked inside it. */
internal object PullRequestDetailsDataKeys {
    /** The view model of the pull request whose details view the action was invoked in. */
    val VIEW_MODEL: DataKey<PullRequestDetailsViewModel> = DataKey.create("BitBrains.PullRequestDetailsViewModel")

    /** Editing the pull request's title, description and reviewers in place; provided anywhere in the details view. */
    val EDITOR: DataKey<PullRequestEditor> = DataKey.create("BitBrains.PullRequestDetailsEditor")

    /** Which changes the changed-files tree shows; provided anywhere in the details view. */
    val COMMIT_SELECTION: DataKey<CommitSelection> = DataKey.create("BitBrains.PullRequestDetailsCommitSelection")

    /**
     * The files selected in the changed-files tree, in tree order; empty when none is selected. Provided in the
     * changed-files part of the view, for the actions of [CHANGED_FILES_TOOLBAR] and [CHANGED_FILES_POPUP].
     */
    val SELECTED_FILES: DataKey<List<ChangedFile>> = DataKey.create("BitBrains.PullRequestDetailsSelectedFiles")

    /** The viewed marks of the changed files, when they can be changed; provided in the changed-files part of the view. */
    val VIEWED_FILES: DataKey<ViewedFileMarks> = DataKey.create("BitBrains.PullRequestDetailsViewedFiles")

    /** The action that starts editing the title, description and reviewers. */
    const val EDIT_ACTION: String = "BitBrains.Details.Edit"

    /** The action group shown above the changed-files tree. */
    const val CHANGED_FILES_TOOLBAR: String = "BitBrains.Details.ChangedFiles.Toolbar"

    /** The action group of the changed-files tree's context menu. */
    const val CHANGED_FILES_POPUP: String = "BitBrains.Details.ChangedFiles.Popup"

    /** The action place of the changed-files toolbar and context menu. */
    const val CHANGED_FILES_PLACE: String = "BitBrains.Details.ChangedFiles"
}
