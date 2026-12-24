package org.willcodes.bitbrains.ui.create

import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.data.FileChanges
import org.willcodes.bitbrains.core.data.RepositoryPageToken
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.Branch
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.User

/** A failure as the create view shows it: [message] and [details] are plain text, never HTML. */
internal data class ErrorMessage(@Nls val message: String, val details: String)

/** A branch offered as the source; [pushed] is false when Bitbucket does not have it yet. */
internal data class SourceChoice(val branch: LocalBranch, val pushed: Boolean) {
    companion object {
        /** [branch] of Bitbucket, where no local branch stands for it. */
        fun onServer(branch: Branch): SourceChoice =
            SourceChoice(LocalBranch(branch.name, onRemote = true, remoteHash = branch.commitHash, isLocal = false), pushed = true)
    }
}

/** What a search of Bitbucket's branches by name gave. */
internal sealed interface BranchSearch {
    /** A page of the matching branches; [next] names the page after it, null on the last one. */
    data class Found(val branches: List<Branch>, val next: RepositoryPageToken?) : BranchSearch

    data class Failed(val error: ErrorMessage) : BranchSearch
}

/** Whether Bitbucket has branches for a search besides those known here. */
internal enum class UnlistedBranches {
    /** Every branch is known. */
    NONE,

    /** There are more; they are asked for once part of a name is typed. */
    TYPE_TO_FIND,

    /** There may be more, which [CreatePullRequestViewModel.findBranches] finds. */
    ON_SERVER,
}

/** Where the chosen source branch stands against Bitbucket. */
internal sealed interface SourceStatus {
    /** Not known yet: the branches are still being read. */
    data object Unknown : SourceStatus

    /** No source branch: no git repository of the project has the Bitbucket remote, or no branch is checked out. */
    data object NoBranch : SourceStatus

    /** Bitbucket has the branch at the same commit as the local branch, as far as the IDE knows. */
    data object Pushed : SourceStatus

    /**
     * Bitbucket does not have the branch; it must be pushed first. [canPush] when it is the checked-out branch, the
     * one the IDE's push dialog pushes.
     */
    data class NotPushed(val branch: LocalBranch, val canPush: Boolean) : SourceStatus

    /**
     * Bitbucket has the branch, but at another commit than the local branch: the pull request shows Bitbucket's.
     * [canPush] when it is the checked-out branch and it is ahead of Bitbucket; a branch behind or apart from
     * Bitbucket's is not offered a push, which Bitbucket would refuse.
     */
    data class Differs(val branch: LocalBranch, val canPush: Boolean) : SourceStatus
}

/** The repository's branches, offered as targets. [complete] is false when there were more than were read. */
internal sealed interface BranchesState {
    data object Loading : BranchesState

    data class Loaded(val names: List<String>, val complete: Boolean) : BranchesState

    data class Failed(val error: ErrorMessage) : BranchesState
}

/** What creating would add to the target: the commits and the changed files between the two branches. */
internal sealed interface PreviewState {
    /** Nothing to compare: a branch is missing, the source is not on Bitbucket, or both are the same branch. */
    data object Waiting : PreviewState

    data object Loading : PreviewState

    data class Failed(val error: ErrorMessage) : PreviewState

    /** The source has no commits that the target lacks. */
    data object NoChanges : PreviewState

    /**
     * Commits newest first; [commitsComplete] is false when there were more than were read. [target] is what the
     * source was compared with: the commit at the head of the target branch, or the branch's name when that is not known.
     */
    data class Ready(val commits: List<Commit>, val commitsComplete: Boolean, val changes: FileChanges, val target: String) : PreviewState
}

/**
 * The changed files the preview lists: all those of the comparison while no commit is selected, otherwise those of the
 * selected commit alone, read when it is selected.
 */
internal sealed interface ShownFiles {
    /** No preview to list files of. */
    data object None : ShownFiles

    /** Every file the pull request would change. */
    data class All(val changes: FileChanges) : ShownFiles

    data class Loading(val commit: Commit) : ShownFiles

    /** The files [commit] changed, against its first parent. */
    data class OfCommit(val commit: Commit, val changes: FileChanges) : ShownFiles

    data class Failed(val commit: Commit, val error: ErrorMessage) : ShownFiles
}

/**
 * What a list of changed files compares: [files] of [repository] from the merge base of [destination] and [source] to
 * the commit [source], read through [account].
 */
internal data class FilesComparison(val account: AccountId, val repository: RepoRef, val source: String, val destination: String, val files: List<ChangedFile>)

/** An open pull request from the chosen source branch; [sameTarget] when it also targets the chosen branch. */
internal data class ExistingPullRequest(val pullRequest: PullRequest, val sameTarget: Boolean)

/** Whether an open pull request from the chosen source branch is known. */
internal sealed interface ExistingCheck {
    /** Nothing to look up: no source branch on Bitbucket. */
    data object NotNeeded : ExistingCheck

    /** The lookup for the current source branch is running. */
    data object Checking : ExistingCheck

    /** The lookup finished; [found] is null when no pull request is open from the branch. */
    data class Known(val found: ExistingPullRequest?) : ExistingCheck

    /** The lookup failed; creating waits until a retry succeeds. */
    data class Failed(val error: ErrorMessage) : ExistingCheck
}

/** The people reviewers can be chosen from: the workspace's members, or those a search of the server found. */
internal sealed interface ReviewerSearch {
    /** Not read yet; read on first use. */
    data object NotLoaded : ReviewerSearch

    data object Loading : ReviewerSearch

    /** [members] in full, or only the first of them when not [complete]. */
    data class Available(val members: List<User>, val complete: Boolean = true) : ReviewerSearch

    /** Members cannot be read (for example the token lacks the workspace scope); default reviewers still apply. */
    data class Unavailable(val error: ErrorMessage) : ReviewerSearch
}

/**
 * Why the pull request cannot be created yet: [LOADING] while the branches or the open pull requests of the source
 * are still being read, [EXISTING_UNKNOWN] when reading the open pull requests failed.
 */
internal enum class CreateProblem { LOADING, NO_SOURCE, SOURCE_NOT_PUSHED, NO_TARGET, SAME_BRANCH, NO_TITLE, ALREADY_EXISTS, EXISTING_UNKNOWN }

/** Where creating stands. */
internal sealed interface CreateState {
    data object Editing : CreateState

    /** The request is on its way; [asDraft] when it creates a draft. */
    data class Creating(val asDraft: Boolean = false) : CreateState

    /** The request failed; the form keeps everything the user entered. */
    data class Failed(val error: ErrorMessage) : CreateState

    /** The pull request was created; [asDraft] when it was asked for as a draft. */
    data class Created(val pullRequest: PullRequest, val asDraft: Boolean = false) : CreateState
}

/**
 * The create pull request form without Swing, for one repository through one account. Pull requests are created
 * from a branch of the same repository only.
 *
 * Fields are prefilled ([PullRequestPrefill]) when the branches, commits or default reviewers become known; a field
 * the user has changed is never prefilled again.
 */
internal interface CreatePullRequestViewModel {
    val repository: RepoRef

    /**
     * The local branches Bitbucket has, and the checked-out branch whether or not it has it; the checked-out one first.
     * A chosen source that has no local branch comes last.
     */
    val sourceChoices: StateFlow<List<SourceChoice>>

    /** The chosen source branch; the checked-out branch until the user picks another. */
    val source: StateFlow<LocalBranch?>

    val sourceStatus: StateFlow<SourceStatus>

    val targetBranches: StateFlow<BranchesState>

    /** The chosen target branch; the repository's main branch until the user picks another. */
    val target: StateFlow<String?>

    val title: StateFlow<String>

    val description: StateFlow<String>

    val reviewers: StateFlow<List<User>>

    val reviewerSearch: StateFlow<ReviewerSearch>

    val closeSourceBranch: StateFlow<Boolean>

    /**
     * False where a new pull request cannot ask for its source branch to be closed: the form then has no such option.
     */
    val offersCloseSourceBranch: Boolean get() = true

    val preview: StateFlow<PreviewState>

    /** The commit of the preview the user selected, or null for none; cleared when the preview no longer lists it. */
    val selectedCommit: StateFlow<Commit?>

    val shownFiles: StateFlow<ShownFiles>

    /** What [shown] compares, by commit; null when it lists no files, or those of a preview no longer shown. */
    fun comparisonOf(shown: ShownFiles): FilesComparison?

    /** The directory of the project's checkout while the source is the branch checked out there, otherwise null. */
    fun checkoutOfSource(): String?

    /** The open pull request from the source branch, when one is known; null while it is unknown or there is none. */
    val existing: StateFlow<ExistingPullRequest?>

    /** Where the lookup of open pull requests from the source branch stands. */
    val existingCheck: StateFlow<ExistingCheck>

    /** Every reason creating is not possible now; empty when it is. */
    val problems: StateFlow<List<CreateProblem>>

    val createState: StateFlow<CreateState>

    /** Every branch known here that can be the source: the [sourceChoices], then Bitbucket's other branches. */
    fun knownSources(): List<SourceChoice>

    /** Every branch known here that can be the target. */
    fun knownTargets(): List<Branch>

    /** Whether Bitbucket has branches whose name contains [query] that are not known here. */
    fun unlistedBranches(query: String): UnlistedBranches

    /** Asks Bitbucket for the branches whose name contains [query]: the first page, or the one [after] names. */
    suspend fun findBranches(query: String, after: RepositoryPageToken?): BranchSearch

    fun selectSource(branch: LocalBranch)

    /** Chooses the branch [name], whose head is [commitHash] when known, as the target. */
    fun selectTarget(name: String, commitHash: String? = null)

    fun setTitle(text: String)

    fun setDescription(text: String)

    fun addReviewer(user: User)

    fun removeReviewer(user: User)

    fun setCloseSourceBranch(value: Boolean)

    /** Selects [commit] of the preview, so its own changed files are listed; null lists all of them again. */
    fun selectCommit(commit: Commit?)

    /** Reads the selected commit's files again after a failure. */
    fun retryCommitFiles()

    /** Reads the workspace members for the reviewer search, once. */
    fun loadReviewerSearch()

    /** Members matching [query] in name or nickname that are neither chosen already nor the author, at most [limit]. */
    fun reviewerCandidates(query: String, limit: Int = 50): List<User>

    /** True where reviewers are found by asking the server for a name ([findReviewers]) instead of reading all members. */
    val searchesReviewers: Boolean get() = false

    /** Asks the server for people matching [query] who are neither chosen already nor the author. */
    suspend fun findReviewers(query: String): ReviewerSearch = ReviewerSearch.Available(emptyList())

    /** Offers to push the source branch, through the IDE's push dialog. */
    fun push()

    /** Reads branches, local branches and the preview again. */
    fun refresh()

    /**
     * Creates the pull request with one request, as a draft when [asDraft], when [problems] is empty and no request is
     * running; a second call while one runs does nothing. On failure the form is kept and [createState] says why.
     */
    fun create(asDraft: Boolean = false)

    /** Opens the existing pull request of the source branch. */
    fun openExisting()

    /** Looks up the open pull requests of the source branch again, after a failed lookup. */
    fun retryExisting()
}
