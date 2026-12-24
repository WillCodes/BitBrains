package org.willcodes.bitbrains.core.model

import java.time.Instant

/** A commit's author: the name from the commit, and the Bitbucket user when the email maps to one. */
internal data class CommitAuthor(val name: String, val user: User? = null)

/**
 * A commit of a pull request or a branch comparison. [hash] is the full 40-character hash; [parents] are in the
 * form Bitbucket gives them, so compare with [CommitHashes.sameCommit].
 */
internal data class Commit(
    val hash: String,
    val message: String,
    val author: CommitAuthor,
    val date: Instant,
    val parents: List<String> = emptyList(),
) {
    init {
        require(CommitHashes.isValid(hash)) { "Invalid commit hash" }
    }

    /** The first line of the message. */
    val summary: String get() = message.substringBefore('\n')
}

internal enum class FileChangeStatus { ADDED, REMOVED, MODIFIED, RENAMED, CONFLICTED, UNKNOWN }

/**
 * One file of a diffstat: how it changed, its old and new paths, and line counts. The counts are null when the
 * server does not report them (Bitbucket Data Center lists changed files without counts); nothing shows them then.
 */
internal data class ChangedFile(
    val status: FileChangeStatus,
    val oldPath: String?,
    val newPath: String?,
    val linesAdded: Int? = null,
    val linesRemoved: Int? = null,
) {
    init {
        require(oldPath != null || newPath != null) { "A changed file has at least one path" }
        require((linesAdded ?: 0) >= 0 && (linesRemoved ?: 0) >= 0) { "Line counts cannot be negative" }
    }

    /** The path to show: the new path, or the old one for a removed file. */
    val path: String get() = newPath ?: oldPath.orEmpty()

    /** True when [path] is this file's old or new path. */
    fun names(path: String?): Boolean = path != null && (path == newPath || path == oldPath)

    /**
     * True when [anchor]'s lines are lines of this file's change: a new-side anchor names the new path, an old-side
     * anchor the old path. An anchor that names only the other side's path is on the file, but not at a line of it.
     */
    fun holds(anchor: CommentAnchor): Boolean = anchor.path == (if (anchor.side == DiffSide.NEW) newPath else oldPath)
}

/** A file as it is at one commit, read up to a size limit. */
internal sealed interface FileContent {
    /** The file's text. */
    data class Text(val text: String) : FileContent

    /** The file holds binary data, so it is not shown as text. */
    data object Binary : FileContent

    /** The file is larger than [limitBytes], the most that is read. */
    data class TooLarge(val limitBytes: Int) : FileContent
}

/**
 * One entry of a pull request's activity, in time order. Bitbucket-pending comments never appear here.
 */
internal sealed interface ActivityEvent {
    val date: Instant

    data class Commented(override val date: Instant, val comment: Comment) : ActivityEvent

    /**
     * The pull request was opened or changed: new commits, title, description, state, reviewers or draft flag.
     * [sourceCommit] and [destinationCommit] are short hashes as Bitbucket reports them. [description] is the raw
     * description and [reviewers] the reviewers' uuids, as of this change; null when Bitbucket did not say.
     */
    data class Updated(
        override val date: Instant,
        val author: User,
        val state: PullRequestState,
        val title: String,
        val draft: Boolean,
        val sourceCommit: String? = null,
        val destinationCommit: String? = null,
        val description: String? = null,
        val reviewers: Set<String>? = null,
    ) : ActivityEvent

    data class Approved(override val date: Instant, val user: User) : ActivityEvent

    data class ChangesRequested(override val date: Instant, val user: User) : ActivityEvent

    /** An activity kind this plugin does not interpret; [kind] is Bitbucket's key for it. */
    data class Other(override val date: Instant, val kind: String) : ActivityEvent

    /** Not an entry: the pull request has more activity than was read, and what came before [date] is missing. */
    data class EarlierLeftOut(override val date: Instant) : ActivityEvent
}

/** A Bitbucket repository as listed for cloning or shown for a project. */
internal data class Repository(
    val ref: RepoRef,
    val name: String,
    val uuid: String,
    /** True only when the server says so: false for one anyone can see, and while [visibilityKnown] is false. */
    val isPrivate: Boolean,
    val mainBranch: String? = null,
    val webUrl: String? = null,
    /** Addresses the server itself gives for cloning, in its order and without credentials; empty when it gives none. */
    val cloneUrls: List<String> = emptyList(),
    /**
     * Addresses the server gives for cloning over ssh on hosts other than its own. Never handed to git unless the user
     * named the host for the account.
     */
    val otherSshUrls: List<String> = emptyList(),
    /** False when the server's answer did not say who can see the repository. */
    val visibilityKnown: Boolean = true,
)

/** A branch and its head commit ([commitHash] full or short as Bitbucket gives it; compare with [CommitHashes.sameCommit]). */
internal data class Branch(val name: String, val commitHash: String?) {
    init {
        require(name.isNotBlank()) { "Branch name is required" }
    }
}
