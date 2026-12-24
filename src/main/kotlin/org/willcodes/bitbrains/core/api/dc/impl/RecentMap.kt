package org.willcodes.bitbrains.core.api.dc.impl

/** A small map safe to use from any thread that keeps the [capacity] entries used last. */
internal class RecentMap<K : Any, V : Any>(private val capacity: Int) {
    private val entries = LinkedHashMap<K, V>(16, 0.75f, true)

    operator fun get(key: K): V? = synchronized(entries) { entries[key] }

    operator fun set(key: K, value: V): Unit = synchronized(entries) {
        entries[key] = value
        while (entries.size > capacity) entries.remove(entries.keys.first())
    }

    fun remove(key: K): V? = synchronized(entries) { entries.remove(key) }

    fun clear(): Unit = synchronized(entries) { entries.clear() }
}
