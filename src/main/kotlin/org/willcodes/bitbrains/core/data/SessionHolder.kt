package org.willcodes.bitbrains.core.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.ReviewKey

/** Whether this listed account can be read through now: Bitbucket accepts its token (as far as is known). */
internal fun BitbucketAccount.isUsable(): Boolean = status == AccountStatus.ACTIVE

/** The accounts of [accounts] that can be read through now: listed, with a token Bitbucket accepts. */
internal fun usableAccounts(accounts: List<BitbucketAccount>): Set<AccountId> =
    accounts.filter { it.isUsable() }.map { it.id }.toSet()

/** Whether [account] can be read through, as [usableAccounts] decides, now and each time that changes. */
internal fun AccountRegistry.usable(account: AccountId): Flow<Boolean> =
    accounts.map { account in usableAccounts(it) }.distinctUntilChanged()

/**
 * Holds the session of [key] for [scope]: acquires it with [acquire] at once, under a holder scope of its own that ends
 * with [scope] or when the session is replaced.
 *
 * [usable] says whether the key's account can be read through now: listed and active, as [usableAccounts] decides
 * (in practice [AccountRegistry.usable]); without it the account counts as usable throughout.
 *
 * With [open] given, it follows what happens to the session under it:
 * - When [open] no longer lists the key after having listed it, the session was closed (as on signing out): a new one
 *   is acquired and shown by [session].
 * - While the session held is not open (it was taken while signed out), it waits for [usable] to be true, read afresh
 *   each time it starts waiting, and then acquires a new one, once. Read afresh, a sign-out and sign-in quicker than
 *   the holder could follow still count: the holder never keeps a signed-out session while the account is usable.
 *   When signing in comes before the sessions will open one, the next change of [open] tries once more, and a session
 *   another view opens for the key is taken as soon as [open] lists it.
 * - When [usable] turns true again while the session held stays open, [usableAgain] says so: the session reloads its
 *   own parts that failed, and what its holders read themselves can be read again.
 */
internal class SessionHolder(
    private val scope: CoroutineScope,
    val key: ReviewKey,
    private val acquire: (holder: CoroutineScope) -> PullRequestSession,
    private val open: StateFlow<Set<ReviewKey>>? = null,
    usable: Flow<Boolean>? = null,
) {
    private val lock = Any()
    private var holder: CoroutineScope = scope.supervisedChildScope()
    private val state = MutableStateFlow(acquire(holder))
    private val usable: Flow<Boolean> = usable ?: flowOf(true)

    /** The wait for the account to be usable while the session held is not open; read and written under [lock]. */
    private var waiting: Job? = null

    /** Whether the next change of [open] tries once more: set when signing in came before the sessions would open one. */
    @Volatile
    private var retryOnChange: Boolean = false

    /** The session held now. */
    val session: StateFlow<PullRequestSession> = state.asStateFlow()

    private val again = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Emits each time the account became usable again while the session held stayed open. */
    val usableAgain: SharedFlow<Unit> = again.asSharedFlow()

    /** True once the session held was seen open: leaving [open] after that means it was closed under the holder. */
    @Volatile
    private var heldOpen: Boolean = open?.value?.contains(key) == true

    init {
        if (open != null) {
            scope.launch { follow(open) }
            scope.launch { sayUsableAgain(open) }
            synchronized(lock) { if (!heldOpen) waitUntilUsable() }
        }
    }

    /**
     * Acquires the session again under a new holder scope, letting the old one go: the same session while it is open,
     * a new one when it was closed.
     */
    fun reacquire() = reacquire(wait = true)

    /** As [reacquire]; with [wait], a session taken that is not open waits for the account to be usable. */
    private fun reacquire(wait: Boolean) = synchronized(lock) {
        val previous = holder
        holder = scope.supervisedChildScope()
        waiting = null
        state.value = acquire(holder)
        heldOpen = open?.value?.contains(key) == true
        previous.cancel()
        if (wait && open != null && !heldOpen) waitUntilUsable()
    }

    /**
     * Waits, in the holder scope (so a new session ends it), for the account to be usable, and then acquires a new
     * session once. [usable] is collected anew here, so its value now counts, however quickly it changed before.
     * With [afterUnusable], it first waits for the account to be unusable now, so a sign-out seen late does not count
     * as a sign-in. Called under [lock].
     */
    private fun waitUntilUsable(afterUnusable: Boolean = false) {
        if (waiting?.isActive == true) return
        val current = holder
        waiting = current.launch {
            if (afterUnusable) usable.first { !it }
            usable.first { it }
            synchronized(lock) {
                if (holder !== current || heldOpen || open?.value?.contains(key) == true) return@synchronized
                reacquire(wait = false)
                retryOnChange = !heldOpen
            }
        }
    }

    /**
     * Says when the account is usable again while the session held stays open. Collected on its own rather than with
     * [open], where a change of the open sessions could be taken together with it and the unusable value skipped.
     */
    private suspend fun sayUsableAgain(open: StateFlow<Set<ReviewKey>>) {
        var wasUsable = true
        usable.collect { account ->
            if (account && !wasUsable && heldOpen && key in open.value) again.tryEmit(Unit)
            wasUsable = account
        }
    }

    private suspend fun follow(open: StateFlow<Set<ReviewKey>>) {
        var lastKeys: Set<ReviewKey>? = null
        combine(open, usable) { keys, account -> keys to account }.collect { (keys, account) ->
            val keysChanged = lastKeys != null && keys != lastKeys
            lastKeys = keys
            when {
                // Another view opened the session while the one held is not open: take that one.
                key in keys && !heldOpen -> {
                    retryOnChange = false
                    reacquire(wait = true)
                }
                key in keys -> Unit
                retryOnChange && keysChanged -> {
                    retryOnChange = false
                    reacquire(wait = false)
                }
                // Closed under the holder (as on signing out).
                heldOpen -> reacquire(wait = true)
                // Signed out again while holding a session that is not open: wait for the next sign-in.
                !account -> synchronized(lock) { if (!heldOpen) waitUntilUsable(afterUnusable = true) }
            }
        }
    }
}
