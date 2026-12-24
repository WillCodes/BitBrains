package org.willcodes.bitbrains.core.drafts.impl

import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceOrNull
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.drafts.DraftStore
import java.time.Instant

/** What publishing and re-mapping need from the rest of the plugin; every function looks the service up when called. */
internal interface DraftsEnvironment {
    /** The draft store, or null when the plugin's own store is not installed. */
    fun store(): DraftStoreInternal?

    fun sessions(): PullRequestSessions

    /** Where publishing and re-mapping run; never the UI thread. */
    val workDispatcher: CoroutineDispatcher

    /** The current time, for publish records. */
    fun now(): Instant = Instant.now()

    /** Waits [duration], for work that is done again later. */
    suspend fun sleep(duration: kotlin.time.Duration) = delay(duration)
}

/** The environment of a project in the running IDE. */
internal class PlatformDraftsEnvironment(private val project: Project) : DraftsEnvironment {
    /**
     * The plugin's own draft store. A store that is not (a stand-in registered in its place) keeps no publishing
     * records: drafts are then neither settled nor re-mapped, and this says so by giving none.
     */
    override fun store(): DraftStoreInternal? = when (val store = serviceOrNull<DraftStore>()) {
        is DraftStoreInternal -> store
        null -> null
        else -> {
            DRAFTS_LOG.warn("The draft store is not this plugin's own (${store.javaClass.name}): drafts are not brought up to date")
            null
        }
    }

    override fun sessions(): PullRequestSessions = project.service()

    override val workDispatcher: CoroutineDispatcher get() = Dispatchers.Default
}
