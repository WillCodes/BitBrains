package org.willcodes.bitbrains.git

import com.intellij.openapi.actionSystem.DataKey
import org.willcodes.bitbrains.core.model.ReviewKey

/** Ids of the actions the git component registers, so other views can show them without depending on this package. */
internal object GitActionIds {
    /** Checks out a pull request's source branch; needs [GitDataKeys.REVIEW_KEY] in the action's context. */
    const val CHECKOUT_BRANCH: String = "BitBrains.Git.CheckoutBranch"

    /** Opens a pull request's source branch in a new git worktree; needs [GitDataKeys.REVIEW_KEY]. */
    const val OPEN_IN_WORKTREE: String = "BitBrains.Git.OpenInWorktree"

    /**
     * Merges a pull request's target branch into its checked-out source branch. Uses [GitDataKeys.REVIEW_KEY] when
     * given, otherwise the pull request of the current branch.
     */
    const val UPDATE_FROM_TARGET: String = "BitBrains.Git.UpdateFromTarget"

    /** The branch popup's entries for the pull requests of the current branch. */
    const val CURRENT_BRANCH_PULL_REQUESTS: String = "BitBrains.Git.CurrentBranchPullRequests"

    /**
     * The "create pull request" action of the create view, looked up at run time: the push notification offers it
     * only while an action with this id is registered, and runs it only when its own update enables it.
     */
    const val CREATE_PULL_REQUEST: String = "BitBrains.Create.PullRequest"
}

/** Data the git actions read from their context. */
internal object GitDataKeys {
    /** The pull request (and the account it is seen through) an action applies to. */
    val REVIEW_KEY: DataKey<ReviewKey> = DataKey.create("BitBrains.ReviewKey")
}
