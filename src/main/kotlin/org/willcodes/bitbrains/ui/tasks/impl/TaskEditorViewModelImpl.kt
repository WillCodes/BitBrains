package org.willcodes.bitbrains.ui.tasks.impl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.EditorMentions
import org.willcodes.bitbrains.ui.comment.SubmitMode
import org.willcodes.bitbrains.ui.tasks.TaskEditorKey
import org.willcodes.bitbrains.ui.tasks.TaskEditorStatus
import org.willcodes.bitbrains.ui.tasks.TaskEditorViewModel
import org.willcodes.bitbrains.ui.tasks.TaskOutcome
import org.willcodes.bitbrains.ui.tasks.UiTasksBundle
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A task editor over [send], which writes the text the given way and says how it went. Sending runs in a child of
 * [parentScope], ended when the editor closes; [onClosed] runs once when it closes. [more] reads more people mentions
 * are completed from, once, while the editor is open.
 */
internal class TaskEditorViewModelImpl(
    parentScope: CoroutineScope,
    override val key: TaskEditorKey,
    private val initialText: String,
    override val modes: List<SubmitMode>,
    private val blockedReason: StateFlow<String?>,
    private val send: suspend (text: String, mode: SubmitMode?) -> TaskOutcome,
    private val onClosed: () -> Unit = {},
    override val mentions: EditorMentions = EditorMentions(),
    private val more: (suspend () -> List<User>)? = null,
    /** Follows why the text cannot be posted now, given the text as it would be sent; null when it always can. */
    whyNotPostOf: ((text: Flow<String>) -> StateFlow<String?>)? = null,
) : TaskEditorViewModel {
    private val scope = parentScope.supervisedChildScope()

    override val text: MutableStateFlow<String> = MutableStateFlow(initialText)

    override val whyNotPost: StateFlow<String?> = whyNotPostOf?.invoke(text.map(::asSent)) ?: MutableStateFlow(null)

    private val mutableStatus = MutableStateFlow<TaskEditorStatus>(TaskEditorStatus.Editing)
    override val status: StateFlow<TaskEditorStatus> = mutableStatus.asStateFlow()

    private val mutableClosed = MutableStateFlow(false)
    override val closed: StateFlow<Boolean> = mutableClosed.asStateFlow()

    private val focus = MutableStateFlow<Any?>(null)
    override val focusRequest: StateFlow<Any?> = focus.asStateFlow()

    override val canSubmit: StateFlow<Boolean> =
        combine(text, mutableStatus, blockedReason, mutableClosed) { value, status, blocked, closed ->
            value.isNotBlank() && status !is TaskEditorStatus.Sending && blocked == null && !closed
        }.stateIn(scope, SharingStarted.Eagerly, false)

    init {
        more?.let { read -> scope.launch { mentions.add(read()) } }
    }

    private fun asSent(written: String): String = mentions.rawText(written).trim()

    override fun submit(mode: SubmitMode?): Boolean {
        val value = asSent(text.value)
        if (value.isEmpty() || mutableClosed.value || blockedReason.value != null) return false
        val chosen = mode?.takeIf { it in modes } ?: modes.firstOrNull()
        if (!startSending(TaskEditorStatus.Sending(value, chosen))) return false
        scope.launch {
            val outcome = try {
                send(value, chosen)
            } catch (e: CancellationException) {
                mutableStatus.value = TaskEditorStatus.Editing
                throw e
            } catch (e: RuntimeException) {
                TaskOutcome.Failed(UiTasksBundle.message("write.failed.unexpected"), e.javaClass.simpleName)
            }
            when (outcome) {
                TaskOutcome.Done -> {
                    // Closed first: while it is open and not sending, the same text could be sent once more.
                    finish()
                    mutableStatus.value = TaskEditorStatus.Editing
                }
                is TaskOutcome.Failed -> mutableStatus.value = TaskEditorStatus.Failed(outcome, chosen)
            }
        }
        return true
    }

    /**
     * Takes the editor for [submission] unless one is being sent already, so two clicks never send twice. The status
     * alone decides it: an editor seen as failed or editing takes the next submission at once.
     */
    private fun startSending(submission: TaskEditorStatus.Sending): Boolean {
        while (true) {
            val now = mutableStatus.value
            if (now is TaskEditorStatus.Sending) return false
            if (!mutableStatus.compareAndSet(now, submission)) continue
            if (!mutableClosed.value) return true
            // It closed since it was asked: nothing is sent any more.
            mutableStatus.value = TaskEditorStatus.Editing
            return false
        }
    }

    override fun retry(): Boolean {
        val failed = mutableStatus.value as? TaskEditorStatus.Failed ?: return false
        return submit(failed.mode)
    }

    override val wouldLoseText: Boolean
        get() = text.value.isNotBlank() && text.value != initialText

    /** True while a submission is being sent. */
    val isSending: Boolean get() = mutableStatus.value is TaskEditorStatus.Sending

    override fun close() {
        if (mutableStatus.value is TaskEditorStatus.Sending) return
        finish()
    }

    override fun requestFocus(opener: Any) {
        focus.value = opener
    }

    override fun takeFocusRequest(opener: Any): Boolean = focus.compareAndSet(opener, null)

    /** Set once closing has begun, so closing runs once. */
    private val finishing = AtomicBoolean(false)

    private fun finish() {
        if (finishing.compareAndSet(false, true)) {
            // The editor leaves its writing's editors before it shows as closed, so what follows the close sees it gone.
            onClosed()
            mutableClosed.value = true
            scope.cancel()
        }
    }
}
