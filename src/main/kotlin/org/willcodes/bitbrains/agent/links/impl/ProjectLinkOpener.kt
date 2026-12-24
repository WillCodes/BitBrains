package org.willcodes.bitbrains.agent.links.impl

import com.intellij.ide.BrowserUtil
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.agent.links.AgentLinksBundle
import org.willcodes.bitbrains.agent.links.LinkOpener
import com.intellij.openapi.wm.IdeFocusManager
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.account.RepositoryState
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.NavigationOutcome
import org.willcodes.bitbrains.core.links.ReviewNavigator
import org.willcodes.bitbrains.core.links.WebLinks
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ServerAddress

/** Id of the notification group that tells when no open project can follow a link. */
internal const val LINK_REQUESTS_NOTIFICATION_GROUP: String = "BitBrains Link Requests"

/**
 * An open project as a link sees it: how its repository is resolved, the [server] that repository is on, whether the
 * account it reads through must sign in again ([needsSignIn]), whether its window is the focused one ([focused]), and
 * its navigator.
 */
internal class LinkCandidate(
    val repository: RepositoryState,
    val needsSignIn: Boolean = false,
    val focused: Boolean = false,
    val server: ServerAddress = ServerAddress.Cloud,
    val navigate: suspend (BitBrainsLink) -> NavigationOutcome,
)

/**
 * Picks the project that follows a link: projects that show the link's repository first (those whose account can read,
 * then those whose account must sign in again, then those with no account), then projects whose repository is not
 * known yet. Among equals, the focused window's project comes first. Projects that show another repository, or the
 * same name on another server, or have no Bitbucket remote, are not asked.
 */
internal object LinkDispatch {
    /** The candidates worth asking for [repository] on [server], in the order they are asked. */
    fun ordered(candidates: List<LinkCandidate>, repository: RepoRef, server: ServerAddress = ServerAddress.Cloud): List<LinkCandidate> =
        candidates.mapNotNull { candidate -> rank(candidate, repository, server)?.let { it to candidate } }
            .sortedWith(compareBy({ it.first }, { !it.second.focused }))
            .map { it.second }

    /**
     * Asks the candidates in turn until one follows [link]; returns its outcome, or null when no project shows the
     * link's repository.
     */
    suspend fun dispatch(link: BitBrainsLink, candidates: List<LinkCandidate>, server: ServerAddress = ServerAddress.Cloud): NavigationOutcome? {
        for (candidate in ordered(candidates, link.pr.repo, server)) {
            val outcome = candidate.navigate(link)
            if (outcome != NavigationOutcome.NOT_THIS_PROJECT) return outcome
        }
        return null
    }

    private fun rank(candidate: LinkCandidate, repository: RepoRef, server: ServerAddress): Int? = when (val state = candidate.repository) {
        is RepositoryState.Resolved -> (if (candidate.needsSignIn) 1 else 0).takeIf { state.target.repository == repository && candidate.server == server }
        // A remote is known to be a Data Center server's only through an account of that server, so these are Cloud's.
        is RepositoryState.NoUsableAccount -> 2.takeIf { server == ServerAddress.Cloud && state.candidates.any { it.repository == repository } }
        RepositoryState.Unknown -> 3
        RepositoryState.NoBitbucketRemote -> null
    }
}

/**
 * The [LinkOpener], for links from outside the IDE, which any web page can send: at most one link waits (the newest;
 * older waiting ones are dropped), at most one is followed per [spacing] whatever it names, and a newer link stops the
 * lookup of the one being followed. The same link asked for again within [spacing] of when it was followed (a double
 * click, a prefetch) is followed once. Links are followed in [scope] among the open projects ([projects], given the
 * link's server); when no project shows the repository, [noProject] tells the user. Whether a link was followed or
 * dropped, its sender learns nothing.
 */
internal class ProjectLinkOpener(
    private val scope: CoroutineScope,
    private val projects: (ServerAddress) -> List<LinkCandidate>,
    private val noProject: (PrId, ServerAddress) -> Unit,
    private val spacing: Duration,
) : LinkOpener {
    constructor(scope: CoroutineScope) : this(scope, ::openProjects, ::notifyNoProject, SPACING)

    private data class Asked(val link: BitBrainsLink, val server: ServerAddress)

    private val incoming = Channel<Asked>(Channel.CONFLATED)
    private val following = AtomicBoolean()

    override fun open(link: BitBrainsLink, server: ServerAddress) {
        if (following.compareAndSet(false, true)) {
            scope.launch {
                try {
                    followIncoming()
                } finally {
                    // Should the loop ever end, the next link starts it again.
                    following.set(false)
                }
            }
        }
        incoming.trySend(Asked(link, server))
    }

    private suspend fun followIncoming() = coroutineScope {
        var current: Job? = null
        var last: Pair<Asked, TimeSource.Monotonic.ValueTimeMark>? = null
        for (received in incoming) {
            val previous = last
            if (previous != null && previous.first == received && previous.second.elapsedNow() < spacing) continue
            current?.cancel()
            previous?.let { (_, at) -> (spacing - at.elapsedNow()).takeIf { it.isPositive() }?.let { delay(it) } }
            val next = incoming.tryReceive().getOrNull() ?: received
            last = next to TimeSource.Monotonic.markNow()
            current = launch { followSafely(next) }
        }
    }

    /** Follows [asked]; a failure ends this link only, so the next one is still followed. */
    private suspend fun followSafely(asked: Asked) {
        try {
            if (LinkDispatch.dispatch(asked.link, projects(asked.server), asked.server) == null) noProject(asked.link.pr, asked.server)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Neither the link nor the failure's message is logged: either may hold text from outside the IDE.
            LOG.warn("Following a link failed: ${e.javaClass.name}")
        }
    }

    companion object {
        private val LOG = logger<ProjectLinkOpener>()

        /** The shortest time between two links followed from outside the IDE. */
        private val SPACING: Duration = 2.seconds

        private fun openProjects(server: ServerAddress): List<LinkCandidate> =
            IdeFocusManager.getGlobalInstance().lastFocusedFrame?.project.let { focused ->
                ProjectManager.getInstance().openProjects.filter { !it.isDefault && !it.isDisposed }.map { candidateOf(it, focused, server) }
            }

        private fun candidateOf(project: Project, focused: Project?, server: ServerAddress): LinkCandidate {
            val state = project.service<RepositoryResolver>().state.value
            val account = (state as? RepositoryState.Resolved)?.target?.account?.let { service<AccountRegistry>().find(it) }
            return LinkCandidate(
                state,
                needsSignIn = account?.status == AccountStatus.NEEDS_SIGN_IN,
                focused = project == focused,
                server = account?.server ?: ServerAddress.Cloud,
            ) { link ->
                if (project.isDisposed) NavigationOutcome.NOT_THIS_PROJECT else project.service<ReviewNavigator>().navigate(link, server)
            }
        }

        /** The text telling that no open project shows [repository]. Plain text. */
        @Nls
        fun noProjectText(repository: RepoRef): String = AgentLinksBundle.message("no.project", repository.fullName)

        /** The text telling that no account has been added for [server], which a link names. Plain text. */
        @Nls
        fun noAccountText(server: ServerAddress.DataCenter): String = AgentLinksBundle.message("no.account", server.baseUrl)

        /**
         * Tells once that the link to [pr] opened nothing. A server no account was added for is only named, never
         * offered to be opened: any web page can send a link that names it.
         */
        private fun notifyNoProject(pr: PrId, server: ServerAddress) {
            val unknown = (server as? ServerAddress.DataCenter)?.takeIf { service<AccountRegistry>().accounts.value.none { account -> account.server == it } }
            val notification = NotificationGroupManager.getInstance().getNotificationGroup(LINK_REQUESTS_NOTIFICATION_GROUP)
                .createNotification(unknown?.let(::noAccountText) ?: noProjectText(pr.repo), NotificationType.INFORMATION)
            if (unknown != null) return notification.notify(null)
            notification.addAction(
                NotificationAction.createSimpleExpiring(AgentLinksBundle.message("no.project.open.on.bitbucket")) {
                    BrowserUtil.browse(WebLinks.of(server).pullRequest(pr))
                },
            )
            notification.notify(null)
        }
    }
}
