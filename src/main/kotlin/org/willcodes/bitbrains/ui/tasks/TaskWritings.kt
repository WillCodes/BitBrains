package org.willcodes.bitbrains.ui.tasks

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.drafts.DraftPublisher
import org.willcodes.bitbrains.core.drafts.DraftStore
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.settings.BitBrainsSettings
import org.willcodes.bitbrains.ui.comment.OpenEdits
import org.willcodes.bitbrains.ui.comment.SessionAccess
import org.willcodes.bitbrains.ui.review.tellPostedElsewhere
import org.willcodes.bitbrains.ui.tasks.impl.TaskWritingImpl

/**
 * The task writing state of each pull request with a view open, shared by all its views (the tasks panel and the
 * comment threads of the timeline and the diffs), and kept while a view is rebuilt: open editors with their text and
 * running writes live here, not in a view, and go on when a view closes. A pull request's state is let go once no view
 * holds it, no editor holds text the user would lose and nothing is running.
 */
internal interface TaskWritings {
    /**
     * The task writing of [key], held for as long as [view] runs; [session] is the session the view shows, which writing
     * uses from then on (until another view or a newer session of the key takes over).
     */
    fun adopt(key: ReviewKey, view: CoroutineScope, session: PullRequestSession): TaskWriting

    /** The task writing of [key] when one is held, or null. */
    fun find(key: ReviewKey): TaskWriting?

    companion object {
        fun getInstance(project: Project): TaskWritings = project.service<ProjectTaskWritings>()
    }
}

/** [TaskWritings] of one project, with the application's drafts store, the project's publisher and the setting. */
@Service(Service.Level.PROJECT)
internal class ProjectTaskWritings(project: Project, scope: CoroutineScope) :
    TaskWritings by TaskWritingsCore(
        scope = scope,
        sessions = { project.service<PullRequestSessions>() },
        store = { service<DraftStore>() },
        publisher = { project.service<DraftPublisher>() },
        newAsDrafts = { BitBrainsSettings.getInstance().current.newCommentsAsDrafts },
        edits = OpenEdits.getInstance(project),
        onPostedElsewhere = { tellPostedElsewhere(project) },
    )

/** [TaskWritings] in [scope]; every dependency is looked up when used. */
internal class TaskWritingsCore(
    private val scope: CoroutineScope,
    private val sessions: () -> PullRequestSessions,
    private val store: () -> DraftStore,
    private val publisher: () -> DraftPublisher,
    private val newAsDrafts: () -> Boolean,
    private val edits: OpenEdits = OpenEdits(),
    private val onPostedElsewhere: () -> Unit = {},
) : TaskWritings {
    private inner class Held(val key: ReviewKey, val scope: CoroutineScope, initial: PullRequestSession) : SessionAccess {
        val current = MutableStateFlow(initial)
        override val session: StateFlow<PullRequestSession> = current.asStateFlow()
        var views = 0
        val writing = TaskWritingImpl(scope, key, this, store, publisher, newAsDrafts, edits, onPostedElsewhere = onPostedElsewhere)

        override suspend fun <T> withSession(block: suspend (PullRequestSession) -> T): T {
            val registry = sessions()
            val open = registry.find(key)
            if (open != null) {
                // The key's open session, held through the registry so it stays open until the write ends.
                current.value = open
                return registry.withSession(key, block)
            }
            // None open (as after signing out): the last one shown, whose writes fail and keep the text.
            return block(current.value)
        }

        fun idle(): Boolean = views == 0 && !writing.running.value && !writing.holdsText()
    }

    private val held = HashMap<ReviewKey, Held>()

    override fun adopt(key: ReviewKey, view: CoroutineScope, session: PullRequestSession): TaskWriting {
        val entry = synchronized(held) {
            val entry = held.getOrPut(key) { start(key, session) }
            entry.views++
            entry.current.value = session
            entry
        }
        view.coroutineContext.job.invokeOnCompletion {
            synchronized(held) { entry.views-- }
            releaseIfIdle(entry)
        }
        return entry.writing
    }

    override fun find(key: ReviewKey): TaskWriting? = synchronized(held) { held[key]?.writing }

    private fun start(key: ReviewKey, session: PullRequestSession): Held {
        val entry = Held(key, scope.supervisedChildScope(), session)
        // A newer session of the key (as after signing in again) takes over; none open leaves the last one shown.
        entry.scope.launch {
            sessions().open.collect { open -> if (key in open) sessions().find(key)?.let { entry.current.value = it } }
        }
        entry.scope.launch {
            combine(entry.writing.running, entry.writing.editors) { _, _ -> }.collect { releaseIfIdle(entry) }
        }
        return entry
    }

    private fun releaseIfIdle(entry: Held) {
        synchronized(held) {
            if (held[entry.key] !== entry || !entry.idle()) return
            held.remove(entry.key)
        }
        entry.scope.cancel()
    }
}
