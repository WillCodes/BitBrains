package org.willcodes.bitbrains.core.drafts.impl

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.loaded
import kotlin.time.Duration.Companion.minutes

/**
 * The state once no load is running: a session part can start loading again right after a refresh returned (its
 * first load is still on its way), so readers wait for it to settle. Gives up after a few minutes with the state as
 * it is, so a stuck load never blocks publishing for good.
 */
internal suspend fun <T> StateFlow<LoadingState<T>>.settled(): LoadingState<T> =
    withTimeoutOrNull(SETTLE_TIMEOUT) { first { it !is LoadingState.Loading } } ?: value

/** Has [part] loaded and waits for it to settle, giving up as [settled] does. */
internal suspend fun PullRequestSession.settledLoad(part: SessionPart) {
    withTimeoutOrNull(SETTLE_TIMEOUT) { loaded(part) }
}

private val SETTLE_TIMEOUT = 3.minutes
