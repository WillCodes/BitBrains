package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.icons.AllIcons
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.icons.ReviewIcons
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.inlineLabelText
import org.willcodes.bitbrains.ui.timeline.TimelineEventKind
import org.willcodes.bitbrains.ui.timeline.TimelineHeader
import org.willcodes.bitbrains.ui.timeline.TimelineItem
import org.willcodes.bitbrains.ui.timeline.UiTimelineBundle
import javax.swing.Icon

/**
 * The texts the timeline shows. Text from Bitbucket (names, titles, paths, activity kinds) is reduced to one line
 * without direction controls; labels showing these texts never render HTML.
 */
internal object TimelinePresentation {
    /** The longest commit hash shown in a push event. */
    private const val SHORT_HASH = 8

    /** [user]'s name as shown, or a stand-in when unknown. */
    fun userName(user: User?): String =
        user?.displayName?.let(OutsideText::line)?.takeIf { it.isNotBlank() } ?: UiTimelineBundle.message("user.unknown")

    @Nls
    fun eventText(event: TimelineItem.Event): String {
        val who = userName(event.actor)
        val detail = event.detail?.let(OutsideText::line).orEmpty()
        return when (event.kind) {
            TimelineEventKind.APPROVED -> UiTimelineBundle.message("event.approved", who)
            TimelineEventKind.CHANGES_REQUESTED -> UiTimelineBundle.message("event.changes.requested", who)
            TimelineEventKind.COMMITS_PUSHED -> UiTimelineBundle.message("event.commits.pushed", who, detail.take(SHORT_HASH))
            TimelineEventKind.TITLE_CHANGED -> UiTimelineBundle.message("event.title.changed", who, detail)
            TimelineEventKind.MARKED_DRAFT -> UiTimelineBundle.message("event.marked.draft", who)
            TimelineEventKind.MARKED_READY -> UiTimelineBundle.message("event.marked.ready", who)
            TimelineEventKind.MERGED -> UiTimelineBundle.message("event.merged", who)
            TimelineEventKind.DECLINED -> UiTimelineBundle.message("event.declined", who)
            TimelineEventKind.REOPENED -> UiTimelineBundle.message("event.reopened", who)
            TimelineEventKind.SUPERSEDED -> UiTimelineBundle.message("event.superseded", who)
            TimelineEventKind.DESCRIPTION_CHANGED -> UiTimelineBundle.message("event.description.changed", who)
            TimelineEventKind.REVIEWERS_CHANGED -> UiTimelineBundle.message("event.reviewers.changed", who)
            TimelineEventKind.UPDATED -> UiTimelineBundle.message("event.updated", who)
            TimelineEventKind.EARLIER_LEFT_OUT -> UiTimelineBundle.message("event.earlier.left.out")
            TimelineEventKind.OTHER ->
                if (event.actor == null) UiTimelineBundle.message("event.other", detail.ifBlank { UiTimelineBundle.message("event.other.unnamed") })
                else UiTimelineBundle.message("event.other.by", who, detail.ifBlank { UiTimelineBundle.message("event.other.unnamed") })
        }
    }

    /** The icon shown before an event of [kind], so kinds read apart at a glance. */
    fun eventIcon(kind: TimelineEventKind): Icon = when (kind) {
        TimelineEventKind.APPROVED -> ReviewIcons.APPROVED
        TimelineEventKind.CHANGES_REQUESTED -> ReviewIcons.CHANGES_REQUESTED
        TimelineEventKind.COMMITS_PUSHED -> AllIcons.Vcs.Push
        TimelineEventKind.TITLE_CHANGED, TimelineEventKind.DESCRIPTION_CHANGED -> AllIcons.Actions.Edit
        TimelineEventKind.MARKED_DRAFT -> AllIcons.Actions.Pause
        TimelineEventKind.MARKED_READY -> AllIcons.Actions.Resume
        TimelineEventKind.MERGED -> AllIcons.Vcs.Merge
        TimelineEventKind.DECLINED -> AllIcons.Actions.Cancel
        TimelineEventKind.REOPENED -> AllIcons.Actions.Rerun
        TimelineEventKind.SUPERSEDED -> AllIcons.Actions.Forward
        TimelineEventKind.REVIEWERS_CHANGED -> AllIcons.General.User
        TimelineEventKind.UPDATED -> AllIcons.Actions.Refresh
        TimelineEventKind.OTHER, TimelineEventKind.EARLIER_LEFT_OUT -> AllIcons.General.Information
    }

    /** The name of an event's [kind], for screen readers reading its icon. */
    @Nls
    fun eventKindName(kind: TimelineEventKind): String = UiTimelineBundle.message("rail.event." + kind.name.lowercase())

    /** "opened this pull request" line of the description. */
    @Nls
    fun descriptionHeader(author: User): String = UiTimelineBundle.message("description.opened", userName(author))

    /** Where a code thread sits: its file and line or lines, and the side when it is on the old version. */
    @Nls
    fun location(anchor: CommentAnchor): String {
        val path = OutsideText.line(anchor.path)
        val lines = if (anchor.lines.isSingleLine) UiTimelineBundle.message("code.thread.line", path, anchor.lines.end.toString())
        else UiTimelineBundle.message("code.thread.lines", path, anchor.lines.start.toString(), anchor.lines.end.toString())
        return if (anchor.side == DiffSide.OLD) UiTimelineBundle.message("code.thread.old.side", lines) else lines
    }

    /** The path of the file a file-level thread is about, as one line of text. */
    fun fileLocation(path: String): String = UiTimelineBundle.message("file.thread.location", OutsideText.line(path))

    /**
     * [path] made safe for the framework's file header, which shows the file name and its folder in labels that
     * render text starting with `<html>` as markup: each segment is reduced to one line, and one that would be read as
     * markup gets an invisible character in front.
     */
    fun headerPath(path: String): String = OutsideText.line(path).split('/').joinToString("/") { inlineLabelText(it) }

    @Nls
    fun stateText(header: TimelineHeader): String = when {
        header.state == PullRequestState.OPEN && header.draft -> UiTimelineBundle.message("state.draft")
        header.state == PullRequestState.OPEN -> UiTimelineBundle.message("state.open")
        header.state == PullRequestState.MERGED -> UiTimelineBundle.message("state.merged")
        header.state == PullRequestState.DECLINED -> UiTimelineBundle.message("state.declined")
        else -> UiTimelineBundle.message("state.superseded")
    }

    /** The header's title line: number and title, the title shown literally. */
    fun title(header: TimelineHeader): String = UiTimelineBundle.message("header.title", header.number.toString(), OutsideText.line(header.title))
}
