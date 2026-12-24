package org.willcodes.bitbrains.ui.timeline.impl

import org.willcodes.bitbrains.core.model.ActivityEvent
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.timeline.TimelineEventKind
import org.willcodes.bitbrains.ui.timeline.TimelineItem

/**
 * Turns a pull request's activity (oldest first) into timeline events.
 *
 * - Approvals and change requests become one event each.
 * - Bitbucket records every change to the pull request as a snapshot of its state, title, description, reviewers,
 *   draft flag and head commits. Each snapshot is compared with the one before it: a state change becomes merged,
 *   declined, reopened or superseded; a new source commit becomes a push; a new title, description or set of
 *   reviewers, a change of that; a changed draft flag, marked draft or ready. A snapshot identical to the one before
 *   it is no event; one that differs only in something else becomes a plain update. The first snapshot records the
 *   opening, which the description already shows, so only a state other than open is reported for it.
 * - Comments are left out: the timeline shows them from the comments themselves, drafts and resolutions included.
 * - Any other kind is kept as an event of its own, named by Bitbucket's key, so nothing is dropped silently.
 */
internal object TimelineEvents {
    fun from(activity: List<ActivityEvent>): List<TimelineItem.Event> {
        val events = ArrayList<TimelineItem.Event>()
        val seen = HashMap<String, Int>()
        fun add(event: ActivityEvent, kind: TimelineEventKind, actor: User?, detail: String? = null) {
            val base = TimelineItem.Event(event.date, actor, kind, detail)
            val sequence = seen.merge(base.id, 1, Int::plus)?.minus(1) ?: 0
            events += base.copy(sequence = sequence)
        }

        var previous: ActivityEvent.Updated? = null
        for (event in activity) {
            when (event) {
                is ActivityEvent.Commented -> Unit
                is ActivityEvent.Approved -> add(event, TimelineEventKind.APPROVED, event.user)
                is ActivityEvent.ChangesRequested -> add(event, TimelineEventKind.CHANGES_REQUESTED, event.user)
                is ActivityEvent.Other -> add(event, TimelineEventKind.OTHER, null, event.kind)
                is ActivityEvent.EarlierLeftOut -> add(event, TimelineEventKind.EARLIER_LEFT_OUT, null)
                is ActivityEvent.Updated -> {
                    val before = previous
                    val changes = if (before == null) opening(event) else changes(before, event)
                    changes.forEach { (kind, detail) -> add(event, kind, event.author, detail) }
                    previous = event
                }
            }
        }
        return events
    }

    private fun opening(first: ActivityEvent.Updated): List<Pair<TimelineEventKind, String?>> =
        listOfNotNull(stateChange(PullRequestState.OPEN, first.state)?.let { it to null })

    private fun changes(before: ActivityEvent.Updated, after: ActivityEvent.Updated): List<Pair<TimelineEventKind, String?>> {
        val changes = ArrayList<Pair<TimelineEventKind, String?>>()
        val source = after.sourceCommit
        if (source != null && before.sourceCommit != null && !CommitHashes.sameCommit(source, before.sourceCommit)) {
            changes += TimelineEventKind.COMMITS_PUSHED to source
        }
        if (after.title != before.title && after.title.isNotEmpty()) changes += TimelineEventKind.TITLE_CHANGED to after.title
        if (after.draft != before.draft) changes += (if (after.draft) TimelineEventKind.MARKED_DRAFT else TimelineEventKind.MARKED_READY) to null
        if (after.description != null && before.description != null && after.description != before.description) {
            changes += TimelineEventKind.DESCRIPTION_CHANGED to null
        }
        if (after.reviewers != null && before.reviewers != null && after.reviewers != before.reviewers) {
            changes += TimelineEventKind.REVIEWERS_CHANGED to null
        }
        stateChange(before.state, after.state)?.let { changes += it to null }
        if (changes.isEmpty() && before.copy(date = after.date, author = after.author) != after) changes += TimelineEventKind.UPDATED to null
        return changes
    }

    private fun stateChange(before: PullRequestState, after: PullRequestState): TimelineEventKind? = when {
        after == before -> null
        after == PullRequestState.MERGED -> TimelineEventKind.MERGED
        after == PullRequestState.DECLINED -> TimelineEventKind.DECLINED
        after == PullRequestState.SUPERSEDED -> TimelineEventKind.SUPERSEDED
        after == PullRequestState.OPEN -> TimelineEventKind.REOPENED
        else -> TimelineEventKind.UPDATED
    }
}
