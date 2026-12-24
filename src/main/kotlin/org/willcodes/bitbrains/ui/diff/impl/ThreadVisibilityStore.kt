package org.willcodes.bitbrains.ui.diff.impl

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
import org.willcodes.bitbrains.ui.diff.ThreadVisibility

/**
 * How the panel of threads above a file's diff is laid out: [folded] to its header line (as it starts, until the user
 * unfolds it), and [height], the height in unscaled pixels the user dragged it to (null until they do), always within
 * [MIN_HEIGHT] and [MAX_HEIGHT].
 */
internal data class TopPanelLayout(val folded: Boolean = true, val height: Int? = null) {
    init {
        require(height == null || height in MIN_HEIGHT..MAX_HEIGHT) { "The panel's height is within its bounds" }
    }

    companion object {
        /** The least height the panel can be dragged to, unscaled. */
        const val MIN_HEIGHT: Int = 60

        /** The most height the panel can be dragged to, unscaled. */
        const val MAX_HEIGHT: Int = 800

        /** [height] brought within the bounds. */
        fun bounded(height: Int): Int = height.coerceIn(MIN_HEIGHT, MAX_HEIGHT)
    }
}

/** Where the diff remembers which threads it shows and how the panel of threads above a file's diff is laid out. */
internal interface ThreadVisibilityStore {
    val visibility: StateFlow<ThreadVisibility>

    fun set(visibility: ThreadVisibility)

    /** Whether outdated threads are listed above a file's diff. */
    val showOutdated: StateFlow<Boolean>

    fun setShowOutdated(show: Boolean)

    val topPanel: StateFlow<TopPanelLayout>

    fun setTopPanel(layout: TopPanelLayout)

    /** Remembers everything in memory only. */
    class InMemory(initial: ThreadVisibility = ThreadVisibility.ALL) : ThreadVisibilityStore {
        private val state = MutableStateFlow(initial)
        private val outdated = MutableStateFlow(true)
        private val panel = MutableStateFlow(TopPanelLayout())
        override val visibility: StateFlow<ThreadVisibility> = state.asStateFlow()
        override val showOutdated: StateFlow<Boolean> = outdated.asStateFlow()
        override val topPanel: StateFlow<TopPanelLayout> = panel.asStateFlow()

        override fun set(visibility: ThreadVisibility) {
            state.value = visibility
        }

        override fun setShowOutdated(show: Boolean) {
            outdated.value = show
        }

        override fun setTopPanel(layout: TopPanelLayout) {
            panel.value = layout
        }
    }
}

/**
 * The thread visibility, the outdated threads choice and the layout of the panel above a file's diff for every pull
 * request diff of a project, kept in the project's workspace file. A project service.
 */
@Service(Service.Level.PROJECT)
@State(name = "BitBrainsDiffThreads", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class ProjectThreadVisibilityStore : ThreadVisibilityStore, PersistentStateComponent<ProjectThreadVisibilityStore.Stored> {
    /** The stored form: the visibility's name, the outdated choice, and the panel's fold state and height (0 for none). */
    class Stored {
        var visibility: String = ThreadVisibility.ALL.name
        var showOutdated: Boolean = true
        var topPanelFolded: Boolean = true
        var topPanelHeight: Int = 0
    }

    private val state = MutableStateFlow(ThreadVisibility.ALL)
    private val outdated = MutableStateFlow(true)
    private val panel = MutableStateFlow(TopPanelLayout())

    override val visibility: StateFlow<ThreadVisibility> = state.asStateFlow()
    override val showOutdated: StateFlow<Boolean> = outdated.asStateFlow()
    override val topPanel: StateFlow<TopPanelLayout> = panel.asStateFlow()

    override fun set(visibility: ThreadVisibility) {
        state.value = visibility
    }

    override fun setShowOutdated(show: Boolean) {
        outdated.value = show
    }

    override fun setTopPanel(layout: TopPanelLayout) {
        panel.value = layout
    }

    override fun getState(): Stored = Stored().also {
        it.visibility = state.value.name
        it.showOutdated = outdated.value
        it.topPanelFolded = panel.value.folded
        it.topPanelHeight = panel.value.height ?: 0
    }

    override fun loadState(stored: Stored) {
        state.value = ThreadVisibility.entries.firstOrNull { it.name == stored.visibility } ?: ThreadVisibility.ALL
        outdated.value = stored.showOutdated
        panel.value = TopPanelLayout(stored.topPanelFolded, stored.topPanelHeight.takeIf { it > 0 }?.let(TopPanelLayout::bounded))
    }

    companion object {
        fun getInstance(project: Project): ProjectThreadVisibilityStore = project.service()
    }
}
