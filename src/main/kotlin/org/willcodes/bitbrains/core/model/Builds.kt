package org.willcodes.bitbrains.core.model

import java.time.Instant

internal enum class BuildState { SUCCESSFUL, FAILED, INPROGRESS, STOPPED, UNKNOWN }

/**
 * Which Pipelines run a build status came from. Bitbucket's status names the run either by uuid or only by its
 * build number (in the status key or URL); the REST client reports whichever it found. Reading a run by build
 * number is attempted as the Pipelines endpoint's path parameter and is not confirmed to work.
 */
internal sealed interface PipelineRef {
    /** The run's uuid, with or without braces as Bitbucket wrote it. */
    data class Uuid(val value: String) : PipelineRef {
        init { require(value.isNotBlank()) { "Pipeline uuid is required" } }
    }

    /** The run's build number within its repository. */
    data class BuildNumber(val value: Long) : PipelineRef {
        init { require(value > 0) { "Build numbers start at 1" } }
    }
}

/**
 * A build status reported on a pull request's commit, by any CI system.
 *
 * - [commitHash] is the full 40-character hash the status was reported on.
 * - [pipeline] is set when the status comes from a Bitbucket Pipelines run, whose steps can then be read;
 *   null for other CI systems.
 */
internal data class BuildStatus(
    val key: String,
    val state: BuildState,
    val commitHash: String,
    val name: String? = null,
    val url: String? = null,
    val description: String? = null,
    val refName: String? = null,
    val createdOn: Instant? = null,
    val updatedOn: Instant? = null,
    val pipeline: PipelineRef? = null,
) {
    init {
        require(key.isNotBlank()) { "Build status key is required" }
        require(CommitHashes.isValid(commitHash)) { "Invalid commit hash" }
    }
}

internal enum class PipelineState { PENDING, IN_PROGRESS, PAUSED, SUCCESSFUL, FAILED, ERROR, STOPPED, UNKNOWN }

/** A Bitbucket Pipelines run. */
internal data class Pipeline(
    /** The run's uuid; [PipelineRef.Uuid] of this value reads the run again. */
    val uuid: String,
    val buildNumber: Long,
    val state: PipelineState,
    val createdOn: Instant? = null,
    val completedOn: Instant? = null,
)

/** One step of a Pipelines run, with its state and how long it ran. */
internal data class PipelineStep(
    val uuid: String,
    val name: String,
    val state: PipelineState,
    val startedOn: Instant? = null,
    val completedOn: Instant? = null,
    val durationSeconds: Long? = null,
)

internal enum class TestCaseStatus { PASSED, FAILED, ERROR, SKIPPED, UNKNOWN }

/** A test case from a step's test report. */
internal data class PipelineTestCase(
    val name: String,
    val status: TestCaseStatus,
    val className: String? = null,
    val durationMillis: Long? = null,
    val message: String? = null,
)
