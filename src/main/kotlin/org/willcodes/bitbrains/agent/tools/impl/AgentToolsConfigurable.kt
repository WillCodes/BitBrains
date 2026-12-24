package org.willcodes.bitbrains.agent.tools.impl

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import org.willcodes.bitbrains.agent.handoff.AgentConnection
import org.willcodes.bitbrains.agent.handoff.ReviewPromptSettings
import org.willcodes.bitbrains.agent.handoff.agentSettingsPage
import org.willcodes.bitbrains.agent.handoff.rowsGivingWay
import org.willcodes.bitbrains.agent.links.AccountServers
import org.willcodes.bitbrains.agent.tools.AgentToolsBundle
import org.willcodes.bitbrains.core.settings.AgentPermissionSettings
import org.willcodes.bitbrains.core.settings.AgentPermissionState
import org.willcodes.bitbrains.core.settings.ConfirmationMode
import org.willcodes.bitbrains.core.settings.OutwardTool
import org.willcodes.bitbrains.core.settings.OutwardToolPermission
import java.awt.Dimension

/**
 * The agent settings page, a child of the Bitbucket page: the switch for every AI feature, and below it, disabled but
 * in place with their values while that is off or the IDE's MCP Server plugin is not loaded (which the page then says), the
 * switch for the whole toolset, one switch per kind of tool, and under "Actions on Bitbucket" one switch per action
 * with how it is confirmed. Changes take effect on Apply; agents see the new tool list without reconnecting.
 */
internal class AgentToolsConfigurable internal constructor(private val mcpServerPresent: () -> Boolean) :
    BoundConfigurable(AgentToolsBundle.message("settings.title")) {
    constructor() : this(AgentConnection::isPossible)

    /** What the page shows; written to the settings on Apply. */
    private var shown: AgentPermissionState = AgentPermissionState()

    override fun createPanel(): DialogPanel = agentSettingsPage {
        shown = AgentPermissionSettings.getInstance().current
        lateinit var features: Cell<JBCheckBox>
        row {
            features = checkBox(bundleText("settings.ai.features"))
                .bindSelected({ shown.aiFeatures }, { shown = shown.copy(aiFeatures = it) })
                .tooltip("settings.ai.features")
                .comment(bundleText("settings.ai.features.comment"), MAX_LINE_LENGTH_WORD_WRAP)
        }
        if (mcpServerPresent()) {
            rowsRange { agentRows() }.enabledIf(features.selected)
        } else {
            row { text(bundleText("settings.mcp.disabled"), MAX_LINE_LENGTH_WORD_WRAP) }
            rowsRange { agentRows() }.enabled(false)
        }
    }

    /** Everything on the page that counts only while the AI features are on and agents can connect. */
    private fun Panel.agentRows() {
        lateinit var toolset: Cell<JBCheckBox>
        row {
            toolset = checkBox(bundleText("settings.toolset"))
                .bindSelected({ shown.toolsetEnabled }, { shown = shown.copy(toolsetEnabled = it) })
                .tooltip("settings.toolset")
        }
        indent {
            row {
                checkBox(bundleText("settings.read")).bindSelected({ shown.readTools }, { shown = shown.copy(readTools = it) }).tooltip("settings.read")
            }
            row {
                checkBox(bundleText("settings.draft")).bindSelected({ shown.draftTools }, { shown = shown.copy(draftTools = it) }).tooltip("settings.draft")
            }
            row {
                checkBox(bundleText("settings.navigation"))
                    .bindSelected({ shown.navigationTools }, { shown = shown.copy(navigationTools = it) })
                    .tooltip("settings.navigation")
            }
        }.enabledIf(toolset.selected)

        group(bundleText("settings.outward.title")) {
            row { comment(bundleText("settings.outward.warning"), MAX_LINE_LENGTH_WORD_WRAP) }
            rowsGivingWay {
                offeredTools().forEach { tool ->
                    row {
                        val key = labelKey(tool)
                        val enabled = checkBox(bundleText(key))
                            .bindSelected({ shown.permissionOf(tool).enabled }, { on -> setPermission(tool) { it.copy(enabled = on) } })
                            .tooltip(key)
                            // On a narrow page the names are cut off, not the choice beside them.
                            .resizableColumn()
                            .applyToComponent { minimumSize = Dimension(0, minimumSize.height) }
                        comboBox(ConfirmationMode.entries, textListCellRenderer { it?.let(::confirmationText).orEmpty() })
                            .label(bundleText("settings.outward.confirmation"))
                            .bindItem({ shown.permissionOf(tool).confirmation }, { mode -> setPermission(tool) { it.copy(confirmation = mode ?: ConfirmationMode.ASK_EVERY_TIME) } })
                            .enabledIf(enabled.selected)
                    }.layout(com.intellij.ui.dsl.builder.RowLayout.PARENT_GRID)
                }
            }
        }.enabledIf(toolset.selected)

        ReviewPromptSettings.addTo(this)
    }

    /** The tools the signed-in accounts' servers have a use for; a hidden one keeps its stored choice. */
    private fun offeredTools(): List<OutwardTool> {
        val offers = AccountServers.offeredNow()
        return OutwardTool.entries.filter { it != OutwardTool.RESOLVE_THREAD || offers.threadResolve }
    }

    private fun setPermission(tool: OutwardTool, change: (OutwardToolPermission) -> OutwardToolPermission) {
        shown = shown.copy(outwardTools = shown.outwardTools + (tool to change(shown.permissionOf(tool))))
    }

    override fun reset() {
        shown = AgentPermissionSettings.getInstance().current
        super.reset()
    }

    override fun apply() {
        super.apply()
        val chosen = shown
        AgentPermissionSettings.getInstance().update {
            it.copy(
                aiFeatures = chosen.aiFeatures,
                toolsetEnabled = chosen.toolsetEnabled,
                readTools = chosen.readTools,
                draftTools = chosen.draftTools,
                navigationTools = chosen.navigationTools,
                outwardTools = it.outwardTools + OutwardTool.entries.associateWith(chosen::permissionOf),
            )
        }
    }

    private fun bundleText(key: String): String = AgentToolsBundle.message(key)

    private fun confirmationText(mode: ConfirmationMode): String = bundleText(
        when (mode) {
            ConfirmationMode.ASK_EVERY_TIME -> "settings.confirm.ask"
            ConfirmationMode.DONT_ASK -> "settings.confirm.dont.ask"
        },
    )

    /** The full text as a tooltip, for when the window is too narrow to show it whole. */
    private fun Cell<JBCheckBox>.tooltip(key: String): Cell<JBCheckBox> = applyToComponent { toolTipText = bundleText(key) }

    companion object {
        fun labelKey(tool: OutwardTool): String = when (tool) {
            OutwardTool.PUBLISH_DRAFTS -> "settings.outward.publish.drafts"
            OutwardTool.POST_COMMENT -> "settings.outward.post.comment"
            OutwardTool.RESOLVE_THREAD -> "settings.outward.resolve.thread"
            OutwardTool.RESOLVE_TASK -> "settings.outward.resolve.task"
            OutwardTool.APPROVE -> "settings.outward.approve"
            OutwardTool.REQUEST_CHANGES -> "settings.outward.request.changes"
            OutwardTool.MERGE -> "settings.outward.merge"
            OutwardTool.DECLINE -> "settings.outward.decline"
        }
    }
}
