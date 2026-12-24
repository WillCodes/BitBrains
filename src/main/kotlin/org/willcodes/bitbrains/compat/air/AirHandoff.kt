package org.willcodes.bitbrains.compat.air

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.CustomizedDataContext
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project

/**
 * Opens Air's new-session prompt with prepared text.
 *
 * Air offers no public API for starting a session, so this reaches it only through its registered prompt action and
 * a data context carrying the text under the data key name Air reads. Air shows its prompt window with the text
 * filled in; the user chooses the agent there and sends it.
 *
 * Registered only by the descriptor that loads when Air is present, so callers obtain it with [getInstanceOrNull]
 * and treat `null` as "Air is not installed".
 */
internal class AirHandoff internal constructor(
    private val airEnabled: () -> Boolean,
    private val findAction: (String) -> AnAction?,
) {
    /**
     * The service as registered: it exists only while Air is loaded (its descriptor loads with Air), so Air counts as
     * present and the registered action decides.
     */
    constructor() : this(airEnabled = { true }, findAction = { ActionManager.getInstance().getAction(it) })

    /**
     * True when Air is installed, enabled, and its prompt action is registered. Air leaves the action unregistered
     * when AI features are switched off by licence or policy, so an enabled plugin alone is not enough.
     */
    fun isAvailable(): Boolean = airEnabled() && findAction(OPEN_PROMPT_ACTION_ID) != null

    /**
     * Opens Air's prompt for [project] with [prompt] as its text, replacing any draft in it; the user sends it. Must
     * be called on the UI thread. [parent] is the data context Air may take implicit context from (the current
     * editor or selection); the empty context gives it none. Returns false when Air is unavailable or its action
     * declined to run, in which case nothing was opened.
     */
    fun start(project: Project, prompt: String, parent: DataContext = DataContext.EMPTY_CONTEXT): Boolean {
        if (!isAvailable()) return false
        val action = findAction(OPEN_PROMPT_ACTION_ID) ?: return false
        val event = AnActionEvent.createEvent(action, promptDataContext(project, prompt, parent), null, PLACE, ActionUiKind.NONE, null)
        ActionUtil.updateAction(action, event)
        if (!event.presentation.isEnabled) return false
        return ActionUtil.performAction(action, event).isPerformed
    }

    companion object {
        const val AIR_PLUGIN_ID: String = "com.intellij.air"
        internal const val OPEN_PROMPT_ACTION_ID: String = "AgentPrompt.OpenGlobalPalette"
        internal const val INITIAL_TEXT_KEY_NAME: String = "AgentPrompt.initialText"
        internal const val PLACE: String = "BitBrains.AirHandoff"

        /** The data key Air reads its initial prompt text from; data keys are shared by name. */
        internal val INITIAL_TEXT: DataKey<String> = DataKey.create(INITIAL_TEXT_KEY_NAME)

        /** The service, or null when Air is not installed or not enabled (its descriptor did not load). */
        fun getInstanceOrNull(): AirHandoff? = ApplicationManager.getApplication()?.getService(AirHandoff::class.java)

        internal fun promptDataContext(project: Project, prompt: String, parent: DataContext): DataContext =
            CustomizedDataContext.withSnapshot(parent) { sink ->
                sink[CommonDataKeys.PROJECT] = project
                sink[INITIAL_TEXT] = prompt
            }
    }
}
