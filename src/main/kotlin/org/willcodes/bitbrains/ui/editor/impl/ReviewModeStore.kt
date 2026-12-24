package org.willcodes.bitbrains.ui.editor.impl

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

/** What review mode shows in the editor: every thread, only unresolved ones, or nothing at all (review mode off). */
internal enum class ReviewMode {
    ALL,
    UNRESOLVED,
    OFF,
    ;

    val isOn: Boolean get() = this != OFF

    /** The threads this mode shows, as the diff names them. */
    val visibility: ThreadVisibility
        get() = when (this) {
            ALL -> ThreadVisibility.ALL
            UNRESOLVED -> ThreadVisibility.UNRESOLVED
            OFF -> ThreadVisibility.HIDDEN
        }
}

/** Where review mode is remembered. */
internal interface ReviewModeStore {
    val mode: StateFlow<ReviewMode>

    fun set(mode: ReviewMode)

    /** Turns review mode off, or back on with what it showed when it was last on. */
    fun toggle() = set(if (mode.value.isOn) ReviewMode.OFF else lastOn())

    /** What review mode showed when it was last on. */
    fun lastOn(): ReviewMode

    /** Remembers in memory only. */
    class InMemory(initial: ReviewMode = ReviewMode.ALL) : ReviewModeStore {
        private val state = MutableStateFlow(initial)
        private var on = if (initial.isOn) initial else ReviewMode.ALL
        override val mode: StateFlow<ReviewMode> = state.asStateFlow()

        override fun set(mode: ReviewMode) {
            if (mode.isOn) on = mode
            state.value = mode
        }

        override fun lastOn(): ReviewMode = on
    }
}

/** Review mode for the editors of a project, kept in the project's workspace file; on (all threads) at first. A project service. */
@Service(Service.Level.PROJECT)
@State(name = "BitBrainsEditorReview", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class ProjectReviewModeStore : ReviewModeStore, PersistentStateComponent<ProjectReviewModeStore.Stored> {
    /** The stored form: the mode's name and what it showed when last on. */
    class Stored {
        var mode: String = ReviewMode.ALL.name
        var lastOn: String = ReviewMode.ALL.name
    }

    private val memory = ReviewModeStore.InMemory()

    override val mode: StateFlow<ReviewMode> get() = memory.mode

    override fun set(mode: ReviewMode) = memory.set(mode)

    override fun lastOn(): ReviewMode = memory.lastOn()

    override fun getState(): Stored = Stored().also {
        it.mode = memory.mode.value.name
        it.lastOn = memory.lastOn().name
    }

    override fun loadState(stored: Stored) {
        val lastOn = ReviewMode.entries.firstOrNull { it.name == stored.lastOn && it.isOn } ?: ReviewMode.ALL
        memory.set(lastOn)
        memory.set(ReviewMode.entries.firstOrNull { it.name == stored.mode } ?: ReviewMode.ALL)
    }

    companion object {
        fun getInstance(project: Project): ProjectReviewModeStore = project.service()
    }
}
