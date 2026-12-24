package org.willcodes.bitbrains.core.model

/**
 * [failure] as the log may keep it: its kind and where it was thrown, without its message or its causes, which can quote
 * outside text (a comment, a title, an answer of the server).
 */
internal class LoggedFailure(failure: Throwable) : RuntimeException(failure.javaClass.name + ", message left out") {
    init {
        stackTrace = failure.stackTrace
    }

    // The trace is the failure's own.
    override fun fillInStackTrace(): Throwable = this
}
