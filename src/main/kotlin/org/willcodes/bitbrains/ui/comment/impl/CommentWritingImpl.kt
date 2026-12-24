package org.willcodes.bitbrains.ui.comment.impl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.CommentAction
import org.willcodes.bitbrains.ui.comment.CommentActionState
import org.willcodes.bitbrains.ui.comment.CommentEditorViewModel
import org.willcodes.bitbrains.ui.comment.CommentMarker
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentViewModel
import org.willcodes.bitbrains.ui.comment.CommentWriting
import org.willcodes.bitbrains.ui.comment.EditableMarkdown
import org.willcodes.bitbrains.ui.comment.EditorKey
import org.willcodes.bitbrains.ui.comment.EditorPurpose
import org.willcodes.bitbrains.ui.comment.EditorStatus
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.core.drafts.AnchorStatus
import org.willcodes.bitbrains.ui.comment.OpenEdits
import org.willcodes.bitbrains.ui.comment.Suggestions
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.ui.comment.TextBeforeEdit
import org.willcodes.bitbrains.ui.comment.WritingPeople
import org.willcodes.bitbrains.ui.comment.SessionAccess
import org.willcodes.bitbrains.ui.comment.SubmitChoices
import org.willcodes.bitbrains.ui.comment.SubmitMode
import org.willcodes.bitbrains.ui.comment.UiCommentBundle
import org.willcodes.bitbrains.ui.comment.WriteOutcome
import org.willcodes.bitbrains.ui.comment.WrittenKind
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * [CommentWriting] for the pull request [key], reading and writing through [access] (the session its views show now).
 * Editors and writes run in [scope], which outlives any one view. [drafts] and [publisher] are looked up when used;
 * [newAsDrafts] reads the setting each time an editor opens.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CommentWritingImpl(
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
) : CommentWriting {
    private val session: PullRequestSession get() = access.session.value

    override val currentUser: StateFlow<User?> =
        access.session.flatMapLatest { it.currentUser }.stateIn(scope, SharingStarted.Eagerly, session.currentUser.value)

    override val draftsByDefault: Boolean get() = newAsDrafts()

    override val blockedReason: StateFlow<String?> =
        access.session.flatMapLatest { s -> s.details.map { state -> state.lastValue?.let(::closedReason) } }
            .stateIn(scope, SharingStarted.Eagerly, session.details.value.lastValue?.let(::closedReason))

    private val mutableEditors = MutableStateFlow<Map<EditorKey, CommentEditorViewModel>>(emptyMap())
    override val editors: StateFlow<Map<EditorKey, CommentEditorViewModel>> = mutableEditors.asStateFlow()

    private val mutablePosted = MutableStateFlow<Map<EntityId, CommentAnchor>>(emptyMap())
    override val posted: StateFlow<Map<EntityId, CommentAnchor>> = mutablePosted.asStateFlow()

    private val mutableOrphaned = MutableStateFlow<Set<EditorKey>>(emptySet())
    override val orphaned: StateFlow<Set<EditorKey>> = mutableOrphaned.asStateFlow()

    private val runningCount = AtomicInteger()
    private val mutableRunning = MutableStateFlow(false)
    override val running: StateFlow<Boolean> = mutableRunning.asStateFlow()

    private val actionStates = ConcurrentHashMap<EntityId, MutableStateFlow<CommentActionState>>()
    private val lastActions = ConcurrentHashMap<EntityId, CommentAction>()

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion { edits.endAll(this) }
        // An edit whose comment or draft is gone (deleted, published or discarded elsewhere) can no longer be saved: it
        // closes when nothing was changed, and is kept where the user can see it otherwise.
        scope.launch {
            access.session.flatMapLatest { it.comments }.collect { state ->
                val items = (state as? LoadingState.Loaded)?.value ?: return@collect
                forgetTaskFailures(items)
                val present = items.filterNot { (it as? ReviewComment.Published)?.comment?.deleted == true }.mapTo(HashSet()) { it.entityId }
                editors.value.forEach { (editorKey, editor) ->
                    when {
                        editorKey !is EditorKey.Edit || editor.status.value is EditorStatus.Sending || editor.closed.value -> Unit
                        editorKey.comment in present -> mutableOrphaned.update { it - editorKey }
                        editor.wouldLoseText -> mutableOrphaned.update { it + editorKey }
                        else -> editor.close()
                    }
                }
            }
        }
    }

    private val pullRequest: PullRequest? get() = session.details.value.lastValue

    private val isOpen: Boolean get() = pullRequest?.state == PullRequestState.OPEN

    private fun mentions(): MentionDirectory = MentionDirectory.of(people.known())

    // ---- permissions -----------------------------------------------------------------------------------------------

    private fun isOwn(comment: CommentViewModel): Boolean {
        val me = currentUser.value ?: return false
        val author = comment.author ?: return false
        return uuidKey(author.uuid) == uuidKey(me.uuid)
    }

    private fun isPending(comment: CommentViewModel): Boolean = CommentMarker.BitbucketDraft in comment.markers

    private fun isBeingEdited(id: EntityId): Boolean = edits.isOpen(key, id)

    override fun beingEdited(item: EntityId): Flow<Boolean> = edits.open(key, item)

    override fun canReply(thread: CommentThreadViewModel): Boolean =
        isOpen && thread.root.id is EntityId.Comment && !isPending(thread.root)

    override fun canEdit(comment: CommentViewModel): Boolean = when (comment.id) {
        is EntityId.Draft -> isOpen
        is EntityId.Comment -> isOpen && isOwn(comment) && !comment.isDeleted && !isPending(comment)
        else -> false
    }

    override fun canDelete(comment: CommentViewModel): Boolean = !isBeingEdited(comment.id) && when (comment.id) {
        is EntityId.Draft -> true
        is EntityId.Comment -> isOpen && isOwn(comment) && !comment.isDeleted
        else -> false
    }

    override val resolvesThreads: Boolean get() = session.capabilities.threadResolve

    override fun canResolve(thread: CommentThreadViewModel): Boolean =
        resolvesThreads && isOpen && thread.root.id is EntityId.Comment && !thread.root.isDeleted && !isPending(thread.root)

    override fun canPublish(comment: CommentViewModel): Boolean =
        comment.id is EntityId.Draft && isOpen && !isBeingEdited(comment.id) && comment.draft?.let { whyNotSend(it) } == null

    override fun whyNotPublish(comment: CommentViewModel): String? = when {
        canPublish(comment) -> null
        blockedReason.value != null -> blockedReason.value
        else -> comment.draft?.let { whyNotSend(it) } ?: UiCommentBundle.message("action.while.editing")
    }

    /** Why the user's triage decision on [draft] keeps it from being published: rejected, or an agent's not accepted; or null. */
    private fun markAgainst(draft: Draft): String? = when {
        draft.isWithheld -> UiCommentBundle.message("action.publish.rejected")
        draft.needsAcceptance -> UiCommentBundle.message("action.publish.not.accepted")
        else -> null
    }

    /** Why [draft] cannot be posted where it was written for: for its mark ([markAgainst]), or as the comment it replies to is gone from [comments]; or null. */
    private fun whyNotSend(draft: Draft, comments: List<ReviewComment>? = session.comments.value.lastValue): String? =
        markAgainst(draft) ?: UiCommentBundle.message("action.publish.comment.gone").takeIf { draft.isOnGoneComment(comments, session.commentsCutShort) }

    // ---- editors ---------------------------------------------------------------------------------------------------

    private fun newModes(): List<SubmitMode> = SubmitChoices.ofNew(newAsDrafts())

    private fun open(
        editorKey: EditorKey,
        purpose: EditorPurpose,
        initialText: String,
        modes: List<SubmitMode>,
        commentedLines: (() -> String?)? = null,
        names: Map<String, String> = emptyMap(),
        readLines: (suspend () -> String?)? = null,
        kind: WrittenKind = if (purpose == EditorPurpose.REPLY) WrittenKind.REPLY else WrittenKind.COMMENT,
        sendAsTask: (suspend (text: String, mode: SubmitMode?) -> WriteOutcome)? = null,
        asSaved: (String) -> String = { it },
        send: suspend (text: String, mode: SubmitMode?) -> WriteOutcome,
    ): CommentEditorViewModel = synchronized(mutableEditors) {
        mutableEditors.value[editorKey]?.takeIf { !it.closed.value }?.let { return it }
        lateinit var editor: CommentEditorViewModel
        // Ends with the editor.
        val following = scope.supervisedChildScope()
        val onClosed = {
            synchronized(mutableEditors) {
                if (mutableEditors.value[editorKey] === editor) {
                    mutableEditors.update { it - editorKey }
                    edits.end(this, editorKey)
                    mutableOrphaned.update { it - editorKey }
                }
            }
            following.cancel()
        }
        // Each editor runs in a scope of its own, ended when it closes.
        editor = CommentEditorViewModelImpl(
            scope, purpose, initialText, modes, if (editorKey is EditorKey.Edit) blockedReasonOf(editorKey, following) else blockedReason, mentions(), people.mentions(names),
            { text, mode -> counted { send(text, mode) } },
            onClosed,
            commentedLines = commentedLines,
            readCommentedLines = readLines,
            members = people::more,
            kind = kind,
            whyNotPostOf = ((editorKey as? EditorKey.Edit)?.comment as? EntityId.Draft)?.let { draft -> { text -> whyNotPostOf(draft, text.map(asSaved), following) } },
            sendAsTask = sendAsTask?.let { write -> { text, mode -> counted { write(text, mode) } } },
        )
        mutableEditors.update { it + (editorKey to editor) }
        (editorKey as? EditorKey.Edit)?.let { edits.begin(this, key, it.comment, editorKey) }
        editor
    }

    /** An editor of a new comment or reply over [write], which is also asked to write the text as a task where a task is a comment. */
    private fun openNew(
        editorKey: EditorKey,
        purpose: EditorPurpose,
        commentedLines: (() -> String?)? = null,
        write: suspend (text: String, mode: SubmitMode, asTask: Boolean) -> WriteOutcome,
    ): CommentEditorViewModel {
        val asTask: suspend (String, SubmitMode?) -> WriteOutcome = { text, mode -> write(text, mode ?: SubmitMode.POST, true) }
        return open(editorKey, purpose, "", newModes(), commentedLines, sendAsTask = asTask.takeIf { session.capabilities.tasksAreComments }) { text, mode ->
            write(text, mode ?: SubmitMode.POST, false)
        }
    }

    /** Why the editor [editorKey] of an item's text can send nothing now: the item is gone, or what holds for the pull request. */
    private fun blockedReasonOf(editorKey: EditorKey.Edit, following: CoroutineScope): StateFlow<String?> =
        combine(mutableOrphaned.map { editorKey in it }.distinctUntilChanged(), blockedReason) { gone, blocked ->
            if (gone) UiCommentBundle.message("editor.orphaned") else blocked
        }.stateIn(following, SharingStarted.Eagerly, blockedReason.value)

    /** Why the changed text of [draft] can be saved but not be posted now: the user rejected the draft, an agent wrote it and the user has not accepted it, the comment it replies to is gone, or [text] is not what the user accepted of an agent's draft. */
    private fun whyNotPostOf(draft: EntityId.Draft, text: Flow<String>, following: CoroutineScope): StateFlow<String?> {
        fun reason(items: List<ReviewComment>?, text: String?): String? =
            items.orEmpty().firstNotNullOfOrNull { (it as? ReviewComment.Drafted)?.draft?.takeIf { d -> d.entityId == draft } }
                ?.let { whyNotSend(it, items) ?: whyNotAnotherText(it, text) }
        return combine(access.session.flatMapLatest { it.comments }, text) { comments, now -> reason(comments.lastValue, now) }
            .stateIn(following, SharingStarted.Eagerly, reason(session.comments.value.lastValue, null))
    }

    /** Why [text] cannot be posted in the place of [draft]'s: saving it takes the acceptance back, and without it an agent's draft is not posted. */
    private fun whyNotAnotherText(draft: Draft, text: String?): String? =
        UiCommentBundle.message("write.agents.changed").takeIf { draft.isByAgent && text != null && draft.text != text }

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

    /** The drafts open in an edit editor with changed text, or being saved from one. */
    fun draftsBeingEdited(): Set<org.willcodes.bitbrains.core.model.DraftId> = editors.value.mapNotNullTo(HashSet()) { (editorKey, editor) ->
        val draft = (editorKey as? EditorKey.Edit)?.comment as? EntityId.Draft ?: return@mapNotNullTo null
        draft.draftId.takeIf { editor.wouldLoseText || editor.status.value is EditorStatus.Sending }
    }

    /** Runs [block] with the current session held. */
    private suspend fun withSession(block: suspend (PullRequestSession) -> WriteOutcome): WriteOutcome = access.withSession(block)

    override fun holdsText(): Boolean = editors.value.values.any { it.wouldLoseText || it.status.value is EditorStatus.Sending }

    override fun reply(thread: CommentThreadViewModel): CommentEditorViewModel {
        val root = thread.root.id
        return openNew(EditorKey.Reply(thread.id), EditorPurpose.REPLY) { text, mode, asTask ->
            val parent = root as? EntityId.Comment ?: return@openNew WriteOutcome.Failed(UiCommentBundle.message("write.reply.to.draft"))
            when (mode) {
                SubmitMode.POST -> withSession { s -> postReply(s, text, parent, asTask) }
                SubmitMode.DRAFT -> addDraft(NewDraft(key, DraftKind.COMMENT, text, DraftAuthor.User, parent = parent, asTask = asTask))
            }
        }
    }

    private suspend fun postReply(session: PullRequestSession, text: String, parent: EntityId.Comment, asTask: Boolean): WriteOutcome =
        when (val result = if (asTask) session.createTask(text, parent.commentId) else session.postComment(text, parentId = parent.commentId)) {
            is BitbucketResult.Success -> WriteOutcome.Done
            is BitbucketResult.Failure -> {
                if (result.error is BitbucketError.NotFound) refreshComments()
                failure(result.error, if (result.error is BitbucketError.NotFound) "write.reply.parent.gone" else null)
            }
        }

    /**
     * For a comment or draft on lines of the new code, a read of those lines as they are in the commit it was written
     * on (the one applying it checks against), for a suggestion; null for any other, and for one that is outdated, needs
     * placing again or whose commit is not known.
     */
    private fun commentedLinesOf(id: EntityId): (suspend () -> String?)? {
        val (anchor, revision) = session.comments.value.lastValue.orEmpty().firstNotNullOfOrNull { item ->
            when {
                item.entityId != id -> null
                item is ReviewComment.Published -> item.comment.takeIf { !it.outdated }?.let { it.anchor to it.sourceRevision }
                item is ReviewComment.Drafted -> item.draft.takeIf { it.anchorStatus != AnchorStatus.NEEDS_ATTENTION }?.let { it.anchor to it.baseCommit }
                else -> null
            }
        } ?: return null
        if (anchor == null || anchor.side != DiffSide.NEW || revision.isNullOrBlank()) return null
        return read@{
            val content = (session.fileContent(revision, anchor.path) as? BitbucketResult.Success)?.value as? FileContent.Text ?: return@read null
            Suggestions.linesOf(content.text, anchor.lines.start, anchor.lines.end)
        }
    }

    override fun edit(comment: CommentViewModel, inTriage: Boolean): CommentEditorViewModel {
        val id = comment.id
        // Layout Bitbucket's website keeps in the text is hidden while editing and kept when saved.
        val editable = EditableMarkdown.of(comment.body)
        // Mentions show by name while editing; the editor writes them back as they were before the layout is restored.
        val shown = people.hide(editable.text)
        val before = TextBeforeEdit(comment.body)
        val parent = comment.draft?.parent
        // The triage view publishes what it accepts by itself, so its editor only saves.
        val modes = if (id is EntityId.Draft && !inTriage) SubmitChoices.ofDraftEdit(newAsDrafts(), waits = parent is EntityId.Draft) else SubmitChoices.ofEdit()
        val kind = when {
            comment.draft?.asTask == true -> WrittenKind.TASK
            parent != null -> WrittenKind.REPLY
            else -> WrittenKind.COMMENT
        }
        return open(EditorKey.Edit(id, inTriage), EditorPurpose.EDIT, shown.text, modes, names = shown.names, readLines = commentedLinesOf(id), kind = kind, asSaved = editable::restore) { edited, mode ->
            val text = editable.restore(edited)
            when (id) {
                is EntityId.Comment -> withSession { s ->
                    when (val result = s.editComment(id.commentId, text, before.known)) {
                        is BitbucketResult.Success -> WriteOutcome.Done
                        is BitbucketResult.Failure -> {
                            val changedElsewhere = result.error is BitbucketError.NotFound || result.error is BitbucketError.Conflict
                            if (changedElsewhere) refreshComments()
                            val newer = before.changedTo(s, id.commentId, result.error)
                            if (newer != null) {
                                WriteOutcome.Failed(UiCommentBundle.message("write.edit.newer"), newer = newer)
                            } else {
                                failure(result.error, if (changedElsewhere) "write.edit.changed.elsewhere" else null)
                            }
                        }
                    }
                }
                is EntityId.Draft -> editDraft(id, text, inTriage, publish = mode == SubmitMode.POST)
                else -> WriteOutcome.Failed(UiCommentBundle.message("write.not.editable"))
            }
        }
    }

    /** Saves [text] as [draft]'s, and with [publish] posts it as saved; nothing is changed when it cannot be posted for its mark or its place, or would lose the acceptance it needs. */
    private suspend fun editDraft(draft: EntityId.Draft, text: String, inTriage: Boolean, publish: Boolean): WriteOutcome {
        // Its comment is on the server already and only has to be made a task: with the same text there is nothing to save.
        val now = if (publish) drafts().find(key.account, draft) else null
        now?.let { whyNotSend(it) ?: whyNotAnotherText(it, text) }?.let { return WriteOutcome.Failed(it) }
        val posted = now?.takeIf { it.postedComment != null && it.text == text }
        if (posted != null) return publishDraft(posted)
        return when (val result = if (inTriage) drafts().editInTriage(key.account, draft, text) else drafts().editDraft(key.account, draft, text)) {
            is DraftEditResult.Edited -> if (publish) publishDraft(result.draft) else WriteOutcome.Done
            is DraftEditResult.Refused -> WriteOutcome.Failed(result.reason)
        }
    }

    /** Publishes the draft shown as [shown], unless it changed since; when its comment was posted but could not be made a task, says it as such. */
    private suspend fun publishDraft(shown: Draft): WriteOutcome {
        val draft = shown.entityId
        val report = publisher().publishShown(key, listOf(shown))
        if (report.elsewhere.isNotEmpty()) onPostedElsewhere()
        return when (val result = report.drafts.firstOrNull()?.second) {
            is BitbucketResult.Success -> WriteOutcome.Done
            is BitbucketResult.Failure -> failure(result.error).let { failed ->
                if (drafts().find(key.account, draft)?.postedComment != null) taskFailed(failed) else failed.copy(message = report.failureOf(draft).after(failed.message))
            }
            null -> WriteOutcome.Failed(UiCommentBundle.message("write.not.editable"))
        }
    }

    override fun newGeneral(): CommentEditorViewModel =
        openNew(EditorKey.NewGeneral, EditorPurpose.NEW) { text, mode, asTask ->
            when (mode) {
                SubmitMode.POST -> withSession { s ->
                    when (val result = if (asTask) s.createTask(text) else s.postComment(text)) {
                        is BitbucketResult.Success -> WriteOutcome.Done
                        is BitbucketResult.Failure -> failure(result.error)
                    }
                }
                SubmitMode.DRAFT -> addDraft(NewDraft(key, DraftKind.COMMENT, text, DraftAuthor.User, asTask = asTask))
            }
        }

    override fun newInline(
        anchor: CommentAnchor,
        baseCommit: String,
        destination: String?,
        onDrafted: (EntityId.Draft) -> Unit,
        commentedLines: (() -> String?)?,
    ): CommentEditorViewModel =
        openNew(EditorKey.NewInline(anchor), EditorPurpose.NEW, commentedLines.takeIf { anchor.side == DiffSide.NEW }) { text, mode, asTask ->
            when (mode) {
                SubmitMode.POST -> withSession { s -> postInline(s, text, anchor, baseCommit, destination, asTask) }
                SubmitMode.DRAFT -> {
                    val draft = NewDraft(key, DraftKind.COMMENT, text, DraftAuthor.User, anchor = anchor, baseCommit = baseCommit, asTask = asTask)
                    addDraft(draft, onDrafted)
                }
            }
        }

    /**
     * Posts an inline comment only while the pull request still has the commits the user saw: Bitbucket puts its line
     * numbers on the current source commit (and the old side on the merge base with the current destination), so the
     * details are read again first. A task cannot be created on lines, so one [asTask] is posted and then made a task;
     * when only that fails the comment is written: it says so itself and offers to try it again, so nothing is posted twice.
     */
    private suspend fun postInline(session: PullRequestSession, text: String, anchor: CommentAnchor, baseCommit: String, destination: String?, asTask: Boolean): WriteOutcome {
        session.readAgain(setOf(SessionPart.DETAILS))
        val state = session.details.value
        val pr = state.lastValue
        if (state is LoadingState.Failed || pr == null) return WriteOutcome.Failed(UiCommentBundle.message("write.inline.unchecked"))
        val sourceMoved = !CommitHashes.sameCommit(pr.source.commitHash, baseCommit)
        val destinationMoved = anchor.side == DiffSide.OLD && (destination == null || !CommitHashes.sameCommit(pr.destination.commitHash, destination))
        if (sourceMoved || destinationMoved) return WriteOutcome.Failed(UiCommentBundle.message("write.inline.head.moved"))
        return when (val result = session.postComment(text, anchor)) {
            is BitbucketResult.Success -> {
                val posted = result.value.entityId
                mutablePosted.update { it + (posted to anchor) }
                if (asTask) {
                    val made = makeTask(session, posted)
                    if (made is WriteOutcome.Failed) {
                        lastActions[posted] = CommentAction.MakeTask(posted)
                        stateOf(posted).value = CommentActionState(failure = made)
                        // It may have become one meanwhile, in news that came before this.
                        forgetTaskFailures(session.comments.value.lastValue.orEmpty())
                    }
                }
                WriteOutcome.Done
            }
            is BitbucketResult.Failure -> failure(result.error)
        }
    }

    /** Makes the comment [posted] a task. It is written whatever happens here, so nothing but being cancelled leaves this as an exception. */
    private suspend fun makeTask(session: PullRequestSession, posted: EntityId): WriteOutcome {
        val comment = posted as? EntityId.Comment ?: return WriteOutcome.Failed(UiCommentBundle.message("write.not.editable"))
        return try {
            when (val result = session.setTask(comment.commentId, true)) {
                is BitbucketResult.Success -> WriteOutcome.Done
                is BitbucketResult.Failure -> taskFailed(failure(result.error))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            taskFailed(WriteOutcome.Failed(UiCommentBundle.message("editor.failed.unexpected"), e.javaClass.simpleName))
        }
    }

    /** Takes back that a comment could not be made a task from each of [items] that is one by now, however it became one. */
    private fun forgetTaskFailures(items: List<ReviewComment>) {
        for (item in items) {
            if ((item as? ReviewComment.Published)?.comment?.task == null || lastActions[item.entityId] !is CommentAction.MakeTask) continue
            stateOf(item.entityId).update { if (it.busy) it else CommentActionState.IDLE }
        }
    }

    override fun forgetPosted(ids: Set<EntityId>) {
        if (ids.any { it in mutablePosted.value }) mutablePosted.update { it - ids }
    }

    private suspend fun addDraft(draft: NewDraft, onDrafted: (EntityId.Draft) -> Unit = {}): WriteOutcome {
        val outcome = drafts().add(draft)
        if (outcome is DraftAddResult.Added) onDrafted(outcome.draft.entityId)
        return draftOutcome(outcome)
    }

    private fun draftOutcome(result: DraftAddResult): WriteOutcome = when (result) {
        is DraftAddResult.Added -> WriteOutcome.Done
        DraftAddResult.ParentNotFound -> WriteOutcome.Failed(UiCommentBundle.message("write.draft.parent.missing"))
        DraftAddResult.ParentNotAComment -> WriteOutcome.Failed(UiCommentBundle.message("write.draft.parent.missing"))
        is DraftAddResult.LimitReached -> WriteOutcome.Failed(result.reason)
        is DraftAddResult.StorageUnavailable -> WriteOutcome.Failed(result.reason)
        is DraftAddResult.OpenElsewhere -> WriteOutcome.Failed(result.reason)
    }

    // ---- one-step actions ------------------------------------------------------------------------------------------

    override fun actionState(target: EntityId): StateFlow<CommentActionState> = stateOf(target).asStateFlow()

    private fun stateOf(target: EntityId): MutableStateFlow<CommentActionState> =
        actionStates.getOrPut(target) { MutableStateFlow(CommentActionState.IDLE) }

    override fun delete(comment: CommentViewModel) {
        // Not while its text is being edited: what is open in the editor would be lost.
        if (!isBeingEdited(comment.id)) run(CommentAction.Delete(comment.id))
    }

    override fun resolve(thread: CommentThreadViewModel, resolved: Boolean) = run(CommentAction.Resolve(thread.id, resolved))

    override fun publish(comment: CommentViewModel) {
        // Not while its text is being edited: the stored text, not what is in the editor, would be posted.
        if (!isBeingEdited(comment.id)) comment.draft?.takeIf { whyNotSend(it) == null }?.let { run(CommentAction.Publish(comment.id, it)) }
    }

    override fun retry(target: EntityId, shown: Draft?) {
        val action = lastActions[target] ?: return
        if (stateOf(target).value.failure == null) return
        // As the first time: not while the draft's text is being edited.
        if (target is EntityId.Draft && (action is CommentAction.Publish || action is CommentAction.Delete) && isBeingEdited(target)) {
            stateOf(target).value = CommentActionState(failure = WriteOutcome.Failed(UiCommentBundle.message("action.while.editing")))
            return
        }
        val against = (action as? CommentAction.Publish)?.let { whyNotSend(shown ?: it.shown) }
        if (against != null) {
            stateOf(target).value = CommentActionState(failure = WriteOutcome.Failed(against))
            return
        }
        // What the user is looking at now, else what they were shown at first; never whatever the draft says by the time it runs.
        run(if (action is CommentAction.Publish && shown != null) CommentAction.Publish(target, shown) else action)
    }

    override fun dismiss(target: EntityId) {
        stateOf(target).update { if (it.busy) it else CommentActionState.IDLE }
    }

    private fun run(action: CommentAction) {
        val state = stateOf(action.target)
        // One action on an item at a time: a second click while one runs is ignored.
        synchronized(state) {
            if (state.value.busy) return
            state.value = CommentActionState(busy = true, running = action.operation)
        }
        lastActions[action.target] = action
        // Counted from the click, so the pull request's state is kept while the action has not even started.
        begin()
        scope.launch {
            val outcome = try {
                perform(action)
            } catch (e: CancellationException) {
                state.value = CommentActionState.IDLE
                throw e
            } catch (e: RuntimeException) {
                WriteOutcome.Failed(UiCommentBundle.message("editor.failed.unexpected"), e.javaClass.simpleName)
            } finally {
                end()
            }
            state.value = when (outcome) {
                WriteOutcome.Done -> CommentActionState.IDLE
                is WriteOutcome.Failed -> CommentActionState(failure = outcome)
            }
            if (action is CommentAction.MakeTask) forgetTaskFailures(session.comments.value.lastValue.orEmpty())
        }
    }

    /**
     * Why discarding the comment draft [draft] was refused: that it is being published, when the store tells; its draft
     * tasks, when it has any; otherwise the general reason.
     */
    private suspend fun discardRefusal(draft: EntityId.Draft): String {
        val store = drafts()
        val beingPublished = store.isBeingPublished(key.account, draft)
        val hasTasks = store.drafts(key).value.any { it.kind == DraftKind.TASK && it.parent == draft && !it.isPublished }
        return UiCommentBundle.message(
            when {
                beingPublished -> "write.discard.refused.publishing"
                hasTasks -> "write.discard.refused.tasks"
                else -> "write.discard.refused"
            },
        )
    }

    private suspend fun perform(action: CommentAction): WriteOutcome = when (action) {
        is CommentAction.Delete -> when (val target = action.target) {
            is EntityId.Comment -> withSession { s ->
                when (val result = s.deleteComment(target.commentId)) {
                    is BitbucketResult.Success -> WriteOutcome.Done
                    // Already deleted elsewhere: what the user wanted; the thread is read again to show it.
                    is BitbucketResult.Failure -> if (result.error is BitbucketError.NotFound) WriteOutcome.Done.also { refreshComments() } else failure(result.error)
                }
            }
            is EntityId.Draft ->
                if (drafts().discard(key.account, target)) WriteOutcome.Done else WriteOutcome.Failed(discardRefusal(target))
            else -> WriteOutcome.Failed(UiCommentBundle.message("write.not.editable"))
        }
        is CommentAction.Resolve -> {
            val root = action.target as? EntityId.Comment
            if (root == null) {
                WriteOutcome.Failed(UiCommentBundle.message("write.not.editable"))
            } else {
                withSession { s ->
                    val result = if (action.resolved) s.resolveThread(root.commentId) else s.reopenThread(root.commentId)
                    when (result) {
                        is BitbucketResult.Success -> WriteOutcome.Done
                        is BitbucketResult.Failure -> {
                            val error = result.error
                            // Resolved or reopened elsewhere meanwhile: the thread is read again and shows where it stands.
                            if (error is BitbucketError.Conflict || (!action.resolved && error is BitbucketError.NotFound)) {
                                refreshComments()
                                WriteOutcome.Done
                            } else {
                                failure(error)
                            }
                        }
                    }
                }
            }
        }
        is CommentAction.Publish -> publishDraft(action.shown)
        is CommentAction.MakeTask -> withSession { s -> makeTask(s, action.target) }
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private fun failure(error: BitbucketError, leadKey: String? = null): WriteOutcome.Failed {
        val base = WriteOutcome.of(error)
        return if (leadKey == null) base else base.copy(message = UiCommentBundle.message(leadKey) + " " + base.message)
    }

    /** [failed], the failure of a task added to a comment just written, said as such. */
    private fun taskFailed(failed: WriteOutcome.Failed): WriteOutcome.Failed =
        failed.copy(message = UiCommentBundle.message("write.task.failed", failed.message))

    /** Reads the comments again after a refused write; a read already under way may predate the change, so it reads once more. */
    private fun refreshComments() {
        scope.launch { session.readAgain(setOf(SessionPart.COMMENTS)) }
    }

    private fun closedReason(pr: PullRequest): String? = when (pr.state) {
        PullRequestState.OPEN -> null
        PullRequestState.MERGED -> UiCommentBundle.message("write.blocked.merged")
        PullRequestState.DECLINED -> UiCommentBundle.message("write.blocked.declined")
        PullRequestState.SUPERSEDED -> UiCommentBundle.message("write.blocked.superseded")
    }

    private companion object {
        fun uuidKey(uuid: String): String = uuid.trim().trim('{', '}').lowercase()
    }
}
