package org.willcodes.bitbrains.ui.diff.impl

import com.intellij.collaboration.ui.codereview.diff.model.AsyncDiffViewModel
import com.intellij.collaboration.ui.codereview.diff.model.CodeReviewDiffProcessorViewModel
import com.intellij.collaboration.ui.codereview.diff.model.DiffViewerScrollRequest
import com.intellij.collaboration.ui.codereview.diff.model.DiffViewerScrollRequestProducer
import com.intellij.collaboration.util.ComputedResult
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.MessageDiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.Side
import com.intellij.openapi.ListSelection
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.RemoteFilePath
import com.intellij.openapi.vcs.changes.ui.PresentableChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.FileChangeStatus
import org.willcodes.bitbrains.ui.diff.UiDiffBundle
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.labelText

/** Data a pull request diff puts on its diff context and requests, for the viewer extension and the actions. */
internal object PullRequestDiffKeys {
    /** On the diff context: the tab's view model. */
    val VIEW_MODEL: Key<PullRequestDiffViewModel> = Key.create("BitBrains.PullRequestDiffViewModel")

    /** On a request: the file it shows. */
    val FILE: Key<ChangedFile> = Key.create("BitBrains.PullRequestDiffFile")

    /** On a request: what it compares. */
    val BASIS: Key<DiffBasis> = Key.create("BitBrains.PullRequestDiffBasis")

    /** The action group added to the diff's toolbar. */
    const val TOOLBAR_GROUP: String = "BitBrains.Diff.Toolbar"
}

/** The diff framework's side for a pull request side. */
internal fun DiffSide.toSide(): Side = if (this == DiffSide.OLD) Side.LEFT else Side.RIGHT

/** The pull request side for a diff framework side. */
internal fun Side.toDiffSide(): DiffSide = if (this == Side.LEFT) DiffSide.OLD else DiffSide.NEW

/**
 * Feeds the review framework's diff processor from a tab's view model: the chain's files as the list it moves through
 * (its own next and previous file navigation), the selected file, and a scroll to the line a selection asks for.
 */
internal class DiffProcessorModel(
    private val scope: CoroutineScope,
    private val vm: PullRequestDiffViewModel,
    private val project: Project,
) : CodeReviewDiffProcessorViewModel<FileChangeModel> {
    private val models = HashMap<Pair<DiffBasis, ChangedFile>, FileChangeModel>()

    override val changes: StateFlow<ComputedResult<CodeReviewDiffProcessorViewModel.State<FileChangeModel>>> =
        vm.view.map { (chain, selection) ->
            val list = synchronized(models) {
                val dropped = models.filterKeys { it.first != chain.basis || it.second !in chain.files }
                dropped.forEach { (key, model) ->
                    models.remove(key)
                    model.scope.cancel()
                }
                chain.files.map { file ->
                    models.getOrPut(chain.basis to file) {
                        val child = scope.supervisedChildScope()
                        FileChangeModel(child, vm, project, file, chain.basis)
                    }
                }
            }
            val scroll = selection.reveal?.let { flowOf(DiffViewerScrollRequest.toLine(it.side.toSide() to it.line - 1)) } ?: emptyFlow()
            val state: CodeReviewDiffProcessorViewModel.State<FileChangeModel> =
                ChainState(ListSelection.createAt(list, selection.index.coerceIn(0, (list.size - 1).coerceAtLeast(0))), scroll, selection.serial)
            ComputedResult.success(state)
        }.stateIn(scope, SharingStarted.Eagerly, ComputedResult.loading())

    override fun showChange(change: FileChangeModel, scrollRequest: DiffViewerScrollRequest?) {
        val index = vm.chain.value.files.indexOf(change.file)
        if (index >= 0) vm.select(index)
    }

    override fun showChange(changeIndex: Int, scrollRequest: DiffViewerScrollRequest?) = vm.select(changeIndex)
}

/** The chain's files with the one shown, and the scroll a selection asks for; [serial] tells requests apart. */
private data class ChainState(
    override val selectedChanges: ListSelection<FileChangeModel>,
    override val scrollRequests: Flow<DiffViewerScrollRequest>,
    val serial: Long,
) : CodeReviewDiffProcessorViewModel.State<FileChangeModel>, DiffViewerScrollRequestProducer

/** One file of the chain for the diff processor: its request, built when the file is first shown. */
internal class FileChangeModel(
    /** The model's own scope, cancelled when the file leaves the chain. */
    val scope: CoroutineScope,
    private val vm: PullRequestDiffViewModel,
    private val project: Project,
    val file: ChangedFile,
    private val basis: DiffBasis,
) : AsyncDiffViewModel, PresentableChange {
    override val request: StateFlow<ComputedResult<DiffRequest>> =
        flow { emitAll(vm.content(file)) }
            .map { content -> if (content == null) ComputedResult.loading() else ComputedResult.success(DiffRequests.create(project, file, basis, content)) }
            .flowOn(Dispatchers.Default)
            .stateIn(scope, SharingStarted.Lazily, ComputedResult.loading())

    override fun reloadRequest() = vm.reload(file)

    override fun getFilePath(): FilePath = RemoteFilePath(OutsideText.line(file.path).trimStart('/'), false)

    override fun getFileStatus(): FileStatus = when (file.status) {
        FileChangeStatus.ADDED -> FileStatus.ADDED
        FileChangeStatus.REMOVED -> FileStatus.DELETED
        FileChangeStatus.CONFLICTED -> FileStatus.MERGED_WITH_CONFLICTS
        else -> FileStatus.MODIFIED
    }
}

/** Builds the diff framework's request for a file's content. */
internal object DiffRequests {
    fun create(project: Project, file: ChangedFile, basis: DiffBasis, content: FileDiffContent): DiffRequest {
        val title = OutsideText.line(file.path)
        val request = when (content) {
            is FileDiffContent.Texts -> texts(project, file, content)
            else -> MessageDiffRequest(title, message(content, basis))
        }
        request.putUserData(PullRequestDiffKeys.FILE, file)
        request.putUserData(PullRequestDiffKeys.BASIS, basis)
        ActionManager.getInstance().getAction(PullRequestDiffKeys.TOOLBAR_GROUP)?.let { request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, listOf(it)) }
        request.putUserData(DiffUserDataKeys.NOTIFICATION_PROVIDERS, listOf(FileThreadsNotification))
        return request
    }

    private fun texts(project: Project, file: ChangedFile, content: FileDiffContent.Texts): DiffRequest {
        val factory = DiffContentFactory.getInstance()
        val types = FileTypeManager.getInstance()
        // The change that was found names the sides when the file was named only by a comment's path.
        val shown = content.change ?: file
        val oldPath = shown.oldPath
        val newPath = shown.newPath
        val before = if (oldPath == null) factory.createEmpty() else factory.create(project, content.before, types.getFileTypeByFileName(oldPath.substringAfterLast('/')))
        val after = if (newPath == null) factory.createEmpty() else factory.create(project, content.after, types.getFileTypeByFileName(newPath.substringAfterLast('/')))
        val request = SimpleDiffRequest(
            OutsideText.line(file.path),
            before,
            after,
            oldPath?.let { labelText(OutsideText.line(it)) } ?: UiDiffBundle.message("diff.side.none"),
            newPath?.let { labelText(OutsideText.line(it)) } ?: UiDiffBundle.message("diff.side.deleted"),
        )
        request.putUserData(DiffUserDataKeys.FORCE_READ_ONLY, true)
        return request
    }

    /** The message shown instead of a diff; plain text. */
    fun message(content: FileDiffContent, basis: DiffBasis): String = when (content) {
        is FileDiffContent.Texts -> ""
        FileDiffContent.Binary -> UiDiffBundle.message("diff.binary")
        FileDiffContent.TooLarge -> UiDiffBundle.message("diff.tooLarge")
        FileDiffContent.Mismatch -> UiDiffBundle.message("diff.mismatch")
        FileDiffContent.Unavailable -> UiDiffBundle.message("diff.unavailable")
        is FileDiffContent.Failed ->
            if (basis is DiffBasis.AsOf) UiDiffBundle.message("diff.writtenOn.unreadable", ErrorText.message(content.error))
            else UiDiffBundle.message("diff.failed", ErrorText.message(content.error))
    }
}
