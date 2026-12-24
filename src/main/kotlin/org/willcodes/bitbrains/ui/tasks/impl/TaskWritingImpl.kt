package org.willcodes.bitbrains.ui.tasks.impl

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.isOnGoneComment
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftAddResult
import org.willcodes.bitbrains.core.drafts.DraftAuthor
import org.willcodes.bitbrains.core.drafts.DraftEditResult
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.drafts.DraftPublisher
import org.willcodes.bitbrains.core.drafts.DraftStore
import org.willcodes.bitbrains.core.drafts.NewDraft
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.OpenEdits
import org.willcodes.bitbrains.ui.comment.SessionAccess
import org.willcodes.bitbrains.ui.comment.SubmitChoices
import org.willcodes.bitbrains.ui.comment.SubmitMode
import org.willcodes.bitbrains.ui.comment.TextBeforeEdit
import org.willcodes.bitbrains.ui.comment.WritingPeople
import org.willcodes.bitbrains.ui.tasks.TaskActionState
import org.willcodes.bitbrains.ui.tasks.TaskEditorKey
import org.willcodes.bitbrains.ui.tasks.TaskEditorViewModel
import org.willcodes.bitbrains.ui.tasks.TaskOperation
import org.willcodes.bitbrains.ui.tasks.TaskOutcome
import org.willcodes.bitbrains.ui.tasks.TaskRow
import org.willcodes.bitbrains.ui.tasks.TaskTarget
import org.willcodes.bitbrains.ui.tasks.TaskWriting
import org.willcodes.bitbrains.ui.tasks.TasksLoad
import org.willcodes.bitbrains.ui.tasks.UiTasksBundle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * [TaskWriting] for the pull request [key], reading and writing through [access] (the session its views show now).
 * Editors and writes run in [scope], which outlives any one view. [drafts] and [publisher] are looked up when used;
 * [newAsDrafts] reads the setting each time an editor opens.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class TaskWritingImpl(
    private val scope: CoroutineScope,
    override val key: ReviewKey,
    private val access: SessionAccess,
    private val drafts: () -> DraftStore,
    private val publisher: () -> DraftPublisher,
    private val newAsDrafts: () -> Boolean,
    private val edits: OpenEdits = OpenEdits(),
    /** The people mentions are completed from. */
    private val people: WritingPeople = WritingPeople(key, { access.session.value }),
    /** Told when a draft published here ended up on another commit than the one the user saw. */
    private val onPostedElsewhere: () -> Unit = {},
) : TaskWriting {
    override val session: StateFlow<PullRequestSession> get() = access.session

    private val current: PullRequestSession get() = access.session.value

    override val currentUser: StateFlow<User?> =
        access.session.flatMapLatest { it.currentUser }.stateIn(scope, SharingStarted.Eagerly, current.currentUser.value)

    override val blockedReason: StateFlow<String?> =
        access.session.flatMapLatest { s -> s.details.map { state -> state.lastValue?.let(::closedReason) } }
            .stateIn(scope, SharingStarted.Eagerly, current.details.value.lastValue?.let(::closedReason))

    /** The published comments being made a task (true) or a plain comment again (false) now. */
    private val converting = MutableStateFlow<Map<EntityId, Boolean>>(emptyMap())

    override val tasks: StateFlow<List<TaskRow>> =
        // Read from the session itself, not from what the flows carried: a conversion that has just ended is left out here
        // only together with the answer the session already shows.
        access.session.flatMapLatest { s -> combine(s.tasks, s.comments, converting) { _, _, _ -> rowsOf(s) } }
            .stateIn(scope, SharingStarted.Eagerly, rowsOf(current))

    /** The rows of [session]'s tasks, with the comments being made tasks, or plain comments again, as they will be. */
    private fun rowsOf(session: PullRequestSession): List<TaskRow> {
        val under = converting.value
        val comments = session.comments.value.lastValue.orEmpty()
        val rows = TaskRows.rows(session.tasks.value.lastValue.orEmpty(), session.comments.value.lastValue, session.commentsCutShort)
        if (under.isEmpty()) return rows
        val kept = rows.filterNot { row -> (row.id as? EntityId.Task)?.let { under[EntityId.Comment(it.pr, it.taskId)] } == false }
        val present = kept.mapTo(HashSet()) { it.id }
        val added = comments.mapNotNull { item ->
            val comment = (item as? ReviewComment.Published)?.comment ?: return@mapNotNull null
            if (under[item.entityId] != true || EntityId.Task(comment.pullRequest, comment.id) in present) return@mapNotNull null
            TaskRow(
                EntityId.Task(comment.pullRequest, comment.id), comment.content.raw, resolved = false, comment.author, comment.createdOn,
                attachedTo = comment.parentId?.let { EntityId.Comment(comment.pullRequest, it) },
            )
        }
        val published = kept.filterNot { it.isDraft } + added
        return published.sortedBy { it.createdAt } + kept.filter { it.isDraft }
    }

    override val load: StateFlow<TasksLoad> =
        access.session.flatMapLatest { s -> s.tasks.map(::loadOf) }.stateIn(scope, SharingStarted.Eagerly, loadOf(current.tasks.value))

    private val mutableEditors = MutableStateFlow<Map<TaskEditorKey, TaskEditorViewModel>>(emptyMap())
    override val editors: StateFlow<Map<TaskEditorKey, TaskEditorViewModel>> = mutableEditors.asStateFlow()

    private val runningCount = AtomicInteger()
    private val mutableRunning = MutableStateFlow(false)
    override val running: StateFlow<Boolean> = mutableRunning.asStateFlow()

    private val actionStates = ConcurrentHashMap<EntityId, MutableStateFlow<TaskActionState>>()
    private val lastActions = ConcurrentHashMap<EntityId, TaskAction>()

    private val mutableOrphaned = MutableStateFlow<Set<TaskEditorKey>>(emptySet())
    override val orphaned: StateFlow<Set<TaskEditorKey>> = mutableOrphaned.asStateFlow()

    /** New-task editors on a comment draft whose published comment is being looked up. */
    private val following = ConcurrentHashMap.newKeySet<TaskEditorKey>()

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion { edits.endAll(this) }
        // An edit whose task is gone (deleted, published or discarded elsewhere, or made a plain comment again) can no
        // longer be saved: it closes when nothing was changed, and is kept where the user can see it otherwise. Only a
        // loaded list tells: a session that has not read the tasks yet (as after signing in again) shows none of them.
        scope.launch {
            access.session.flatMapLatest { s -> combine(s.tasks, s.comments, converting) { _, _, _ -> s } }.collect { s ->
                if (s.tasks.value !is LoadingState.Loaded) return@collect
                // A comment being made a task counts as one, though the server does not list it yet.
                val present = rowsOf(s).mapTo(HashSet()) { it.id }
                editors.value.forEach { (editorKey, editor) ->
                    if (editorKey is TaskEditorKey.Edit) if (editorKey.task in present) found(editorKey) else gone(editorKey, editor)
                }
            }
        }
        // A new task on a comment follows the comment: from a published comment draft to the comment it became; when the
        // comment is gone, a blank editor closes and one with text is kept where the user can see it.
        scope.launch {
            access.session.flatMapLatest { it.comments }.collect { state ->
                val items = (state as? LoadingState.Loaded)?.value ?: return@collect
                followComments(items)
            }
        }
    }

    private fun followComments(items: List<ReviewComment>) {
        val comments = items.mapNotNullTo(HashSet()) { item -> (item as? ReviewComment.Published)?.comment?.takeIf { !it.deleted }?.let { item.entityId } }
        val commentDrafts = items.mapNotNullTo(HashSet()) { item -> (item as? ReviewComment.Drafted)?.entityId }
        editors.value.forEach { (editorKey, editor) ->
            val target = ((editorKey as? TaskEditorKey.New)?.target as? TaskTarget.OnComment)?.comment ?: return@forEach
            when (target) {
                is EntityId.Comment -> if (target in comments) found(editorKey) else gone(editorKey, editor)
                is EntityId.Draft -> when {
                    target in commentDrafts -> found(editorKey)
                    following.add(editorKey) -> scope.launch {
                        try {
                            when (val became = drafts().resolve(key.account, target)) {
                                is EntityId.Comment -> withContext(uiContext()) { moveTo(editorKey, editor, became) }
                                // Still a draft: the list was read before the drafts were merged into it.
                                is EntityId.Draft -> found(editorKey)
                                else -> gone(editorKey, editor)
                            }
                        } finally {
                            following.remove(editorKey)
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    private fun found(editorKey: TaskEditorKey) {
        mutableOrphaned.update { it - editorKey }
    }

    private fun gone(editorKey: TaskEditorKey, editor: TaskEditorViewModel) {
        if ((editor as TaskEditorViewModelImpl).isSending || editor.closed.value) return
        if (editor.wouldLoseText) mutableOrphaned.update { it + editorKey } else editor.close()
    }

    /**
     * Moves the new-task editor [editor] of a published comment draft to the comment [comment] it became, with its text.
     * Runs on the UI thread, where typing changes the text, so nothing typed between the copy and the close is lost.
     */
    private fun moveTo(editorKey: TaskEditorKey, editor: TaskEditorViewModel, comment: EntityId.Comment) {
        if ((editor as TaskEditorViewModelImpl).isSending || editor.closed.value) return
        val target = TaskTarget.OnComment(comment)
        if (TaskEditorKey.New(target) in editors.value) {
            // The comment has its own new task open already: this one is kept apart rather than merged into it.
            gone(editorKey, editor)
            return
        }
        val moved = newTask(target)
        (moved as TaskEditorViewModelImpl).mentions.takeNamesOf(editor.mentions)
        moved.text.value = editor.text.value
        mutableOrphaned.update { it - editorKey }
        editor.close()
    }

    override val draftsByDefault: Boolean get() = newAsDrafts()

    private val pullRequest: PullRequest? get() = current.details.value.lastValue

    private val isOpen: Boolean get() = pullRequest?.state == PullRequestState.OPEN

    override fun ensureLoaded() {
        current.load(setOf(SessionPart.TASKS, SessionPart.COMMENTS))
    }

    override fun reload() {
        scope.launch { current.refresh(setOf(SessionPart.TASKS), bypassCache = true) }
    }

    // ---- permissions -----------------------------------------------------------------------------------------------

    private fun isOwn(task: TaskRow): Boolean {
        val me = currentUser.value ?: return false
        val author = task.author ?: return false
        return uuidKey(author.uuid) == uuidKey(me.uuid)
    }

    /** What an editor of [id] edits: where a task is a comment, that comment. */
    private fun edited(id: EntityId): EntityId = if (id is EntityId.Task && tasksAreComments) EntityId.Comment(id.pr, id.taskId) else id

    override fun isBeingEdited(item: EntityId): Boolean = edits.isOpen(key, edited(item))

    override fun beingEdited(item: EntityId): Flow<Boolean> = edits.open(key, edited(item))

    override fun canCreate(target: TaskTarget): Boolean = isOpen

    override fun canEdit(task: TaskRow): Boolean = isOpen && when (task.id) {
        is EntityId.Draft -> true
        is EntityId.Task -> isOwn(task) && !task.pending && !isConverting(task.id)
        else -> false
    }

    override fun canDelete(task: TaskRow): Boolean = !isBeingEdited(task.id) && when (task.id) {
        is EntityId.Draft -> true
        is EntityId.Task -> isOpen && isOwn(task) && !isConverting(task.id)
        else -> false
    }

    override fun canToggle(task: TaskRow): Boolean = isOpen && task.id is EntityId.Task && !task.pending && !isConverting(task.id)

    /** True until the server has answered whether the comment shown as [task] is one: there is nothing to change yet. */
    private fun isConverting(task: EntityId.Task): Boolean = EntityId.Comment(task.pr, task.taskId) in converting.value

    override fun canPublish(task: TaskRow): Boolean = whyNotPublish(task) == null

    override fun whyNotPublish(task: TaskRow): String? = when {
        task.id !is EntityId.Draft -> UiTasksBundle.message("write.not.a.draft")
        blockedReason.value != null -> blockedReason.value
        !isOpen -> UiTasksBundle.message("write.not.loaded")
        isBeingEdited(task.id) -> UiTasksBundle.message("action.while.editing")
        else -> task.draft?.let { whyNotSend(it) } ?: UiTasksBundle.message("action.publish.comment.first").takeIf { task.attachedTo is EntityId.Draft }
    }

    /** Why the user's triage decision on [draft] keeps it from being published: rejected, or an agent's not accepted; or null. */
    private fun markAgainst(draft: Draft): String? = when {
        draft.isWithheld -> UiTasksBundle.message("action.publish.rejected")
        draft.needsAcceptance -> UiTasksBundle.message("action.publish.not.accepted")
        else -> null
    }

    /** Why [draft] cannot be posted where it was written for: for its mark ([markAgainst]), or as the comment it belongs to is gone; or null. */
    private fun whyNotSend(draft: Draft): String? =
        markAgainst(draft) ?: UiTasksBundle.message("action.publish.comment.gone").takeIf { draft.isOnGoneComment(current.comments.value.lastValue, current.commentsCutShort) }

    // ---- editors ---------------------------------------------------------------------------------------------------

    private fun newModes(): List<SubmitMode> = SubmitChoices.ofNew(newAsDrafts())

    private fun open(
        editorKey: TaskEditorKey,
        initialText: String,
        modes: List<SubmitMode>,
        names: Map<String, String> = emptyMap(),
        send: suspend (String, SubmitMode?) -> TaskOutcome,
    ): TaskEditorViewModel = synchronized(mutableEditors) {
        mutableEditors.value[editorKey]?.takeIf { !it.closed.value }?.let { return it }
        lateinit var editor: TaskEditorViewModel
        // Ends with the editor.
        val following = scope.supervisedChildScope()
        val onClosed = {
            following.cancel()
            synchronized(mutableEditors) {
                if (mutableEditors.value[editorKey] === editor) {
                    mutableEditors.update { it - editorKey }
                    edits.end(this, editorKey)
                }
                if (editorKey !in mutableEditors.value) mutableOrphaned.update { it - editorKey }
            }
        }
        editor = TaskEditorViewModelImpl(
            scope, editorKey, initialText, modes, blockedReason, { text, mode -> counted { send(text, mode) } }, onClosed, people.mentions(names), people::more,
            whyNotPostOf = ((editorKey as? TaskEditorKey.Edit)?.task as? EntityId.Draft)?.let { draft -> { text -> whyNotPostOf(draft, text, following) } },
        )
        mutableEditors.update { it + (editorKey to editor) }
        (editorKey as? TaskEditorKey.Edit)?.let { edits.begin(this, key, edited(it.task), editorKey) }
        editor
    }

    /** Why the changed text of [draft] can be saved but not be posted now: the user rejected the draft, an agent wrote it and the user has not accepted it, the comment it belongs to is gone, or [text] is not what the user accepted of an agent's draft. */
    private fun whyNotPostOf(draft: EntityId.Draft, text: Flow<String>, following: CoroutineScope): StateFlow<String?> {
        fun reason(rows: List<TaskRow>, text: String?): String? =
            rows.firstOrNull { it.id == draft }?.draft?.let { whyNotSend(it) ?: whyNotAnotherText(it, text) }
        return combine(tasks, text, ::reason).stateIn(following, SharingStarted.Eagerly, reason(tasks.value, null))
    }

    /** Why [text] cannot be posted in the place of [draft]'s: saving it takes the acceptance back, and without it an agent's draft is not posted. */
    private fun whyNotAnotherText(draft: Draft, text: String?): String? =
        UiTasksBundle.message("write.agents.changed").takeIf { draft.isByAgent && text != null && draft.text != text }

    override fun draftsBeingEdited(): Set<DraftId> = editors.value.mapNotNullTo(HashSet()) { (editorKey, editor) ->
        val draft = (editorKey as? TaskEditorKey.Edit)?.task as? EntityId.Draft ?: return@mapNotNullTo null
        draft.draftId.takeIf { editor.wouldLoseText || (editor as TaskEditorViewModelImpl).isSending }
    }

    override fun holdsText(): Boolean = editors.value.values.any { it.wouldLoseText || (it as TaskEditorViewModelImpl).isSending }

    override fun newTask(target: TaskTarget): TaskEditorViewModel {
        // A task on a comment draft can only wait as a draft with it, to be published after it.
        val onDraft = (target as? TaskTarget.OnComment)?.comment is EntityId.Draft
        val editorKey = TaskEditorKey.New(target)
        return open(editorKey, "", if (onDraft) SubmitChoices.ofNewOnDraft() else newModes()) { text, mode ->
            // Its comment is gone: there is nothing left to attach it to, as a task or as a draft.
            if (editorKey in mutableOrphaned.value) return@open TaskOutcome.Failed(UiTasksBundle.message("write.comment.gone"))
            when (mode ?: SubmitMode.POST) {
                SubmitMode.POST -> create(text, target)
                SubmitMode.DRAFT -> {
                    val parent = (target as? TaskTarget.OnComment)?.comment
                    draftOutcome(drafts().add(NewDraft(key, DraftKind.TASK, text, DraftAuthor.User, parent = parent)))
                }
            }
        }
    }

    private suspend fun create(text: String, target: TaskTarget): TaskOutcome {
        val comment = when (target) {
            TaskTarget.PullRequest -> null
            is TaskTarget.OnComment -> when (val id = target.comment) {
                is EntityId.Comment -> id.commentId
                // A comment draft must be published first; its tasks can wait as drafts with it.
                else -> return TaskOutcome.Failed(UiTasksBundle.message("write.comment.is.draft"))
            }
        }
        return access.withSession { s ->
            when (val result = s.createTask(text, comment)) {
                is BitbucketResult.Success -> TaskOutcome.Done
                is BitbucketResult.Failure -> {
                    val gone = comment != null && result.error is BitbucketError.NotFound
                    if (gone) readAgain(SessionPart.COMMENTS, SessionPart.TASKS)
                    TaskOutcome.of(result.error, if (gone) UiTasksBundle.message("write.comment.gone") else null)
                }
            }
        }
    }

    override fun edit(task: TaskRow, inTriage: Boolean): TaskEditorViewModel {
        val id = task.id
        val before = TextBeforeEdit(task.text)
        // Mentions show by name while editing, as in a comment.
        val shown = people.hide(task.text)
        // The triage view publishes what it accepts by itself, so its editor only saves.
        val modes = if (id is EntityId.Draft && !inTriage) SubmitChoices.ofDraftEdit(newAsDrafts(), waits = task.attachedTo is EntityId.Draft) else SubmitChoices.ofEdit()
        val editorKey = TaskEditorKey.Edit(id, inTriage)
        return open(editorKey, shown.text, modes, shown.names) { text, mode ->
            if (editorKey in mutableOrphaned.value) return@open TaskOutcome.Failed(UiTasksBundle.message("write.task.gone"))
            when (id) {
                is EntityId.Task -> access.withSession { s ->
                    when (val result = s.editTask(id.taskId, text, before.known)) {
                        is BitbucketResult.Success -> TaskOutcome.Done
                        is BitbucketResult.Failure -> {
                            val elsewhere = result.error is BitbucketError.NotFound || result.error is BitbucketError.Conflict
                            if (elsewhere) readAgain(SessionPart.TASKS)
                            val newer = before.changedTo(s, id.taskId, result.error)
                            if (newer != null) {
                                TaskOutcome.Failed(UiTasksBundle.message("write.newer"), newer = newer)
                            } else {
                                TaskOutcome.of(result.error, if (elsewhere) UiTasksBundle.message("write.changed.elsewhere") else null)
                            }
                        }
                    }
                }
                is EntityId.Draft -> editDraft(id, text, inTriage, publish = mode == SubmitMode.POST)
                else -> TaskOutcome.Failed(UiTasksBundle.message("write.not.a.task"))
            }
        }
    }

    /** Saves [text] as [draft]'s, and with [publish] posts it as saved; nothing is changed when it cannot be posted for its mark or its place, or would lose the acceptance it needs. */
    private suspend fun editDraft(draft: EntityId.Draft, text: String, inTriage: Boolean, publish: Boolean): TaskOutcome {
        val now = if (publish) drafts().find(key.account, draft) else null
        now?.let { whyNotSend(it) ?: whyNotAnotherText(it, text) }?.let { return TaskOutcome.Failed(it) }
        return when (val result = if (inTriage) drafts().editInTriage(key.account, draft, text) else drafts().editDraft(key.account, draft, text)) {
            is DraftEditResult.Edited -> if (publish) publishDraft(result.draft) else TaskOutcome.Done
            is DraftEditResult.Refused -> editOutcome(result)
        }
    }

    private fun editOutcome(result: DraftEditResult): TaskOutcome = when (result) {
        is DraftEditResult.Edited -> TaskOutcome.Done
        is DraftEditResult.Refused -> TaskOutcome.Failed(result.reason)
    }

    /** Publishes the draft shown as [shown], unless it changed since; a comment posted but not made a task is said as such. */
    private suspend fun publishDraft(shown: Draft): TaskOutcome {
        val report = publisher().publishShown(key, listOf(shown))
        if (report.elsewhere.isNotEmpty()) onPostedElsewhere()
        return when (val result = report.drafts.firstOrNull()?.second) {
            is BitbucketResult.Success -> TaskOutcome.Done
            is BitbucketResult.Failure ->
                if (drafts().find(key.account, shown.entityId)?.postedComment != null) TaskOutcome.of(result.error, UiTasksBundle.message("write.posted.not.task"))
                else TaskOutcome.of(result.error).let { it.copy(message = report.failureOf(shown.entityId).after(it.message)) }
            null -> TaskOutcome.Failed(UiTasksBundle.message("write.not.a.draft"))
        }
    }

    private fun draftOutcome(result: DraftAddResult): TaskOutcome = when (result) {
        is DraftAddResult.Added -> TaskOutcome.Done
        DraftAddResult.ParentNotFound, DraftAddResult.ParentNotAComment -> TaskOutcome.Failed(UiTasksBundle.message("write.draft.parent.missing"))
        is DraftAddResult.LimitReached -> TaskOutcome.Failed(result.reason)
        is DraftAddResult.StorageUnavailable -> TaskOutcome.Failed(result.reason)
        is DraftAddResult.OpenElsewhere -> TaskOutcome.Failed(result.reason)
    }

    // ---- one-step actions ------------------------------------------------------------------------------------------

    private sealed interface TaskAction {
        val target: EntityId

        val operation: TaskOperation

        data class Resolve(override val target: EntityId, val resolved: Boolean) : TaskAction {
            override val operation: TaskOperation get() = TaskOperation.TOGGLE
        }

        data class Delete(override val target: EntityId) : TaskAction {
            override val operation: TaskOperation get() = TaskOperation.DELETE
        }

        /** Publishes the draft [target] as it was shown, [shown], and only while it still says that. */
        data class Publish(override val target: EntityId, val shown: Draft) : TaskAction {
            override val operation: TaskOperation get() = TaskOperation.PUBLISH
        }

        data class Convert(override val target: EntityId, val task: Boolean) : TaskAction {
            override val operation: TaskOperation get() = TaskOperation.CONVERT
        }
    }

    override fun convert(comment: EntityId, task: Boolean) {
        // Not while its text is being edited: its row, and the editor in it, may go.
        if (tasksAreComments && isOpen && !isBeingEdited(comment)) run(TaskAction.Convert(comment, task))
    }

    override fun actionState(task: EntityId): StateFlow<TaskActionState> = stateOf(task).asStateFlow()

    private fun stateOf(target: EntityId): MutableStateFlow<TaskActionState> =
        actionStates.getOrPut(target) { MutableStateFlow(TaskActionState.IDLE) }

    override fun setResolved(task: TaskRow, resolved: Boolean) {
        if (canToggle(task)) run(TaskAction.Resolve(task.id, resolved))
    }

    override fun delete(task: TaskRow) {
        // Not while its text is being edited: what is open in the editor would be lost.
        if (canDelete(task)) run(TaskAction.Delete(task.id))
    }

    override fun publish(task: TaskRow) {
        if (canPublish(task)) task.draft?.let { run(TaskAction.Publish(task.id, it)) }
    }

    override fun retry(task: EntityId, shown: Draft?) {
        val action = lastActions[task] ?: return
        if (stateOf(task).value.failure == null) return
        // As the first time: not while its text is being edited.
        if ((task is EntityId.Draft || tasksAreComments) && action !is TaskAction.Resolve && isBeingEdited(task)) {
            stateOf(task).value = TaskActionState(failure = TaskOutcome.Failed(UiTasksBundle.message("action.while.editing")))
            return
        }
        val against = (action as? TaskAction.Publish)?.let { whyNotSend(shown ?: it.shown) }
        if (against != null) {
            stateOf(task).value = TaskActionState(failure = TaskOutcome.Failed(against))
            return
        }
        // What the user is looking at now, else what they were shown at first; never whatever the draft says by the time it runs.
        run(if (action is TaskAction.Publish && shown != null) TaskAction.Publish(task, shown) else action)
    }

    override fun dismiss(task: EntityId) {
        stateOf(task).update { if (it.busy) it else TaskActionState.IDLE }
    }

    private fun run(action: TaskAction) {
        val state = stateOf(action.target)
        // One action on a task at a time: a second click while one runs is ignored.
        synchronized(state) {
            if (state.value.busy) return
            state.value = TaskActionState(busy = true, running = action.operation)
        }
        // Shown as done at once; the session's own list takes over when the server has answered.
        val converted = (action as? TaskAction.Convert)?.takeIf { it.target is EntityId.Comment }
        converted?.let { converting.update { all -> all + (it.target to it.task) } }
        lastActions[action.target] = action
        begin()
        scope.launch {
            val outcome = try {
                perform(action)
            } catch (e: CancellationException) {
                state.value = TaskActionState.IDLE
                throw e
            } catch (e: RuntimeException) {
                TaskOutcome.Failed(UiTasksBundle.message("write.failed.unexpected"), e.javaClass.simpleName)
            } finally {
                converted?.let { converting.update { all -> all - it.target } }
                end()
            }
            state.value = when (outcome) {
                TaskOutcome.Done -> TaskActionState.IDLE
                is TaskOutcome.Failed -> TaskActionState(failure = outcome)
            }
        }
    }

    private suspend fun perform(action: TaskAction): TaskOutcome = when (action) {
        is TaskAction.Convert -> when (val target = action.target) {
            is EntityId.Comment -> access.withSession { s ->
                when (val result = s.setTask(target.commentId, action.task)) {
                    is BitbucketResult.Success -> TaskOutcome.Done
                    is BitbucketResult.Failure -> {
                        val gone = result.error is BitbucketError.NotFound
                        if (gone || result.error is BitbucketError.Conflict) readAgain(SessionPart.TASKS, SessionPart.COMMENTS)
                        TaskOutcome.of(result.error, if (gone) UiTasksBundle.message("write.convert.gone") else null)
                    }
                }
            }
            is EntityId.Draft -> editOutcome(drafts().setAsTask(key.account, target, action.task))
            else -> TaskOutcome.Failed(UiTasksBundle.message("write.not.a.task"))
        }
        is TaskAction.Resolve -> {
            val task = action.target as? EntityId.Task ?: return TaskOutcome.Failed(UiTasksBundle.message("write.not.a.task"))
            access.withSession { s ->
                val result = if (action.resolved) s.resolveTask(task.taskId) else s.reopenTask(task.taskId)
                when (result) {
                    is BitbucketResult.Success -> TaskOutcome.Done
                    is BitbucketResult.Failure -> when (result.error) {
                        is BitbucketError.Conflict -> if (tasksAreComments) {
                            // Changed elsewhere just before, so this did not happen: said once the task shows as it is now.
                            s.readAgain(setOf(SessionPart.TASKS))
                            TaskOutcome.Failed(UiTasksBundle.message(if (action.resolved) "write.resolve.stale" else "write.reopen.stale"))
                        } else {
                            // Already so elsewhere: the tasks are read again and show where it stands.
                            TaskOutcome.Done.also { readAgain(SessionPart.TASKS) }
                        }
                        is BitbucketError.NotFound -> TaskOutcome.of(result.error, UiTasksBundle.message("write.task.gone")).also { readAgain(SessionPart.TASKS) }
                        else -> TaskOutcome.of(result.error)
                    }
                }
            }
        }
        is TaskAction.Delete -> when (val target = action.target) {
            is EntityId.Task -> access.withSession { s ->
                when (val result = s.deleteTask(target.taskId)) {
                    is BitbucketResult.Success -> TaskOutcome.Done
                    // Already deleted elsewhere: what the user wanted; the tasks are read again to show it.
                    is BitbucketResult.Failure ->
                        if (result.error is BitbucketError.NotFound) TaskOutcome.Done.also { readAgain(SessionPart.TASKS) } else TaskOutcome.of(result.error)
                }
            }
            is EntityId.Draft ->
                if (drafts().discard(key.account, target)) TaskOutcome.Done else TaskOutcome.Failed(UiTasksBundle.message("write.discard.refused"))
            else -> TaskOutcome.Failed(UiTasksBundle.message("write.not.a.task"))
        }
        is TaskAction.Publish -> publishDraft(action.shown)
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private fun begin() {
        mutableRunning.value = runningCount.incrementAndGet() > 0
    }

    private fun end() {
        mutableRunning.value = runningCount.decrementAndGet() > 0
    }

    private suspend fun <T> counted(block: suspend () -> T): T {
        begin()
        try {
            return block()
        } finally {
            end()
        }
    }

    /**
     * Reads [parts] again after Bitbucket said they changed. A load already running may have read before the change,
     * so it reads once more rather than being joined as it is.
     */
    private fun readAgain(vararg parts: SessionPart) {
        scope.launch { current.readAgain(parts.toSet()) }
    }

    private fun loadOf(state: LoadingState<*>): TasksLoad = TasksLoad(
        loading = state is LoadingState.Loading,
        loaded = state !is LoadingState.Loading || state.lastValue != null,
        failure = (state as? LoadingState.Failed)?.let { TaskOutcome.of(it.error) },
    )

    private fun closedReason(pr: PullRequest): String? = when (pr.state) {
        PullRequestState.OPEN -> null
        PullRequestState.MERGED -> UiTasksBundle.message("write.blocked.merged")
        PullRequestState.DECLINED -> UiTasksBundle.message("write.blocked.declined")
        PullRequestState.SUPERSEDED -> UiTasksBundle.message("write.blocked.superseded")
    }

    private companion object {
        /** The UI thread, whatever dialogs are open; where no application runs, wherever the caller is. */
        fun uiContext(): CoroutineContext =
            if (ApplicationManager.getApplication() == null) EmptyCoroutineContext else Dispatchers.EDT + ModalityState.any().asContextElement()

        fun uuidKey(uuid: String): String = uuid.trim().trim('{', '}').lowercase()
    }
}
