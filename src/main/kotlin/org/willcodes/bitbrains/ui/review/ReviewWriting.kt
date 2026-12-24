package org.willcodes.bitbrains.ui.review

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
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
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.settings.BitBrainsSettings
import org.willcodes.bitbrains.ui.comment.CommentWriting
import org.willcodes.bitbrains.ui.comment.EditorKey
import org.willcodes.bitbrains.ui.comment.OpenEdits
import org.willcodes.bitbrains.ui.comment.SessionAccess
import org.willcodes.bitbrains.ui.comment.impl.CommentWritingImpl
import org.willcodes.bitbrains.ui.review.impl.ReviewDraftsImpl
import org.willcodes.bitbrains.ui.tasks.TaskEditorKey
import org.willcodes.bitbrains.ui.tasks.TaskWriting
import org.willcodes.bitbrains.ui.tasks.TaskWritings

/** What every view of one pull request writes with: its comment editors and actions, and its drafts as a whole. */
internal class ReviewWriting(val comments: CommentWriting, val drafts: ReviewDrafts)

/**
 * The writing state of each pull request with a view open, shared by all its views (the timeline and every diff), and
 * kept while a view is rebuilt: open editors with their text, sends, one-step actions and publishing all run here,
 * not in a view, and go on when a view closes. A pull request's state is let go once no view holds it, no editor
 * holds text the user would lose, nothing is running (counted from the click) and the last result of publishing all
 * has been shown.
 */
internal interface ReviewWritings {
    /**
     * The writing state of [key], held for as long as [view] runs; [session] is the session the view shows, which
     * writing uses from then on (until another view or a newer session of the key takes over).
     */
    fun adopt(key: ReviewKey, view: CoroutineScope, session: PullRequestSession): ReviewWriting

    /** The writing state of [key] when one is held, or null. */
    fun find(key: ReviewKey): ReviewWriting?

    companion object {
        fun getInstance(project: Project): ReviewWritings = project.service<ProjectReviewWritings>()
    }
}

/** [ReviewWritings] of one project, with the application's drafts store, the project's publisher and the setting. */
@Service(Service.Level.PROJECT)
internal class ProjectReviewWritings(project: Project, scope: CoroutineScope) :
    ReviewWritings by ReviewWritingsCore(
        scope = scope,
        sessions = { project.service<PullRequestSessions>() },
        store = { service<DraftStore>() },
        publisher = { project.service<DraftPublisher>() },
        newAsDrafts = { BitBrainsSettings.getInstance().current.newCommentsAsDrafts },
        alsoBeingEdited = { key -> TaskWritings.getInstance(project).find(key)?.draftsBeingEdited().orEmpty() },
        alsoOpen = { key -> TaskWritings.getInstance(project).find(key)?.let(::openTaskDrafts).orEmpty() },
        edits = OpenEdits.getInstance(project),
        onPostedElsewhere = { tellPostedElsewhere(project) },
    )

/** Tells the user that a draft they published on its own is on another commit than the one they saw. */
internal fun tellPostedElsewhere(project: Project) {
    val told = PublishAllState.elsewhereText(1) ?: return
    NotificationGroupManager.getInstance().getNotificationGroup(REVIEW_NOTIFICATION_GROUP).createNotification(told, NotificationType.WARNING).notify(project)
}

/** The task drafts open in an editor of their text in [writing], changed or not. */
internal fun openTaskDrafts(writing: TaskWriting): Set<DraftId> =
    writing.editors.value.keys.mapNotNullTo(HashSet()) { ((it as? TaskEditorKey.Edit)?.task as? EntityId.Draft)?.draftId }

/**
 * [ReviewWritings] in [scope]; every dependency is looked up when used. [alsoBeingEdited] gives the drafts of a pull
 * request open in editors held elsewhere (as task editors), which publishing all leaves as they are, as it does
 * comment drafts being edited; [alsoOpen] gives every draft open in such an editor, changed or not, which discarding
 * several leaves as it is.
 */
internal class ReviewWritingsCore(
    private val scope: CoroutineScope,
    private val sessions: () -> PullRequestSessions,
    private val store: () -> DraftStore,
    private val publisher: () -> DraftPublisher,
    private val newAsDrafts: () -> Boolean,
    private val edits: OpenEdits = OpenEdits(),
    private val onPostedElsewhere: () -> Unit = {},
    private val alsoOpen: (ReviewKey) -> Set<DraftId> = { emptySet() },
    private val alsoBeingEdited: (ReviewKey) -> Set<DraftId> = { emptySet() },
) : ReviewWritings {
    /** The comment drafts open in an editor of their text, changed or not. */
    private fun CommentWritingImpl.draftsOpen(): Set<DraftId> =
        editors.value.keys.mapNotNullTo(HashSet()) { ((it as? EditorKey.Edit)?.comment as? EntityId.Draft)?.draftId }

    private inner class Held(val key: ReviewKey, val scope: CoroutineScope, initial: PullRequestSession) : SessionAccess {
        val current = MutableStateFlow(initial)
        override val session: StateFlow<PullRequestSession> = current.asStateFlow()
        var views = 0
        private val comments = CommentWritingImpl(scope, key, this, store, publisher, newAsDrafts, edits = edits, onPostedElsewhere = onPostedElsewhere)
        val writing = ReviewWriting(
            comments,
            ReviewDraftsImpl(scope, key, this, store, publisher, beingEdited = { comments.draftsBeingEdited() + alsoBeingEdited(key) }, opened = { comments.draftsOpen() + alsoOpen(key) }),
        )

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

        fun idle(): Boolean = views == 0 &&
            !writing.comments.running.value &&
            !writing.comments.holdsText() &&
            !writing.drafts.keepsState.value
    }

    private val held = HashMap<ReviewKey, Held>()

    override fun adopt(key: ReviewKey, view: CoroutineScope, session: PullRequestSession): ReviewWriting {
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

    override fun find(key: ReviewKey): ReviewWriting? = synchronized(held) { held[key]?.writing }

    private fun start(key: ReviewKey, session: PullRequestSession): Held {
        val entry = Held(key, scope.supervisedChildScope(), session)
        // A newer session of the key (as after signing in again) takes over; none open leaves the last one shown.
        entry.scope.launch {
            sessions().open.collect { open -> if (key in open) sessions().find(key)?.let { entry.current.value = it } }
        }
        entry.scope.launch {
            val comments = entry.writing.comments
            val drafts = entry.writing.drafts
            combine(comments.running, comments.editors, drafts.keepsState) { _, _, _ -> }.collect { releaseIfIdle(entry) }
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
