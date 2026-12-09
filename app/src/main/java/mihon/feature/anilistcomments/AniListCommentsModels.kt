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
 * Organic, AniList-guideline-compliant shared thread naming & deterministic multi-tier matcher.
 *
 * Why this avoids AniList spam/moderation filtering:
 * - Zero third-party app branding, zero non-English kanji, and zero raw database IDs in titles or
 *   bodies (strictly following AniList's official Forum & Advertising Guidelines).
 * - Converts ALL-CAPS anime titles (e.g. `SAKAMOTO DAYS`) into clean Title Case (`Sakamoto Days`).
 * - Relies on AniList's authoritative `mediaCategoryId` index instead of brittle text search so
 *   discovery takes 1 single GraphQL request for nearly every anime.
 * - Adopts an existing organic general discussion thread for that anime if one already exists,
 *   preventing duplicate-topic removals, and stays backwards-compatible with any surviving legacy
 *   threads.
 */
object HikaruThreadFormula {
    const val LEGACY_BRAND_MARKER = "光 Hikaru"
    private const val LEGACY_ASCII_PREFIX = "Hikaru"
    private const val GENERAL_DISCUSSION_SUFFIX = " - General Discussion"
    private const val MAX_THREAD_TITLE_LENGTH = 115
    private const val MIN_TITLE_PREFIX_LENGTH = 12
    private const val MIN_ALL_CAPS_LETTERS = 4
    private const val TIER_EXACT_ORGANIC = 0
    private const val TIER_COMMUNITY_GENERAL = 1
    private const val TIER_LEGACY_BRANDED = 2

    private val whitespaceRegex = Regex("\\s+")
    private val nonAlnumRegex = Regex("[^\\p{L}\\p{N}\\s]")
    private val excludedTopicKeywords = listOf(
        "episode",
        "ep ",
        "ep.",
        "chapter",
        "ch ",
        "ch.",
        "trailer",
        "teaser",
        "pv",
        "announced",
        "announcement",
        "adaptation",
        "delayed",
        "postponed",
        "pre-release",
        "prerelease",
        "spoilers",
        "spoiler",
        "recommendation",
        "recommendations",
    )

    /**
     * Converts ALL-CAPS titles (e.g. `SAKAMOTO DAYS`) into readable Title Case (`Sakamoto Days`)
     * to satisfy AniList's "don't post thread titles all in caps" forum rule, while preserving
     * normal mixed-case titles like `Solo Leveling` or `Re:ZERO`.
     */
    fun normalizeDisplayTitle(rawTitle: String): String {
        val cleaned = rawTitle.replace(whitespaceRegex, " ").trim().ifBlank { "Anime" }
        val letters = cleaned.filter { it.isLetter() }
        val isAllCaps = letters.length >= MIN_ALL_CAPS_LETTERS && letters.all { it.isUpperCase() }
        if (!isAllCaps) return cleaned
        return cleaned.split(' ').joinToString(" ") { word ->
            if (word.isEmpty()) {
                word
            } else {
                word.lowercase().replaceFirstChar { ch -> ch.titlecase() }
            }
        }
    }

    /**
     * Builds an organic AniList forum title: `[Title] - General Discussion`.
     */
    fun buildThreadTitle(animeTitle: String): String {
        val normalized = normalizeDisplayTitle(animeTitle)
        val maxPrefix = (MAX_THREAD_TITLE_LENGTH - GENERAL_DISCUSSION_SUFFIX.length)
            .coerceAtLeast(MIN_TITLE_PREFIX_LENGTH)
        val trimmedTitle = if (normalized.length > maxPrefix) {
            normalized.take(maxPrefix).trimEnd()
        } else {
            normalized
        }
        return "$trimmedTitle$GENERAL_DISCUSSION_SUFFIX"
    }

    /**
     * Produces a natural, non-promotional anime discussion opener (zero app name, zero raw ID,
     * deterministic variety per [mediaId] so AniList never sees identical copy-paste spam).
     */
    fun buildInitialThreadBody(animeTitle: String, mediaId: Int): String {
        val cleaned = normalizeDisplayTitle(animeTitle)
        val variant = (mediaId.toLong() and Long.MAX_VALUE) % INITIAL_BODY_VARIANTS
        return when (variant.toInt()) {
            0 -> "What are your thoughts on **$cleaned** so far? Share your impressions, favorite " +
                "scenes, or character moments below. Please use `~!spoiler!~` tags for plot spoilers."
            1 -> "Opening a general discussion for **$cleaned**. Whether you're watching for the " +
                "first time or rewatching, feel free to share your thoughts and wrap spoilers in `~!spoiler!~`."
            2 -> "A general place to talk about **$cleaned** — story, animation, soundtrack, and " +
                "theories are all welcome. Remember to hide major spoilers with `~!spoiler!~`."
            else -> "Let's discuss **$cleaned**! Share what hooked you, standout episodes, or questions " +
                "for fellow watchers. Please keep spoilers inside `~!spoiler!~` tags."
        }
    }

    /**
     * Returns the canonical match tier for [thread] under [media], or `null` if [thread] is not a
     * shared general discussion thread for this anime:
     * - `0`: Exact organic `<Title> - General Discussion` / `<Title> Discussion` match
     * - `1`: Existing community general discussion thread tagged with [media.mediaId]
     * - `2`: Legacy `光 Hikaru <mediaId>` / `Hikaru <mediaId>` thread (backwards compatibility)
     */
    fun matchPriorityTier(
        thread: AniListForumThread,
        media: AniListMatchedMedia,
    ): Int? {
        if (thread.mediaCategoryIds.isNotEmpty() && media.mediaId !in thread.mediaCategoryIds) {
            return null
        }
        if (matchesLegacyHikaruThread(thread.title, media.mediaId)) {
            return TIER_LEGACY_BRANDED
        }
        val normalizedTitle = normalizeForMatch(thread.title)
        if (normalizedTitle.isEmpty() || containsExcludedTopic(normalizedTitle)) {
            return null
        }
        val mediaTitles = collectNormalizedMediaTitles(media)
        val isExactOrganic = mediaTitles.any { base ->
            normalizedTitle == "$base general discussion" ||
                normalizedTitle == "$base discussion" ||
                normalizedTitle == "$base general discussion thread"
        }
        if (isExactOrganic) return TIER_EXACT_ORGANIC
        if (normalizedTitle.contains("general discussion")) {
            return TIER_COMMUNITY_GENERAL
        }
        return null
    }

    fun matchesLegacyHikaruThread(threadTitle: String, mediaId: Int): Boolean {
        val normalized = threadTitle.replace(whitespaceRegex, " ").trim()
        val escapedId = Regex.escape(mediaId.toString())
        val tokenRegex = Regex(
            "(?:${Regex.escape("光")}\\s+)?$LEGACY_ASCII_PREFIX\\s+$escapedId(?=\\D|$)",
            RegexOption.IGNORE_CASE,
        )
        return tokenRegex.containsMatchIn(normalized)
    }

    /**
     * Deterministically selects one canonical shared thread across every device:
     * unlocked threads first -> highest match tier (0 > 1 > 2) -> lowest/oldest AniList thread ID.
     */
    fun pickCanonicalThread(
        candidates: List<AniListForumThread>,
        media: AniListMatchedMedia,
    ): AniListForumThread? = candidates
        .asSequence()
        .distinctBy { it.id }
        .mapNotNull { thread ->
            matchPriorityTier(thread, media)?.let { tier -> thread to tier }
        }
        .sortedWith(
            compareBy<Pair<AniListForumThread, Int>> { it.first.stats.isLocked }
                .thenBy { it.second }
                .thenBy { it.first.id },
        )
        .firstOrNull()
        ?.first

    private fun normalizeForMatch(input: String): String =
        input.lowercase()
            .replace(nonAlnumRegex, " ")
            .replace(whitespaceRegex, " ")
            .trim()

    private fun containsExcludedTopic(normalizedTitle: String): Boolean {
        val padded = " $normalizedTitle "
        return excludedTopicKeywords.any { keyword ->
            val cleanKey = keyword.trim()
            padded.contains(" $cleanKey ") || padded.startsWith(" $cleanKey ")
        }
    }

    private fun collectNormalizedMediaTitles(media: AniListMatchedMedia): Set<String> =
        listOfNotNull(
            media.titleEnglish,
            media.titleRomaji,
            media.titleUserPreferred,
            normalizeDisplayTitle(media.bestTitle),
        )
            .map(::normalizeForMatch)
            .filter { it.isNotEmpty() }
            .toSet()

    private const val INITIAL_BODY_VARIANTS = 4L
}

sealed interface ThreadCreationGateResult {
    data object Allowed : ThreadCreationGateResult
    data class RateLimited(val retryAfterSeconds: Long, val message: String) : ThreadCreationGateResult
}

/**
 * Per-user safety limiter for `SaveThread` mutations so no AniList account can rapidly create
 * multiple new threads and trip AniList's anti-spam cooldown (`Feature Blocked`).
 *
 * Limits: max 1 new thread every 2 minutes AND max 5 new threads per rolling 60-minute window.
 */
object ThreadCreationRateLimiter {
    const val MIN_INTERVAL_MS = 120_000L
    const val ROLLING_WINDOW_MS = 3_600_000L
    const val MAX_THREADS_PER_HOUR = 5
    private const val MILLIS_PER_SECOND = 1_000L

    fun prune(timestampsMs: List<Long>, nowMs: Long): List<Long> =
        timestampsMs
            .filter { it in (nowMs - ROLLING_WINDOW_MS + 1L)..nowMs }
            .sorted()

    fun evaluate(recentTimestampsMs: List<Long>, nowMs: Long): ThreadCreationGateResult {
        val active = prune(recentTimestampsMs, nowMs)
        val latest = active.lastOrNull()
        if (latest != null) {
            val elapsed = nowMs - latest
            if (elapsed < MIN_INTERVAL_MS) {
                val waitSec = ((MIN_INTERVAL_MS - elapsed) + MILLIS_PER_SECOND - 1L) / MILLIS_PER_SECOND
                return ThreadCreationGateResult.RateLimited(
                    retryAfterSeconds = waitSec.coerceAtLeast(1L),
                    message = "Safe thread cooldown active: wait ${waitSec}s before starting a new " +
                        "discussion thread, or browse Famous threads.",
                )
            }
        }
        if (active.size >= MAX_THREADS_PER_HOUR) {
            val oldestInWindow = active.first()
            val remainingMs = (oldestInWindow + ROLLING_WINDOW_MS - nowMs).coerceAtLeast(MILLIS_PER_SECOND)
            val waitSec = (remainingMs + MILLIS_PER_SECOND - 1L) / MILLIS_PER_SECOND
            return ThreadCreationGateResult.RateLimited(
                retryAfterSeconds = waitSec.coerceAtLeast(1L),
                message = "Hourly safe thread limit reached ($MAX_THREADS_PER_HOUR/hr). Wait " +
                    "${waitSec}s or join an existing Famous discussion.",
            )
        }
        return ThreadCreationGateResult.Allowed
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
