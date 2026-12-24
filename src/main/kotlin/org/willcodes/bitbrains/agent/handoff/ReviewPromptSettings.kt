package org.willcodes.bitbrains.agent.handoff

import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.text
import com.intellij.ui.dsl.builder.rows
import org.willcodes.bitbrains.core.settings.BitBrainsSettings

/**
 * The "Review with Agent" section of a settings page: the request handed to the agent, editable, with a link that
 * puts the built-in request back and the placeholders it may use named below it. The text is stored on Apply; a
 * request left as the built-in one, or emptied, is stored as "use the built-in one".
 */
internal object ReviewPromptSettings {
    /** The number of lines the request's text area shows. */
    private const val ROWS = 5

    /** Adds the section to [panel]; returns the text area, for tests. */
    fun addTo(panel: Panel): Cell<JBTextArea> {
        lateinit var area: Cell<JBTextArea>
        panel.group(AgentHandoffBundle.message("settings.prompt.title")) {
            row {
                label(AgentHandoffBundle.message("settings.prompt.label"))
            }
            row {
                // Judged on the stored form: a blank request, or the built-in one with other spacing, is stored as the
                // built-in one, so the page is not left modified once it was applied.
                area = textArea()
                    .rows(ROWS)
                    .align(AlignX.FILL)
                    .text(ReviewPrompt.template())
                    .onReset { area.component.text = ReviewPrompt.template() }
                    .onIsModified { ReviewPrompt.toStored(area.component.text) != BitBrainsSettings.getInstance().current.reviewPrompt }
                    .onApply {
                        val stored = ReviewPrompt.toStored(area.component.text)
                        BitBrainsSettings.getInstance().update { it.copy(reviewPrompt = stored) }
                    }
                    .comment(AgentHandoffBundle.message("settings.prompt.placeholders", ReviewPrompt.NUMBER, ReviewPrompt.LINK, ReviewPrompt.REPOSITORY), MAX_LINE_LENGTH_WORD_WRAP)
                area.component.lineWrap = true
                area.component.wrapStyleWord = true
            }
            row {
                link(AgentHandoffBundle.message("settings.prompt.reset")) { area.component.text = ReviewPrompt.defaultTemplate() }
                    // Greyed, not hidden, when the page disables it, so the page keeps its layout.
                    .applyToComponent { autoHideOnDisable = false }
            }
        }
        return area
    }
}
