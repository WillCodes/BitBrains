package org.willcodes.bitbrains.core.localstate.impl

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.localstate.LocalLoad
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.localstate.PullRequestLocalState
import org.willcodes.bitbrains.core.localstate.ReviewMark
import org.willcodes.bitbrains.core.localstate.SeenMarks
import org.willcodes.bitbrains.core.localstate.SeenMark
import org.willcodes.bitbrains.core.localstate.StorageProblem
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import java.io.IOException
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * The local state store over [files] (null when the storage folder cannot be found: everything is then kept in
 * memory for the IDE session). Disk work runs on [io]; loads run in [scope].
 *
 * Every change of an account's files is made by one holder at a time: within this store under the account's mutex,
 * and across stores and IDE processes under the account's file lock. A change reads the file afresh under the lock,
 * applies itself to what it read and writes the result, so the changes of two writers are both kept.
 *
 * Once [followAccounts] runs, only signed-in accounts touch the disk: what is recorded for any other account is kept
 * in memory, so nothing of an account that signed out is written again after its folder was deleted.
 */
internal class LocalStateCore(
    private val scope: CoroutineScope,
    private val files: LocalStateFiles?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Instant = Instant::now,
    private val maxSeen: Int = MAX_SEEN,
    private val maxViewed: Int = MAX_VIEWED,
    private val maxPullRequestFiles: Int = MAX_PULL_REQUEST_FILES,
) : LocalStateStore {
    /** What a store keeps of one file: its flow, the content last read or written, and the file's stamp then. */
    private class Entry<F, V>(initial: LocalLoad<V>) {
        val flow = MutableStateFlow(initial)
        @Volatile var content: F? = null
        @Volatile var stamp: Long? = null
        @Volatile var loaded = false
        @Volatile var used = System.nanoTime()
    }

    private val seen = ConcurrentHashMap<AccountId, Entry<SeenFile, SeenMarks>>()
    private val states = ConcurrentHashMap<ReviewKey, Entry<PullRequestFile, PullRequestLocalState>>()
    private val mutexes = ConcurrentHashMap<AccountId, Mutex>()

    private val viewers = HashMap<ReviewKey, Int>()
    private val viewingKeys = MutableStateFlow<Set<ReviewKey>>(emptySet())
    override val viewing: StateFlow<Set<ReviewKey>> = viewingKeys.asStateFlow()

    /** What could not be stored, by file, until a later read or write of it succeeds. */
    private val failures = ConcurrentHashMap<String, StorageProblem>()
    private val problem = MutableStateFlow(if (files == null) StorageProblem.FOLDER else null)
    override val storageProblem: StateFlow<StorageProblem?> = problem.asStateFlow()

    /** The signed-in accounts once [followAccounts] runs; null before, when every account may use the disk. */
    @Volatile
    private var signedIn: Set<AccountId>? = null

    private fun mutex(account: AccountId): Mutex = mutexes.computeIfAbsent(account) { Mutex() }

    /** The files [account] may use: none without a folder, and none for an account that is not signed in. */
    private fun diskFor(account: AccountId): LocalStateFiles? = files?.takeIf { signedIn?.contains(account) != false }

    /**
     * Notes whether the file at [path] of [account] is stored now. Nothing is noted for an account kept in memory on
     * purpose (signed out).
     */
    private fun noteStored(account: AccountId, path: Path?, stored: Boolean) {
        val disk = files ?: return
        if (signedIn?.contains(account) == false || path == null) return
        val name = path.toString()
        if (stored) failures.remove(name) else failures[name] = if (disk.isNewerKept(path)) StorageProblem.NEWER_FILE else StorageProblem.FOLDER
        val now = failures.values.toSet()
        problem.value = when {
            StorageProblem.FOLDER in now -> StorageProblem.FOLDER
            StorageProblem.NEWER_FILE in now -> StorageProblem.NEWER_FILE
            else -> null
        }
    }

    // ---- seen marks ----

    override fun seenMarks(account: AccountId): StateFlow<LocalLoad<SeenMarks>> {
        var created = false
        val entry = seen.computeIfAbsent(account) {
            created = true
            Entry(LocalLoad.Loading)
        }
        if (created) scope.launch { loadSeen(account, entry, onlyIfChanged = false) }
        return entry.flow.asStateFlow()
    }

    override fun reloadSeen(account: AccountId) {
        val entry = seen[account] ?: return
        scope.launch { loadSeen(account, entry, onlyIfChanged = true) }
    }

    private suspend fun loadSeen(account: AccountId, entry: Entry<SeenFile, SeenMarks>, onlyIfChanged: Boolean) = withContext(io) {
        mutex(account).withLock {
            if (!onlyIfChanged && entry.loaded) return@withLock
            val disk = diskFor(account)
            if (onlyIfChanged && (disk == null || disk.stamp(disk.seenFile(account)) == entry.stamp)) return@withLock
            val (file, stored) = readOrCreateSeen(account)
            publishSeen(entry, file, stored)
        }
    }

    /** Reads [account]'s seen file under its lock, creating it when there is none; the content and whether it is on disk. */
    private fun readOrCreateSeen(account: AccountId): Pair<SeenFile, Boolean> {
        val known = seen[account]?.content
        val disk = diskFor(account) ?: return (known ?: SeenFile.empty(account, now())) to false
        val path = disk.seenFile(account)
        return disk.withLock(account) {
            when (val read = disk.read(path, SeenFile.KIND)) {
                is FileRead.Read -> if (read.value.account == account) read.value to true else createSeen(disk, account, path)
                FileRead.Missing, FileRead.SetAside -> createSeen(disk, account, path)
                FileRead.Blocked -> (known ?: SeenFile.empty(account, now())) to false
            }
        } ?: ((known ?: SeenFile.empty(account, now())) to false)
    }

    private fun createSeen(disk: LocalStateFiles, account: AccountId, path: Path): Pair<SeenFile, Boolean> {
        val file = SeenFile.empty(account, now())
        return file to tryWrite { disk.write(path, SeenFile.KIND, file) }
    }

    private fun publishSeen(entry: Entry<SeenFile, SeenMarks>, file: SeenFile, stored: Boolean) {
        noteStored(file.account, files?.seenFile(file.account), stored)
        entry.content = file
        entry.loaded = true
        entry.stamp = diskFor(file.account)?.let { it.stamp(it.seenFile(file.account)) }
        entry.flow.value = LocalLoad.Ready(file.toMarks(), stored)
    }

    override suspend fun markSeen(account: AccountId, pr: PullRequest) {
        val entry = seen.computeIfAbsent(account) { Entry(LocalLoad.Loading) }
        if (entry.loaded && entry.content?.toMarks()?.isCurrent(pr) == true) return
        val mark = SeenMark.of(pr)
        withContext(io) {
            mutex(account).withLock {
                val change = { base: SeenFile -> base.with(pr.id, mark, now(), maxSeen) }
                val result = diskFor(account)?.let { disk ->
                    disk.withLock(account) {
                        val path = disk.seenFile(account)
                        val base = when (val read = disk.read(path, SeenFile.KIND)) {
                            is FileRead.Read -> read.value.takeIf { it.account == account } ?: SeenFile.empty(account, now())
                            FileRead.Missing, FileRead.SetAside -> SeenFile.empty(account, now())
                            FileRead.Blocked -> return@withLock null
                        }
                        val changed = change(base)
                        changed to tryWrite { disk.write(path, SeenFile.KIND, changed) }
                    }
                }
                val (file, stored) = result ?: (change(entry.content ?: SeenFile.empty(account, now())) to false)
                publishSeen(entry, file, stored)
            }
        }
    }

    // ---- viewing ----

    override fun view(key: ReviewKey, holder: CoroutineScope) {
        synchronized(viewers) {
            viewers[key] = (viewers[key] ?: 0) + 1
            viewingKeys.value = viewers.keys.toSet()
        }
        holder.coroutineContext.job.invokeOnCompletion {
            synchronized(viewers) {
                val count = (viewers[key] ?: 1) - 1
                if (count <= 0) viewers.remove(key) else viewers[key] = count
                viewingKeys.value = viewers.keys.toSet()
            }
            trim()
        }
    }

    /**
     * Lets go of pull request state no view holds beyond the [MAX_IDLE_STATES] used last; what is let go is read again
     * when next asked for.
     */
    private fun trim() {
        val idle = synchronized(viewers) { states.entries.filter { it.key !in viewers } }
        if (idle.size <= MAX_IDLE_STATES) return
        idle.sortedBy { it.value.used }.take(idle.size - MAX_IDLE_STATES).forEach { (key, entry) -> states.remove(key, entry) }
    }

    /** The number of pull requests whose state is in memory, for tests. */
    internal val statesInMemory: Int get() = states.size

    // ---- pull request state ----

    override fun state(key: ReviewKey): StateFlow<LocalLoad<PullRequestLocalState>> {
        var created = false
        val entry = states.computeIfAbsent(key) {
            created = true
            Entry(LocalLoad.Loading)
        }
        entry.used = System.nanoTime()
        if (created) scope.launch { loadState(key, entry) }
        return entry.flow.asStateFlow()
    }

    override fun knownState(key: ReviewKey): PullRequestLocalState? = states[key]?.flow?.value?.let { (it as? LocalLoad.Ready)?.value }

    private suspend fun loadState(key: ReviewKey, entry: Entry<PullRequestFile, PullRequestLocalState>) = withContext(io) {
        mutex(key.account).withLock {
            if (entry.loaded) return@withLock
            val disk = diskFor(key.account)
            val read = disk?.withLock(key.account) { disk.read(disk.pullRequestFile(key), PullRequestFile.kind(key)) }
            val (file, stored) = when (read) {
                is FileRead.Read -> read.value to true
                FileRead.Missing, FileRead.SetAside -> PullRequestFile.empty(key) to true
                FileRead.Blocked, null -> PullRequestFile.empty(key) to false
            }
            publishState(entry, file, stored)
        }
    }

    private fun publishState(entry: Entry<PullRequestFile, PullRequestLocalState>, file: PullRequestFile, stored: Boolean) {
        noteStored(file.key.account, files?.pullRequestFile(file.key), stored)
        entry.content = file
        entry.loaded = true
        entry.flow.value = LocalLoad.Ready(file.toState(), stored)
    }

    override suspend fun setViewed(key: ReviewKey, paths: Collection<String>, commit: String, viewed: Boolean) {
        require(CommitHashes.isValid(commit)) { "Invalid commit hash" }
        if (paths.isEmpty()) return
        changeState(key) { it.withViewed(paths, commit, viewed, now(), maxViewed) }
    }

    override fun startSetViewed(key: ReviewKey, paths: Collection<String>, commit: String, viewed: Boolean) {
        scope.launch { setViewed(key, paths, commit, viewed) }
    }

    override suspend fun moveViewed(key: ReviewKey, from: String, to: String, changed: Set<String>) {
        require(CommitHashes.isValid(to)) { "Invalid commit hash" }
        changeState(key) { it.withMoved(from, to, changed) }
    }

    override suspend fun recordReview(key: ReviewKey, mark: ReviewMark) {
        changeState(key) { file ->
            val known = file.lastReview
            if (known != null && !mark.at.isAfter(known.at)) file else file.copy(lastReview = StoredReview(mark.commit, mark.at))
        }
    }

    private suspend fun changeState(key: ReviewKey, change: (PullRequestFile) -> PullRequestFile) = withContext(io) {
        val entry = states.computeIfAbsent(key) { Entry(LocalLoad.Loading) }
        entry.used = System.nanoTime()
        mutex(key.account).withLock {
            val result = diskFor(key.account)?.let { disk ->
                disk.withLock(key.account) {
                    val path = disk.pullRequestFile(key)
                    val base = when (val read = disk.read(path, PullRequestFile.kind(key))) {
                        is FileRead.Read -> read.value
                        FileRead.Missing, FileRead.SetAside -> PullRequestFile.empty(key)
                        FileRead.Blocked -> return@withLock null
                    }
                    val changed = change(base)
                    if (changed == base) return@withLock changed to true
                    val stored = tryWrite {
                        if (changed.isEmpty) disk.delete(path) else disk.write(path, PullRequestFile.kind(key), changed)
                    }
                    if (stored && !changed.isEmpty) disk.prunePullRequestFiles(key.account, maxPullRequestFiles, heldFiles(disk, key.account) + path)
                    changed to stored
                }
            }
            val (file, stored) = result ?: (change(entry.content ?: PullRequestFile.empty(key)) to false)
            publishState(entry, file, stored)
        }
        trim()
    }

    /** The files of [account]'s pull requests that a view holds now; they are never pruned. */
    private fun heldFiles(disk: LocalStateFiles, account: AccountId): Set<Path> =
        synchronized(viewers) { viewers.keys.filter { it.account == account } }.map(disk::pullRequestFile).toSet()

    // ---- accounts ----

    override suspend fun forget(account: AccountId) = withContext(io) {
        mutex(account).withLock {
            files?.let { disk ->
                val name = disk.accountFolderName(account)
                disk.withFolderLock(name) { disk.deleteAccountFolder(name) } ?: disk.deleteAccountFolder(name)
            }
            seen[account]?.let { entry -> publishSeen(entry, SeenFile.empty(account, now()), stored = diskFor(account) != null) }
            states.forEach { (key, entry) -> if (key.account == account) publishState(entry, PullRequestFile.empty(key), stored = diskFor(account) != null) }
        }
    }

    /**
     * Follows the signed-in accounts: [initial] now, then each set [changes] reports. An account that leaves the set
     * has its state deleted and touches the disk no more. At start, what is left of accounts not in [initial] (signed
     * out while nothing watched) is deleted too, also when no account is signed in.
     */
    fun followAccounts(initial: Set<AccountId>, changes: Flow<Set<AccountId>>) {
        signedIn = initial
        scope.launch {
            sweep(initial)
            var previous = initial
            changes.collect { current ->
                val before = previous
                previous = current
                signedIn = current
                (before - current).forEach { forget(it) }
            }
        }
    }

    private suspend fun sweep(signedIn: Set<AccountId>) = withContext(io) {
        val disk = files ?: return@withContext
        val kept = signedIn.map(disk::accountFolderName).toSet()
        (disk.accountFolderNames() - kept).forEach { name ->
            disk.withFolderLock(name) { disk.deleteAccountFolder(name) }
        }
    }

    /** Runs [write]; false, after logging the failure's kind, when the disk refused. */
    private inline fun tryWrite(write: () -> Unit): Boolean = try {
        write()
        true
    } catch (e: IOException) {
        LOCAL_STATE_LOG.warn("Local state could not be written: ${e.javaClass.simpleName}")
        false
    }

    companion object {
        /** The most seen marks kept per account. */
        const val MAX_SEEN: Int = 2000

        /** The most viewed files kept per pull request. */
        const val MAX_VIEWED: Int = 5000

        /** The most pull request files kept per account; those changed longest ago go first. */
        const val MAX_PULL_REQUEST_FILES: Int = 500

        /** The most pull requests whose state is kept in memory while no view holds them. */
        const val MAX_IDLE_STATES: Int = 20
    }
}
