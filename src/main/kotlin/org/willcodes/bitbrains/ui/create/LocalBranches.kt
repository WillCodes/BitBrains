package org.willcodes.bitbrains.ui.create

import kotlinx.coroutines.flow.Flow
import org.willcodes.bitbrains.core.model.Branch

/**
 * A branch as the create view offers it as a source.
 *
 * - [remoteName] is the branch's name on the Bitbucket remote: the branch it tracks there, otherwise its local name.
 * - [onRemote] is true when git knows the branch on the Bitbucket remote (a remote-tracking branch exists).
 * - [headHash] and [remoteHash] are the local and the remote-tracking heads, when known.
 * - [ahead] is true when the local head is a descendant of the remote-tracking head (it has commits to push and none
 *   to pull), false when it is behind or apart, null when not known.
 * - [isLocal] is false for a branch taken from Bitbucket that no local branch stands for; it has no local head.
 */
internal data class LocalBranch(
    val name: String,
    val remoteName: String = name,
    val onRemote: Boolean = false,
    val headHash: String? = null,
    val remoteHash: String? = null,
    val ahead: Boolean? = null,
    val isLocal: Boolean = true,
)

/**
 * The local branches of the git repository whose remote points at the Bitbucket repository, and the one checked out.
 * [remote] are the branches git knows on that remote since the last fetch, and [root] is the checkout's directory.
 */
internal data class LocalBranches(val current: String?, val branches: List<LocalBranch>, val remote: List<Branch> = emptyList(), val root: String? = null)

/** Reads the project's local branches and offers to push one. Implemented over git; replaced in tests. */
internal interface LocalBranchSource {
    /** The branches, read off the UI thread; null when no git repository of the project has the Bitbucket remote. */
    suspend fun read(): LocalBranches?

    /**
     * Emits when the branches of this repository may have changed (a commit, checkout, push or fetch), once for a
     * burst of changes; and once after collecting began, for what changed between an earlier [read] and then.
     */
    val changes: Flow<Unit>

    /**
     * Opens the IDE's push dialog for the repository of [branch], where the user sees and confirms what is pushed.
     * Nothing is pushed without that confirmation.
     */
    fun offerPush(branch: LocalBranch)
}
