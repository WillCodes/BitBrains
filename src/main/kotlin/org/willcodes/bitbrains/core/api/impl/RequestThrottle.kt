package org.willcodes.bitbrains.core.api.impl

import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** Limits for pacing one account's requests. */
internal data class PacingLimits(
    /** Requests that may start at once after a quiet period. */
    val burst: Int = 12,
    /** Sustained requests per second once the burst is used up. */
    val perSecond: Double = 4.0,
    /** Requests in flight at the same time. */
    val concurrent: Int = 6,
    /** Back-off after a rate-limit answer that did not say how long to wait; doubled on each further one. */
    val defaultBackOff: Duration = 30.seconds,
    /** The longest back-off. */
    val maxBackOff: Duration = 10.minutes,
) {
    init {
        require(burst >= 1 && perSecond > 0 && concurrent >= 1) { "Pacing limits must be positive" }
    }
}

/**
 * Paces the requests of one account so bursts stay inside Bitbucket's limits, and backs off after a rate-limit
 * answer: while backing off, requests are refused at once instead of being sent, so a 429 never turns into a
 * retry loop. Shared by every client of the account. [nanoTime] is the clock, replaceable in tests.
 */
internal class RequestThrottle(
    private val limits: PacingLimits = PacingLimits(),
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val bucketLock = Any()
    private val inFlight = Semaphore(limits.concurrent)
    private var tokens = limits.burst.toDouble()
    private var lastRefill = nanoTime()

    private val backOffLock = Any()
    private var blockedUntil: Long? = null
    private var consecutiveLimits = 0

    /** How long requests are still refused, or null when they may be sent. */
    fun remainingBackOff(): Duration? = synchronized(backOffLock) {
        val until = blockedUntil ?: return null
        val left = until - nanoTime()
        if (left <= 0) {
            blockedUntil = null
            null
        } else {
            left.nanoseconds
        }
    }

    /** Records a rate-limit answer; returns how long requests will now be refused. */
    fun onRateLimited(retryAfter: Duration?): Duration = synchronized(backOffLock) {
        consecutiveLimits++
        val wait = retryAfter?.coerceIn(1.seconds, limits.maxBackOff) ?: run {
            val doubled = limits.defaultBackOff * (1 shl (consecutiveLimits - 1).coerceAtMost(8))
            doubled.coerceAtMost(limits.maxBackOff)
        }
        blockedUntil = nanoTime() + wait.inWholeNanoseconds
        wait
    }

    /** Records a response that was not a rate-limit answer. */
    fun onAnswered() = synchronized(backOffLock) { consecutiveLimits = 0 }

    /**
     * Runs [block] once a pacing slot is free and fewer than the concurrent limit are in flight. While backing
     * off, before or after waiting for the slot, returns [refused] with the time left instead. A caller cancelled
     * while waiting gives its slot back, so cancelled bursts do not delay later requests.
     */
    suspend fun <T> paced(refused: (Duration) -> T, block: suspend () -> T): T {
        remainingBackOff()?.let { return refused(it) }
        val wait = reserve()
        if (wait > 0) {
            try {
                delay(wait.nanoseconds)
            } catch (e: CancellationException) {
                refund()
                throw e
            }
            remainingBackOff()?.let {
                refund()
                return refused(it)
            }
        }
        return inFlight.withPermit { block() }
    }

    /** Takes one token, going into debt when none is left; returns how long the caller must wait for its slot. */
    private fun reserve(): Long = synchronized(bucketLock) {
        refill()
        tokens -= 1.0
        if (tokens >= 0) 0L else (-tokens / limits.perSecond * 1_000_000_000.0).toLong()
    }

    private fun refund() = synchronized(bucketLock) {
        refill()
        tokens = (tokens + 1.0).coerceAtMost(limits.burst.toDouble())
    }

    private fun refill() {
        val now = nanoTime()
        val elapsedSeconds = (now - lastRefill) / 1_000_000_000.0
        tokens = (tokens + elapsedSeconds * limits.perSecond).coerceAtMost(limits.burst.toDouble())
        lastRefill = now
    }
}