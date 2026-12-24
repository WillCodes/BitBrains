package org.willcodes.bitbrains.ui.comment

import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.ui.components.JBOptionButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action

/**
 * The one default button of every editor of a comment, reply or task: it sends the text the first of the editor's ways
 * ([SubmitChoices]) and has the other, if any, in its dropdown.
 */
internal object SubmitButton {
    /**
     * The button that sends a [kind] one of the [modes] through [send]. Each way is on while [canSubmit], and off with
     * the reason as its tooltip while [whyNotPost] says why the text cannot be posted now. It follows both while [scope] runs.
     */
    fun create(
        scope: CoroutineScope,
        kind: WrittenKind,
        modes: List<SubmitMode>,
        canSubmit: StateFlow<Boolean>,
        whyNotPost: StateFlow<String?>,
        send: (SubmitMode?) -> Unit,
    ): JBOptionButton {
        fun action(mode: SubmitMode?): Pair<SubmitMode?, Action> = mode to object : AbstractAction(SubmitChoices.label(kind, modes, mode)) {
            override fun actionPerformed(e: ActionEvent?) = send(mode)
        }
        val main = action(modes.firstOrNull())
        val others = modes.drop(1).map(::action)
        scope.showing(canSubmit.value to whyNotPost.value, combine(canSubmit, whyNotPost) { can, reason -> can to reason }) { (can, reason) ->
            for ((mode, action) in others + main) {
                val whyNot = reason.takeIf { mode == SubmitMode.POST }
                action.isEnabled = can && whyNot == null
                action.putValue(Action.SHORT_DESCRIPTION, whyNot)
            }
        }
        return JBOptionButton(main.second, others.map { it.second }.toTypedArray().takeIf { it.isNotEmpty() }).apply {
            isOpaque = false
            putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
        }
    }
}
