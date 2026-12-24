package org.willcodes.bitbrains.ui.editor.impl

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.willcodes.bitbrains.core.model.EntityId

/** A thread to show once the editor of its file has placed it: the file's path in the pull request, the thread, and when it was asked for. */
internal data class PendingReveal(val path: String, val thread: EntityId, val askedAt: Long)

/**
 * The one thread "next comment" or "previous comment" still has to show after opening its file. Each move replaces
 * (or, within a file, clears) it, and it is dropped once shown, once the file's threads are known without it at a line
 * or waiting, or [timeoutMillis] after it was asked for, so the caret never jumps to it later.
 */
internal class PendingReveals(private val timeoutMillis: Long = TIMEOUT_MILLIS, private val now: () -> Long = System::currentTimeMillis) {
    private val current = MutableStateFlow<PendingReveal?>(null)

    val request: StateFlow<PendingReveal?> = current.asStateFlow()

    /** Asks to show [thread] once the editor of [path] places it; returns the request. */
    fun ask(path: String, thread: EntityId): PendingReveal = PendingReveal(path, thread, now()).also { current.value = it }

    fun clear() {
        current.value = null
    }

    /** Drops [request] if it is still the one asked for and its time is up. */
    fun expire(request: PendingReveal) {
        if (now() - request.askedAt >= timeoutMillis) current.compareAndSet(request, null)
    }

    /**
     * The placed thread of the file at [path] to show now, given its [threads], or null. Clears the request when it is
     * returned, when the file's threads are known ([EditorThreads.settled]) and it is neither placed nor waiting, and
     * when its time is up.
     */
    fun take(path: String, threads: EditorThreads): EditorThread? {
        val request = current.value ?: return null
        if (now() - request.askedAt >= timeoutMillis) {
            current.compareAndSet(request, null)
            return null
        }
        if (request.path != path) return null
        val placed = threads.placed.firstOrNull { it.thread.id == request.thread }
        if (placed != null) {
            current.compareAndSet(request, null)
            return placed
        }
        if (threads.settled && threads.waiting.none { it.id == request.thread }) current.compareAndSet(request, null)
        return null
    }

    companion object {
        const val TIMEOUT_MILLIS: Long = 10_000
    }
}
