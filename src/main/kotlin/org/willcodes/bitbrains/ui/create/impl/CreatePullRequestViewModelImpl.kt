package org.willcodes.bitbrains.ui.create.impl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.FileChanges
import org.willcodes.bitbrains.core.data.RepositoryPageToken
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.Branch
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.NewPullRequest
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.create.BranchSearch
import org.willcodes.bitbrains.ui.create.BranchesState
import org.willcodes.bitbrains.ui.create.CreateProblem
import org.willcodes.bitbrains.ui.create.CreatePullRequestViewModel
import org.willcodes.bitbrains.ui.create.CreateState
import org.willcodes.bitbrains.ui.create.ErrorMessage
import org.willcodes.bitbrains.ui.create.ExistingCheck
import org.willcodes.bitbrains.ui.create.ExistingPullRequest
import org.willcodes.bitbrains.ui.create.FilesComparison
import org.willcodes.bitbrains.ui.create.LocalBranch
import org.willcodes.bitbrains.ui.create.LocalBranchSource
import org.willcodes.bitbrains.ui.create.LocalBranches
import org.willcodes.bitbrains.ui.create.PreviewState
import org.willcodes.bitbrains.ui.create.PullRequestPrefill
import org.willcodes.bitbrains.ui.create.ReviewerSearch
import org.willcodes.bitbrains.ui.create.SourceChoice
import org.willcodes.bitbrains.ui.create.ShownFiles
import org.willcodes.bitbrains.ui.create.SourceStatus
import org.willcodes.bitbrains.ui.create.UiCreateBundle
import org.willcodes.bitbrains.ui.create.UnlistedBranches
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The create form over the repository service and the project's local branches. Everything it reads runs in
 * [scope]; [onCreated] is called once with the created pull request, [onOpen] when the user asks to open the
 * existing one. [author] is the account's user, left out of the prefilled reviewers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CreatePullRequestViewModelImpl(
    private val scope: CoroutineScope,
    private val account: AccountId,
    override val repository: RepoRef,
    private val service: RepositoryService,
    private val local: LocalBranchSource,
    private val author: () -> User?,
    private val onCreated: (PullRequest) -> Unit,
    private val onOpen: (PullRequest) -> Unit,
    private val onCreateFailed: (ErrorMessage) -> Unit = {},
    private val requestScope: CoroutineScope = scope,
    private val capabilities: ServerCapabilities = ServerCapabilities.CLOUD,
) : CreatePullRequestViewModel {
    /** Counts manual refreshes: everything is read again. */
    private val reload = MutableStateFlow(0)

    /** Counts reads of Bitbucket's branches asked for by a change of the source's remote-tracking branch. */
    private val remoteReload = MutableStateFlow(0)

    /** Counts retries of the open pull request lookup. */
    private val existingRetry = MutableStateFlow(0)

    private val localBranches = MutableStateFlow<LocalBranches?>(null)
    private val localKnown = MutableStateFlow(false)

    /** One read of the local branches at a time, so an older reading never replaces a newer one. */
    private val localReads = Mutex()
    private val mainBranch = MutableStateFlow<String?>(null)
    private val remoteHeads = MutableStateFlow<Map<String, String?>>(emptyMap())
    private val branchesState = MutableStateFlow<BranchesState>(BranchesState.Loading)
    private val chosenSource = MutableStateFlow<LocalBranch?>(null)
    private val chosenTarget = MutableStateFlow<String?>(null)

    /** The chosen target with its head as it was found, for one beyond the branches read; forgotten on a refresh. */
    @Volatile private var chosenTargetHead: Branch? = null

    private val titleText = MutableStateFlow("")
    private val descriptionText = MutableStateFlow("")
    private val chosenReviewers = MutableStateFlow<List<User>>(emptyList())

    /** Guards the fields' text together with whether the user changed them, so a prefill never lands after an edit. */
    private val fieldsLock = Any()
    private var titleEdited = false
    private var descriptionEdited = false

    /** Reviewers the user removed; the default reviewers never bring them back. */
    private val removedReviewers = HashSet<String>()

    /** Reviewers shown only because they are the chosen branches' default ones; other branches replace them. */
    private val defaultReviewers = HashSet<String>()

    /** The branches [defaultReviewers] are the defaults of; null when they hold for every branch. */
    private var defaultReviewersFor: Comparison? = null

    private val closeFlag = MutableStateFlow(false)
    private val search = MutableStateFlow<ReviewerSearch>(ReviewerSearch.NotLoaded)
    private val state = MutableStateFlow<CreateState>(CreateState.Editing)

    /** The open pull request lookup as it stands, for the branch it was made for. */
    internal sealed interface Lookup {
        data object NotNeeded : Lookup

        data class Checking(val branch: String) : Lookup

        data class Found(val branch: String, val pullRequests: List<PullRequest>) : Lookup

        data class Failed(val branch: String, val error: ErrorMessage) : Lookup
    }

    private val lookup = MutableStateFlow<Lookup>(Lookup.NotNeeded)

    override val targetBranches: StateFlow<BranchesState> = branchesState.asStateFlow()

    /** The source choices, the source, its status and the target, worked out together from the same readings. */
    private data class Branches(val choices: List<SourceChoice>, val source: LocalBranch?, val status: SourceStatus, val target: String?) {
        /** The source's name on Bitbucket, when it is there. */
        val onBitbucket: String? get() = source?.remoteName?.takeIf { status is SourceStatus.Pushed || status is SourceStatus.Differs }
    }

    /**
     * The branches as they stand now. Everything is read at once, so the source is always one of the choices and the
     * target the one that goes with them: nothing judges one reading against an older one of another.
     */
    private fun currentBranches(): Branches {
        val branches = localBranches.value
        val remote = branchesState.value
        val chosen = chosenSource.value
        val choices = choicesOf(branches, remote, chosen)
        val from = choices.firstOrNull { isChosen(it.branch, chosen, branches?.current) }?.branch
        val status = statusOf(from, localKnown.value, remote, choices, remoteHeads.value, branches)
        val into = chosenTarget.value ?: mainBranch.value ?: (remote as? BranchesState.Loaded)?.names?.let { names -> FALLBACK_MAIN_BRANCHES.firstOrNull { it in names } }
        return Branches(choices, from, status, into)
    }

    private val shownBranches: StateFlow<Branches> =
        merge(localBranches, localKnown, branchesState, remoteHeads, chosenSource, chosenTarget, mainBranch)
            .map { currentBranches() }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, currentBranches())

    override val sourceChoices: StateFlow<List<SourceChoice>> = shownBranches.map { it.choices }.stateIn(scope, SharingStarted.Eagerly, shownBranches.value.choices)

    override val source: StateFlow<LocalBranch?> = shownBranches.map { it.source }.stateIn(scope, SharingStarted.Eagerly, shownBranches.value.source)

    override val sourceStatus: StateFlow<SourceStatus> = shownBranches.map { it.status }.stateIn(scope, SharingStarted.Eagerly, shownBranches.value.status)

    override val target: StateFlow<String?> = shownBranches.map { it.target }.stateIn(scope, SharingStarted.Eagerly, shownBranches.value.target)

    override val title: StateFlow<String> = titleText.asStateFlow()
    override val description: StateFlow<String> = descriptionText.asStateFlow()
    override val reviewers: StateFlow<List<User>> = chosenReviewers.asStateFlow()
    override val reviewerSearch: StateFlow<ReviewerSearch> = search.asStateFlow()
    override val closeSourceBranch: StateFlow<Boolean> = closeFlag.asStateFlow()
    override val offersCloseSourceBranch: Boolean = capabilities.closeSourceBranchOnCreate
    override val createState: StateFlow<CreateState> = state.asStateFlow()

    /** True while the form holds a title or description the user typed, or reviewers they chose, not yet sent. */
    fun holdsUnsentText(): Boolean =
        state.value !is CreateState.Created && (titleEdited || descriptionEdited || chosenReviewers.value.isNotEmpty())

    /** The two branches to compare, when both are known, the source is on Bitbucket and they differ. */
    private data class Comparison(val source: String, val target: String)

    private val comparison: StateFlow<Comparison?> = shownBranches.map { shown ->
        val from = shown.onBitbucket
        val into = shown.target
        if (from == null || into == null || from == into) null else Comparison(from, into)
    }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, null)

    /** What the preview compares, read again on a manual refresh or when Bitbucket's head of either branch moves. */
    private data class PreviewKey(val comparison: Comparison?, val reload: Int, val sourceHead: String?, val targetHead: String?)

    /** The comparison the preview last showed a result for, kept while the same comparison is read again. */
    @Volatile private var shownComparison: Comparison? = null

    override val preview: StateFlow<PreviewState> =
        combine(comparison, reload, remoteHeads) { compared, count, heads -> PreviewKey(compared, count, compared?.let { heads[it.source] }, compared?.let { heads[it.target] }) }
            .distinctUntilChanged()
            .transformLatest { key ->
                val compared = key.comparison
                if (compared == null) {
                    shownComparison = null
                    emit(PreviewState.Waiting)
                } else {
                    // A reload of what is already shown keeps it on screen until the new result arrives.
                    if (compared != shownComparison) emit(PreviewState.Loading)
                    val loaded = loadPreview(compared)
                    shownComparison = compared.takeIf { loaded !is PreviewState.Failed }
                    emit(loaded)
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, PreviewState.Waiting)

    /** The hash of the commit the user selected, or null. */
    private val chosenCommit = MutableStateFlow<String?>(null)

    /** The files of commits read so far, by hash: a commit's changes never change. */
    private val commitFiles = ConcurrentHashMap<String, FileChanges>()

    /** Moves when a selected commit's files are asked for again. */
    private val commitFilesReads = MutableStateFlow(0)

    override fun retryCommitFiles() {
        commitFilesReads.update { it + 1 }
    }

    /**
     * The chosen commit as the preview lists it, set at once by [selectCommit] (so a view following it never sees an
     * older choice after a newer one) and again when the preview changes. Written under [selectionLock].
     */
    private val selected = MutableStateFlow<Commit?>(null)
    private val selectionLock = Any()

    override val selectedCommit: StateFlow<Commit?> = selected.asStateFlow()

    /** The commit [hash] names in [shown], when that is a ready preview listing it. */
    private fun listed(shown: PreviewState, hash: String?): Commit? =
        hash?.let { wanted -> (shown as? PreviewState.Ready)?.commits?.firstOrNull { it.hash == wanted } }

    init {
        // A choice of commit holds for one comparison, and only while the preview lists that commit: it is never
        // brought back by comparing the same branches again later.
        scope.launch {
            comparison.drop(1).collect {
                synchronized(selectionLock) {
                    chosenCommit.value = null
                    selected.value = null
                }
            }
        }
        scope.launch {
            preview.collect { shown ->
                synchronized(selectionLock) {
                    if (shown is PreviewState.Ready) chosenCommit.update { hash -> hash?.takeIf { wanted -> shown.commits.any { it.hash == wanted } } }
                    selected.value = listed(shown, chosenCommit.value)
                }
            }
        }
    }

    override val shownFiles: StateFlow<ShownFiles> =
        combine(preview, selectedCommit, commitFilesReads, ::Triple)
            .distinctUntilChanged()
            .transformLatest { (shown, commit, _) ->
                val ready = shown as? PreviewState.Ready
                val known = commit?.let { commitFiles[it.hash] }
                when {
                    ready == null -> emit(ShownFiles.None)
                    commit == null -> emit(ShownFiles.All(ready.changes))
                    known != null -> emit(ShownFiles.OfCommit(commit, known))
                    else -> {
                        emit(ShownFiles.Loading(commit))
                        emit(loadCommitFiles(commit))
                    }
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, ShownFiles.None)

    override fun comparisonOf(shown: ShownFiles): FilesComparison? = when (shown) {
        is ShownFiles.All -> {
            val ready = (preview.value as? PreviewState.Ready)?.takeIf { it.changes == shown.changes }
            ready?.commits?.firstOrNull()?.let { FilesComparison(account, repository, it.hash, ready.target, shown.changes.files) }
        }
        is ShownFiles.OfCommit -> shown.commit.parents.firstOrNull()?.let { FilesComparison(account, repository, shown.commit.hash, it, shown.changes.files) }
        ShownFiles.None, is ShownFiles.Loading, is ShownFiles.Failed -> null
    }

    override fun checkoutOfSource(): String? {
        val branches = localBranches.value ?: return null
        return branches.root?.takeIf { currentBranches().source?.let { it.isLocal && it.name == branches.current } == true }
    }

    override val existingCheck: StateFlow<ExistingCheck> =
        combine(lookup, shownBranches) { current, shown -> checkOf(current, shown.source, shown.status, shown.target) }
            .stateIn(scope, SharingStarted.Eagerly, ExistingCheck.NotNeeded)

    override val existing: StateFlow<ExistingPullRequest?> =
        existingCheck.map { (it as? ExistingCheck.Known)?.found }.stateIn(scope, SharingStarted.Eagerly, null)

    override val problems: StateFlow<List<CreateProblem>> =
        // Derived from the lookup itself, not from existingCheck, so a source just found on Bitbucket is never
        // judged by the answer for the previous one.
        combine(shownBranches, titleText, lookup, ::problemsOf).stateIn(scope, SharingStarted.Eagerly, listOf(CreateProblem.LOADING))

    init {
        scope.launch { combine(reload, remoteReload, ::Pair).collectLatest { loadBranches() } }
        scope.launch { reload.collectLatest { readLocal() } }
        scope.launch { local.changes.collect { gitChanged() } }
        scope.launch {
            if (capabilities.defaultReviewersByBranch) comparison.collectLatest { branches ->
                dropDefaultReviewers()
                branches?.let { loadDefaultReviewers(it) }
            }
            else loadDefaultReviewers(null)
        }
        scope.launch {
            combine(shownBranches, reload, existingRetry) { shown, count, retries -> Triple(shown.onBitbucket, count, retries) }.distinctUntilChanged().collectLatest { (branch, _, _) ->
                if (branch == null) {
                    lookup.value = Lookup.NotNeeded
                } else {
                    lookup.value = Lookup.Checking(branch)
                    lookup.value = openPullRequestsFrom(branch)
                }
            }
        }
        scope.launch {
            combine(shownBranches, preview, ::Pair).collect { (branches, shown) -> prefillText(branches.source, shown) }
        }
    }


    /**
     * A git change: the local branches are read again; Bitbucket's branches only when the chosen source's
     * remote-tracking branch moved (a push or fetch), so a commit or checkout costs no request. Nothing is compared with
     * branches not read yet: Bitbucket's are being read for the first time then too.
     */
    private suspend fun gitChanged() = localReads.withLock {
        val compares = localKnown.value
        val before = chosenLocal(localBranches.value)
        readLocalNow()
        val after = chosenLocal(localBranches.value)
        if (compares && (before?.remoteHash != after?.remoteHash || before?.onRemote != after?.onRemote)) remoteReload.value += 1
    }

    private fun chosenLocal(branches: LocalBranches?): LocalBranch? {
        val chosen = chosenSource.value
        return branches?.branches?.firstOrNull { isChosen(it, chosen, branches.current) }
    }

    /**
     * True when [branch] is the source: the checked-out branch until one is [chosen]. A branch chosen from Bitbucket
     * is found by its name there, so a local branch made for it later stands for it.
     */
    private fun isChosen(branch: LocalBranch, chosen: LocalBranch?, current: String?): Boolean = when {
        chosen == null -> branch.isLocal && branch.name == current
        chosen.isLocal -> branch.isLocal && branch.name == chosen.name
        else -> branch.onRemote && branch.remoteName == chosen.remoteName
    }

    // ---- loading ----

    private suspend fun loadBranches() = coroutineScope {
        val repositoryRead = async { service.repository(account, repository) }
        val branchesRead = async { service.branches(account, repository, limit = BRANCH_LIMIT) }
        val branches = branchesRead.await()
        // The main branch is known before the branches are shown, so the target never starts on a fallback name.
        (repositoryRead.await() as? BitbucketResult.Success)?.let { mainBranch.value = it.value.mainBranch }
        when (branches) {
            is BitbucketResult.Success -> {
                remoteHeads.value = branches.value.items.associate { it.name to it.commitHash }
                branchesState.value = BranchesState.Loaded(branches.value.items.map { it.name }, branches.value.complete)
            }
            is BitbucketResult.Failure -> branchesState.value = BranchesState.Failed(errorMessage(branches.error))
        }
    }

    private suspend fun readLocal() = localReads.withLock { readLocalNow() }

    /** Called with [localReads] held. */
    private suspend fun readLocalNow() {
        localBranches.value = local.read()
        localKnown.value = true
    }

    /** Takes away the default reviewers of the branches chosen before; reviewers the user chose stay. */
    private fun dropDefaultReviewers() = synchronized(fieldsLock) {
        chosenReviewers.value = chosenReviewers.value.filterNot { it.uuid in defaultReviewers }
        defaultReviewers.clear()
    }

    /** The reviewers to ask when merging [branches]: never the default ones of other branches still being replaced. */
    private fun reviewersFor(branches: Comparison): List<User> = synchronized(fieldsLock) {
        val stale = capabilities.defaultReviewersByBranch && defaultReviewersFor != branches
        if (stale) chosenReviewers.value.filterNot { it.uuid in defaultReviewers } else chosenReviewers.value
    }

    /** Adds the repository's default reviewers, or those for [branches], in place of those of the branches before. */
    private suspend fun loadDefaultReviewers(branches: Comparison?) {
        val read = if (branches == null) service.defaultReviewers(account, repository)
        else service.defaultReviewers(account, repository, branches.source, branches.target, sourceRepo = repository)
        val defaults = (read as? BitbucketResult.Success)?.value ?: return
        val prefilled = PullRequestPrefill.reviewers(defaults, author())
        // Defaults join whoever the user chose already, except the ones the user removed.
        synchronized(fieldsLock) {
            val kept = chosenReviewers.value.filterNot { it.uuid in defaultReviewers }
            val added = prefilled.filter { user -> user.uuid !in removedReviewers && kept.none { it.uuid == user.uuid } }
            defaultReviewers.clear()
            defaultReviewers += added.map { it.uuid }
            defaultReviewersFor = branches
            chosenReviewers.value = (kept + added).distinctBy { it.uuid }
        }
    }

    private suspend fun openPullRequestsFrom(branch: String): Lookup =
        when (val found = service.pullRequestsForBranch(account, repository, branch, setOf(PullRequestState.OPEN), sourceRepo = repository, limit = LOOKUP_LIMIT)) {
            is BitbucketResult.Success -> Lookup.Found(branch, found.value.items)
            is BitbucketResult.Failure -> Lookup.Failed(branch, errorMessage(found.error))
        }

    private suspend fun loadPreview(compared: Comparison): PreviewState = coroutineScope {
        // Noted before the reads: a head read later may be newer than what they compared.
        val target = remoteHeads.value[compared.target] ?: chosenTargetHead?.takeIf { it.name == compared.target }?.commitHash ?: compared.target
        val commitsRead = async { service.commitsBetween(account, repository, compared.source, compared.target, limit = COMMIT_LIMIT) }
        val filesRead = async { service.changesBetween(account, repository, compared.source, compared.target) }
        val commits = commitsRead.await()
        val files = filesRead.await()
        when {
            commits is BitbucketResult.Failure -> PreviewState.Failed(errorMessage(commits.error))
            files is BitbucketResult.Failure -> PreviewState.Failed(errorMessage(files.error))
            else -> {
                val commitList = (commits as BitbucketResult.Success).value
                val fileList = (files as BitbucketResult.Success).value
                if (commitList.items.isEmpty()) PreviewState.NoChanges
                else PreviewState.Ready(commitList.items, commitList.complete, fileList, target)
            }
        }
    }

    /** The files [commit] changed against its first parent: what the IDE's git log lists for a selected commit. */
    private suspend fun loadCommitFiles(commit: Commit): ShownFiles {
        val parent = commit.parents.firstOrNull()
            ?: return ShownFiles.Failed(commit, ErrorMessage(UiCreateBundle.message("preview.commit.no.parent"), ""))
        // Compared from the merge base, which for a commit and its parent is the parent itself.
        return when (val read = service.changesBetween(account, repository, commit.hash, parent)) {
            is BitbucketResult.Success -> {
                commitFiles[commit.hash] = read.value
                ShownFiles.OfCommit(commit, read.value)
            }
            is BitbucketResult.Failure -> ShownFiles.Failed(commit, errorMessage(read.error))
        }
    }

    /** Prefills the fields the user has not changed, from the branch and commits once they are known. */
    private fun prefillText(from: LocalBranch?, shown: PreviewState) {
        if (from == null || shown is PreviewState.Loading) return
        val commits = (shown as? PreviewState.Ready)?.commits.orEmpty()
        synchronized(fieldsLock) {
            if (!titleEdited) titleText.value = PullRequestPrefill.title(from.remoteName, commits)
            if (!descriptionEdited) descriptionText.value = PullRequestPrefill.description(commits)
        }
    }

    // ---- derived state ----

    private fun choicesOf(branches: LocalBranches?, remote: BranchesState, chosen: LocalBranch?): List<SourceChoice> {
        val loaded = remote as? BranchesState.Loaded
        val onBitbucket = loaded?.names?.toSet().orEmpty()
        fun pushed(branch: LocalBranch): Boolean =
            if (loaded != null && loaded.complete) branch.remoteName in onBitbucket else branch.onRemote || branch.remoteName in onBitbucket
        val local = branches?.branches.orEmpty()
            .map { SourceChoice(it, pushed(it)) }
            .filter { it.pushed || it.branch.name == branches?.current }
            .sortedWith(compareBy<SourceChoice> { it.branch.name != branches?.current }.thenBy { it.branch.name })
        val elsewhere = chosen?.takeIf { !it.isLocal && local.none { choice -> isChosen(choice.branch, it, branches?.current) } } ?: return local
        return local + SourceChoice(elsewhere, pushed(elsewhere))
    }

    private fun statusOf(from: LocalBranch?, known: Boolean, remote: BranchesState, choices: List<SourceChoice>, heads: Map<String, String?>, branches: LocalBranches?): SourceStatus {
        if (!known) return SourceStatus.Unknown
        if (from == null) return SourceStatus.NoBranch
        if (remote is BranchesState.Loading) return SourceStatus.Unknown
        val choice = choices.firstOrNull { it.branch == from } ?: return SourceStatus.NoBranch
        // The IDE's push dialog pushes the checked-out branch, so only that one is offered a push.
        val checkedOut = from.name == branches?.current
        if (!choice.pushed) return SourceStatus.NotPushed(from, canPush = checkedOut)
        val remoteHead = heads[from.remoteName] ?: from.remoteHash
        val localHead = from.headHash
        return if (remoteHead != null && localHead != null && !CommitHashes.sameCommit(remoteHead, localHead)) {
            SourceStatus.Differs(from, canPush = checkedOut && from.ahead == true)
        } else {
            SourceStatus.Pushed
        }
    }

    private fun problemsOf(shown: Branches, titleValue: String, current: Lookup): List<CreateProblem> =
        problemsOf(shown.source, shown.status, shown.target, titleValue, checkOf(current, shown.source, shown.status, shown.target))

    private fun problemsOf(from: LocalBranch?, status: SourceStatus, into: String?, titleValue: String, check: ExistingCheck): List<CreateProblem> =
        buildList {
            when {
                status is SourceStatus.Unknown -> add(CreateProblem.LOADING)
                from == null -> add(CreateProblem.NO_SOURCE)
                status is SourceStatus.NotPushed -> add(CreateProblem.SOURCE_NOT_PUSHED)
                check is ExistingCheck.Checking -> add(CreateProblem.LOADING)
                check is ExistingCheck.Failed -> add(CreateProblem.EXISTING_UNKNOWN)
            }
            if (into == null && status !is SourceStatus.Unknown) add(CreateProblem.NO_TARGET)
            if (from != null && into != null && from.remoteName == into) add(CreateProblem.SAME_BRANCH)
            if (titleValue.isBlank()) add(CreateProblem.NO_TITLE)
            if ((check as? ExistingCheck.Known)?.found?.sameTarget == true) add(CreateProblem.ALREADY_EXISTS)
        }

    // ---- user input ----

    override fun selectSource(branch: LocalBranch) {
        chosenSource.value = branch
    }

    /** Bitbucket's branches as far as they are known: those read, and until all are, those git saw at the last fetch. */
    override fun knownTargets(): List<Branch> {
        val loaded = branchesState.value as? BranchesState.Loaded
        val heads = remoteHeads.value
        val read = loaded?.names.orEmpty().map { Branch(it, heads[it]) }
        return if (loaded?.complete == true) read else (read + localBranches.value?.remote.orEmpty()).distinctBy { it.name }
    }

    override fun knownSources(): List<SourceChoice> {
        val offered = sourceChoices.value
        val names = offered.filter { it.pushed }.map { it.branch.remoteName }.toSet()
        return offered + knownTargets().filter { it.name !in names }.map(SourceChoice::onServer)
    }

    override fun unlistedBranches(query: String): UnlistedBranches {
        val loaded = branchesState.value as? BranchesState.Loaded
        return when {
            loaded == null -> UnlistedBranches.ON_SERVER
            loaded.complete -> UnlistedBranches.NONE
            query.isBlank() -> UnlistedBranches.TYPE_TO_FIND
            else -> UnlistedBranches.ON_SERVER
        }
    }

    override suspend fun findBranches(query: String, after: RepositoryPageToken?): BranchSearch =
        when (val found = service.branchesPage(account, repository, query.trim(), after)) {
            is BitbucketResult.Success -> BranchSearch.Found(found.value.items, found.value.next)
            is BitbucketResult.Failure -> BranchSearch.Failed(errorMessage(found.error))
        }

    override fun selectTarget(name: String, commitHash: String?) {
        chosenTargetHead = Branch(name, commitHash)
        chosenTarget.value = name
    }

    override fun setTitle(text: String) {
        synchronized(fieldsLock) {
            if (text == titleText.value) return
            titleEdited = true
            titleText.value = text
        }
    }

    override fun setDescription(text: String) {
        synchronized(fieldsLock) {
            if (text == descriptionText.value) return
            descriptionEdited = true
            descriptionText.value = text
        }
    }

    override fun addReviewer(user: User) {
        synchronized(fieldsLock) {
            removedReviewers.remove(user.uuid)
            defaultReviewers.remove(user.uuid)
            chosenReviewers.value = (chosenReviewers.value + user).distinctBy { it.uuid }
        }
    }

    override fun removeReviewer(user: User) {
        synchronized(fieldsLock) {
            removedReviewers.add(user.uuid)
            chosenReviewers.value = chosenReviewers.value.filterNot { it.uuid == user.uuid }
        }
    }

    override fun setCloseSourceBranch(value: Boolean) {
        closeFlag.value = value
    }

    override fun selectCommit(commit: Commit?) {
        synchronized(selectionLock) {
            chosenCommit.value = commit?.hash
            selected.value = listed(preview.value, commit?.hash)
        }
    }

    override fun loadReviewerSearch() {
        val current = search.value
        if (current !is ReviewerSearch.NotLoaded && current !is ReviewerSearch.Unavailable) return
        if (!search.compareAndSet(current, ReviewerSearch.Loading)) return
        scope.launch {
            search.value = when (val read = service.members(account, repository.workspace)) {
                is BitbucketResult.Success -> ReviewerSearch.Available(read.value.items)
                is BitbucketResult.Failure -> ReviewerSearch.Unavailable(errorMessage(read.error))
            }
        }
    }

    override val searchesReviewers: Boolean get() = capabilities.searchesUsers

    override suspend fun findReviewers(query: String): ReviewerSearch =
        when (val found = service.findUsers(account, repository, query.trim(), MOST_FOUND)) {
            is BitbucketResult.Success -> {
                val left = chosenReviewers.value.map { it.uuid }.toSet() + listOfNotNull(author()?.uuid)
                ReviewerSearch.Available(found.value.filter { it.uuid !in left }, complete = found.value.size < MOST_FOUND)
            }
            is BitbucketResult.Failure -> ReviewerSearch.Unavailable(errorMessage(found.error))
        }

    override fun reviewerCandidates(query: String, limit: Int): List<User> {
        val members = (search.value as? ReviewerSearch.Available)?.members ?: return emptyList()
        val chosen = chosenReviewers.value.map { it.uuid }.toSet()
        val authorUuid = author()?.uuid
        val needle = query.trim().lowercase(Locale.ROOT)
        return members.asSequence()
            .filter { it.uuid !in chosen && it.uuid != authorUuid }
            .filter { needle.isEmpty() || it.displayName.lowercase(Locale.ROOT).contains(needle) || it.nickname?.lowercase(Locale.ROOT)?.contains(needle) == true }
            .take(limit)
            .toList()
    }

    override fun push() {
        when (val status = currentBranches().status) {
            is SourceStatus.NotPushed -> if (status.canPush) local.offerPush(status.branch)
            is SourceStatus.Differs -> if (status.canPush) local.offerPush(status.branch)
            else -> Unit
        }
    }

    override fun retryExisting() {
        existingRetry.value += 1
    }

    override fun refresh() {
        chosenTargetHead = null
        reload.value += 1
    }

    override fun create(asDraft: Boolean) {
        val shown = currentBranches()
        val from = shown.source
        val into = shown.target
        val titleValue = titleText.value
        if (problemsOf(shown, titleValue, lookup.value).isNotEmpty() || from == null || into == null) return
        val current = state.value
        if (current is CreateState.Creating || current is CreateState.Created) return
        if (!state.compareAndSet(current, CreateState.Creating(asDraft))) return
        val request = NewPullRequest(
            title = titleValue.trim(),
            sourceBranch = from.remoteName,
            destinationBranch = into,
            description = descriptionText.value,
            reviewerUuids = reviewersFor(Comparison(from.remoteName, into)).map { it.uuid },
            draft = asDraft,
            closeSourceBranch = closeFlag.value && offersCloseSourceBranch,
        )
        // In the request scope: closing the view does not cancel a request Bitbucket may already be carrying out.
        requestScope.launch {
            when (val result = service.createPullRequest(account, repository, request)) {
                is BitbucketResult.Success -> {
                    state.value = CreateState.Created(result.value, asDraft)
                    onCreated(result.value)
                }
                is BitbucketResult.Failure -> {
                    val error = errorMessage(result.error)
                    state.value = CreateState.Failed(error)
                    onCreateFailed(error)
                }
            }
        }
    }

    override fun openExisting() {
        existing.value?.let { onOpen(it.pullRequest) }
    }

    private fun errorMessage(error: BitbucketError): ErrorMessage = ErrorMessage(ErrorText.message(error), ErrorText.details(error))

    companion object {
        /**
         * Open pull requests of the source read at most: all of them in practice, so one into the chosen target is
         * never left out.
         */
        const val LOOKUP_LIMIT: Int = 500

        /**
         * Where the open pull request lookup stands for source [from] with [status], answered by lookup [current]:
         * a source on Bitbucket always needs its own answer, so an earlier answer, or none yet, counts as checking.
         */
        internal fun checkOf(current: Lookup, from: LocalBranch?, status: SourceStatus, into: String?): ExistingCheck {
            val branch = from?.remoteName?.takeIf { status is SourceStatus.Pushed || status is SourceStatus.Differs }
                ?: return ExistingCheck.NotNeeded
            return when (current) {
                is Lookup.Failed -> if (current.branch == branch) ExistingCheck.Failed(current.error) else ExistingCheck.Checking
                is Lookup.Found -> if (current.branch == branch) ExistingCheck.Known(match(current, into)) else ExistingCheck.Checking
                Lookup.NotNeeded, is Lookup.Checking -> ExistingCheck.Checking
            }
        }

        private fun match(found: Lookup.Found, into: String?): ExistingPullRequest? {
            val fromBranch = found.pullRequests.filter { it.source.branch == found.branch }
            val same = fromBranch.firstOrNull { it.destination.branch == into }
            return when {
                same != null -> ExistingPullRequest(same, sameTarget = true)
                fromBranch.isNotEmpty() -> ExistingPullRequest(fromBranch.first(), sameTarget = false)
                else -> null
            }
        }

        /** At most this many branches are read with the form; the others are found by searching. */
        const val BRANCH_LIMIT: Int = 1000

        /** At most this many commits are shown in the preview and used to prefill. */
        const val COMMIT_LIMIT: Int = 100

        /** The most people one search for a reviewer gives. */
        const val MOST_FOUND: Int = 50

        /** Targets tried, in order, when Bitbucket names no main branch. */
        private val FALLBACK_MAIN_BRANCHES = listOf("main", "master")
    }
}
