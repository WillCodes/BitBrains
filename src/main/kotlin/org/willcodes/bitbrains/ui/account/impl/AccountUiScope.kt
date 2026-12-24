package org.willcodes.bitbrains.ui.account.impl

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import org.willcodes.bitbrains.core.data.supervisedChildScope

/** The coroutine scope of the account UI, cancelled when the plugin unloads. An application service. */
@Service(Service.Level.APP)
internal class AccountUiScope(val scope: CoroutineScope) {
    companion object {
        /** A child scope that is cancelled when [disposable] is disposed or the plugin unloads. */
        fun childOf(disposable: Disposable): CoroutineScope {
            val parent = service<AccountUiScope>().scope
            val child = parent.supervisedChildScope()
            Disposer.register(disposable) { child.cancel() }
            return child
        }
    }
}
