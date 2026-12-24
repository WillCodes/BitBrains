package org.willcodes.bitbrains.ui.text

import com.intellij.collaboration.ui.codereview.list.error.ErrorStatusPanelFactory
import com.intellij.collaboration.ui.codereview.list.error.ErrorStatusPresenter
import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import org.willcodes.bitbrains.compat.collab.bind
import javax.swing.Action
import javax.swing.JComponent

private val LOG = Logger.getInstance("bitbrains.ui.errors")

/** What a view tells of a load that failed. */
internal object ErrorPanel {
    /**
     * A panel showing the error [errors] gives last: its [message] once, as plain text, with [action] to do about it below;
     * hidden while there is none. Its technical [details] are for whoever looks into it: they are in the panel's tooltip
     * and in the log, not among what is read.
     */
    fun <T : Any> create(cs: CoroutineScope, errors: Flow<T?>, message: (T) -> String, details: (T) -> String, action: (T) -> Action): JComponent {
        // Escapes the texts it is given.
        val presenter = object : ErrorStatusPresenter.Text<T> {
            override fun getErrorTitle(error: T): String = message(error)

            override fun getErrorDescription(error: T): String? = null

            override fun getErrorAction(error: T): Action = action(error)
        }
        val panel = ErrorStatusPanelFactory.create(cs, errors, presenter)
        cs.bind(errors.distinctUntilChanged()) { error ->
            val technical = error?.let(details)?.takeIf { it.isNotEmpty() }
            panel.toolTipText = technical?.let(OutsideText::html)
            if (technical != null) LOG.info("An error is shown: $technical")
        }
        return panel
    }
}
