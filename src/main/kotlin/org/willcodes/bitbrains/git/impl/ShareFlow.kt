package org.willcodes.bitbrains.git.impl

import org.willcodes.bitbrains.core.account.OptionalScope
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.account.SshHost
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.NewRepository
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.Repository
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.git.GitIntegrationBundle
import java.io.IOException
import java.nio.file.Path
import java.util.Locale

/**
 * The local git work of sharing a project: one folder, which may not be a git repository yet. Every function blocks or
 * suspends off the UI thread. Nothing here ever force-pushes.
 */
internal interface ShareGit {
    /** The project folder being shared. */
    val folder: Path

    /**
     * The root of the repository sharing acts on, as [ShareRoots.accepted] chooses it; null when the folder has no
     * repository of its own. Every other command acts only on this root, or on the folder once [init] made it one.
     */
    suspend fun root(): Path?

    /** Makes the folder a git repository, as the IDE's own "create git repository" does. */
    suspend fun init(): GitStep

    /** The names of the repository's remotes. */
    suspend fun remoteNames(): Set<String>?

    /** The address the remote [name] fetches from, or null when there is no such remote or it cannot be read. */
    suspend fun remoteUrl(name: String): String?

    /** Adds the remote [name] pointing at [url]. */
    suspend fun addRemote(name: String, url: String): GitStep

    /** Points the existing remote [name] at [url]. */
    suspend fun setRemoteUrl(name: String, url: String): GitStep

    /** What is checked out. */
    suspend fun head(): GitHead

    /** Pushes [branch] to the branch of the same name on [remote] and makes it track that branch. Never forced. */
    suspend fun push(remote: String, branch: String): GitStep
}

/** What a repository has checked out. */
internal sealed interface GitHead {
    /** A branch with no commit yet, as in a new repository. */
    data object NoCommits : GitHead

    /** A commit rather than a branch: there is no branch to push. */
    data object Detached : GitHead

    /** The branch [name], with at least one commit. */
    data class OnBranch(val name: String) : GitHead
}

/**
 * The remote address one share added, kept from its first attempt to its retries; null until the remote was added. Only
 * a remote that still holds exactly this address is the share's own to change. [sshHost] is the ssh host the last
 * attempt used, when it is one the user named rather than the server's own. [branch] is the branch the share is for:
 * the one checked out at its first attempt, or the first one there was. No retry pushes another.
 */
internal class SharedRemote {
    @Volatile var url: String? = null

    @Volatile var sshHost: SshHost? = null

    @Volatile var branch: String? = null
}

/** What the user asked to share: a new repository [name] in [workspace], reached through the remote [remoteName]. */
internal data class ShareRequest(
    val account: AccountId,
    val workspace: String,
    val name: String,
    val isPrivate: Boolean = true,
    val description: String = "",
    val remoteName: String = DEFAULT_REMOTE,
    val protocol: CloneProtocol = CloneProtocol.HTTPS,
    /**
     * Set once the repository exists: the repository root sharing checked then, or null when the folder had none and
     * is to be made one. Adding the remote and pushing, retries too, act only on that same repository.
     */
    val root: Path? = null,
    /** The server of [account], where the repository is made. */
    val server: ServerAddress = ServerAddress.Cloud,
) {
    /** The repository the request creates, or null when the name gives no valid slug. */
    val repository: RepoRef? get() = ShareNames.slugOf(name)?.let { RepoRef.of(workspace, it) }

    companion object {
        const val DEFAULT_REMOTE: String = "origin"
    }
}

/** Why sharing stopped before anything was created on Bitbucket. */
internal enum class ShareProblem { INVALID_NAME, NAME_TAKEN, NO_PERMISSION, REMOTE_TAKEN, DETACHED_HEAD, INIT_FAILED, FAILED }

/** How the first part of sharing ended: the repository created on Bitbucket, or nothing created. */
internal sealed interface CreateOutcome {
    /** The repository exists on Bitbucket; nothing was done in the folder yet, whose repository root was [root]. */
    data class Created(val repository: Repository, val root: Path? = null) : CreateOutcome

    /** Sharing was cancelled before anything was sent to Bitbucket or done in the folder. */
    data object Cancelled : CreateOutcome

    /** Nothing was created on Bitbucket; [error] says why. */
    data class Refused(val problem: ShareProblem, val error: GitHostingError) : CreateOutcome
}

/** How sharing ended once the repository existed on Bitbucket. */
internal sealed interface ShareOutcome {
    val repository: Repository

    /** The remote was added and [branch] pushed to it, tracking it. */
    data class Pushed(override val repository: Repository, val remote: String, val branch: String) : ShareOutcome

    /** The remote was added; there was no commit to push yet. */
    data class NothingToPush(override val repository: Repository, val remote: String) : ShareOutcome

    /**
     * Private was asked for but Bitbucket made the repository public, or did not say whether it is: no remote was
     * added and nothing pushed.
     */
    data class NotPrivate(override val repository: Repository, val remote: String) : ShareOutcome

    /**
     * The server takes ssh only on [hosts], which the user has not named for the account: nothing was done in the
     * folder, no remote was added and nothing pushed.
     */
    data class SshHostNotAccepted(override val repository: Repository, val remote: String, val hosts: List<SshHost>) : ShareOutcome

    /** The remote was added; a commit rather than a branch is checked out, so nothing was pushed. */
    data class DetachedHead(override val repository: Repository, val remote: String) : ShareOutcome

    /** The folder could not be made a git repository; [output] is git's message (outside text). Nothing was added. */
    data class InitFailed(override val repository: Repository, val remote: String, val output: String) : ShareOutcome

    /** Sharing was cancelled once the repository was created: nothing was added or pushed. */
    data class CancelledAfterCreating(override val repository: Repository, val remote: String) : ShareOutcome

    /** The folder's repository is no longer the one sharing checked, at [root]: nothing was added or pushed. */
    data class RootChanged(override val repository: Repository, val remote: String, val root: String) : ShareOutcome

    /** The share is for [branch], which is no longer checked out: nothing was pushed. */
    data class BranchChanged(override val repository: Repository, val remote: String, val branch: String) : ShareOutcome

    /** A retried push found the remote gone or pointing at another address: nothing was pushed. */
    data class RemoteChanged(override val repository: Repository, val remote: String) : ShareOutcome

    /**
     * The account, on a server, is not listed any more: it was signed out, or its server is not supported now. Nothing
     * was done in the folder and nothing pushed.
     */
    data class AccountNotListed(override val repository: Repository, val remote: String) : ShareOutcome

    /**
     * The account's ssh hosts changed since the remote was added, so the repository is now reached at [url], and the
     * remote no longer holds the address sharing gave it: it was left alone and nothing was pushed.
     */
    data class SshHostChanged(override val repository: Repository, val remote: String, val url: String) : ShareOutcome

    /** The remote could not be added; [output] is git's message (outside text). Nothing was pushed. */
    data class RemoteFailed(override val repository: Repository, val remote: String, val output: String) : ShareOutcome

    /** The remote was added but the push failed or was cancelled; [output] is git's message (outside text). */
    data class PushFailed(override val repository: Repository, val remote: String, val branch: String, val output: String) : ShareOutcome
}

/** The text that says how sharing ended. */
internal object ShareReports {
    /**
     * What happened, the ssh host the remote is on when the user named it ([sshHost]), and the visibility Bitbucket
     * gave the repository when it differs from what was asked.
     */
    fun text(outcome: ShareOutcome, request: ShareRequest, sshHost: SshHost? = null): String {
        val name = outcome.repository.ref.fullName
        val main = when (outcome) {
            is ShareOutcome.Pushed -> GitIntegrationBundle.message("share.done.pushed", name, outcome.branch, outcome.remote)
            is ShareOutcome.NothingToPush -> GitIntegrationBundle.message("share.done.nothing", name, outcome.remote)
            is ShareOutcome.DetachedHead -> GitIntegrationBundle.message("share.done.detached", name, outcome.remote)
            is ShareOutcome.NotPrivate -> return if (!outcome.repository.visibilityKnown) GitIntegrationBundle.message("share.failed.visibility.unknown", name, outcome.remote)
            else GitIntegrationBundle.message(ShareOwners.key("share.failed.public", request.server), name, outcome.remote)
            is ShareOutcome.SshHostNotAccepted -> hostLines(outcome.hosts) + "\n" + GitIntegrationBundle.message("share.failed.ssh.host", name, outcome.remote)
            is ShareOutcome.AccountNotListed -> GitIntegrationBundle.message("share.failed.account", name, outcome.remote)
            is ShareOutcome.InitFailed -> GitIntegrationBundle.message("share.failed.init", name, GitOutputText.redact(outcome.output).trim())
            is ShareOutcome.CancelledAfterCreating -> GitIntegrationBundle.message("share.cancelled.created", name)
            is ShareOutcome.RootChanged -> GitIntegrationBundle.message("share.failed.root.changed", name, outcome.root, outcome.remote)
            is ShareOutcome.BranchChanged -> GitIntegrationBundle.message("share.failed.branch.changed", name, outcome.branch, outcome.remote)
            is ShareOutcome.RemoteChanged -> GitIntegrationBundle.message("share.failed.remote.changed", name, outcome.remote)
            is ShareOutcome.SshHostChanged -> GitIntegrationBundle.message("share.failed.ssh.host.changed", name, outcome.remote, outcome.url)
            is ShareOutcome.RemoteFailed -> GitIntegrationBundle.message("share.failed.remote", name, outcome.remote, GitOutputText.redact(outcome.output).trim())
            is ShareOutcome.PushFailed -> GitIntegrationBundle.message("share.failed.push", name, outcome.remote, outcome.branch, GitOutputText.redact(outcome.output).trim())
        }
        val credentials = GitIntegrationBundle.message(ShareOwners.key("share.https.credentials", request.server)).takeIf {
            request.protocol == CloneProtocol.HTTPS && (outcome is ShareOutcome.Pushed || outcome is ShareOutcome.NothingToPush || outcome is ShareOutcome.PushFailed)
        }
        val host = sshHost?.takeIf {
            outcome is ShareOutcome.Pushed || outcome is ShareOutcome.NothingToPush || outcome is ShareOutcome.DetachedHead || outcome is ShareOutcome.PushFailed
        }?.let { GitIntegrationBundle.message("ssh.host.in.use", it.text) }
        return listOfNotNull(main, host, ShareFlow.visibilityNote(request, outcome.repository), credentials).joinToString("\n")
    }

    /**
     * Every host whole and on lines of its own, first in the text: a notification shows only the start of it until it
     * is expanded. A blank line parts the hosts when one takes several lines, so none reads as a piece of another.
     */
    private fun hostLines(hosts: List<SshHost>): String =
        hosts.joinToString(if (hosts.any { it.lines.size > 1 }) "\n\n" else "\n") { it.lines.joinToString("\n") }
}

/** What the notice about a share offers to do next. */
internal object ShareOffers {
    /**
     * For each ssh host [outcome] is waiting for: to use it for the account of [request] from now on, through
     * [addSshHost], and go on sharing. Nothing is stored or run before the user takes the offer; [run] then runs the
     * step it is given. The button may shorten the host, which [ShareReports.text] names in full.
     */
    fun sshHosts(
        outcome: ShareOutcome,
        request: ShareRequest,
        addSshHost: suspend (AccountId, SshHost) -> Unit,
        run: (suspend (ShareFlow) -> ShareOutcome) -> Unit,
    ): List<GitNotifications.Offer> = (outcome as? ShareOutcome.SshHostNotAccepted)?.hosts.orEmpty().map { host ->
        GitNotifications.Offer(GitIntegrationBundle.message("ssh.host.use.and.push", host.shortText)) {
            run { flow ->
                addSshHost(request.account, host)
                flow.publish(outcome.repository, request)
            }
        }
    }
}

/** Texts of sharing that name what holds a repository: a workspace, or a project where that decides who sees it. */
internal object ShareOwners {
    /**
     * The bundle key of the text [key] for [server]: its own wording where a repository's project decides who sees it.
     */
    fun key(key: String, server: ServerAddress): String = if (ServerCapabilities.of(server).repositoryVisibility) key else "$key.project"
}

/** Which git repository sharing a project folder may act on. */
internal object ShareRoots {
    /**
     * The repository root for [folder]: the root the IDE maps for it ([mapped]), else [topLevel] when it is the folder
     * itself. A repository found only in a parent folder that the IDE does not map, such as one holding the home
     * folder's files, is never used: the folder then counts as having no repository, and sharing makes it one.
     */
    fun accepted(folder: Path, topLevel: Path?, mapped: Path?): Path? = mapped ?: topLevel?.takeIf { same(it, folder) }

    /** True when [root], a repository the IDE knows, is the [accepted] root: only then may sharing act through it. */
    fun isAcceptedRoot(root: Path, accepted: Path?): Boolean = accepted != null && same(root, accepted)

    /** True when [a] and [b] name the same folder. */
    fun same(a: Path, b: Path): Boolean = canonical(a) == canonical(b)

    private fun canonical(path: Path): Path = try {
        path.toRealPath()
    } catch (_: IOException) {
        path.toAbsolutePath().normalize()
    }
}

/** Repository names as Bitbucket turns them into slugs. */
internal object ShareNames {
    private val NOT_IN_SLUG = Regex("""[^a-z0-9._-]+""")

    /**
     * The slug Bitbucket gives a repository named [name]: lower case, every run of other characters turned into one
     * `-`, without leading or trailing `-`. Null when nothing valid is left.
     */
    fun slugOf(name: String): String? {
        val slug = name.trim().lowercase(Locale.ROOT).replace(NOT_IN_SLUG, "-").trim('-')
        return slug.takeIf { RepoRef.isValidSegment(it) }
    }

    /** A remote name git accepts and that names nothing else in the repository. */
    fun isValidRemoteName(name: String): Boolean = REMOTE_NAME.matches(name) && !name.endsWith(".lock") && ".." !in name

    private val REMOTE_NAME = Regex("""[A-Za-z0-9][A-Za-z0-9._-]{0,63}""")
}

/**
 * Shares a project on Bitbucket in two parts, run only once the user has confirmed: [create] makes the folder a git
 * repository when it is not one, checks that the remote name is free and creates the repository on Bitbucket;
 * [publish] then adds the remote and pushes the current branch to it, never forced. Nothing is pushed when creating
 * fails, and nothing is created on Bitbucket when the local checks fail. [sshHosts] gives the ssh hosts the user named
 * for an account, or null when that account is not listed, asked for each time an address is needed; [shared] is the same for every attempt of one share.
 */
internal class ShareFlow(
    private val service: RepositoryService,
    private val git: ShareGit,
    private val sshHosts: (AccountId) -> List<SshHost>? = { emptyList() },
    private val shared: SharedRemote = SharedRemote(),
    private val urlOf: ((RepoRef, CloneProtocol) -> String)? = null,
) {
    /** Creates the repository; see [CreateOutcome]. */
    suspend fun create(request: ShareRequest, cancelled: () -> Boolean = { false }): CreateOutcome {
        val ref = request.repository ?: return refused(ShareProblem.INVALID_NAME, GitIntegrationBundle.message("share.problem.name.invalid"))
        if (!ShareNames.isValidRemoteName(request.remoteName)) {
            return refused(ShareProblem.REMOTE_TAKEN, GitIntegrationBundle.message("share.problem.remote.invalid", request.remoteName))
        }
        // Read-only checks of the folder's own repository; a folder without one is made one only in [publish].
        val root = git.root()
        if (root != null) {
            if (git.head() == GitHead.Detached) return refused(ShareProblem.DETACHED_HEAD, GitIntegrationBundle.message("share.problem.detached"))
            val remotes = git.remoteNames() ?: return refused(ShareProblem.FAILED, GitIntegrationBundle.message("share.problem.remotes.unreadable"))
            if (request.remoteName in remotes) {
                return refused(ShareProblem.REMOTE_TAKEN, GitIntegrationBundle.message("share.problem.remote.taken", request.remoteName))
            }
        }
        if (cancelled()) return CreateOutcome.Cancelled
        val created = service.createRepository(
            request.account,
            NewRepository(ref.workspace, ref.slug, isPrivate = request.isPrivate, name = request.name.trim(), description = request.description.trim()),
        )
        return when (created) {
            is BitbucketResult.Success -> CreateOutcome.Created(created.value, root)
            is BitbucketResult.Failure -> refusalOf(created.error, ref, request.server)
        }
    }

    /**
     * Makes the folder a git repository when it is not one yet, adds the remote for [created] and pushes the current
     * branch; see [ShareOutcome]. Safe to run again after a failure: what is already done is not done twice, and only
     * the branch of the first attempt is pushed.
     */
    suspend fun publish(created: Repository, request: ShareRequest): ShareOutcome {
        val remote = request.remoteName
        if (request.isPrivate && !created.isPrivate) return ShareOutcome.NotPrivate(created, remote)
        val current = git.root()
        val expected = request.root
        val sameRepository = when {
            current == null -> expected == null
            // Made a repository by an earlier attempt of this same share.
            expected == null -> ShareRoots.same(current, git.folder)
            else -> ShareRoots.same(current, expected)
        }
        if (!sameRepository) return ShareOutcome.RootChanged(created, remote, (expected ?: git.folder).toString())
        // Before anything can fail, so a retry never pushes a branch checked out in the meantime.
        if (current != null && shared.branch == null) shared.branch = (git.head() as? GitHead.OnBranch)?.name
        val address = addressOf(created, request) ?: return ShareOutcome.AccountNotListed(created, remote)
        val url = address.url ?: return ShareOutcome.SshHostNotAccepted(created, remote, address.offered)
        shared.sshHost = address.named
        if (current == null) {
            when (val step = git.init()) {
                GitStep.Done -> Unit
                is GitStep.Failed -> return ShareOutcome.InitFailed(created, remote, step.output)
                GitStep.Reported -> return ShareOutcome.InitFailed(created, remote, "")
            }
        }
        val remotes = git.remoteNames() ?: return ShareOutcome.RemoteFailed(created, remote, GitIntegrationBundle.message("share.problem.remotes.unreadable"))
        if (remote in remotes) {
            // Left by an earlier attempt, or someone else's: only the new repository's own address may be pushed to.
            notPointingAt(url, created, remote) { ShareOutcome.RemoteFailed(created, remote, GitIntegrationBundle.message("share.problem.remote.taken", remote)) }
                ?.let { return it }
        } else {
            when (val added = git.addRemote(remote, url)) {
                GitStep.Done -> shared.url = url
                is GitStep.Failed -> return ShareOutcome.RemoteFailed(created, remote, added.output)
                GitStep.Reported -> return ShareOutcome.RemoteFailed(created, remote, "")
            }
        }
        return push(created, request, shared.branch)
    }

    /** The address the remote gets; null for an account on a server while it is not listed. */
    private fun addressOf(created: Repository, request: ShareRequest): CloneAddress? {
        urlOf?.let { return CloneAddress(it(created.ref, request.protocol)) }
        val hosts = sshHosts(request.account)
        if (hosts == null && request.server is ServerAddress.DataCenter) return null
        return CloneUrls.addressOf(created, request.protocol, request.server, hosts.orEmpty())
    }

    /**
     * Pushes the current branch to the remote of [request] again, after a push that failed; see [ShareOutcome]. It
     * pushes only [expected], the branch this share is for, and refuses when another one is checked out now. It also refuses when the remote no longer points at [created], unless it still holds the address this share
     * added and only the account's ssh hosts changed: then it is pointed at the address they give now.
     */
    suspend fun pushBranch(created: Repository, request: ShareRequest, expected: String? = shared.branch): ShareOutcome {
        val address = addressOf(created, request) ?: return ShareOutcome.AccountNotListed(created, request.remoteName)
        val url = address.url ?: return ShareOutcome.SshHostNotAccepted(created, request.remoteName, address.offered)
        shared.sshHost = address.named
        notPointingAt(url, created, request.remoteName) { ShareOutcome.RemoteChanged(created, request.remoteName) }?.let { return it }
        return push(created, request, expected)
    }

    /**
     * Null when [remote] points at [url], or was made to because it held exactly the address this share added;
     * otherwise why nothing may be pushed: the ssh hosts changed meanwhile, or [other].
     */
    private suspend fun notPointingAt(url: String, created: Repository, remote: String, other: () -> ShareOutcome): ShareOutcome? {
        val current = git.remoteUrl(remote)
        val added = shared.url
        return when {
            current == url -> null
            added == null || added == url -> other()
            current != added -> ShareOutcome.SshHostChanged(created, remote, url)
            else -> when (val changed = git.setRemoteUrl(remote, url)) {
                GitStep.Done -> null.also { shared.url = url }
                is GitStep.Failed -> ShareOutcome.RemoteFailed(created, remote, changed.output)
                GitStep.Reported -> ShareOutcome.RemoteFailed(created, remote, "")
            }
        }
    }

    private suspend fun push(created: Repository, request: ShareRequest, expected: String?): ShareOutcome {
        val remote = request.remoteName
        val branch = when (val head = git.head()) {
            GitHead.NoCommits -> return ShareOutcome.NothingToPush(created, remote)
            GitHead.Detached -> return if (expected != null) ShareOutcome.BranchChanged(created, remote, expected) else ShareOutcome.DetachedHead(created, remote)
            is GitHead.OnBranch -> head.name
        }
        if (expected != null && branch != expected) return ShareOutcome.BranchChanged(created, remote, expected)
        shared.branch = branch
        return when (val pushed = git.push(remote, branch)) {
            GitStep.Done -> ShareOutcome.Pushed(created, remote, branch)
            is GitStep.Failed -> ShareOutcome.PushFailed(created, remote, branch, pushed.output)
            GitStep.Reported -> ShareOutcome.PushFailed(created, remote, branch, "")
        }
    }

    private fun refusalOf(error: BitbucketError, ref: RepoRef, server: ServerAddress): CreateOutcome.Refused = when {
        isNameTaken(error) -> refused(ShareProblem.NAME_TAKEN, GitIntegrationBundle.message(ShareOwners.key("share.problem.name.taken", server), ref.fullName))
        // Only a refusal that names scopes is about the token; any other one is about what the account may do.
        error is BitbucketError.Forbidden && ServerCapabilities.of(server).tokenScopes && error.requiredScopes.isNotEmpty() ->
            refused(ShareProblem.NO_PERMISSION, missingScopes(error.requiredScopes), ErrorText.details(error))
        error is BitbucketError.Forbidden || error is BitbucketError.NotFound ->
            refused(ShareProblem.NO_PERMISSION, GitIntegrationBundle.message(ShareOwners.key("share.problem.no.permission", server), ref.workspace), ErrorText.details(error))
        else -> refused(ShareProblem.FAILED, ErrorText.message(error), ErrorText.details(error))
    }

    /** Says that the token lacks [scopes], as Bitbucket names them. */
    private fun missingScopes(scopes: List<String>): String =
        if (scopes == listOf(OptionalScope.SHARE_PROJECT.scope)) OptionalScope.SHARE_PROJECT.unavailableMessage()
        else GitIntegrationBundle.message("share.problem.token.scopes", scopes.size, scopes.joinToString(", ") { plainText(it) })

    private fun refused(problem: ShareProblem, message: String, details: String = "") = CreateOutcome.Refused(problem, GitHostingError(message, details))

    companion object {
        /** A line naming the visibility Bitbucket gave [created] when it is not what [request] asked for; else null. */
        fun visibilityNote(request: ShareRequest, created: Repository): String? = when {
            request.isPrivate == created.isPrivate -> null
            created.isPrivate -> GitIntegrationBundle.message("share.visibility.private")
            else -> GitIntegrationBundle.message("share.visibility.public")
        }

        /** True when Bitbucket refused a new repository because its workspace already has one of that slug. */
        fun isNameTaken(error: BitbucketError): Boolean = when (error) {
            is BitbucketError.Conflict -> true
            is BitbucketError.Rejected -> (error.fieldErrors.values + listOfNotNull(error.serverMessage)).any { it.contains("already exists", ignoreCase = true) }
            else -> false
        }
    }
}
