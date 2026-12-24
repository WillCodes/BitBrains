package org.willcodes.bitbrains.core.sync.impl

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SettingsCategory
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.sync.PollMark
import org.willcodes.bitbrains.core.sync.PollTarget
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/** The marks of the latest polls, by polled repository: what was told already, so a restart tells nothing twice. */
internal interface PollMarkStore {
    /** The marks kept for [target]'s pull requests; empty when none were kept. */
    fun marks(target: PollTarget): Map<PrId, PollMark>

    /**
     * Records [marks], from a poll of [target] at [at]. The marks of pull requests the poll did not list are kept (a
     * pull request can drop out of the list and come back), unless their pull request was last updated more than
     * [MARK_MAX_AGE] before [at]; at most [MAX_MARKS_PER_TARGET] are kept, the most recently updated.
     */
    fun update(target: PollTarget, marks: Map<PrId, PollMark>, at: Instant)

    /** Forgets every mark of [account]. */
    fun forget(account: AccountId)
}

/** Most pull requests whose marks are kept per polled repository; the most recently updated are kept. */
internal const val MAX_MARKS_PER_TARGET: Int = 500

/** The mark of a pull request not listed any more is kept this long after the pull request's last update. */
internal val MARK_MAX_AGE: Duration = Duration.ofDays(30)

/** The marks of a repository not polled for this long are forgotten. */
internal val TARGET_MAX_IDLE: Duration = Duration.ofDays(90)

/** Marks in memory only, lost when the IDE closes. */
internal class MemoryPollMarkStore : PollMarkStore {
    private val lock = Any()
    private val byTarget = HashMap<PollTarget, Map<PrId, PollMark>>()
    private val polledAt = HashMap<PollTarget, Instant>()

    override fun marks(target: PollTarget): Map<PrId, PollMark> = synchronized(lock) { byTarget[target].orEmpty() }

    override fun update(target: PollTarget, marks: Map<PrId, PollMark>, at: Instant) {
        val oldest = at.minus(MARK_MAX_AGE)
        synchronized(lock) {
            val kept = byTarget[target].orEmpty().filterValues { !it.updatedOn.isBefore(oldest) } + marks
            put(target, kept, at)
        }
    }

    override fun forget(account: AccountId) {
        synchronized(lock) {
            byTarget.keys.removeAll { it.account == account }
            polledAt.keys.removeAll { it.account == account }
        }
    }

    /** Sets the marks of [target] as last polled [at], keeping the most recently updated. */
    fun put(target: PollTarget, marks: Map<PrId, PollMark>, at: Instant) {
        val kept = marks.entries.sortedByDescending { it.value.updatedOn }.take(MAX_MARKS_PER_TARGET).associate { it.key to it.value }
        synchronized(lock) {
            if (kept.isEmpty()) byTarget.remove(target) else byTarget[target] = kept
            polledAt[target] = at
        }
    }

    /** When [target] was last polled, or null. */
    fun polledAt(target: PollTarget): Instant? = synchronized(lock) { polledAt[target] }

    /** Forgets the repositories last polled before [before]. */
    fun forgetPolledBefore(before: Instant) {
        synchronized(lock) {
            val idle = polledAt.filterValues { it.isBefore(before) }.keys
            byTarget.keys.removeAll(idle)
            polledAt.keys.removeAll(idle)
        }
    }

    /** Forgets everything. */
    fun clear() {
        synchronized(lock) {
            byTarget.clear()
            polledAt.clear()
        }
    }

    /** Every target with marks. */
    fun targets(): Set<PollTarget> = synchronized(lock) { byTarget.keys.toSet() }
}

/**
 * The poll marks, kept with the IDE's application state on this machine only (not roamed, not exported): an
 * application service. Each polled repository's marks are one entry, written as JSON, with the time it was last
 * polled; an entry that cannot be read is dropped, so its pull requests count as not looked at before and only what
 * the user has not seen is told. Repositories not polled for [TARGET_MAX_IDLE] are forgotten. [now] is the clock.
 */
@State(
    name = "BitBrainsPollMarks",
    storages = [Storage("bitbrains-poll-marks.xml", roamingType = RoamingType.DISABLED, exportable = false)],
    category = SettingsCategory.OTHER,
    exportable = false,
)
internal class PersistentPollMarks(private val now: () -> Instant = Instant::now) : PollMarkStore, PersistentStateComponent<PersistentPollMarks.Bean> {
    /** Entries keyed `account repository`: each a JSON object from pull request number to mark, and its last poll time. */
    class Bean {
        var entries: MutableMap<String, String> = mutableMapOf()
        var polledAt: MutableMap<String, String> = mutableMapOf()
    }

    private val memory = MemoryPollMarkStore()

    override fun marks(target: PollTarget): Map<PrId, PollMark> = memory.marks(target)

    override fun update(target: PollTarget, marks: Map<PrId, PollMark>, at: Instant) = memory.update(target, marks, at)

    override fun forget(account: AccountId) = memory.forget(account)

    override fun getState(): Bean = Bean().apply {
        memory.forgetPolledBefore(now().minus(TARGET_MAX_IDLE))
        memory.targets().forEach { target ->
            val marks = memory.marks(target).filterKeys { it.repo == target.repository }.mapKeys { it.key.number }
            if (marks.isEmpty()) return@forEach
            val name = nameOf(target)
            entries[name] = JSON.encodeToString(MARKS, marks)
            memory.polledAt(target)?.let { polledAt[name] = it.toString() }
        }
    }

    override fun loadState(state: Bean) {
        memory.clear()
        val loadedAt = now()
        state.entries.forEach { (name, text) ->
            val target = targetOf(name) ?: return@forEach
            val marks = try {
                JSON.decodeFromString(MARKS, text)
            } catch (_: SerializationException) {
                return@forEach
            } catch (_: IllegalArgumentException) {
                return@forEach
            }
            // An entry without a readable time counts as polled now, so it is kept for the full idle time.
            val polled = state.polledAt[name]?.let { text -> try { Instant.parse(text) } catch (_: DateTimeParseException) { null } } ?: loadedAt
            memory.put(target, marks.filterKeys { it > 0 }.mapKeys { PrId(target.repository, it.key) }, polled)
        }
        memory.forgetPolledBefore(loadedAt.minus(TARGET_MAX_IDLE))
    }

    private fun nameOf(target: PollTarget): String = "${target.account.value} ${target.repository.fullName}"

    private fun targetOf(name: String): PollTarget? {
        val parts = name.split(' ')
        if (parts.size != 2) return null
        val account = runCatching { AccountId(parts[0]) }.getOrNull() ?: return null
        val repository = RepoRef.parse(parts[1]) ?: return null
        return PollTarget(account, repository)
    }

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
        val MARKS = MapSerializer(Long.serializer(), PollMark.serializer())
    }
}
