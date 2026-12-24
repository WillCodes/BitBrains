package org.willcodes.bitbrains.compat.mcp

import com.intellij.openapi.application.ApplicationManager

/**
 * A marker registered only in `bitbrains-with-mcp.xml`, which loads only with the MCP Server plugin: while it is
 * registered, agents connected to the IDE's MCP server can reach the BitBrains tools. It holds nothing.
 */
internal class McpServerPresence {
    companion object {
        /** True when the MCP Server plugin is loaded, judged by this marker being registered. */
        fun isLoaded(): Boolean = ApplicationManager.getApplication()?.getService(McpServerPresence::class.java) != null
    }
}
