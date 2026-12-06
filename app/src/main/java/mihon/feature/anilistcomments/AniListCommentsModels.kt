package mihon.feature.anilistcomments

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class ThreadDiscoveryMode {
    HIKARU,
    FAMOUS_DISCUSSIONS,
    GLOBAL_SEARCH,
}

enum class CommentSortMode {
    TOP,
    NEWEST,
    OLDEST,
    LOWEST,
}

@Immutable
data class AniListViewerProfile(
    val id: Int,
    val name: String,
    val avatarUrl: String?,
)

@Immutable
data class AniListCommentAuthor(
    val id: Int,
    val name: String,
    val avatarUrl: String?,
)

@Immutable
data class AniListMatchedMedia(
    val mediaId: Int,
    val titleUserPreferred: String,
    val titleEnglish: String?,
    val titleRomaji: String?,
    val coverUrl: String?,
    val episodes: Int?,
) {
    val bestTitle: String
        get() = titleEnglish?.takeIf { it.isNotBlank() }
            ?: titleUserPreferred.takeIf { it.isNotBlank() }
            ?: titleRomaji.orEmpty()
}

@Immutable
data class AniListThreadStats(
    val replyCount: Int,
    val viewCount: Int,
    val likeCount: Int,
    val isLiked: Boolean,
    val isLocked: Boolean,
    val isSticky: Boolean,
)

@Immutable
data class AniListForumThread(
    val id: Int,
    val title: String,
    val body: String?,
    val stats: AniListThreadStats,
    val createdAt: Long,
    val repliedAt: Long?,
    val siteUrl: String?,
    val author: AniListCommentAuthor,
)

@Immutable
data class AniListCommentVotes(
    val likeCount: Int,
    val isLiked: Boolean,
    val isDisliked: Boolean,
    val dislikeCount: Int,
) {
    val netScore: Int
        get() = likeCount - dislikeCount
}

@Immutable
data class AniListCommentMeta(
    val createdAt: Long,
    val updatedAt: Long,
    val siteUrl: String?,
)

@Immutable
data class AniListThreadComment(
    val id: Int,
    val threadId: Int,
    val rawBody: String,
    val displayBody: String,
    val episodeTag: Int?,
    val votes: AniListCommentVotes,
    val meta: AniListCommentMeta,
    val author: AniListCommentAuthor,
    val childComments: ImmutableList<AniListThreadComment> = persistentListOf(),
)

@Immutable
data class CommentEpisodeOption(
    val number: Int,
    val title: String,
)

@Immutable
data class CommentFilterState(
    val sortMode: CommentSortMode = CommentSortMode.NEWEST,
    val selectedEpisodes: ImmutableSet<Int> = persistentSetOf(),
    val onlyCurrentEpisode: Boolean = false,
    val currentEpisodeNumber: Int? = null,
    val blurProfanity: Boolean = true,
    val searchQuery: String = "",
) {
    val hasActiveFilterOrCustomSort: Boolean
        get() = sortMode != CommentSortMode.NEWEST ||
            selectedEpisodes.isNotEmpty() ||
            onlyCurrentEpisode ||
            searchQuery.isNotBlank()
}

@Immutable
data class PaginatedThreads(
    val items: ImmutableList<AniListForumThread>,
    val currentPage: Int,
    val hasNextPage: Boolean,
)

@Immutable
data class PaginatedComments(
    val items: ImmutableList<AniListThreadComment>,
    val currentPage: Int,
    val lastPage: Int,
    val hasNextPage: Boolean,
    val total: Int,
)

@Immutable
data class GifReactionItem(
    val reaction: String,
    val url: String,
)

sealed interface CommentSegment {
    data class Text(val value: String) : CommentSegment
    data class Spoiler(val content: String) : CommentSegment
    data class MediaImage(val url: String, val isGif: Boolean) : CommentSegment
}

/**
 * Canonical thread title formula shared by every Hikaru user so everyone lands on and posts to
 * the exact same AniList discussion thread:
 * `[Anime Title] | 光 Hikaru [AniList Media ID]` (e.g. `Solo Leveling | 光 Hikaru 151807`).
 */
object HikaruThreadFormula {
    const val BRAND_MARKER = "光 Hikaru"
    private const val MAX_THREAD_TITLE_LENGTH = 115
    private const val MIN_TITLE_PREFIX_LENGTH = 12
    private val whitespaceRegex = Regex("\\s+")

    fun buildSearchToken(mediaId: Int): String = "$BRAND_MARKER $mediaId"

    fun buildThreadTitle(animeTitle: String, mediaId: Int): String {
        val suffix = " | $BRAND_MARKER $mediaId"
        val cleaned = animeTitle.replace(whitespaceRegex, " ").trim().ifBlank { "Anime" }
        val maxPrefix = (MAX_THREAD_TITLE_LENGTH - suffix.length).coerceAtLeast(MIN_TITLE_PREFIX_LENGTH)
        val trimmedTitle = if (cleaned.length > maxPrefix) {
            cleaned.take(maxPrefix).trimEnd()
        } else {
            cleaned
        }
        return "$trimmedTitle$suffix"
    }

    fun matchesHikaruThread(threadTitle: String, mediaId: Int): Boolean {
        val normalized = threadTitle.replace(whitespaceRegex, " ").trim()
        val exactSuffix = "| $BRAND_MARKER $mediaId"
        val markerToken = "$BRAND_MARKER $mediaId"
        return normalized.endsWith(exactSuffix, ignoreCase = true) ||
            normalized.contains(markerToken, ignoreCase = true)
    }

    fun buildInitialThreadBody(animeTitle: String, mediaId: Int): String {
        val cleaned = animeTitle.replace(whitespaceRegex, " ").trim().ifBlank { "this anime" }
        return "Community discussion thread for **$cleaned** (AniList ID: $mediaId) created via **光 Hikaru**.\n\n" +
            "Please tag spoilers using `~!spoiler!~` and keep the conversation respectful!"
    }
}

/**
 * Parses and formats AniList comment markdown: episode tags (`[Ep 2]`), inline images/GIFs
 * (`img(url)`, `img220(url)`, `![](url)`, direct image URLs), spoilers (`~!text!~`),
 * profanity blurring, and comment dates.
 */
object CommentContentParser {
    private const val DEFAULT_IMAGE_WIDTH_PX = 220
    private const val GROUP_SPOILER = 1
    private const val GROUP_ANILIST_IMG = 2
    private const val GROUP_MARKDOWN_IMG = 3
    private const val GROUP_BARE_MEDIA_URL = 4

    private val leadingEpisodeTagRegex = Regex("^\\[\\s*(?:Ep\\.?|Episode)\\s*(\\d+)\\s*]\\s*", RegexOption.IGNORE_CASE)
    private val inlineEpisodeMentionRegex = Regex("\\b(?:Ep\\.?|Episode)\\s*(\\d+)\\b", RegexOption.IGNORE_CASE)
    private val mediaOrSpoilerRegex = Regex(
        "~!([\\s\\S]*?)!~|img(?:\\d+%?)?\\((https?://[^\\s)]+)\\)|!\\[[^]]*]\\((https?://[^\\s)]+)\\)|" +
            "(https?://[^\\s)]+\\.(?:gif|png|jpe?g|webp)(?:\\?[^\\s)]*)?)",
        RegexOption.IGNORE_CASE,
    )
    private val mentionRegex = Regex("(?<=^|[\\s(])@[A-Za-z0-9_-]{2,32}")
    private val profanityRegex = Regex(
        "\\b(?:f+u+c+k+\\w*|s+h+i+t+\\w*|b+i+t+c+h+\\w*|c+u+n+t+\\w*|m+o+t+h+e+r+f+u+c+k+\\w*|a+s+s+h+o+l+e+\\w*)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val shortDateFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("M/d/yy")

    fun extractEpisodeTagAndBody(rawBody: String): Pair<Int?, String> {
        val trimmed = rawBody.trim()
        val leading = leadingEpisodeTagRegex.find(trimmed)
        if (leading != null) {
            val ep = leading.groupValues[1].toIntOrNull()
            val stripped = trimmed.removeRange(leading.range).trimStart()
            return ep to stripped
        }
        val mentioned = inlineEpisodeMentionRegex.find(rawBody)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return mentioned to trimmed
    }

    fun formatCommentForPost(body: String, episodeTag: Int?): String {
        val trimmed = body.trim()
        if (episodeTag == null || episodeTag <= 0) return trimmed
        if (leadingEpisodeTagRegex.containsMatchIn(trimmed)) return trimmed
        return "[Ep $episodeTag] $trimmed"
    }

    fun formatImageMarkdown(url: String, widthPx: Int? = DEFAULT_IMAGE_WIDTH_PX): String {
        val clean = url.trim()
        return if (widthPx != null && widthPx > 0) {
            "img$widthPx($clean)"
        } else {
            "img($clean)"
        }
    }

    fun parseSegments(text: String): List<CommentSegment> {
        if (text.isBlank()) return emptyList()
        val segments = mutableListOf<CommentSegment>()
        var cursor = 0
        for (match in mediaOrSpoilerRegex.findAll(text)) {
            if (match.range.first > cursor) {
                val before = text.substring(cursor, match.range.first)
                if (before.isNotEmpty()) {
                    segments += CommentSegment.Text(before)
                }
            }
            val spoiler = match.groups[GROUP_SPOILER]?.value
            val imageUrl = match.groups[GROUP_ANILIST_IMG]?.value
                ?: match.groups[GROUP_MARKDOWN_IMG]?.value
                ?: match.groups[GROUP_BARE_MEDIA_URL]?.value
            if (spoiler != null) {
                segments += CommentSegment.Spoiler(spoiler.trim())
            } else if (imageUrl != null) {
                val isGif = imageUrl.lowercase().contains(".gif")
                segments += CommentSegment.MediaImage(url = imageUrl, isGif = isGif)
            }
            cursor = match.range.last + 1
        }
        if (cursor < text.length) {
            val tail = text.substring(cursor)
            if (tail.isNotEmpty()) {
                segments += CommentSegment.Text(tail)
            }
        }
        return segments
    }

    fun maskStrongProfanity(text: String): String =
        profanityRegex.replace(text) { match ->
            val word = match.value
            if (word.length <= 2) {
                "•".repeat(word.length)
            } else {
                word.first() + "•".repeat(word.length - 2) + word.last()
            }
        }

    fun findMentionRanges(text: String): List<IntRange> =
        mentionRegex.findAll(text).map { it.range }.toList()

    fun formatCommentDate(epochSeconds: Long): String {
        if (epochSeconds <= 0L) return ""
        return Instant.ofEpochSecond(epochSeconds)
            .atZone(ZoneId.systemDefault())
            .toLocalDate()
            .format(shortDateFormatter)
    }

    fun applyFilterAndSort(
        comments: List<AniListThreadComment>,
        filter: CommentFilterState,
        hiddenIds: Set<Int>,
    ): ImmutableList<AniListThreadComment> {
        val query = filter.searchQuery.trim()
        val filtered = comments.filter { comment ->
            matchesFilter(comment, filter, hiddenIds, query)
        }
        val sorted = when (filter.sortMode) {
            CommentSortMode.TOP -> filtered.sortedWith(
                compareByDescending<AniListThreadComment> { it.votes.netScore }
                    .thenByDescending { it.meta.createdAt },
            )
            CommentSortMode.NEWEST -> filtered.sortedByDescending { it.meta.createdAt }
            CommentSortMode.OLDEST -> filtered.sortedBy { it.meta.createdAt }
            CommentSortMode.LOWEST -> filtered.sortedWith(
                compareBy<AniListThreadComment> { it.votes.netScore }
                    .thenByDescending { it.meta.createdAt },
            )
        }
        return sorted.toImmutableList()
    }

    private fun matchesFilter(
        comment: AniListThreadComment,
        filter: CommentFilterState,
        hiddenIds: Set<Int>,
        query: String,
    ): Boolean {
        if (comment.id in hiddenIds) return false
        val matchesEpisode = when {
            filter.onlyCurrentEpisode && filter.currentEpisodeNumber != null ->
                comment.episodeTag == filter.currentEpisodeNumber
            filter.selectedEpisodes.isNotEmpty() ->
                comment.episodeTag != null && comment.episodeTag in filter.selectedEpisodes
            else -> true
        }
        if (!matchesEpisode) return false
        if (query.isEmpty()) return true
        val matchesSelf = comment.displayBody.contains(query, ignoreCase = true) ||
            comment.author.name.contains(query, ignoreCase = true)
        val matchesReply = comment.childComments.any { reply ->
            reply.displayBody.contains(query, ignoreCase = true) ||
                reply.author.name.contains(query, ignoreCase = true)
        }
        return matchesSelf || matchesReply
    }
}
