package org.willcodes.bitbrains.ui.details

import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BuildState
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.ParticipantRole
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.User
import java.time.Instant

/**
 * One part of the details view as the view shows it: the latest value (kept while reloading and after a failure),
 * whether a load is running, and the error of the latest load when it failed.
 */
internal data class DetailsPart<out T>(val value: T?, val loading: Boolean, val error: PartError?) {
    companion object {
        /** A part with nothing loaded yet and a load running. */
        val LOADING: DetailsPart<Nothing> = DetailsPart(null, loading = true, error = null)

        /** The part for [state], its value mapped by [transform]. */
        fun <S, T> of(state: LoadingState<S>, transform: (S) -> T): DetailsPart<T> = when (state) {
            is LoadingState.Loading -> DetailsPart(state.lastValue?.let(transform), loading = true, error = null)
            is LoadingState.Loaded -> DetailsPart(transform(state.value), loading = false, error = null)
            is LoadingState.Failed -> DetailsPart(state.lastValue?.let(transform), loading = false, error = PartError.of(state.error))
        }
    }
}

/** Why a part failed, worded for display: [message] for the user, [details] for the error's details line. Plain text. */
internal data class PartError(@Nls val message: String, val details: String, val error: BitbucketError) {
    companion object {
        fun of(error: BitbucketError): PartError = PartError(ErrorText.message(error), ErrorText.details(error), error)
    }
}

/** Whether the pull request can be shown at all through the tab's account. */
internal enum class DetailsAvailability {
    /** Shown, or still loading. */
    AVAILABLE,

    /** Bitbucket says it does not exist (deleted, or its repository is gone or hidden). */
    NOT_FOUND,

    /** The account may not see it. */
    FORBIDDEN,
}

/** The state a pull request is shown in. A draft is an open pull request marked as draft. */
internal enum class DisplayState {
    OPEN,
    DRAFT,
    MERGED,
    DECLINED,
    SUPERSEDED;

    /** The state's name for display. */
    @get:Nls
    val text: String
        get() = when (this) {
            OPEN -> UiDetailsBundle.message("state.open")
            DRAFT -> UiDetailsBundle.message("state.draft")
            MERGED -> UiDetailsBundle.message("state.merged")
            DECLINED -> UiDetailsBundle.message("state.declined")
            SUPERSEDED -> UiDetailsBundle.message("state.superseded")
        }
}

/**
 * The head of the details view. Every text field except [state] comes from Bitbucket and is shown literally.
 * [sourceRepository] is the source repository's full name for a pull request from a fork, null otherwise.
 */
internal data class DetailsHeader(
    val number: Long,
    val title: String,
    val state: DisplayState,
    val sourceBranch: String,
    val targetBranch: String,
    val sourceRepository: String?,
    val author: User,
    val authorIsCurrentUser: Boolean,
    val createdOn: Instant,
    val updatedOn: Instant,
    val description: String,
)

/** A reviewer or another participant, with their verdict. [isCurrentUser] marks the signed-in user. */
internal data class ReviewerRow(val user: User, val role: ParticipantRole, val verdict: ReviewVerdict, val isCurrentUser: Boolean)

/**
 * One build status. [name], [description] are Bitbucket's (outside text, shown literally); [url] is set only when the
 * status's link is an http or https address; [current] is false for a build of an earlier push.
 */
internal data class BuildRow(val key: String, val name: String, val state: BuildState, val description: String?, val url: String?, val current: Boolean)

/** The build statuses: current builds first; [combined] is the state the current builds add up to, null without any. */
internal data class BuildsSummary(val rows: List<BuildRow>, val combined: BuildState?)

/** One commit of the pull request. [message], [author] are outside text, shown literally. */
internal data class CommitRow(val hash: String, val message: String, val author: String, val authorUser: User?, val date: Instant) {
    val shortHash: String get() = hash.take(SHORT_HASH_LENGTH)

    /** The first line of the message. */
    val summary: String get() = message.substringBefore('\n').trim()

    /** The rest of the message after its first line, trimmed. */
    val body: String get() = message.substringAfter('\n', "").trim()

    companion object {
        const val SHORT_HASH_LENGTH: Int = 8
    }
}

/** Which changes the changed-files tree shows. */
internal sealed interface CommitSelection {
    /** The whole pull request, as Bitbucket compares it: the source head against the merge base with the target. */
    data object All : CommitSelection

    /** One commit of the pull request, against its first parent. */
    data class One(val hash: String) : CommitSelection

    /**
     * What changed after commit [hash] up to the pull request's source head, compared straight from [hash] to the head
     * (not from a merge base). [hash] need not be one of the pull request's commits any more, such as the commit a
     * review was made at before a force push.
     */
    data class Since(val hash: String) : CommitSelection
}

/**
 * What a set of changed files compares, and so where the diff of one of them comes from. Each case names the
 * session read that gives the same comparison.
 */
internal sealed interface FilesComparison {
    /**
     * The whole pull request: its source head against the merge base with the target branch, as Bitbucket's
     * pull-request diff compares them (`PullRequestSession.diff(paths)`). The target branch's own commits are not part of
     * it, so no single "before" commit is named. [sourceHead] is the source branch's head when known.
     */
    data class WholePullRequest(val sourceHead: String?) : FilesComparison

    /** One commit against its first parent (`PullRequestSession.commitDiff(commit, paths)`); [parent] when known. */
    data class SingleCommit(val commit: String, val parent: String?) : FilesComparison

    /** Straight from commit [from] to commit [to], not from a merge base (`PullRequestSession.diffBetween(from, to, paths)`). */
    data class Between(val from: String, val to: String) : FilesComparison

    /**
     * The pull request's diff as it was when its source was at commit [source] and its destination at commit
     * [destination]: from their merge base to [source] (`PullRequestSession.diffAsOf(source, destination, paths)`), such as
     * the code a comment was written on. [side] is the side of the change the requested path names.
     */
    data class AsOf(val source: String, val destination: String, val side: DiffSide = DiffSide.NEW) : FilesComparison
}

/** How the changed-files tree lays out files. */
internal enum class TreeMode { FLAT, GROUPED_BY_DIRECTORY }

/**
 * The files the tree shows for [selection]: at most [ChangedFilesContent.MAX_FILES] of [total], in Bitbucket's
 * order. [comparison] says what they compare. With [cutShort] the server listed only [total] files at its own limit, and
 * there may be more.
 */
internal data class ChangedFilesContent(
    val selection: CommitSelection,
    val files: List<ChangedFile>,
    val total: Int,
    val comparison: FilesComparison,
    val cutShort: Boolean = false,
) {
    /** True when more files changed than the tree shows. */
    val truncated: Boolean get() = total > files.size

    companion object {
        /** The most files one tree shows, so a huge change set stays responsive. */
        const val MAX_FILES: Int = 3000
    }
}

/**
 * The user's last review (an approval, a change request or a comment): the source [commit] it was made at, [at] when,
 * and whether the pull request's source has moved on since ([hasChanges]), so "changes since my last review" is worth
 * offering.
 */
internal data class LastReviewOffer(val commit: String, val at: Instant, val hasChanges: Boolean) {
    val shortHash: String get() = commit.take(CommitRow.SHORT_HASH_LENGTH)
}

private val NO_LAST_REVIEW: StateFlow<LastReviewOffer?> = kotlinx.coroutines.flow.MutableStateFlow<LastReviewOffer?>(null)

private val NOT_GONE: StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false)

/** The parts of the details view that load, fail and are retried separately. */
internal enum class DetailsSection { HEADER, REVIEWERS, BUILDS, COMMITS, FILES }

/**
 * The details of one pull request, without Swing: every part as its own flow, each appearing when its data arrives
 * and failing on its own; the commit chosen for the changed-files tree, and the tree's layout.
 *
 * Nothing here blocks: loads run in the view model's scope, off the UI thread.
 */
internal interface PullRequestDetailsViewModel {
    val key: ReviewKey

    /** The pull request's page on Bitbucket, an https address. */
    val webUrl: String

    val availability: StateFlow<DetailsAvailability>

    val header: StateFlow<DetailsPart<DetailsHeader>>

    /** Reviewers first, then the other participants, in Bitbucket's order; the author only with a verdict. */
    val reviewers: StateFlow<DetailsPart<List<ReviewerRow>>>

    val builds: StateFlow<DetailsPart<BuildsSummary>>

    /** False where the pull request's server shows no builds: the view then has no builds section. */
    val showsBuilds: Boolean get() = true

    /** The commits, oldest first. */
    val commits: StateFlow<DetailsPart<List<CommitRow>>>

    val commitSelection: StateFlow<CommitSelection>

    /** The changed files of [commitSelection]. */
    val files: StateFlow<DetailsPart<ChangedFilesContent>>

    /** The tree's layout, remembered for the project. */
    val treeMode: StateFlow<TreeMode>

    /** True while a manual refresh runs. */
    val refreshing: StateFlow<Boolean>

    /** The user's last review of the pull request, when one is known, so its later changes can be shown alone. */
    val lastReview: StateFlow<LastReviewOffer?> get() = NO_LAST_REVIEW

    /** True when the commit of the user's last review turned out to be gone (after a force push), so no changes since it are offered. */
    val lastReviewGone: StateFlow<Boolean> get() = NOT_GONE

    /** Shows the changes made after the user's last review; does nothing while none is known. */
    fun selectSinceLastReview() {
        lastReview.value?.let { selectCommit(CommitSelection.Since(it.commit)) }
    }

    /**
     * Shows the changes of [selection]. [CommitSelection.One] with a commit not in [commits], or
     * [CommitSelection.Since] with a text that is not a commit hash, selects all commits.
     */
    fun selectCommit(selection: CommitSelection)

    /** Changes the tree's layout for every pull request of the project. */
    fun setTreeMode(mode: TreeMode)

    /**
     * Reads again, bypassing the response cache, the parts the details show and every part of the pull request
     * another view or the drafts have loaded.
     */
    fun refresh()

    /** Reads [section] again after a failure, bypassing the response cache. */
    fun retry(section: DetailsSection)

    /**
     * Asks the [PullRequestDiffOpener] for the diff of [file] in the current selection; [focus] is true when the user
     * activated the file, false when it was only selected (see [PullRequestDiffOpener.open]).
     */
    fun openDiff(file: ChangedFile, focus: Boolean)
}
