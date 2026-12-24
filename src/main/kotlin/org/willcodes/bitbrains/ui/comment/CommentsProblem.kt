package org.willcodes.bitbrains.ui.comment

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession

/**
 * Why this pull request's comments are missing, worded for display: none could be read so far, and the last attempt
 * failed. Null when comments are shown (also older ones); while another attempt runs the last answer stays.
 */
internal fun PullRequestSession.commentsProblem(): Flow<String?> = comments
    .filter { it !is LoadingState.Loading }
    .map { state -> (state as? LoadingState.Failed)?.takeIf { it.lastValue == null }?.let { ErrorText.message(it.error) } }
    .onStart { emit(null) }
    .distinctUntilChanged()
