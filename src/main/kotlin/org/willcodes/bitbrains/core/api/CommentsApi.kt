package org.willcodes.bitbrains.core.api

import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.CommentResolution
import org.willcodes.bitbrains.core.model.PrId

/**
 * A comment to post: general when [anchor] and [parentId] are null, inline with an [anchor], or a reply to [parentId]
 * (a reply takes its parent's position, so it carries no anchor). [text] is Bitbucket markdown.
 */
internal data class NewComment(val text: String, val anchor: CommentAnchor? = null, val parentId: Long? = null) {
    init {
        require(text.isNotBlank()) { "A comment needs text" }
        require(anchor == null || parentId == null) { "A reply takes its parent's position" }
    }
}

/**
 * Pull request comment endpoints. Every function returns a [BitbucketResult]; see [BitbucketApi] for conventions.
 * Lists include deleted comments (with empty content), the author's Bitbucket-pending comments, and the
 * outdated flag of inline comments.
 */
internal interface CommentsApi {
    /** Lists comments in creation order, with full inline positions including the outdated flag. */
    suspend fun list(pr: PrId, page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<Comment>>

    /** Reads one comment; `NotFound` when it does not exist. */
    suspend fun get(pr: PrId, commentId: Long, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Comment>

    /** Posts a comment; never creates a Bitbucket-pending comment. `Rejected` for an invalid position. */
    suspend fun create(pr: PrId, comment: NewComment): BitbucketResult<Comment>

    /** Replaces a comment's text. */
    suspend fun edit(pr: PrId, commentId: Long, text: String): BitbucketResult<Comment>

    /** Deletes a comment; it stays listed as deleted. */
    suspend fun delete(pr: PrId, commentId: Long): BitbucketResult<Unit>

    /** Resolves the thread rooted at [commentId]; `Conflict` when it is already resolved. */
    suspend fun resolve(pr: PrId, commentId: Long): BitbucketResult<CommentResolution>

    /** Reopens a resolved thread; `NotFound` or `Conflict` when it is not resolved. */
    suspend fun reopen(pr: PrId, commentId: Long): BitbucketResult<Unit>
}
