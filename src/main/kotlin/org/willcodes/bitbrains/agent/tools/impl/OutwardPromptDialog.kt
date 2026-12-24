package org.willcodes.bitbrains.agent.tools.impl

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.serviceOrNull
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.TopGap
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.agent.tools.AgentToolsBundle.message
import org.willcodes.bitbrains.core.links.ReviewNavigator
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Insets
import java.awt.LayoutManager
import java.awt.Rectangle
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseEvent
import java.awt.font.FontRenderContext
import java.awt.geom.AffineTransform
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.ToolTipManager
import kotlin.math.ceil

/**
 * The prompt for one agent action, modal over the project's window: first who asks for what, in one bold line, then the
 * facts and texts. Everything from outside is shown as plain text, all but the name in that line in read-only text
 * areas, so nothing in it is rendered as markup, and none of it starts a line where the plugin's own labels do. "Don't allow" is the default button and Escape refuses; when
 * the user does not answer within the timeout the prompt closes as refused.
 */
internal class OutwardPromptDialog(project: Project, private val model: PromptModel, timeoutMillis: Long) :
    DialogWrapper(project, true) {
    private val timer = Timer(timeoutMillis.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) { close(CANCEL_EXIT_CODE) }.apply { isRepeats = false }

    /** Refuses and stops every agent's prompts until the IDE restarts. */
    private val stopAction: Action = object : DialogWrapperExitAction(message("prompt.refuse.stop"), STOP_EXIT_CODE) {}

    /** Allow can be pressed only after a moment, so a click or key meant for something else cannot allow. */
    private val allowDelay = Timer(ALLOW_DELAY_MILLIS) { okAction.isEnabled = true }.apply { isRepeats = false }

    init {
        title = message("prompt.title")
        setOKButtonText(message("prompt.allow"))
        setCancelButtonText(message("prompt.refuse"))
        okAction.isEnabled = false
        init()
        timer.start()
        allowDelay.start()
    }

    override fun createActions(): Array<Action> {
        okAction.putValue(DEFAULT_ACTION, null)
        // No mnemonic, so no typed letter allows.
        okAction.putValue(Action.MNEMONIC_KEY, null)
        cancelAction.putValue(DEFAULT_ACTION, true)
        return arrayOf(okAction, stopAction, cancelAction)
    }

    /** The buttons in the order shown: Allow; Don't Allow, and Stop Asking; Don't Allow. */
    internal val answers: List<Action> get() = createActions().toList()

    /** A new copy of what the dialog shows above its buttons. */
    internal fun content(): JComponent = createCenterPanel()

    override fun getPreferredFocusedComponent(): JComponent? = getButton(cancelAction)

    override fun createCenterPanel(): JComponent = facts(model.facts()).also(::cutLongValues).let { facts -> panel {
        row { cell(headline()).align(AlignX.FILL) }
        // Apart from the bold line above, so the two do not read as one.
        row { cell(facts).align(AlignX.FILL) }.topGap(TopGap.SMALL)
        if (model.sections.isNotEmpty()) {
            // Each text apart under its own heading; what a heading says of the place is plain text too, never markup.
            // Many texts (several drafts) scroll together, so the dialog keeps its size.
            val rows = if (model.sections.size == 1) TEXT_ROWS else MIN_TEXT_ROWS
            val texts = com.intellij.ui.dsl.builder.panel {
                model.sections.forEach { section ->
                    row { cell(facts(listOf(section.title()))).align(AlignX.FILL) }
                    row { cell(JBScrollPane(plainText(section.text, rows = rows))).align(AlignX.FILL) }
                }
            }
            val scroll = JBScrollPane(texts).apply {
                border = JBUI.Borders.empty()
                preferredSize = Dimension(texts.preferredSize.width, texts.preferredSize.height.coerceAtMost(textsHeight(facts)))
            }
            row { cell(scroll).align(Align.FILL) }.resizableRow()
        }
        row { comment(message("prompt.warning")) }
    } }.apply {
        // Laid out once at its width first, as only then is it known how many lines the wrapped values take.
        setSize(JBUI.scale(WIDTH), preferredSize.height)
        UIUtil.layoutRecursively(this)
        preferredSize = Dimension(JBUI.scale(WIDTH), preferredSize.height)
    }

    /** How tall the texts may be below [facts]: less where the facts are many lines, so the dialog keeps to the screen. */
    private fun textsHeight(facts: JComponent): Int {
        val beyond = (facts.preferredSize.height - JBUI.scale(USUAL_FACTS_HEIGHT)).coerceAtLeast(0)
        return (JBUI.scale(MAX_TEXTS_HEIGHT) - beyond).coerceAtLeast(JBUI.scale(MIN_TEXTS_HEIGHT))
    }

    override fun dispose() {
        timer.stop()
        allowDelay.stop()
        super.dispose()
    }

    /** Who asks for what, in bold on one line; whole in the tooltip where the name is cut off. */
    private fun headline(): JComponent {
        val name = object : NameLabel() {
            override fun getToolTipText(event: MouseEvent?): String? =
                model.headline().takeIf { isCut }?.let { HtmlChunk.text(it).wrapWith(HtmlChunk.html()).toString() }
        }
        // Set before the text, which holds the name the agent gave itself: a label reads its text as HTML when it is set.
        name.putClientProperty("html.disable", true)
        name.text = model.namePart
        // A tooltip made when asked for shows only on a component known to have one.
        ToolTipManager.sharedInstance().registerComponent(name)
        val asked = JBLabel(model.askedPart)
        listOf(name, asked).forEach { it.font = JBUI.Fonts.label().asBold() }
        return JPanel(NameThenActionLayout(name, asked)).apply {
            isOpaque = false
            add(name)
            add(asked)
            getAccessibleContext().accessibleName = model.headline()
        }
    }

    /**
     * [facts] below one another, each label in a column of its own and its value beside it, wrapped within the value's
     * column. So no line of a value, whatever it says, ever starts where the labels do.
     */
    private fun facts(facts: List<PromptFact>): JComponent = JPanel(LabelAndValueLayout()).apply {
        isOpaque = false
        facts.forEach { fact ->
            val value = plainText(fact.value, rows = 0).apply { font = JBUI.Fonts.label() }
            add(JBLabel(fact.label).apply { labelFor = value })
            add(value)
        }
        // Another width can wrap the values into another number of lines.
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) = revalidate()
        })
    }

    /**
     * Cuts the values of [facts] longer than most names are off after [MAX_VALUE_LINES] lines at the dialog's width, ending
     * in an ellipsis; each is whole in its tooltip.
     */
    private fun cutLongValues(facts: JComponent) {
        val width = LabelAndValueLayout.valueWidth(facts, JBUI.scale(WIDTH))
        facts.components.filterIsInstance<JBTextArea>().filter { it.text.length > PromptModel.MAX_TITLE }.forEach { area ->
            val whole = area.text
            fun fits(): Boolean {
                area.setSize(width, Short.MAX_VALUE.toInt())
                return area.preferredSize.height <= area.getFontMetrics(area.font).height * MAX_VALUE_LINES + area.insets.run { top + bottom }
            }
            if (fits()) return@forEach
            var fitting = 0
            var beyond = whole.length
            while (beyond - fitting > 1) {
                val length = (fitting + beyond) / 2
                area.text = whole.take(length) + ELLIPSIS
                if (fits()) fitting = length else beyond = length
            }
            // Not between the two halves of one character.
            if (fitting > 0 && whole[fitting - 1].isHighSurrogate()) fitting--
            area.text = whole.take(fitting) + ELLIPSIS
            area.toolTipText = wholeText(whole)
        }
    }

    /** [text] for a tooltip: plain text whatever it holds, in lines short enough for a screen. */
    private fun wholeText(text: String): String {
        val lines = text.chunked(TOOLTIP_LINE).map { HtmlChunk.text(it) }
        return HtmlChunk.html().children(lines.flatMapIndexed { index, line -> if (index == 0) listOf(line) else listOf(HtmlChunk.br(), line) }).toString()
    }

    private fun plainText(text: String, rows: Int) = JBTextArea(text).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        if (rows > 0) this.rows = rows else isOpaque = false
        caretPosition = 0
    }

    companion object {
        /** The exit code of the answer that stops agents' prompts. */
        const val STOP_EXIT_CODE: Int = NEXT_USER_EXIT_CODE

        const val ALLOW_DELAY_MILLIS = 700
        private const val TEXT_ROWS = 10
        private const val MIN_TEXT_ROWS = 4
        private const val MAX_TEXTS_HEIGHT = 420
        private const val MIN_TEXTS_HEIGHT = 120
        private const val USUAL_FACTS_HEIGHT = 200

        /** As many lines as a very long value takes at most. */
        const val MAX_VALUE_LINES = 4
        private const val TOOLTIP_LINE = 100
        private const val ELLIPSIS = "\u2026"
        const val WIDTH = 560
    }
}

/** Lays out labels, each followed by its value, in two columns: the labels as wide as the widest, the values with all the rest. */
private class LabelAndValueLayout : LayoutManager {
    override fun addLayoutComponent(name: String?, component: Component) = Unit

    override fun removeLayoutComponent(component: Component) = Unit

    override fun preferredLayoutSize(parent: Container): Dimension {
        val width = if (parent.width > 0) parent.width else JBUI.scale(OutwardPromptDialog.WIDTH)
        return Dimension(valueStart(parent) + JBUI.scale(MIN_VALUE_WIDTH), rows(parent, width).sumOf { it.height })
    }

    override fun minimumLayoutSize(parent: Container): Dimension = preferredLayoutSize(parent)

    override fun layoutContainer(parent: Container) {
        val start = valueStart(parent)
        var y = 0
        rows(parent, parent.width).forEach { row ->
            // The label is level with the value's first line.
            row.label.setBounds(0, y + row.value.insets.top, row.label.preferredSize.width, row.label.preferredSize.height)
            row.value.setBounds(start, y, valueWidth(parent, parent.width), row.height)
            y += row.height
        }
    }

    private class Row(val label: Component, val value: JComponent, val height: Int)

    /** The rows with the height each takes in a panel [width] wide. */
    private fun rows(parent: Container, width: Int): List<Row> = parent.components.toList().chunked(2) { (label, value) ->
        value as JComponent
        // A text area says how high its wrapped text is only for the width it has.
        value.setSize(valueWidth(parent, width), Short.MAX_VALUE.toInt())
        Row(label, value, maxOf(label.preferredSize.height + value.insets.top, value.preferredSize.height))
    }

    companion object {
        private const val GAP = 8
        private const val MIN_VALUE_WIDTH = 60

        private fun valueStart(parent: Container): Int =
            parent.components.filterIndexed { index, _ -> index % 2 == 0 }.maxOf { it.preferredSize.width } + JBUI.scale(GAP)

        /** How wide the values are in [parent] when it is [width] wide. */
        fun valueWidth(parent: Container, width: Int): Int = (width - valueStart(parent)).coerceAtLeast(1)
    }
}

/** A label for a name that can be cut off. */
private open class NameLabel : JBLabel() {
    var isCut: Boolean = false

    /** What the text may be painted wider than the label measures it, kept free at the end where the name is cut off. */
    var slack: Int = 0

    /** How wide the text is on a screen of high resolution, which can be more than the label's own measure says. */
    fun paintedWidth(text: String = this.text): Int =
        ceil(font.getStringBounds(text, FontRenderContext(AffineTransform.getScaleInstance(2.0, 2.0), true, true)).width).toInt() + 1

    /** The text as it is cut off in [room], with its ellipsis. */
    fun cutTo(room: Int): String =
        SwingUtilities.layoutCompoundLabel(this, getFontMetrics(font), text, null, CENTER, LEFT, CENTER, TRAILING, Rectangle(0, 0, room, height + 1), Rectangle(), Rectangle(), 0)

    fun measuredWidth(text: String): Int = SwingUtilities.computeStringWidth(getFontMetrics(font), text)

    override fun getInsets(): Insets = super.getInsets().apply { right += slack }

    override fun getInsets(insets: Insets?): Insets = super.getInsets(insets).apply { right += slack }
}

/**
 * Puts [name] and [asked] in one line, one right after the other. What is asked always has its full width and more, as
 * text can be painted a little wider than measured; the name has what is left, so only the name is ever cut off. What is
 * asked then follows where the name's text ends, so its closing quotation mark is not left standing apart.
 */
private class NameThenActionLayout(private val name: NameLabel, private val asked: JBLabel) : LayoutManager {
    override fun addLayoutComponent(name: String?, component: Component) = Unit

    override fun removeLayoutComponent(component: Component) = Unit

    /** Asks for the room of what is asked and a little for the name; what the line is given beyond that is used too. */
    override fun preferredLayoutSize(parent: Container): Dimension = Dimension(
        askedWidth() + JBUI.scale(MIN_NAME_WIDTH),
        maxOf(name.preferredSize.height, asked.preferredSize.height),
    )

    override fun minimumLayoutSize(parent: Container): Dimension = preferredLayoutSize(parent)

    override fun layoutContainer(parent: Container) {
        name.slack = 0
        val whole = maxOf(name.preferredSize.width, name.paintedWidth())
        val room = (parent.width - askedWidth()).coerceAtLeast(0)
        name.isCut = whole > room
        var nameWidth = whole
        if (name.isCut) {
            val cut = name.cutTo(room - slackFor(room))
            val measured = name.measuredWidth(cut)
            nameWidth = maxOf(measured, name.paintedWidth(cut)).coerceAtMost(room)
            name.slack = (nameWidth - measured).coerceAtLeast(0)
        }
        name.setBounds(0, 0, nameWidth, parent.height)
        asked.setBounds(nameWidth, 0, parent.width - nameWidth, parent.height)
    }

    private fun askedWidth(): Int = asked.preferredSize.width.let { it + slackFor(it) }

    private fun slackFor(width: Int): Int = width / SLACK_PART + 1

    private companion object {
        const val MIN_NAME_WIDTH = 60

        /** Text is taken to be painted at most this part wider than measured. */
        const val SLACK_PART = 20
    }
}

/**
 * Asks in an [OutwardPromptDialog] once no other dialog is open in the IDE; [show] shows it and returns once it is closed.
 * Cancelling closes an open dialog.
 */
internal class DialogOutwardPrompt(private val project: Project, private val show: (OutwardPromptDialog) -> Unit = { it.show() }) : OutwardPrompt {
    override suspend fun ask(model: PromptModel, timeoutMillis: Long, stillAllowed: () -> Boolean): PromptAnswer =
        withContext(Dispatchers.EDT + ModalityState.nonModal().asContextElement()) {
            if (project.isDisposed || !stillAllowed()) return@withContext PromptAnswer.REFUSE
            val dialog = OutwardPromptDialog(project, model, timeoutMillis)
            // Showing the dialog holds this coroutine until it closes, so another one, which runs also under a modal
            // dialog, closes it when the call is cancelled.
            val closing = launch(Dispatchers.EDT + ModalityState.any().asContextElement(), start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!dialog.isDisposed) dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
                }
            }
            try {
                // Cancelled before this, the dialog is closed already and can no longer be shown.
                ensureActive()
                show(dialog)
            } finally {
                closing.cancel()
            }
            when (dialog.exitCode) {
                DialogWrapper.OK_EXIT_CODE -> PromptAnswer.ALLOW
                OutwardPromptDialog.STOP_EXIT_CODE -> PromptAnswer.STOP_ASKING
                else -> PromptAnswer.REFUSE
            }
        }
}

/** Tells the user in an IDE notification what an agent did, with an action that opens the place. */
internal class ProjectOutwardNotifier(private val project: Project, private val scope: CoroutineScope) : OutwardNotifier {
    override fun notify(notice: OutwardNotice) {
        val notification = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP).createNotification(
            StringUtil.escapeXmlEntities(notice.title),
            StringUtil.escapeXmlEntities(notice.content),
            NotificationType.INFORMATION,
        )
        notification.addAction(NotificationAction.createSimpleExpiring(message("notice.open")) {
            scope.launch { project.serviceOrNull<ReviewNavigator>()?.navigate(notice.link) }
        })
        notification.notify(project)
    }

    companion object {
        const val NOTIFICATION_GROUP: String = "BitBrains Agents"
    }
}
