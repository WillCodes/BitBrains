package org.willcodes.bitbrains.ui.jira

import org.willcodes.bitbrains.core.jira.IssueKey
import org.willcodes.bitbrains.core.jira.IssueLookup
import org.willcodes.bitbrains.core.jira.JiraError
import org.willcodes.bitbrains.ui.text.OutsideText

/**
 * The lines an issue's hover card shows, as plain text: the key and summary, the status and the assignee. Jira's
 * text is other people's: it is kept to one line each, without direction controls, and is never read as markup by
 * the views that show it.
 */
internal object IssueCardText {
    /** The longest summary shown; a longer one ends with an ellipsis. */
    const val MAX_SUMMARY: Int = 200

    /** The card while the issue is being read. */
    fun loading(key: IssueKey): List<String> = listOf(key.value, UiJiraBundle.message("card.loading"))

    /** The card for what [lookup] found about [key]. A failure shows the key and why there is nothing more. */
    fun of(key: IssueKey, lookup: IssueLookup): List<String> = when (lookup) {
        is IssueLookup.Found -> {
            val issue = lookup.issue
            val summary = shorten(OutsideText.line(issue.summary).trim())
            listOfNotNull(
                if (summary.isEmpty()) issue.key.value else UiJiraBundle.message("card.title", issue.key.value, summary),
                issue.status?.let { UiJiraBundle.message("card.status", shorten(OutsideText.line(it).trim())) },
                issue.assignee?.let { UiJiraBundle.message("card.assignee", shorten(OutsideText.line(it).trim())) }
                    ?: UiJiraBundle.message("card.unassigned"),
            )
        }
        is IssueLookup.Unavailable -> listOf(key.value, unavailable(lookup.error))
    }

    /** Why an issue's details are not shown; quiet, since the link still opens the issue. */
    fun unavailable(error: JiraError?): String = UiJiraBundle.message(
        when (error) {
            null -> "card.unavailable.not.set.up"
            JiraError.NotFound, JiraError.Forbidden -> "card.unavailable.not.found"
            JiraError.Unauthorized -> "card.unavailable.unauthorized"
            is JiraError.RateLimited -> "card.unavailable.rate.limited"
            JiraError.Network -> "card.unavailable.network"
            else -> "card.unavailable.other"
        },
    )

    private fun shorten(text: String): String {
        if (text.length <= MAX_SUMMARY) return text
        val cut = text.take(MAX_SUMMARY - 1).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
        return cut.trimEnd() + "\u2026"
    }
}
