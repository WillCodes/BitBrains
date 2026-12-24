package org.willcodes.bitbrains.core.localstate.impl

import kotlinx.serialization.Serializable
import org.willcodes.bitbrains.core.localstate.PullRequestLocalState
import org.willcodes.bitbrains.core.localstate.ReviewMark
import org.willcodes.bitbrains.core.localstate.SeenMark
import org.willcodes.bitbrains.core.localstate.SeenMarks
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.InstantSerializer
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.ReviewKey
import java.time.Instant

/** One seen mark as stored, with when it was recorded, which decides what is dropped first. */
@Serializable
internal data class StoredSeen(
    val pr: PrId,
    @Serializable(with = InstantSerializer::class) val updatedOn: Instant,
    val sourceCommit: String? = null,
    val commentCount: Int,
    @Serializable(with = InstantSerializer::class) val seenAt: Instant,
)

/** An account's seen file. */
@Serializable
internal data class SeenFile(
    val formatVersion: Int,
    val account: AccountId,
    @Serializable(with = InstantSerializer::class) val trackedSince: Instant,
    val marks: List<StoredSeen> = emptyList(),
) {
    fun toMarks(): SeenMarks = SeenMarks(trackedSince, marks.associate { it.pr to SeenMark(it.updatedOn, it.sourceCommit, it.commentCount) })

    /**
     * This file with [pr]'s mark set to [mark] at [at], keeping at most [max] marks: those recorded longest ago are
     * dropped, and [trackedSince] moves up to the latest update time they held, so a pull request whose mark was
     * dropped is not shown unread for changes the user had seen.
     */
    fun with(pr: PrId, mark: SeenMark, at: Instant, max: Int): SeenFile {
        val known = marks.firstOrNull { it.pr == pr }
        // Marks only move forward: a copy read earlier (a list not refreshed since) never lowers what was seen later.
        val kept = when {
            known == null || mark.updatedOn.isAfter(known.updatedOn) -> StoredSeen(pr, mark.updatedOn, mark.sourceCommit, mark.commentCount, at)
            known.updatedOn.isAfter(mark.updatedOn) -> known.copy(seenAt = at)
            else -> known.copy(
                sourceCommit = mark.sourceCommit ?: known.sourceCommit,
                commentCount = maxOf(known.commentCount, mark.commentCount),
                seenAt = at,
            )
        }
        val updated = marks.filter { it.pr != pr } + kept
        if (updated.size <= max) return copy(marks = updated)
        val sorted = updated.sortedBy { it.seenAt }
        val dropped = sorted.take(updated.size - max)
        val since = (dropped.map { it.updatedOn } + trackedSince).max()
        return copy(trackedSince = since, marks = sorted.drop(dropped.size))
    }

    companion object {
        val KIND: FileKind<SeenFile> = FileKind(serializer()) { file ->
            file.marks.map { it.pr }.toSet().size == file.marks.size &&
                file.marks.all { it.commentCount >= 0 && (it.sourceCommit == null || CommitHashes.isValid(it.sourceCommit)) }
        }

        fun empty(account: AccountId, now: Instant): SeenFile = SeenFile(LocalStateFormat.CURRENT, account, now)
    }
}

/** One file marked viewed: its path, the source commit it was viewed at, and when it was marked. */
@Serializable
internal data class StoredViewed(val path: String, val commit: String, @Serializable(with = InstantSerializer::class) val at: Instant)

/** A last review as stored. */
@Serializable
internal data class StoredReview(val commit: String, @Serializable(with = InstantSerializer::class) val at: Instant)

/** A pull request's file: viewed files and last review. */
@Serializable
internal data class PullRequestFile(
    val formatVersion: Int,
    val key: ReviewKey,
    val viewed: List<StoredViewed> = emptyList(),
    val lastReview: StoredReview? = null,
) {
    val isEmpty: Boolean get() = viewed.isEmpty() && lastReview == null

    fun toState(): PullRequestLocalState = PullRequestLocalState(
        viewed = viewed.associate { it.path to it.commit },
        lastReview = lastReview?.let { ReviewMark(it.commit, it.at) },
    )

    /** This file with [paths] marked viewed at [commit] (or unmarked), keeping the [max] marked last. */
    fun withViewed(paths: Collection<String>, commit: String, viewed: Boolean, at: Instant, max: Int): PullRequestFile {
        val names = paths.toSet()
        val kept = this.viewed.filter { it.path !in names }
        val added = if (viewed) names.map { StoredViewed(it, commit, at) } else emptyList()
        return copy(viewed = (kept + added).sortedBy { it.at }.takeLast(max))
    }

    /** This file with the marks at [from] moved to [to], except those of [changed] paths, which are dropped. */
    fun withMoved(from: String, to: String, changed: Set<String>): PullRequestFile = copy(
        viewed = viewed.mapNotNull { mark ->
            when {
                !CommitHashes.sameCommit(mark.commit, from) -> mark
                mark.path in changed -> null
                else -> mark.copy(commit = to)
            }
        },
    )

    companion object {
        fun kind(expected: ReviewKey): FileKind<PullRequestFile> = FileKind(serializer()) { file ->
            file.key == expected &&
                file.viewed.map { it.path }.toSet().size == file.viewed.size &&
                file.viewed.all { it.path.isNotEmpty() && CommitHashes.isValid(it.commit) } &&
                (file.lastReview == null || CommitHashes.isValid(file.lastReview.commit))
        }

        fun empty(key: ReviewKey): PullRequestFile = PullRequestFile(LocalStateFormat.CURRENT, key)
    }
}
