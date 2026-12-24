package org.willcodes.bitbrains.compat.mcp

import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolCategory
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.mcpserver.McpToolSchema
import com.intellij.mcpserver.mcpCallInfoOrNull
import com.intellij.mcpserver.mcpFail
import com.intellij.mcpserver.projectOrNull
import com.intellij.openapi.components.service
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.willcodes.bitbrains.core.agent.AgentToolCaller
import org.willcodes.bitbrains.core.agent.AgentToolDefinition
import org.willcodes.bitbrains.core.agent.AgentToolRegistry
import org.willcodes.bitbrains.core.agent.AgentToolResult
import org.willcodes.bitbrains.core.settings.AgentPermissionSettings

/**
 * How the plugin's agent tools are declared to the MCP server.
 *
 * Every tool keeps its name, description and arguments, and gains the `projectPath` argument the server reads to
 * pick the IDE project a call is for (it resolves the project before the tool runs; the tool never sees the path).
 */
internal object McpDeclarations {
    /** The argument naming the IDE project a call is for. */
    const val PROJECT_PATH: String = "projectPath"

    private val category: McpToolCategory by lazy {
        McpToolCategory(
            shortName = "bitbrains",
            fullyQualifiedName = "org.willcodes.bitbrains",
            displayName = CompatMcpBundle.message("category.name"),
            displayDescription = CompatMcpBundle.message("category.description"),
        )
    }

    private val projectPathSchema: JsonObject by lazy {
        buildJsonObject {
            put("type", "string")
            put("description", CompatMcpBundle.message("argument.project.path"))
        }
    }

    /** The server's description of [definition]. */
    fun descriptor(definition: AgentToolDefinition): McpToolDescriptor {
        val properties = (definition.inputSchema["properties"] as? JsonObject).orEmpty()
        val required = (definition.inputSchema["required"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        return McpToolDescriptor(
            name = definition.name,
            description = definition.description,
            category = category,
            fullyQualifiedName = "org.willcodes.bitbrains.${definition.name}",
            inputSchema = McpToolSchema.ofPropertiesMap(
                properties = properties + (PROJECT_PATH to projectPathSchema),
                requiredProperties = (required + PROJECT_PATH).toSet(),
                definitions = emptyMap(),
            ),
        )
    }
}

/**
 * One agent tool as an MCP tool: runs it through the [AgentToolRegistry] (which checks the permission again) in the
 * project the server resolved, and turns its refusal into the server's expected error, so the agent reads the
 * message. Text the tool returns is passed on as text and as structured content.
 */
internal class RegistryMcpTool(private val definition: AgentToolDefinition) : McpTool {
    override val descriptor: McpToolDescriptor = McpDeclarations.descriptor(definition)

    /** The MCP Server's own settings page lists and describes only configurable tools: none of these while the AI features are off. */
    override val isUserConfigurable: Boolean get() = AgentPermissionSettings.getInstance().current.aiFeatures

    override suspend fun call(args: JsonObject): McpToolCallResult {
        val context = currentCoroutineContext()
        val project = context.projectOrNull ?: mcpFail(CompatMcpBundle.message("error.no.project", McpDeclarations.PROJECT_PATH))
        val caller = AgentToolCaller(context.mcpCallInfoOrNull?.clientInfo?.name)
        val arguments = JsonObject(args - McpDeclarations.PROJECT_PATH)
        return when (val result = service<AgentToolRegistry>().call(definition.name, project, arguments, caller)) {
            is AgentToolResult.Success -> McpToolCallResult.text(result.text, result.structured as? JsonObject)
            is AgentToolResult.Error -> mcpFail(result.message)
        }
    }
}
