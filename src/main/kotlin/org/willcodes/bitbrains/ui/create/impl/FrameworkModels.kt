package org.willcodes.bitbrains.ui.create.impl

import com.intellij.collaboration.ui.codereview.CodeReviewProgressTreeModel
import com.intellij.collaboration.ui.codereview.create.CodeReviewTitleDescriptionViewModel
import com.intellij.collaboration.ui.codereview.details.model.CodeReviewChangeListViewModel
import com.intellij.collaboration.util.ChangesSelection
import com.intellij.collaboration.util.RefComparisonChange
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.RemoteFilePath
import com.intellij.openapi.vcs.changes.ui.ChangesBrowserNode
import com.intellij.openapi.vcs.history.ShortVcsRevisionNumber
import com.intellij.openapi.vcs.history.VcsRevisionNumber
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.FileChangeStatus
import org.willcodes.bitbrains.ui.create.CreatePullRequestViewModel
import org.willcodes.bitbrains.ui.text.OutsideText

/*
 * The review framework's view-model interfaces over the create view model, so the framework's title and description
 * editors and its changes tree can show it. They translate only.
 */

/** The framework's title and description editors over the form, which never waits for a text to load. */
@JvmDefaultWithoutCompatibility
internal class TitleDescriptionModel(private val vm: CreatePullRequestViewModel) : CodeReviewTitleDescriptionViewModel {
    override val titleText: StateFlow<String> get() = vm.title
    override val descriptionText: StateFlow<String> get() = vm.description
    override val isTemplateLoading: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

    override fun setTitle(text: String) = vm.setTitle(text)

    override fun setDescription(text: String) = vm.setDescription(text)
}

/** A branch name as the version-control framework names a revision. */
internal data class BranchRevision(val name: String) : ShortVcsRevisionNumber {
    override fun toShortString(): String = name

    override fun asString(): String = name

    override fun compareTo(other: VcsRevisionNumber?): Int = asString().compareTo(other?.asString().orEmpty())

    override fun toString(): String = name
}

/**
 * The framework's changes tree over the files of the preview, from [target] to [source]. Activating a file, by a
 * double click or Enter, gives it to [showFile].
 */
@JvmDefaultWithoutCompatibility
internal class PreviewChangesModel(
    override val project: Project,
    files: List<ChangedFile>,
    source: String,
    target: String,
    private val showFile: (ChangedFile) -> Unit = {},
) : CodeReviewChangeListViewModel {
    val files: Map<RefComparisonChange, ChangedFile> = LinkedHashMap<RefComparisonChange, ChangedFile>().apply {
        files.forEach { put(change(it, BranchRevision(target), BranchRevision(source)), it) }
    }

    override val changes: List<RefComparisonChange> = this.files.keys.toList()

    override val selectionRequests: SharedFlow<CodeReviewChangeListViewModel.SelectionRequest> =
        MutableSharedFlow<CodeReviewChangeListViewModel.SelectionRequest>().asSharedFlow()

    private val selection = MutableStateFlow<ChangesSelection?>(null)
    override val changesSelection: StateFlow<ChangesSelection?> = selection.asStateFlow()

    override fun updateSelectedChanges(selection: ChangesSelection?) {
        this.selection.value = selection
    }

    override fun showDiffPreview() = showDiff()

    override fun showDiff() {
        val selected = selection.value ?: return
        selected.changes.getOrNull(selected.selectedIdx)?.let(files::get)?.let(showFile)
    }

    companion object {
        /** [file] as a change: an added file has no old path and a removed one no new path, so the tree colours them. */
        fun change(file: ChangedFile, before: ShortVcsRevisionNumber, after: ShortVcsRevisionNumber): RefComparisonChange {
            val oldPath = file.oldPath.takeUnless { file.status == FileChangeStatus.ADDED && file.newPath != null }
            val newPath = file.newPath.takeUnless { file.status == FileChangeStatus.REMOVED && oldPath != null }
            return RefComparisonChange(before, oldPath?.let(::path), after, newPath?.let(::path))
        }

        private fun path(path: String): FilePath = RemoteFilePath(OutsideText.line(path).trimStart('/'), false)
    }
}

/** No per-file markers in the preview: every file reads as seen, with no discussions. */
internal class NoMarkers(private val files: Map<RefComparisonChange, ChangedFile>) : CodeReviewProgressTreeModel<ChangedFile>() {
    override val isLoading: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

    override fun asLeaf(node: ChangesBrowserNode<*>): ChangedFile? = (node.userObject as? RefComparisonChange)?.let(files::get)

    override fun isLoading(leafValue: ChangedFile): Boolean = false

    override fun isRead(leafValue: ChangedFile): Boolean = true

    override fun getUnresolvedDiscussionsCount(leafValue: ChangedFile): Int = 0
}
