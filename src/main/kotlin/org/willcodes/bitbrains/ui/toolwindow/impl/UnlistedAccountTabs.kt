package org.willcodes.bitbrains.ui.toolwindow.impl

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.ui.toolwindow.PullRequestEditorFile

/**
 * Closes the editor tabs (timelines and diffs) of accounts that are stored but not listed any more, because support for
 * their server was turned off: such an account cannot be signed in to again from the tab. The tabs of an account that
 * was signed out stay and say so. Text typed in a closed tab is kept as after closing it by hand.
 */
internal object UnlistedAccountTabs {
    fun follow(scope: CoroutineScope, project: Project, registry: AccountRegistry): Job = scope.launch {
        combine(registry.stored, registry.accounts) { stored, listed -> stored - listed.map { it.id }.toSet() }.distinctUntilChanged().collect { unlisted ->
            // Not while a dialog such as the settings is open.
            if (unlisted.isNotEmpty()) withContext(Dispatchers.EDT + ModalityState.nonModal().asContextElement()) { close(project, registry) }
        }
    }

    /**
     * Closes the tabs of the accounts stored but not listed now, in every split and window of [project]. Asked anew here:
     * the two sets are told of a sign-out one after the other, and meanwhile an account may be listed again.
     */
    private fun close(project: Project, registry: AccountRegistry) {
        if (project.isDisposed) return
        val unlisted = registry.stored.value - registry.accounts.value.map { it.id }.toSet()
        val editors = FileEditorManagerEx.getInstanceEx(project)
        val files = editors.openFiles.filter { file -> file is PullRequestEditorFile && file.key.account in unlisted }
        for (window in editors.windows) files.forEach { editors.closeFile(it, window) }
    }
}
