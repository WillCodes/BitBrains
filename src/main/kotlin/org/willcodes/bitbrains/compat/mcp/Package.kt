/**
 * The bridge to the IDE's MCP Server plugin: registers every tool of the agent tool registry with the MCP server once and
 * hides the tools that are not allowed per session through a tool filter fed by the registry's allowed names.
 *
 * Only this package may use com.intellij.mcpserver types and the MCP Kotlin SDK. Its classes are
 * registered in `bitbrains-with-mcp.xml`, which loads only when the MCP Server plugin is present and enabled.
 * The tools themselves are plain Kotlin in `agent.tools`; this package never depends on them directly and
 * reads them through `AgentToolRegistry` in core.agent.
 */
package org.willcodes.bitbrains.compat.mcp
