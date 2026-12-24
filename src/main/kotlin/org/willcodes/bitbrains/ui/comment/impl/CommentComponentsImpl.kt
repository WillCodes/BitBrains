package org.willcodes.bitbrains.ui.comment.impl

import com.intellij.collaboration.ui.CollaborationToolsUIUtil
import com.intellij.collaboration.ui.codereview.CodeReviewChatItemUIUtil
import com.intellij.collaboration.ui.html.AsyncHtmlImageLoader
import com.intellij.collaboration.ui.onHyperlinkActivated
import com.intellij.collaboration.ui.setHtmlBody
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.util.text.HtmlBuilder
import com.intellij.ui.ColorUtil
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.Wrapper
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.links.InIdeLinks
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.ui.comment.BodyPane
import org.willcodes.bitbrains.ui.comment.CentredIcon
import org.willcodes.bitbrains.ui.comment.CommentActionSlot
import org.willcodes.bitbrains.ui.comment.CommentBodyModel
import org.willcodes.bitbrains.ui.comment.CommentComponents
import org.willcodes.bitbrains.ui.comment.CommentDataKeys
import org.willcodes.bitbrains.ui.comment.CommentInView
import org.willcodes.bitbrains.ui.comment.CommentLook
import org.willcodes.bitbrains.ui.comment.FieldRow
import org.willcodes.bitbrains.ui.comment.CommentMarkdown
import org.willcodes.bitbrains.ui.comment.CommentPresentation
import org.willcodes.bitbrains.ui.comment.CommentTextLinks
import org.willcodes.bitbrains.ui.comment.CommentThreadSummary
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentThreads
import org.willcodes.bitbrains.ui.comment.CommentViewContext
import org.willcodes.bitbrains.ui.comment.CommentViewModel
import org.willcodes.bitbrains.ui.comment.IconControls
import org.willcodes.bitbrains.ui.comment.LabelText
import org.willcodes.bitbrains.ui.comment.LineLayout
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.SafeLinks
import org.willcodes.bitbrains.ui.comment.ThreadLayout
import org.willcodes.bitbrains.ui.comment.ThreadSurface
import org.willcodes.bitbrains.ui.comment.UiCommentBundle
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.plainLabel
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Image
import java.awt.LayoutManager
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.net.URL
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.event.HyperlinkEvent
import javax.swing.text.html.StyleSheet

/** The Swing side of [org.willcodes.bitbrains.ui.comment.CommentComponents]; every text it shows comes from [CommentPresentation]. */
internal object CommentComponentsImpl {
    private const val GAP = 4

    /** Space between a comment's header and its body: the header's own height leaves some already. */
    private const val HEADER_GAP = 2
    private const val SUMMARY_AVATAR_SIZE = 16
    private const val FOLDED_AVATAR_SIZE = 20

    /** [comment] in the look of a thread's first comment or, with [reply], of a reply; [trailing] stays at the right end of its header. */
    fun comment(
        scope: CoroutineScope,
        comment: CommentViewModel,
        context: CommentViewContext,
        thread: CommentThreadViewModel?,
        reply: Boolean,
        trailing: JComponent? = null,
    ): JComponent {
        val presentation = CommentPresentation(context.time)
        val header = presentation.header(comment)
        val content: JComponent = header.placeholder?.let { placeholder ->
            textLabel(LabelText(placeholder)).apply { foreground = UIUtil.getContextHelpForeground() }
        }?.let(::inTextColumn) ?: editableBody(scope, comment, context, thread)

        val title = JPanel(HorizontalLayout(GAP * 2, SwingConstants.CENTER)).apply {
            isOpaque = false
            add(textLabel(LabelText(header.author)).apply { font = JBUI.Fonts.label().asBold() })
            add(secondaryLabel(header.time))
            header.edited?.let { add(secondaryLabel(it)) }
            // The marker slot: drafts, Bitbucket drafts and agent authorship.
            header.markers.forEach { add(if (it in header.tags) tagLabel(it) else markerLabel(it)) }
        }
        val actions = slotPanel(scope, CommentActionSlot.HEADER, thread, comment, context)
        // Rows that belong to this comment alone (its tasks) sit below its body, apart from the replies.
        val shown = context.actions.create(scope, CommentActionSlot.BELOW_BODY, thread, comment)?.let { below ->
            JPanel(VerticalLayout(GAP)).apply {
                isOpaque = false
                add(content)
                add(below)
            }
        } ?: content
        val type = if (reply) CodeReviewChatItemUIUtil.ComponentType.FULL_SECONDARY else CodeReviewChatItemUIUtil.ComponentType.FULL
        val line = JBUI.scale(IconControls.SIZE)
        // The header is as tall with controls as without, so nothing moves when they show.
        val headerLine = JPanel(BorderLayout(JBUI.scale(GAP * 2), 0)).apply {
            isOpaque = false
            add(JPanel(LineLayout(0) { line }).apply {
                isOpaque = false
                add(title)
            }, BorderLayout.CENTER)
            val controls = listOfNotNull(actions, trailing)
            if (controls.isNotEmpty()) add(JPanel(HorizontalLayout(IconControls.GAP, SwingConstants.CENTER)).apply {
                isOpaque = false
                controls.forEach(::add)
            }, BorderLayout.EAST)
        }
        val withHeader = JPanel(VerticalLayout(HEADER_GAP)).apply {
            isOpaque = false
            add(framed(headerLine))
            add(shown)
        }
        // The small picture of a reply is no taller than the header, so it is centred on it.
        val picture = context.avatars.icon(comment.author, type.iconSize).let { if (reply) CentredIcon(it, line) else it }
        val padding = type.paddingInsets
        // An editor in place of the text is as wide as the reply field below: the space its frame leaves is taken from
        // the gaps beside it, and given back to all else ([framed]).
        val item = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(padding.top, padding.left, padding.bottom, padding.right - CommentLook.FIELD_FRAME)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(JBLabel().apply {
                    icon = picture
                    toolTipText = OutsideText.html(header.author)
                    border = JBUI.Borders.emptyRight(type.iconGap - CommentLook.FIELD_FRAME)
                }, BorderLayout.NORTH)
            }, BorderLayout.WEST)
            add(withHeader, BorderLayout.CENTER)
        }
        CodeReviewChatItemUIUtil.actionsVisibleOnHover(item, actions)
        return CommentPanel(BorderLayout(), CommentInView(context.actions, scope, thread, comment)).apply { add(item, BorderLayout.CENTER) }
    }

    /** [component] with the space beside it that the frame of a field leaves, so the two line up. */
    private fun framed(component: JComponent): JComponent = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(0, CommentLook.FIELD_FRAME)
        add(component, BorderLayout.CENTER)
    }

    /** [text] no wider than is easy to read. */
    private fun inTextColumn(text: JComponent): JComponent =
        framed(CollaborationToolsUIUtil.wrapWithLimitedSize(text, maxWidth = CodeReviewChatItemUIUtil.TEXT_CONTENT_WIDTH))

    /** A panel that tells the actions run while the focus is inside it which comment they are about. */
    private class CommentPanel(layout: LayoutManager, private val comment: CommentInView) : JPanel(layout), UiDataProvider {
        init {
            isOpaque = false
        }

        override fun uiDataSnapshot(sink: DataSink) {
            sink[CommentDataKeys.COMMENT] = comment
        }
    }

    /**
     * [comment]'s body, replaced by its editor while the actions say it is being edited; without actions that edit, the
     * body alone.
     */
    private fun editableBody(scope: CoroutineScope, comment: CommentViewModel, context: CommentViewContext, thread: CommentThreadViewModel?): JComponent {
        val editing = context.actions.editing(comment) ?: return inTextColumn(body(scope, comment.body, comment.mentions, context, key = comment.id, replacedLines = context.actions.replacedLines(thread, comment)))
        val holder = Wrapper().apply { isOpaque = false }
        var shown: CoroutineScope? = null
        scope.showOnUi(holder, editing.distinctUntilChanged()) { isEditing ->
            shown?.cancel()
            val child = scope.supervisedChildScope()
            shown = child
            val editor = if (isEditing) context.actions.editor(child, thread, comment) else null
            holder.setContent(editor ?: inTextColumn(body(child, comment.body, comment.mentions, context, key = comment.id, replacedLines = context.actions.replacedLines(thread, comment))))
            holder.revalidate()
            holder.repaint()
        }
        return holder
    }

    fun thread(scope: CoroutineScope, thread: CommentThreadViewModel, context: CommentViewContext, statusTrailing: JComponent? = null, source: JComponent? = null): JComponent {
        val presentation = CommentPresentation(context.time)
        val panel = CommentPanel(VerticalLayout(0), CommentInView(context.actions, scope, thread, thread.root))

        val status = presentation.status(thread)
        if (status.outdated != null || statusTrailing != null) {
            val line = JPanel(HorizontalLayout(GAP * 2, SwingConstants.CENTER)).apply {
                isOpaque = false
                status.outdated?.let { add(CommentLook.outdatedTag(it.text, it.tooltip)) }
            }
            val full = CodeReviewChatItemUIUtil.ComponentType.FULL
            panel.add(
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(GAP, full.fullLeftShift, 0, full.paddingInsets.right)
                    add(line, BorderLayout.CENTER)
                    statusTrailing?.let { add(it, BorderLayout.EAST) }
                },
            )
        }
        // Resolving acts on the whole thread: its control stays at the end of the first comment's header, also while the
        // pointer is elsewhere.
        val resolve = context.actions.create(scope, CommentActionSlot.RESOLVE, thread, thread.root)
        panel.add(comment(scope, thread.root, context, thread, reply = false, trailing = resolve))

        val replies = JPanel(VerticalLayout(0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyLeft(CodeReviewChatItemUIUtil.ComponentType.FULL.contentLeftShift)
        }
        panel.add(replies)
        if (context.state.isThreadExpanded(thread.id)) thread.expand()
        var repliesScope: CoroutineScope? = null
        scope.showOnUi(replies, thread.layout) { layout ->
            if (layout.hiddenCount == 0 && thread.replies.size > CommentThreads.FOLD_THRESHOLD) context.state.threadExpanded(thread.id)
            repliesScope?.cancel()
            val child = scope.supervisedChildScope()
            repliesScope = child
            showReplies(replies, layout, child, thread, context, presentation)
        }
        // After the comments: above them it would move the control just pressed from under the pointer.
        status.resolved?.let { resolved ->
            val full = CodeReviewChatItemUIUtil.ComponentType.FULL
            panel.add(secondaryLabel(resolved).apply { border = JBUI.Borders.empty(GAP, full.fullLeftShift, GAP, full.paddingInsets.right) })
        }
        fun reply(): JComponent? = context.actions.create(scope, CommentActionSlot.REPLY, thread, thread.root)
        val control = if (source == null) {
            reply()
        } else {
            // Under whatever these actions have for a reply, when they do not place it themselves.
            context.actions.reply(scope, thread, source) ?: FieldRow(listOf(source)).let { row ->
                reply()?.let { shown ->
                    JPanel(VerticalLayout(GAP)).apply {
                        isOpaque = false
                        add(shown)
                        add(row)
                    }
                } ?: row
            }
        }
        control?.let { reply ->
            // The frame of a reply field or editor there lines up with the comments' text and their controls.
            val padding = CodeReviewChatItemUIUtil.ComponentType.FULL.paddingInsets
            panel.add(JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(GAP, CodeReviewChatItemUIUtil.ComponentType.FULL.fullLeftShift - CommentLook.FIELD_FRAME, padding.bottom, padding.right - CommentLook.FIELD_FRAME)
                add(reply, BorderLayout.CENTER)
            })
        }
        return ThreadSurface(panel)
    }

    private fun showReplies(
        replies: JPanel,
        layout: ThreadLayout,
        scope: CoroutineScope,
        thread: CommentThreadViewModel,
        context: CommentViewContext,
        presentation: CommentPresentation,
    ) {
        replies.removeAll()
        layout.leading.forEach { replies.add(comment(scope, it, context, thread, reply = true)) }
        if (layout.hiddenCount > 0) {
            replies.add(ActionLink(presentation.showMoreReplies(layout.hiddenCount)) {
                context.state.threadExpanded(thread.id)
                thread.expand()
            }.apply {
                border = JBUI.Borders.empty(GAP, CodeReviewChatItemUIUtil.ComponentType.FULL_SECONDARY.contentLeftShift, GAP, 0)
            })
        }
        layout.trailing.forEach { replies.add(comment(scope, it, context, thread, reply = true)) }
        replies.revalidate()
        replies.repaint()
    }

    fun folded(thread: CommentThreadViewModel, context: CommentViewContext, location: String?, expand: () -> Unit): JComponent {
        val texts = CommentPresentation(context.time).folded(thread)
        val arrow = iconLink(AllIcons.General.ChevronRight, UiCommentBundle.message("thread.folded.expand"), expand)
        val full = CodeReviewChatItemUIUtil.ComponentType.FULL
        val row = JPanel(GridBagLayout()).apply {
            isOpaque = false
            // The avatar sits where the avatars of whole comments sit, and the row is as tall as their padding makes them.
            border = JBUI.Borders.empty(full.paddingInsets.top, full.paddingInsets.left, full.paddingInsets.bottom, 0)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
        var column = 0
        fun add(component: JComponent, grow: Boolean = false) {
            val constraints = GridBagConstraints().apply {
                gridx = column++
                gridy = 0
                anchor = GridBagConstraints.LINE_START
                fill = if (grow) GridBagConstraints.HORIZONTAL else GridBagConstraints.NONE
                weightx = if (grow) 1.0 else 0.0
                insets = JBUI.insetsRight(GAP * 2)
            }
            row.add(component, constraints)
        }
        add(JBLabel(context.avatars.icon(thread.root.author, full.iconSize)))
        add(textLabel(LabelText(texts.author)).apply { font = JBUI.Fonts.label().asBold() })
        location?.let { add(secondaryLabel(LabelText(OutsideText.line(it)))) }
        // The first words give way when the line is narrow, shortened with an ellipsis.
        add(secondaryLabel(LabelText(texts.firstWords, texts.tooltip)).apply { minimumSize = Dimension(0, minimumSize.height) }, grow = true)
        texts.states.forEach { add(if (it == texts.outdated) CommentLook.outdatedTag(it, null) else CollaborationToolsUIUtil.createTagLabel(it)) }
        add(secondaryLabel(LabelText(texts.replies)))
        add(arrow)
        val click = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e)) expand()
            }
        }
        UIUtil.uiTraverser(row).filter { it !== arrow }.forEach { it.addMouseListener(click) }
        return row
    }

    fun foldControl(fold: () -> Unit): JComponent = iconLink(AllIcons.General.ChevronDown, UiCommentBundle.message("thread.fold"), fold)

    /** A link showing only [icon]; [text] is its tooltip and accessible name. Works with the keyboard as any button. */
    private fun iconLink(icon: Icon, text: String, action: () -> Unit): ActionLink = ActionLink("") { action() }.apply {
        this.icon = icon
        toolTipText = text
        accessibleContext.accessibleName = text
    }

    fun summary(summary: CommentThreadSummary, context: CommentViewContext): JComponent {
        val texts = CommentPresentation(context.time).summary(summary)
        return JPanel(HorizontalLayout(GAP)).apply {
            isOpaque = false
            summary.participants.forEach { add(JBLabel(context.avatars.icon(it, SUMMARY_AVATAR_SIZE))) }
            add(textLabel(LabelText(texts.count)))
            texts.states.forEach { add(markerLabel(LabelText(it))) }
            toolTipText = texts.tooltip
        }
    }

    /** A tooltip showing [lines] of text from outside literally, one per line. */
    fun hoverTooltip(lines: List<String>): String? {
        if (lines.isEmpty()) return null
        val builder = HtmlBuilder()
        lines.forEachIndexed { index, line ->
            if (index > 0) builder.br()
            builder.append(OutsideText.line(line))
        }
        return builder.wrapWithHtmlBody().toString()
    }

    fun body(
        scope: CoroutineScope,
        markdown: String,
        mentions: MentionDirectory,
        context: CommentViewContext,
        key: EntityId?,
        replacedLines: (suspend () -> String?)? = null,
        onRendered: () -> Unit = {},
    ): JComponent {
        val textLinks = CommentTextLinks.registered()
        val model = CommentBodyModel(
            scope, markdown, mentions, context.images,
            showWhole = key != null && context.state.isBodyShownWhole(key),
            alwaysLoadOtherHostImages = context.alwaysLoadOtherHostImages,
            viewState = context.state,
            loadsImages = context.loadsImages,
            textLinks = textLinks,
            ownImages = context.ownImages,
            replacedLines = replacedLines,
        )
        val styles = StyleSheet().also(::applyThemeColors)
        val pane = BodyPane.create(styles, imageLoader(context))
        key?.let { pane.putClientProperty(CommentComponents.BODY_OF, it.asString()) }
        pane.onHyperlinkActivated { event ->
            val address = event.description ?: event.url?.toString()
            // A placeholder's link loads its image in place; every other link opens in the browser.
            CommentMarkdown.imageToShow(address)?.let(model::showImage) ?: openLink(address)
        }
        var hover: Job? = null
        pane.addHyperlinkListener { event ->
            // The full address of the link under the mouse, whatever its text says; for a placeholder's link, the address
            // the image is fetched from (a redirect's target while the user is asked to approve it). A link another
            // component wrote (such as an issue key) shows what that component says about it, as text.
            when (event.eventType) {
                HyperlinkEvent.EventType.ENTERED -> {
                    hover?.cancel()
                    val address = event.description ?: event.url?.toString()
                    val lines = SafeLinks.httpUrl(address)?.let(textLinks::hover)
                    if (lines != null) {
                        pane.toolTipText = null
                        hover = scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                            lines.collect { pane.toolTipText = hoverTooltip(it) }
                        }
                    } else {
                        pane.toolTipText = address
                            .let { CommentMarkdown.imageToShow(it)?.let(model::showLinkTarget) ?: SafeLinks.httpUrl(it) }
                            ?.let(org.willcodes.bitbrains.ui.text.OutsideText::html)
                    }
                }
                HyperlinkEvent.EventType.EXITED -> {
                    hover?.cancel()
                    hover = null
                    pane.toolTipText = null
                }
                else -> Unit
            }
        }
        val showMore = ActionLink(UiCommentBundle.message("comment.body.show.more")) {
            key?.let(context.state::bodyShownWhole)
            model.showMore()
        }.apply { isVisible = false }
        val tooLong = textLabel(LabelText(UiCommentBundle.message("comment.body.too.long"))).apply {
            foreground = UIUtil.getContextHelpForeground()
            isVisible = false
        }
        // A view left open while the theme changes takes the new theme's colours.
        pane.addPropertyChangeListener("UI") {
            applyThemeColors(styles)
            model.rendered.value?.let { pane.setHtmlBody(it.html) }
        }
        scope.showOnUi(pane, model.rendered) { rendered ->
            if (rendered != null) {
                pane.setHtmlBody(rendered.html)
                showMore.isVisible = model.canShowMore
                tooLong.isVisible = rendered.truncated && !model.canShowMore
                onRendered()
            }
        }
        return JPanel(VerticalLayout(GAP)).apply {
            isOpaque = false
            add(pane)
            add(showMore)
            add(tooLong)
        }
    }

    /**
     * Opens [address]: a link of this plugin is followed inside the IDE by [follow]; otherwise it opens with [browse] (the
     * browser) only when it is an `http` or `https` URL, and anything else is ignored.
     */
    fun openLink(
        address: String?,
        follow: (String) -> Boolean = { InIdeLinks.getInstanceOrNull()?.follow(it) == true },
        browse: (String) -> Unit = BrowserUtil::browse,
    ) {
        if (address != null && follow(address)) return
        SafeLinks.httpUrl(address)?.let(browse)
    }

    /** The pane asks for images while painting: it gets only images already loaded by the body's model. */
    private fun imageLoader(context: CommentViewContext): AsyncHtmlImageLoader = object : AsyncHtmlImageLoader {
        override suspend fun load(baseUrl: URL?, src: String): Image? = context.images.cached(src)
    }

    /** Gives [styles] the rules of a comment body in the current theme's colours, in place of those it had. */
    internal fun applyThemeColors(styles: StyleSheet): Unit = with(styles) {
        val link = ColorUtil.toHtmlColor(JBUI.CurrentTheme.Link.Foreground.ENABLED)
        val secondary = ColorUtil.toHtmlColor(UIUtil.getContextHelpForeground())
        val codeBackground = ColorUtil.toHtmlColor(JBUI.CurrentTheme.CustomFrameDecorations.paneBackground())
        addRule(".bb-mention { color: $link; font-weight: bold; }")
        addRule(".bb-mention-unknown { color: $secondary; font-weight: bold; }")
        addRule(".bb-link-host { color: $secondary; }")
        addRule(".bb-image-alt { font-style: italic; }")
        addRule(".bb-image-host { color: $secondary; }")
        addRule(".bb-image-status { color: $secondary; }")
        addRule(".bb-code-language { color: $secondary; margin-top: 4px; }")
        addRule("pre.bb-code { background-color: $codeBackground; padding: 4px; }")
        // A suggestion: a header naming it, over the lines it replaces on red and the proposed text on green.
        val added = ColorUtil.toHtmlColor(CommentLook.ADDED_BACKGROUND)
        val replaced = ColorUtil.toHtmlColor(CommentLook.REPLACED_BACKGROUND)
        addRule(".bb-suggestion { font-weight: bold; margin-top: 4px; }")
        addRule("pre.bb-suggestion-replaced { background-color: $replaced; padding: 6px 10px; margin: 4px 0 0 0; }")
        addRule("pre.bb-suggestion-code { background-color: $added; padding: 6px 10px; margin: 0; }")
        addRule("blockquote { color: $secondary; margin-left: 8px; }")
        addRule(".bb-table th { font-weight: bold; }")
    }

    private fun slotPanel(
        scope: CoroutineScope,
        slots: List<CommentActionSlot>,
        thread: CommentThreadViewModel?,
        comment: CommentViewModel,
        context: CommentViewContext,
    ): JComponent? {
        val controls = slots.mapNotNull { context.actions.create(scope, it, thread, comment) }
        if (controls.isEmpty()) return null
        return JPanel(HorizontalLayout(IconControls.GAP, SwingConstants.CENTER)).apply {
            isOpaque = false
            controls.forEach(::add)
        }
    }

    /** A label that never interprets its text as HTML. */
    private fun textLabel(text: LabelText): JBLabel = plainLabel(text.text).apply { toolTipText = text.tooltip }

    private fun secondaryLabel(text: LabelText): JBLabel = textLabel(text).apply { foreground = UIUtil.getContextHelpForeground() }

    /** A marker that must stand out (a draft, a pending comment): a tag with the framework's look. */
    private fun tagLabel(text: LabelText): JComponent = CollaborationToolsUIUtil.createTagLabel(text.text).apply {
        toolTipText = text.tooltip
    }

    private fun markerLabel(text: LabelText): JBLabel = textLabel(text).apply {
        foreground = NamedColorUtil.getInactiveTextColor()
        font = JBUI.Fonts.smallFont()
    }

    /**
     * Shows each value of [flow] in [component] on the UI thread, in the component's modality: updates wait while a
     * modal dialog above the component's window is open. A component not yet in any window is not shown, so it is
     * updated whatever dialogs are open.
     */
    private fun <T> CoroutineScope.showOnUi(component: JComponent, flow: Flow<T>, show: (T) -> Unit) {
        launch {
            flow.collect { value ->
                withContext(Dispatchers.EDT + modalityOf(component).asContextElement()) { show(value) }
            }
        }
    }

    private fun modalityOf(component: JComponent): ModalityState =
        if (SwingUtilities.getWindowAncestor(component) == null) ModalityState.any() else ModalityState.stateForComponent(component)
}
