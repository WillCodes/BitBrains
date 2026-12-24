package org.willcodes.bitbrains.core.account.impl

import com.intellij.dvcs.repo.VcsRepositoryManager
import com.intellij.dvcs.repo.VcsRepositoryMappingListener
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import kotlinx.coroutines.CompletableDeferred
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.DefaultAccountSetting
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.account.RepositoryState
import org.willcodes.bitbrains.core.account.RepositoryTarget
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.RepoRef

/**
 * Resolves the project's repository from its git remotes. Starts listening when [state] or [target] is first read:
 * to git repository changes (remotes added, removed or edited) and to changes of the project's git roots; remotes
 * are read off the UI thread. The repository is read through the accounts only when a remote's host has accounts of
 * more than one server (see [RepositoryResolution.resolveChecked]).
 */
internal class RepositoryResolverImpl(private val project: Project, private val scope: CoroutineScope) : RepositoryResolver {
    override val state: StateFlow<RepositoryState> by lazy {
        RepositoryResolution.states(
            remotes = gitRemotes(),
            accounts = flow { emitAll(service<AccountRegistry>().accounts) },
            defaultAccount = flow { emitAll(project.service<DefaultAccountSetting>().defaultAccount) },
            check = ::hasRepository,
        ).stateIn(scope, SharingStarted.Eagerly, RepositoryState.Unknown)
    }

    /** Reads [repository] through [account]: whether its server has it, or null when the answer says nothing. */
    private suspend fun hasRepository(account: AccountId, repository: RepoRef): Boolean? =
        when (val result = service<RepositoryService>().repository(account, repository)) {
            is BitbucketResult.Success -> true
            is BitbucketResult.Failure -> when (result.error) {
                is BitbucketError.NotFound, is BitbucketError.Forbidden -> false
                else -> null
            }
        }

    override val target: StateFlow<RepositoryTarget?> by lazy {
        MappedStateFlow(state) { (it as? RepositoryState.Resolved)?.target }
    }

    /**
     * The project's git remotes, first read once version control has initialised: until then the repositories may
     * not be known yet, and the state stays [RepositoryState.Unknown] instead of saying there is no remote.
     */
    private fun gitRemotes(): Flow<List<GitRemoteUrls>> = flow {
        val ready = CompletableDeferred<Unit>()
        ProjectLevelVcsManager.getInstance(project).runAfterInitialization { ready.complete(Unit) }
        ready.await()
        emitAll(remoteChanges())
    }

    private fun remoteChanges(): Flow<List<GitRemoteUrls>> = callbackFlow {
        val connection = project.messageBus.connect()
        connection.subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { trySend(Unit) })
        connection.subscribe(VcsRepositoryManager.VCS_REPOSITORY_MAPPING_UPDATED, VcsRepositoryMappingListener { trySend(Unit) })
        trySend(Unit)
        awaitClose { connection.disconnect() }
    }
        .conflate()
        .map { readRemotes() }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    private fun readRemotes(): List<GitRemoteUrls> =
        GitRepositoryManager.getInstance(project).repositories.flatMap { repository ->
            val root = repository.root.path
            repository.remotes.map { GitRemoteUrls(root, it.name, it.urls) }
        }
}

/**
 * A view of [source] through [transform], computed on read, so its value always agrees with the source's current
 * value. [transform] must be cheap and free of side effects.
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal class MappedStateFlow<T, R>(private val source: StateFlow<T>, private val transform: (T) -> R) : StateFlow<R> {
    override val value: R get() = transform(source.value)

    override val replayCache: List<R> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<R>): Nothing {
        source.map(transform).distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}

/** As [MappedStateFlow], over two sources: its value always agrees with the current values of both. */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal class CombinedStateFlow<A, B, R>(
    private val first: StateFlow<A>,
    private val second: StateFlow<B>,
    private val transform: (A, B) -> R,
) : StateFlow<R> {
    override val value: R get() = transform(first.value, second.value)

    override val replayCache: List<R> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<R>): Nothing {
        combine(first, second, transform).distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}
