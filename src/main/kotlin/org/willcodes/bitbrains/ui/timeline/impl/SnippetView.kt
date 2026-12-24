package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CoroutineStart
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.LineNumberConverter
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.CustomHighlighterRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.LineMarkerRenderer
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.ui.timeline.DiffSnippet
import org.willcodes.bitbrains.ui.timeline.SnippetLine
import org.willcodes.bitbrains.ui.timeline.UiTimelineBundle
import java.awt.BorderLayout
import java.awt.Graphics
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * A code thread's snippet in a read-only editor without a caret: old and new line numbers side by side, added and
 * removed lines on the colour scheme's diff backgrounds ([SnippetColors]), and the lines the thread is about outlined
 * and marked by a bar in the gutter. An outdated thread's snippet is muted. The colours follow a change of colour
 * scheme or theme. The editor is released when the scope ends, also when it ends before the view is first shown.
 */
internal class SnippetView private constructor(
    val editor: EditorEx,
    private val snippet: DiffSnippet,
    private val outdated: Boolean,
    val component: JComponent,
) {
    /** The colours now shown. */
    var palette: SnippetPalette = palette()
        private set

    private val highlighters = ArrayList<RangeHighlighter>()

    private fun palette(): SnippetPalette = SnippetColors.palette(EditorColorsManager.getInstance().globalScheme, outdated)

    /** Shows the colours of the scheme now in use. */
    fun recolour() {
        if (editor.isDisposed) return
        palette = palette()
        val markup = editor.markupModel
        highlighters.forEach { markup.removeHighlighter(it) }
        highlighters.clear()
        val palette = palette
        snippet.lines.forEachIndexed { index, line ->
            val colour = palette.background(line.kind)
            if (colour != palette.background) {
                highlighters += markup.addLineHighlighter(index, HighlighterLayer.SELECTION - 2, TextAttributes(null, colour, null, null, 0))
            }
        }
        val length = editor.document.textLength
        if (palette.text != editor.colorsScheme.defaultForeground && length > 0) {
            highlighters += markup.addRangeHighlighter(0, length, HighlighterLayer.SELECTION - 1,
                TextAttributes(palette.text, null, null, null, 0), HighlighterTargetArea.EXACT_RANGE)
        }
        for (index in snippet.anchorFrom..snippet.anchorTo) {
            if (index !in snippet.lines.indices) continue
            highlighters += markup.addLineHighlighter(index, HighlighterLayer.SELECTION - 1, null).apply {
                lineMarkerRenderer = LineMarkerRenderer { _, g, r ->
                    g.color = palette.marker
                    g.fillRect(r.x, r.y, JBUI.scale(MARKER_WIDTH), r.height)
                }
                customRenderer = Outline(palette)
            }
        }
        editor.component.repaint()
    }

    companion object {
        private const val MARKER_WIDTH = 3

        fun create(project: Project, cs: CoroutineScope, snippet: DiffSnippet, outdated: Boolean): SnippetView {
            val factory = EditorFactory.getInstance()
            val document = factory.createDocument(snippet.lines.joinToString("\n") { it.text })
            val editor = factory.createViewer(document, project, EditorKind.PREVIEW) as EditorEx
            val listening = Disposer.newDisposable("Code thread snippet")
            editor.settings.apply {
                isLineNumbersShown = true
                isLineMarkerAreaShown = true
                isFoldingOutlineShown = false
                isRightMarginShown = false
                isCaretRowShown = false
                isUseSoftWraps = false
                isIndentGuidesShown = false
                isVirtualSpace = false
                isAdditionalPageAtBottom = false
                isWheelFontChangeEnabled = false
                isShowIntentionBulb = false
                additionalLinesCount = 0
                additionalColumnsCount = 0
                setGutterIconsShown(false)
            }
            editor.setCaretEnabled(false)
            editor.setVerticalScrollbarVisible(false)
            editor.setBorder(JBUI.Borders.empty())
            editor.contentComponent.isOpaque = false
            editor.gutterComponentEx.setPaintBackground(false)
            editor.contentComponent.accessibleContext.accessibleName = UiTimelineBundle.message("code.thread.snippet.name")
            editor.gutter.setLineNumberConverter(Numbers(snippet) { it.oldLine }, Numbers(snippet) { it.newLine })

            val component = JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.customLine(JBColor.border(), 1)
                add(editor.component, BorderLayout.CENTER)
            }
            val view = SnippetView(editor, snippet, outdated, component)
            view.recolour()
            val connection = ApplicationManager.getApplication().messageBus.connect(listening)
            connection.subscribe(EditorColorsManager.TOPIC, EditorColorsListener { view.later() })
            connection.subscribe(LafManagerListener.TOPIC, LafManagerListener { view.later() })
            // Last, once everything is set up: started at once, so the release runs even when the scope is cancelled
            // already or before this would be dispatched.
            cs.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable + Dispatchers.EDT) {
                        Disposer.dispose(listening)
                        if (!editor.isDisposed) factory.releaseEditor(editor)
                    }
                }
            }
            return view
        }
    }

    /** Recolours once the switch is complete, on the UI thread. */
    private fun later() {
        ApplicationManager.getApplication().invokeLater({ recolour() }, { editor.isDisposed })
    }

    /** One column of line numbers: the number each line has on one side, none for a line missing from that side. */
    private class Numbers(private val snippet: DiffSnippet, private val side: (SnippetLine) -> Int?) : LineNumberConverter {
        override fun convert(editor: Editor, lineNumber: Int): Int? = snippet.lines.getOrNull(lineNumber - 1)?.let(side)

        override fun getMaxLineNumber(editor: Editor): Int? = snippet.lines.mapNotNull(side).maxOrNull()
    }

    /** Outlines a marked line across the editor's whole width. */
    private class Outline(private val palette: SnippetPalette) : CustomHighlighterRenderer {
        override fun paint(editor: Editor, highlighter: RangeHighlighter, g: Graphics) {
            val line = editor.document.getLineNumber(highlighter.startOffset)
            val y = editor.visualLineToY(editor.logicalToVisualPosition(com.intellij.openapi.editor.LogicalPosition(line, 0)).line)
            val area: Rectangle = editor.scrollingModel.visibleArea
            g.color = palette.marker
            g.drawRect(area.x, y, maxOf(0, area.width - 1), editor.lineHeight - 1)
        }
    }
}
