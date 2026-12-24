package org.willcodes.bitbrains.ui.comment

import org.willcodes.bitbrains.core.model.EntityId

/**
 * What the user opened in comment views, kept apart from the views so it survives a rebuild: threads whose folded
 * replies were expanded, bodies shown whole after "show more", and images on other hosts the user chose to show
 * and that then loaded (with the redirect the user approved for them, if any).
 * Keyed by thread and comment id (or another entity's id), and images by address, so a view rebuilt for a live
 * update with new view models opens the same way. Nothing of it is stored on disk. The views read and record it themselves; owners only
 * keep using the same [CommentViewContext] (the default one shares a single state across the IDE).
 *
 * Holds at most [capacity] ids or addresses of each kind, forgetting the least recently used. Safe to use from any thread.
 */
internal class CommentViewState(private val capacity: Int = DEFAULT_CAPACITY) {
    private val expandedThreads = RecentSet<EntityId>(capacity)
    private val wholeBodies = RecentSet<EntityId>(capacity)
    private val shownImages = RecentMap<String, ShownImage>(capacity)

    fun isThreadExpanded(threadId: EntityId): Boolean = expandedThreads.contains(threadId)

    fun threadExpanded(threadId: EntityId) = expandedThreads.add(threadId)

    /** True when the body of [key] (a comment, or what another body belongs to, such as a pull request) is shown whole. */
    fun isBodyShownWhole(key: EntityId): Boolean = wholeBodies.contains(key)

    fun bodyShownWhole(key: EntityId) = wholeBodies.add(key)

    /**
     * True when the user chose to show the image at [url] (an `https` address on a host other than Bitbucket's) and it
     * loaded; views load such an image again without being asked. An image that did not load is not remembered.
     */
    fun isImageShown(url: String): Boolean = shownImages.get(url) != null

    /** The redirect the user approved for the shown image at [url], if any. */
    fun shownImageRoute(url: String): ImageRoute? = shownImages.get(url)?.via

    /** Remembers that the image at [url] loaded after the user chose to show it, through [via] if they approved a redirect. */
    fun imageShown(url: String, via: ImageRoute? = null) = shownImages.put(url, ShownImage(via))

    private class ShownImage(val via: ImageRoute?)

    private class RecentMap<K : Any, V : Any>(private val capacity: Int) {
        private val entries = object : LinkedHashMap<K, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > capacity
        }

        fun get(key: K): V? = synchronized(entries) { entries[key] }

        fun put(key: K, value: V) {
            synchronized(entries) { entries[key] = value }
        }
    }

    private class RecentSet<T : Any>(capacity: Int) {
        private val entries = RecentMap<T, Unit>(capacity)

        fun contains(key: T): Boolean = entries.get(key) != null

        fun add(key: T) = entries.put(key, Unit)
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 2_000
    }
}
