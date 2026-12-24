package org.willcodes.bitbrains.ui.diff.impl

import com.intellij.collaboration.ui.codereview.comment.CodeReviewCommentUIUtil
import com.intellij.collaboration.ui.codereview.diff.viewer.showCodeReview
import com.intellij.collaboration.ui.codereview.editor.CodeReviewCommentableEditorModel
import com.intellij.collaboration.ui.codereview.editor.CodeReviewComponentInlayRenderer
import com.intellij.collaboration.ui.codereview.editor.CodeReviewEditorGutterControlsModel
import com.intellij.collaboration.ui.codereview.editor.CodeReviewEditorModel
import com.intellij.collaboration.ui.codereview.editor.CodeReviewInlayModel
import com.intellij.icons.AllIcons
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.collaboration.ui.codereview.CodeReviewChatItemUIUtil
import com.intellij.ui.components.panels.Wrapper
import com.intellij.ui.scale.JBUIScale
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.KeyListener
import java.awt.event.KeyEvent
import javax.swing.SwingUtilities
import com.intellij.diff.DiffContext
import com.intellij.diff.DiffExtension
import com.intellij.diff.FrameDiffTool
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.tools.util.base.DiffViewerBase
import com.intellij.diff.util.DiffNotificationProvider
import com.intellij.diff.util.Side
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.util.Disposer
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.LineRange
import org.willcodes.bitbrains.ui.comment.CommentComponents
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.ThreadFrame
import org.willcodes.bitbrains.ui.comment.CommentViewContext
import org.willcodes.bitbrains.ui.diff.DiffCommentContext
import org.willcodes.bitbrains.ui.diff.DiffCommentControls
import org.willcodes.bitbrains.ui.diff.DiffCommentControlsProvider
import org.willcodes.bitbrains.ui.diff.DiffLineInlay
import org.willcodes.bitbrains.ui.diff.DiffShownText
import org.willcodes.bitbrains.ui.diff.UiDiffBundle
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Rectangle
import java.util.Collections
import java.util.WeakHashMap
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingConstants

/**
 * What one diff viewer of a pull request file uses: a scope ending when the viewer is disposed, the comment
 * controls of the writing seam, and the comment view context. Created once per viewer by whichever part asks first.
 */
internal class DiffViewerSupport(
    val scope: CoroutineScope,
    val vm: PullRequestDiffViewModel,
    val file: ChangedFile,
    val controls: DiffCommentControls,
    val commentContext: CommentViewContext,
) {
    companion object {
        private val LOG = Logger.getInstance("bitbrains.ui.diff")
        private val supports: MutableMap<FrameDiffTool.DiffViewer, DiffViewerSupport> = Collections.synchronizedMap(WeakHashMap())

        /** The support already made for [viewer], or null when there is none. */
        fun existing(viewer: FrameDiffTool.DiffViewer): DiffViewerSupport? = supports[viewer]

        /** The support of [viewer], or null when it does not show a pull request file. */
        fun of(viewer: FrameDiffTool.DiffViewer, context: DiffContext, request: DiffRequest): DiffViewerSupport? {
            val vm = context.getUserData(PullRequestDiffKeys.VIEW_MODEL) ?: return null
            val file = request.getUserData(PullRequestDiffKeys.FILE) ?: return null
            val basis = request.getUserData(PullRequestDiffKeys.BASIS) ?: return null
            val project = context.project ?: return null
            synchronized(supports) {
                supports[viewer]?.let { return it }
                val scope = vm.viewerScope()
                Disposer.register(viewer) {
                    scope.cancel()
                    supports.remove(viewer)
                }
                val shown = vm.content(file).map { content -> (content as? FileDiffContent.Texts)?.let { DiffShownText(it.revision, it.destination, it.beforeLines, it.afterLines, it.after) } }
                    .stateIn(scope, SharingStarted.Eagerly, null)
                val settled = combine(vm.chain, vm.threads) { chain, all ->
                    val index = chain.files.indexOf(file)
                    all.getOrNull(index)?.let { threads ->
                        (threads.placed.map { it.thread.id } + threads.fileLevel.map { it.id } + threads.elsewhere.map { it.id }).toSet()
                    }.orEmpty()
                }.stateIn(scope, SharingStarted.Eagerly, emptySet())
                val controls = controlsFor(scope, DiffCommentContext(project, vm.key, { vm.session }, file, basis is DiffBasis.WholePullRequest, shown, settled))
                return DiffViewerSupport(scope, vm, file, controls, CommentViewContext.default(controls.actions, vm.key.account)).also { supports[viewer] = it }
            }
        }

        private fun controlsFor(scope: CoroutineScope, context: DiffCommentContext): DiffCommentControls {
            for (provider in DiffCommentControlsProvider.EP_NAME.extensionList) {
                try {
                    provider.create(scope, context)?.let { return it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("A diff comment controls provider failed (${e.javaClass.simpleName})")
                }
            }
            return DiffCommentControls.NONE
        }
    }
}

/** Shows a pull request file's threads in its diff viewer: inlays at their lines and gutter marks. */
internal class PullRequestDiffExtension : DiffExtension() {
    override fun onViewerCreated(viewer: FrameDiffTool.DiffViewer, context: DiffContext, request: DiffRequest) {
        if (viewer !is DiffViewerBase) return
        val support = DiffViewerSupport.of(viewer, context, request) ?: return
        support.scope.launch(Dispatchers.EDT) {
            viewer.showCodeReview<DiffEditorModel, DiffInlayModel>(
                { locationToLine: (Pair<Side, Int>) -> Int?, lineToLocation: (Int) -> Pair<Side, Int>? ->
                    DiffEditorModel(this, support, locationToLine, lineToLocation)
                },
                { inlay: DiffInlayModel -> inlay.render(this, support) },
            )
        }
        support.scope.launch(Dispatchers.EDT) {
            support.vm.reveals.collect { if (it.file == support.file) ViewerScroll.scroll(viewer, it.line) }
        }
        UserMoves.watch(viewer, support.vm)
    }
}

/**
 * Tells the view model when the user moves in a diff's text themselves: a click or a key, and where the caret ended
 * up, in whichever side. (No wheel listener: one on the text would keep the wheel from scrolling it.)
 */
internal object UserMoves {
    fun watch(viewer: FrameDiffTool.DiffViewer, vm: PullRequestDiffViewModel) {
        for (editor in ViewerScroll.editors(viewer)) {
            val listener = object : MouseAdapter(), KeyListener {
                override fun mousePressed(e: MouseEvent) = moved()
                override fun keyPressed(e: KeyEvent) = moved()
                override fun keyTyped(e: KeyEvent) = Unit
                override fun keyReleased(e: KeyEvent) = Unit

                private fun moved() {
                    vm.userMoved()
                    // The caret moves after the press is handled.
                    ApplicationManager.getApplication().invokeLater {
                        if (!editor.isDisposed) ViewerScroll.caretIn(viewer, editor)?.let(vm::movedTo)
                    }
                }
            }
            editor.contentComponent.addMouseListener(listener)
            editor.contentComponent.addKeyListener(listener)
        }
    }
}

/** An inlay of a file's diff editor: a thread, or a component the comment controls add. */
internal sealed class DiffInlayModel : CodeReviewInlayModel {
    abstract fun render(scope: CoroutineScope, support: DiffViewerSupport): CodeReviewComponentInlayRenderer
}

/** A thread at its line; [thread] is replaced when the thread changes, so its inlay stays in place. */
internal class ThreadInlayModel(val id: EntityId, thread: CommentThreadViewModel, editorLine: Int?) : DiffInlayModel() {
    val thread: MutableStateFlow<CommentThreadViewModel> = MutableStateFlow(thread)
    val editorLine: MutableStateFlow<Int?> = MutableStateFlow(editorLine)
    val shown: MutableStateFlow<Boolean> = MutableStateFlow(true)
    override val key: Any get() = id
    override val line: StateFlow<Int?> get() = editorLine
    override val isVisible: StateFlow<Boolean> get() = shown

    override fun render(scope: CoroutineScope, support: DiffViewerSupport): CodeReviewComponentInlayRenderer =
        CodeReviewComponentInlayRenderer(CodeReviewCommentUIUtil.createEditorInlayPanel(ThreadViews.live(scope, thread, support.commentContext)))
}

/** A component the comment controls show below a line. */
internal class ExtraInlayModel(val inlay: DiffLineInlay, editorLine: Int?) : DiffInlayModel() {
    /** The editor line; moved when the controls give the same key another line. */
    val editorLine: MutableStateFlow<Int?> = MutableStateFlow(editorLine)
    override val key: Any get() = inlay.key
    override val line: StateFlow<Int?> get() = editorLine.asStateFlow()
    override val isVisible: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()

    override fun render(scope: CoroutineScope, support: DiffViewerSupport): CodeReviewComponentInlayRenderer =
        CodeReviewComponentInlayRenderer(CodeReviewCommentUIUtil.createEditorInlayPanel(inlay.create(scope)))
}

/**
 * The review model of one editor of a file's diff: the visible threads placed at this editor's lines (a thread whose
 * side this editor does not show is left out), gutter marks on lines with threads, and the comment controls' gutter
 * offers, for one line or a range dragged in the gutter (always on one side). Thread inlays are kept per thread across
 * updates, so a live update keeps them, their fold state and the scroll position.
 */
internal class DiffEditorModel(
    scope: CoroutineScope,
    private val support: DiffViewerSupport,
    private val locationToLine: (Pair<Side, Int>) -> Int?,
    private val lineToLocation: (Int) -> Pair<Side, Int>?,
) : CodeReviewEditorModel<DiffInlayModel>, CodeReviewCommentableEditorModel.WithMultilineComments {
    private val threadInlays = LinkedHashMap<EntityId, ThreadInlayModel>()

    /**
     * Inlay models of threads of the file that are not at a line for now (while the comments are confirmed again, say),
     * kept so a thread that comes back keeps its fold state.
     */
    private val parked = HashMap<EntityId, ThreadInlayModel>()
    private val extraInlays = LinkedHashMap<Any, ExtraInlayModel>()

    override val inlays: StateFlow<Collection<DiffInlayModel>> =
        combine(support.vm.visibleThreads(support.file), support.controls.inlays) { threads, extras -> update(threads, extras) }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val gutterControlsState: StateFlow<CodeReviewEditorGutterControlsModel.ControlsState?> =
        inlays.map { list ->
            val lines = list.filterIsInstance<ThreadInlayModel>().mapNotNull { it.editorLine.value }.toSet()
            val newLines = list.filterIsInstance<ExtraInlayModel>().mapNotNull { it.editorLine.value }.toSet()
            ControlsState(lines, newLines)
        }.stateIn(scope, SharingStarted.Eagerly, null)

    private inner class ControlsState(
        override val linesWithComments: Set<Int>,
        override val linesWithNewComments: Set<Int>,
    ) : CodeReviewEditorGutterControlsModel.ControlsState {
        override fun isLineCommentable(lineIdx: Int): Boolean = canCreateComment(lineIdx)
    }

    private fun update(threads: FileThreads, extras: List<DiffLineInlay>): Collection<DiffInlayModel> = synchronized(threadInlays) {
        val seen = HashSet<EntityId>()
        for (placed in threads.placed) {
            val line = locationToLine(placed.side.toSide() to placed.line - 1) ?: continue
            val id = placed.thread.id
            seen += id
            val existing = threadInlays[id] ?: parked.remove(id)?.also { threadInlays[id] = it }
            if (existing == null) {
                threadInlays[id] = ThreadInlayModel(id, placed.thread, line)
            } else {
                existing.thread.value = placed.thread
                existing.editorLine.value = line
            }
        }
        threadInlays.entries.removeAll { (id, inlay) -> (id !in seen).also { if (it) parked[id] = inlay } }
        // Threads listed at the top or waiting to be placed may come back to a line: their inlays keep their fold state.
        val away = (threads.elsewhere + threads.pending).mapTo(HashSet()) { it.id }
        parked.keys.retainAll(away)
        val extraKeys = HashSet<Any>()
        for (extra in extras) {
            val line = locationToLine(extra.side.toSide() to extra.line - 1) ?: continue
            extraKeys += extra.key
            val existing = extraInlays[extra.key]
            if (existing == null) extraInlays[extra.key] = ExtraInlayModel(extra, line) else existing.editorLine.value = line
        }
        extraInlays.keys.retainAll(extraKeys)
        threadInlays.values.toList() + extraInlays.values.toList()
    }

    override fun canCreateComment(lineIdx: Int): Boolean {
        val (side, line) = lineToLocation(lineIdx) ?: return false
        return support.controls.canComment(side.toDiffSide(), line + 1)
    }

    override fun requestNewComment(lineIdx: Int) {
        val (side, line) = lineToLocation(lineIdx) ?: return
        support.controls.requestComment(side.toDiffSide(), LineRange.single(line + 1))
    }

    override fun cancelNewComment(lineIdx: Int) {
        val (side, line) = lineToLocation(lineIdx) ?: return
        support.controls.cancelComment(side.toDiffSide(), line + 1)
    }

    override fun canCreateComment(lineRange: com.intellij.diff.util.LineRange): Boolean {
        val (side, lines) = locationOf(lineRange) ?: return false
        return support.controls.canComment(side, lines)
    }

    override fun requestNewComment(lineRange: com.intellij.diff.util.LineRange) {
        val (side, lines) = locationOf(lineRange) ?: return
        support.controls.requestComment(side, lines)
    }

    /**
     * The side and 1-based lines of editor lines [range] (end exclusive), or null unless every line of it is on the
     * same side, in order without gaps (a unified editor interleaves the sides).
     */
    private fun locationOf(range: com.intellij.diff.util.LineRange): Pair<DiffSide, LineRange>? {
        if (range.end <= range.start) return null
        val (side, first) = lineToLocation(range.start) ?: return null
        for (index in range.start + 1 until range.end) {
            val (lineSide, line) = lineToLocation(index) ?: return null
            if (lineSide != side || line != first + (index - range.start)) return null
        }
        return side.toDiffSide() to LineRange(first + 1, first + (range.end - range.start))
    }

    /** Folds away, or shows again, the threads at [lineIdx]. */
    override fun toggleComments(lineIdx: Int) {
        val atLine = synchronized(threadInlays) { threadInlays.values.filter { it.editorLine.value == lineIdx } }
        val show = atLine.any { !it.shown.value }
        atLine.forEach { it.shown.value = show }
    }
}

/** Thread components that follow live updates of their thread. */
internal object ThreadViews {
    /**
     * A view of [thread] rebuilt whenever its content changes; the comment view state keeps expanded replies and bodies
     * shown whole across rebuilds.
     */
    fun live(scope: CoroutineScope, thread: StateFlow<CommentThreadViewModel>, context: CommentViewContext): JComponent {
        val panel = JPanel(BorderLayout()).apply { isOpaque = false }
        scope.launch(Dispatchers.EDT) {
            var current: CoroutineScope? = null
            var shown: List<Any?>? = null
            thread.collect { value ->
                val signature = signature(value)
                if (signature == shown) return@collect
                shown = signature
                current?.cancel()
                val child = scope.supervisedChildScope()
                current = child
                panel.removeAll()
                panel.add(CommentComponents.thread(child, value, context), BorderLayout.CENTER)
                panel.revalidate()
                panel.repaint()
            }
        }
        return panel
    }

    /**
     * [thread] whole, or, when it is outdated, folded to one line (author, first words, "Outdated", reply count) until
     * the user unfolds it with a click; the whole view of an outdated thread offers to fold it again. [unfolded] holds
     * the choice. [below] adds a component under the whole thread.
     */
    fun foldable(
        scope: CoroutineScope,
        thread: CommentThreadViewModel,
        context: CommentViewContext,
        unfolded: MutableStateFlow<Boolean>,
        below: (() -> JComponent)? = null,
    ): JComponent {
        fun whole(child: CoroutineScope, fold: JComponent?): JComponent {
            val view = CommentComponents.thread(child, thread, context, statusTrailing = fold)
            val extra = below?.invoke() ?: return view
            val full = CodeReviewChatItemUIUtil.ComponentType.FULL
            return JPanel(VerticalLayout(0)).apply {
                isOpaque = false
                add(view)
                // Lined up with the thread's text, with the space the thread keeps to its edges.
                add(JPanel(BorderLayout()).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(BELOW_GAP, full.fullLeftShift, full.paddingInsets.bottom, full.paddingInsets.right)
                    add(extra, BorderLayout.WEST)
                })
            }
        }
        if (!thread.isOutdated) return whole(scope, null)
        val holder = Wrapper().apply { isOpaque = false }
        var current: CoroutineScope? = null
        fun render(open: Boolean) {
            current?.cancel()
            val child = scope.supervisedChildScope()
            current = child
            unfolded.value = open
            holder.setContent(
                if (open) whole(child, CommentComponents.foldControl { render(false) })
                else CommentComponents.foldedThread(thread, context) { render(true) },
            )
            holder.revalidate()
            holder.repaint()
        }
        render(unfolded.value)
        return holder
    }

    /** Space between a thread and what is below it, unscaled. */
    private const val BELOW_GAP = 4

    /** What a thread view shows, so an update that changes nothing visible does not rebuild it; a draft's mark decides whether it can be published. */
    fun signature(thread: CommentThreadViewModel): List<Any?> =
        listOf(thread.id, thread.resolution, thread.isOutdated, thread.anchor) +
            (listOf(thread.root) + thread.replies).map { listOf(it.id, it.body, it.editedAt, it.isDeleted, it.markers, it.author, it.draft?.triage) }
}

/**
 * The top of a pull request file's diff: threads about the whole file, threads on the file that do not belong at a
 * line of this diff (outdated, or written on other code), each with a way to see it on the code it was written on,
 * and one line while threads wait for the file's text or for the comments to be confirmed (saying so, with a way to
 * try again, when the confirmation failed). Takes no space when there is nothing to show; follows live updates, the
 * visibility setting and the outdated threads choice.
 *
 * The listed threads sit under a header line with their count and a fold arrow: folded, only the header shows. Below
 * them a grip drags the panel's height, between [TopPanelLayout.MIN_HEIGHT] and [TopPanelLayout.MAX_HEIGHT]; until
 * it is dragged the panel is at most [DEFAULT_HEIGHT] tall. Never taller than its threads need: more threads scroll
 * within it. The fold state and the height are remembered ([PullRequestDiffViewModel.topPanel]).
 */
internal object FileThreadsNotification : DiffNotificationProvider {
    /** The most the listed threads take before the panel is dragged, unscaled; more threads scroll within it. */
    const val DEFAULT_HEIGHT: Int = 240

    override fun createNotification(viewer: FrameDiffTool.DiffViewer?): JComponent {
        val base = viewer as? DiffViewerBase ?: return hidden()
        val support = DiffViewerSupport.of(viewer, base.context, base.request) ?: return hidden()
        return create(support, base.component)
    }

    private fun hidden(): JComponent = JPanel().apply { isVisible = false }

    /**
     * The component for [support]'s file, filled as its threads change; [viewer] is the diff viewer's component, whose
     * height bounds the panel's (null when not known).
     */
    fun create(support: DiffViewerSupport, viewer: JComponent? = null): FileThreadsPanel {
        val top = FileThreadsPanel(support.vm, viewer)
        support.scope.launch(Dispatchers.EDT) {
            var current: CoroutineScope? = null
            combine(support.vm.visibleThreads(support.file), support.vm.confirmationFailed, support.vm.commentsProblem, ::Triple).collect { (threads, failed, problem) ->
                current?.cancel()
                val child = support.scope.supervisedChildScope()
                current = child
                top.show(threads, failed, problem) { list -> fill(list, child, support, threads, top) }
            }
        }
        support.scope.launch(Dispatchers.EDT) {
            support.vm.topPanel.collect { top.layOut(it) }
        }
        return top
    }

    /**
     * Lists [threads], each in a frame of its own; each group has its own heading only when both are listed, as the
     * header names a single one. Outdated threads start folded to one line; the user's choice is kept by [top] while the
     * file is shown.
     */
    private fun fill(panel: JPanel, scope: CoroutineScope, support: DiffViewerSupport, threads: FileThreads, top: FileThreadsPanel) {
        val headings = threads.fileLevel.isNotEmpty() && threads.elsewhere.isNotEmpty()
        if (threads.fileLevel.isNotEmpty()) {
            if (headings) panel.add(JBLabel(UiDiffBundle.message("threads.fileLevel")))
            threads.fileLevel.forEach { thread ->
                panel.add(ThreadFrame(ThreadViews.foldable(scope, thread, support.commentContext, top.unfolded(thread.id)), thread.isOutdated))
            }
        }
        if (threads.elsewhere.isNotEmpty()) {
            if (headings) panel.add(JBLabel(UiDiffBundle.message("threads.elsewhere")))
            threads.elsewhere.forEach { thread ->
                val below: () -> JComponent = if (thread.id is EntityId.Draft) {
                    { JBLabel(listedDraftNote(thread)).apply { foreground = UIUtil.getContextHelpForeground() } }
                } else {
                    { writtenOnControl(support, thread) }
                }
                panel.add(ThreadFrame(ThreadViews.foldable(scope, thread, support.commentContext, top.unfolded(thread.id), below), thread.isOutdated))
            }
        }
    }

    /** Says that the comments could not be read, with why and a way to try again. */
    fun problemLine(vm: PullRequestDiffViewModel, problem: String): JComponent = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(4, 8)
        val text = UiDiffBundle.message("threads.failed", problem)
        add(JBLabel(text, AllIcons.General.Warning, SwingConstants.LEFT).apply { toolTipText = text }, BorderLayout.CENTER)
        add(ActionLink(UiDiffBundle.message("threads.pending.retry")) { vm.retryComments() }, BorderLayout.EAST)
    }

    fun pendingLine(vm: PullRequestDiffViewModel, confirmationFailed: Boolean): JComponent =
        if (!confirmationFailed) {
            JBLabel(UiDiffBundle.message("threads.pending"), AnimatedIcon.Default(), SwingConstants.LEFT).apply {
                foreground = UIUtil.getContextHelpForeground()
            }
        } else {
            JPanel(HorizontalLayout(6)).apply {
                isOpaque = false
                add(JBLabel(UiDiffBundle.message("threads.pending.failed")).apply { foreground = UIUtil.getContextHelpForeground() })
                add(ActionLink(UiDiffBundle.message("threads.pending.retry")) { vm.retryConfirmation() })
            }
        }

    private fun writtenOnControl(support: DiffViewerSupport, thread: CommentThreadViewModel): JComponent =
        if (support.vm.writtenOn(thread) == null) {
            JBLabel(UiDiffBundle.message("threads.writtenOn.unknown"))
        } else {
            ActionLink(UiDiffBundle.message("threads.writtenOn.show")) { support.vm.showWrittenOn(thread, support.file) }.apply {
                toolTipText = UiDiffBundle.message("threads.writtenOn.show.tooltip")
            }
        }
}

/** Space between two listed threads, unscaled. */
private const val THREAD_GAP = 8

/**
 * The panel of threads above a file's diff ([FileThreadsNotification]): the waiting line, the [header] with the count
 * and the [foldControl], the [scroll] of listed threads and the [grip] that drags its height.
 */
internal class FileThreadsPanel(private val vm: PullRequestDiffViewModel, private val viewer: JComponent? = null) : JPanel(VerticalLayout(0)) {
    private val pending = Wrapper().apply { isOpaque = false }
    private var listed = 0
    private val list = ViewportWidthPanel().apply {
        // Every row starts at the left edge and is as wide as the panel; threads are spaced evenly.
        layout = VerticalLayout(THREAD_GAP)
        isOpaque = false
        border = JBUI.Borders.empty(0, 8, 4, 8)
    }
    private val title = JBLabel().apply { font = JBUI.Fonts.label().asBold() }
    private var shownLayout = TopPanelLayout()
    private val unfoldedThreads = HashMap<EntityId, MutableStateFlow<Boolean>>()

    /** Whether the user unfolded the outdated thread [id]; kept while this file is shown. */
    fun unfolded(id: EntityId): MutableStateFlow<Boolean> = unfoldedThreads.getOrPut(id) { MutableStateFlow(false) }

    val foldControl: ActionLink = ActionLink("") { toggleFold() }

    /** Shows the outdated threads hidden from the list. */
    val showHidden: ActionLink = ActionLink(UiDiffBundle.message("threads.header.showHidden")) { vm.setShowOutdated(true) }

    val header: JPanel = JPanel(HorizontalLayout(4)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(4, 4, 4, 8)
        add(foldControl)
        add(title)
        add(showHidden)
        title.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e)) toggleFold()
            }
        })
    }

    val scroll: JBScrollPane = BoundedScrollPane(list) { minOf(JBUI.scale(shownLayout.height ?: FileThreadsNotification.DEFAULT_HEIGHT), viewerLimit()) }

    val grip: JComponent = ResizeGrip(
        start = { scroll.height },
        drag = { startHeight, dy -> resizeTo(startHeight + dy) },
    )

    init {
        isOpaque = false
        isVisible = false
        border = JBUI.Borders.customLineBottom(JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground())
        add(pending)
        add(header)
        add(scroll)
        add(grip)
        layOut(shownLayout)
    }

    /**
     * The listed threads now shown: fills the list with [fill] and shows only the parts that have something to show.
     * [problem] says why the comments could not be read, null when they were.
     */
    fun show(threads: FileThreads, confirmationFailed: Boolean, problem: String? = null, fill: (JPanel) -> Unit) {
        list.removeAll()
        fill(list)
        pending.setContent(
            when {
                problem != null -> FileThreadsNotification.problemLine(vm, problem)
                threads.pending.isNotEmpty() -> FileThreadsNotification.pendingLine(vm, confirmationFailed)
                else -> null
            },
        )
        pending.isVisible = problem != null || threads.pending.isNotEmpty()
        listed = threads.listedCount
        title.text = headerText(threads)
        showHidden.isVisible = threads.hiddenOutdated > 0
        header.isVisible = listed > 0 || threads.hiddenOutdated > 0
        isVisible = pending.isVisible || header.isVisible
        layOut(shownLayout)
        list.revalidate()
        list.repaint()
    }

    /** The header: what is listed and how many, and how many outdated threads are hidden. */
    private fun headerText(threads: FileThreads): String {
        val listedText = when {
            threads.fileLevel.isNotEmpty() && threads.elsewhere.isEmpty() -> UiDiffBundle.message("threads.header.fileLevel", threads.fileLevel.size)
            threads.elsewhere.isNotEmpty() && threads.fileLevel.isEmpty() -> UiDiffBundle.message("threads.header.elsewhere", threads.elsewhere.size)
            threads.listedCount > 0 -> UiDiffBundle.message("threads.header", threads.listedCount)
            else -> null
        }
        val hidden = threads.hiddenOutdated
        return when {
            hidden == 0 -> listedText.orEmpty()
            listedText == null -> UiDiffBundle.message("threads.header.onlyHidden", hidden)
            else -> UiDiffBundle.message("threads.header.withHidden", listedText, hidden)
        }
    }

    /** Applies the remembered fold state and height. */
    fun layOut(layout: TopPanelLayout) {
        shownLayout = layout
        val open = listed > 0 && !layout.folded
        scroll.isVisible = open
        grip.isVisible = open
        // With only hidden threads there is nothing to fold.
        foldControl.isVisible = listed > 0
        foldControl.icon = if (layout.folded) AllIcons.General.ChevronRight else AllIcons.General.ChevronDown
        val tip = UiDiffBundle.message(if (layout.folded) "threads.header.unfold" else "threads.header.fold")
        foldControl.toolTipText = tip
        foldControl.accessibleContext.accessibleName = tip
        revalidate()
        repaint()
    }

    private fun toggleFold() = vm.setTopPanel(shownLayout.copy(folded = !shownLayout.folded))

    /**
     * The most the listed threads may take in the viewer (scaled): half the viewer's height, so the code always keeps
     * the other half, but never less than [TopPanelLayout.MIN_HEIGHT]. No limit while the viewer's height is unknown.
     */
    fun viewerLimit(): Int {
        val height = viewer?.height ?: 0
        return if (height <= 0) Int.MAX_VALUE else maxOf(JBUI.scale(TopPanelLayout.MIN_HEIGHT), height / 2)
    }

    /** Remembers [height] (scaled pixels) as the panel's height, within its bounds and the viewer's limit. */
    private fun resizeTo(height: Int) {
        val unscaled = TopPanelLayout.bounded(Math.round(minOf(height, viewerLimit()) / JBUIScale.scale(1f)))
        if (unscaled != shownLayout.height) vm.setTopPanel(shownLayout.copy(height = unscaled))
    }

    /** The listed threads: as wide as the visible area, so comment bodies wrap instead of running past the right edge. */
    private class ViewportWidthPanel : JPanel(), Scrollable {
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

        override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(16)

        override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
            if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width

        override fun getScrollableTracksViewportWidth(): Boolean = true

        override fun getScrollableTracksViewportHeight(): Boolean = false
    }

    /** A scroll pane as tall as its content up to [limit], scrolling beyond. */
    private class BoundedScrollPane(view: JComponent, private val limit: () -> Int) :
        JBScrollPane(view, VERTICAL_SCROLLBAR_AS_NEEDED, HORIZONTAL_SCROLLBAR_NEVER) {
        init {
            border = JBUI.Borders.empty()
            viewportBorder = null
            isOpaque = false
            viewport.isOpaque = false
        }

        override fun getPreferredSize(): Dimension {
            val size = super.getPreferredSize()
            return Dimension(size.width, minOf(size.height, limit()))
        }
    }

    /**
     * A thin bar below the listed threads that resizes them when dragged: [start] gives the height when the drag
     * starts, [drag] the start height and how far the mouse moved down since.
     */
    private class ResizeGrip(private val start: () -> Int, private val drag: (Int, Int) -> Unit) : JComponent() {
        private var origin: Int? = null
        private var startHeight = 0

        init {
            cursor = Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR)
            toolTipText = UiDiffBundle.message("threads.resize")
            val mouse = object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    origin = e.yOnScreen
                    startHeight = start()
                }

                override fun mouseDragged(e: MouseEvent) {
                    val from = origin ?: return
                    drag(startHeight, e.yOnScreen - from)
                }

                override fun mouseReleased(e: MouseEvent) {
                    origin = null
                }
            }
            addMouseListener(mouse)
            addMouseMotionListener(mouse)
        }

        /** A short bar in the middle, the usual mark of something that can be dragged. */
        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground()
                val barWidth = JBUI.scale(BAR_WIDTH)
                val barHeight = JBUI.scale(2)
                g2.fillRoundRect((width - barWidth) / 2, (height - barHeight) / 2, barWidth, barHeight, barHeight, barHeight)
            } finally {
                g2.dispose()
            }
        }

        override fun getPreferredSize(): Dimension = Dimension(0, JBUI.scale(GRIP_HEIGHT))

        override fun getMinimumSize(): Dimension = preferredSize

        companion object {
            const val GRIP_HEIGHT = 7
            const val BAR_WIDTH = 32
        }
    }
}

/** Why a draft is listed for its file instead of at its line: always for the old side, otherwise its lines moved. */
internal fun listedDraftNote(thread: CommentThreadViewModel): String =
    if (thread.anchor?.side == DiffSide.OLD) UiDiffBundle.message("threads.draft.old.side") else UiDiffBundle.message("threads.draft.elsewhere")
