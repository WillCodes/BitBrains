package org.willcodes.bitbrains.core.api.dc.impl

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import org.willcodes.bitbrains.core.account.DataCenterRemoteUrls
import org.willcodes.bitbrains.core.account.OfferedSshUrls
import org.willcodes.bitbrains.core.account.hasScheme
import org.willcodes.bitbrains.core.api.impl.BitbucketJson
import org.willcodes.bitbrains.core.api.impl.UnreadableResponse
import org.willcodes.bitbrains.core.model.ActivityEvent
import org.willcodes.bitbrains.core.model.Branch
import org.willcodes.bitbrains.core.model.BranchRef
import org.willcodes.bitbrains.core.model.BuildState
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.CommentResolution
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.CommitAuthor
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.FileChangeStatus
import org.willcodes.bitbrains.core.model.LineRange
import org.willcodes.bitbrains.core.model.MergeCheck
import org.willcodes.bitbrains.core.model.MergeCheckKind
import org.willcodes.bitbrains.core.model.MergeConflict
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.core.model.Participant
import org.willcodes.bitbrains.core.model.ParticipantRole
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PrTask
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.Repository
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.RichText
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.model.TaskState
import org.willcodes.bitbrains.core.model.UNEXPLAINED_REFUSAL_CHECK
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.Workspace
import java.time.Instant

/**
 * Maps Bitbucket Data Center's JSON to the same `core.model` types the Cloud client produces, so the layers above
 * cannot tell the servers apart. Each function throws [UnreadableResponse], a serialization exception or
 * [IllegalArgumentException] when the data cannot form a valid model value.
 *
 * Users: [User.uuid] is the user's slug (the stable key the server's paths take), [User.accountId] the user name
 * and [User.nickname] the slug. Repositories: the workspace is the project key in lower case.
 *
 * Every user read is noted in [userNames] (slug to user name), because writes name users by user name.
 */
internal class DcMappers(private val host: ServerHost, private val userNames: RecentMap<String, String>? = null) {
    fun <T> decode(strategy: DeserializationStrategy<T>, element: JsonElement): T = BitbucketJson.json.decodeFromJsonElement(strategy, element)

    fun instant(millis: Long?): Instant? = millis?.takeIf { it > 0 }?.let(Instant::ofEpochMilli)

    fun hashOrNull(hash: String?): String? = hash?.lowercase()?.takeIf(CommitHashes::isValid)

    /** A user, or null when the server named none or gave neither a slug nor a name. */
    fun user(dto: DcUserDto?): User? {
        if (dto == null) return null
        val slug = (dto.slug ?: dto.name)?.takeIf { it.isNotBlank() } ?: return null
        if (!dto.name.isNullOrBlank()) userNames?.set(slug, dto.name)
        return User(
            uuid = slug,
            displayName = dto.displayName?.takeIf { it.isNotBlank() } ?: dto.name ?: slug,
            accountId = dto.name ?: slug,
            nickname = slug,
            avatarUrl = host.absolute(dto.avatarUrl),
        )
    }

    fun user(element: JsonElement): User = user(decode(DcUserDto.serializer(), element)) ?: throw UnreadableResponse("user without slug")

    /** A user that must be present; a placeholder keeps the item readable when the server omits it. */
    private fun requiredUser(dto: DcUserDto?): User = user(dto) ?: User(uuid = UNKNOWN_USER, displayName = dto?.displayName ?: "")

    /** A repository named by its project key and slug; null when either is missing or not a valid name. */
    fun repoRef(dto: DcRepositoryDto?): RepoRef? {
        val key = dto?.project?.key ?: return null
        val slug = dto.slug ?: return null
        return RepoRef.of(key, slug)
    }

    fun pullRequest(element: JsonElement, repo: RepoRef, known: PullRequest? = null): PullRequest =
        pullRequest(decode(DcPullRequestDto.serializer(), element), repo, known)

    /**
     * The pull request in [dto]. The answer to a write need not carry the comment and task counts; those it leaves out
     * are taken from [known], the pull request as read just before, because the write does not change them.
     */
    fun pullRequest(dto: DcPullRequestDto, repo: RepoRef, known: PullRequest? = null): PullRequest {
        if (dto.id <= 0) throw UnreadableResponse("pull request without id")
        val id = PrId(repo, dto.id)
        val sourceRepo = repoRef(dto.fromRef?.repository) ?: repo
        val created = instant(dto.createdDate) ?: instant(dto.updatedDate) ?: instant(dto.closedDate) ?: throw UnreadableResponse("pull request without a date")
        val reviewers = dto.reviewers.mapNotNull { participant(it, ParticipantRole.REVIEWER) }
        val others = dto.participants.mapNotNull { participant(it, ParticipantRole.PARTICIPANT) }
        val projectKey = dto.toRef?.repository?.project?.key ?: ServerHost.projectKey(repo.workspace)
        val counts = PullRequestCounts.of(dto.properties)
        return PullRequest(
            id = id,
            title = dto.title.orEmpty(),
            description = dto.description.orEmpty(),
            state = pullRequestState(dto.state),
            draft = dto.draft,
            author = requiredUser(dto.author?.user),
            source = branchRef(dto.fromRef, sourceRepo),
            destination = branchRef(dto.toRef, repo),
            reviewers = reviewers.map { it.user },
            participants = reviewers + others,
            commentCount = counts.comments ?: known?.commentCount ?: 0,
            taskCount = counts.openTasks ?: known?.taskCount ?: 0,
            closeSourceBranch = false,
            createdOn = created,
            updatedOn = instant(dto.updatedDate) ?: created,
            webUrl = ownPage(dto.links) ?: host.pullRequestPage(projectKey, repo.slug, dto.id),
            descriptionHtml = dto.descriptionAsHtml,
            mergeCommitHash = counts.mergeCommit?.let(::hashOrNull),
            revision = dto.version?.takeIf { it >= 0 },
        )
    }

    /** The first `self` link when it is a page on this server; links elsewhere are not trusted as the item's page. */
    private fun ownPage(links: DcLinksDto?): String? {
        val href = host.absolute(links?.self?.firstOrNull()?.href) ?: return null
        return href.takeIf { it.startsWith(host.server.baseUrl + "/") }
    }

    private fun branchRef(dto: DcRefDto?, repo: RepoRef): BranchRef {
        if (dto == null) throw UnreadableResponse("pull request side without branch")
        val branch = (dto?.displayId ?: dto?.id?.removePrefix("refs/heads/"))?.takeIf { it.isNotBlank() } ?: throw UnreadableResponse("pull request side without branch")
        return BranchRef(repo, branch, hashOrNull(dto.latestCommit))
    }

    fun pullRequestState(text: String?): PullRequestState = when (text?.uppercase()) {
        "OPEN" -> PullRequestState.OPEN
        "MERGED" -> PullRequestState.MERGED
        "DECLINED" -> PullRequestState.DECLINED
        else -> throw UnreadableResponse("unknown pull request state")
    }

    fun participant(element: JsonElement): Participant =
        decode(DcParticipantDto.serializer(), element).let { dto ->
            participant(dto, if (dto.role.equals("REVIEWER", ignoreCase = true)) ParticipantRole.REVIEWER else ParticipantRole.PARTICIPANT)
        } ?: throw UnreadableResponse("participant without user")

    fun participant(dto: DcParticipantDto, role: ParticipantRole): Participant? {
        val user = user(dto.user) ?: return null
        val verdict = when (dto.status?.uppercase()) {
            "APPROVED" -> ReviewVerdict.APPROVED
            "NEEDS_WORK" -> ReviewVerdict.CHANGES_REQUESTED
            "UNAPPROVED" -> ReviewVerdict.NONE
            else -> if (dto.approved) ReviewVerdict.APPROVED else ReviewVerdict.NONE
        }
        return Participant(user, role, verdict)
    }

    /**
     * One comment, with [inherited] as the position of a reply whose own answer carries none (replies sit where
     * their thread does). [outdated] is decided by the caller, which knows the pull request's current state; a comment
     * written on another diff than the pull request's own is always outdated.
     */
    fun comment(dto: DcCommentDto, pr: PrId, parentId: Long? = null, inherited: Position? = null, outdated: Boolean = false): Comment {
        if (dto.id <= 0) throw UnreadableResponse("comment without id")
        val position = dto.anchor?.let(::position) ?: inherited
        val anchor = position?.anchor
        return Comment(
            id = dto.id,
            pullRequest = pr,
            author = requiredUser(dto.author),
            content = RichText(dto.text.orEmpty(), dto.html),
            createdOn = instant(dto.createdDate) ?: instant(dto.updatedDate) ?: throw UnreadableResponse("comment has no date"),
            updatedOn = instant(dto.updatedDate),
            parentId = (dto.parent?.id ?: parentId)?.takeIf { it > 0 && it != dto.id },
            anchor = anchor,
            outdated = anchor != null && (outdated || !position.onPullRequestDiff),
            pending = dto.pending || dto.state.equals("PENDING", ignoreCase = true),
            resolution = resolution(dto),
            webUrl = null,
            sourceRevision = if (anchor != null) position.sourceRevision else null,
            destinationRevision = if (anchor != null) position.destinationRevision else null,
            filePath = if (anchor == null) position?.filePath else null,
            task = taskState(dto),
        )
    }

    /** Whether a comment is a task, and if so whether it is resolved; null for a plain comment. */
    fun taskState(dto: DcCommentDto): TaskState? = when {
        !dto.severity.equals("BLOCKER", ignoreCase = true) -> null
        dto.state.equals("RESOLVED", ignoreCase = true) -> TaskState.RESOLVED
        else -> TaskState.UNRESOLVED
    }

    /** The resolution of a thread marked resolved on its root comment. */
    private fun resolution(dto: DcCommentDto): CommentResolution? {
        if (!dto.threadResolved) return null
        val at = instant(dto.threadResolvedDate) ?: instant(dto.updatedDate) ?: instant(dto.createdDate) ?: return null
        return CommentResolution(user(dto.threadResolver), at)
    }

    /** A task as the task list shows it: the comment's own id, under its parent comment when it is a reply. */
    fun task(dto: DcCommentDto, pr: PrId, parentId: Long? = null): PrTask {
        if (dto.id <= 0) throw UnreadableResponse("task without id")
        val resolved = dto.state.equals("RESOLVED", ignoreCase = true)
        return PrTask(
            id = dto.id,
            pullRequest = pr,
            content = RichText(dto.text.orEmpty(), dto.html),
            state = if (resolved) TaskState.RESOLVED else TaskState.UNRESOLVED,
            creator = requiredUser(dto.author),
            createdOn = instant(dto.createdDate) ?: instant(dto.updatedDate) ?: throw UnreadableResponse("task has no date"),
            updatedOn = instant(dto.updatedDate),
            resolvedOn = if (resolved) instant(dto.resolvedDate) ?: instant(dto.updatedDate) else null,
            resolvedBy = if (resolved) user(dto.resolver) else null,
            commentId = (dto.parent?.id ?: parentId)?.takeIf { it > 0 && it != dto.id },
            pending = dto.pending || dto.state.equals("PENDING", ignoreCase = true),
        )
    }

    /**
     * Where a comment sits: on lines ([anchor]), on a whole file ([filePath]), with the commits it was written on.
     * [onPullRequestDiff] is false for a comment on the diff of a single commit or of a range of commits.
     */
    class Position(val anchor: CommentAnchor?, val filePath: String?, val sourceRevision: String?, val destinationRevision: String?, val onPullRequestDiff: Boolean = true)

    /**
     * Whether an anchor's line numbers belong to the pull request's whole diff. The server names that diff EFFECTIVE;
     * COMMIT and RANGE anchors count lines in the diff between their own two commits, so they must never be placed on
     * the whole diff. An anchor that names no kind is taken to be on the whole diff.
     */
    private fun isOnPullRequestDiff(diffType: String?): Boolean = diffType == null || diffType.equals("EFFECTIVE", ignoreCase = true)

    /**
     * Reads an anchor: `fileType` TO is the new side and FROM the old side (when absent, a REMOVED line is on the old
     * side and anything else on the new side); `line` is the last line and the multi-line marker or span gives the
     * first; the old side is named by its old path (`srcPath`) for a renamed file. An anchor with a path and no line is
     * on the whole file. `toHash` is the source commit and `fromHash` the destination side's.
     */
    fun position(dto: DcAnchorDto): Position? {
        val path = pathText(dto.path)?.takeIf(::isUsablePath) ?: return null
        val source = hashOrNull(dto.toHash)
        val destination = hashOrNull(dto.fromHash)
        val effective = isOnPullRequestDiff(dto.diffType)
        val line = dto.line ?: return Position(null, path, source, destination, effective)
        val side = when (dto.fileType?.uppercase()) {
            "FROM" -> DiffSide.OLD
            "TO" -> DiffSide.NEW
            else -> if (dto.lineType.equals("REMOVED", ignoreCase = true)) DiffSide.OLD else DiffSide.NEW
        }
        if (line < 1) return Position(null, path, source, destination, effective)
        val start = firstLine(dto, side, line)
        val sidePath = if (side == DiffSide.OLD) pathText(dto.srcPath)?.takeIf(::isUsablePath) ?: path else path
        return Position(CommentAnchor(sidePath, side, LineRange(start, line)), null, source, destination, effective)
    }

    private fun firstLine(dto: DcAnchorDto, side: DiffSide, end: Int): Int {
        val marker = dto.multilineMarker
        val markerFits = marker?.startLine != null && when (marker.startLineType?.uppercase()) {
            "REMOVED" -> side == DiffSide.OLD
            "ADDED" -> side == DiffSide.NEW
            else -> true
        }
        val span = dto.multilineSpan
        val spanStart = if (side == DiffSide.NEW) span?.dstSpanStart else span?.srcSpanStart
        val start = (if (markerFits) marker?.startLine else null) ?: spanStart ?: end
        return if (start in 1..end) start else end
    }

    private fun isUsablePath(path: String): Boolean = path.isNotBlank() && !path.startsWith("/") && '\n' !in path

    fun commit(element: JsonElement): Commit {
        val dto = decode(DcCommitDto.serializer(), element)
        val hash = hashOrNull(dto.id) ?: throw UnreadableResponse("commit without hash")
        return Commit(
            hash = hash,
            message = dto.message.orEmpty(),
            author = CommitAuthor(dto.author?.name.orEmpty()),
            date = instant(dto.authorTimestamp) ?: instant(dto.committerTimestamp) ?: throw UnreadableResponse("commit has no date"),
            parents = dto.parents.mapNotNull { hashOrNull(it.id) },
        )
    }

    /**
     * One changed file. The server reports no line counts, so they stay null. A copy is a new file; a move is a
     * rename from `srcPath`; an entry with a conflict is conflicted whatever its change.
     */
    fun changedFile(element: JsonElement): ChangedFile? {
        val dto = decode(DcChangeDto.serializer(), element)
        if (dto.nodeType != null && !dto.nodeType.equals("FILE", ignoreCase = true) && !dto.nodeType.equals("SUBMODULE", ignoreCase = true)) return null
        val path = pathText(dto.path) ?: throw UnreadableResponse("change without path")
        val source = pathText(dto.srcPath)
        val type = dto.type?.uppercase()
        val status = when {
            dto.conflict != null -> FileChangeStatus.CONFLICTED
            type == "ADD" || type == "COPY" -> FileChangeStatus.ADDED
            type == "DELETE" -> FileChangeStatus.REMOVED
            type == "MODIFY" -> FileChangeStatus.MODIFIED
            type == "MOVE" -> FileChangeStatus.RENAMED
            else -> FileChangeStatus.UNKNOWN
        }
        return when (type) {
            "ADD", "COPY" -> ChangedFile(status, null, path)
            "DELETE" -> ChangedFile(status, path, null)
            "MOVE" -> ChangedFile(status, source ?: path, path)
            else -> ChangedFile(status, source ?: path, path)
        }
    }

    /** The conflict of a changed file, or null when the file does not conflict. */
    fun conflict(element: JsonElement): MergeConflict? {
        val dto = decode(DcChangeDto.serializer(), element)
        val conflict = dto.conflict ?: return null
        val path = pathText(dto.path) ?: pathText(conflict.ourChange?.path) ?: pathText(conflict.theirChange?.path) ?: throw UnreadableResponse("conflict without path")
        val scenario = listOfNotNull(conflict.ourChange?.type, conflict.theirChange?.type).joinToString("/") { it.lowercase() }
        return MergeConflict(path, scenario)
    }

    /** A build status of [commit]; the server's CANCELLED is the model's STOPPED. Never from Pipelines. */
    fun buildStatus(element: JsonElement, commit: String): BuildStatus {
        val dto = decode(DcBuildStatusDto.serializer(), element)
        val key = dto.key?.takeIf { it.isNotBlank() } ?: throw UnreadableResponse("status without key")
        val state = when (dto.state?.uppercase()) {
            "SUCCESSFUL" -> BuildState.SUCCESSFUL
            "FAILED" -> BuildState.FAILED
            "INPROGRESS" -> BuildState.INPROGRESS
            "CANCELLED" -> BuildState.STOPPED
            else -> BuildState.UNKNOWN
        }
        return BuildStatus(
            key = key,
            state = state,
            commitHash = commit,
            name = dto.name,
            url = dto.url,
            description = dto.description,
            refName = dto.ref?.removePrefix("refs/heads/"),
            createdOn = instant(dto.createdDate),
            updatedOn = instant(dto.updatedDate),
        )
    }

    /**
     * The merge checks of a pull request: whether git can merge it, then one blocking check per veto, with the
     * server's own summary as the reason (vetoes arrive as text, not as typed checks). While the server does not know
     * whether git can merge it (outcome UNKNOWN), that check has not passed, but it is not a conflict and does not block.
     * A merge the server refuses with neither a conflict nor a veto gets a blocking check that says just that.
     */
    fun mergeChecks(element: JsonElement): List<MergeCheck> {
        val dto = decode(DcMergeabilityDto.serializer(), element)
        val clean = !dto.conflicted && !dto.outcome.equals("CONFLICTED", ignoreCase = true)
        val unknown = clean && dto.outcome.equals("UNKNOWN", ignoreCase = true)
        val git = if (unknown) {
            MergeCheck(MergeCheckKind.OTHER, UNKNOWN_MERGEABILITY_TYPE, passed = false, required = true, blocking = false, state = dto.outcome)
        } else MergeCheck(
            kind = MergeCheckKind.GIT_MERGEABILITY,
            apiType = MergeCheckKind.GIT_MERGEABILITY.apiType,
            passed = clean,
            required = true,
            blocking = !clean,
            state = dto.outcome,
            reason = if (clean) null else CONFLICTS,
        )
        val vetoes = dto.vetoes.map { veto ->
            MergeCheck(
                kind = MergeCheckKind.OTHER,
                apiType = VETO_TYPE,
                passed = false,
                required = true,
                blocking = true,
                state = veto.detailedMessage?.takeIf { it.isNotBlank() },
                reason = veto.summaryMessage?.takeIf { it.isNotBlank() } ?: veto.detailedMessage,
            )
        }
        val unexplained = dto.canMerge == false && clean && !unknown && vetoes.isEmpty()
        val refusal = MergeCheck(MergeCheckKind.OTHER, UNEXPLAINED_REFUSAL_CHECK, passed = false, required = true, blocking = true, state = dto.outcome)
        return listOf(git) + vetoes + listOfNotNull(refusal.takeIf { unexplained })
    }

    /** The strategies a repository's settings enable, and its default; null when the settings name none. */
    fun strategies(element: JsonElement): Pair<List<MergeStrategy>, MergeStrategy?>? {
        val config = decode(DcPullRequestSettingsDto.serializer(), element).mergeConfig ?: return null
        val enabled = config.strategies.filter { it.enabled }.mapNotNull { it.id?.let(MergeStrategy::fromServerId) }.distinct()
        val default = config.defaultStrategy?.id?.let(MergeStrategy::fromServerId)
        if (enabled.isEmpty() && default == null) return null
        return (if (default != null && default !in enabled) enabled + default else enabled) to default
    }

    /** The repository in [element]; [projectPublic] stands in for its project's visibility when [element] has none. */
    fun repository(element: JsonElement, mainBranch: String? = null, projectPublic: Boolean? = null): Repository {
        val dto = decode(DcRepositoryDto.serializer(), element)
        val ref = repoRef(dto) ?: throw UnreadableResponse("repository without project or slug")
        val key = dto.project?.key ?: ServerHost.projectKey(ref.workspace)
        // Either one being public opens the repository; only both being said not to be makes it private.
        val visible = listOf(dto.public, dto.project?.public ?: projectPublic)
        return Repository(
            ref = ref,
            name = dto.name ?: ref.slug,
            uuid = dto.id?.toString() ?: ref.fullName,
            isPrivate = visible.all { it == false },
            mainBranch = mainBranch,
            webUrl = ownPage(dto.links) ?: host.repositoryPage(key, ref.slug),
            cloneUrls = cloneUrls(dto.links, ref),
            otherSshUrls = otherSshUrls(dto.links, ref),
            visibilityKnown = true in visible || null !in visible,
        )
    }

    /**
     * The clone addresses among a repository's links, taken as a list of objects with an `href`. That form is not
     * documented, so this is the one place that reads it. git is sent to these addresses, with the user's credentials
     * and code, so only two kinds are kept: http(s) with exactly this server's scheme, host, port and context path, and
     * `ssh://` on this server's own host, on any port. Anything else, and any address that is not of [ref], is left
     * out here. Credentials in an http address are dropped.
     */
    private fun cloneUrls(links: DcLinksDto?, ref: RepoRef): List<String> =
        cloneLinks(links).mapNotNull { href ->
            val text = if (isHttp(href)) HTTP_USER.replaceFirst(href, "$1") else href
            text.takeIf { DataCenterRemoteUrls.parseRemote(it)?.repository == ref && isOnThisServer(it) }
        }.distinct()

    /**
     * The `ssh://` clone addresses of [ref] on hosts other than this server's. Kept apart from [cloneUrls], since only
     * the user can say that such a host belongs to the server.
     */
    private fun otherSshUrls(links: DcLinksDto?, ref: RepoRef): List<String> =
        cloneLinks(links).mapNotNull { OfferedSshUrls.normalised(it, ref) }
            .filter { DataCenterRemoteUrls.parseRemote(it)?.host != host.server.host }
            .distinct()

    private fun cloneLinks(links: DcLinksDto?): List<String> = (links?.clone as? JsonArray).orEmpty().mapNotNull { entry ->
        ((entry as? JsonObject)?.get("href") as? JsonPrimitive)?.contentOrNull?.trim()
    }

    private fun isHttp(address: String): Boolean = address.hasScheme("https") || address.hasScheme("http")

    private fun isOnThisServer(cloneUrl: String): Boolean = when {
        cloneUrl.hasScheme("ssh") ->
            !cloneUrl.substring("ssh://".length).startsWith("-") && DataCenterRemoteUrls.parseRemote(cloneUrl)?.host == host.server.host
        isHttp(cloneUrl) -> {
            // What is before `/scm/<project>/<repository>` must be the server's address itself.
            val beforeRepository = cloneUrl.trimEnd('/').substringBeforeLast('/').substringBeforeLast('/')
            beforeRepository.endsWith("/scm") && ServerAddress.dataCenter(beforeRepository.removeSuffix("/scm")) == host.server
        }
        else -> false
    }

    fun branch(element: JsonElement): Branch {
        val dto = decode(DcBranchDto.serializer(), element)
        val name = (dto.displayId ?: dto.id?.removePrefix("refs/heads/"))?.takeIf { it.isNotBlank() } ?: throw UnreadableResponse("branch without name")
        return Branch(name, hashOrNull(dto.latestCommit))
    }

    fun workspace(element: JsonElement): Workspace {
        val dto = decode(DcProjectDto.serializer(), element)
        val key = dto.key?.takeIf { RepoRef.isValidWorkspace(it.lowercase()) } ?: throw UnreadableResponse("project without key")
        return Workspace(slug = key.lowercase(), name = dto.name ?: key, uuid = dto.id?.toString() ?: key)
    }

    /**
     * The anchor of a comment activity's comment: the comment's own, else the entry's. The lines and commits are taken
     * as those the comment was written on; whether the server instead moves them along with later pushes is not
     * documented, and this is the one place to change if it does.
     */
    fun activityAnchor(dto: DcActivityDto): DcAnchorDto? = dto.comment?.anchor ?: dto.commentAnchor

    /**
     * One activity entry. Comment activities become [ActivityEvent.Commented] when a comment was added or replied to,
     * and are left out (null) for edits and deletions, which the comments themselves show. Opening, new commits,
     * updates, merging, declining and reopening become [ActivityEvent.Updated] with the state they leave the pull
     * request in; the server does not repeat the title or draft flag there, so those stay empty and unchanged.
     * Approval is [ActivityEvent.Approved], a "needs work" review [ActivityEvent.ChangesRequested]; anything else is
     * [ActivityEvent.Other] under the server's action name.
     */
    fun activity(dto: DcActivityDto, pr: PrId): ActivityEvent? {
        val date = instant(dto.createdDate) ?: throw UnreadableResponse("activity entry without a date")
        val action = dto.action?.uppercase() ?: throw UnreadableResponse("activity entry without an action")
        fun actor(): User = user(dto.user) ?: throw UnreadableResponse("activity entry without a user")
        fun updated(state: PullRequestState, source: String? = null, destination: String? = null) =
            ActivityEvent.Updated(date, actor(), state, title = "", draft = false, sourceCommit = source, destinationCommit = destination)
        return when (action) {
            "COMMENTED" -> {
                val comment = dto.comment ?: throw UnreadableResponse("comment activity without a comment")
                when (dto.commentAction?.uppercase()) {
                    null, "ADDED", "REPLIED" -> {
                        val position = activityAnchor(dto)?.let(::position)
                        ActivityEvent.Commented(date, comment(comment, pr, inherited = position))
                    }
                    else -> null
                }
            }
            "OPENED", "RESCOPED" -> updated(PullRequestState.OPEN, hashOrNull(dto.fromHash), hashOrNull(dto.toHash))
            "UPDATED" -> updated(PullRequestState.OPEN)
            "REOPENED" -> updated(PullRequestState.OPEN)
            "MERGED" -> updated(PullRequestState.MERGED)
            "DECLINED" -> updated(PullRequestState.DECLINED)
            "APPROVED" -> ActivityEvent.Approved(date, actor())
            "REVIEWED" -> ActivityEvent.ChangesRequested(date, actor())
            else -> ActivityEvent.Other(date, action)
        }
    }

    /**
     * The counts and merge commit the server puts in a pull request's free-form `properties`. Their names are not
     * documented, so they are read in this one place only; anything missing is null.
     */
    class PullRequestCounts(val comments: Int?, val openTasks: Int?, val mergeCommit: String?) {
        companion object {
            fun of(properties: JsonObject?): PullRequestCounts {
                fun count(name: String): Int? = (properties?.get(name) as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0)
                val merge = (properties?.get("mergeCommit") as? JsonObject)?.get("id") as? JsonPrimitive
                return PullRequestCounts(count("commentCount"), count("openTaskCount"), merge?.contentOrNull)
            }
        }
    }

    companion object {
        /** The uuid given to a user the server did not identify. */
        const val UNKNOWN_USER: String = "unknown-user"

        /** An http address up to its host when a user name, and maybe a password, comes before it. */
        private val HTTP_USER = Regex("""^(https?://)[^/@]*@""", RegexOption.IGNORE_CASE)

        /** The type of a merge check that is one of the server's merge vetoes. */
        const val VETO_TYPE: String = "merge_veto"

        /** The type of the check shown while the server does not know whether git can merge. */
        const val UNKNOWN_MERGEABILITY_TYPE: String = "git_mergeability_unknown"

        /** The reason of a failed git mergeability check. */
        const val CONFLICTS: String = "conflicts"
    }
}
