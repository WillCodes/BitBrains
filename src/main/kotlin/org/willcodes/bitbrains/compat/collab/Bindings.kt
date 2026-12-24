package org.willcodes.bitbrains.compat.collab

import com.intellij.openapi.application.EDT
import com.intellij.ui.components.panels.Wrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.supervisedChildScope
import javax.swing.JComponent

/** Runs [render] on the UI thread with every value of [flow], for as long as this scope lives. */
internal fun <T> CoroutineScope.bind(flow: Flow<T>, render: (T) -> Unit) {
    launch(Dispatchers.EDT) { flow.collect { render(it) } }
}

/**
 * Shows in [holder] the component [build] makes for each value of [flow], on the UI thread. Each component gets its own
 * scope, cancelled when the next value replaces it or when this scope ends.
 */
internal fun <T> CoroutineScope.bindChild(flow: Flow<T>, holder: Wrapper, build: (CoroutineScope, T) -> JComponent) {
    val parent = this
    launch(Dispatchers.EDT) {
        var child: CoroutineScope? = null
        try {
            flow.collect { value ->
                child?.cancel()
                val scope = parent.supervisedChildScope()
                child = scope
                holder.setContent(build(scope, value))
                holder.revalidate()
                holder.repaint()
            }
        } finally {
            child?.cancel()
        }
    }
}
