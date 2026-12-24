package org.willcodes.bitbrains.ui.list

import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.model.BuildState
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.tasks.TaskCounts
import org.willcodes.bitbrains.ui.text.tooltipText
import java.time.Instant

/** A reviewer as a row shows them: the user and their verdict. */
internal data class ReviewerState(val user: User, val verdict: ReviewVerdict)

/** The review state a row sums up from its reviewers' verdicts. */
internal enum class ReviewSummary { NO_REVIEWERS, WAITING, APPROVED, CHANGES_REQUESTED }

/**
 * One pull request as a list row shows it, without Swing. All text is plain text.
 *
 * - [buildState] is null when the list has no build information for the row; the row then shows none.
 * - [unread] is null while unread tracking does not report on the row; the row then shows no marker.
 */
internal data class PullRequestRow(
    val pullRequest: PullRequest,
    val title: String,
    val idText: String,
    val createdOn: Instant,
    val author: User,
    val targetBranch: String,
    val reviewers: List<ReviewerState>,
    val reviewSummary: ReviewSummary,
    val buildState: BuildState?,
    val commentCount: Int,
    val draft: Boolean,
    val state: PullRequestState,
    val unread: Boolean? = null,
    val openTasks: Int = 0,
) {
    /** Reviewers who approved. */
    val approvedBy: List<User> get() = reviewers.filter { it.verdict == ReviewVerdict.APPROVED }.map { it.user }

    /** Reviewers who requested changes. */
    val changesRequestedBy: List<User> get() = reviewers.filter { it.verdict == ReviewVerdict.CHANGES_REQUESTED }.map { it.user }

    /** The state label next to the title: draft, merged, declined or superseded; null for an open, ready pull request. */
    @Nls
    fun stateLabel(): String? = when (state) {
        PullRequestState.MERGED -> UiListBundle.message("row.state.merged")
        PullRequestState.DECLINED -> UiListBundle.message("row.state.declined")
        PullRequestState.SUPERSEDED -> UiListBundle.message("row.state.superseded")
        PullRequestState.OPEN -> if (draft) UiListBundle.message("row.state.draft") else null
    }

    /** The open-task count of an open pull request ("2 open tasks"); null when it has none or is closed. */
    @Nls
    fun openTasksText(): String? = if (state == PullRequestState.OPEN) TaskCounts.text(openTasks) else null

    /** What the row shows beside the title: the state label and the open-task count, either or both; null for neither. */
    @Nls
    fun stateText(): String? {
        val label = stateLabel()
        val tasks = openTasksText()
        return when {
            label != null && tasks != null -> UiListBundle.message("row.state.and.tasks", label, tasks)
            else -> label ?: tasks
        }
    }

    /**
     * The tooltip of the review state: who approved or requested changes, out of how many reviewers. Reviewer names
     * are shown literally: the tooltip is an HTML document, as the IDE renders tooltips as HTML.
     */
    @Nls
    fun reviewTooltip(): String = when (reviewSummary) {
        ReviewSummary.NO_REVIEWERS -> tooltipText { UiListBundle.message("row.review.none") }
        ReviewSummary.WAITING -> tooltipText { UiListBundle.message("row.review.waiting", reviewers.size) }
        ReviewSummary.APPROVED -> tooltipText(*names(approvedBy)) { shown ->
            UiListBundle.message("row.review.approved", approvedBy.size, reviewers.size, shown.joinToString(", "))
        }
        ReviewSummary.CHANGES_REQUESTED -> tooltipText(*names(changesRequestedBy)) { shown ->
            UiListBundle.message("row.review.changes", shown.joinToString(", "))
        }
    }

    /** The tooltip of the build state, or null when the row shows none. */
    @Nls
    fun buildTooltip(): String? = when (buildState) {
        null -> null
        BuildState.SUCCESSFUL -> UiListBundle.message("row.build.successful")
        BuildState.FAILED -> UiListBundle.message("row.build.failed")
        BuildState.INPROGRESS -> UiListBundle.message("row.build.running")
        BuildState.STOPPED -> UiListBundle.message("row.build.stopped")
        BuildState.UNKNOWN -> UiListBundle.message("row.build.unknown")
    }

    /** The tooltip of the comment counter. */
    @Nls
    fun commentsTooltip(): String = UiListBundle.message("row.comments", commentCount)

    private fun names(users: List<User>): Array<String> = users.map { it.displayName }.toTypedArray()

    companion object {
        /**
         * The row for [pr]. Reviewers are listed in Bitbucket's order with their verdicts from the participants;
         * changes requested by anyone outweighs approvals; [buildState] is whatever build information the list has.
         */
        fun of(pr: PullRequest, buildState: BuildState? = null, unread: Boolean? = null): PullRequestRow {
            val reviewers = pr.reviewers.map { ReviewerState(it, pr.verdictOf(it)) }
            val summary = when {
                reviewers.isEmpty() -> ReviewSummary.NO_REVIEWERS
                reviewers.any { it.verdict == ReviewVerdict.CHANGES_REQUESTED } -> ReviewSummary.CHANGES_REQUESTED
                reviewers.any { it.verdict == ReviewVerdict.APPROVED } -> ReviewSummary.APPROVED
                else -> ReviewSummary.WAITING
            }
            return PullRequestRow(
                pullRequest = pr,
                title = pr.title,
                idText = "#${pr.id.number}",
                createdOn = pr.createdOn,
                author = pr.author,
                targetBranch = pr.destination.branch,
                reviewers = reviewers,
                reviewSummary = summary,
                buildState = buildState,
                commentCount = pr.commentCount,
                draft = pr.draft,
                state = pr.state,
                unread = unread,
                openTasks = TaskCounts.openTaskCount(pr),
            )
        }
    }
}
