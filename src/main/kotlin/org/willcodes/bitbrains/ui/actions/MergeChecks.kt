package org.willcodes.bitbrains.ui.actions

import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.data.MergeReadiness
import org.willcodes.bitbrains.core.data.MergeRules
import org.willcodes.bitbrains.core.data.combinedBuildState
import org.willcodes.bitbrains.core.model.BuildState
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.MergeCheck
import org.willcodes.bitbrains.core.model.MergeCheckKind
import org.willcodes.bitbrains.core.model.MergeCheckStatus
import org.willcodes.bitbrains.core.model.MergeRule
import org.willcodes.bitbrains.core.model.MergeRuleTopic
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.UNEXPLAINED_REFUSAL_CHECK
import org.willcodes.bitbrains.ui.tasks.TaskCounts
import org.willcodes.bitbrains.ui.text.OutsideText

/** How a line of the merge checks reads. */
internal enum class CheckState {
    PASSED,

    /** A check that failed: an error when it blocks the merge, otherwise a warning. */
    FAILED,

    /** Not a check of the server's, but something to think about before merging. */
    WARNING,

    /** Still being checked. */
    PENDING,

    /** Not checked: left out, or the server could not tell. */
    UNDECIDED,
    INFO,
}

/**
 * One line of the merge checks; [text] is plain text. A [blocking] line keeps the merge from going through unless it
 * passed; one that is not decided says so in its text.
 */
internal data class MergeCheckRow(@Nls val text: String, val state: CheckState, val blocking: Boolean = false)

/**
 * What stands between a pull request and a merge, as the merge dialog and the details view show it: Bitbucket's own
 * checks (state, permission, conflicts, and any other it reports), then the approvals, builds and open tasks, as
 * information or, where the plugin's own rules do not count, as warnings when they speak against merging, and the
 * conflicting files' paths (outside text, made one line each).
 */
internal data class MergeChecksView(val rows: List<MergeCheckRow>, val conflicts: List<String>) {
    /** The failed blocking lines, worded for display. */
    val blockers: List<MergeCheckRow> get() = rows.filter { it.blocking && it.state == CheckState.FAILED }

    /** The lines that speak against merging without preventing it. */
    val warnings: List<MergeCheckRow> get() = rows.filter { it.state == CheckState.WARNING || (it.state == CheckState.FAILED && !it.blocking) }

    companion object {
        /**
         * The checks of [pr] from [readiness], with [statuses] (when read) for the builds' line and [openTasks] for the
         * open tasks' line ([pr]'s own count while it is not known). Without [withTasks] there is no tasks' line, for a
         * view that shows the count already (the details view, beside its tasks panel). A line of the plugin's own is
         * left out where a check of the repository's has already said the same. The last line warns of [draftTasks], tasks
         * the merge would leave behind as they are not on the server yet; it never keeps the merge from going through.
         */
        fun of(
            pr: PullRequest,
            readiness: MergeReadiness,
            statuses: List<BuildStatus>?,
            openTasks: Int? = null,
            withTasks: Boolean = true,
            capabilities: ServerCapabilities,
            draftTasks: Int = 0,
        ): MergeChecksView {
            val tasks = openTasks ?: TaskCounts.openTaskCount(pr)
            val counted = MergeDecision.counted(readiness, capabilities)
            val bitbucket = counted.checks.map(::row)
            val left = listOfNotNull(draftTasks.takeIf { it > 0 }?.let { MergeCheckRow(UiActionsBundle.message("checks.draft.tasks", it), CheckState.WARNING) })
            val conflicts = readiness.conflicts.map { OutsideText.line(it.path) }.distinct()
            if (!capabilities.ownMergeRules) return MergeChecksView(bitbucket + ownRows(pr, counted, statuses, tasks.takeIf { withTasks }) + left, conflicts)
            val approvals = pr.participants.count { it.verdict == ReviewVerdict.APPROVED }
            val changes = pr.participants.count { it.verdict == ReviewVerdict.CHANGES_REQUESTED }
            val info = buildList {
                add(MergeCheckRow(UiActionsBundle.message("checks.approvals", approvals), if (approvals > 0) CheckState.PASSED else CheckState.INFO))
                if (changes > 0) add(MergeCheckRow(UiActionsBundle.message("checks.changes.requested", changes), CheckState.INFO))
                statuses?.let { combinedBuildState(it, pr.source.commitHash) }?.let { state ->
                    add(MergeCheckRow(buildText(state), if (state == BuildState.SUCCESSFUL) CheckState.PASSED else CheckState.INFO))
                }
                if (withTasks) TaskCounts.text(tasks)?.let { add(MergeCheckRow(it, CheckState.INFO)) }
            }
            return MergeChecksView(bitbucket + info + left, conflicts)
        }

        /** The plugin's own lines where only the server's checks decide: what speaks against merging is a warning. */
        private fun ownRows(pr: PullRequest, readiness: MergeReadiness, statuses: List<BuildStatus>?, tasks: Int?): List<MergeCheckRow> = buildList {
            val rules = readiness.checks.mapNotNull { check -> check.rule?.takeIf { check.status.decided }?.let { it.topic to check } }.toMap()
            val approvals = pr.participants.count { it.verdict == ReviewVerdict.APPROVED }
            val changes = pr.participants.count { it.verdict == ReviewVerdict.CHANGES_REQUESTED }
            if (MergeRuleTopic.APPROVALS !in rules) add(
                when {
                    MergeRules.lacksApproval(pr) -> MergeCheckRow(UiActionsBundle.message("checks.not.approved"), CheckState.WARNING)
                    else -> MergeCheckRow(UiActionsBundle.message("checks.approvals", approvals), if (approvals > 0) CheckState.PASSED else CheckState.INFO)
                },
            )
            if (changes > 0 && rules[MergeRuleTopic.CHANGE_REQUESTS]?.passed != false) add(MergeCheckRow(UiActionsBundle.message("checks.changes.requested", changes), CheckState.WARNING))
            statuses?.let { combinedBuildState(it, pr.source.commitHash) }?.let { build ->
                val state = when (build) {
                    BuildState.SUCCESSFUL -> CheckState.PASSED
                    BuildState.FAILED, BuildState.STOPPED -> CheckState.WARNING
                    BuildState.INPROGRESS, BuildState.UNKNOWN -> CheckState.INFO
                }
                val said = when (rules[MergeRuleTopic.BUILDS]?.passed) {
                    true -> state == CheckState.PASSED
                    false -> state == CheckState.WARNING
                    null -> false
                }
                if (!said) add(MergeCheckRow(buildText(build), state))
            }
            if (rules[MergeRuleTopic.TASKS]?.passed != false) TaskCounts.text(tasks)?.let { add(MergeCheckRow(it, CheckState.WARNING)) }
        }

        private fun row(check: MergeCheck): MergeCheckRow {
            val state = when (check.status) {
                MergeCheckStatus.PASSED -> if (check.blocking) CheckState.FAILED else CheckState.PASSED
                MergeCheckStatus.FAILED -> CheckState.FAILED
                MergeCheckStatus.PENDING -> CheckState.PENDING
                MergeCheckStatus.SKIPPED, MergeCheckStatus.UNKNOWN -> if (check.runsWithMerge) CheckState.PENDING else CheckState.UNDECIDED
            }
            val text = checkText(check)
            val blocking = check.blocking && !check.runsWithMerge
            return MergeCheckRow(if (blocking && !check.status.decided) UiActionsBundle.message("check.undecided.blocking", text) else text, state, blocking = blocking)
        }

        /**
         * What [check] says, worded for display. A check of the repository's this plugin does not know is given the
         * server's own name or message for it, or its kind as words where it has none.
         */
        @Nls
        fun checkText(check: MergeCheck): String = when (check.status) {
            MergeCheckStatus.PASSED -> if (check.blocking) heldText(check) else decidedText(check)
            MergeCheckStatus.FAILED -> decidedText(check)
            MergeCheckStatus.PENDING, MergeCheckStatus.SKIPPED, MergeCheckStatus.UNKNOWN -> undecidedText(check)
        }

        @Nls
        private fun undecidedText(check: MergeCheck): String = when {
            // Whatever the server says of a check that starts with the merge, it has not run yet.
            check.runsWithMerge -> UiActionsBundle.message("check.on.merge", subject(check))
            check.status == MergeCheckStatus.PENDING -> UiActionsBundle.message("check.pending", subject(check))
            check.status == MergeCheckStatus.SKIPPED -> UiActionsBundle.message("check.skipped", subject(check))
            else -> UiActionsBundle.message("check.unknown", subject(check))
        }

        /** A check that passed and still holds up the merge: an open pull request already queued, or one not explained. */
        @Nls
        private fun heldText(check: MergeCheck): String =
            if (check.kind == MergeCheckKind.PULL_REQUEST_STATE) UiActionsBundle.message("check.state.queued")
            else UiActionsBundle.message("check.held", subject(check))

        @Nls
        private fun decidedText(check: MergeCheck): String = when (check.kind) {
            MergeCheckKind.PULL_REQUEST_STATE -> when {
                check.passed -> UiActionsBundle.message("check.state.passed")
                check.state.equals("DRAFT", ignoreCase = true) -> UiActionsBundle.message("check.state.draft")
                check.state.equals("OPEN", ignoreCase = true) -> UiActionsBundle.message("check.state.queued")
                else -> UiActionsBundle.message("check.state.failed")
            }
            MergeCheckKind.USER_PERMISSION ->
                UiActionsBundle.message(if (check.passed) "check.permission.passed" else "check.permission.failed")
            MergeCheckKind.GIT_MERGEABILITY -> when {
                check.passed -> UiActionsBundle.message("check.conflicts.passed")
                check.reason == "merge_impossible" -> UiActionsBundle.message("check.conflicts.impossible")
                else -> UiActionsBundle.message("check.conflicts.failed")
            }
            MergeCheckKind.OTHER -> {
                val rule = check.rule
                when {
                    rule != null -> ruleText(rule, check.passed)
                    check.apiType == UNEXPLAINED_REFUSAL_CHECK -> UiActionsBundle.message("check.merge.not.allowed")
                    else -> UiActionsBundle.message(if (check.passed) "check.other.passed" else "check.other.failed", otherName(check.apiType))
                }
            }
        }

        /** What a decided [rule] of the repository says. */
        @Nls
        private fun ruleText(rule: MergeRule, passed: Boolean): String {
            val needed = rule.needed?.takeIf { it > 0 }
            val observed = rule.observed
            return when (rule.topic) {
                MergeRuleTopic.APPROVALS -> if (passed) passedCount("check.approvals.passed", needed, observed) else neededCount("check.approvals", needed, observed)
                MergeRuleTopic.DEFAULT_REVIEWER_APPROVALS -> if (passed) passedCount("check.default.approvals.passed", needed, observed) else neededCount("check.default.approvals", needed, observed)
                MergeRuleTopic.REVIEW_GROUP_APPROVALS -> UiActionsBundle.message(if (passed) "check.group.approvals.passed" else "check.group.approvals.failed")
                MergeRuleTopic.BUILDS -> when {
                    passed -> UiActionsBundle.message("check.builds.passed")
                    needed == null || needed == 1 -> UiActionsBundle.message("check.builds.failed")
                    else -> neededCount("check.builds", needed, observed)
                }
                MergeRuleTopic.TASKS -> when {
                    passed -> UiActionsBundle.message("check.tasks.passed")
                    observed != null && observed > 0 -> UiActionsBundle.message("check.tasks.failed.count", observed)
                    else -> UiActionsBundle.message("check.tasks.failed")
                }
                MergeRuleTopic.COMMENTS -> when {
                    passed -> UiActionsBundle.message("check.comments.passed")
                    observed != null && observed > 0 -> UiActionsBundle.message("check.comments.failed.count", observed)
                    else -> UiActionsBundle.message("check.comments.failed")
                }
                MergeRuleTopic.CHANGE_REQUESTS -> when {
                    passed -> UiActionsBundle.message("check.changes.passed")
                    observed != null && observed > 0 -> UiActionsBundle.message("checks.changes.requested", observed)
                    else -> UiActionsBundle.message("check.changes.failed")
                }
                MergeRuleTopic.COMMITS_BEHIND -> when {
                    passed -> UiActionsBundle.message("check.behind.passed")
                    observed != null && rule.needed != null && observed > rule.needed -> UiActionsBundle.message("check.behind.failed.count", observed, rule.needed)
                    else -> UiActionsBundle.message("check.behind.failed")
                }
                MergeRuleTopic.MERGE_QUEUE -> UiActionsBundle.message(if (passed) "check.queue.passed" else "check.queue.failed")
                MergeRuleTopic.CUSTOM, MergeRuleTopic.CUSTOM_ON_MERGE, MergeRuleTopic.OTHER -> namedText(rule, passed)
            }
        }

        /**
         * "Needs 2 approvals (1 so far)", as much of it as is known. Where there are enough and the check failed all the
         * same, something else is wrong (a build that failed beside those that passed), so no numbers are given.
         */
        @Nls
        private fun neededCount(key: String, needed: Int?, observed: Int?): String = when {
            needed == null || (observed != null && observed >= needed) -> UiActionsBundle.message("$key.failed")
            observed == null -> UiActionsBundle.message("$key.needed", needed)
            else -> UiActionsBundle.message("$key.needed.so.far", needed, observed)
        }

        @Nls
        private fun passedCount(key: String, needed: Int?, observed: Int?): String =
            if (needed == null || observed == null) UiActionsBundle.message(key) else UiActionsBundle.message("$key.count", observed, needed)

        /** A check the server names or explains itself. */
        @Nls
        private fun namedText(rule: MergeRule, passed: Boolean): String {
            val name = ruleName(rule)
            val message = rule.message?.let(OutsideText::line)?.trim()?.ifEmpty { null }
            return when {
                passed -> UiActionsBundle.message("check.named.passed", name ?: UiActionsBundle.message("check.other.unnamed"))
                message != null -> if (name == null) message else UiActionsBundle.message("check.named.message", name, message)
                else -> UiActionsBundle.message("check.named.failed", name ?: UiActionsBundle.message("check.other.unnamed"))
            }
        }

        /** The server's name for [rule], or its kind as words; null where it gives neither. */
        private fun ruleName(rule: MergeRule): String? =
            rule.name?.let(OutsideText::line)?.trim()?.ifEmpty { null } ?: rule.apiKind?.takeIf { it.isNotBlank() }?.let(::otherName)

        /** What [check] looks at, to stand inside a sentence. */
        @Nls
        private fun subject(check: MergeCheck): String = when (check.kind) {
            MergeCheckKind.PULL_REQUEST_STATE -> UiActionsBundle.message("check.subject.state")
            MergeCheckKind.USER_PERMISSION -> UiActionsBundle.message("check.subject.permission")
            MergeCheckKind.GIT_MERGEABILITY -> UiActionsBundle.message("check.subject.conflicts")
            MergeCheckKind.OTHER -> when (check.rule?.topic) {
                MergeRuleTopic.APPROVALS -> UiActionsBundle.message("check.subject.approvals")
                MergeRuleTopic.DEFAULT_REVIEWER_APPROVALS -> UiActionsBundle.message("check.subject.default.approvals")
                MergeRuleTopic.REVIEW_GROUP_APPROVALS -> UiActionsBundle.message("check.subject.group.approvals")
                MergeRuleTopic.BUILDS -> UiActionsBundle.message("check.subject.builds")
                MergeRuleTopic.TASKS -> UiActionsBundle.message("check.subject.tasks")
                MergeRuleTopic.COMMENTS -> UiActionsBundle.message("check.subject.comments")
                MergeRuleTopic.CHANGE_REQUESTS -> UiActionsBundle.message("check.subject.changes")
                MergeRuleTopic.COMMITS_BEHIND -> UiActionsBundle.message("check.subject.behind")
                MergeRuleTopic.MERGE_QUEUE -> UiActionsBundle.message("check.subject.queue")
                MergeRuleTopic.CUSTOM, MergeRuleTopic.CUSTOM_ON_MERGE, MergeRuleTopic.OTHER, null -> {
                    val name = check.rule?.let(::ruleName)
                    if (name == null) UiActionsBundle.message("check.subject.other") else UiActionsBundle.message("check.subject.named", name)
                }
            }
        }

        /** A check type or kind such as `require_passing_builds_check` as words: "require passing builds", one line of plain text. */
        private fun otherName(apiType: String): String {
            val words = OutsideText.line(apiType).replace('_', ' ').removeSuffix(" check").trim()
            return words.ifEmpty { UiActionsBundle.message("check.other.unnamed") }.replaceFirstChar { it.uppercase() }
        }

        @Nls
        private fun buildText(state: BuildState): String = when (state) {
            BuildState.SUCCESSFUL -> UiActionsBundle.message("checks.builds.passed")
            BuildState.FAILED -> UiActionsBundle.message("checks.builds.failed")
            BuildState.INPROGRESS -> UiActionsBundle.message("checks.builds.running")
            BuildState.STOPPED -> UiActionsBundle.message("checks.builds.stopped")
            BuildState.UNKNOWN -> UiActionsBundle.message("checks.builds.unknown")
        }
    }
}
