package org.willcodes.bitbrains.agent.tools.impl

import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceOrNull
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.json.JsonObject
import org.willcodes.bitbrains.agent.links.AccountServers
import org.willcodes.bitbrains.agent.links.ServerOffers
import org.willcodes.bitbrains.agent.tools.AgentToolsBundle
import org.willcodes.bitbrains.core.agent.AgentMadeItems
import org.willcodes.bitbrains.core.agent.AgentToolCaller
import org.willcodes.bitbrains.core.data.PullRequestActionRunner
import org.willcodes.bitbrains.core.agent.AgentToolDefinition
import org.willcodes.bitbrains.core.agent.AgentToolRegistry
import org.willcodes.bitbrains.core.agent.AgentToolResult
import org.willcodes.bitbrains.core.data.PullRequestListService
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.drafts.DraftPublisher
import org.willcodes.bitbrains.core.drafts.DraftStore
import org.willcodes.bitbrains.core.links.LinkFormatter
import org.willcodes.bitbrains.core.links.ReviewNavigator
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.settings.AgentPermissionSettings
import org.willcodes.bitbrains.core.settings.AgentPermissionState
import org.willcodes.bitbrains.core.settings.OutwardTool

/** Every agent tool of the plugin, in the order agents see them. */
internal object AgentToolCatalog {
    val tools: List<ReviewTool> get() = ReviewInstructionsTool.all + ReadTools.all + DraftTools.all + NavigationTools.all + OutwardTools.all
}

/**
 * The registry over [reviewTools], allowed by [permissions]: the permission gate every call passes, argument and size
 * checks, and the conversion of refusals and failures into results the agent can act on.
 *
 * - At most [CallLimit.MAX_PER_MINUTE] calls run in any minute, all agents together, so an agent caught in a loop
 *   neither uses up the account's requests nor floods the user.
 * - A tool runs only while its group is allowed at the moment of the call, whatever an adapter listed. One already
 *   running when the user takes that back changes and opens nothing more, and what it read is not returned; what it
 *   had changed by then is reported as done.
 * - A tool for something no signed-in account's server has ([offered]) is not listed; one that only some have is, and
 *   says so when called for a repository without it.
 * - Arguments are refused before the tool runs when they are not the tool's own, too large, or of the wrong form.
 * - A result larger than [ToolOutput.MAX_RESULT_LENGTH] is refused, never sent cut.
 * - A failure inside a tool is logged by kind only (no message, argument or result text) and reported to the agent
 *   without anything internal.
 */
internal class AgentToolRegistryCore(
    private val reviewTools: List<ReviewTool>,
    private val permissions: StateFlow<AgentPermissionState>,
    scope: CoroutineScope,
    offered: StateFlow<ServerOffers> = MutableStateFlow(ServerOffers.ofAny(emptyList())),
    private val limit: CallLimit = CallLimit(),
    private val workspaceOf: (Project) -> OutwardWorkspace,
) : AgentToolRegistry {
    private val byName: Map<String, ReviewTool> = reviewTools.associateBy { it.name }

    init {
        require(byName.size == reviewTools.size) { "Tool names are unique" }
    }

    override val tools: List<AgentToolDefinition> = reviewTools.map { it.definition }

    override val allowedToolNames: StateFlow<Set<String>> =
        combine(permissions, offered, ::allowed).stateIn(scope, SharingStarted.Eagerly, allowed(permissions.value, offered.value))

    private fun allowed(state: AgentPermissionState, offers: ServerOffers): Set<String> =
        reviewTools.filter { it.allowedBy(state) && (offers.threadResolve || it.outwardTool != OutwardTool.RESOLVE_THREAD) }.map { it.name }.toSet()

    override suspend fun call(name: String, project: Project, arguments: JsonObject, caller: AgentToolCaller): AgentToolResult {
        if (project.isDisposed) return AgentToolResult.Error(AgentToolsBundle.message("registry.project.closed"))
        return callIn(workspaceOf(project), name, arguments, caller)
    }

    /** Runs the tool [name] over [workspace], as [call] does once it has the project's workspace. */
    suspend fun callIn(workspace: OutwardWorkspace, name: String, arguments: JsonObject, caller: AgentToolCaller): AgentToolResult {
        val tool = byName[name] ?: return AgentToolResult.Error(AgentToolsBundle.message("registry.unknown.tool"))
        val stillAllowed = { if (!tool.allowedBy(permissions.value)) refuse("registry.not.allowed", name) }
        if (!tool.allowedBy(permissions.value)) return AgentToolResult.Error(AgentToolsBundle.message("registry.not.allowed", name))
        if (!limit.tryCall()) return AgentToolResult.Error(AgentToolsBundle.message("registry.too.many.calls", CallLimit.MAX_PER_MINUTE))
        return try {
            val input = ToolInput.read(arguments, tool.parameters.map { it.name }.toSet())
            val result = tool.runIn(workspace.guardedBy(stillAllowed), input, caller)
            if (tool.group == ToolGroup.READ) stillAllowed()
            val text = result.toString()
            if (text.length > ToolOutput.MAX_RESULT_LENGTH) {
                AgentToolResult.Error(AgentToolsBundle.message("registry.result.too.large"))
            } else {
                AgentToolResult.Success(text, result)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (refusal: ToolRefusal) {
            AgentToolResult.Error(refusal.agentMessage)
        } catch (e: Exception) {
            LOG.warn("Agent tool $name failed with ${e.javaClass.name}")
            AgentToolResult.Error(AgentToolsBundle.message("registry.failed"))
        }
    }

    private companion object {
        val LOG: Logger = Logger.getInstance("bitbrains.agent.tools")
    }
}

/** Lets at most [max] calls through in any minute, by the clock [nanoTime]. Safe to use from any thread. */
internal class CallLimit(private val max: Int = MAX_PER_MINUTE, private val nanoTime: () -> Long = System::nanoTime) {
    private val calls = ArrayDeque<Long>()

    /** Counts a call and returns true, or returns false when the last minute is full; a refused call is not counted. */
    @Synchronized
    fun tryCall(): Boolean {
        val now = nanoTime()
        while (calls.isNotEmpty() && now - calls.first() >= MINUTE_NANOS) calls.removeFirst()
        if (calls.size >= max) return false
        calls.addLast(now)
        return true
    }

    companion object {
        /** Far more than reviewing a large pull request file by file takes. */
        const val MAX_PER_MINUTE: Int = 300
        private const val MINUTE_NANOS = 60_000_000_000L
    }
}

/**
 * The application's [AgentToolRegistry]: every tool, allowed by the user's agent permission settings, each call
 * working in the project the agent host resolved, through that project's pull request list and sessions.
 */
internal class AgentToolRegistryService(private val scope: CoroutineScope) : AgentToolRegistry {
    private val core by lazy {
        AgentToolRegistryCore(AgentToolCatalog.tools, AgentPermissionSettings.getInstance().stateFlow, scope, AccountServers.offered(scope), workspaceOf = ::workspace)
    }

    private fun workspace(project: Project): OutwardWorkspace = SessionReviewWorkspace(
        listService = { project.service<PullRequestListService>() },
        sessions = { project.service<PullRequestSessions>() },
        draftStore = { service<DraftStore>() },
        linkFormatter = { LinkFormatter.getInstance() },
        navigator = { project.serviceOrNull<ReviewNavigator>() },
        gateway = {
            OutwardGateway(
                permissions = AgentPermissionSettings.getInstance().stateFlow,
                publisher = { project.service<DraftPublisher>() },
                drafts = { service<DraftStore>() },
                prompt = DialogOutwardPrompt(project),
                notifier = ProjectOutwardNotifier(project, scope),
                agentMade = { AgentMadeItems.getInstanceOrNull() },
                runner = { PullRequestActionRunner.getInstanceOrNull(project) },
                listRefresh = { project.serviceOrNull<PullRequestListService>()?.refresh() },
                offers = { ServerOffers.of(AccountServers.of(it)) },
            )
        },
        serverOf = AccountServers::of,
    )

    override val tools: List<AgentToolDefinition> get() = core.tools

    override val allowedToolNames: StateFlow<Set<String>> get() = core.allowedToolNames

    override suspend fun call(name: String, project: Project, arguments: JsonObject, caller: AgentToolCaller): AgentToolResult =
        core.call(name, project, arguments, caller)
}
