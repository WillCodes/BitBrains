package org.willcodes.bitbrains.git.impl

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.SessionPart
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Has the open pull requests of a branch read again after a push to it from the IDE, so what depends on their newest
 * commit (drafts whose lines it changed, above all) is right without waiting for anything else to notice. It asks for
 * nothing of a pull request that is not open, tells the user nothing, and no setting turns it off. A project service.
 */
@Service(Service.Level.PROJECT)
internal class ReadAfterPush(private val project: Project, private val scope: CoroutineScope) {
    /** A push to [branch] succeeded; returns at once. */
    fun pushed(branch: String) {
        scope.launch { PushedPullRequests(project.service<PullRequestSessions>()).readAgain(branch) }
    }
}

/** The pull requests of [sessions] whose source branch was pushed to; [sleep] waits. */
internal class PushedPullRequests(private val sessions: PullRequestSessions, private val sleep: suspend (Duration) -> Unit = { delay(it) }) {
    /**
     * Reads the details of every open pull request from [branch] again, and once more after [CATCH_UP]: Bitbucket needs a
     * moment to bring a pull request up to its branch. A branch of that name in another repository costs a needless read.
     */
    suspend fun readAgain(branch: String) = coroutineScope {
        for (key in sessions.open.value) {
            if (sessions.find(key)?.details?.value?.lastValue?.source?.branch != branch) continue
            launch {
                sessions.find(key)?.readAgain(setOf(SessionPart.DETAILS))
                sleep(CATCH_UP)
                sessions.find(key)?.readAgain(setOf(SessionPart.DETAILS))
            }
        }
    }

    companion object {
        val CATCH_UP: Duration = 5.seconds
    }
}
