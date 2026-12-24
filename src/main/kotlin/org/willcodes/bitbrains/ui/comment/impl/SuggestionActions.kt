package org.willcodes.bitbrains.ui.comment.impl

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.git.CurrentBranchInfo
import org.willcodes.bitbrains.git.CurrentBranchState
import org.willcodes.bitbrains.ui.comment.CommentActionSlot
import org.willcodes.bitbrains.ui.comment.CommentActions
import org.willcodes.bitbrains.ui.comment.CommentLook
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentViewModel
import org.willcodes.bitbrains.ui.comment.MarkdownOptions
import org.willcodes.bitbrains.ui.comment.RepositoryPaths
import org.willcodes.bitbrains.ui.comment.Suggestion
import org.willcodes.bitbrains.ui.comment.SuggestionApplier
import org.willcodes.bitbrains.ui.comment.SuggestionCheck
import org.willcodes.bitbrains.ui.comment.Suggestions
import org.willcodes.bitbrains.ui.comment.UiCommentBundle
import org.willcodes.bitbrains.ui.comment.WorkingCopy
import org.willcodes.bitbrains.ui.comment.WorkingFile
import java.io.File
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * "Apply locally" below the body of each comment holding a code suggestion on lines of the new code: one control per
 * suggestion, a single step with no question (the change can be undone). While applying is not safe the control is
 * disabled with the reason as its tooltip; the check runs again when the branch or the commented file changes. Once
 * applied a control says so and is off, in every view of the comment ([applied] keeps it), until the change is undone.
 * Applying opens nothing: a "Show file" link then opens the file at the lines.
 */
internal class SuggestionActions(
    private val applier: SuggestionApplier,
    private val applied: AppliedSuggestions = AppliedSuggestions(),
    /** What a draft is now: the comment it was published as, or itself. */
    private val became: suspend (EntityId.Draft) -> EntityId? = { it },
) : CommentActions {
    override fun create(slot: CommentActionSlot, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? = null

    @OptIn(FlowPreview::class)
    override fun create(scope: CoroutineScope, slot: CommentActionSlot, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? {
        if (slot != CommentActionSlot.BELOW_BODY || thread == null || comment.isDeleted) return null
        val anchor = thread.anchor?.takeIf { SuggestionApplier.applies(it) } ?: return null
        // Exactly the blocks the comment shows; one further down a long comment that is not shown is never applied.
        val shown = Suggestions.find(comment.body)
        val whole = Suggestions.find(comment.body, MarkdownOptions(sourceLimit = MarkdownOptions.MAX_SOURCE_LIMIT))
        // What is applied comes only from what is shown; the whole comment only tells how many more blocks it holds.
        val suggestions = (shown + whole.drop(shown.size)).takeIf { it.isNotEmpty() } ?: return null
        var state: SuggestionCheck = SuggestionCheck.Checking
        val keys = suggestions.map { AppliedSuggestions.Key(comment.id, it.index, it.lines) }
        val recheck = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val links = ArrayList<ActionLink>()
        val showFile = ActionLink(UiCommentBundle.message("suggestion.show.file")) { keys.firstNotNullOfOrNull(applied::find)?.let(applier::show) }.apply {
            isVisible = false
            toolTipText = UiCommentBundle.message("suggestion.show.file.tooltip")
        }

        /** Why [suggestion] is never applied, whatever the working copy: it is not shown, or not as it is written. */
        fun alwaysRefused(suggestion: Suggestion): String? = when {
            suggestion.index >= shown.size -> UiCommentBundle.message("suggestion.refused.not.shown")
            suggestion.hidesCharacters -> UiCommentBundle.message("suggestion.refused.hidden.characters")
            suggestion.notShownAsWritten -> UiCommentBundle.message("suggestion.refused.not.as.written")
            else -> null
        }

        fun applyText(suggestion: Suggestion): String =
            if (suggestions.size == 1) UiCommentBundle.message("suggestion.apply") else UiCommentBundle.message("suggestion.apply.numbered", suggestion.index + 1)

        fun showState(check: SuggestionCheck) {
            state = check
            // Undone, or on lines as they were for another reason: it can be applied again.
            if (check is SuggestionCheck.Ready && applier.holds(check)) {
                applied.forget(keys.filterIndexed { index, _ -> suggestions[index].lines.joinToString("\n") != check.written })
            }
            showFile.isVisible = keys.any { applied.find(it) != null }
            links.forEachIndexed { index, link ->
                val isApplied = applied.find(keys[index]) != null
                link.text = if (isApplied) UiCommentBundle.message("suggestion.applied") else applyText(suggestions[index])
                val refused = alwaysRefused(suggestions[index])
                link.isEnabled = refused == null && !isApplied && check is SuggestionCheck.Ready
                link.toolTipText = refused ?: if (isApplied) UiCommentBundle.message("suggestion.applied.tooltip") else when (check) {
                    is SuggestionCheck.Ready -> UiCommentBundle.message("suggestion.apply.tooltip")
                    is SuggestionCheck.Refused -> check.reason
                    SuggestionCheck.Checking -> UiCommentBundle.message("suggestion.checking")
                }
                link.accessibleContext.accessibleDescription = link.toolTipText
            }
        }
        suggestions.forEach { suggestion ->
            links += ActionLink(applyText(suggestion)) {
                if (alwaysRefused(suggestion) != null) return@ActionLink
                val ready = state as? SuggestionCheck.Ready ?: return@ActionLink
                val result = applier.apply(ready, suggestion)
                if (result is SuggestionCheck.Ready) applied.add(AppliedSuggestions.Key(comment.id, suggestion.index, suggestion.lines), result)
                // Applied: the lines now hold the suggestion; checked again at once, so the control never waits on a change.
                recheck.tryEmit(Unit)
                showState(if (result is SuggestionCheck.Refused) result else SuggestionCheck.Checking)
            }.apply { autoHideOnDisable = false }
        }
        val panel = JPanel(HorizontalLayout(GAP * 2)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, CommentLook.FIELD_FRAME)
            links.forEach(::add)
            add(showFile)
        }
        showState(SuggestionCheck.Checking)
        scope.launch {
            merge(applier.changes(anchor.path), recheck, applied.changes).onStart { emit(Unit) }.debounce(RECHECK_DELAY_MS).collect {
                applied.follow(keys, became)
                val check = applier.check(thread)
                withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { showState(check) }
            }
        }
        return panel
    }

    override fun replacedLines(thread: CommentThreadViewModel?, comment: CommentViewModel): (suspend () -> String?)? =
        if (thread == null || comment.isDeleted || !applier.canReadReplaced(thread) || Suggestions.find(comment.body).isEmpty()) null
        else ({ applier.replacedLines(thread) })

    companion object {
        private const val GAP = 4
        private const val RECHECK_DELAY_MS = 300L

        /** The suggestion controls of [project]'s working copy for the pull request [pr], reading the comment's code through [read]; [became] tells what a draft was published as. */
        fun of(
            project: Project,
            pr: PrId,
            became: suspend (EntityId.Draft) -> EntityId?,
            read: suspend (String, String) -> BitbucketResult<FileContent>,
        ): SuggestionActions =
            SuggestionActions(SuggestionApplier(project, pr, ProjectWorkingCopy(project), read), project.service<AppliedSuggestions>(), became)
    }
}

/** The suggestions applied to the working copy since the project was opened, for every view that shows them. */
@Service(Service.Level.PROJECT)
internal class AppliedSuggestions {
    /** The suggestion number [index] of the comment or draft [comment], while it proposes [lines]. */
    data class Key(val comment: EntityId, val index: Int, val lines: List<String>)

    private val places = MutableStateFlow<Map<Key, SuggestionCheck.Ready>>(emptyMap())

    /** Signals when a suggestion was applied or can be applied again. */
    val changes: Flow<Unit> = places.drop(1).map { }

    /** The lines the suggestion [key] was applied to; null when it was not. */
    fun find(key: Key): SuggestionCheck.Ready? = places.value[key]

    fun add(key: Key, place: SuggestionCheck.Ready) = places.update { it + (key to place) }

    fun forget(keys: Collection<Key>) = places.update { it - keys.toSet() }

    /** Keeps what was applied from a draft for the comment it was published as, when that is the one of [keys]; [became] tells what a draft is now. */
    suspend fun follow(keys: List<Key>, became: suspend (EntityId.Draft) -> EntityId?) {
        for (key in keys.filter { it.comment is EntityId.Comment && find(it) == null }) {
            val draft = places.value.keys.firstOrNull { other ->
                val id = other.comment
                id is EntityId.Draft && id.pr == key.comment.pr && other == key.copy(comment = id) && became(id) == key.comment
            } ?: continue
            places.update { all -> all[draft]?.let { all - draft + (key to it) } ?: all }
        }
    }
}

/**
 * The working copy of the project's Bitbucket repository: the branch from [CurrentBranchState], files under its git
 * root (never outside it). Shows a file in its editor at a line when asked to.
 */
internal class ProjectWorkingCopy(
    private val project: Project,
    /** The branch checked out; the project's [CurrentBranchState] unless given. */
    private val branchState: StateFlow<CurrentBranchInfo?>? = null,
) : WorkingCopy {
    private fun state(): StateFlow<CurrentBranchInfo?> = branchState ?: CurrentBranchState.getInstance(project).state

    private fun branch() = state().value

    override fun isOnSourceBranch(pr: PrId): Boolean = branch()?.pullRequests?.any { it.id == pr } == true

    private fun ioFile(path: String): File? = branch()?.rootPath?.let { RepositoryPaths.inside(it, path) }

    override fun file(path: String): WorkingFile {
        val io = ioFile(path) ?: return WorkingFile.Missing
        val file = LocalFileSystem.getInstance().findFileByIoFile(io) ?: return WorkingFile.Missing
        if (file.isDirectory || !file.isValid) return WorkingFile.Missing
        return FileDocumentManager.getInstance().getDocument(file)?.let { WorkingFile.Text(it) } ?: WorkingFile.NotText
    }

    override fun show(path: String, line: Int) {
        val io = ioFile(path) ?: return
        val file = LocalFileSystem.getInstance().findFileByIoFile(io) ?: return
        OpenFileDescriptor(project, file, (line - 1).coerceAtLeast(0), 0).navigate(true)
    }

    /**
     * The branch state's changes, and changes of the text of the file at [path] under the repository root known when each
     * change happens (so a root known only later is followed too).
     */
    override fun changes(path: String): Flow<Unit> = merge(
        state().map { },
        callbackFlow<String> {
            val name = path.substringAfterLast('/')
            val disposable = Disposer.newDisposable("Suggestion checks")
            EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    // Only the commented file's own text matters; most documents are told apart by their name alone.
                    val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                    if (file.isInLocalFileSystem && file.name == name) trySend(file.path)
                }
            }, disposable)
            awaitClose { Disposer.dispose(disposable) }
            // Comparing the paths can read the disk (links), so it is done away from the typing; no change is dropped.
        }.buffer(Channel.UNLIMITED).filter { isFileAt(path, it) }.map { }.flowOn(Dispatchers.IO),
    )

    /** True when [filePath] (a file system path in `/` form) is the file at [path] under the current repository root. */
    private fun isFileAt(path: String, filePath: String): Boolean {
        val root = branch()?.rootPath ?: return false
        val canonical = RepositoryPaths.inside(root, path) ?: return false
        if (FileUtil.pathsEqual(FileUtil.toSystemIndependentName(File(root, path).path), filePath)) return true
        if (FileUtil.pathsEqual(FileUtil.toSystemIndependentName(canonical.path), filePath)) return true
        // The root, or a folder on the way, may be reached through a link.
        return try {
            FileUtil.filesEqual(File(filePath).canonicalFile, canonical)
        } catch (e: java.io.IOException) {
            false
        }
    }
}