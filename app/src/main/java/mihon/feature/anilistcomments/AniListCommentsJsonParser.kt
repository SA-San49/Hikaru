package mihon.feature.anilistcomments

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Pure JSON parser for AniList GraphQL forum responses (Viewer, Media, Thread, ThreadComment,
 * and nested recursive `childComments`). Kept framework-free for fast unit testing.
 */
object AniListCommentsJsonParser {
    private const val MAX_NESTING_DEPTH = 6

    fun parseViewer(obj: JsonObject?): AniListViewerProfile? {
        if (obj == null) return null
        val id = obj.intValue("id") ?: return null
        val name = obj.stringValue("name").orEmpty()
        if (name.isBlank()) return null
        val avatar = obj.objValue("avatar")
        val avatarUrl = avatar?.stringValue("large") ?: avatar?.stringValue("medium")
        return AniListViewerProfile(id = id, name = name, avatarUrl = avatarUrl)
    }

    fun parseMedia(obj: JsonObject?): AniListMatchedMedia? {
        if (obj == null) return null
        val id = obj.intValue("id") ?: return null
        val titleObj = obj.objValue("title")
        val userPreferred = titleObj?.stringValue("userPreferred").orEmpty()
        val english = titleObj?.stringValue("english")
        val romaji = titleObj?.stringValue("romaji")
        val coverObj = obj.objValue("coverImage")
        val coverUrl = coverObj?.stringValue("large") ?: coverObj?.stringValue("medium")
        val episodes = obj.intValue("episodes")
        return AniListMatchedMedia(
            mediaId = id,
            titleUserPreferred = userPreferred.ifBlank { english ?: romaji ?: "AniList #$id" },
            titleEnglish = english,
            titleRomaji = romaji,
            coverUrl = coverUrl,
            episodes = episodes,
        )
    }

    fun parseThread(obj: JsonObject?): AniListForumThread? {
        if (obj == null) return null
        val id = obj.intValue("id") ?: return null
        val title = obj.stringValue("title").orEmpty()
        if (title.isBlank()) return null
        val userObj = obj.objValue("user")
        val author = parseAuthor(userObj)
        val mediaIds = obj.arrayValue("mediaCategories")
            ?.mapNotNull { element -> (element as? JsonObject)?.intValue("id") }
            ?.toImmutableList()
            ?: persistentListOf()
        val stats = AniListThreadStats(
            replyCount = obj.intValue("replyCount") ?: 0,
            viewCount = obj.intValue("viewCount") ?: 0,
            likeCount = obj.intValue("likeCount") ?: 0,
            isLiked = obj.boolValue("isLiked") ?: false,
            isLocked = obj.boolValue("isLocked") ?: false,
            isSticky = obj.boolValue("isSticky") ?: false,
        )
        return AniListForumThread(
            id = id,
            title = title,
            body = obj.stringValue("body"),
            stats = stats,
            createdAt = obj.longValue("createdAt") ?: 0L,
            repliedAt = obj.longValue("repliedAt"),
            siteUrl = obj.stringValue("siteUrl"),
            author = author,
            mediaCategoryIds = mediaIds,
        )
    }

    fun parseThreadsPage(pageObj: JsonObject?): PaginatedThreads {
        val pageInfo = pageObj?.objValue("pageInfo")
        val currentPage = pageInfo?.intValue("currentPage") ?: 1
        val hasNextPage = pageInfo?.boolValue("hasNextPage") ?: false
        val threadsArray = pageObj?.arrayValue("threads")
        val items = threadsArray
            ?.mapNotNull { element -> parseThread(element as? JsonObject) }
            ?.toImmutableList()
            ?: persistentListOf()
        return PaginatedThreads(
            items = items,
            currentPage = currentPage,
            hasNextPage = hasNextPage,
        )
    }

    fun parseCommentsPage(
        pageObj: JsonObject?,
        threadId: Int,
        dislikedIds: Set<Int>,
    ): PaginatedComments {
        val pageInfo = pageObj?.objValue("pageInfo")
        val currentPage = pageInfo?.intValue("currentPage") ?: 1
        val lastPage = (pageInfo?.intValue("lastPage") ?: 1).coerceAtLeast(1)
        val hasNextPage = pageInfo?.boolValue("hasNextPage") ?: false
        val total = pageInfo?.intValue("total") ?: 0
        val commentsArray = pageObj?.arrayValue("threadComments")
        val items = commentsArray
            ?.mapNotNull { element ->
                parseComment(
                    obj = element as? JsonObject,
                    threadId = threadId,
                    dislikedIds = dislikedIds,
                    depth = 0,
                )
            }
            ?.toImmutableList()
            ?: persistentListOf()
        return PaginatedComments(
            items = items,
            currentPage = currentPage,
            lastPage = lastPage,
            hasNextPage = hasNextPage,
            total = total,
        )
    }

    fun parseComment(
        obj: JsonObject?,
        threadId: Int,
        dislikedIds: Set<Int>,
        depth: Int = 0,
    ): AniListThreadComment? {
        if (obj == null || depth > MAX_NESTING_DEPTH) return null
        val id = obj.intValue("id") ?: return null
        val userObj = obj.objValue("user")
        if (userObj?.boolValue("isBlocked") == true) return null

        val rawBody = obj.stringValue("comment").orEmpty()
        val (episodeTag, displayBody) = CommentContentParser.extractEpisodeTagAndBody(rawBody)
        val isLiked = obj.boolValue("isLiked") ?: false
        val isDisliked = !isLiked && id in dislikedIds
        val children = parseChildComments(
            element = obj["childComments"],
            threadId = threadId,
            dislikedIds = dislikedIds,
            depth = depth + 1,
        )
        return AniListThreadComment(
            id = id,
            threadId = obj.intValue("threadId") ?: threadId,
            rawBody = rawBody,
            displayBody = displayBody,
            episodeTag = episodeTag,
            votes = AniListCommentVotes(
                likeCount = obj.intValue("likeCount") ?: 0,
                isLiked = isLiked,
                isDisliked = isDisliked,
                dislikeCount = if (isDisliked) 1 else 0,
            ),
            meta = AniListCommentMeta(
                createdAt = obj.longValue("createdAt") ?: 0L,
                updatedAt = obj.longValue("updatedAt") ?: 0L,
                siteUrl = obj.stringValue("siteUrl"),
            ),
            author = parseAuthor(userObj),
            childComments = children,
        )
    }

    private fun parseChildComments(
        element: JsonElement?,
        threadId: Int,
        dislikedIds: Set<Int>,
        depth: Int,
    ): ImmutableList<AniListThreadComment> {
        if (element == null || element is JsonNull || depth > MAX_NESTING_DEPTH) {
            return persistentListOf()
        }
        val array = element as? JsonArray ?: return persistentListOf()
        return array.mapNotNull { child ->
            parseComment(
                obj = child as? JsonObject,
                threadId = threadId,
                dislikedIds = dislikedIds,
                depth = depth,
            )
        }.toImmutableList()
    }

    private fun parseAuthor(userObj: JsonObject?): AniListCommentAuthor {
        val avatarObj = userObj?.objValue("avatar")
        val avatarUrl = avatarObj?.stringValue("large") ?: avatarObj?.stringValue("medium")
        return AniListCommentAuthor(
            id = userObj?.intValue("id") ?: 0,
            name = userObj?.stringValue("name")?.takeIf { it.isNotBlank() } ?: "AniList User",
            avatarUrl = avatarUrl,
        )
    }

    private fun JsonObject.stringValue(key: String): String? =
        (this[key]?.takeIf { it !is JsonNull })?.jsonPrimitive?.contentOrNull

    private fun JsonObject.intValue(key: String): Int? =
        (this[key]?.takeIf { it !is JsonNull })?.jsonPrimitive?.intOrNull

    private fun JsonObject.longValue(key: String): Long? =
        (this[key]?.takeIf { it !is JsonNull })?.jsonPrimitive?.longOrNull

    private fun JsonObject.boolValue(key: String): Boolean? =
        (this[key]?.takeIf { it !is JsonNull })?.jsonPrimitive?.booleanOrNull

    private fun JsonObject.objValue(key: String): JsonObject? =
        this[key] as? JsonObject

    private fun JsonObject.arrayValue(key: String): JsonArray? =
        this[key]?.takeIf { it !is JsonNull }?.jsonArray
}
