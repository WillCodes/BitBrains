package org.willcodes.bitbrains.agent.tools.impl

import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.loaded
import org.willcodes.bitbrains.core.data.stateOf
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.ReviewKey

/**
 * What read, draft and navigation tools may do with a pull request session: read it, and nothing else. They are handed
 * this, never the session, so no write of the session is within their reach.
 */
internal interface SessionReads {
    val key: ReviewKey

    /** Has [part] loaded and waits until no load of it is running. */
    suspend fun loaded(part: SessionPart)

    /** [part]'s state now. */
    fun state(part: SessionPart): LoadingState<*>

    /** The unified diff of the files at [paths]. */
    suspend fun diff(paths: List<String>): BitbucketResult<String>

    companion object {
        /** The reads of [session]. */
        fun of(session: PullRequestSession): SessionReads = object : SessionReads {
            override val key: ReviewKey get() = session.key

            override suspend fun loaded(part: SessionPart) = session.loaded(part)

            override fun state(part: SessionPart): LoadingState<*> = session.stateOf(part).value

            override suspend fun diff(paths: List<String>): BitbucketResult<String> = session.diff(paths)
        }
    }
}
