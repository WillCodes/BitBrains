package org.willcodes.bitbrains.agent.handoff.impl

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.components.serviceOrNull
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import org.willcodes.bitbrains.agent.links.AccountServers
import org.willcodes.bitbrains.agent.handoff.AgentConnection
import org.willcodes.bitbrains.agent.handoff.AgentHandoffBundle
import org.willcodes.bitbrains.agent.handoff.ReviewPrompt
import org.willcodes.bitbrains.compat.air.AirHandoff
import org.willcodes.bitbrains.core.data.PullRequestListService
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.settings.AgentPermissionSettings
import org.willcodes.bitbrains.core.settings.AgentPermissionState
import java.awt.datatransfer.StringSelection

/**
 * The pull request an action is about, as every view showing a pull request provides it. Data keys are shared by
 * name, so this is the same key the views fill.
 */
internal val REVIEW_KEY: DataKey<ReviewKey> = DataKey.create("BitBrains.ReviewKey")

/** A [repository] on a [server], read with an [account]; repositories on two servers can have the same name. */
internal data class HandoffTarget(val account: AccountId, val server: ServerAddress, val repository: RepoRef)

/** Why the agent could do nothing with a review request now; each reason says how to change that. */
internal enum class HandoffBlock(val reasonKey: String) {
    /** The agent toolset is switched off in the settings. */
    TOOLSET_OFF("action.disabled.toolset.off"),

    /** Reading pull requests is not allowed in the settings. */
    READ_OFF("action.disabled.read.off"),

    /**
     * The pull request is not of the repository the project's pull request list shows, the only one the tools read:
     * the agent would read another pull request with the same number.
     */
    OTHER_REPOSITORY("action.disabled.other.repository"),

    /**
     * The pull request list uses another account, and the tools use the list's: the agent would read with the wrong
     * account, on another server perhaps, and its drafts would not show where the review was asked for.
     */
    OTHER_ACCOUNT("action.disabled.other.account"),
    ;

    companion object {
        /**
         * What stops an agent's review of a pull request in [wanted], or null when an agent can read it. [target] is
         * what the project's pull request list shows, or null when it shows nothing.
         */
        fun of(permissions: AgentPermissionState, wanted: HandoffTarget, target: HandoffTarget?): HandoffBlock? = when {
            !permissions.toolsetEnabled -> TOOLSET_OFF
            !permissions.readTools -> READ_OFF
            wanted.server != target?.server || wanted.repository != target.repository -> OTHER_REPOSITORY
            wanted.account != target.account -> OTHER_ACCOUNT
            else -> null
        }
    }
}

/** How a review request reached the agent. */
internal enum class HandoffRoute {
    /** Air's prompt opened with the request filled in. */
    AIR,

    /** The request was copied to the clipboard, and the user told where to paste it. */
    CLIPBOARD,
}

/** What the action uses from the IDE. */
internal interface HandoffEnvironment {
    fun mcpServerPresent(): Boolean

    fun permissions(): AgentPermissionState

    /** What the pull request list of [project] shows, or null when it shows nothing. */
    fun target(project: Project): HandoffTarget?

    /** True when Air is present and its prompt can be opened. */
    fun airAvailable(): Boolean

    /** Opens Air's prompt with [prompt]; false when nothing was opened. */
    fun startInAir(project: Project, prompt: String): Boolean

    /** The review request for [pr] on [server]. */
    fun prompt(pr: PrId, server: ServerAddress): String

    /** The server the account is on; Bitbucket Cloud when it is not signed in any more. */
    fun serverOf(account: AccountId): ServerAddress

    fun copyToClipboard(text: String)

    /** Tells the user the request for [pr] was copied and where to paste it. */
    fun notifyCopied(project: Project, pr: PrId)
}

/**
 * The IDE's own: whether the descriptors of the optional plugins loaded, the settings, Air through its bridge, the
 * clipboard and a notification.
 */
internal object IdeHandoffEnvironment : HandoffEnvironment {
    private const val NOTIFICATION_GROUP = "BitBrains Agent Review"

    override fun mcpServerPresent(): Boolean = AgentConnection.isPossible()

    override fun permissions(): AgentPermissionState = AgentPermissionSettings.getInstance().current

    override fun target(project: Project): HandoffTarget? =
        project.serviceOrNull<PullRequestListService>()?.target?.value?.let { HandoffTarget(it.account, serverOf(it.account), it.repository) }

    override fun airAvailable(): Boolean = AirHandoff.getInstanceOrNull()?.isAvailable() == true

    override fun startInAir(project: Project, prompt: String): Boolean = AirHandoff.getInstanceOrNull()?.start(project, prompt) == true

    override fun prompt(pr: PrId, server: ServerAddress): String = ReviewPrompt.build(pr, server)

    override fun serverOf(account: AccountId): ServerAddress = AccountServers.of(account)

    override fun copyToClipboard(text: String) {
        CopyPasteManager.getInstance().setContents(StringSelection(text))
    }

    override fun notifyCopied(project: Project, pr: PrId) {
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification(
                AgentHandoffBundle.message("notification.copied.title"),
                AgentHandoffBundle.message("notification.copied.content", pr.number.toString()),
                NotificationType.INFORMATION,
            )
            .notify(project)
    }
}

/**
 * "Review with Agent" on a pull request: hands an AI agent a request to review it with the BitBrains tools. When
 * Air's prompt can be opened, it opens with the request filled in and the user picks the agent and sends it;
 * otherwise the request is copied to the clipboard and a notification says where to paste it. Nothing is sent to
 * Bitbucket. Disabled, with the reason and how to change it, while no agent could read the pull request; hidden while
 * the AI features are off or the MCP Server plugin is not loaded: both ways the request asks the agent to use the
 * BitBrains tools, which it reaches only through that plugin.
 */
internal class ReviewWithAgentAction internal constructor(private val environment: HandoffEnvironment) : DumbAwareAction() {
    constructor() : this(IdeHandoffEnvironment)

    init {
        templatePresentation.icon = AllIcons.Toolwindows.ToolWindowAskAI
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val key = e.getData(REVIEW_KEY)
        if (project == null || key == null || !offered()) {
            e.presentation.isEnabledAndVisible = false
            return
        }
        e.presentation.isVisible = true
        val block = blockOf(project, key)
        e.presentation.isEnabled = block == null
        e.presentation.description = AgentHandoffBundle.message(
            block?.reasonKey ?: if (environment.airAvailable()) "action.description.air" else "action.description.clipboard",
        )
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val key = e.getData(REVIEW_KEY) ?: return
        handOff(project, key)
    }

    /** Hands the review request for [key] to an agent; null when no agent could read it or the action is not offered, so nothing was done. */
    fun handOff(project: Project, key: ReviewKey): HandoffRoute? {
        if (!offered() || blockOf(project, key) != null) return null
        val prompt = environment.prompt(key.pr, environment.serverOf(key.account))
        if (environment.airAvailable() && openedInAir(project, prompt)) return HandoffRoute.AIR
        environment.copyToClipboard(prompt)
        environment.notifyCopied(project, key.pr)
        return HandoffRoute.CLIPBOARD
    }

    /** Whether the action has a place in the IDE at all: the AI features are on and agents can connect. */
    private fun offered(): Boolean = environment.permissions().aiFeatures && environment.mcpServerPresent()

    private fun blockOf(project: Project, key: ReviewKey): HandoffBlock? {
        val wanted = HandoffTarget(key.account, environment.serverOf(key.account), key.pr.repo)
        return HandoffBlock.of(environment.permissions(), wanted, environment.target(project))
    }

    /** Air is reached through an action of another plugin; if that fails, the clipboard route still works. */
    private fun openedInAir(project: Project, prompt: String): Boolean = try {
        environment.startInAir(project, prompt)
    } catch (e: Exception) {
        if (e is ControlFlowException) throw e
        LOG.warn("Opening the agent prompt failed: ${e.javaClass.name}")
        false
    }

    private companion object {
        val LOG: Logger = Logger.getInstance("bitbrains.agent.handoff")
    }
}
