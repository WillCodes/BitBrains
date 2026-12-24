package org.willcodes.bitbrains.agent.tools.impl

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.willcodes.bitbrains.agent.tools.AgentToolsBundle
import org.willcodes.bitbrains.core.agent.AgentToolCaller
import org.willcodes.bitbrains.core.agent.AgentToolDefinition
import org.willcodes.bitbrains.core.settings.AgentPermissionState
import org.willcodes.bitbrains.core.settings.OutwardTool

/** The permission switch a tool belongs to. */
internal enum class ToolGroup {
    READ,
    DRAFT,
    NAVIGATION,

    /** Tools that act on Bitbucket; each has its own switch, so the group alone allows none. */
    OUTWARD,
    ;

    /** True when [state] lets agents use this group's tools: tools are allowed at all and the group's switch is on. */
    fun allowedBy(state: AgentPermissionState): Boolean = state.toolsAllowed && when (this) {
        READ -> state.readTools
        DRAFT -> state.draftTools
        NAVIGATION -> state.navigationTools
        OUTWARD -> false
    }
}

/** One argument of a tool: its JSON Schema and whether it is required. */
internal class ToolParameter(val name: String, val schema: JsonObject, val required: Boolean = false)

/**
 * A tool over a [ReviewWorkspace]. Subclasses declare their [parameters] and implement [run], which returns the
 * structured result or throws [ToolRefusal]; [ToolInput] has already refused any argument not declared. A tool with
 * an [outwardTool] acts on Bitbucket: it is allowed only by that tool's own switch and runs through the outward
 * gateway.
 */
internal abstract class ReviewTool(
    val name: String,
    val group: ToolGroup,
    private val description: String,
    val parameters: List<ToolParameter>,
    val outwardTool: OutwardTool? = null,
) {
    init {
        require((group == ToolGroup.OUTWARD) == (outwardTool != null)) { "Outward tools, and only they, name their switch" }
    }

    /** True when [state] lets agents use this tool now. */
    fun allowedBy(state: AgentPermissionState): Boolean = outwardTool?.let(state::isEnabled) ?: group.allowedBy(state)

    val definition: AgentToolDefinition by lazy {
        AgentToolDefinition(
            name = name,
            description = description,
            inputSchema = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") { parameters.forEach { put(it.name, it.schema) } }
                putJsonArray("required") { parameters.filter { it.required }.forEach { add(JsonPrimitive(it.name)) } }
                put("additionalProperties", false)
            },
            outward = outwardTool != null,
        )
    }

    abstract suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject

    /**
     * How the registry runs the tool: [run] over the workspace as a [ReviewWorkspace], without its outward part. Only
     * tools that act on Bitbucket override this to reach [OutwardWorkspace.withOutwardPullRequest].
     */
    open suspend fun runIn(workspace: OutwardWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject =
        run(ReadOnlyWorkspace(workspace), input, caller)
}

/** [workspace] as a [ReviewWorkspace] only, so a tool handed it cannot reach its outward part even by a cast. */
private class ReadOnlyWorkspace(private val workspace: ReviewWorkspace) : ReviewWorkspace by workspace

/** Builders for the parameters tools share. */
internal object Parameters {
    /** The highest pull request number accepted. */
    const val MAX_NUMBER: Long = 1_000_000_000L

    /** The highest comment or task id accepted. */
    const val MAX_ID: Long = Long.MAX_VALUE / 2

    const val MAX_LIMIT: Int = 100
    const val DEFAULT_LIMIT: Int = 25

    /** The highest line number accepted. */
    const val MAX_LINE: Int = 10_000_000

    /** The longest draft text accepted, in characters. */
    const val MAX_DRAFT_TEXT: Int = 10_000

    fun integer(name: String, description: String, minimum: Long, maximum: Long, required: Boolean = false) =
        ToolParameter(name, schema("integer", description) { put("minimum", minimum); put("maximum", maximum) }, required)

    fun string(name: String, description: String, maxLength: Int, required: Boolean = false) =
        ToolParameter(name, schema("string", description) { put("maxLength", maxLength) }, required)

    fun side(name: String, description: String) = ToolParameter(
        name,
        schema("string", description) { putJsonArray("enum") { add(JsonPrimitive("new")); add(JsonPrimitive("old")) } },
    )

    fun boolean(name: String, description: String) = ToolParameter(name, schema("boolean", description) {})

    /** A string that must be one of [values]. */
    fun choice(name: String, description: String, values: List<String>, required: Boolean = false) = ToolParameter(
        name,
        schema("string", description) { putJsonArray("enum") { values.forEach { add(JsonPrimitive(it)) } } },
        required,
    )

    /** A list of at most [maxItems] strings of at most [maxLength] characters each. */
    fun strings(name: String, description: String, maxItems: Int, maxLength: Int, required: Boolean = false) = ToolParameter(
        name,
        schema("array", description) {
            putJsonObject("items") { put("type", "string"); put("maxLength", maxLength) }
            put("minItems", 1)
            put("maxItems", maxItems)
        },
        required,
    )

    fun pullRequest(description: String) = integer(PULL_REQUEST, description, 1, MAX_NUMBER, required = true)

    fun offset(description: String) = integer(OFFSET, description, 0, Int.MAX_VALUE.toLong())

    fun limit() = integer(LIMIT, AgentToolsBundle.message("param.limit", DEFAULT_LIMIT.toString()), 1, MAX_LIMIT.toLong())

    const val PULL_REQUEST: String = "pullRequest"
    const val OFFSET: String = "offset"
    const val LIMIT: String = "limit"

    private fun schema(type: String, description: String, more: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("type", type)
        put("description", description)
        more()
    }
}
