package org.willcodes.bitbrains.core.api.dc.impl

import org.willcodes.bitbrains.core.account.DataCenterSignIn
import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.api.UsersApi
import org.willcodes.bitbrains.core.model.AuthenticatedUser
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.Workspace
import org.willcodes.bitbrains.core.model.map

/**
 * The user endpoints of Bitbucket Data Center.
 *
 * The server has no "who am I" endpoint. The user a token belongs to is found from the user name the server puts in
 * the `X-AUSERNAME` header of an authenticated answer, or else from the user name the caller supplies (or the
 * signed-in account's stored user), and then read by that name. [signedIn] gives the signed-in account's user, when
 * there is one, so the verdict endpoints (which take the current user's slug in their path) need no lookup.
 */
internal class DcUsersApi(private val client: DcRestClient, private val signedIn: () -> User? = { null }) : UsersApi {
    private val host get() = client.host
    private val mappers = DcMappers(client.host, client.state.userNames)

    override suspend fun currentUser(options: ReadOptions, userName: String?): BitbucketResult<AuthenticatedUser> {
        when (val version = checkVersion()) {
            is BitbucketResult.Failure -> return version
            is BitbucketResult.Success -> Unit
        }
        val probe = when (val read = client.read(client.tokenCheckUrl(), DcRestClient.TOKEN_CHECK_TEMPLATE, ReadOptions.FRESH, identityRead = true)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        // The server's header first, then the name supplied, then the signed-in account's stored user.
        val name = userNameOf(probe.header(USER_NAME_HEADER)) ?: userNameOf(userName) ?: userNameOf(signedIn()?.uuid)
            ?: return BitbucketResult.failure(DataCenterSignIn.userNameNeeded())
        return userNamed(name).map { user ->
            client.state.userSlug = user.uuid
            AuthenticatedUser(user, grantedScopes = emptySet())
        }
    }

    private fun userNameOf(text: String?): String? = text?.trim()?.takeIf { it.isNotEmpty() && it.length <= 255 && it.none(Char::isISOControl) }

    /**
     * The user whose user name is [name]: found by the server's user search (which also matches display names and
     * e-mail addresses, so only an exact user name counts), or else read by [name] as a slug, which it usually is.
     */
    private suspend fun userNamed(name: String): BitbucketResult<User> {
        val search = client.readJson(host.api("users", query = listOf("filter" to name, "limit" to "25")), "GET /users?filter", ReadOptions.FRESH, identityRead = true) { element ->
            val values = (element as? kotlinx.serialization.json.JsonObject)?.get("values") as? kotlinx.serialization.json.JsonArray
            values.orEmpty().mapNotNull { entry ->
                val dto = mappers.decode(DcUserDto.serializer(), entry)
                if (dto.name.equals(name, ignoreCase = true) || dto.slug.equals(name, ignoreCase = true)) mappers.user(dto) else null
            }.firstOrNull()
        }
        when (search) {
            is BitbucketResult.Success -> search.value?.let { return BitbucketResult.success(it) }
            is BitbucketResult.Failure -> if (search.error is BitbucketError.Unauthorized) return search
        }
        return client.readJson(host.api("users", name), "GET /users/{slug}", ReadOptions.FRESH, identityRead = true) { mappers.user(it) }
    }

    /**
     * Reads the server's version (a read that needs no token, so none is sent) and refuses servers older than the
     * oldest version this client supports, with a message naming both versions.
     */
    suspend fun checkVersion(): BitbucketResult<String> {
        val read = client.read(host.api("application-properties"), "GET /application-properties", ReadOptions.FRESH, withToken = false)
        val reply = when (read) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val version = when (val decoded = client.decodeReply(reply) { mappers.decode(DcApplicationPropertiesDto.serializer(), it).version }) {
            is BitbucketResult.Success -> decoded.value?.trim()?.takeIf { it.isNotEmpty() } ?: return BitbucketResult.failure(BitbucketError.Unexpected(reply.status))
            is BitbucketResult.Failure -> return decoded
        }
        if (!DataCenterSignIn.isSupportedVersion(version)) return BitbucketResult.failure(DataCenterSignIn.tooOld(shownVersion(version)))
        return BitbucketResult.success(version)
    }

    /**
     * [version] as a message may show it: empty, which the message calls unknown, unless it is short and made only of
     * letters, digits, `.`, `_` and `-`. The text comes from a host not yet known to be a Bitbucket server.
     */
    private fun shownVersion(version: String): String = version.takeIf { PLAIN_VERSION.matches(it) }.orEmpty()

    /**
     * The current user's slug: the signed-in account's user, or the one found by [currentUser] earlier through this
     * client's account, or else looked up now from the server's `X-AUSERNAME` header.
     */
    suspend fun mySlug(): BitbucketResult<String> {
        signedIn()?.let { return BitbucketResult.success(it.uuid) }
        client.state.userSlug?.let { return BitbucketResult.success(it) }
        return currentUser(ReadOptions.FRESH).map { it.user.uuid }
    }

    /**
     * The user name of the user with [slug] ([User.uuid]), as writes and list filters name a user: the name read with
     * that user earlier, or the signed-in account's own. A slug equals the name for ordinary names, so it stands in for
     * a user never read; the two differ for names such as e-mail addresses.
     */
    fun userName(slug: String): String =
        client.state.userNames[slug] ?: signedIn()?.takeIf { it.uuid == slug }?.accountId ?: slug

    override suspend fun workspaces(page: PageRequest, options: ReadOptions): BitbucketResult<Page<Workspace>> =
        client.readPage(page, DcPageLimits.PROJECTS, "GET /projects", options, first = { length ->
            host.api("projects", query = listOf("limit" to length?.toString()))
        }) { mappers.workspace(it) }

    /**
     * The user's personal project, then every project the user can see. The server creates a personal project with its
     * first repository, so it is offered although it may not be listed. Which projects the user may create in is not
     * known here: the server refuses the creation where they may not.
     */
    override suspend fun repositoryOwners(page: PageRequest, options: ReadOptions): BitbucketResult<Page<Workspace>> {
        val listed = when (val read = workspaces(page, options)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val me = when (val slug = mySlug()) {
            is BitbucketResult.Success -> slug.value
            is BitbucketResult.Failure -> return slug
        }
        val personal = "~$me".lowercase()
        val others = listed.values.filter { it.slug != personal }
        if (page.cursor != null || !RepoRef.isValidWorkspace(personal)) return BitbucketResult.success(listed.copy(values = others))
        val own = listed.values.firstOrNull { it.slug == personal } ?: Workspace(personal, signedIn()?.displayName ?: personal, personal)
        return BitbucketResult.success(listed.copy(values = listOf(own) + others))
    }

    /** The server keeps no member list per project; every user it lists is offered, page by page. */
    override suspend fun workspaceMembers(workspace: String, page: PageRequest, options: ReadOptions): BitbucketResult<Page<User>> =
        client.readPage(page, DcPageLimits.USERS, "GET /users", options, first = { length ->
            host.api("users", query = listOf("limit" to length?.toString()))
        }) { mappers.user(it) }

    /**
     * Asks the server's own user search (user name, display name or e-mail address) for users who may read [repo],
     * and keeps those whose display name or nickname contains [query], as Cloud's search does.
     */
    override suspend fun searchUsers(repo: RepoRef, query: String, limit: Int, options: ReadOptions): BitbucketResult<List<User>> {
        val wanted = query.trim()
        val url = host.api("users", query = listOf("filter" to wanted.takeIf { it.isNotEmpty() }, "limit" to limit.coerceIn(1, DcPageLimits.USERS).toString()) + repositoryReaders(repo))
        return client.readPage(PageRequest(pageLength = limit.coerceIn(1, DcPageLimits.USERS)), DcPageLimits.USERS, "GET /users?filter&permission", options, first = { url }) {
            mappers.user(it)
        }.map { page -> page.values.filter { it.matches(wanted.lowercase()) }.distinctBy { it.uuid }.take(limit) }
    }

    private fun User.matches(wanted: String): Boolean =
        wanted.isEmpty() || displayName.lowercase().contains(wanted) || nickname?.lowercase()?.contains(wanted) == true ||
            accountId?.lowercase()?.contains(wanted) == true

    /**
     * The search parameters that keep users who may read [repo]. The server documents numbered permission filters
     * with the repository named in sub-parameters; this is the one place to change if it wants another form.
     */
    private fun repositoryReaders(repo: RepoRef): List<Pair<String, String?>> = listOf(
        "permission.1" to "REPO_READ",
        "permission.1.projectKey" to ServerHost.projectKey(repo.workspace),
        "permission.1.repositorySlug" to repo.slug,
    )

    private companion object {
        const val USER_NAME_HEADER = "X-AUSERNAME"
        val PLAIN_VERSION = Regex("[0-9A-Za-z._-]{1,32}")
    }
}
