package org.willcodes.bitbrains.ui.comment.impl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import org.willcodes.bitbrains.core.data.supervisedChildScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.CommentEditorViewModel
import org.willcodes.bitbrains.ui.comment.EditorPurpose
import org.willcodes.bitbrains.ui.comment.EditorStatus
import org.willcodes.bitbrains.ui.comment.EditorMentions
import org.willcodes.bitbrains.ui.comment.MentionCompletion
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.MentionSource
import org.willcodes.bitbrains.ui.comment.SubmitMode
import org.willcodes.bitbrains.ui.comment.Suggestions
import org.willcodes.bitbrains.ui.comment.UiCommentBundle
import org.willcodes.bitbrains.ui.comment.WriteOutcome
import org.willcodes.bitbrains.ui.comment.WrittenKind

/**
 * A comment editor over [send], which writes the text the given way and says how it went, and [sendAsTask], which writes
 * it as a task instead, where that is offered. Sending runs in a child of
 * [parentScope], ended when the editor closes;
 * [onClosed] runs once when the editor closes. Mentions are completed from [completion].
 */
internal class CommentEditorViewModelImpl(
    parentScope: CoroutineScope,
    override val purpose: EditorPurpose,
    private val initialText: String,
    override val modes: List<SubmitMode>,
    override val blockedReason: StateFlow<String?>,
    override val mentions: MentionDirectory,
    private val completion: EditorMentions,
    private val send: suspend (text: String, mode: SubmitMode?) -> WriteOutcome,
    private val onClosed: () -> Unit = {},
    /** The text of the lines a new comment is on, when it is on the new side of a file: what a suggestion replaces. */
    private val commentedLines: (() -> String?)? = null,
    /** Reads more people mentions are completed from (the workspace's members), once, while the editor is open. */
    private val members: (suspend () -> List<User>)? = null,
    /** Reads the commented lines, once, while the editor is open, when [commentedLines] cannot give them at once. */
    private val readCommentedLines: (suspend () -> String?)? = null,
    override val kind: WrittenKind = if (purpose == EditorPurpose.REPLY) WrittenKind.REPLY else WrittenKind.COMMENT,
    /** Follows why the text cannot be posted now, given the text as it would be sent; null when it always can. */
    whyNotPostOf: ((text: Flow<String>) -> StateFlow<String?>)? = null,
    private val sendAsTask: (suspend (text: String, mode: SubmitMode?) -> WriteOutcome)? = null,
) : CommentEditorViewModel, MentionSource by completion {
    override val offersSuggestion: Boolean get() = commentedLines != null || readCommentedLines != null

    private val readLines = MutableStateFlow<String?>(null)

    override fun suggestionBlock(): String? = (commentedLines?.invoke() ?: readLines.value)?.let(Suggestions::block)

    /** The editor's own work, ended when it closes. */
    private val scope = parentScope.supervisedChildScope()

    override val text: MutableStateFlow<String> = MutableStateFlow(initialText)

    override val whyNotPost: StateFlow<String?> = whyNotPostOf?.invoke(text.map(completion::rawText)) ?: MutableStateFlow(null)

    private val mutableStatus = MutableStateFlow<EditorStatus>(EditorStatus.Editing)
    override val status: StateFlow<EditorStatus> = mutableStatus.asStateFlow()

    private val mutablePreview = MutableStateFlow(false)
    override val preview: StateFlow<Boolean> = mutablePreview.asStateFlow()

    private val mutableClosed = MutableStateFlow(false)
    override val closed: StateFlow<Boolean> = mutableClosed.asStateFlow()

    private val focus = MutableStateFlow<Any?>(null)
    override val focusRequest: StateFlow<Any?> = focus.asStateFlow()

    override val canSubmit: StateFlow<Boolean> =
        combine(text, mutableStatus, blockedReason, mutableClosed) { value, status, blocked, closed ->
            value.isNotBlank() && status !is EditorStatus.Sending && blocked == null && !closed
        }.stateIn(scope, SharingStarted.Eagerly, false)

    override fun setPreview(shown: Boolean) {
        mutablePreview.value = shown
    }

    init {
        members?.let { read -> scope.launch { completion.add(read()) } }
        readCommentedLines?.let { read -> scope.launch { readLines.value = read() } }
    }

    override fun mentionCandidates(prefix: String): List<User> = MentionCompletion.candidates(prefix, completion.everyone())

    override fun rawText(): String = completion.rawText(text.value)

    override val offersTask: Boolean get() = sendAsTask != null

    override fun submit(mode: SubmitMode?): Boolean = submit(mode, asTask = false)

    override fun submitAsTask(): Boolean = submit(null, asTask = true)

    private fun submit(mode: SubmitMode?, asTask: Boolean): Boolean {
        val send = (if (asTask) sendAsTask else send) ?: return false
        val value = rawText()
        if (value.isBlank() || mutableClosed.value || blockedReason.value != null) return false
        val chosen = mode?.takeIf { it in modes } ?: modes.firstOrNull()
        if (!startSending(EditorStatus.Sending(value, chosen))) return false
        scope.launch {
            val outcome = try {
                send(value, chosen)
            } catch (e: CancellationException) {
                mutableStatus.value = EditorStatus.Editing
                throw e
            } catch (e: RuntimeException) {
                WriteOutcome.Failed(UiCommentBundle.message("editor.failed.unexpected"), e.javaClass.simpleName)
            }
            when (outcome) {
                WriteOutcome.Done -> {
                    // Closed first: while it is open and not sending, the same text could be sent once more.
                    finish()
                    mutableStatus.value = EditorStatus.Editing
                }
                is WriteOutcome.Failed -> mutableStatus.value = EditorStatus.Failed(outcome, chosen, asTask)
            }
        }
        return true
    }

    /**
     * Takes the editor for [submission] unless one is being sent already, so two clicks never send twice. The status
     * alone decides it: an editor seen as failed or editing takes the next submission at once.
     */
    private fun startSending(submission: EditorStatus.Sending): Boolean {
        while (true) {
            val now = mutableStatus.value
            if (now is EditorStatus.Sending) return false
            if (!mutableStatus.compareAndSet(now, submission)) continue
            if (!mutableClosed.value) return true
            // It closed since it was asked: nothing is sent any more.
            mutableStatus.value = EditorStatus.Editing
            return false
        }
    }

    override fun retry(): Boolean {
        val failed = mutableStatus.value as? EditorStatus.Failed ?: return false
        return submit(failed.mode, failed.asTask)
    }

    override val wouldLoseText: Boolean
        get() = text.value.isNotBlank() && text.value != initialText

    override fun close() {
        if (mutableStatus.value is EditorStatus.Sending) return
        finish()
    }

    private fun finish() {
        if (mutableClosed.compareAndSet(false, true)) {
            onClosed()
            scope.cancel()
        }
    }

    override fun requestFocus(opener: Any) {
        focus.value = opener
    }

    override fun takeFocusRequest(opener: Any): Boolean = focus.compareAndSet(opener, null)
}
