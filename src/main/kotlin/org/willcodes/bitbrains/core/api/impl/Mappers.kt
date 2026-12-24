package org.willcodes.bitbrains.core.api.impl

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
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
import org.willcodes.bitbrains.core.model.FileChangeStatus
import org.willcodes.bitbrains.core.model.InlinePosition
import org.willcodes.bitbrains.core.model.MergeCheck
import org.willcodes.bitbrains.core.model.MergeCheckKind
import org.willcodes.bitbrains.core.model.MergeCheckStatus
import org.willcodes.bitbrains.core.model.MergeConflict
import org.willcodes.bitbrains.core.model.MergeRule
import org.willcodes.bitbrains.core.model.MergeRuleTopic
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.core.model.Participant
import org.willcodes.bitbrains.core.model.ParticipantRole
import org.willcodes.bitbrains.core.model.Pipeline
import org.willcodes.bitbrains.core.model.PipelineRef
import org.willcodes.bitbrains.core.model.PipelineState
import org.willcodes.bitbrains.core.model.PipelineStep
import org.willcodes.bitbrains.core.model.PipelineTestCase
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PrTask
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.Repository
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.RichText
import org.willcodes.bitbrains.core.model.TaskState
import org.willcodes.bitbrains.core.model.TestCaseStatus
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.Workspace
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/** Thrown when a response lacks something the model requires; the REST client reports it as `Unexpected`. */
internal class UnreadableResponse(what: String) : IllegalStateException(what)

/**
 * Maps Bitbucket's JSON to `core.model` types. Each function throws [UnreadableResponse], a serialization
 * exception or [IllegalArgumentException] when the data cannot form a valid model value; callers turn that
 * into a failure (or skip the entry, in a list).
 */
internal object Mappers {
    private val json get() = BitbucketJson.json

    fun <T> decode(strategy: DeserializationStrategy<T>, element: JsonElement): T = json.decodeFromJsonElement(strategy, element)

    fun instant(text: String?): Instant? {
        if (text.isNullOrBlank()) return null
        return try {
            OffsetDateTime.parse(text).toInstant()
        } catch (_: DateTimeParseException) {
            try {
                Instant.parse(text)
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }

    private fun requiredInstant(text: String?, what: String): Instant = instant(text) ?: throw UnreadableResponse("$what has no date")

    /** A user, or null when Bitbucket gave none or gave one without a uuid. */
    fun user(dto: UserDto?): User? {
        val uuid = dto?.uuid?.takeIf { it.isNotBlank() } ?: return null
        return User(
            uuid = uuid,
            displayName = dto.displayName ?: dto.nickname ?: "",
            accountId = dto.accountId,
            nickname = dto.nickname,
            avatarUrl = dto.links?.avatar?.href,
        )
    }

    /** A user that must be present; a placeholder keeps the item readable when Bitbucket omits it (a deleted account). */
    private fun requiredUser(dto: UserDto?): User = user(dto) ?: User(uuid = UNKNOWN_USER_UUID, displayName = dto?.displayName ?: "")

    /** The uuid given to a user Bitbucket did not identify. */
    const val UNKNOWN_USER_UUID: String = "{00000000-0000-0000-0000-000000000000}"

    private fun hashOrNull(hash: String?): String? = hash?.lowercase()?.takeIf(CommitHashes::isValid)

    fun pullRequest(element: JsonElement, repo: RepoRef): PullRequest = pullRequest(decode(PullRequestDto.serializer(), element), repo)

    fun pullRequest(dto: PullRequestDto, repo: RepoRef): PullRequest {
        if (dto.id <= 0) throw UnreadableResponse("pull request without id")
        val id = PrId(repo, dto.id)
        val sourceRepo = dto.source?.repository?.fullName?.let(RepoRef::parse) ?: repo
        return PullRequest(
            id = id,
            title = dto.title.orEmpty(),
            description = dto.description.orEmpty(),
            state = pullRequestState(dto.state),
            draft = dto.draft,
            author = requiredUser(dto.author),
            source = branchRef(dto.source, sourceRepo),
            destination = branchRef(dto.destination, repo),
            reviewers = dto.reviewers.mapNotNull(::user),
            participants = dto.participants.mapNotNull(::participant),
            commentCount = dto.commentCount.coerceAtLeast(0),
            taskCount = dto.taskCount.coerceAtLeast(0),
            closeSourceBranch = dto.closeSourceBranch,
            createdOn = requiredInstant(dto.createdOn, "pull request"),
            updatedOn = instant(dto.updatedOn) ?: requiredInstant(dto.createdOn, "pull request"),
            webUrl = dto.links?.html?.href ?: "https://bitbucket.org/${repo.fullName}/pull-requests/${dto.id}",
            descriptionHtml = dto.rendered?.description?.html,
            closedBy = user(dto.closedBy),
            reason = dto.reason?.takeIf { it.isNotEmpty() },
            mergeCommitHash = hashOrNull(dto.mergeCommit?.hash),
            queued = dto.queued,
            mergeStrategies = dto.destination?.branch?.mergeStrategies.orEmpty().mapNotNull(MergeStrategy::fromApiValue).distinct(),
            defaultMergeStrategy = dto.destination?.branch?.defaultMergeStrategy?.let(MergeStrategy::fromApiValue),
        )
    }

    private fun branchRef(dto: EndpointDto?, repo: RepoRef): BranchRef {
        val branch = dto?.branch?.name?.takeIf { it.isNotBlank() } ?: throw UnreadableResponse("pull request side without branch")
        return BranchRef(repo, branch, hashOrNull(dto.commit?.hash))
    }

    fun pullRequestState(text: String?): PullRequestState =
        PullRequestState.entries.firstOrNull { it.name.equals(text, ignoreCase = true) } ?: throw UnreadableResponse("unknown pull request state")

    fun participant(element: JsonElement): Participant? = participant(decode(ParticipantDto.serializer(), element))

    fun participant(dto: ParticipantDto): Participant? {
        val user = user(dto.user) ?: return null
        val verdict = when {
            dto.state.equals("changes_requested", ignoreCase = true) -> ReviewVerdict.CHANGES_REQUESTED
            dto.state.equals("approved", ignoreCase = true) || dto.approved -> ReviewVerdict.APPROVED
            else -> ReviewVerdict.NONE
        }
        val role = if (dto.role.equals("REVIEWER", ignoreCase = true)) ParticipantRole.REVIEWER else ParticipantRole.PARTICIPANT
        return Participant(user, role, verdict, instant(dto.participatedOn))
    }

    fun comment(element: JsonElement, pr: PrId): Comment = comment(decode(CommentDto.serializer(), element), pr)

    fun comment(dto: CommentDto, pr: PrId): Comment {
        if (dto.id <= 0) throw UnreadableResponse("comment without id")
        val inline = dto.inline
        val anchor = inline?.path?.let { path ->
            CommentAnchor.fromInline(InlinePosition(path, inline.from, inline.to, inline.startFrom, inline.startTo))
        }
        return Comment(
            id = dto.id,
            pullRequest = pr,
            author = requiredUser(dto.user),
            content = RichText(dto.content?.raw.orEmpty(), dto.content?.html),
            createdOn = requiredInstant(dto.createdOn, "comment"),
            updatedOn = instant(dto.updatedOn),
            parentId = dto.parent?.id?.takeIf { it > 0 && it != dto.id },
            anchor = anchor,
            outdated = anchor != null && inline.outdated,
            deleted = dto.deleted,
            pending = dto.pending,
            // The comment list gives a resolved thread's resolution as an empty object; the thread is still resolved,
            // and its last update is the best available time.
            resolution = dto.resolution?.let { res ->
                CommentResolution(user(res.user), instant(res.createdOn) ?: instant(dto.updatedOn) ?: requiredInstant(dto.createdOn, "comment"))
            },
            webUrl = dto.links?.html?.href,
            sourceRevision = if (anchor != null) hashOrNull(inline.sourceRevision) else null,
            destinationRevision = if (anchor != null) hashOrNull(inline.destinationRevision) else null,
            // An inline object with a path and no line at all is a comment on the whole file. One whose lines cannot be
            // read is neither: it stays a comment on the pull request, as comments without an inline object are.
            filePath = if (anchor == null && inline != null && inline.from == null && inline.to == null) {
                inline.path?.takeIf { it.isNotBlank() && !it.startsWith("/") && '\n' !in it }
            } else {
                null
            },
        )
    }

    fun resolution(element: JsonElement): CommentResolution = resolution(decode(ResolutionDto.serializer(), element))

    fun resolution(dto: ResolutionDto): CommentResolution =
        CommentResolution(user(dto.user), requiredInstant(dto.createdOn, "resolution"))

    fun task(element: JsonElement, pr: PrId): PrTask {
        val dto = decode(TaskDto.serializer(), element)
        if (dto.id <= 0) throw UnreadableResponse("task without id")
        val state = if (dto.state.equals("RESOLVED", ignoreCase = true)) TaskState.RESOLVED else TaskState.UNRESOLVED
        val resolved = state == TaskState.RESOLVED
        return PrTask(
            id = dto.id,
            pullRequest = pr,
            content = RichText(dto.content?.raw.orEmpty(), dto.content?.html),
            state = state,
            creator = requiredUser(dto.creator),
            createdOn = requiredInstant(dto.createdOn, "task"),
            updatedOn = instant(dto.updatedOn),
            resolvedOn = if (resolved) instant(dto.resolvedOn) else null,
            resolvedBy = if (resolved) user(dto.resolvedBy) else null,
            commentId = dto.comment?.id?.takeIf { it > 0 },
            pending = dto.pending,
        )
    }

    fun commit(element: JsonElement): Commit {
        val dto = decode(CommitDto.serializer(), element)
        val hash = hashOrNull(dto.hash) ?: throw UnreadableResponse("commit without hash")
        val raw = dto.author?.raw.orEmpty()
        val user = user(dto.author?.user)
        val name = raw.substringBefore('<').trim().ifEmpty { user?.displayName.orEmpty() }
        return Commit(
            hash = hash,
            message = dto.message.orEmpty(),
            author = CommitAuthor(name, user),
            date = requiredInstant(dto.date, "commit"),
            parents = dto.parents.mapNotNull { hashOrNull(it.hash) },
        )
    }

    fun changedFile(element: JsonElement): ChangedFile {
        val dto = decode(DiffstatDto.serializer(), element)
        val status = dto.status.orEmpty().lowercase()
        return ChangedFile(
            status = when {
                "conflict" in status -> FileChangeStatus.CONFLICTED
                status == "added" -> FileChangeStatus.ADDED
                status == "removed" -> FileChangeStatus.REMOVED
                status == "modified" -> FileChangeStatus.MODIFIED
                status == "renamed" -> FileChangeStatus.RENAMED
                else -> FileChangeStatus.UNKNOWN
            },
            oldPath = dto.old?.path?.takeIf { it.isNotEmpty() },
            newPath = dto.new?.path?.takeIf { it.isNotEmpty() },
            linesAdded = dto.linesAdded.coerceAtLeast(0),
            linesRemoved = dto.linesRemoved.coerceAtLeast(0),
        )
    }

    fun buildStatus(element: JsonElement): BuildStatus {
        val dto = decode(StatusDto.serializer(), element)
        val key = dto.key?.takeIf { it.isNotBlank() } ?: throw UnreadableResponse("status without key")
        return BuildStatus(
            key = key,
            state = BuildState.entries.firstOrNull { it.name.equals(dto.state, ignoreCase = true) } ?: BuildState.UNKNOWN,
            commitHash = hashOrNull(dto.commit?.hash) ?: throw UnreadableResponse("status without commit"),
            name = dto.name,
            url = dto.url,
            description = dto.description,
            refName = dto.refname,
            createdOn = instant(dto.createdOn),
            updatedOn = instant(dto.updatedOn),
            pipeline = pipelineRef(key, dto.url),
        )
    }

    private val PIPELINE_RESULT = Regex("""^https://bitbucket\.org/[^/]+/[^/]+/(?:addon/pipelines/home#!/results|pipelines/results)/(\d+)(?:[/?#].*)?$""")
    private val BRACED_UUID = Regex("""^\{[0-9a-fA-F-]{36}}$""")

    /**
     * The Pipelines run a status came from, recognised by its link to a run on bitbucket.org; null for other CI
     * systems. The uuid is taken from the key when the key is one, otherwise the build number from the link.
     */
    fun pipelineRef(key: String, url: String?): PipelineRef? {
        val number = url?.let { PIPELINE_RESULT.find(it) }?.groupValues?.get(1)?.toLongOrNull() ?: return null
        if (BRACED_UUID.matches(key)) return PipelineRef.Uuid(key)
        return number.takeIf { it > 0 }?.let { PipelineRef.BuildNumber(it) }
    }

    fun mergeCheck(element: JsonElement): MergeCheck {
        val dto = decode(MergeCheckDto.serializer(), element)
        val type = dto.type.orEmpty()
        val kind = MergeCheckKind.fromApiType(type)
        val status = MergeCheckStatus.fromApiValue(dto.status)
        return MergeCheck(
            kind = kind,
            apiType = type,
            passed = status == MergeCheckStatus.PASSED,
            required = dto.required,
            blocking = dto.blocking,
            state = dto.state,
            reason = dto.reason,
            status = status,
            rule = if (kind == MergeCheckKind.OTHER) mergeRule(type, status, dto) else null,
        )
    }

    /** The repository's rule behind a check; anything in it of a shape not expected is left out. */
    private fun mergeRule(type: String, status: MergeCheckStatus, dto: MergeCheckDto): MergeRule {
        val check = dto.check as? JsonObject
        val apiKind = check?.text("kind")
        val topic = when (type) {
            "custom_pre_merge_check" -> MergeRuleTopic.CUSTOM
            "custom_on_merge_check" -> if (dto.uuid == null && !status.decided) MergeRuleTopic.CUSTOM_ON_MERGE else MergeRuleTopic.CUSTOM
            "merge_queue_check" -> MergeRuleTopic.MERGE_QUEUE
            else -> MergeRuleTopic.fromApiKind(apiKind)
        }
        val needed = counts(dto.requirement)
        return MergeRule(
            topic = topic,
            needed = needed[apiKind] ?: needed.values.singleOrNull(),
            observed = OBSERVED_NAMES[topic]?.let { name -> counts(dto.observed).filterKeys(name::containsMatchIn).values.singleOrNull() },
            name = (check?.text("name") ?: check?.text("description"))?.takeIf { it.isNotBlank() },
            message = (dto.message as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            apiKind = if (topic == MergeRuleTopic.OTHER) apiKind ?: type else null,
        )
    }

    /** The fields of [element] that are counts. */
    private fun counts(element: JsonElement?): Map<String, Int> = (element as? JsonObject).orEmpty().mapNotNull { (name, value) ->
        (value as? JsonPrimitive)?.contentOrNull?.toIntOrNull()?.takeIf { it >= 0 }?.let { name to it }
    }.toMap()

    /**
     * What the observed count is called where it means what the text says. A count by another name could be the
     * opposite one (resolved tasks, failed or unsuccessful builds), so it is not used.
     */
    private val OBSERVED_NAMES: Map<MergeRuleTopic, Regex> = mapOf(
        MergeRuleTopic.APPROVALS to Regex("(?<!un)(?<!dis)approv"),
        MergeRuleTopic.DEFAULT_REVIEWER_APPROVALS to Regex("(?<!un)(?<!dis)approv"),
        MergeRuleTopic.BUILDS to Regex("(?<!un)success|pass"),
        MergeRuleTopic.TASKS to Regex("unresolved|open|incomplete"),
        MergeRuleTopic.COMMENTS to Regex("unresolved|open"),
        MergeRuleTopic.CHANGE_REQUESTS to Regex("change"),
        MergeRuleTopic.COMMITS_BEHIND to Regex("behind"),
    )

    fun conflict(element: JsonElement): MergeConflict {
        val dto = decode(ConflictDto.serializer(), element)
        val path = dto.path?.takeIf { it.isNotEmpty() } ?: throw UnreadableResponse("conflict without path")
        return MergeConflict(path, dto.scenario.orEmpty(), dto.message)
    }

    /**
     * One activity entry. An entry that cannot be placed in time (no date) or that names no one (an approval or change
     * request without a user) is unreadable: the page reading it counts and logs it, without its content.
     */
    fun activity(element: JsonElement, pr: PrId): ActivityEvent {
        val entry = element as? JsonObject ?: throw UnreadableResponse("activity entry is not an object")
        val kind = entry.keys.firstOrNull { it != "pull_request" } ?: throw UnreadableResponse("activity entry without a kind")
        val body = entry[kind] as? JsonObject ?: throw UnreadableResponse("activity entry without a body")
        return when (kind) {
            "comment" -> comment(body, pr).let { ActivityEvent.Commented(it.createdOn, it) }
            "update" -> {
                val date = instant(body.text("date")) ?: throw UnreadableResponse("update without a date")
                val author = user(decodeOrNull(UserDto.serializer(), body["author"])) ?: throw UnreadableResponse("update without an author")
                val source = decodeOrNull(EndpointDto.serializer(), body["source"])
                val destination = decodeOrNull(EndpointDto.serializer(), body["destination"])
                ActivityEvent.Updated(
                    date = date,
                    author = author,
                    state = PullRequestState.entries.firstOrNull { it.name.equals(body.text("state"), ignoreCase = true) } ?: PullRequestState.OPEN,
                    title = body.text("title").orEmpty(),
                    draft = (body["draft"] as? JsonPrimitive)?.contentOrNull.toBoolean(),
                    sourceCommit = hashOrNull(source?.commit?.hash),
                    destinationCommit = hashOrNull(destination?.commit?.hash),
                    description = body.text("description"),
                    reviewers = (body["reviewers"] as? JsonArray)?.mapNotNull { user(decodeOrNull(UserDto.serializer(), it))?.uuid }?.toSet(),
                )
            }
            "approval" -> {
                val date = instant(body.text("date")) ?: throw UnreadableResponse("approval without a date")
                ActivityEvent.Approved(date, user(decodeOrNull(UserDto.serializer(), body["user"])) ?: throw UnreadableResponse("approval without a user"))
            }
            "changes_requested" -> {
                val date = instant(body.text("date")) ?: throw UnreadableResponse("change request without a date")
                ActivityEvent.ChangesRequested(date, user(decodeOrNull(UserDto.serializer(), body["user"])) ?: throw UnreadableResponse("change request without a user"))
            }
            else -> {
                val date = instant(body.text("date") ?: body.text("created_on")) ?: throw UnreadableResponse("activity entry without a date")
                ActivityEvent.Other(date, kind)
            }
        }
    }

    private fun <T> decodeOrNull(strategy: DeserializationStrategy<T>, element: JsonElement?): T? =
        element?.takeIf { it is JsonObject }?.let { decode(strategy, it) }

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    fun repository(element: JsonElement): Repository {
        val dto = decode(RepositoryDto.serializer(), element)
        val ref = dto.fullName?.let(RepoRef::parse) ?: throw UnreadableResponse("repository without name")
        return Repository(
            ref = ref,
            name = dto.name ?: ref.slug,
            uuid = dto.uuid.orEmpty(),
            isPrivate = dto.isPrivate,
            mainBranch = dto.mainbranch?.name,
            webUrl = dto.links?.html?.href,
        )
    }

    fun branch(element: JsonElement): Branch {
        val dto = decode(BranchDto.serializer(), element)
        val name = dto.name?.takeIf { it.isNotBlank() } ?: throw UnreadableResponse("branch without name")
        return Branch(name, hashOrNull(dto.target?.hash))
    }

    fun workspaceAccess(element: JsonElement): Workspace {
        val dto = decode(WorkspaceAccessDto.serializer(), element).workspace ?: throw UnreadableResponse("entry without workspace")
        val slug = dto.slug?.takeIf { it.isNotBlank() } ?: throw UnreadableResponse("workspace without slug")
        return Workspace(slug, dto.name ?: slug, dto.uuid.orEmpty())
    }

    fun member(element: JsonElement): User = user(decode(MemberDto.serializer(), element).user) ?: throw UnreadableResponse("member without user")

    fun pipeline(element: JsonElement): Pipeline {
        val dto = decode(PipelineDto.serializer(), element)
        val uuid = dto.uuid?.takeIf { it.isNotBlank() } ?: throw UnreadableResponse("pipeline without uuid")
        return Pipeline(uuid, dto.buildNumber, pipelineState(dto.state), instant(dto.createdOn), instant(dto.completedOn))
    }

    fun pipelineStep(element: JsonElement): PipelineStep {
        val dto = decode(PipelineStepDto.serializer(), element)
        val uuid = dto.uuid?.takeIf { it.isNotBlank() } ?: throw UnreadableResponse("step without uuid")
        return PipelineStep(uuid, dto.name.orEmpty(), pipelineState(dto.state), instant(dto.startedOn), instant(dto.completedOn), dto.durationInSeconds)
    }

    /** Bitbucket's nested pipeline state: `PENDING`, `IN_PROGRESS` (with a `PAUSED` stage) or `COMPLETED` with a result. */
    fun pipelineState(dto: PipelineStateDto?): PipelineState {
        val name = dto?.name?.uppercase() ?: return PipelineState.UNKNOWN
        return when (name) {
            "PENDING", "PARSING" -> PipelineState.PENDING
            "IN_PROGRESS", "RUNNING" -> if (dto.stage?.name.equals("PAUSED", ignoreCase = true)) PipelineState.PAUSED else PipelineState.IN_PROGRESS
            "PAUSED", "HALTED" -> PipelineState.PAUSED
            "COMPLETED" -> when (dto.result?.name?.uppercase()) {
                "SUCCESSFUL" -> PipelineState.SUCCESSFUL
                "FAILED" -> PipelineState.FAILED
                "ERROR" -> PipelineState.ERROR
                "STOPPED", "EXPIRED" -> PipelineState.STOPPED
                else -> PipelineState.UNKNOWN
            }
            else -> PipelineState.UNKNOWN
        }
    }

    fun testCase(element: JsonElement): PipelineTestCase {
        val dto = decode(TestCaseDto.serializer(), element)
        val name = (dto.name ?: dto.fullyQualifiedName)?.takeIf { it.isNotBlank() } ?: throw UnreadableResponse("test case without name")
        val status = when (dto.status?.uppercase()) {
            "PASSED", "SUCCESSFUL", "SUCCESS" -> TestCaseStatus.PASSED
            "FAILED", "FAILURE" -> TestCaseStatus.FAILED
            "ERROR" -> TestCaseStatus.ERROR
            "SKIPPED", "IGNORED" -> TestCaseStatus.SKIPPED
            else -> TestCaseStatus.UNKNOWN
        }
        return PipelineTestCase(name, status, dto.className, durationMillis(dto.duration), dto.message)
    }

    /** A test duration given as an ISO-8601 duration (`PT0.25S`) or as a number of milliseconds. */
    private fun durationMillis(element: JsonElement?): Long? {
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) return primitive.longOrNull
        return try {
            java.time.Duration.parse(primitive.content).toMillis()
        } catch (_: DateTimeParseException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }
}
