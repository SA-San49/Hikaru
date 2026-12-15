package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
import eu.kanade.tachiyomi.data.comments.model.CommentEpisodeOption
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentReportReason
import eu.kanade.tachiyomi.data.comments.model.CommentSort
import eu.kanade.tachiyomi.data.comments.model.CommentsPage
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumProvider
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import eu.kanade.tachiyomi.data.comments.model.CommentumRoleState
import eu.kanade.tachiyomi.data.comments.model.ResolvedCommentMedia
import eu.kanade.tachiyomi.data.comments.model.VoteResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.anime.model.Anime

class CommentsSessionControllerTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
        isLenient = true
    }

    private val testAnime = Anime.create().copy(id = 7L, title = "Frieren")
    private val resolvedMedia = ResolvedCommentMedia(mediaId = 154587L, title = "Frieren")
    private val verifiedIdentity = CommentumIdentity(
        provider = CommentumProvider.ANILIST,
        userId = "100",
        username = "HikaruUser",
        role = CommentumRole.MODERATOR,
        sessionFingerprint = "al:100:tok",
    )

    private fun createController(
        scope: TestScope,
        repository: CommentsRepository,
        acceptRules: Boolean = true,
    ): CommentsSessionController {
        val prefs = CommentsPreferences(InMemoryPreferenceStore(), json)
        if (acceptRules) prefs.markRulesAccepted()
        val mediaResolver = mockk<CommentMediaResolver>(relaxed = true)
        coEvery { mediaResolver.resolve(any(), any()) } returns resolvedMedia
        val imageUploader = mockk<CommentImageUploader>(relaxed = true)
        val gifClient = mockk<KlipyGifClient>(relaxed = true)
        return CommentsSessionController(
            scope = scope,
            repository = repository,
            prefs = prefs,
            mediaResolver = mediaResolver,
            imageUploader = imageUploader,
            klipyGifClient = gifClient,
        )
    }

    @Test
    fun `signed out user requires AniList login and does not load comments`() = runTest {
        val repo = mockk<CommentsRepository>(relaxed = true)
        every { repo.hasAnyLoggedInProvider() } returns false
        every { repo.availableProviders() } returns emptyList()

        val controller = createController(this, repo, acceptRules = true)
        controller.open(testAnime, emptyList(), emptyList(), currentEpisode = 1)
        advanceUntilIdle()

        val st = controller.state.value
        assertEquals(CommentAuthStep.NEEDS_ANILIST_LOGIN, st.authStep)
        assertTrue(st.threads.isEmpty())
        assertTrue(st.announcements.isEmpty())
        coVerify(exactly = 0) { repo.getMediaComments(any(), any(), any(), any()) }
    }

    @Test
    fun `logged in user must accept community rules before comments and announcements load`() = runTest {
        val repo = mockk<CommentsRepository>(relaxed = true)
        every { repo.hasAnyLoggedInProvider() } returns true
        every { repo.availableProviders() } returns listOf(CommentumProvider.ANILIST)
        coEvery { repo.refreshRole(any()) } returns CommentumRoleState.Verified(verifiedIdentity)
        coEvery { repo.getPublishedAnnouncements(any()) } returns listOf(
            CommentAnnouncement(
                id = 5L,
                title = "Welcome",
                shortDescription = "Read rules",
                status = "published",
            ),
        )
        coEvery {
            repo.getMediaComments(154587L, page = 1, limit = 20, sort = CommentSort.NEWEST)
        } returns CommentsPage(
            comments = listOf(CommentItem(commentId = 1L, username = "Reader", content = "Unlocked")),
            page = 1,
            total = 1,
            totalPages = 1,
            mediaCommentCount = 1,
        )

        val controller = createController(this, repo, acceptRules = false)
        controller.open(testAnime, emptyList(), emptyList(), currentEpisode = 1)
        advanceUntilIdle()

        assertEquals(CommentAuthStep.NEEDS_RULES_ACCEPTANCE, controller.state.value.authStep)
        assertTrue(controller.state.value.threads.isEmpty())
        coVerify(exactly = 0) { repo.getMediaComments(any(), any(), any(), any()) }

        controller.acceptRules()
        advanceUntilIdle()

        val ready = controller.state.value
        assertEquals(CommentAuthStep.READY, ready.authStep)
        assertEquals(1, ready.announcements.size)
        assertEquals(1, ready.threads.size)
        assertEquals("Unlocked", ready.threads.single().comment.content)
        assertFalse(ready.isLoadingFeed)
    }

    @Test
    fun `optimistic comment post reconciles on success and rolls back on failure`() = runTest {
        val repo = mockk<CommentsRepository>(relaxed = true)
        every { repo.hasAnyLoggedInProvider() } returns true
        every { repo.availableProviders() } returns listOf(CommentumProvider.ANILIST)
        coEvery { repo.refreshRole(any()) } returns CommentumRoleState.Verified(verifiedIdentity)
        coEvery {
            repo.getMediaComments(154587L, page = 1, limit = 20, sort = CommentSort.NEWEST)
        } returns CommentsPage(comments = emptyList(), page = 1, total = 0, totalPages = 1)

        val gate = CompletableDeferred<CommentItem>()
        coEvery { repo.createComment(resolvedMedia, "Awesome!", null, 3) } coAnswers { gate.await() }

        val controller = createController(this, repo)
        controller.open(
            testAnime,
            emptyList(),
            listOf(CommentEpisodeOption(3, "Ep 3", seen = false, episodeId = 3L)),
            currentEpisode = 3,
        )
        advanceUntilIdle()

        controller.setComposerEpisodeTag(3)
        controller.submitComment("Awesome!")
        assertEquals(1, controller.state.value.threads.size)
        assertTrue(controller.state.value.threads.single().comment.commentId < 0L)
        assertTrue(controller.state.value.threads.single().comment.timestamp.isNotBlank())

        gate.completeExceptionally(CommentumApiException(500, "Backend failure"))
        advanceUntilIdle()

        assertTrue(controller.state.value.threads.isEmpty())
        assertEquals("Awesome!", controller.state.value.composerRestoreText)
        assertEquals("Backend failure", controller.state.value.statusMessage)
    }

    @Test
    fun `moderator delete calls mod_delete and pin and lock update thread state`() = runTest {
        val otherComment = CommentItem(
            commentId = 50L,
            clientType = "anilist",
            userId = "999",
            username = "RegularUser",
            userRole = CommentumRole.USER,
            content = "Hello",
        )
        val repo = mockk<CommentsRepository>(relaxed = true)
        every { repo.hasAnyLoggedInProvider() } returns true
        every { repo.availableProviders() } returns listOf(CommentumProvider.ANILIST)
        coEvery { repo.refreshRole(any()) } returns CommentumRoleState.Verified(verifiedIdentity)
        coEvery {
            repo.getMediaComments(154587L, page = 1, limit = 20, sort = CommentSort.NEWEST)
        } returns CommentsPage(comments = listOf(otherComment), page = 1, total = 1, totalPages = 1)
        coEvery { repo.setCommentPinned(50L, true, null) } returns Unit
        coEvery { repo.setThreadLocked(50L, true, null) } returns Unit
        coEvery { repo.deleteComment(50L, asModerator = true) } returns Unit

        val controller = createController(this, repo)
        controller.open(testAnime, emptyList(), emptyList(), currentEpisode = null)
        advanceUntilIdle()

        controller.togglePinComment(otherComment)
        advanceUntilIdle()
        assertTrue(controller.state.value.threads.single().comment.pinned)

        controller.toggleLockThread(otherComment)
        advanceUntilIdle()
        assertTrue(controller.state.value.threads.single().comment.locked)

        controller.deleteComment(50L)
        advanceUntilIdle()
        assertTrue(controller.state.value.threads.isEmpty())
        coVerify { repo.deleteComment(50L, asModerator = true) }
    }

    @Test
    fun `voting and reporting invoke repository with Commentum v2 types`() = runTest {
        val comment = CommentItem(commentId = 88L, userId = "200", username = "Alice", content = "Hi")
        val repo = mockk<CommentsRepository>(relaxed = true)
        every { repo.hasAnyLoggedInProvider() } returns true
        every { repo.availableProviders() } returns listOf(CommentumProvider.ANILIST)
        coEvery { repo.refreshRole(any()) } returns CommentumRoleState.Verified(verifiedIdentity)
        coEvery {
            repo.getMediaComments(154587L, page = 1, limit = 20, sort = CommentSort.NEWEST)
        } returns CommentsPage(comments = listOf(comment), page = 1, total = 1, totalPages = 1)
        coEvery { repo.voteComment(88L, CommentItem.VOTE_UP) } returns VoteResult(1, 1, 0, CommentItem.VOTE_UP)
        coEvery { repo.createReport(88L, CommentReportReason.SPAM, "bot link") } returns Unit

        val controller = createController(this, repo)
        controller.open(testAnime, emptyList(), emptyList(), currentEpisode = null)
        advanceUntilIdle()

        controller.voteComment(88L, CommentItem.VOTE_UP)
        advanceUntilIdle()
        assertEquals(1, controller.state.value.threads.single().comment.upvotes)
        assertEquals(CommentItem.VOTE_UP, controller.state.value.threads.single().comment.userVoteType)

        controller.reportComment(comment, CommentReportReason.SPAM, "bot link")
        advanceUntilIdle()
        coVerify { repo.createReport(88L, CommentReportReason.SPAM, "bot link") }
        assertEquals("Report submitted for moderator review.", controller.state.value.statusMessage)
    }

    @Test
    fun `live announcement sync removes server-deleted items and 404 detail evicts immediately`() = runTest {
        val ann10 = CommentAnnouncement(id = 10L, title = "Old", shortDescription = "Old", status = "published")
        val ann11 = CommentAnnouncement(id = 11L, title = "Live", shortDescription = "Live", status = "published")
        val repo = mockk<CommentsRepository>(relaxed = true)
        every { repo.hasAnyLoggedInProvider() } returns true
        every { repo.availableProviders() } returns listOf(CommentumProvider.ANILIST)
        every { repo.currentDeletedAnnouncementIds() } returns emptySet()
        coEvery { repo.refreshRole(any()) } returns CommentumRoleState.Verified(verifiedIdentity)
        coEvery { repo.getPublishedAnnouncements(includeAuth = true) } returns listOf(ann10, ann11)
        coEvery { repo.getPublishedAnnouncements(includeAuth = false) } returns listOf(ann11)
        coEvery { repo.getPublicAnnouncementDetail(11L) } throws
            CommentumApiException(CommentumApiException.HTTP_NOT_FOUND, "Not found")
        coEvery {
            repo.getMediaComments(154587L, page = 1, limit = 20, sort = CommentSort.NEWEST)
        } returns CommentsPage(comments = emptyList(), page = 1, total = 0, totalPages = 1)

        val controller = createController(this, repo)
        controller.open(testAnime, emptyList(), emptyList(), currentEpisode = null)
        advanceUntilIdle()
        assertEquals(listOf(10L, 11L), controller.state.value.announcements.map { it.id }.sorted())

        controller.syncAnnouncementsSilent()
        advanceUntilIdle()
        assertEquals(listOf(11L), controller.state.value.announcements.map { it.id })

        controller.toggleAnnouncementExpanded(ann11)
        advanceUntilIdle()
        assertTrue(controller.state.value.announcements.isEmpty())
    }

    @Test
    fun `non-unauthorized role refresh error keeps verified user in READY state`() = runTest {
        val repo = mockk<CommentsRepository>(relaxed = true)
        every { repo.hasAnyLoggedInProvider() } returns true
        every { repo.availableProviders() } returns listOf(CommentumProvider.ANILIST)
        every { repo.currentDeletedAnnouncementIds() } returns emptySet()
        coEvery { repo.refreshRole(any()) } returnsMany listOf(
            CommentumRoleState.Verified(verifiedIdentity),
            CommentumRoleState.Error("Server busy", isUnauthorized = false),
        )
        coEvery { repo.getPublishedAnnouncements(any()) } returns emptyList()
        coEvery {
            repo.getMediaComments(154587L, page = 1, limit = 20, sort = CommentSort.NEWEST)
        } returns CommentsPage(comments = emptyList(), page = 1, total = 0, totalPages = 1)

        val controller = createController(this, repo)
        controller.open(testAnime, emptyList(), emptyList(), currentEpisode = null)
        advanceUntilIdle()
        assertEquals(CommentAuthStep.READY, controller.state.value.authStep)
        assertEquals(verifiedIdentity, controller.state.value.currentIdentity)

        controller.syncAuth()
        advanceUntilIdle()
        assertEquals(CommentAuthStep.READY, controller.state.value.authStep)
        assertEquals(verifiedIdentity, controller.state.value.currentIdentity)
    }
}
