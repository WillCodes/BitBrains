package org.willcodes.bitbrains.ui.timeline

import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import java.time.Instant

/** Why a part of the timeline failed, worded for display: [message] for the user, [details] for the details line. Plain text. */
internal data class TimelineError(@Nls val message: String, val details: String, val error: BitbucketError) {
    companion object {
        fun of(error: BitbucketError): TimelineError = TimelineError(ErrorText.message(error), ErrorText.details(error), error)
    }
}

/** The loading state of one part of the timeline: whether a load runs, and the latest load's error when it failed. */
internal data class TimelinePartStatus(val loading: Boolean, val error: TimelineError?, val loaded: Boolean) {
    companion object {
        val LOADING: TimelinePartStatus = TimelinePartStatus(loading = true, error = null, loaded = false)
    }
}

/** The parts of the timeline that load, fail and are retried separately. */
internal enum class TimelineSection { DETAILS, COMMENTS, ACTIVITY }

/** Whether the pull request can be shown at all through the tab's account. */
internal enum class TimelineAvailability {
    AVAILABLE,
    NOT_FOUND,
    FORBIDDEN,

    /** Bitbucket refused the account (signed out, or its token expired or was revoked): it must be signed in again. */
    SIGNED_OUT,
}

/** The head of the timeline. [title] comes from Bitbucket and is shown literally. */
internal data class TimelineHeader(val number: Long, val title: String, val state: PullRequestState, val draft: Boolean)

/** What one kind of activity event says happened. */
internal enum class TimelineEventKind {
    APPROVED,
    CHANGES_REQUESTED,
    COMMITS_PUSHED,
    TITLE_CHANGED,
    MARKED_DRAFT,
    MARKED_READY,
    MERGED,
    DECLINED,
    REOPENED,
    SUPERSEDED,
    DESCRIPTION_CHANGED,
    REVIEWERS_CHANGED,

    /** A change the activity data does not say more about. */
    UPDATED,

    /** An activity kind the plugin does not interpret; [TimelineItem.Event.detail] holds Bitbucket's name for it. */
    OTHER,

    /** Not something that happened: activity older than this is not shown, because there is more than is read. */
    EARLIER_LEFT_OUT,
}

/** One line of a diff snippet: its kind, its numbers in the old and new file (null where it has none), and its text. */
internal data class SnippetLine(val kind: Kind, val oldLine: Int?, val newLine: Int?, val text: String) {
    enum class Kind { CONTEXT, ADDED, REMOVED }
}

/**
 * The lines a code thread was written on with a few lines of context before them, in diff order. The lines from
 * [anchorFrom] to [anchorTo] (indexes into [lines], inclusive) are the thread's own. [oldStart] and [newStart] are the
 * old and new file's numbers of the first line on that side (the number the next line would take where the first line
 * has none on that side).
 */
internal data class DiffSnippet(val lines: List<SnippetLine>, val anchorFrom: Int, val anchorTo: Int, val oldStart: Int, val newStart: Int) {
    init {
        require(lines.isNotEmpty()) { "A snippet has lines" }
        require(anchorFrom in lines.indices && anchorTo in anchorFrom..lines.lastIndex) { "The anchor lies within the snippet" }
    }
}

/** A code thread's snippet as it loads. */
internal sealed interface SnippetState {
    data object Loading : SnippetState

    data class Loaded(val snippet: DiffSnippet) : SnippetState

    /**
     * The code is not there to show: the diff does not hold the thread's lines, Bitbucket did not find it, or it did not
     * say which commits an outdated thread was written on. Path and line are shown instead.
     */
    data object NotFound : SnippetState

    /** The file's diff is too large to read for a snippet. Path and line are shown instead. */
    data object TooLarge : SnippetState

    /** Reading the diff failed with [error]; it can be tried again ([PullRequestTimelineViewModel.retrySnippet]). */
    data class Failed(val error: TimelineError) : SnippetState
}

/** One entry of the timeline. [id] identifies the entry across updates; [date] places it in time. */
internal sealed interface TimelineItem {
    val id: String
    val date: Instant

    /** The pull request's description, written by [author] when the pull request was opened; [text] is markdown. */
    data class Description(
        val entity: EntityId.PullRequest,
        val author: User,
        override val date: Instant,
        val text: String,
        val mentions: MentionDirectory,
    ) : TimelineItem {
        override val id: String get() = "description"
    }

    /** A thread of general comments; [filePath] is the file it is about when it is on a file but on no line. */
    data class GeneralThread(val thread: CommentThreadViewModel, override val date: Instant, val filePath: String? = null) : TimelineItem {
        override val id: String get() = "thread:" + thread.id.asString()
    }

    /**
     * A thread on code: [anchor] is where it was written, [outdated] marks code that changed since, and [snippet] is the
     * code it was written on, loaded when the thread is first shown.
     */
    data class CodeThread(
        val thread: CommentThreadViewModel,
        override val date: Instant,
        val anchor: CommentAnchor,
        val outdated: Boolean,
        val snippet: StateFlow<SnippetState>,
    ) : TimelineItem {
        override val id: String get() = "thread:" + thread.id.asString()
    }

    /**
     * An activity event: [actor] did [kind]. [detail] is the new title for [TimelineEventKind.TITLE_CHANGED], the
     * pushed commit for [TimelineEventKind.COMMITS_PUSHED] and Bitbucket's name of the kind for
     * [TimelineEventKind.OTHER]; it comes from Bitbucket and is shown literally. [sequence] tells apart events that
     * are otherwise the same.
     */
    data class Event(
        override val date: Instant,
        val actor: User?,
        val kind: TimelineEventKind,
        val detail: String? = null,
        val sequence: Int = 0,
    ) : TimelineItem {
        override val id: String get() = "event:${date.toEpochMilli()}:${actor?.uuid.orEmpty()}:$kind:${detail.orEmpty()}:$sequence"
    }
}

/** The entry [itemId] the view scrolls to, once per [serial]: the thread of a comment the user asked to see. */
internal data class TimelineReveal(val itemId: String, val serial: Long)

/**
 * What the timeline shows: the head, the entries shown so far, newest first (the description, the oldest, last), how
 * many further (older) entries wait to be shown, each part's loading state, how many outdated threads are left out because
 * outdated threads are hidden ([hiddenOutdated]), and the entry last asked to be scrolled to ([reveal]).
 */
internal data class TimelineContent(
    val availability: TimelineAvailability,
    val header: TimelineHeader?,
    val items: List<TimelineItem>,
    val hidden: Int,
    val details: TimelinePartStatus,
    val comments: TimelinePartStatus,
    val activity: TimelinePartStatus,
    val hiddenOutdated: Int = 0,
    val reveal: TimelineReveal? = null,
    /** Every entry listed, newest first: those shown ([items]) and the older ones waiting behind "show more". */
    val all: List<TimelineItem> = items,
) {
    companion object {
        val INITIAL: TimelineContent = TimelineContent(
            TimelineAvailability.AVAILABLE, null, emptyList(), 0,
            TimelinePartStatus.LOADING, TimelinePartStatus.LOADING, TimelinePartStatus.LOADING,
        )
    }
}

/**
 * One pull request's timeline, without Swing: the description, comment threads and activity events, newest first,
 * each part appearing when its data arrives and failing on its own. Long timelines are shown in batches of
 * [batchSize] entries. Nothing here blocks: work runs in the view model's scope, off the UI thread.
 */
internal interface PullRequestTimelineViewModel {
    val key: ReviewKey
    val batchSize: Int
    val content: StateFlow<TimelineContent>

    /** Shows the next batch of entries. */
    fun showMore()

    /** Shows every entry listed, older batches included. */
    fun showAll()

    /** Reads [section] again after a failure, bypassing the response cache. */
    fun retry(section: TimelineSection)

    /** Reads the details, comments and activity again, bypassing the response cache, and the snippets that failed. */
    fun refresh()

    /** Reads again the snippets whose read failed. */
    fun retryFailedSnippets()

    /** Reads [item]'s snippet again after it failed. */
    fun retrySnippet(item: TimelineItem.CodeThread)

    /** Asks the diff to show [item]'s file, at its line when [opensAtLine]. */
    fun openDiff(item: TimelineItem.CodeThread)

    /** True when [openDiff] shows [item]'s line; false when it can show only the file. */
    fun opensAtLine(item: TimelineItem.CodeThread): Boolean

    /** Asks the diff to show the file [item] is about, from its start; nothing when it is about no file. */
    fun openFile(item: TimelineItem.GeneralThread)

    /** Whether outdated code threads are listed; when false they are left out of [content]. Remembered. */
    val showOutdated: StateFlow<Boolean>

    fun setShowOutdated(show: Boolean)

    /** The ids of foldable entries ([isFoldable]) the user unfolded; every other foldable entry shows folded to one line. */
    val unfolded: StateFlow<Set<String>>

    /** True for a resolved thread and an outdated code thread: they show folded to one line until unfolded. */
    fun isFoldable(item: TimelineItem): Boolean

    /** Unfolds [item] (shows it whole) or folds it back to one line. */
    fun setUnfolded(item: TimelineItem, unfolded: Boolean)

    /**
     * Shows the thread holding [comment] (a comment or comment draft, the thread's first or a reply): it is listed
     * (further batches shown as needed), unfolded, and named in [TimelineContent.reveal] for the view to scroll to,
     * once the comments are read. Nothing is shown for a comment the timeline does not list, such as one on code
     * that changed while outdated threads are hidden.
     */
    fun reveal(comment: EntityId)
}
