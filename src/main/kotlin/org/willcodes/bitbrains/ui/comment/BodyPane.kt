package org.willcodes.bitbrains.ui.comment

import com.intellij.collaboration.ui.HtmlEditorPaneUtil
import com.intellij.collaboration.ui.html.AsyncHtmlImageLoader
import com.intellij.ide.ui.AntialiasingType
import com.intellij.ui.components.JBHtmlPane
import com.intellij.ui.components.JBHtmlPaneConfiguration
import com.intellij.ui.components.JBHtmlPaneStyleConfiguration
import com.intellij.util.ui.ExtendableHTMLViewFactory
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBUI
import javax.swing.JEditorPane
import javax.swing.text.DefaultCaret
import javax.swing.text.Element
import javax.swing.text.View
import javax.swing.text.html.HTML
import javax.swing.text.html.InlineView
import javax.swing.text.html.StyleSheet

/**
 * The read-only pane that shows text written by people. Unlike the review framework's own pane, it keeps line breaks:
 * there, the view that adds tooltips replaces the one that breaks the line, and the text after a break runs on.
 */
internal object BodyPane {
    fun create(styles: StyleSheet? = null, images: AsyncHtmlImageLoader? = null): JEditorPane {
        val configuration = JBHtmlPaneConfiguration.builder()
            .customStyleSheet("p { padding: 0; } p.custom_image { padding: 4px 0; }")
            .customStyleSheetProvider { styles ?: StyleSheet() }
            .extensions(
                LineBreaks,
                ExtendableHTMLViewFactory.Extensions.WORD_WRAP,
                HtmlEditorPaneUtil.CONTENT_TOOLTIP,
                HtmlEditorPaneUtil.inlineIconExtension(BodyPane::class.java),
                HtmlEditorPaneUtil.IMAGES_EXTENSION,
            )
            .build()
        return JBHtmlPane(JBHtmlPaneStyleConfiguration.builder().build(), configuration).apply {
            isEditable = false
            isOpaque = false
            margin = JBUI.emptyInsets()
            GraphicsUtil.setAntialiasingType(this, AntialiasingType.getAATextInfoForSwingComponent())
            (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
            if (images != null) document.putProperty(AsyncHtmlImageLoader.KEY, images)
        }
    }

    /** Must come first: the first extension that gives an element a view of its own decides. */
    private object LineBreaks : ExtendableHTMLViewFactory.Extension {
        override fun invoke(element: Element, view: View): View? =
            if (element.name.equals(HTML.Tag.BR.toString(), ignoreCase = true)) LineBreakView(element) else null
    }

    private class LineBreakView(element: Element) : InlineView(element) {
        override fun getBreakWeight(axis: Int, pos: Float, len: Float): Int =
            if (axis == X_AXIS) ForcedBreakWeight else super.getBreakWeight(axis, pos, len)
    }
}
