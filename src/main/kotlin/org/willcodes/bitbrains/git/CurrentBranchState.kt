package org.willcodes.bitbrains.git

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.intellij.openapi.diagnostic.Logger
import kotlin.coroutines.cancellation.CancellationException
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.LoggedFailure
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.git.impl.CurrentBranchPullRequests
import org.willcodes.bitbrains.git.impl.GitTargets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The checked-out branch of the project's Bitbucket repository: the git root it is checked out in ([rootPath]), the
 * account the repository is read through, the commit checked out ([localHead], null when git has none yet) and the
 * branch's open pull requests from that repository ([pullRequests], null while they are not known, as for a branch
 * that tracks another remote or a detached head).
 */
internal data class CurrentBranchInfo(
    val rootPath: String,
    val account: AccountId,
    val localHead: String?,
    val pullRequests: List<PullRequest>?,
)

/**
 * Keeps [state] as the latest value of [read], read again on [dispatcher] after each [signal]: signals that come while
 * a read runs make one more read, never a queue of them. Nothing is read before the first signal. A read that fails
 * keeps the last value and the next signal reads again.
 */
internal class LatestReads<T>(scope: CoroutineScope, dispatcher: CoroutineDispatcher, private val read: () -> T?) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val mutableState = MutableStateFlow<T?>(null)
    val state: StateFlow<T?> = mutableState.asStateFlow()

    private val mutableReads = MutableStateFlow(0)

    /** How many reads have ended, failed or not. */
    val reads: StateFlow<Int> = mutableReads.asStateFlow()

    init {
        scope.launch(dispatcher) {
            for (signal in wake) {
                try {
                    mutableState.value = read()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Reading the current branch failed", LoggedFailure(e))
                } finally {
                    mutableReads.update { it + 1 }
                }
            }
        }
    }

    private companion object {
        val LOG = Logger.getInstance(LatestReads::class.java)
    }

    fun signal() {
        wake.trySend(Unit)
    }
}

/**
 * The project's [CurrentBranchInfo], kept up to date in the background and never read on the UI thread: read again
 * when a git repository changes, when the lookup of the branch's pull requests has a new answer, and when the
 * project's Bitbucket repository or account changes. Null while the project has no Bitbucket repository. Starts
 * following on the first read of [state]. A project service.
 */
@Service(Service.Level.PROJECT)
internal class CurrentBranchState(private val project: Project, private val scope: CoroutineScope) {
    private val started = AtomicBoolean()
    private val reads = LatestReads(scope, Dispatchers.Default, ::read)

    /** The checked-out branch of the project's Bitbucket repository, or null. */
    val state: StateFlow<CurrentBranchInfo?>
        get() {
            start()
            return reads.state
        }

    /** How many reads of the branch have ended. */
    val readCount: StateFlow<Int>
        get() {
            start()
            return reads.reads
        }

    private fun start() {
        if (!started.compareAndSet(false, true)) return
        project.messageBus.connect(scope).subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { reads.signal() })
        scope.launch { CurrentBranchPullRequests.getInstance(project).changes.collect { reads.signal() } }
        scope.launch { project.service<RepositoryResolver>().target.collect { reads.signal() } }
    }

    private fun read(): CurrentBranchInfo? {
        val target = GitTargets.forProject(project) ?: return null
        val repository = target.gitRepository
        val pullRequests = CurrentBranchPullRequests.getInstance(project).pullRequests(repository)
        return CurrentBranchInfo(repository.root.path, target.account, repository.currentRevision, pullRequests)
    }

    companion object {
        fun getInstance(project: Project): CurrentBranchState = project.service()
    }
}
