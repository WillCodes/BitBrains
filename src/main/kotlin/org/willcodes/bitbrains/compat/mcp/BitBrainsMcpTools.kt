package org.willcodes.bitbrains.compat.mcp

import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolFilterProvider
import com.intellij.mcpserver.McpToolFilterProvider.McpToolFilterContext
import com.intellij.mcpserver.McpToolInvocationMode
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.mcpserver.impl.McpServerService
import com.intellij.openapi.components.service
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import org.willcodes.bitbrains.core.agent.AgentToolRegistry

/**
 * Registers every agent tool with the MCP server, whatever the permission settings: the server reads this list once
 * and keeps it, so a tool the user enables later must already be in it. [BitBrainsMcpToolFilterProvider] hides the
 * tools that are not allowed.
 */
public class BitBrainsMcpToolsProvider : McpToolsProvider {
    override fun getTools(): List<McpTool> = service<AgentToolRegistry>().tools.map(::RegistryMcpTool)
}

/**
 * Hides from every agent session the plugin's tools that the permission settings do not allow, and makes the server
 * send the new tool list to connected agents whenever the allowed set changes. Registered last, so no other filter can
 * show a tool again once this one hid it; it never shows a tool another filter hid.
 */
public class BitBrainsMcpToolFilterProvider : McpToolFilterProvider {
    override fun applyFilters(
        context: McpToolFilterContext,
        clientInfo: Implementation?,
        sessionOptions: McpServerService.McpSessionOptions?,
        invocationMode: McpToolInvocationMode,
    ) = hideDisallowed(context, service<AgentToolRegistry>())

    override fun getUpdates(
        clientInfo: Implementation?,
        scope: CoroutineScope,
        sessionOptions: McpServerService.McpSessionOptions?,
        invocationMode: McpToolInvocationMode,
    ): Flow<Unit> = service<AgentToolRegistry>().allowedToolNames.drop(1).map { }

    internal companion object {
        /** Switches off in [context] each of the [registry]'s tools it does not allow now; other tools are left as they are. */
        fun hideDisallowed(context: McpToolFilterContext, registry: AgentToolRegistry) {
            val ours = registry.tools.map { it.name }.toSet()
            val allowed = registry.allowedToolNames.value
            context.updateState(enabled = false, routerOnly = null) { tool: McpTool -> tool.descriptor.name in ours && tool.descriptor.name !in allowed }
        }
    }
}
