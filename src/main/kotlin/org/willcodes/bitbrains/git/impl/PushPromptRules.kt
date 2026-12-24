package org.willcodes.bitbrains.git.impl

import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.RepoRef

/** One successful branch push, as far as the prompt after a push needs to know it. */
internal data class PushedBranch(
    /** The Bitbucket repository the pushed remote points at, or null when it is not a Bitbucket remote. */
    val remoteRepository: RepoRef?,
    /** The repository the project works with, or null when it has none. */
    val projectRepository: RepoRef?,
    /** The branch's name on the remote. */
    val branch: String,
    /** The repository's main branch as the remote's `HEAD` names it, or null when unknown. */
    val mainBranch: String?,
    /** The pushed head commit, or null when it could not be read. */
    val head: String?,
)

/** Why no prompt is shown after a push. */
internal enum class PushSkip { TURNED_OFF, OTHER_REMOTE, MAIN_BRANCH, ALREADY_OFFERED, UNKNOWN_HEAD }

/** What the prompt after a push offers. */
internal sealed interface PushOffer {
    /** Opens the open pull request [pullRequest] of the pushed branch. */
    data class View(val pullRequest: PullRequest) : PushOffer

    /** Creates a pull request for [branch]. */
    data class Create(val repository: RepoRef, val branch: String) : PushOffer
}

/**
 * Decides whether a push is followed by a prompt. Remembers the branch heads it has let through, for the IDE session,
 * so the same head of the same branch is offered once.
 */
internal class PushPromptRules(private val remembered: Int = 200) {
    private val offered = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?): Boolean = size > remembered
    }

    /**
     * Null when [push] should be looked up and offered, else why not: the setting is off ([enabled] false), the
     * remote is not the project's Bitbucket repository, the branch is the main branch (when the remote does not name
     * one, `main` and `master` count as main), or this head was offered already. Letting a push through remembers it.
     */
    @Synchronized
    fun skip(push: PushedBranch, enabled: Boolean): PushSkip? {
        if (!enabled) return PushSkip.TURNED_OFF
        if (push.remoteRepository == null || push.remoteRepository != push.projectRepository) return PushSkip.OTHER_REMOTE
        if (isMainBranch(push.branch, push.mainBranch)) return PushSkip.MAIN_BRANCH
        val head = push.head ?: return PushSkip.UNKNOWN_HEAD
        val key = "${push.remoteRepository.fullName}\n${push.branch}\n$head"
        if (key in offered) return PushSkip.ALREADY_OFFERED
        offered[key] = Unit
        return null
    }

    /**
     * What to offer for [push] given the [open] pull requests from its branch: viewing the newest one when there is
     * one, otherwise creating one when [canCreate], otherwise nothing.
     */
    fun offer(push: PushedBranch, open: List<PullRequest>, canCreate: Boolean): PushOffer? {
        open.maxByOrNull { it.updatedOn }?.let { return PushOffer.View(it) }
        val repository = push.projectRepository ?: return null
        return if (canCreate) PushOffer.Create(repository, push.branch) else null
    }

    private fun isMainBranch(branch: String, mainBranch: String?): Boolean =
        if (mainBranch != null) branch == mainBranch else branch in DEFAULT_MAIN_BRANCHES

    private companion object {
        val DEFAULT_MAIN_BRANCHES = setOf("main", "master")
    }
}
