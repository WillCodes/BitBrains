package org.willcodes.bitbrains.core.agent

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.serviceOrNull
import org.willcodes.bitbrains.core.model.EntityId

/** Who made an item: an agent, named by its client when it gave a name. */
internal data class AgentMade(val clientName: String?)

/**
 * The items on Bitbucket that agents made through this IDE since it started (comments posted, drafts published), so
 * views can mark them as an agent's. An application service; it keeps a bounded number of the latest items.
 */
internal interface AgentMadeItems {
    /** Records that the agent [clientName] made [id]. */
    fun record(id: EntityId, clientName: String?)

    /** The agent that made [id], or null when no agent made it here. */
    fun madeBy(id: EntityId): AgentMade?

    companion object {
        /** The service, or null when it is not available (no application, or the component is not loaded). */
        fun getInstanceOrNull(): AgentMadeItems? = ApplicationManager.getApplication()?.serviceOrNull()
    }
}