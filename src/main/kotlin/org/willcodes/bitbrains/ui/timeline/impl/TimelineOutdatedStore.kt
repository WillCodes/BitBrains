package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Where the timeline remembers whether it shows outdated threads. */
internal interface TimelineOutdatedStore {
    val showOutdated: StateFlow<Boolean>

    fun set(show: Boolean)

    /** Remembers the choice in memory only. */
    class InMemory(initial: Boolean = true) : TimelineOutdatedStore {
        private val state = MutableStateFlow(initial)
        override val showOutdated: StateFlow<Boolean> = state.asStateFlow()

        override fun set(show: Boolean) {
            state.value = show
        }
    }
}

/** Whether the timelines of a project show outdated threads, kept in the project's workspace file. A project service. */
@Service(Service.Level.PROJECT)
@State(name = "BitBrainsTimelineThreads", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class ProjectTimelineOutdatedStore : TimelineOutdatedStore, PersistentStateComponent<ProjectTimelineOutdatedStore.Stored> {
    /** The stored form. */
    class Stored {
        var showOutdated: Boolean = true
    }

    private val state = MutableStateFlow(true)

    override val showOutdated: StateFlow<Boolean> = state.asStateFlow()

    override fun set(show: Boolean) {
        state.value = show
    }

    override fun getState(): Stored = Stored().also { it.showOutdated = state.value }

    override fun loadState(stored: Stored) {
        state.value = stored.showOutdated
    }

    companion object {
        fun getInstance(project: Project): ProjectTimelineOutdatedStore = project.service()
    }
}
