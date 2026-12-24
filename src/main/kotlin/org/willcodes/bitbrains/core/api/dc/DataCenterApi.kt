package org.willcodes.bitbrains.core.api.dc

import org.willcodes.bitbrains.core.api.BitbucketApi
import org.willcodes.bitbrains.core.api.CommentsApi
import org.willcodes.bitbrains.core.api.PipelinesApi
import org.willcodes.bitbrains.core.api.PullRequestsApi
import org.willcodes.bitbrains.core.api.RepositoriesApi
import org.willcodes.bitbrains.core.api.TasksApi
import org.willcodes.bitbrains.core.api.UsersApi
import org.willcodes.bitbrains.core.api.dc.impl.DcCommentsApi
import org.willcodes.bitbrains.core.api.dc.impl.DcPipelinesApi
import org.willcodes.bitbrains.core.api.dc.impl.DcPullRequestsApi
import org.willcodes.bitbrains.core.api.dc.impl.DcRepositoriesApi
import org.willcodes.bitbrains.core.api.dc.impl.DcRestClient
import org.willcodes.bitbrains.core.api.dc.impl.DcTasksApi
import org.willcodes.bitbrains.core.api.dc.impl.DcUsersApi
import org.willcodes.bitbrains.core.model.User

/**
 * The REST client of one Bitbucket Data Center account (or of one unchecked token), grouped by area as the contract
 * asks, with the same model types as the Cloud client. [signedInUser] gives the signed-in account's user when
 * there is one, so the current user need not be looked up for verdicts.
 */
internal class DataCenterApi(client: DcRestClient, signedInUser: () -> User? = { null }) : BitbucketApi {
    private val usersApi = DcUsersApi(client, signedInUser)
    private val pullRequestsApi = DcPullRequestsApi(client, usersApi)

    override val users: UsersApi = usersApi
    override val pullRequests: PullRequestsApi = pullRequestsApi
    override val comments: CommentsApi = DcCommentsApi(client, pullRequestsApi)
    override val tasks: TasksApi = DcTasksApi(client)
    override val pipelines: PipelinesApi = DcPipelinesApi
    override val repositories: RepositoriesApi = DcRepositoriesApi(client)
}
