package org.willcodes.bitbrains.core.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job

/**
 * A new scope with this scope's context whose job is a supervised child of this scope's job: cancelling it, or a
 * failure in it, leaves this scope running, and cancelling this scope cancels it.
 */
internal fun CoroutineScope.supervisedChildScope(): CoroutineScope =
    CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
