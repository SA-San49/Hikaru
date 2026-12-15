package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.CommentFilterState
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentSort
import eu.kanade.tachiyomi.data.comments.model.CommentsPage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CommentFeedLoaderTest {

    private val repository = mockk<CommentsRepository>()
    private val loader = CommentFeedLoader(repository)

    @Test
    fun `empty media returns empty feed cleanly`() = runTest {
        coEvery {
            repository.getMediaComments(10L, page = 1, limit = 20, sort = CommentSort.NEWEST)
        } returns CommentsPage(comments = emptyList(), page = 1, total = 0, totalPages = 1)

        val result = loader.fetchPageWithFilter(10L, page = 1, filter = CommentFilterState())
        assertTrue(result.comments.isEmpty())
        assertFalse(result.hasMore)
        assertEquals(0, result.totalCount)
    }

    @Test
    fun `respects server pagination metadata and sort option`() = runTest {
        val c1 = CommentItem(commentId = 1L, content = "First")
        coEvery {
            repository.getMediaComments(20L, page = 1, limit = 20, sort = CommentSort.TOP)
        } returns CommentsPage(comments = listOf(c1), page = 1, total = 30, totalPages = 2, mediaCommentCount = 30)

        val result = loader.fetchPageWithFilter(
            20L,
            page = 1,
            filter = CommentFilterState(sort = CommentSort.TOP),
        )
        assertEquals(1, result.comments.size)
        assertTrue(result.hasMore)
        assertEquals(2, result.totalPages)
        assertEquals(30, result.totalCount)
    }

    @Test
    fun `client-side episode filtering filters comments by episode tag`() = runTest {
        val ep1 = CommentItem(commentId = 1L, tag = 1, content = "Ep 1")
        val ep2 = CommentItem(commentId = 2L, tag = 2, content = "Ep 2")
        val untagged = CommentItem(commentId = 3L, tag = null, content = "General")
        coEvery {
            repository.getMediaComments(20L, page = 1, limit = 50, sort = CommentSort.NEWEST)
        } returns CommentsPage(comments = listOf(ep1, ep2, untagged), page = 1, total = 3, totalPages = 1)

        val result = loader.fetchPageWithFilter(
            20L,
            page = 1,
            filter = CommentFilterState(selectedEpisodes = persistentListOf(2)),
        )
        assertEquals(listOf(2L), result.comments.map { it.commentId })
        assertFalse(result.hasMore)
    }

    @Test
    fun `episode filtering scans deeper pages when first page has no matching episode`() = runTest {
        val ep1 = CommentItem(commentId = 10L, tag = 1, content = "Ep 1 discussion")
        val ep4Mention = CommentItem(commentId = 20L, tag = null, content = "@ep4 that twist!")
        coEvery {
            repository.getMediaComments(30L, page = 1, limit = 50, sort = CommentSort.NEWEST)
        } returns CommentsPage(comments = listOf(ep1), page = 1, total = 60, totalPages = 2)
        coEvery {
            repository.getMediaComments(30L, page = 2, limit = 50, sort = CommentSort.NEWEST)
        } returns CommentsPage(comments = listOf(ep4Mention), page = 2, total = 60, totalPages = 2)

        val result = loader.fetchPageWithFilter(
            30L,
            page = 1,
            filter = CommentFilterState(selectedEpisodes = persistentListOf(4)),
        )
        assertEquals(listOf(20L), result.comments.map { it.commentId })
        assertEquals(2, result.lastFetchedPage)
        assertFalse(result.hasMore)
    }
}
