package org.willcodes.bitbrains.ui.comment

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.User
import java.util.concurrent.ConcurrentHashMap

/**
 * The members of a workspace, for completing mentions: read once per account and workspace and kept for [maxAgeMillis],
 * then read again when next asked for. Reading runs in the asking coroutine, so it ends when that ends (an editor
 * closing); nothing is kept from a read that did not finish. A token without the scope to read members gives no
 * members, without an error, and is not asked again until the age passes.
 */
internal class MemberCache(
    private val read: suspend (account: AccountId, workspace: String, refresh: Boolean) -> BitbucketResult<List<User>>,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxAgeMillis: Long = DEFAULT_MAX_AGE_MILLIS,
) {
    private class Entry(val members: List<User>, val readAt: Long)

    private val entries = ConcurrentHashMap<Pair<AccountId, String>, Entry>()
    private val locks = ConcurrentHashMap<Pair<AccountId, String>, Mutex>()

    /** The members read and still fresh, or null; never reads. */
    fun cached(account: AccountId, workspace: String): List<User>? =
        entries[account to workspace]?.takeIf { now() - it.readAt < maxAgeMillis }?.members

    /** The members of [workspace], read when none are kept or they are older than the age limit; empty when they cannot be read. */
    suspend fun members(account: AccountId, workspace: String): List<User> {
        val key = account to workspace
        cached(account, workspace)?.let { return it }
        return locks.computeIfAbsent(key) { Mutex() }.withLock {
            cached(account, workspace)?.let { return@withLock it }
            val expired = entries.containsKey(key)
            when (val result = read(account, workspace, expired)) {
                is BitbucketResult.Success -> result.value.also { entries[key] = Entry(it, now()) }
                is BitbucketResult.Failure -> {
                    // Without the scope the answer will not change soon: kept as no members. Other failures may pass.
                    if (result.error is BitbucketError.Forbidden) entries[key] = Entry(emptyList(), now())
                    emptyList()
                }
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_AGE_MILLIS: Long = 60 * 60 * 1000L
    }
}

/** The IDE's [MemberCache], reading through [RepositoryService]. */
@Service(Service.Level.APP)
internal class WorkspaceMembers {
    val cache = MemberCache({ account, workspace, refresh ->
        when (val result = service<RepositoryService>().members(account, workspace, refresh)) {
            is BitbucketResult.Success -> BitbucketResult.Success(result.value.items)
            is BitbucketResult.Failure -> result
        }
    })

    companion object {
        fun getInstance(): WorkspaceMembers = service()
    }
}
