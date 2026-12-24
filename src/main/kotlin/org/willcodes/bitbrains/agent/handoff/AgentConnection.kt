package org.willcodes.bitbrains.agent.handoff

import org.willcodes.bitbrains.compat.mcp.McpServerPresence

/** Whether agents can reach the BitBrains tools at all. */
internal object AgentConnection {
    /** True while the IDE's MCP Server plugin is loaded: agents connect through it and through nothing else. */
    fun isPossible(): Boolean = McpServerPresence.isLoaded()
}
