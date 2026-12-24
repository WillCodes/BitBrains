package org.willcodes.bitbrains.ui.details

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import javax.swing.JComponent

/**
 * The places in the details view where other components add their own parts. Each is empty unless a
 * [PullRequestDetailsSlotProvider] fills it:
 * - [REVIEW_ACTIONS] below the header: approve, request changes, decline, submitting drafts, links.
 * - [BRANCH_ACTIONS] at the end of the branches line: checkout and other branch actions.
 * - [ISSUES] on its own line below the branches line: text links to the issues the title and branch names name.
 * - [MERGE_CHECKS] below the build statuses: what blocks a merge.
 * - [TIMELINE] below the description: a way into the pull request's timeline.
 * - [BOTTOM_ACTIONS] at the bottom of the whole view, below the changed files, in a bar shown while any of its
 *   components is visible: at its right the view's main actions, draft or ready, and merge, at its left the drafts.
 */
internal enum class DetailsSlot { REVIEW_ACTIONS, BRANCH_ACTIONS, MERGE_CHECKS, TIMELINE, BOTTOM_ACTIONS, ISSUES }

/** What a slot's content may use: the project, the tab's session (held while the tab is open) and the view model. */
internal class DetailsSlotContext(
    val project: Project,
    val session: PullRequestSession,
    val viewModel: PullRequestDetailsViewModel,
) {
    val key: ReviewKey get() = viewModel.key
}

/**
 * Supplies the content of one or more [DetailsSlot]s. Every registered provider is asked, in registration order, and
 * every non-null component is shown in the slot.
 */
internal interface PullRequestDetailsSlotProvider {
    /**
     * The component for [slot] in one details view, or null for none. Called on the UI thread when the view is built;
     * the component's coroutines run in [scope], cancelled when the view's tab closes.
     */
    fun create(slot: DetailsSlot, scope: CoroutineScope, context: DetailsSlotContext): JComponent?

    companion object {
        val EP_NAME: ExtensionPointName<PullRequestDetailsSlotProvider> = ExtensionPointName("org.willcodes.BitBrains.pullRequestDetailsSlot")
    }
}

/**
 * A request to show the diff of [file] of [key]'s pull request. [comparison] says which diff that is, and so where
 * its content comes from:
 * - [FilesComparison.WholePullRequest] for all commits: the pull request's own diff (`PullRequestSession.diff(paths)`),
 *   which Bitbucket takes against the merge base with the target branch. The target branch's head is deliberately not
 *   given as a "before" side: comparing against it would show the target branch's own changes as well.
 * - [FilesComparison.SingleCommit] for one commit: that commit against its first parent (`commitDiff(commit, path)`).
 * - [FilesComparison.Between] for the changes since a commit: straight from one commit to the other
 *   (`diffBetween(from, to, path)`).
 * - [FilesComparison.AsOf] for the code a comment was written on: the pull request's diff as it was for the commits
 *   recorded on the comment (`diffAsOf(source, destination, path)`), shown apart from the pull request's own diff.
 *
 * [selection] is the tree's selection the request was made in, and [files] are the files of that selection, in
 * tree order, so the diff can move between them.
 *
 * [reveal], when set, is the line the diff scrolls to once [file] is shown, such as the line of a comment thread.
 */
internal data class ChangedFileDiffRequest(
    val key: ReviewKey,
    val file: ChangedFile,
    val selection: CommitSelection,
    val files: List<ChangedFile>,
    val comparison: FilesComparison,
    val reveal: DiffLine? = null,
)

/** A line on one side of a diff: [line] is 1-based, on the old ([DiffSide.OLD]) or new ([DiffSide.NEW]) file. */
internal data class DiffLine(val side: DiffSide, val line: Int) {
    init {
        require(line >= 1) { "Lines start at 1" }
    }
}

/**
 * Opens the diff of a changed file when the user selects or activates it in the changed-files tree. The first
 * registered opener is used; without one, nothing opens.
 */
internal interface PullRequestDiffOpener {
    /**
     * Called on the UI thread when a changed file is selected or activated.
     *
     * [focus] = true: the user activated the file (double click or Enter): open the diff for [request] and focus it.
     *
     * [focus] = false: the file was only selected, which also happens when the tree is rebuilt and restores its
     * selection: update a diff of this pull request that is already shown so it follows [request]; never open one.
     */
    fun open(project: Project, request: ChangedFileDiffRequest, focus: Boolean)

    companion object {
        val EP_NAME: ExtensionPointName<PullRequestDiffOpener> = ExtensionPointName("org.willcodes.BitBrains.pullRequestDiffOpener")

        /** Opens nothing. */
        val NONE: PullRequestDiffOpener = object : PullRequestDiffOpener {
            override fun open(project: Project, request: ChangedFileDiffRequest, focus: Boolean) = Unit
        }

        /** The first registered opener, or [NONE]. */
        fun get(): PullRequestDiffOpener = EP_NAME.extensionList.firstOrNull() ?: NONE
    }
}

/**
 * Shows one comment of a pull request where its conversation is read, scrolled to it, when a link or a task asks the
 * pull request's tab to go to a comment that is not at a line of the current diff. The first registered opener is
 * used; without one, the tab alone is shown.
 */
internal interface PullRequestCommentOpener {
    /** Shows [comment] (a published comment or a comment draft) of [key]'s pull request and focuses it. On the UI thread. */
    fun open(project: Project, key: ReviewKey, comment: EntityId)

    companion object {
        val EP_NAME: ExtensionPointName<PullRequestCommentOpener> = ExtensionPointName("org.willcodes.BitBrains.pullRequestCommentOpener")

        /** Opens nothing. */
        val NONE: PullRequestCommentOpener = object : PullRequestCommentOpener {
            override fun open(project: Project, key: ReviewKey, comment: EntityId) = Unit
        }

        /** The first registered opener, or [NONE]. */
        fun get(): PullRequestCommentOpener = EP_NAME.extensionList.firstOrNull() ?: NONE
    }
}

/**
 * Markers on the files of the changed-files tree: whether the user has viewed a file, and how many unresolved
 * discussions it has. A file not viewed is shown as such; without markers every file is shown plainly.
 */
internal interface ChangedFileMarkers {
    /** Emits whenever any marker may have changed. */
    val changes: Flow<Unit>

    fun isViewed(file: ChangedFile): Boolean

    fun unresolvedDiscussions(file: ChangedFile): Int

    companion object {
        /** No markers: every file viewed, no discussions. */
        val NONE: ChangedFileMarkers = object : ChangedFileMarkers {
            override val changes: Flow<Unit> = emptyFlow()

            override fun isViewed(file: ChangedFile): Boolean = true

            override fun unresolvedDiscussions(file: ChangedFile): Int = 0
        }
    }
}

/**
 * Markers whose viewed state the user can change: files marked viewed stay so until they change. Provided to the
 * changed-files actions through [PullRequestDetailsDataKeys.VIEWED_FILES].
 */
internal interface ViewedFileMarks : ChangedFileMarkers {
    /** True when files can be marked now: the pull request's source head is known. */
    val canMark: Boolean

    /** Marks [files] viewed at the current source head, or clears their marks when [viewed] is false. Returns at once. */
    fun setViewed(files: Collection<ChangedFile>, viewed: Boolean)
}

/** Supplies the [ChangedFileMarkers] of a details view. The first registered provider that returns markers is used. */
internal interface ChangedFileMarkersProvider {
    /** The markers for one details view, or null for none; their coroutines run in [scope], cancelled when the tab closes. */
    fun create(scope: CoroutineScope, context: DetailsSlotContext): ChangedFileMarkers?

    companion object {
        val EP_NAME: ExtensionPointName<ChangedFileMarkersProvider> = ExtensionPointName("org.willcodes.BitBrains.changedFileMarkers")
    }
}
