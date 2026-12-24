package org.willcodes.bitbrains.git.impl

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import org.willcodes.bitbrains.core.data.supervisedChildScope

/**
 * The coroutine scope of the clone and share views: each view runs in a child of it that ends when the view is
 * disposed, or with the plugin. An application service.
 */
@Service(Service.Level.APP)
internal class GitHostingScope(private val scope: CoroutineScope) {
    /**
     * A new child scope that lives until [parent] is disposed; its coroutines run in [modality], so they also reach the
     * UI thread while a modal dialog of that modality is showing.
     */
    fun childOf(parent: Disposable, modality: ModalityState): CoroutineScope {
        val child = CoroutineScope(scope.supervisedChildScope().coroutineContext + modality.asContextElement())
        Disposer.register(parent) { child.cancel() }
        return child
    }

    /** A new child scope that lives until [parent] is disposed, without a modality: for work that never touches Swing. */
    fun childOf(parent: Disposable): CoroutineScope {
        val child = scope.supervisedChildScope()
        Disposer.register(parent) { child.cancel() }
        return child
    }

    companion object {
        fun getInstance(): GitHostingScope = service()
    }
}
