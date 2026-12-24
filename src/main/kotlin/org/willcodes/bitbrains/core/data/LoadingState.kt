package org.willcodes.bitbrains.core.data

import org.willcodes.bitbrains.core.model.BitbucketError

/**
 * The state of one piece of loaded data, as exposed by every flow in this package.
 *
 * [lastValue] is the most recent value successfully loaded, kept while reloading and after a failure, so
 * views can keep showing it with a progress or error marker instead of going blank.
 */
internal sealed interface LoadingState<out T> {
    val lastValue: T?

    /** A load is running; [lastValue] is what was shown before, if anything. */
    data class Loading<out T>(override val lastValue: T? = null) : LoadingState<T>

    /** The latest load succeeded. */
    data class Loaded<out T>(val value: T) : LoadingState<T> {
        override val lastValue: T get() = value
    }

    /** The latest load failed with [error]; [lastValue] is the value from before, if any. */
    data class Failed<out T>(val error: BitbucketError, override val lastValue: T? = null) : LoadingState<T>

    companion object {
        /** The initial state: nothing loaded yet and a load about to start. */
        val INITIAL: LoadingState<Nothing> = Loading(null)
    }
}

/** The loading state that follows this one when a new load starts: keeps the last value. */
internal fun <T> LoadingState<T>.reloading(): LoadingState<T> = LoadingState.Loading(lastValue)

/** The loading state that follows this one when a load fails: keeps the last value. */
internal fun <T> LoadingState<T>.failedWith(error: BitbucketError): LoadingState<T> = LoadingState.Failed(error, lastValue)
