package org.willcodes.bitbrains.core.links

import com.intellij.openapi.components.service
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ServerAddress
import java.net.URLEncoder
import java.util.Locale

/**
 * Addresses of pages on an account's Bitbucket website, for the browser. They are built from ids and the account's
 * server alone, never from text in a response, so a link always leads to that server. The one place that writes them.
 *
 * On a Data Center server a project's key is written in upper case, a personal project's pages are under its owner's
 * user page, and the server's context path is kept. The forms of its pages are not documented.
 */
internal class WebLinks private constructor(private val server: ServerAddress) {
    /** The page of [pr]. */
    fun pullRequest(pr: PrId): String = when (server) {
        ServerAddress.Cloud -> "${repository(pr.repo)}/pull-requests/${pr.number}"
        is ServerAddress.DataCenter -> "${repository(pr.repo)}/pull-requests/${pr.number}/overview"
    }

    /** The comment [commentId] on [pr]'s page, which the page scrolls to. */
    fun comment(pr: PrId, commentId: Long): String = when (server) {
        ServerAddress.Cloud -> "${pullRequest(pr)}#comment-$commentId"
        is ServerAddress.DataCenter -> "${pullRequest(pr)}?commentId=$commentId"
    }

    /** The page listing the pull requests of [repo]. */
    fun pullRequests(repo: RepoRef): String = when (server) {
        ServerAddress.Cloud -> "${repository(repo)}/pull-requests/"
        is ServerAddress.DataCenter -> "${repository(repo)}/pull-requests"
    }

    private fun repository(repo: RepoRef): String = when (server) {
        ServerAddress.Cloud -> "$CLOUD_SITE/${repo.workspace}/${repo.slug}"
        is ServerAddress.DataCenter -> {
            val owner = if (repo.isPersonal) "users/${encode(repo.workspace.removePrefix("~"))}" else "projects/${encode(repo.workspace.uppercase(Locale.ROOT))}"
            "${server.baseUrl}/$owner/repos/${encode(repo.slug)}"
        }
    }

    companion object {
        private const val CLOUD_SITE = "https://bitbucket.org"

        /** The pages of [account]'s server; Bitbucket Cloud's when the account is not signed in any more. */
        fun of(account: AccountId): WebLinks = of(service<AccountRegistry>().find(account)?.server ?: ServerAddress.Cloud)

        /** The pages of [server]. */
        fun of(server: ServerAddress): WebLinks = WebLinks(server)

        private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20").replace("%7E", "~")
    }
}
