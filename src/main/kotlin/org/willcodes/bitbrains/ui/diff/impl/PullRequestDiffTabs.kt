package org.willcodes.bitbrains.ui.diff.impl

import com.intellij.collaboration.ui.codereview.diff.AsyncDiffRequestProcessorFactory
import com.intellij.collaboration.util.KeyValuePair
import com.intellij.diff.editor.DiffEditorTabFilesManager
import com.intellij.diff.editor.DiffViewerVirtualFile
import com.intellij.diff.impl.DiffEditorViewer
import com.intellij.diff.editor.DiffVirtualFileWithTabName
import com.intellij.diff.impl.DiffRequestProcessor
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.serviceContainer.AlreadyDisposedException
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.usable
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.details.ChangedFileDiffRequest
import org.willcodes.bitbrains.ui.details.PullRequestDiffOpener
import org.willcodes.bitbrains.ui.diff.UiDiffBundle
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.toolwindow.PullRequestEditorFile

/** Opens changed files of a pull request in the project's pull request diff tab. */
internal class PullRequestDiffOpenerImpl : PullRequestDiffOpener {
    override fun open(project: Project, request: ChangedFileDiffRequest, focus: Boolean) =
        PullRequestDiffTabs.getInstance(project).registry.open(request, focus)
}

/** The project's pull request diff tabs, shown as diff editor tabs. A project service. */
@Service(Service.Level.PROJECT)
internal class PullRequestDiffTabs(private val project: Project, private val scope: CoroutineScope) : DiffTabDisplay {
    val registry: DiffTabRegistry = DiffTabRegistry(
        scope,
        sessions = { project.service<PullRequestSessions>() },
        visibility = { ProjectThreadVisibilityStore.getInstance(project) },
        display = this,
        accountUsable = { key -> service<AccountRegistry>().usable(key.account) },
    )

    override fun show(tab: DiffTab, focus: Boolean) {
        DiffEditorTabFilesManager.getInstance(project).showDiffFile(fileOf(tab), focus)
    }

    /** False once the project is closed or closing: its editors are gone, and the tab is shown nowhere. */
    override fun isShown(tab: DiffTab): Boolean {
        val file = tab.display as? PullRequestDiffFile ?: return false
        if (project.isDisposed) return false
        return try {
            FileEditorManager.getInstance(project).isFileOpen(file) || DiffEditorTabFilesManager.getInstance(project).isDiffOpenedInWindow(file)
        } catch (e: AlreadyDisposedException) {
            false
        }
    }

    private fun fileOf(tab: DiffTab): PullRequestDiffFile = synchronized(tab) {
        tab.display as? PullRequestDiffFile ?: PullRequestDiffFile(tab, this).also { tab.display = it }
    }

    /** A diff processor for one view of [tab]; the tab's view model lives while any of its processors does. */
    fun createProcessor(project: Project, tab: DiffTab): DiffRequestProcessor {
        val vm = registry.acquire(tab)
        val processorScope = scope.supervisedChildScope()
        val model = DiffProcessorModel(processorScope, vm, project)
        val processor = AsyncDiffRequestProcessorFactory.createIn(
            processorScope,
            project,
            flowOf(model),
            { listOf(KeyValuePair(PullRequestDiffKeys.VIEW_MODEL, vm)) },
            { it },
        )
        Disposer.register(processor) {
            processorScope.cancel()
            registry.release(tab)
        }
        return processor
    }

    companion object {
        fun getInstance(project: Project): PullRequestDiffTabs = project.service()
    }
}

/** The editor tab of a pull request's diff. */
internal class PullRequestDiffFile(val tab: DiffTab, private val tabs: PullRequestDiffTabs) : DiffViewerVirtualFile(nameOf(tab)), DiffVirtualFileWithTabName, PullRequestEditorFile {
    override val key: ReviewKey get() = tab.key

    override fun createViewer(project: Project): DiffEditorViewer = tabs.createProcessor(project, tab)

    override fun getEditorTabName(project: Project, editors: List<FileEditor>): String = nameOf(tab)

    private companion object {
        fun nameOf(tab: DiffTab): String =
            if (tab.writtenOn == null) UiDiffBundle.message("tab.name", tab.key.pr.number.toString())
            else UiDiffBundle.message("tab.name.writtenOn", tab.key.pr.number.toString(), OutsideText.line(tab.request.file.path.substringAfterLast('/')))
    }
}
