package org.willcodes.bitbrains.ui.notifications

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.sync.ChangeDetector
import org.willcodes.bitbrains.core.sync.PollTarget

/**
 * How many pull requests wait for the user's review in the project's repository, for the status bar: those the latest
 * poll found waiting, less those whose open session now shows the user's verdict (given in the IDE since the poll).
 * Null while the project shows no repository or it has not been polled yet.
 */
internal class WaitingReviewsModel(
    scope: CoroutineScope,
    target: Flow<PollTarget?>,
    waiting: StateFlow<Map<PollTarget, Set<PrId>>>,
    private val sessions: PullRequestSessions,
    private val userOf: (AccountId) -> User?,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    val count: StateFlow<Int?> = combine(target, waiting) { shown, all -> shown?.let { it to all[it] } }
        .distinctUntilChanged()
        .flatMapLatest { found ->
            val (shown, ids) = found ?: return@flatMapLatest flowOf(null)
            if (ids == null) return@flatMapLatest flowOf(null)
            sessions.open.map { open -> ids.map { ReviewKey(shown.account, it) }.filter { it in open } }
                .distinctUntilChanged()
                .flatMapLatest { held -> stillWaiting(shown.account, ids.size, held) }
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    private fun stillWaiting(account: AccountId, total: Int, held: List<ReviewKey>): Flow<Int> {
        val details = held.mapNotNull { sessions.find(it)?.details }
        if (details.isEmpty()) return flowOf(total)
        return combine(details) { states -> total - states.count { answered(it, account) } }
    }

    /** True when a session's details show the pull request no longer waits for the user. */
    private fun answered(state: LoadingState<PullRequest>, account: AccountId): Boolean {
        val pr = (state as? LoadingState.Loaded)?.value ?: return false
        val me = userOf(account) ?: return false
        return !ChangeDetector.waitsFor(pr, me)
    }
}
