package org.willcodes.bitbrains.agent.tools.impl

import org.willcodes.bitbrains.core.agent.AgentMade
import org.willcodes.bitbrains.core.agent.AgentMadeItems
import org.willcodes.bitbrains.core.model.EntityId

/** [AgentMadeItems] in memory, keeping the latest [capacity] items. */
internal class RecentAgentMadeItems(private val capacity: Int = CAPACITY) : AgentMadeItems {
    private val items = object : LinkedHashMap<EntityId, AgentMade>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<EntityId, AgentMade>?): Boolean = size > capacity
    }

    override fun record(id: EntityId, clientName: String?) {
        synchronized(items) { items[id] = AgentMade(clientName) }
    }

    override fun madeBy(id: EntityId): AgentMade? = synchronized(items) { items[id] }

    private companion object {
        const val CAPACITY = 1_000
    }
}