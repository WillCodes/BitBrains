package org.willcodes.bitbrains.ui.create.impl

import com.intellij.collaboration.ui.codereview.diff.AsyncDiffRequestProcessorFactory
import com.intellij.collaboration.ui.codereview.diff.model.AsyncDiffViewModel
import com.intellij.collaboration.ui.codereview.diff.model.CodeReviewDiffProcessorViewModel
import com.intellij.collaboration.ui.codereview.diff.model.DiffViewerScrollRequest
import com.intellij.collaboration.util.ComputedResult
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.editor.DiffEditorTabFilesManager
import com.intellij.diff.editor.DiffViewerVirtualFile
import com.intellij.diff.editor.DiffVirtualFileWithTabName
import com.intellij.diff.impl.DiffEditorViewer
import com.intellij.diff.impl.DiffRequestProcessor
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.MessageDiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.ListSelection
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.RemoteFilePath
import com.intellij.openapi.vcs.changes.ui.PresentableChange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.FileChangeStatus
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.ui.comment.RepositoryPaths
import org.willcodes.bitbrains.ui.create.FilesComparison
import org.willcodes.bitbrains.ui.create.UiCreateBundle
import org.willcodes.bitbrains.ui.diff.ComparedFile
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.labelText
import java.util.concurrent.ConcurrentHashMap

/**
 * Opens the files a new pull request would change: their diffs, all in one editor tab per account and repository, and
 * their sources. Everything shown is read-only except a file of the project's own checkout. A project service.
 */
@Service(Service.Level.PROJECT)
internal class PreviewFiles(private val project: Project, private val scope: CoroutineScope) {
    private val tabs = ConcurrentHashMap<Pair<AccountId, RepoRef>, PreviewDiffFile>()

    init {
        scope.launch { closeWhenSignedOut() }
    }

    /**
     * Closes the diffs of accounts that are not signed in any more: nothing further can be read through them. Told of
     * a sign-out, it looks again at who is signed in, as an account may be back by the time the tab would close.
     */
    private suspend fun closeWhenSignedOut() {
        val registry = service<AccountRegistry>()
        registry.accounts.collect {
            val modality = ModalityState.nonModal().asContextElement()
            withContext(Dispatchers.EDT + modality) {
                val signedIn = registry.accounts.value.map { it.id }.toSet()
                if (!project.isDisposed) close(tabs.filterKeys { (account, _) -> account !in signedIn }.values)
            }
        }
    }

    /** Closes [diffs] in every split and every window of the IDE. */
    private fun close(diffs: Collection<PreviewDiffFile>) {
        if (diffs.isEmpty()) return
        val editors = FileEditorManagerEx.getInstanceEx(project)
        for (window in editors.windows) diffs.forEach { if (window.isFileOpen(it)) editors.closeFile(it, window) }
    }

    /** Shows the diff of [file], one of the files of [comparison], in the preview's tab. On the UI thread. */
    fun showDiff(comparison: FilesComparison, file: ChangedFile) {
        val tab = tabs.computeIfAbsent(comparison.account to comparison.repository) { PreviewDiffFile(scope) }
        tab.select(comparison, file)
        DiffEditorTabFilesManager.getInstance(project).showDiffFile(tab, true)
    }

    /**
     * Opens [file] in the editor: from the checkout at [checkout], when that is given and has it, otherwise as it is
     * at the comparison's source commit, read-only.
     */
    fun openSource(comparison: FilesComparison, file: ChangedFile, checkout: String?) {
        val path = file.newPath ?: return
        scope.launch(Dispatchers.IO) {
            val local = checkout?.let { LocalFileSystem.getInstance().findFileByPath(it) }?.let { RepositoryPaths.fileIn(it, path.trimStart('/')) }
            val opened = local ?: atCommit(comparison, path) ?: return@launch
            withContext(Dispatchers.EDT) { OpenFileDescriptor(project, opened).navigate(true) }
        }
    }

    /** The file at [path] as it is at the source commit; null, said in a notification, when it cannot be shown. */
    private suspend fun atCommit(comparison: FilesComparison, path: String): VirtualFile? {
        val id = "${comparison.repository.fullName}@${comparison.source}:$path"
        FileEditorManager.getInstance(project).openFiles.firstOrNull { it.getUserData(SOURCE_ID) == id }?.let { return it }
        val read = service<RepositoryService>().fileContent(comparison.account, comparison.repository, comparison.source, path)
        val name = OutsideText.line(path.substringAfterLast('/'))
        val problem = when (read) {
            is BitbucketResult.Failure -> ErrorText.message(read.error)
            is BitbucketResult.Success -> when (val content = read.value) {
                is FileContent.Text -> {
                    val type = FileTypeManager.getInstance().getFileTypeByFileName(name)
                    val title = UiCreateBundle.message("source.at.commit", name, comparison.source.take(CreatePullRequestPanel.SHORT_HASH))
                    return LightVirtualFile(title, type, StringUtil.convertLineSeparators(content.text.removePrefix("\uFEFF"))).apply {
                        isWritable = false
                        putUserData(SOURCE_ID, id)
                    }
                }
                FileContent.Binary -> UiCreateBundle.message("diff.binary")
                is FileContent.TooLarge -> UiCreateBundle.message("diff.too.large")
            }
        }
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification(UiCreateBundle.message("source.failed.title", StringUtil.escapeXmlEntities(name)), StringUtil.escapeXmlEntities(problem), NotificationType.WARNING)
            .notify(project)
        return null
    }

    companion object {
        private const val NOTIFICATION_GROUP = "BitBrains Create"

        /** On a file opened from a commit: the repository, commit and path it was read from. */
        private val SOURCE_ID: Key<String> = Key.create("BitBrains.Create.SourceId")

        fun getInstance(project: Project): PreviewFiles = project.service()
    }
}

/** The editor tab with the diffs of the files a new pull request would change. */
internal class PreviewDiffFile(private val scope: CoroutineScope) : DiffViewerVirtualFile(UiCreateBundle.message("preview.diff.tab")), DiffVirtualFileWithTabName {
    /** The files to move through and the one shown. */
    data class Shown(val comparison: FilesComparison, val index: Int)

    private val shown = MutableStateFlow<Shown?>(null)

    fun select(comparison: FilesComparison, file: ChangedFile) {
        shown.value = Shown(comparison, comparison.files.indexOf(file).coerceAtLeast(0))
    }

    override fun getEditorTabName(project: Project, editors: List<FileEditor>): String = name

    override fun createViewer(project: Project): DiffEditorViewer = createProcessor(project)

    /** A diff processor over the files; what it reads ends with it. */
    fun createProcessor(project: Project): DiffRequestProcessor {
        val processorScope = scope.supervisedChildScope()
        val processor = AsyncDiffRequestProcessorFactory.createIn(processorScope, project, flowOf(PreviewDiffModel(processorScope, project, shown)), { emptyList() }, { it })
        Disposer.register(processor) { processorScope.cancel() }
        return processor
    }
}

/** Feeds the review framework's diff processor: the comparison's files, moved through as in any diff, and the shown one. */
private class PreviewDiffModel(scope: CoroutineScope, project: Project, private val shown: MutableStateFlow<PreviewDiffFile.Shown?>) :
    CodeReviewDiffProcessorViewModel<PreviewFileModel> {
    /** The models of one comparison's files, ended when another comparison is shown. */
    private class Models(val comparison: FilesComparison, val scope: CoroutineScope, val files: List<PreviewFileModel>)

    private var models: Models? = null

    override val changes: StateFlow<ComputedResult<CodeReviewDiffProcessorViewModel.State<PreviewFileModel>>> =
        shown.map { now ->
            if (now == null) return@map ComputedResult.loading()
            val current = models?.takeIf { it.comparison == now.comparison } ?: run {
                models?.scope?.cancel()
                val child = scope.supervisedChildScope()
                Models(now.comparison, child, now.comparison.files.map { PreviewFileModel(child, project, now.comparison, it) }).also { models = it }
            }
            val state: CodeReviewDiffProcessorViewModel.State<PreviewFileModel> = PreviewDiffState(ListSelection.createAt(current.files, now.index))
            ComputedResult.success(state)
        }.stateIn(scope, SharingStarted.Eagerly, ComputedResult.loading())

    override fun showChange(change: PreviewFileModel, scrollRequest: DiffViewerScrollRequest?) {
        val index = shown.value?.comparison?.files?.indexOf(change.file) ?: return
        if (index >= 0) showChange(index, scrollRequest)
    }

    override fun showChange(changeIdx: Int, scrollRequest: DiffViewerScrollRequest?) = shown.update { it?.copy(index = changeIdx) }
}

private data class PreviewDiffState(override val selectedChanges: ListSelection<PreviewFileModel>) : CodeReviewDiffProcessorViewModel.State<PreviewFileModel>

/** One file of the preview's diff, read when it is first shown and again on a reload. */
@OptIn(ExperimentalCoroutinesApi::class)
private class PreviewFileModel(scope: CoroutineScope, private val project: Project, private val comparison: FilesComparison, val file: ChangedFile) :
    AsyncDiffViewModel, PresentableChange {
    private val reads = MutableStateFlow(0)

    override val request: StateFlow<ComputedResult<DiffRequest>> =
        reads.transformLatest {
            emit(ComputedResult.loading())
            emit(ComputedResult.success(requestOf(readFile())))
        }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Lazily, ComputedResult.loading())

    override fun reloadRequest() = reads.update { it + 1 }

    override fun getFilePath(): FilePath = RemoteFilePath(OutsideText.line(file.path).trimStart('/'), false)

    override fun getFileStatus(): FileStatus = when (file.status) {
        FileChangeStatus.ADDED -> FileStatus.ADDED
        FileChangeStatus.REMOVED -> FileStatus.DELETED
        FileChangeStatus.CONFLICTED -> FileStatus.MERGED_WITH_CONFLICTS
        else -> FileStatus.MODIFIED
    }

    private suspend fun readFile(): ComparedFile {
        val service = service<RepositoryService>()
        return ComparedFile.read(
            file,
            diff = { service.fileDiffBetween(comparison.account, comparison.repository, comparison.source, comparison.destination, file) },
            content = { path -> service.fileContent(comparison.account, comparison.repository, comparison.source, path) },
        )
    }

    private fun requestOf(content: ComparedFile): DiffRequest {
        val request = when (content) {
            is ComparedFile.Texts -> texts(content)
            ComparedFile.Binary -> message(UiCreateBundle.message("diff.binary"))
            ComparedFile.TooLarge -> message(UiCreateBundle.message("diff.too.large"))
            ComparedFile.Unavailable -> message(UiCreateBundle.message("diff.unavailable"))
            is ComparedFile.Failed -> message(UiCreateBundle.message("diff.failed", ErrorText.message(content.error)))
        }
        request.putUserData(DiffUserDataKeys.FORCE_READ_ONLY, true)
        request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, listOf(ReloadAction()))
        return request
    }

    private fun message(text: String): DiffRequest = MessageDiffRequest(OutsideText.line(file.path), text)

    private fun texts(content: ComparedFile.Texts): DiffRequest {
        val factory = DiffContentFactory.getInstance()
        fun side(path: String?, text: String) =
            if (path == null) factory.createEmpty() else factory.create(project, text, FileTypeManager.getInstance().getFileTypeByFileName(path.substringAfterLast('/')))
        return SimpleDiffRequest(
            OutsideText.line(file.path),
            side(file.oldPath, content.before),
            side(file.newPath, content.after),
            file.oldPath?.let { labelText(OutsideText.line(it)) } ?: UiCreateBundle.message("diff.side.none"),
            file.newPath?.let { labelText(OutsideText.line(it)) } ?: UiCreateBundle.message("diff.side.deleted"),
        )
    }

    private inner class ReloadAction :
        DumbAwareAction(UiCreateBundle.message("diff.reload"), UiCreateBundle.message("diff.reload.description"), AllIcons.Actions.Refresh) {
        override fun actionPerformed(e: AnActionEvent) = reloadRequest()
    }
}
