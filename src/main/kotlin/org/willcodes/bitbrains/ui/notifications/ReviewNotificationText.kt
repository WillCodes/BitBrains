package org.willcodes.bitbrains.ui.notifications

import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.model.BuildState
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.settings.NotificationEvent
import org.willcodes.bitbrains.core.sync.ReviewBatch
import org.willcodes.bitbrains.core.sync.ReviewEvent
import org.willcodes.bitbrains.ui.text.OutsideText

/** One action of a notification: its text and the place it opens. */
internal data class OpenAction(@Nls val text: String, val link: BitBrainsLink)

/**
 * A notification's title and content, as HTML fragments in which every piece of outside text (titles, names, build
 * names) is escaped, and its actions, in the order shown.
 */
internal data class ReviewNotificationContent(@Nls val title: String, @Nls val content: String, val actions: List<OpenAction>)

/**
 * Words what one poll found as one notification, so a burst of activity is one notification:
 * - one event: who did what on which pull request, its title, and Open going to the comment or task itself, or to the
 *   pull request;
 * - several events on one pull request: its title and a summary ("2 new comments, approved"), Open going to it;
 * - several pull requests: one line each (at most [MAX_LINES], then how many more), and Open for each of the first
 *   [MAX_ACTIONS].
 * Pull requests come in the order their first event was found.
 */
internal object ReviewNotificationText {
    /**
     * [batch] without what a server with [capabilities] does not show, its builds; null when nothing is left to tell.
     */
    fun shownFrom(batch: ReviewBatch, capabilities: ServerCapabilities): ReviewBatch? {
        if (capabilities.buildStatuses) return batch
        val shown = batch.events.filter { it.kind != NotificationEvent.BUILD_RESULT }
        return if (shown.isEmpty()) null else batch.copy(events = shown)
    }

    const val MAX_LINES: Int = 4
    const val MAX_ACTIONS: Int = 3

    fun of(batch: ReviewBatch): ReviewNotificationContent {
        val byPr = batch.events.groupBy { it.pr }
        if (batch.events.size == 1) {
            val event = batch.events.single()
            return ReviewNotificationContent(eventTitle(event), outside(event.title), listOf(OpenAction(UiNotificationsBundle.message("action.open"), linkTo(event))))
        }
        if (byPr.size == 1) {
            val (pr, events) = byPr.entries.single()
            val content = outside(events.first().title) + "<br>" + summary(events)
            return ReviewNotificationContent(
                UiNotificationsBundle.message("title.one.pull.request", pr.number.toString()),
                content,
                listOf(OpenAction(UiNotificationsBundle.message("action.open"), BitBrainsLink.PullRequest(pr))),
            )
        }
        val lines = byPr.entries.take(MAX_LINES).map { (pr, events) ->
            UiNotificationsBundle.message("line.pull.request", pr.number.toString(), outside(events.first().title), summary(events))
        }
        val more = (byPr.size - MAX_LINES).takeIf { it > 0 }?.let { listOf(UiNotificationsBundle.message("line.more", it)) }.orEmpty()
        val actions = byPr.keys.take(MAX_ACTIONS).map { pr: PrId -> OpenAction(UiNotificationsBundle.message("action.open.number", pr.number.toString()), BitBrainsLink.PullRequest(pr)) }
        return ReviewNotificationContent(UiNotificationsBundle.message("title.many.pull.requests", byPr.size), (lines + more).joinToString("<br>"), actions)
    }

    /** Who did what on which pull request, for a single event. */
    @Nls
    fun eventTitle(event: ReviewEvent): String {
        val who = event.actor?.displayName?.takeIf { it.isNotBlank() }?.let(::outside) ?: UiNotificationsBundle.message("event.someone")
        val number = event.pr.number.toString()
        return when (event.kind) {
            NotificationEvent.REVIEW_REQUESTED -> UiNotificationsBundle.message("event.review.requested", who, number)
            NotificationEvent.NEW_COMMENT -> UiNotificationsBundle.message("event.comment", who, number)
            NotificationEvent.NEW_TASK -> UiNotificationsBundle.message("event.task", who, number)
            NotificationEvent.APPROVAL -> UiNotificationsBundle.message("event.approval", who, number)
            NotificationEvent.CHANGES_REQUESTED -> UiNotificationsBundle.message("event.changes.requested", who, number)
            NotificationEvent.THREAD_REPLY -> UiNotificationsBundle.message("event.thread.reply", who, number)
            NotificationEvent.BUILD_RESULT -> {
                val build = event.build
                val name = outside(build?.name.orEmpty())
                when (build?.state) {
                    BuildState.FAILED -> UiNotificationsBundle.message("event.build.failed", name, number)
                    BuildState.STOPPED -> UiNotificationsBundle.message("event.build.stopped", name, number)
                    else -> UiNotificationsBundle.message("event.build.passed", name, number)
                }
            }
        }
    }

    /** What happened on one pull request, kind by kind in the settings' order. */
    @Nls
    fun summary(events: List<ReviewEvent>): String {
        val counts = events.groupingBy { it.kind }.eachCount()
        return NotificationEvent.entries.mapNotNull { kind ->
            val count = counts[kind] ?: return@mapNotNull null
            when (kind) {
                NotificationEvent.REVIEW_REQUESTED -> UiNotificationsBundle.message("summary.review.requested")
                NotificationEvent.NEW_COMMENT -> UiNotificationsBundle.message("summary.comments", count)
                NotificationEvent.NEW_TASK -> UiNotificationsBundle.message("summary.tasks", count)
                NotificationEvent.APPROVAL -> UiNotificationsBundle.message("summary.approvals", count)
                NotificationEvent.CHANGES_REQUESTED -> UiNotificationsBundle.message("summary.changes.requested")
                NotificationEvent.THREAD_REPLY -> UiNotificationsBundle.message("summary.replies", count)
                NotificationEvent.BUILD_RESULT -> {
                    val states = events.mapNotNull { it.build?.state }.toSet()
                    when {
                        BuildState.FAILED in states -> UiNotificationsBundle.message("summary.build.failed")
                        BuildState.STOPPED in states -> UiNotificationsBundle.message("summary.build.stopped")
                        else -> UiNotificationsBundle.message("summary.build.passed")
                    }
                }
            }
        }.joinToString(", ")
    }

    /** Where a single event's Open goes: its comment or task, or the pull request. */
    fun linkTo(event: ReviewEvent): BitBrainsLink = when (event.item) {
        is EntityId.Comment, is EntityId.Task -> BitBrainsLink.Item(event.item)
        else -> BitBrainsLink.PullRequest(event.pr)
    }

    private fun outside(text: String): String = OutsideText.htmlFragment(OutsideText.line(text))
}
