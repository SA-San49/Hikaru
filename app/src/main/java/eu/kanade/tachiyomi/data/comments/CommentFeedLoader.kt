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
    val lastFetchedPage: Int = 1,
)

/**
 * Fetches comment pages from Commentum v2 (`GET /media`) via [CommentsRepository].
 *
 * When episode filters are active, scans up to [MAX_EPISODE_SCAN_PAGES] pages using the max
 * server page size so matching episode comments on deeper pages are still surfaced immediately.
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
        if (episodes.isEmpty()) {
            val res = fetchCommentsOrNullOnNotFound(
                mediaId = mediaId,
                page = page,
                limit = CommentsPage.DEFAULT_PAGE_LIMIT,
                sort = filter.sort,
            ) ?: return emptyPageResult(page)
            if (res.comments.isEmpty()) {
                return CommentPageFetchResult(
                    comments = emptyList(),
                    totalPages = res.totalPages.coerceAtLeast(page),
                    hasMore = false,
                    totalCount = res.mediaCommentCount,
                    lastFetchedPage = page,
                )
            }
            val resolvedTotalPages = res.totalPages.coerceAtLeast(page)
            return CommentPageFetchResult(
                comments = res.comments,
                totalPages = resolvedTotalPages,
                hasMore = page < resolvedTotalPages,
                totalCount = res.mediaCommentCount,
                lastFetchedPage = page,
            )
        }

        val allowed = episodes.toHashSet()
        val matched = mutableListOf<CommentItem>()
        var currentPage = page
        var lastFetched = page
        var resolvedTotalPages = page
        var mediaTotalCount = 0
        var pagesScanned = 0

        while (pagesScanned < MAX_EPISODE_SCAN_PAGES) {
            val res = fetchCommentsOrNullOnNotFound(
                mediaId = mediaId,
                page = currentPage,
                limit = MAX_FILTER_SCAN_LIMIT,
                sort = filter.sort,
            ) ?: return emptyPageResult(currentPage)

            lastFetched = currentPage
            resolvedTotalPages = res.totalPages.coerceAtLeast(currentPage)
            mediaTotalCount = res.mediaCommentCount
            pagesScanned++

            if (res.comments.isEmpty()) {
                return CommentPageFetchResult(
                    comments = matched,
                    totalPages = resolvedTotalPages,
                    hasMore = false,
                    totalCount = mediaTotalCount,
                    lastFetchedPage = lastFetched,
                )
            }

            matched += res.comments.filter { comment ->
                val resolvedTag = comment.tag ?: CommentThreadMutations.extractEpisodeTag(comment.content)
                resolvedTag != null && resolvedTag in allowed
            }

            if (matched.isNotEmpty() || currentPage >= resolvedTotalPages) {
                break
            }
            currentPage++
        }

        return CommentPageFetchResult(
            comments = CommentThreadMutations.sortClientSide(matched, filter.sort),
            totalPages = resolvedTotalPages,
            hasMore = lastFetched < resolvedTotalPages,
            totalCount = mediaTotalCount,
            lastFetchedPage = lastFetched,
        )
    }

    private fun emptyPageResult(page: Int) = CommentPageFetchResult(
        comments = emptyList(),
        totalPages = page,
        hasMore = false,
        totalCount = 0,
        lastFetchedPage = page,
    )

    private suspend fun fetchCommentsOrNullOnNotFound(
        mediaId: Long,
        page: Int,
        limit: Int,
        sort: CommentSort,
    ): CommentsPage? {
        return runCatching {
            repository.getMediaComments(
                mediaId = mediaId,
                page = page,
                limit = limit,
                sort = sort,
            )
        }.getOrElse { err ->
            if (err is CommentumApiException && err.isNotFound) null else throw err
        }
    }

    companion object {
        private const val MAX_FILTER_SCAN_LIMIT = 50
        private const val MAX_EPISODE_SCAN_PAGES = 5
    }
}
