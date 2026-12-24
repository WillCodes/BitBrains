package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.ide.ActivityTracker
import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.ReviewKey

/**
 * Chooses the pull request the editors review and holds its [ActiveReview] while review mode is on.
 *
 * It follows [branch] (the checked-out branch, its open pull requests and the local commit) and [modes]: when the
 * branch has an open pull request (see [BranchMatching.choose]) and review mode is on, [review] holds that pull
 * request's review; otherwise [review] is null and nothing is held or read. A review is kept while the same pull
 * request applies, through new commits and changes of mode between "all" and "unresolved"; it is replaced when
 * another pull request applies or the git root moves. [sessions] is looked up each time a review starts.
 */
internal class EditorReviewCore(
    private val scope: CoroutineScope,
    private val branch: StateFlow<BranchState?>,
    private val modes: ReviewModeStore,
    private val ancestry: CommitAncestry,
    private val sessions: () -> PullRequestSessions,
) {
    private val mutableReview = MutableStateFlow<ActiveReview?>(null)

    /** The review of the branch's pull request while review mode is on, whether or not the local code can show it; or null. */
    val review: StateFlow<ActiveReview?> = mutableReview.asStateFlow()

    /** [review] while the local code can show it ([HeadRelation.reviewable]), else null. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val shown: StateFlow<ActiveReview?> = review.flatMapLatest { review ->
        if (review == null) flowOf(null) else review.relation.map { if (it.reviewable) review else null }
    }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, null)

    val mode: StateFlow<ReviewMode> get() = modes.mode

    /**
     * The open pull request to review of the checked-out branch (see [BranchMatching.choose]), whatever the review mode,
     * or null without one: with review mode off nothing of it is read, but it can be turned on.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val pullRequest: StateFlow<ReviewKey?> = branch.mapLatest { state -> state?.let { BranchMatching.choose(it, ancestry)?.let { match -> ReviewKey(it.account, match.pullRequest.id) } } }
        .distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, null)

    init {
        // The review mode indicator follows the mode and the branch's pull request at once: toolbars look again.
        scope.launch {
            combine(pullRequest, modes.mode) { key, mode -> key to mode }.distinctUntilChanged().collect { ActivityTracker.getInstance().inc() }
        }
        scope.launch {
            combine(branch, modes.mode.map { it.isOn }.distinctUntilChanged()) { state, on -> state.takeIf { on } }.collectLatest { state ->
                val match = state?.let { BranchMatching.choose(it, ancestry) }
                val wanted = match?.let { ReviewKey(state.account, it.pullRequest.id) }
                val current = mutableReview.value
                if (current != null && current.key == wanted && current.rootPath == state.rootPath) return@collectLatest
                current?.close()
                mutableReview.value = if (wanted == null || match == null) {
                    null
                } else {
                    LOG.debug("Reviewing pull request #${wanted.pr.number} in the editor (${match.relation})")
                    ActiveReview(scope.supervisedChildScope(), wanted, state.rootPath, sessions(), branch, ancestry, match.relation, modes.mode)
                }
            }
        }
    }

    private companion object {
        val LOG = Logger.getInstance("bitbrains.ui.editor")
    }
}
