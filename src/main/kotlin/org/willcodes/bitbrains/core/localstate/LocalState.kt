package org.willcodes.bitbrains.core.localstate

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.ActivityEvent
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User
import java.time.Instant

/** Remembered state as views receive it: still being read from disk, or read. */
internal sealed interface LocalLoad<out T> {
    /** The state is being read; views show no markers yet. */
    data object Loading : LocalLoad<Nothing>

    /**
     * The state as read and changed since. [stored] is false when it could not be read or written on disk, so it is
     * kept in memory only for this IDE session; views work as usual.
     */
    data class Ready<out T>(val value: T, val stored: Boolean = true) : LocalLoad<T>
}

/** The value of a [LocalLoad.Ready], or null while loading. */
internal val <T> LocalLoad<T>.valueOrNull: T? get() = (this as? LocalLoad.Ready)?.value

/**
 * What a pull request looked like when the user last had it open: its last update time, source head and comment
 * count, as Bitbucket reported them.
 */
internal data class SeenMark(val updatedOn: Instant, val sourceCommit: String?, val commentCount: Int) {
    companion object {
        /** The mark for [pr] as it is now. */
        fun of(pr: PullRequest): SeenMark = SeenMark(pr.updatedOn, pr.source.commitHash, pr.commentCount)
    }
}

/**
 * The seen marks of one account. [trackedSince] is when unread tracking began for the account (or the time older
 * marks were dropped to keep the store bounded): a pull request without a mark counts as read when it has not changed
 * since then, so the first use of the plugin does not mark every pull request unread.
 */
internal data class SeenMarks(val trackedSince: Instant, val marks: Map<PrId, SeenMark>) {
    /**
     * True when [pr] changed since the user last had it open: updated later, a different source head, or more
     * comments than then. Without a mark, true when it was updated after [trackedSince].
     */
    fun isUnread(pr: PullRequest): Boolean {
        val mark = marks[pr.id] ?: return pr.updatedOn.isAfter(trackedSince)
        if (pr.updatedOn.isAfter(mark.updatedOn)) return true
        val head = pr.source.commitHash
        if (head != null && mark.sourceCommit != null && !CommitHashes.sameCommit(head, mark.sourceCommit)) return true
        return pr.commentCount > mark.commentCount
    }

    /**
     * True when recording [pr] would not move its mark forward: the mark is of a later update, or of the same update
     * with the same source head and at least as many comments. Marks only move forward, so an older copy of a pull
     * request (a list not refreshed since) never takes the place of what the user saw later.
     */
    fun isCurrent(pr: PullRequest): Boolean {
        val mark = marks[pr.id] ?: return false
        if (mark.updatedOn.isAfter(pr.updatedOn)) return true
        if (mark.updatedOn != pr.updatedOn) return false
        val head = pr.source.commitHash
        val sameHead = head == null || mark.sourceCommit == null || CommitHashes.sameCommit(head, mark.sourceCommit)
        return sameHead && mark.commentCount >= pr.commentCount
    }
}

/** The commit the user last reviewed a pull request at (approved, requested changes or commented), and when. */
internal data class ReviewMark(val commit: String, val at: Instant) {
    init {
        require(CommitHashes.isValid(commit)) { "Invalid commit hash" }
    }
}

/**
 * What is remembered about one pull request through one account: the files marked viewed, each with the source
 * commit it was viewed at (by path, the new path of a renamed file), and the last review.
 */
internal data class PullRequestLocalState(val viewed: Map<String, String> = emptyMap(), val lastReview: ReviewMark? = null) {
    /** True when [path] was marked viewed at a commit that is [head]. */
    fun isViewedAt(path: String, head: String?): Boolean = CommitHashes.sameCommit(viewed[path], head)

    companion object {
        val EMPTY: PullRequestLocalState = PullRequestLocalState()
    }
}

/**
 * Locally remembered state that Bitbucket does not hold: seen marks for unread markers, files marked viewed, and the
 * last review. An application service. Kept in files under the IDE's system folder, per account and repository,
 * bounded in size, never sent anywhere and holding nothing secret; an account's state is deleted when the account
 * signs out. Shared by every project and window of the IDE; another IDE process using the same folder sees each
 * change at its next read, and changes from both are kept.
 *
 * Flows start as [LocalLoad.Loading] and are read off the calling thread; mutations suspend and do their disk work off
 * the calling thread. A file that cannot be read, or one written by a newer plugin, is moved aside and started afresh.
 */
internal interface LocalStateStore {
    /** The seen marks of [account], read on first use and kept current. */
    fun seenMarks(account: AccountId): StateFlow<LocalLoad<SeenMarks>>

    /** Records that the user has [pr] open now, through [account]; does nothing when its mark is already current. */
    suspend fun markSeen(account: AccountId, pr: PullRequest)

    /**
     * Reads [account]'s seen marks again when another IDE process changed them since they were read; called when the
     * pull request list refreshes. Returns at once.
     */
    fun reloadSeen(account: AccountId)

    /** The pull requests open in a view now, in any project; they count as read. */
    val viewing: StateFlow<Set<ReviewKey>>

    /** Counts [key] as open in a view until [holder] completes. */
    fun view(key: ReviewKey, holder: CoroutineScope)

    /**
     * What is remembered about [key], read on first use and kept current. Kept in memory while a [view] holds [key],
     * and for a few pull requests no view holds; past that it is let go, and a caller that still needs it asks again.
     */
    fun state(key: ReviewKey): StateFlow<LocalLoad<PullRequestLocalState>>

    /** What is remembered about [key] when it is in memory already, without reading it; null otherwise. */
    fun knownState(key: ReviewKey): PullRequestLocalState?

    /**
     * Why something cannot be kept on disk now, or null while everything is: set when a read or write fails, cleared
     * once it succeeds again. Meanwhile it is kept in memory and lost when the IDE closes.
     */
    val storageProblem: StateFlow<StorageProblem?>

    /** Marks the files at [paths] viewed at commit [commit], or clears their marks when [viewed] is false. */
    suspend fun setViewed(key: ReviewKey, paths: Collection<String>, commit: String, viewed: Boolean)

    /** Does what [setViewed] does in the store's own coroutine scope, for callers without one; returns at once. */
    fun startSetViewed(key: ReviewKey, paths: Collection<String>, commit: String, viewed: Boolean)

    /**
     * Brings the marks made at commit [from] up to commit [to]: the marks of [changed] paths are dropped (those files
     * changed since), every other mark at [from] moves to [to]. Marks at other commits are left alone.
     */
    suspend fun moveViewed(key: ReviewKey, from: String, to: String, changed: Set<String>)

    /** Records a review at [mark] when it is later than the one remembered. */
    suspend fun recordReview(key: ReviewKey, mark: ReviewMark)

    /** Deletes everything remembered for [account]; also done on its own when the account signs out. */
    suspend fun forget(account: AccountId)
}

/** Why local state is not being kept on disk. */
internal enum class StorageProblem {
    /** The storage folder, or a file in it, cannot be read or written. */
    FOLDER,

    /** A file written by a newer version of the plugin is left untouched, so changes to it are not saved. */
    NEWER_FILE,
}

/** Works out the user's last review from what Bitbucket reports. */
internal object ReviewPoints {
    /**
     * The last time [me] approved, requested changes or commented in [activity] (oldest first), with the source head
     * at that time: the source commit of the latest update at or before it. Null when [me] never did any of these, or
     * no update before that time names a source commit.
     */
    fun lastReview(activity: List<ActivityEvent>, me: User): ReviewMark? {
        val reviewedAt = activity.mapNotNull { event ->
            when (event) {
                is ActivityEvent.Approved -> event.date.takeIf { event.user.uuid == me.uuid }
                is ActivityEvent.ChangesRequested -> event.date.takeIf { event.user.uuid == me.uuid }
                is ActivityEvent.Commented -> event.date.takeIf { event.comment.author.uuid == me.uuid && !event.comment.deleted }
                else -> null
            }
        }.maxOrNull() ?: return null
        val head = activity.filterIsInstance<ActivityEvent.Updated>()
            .filter { !it.date.isAfter(reviewedAt) && it.sourceCommit != null && CommitHashes.isValid(it.sourceCommit) }
            .maxByOrNull { it.date }?.sourceCommit ?: return null
        return ReviewMark(head, reviewedAt)
    }
}
