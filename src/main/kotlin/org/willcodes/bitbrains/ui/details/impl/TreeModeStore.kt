package org.willcodes.bitbrains.ui.details.impl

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
import org.willcodes.bitbrains.ui.details.TreeMode

/** Where the changed-files tree's layout is remembered. */
internal interface TreeModeStore {
    val mode: StateFlow<TreeMode>

    fun set(mode: TreeMode)

    /** Remembers the layout in memory only. */
    class InMemory(initial: TreeMode = TreeMode.GROUPED_BY_DIRECTORY) : TreeModeStore {
        private val state = MutableStateFlow(initial)
        override val mode: StateFlow<TreeMode> = state.asStateFlow()

        override fun set(mode: TreeMode) {
            state.value = mode
        }
    }
}

/** The changed-files tree's layout for every pull request of a project, kept in the project's workspace file. A project service. */
@Service(Service.Level.PROJECT)
@State(name = "BitBrainsChangedFilesTree", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class ProjectTreeModeStore : TreeModeStore, PersistentStateComponent<ProjectTreeModeStore.Stored> {
    /** The stored form: the layout's name. */
    class Stored {
        var mode: String = TreeMode.GROUPED_BY_DIRECTORY.name
    }

    private val state = MutableStateFlow(TreeMode.GROUPED_BY_DIRECTORY)

    override val mode: StateFlow<TreeMode> = state.asStateFlow()

    override fun set(mode: TreeMode) {
        state.value = mode
    }

    override fun getState(): Stored = Stored().also { it.mode = state.value.name }

    override fun loadState(stored: Stored) {
        state.value = TreeMode.entries.firstOrNull { it.name == stored.mode } ?: TreeMode.GROUPED_BY_DIRECTORY
    }

    companion object {
        fun getInstance(project: Project): ProjectTreeModeStore = project.service()
    }
}
