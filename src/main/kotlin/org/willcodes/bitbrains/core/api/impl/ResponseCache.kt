package org.willcodes.bitbrains.core.api.impl

/** A cached successful read: the response as received, with the validators Bitbucket gave for it. */
internal class CachedResponse(val reply: HttpReply) {
    val etag: String? get() = reply.header("ETag")
    val lastModified: String? get() = reply.header("Last-Modified")
    val size: Long get() = reply.body.size.toLong()
}

/**
 * The response cache of one account, in memory only: least recently used entries are dropped once there are more
 * than [maxEntries] or their bodies exceed [maxBytes] in total. Responses larger than [maxEntryBytes] are not kept.
 * Keys are full request URLs. Safe for concurrent use.
 *
 * Every removal advances [generation]. A read notes the generation before it sends and stores its answer only if
 * nothing was removed meanwhile, so an answer that started before a write or a clear cannot come back after it.
 * While the account is not usable ([usable] false: signed out or needing to sign in again) nothing is served
 * or stored.
 */
internal class ResponseCache(
    private val maxEntries: Int = 400,
    private val maxBytes: Long = 24L * 1024 * 1024,
    private val maxEntryBytes: Long = 4L * 1024 * 1024,
) {
    private val entries = LinkedHashMap<String, CachedResponse>(16, 0.75f, true)
    private var totalBytes = 0L
    private var removals = 0L
    private var isUsable = true

    /** Whether the account may use its cache; setting it false also clears the cache. */
    var usable: Boolean
        get() = synchronized(this) { isUsable }
        set(value) = synchronized(this) {
            isUsable = value
            if (!value) clearLocked()
        }

    /** Advances on every removal. */
    val generation: Long get() = synchronized(this) { removals }

    /** The cached response for [key], or null. */
    fun get(key: String): CachedResponse? = synchronized(this) { if (isUsable) entries[key] else null }

    /**
     * Stores [reply] for [key], replacing any older entry, then trims the cache to its bounds. Does nothing when
     * [since] is not the current [generation] or the account is not usable.
     */
    fun put(key: String, reply: HttpReply, since: Long) {
        val entry = CachedResponse(reply)
        synchronized(this) {
            if (!isUsable || since != removals) return
            entries.remove(key)?.let { totalBytes -= it.size }
            if (entry.size > maxEntryBytes) return
            entries[key] = entry
            totalBytes += entry.size
            val iterator = entries.entries.iterator()
            while ((entries.size > maxEntries || totalBytes > maxBytes) && iterator.hasNext()) {
                totalBytes -= iterator.next().value.size
                iterator.remove()
            }
        }
    }

    /** Drops every entry whose key satisfies [predicate]. */
    fun removeIf(predicate: (String) -> Boolean) = synchronized(this) {
        removals++
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val next = iterator.next()
            if (predicate(next.key)) {
                totalBytes -= next.value.size
                iterator.remove()
            }
        }
    }

    /** Drops everything. */
    fun clear() = synchronized(this) { clearLocked() }

    private fun clearLocked() {
        removals++
        entries.clear()
        totalBytes = 0
    }

    /** The number of entries, for tests and diagnostics. */
    val size: Int get() = synchronized(this) { entries.size }
}
