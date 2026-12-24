package org.willcodes.bitbrains.ui.details.impl

import com.intellij.collaboration.ui.codereview.CodeReviewProgressTreeModel
import com.intellij.collaboration.ui.codereview.details.data.ReviewRequestState
import com.intellij.collaboration.ui.codereview.details.model.CodeReviewChangeListViewModel
import com.intellij.collaboration.ui.codereview.details.model.CodeReviewChangesViewModel
import com.intellij.collaboration.ui.codereview.details.model.CodeReviewDetailsViewModel
import com.intellij.collaboration.util.ChangesSelection
import com.intellij.collaboration.util.RefComparisonChange
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.RemoteFilePath
import com.intellij.openapi.vcs.changes.ui.ChangesBrowserNode
import com.intellij.openapi.vcs.changes.ui.ChangesGroupingSupport
import com.intellij.openapi.vcs.history.ShortVcsRevisionNumber
import com.intellij.openapi.vcs.history.VcsRevisionNumber
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.FileChangeStatus
import org.willcodes.bitbrains.ui.details.ChangedFileMarkers
import org.willcodes.bitbrains.ui.details.ChangedFilesContent
import org.willcodes.bitbrains.ui.details.CommitRow
import org.willcodes.bitbrains.ui.details.CommitSelection
import org.willcodes.bitbrains.ui.details.FilesComparison
import org.willcodes.bitbrains.ui.details.PullRequestDetailsViewModel
import org.willcodes.bitbrains.ui.details.TreeMode
import org.willcodes.bitbrains.ui.text.OutsideText

/*
 * The review framework's view-model interfaces, implemented over the details view model so the framework's
 * components can render it. They hold no logic of their own beyond translating between the two. They inherit the
 * interfaces' default members as they are, so no bridges to deprecated defaults are generated.
 */

/** The title, number and link of the framework's title component. The title is passed escaped: the framework inserts it as HTML. */
@JvmDefaultWithoutCompatibility
internal class TitleModel(vm: PullRequestDetailsViewModel) : CodeReviewDetailsViewModel {
    override val number: String = "#${vm.key.pr.number}"
    override val url: String = vm.webUrl
    override val title: Flow<String> = vm.header.mapNotNull { it.value?.title }.distinctUntilChanged().map(OutsideText::htmlFragment)
    override val description: Flow<String> = vm.header.mapNotNull { it.value?.description }.distinctUntilChanged().map(OutsideText::htmlFragment)

    /** The state is shown by the details view's own label, in Bitbucket's terms, so the framework's tag stays hidden. */
    override val reviewRequestState: Flow<ReviewRequestState> = flowOf(ReviewRequestState.OPENED)
}

/** The framework's commit chooser: the commits oldest first; index -1 (or any negative index) means all commits. */
@JvmDefaultWithoutCompatibility
internal class CommitsModel(scope: CoroutineScope, private val vm: PullRequestDetailsViewModel) : CodeReviewChangesViewModel<CommitRow> {
    override val reviewCommits: StateFlow<List<CommitRow>> = vm.commits.map { it.value.orEmpty() }
        .stateIn(scope, SharingStarted.Eagerly, vm.commits.value.value.orEmpty())

    override val selectedCommitIndex: StateFlow<Int> = combine(reviewCommits, vm.commitSelection, ::indexOf)
        .stateIn(scope, SharingStarted.Eagerly, indexOf(reviewCommits.value, vm.commitSelection.value))

    override val selectedCommit: StateFlow<CommitRow?> = combine(reviewCommits, selectedCommitIndex) { commits, index -> commits.getOrNull(index) }
        .stateIn(scope, SharingStarted.Eagerly, reviewCommits.value.getOrNull(selectedCommitIndex.value))

    override fun selectCommit(index: Int) {
        val commit = reviewCommits.value.getOrNull(index)
        vm.selectCommit(if (commit == null) CommitSelection.All else CommitSelection.One(commit.hash))
    }

    override fun selectNextCommit() {
        val next = selectedCommitIndex.value + 1
        if (next < reviewCommits.value.size) selectCommit(next)
    }

    override fun selectPreviousCommit() {
        val previous = selectedCommitIndex.value - 1
        if (previous >= 0) selectCommit(previous)
    }

    override fun commitHash(commit: CommitRow): String = commit.shortHash

    private fun indexOf(commits: List<CommitRow>, selection: CommitSelection): Int =
        (selection as? CommitSelection.One)?.let { one -> commits.indexOfFirst { it.hash == one.hash } } ?: -1
}

/** A commit hash as the version-control framework names a revision. */
internal data class CommitRevision(val hash: String) : ShortVcsRevisionNumber {
    override fun asString(): String = hash

    override fun toShortString(): String = hash.take(CommitRow.SHORT_HASH_LENGTH)

    override fun compareTo(other: VcsRevisionNumber?): Int = asString().compareTo(other?.asString().orEmpty())

    override fun toString(): String = hash
}

/**
 * The framework's change list over one [content]: each changed file as a change between the compared commits, with
 * the old path of a renamed file. Selecting a file asks for its diff without focus; activating it, with focus.
 */
@JvmDefaultWithoutCompatibility
internal class ChangeListModel(
    override val project: Project,
    content: ChangedFilesContent,
    private val vm: PullRequestDetailsViewModel,
    private val groupingKeys: StateFlow<Set<String>>,
) : CodeReviewChangeListViewModel.WithGrouping {
    /** Each change's file. */
    val files: Map<RefComparisonChange, ChangedFile> = LinkedHashMap<RefComparisonChange, ChangedFile>().apply {
        content.files.forEach { put(change(it, content.comparison), it) }
    }

    override val changes: List<RefComparisonChange> = files.keys.toList()

    private val requests = MutableSharedFlow<CodeReviewChangeListViewModel.SelectionRequest>(extraBufferCapacity = 1)
    override val selectionRequests: SharedFlow<CodeReviewChangeListViewModel.SelectionRequest> = requests.asSharedFlow()

    private val selection = MutableStateFlow<ChangesSelection?>(null)
    override val changesSelection: StateFlow<ChangesSelection?> = selection.asStateFlow()

    override val grouping: StateFlow<Set<String>> get() = groupingKeys

    override fun setGrouping(grouping: Collection<String>) {
        vm.setTreeMode(if (ChangesGroupingSupport.DIRECTORY_GROUPING in grouping) TreeMode.GROUPED_BY_DIRECTORY else TreeMode.FLAT)
    }

    override fun updateSelectedChanges(selection: ChangesSelection?) {
        val previous = this.selection.value
        this.selection.value = selection
        if (selection != null && selection != previous) selected(selection)?.let { vm.openDiff(it, focus = false) }
    }

    override fun showDiffPreview() {
        selection.value?.let(::selected)?.let { vm.openDiff(it, focus = true) }
    }

    override fun showDiff() = showDiffPreview()

    /** The files selected in the tree: the one file of a single selection, every file of a multiple one. */
    val selectedFiles: List<ChangedFile>
        get() = when (val current = selection.value) {
            null -> emptyList()
            is ChangesSelection.Precise -> listOfNotNull(selected(current))
            else -> current.changes.mapNotNull(files::get)
        }

    /** Asks the tree to select [file]. */
    fun select(file: ChangedFile) {
        files.entries.firstOrNull { it.value == file }?.let { requests.tryEmit(CodeReviewChangeListViewModel.SelectionRequest.OneChange(it.key)) }
    }

    private fun selected(selection: ChangesSelection): ChangedFile? =
        selection.changes.getOrNull(selection.selectedIdx)?.let(files::get)

    companion object {
        /** The grouping keys of [mode]. */
        fun groupingOf(mode: TreeMode): Set<String> = when (mode) {
            TreeMode.FLAT -> emptySet()
            TreeMode.GROUPED_BY_DIRECTORY -> setOf(ChangesGroupingSupport.DIRECTORY_GROUPING)
        }

        /**
         * [file] as a change between the revisions [comparison] names: an added file has no old path, a removed one no
         * new path, so the tree colours them as added and deleted; a renamed or modified file has both and is coloured as
         * modified. The whole pull request's "before" side is its merge base, which is not known here, so it is left unnamed.
         */
        fun change(file: ChangedFile, comparison: FilesComparison): RefComparisonChange {
            val (before, after) = when (comparison) {
                is FilesComparison.WholePullRequest -> null to comparison.sourceHead
                is FilesComparison.SingleCommit -> comparison.parent to comparison.commit
                is FilesComparison.Between -> comparison.from to comparison.to
                // Not asked for from the tree; like the whole pull request, the merge base it starts from is not known here.
                is FilesComparison.AsOf -> null to comparison.source
            }
            // A change keeps at least one path, whatever its status says.
            val oldPath = file.oldPath.takeUnless { file.status == FileChangeStatus.ADDED && file.newPath != null }
            val newPath = file.newPath.takeUnless { file.status == FileChangeStatus.REMOVED && oldPath != null }
            return RefComparisonChange(
                CommitRevision(before ?: UNKNOWN_REVISION),
                oldPath?.let(::path),
                CommitRevision(after ?: UNKNOWN_REVISION),
                newPath?.let(::path),
            )
        }

        private fun path(path: String): FilePath = RemoteFilePath(OutsideText.line(path).trimStart('/'), false)

        private const val UNKNOWN_REVISION = ""
    }
}

/** The framework's per-file progress markers, from [markers]; repainted whenever they change. */
internal class MarkersTreeModel(
    scope: CoroutineScope,
    private val markers: ChangedFileMarkers,
    private val files: Map<RefComparisonChange, ChangedFile>,
) : CodeReviewProgressTreeModel<ChangedFile>() {
    override val isLoading: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

    init {
        scope.launch { markers.changes.collect { fireModelChanged() } }
    }

    override fun asLeaf(node: ChangesBrowserNode<*>): ChangedFile? = (node.userObject as? RefComparisonChange)?.let(files::get)

    override fun isLoading(leafValue: ChangedFile): Boolean = false

    override fun isRead(leafValue: ChangedFile): Boolean = markers.isViewed(leafValue)

    override fun getUnresolvedDiscussionsCount(leafValue: ChangedFile): Int = markers.unresolvedDiscussions(leafValue)
}
