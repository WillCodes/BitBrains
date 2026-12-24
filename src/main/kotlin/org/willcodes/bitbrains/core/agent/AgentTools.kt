package org.willcodes.bitbrains.core.agent

import com.intellij.openapi.project.Project
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/*
 * The neutral description of agent tools. Tools are defined and implemented without any agent-protocol types;
 * a protocol adapter, loaded only when its host is installed, registers every tool once and hides the ones the
 * user has not allowed with a per-session filter fed by AgentToolRegistry.allowedToolNames.
 */

/**
 * What a tool is, as an agent sees it.
 *
 * - [name] is unique, lower-case snake case, and stable across versions.
 * - [inputSchema] is a JSON Schema object describing the arguments.
 * - [outward] marks tools that change something on Bitbucket; they pass the confirmation gate before running.
 */
internal data class AgentToolDefinition(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val outward: Boolean,
) {
    init {
        require(NAME.matches(name)) { "Tool names are lower-case snake case" }
        require(description.isNotBlank()) { "A tool needs a description" }
    }

    private companion object {
        val NAME = Regex("""[a-z][a-z0-9_]{0,63}""")
    }
}

/** Who is calling: [clientName] is the agent client's self-reported name, untrusted and for display only. */
internal data class AgentToolCaller(val clientName: String?)

/** The outcome of one tool call. */
internal sealed interface AgentToolResult {
    /** The tool ran; [text] is the readable result every client shows, [structured] the same as JSON when the tool has it. */
    data class Success(val text: String, val structured: JsonElement? = null) : AgentToolResult

    /** The tool did not run or failed; [message] is safe to show to the agent and the user. */
    data class Error(val message: String) : AgentToolResult
}

/** One tool: its definition and how to run it. */
internal interface AgentTool {
    val definition: AgentToolDefinition

    /**
     * Runs the tool in [project], the project the agent host resolved for this call, with [arguments] validated
     * against [AgentToolDefinition.inputSchema]. Throws nothing but cancellation.
     *
     * The tool uses [project] only while the call runs and keeps no reference to it afterwards; when the project
     * is disposed before or during the call the result is an [AgentToolResult.Error].
     */
    suspend fun call(project: Project, arguments: JsonObject, caller: AgentToolCaller): AgentToolResult
}

/**
 * Every agent tool of the plugin. An application service implemented by the agent tools and read by protocol
 * adapters.
 *
 * - [tools] holds every definition, whatever the permission settings, and is fixed for the IDE session, so an
 *   adapter that reads it once still offers tools the user enables later.
 * - [allowedToolNames] holds the names the permission settings currently allow and changes with them; a tool for
 *   something no signed-in account's server has is left out. Adapters hide every other tool from agents.
 * - [call] checks the permission again, so a tool that is not allowed never runs even if an adapter offered it.
 */
internal interface AgentToolRegistry {
    val tools: List<AgentToolDefinition>

    val allowedToolNames: StateFlow<Set<String>>

    /**
     * Runs the tool [name] in [project] as [AgentTool.call] describes; an [AgentToolResult.Error] when there is no
     * such tool, it is not allowed, or the project is disposed.
     */
    suspend fun call(name: String, project: Project, arguments: JsonObject, caller: AgentToolCaller): AgentToolResult
}
