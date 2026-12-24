package org.willcodes.bitbrains.core.api.dc.impl

import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.map

/**
 * A pull request's whole activity feed as the server gave it, and what follows from the order of its pushes. Nothing
 * here relies on the order the server lists entries in. [requests] is how many requests reading it made. With
 * [cutShort] it had more entries than are read, and the older ones are missing.
 */
internal class DcActivityFeed(val entries: List<DcActivityDto>, val requests: Int = 1, val cutShort: Boolean = false) {
    /** A push: [head] is the source commit it left, [previous] the one it started from when the server says. */
    private class Push(val at: DcActivityDto, val head: String, val previous: String?)

    private val pushes: List<Push> = entries.filter { it.isAction("RESCOPED") }
        .mapNotNull { entry -> hash(entry.fromHash)?.let { Push(entry, it, hash(entry.previousFromHash)) } }
        .sortedWith { a, b -> ORDER.compare(a.at, b.at) }

    /** The entries that say which commit the destination branch was at, oldest first. */
    private val targets: List<Pair<DcActivityDto, String>> = entries.filter { it.isAction("RESCOPED") || it.isAction("OPENED") }
        .mapNotNull { entry -> hash(entry.toHash)?.let { entry to it } }
        .sortedWith { a, b -> ORDER.compare(a.first, b.first) }

    /**
     * The source head the pull request was opened with, when its opening entry says. Whether the server puts the head
     * there is not documented; this is the one place that reads it.
     */
    private val openingHead: String? = entries.firstOrNull { it.isAction("OPENED") }?.let { hash(it.fromHash) }

    /** The current source head as far as the feed tells: the newest push's, else the opening's; null when neither says. */
    val head: String? get() = pushes.lastOrNull()?.head ?: openingHead

    /** The destination commit the feed named last; null when it named none. */
    val target: String? get() = targets.lastOrNull()?.second

    /** The source head right after [entry]: null when the feed does not tell. */
    fun headAt(entry: DcActivityDto): String? {
        val next = pushes.firstOrNull { ORDER.compare(it.at, entry) > 0 }
        val last = pushes.lastOrNull { ORDER.compare(it.at, entry) <= 0 }
        return last?.head ?: next?.previous ?: openingHead
    }

    /** The destination commit last named up to [entry]; null when no entry had named one yet. */
    fun targetAt(entry: DcActivityDto): String? = targets.lastOrNull { ORDER.compare(it.first, entry) <= 0 }?.second

    /** True when the source head did not change after [entry], so the current head was already the head then. */
    fun isAfterLastPush(entry: DcActivityDto): Boolean = pushes.none { ORDER.compare(it.at, entry) > 0 }

    /**
     * The reviewers (by slug) right after each entry, worked out backwards from the pull request's [current]
     * reviewers.
     */
    fun reviewersFrom(current: Set<String>): Map<DcActivityDto, Set<String>> {
        val result = HashMap<DcActivityDto, Set<String>>()
        var reviewers = current
        for (entry in entries.sortedWith(ORDER).asReversed()) {
            result[entry] = reviewers
            reviewers = reviewers - slugs(entry.addedReviewers) + slugs(entry.removedReviewers)
        }
        return result
    }

    private fun slugs(users: List<DcUserDto>): Set<String> = users.mapNotNull { it.slug ?: it.name }.toSet()

    companion object {
        /** The most entries read of one pull request's feed. */
        const val MAX_ENTRIES = 5000

        private val ORDER: Comparator<DcActivityDto> = compareBy({ it.createdDate ?: 0L }, { it.id })

        private fun hash(text: String?): String? = text?.lowercase()?.takeIf(CommitHashes::isValid)

        fun DcActivityDto.isAction(name: String): Boolean = action.equals(name, ignoreCase = true)

        /** Whether the entry names reviewers it added or removed. */
        val DcActivityDto.changesReviewers: Boolean get() = addedReviewers.isNotEmpty() || removedReviewers.isNotEmpty()

        /** Reads every page of the feed. */
        suspend fun read(client: DcRestClient, mappers: DcMappers, pr: PrId, options: ReadOptions): BitbucketResult<DcActivityFeed> =
            client.readAllCounted(DcPageLimits.ACTIVITY, "GET /projects/{key}/repos/{repo}/pull-requests/{id}/activities", options, maxItems = MAX_ENTRIES, first = { length ->
                client.host.api(*client.host.pr(pr, "activities"), query = listOf("limit" to length?.toString()))
            }) { mappers.decode(DcActivityDto.serializer(), it) }.map { DcActivityFeed(it.values, it.requests, it.cutShort) }
    }
}
