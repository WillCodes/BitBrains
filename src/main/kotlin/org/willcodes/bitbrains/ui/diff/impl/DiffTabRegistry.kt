package org.willcodes.bitbrains.ui.diff.impl

import com.intellij.openapi.components.service
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.details.ChangedFileDiffRequest
import org.willcodes.bitbrains.ui.details.DiffLine

/** What a diff tab was last asked to show. */
internal data class DiffTabRequest(val files: List<ChangedFile>, val basis: DiffBasis, val file: ChangedFile, val reveal: DiffLine?)

/**
 * One diff tab: a pull request's file chain, or code as it was written on ([writtenOn] says which: a thread's
 * [EntityId], or the [WrittenOnFile] a request asked for). Its view model exists while the tab's diff is shown
 * ([holders] > 0) and holds the pull request's session.
 */
internal class DiffTab(val key: ReviewKey, val writtenOn: Any?, request: DiffTabRequest) {
    @Volatile
    var request: DiffTabRequest = request
        internal set

    @Volatile
    var viewModel: PullRequestDiffViewModel? = null
        internal set

    internal var holders: Int = 0

    /** What the display keeps for the tab, such as its editor file. */
    @Volatile
    var display: Any? = null
}

/** A file as the pull request showed it for commits [source] and [destination], named by its path on [side]. */
internal data class WrittenOnFile(val source: String, val destination: String, val path: String, val side: DiffSide)

/** Shows diff tabs in the IDE. */
internal interface DiffTabDisplay {
    /** Shows [tab], opening it when it is not shown, and focuses it when [focus] is true. */
    fun show(tab: DiffTab, focus: Boolean)

    /** True while [tab] is shown. */
    fun isShown(tab: DiffTab): Boolean
}

/**
 * The project's pull request diff tabs: one chain tab per pull request (reused for every file asked for), and one tab
 * per thread shown on the code it was written on. A tab's view model is created when its diff is shown
 * ([acquire]) and closed, releasing the session, when the last view of it goes ([release]).
 */
internal class DiffTabRegistry(
    private val scope: CoroutineScope,
    private val sessions: () -> PullRequestSessions,
    private val visibility: () -> ThreadVisibilityStore,
    private val display: DiffTabDisplay,
    /** Whether the account of a pull request is usable, for taking its session again after signing in again. */
    private val accountUsable: (ReviewKey) -> Flow<Boolean> = { flowOf(true) },
) {
    private val lock = Any()
    private val chains = HashMap<ReviewKey, DiffTab>()
    private val originals = HashMap<Pair<ReviewKey, Any>, DiffTab>()

    /**
     * Handles a request from the changed-files tree: with [focus], opens (or reuses) the pull request's diff tab at the
     * request's file and focuses it; without, only moves a tab that is shown to the file, and opens nothing. A request
     * for code as it was written on ([FilesComparison.AsOf]) goes the same way to a tab of its own for that file and
     * those commits, leaving the pull request's tab as it is.
     */
    fun open(request: ChangedFileDiffRequest, focus: Boolean) {
        val basis = DiffBasis.of(request.comparison)
        val writtenOn = (basis as? DiffBasis.AsOf)?.let {
            val path = (if (it.side == DiffSide.OLD) request.file.oldPath else request.file.newPath) ?: request.file.path
            WrittenOnFile(it.source, it.destination, path, it.side)
        }
        val wanted = DiffTabRequest(if (writtenOn == null) request.files else listOf(request.file), basis, request.file, request.reveal)
        val tab = synchronized(lock) {
            val existing = if (writtenOn == null) chains[request.key] else originals[request.key to writtenOn]
            if (!focus && (existing == null || !display.isShown(existing))) return
            existing ?: DiffTab(request.key, writtenOn, wanted).also {
                if (writtenOn == null) chains[request.key] = it else originals[request.key to writtenOn] = it
            }
        }
        update(tab, wanted)
        if (focus) display.show(tab, focus = true)
    }

    /** Opens [thread]'s file as it was when the thread was written ([basis]), in a tab of its own, at the thread's line. */
    fun openWrittenOn(key: ReviewKey, file: ChangedFile, basis: DiffBasis.AsOf, thread: CommentThreadViewModel) {
        val anchor = thread.anchor
        val wanted = DiffTabRequest(listOf(file), basis, file, anchor?.let { DiffLine(it.side, it.lines.end) })
        val tab = synchronized(lock) { originals.getOrPut(key to thread.id) { DiffTab(key, thread.id, wanted) } }
        update(tab, wanted)
        display.show(tab, focus = true)
    }

    private fun update(tab: DiffTab, wanted: DiffTabRequest) {
        tab.request = wanted
        tab.viewModel?.show(wanted.files, wanted.basis, wanted.file, wanted.reveal)
    }

    /**
     * The view model of [tab] for one more view of it, created (and the session held) for the first. A tab that was
     * forgotten while it moved (to another window, say) is known again, unless another tab took its place.
     */
    fun acquire(tab: DiffTab): PullRequestDiffViewModel = synchronized(lock) {
        val writtenOn = tab.writtenOn
        if (writtenOn == null) chains.putIfAbsent(tab.key, tab) else originals.putIfAbsent(tab.key to writtenOn, tab)
        tab.holders++
        tab.viewModel ?: create(tab).also { tab.viewModel = it }
    }

    /**
     * One view of [tab] went; after the last, its view model stops and the session is released, and a tab that is no
     * longer shown is forgotten (asking for it again makes a new one).
     */
    fun release(tab: DiffTab) {
        val closing = synchronized(lock) {
            tab.holders = (tab.holders - 1).coerceAtLeast(0)
            if (tab.holders > 0) return
            if (!display.isShown(tab)) {
                chains.remove(tab.key, tab)
                tab.writtenOn?.let { originals.remove(tab.key to it, tab) }
            }
            tab.viewModel.also { tab.viewModel = null }
        }
        closing?.close()
    }

    private fun create(tab: DiffTab): PullRequestDiffViewModel {
        val child = scope.supervisedChildScope()
        val registry = sessions()
        val request = tab.request
        return PullRequestDiffViewModelImpl(
            child, tab.key, { holder -> registry.acquire(tab.key, holder) }, registry.open, accountUsable(tab.key), visibility(),
            registry.confirmations, writtenOn = tab.writtenOn != null, localState = service<LocalStateStore>(),
        ) { file, basis, thread ->
            openWrittenOn(tab.key, file, basis, thread)
        }.also { it.show(request.files, request.basis, request.file, request.reveal) }
    }

    /** The chain tab of [key], if one was opened. */
    fun chainTab(key: ReviewKey): DiffTab? = synchronized(lock) { chains[key] }
}
