package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.CommentFilterState
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentSort
import eu.kanade.tachiyomi.data.comments.model.CommentsPage

internal data class CommentPageFetchResult(
    val comments: List<CommentItem>,
    val totalPages: Int,
    val hasMore: Boolean,
    val totalCount: Int = comments.size,
)

/**
 * Fetches comment pages from Commentum v2 (`GET /media`) via [CommentsRepository].
 *
 * Note: Commentum v2's `GET /media` does not currently expose a server-side episode-tag filter,
 * so episode filtering is applied client-side over `comment.tag` / `comment.tags`.
 */
internal class CommentFeedLoader(
    private val repository: CommentsRepository,
) {
    suspend fun fetchPageWithFilter(
        mediaId: Long,
        page: Int,
        filter: CommentFilterState,
    ): CommentPageFetchResult {
        val episodes = filter.selectedEpisodes
        val res = fetchCommentsOrNullOnNotFound(
            mediaId = mediaId,
            page = page,
            sort = filter.sort,
        ) ?: return CommentPageFetchResult(
            comments = emptyList(),
            totalPages = page,
            hasMore = false,
            totalCount = 0,
        )
        if (res.comments.isEmpty()) {
            return CommentPageFetchResult(
                comments = emptyList(),
                totalPages = res.totalPages.coerceAtLeast(page),
                hasMore = false,
                totalCount = res.mediaCommentCount,
            )
        }
        val filtered = if (episodes.isEmpty()) {
            res.comments
        } else {
            val allowed = episodes.toHashSet()
            res.comments.filter { comment ->
                comment.tag != null && comment.tag in allowed
            }
        }
        val resolvedTotalPages = res.totalPages.coerceAtLeast(page)
        val sorted = if (episodes.isNotEmpty()) {
            CommentThreadMutations.sortClientSide(filtered, filter.sort)
        } else {
            filtered
        }
        return CommentPageFetchResult(
            comments = sorted,
            totalPages = resolvedTotalPages,
            hasMore = page < resolvedTotalPages,
            totalCount = res.mediaCommentCount,
        )
    }

    private suspend fun fetchCommentsOrNullOnNotFound(
        mediaId: Long,
        page: Int,
        sort: CommentSort,
    ): CommentsPage? {
        return runCatching {
            repository.getMediaComments(
                mediaId = mediaId,
                page = page,
                limit = CommentsPage.DEFAULT_PAGE_LIMIT,
                sort = sort,
            )
        }.getOrElse { err ->
            if (err is CommentumApiException && err.isNotFound) null else throw err
        }
    }
}
