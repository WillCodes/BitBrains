package org.willcodes.bitbrains.ui.notifications

import org.willcodes.bitbrains.core.sync.PollTarget

/**
 * Decides when the shown lists of a repository whose pull requests changed are read again: at once while the IDE is
 * active ([isActive]), otherwise when it is next activated. Reading a list marks the pull requests open in views as
 * seen, so it must not happen while the user is away: what arrived meanwhile is told first.
 */
internal class ListRefreshGate(private val isActive: () -> Boolean, private val refresh: suspend (PollTarget) -> Unit) {
    private val lock = Any()
    private val waiting = LinkedHashSet<PollTarget>()

    /** The pull requests of [target] changed in a poll. */
    suspend fun changed(target: PollTarget) {
        if (isActive()) {
            refresh(target)
        } else {
            synchronized(lock) { waiting += target }
        }
    }

    /** The IDE was activated: the lists that changed meanwhile are read again now. */
    suspend fun activated() {
        val due = synchronized(lock) { waiting.toList().also { waiting.clear() } }
        due.forEach { refresh(it) }
    }
}
