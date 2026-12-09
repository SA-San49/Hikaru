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
    fun `hikaru thread formula uses pure ascii queries and enforces exact numeric boundaries`() {
        val title = HikaruThreadFormula.buildThreadTitle("Solo Leveling", 151807)
        assertEquals("Solo Leveling | 光 Hikaru 151807", title)

        val asciiQueries = HikaruThreadFormula.buildAsciiSearchQueries(151807)
        assertEquals(listOf("Hikaru 151807", "151807"), asciiQueries)
        assertTrue(asciiQueries.none { it.contains("光") })

        assertTrue(HikaruThreadFormula.matchesHikaruThread(title, 151807))
        assertTrue(
            HikaruThreadFormula.matchesHikaruThread(
                "Ore dake Level Up na Ken | 光 Hikaru 151807",
                151807,
            ),
        )
        assertTrue(HikaruThreadFormula.matchesHikaruThread("Solo Leveling | Hikaru 151807", 151807))
        assertFalse(HikaruThreadFormula.matchesHikaruThread(title, 1518))
        assertFalse(HikaruThreadFormula.matchesHikaruThread("Solo Leveling | 光 Hikaru 1518070", 151807))
        assertFalse(HikaruThreadFormula.matchesHikaruThread("Solo Leveling | 光 Hikaru 999999", 151807))
    }

    @Test
    fun `pickCanonicalThread deterministically selects oldest unlocked canonical thread`() {
        val lockedOldest = sampleThread(id = 100, title = "Solo Leveling | 光 Hikaru 151807", isLocked = true)
        val unlockedFirst = sampleThread(id = 200, title = "Solo Leveling | 光 Hikaru 151807", isLocked = false)
        val unlockedDuplicate = sampleThread(id = 350, title = "Ore dake Level Up na Ken | 光 Hikaru 151807", isLocked = false)
        val unrelated = sampleThread(id = 50, title = "Episode 1 Discussion", isLocked = false)

        val picked = HikaruThreadFormula.pickCanonicalThread(
            candidates = listOf(unlockedDuplicate, unrelated, lockedOldest, unlockedFirst),
            mediaId = 151807,
        )
        assertEquals(200, picked?.id)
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
    fun `hikaru thread formula trims overly long titles while preserving suffix`() {
        val veryLongTitle = "A".repeat(200)
        val built = HikaruThreadFormula.buildThreadTitle(veryLongTitle, 151807)
        assertTrue(built.endsWith(" | 光 Hikaru 151807"))
        assertTrue(built.length <= 120)
        assertTrue(HikaruThreadFormula.matchesHikaruThread(built, 151807))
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
    fun `initial Hikaru thread body satisfies AniList minimum length without promo boilerplate`() {
        val body = HikaruThreadFormula.buildInitialThreadBody("SAKAMOTO DAYS", 177709)
        assertTrue(body.length >= MIN_ANILIST_THREAD_BODY_LENGTH)
        assertTrue(body.contains("SAKAMOTO DAYS"))
        assertTrue(body.contains("177709"))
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
