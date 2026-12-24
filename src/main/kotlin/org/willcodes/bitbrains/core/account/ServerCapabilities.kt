package org.willcodes.bitbrains.core.account

import org.willcodes.bitbrains.core.model.ServerAddress

/**
 * What an account's server offers where the views cannot tell from the data alone. Views read these switches
 * (through [BitbucketAccount.capabilities]) and never ask which product the server is.
 *
 * - [tasksAreComments]: a task is a comment with a flag. Turning a comment into a task changes the flag, a reply
 *   can be a task, and there is no separate task attached to a comment.
 * - [threadResolve]: plain comment threads can be resolved and reopened.
 * - [deletedCommentsStay]: a deleted comment stays in its thread as an empty placeholder, and a comment with
 *   replies can be deleted.
 * - [closeSourceBranchOnCreate]: a new pull request can ask for its source branch to be closed when it is merged.
 * - [reopenDeclined]: a declined pull request can be reopened.
 * - [pipelines]: build steps and their logs can be read.
 * - [tokenScopes]: the server reports a token's scopes, so signing in can check them.
 * - [buildStatuses]: builds are shown with a pull request. Where they are not, views leave them out altogether.
 * - [repositoryVisibility]: a new repository can be asked to be private or public and be given a description. Where
 *   it cannot, its project decides who sees it.
 * - [defaultReviewersByBranch]: which reviewers a new pull request starts with depends on its two branches.
 * - [searchesUsers]: people are found by asking the server for a name, as it may have too many to read them all;
 *   otherwise the members of the workspace are read once and looked through.
 * - [knownMergeMessage]: how the server words a merge's commit message is known, so it can be shown before the merge.
 * - [ownMergeRules]: the plugin's own rules (nobody requests changes, a pull request with reviewers has an approval)
 *   keep the merge button off. Where not, they only warn, and the server's own checks alone decide.
 * - [mentionsByUserName]: a comment's text mentions a person by user name; otherwise by account id.
 */
internal data class ServerCapabilities(
    val tasksAreComments: Boolean,
    val threadResolve: Boolean,
    val deletedCommentsStay: Boolean,
    val closeSourceBranchOnCreate: Boolean,
    val reopenDeclined: Boolean,
    val pipelines: Boolean,
    val tokenScopes: Boolean,
    val buildStatuses: Boolean = true,
    val repositoryVisibility: Boolean = true,
    val defaultReviewersByBranch: Boolean = false,
    val mentionsByUserName: Boolean = false,
    val searchesUsers: Boolean = false,
    val knownMergeMessage: Boolean = true,
    val ownMergeRules: Boolean = false,
) {
    companion object {
        /** Bitbucket Cloud, as the plugin has always treated it. */
        val CLOUD: ServerCapabilities = ServerCapabilities(
            tasksAreComments = false,
            threadResolve = true,
            deletedCommentsStay = true,
            closeSourceBranchOnCreate = true,
            reopenDeclined = false,
            pipelines = false,
            tokenScopes = true,
        )

        /**
         * A Bitbucket Data Center server. Resolving plain comment threads stays off: only tasks are resolved there
         * with certainty.
         */
        val DATA_CENTER: ServerCapabilities = ServerCapabilities(
            tasksAreComments = true,
            threadResolve = false,
            deletedCommentsStay = false,
            closeSourceBranchOnCreate = false,
            reopenDeclined = true,
            pipelines = false,
            tokenScopes = false,
            buildStatuses = false,
            repositoryVisibility = false,
            defaultReviewersByBranch = true,
            mentionsByUserName = true,
            searchesUsers = true,
            knownMergeMessage = false,
            ownMergeRules = true,
        )

        /** The switches of [server]. */
        fun of(server: ServerAddress): ServerCapabilities = when (server) {
            ServerAddress.Cloud -> CLOUD
            is ServerAddress.DataCenter -> DATA_CENTER
        }
    }
}
