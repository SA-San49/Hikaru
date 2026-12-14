package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.CommentAttachment
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentSort
import eu.kanade.tachiyomi.data.comments.model.CommentThreadUi
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.VoteResult
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

internal object CommentThreadMutations {

    private val EP_TAG_REGEX = Regex("""(?i)@(?:ep|episode)\s*(\d+)\b""")

    fun toThreadUi(comment: CommentItem): CommentThreadUi {
        val flatReplies = flattenReplies(comment.replies)
            .filterNot { it.isDeleted }
        val normalizedParent = comment.copy(
            replyCount = maxOf(comment.replyCount, flatReplies.size),
        )
        return CommentThreadUi(
            comment = normalizedParent,
            replies = flatReplies.toImmutableList(),
            repliesExpanded = false,
            isLoadingReplies = false,
            repliesPage = 1,
            repliesTotalPages = 1,
            repliesExhausted = true,
        )
    }

    fun flattenReplies(nested: List<CommentItem>): List<CommentItem> {
        if (nested.isEmpty()) return emptyList()
        val result = ArrayList<CommentItem>(nested.size)
        fun walk(list: List<CommentItem>) {
            for (item in list) {
                result.add(item)
                if (item.replies.isNotEmpty()) {
                    walk(item.replies)
                }
            }
        }
        walk(nested)
        return result.distinctBy { it.commentId }
    }

    fun findComment(threads: List<CommentThreadUi>, id: Long): CommentItem? {
        for (thread in threads) {
            if (thread.comment.commentId == id) return thread.comment
            thread.replies.firstOrNull { it.commentId == id }?.let { return it }
        }
        return null
    }

    fun applyVote(
        threads: ImmutableList<CommentThreadUi>,
        targetId: Long,
        prevVote: Int,
        newVote: Int,
    ): ImmutableList<CommentThreadUi> = threads.map { thread ->
        val updatedParent = if (thread.comment.commentId == targetId) {
            adjustVoteCounts(thread.comment, prevVote, newVote)
        } else {
            thread.comment
        }
        val updatedReplies = thread.replies.map { reply ->
            if (reply.commentId == targetId) adjustVoteCounts(reply, prevVote, newVote) else reply
        }.toImmutableList()
        thread.copy(comment = updatedParent, replies = updatedReplies)
    }.toImmutableList()

    fun applyServerVote(
        threads: ImmutableList<CommentThreadUi>,
        targetId: Long,
        voteResult: VoteResult,
    ): ImmutableList<CommentThreadUi> = threads.map { thread ->
        val updatedParent = if (thread.comment.commentId == targetId) {
            thread.comment.copy(
                upvotes = voteResult.upvotes,
                downvotes = voteResult.downvotes,
                voteScore = voteResult.voteScore,
                userVoteType = voteResult.userVoteType,
            )
        } else {
            thread.comment
        }
        val updatedReplies = thread.replies.map { reply ->
            if (reply.commentId == targetId) {
                reply.copy(
                    upvotes = voteResult.upvotes,
                    downvotes = voteResult.downvotes,
                    voteScore = voteResult.voteScore,
                    userVoteType = voteResult.userVoteType,
                )
            } else {
                reply
            }
        }.toImmutableList()
        thread.copy(comment = updatedParent, replies = updatedReplies)
    }.toImmutableList()

    private fun adjustVoteCounts(comment: CommentItem, prevVote: Int, newVote: Int): CommentItem {
        val upDelta = (if (newVote == CommentItem.VOTE_UP) 1 else 0) -
            (if (prevVote == CommentItem.VOTE_UP) 1 else 0)
        val downDelta = (if (newVote == CommentItem.VOTE_DOWN) 1 else 0) -
            (if (prevVote == CommentItem.VOTE_DOWN) 1 else 0)
        val nextUp = (comment.upvotes + upDelta).coerceAtLeast(0)
        val nextDown = (comment.downvotes + downDelta).coerceAtLeast(0)
        return comment.copy(
            upvotes = nextUp,
            downvotes = nextDown,
            voteScore = nextUp - nextDown,
            userVoteType = newVote,
        )
    }

    fun updateContent(
        threads: ImmutableList<CommentThreadUi>,
        targetId: Long,
        newContent: String,
    ): ImmutableList<CommentThreadUi> = threads.map { thread ->
        thread.copy(
            comment = if (thread.comment.commentId == targetId) {
                thread.comment.copy(content = newContent, edited = true)
            } else {
                thread.comment
            },
            replies = thread.replies.map { reply ->
                if (reply.commentId == targetId) reply.copy(content = newContent, edited = true) else reply
            }.toImmutableList(),
        )
    }.toImmutableList()

    fun updatePinned(
        threads: ImmutableList<CommentThreadUi>,
        targetId: Long,
        pinned: Boolean,
    ): ImmutableList<CommentThreadUi> = threads.map { thread ->
        if (thread.comment.commentId == targetId) {
            thread.copy(comment = thread.comment.copy(pinned = pinned))
        } else {
            thread
        }
    }.toImmutableList()

    fun updateLocked(
        threads: ImmutableList<CommentThreadUi>,
        targetId: Long,
        locked: Boolean,
    ): ImmutableList<CommentThreadUi> = threads.map { thread ->
        if (thread.comment.commentId == targetId) {
            thread.copy(comment = thread.comment.copy(locked = locked))
        } else {
            thread
        }
    }.toImmutableList()

    fun markDeleted(
        threads: ImmutableList<CommentThreadUi>,
        targetId: Long,
    ): ImmutableList<CommentThreadUi> = removeComment(threads, targetId)

    fun removeComment(
        threads: ImmutableList<CommentThreadUi>,
        targetId: Long,
    ): ImmutableList<CommentThreadUi> = threads.mapNotNull { thread ->
        when {
            thread.comment.commentId == targetId -> null
            thread.replies.any { it.commentId == targetId } -> {
                val updatedReplies = thread.replies.filterNot { it.commentId == targetId }.toImmutableList()
                val updatedReplyCount = (thread.comment.replyCount - 1).coerceAtLeast(updatedReplies.size)
                thread.copy(
                    comment = thread.comment.copy(replyCount = updatedReplyCount),
                    replies = updatedReplies,
                    repliesExpanded = if (updatedReplies.isEmpty()) false else thread.repliesExpanded,
                )
            }
            else -> thread
        }
    }.toImmutableList()

    fun sortClientSide(list: List<CommentItem>, sort: CommentSort): List<CommentItem> = when (sort) {
        CommentSort.TOP -> list.sortedWith(
            compareByDescending<CommentItem> { it.pinned }
                .thenByDescending { it.voteScore }
                .thenByDescending { it.timestamp },
        )
        CommentSort.CONTROVERSIAL -> list.sortedWith(
            compareByDescending<CommentItem> { it.pinned }
                .thenByDescending { minOf(it.upvotes, it.downvotes) }
                .thenByDescending { it.upvotes + it.downvotes },
        )
        CommentSort.NEWEST -> list.sortedWith(
            compareByDescending<CommentItem> { it.pinned }
                .thenByDescending { it.timestamp },
        )
        CommentSort.OLDEST -> list.sortedWith(
            compareByDescending<CommentItem> { it.pinned }
                .thenBy { it.timestamp },
        )
    }

    fun buildFinalContent(rawText: String, attachments: List<CommentAttachment>): String {
        val text = rawText.trim()
        val imageLines = attachments.mapNotNull { att ->
            att.uploadedUrl?.let { url -> "![${att.markdownAlt}]($url)" }
        }
        return when {
            text.isNotEmpty() && imageLines.isNotEmpty() -> "$text\n\n${imageLines.joinToString("\n")}"
            imageLines.isNotEmpty() -> imageLines.joinToString("\n")
            else -> text
        }
    }

    fun extractEpisodeTag(content: String): Int? {
        return EP_TAG_REGEX.find(content)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun appendReply(
        threads: ImmutableList<CommentThreadUi>,
        parentId: Long,
        reply: CommentItem,
    ): ImmutableList<CommentThreadUi> = threads.map { thread ->
        if (thread.comment.commentId == parentId) {
            val updatedReplies = (thread.replies + reply).distinctBy { it.commentId }.toImmutableList()
            thread.copy(
                comment = thread.comment.copy(replyCount = maxOf(thread.comment.replyCount + 1, updatedReplies.size)),
                replies = updatedReplies,
                repliesExpanded = true,
            )
        } else {
            thread
        }
    }.toImmutableList()

    fun replaceOptimisticComment(
        threads: ImmutableList<CommentThreadUi>,
        tempId: Long,
        confirmed: CommentItem,
    ): ImmutableList<CommentThreadUi> = threads.map { thread ->
        when {
            thread.comment.commentId == tempId -> thread.copy(comment = confirmed)
            thread.replies.any { it.commentId == tempId } -> thread.copy(
                replies = thread.replies
                    .map { reply -> if (reply.commentId == tempId) confirmed else reply }
                    .distinctBy { it.commentId }
                    .toImmutableList(),
            )
            else -> thread
        }
    }.toImmutableList()

    fun removeOptimisticComment(
        threads: ImmutableList<CommentThreadUi>,
        tempId: Long,
    ): ImmutableList<CommentThreadUi> = threads.mapNotNull { thread ->
        when {
            thread.comment.commentId == tempId -> null
            thread.replies.any { it.commentId == tempId } -> {
                val updatedReplies = thread.replies.filterNot { it.commentId == tempId }.toImmutableList()
                val updatedReplyCount = (thread.comment.replyCount - 1).coerceAtLeast(0)
                thread.copy(
                    comment = thread.comment.copy(replyCount = updatedReplyCount),
                    replies = updatedReplies,
                    repliesExpanded = if (updatedReplies.isEmpty()) false else thread.repliesExpanded,
                )
            }
            else -> thread
        }
    }.toImmutableList()

    fun reconcileIdentityVotes(
        threads: ImmutableList<CommentThreadUi>,
        identity: CommentumIdentity?,
    ): ImmutableList<CommentThreadUi> {
        if (identity == null) return threads
        return threads.map { thread ->
            val updatedParent = thread.comment.copy(
                userVoteType = CommentItem.resolveUserVote(
                    userVotes = thread.comment.userVotes,
                    commentClientType = thread.comment.clientType,
                    identity = identity,
                ),
            )
            val updatedReplies = thread.replies.map { reply ->
                reply.copy(
                    userVoteType = CommentItem.resolveUserVote(
                        userVotes = reply.userVotes,
                        commentClientType = reply.clientType,
                        identity = identity,
                    ),
                )
            }.toImmutableList()
            thread.copy(comment = updatedParent, replies = updatedReplies)
        }.toImmutableList()
    }
}
