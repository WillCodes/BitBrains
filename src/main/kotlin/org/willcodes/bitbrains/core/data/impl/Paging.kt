package org.willcodes.bitbrains.core.data.impl

import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageCursor
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.data.BoundedList
import org.willcodes.bitbrains.core.data.FileChanges
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.map

/** At most this many pages are followed in one read, so a misbehaving `next` link cannot loop forever. */
internal const val MAX_PAGES: Int = 1000

/** The page length asked for when reading a list to its end: as long as possible, clamped by the REST client per endpoint. */
internal const val FULL_READ_PAGE_LENGTH: Int = Int.MAX_VALUE

/** Every item of a list; [cutShort] when the server may have more than it gave. */
internal data class WholeList<out T>(val items: List<T>, val cutShort: Boolean)

/**
 * This page as one that ends no list, for a list whose first part is of use on its own; [onCutShort] is told when the
 * server ended it at a limit of its own.
 */
internal fun <T> BitbucketResult<Page<T>>.takingWhatThereIs(onCutShort: () -> Unit = {}): BitbucketResult<Page<T>> = map { page ->
    if (page.cutShort) onCutShort()
    page.copy(cutShort = false)
}

/**
 * As [readWholeList], as the items alone, for callers that take the list for complete: one that would end cut short
 * fails with `Unexpected` instead.
 */
internal suspend fun <T> readAllPages(
    pageLength: Int? = FULL_READ_PAGE_LENGTH,
    read: suspend (PageRequest) -> BitbucketResult<Page<T>>,
): BitbucketResult<List<T>> = when (val whole = readWholeList(pageLength, read)) {
    is BitbucketResult.Success -> if (whole.value.cutShort) BitbucketResult.Failure(BitbucketError.Unexpected()) else BitbucketResult.Success(whole.value.items)
    is BitbucketResult.Failure -> whole
}

/**
 * Reads every page through [read], following each page's cursor; the first failure ends the read. A list longer
 * than [MAX_PAGES] pages fails with `Unexpected` rather than being returned cut short. A server that answers with a
 * cursor it gave before is going round in circles: the list ends there, cut short, without a page that only repeats
 * the one before it. Only for callers that say so when the list is [WholeList.cutShort]; others use [readAllPages].
 */
internal suspend fun <T> readWholeList(
    pageLength: Int? = FULL_READ_PAGE_LENGTH,
    read: suspend (PageRequest) -> BitbucketResult<Page<T>>,
): BitbucketResult<WholeList<T>> {
    val items = mutableListOf<T>()
    val seen = HashSet<PageCursor>()
    var previous: List<T>? = null
    var cutShort = false
    var request = PageRequest(pageLength)
    repeat(MAX_PAGES) {
        when (val result = read(request)) {
            is BitbucketResult.Failure -> return result
            is BitbucketResult.Success -> {
                val page = result.value
                val next = page.next
                val repeats = next != null && !seen.add(next)
                cutShort = cutShort || page.cutShort || repeats
                if (!repeats || page.values != previous) items += page.values
                if (next == null || repeats) return BitbucketResult.Success(WholeList(items, cutShort))
                previous = page.values
                request = PageRequest(pageLength, next)
            }
        }
    }
    return BitbucketResult.Failure(BitbucketError.Unexpected())
}

/** As [readWholeList], for changed files. */
internal suspend fun readFileChanges(read: suspend (PageRequest) -> BitbucketResult<Page<ChangedFile>>): BitbucketResult<FileChanges> =
    readWholeList(read = read).map { FileChanges(it.items, it.cutShort) }

/**
 * Reads pages through [read] until [limit] items that pass [keep] are collected or the list ends.
 * The result is incomplete when Bitbucket had more pages after the last item kept or cut the list short, or after
 * [MAX_PAGES] pages.
 * A [limit] below one reads nothing.
 */
internal suspend fun <T> readBounded(
    limit: Int,
    keep: (T) -> Boolean = { true },
    read: suspend (PageRequest) -> BitbucketResult<Page<T>>,
): BitbucketResult<BoundedList<T>> {
    if (limit <= 0) return BitbucketResult.Success(BoundedList(emptyList(), complete = false))
    val pageLength = limit
    val items = mutableListOf<T>()
    var request = PageRequest(pageLength)
    repeat(MAX_PAGES) {
        val page = when (val result = read(request)) {
            is BitbucketResult.Failure -> return result
            is BitbucketResult.Success -> result.value
        }
        for (value in page.values) {
            if (!keep(value)) continue
            if (items.size == limit) return BitbucketResult.Success(BoundedList(items, complete = false))
            items += value
        }
        val next = page.next ?: return BitbucketResult.Success(BoundedList(items, complete = !page.cutShort))
        if (items.size == limit) return BitbucketResult.Success(BoundedList(items, complete = false))
        request = PageRequest(pageLength, next)
    }
    return BitbucketResult.Success(BoundedList(items, complete = false))
}

/** Names [scope] as the missing scope of a `Forbidden` failure that does not already say which scope it needs. */
internal fun <T> BitbucketResult<T>.namingScope(scope: String): BitbucketResult<T> {
    val error = (this as? BitbucketResult.Failure)?.error
    return if (error is BitbucketError.Forbidden && error.requiredScopes.isEmpty()) {
        BitbucketResult.Failure(error.copy(requiredScopes = listOf(scope)))
    } else {
        this
    }
}

