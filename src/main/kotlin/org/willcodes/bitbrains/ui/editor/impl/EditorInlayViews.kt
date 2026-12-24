package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.collaboration.ui.codereview.CodeReviewChatItemUIUtil
import com.intellij.collaboration.ui.codereview.comment.CodeReviewCommentUIUtil
import com.intellij.collaboration.ui.codereview.editor.CodeReviewComponentInlayRenderer
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.Wrapper
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.ui.comment.CommentComponents
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentViewContext
import org.willcodes.bitbrains.ui.comment.CommentWriting
import org.willcodes.bitbrains.ui.comment.ThreadSurface
import org.willcodes.bitbrains.ui.diff.LiveThreadViews
import org.willcodes.bitbrains.ui.editor.UiEditorBundle
import org.willcodes.bitbrains.ui.text.plainLabel
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * The Swing views of the editor's review: a thread at its line (with a note when local edits moved it to the nearest
 * line), a new comment's editor, a comment just posted, and the banner above the file's first line with the threads
 * listed for the file or waiting, each folded to one line until the user unfolds it. Built on the UI thread; their
 * coroutines run in the scope given, which ends when the view goes.
 */
internal class EditorInlayViews(
    private val project: Project,
    private val writing: CommentWriting?,
    private val context: CommentViewContext,
    /** Who opens new comment editors in this editor, so only this editor takes their focus requests. */
    private val focusOwner: Any,
) {
    fun render(scope: CoroutineScope, inlay: EditorInlayModel): CodeReviewComponentInlayRenderer =
        CodeReviewComponentInlayRenderer(CodeReviewCommentUIUtil.createEditorInlayPanel(component(scope, inlay)))

    fun component(scope: CoroutineScope, inlay: EditorInlayModel): JComponent = when (inlay) {
        is ThreadInlay -> thread(scope, inlay)
        is NewCommentInlay -> CommentComponents.inEditorInlay(CommentComponents.editor(scope, project, inlay.editor, writing?.currentUser?.value, focusOwner = focusOwner))
        is PostedInlay -> posted()
    }

    private fun thread(scope: CoroutineScope, inlay: ThreadInlay): JComponent {
        val panel = JPanel(VerticalLayout(0)).apply { isOpaque = false }
        val text = UiEditorBundle.message("thread.edited.locally")
        // In the middle of the thread, within its margins; the first comment keeps as much space above itself as there is above this.
        val padding = CodeReviewChatItemUIUtil.ComponentType.FULL.paddingInsets
        val note = plainLabel(text).apply {
            foreground = UIUtil.getContextHelpForeground()
            toolTipText = text
            horizontalAlignment = SwingConstants.CENTER
            border = JBUI.Borders.empty(padding.top, padding.right, 0, padding.right)
        }
        panel.add(note)
        val threadFlow = inlay.thread.map { it.thread }.stateIn(scope, SharingStarted.Eagerly, inlay.thread.value.thread)
        panel.add(LiveThreadViews.live(scope, threadFlow, context))
        scope.launch(Dispatchers.EDT) {
            inlay.thread.map { it.editedLocally }.distinctUntilChanged().collect { edited ->
                note.isVisible = edited
                panel.revalidate()
            }
        }
        return ThreadSurface(panel)
    }

    private fun posted(): JComponent = JPanel(HorizontalLayout(GAP)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(GAP)
        add(JLabel(UiEditorBundle.message("posted"), AnimatedIcon.Default(), JLabel.LEFT))
        add(plainLabel(UiEditorBundle.message("posted.waiting")).apply { foreground = UIUtil.getContextHelpForeground() })
    }

    /**
     * The banner above the file's first line, following [banner]: the listed threads, then those waiting. Each
     * thread keeps its view (and whether it is unfolded) while it stays; only threads added or removed change the views,
     * so typing a reply in an unfolded thread is not interrupted by a refresh.
     */
    fun banner(scope: CoroutineScope, banner: StateFlow<FileBanner>): JComponent {
        val panel = JPanel(VerticalLayout(GAP)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(GAP)
        }
        val listedHeader = plainLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        val listedBox = JPanel(VerticalLayout(GAP)).apply { isOpaque = false }
        val waitingHeader = plainLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        val waitingBox = JPanel(VerticalLayout(GAP)).apply { isOpaque = false }
        listOf(listedHeader, listedBox, waitingHeader, waitingBox).forEach(panel::add)
        val listed = KeyedThreads(scope, listedBox)
        val waiting = KeyedThreads(scope, waitingBox)
        fun show(state: FileBanner) {
            listedHeader.text = UiEditorBundle.message("threads.listed", state.listed.size)
            listedHeader.isVisible = state.listed.isNotEmpty()
            waitingHeader.text = UiEditorBundle.message("threads.waiting", state.waiting.size)
            waitingHeader.isVisible = state.waiting.isNotEmpty()
            listed.update(state.listed)
            waiting.update(state.waiting)
            panel.revalidate()
            panel.repaint()
        }
        show(banner.value)
        scope.launch(Dispatchers.EDT) { banner.collect(::show) }
        return panel
    }

    /** Thread views in [box], one per thread id, kept while the thread stays. */
    private inner class KeyedThreads(private val scope: CoroutineScope, private val box: JPanel) {
        private val views = LinkedHashMap<EntityId, ListedThreadView>()

        fun update(threads: List<CommentThreadViewModel>) {
            val ids = threads.map { it.id }.toSet()
            views.keys.filter { it !in ids }.forEach { id -> views.remove(id)?.dispose() }
            val ordered = threads.map { thread -> views[thread.id]?.also { it.update(thread) } ?: ListedThreadView(scope, thread).also { views[thread.id] = it } }
            val wanted = ordered.map { it.holder }
            if (box.components.toList() != wanted) {
                box.removeAll()
                wanted.forEach(box::add)
                box.revalidate()
                box.repaint()
            }
        }
    }

    /** One listed thread: folded to one line, or whole and following its updates once unfolded. */
    private inner class ListedThreadView(parent: CoroutineScope, thread: CommentThreadViewModel) {
        private val scope = parent.supervisedChildScope()
        private val flow = MutableStateFlow(thread)
        private var unfolded = false
        private var current: CoroutineScope? = null
        private var foldedSignature: List<Any?>? = null
        val holder = Wrapper().apply { isOpaque = false }

        init {
            render()
        }

        fun update(thread: CommentThreadViewModel) {
            flow.value = thread
            // A whole thread follows the flow itself; a folded line is rebuilt only when what it shows changed.
            if (!unfolded && LiveThreadViews.signature(thread) != foldedSignature) render()
        }

        private fun render() {
            current?.cancel()
            val child = scope.supervisedChildScope()
            current = child
            val thread = flow.value
            holder.setContent(
                if (unfolded) {
                    foldedSignature = null
                    JPanel(VerticalLayout(GAP)).apply {
                        isOpaque = false
                        add(CommentComponents.foldControl { fold(false) })
                        add(LiveThreadViews.live(child, flow, context))
                    }
                } else {
                    foldedSignature = LiveThreadViews.signature(thread)
                    CommentComponents.foldedThread(thread, context, thread.anchor?.path) { fold(true) }
                },
            )
            holder.revalidate()
            holder.repaint()
        }

        private fun fold(open: Boolean) {
            unfolded = open
            render()
        }

        fun dispose() = scope.cancel()
    }

    private companion object {
        const val GAP = 4
    }
}
