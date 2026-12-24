package org.willcodes.bitbrains.git.impl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.OptionalScope
import org.willcodes.bitbrains.core.account.canUse
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.Repository
import org.willcodes.bitbrains.core.model.Workspace
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

/** What the share form still lacks before it can share; in the order the form shows them. */
internal enum class ShareFormProblem { NO_ACCOUNT, NEEDS_SIGN_IN, NO_SCOPE, NO_WORKSPACE, INVALID_NAME, NAME_TAKEN, INVALID_REMOTE, REMOTE_TAKEN, DETACHED_HEAD }

/** The workspaces offered for the chosen account. */
internal sealed interface WorkspaceChoices {
    data object Loading : WorkspaceChoices

    data class Loaded(val workspaces: List<Workspace>) : WorkspaceChoices

    data class Failed(val error: GitHostingError) : WorkspaceChoices
}

/** The folder's git repository as sharing sees it. */
internal sealed interface FolderRepository {
    data object Checking : FolderRepository

    /** The folder has no repository of its own: sharing makes it one. */
    data object None : FolderRepository

    /** Sharing acts on the repository at [root]; [isFolder] when that is the project folder itself. */
    data class At(val root: Path, val isFolder: Boolean) : FolderRepository
}

/** Where sharing stands. */
internal sealed interface ShareState {
    data object Editing : ShareState

    /** The repository is being created; the form waits. */
    data object Creating : ShareState

    /** Nothing was created: the form stays open with [problem] and [error]. */
    data class Refused(val problem: ShareProblem, val error: GitHostingError) : ShareState

    /** The repository exists on Bitbucket; the form closes and the rest of the sharing goes on without it. */
    data class Created(val repository: Repository, val request: ShareRequest) : ShareState
}

/**
 * The "share project on Bitbucket" form without Swing, over one folder. Nothing is created and nothing is pushed until
 * [share] is called (the form's own button); then [ShareFlow.create] runs, and when it has created the repository
 * [onCreated] continues with [ShareFlow.publish] outside the form.
 *
 * - The account is the one chosen, else [preferredAccount], else the first usable one. An account whose token is
 *   known to lack the scope for creating repositories is refused with the scope's explanation before anything is sent.
 * - The workspace, or project, defaults to the user's personal one, else the first. On a server that has them, the
 *   personal project comes first.
 * - The repository is private by default, and asked to be wherever that can be asked ([asksVisibility]); [projectName]
 *   is the default name.
 * - Whether the name is taken is looked up while typing, so the form can say so before sharing.
 * - The form's own work runs in [scope], which ends with the form. Creating the repository runs in [work], which
 *   outlives it. Cancelling the form ([cancel]) is honoured: before the request to Bitbucket goes out nothing is done at
 *   all; once it has, a repository created anyway goes to [onCreatedAfterCancel], never to [onCreated], so nothing is
 *   added or pushed, and a refusal goes to [onRefusedAfterClose].
 */
@OptIn(FlowPreview::class)
internal class ShareViewModel(
    private val scope: CoroutineScope,
    private val work: CoroutineScope,
    val accounts: StateFlow<List<BitbucketAccount>>,
    private val service: RepositoryService,
    private val git: ShareGit,
    projectName: String,
    initialProtocol: CloneProtocol = CloneProtocol.HTTPS,
    private val preferredAccount: AccountId? = null,
    private val flow: ShareFlow = ShareFlow(service, git),
    private val onCreated: (Repository, ShareRequest) -> Unit = { _, _ -> },
    private val onRefusedAfterClose: (GitHostingError) -> Unit = {},
    private val onCreatedAfterCancel: (Repository, ShareRequest) -> Unit = { _, _ -> },
) {
    @Volatile private var cancelled = false

    private val chosenAccount = MutableStateFlow<AccountId?>(null)
    private val chosenWorkspace = MutableStateFlow<String?>(null)
    private val workspaceState = MutableStateFlow<WorkspaceChoices>(WorkspaceChoices.Loading)
    private val ownersReads = MutableStateFlow(0)
    private val nameText = MutableStateFlow(projectName.trim())
    private val privateFlag = MutableStateFlow(true)
    private val descriptionText = MutableStateFlow("")
    private val remoteText = MutableStateFlow(ShareRequest.DEFAULT_REMOTE)
    @Volatile private var remoteEdited = false
    private val repositoryState = MutableStateFlow<FolderRepository>(FolderRepository.Checking)
    private val remotesState = MutableStateFlow<Set<String>>(emptySet())
    private val headState = MutableStateFlow<GitHead>(GitHead.NoCommits)
    private val protocolState = MutableStateFlow(initialProtocol)
    private val takenState = MutableStateFlow<RepoRef?>(null)
    private val state = MutableStateFlow<ShareState>(ShareState.Editing)

    val account: StateFlow<BitbucketAccount?> = combine(accounts, chosenAccount) { list, chosen -> pick(list, chosen) }
        .stateIn(scope, SharingStarted.Eagerly, pick(accounts.value, null))

    /** Whether the form asks for a private or public repository and a description: false where the project decides. */
    val asksVisibility: StateFlow<Boolean> = account.map { it?.capabilities?.repositoryVisibility != false }
        .stateIn(scope, SharingStarted.Eagerly, account.value?.capabilities?.repositoryVisibility != false)

    val workspaces: StateFlow<WorkspaceChoices> = workspaceState.asStateFlow()

    /** The chosen workspace's slug, or null while none is known. */
    val workspace: StateFlow<String?> = combine(workspaceState, chosenWorkspace, account) { choices, chosen, current -> workspaceOf(choices, chosen, current) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    val name: StateFlow<String> = nameText.asStateFlow()
    val isPrivate: StateFlow<Boolean> = privateFlag.asStateFlow()
    val description: StateFlow<String> = descriptionText.asStateFlow()
    val remoteName: StateFlow<String> = remoteText.asStateFlow()
    val protocol: StateFlow<CloneProtocol> = protocolState.asStateFlow()
    val shareState: StateFlow<ShareState> = state.asStateFlow()

    /** The repository sharing acts on, once looked up. */
    val repository: StateFlow<FolderRepository> = repositoryState.asStateFlow()

    /** The repository sharing would create, or null while the workspace or a valid name is missing. */
    val target: StateFlow<RepoRef?> = combine(workspace, nameText) { ws, text -> ws?.let { w -> ShareNames.slugOf(text)?.let { RepoRef.of(w, it) } } }
        .stateIn(scope, SharingStarted.Eagerly, null)

    val problems: StateFlow<List<ShareFormProblem>> = combine(
        combine(account, workspaceState, workspace, ::Triple),
        combine(nameText, remoteText, takenState, target, ::Quad),
        remotesState,
        headState,
    ) { (current, choices, ws), (text, remote, taken, ref), remotes, head ->
        problemsOf(current, choices, ws, text, remote, taken, ref, remotes) + listOfNotNull(ShareFormProblem.DETACHED_HEAD.takeIf { head == GitHead.Detached })
    }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private data class Quad(val name: String, val remote: String, val taken: RepoRef?, val target: RepoRef?)

    init {
        scope.launch {
            val root = git.root()
            remotesState.value = if (root != null) git.remoteNames().orEmpty() else emptySet()
            headState.value = if (root != null) git.head() else GitHead.NoCommits
            if (!remoteEdited && ShareRequest.DEFAULT_REMOTE in remotesState.value) remoteText.value = ALTERNATIVE_REMOTE
            repositoryState.value = root?.let { FolderRepository.At(it, ShareRoots.same(it, git.folder)) } ?: FolderRepository.None
        }
        scope.launch {
            combine(account.map { it?.takeIf { a -> a.status == AccountStatus.ACTIVE }?.id }, ownersReads, ::Pair).distinctUntilChanged().collectLatest { (id, _) ->
                workspaceState.value = WorkspaceChoices.Loading
                if (id == null) return@collectLatest
                workspaceState.value = when (val read = service.repositoryOwners(id)) {
                    is BitbucketResult.Success -> WorkspaceChoices.Loaded(read.value.sortedWith(compareBy({ it.slug != ownProject(account.value) }, { it.slug })))
                    is BitbucketResult.Failure -> WorkspaceChoices.Failed(GitHostingError(ErrorText.message(read.error), ErrorText.details(read.error)))
                }
            }
        }
        scope.launch {
            combine(account, target, ::Pair).debounce(NAME_CHECK_DELAY).distinctUntilChanged().collectLatest { (current, ref) ->
                takenState.value = null
                if (current == null || ref == null || current.status != AccountStatus.ACTIVE) return@collectLatest
                val found = service.repository(current.id, ref)
                if (found is BitbucketResult.Success) takenState.value = ref
            }
        }
    }

    private fun pick(list: List<BitbucketAccount>, chosen: AccountId?): BitbucketAccount? =
        list.firstOrNull { it.id == chosen }
            ?: list.firstOrNull { it.id == preferredAccount }
            ?: list.firstOrNull { it.status == AccountStatus.ACTIVE }
            ?: list.firstOrNull()

    /**
     * The key of [current]'s personal project, where repositories are held by projects; null where they are held by
     * workspaces. A shared project may have the user's name as its key, so the `~` matters.
     */
    private fun ownProject(current: BitbucketAccount?): String? =
        current?.takeIf { !it.capabilities.repositoryVisibility }?.user?.nickname?.let { "~" + it.lowercase() }

    private fun workspaceOf(choices: WorkspaceChoices, chosen: String?, current: BitbucketAccount?): String? {
        val loaded = (choices as? WorkspaceChoices.Loaded)?.workspaces ?: return null
        val personal = ownProject(current) ?: current?.user?.nickname?.lowercase()
        return loaded.firstOrNull { it.slug == chosen }?.slug
            ?: loaded.firstOrNull { it.slug == personal }?.slug
            ?: loaded.firstOrNull()?.slug
    }

    private fun problemsOf(
        current: BitbucketAccount?,
        choices: WorkspaceChoices,
        ws: String?,
        text: String,
        remote: String,
        taken: RepoRef?,
        ref: RepoRef?,
        remotes: Set<String>,
    ): List<ShareFormProblem> = buildList {
        when {
            current == null -> add(ShareFormProblem.NO_ACCOUNT)
            current.status == AccountStatus.NEEDS_SIGN_IN -> add(ShareFormProblem.NEEDS_SIGN_IN)
            !current.canUse(OptionalScope.SHARE_PROJECT) -> add(ShareFormProblem.NO_SCOPE)
            // Not while [ws] has yet to follow the workspaces just read: one of them is chosen a moment later.
            choices is WorkspaceChoices.Failed || ws == null && choices is WorkspaceChoices.Loaded && choices.workspaces.isEmpty() ->
                add(ShareFormProblem.NO_WORKSPACE)
        }
        if (ShareNames.slugOf(text) == null) add(ShareFormProblem.INVALID_NAME)
        if (ref != null && ref == taken) add(ShareFormProblem.NAME_TAKEN)
        when {
            !ShareNames.isValidRemoteName(remote.trim()) -> add(ShareFormProblem.INVALID_REMOTE)
            remote.trim() in remotes -> add(ShareFormProblem.REMOTE_TAKEN)
        }
    }

    fun selectAccount(id: AccountId) {
        chosenAccount.value = id
        editedAfterRefusal()
    }

    /** Reads the workspaces (or projects) again after a failure. */
    fun retryWorkspaces() {
        ownersReads.update { it + 1 }
    }

    fun selectWorkspace(slug: String) {
        chosenWorkspace.value = slug
        editedAfterRefusal()
    }

    fun setName(text: String) {
        nameText.value = text
        editedAfterRefusal()
    }

    fun setPrivate(value: Boolean) {
        privateFlag.value = value
    }

    fun setDescription(text: String) {
        descriptionText.value = text
    }

    fun setRemoteName(text: String) {
        remoteEdited = true
        remoteText.value = text
        editedAfterRefusal()
    }

    fun setProtocol(protocol: CloneProtocol) {
        protocolState.value = protocol
    }

    /** A change to the form ends a refusal: the next share is judged on what the form holds then. */
    private fun editedAfterRefusal() {
        state.update { if (it is ShareState.Refused) ShareState.Editing else it }
    }

    /** The request the form holds now, or null while a problem stands in the way. */
    fun request(): ShareRequest? {
        if (problems.value.isNotEmpty() || workspace.value == null || repositoryState.value == FolderRepository.Checking) return null
        val current = account.value ?: return null
        val ws = workspace.value ?: return null
        // Where nobody can be asked, a repository that turns out public is reported rather than pushed to.
        val asks = current.capabilities.repositoryVisibility
        return ShareRequest(
            account = current.id,
            workspace = ws,
            name = nameText.value.trim(),
            isPrivate = !asks || privateFlag.value,
            description = if (asks) descriptionText.value else "",
            remoteName = remoteText.value.trim(),
            protocol = protocolState.value,
            server = current.server,
        )
    }

    /**
     * Shares as the form says, once: creates the repository; on success [shareState] becomes [ShareState.Created] and
     * [onCreated] carries on with the remote and the push. Does nothing while a problem stands or a share is running.
     */
    fun share() {
        val request = request() ?: return
        val current = state.value
        if (current is ShareState.Creating || current is ShareState.Created) return
        if (!state.compareAndSet(current, ShareState.Creating)) return
        work.launch {
            when (val outcome = flow.create(request) { cancelled }) {
                CreateOutcome.Cancelled -> state.value = ShareState.Editing
                is CreateOutcome.Created -> {
                    // What follows acts on the repository root checked now, which the request keeps.
                    val shared = request.copy(root = outcome.root)
                    state.value = ShareState.Created(outcome.repository, shared)
                    if (cancelled) onCreatedAfterCancel(outcome.repository, shared) else onCreated(outcome.repository, shared)
                }
                is CreateOutcome.Refused -> {
                    if (outcome.problem == ShareProblem.NAME_TAKEN) request.repository?.let { takenState.value = it }
                    state.value = ShareState.Refused(outcome.problem, outcome.error)
                    if (cancelled) onRefusedAfterClose(outcome.error)
                }
            }
        }
    }

    /**
     * The form was cancelled or closed without a created repository: a share still running sends nothing more, or, if
     * its request already went out, reports instead of publishing. Does nothing once the repository was created.
     */
    fun cancel() {
        if (state.value !is ShareState.Created) cancelled = true
    }

    companion object {
        /** The remote name used when `origin` is already taken. */
        const val ALTERNATIVE_REMOTE: String = "bitbucket"

        private val NAME_CHECK_DELAY = 300.milliseconds
    }
}
