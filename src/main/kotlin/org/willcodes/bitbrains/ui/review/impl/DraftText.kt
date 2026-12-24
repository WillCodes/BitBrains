package org.willcodes.bitbrains.ui.review.impl

import com.intellij.openapi.application.EDT
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.ui.comment.CommentComponents
import org.willcodes.bitbrains.ui.comment.CommentMarkdown
import org.willcodes.bitbrains.ui.comment.CommentViewContext
import org.willcodes.bitbrains.ui.comment.Formatting
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.review.UiReviewBundle
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.plainLabel
import java.awt.BorderLayout
import java.awt.Container
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The text of a draft, formatted as it will read once published, without loading any image. It is the draft's own text at
 * any time: as written until the formatted one is ready. When formatting would hide some of the text it stays as written
 * until the user asks for that draft's formatted one. [note] says so, and has the link that switches between the two when
 * they differ at all; it is a component of its own, for where the draft is decided on.
 */
internal class DraftText(private val scope: CoroutineScope, private val context: CommentViewContext, private val onSizeChanged: () -> Unit) : JPanel(BorderLayout()) {
    private data class Shown(val id: DraftId, val whole: String, val isMarkdown: Boolean, val mentions: MentionDirectory)

    /** What the text on show leaves out of the draft's own, whichever way it is shown. */
    private enum class LeftOut {
        NOTHING,

        /** Its end, as it is too long. */
        END,

        /** Characters that cannot be seen, such as those that turn the direction of writing. */
        UNSEEN,
    }

    private val source = WrappedLines()
    private val hidden = plainLabel("")
    private val switch = ActionLink("") { switchOver() }

    /** One line, as high with nothing to say, so what is around it never moves; the link is always whole, what it says is cut when there is no room. */
    val note: JComponent = object : JPanel(BorderLayout(JBUI.scale(TriageLook.GROUP_GAP), 0)) {
        override fun getPreferredSize(): Dimension =
            Dimension(super.getPreferredSize().width, maxOf(switch.preferredSize.height, hidden.preferredSize.height) + insets.top + insets.bottom)
    }.apply {
        isOpaque = false
        add(switch, BorderLayout.WEST)
        add(hidden, BorderLayout.CENTER)
    }

    private var shown: Shown? = null
    private var rendering: CoroutineScope? = null
    private var formatted: JComponent? = null
    private var formatting = Formatting.NONE
    private var leftOut = LeftOut.NOTHING

    /** Whether the user wants texts as written; kept from one draft to the next. */
    private var asWritten = false

    /** Whether the user asked for this draft's formatted text although some of it is hidden there; only for this one. */
    private var formattedAnyway = false

    private val isAsWritten: Boolean get() = if (formatting == Formatting.PARTLY_HIDDEN) !formattedAnyway else asWritten

    init {
        isOpaque = false
        arrange()
    }

    private fun switchOver() {
        if (formatting == Formatting.PARTLY_HIDDEN) formattedAnyway = !formattedAnyway else asWritten = !asWritten
        update()
    }

    /** Shows [whole], the text of the draft [id], as far as it can be shown; formatted when it [isMarkdown]. */
    fun show(id: DraftId, whole: String, isMarkdown: Boolean, mentions: MentionDirectory) {
        val asked = Shown(id, whole, isMarkdown, mentions)
        val before = shown
        if (asked == before) return
        shown = asked
        val text = OutsideText.block(whole)
        leftOut = leftOutOf(whole, text)
        rendering?.cancel()
        rendering = null
        if (whole != before?.whole || id != before.id || !isMarkdown) {
            source.text = text
            formattedAnyway = false
            formatted = null
            formatting = Formatting.NONE
            update()
        }
        if (isMarkdown) format(text, mentions)
    }

    private fun leftOutOf(whole: String, shown: String): LeftOut = when {
        // Each character is shown as one, but for a line break of two and those that turn the direction.
        whole.count { !OutsideText.isDirectionControl(it) } - whole.windowed(2).count { it == "\r\n" } > shown.length -> LeftOut.END
        whole.any { OutsideText.isDirectionControl(it) || it.isISOControl() && it !in "\t\r\n" } -> LeftOut.UNSEEN
        else -> LeftOut.NOTHING
    }

    private fun format(text: String, mentions: MentionDirectory) {
        val child = scope.supervisedChildScope()
        rendering = child
        child.launch(Dispatchers.EDT) {
            val found = withContext(Dispatchers.Default) { CommentMarkdown.formattingOf(text, mentions) }
            var body: JComponent? = null
            body = CommentComponents.body(child, text, mentions, context, onRendered = {
                if (rendering === child) {
                    formatted = body
                    formatting = found
                    update()
                }
            })
        }
    }

    private fun update() {
        arrange()
        onSizeChanged()
    }

    private fun arrange() {
        val isAsWritten = isAsWritten
        val text = formatted?.takeUnless { isAsWritten } ?: source
        if (text.parent !== this) {
            (layout as BorderLayout).getLayoutComponent(BorderLayout.CENTER)?.let(::remove)
            add(text, BorderLayout.CENTER)
        }
        switch.isVisible = formatting != Formatting.NONE
        switch.text = UiReviewBundle.message(if (isAsWritten) "triage.text.formatted" else "triage.text.source")
        switch.toolTipText = if (isAsWritten) UiReviewBundle.message("triage.text.formatted.tooltip") else UiReviewBundle.message("triage.text.source.tooltip", leftOutText() ?: UiReviewBundle.message("triage.text.source.published"))
        val said = when {
            leftOut == LeftOut.END -> UiReviewBundle.message("triage.text.cut", OutsideText.MAX_BLOCK)
            formatting != Formatting.PARTLY_HIDDEN -> leftOutText()
            isAsWritten -> UiReviewBundle.message("triage.text.would.hide")
            else -> UiReviewBundle.message("triage.text.hidden")
        }
        hidden.isVisible = said != null
        // Never empty, or the line would be lower without it.
        hidden.text = said ?: " "
        val more = if (formatting == Formatting.PARTLY_HIDDEN) UiReviewBundle.message("triage.text.hidden.tooltip") else null
        hidden.toolTipText = said?.let { listOfNotNull(it, leftOutText(), more).distinct().joinToString(". ") }
        note.revalidate()
        note.repaint()
        revalidate()
        repaint()
    }

    /** What the text as written does not show of the draft either; null when it shows all of it. */
    private fun leftOutText(): String? = when (leftOut) {
        LeftOut.NOTHING -> null
        LeftOut.END -> UiReviewBundle.message("triage.text.cut", OutsideText.MAX_BLOCK)
        LeftOut.UNSEEN -> UiReviewBundle.message("triage.text.unseen")
    }

    /** Lays the text out for [width] although it is not on show, so its height is known. */
    fun layOutFor(width: Int) {
        setSize(width, height)
        layOut(this)
    }

    private fun layOut(container: Container) {
        container.doLayout()
        for (child in container.components) if (child is Container) layOut(child)
    }

    /** The height of the first [lines] lines of the text. */
    fun heightOf(lines: Int): Int = lines * source.getFontMetrics(source.font).height
}
