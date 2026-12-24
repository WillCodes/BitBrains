package org.willcodes.bitbrains.git.impl

import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.git.GitIntegrationBundle
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.tooltipText

/** The words the branch widget and its popup use for the pull requests of the current branch. */
internal object BranchWidgetText {
    /** The longest title shown, in characters, before it is cut with an ellipsis. */
    const val TITLE_LENGTH: Int = 40

    /** [title] (outside text) on one line, cut to [TITLE_LENGTH] characters with an ellipsis when longer. */
    fun shortTitle(title: String): String {
        val line = OutsideText.line(title).trim()
        if (line.length <= TITLE_LENGTH) return line
        val cut = line.take(TITLE_LENGTH - 1).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
        return cut.trimEnd() + ELLIPSIS
    }

    /** The state as one word: draft, open, merged, declined or superseded. */
    fun state(pullRequest: PullRequest): String = when {
        pullRequest.draft && pullRequest.state == PullRequestState.OPEN -> GitIntegrationBundle.message("pull.request.state.draft")
        else -> when (pullRequest.state) {
            PullRequestState.OPEN -> GitIntegrationBundle.message("pull.request.state.open")
            PullRequestState.MERGED -> GitIntegrationBundle.message("pull.request.state.merged")
            PullRequestState.DECLINED -> GitIntegrationBundle.message("pull.request.state.declined")
            PullRequestState.SUPERSEDED -> GitIntegrationBundle.message("pull.request.state.superseded")
        }
    }

    /**
     * The widget's tooltip for the branch's pull requests, newest first: null for none; number, short title and state
     * for one; the count and numbers for several. The IDE renders tooltips as HTML, so this is an HTML document that
     * shows the title's characters literally.
     */
    fun tooltip(pullRequests: List<PullRequest>): String? {
        val sorted = newestFirst(pullRequests)
        return when (sorted.size) {
            0 -> null
            1 -> sorted.single().let { pr ->
                tooltipText(pr.title) { (title) -> GitIntegrationBundle.message("branch.widget.one", number(pr), shortTitle(title), state(pr)) }
            }
            else -> tooltipText { GitIntegrationBundle.message("branch.widget.several", sorted.size, sorted.joinToString(", ") { "#" + number(it) }) }
        }
    }

    /** The widget's text: [branch] followed by the numbers of its pull requests, newest first. */
    fun widgetText(branch: String, pullRequests: List<PullRequest>): String =
        if (pullRequests.isEmpty()) branch
        else GitIntegrationBundle.message("branch.widget.text", branch, newestFirst(pullRequests).joinToString(", ") { "#" + number(it) })

    /**
     * The popup entry that opens [pullRequest] in the tool window, plain text: set with mnemonics off, and it never
     * starts with markup, so a list shows it as it is.
     */
    fun openActionText(pullRequest: PullRequest): String =
        GitIntegrationBundle.message("action.open.pull.request.text", number(pullRequest), shortTitle(pullRequest.title), state(pullRequest))

    /** [pullRequests] newest first by last update. */
    fun newestFirst(pullRequests: List<PullRequest>): List<PullRequest> = pullRequests.sortedByDescending { it.updatedOn }

    /** The number without grouping separators. */
    fun number(pullRequest: PullRequest): String = pullRequest.id.number.toString()

    private const val ELLIPSIS = "\u2026"
}
