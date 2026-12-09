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
    val mediaCategoryIds: ImmutableList<Int> = persistentListOf(),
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
 * Canonical thread title formula shared by every Hikaru user so everyone converges on the exact
 * same AniList discussion thread:
 * `[Anime Title] | 光 Hikaru [AniList Media ID]` (e.g. `Solo Leveling | 光 Hikaru 151807`).
 *
 * IMPORTANT: AniList's `threads(search: ...)` backend fails tokenization on the CJK character `光`,
 * returning 0 results. Therefore search queries MUST use pure ASCII tokens (`Hikaru <mediaId>` and
 * `<mediaId>`), backed by a full paginated `mediaCategoryId` scan sorted ascending by `ID`.
 */
object HikaruThreadFormula {
    const val BRAND_MARKER = "光 Hikaru"
    const val ASCII_SEARCH_PREFIX = "Hikaru"
    private const val MAX_THREAD_TITLE_LENGTH = 115
    private const val MIN_TITLE_PREFIX_LENGTH = 12
    private val whitespaceRegex = Regex("\\s+")

    fun buildAsciiSearchQueries(mediaId: Int): List<String> = listOf(
        "$ASCII_SEARCH_PREFIX $mediaId",
        mediaId.toString(),
    )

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

    /**
     * Checks exact formula membership with numeric boundaries around [mediaId] so `1518` never
     * falsely matches `151807`. Matches both `| 光 Hikaru <mediaId>` and ASCII `Hikaru <mediaId>`.
     */
    fun matchesHikaruThread(threadTitle: String, mediaId: Int): Boolean {
        val normalized = threadTitle.replace(whitespaceRegex, " ").trim()
        val escapedId = Regex.escape(mediaId.toString())
        val formulaRegex = Regex(
            "(?:^|\\|\\s*)(?:${Regex.escape("光")}\\s+)?$ASCII_SEARCH_PREFIX\\s+$escapedId(?=\\D|$)",
            RegexOption.IGNORE_CASE,
        )
        val tokenRegex = Regex(
            "(?:${Regex.escape("光")}\\s+)?$ASCII_SEARCH_PREFIX\\s+$escapedId(?=\\D|$)",
            RegexOption.IGNORE_CASE,
        )
        return formulaRegex.containsMatchIn(normalized) || tokenRegex.containsMatchIn(normalized)
    }

    /**
     * Deterministically selects one canonical thread across all devices so users never split
     * across duplicate threads: prefers unlocked threads first, then always the lowest/oldest
     * AniList thread ID.
     */
    fun pickCanonicalThread(
        candidates: List<AniListForumThread>,
        mediaId: Int,
    ): AniListForumThread? = candidates
        .asSequence()
        .filter { matchesHikaruThread(it.title, mediaId) }
        .filter { it.mediaCategoryIds.isEmpty() || mediaId in it.mediaCategoryIds }
        .distinctBy { it.id }
        .sortedWith(
            compareBy<AniListForumThread> { it.stats.isLocked }
                .thenBy { it.id },
        )
        .firstOrNull()

    fun buildInitialThreadBody(animeTitle: String, mediaId: Int): String {
        val cleaned = animeTitle.replace(whitespaceRegex, " ").trim().ifBlank { "this anime" }
        return "General anime discussion for **$cleaned** (AniList #$mediaId).\n\n" +
            "Share your thoughts, favorite moments, and episode reactions below. " +
            "Please tag spoilers using `~!spoiler!~` and follow AniList forum guidelines."
    }
}

/**
 * Deterministic scorer for matching local anime titles to AniList entries when no tracker ID
 * is linked, avoiding flaky single-result popularity shifts over time.
 */
object AniListMediaMatcher {
    private const val SCORE_EXACT_MATCH = 1_000
    private const val SCORE_CONTAINS_MATCH = 600
    private const val SCORE_TOKEN_OVERLAP_SCALE = 300
    private const val MIN_PARTIAL_TITLE_LENGTH = 4

    private val nonAlnumRegex = Regex("[^\\p{L}\\p{N}\\s]")
    private val whitespaceRegex = Regex("\\s+")

    fun normalizeTitle(title: String): String =
        title.lowercase()
            .replace(nonAlnumRegex, " ")
            .replace(whitespaceRegex, " ")
            .trim()

    fun selectBestMedia(
        animeTitle: String,
        candidates: List<AniListMatchedMedia>,
    ): AniListMatchedMedia? {
        if (candidates.isEmpty()) return null
        val target = normalizeTitle(animeTitle)
        if (target.isEmpty()) return candidates.minByOrNull { it.mediaId }

        val targetTokens = target.split(' ').filter { it.isNotEmpty() }.toSet()
        return candidates
            .sortedWith(
                compareByDescending<AniListMatchedMedia> { candidate ->
                    scoreCandidate(target, targetTokens, candidate)
                }.thenBy { it.mediaId },
            )
            .firstOrNull()
    }

    private fun scoreCandidate(
        targetNormalized: String,
        targetTokens: Set<String>,
        candidate: AniListMatchedMedia,
    ): Int {
        val titles = listOfNotNull(
            candidate.titleEnglish,
            candidate.titleRomaji,
            candidate.titleUserPreferred,
        )
            .map(::normalizeTitle)
            .filter { it.isNotEmpty() }
            .distinct()

        if (titles.isEmpty()) return 0

        var best = 0
        for (candidateTitle in titles) {
            val score = when {
                candidateTitle == targetNormalized -> SCORE_EXACT_MATCH
                targetNormalized.length >= MIN_PARTIAL_TITLE_LENGTH &&
                    (candidateTitle.contains(targetNormalized) || targetNormalized.contains(candidateTitle)) -> {
                    val ratio = minOf(candidateTitle.length, targetNormalized.length).toDouble() /
                        maxOf(candidateTitle.length, targetNormalized.length).toDouble()
                    SCORE_CONTAINS_MATCH + (ratio * SCORE_TOKEN_OVERLAP_SCALE).toInt()
                }
                else -> {
                    val candidateTokens = candidateTitle.split(' ').filter { it.isNotEmpty() }.toSet()
                    val unionSize = (targetTokens union candidateTokens).size
                    if (unionSize == 0) {
                        0
                    } else {
                        val intersectionSize = (targetTokens intersect candidateTokens).size
                        (intersectionSize * SCORE_TOKEN_OVERLAP_SCALE) / unionSize
                    }
                }
            }
            if (score > best) best = score
        }
        return best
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

    /**
     * AniList rejects blank or punctuation-only comments (e.g. ".") with "Comment cannot be empty".
     * Require at least one letter/digit or an embedded image/GIF/URL before sending a mutation.
     */
    private val mediaSubmissionMarkers = listOf("img(", "img220(", "http://", "https://")

    fun isValidCommentSubmission(body: String): Boolean {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return false
        val hasMediaMarker = mediaSubmissionMarkers.any { trimmed.contains(it, ignoreCase = true) }
        return trimmed.any { it.isLetterOrDigit() } || hasMediaMarker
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
