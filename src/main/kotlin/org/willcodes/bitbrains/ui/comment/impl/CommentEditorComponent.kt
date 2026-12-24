package org.willcodes.bitbrains.ui.comment.impl

import com.intellij.collaboration.ui.codereview.comment.CodeReviewCommentTextFieldFactory
import com.intellij.collaboration.ui.codereview.comment.CodeReviewSubmittableTextViewModel
import com.intellij.collaboration.ui.codereview.comment.CommentInputActionsComponentFactory
import com.intellij.collaboration.util.ComputedResult
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.Wrapper
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.ui.comment.CommentAvatars
import org.willcodes.bitbrains.ui.comment.CommentEditorViewModel
import org.willcodes.bitbrains.ui.comment.CommentMarker
import org.willcodes.bitbrains.ui.comment.CommentViewContext
import org.willcodes.bitbrains.ui.comment.CommentViewModel
import org.willcodes.bitbrains.ui.comment.EditorPurpose
import org.willcodes.bitbrains.ui.comment.EditorStatus
import org.willcodes.bitbrains.ui.comment.FieldFrame
import org.willcodes.bitbrains.ui.comment.FieldRow
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.MentionOffers
import org.willcodes.bitbrains.ui.comment.CommentImageLoader
import org.willcodes.bitbrains.ui.comment.NoImages
import org.willcodes.bitbrains.ui.comment.SubmitButton
import org.willcodes.bitbrains.ui.comment.TextBeforeEdit
import org.willcodes.bitbrains.ui.comment.UiCommentBundle
import org.willcodes.bitbrains.ui.comment.showing
import org.willcodes.bitbrains.ui.text.plainLabel
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.time.Instant
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The Swing view of a [CommentEditorViewModel], on the review framework's comment text field: Escape and "Cancel" close
 * it at once, asking nothing, a "Preview" action shows the text rendered (fetching nothing), `@` offers the people
 * already loaded, and while the text is sent the editor shows it as a comment marked "Sending". A failure shows under
 * the text, which is kept, with "Try Again".
 *
 * What can be done sits at the right in a row of its own below the field ([FieldRow]): "Cancel" as a link, then the
 * buttons, the usual one last and filled as a default button. No key sends the text, so none is named.
 */
internal object CommentEditorComponent {
    private const val GAP = 4

    /** Space between the field, the row under it and what shows below them. */
    private const val ROW_GAP = 8

    /** How many lines of text a field has room for before it grows, where nothing says otherwise. */
    private const val USUAL_LINES = 3

    /** How many lines of text a field shows at most; it scrolls through more, so the row under it stays within reach. */
    private const val MOST_LINES = 12

    /**
     * What a view of an editor adds to it. An editor that opens in the place of a [PromptField] is a field of one line
     * ([lines]) with the same [hint], so nothing but the row under it changes; [source], a link to what the text is
     * about, is always in view at the left end of that row.
     */
    class Place(val lines: Int = USUAL_LINES, val hint: String? = null, val source: JComponent? = null)

    /**
     * The view of [vm]; its preview asks [previewImages] (by default one that loads nothing) for no image at all. It takes
     * the focus on requests from [focusOwner] only (the code that opened the editor here), or on any when null.
     */
    fun create(
        scope: CoroutineScope,
        project: Project,
        vm: CommentEditorViewModel,
        avatars: CommentAvatars,
        author: User?,
        previewImages: CommentImageLoader = NoImages,
        focusOwner: Any? = null,
        place: Place = Place(),
    ): JComponent {
        val previewContext = CommentViewContext(avatars = avatars, images = previewImages, loadsImages = false)
        val opener = focusOwner ?: vm
        var shownEditor: Editor? = null
        val field = textField(scope, project, vm, avatars, focusOwner, place) { shownEditor = it }
        val cancel = ActionLink(UiCommentBundle.message("editor.cancel")) { cancel(vm) }
        val buttons = buttons(scope, vm) { shownEditor?.let { insertSuggestion(project, vm, it) } }
        val row = FieldRow(listOfNotNull(place.source), cancel, buttons)
        val content = Wrapper().apply { isOpaque = false }
        val failure = JPanel(VerticalLayout(GAP)).apply {
            isOpaque = false
            isVisible = false
        }
        val blocked = plainLabel().apply {
            foreground = UIUtil.getContextHelpForeground()
            isVisible = false
        }
        val panel = fieldPanel(content, row).apply {
            add(failure)
            add(blocked)
        }
        var shownScope: CoroutineScope? = null
        scope.showing(vm.status.value to vm.preview.value, combine(vm.status, vm.preview) { status, preview -> status to preview }) { (status, preview) ->
            shownScope?.cancel()
            val child = scope.supervisedChildScope()
            shownScope = child
            val isWriting = status !is EditorStatus.Sending && !preview
            content.setContent(
                when {
                    status is EditorStatus.Sending -> sendingView(child, status.text, vm, author, previewContext)
                    preview -> previewView(child, vm, previewContext, opener)
                    else -> field
                },
            )
            content.revalidate()
            content.repaint()
            (buttons + cancel).forEach { it.isVisible = isWriting }
            row.isVisible = isWriting || place.source != null
            failure.removeAll()
            if (status is EditorStatus.Failed) {
                val newer = status.failure.newer
                val message = plainLabel(status.failure.message).apply {
                    foreground = NamedColorUtil.getErrorForeground()
                    toolTipText = status.failure.details?.let { plainText(it) } ?: newer?.let { plainText(status.failure.message) }
                }
                val again = ActionLink(UiCommentBundle.message(if (newer != null) "editor.overwrite" else "editor.retry")) { vm.retry() }
                if (newer != null) {
                    listOf(message, TextBeforeEdit.shown(newer), again).forEach(failure::add)
                } else {
                    failure.add(JPanel(HorizontalLayout(GAP * 2)).apply {
                        isOpaque = false
                        add(message)
                        add(again)
                    })
                }
            }
            failure.isVisible = status is EditorStatus.Failed
            failure.revalidate()
        }
        scope.showing(vm.blockedReason.value, vm.blockedReason) { reason ->
            blocked.text = reason.orEmpty()
            blocked.isVisible = reason != null
        }
        return panel
    }

    /** [prompt], the closed field, with [source] in the row under it, where the editor it opens has it. */
    fun closed(prompt: JComponent, source: JComponent?): JComponent =
        if (source == null) prompt else fieldPanel(prompt, FieldRow(listOf(source)))

    /** [field] with [row] under it. */
    private fun fieldPanel(field: JComponent, row: JComponent): JPanel = JPanel(VerticalLayout(ROW_GAP)).apply {
        isOpaque = false
        add(field)
        add(row)
    }

    private fun textField(
        scope: CoroutineScope,
        project: Project,
        vm: CommentEditorViewModel,
        avatars: CommentAvatars,
        focusOwner: Any?,
        place: Place,
        onEditor: (Editor) -> Unit,
    ): JComponent {
        val adapter = SubmittableText(project, vm, scope, focusOwner)
        val escape = object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) = cancel(vm)
        }
        // Only the field and its Escape key are the framework's: with no main action it binds no key that sends.
        val config = CommentInputActionsComponentFactory.Config(
            primaryAction = MutableStateFlow<Action?>(null),
            cancelAction = MutableStateFlow<Action?>(escape),
            submitHint = MutableStateFlow(""),
        )
        // The framework changes its components in this scope, so it is given the UI thread.
        val uiScope = CoroutineScope(scope.coroutineContext + Dispatchers.EDT + ModalityState.any().asContextElement())
        var shownEditor: EditorEx? = null
        val framed = CodeReviewCommentTextFieldFactory.createIn(uiScope, adapter, config, null) { editor ->
            onEditor(editor)
            (editor as? EditorEx)?.apply {
                shownEditor = this
                setPlaceholder(place.hint ?: UiCommentBundle.message(if (vm.purpose == EditorPurpose.REPLY) "editor.placeholder.reply" else "editor.placeholder.comment"))
                setShowPlaceholderWhenFocused(true)
                FieldFrame.put(this)
            }
            MentionOffers.attach(scope, project, vm, editor, avatars)
        }
        // Its own row of buttons, the second component, makes way for the one below.
        val input = framed.getComponent(0)
        framed.removeAll()
        framed.layout = BorderLayout()
        framed.add(input, BorderLayout.CENTER)
        return object : JPanel(BorderLayout()) {
            override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
                height = height.coerceIn(heightOf(place.lines) ?: return@apply, heightOf(MOST_LINES) ?: return@apply)
            }

            // The scroll bar takes room beside the text, so it is there only while there is something to scroll to.
            override fun doLayout() {
                val most = heightOf(MOST_LINES)
                if (most != null) shownEditor?.setVerticalScrollbarVisible(super.getPreferredSize().height > most)
                super.doLayout()
            }

            private fun heightOf(lines: Int): Int? = shownEditor?.takeIf { !it.isDisposed }?.let { editor ->
                val frame = FieldFrame.getBorderInsets(editor.component)
                lines * editor.lineHeight + frame.top + frame.bottom
            }
        }.apply {
            isOpaque = false
            add(framed, BorderLayout.CENTER)
        }
    }

    /** The buttons at the right end of the row, the usual one last. */
    private fun buttons(scope: CoroutineScope, vm: CommentEditorViewModel, onSuggest: () -> Unit): List<JComponent> = buildList {
        if (vm.offersTask) {
            val asTask = button(UiCommentBundle.message("editor.as.task")) { vm.submitAsTask() }.apply { toolTipText = UiCommentBundle.message("editor.as.task.tooltip") }
            scope.showing(vm.canSubmit.value, vm.canSubmit) { asTask.isEnabled = it }
            add(asTask)
        }
        if (vm.offersSuggestion) {
            add(button(UiCommentBundle.message("editor.suggestion.insert"), onSuggest).apply { toolTipText = UiCommentBundle.message("editor.suggestion.insert.tooltip") })
        }
        add(button(UiCommentBundle.message("editor.preview")) { vm.setPreview(true) })
        add(SubmitButton.create(scope, vm.kind, vm.modes, vm.canSubmit, vm.whyNotPost) { vm.submit(it) })
    }

    private fun button(text: String, action: () -> Unit): JButton = JButton(text).apply {
        isOpaque = false
        addActionListener { action() }
    }

    /**
     * Inserts [vm]'s suggestion block at the caret of [editor], on a line of its own, as one undoable edit, with the
     * caret left after it; nothing when the commented lines cannot be read.
     */
    fun insertSuggestion(project: Project, vm: CommentEditorViewModel, editor: Editor) {
        if (editor.isDisposed) return
        val block = vm.suggestionBlock() ?: return
        val document = editor.document
        val offset = editor.caretModel.offset.coerceIn(0, document.textLength)
        val text = document.charsSequence
        val before = if (offset > 0 && text[offset - 1] != '\n') "\n" else ""
        val after = if (offset < text.length && text[offset] != '\n') "\n" else ""
        val inserted = before + block + after
        WriteCommandAction.runWriteCommandAction(project, UiCommentBundle.message("editor.suggestion.insert"), null, {
            document.insertString(offset, inserted)
            editor.caretModel.moveToOffset(offset + inserted.length)
        })
        IdeFocusManager.getInstance(project).requestFocus(editor.contentComponent, true)
    }

    /** Closes the editor at once: cancelling what is being written asks nothing. */
    fun cancel(vm: CommentEditorViewModel) {
        vm.close()
    }

    private fun previewView(scope: CoroutineScope, vm: CommentEditorViewModel, context: CommentViewContext, opener: Any): JComponent {
        val body = if (vm.text.value.isBlank()) {
            plainLabel(UiCommentBundle.message("editor.preview.empty")).apply { foreground = UIUtil.getContextHelpForeground() }
        } else {
            CommentComponentsImpl.body(scope, vm.rawText(), vm.mentions, context, key = null)
        }
        return JPanel(VerticalLayout(GAP)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(GAP)
            add(body)
            add(ActionLink(UiCommentBundle.message("editor.preview.back")) {
                vm.setPreview(false)
                vm.requestFocus(opener)
            })
        }
    }

    private fun sendingView(scope: CoroutineScope, text: String, vm: CommentEditorViewModel, author: User?, context: CommentViewContext): JComponent =
        CommentComponentsImpl.comment(scope, OwnTextViewModel(author, text, vm.mentions, CommentMarker.Sending), context, null, reply = false)

    /** The editor as the review framework's text field sees it: its text, and busy while sending. */
    private class SubmittableText(
        override val project: Project,
        vm: CommentEditorViewModel,
        scope: CoroutineScope,
        private val focusOwner: Any?,
    ) : CodeReviewSubmittableTextViewModel {
        private val editorVm = vm
        override val text: MutableStateFlow<String> = vm.text
        override val state: StateFlow<ComputedResult<Unit>?> = vm.status.map { status ->
            if (status is EditorStatus.Sending) ComputedResult.loading<Unit>() else null
        }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, null)
        // Only requests from this view's opener (any, without one) reach this field, each taken once.
        override val focusRequests: Flow<Unit> = vm.focusRequest
            .filter { opener -> opener != null && (focusOwner == null || opener === focusOwner) && editorVm.takeFocusRequest(opener) }
            .map { }

        override fun requestFocus() = editorVm.requestFocus(focusOwner ?: editorVm)
    }
}

/** Text the signed-in user wrote and has not been read back from Bitbucket yet, shown as a comment marked [marker]. */
internal class OwnTextViewModel(
    override val author: User?,
    override val body: String,
    override val mentions: MentionDirectory,
    marker: CommentMarker,
) : CommentViewModel {
    override val id: EntityId get() = UNSENT
    override val createdAt: Instant = Instant.now()
    override val editedAt: Instant? get() = null
    override val isDeleted: Boolean get() = false
    override val markers: List<CommentMarker> = listOf(marker)

    private companion object {
        /** Unsent text belongs to no comment yet; this id is never shown or sent anywhere. */
        val UNSENT: EntityId = EntityId.PullRequest(PrId(RepoRef("local", "unsent"), 1))
    }
}
