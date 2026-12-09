package mihon.feature.anilistcomments

import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val MIN_ANILIST_THREAD_BODY_LENGTH = 10

class AniListCommentsModelsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `organic thread formula normalizes all-caps titles with zero brand or id markers`() {
        val normal = HikaruThreadFormula.buildThreadTitle("Solo Leveling")
        assertEquals("Solo Leveling - General Discussion", normal)
        assertFalse(normal.contains("Hikaru", ignoreCase = true))
        assertFalse(normal.contains("光"))

        val allCaps = HikaruThreadFormula.buildThreadTitle("SAKAMOTO DAYS")
        assertEquals("Sakamoto Days - General Discussion", allCaps)
    }

    @Test
    fun `pickCanonicalThread selects unlocked exact organic thread over episode news and legacy`() {
        val media = AniListMatchedMedia(
            mediaId = 151807,
            titleUserPreferred = "Ore dake Level Up na Ken",
            titleEnglish = "Solo Leveling",
            titleRomaji = "Ore dake Level Up na Ken",
            coverUrl = null,
            episodes = 12,
        )
        val lockedExact = sampleThread(id = 100, title = "Solo Leveling - General Discussion", isLocked = true)
        val unlockedExact = sampleThread(id = 200, title = "Solo Leveling - General Discussion", isLocked = false)
        val unlockedLegacy = sampleThread(id = 150, title = "Solo Leveling | 光 Hikaru 151807", isLocked = false)
        val episodeThread = sampleThread(id = 50, title = "[Spoilers] Solo Leveling - Episode 1 Discussion", isLocked = false)
        val newsThread = sampleThread(id = 40, title = "Solo Leveling anime announced", isLocked = false)

        val picked = HikaruThreadFormula.pickCanonicalThread(
            candidates = listOf(episodeThread, newsThread, lockedExact, unlockedLegacy, unlockedExact),
            media = media,
        )
        assertEquals(200, picked?.id)

        // Falls back to surviving legacy thread if no organic thread exists yet
        val legacyPicked = HikaruThreadFormula.pickCanonicalThread(
            candidates = listOf(episodeThread, newsThread, unlockedLegacy),
            media = media,
        )
        assertEquals(150, legacyPicked?.id)

        // Never hijacks episode or news threads as general discussion
        val nonePicked = HikaruThreadFormula.pickCanonicalThread(
            candidates = listOf(episodeThread, newsThread),
            media = media,
        )
        assertNull(nonePicked)
    }

    @Test
    fun `thread creation rate limiter enforces per-user cooldown and rolling hourly cap`() {
        val now = 10_000_000L
        assertTrue(ThreadCreationRateLimiter.evaluate(emptyList(), now) is ThreadCreationGateResult.Allowed)

        // Created 30s ago -> blocked for remaining 90s
        val tooSoon = ThreadCreationRateLimiter.evaluate(listOf(now - 30_000L), now)
        assertTrue(tooSoon is ThreadCreationGateResult.RateLimited)
        assertEquals(90L, (tooSoon as ThreadCreationGateResult.RateLimited).retryAfterSeconds)

        // Created 125s ago -> allowed again
        assertTrue(
            ThreadCreationRateLimiter.evaluate(listOf(now - 125_000L), now) is ThreadCreationGateResult.Allowed,
        )

        // 5 threads created in the last 40 minutes -> hourly cap reached
        val fiveInHour = listOf(
            now - 2_400_000L,
            now - 1_800_000L,
            now - 1_200_000L,
            now - 600_000L,
            now - 200_000L,
        )
        assertTrue(
            ThreadCreationRateLimiter.evaluate(fiveInHour, now) is ThreadCreationGateResult.RateLimited,
        )
    }

    @Test
    fun `media matcher deterministically scores exact title regardless of api order`() {
        val sequel = AniListMatchedMedia(
            mediaId = 176496,
            titleUserPreferred = "Solo Leveling Season 2",
            titleEnglish = "Solo Leveling Season 2 -Arise from the Shadow-",
            titleRomaji = "Ore dake Level Up na Ken Season 2",
            coverUrl = null,
            episodes = 13,
        )
        val original = AniListMatchedMedia(
            mediaId = 151807,
            titleUserPreferred = "Ore dake Level Up na Ken",
            titleEnglish = "Solo Leveling",
            titleRomaji = "Ore dake Level Up na Ken",
            coverUrl = null,
            episodes = 12,
        )

        val matched = AniListMediaMatcher.selectBestMedia("Solo Leveling", listOf(sequel, original))
        assertEquals(151807, matched?.mediaId)
    }

    @Test
    fun `organic thread formula trims overly long titles while preserving general discussion suffix`() {
        val veryLongTitle = "Ab".repeat(100)
        val built = HikaruThreadFormula.buildThreadTitle(veryLongTitle)
        assertTrue(built.endsWith(" - General Discussion"))
        assertTrue(built.length <= 120)
    }

    @Test
    fun `comment content parser encodes and extracts episode tags cleanly`() {
        val formatted = CommentContentParser.formatCommentForPost("Incredible animation!", 2)
        assertEquals("[Ep 2] Incredible animation!", formatted)

        val (ep, body) = CommentContentParser.extractEpisodeTagAndBody(formatted)
        assertEquals(2, ep)
        assertEquals("Incredible animation!", body)

        val (noEp, plain) = CommentContentParser.extractEpisodeTagAndBody("Just hyped for this show")
        assertNull(noEp)
        assertEquals("Just hyped for this show", plain)
    }

    @Test
    fun `comment content parser parses spoilers images gifs mentions and profanity`() {
        val input = "Hey @Yappatron check ~!secret ending!~ img220(https://cdn.otakugifs.xyz/gifs/laugh/a.gif)"
        val segments = CommentContentParser.parseSegments(input)
        assertEquals(3, segments.size)
        assertTrue(segments[0] is CommentSegment.Text)
        assertEquals(CommentSegment.Spoiler("secret ending"), segments[1])
        assertEquals(
            CommentSegment.MediaImage("https://cdn.otakugifs.xyz/gifs/laugh/a.gif", isGif = true),
            segments[2],
        )

        val mentionRanges = CommentContentParser.findMentionRanges("Shoutout to @Blockyzz and @Ze68!")
        assertEquals(2, mentionRanges.size)

        val masked = CommentContentParser.maskStrongProfanity("that fight was fucking crazy")
        assertFalse(masked.contains("fucking", ignoreCase = true))
        assertTrue(masked.contains("f•••••g"))
    }

    @Test
    fun `filter and sort respects sort modes episode filters search and hidden comments`() {
        val c1 = sampleComment(id = 1, body = "great ep", episodeTag = 1, likes = 5, createdAt = 100L)
        val c2 = sampleComment(id = 2, body = "mid ep", episodeTag = 2, likes = 1, disliked = true, createdAt = 200L)
        val c3 = sampleComment(id = 3, body = "amazing ep", episodeTag = 2, likes = 10, createdAt = 150L)

        val top = CommentContentParser.applyFilterAndSort(
            comments = listOf(c1, c2, c3),
            filter = CommentFilterState(sortMode = CommentSortMode.TOP),
            hiddenIds = emptySet(),
        )
        assertEquals(listOf(3, 1, 2), top.map { it.id })

        val lowest = CommentContentParser.applyFilterAndSort(
            comments = listOf(c1, c2, c3),
            filter = CommentFilterState(sortMode = CommentSortMode.LOWEST),
            hiddenIds = emptySet(),
        )
        assertEquals(listOf(2, 1, 3), lowest.map { it.id })

        val ep2Only = CommentContentParser.applyFilterAndSort(
            comments = listOf(c1, c2, c3),
            filter = CommentFilterState(
                sortMode = CommentSortMode.NEWEST,
                selectedEpisodes = persistentSetOf(2),
            ),
            hiddenIds = setOf(2),
        )
        assertEquals(listOf(3), ep2Only.map { it.id })
    }

    @Test
    fun `json parser parses nested childComments and drops blocked users`() {
        val payload = """
            {
              "pageInfo": { "total": 2, "perPage": 25, "currentPage": 1, "lastPage": 1, "hasNextPage": false },
              "threadComments": [
                {
                  "id": 101,
                  "threadId": 70778,
                  "comment": "[Ep 4] Peak episode!",
                  "likeCount": 12,
                  "isLiked": false,
                  "createdAt": 1730000000,
                  "updatedAt": 1730000000,
                  "siteUrl": "https://anilist.co/forum/thread/70778/comment/101",
                  "user": { "id": 55, "isBlocked": false, "name": "SungJinWoo", "avatar": { "large": "https://img/a.png" } },
                  "childComments": [
                    {
                      "id": 102,
                      "threadId": 70778,
                      "comment": "@SungJinWoo totally agree!",
                      "likeCount": 3,
                      "isLiked": true,
                      "createdAt": 1730000100,
                      "updatedAt": 1730000100,
                      "user": { "id": 56, "isBlocked": false, "name": "ChaHaeIn", "avatar": { "large": "https://img/b.png" } }
                    },
                    {
                      "id": 103,
                      "threadId": 70778,
                      "comment": "blocked reply",
                      "likeCount": 0,
                      "isLiked": false,
                      "createdAt": 1730000200,
                      "updatedAt": 1730000200,
                      "user": { "id": 57, "isBlocked": true, "name": "BlockedUser" }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val page = AniListCommentsJsonParser.parseCommentsPage(
            pageObj = json.parseToJsonElement(payload).jsonObject,
            threadId = 70778,
            dislikedIds = setOf(101),
        )
        assertEquals(1, page.items.size)
        val root = page.items.first()
        assertEquals(4, root.episodeTag)
        assertEquals("Peak episode!", root.displayBody)
        assertTrue(root.votes.isDisliked)
        assertEquals(1, root.votes.dislikeCount)
        assertEquals(1, root.childComments.size)
        assertEquals("ChaHaeIn", root.childComments.first().author.name)
    }

    @Test
    fun `cached thread snapshot preserves thread comments and nested replies across restarts`() {
        val thread = sampleThread(id = 777, title = "Solo Leveling | 光 Hikaru 151807", isLocked = false)
        val reply = sampleComment(id = 2, body = "Reply message", episodeTag = null, likes = 2, createdAt = 200L)
        val root = sampleComment(
            id = 1,
            body = "[Ep 1] Persistent comment",
            episodeTag = 1,
            likes = 9,
            createdAt = 100L,
        ).copy(rawBody = "[Ep 1] Persistent comment", childComments = persistentListOf(reply))

        val snapshot = CachedThreadSnapshot(
            thread = CachedThreadMetadata.fromModel(thread),
            comments = listOf(CachedCommentEntry.fromModel(root)),
            totalCount = 2,
            cachedAtEpochMs = 1730000000000L,
        )
        val encoded = json.encodeToString(snapshot)
        val decoded = json.decodeFromString<CachedThreadSnapshot>(encoded)

        val restoredThread = decoded.toThread()
        val restoredComments = decoded.toComments(dislikedIds = setOf(2))
        assertEquals(777, restoredThread.id)
        assertEquals(1, restoredComments.size)
        assertEquals(1, restoredComments.first().episodeTag)
        assertEquals("Persistent comment", restoredComments.first().displayBody)
        assertEquals(1, restoredComments.first().childComments.size)
        assertTrue(restoredComments.first().childComments.first().votes.isDisliked)
    }


    @Test
    fun `comment submission validator rejects punctuation-only text and accepts meaningful content`() {
        assertFalse(CommentContentParser.isValidCommentSubmission(""))
        assertFalse(CommentContentParser.isValidCommentSubmission("   "))
        assertFalse(CommentContentParser.isValidCommentSubmission("."))
        assertFalse(CommentContentParser.isValidCommentSubmission("...!?"))
        assertTrue(CommentContentParser.isValidCommentSubmission("Peak episode"))
        assertTrue(CommentContentParser.isValidCommentSubmission("神回"))
        assertTrue(CommentContentParser.isValidCommentSubmission("img220(https://cdn.otakugifs.xyz/gifs/laugh/a.gif)"))
    }

    @Test
    fun `initial thread body is organic, meets AniList min length, and hides brand or raw id`() {
        val body = HikaruThreadFormula.buildInitialThreadBody("SAKAMOTO DAYS", 177709)
        assertTrue(body.length >= MIN_ANILIST_THREAD_BODY_LENGTH)
        assertTrue(body.contains("Sakamoto Days"))
        assertFalse(body.contains("177709"))
        assertFalse(body.contains("Hikaru", ignoreCase = true))
        assertFalse(body.contains("created via", ignoreCase = true))
    }

    private fun sampleThread(
        id: Int,
        title: String,
        isLocked: Boolean,
        mediaIds: List<Int> = listOf(151807),
    ): AniListForumThread = AniListForumThread(
        id = id,
        title = title,
        body = "Thread body",
        stats = AniListThreadStats(
            replyCount = 0,
            viewCount = 1,
            likeCount = 0,
            isLiked = false,
            isLocked = isLocked,
            isSticky = false,
        ),
        createdAt = 1000L,
        repliedAt = null,
        siteUrl = null,
        author = AniListCommentAuthor(id = 1, name = "HikaruUser", avatarUrl = null),
        mediaCategoryIds = persistentListOf<Int>().builder().apply { addAll(mediaIds) }.build(),
    )

    private fun sampleComment(
        id: Int,
        body: String,
        episodeTag: Int?,
        likes: Int,
        disliked: Boolean = false,
        createdAt: Long,
    ): AniListThreadComment = AniListThreadComment(
        id = id,
        threadId = 70778,
        rawBody = body,
        displayBody = body,
        episodeTag = episodeTag,
        votes = AniListCommentVotes(
            likeCount = likes,
            isLiked = false,
            isDisliked = disliked,
            dislikeCount = if (disliked) 1 else 0,
        ),
        meta = AniListCommentMeta(
            createdAt = createdAt,
            updatedAt = createdAt,
            siteUrl = null,
        ),
        author = AniListCommentAuthor(id = id, name = "User$id", avatarUrl = null),
    )
}
