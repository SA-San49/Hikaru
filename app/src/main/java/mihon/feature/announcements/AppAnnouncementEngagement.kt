package mihon.feature.announcements

import androidx.compose.runtime.Immutable
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/**
 * Shared protocol and aggregation helpers for Discord-style emoji reactions and AniList-backed
 * replies on App Announcement posts via Hikaru's existing Commentum backend.
 */
object AppAnnouncementEngagement {
    const val THREAD_MEDIA_ID_BASE = 1_900_000_000L
    const val REACTION_PREFIX = "__hikaru_rxn__:"
    private const val MAX_EMOJI_CODE_POINTS = 8
    private const val MAX_EMOJI_UTF16_LEN = 24

    val quickEmojis: List<String> = listOf("❤️", "🔥", "🎉", "👍", "😍", "😮", "😢", "💯")

    /** Deterministic non-colliding Commentum thread media id for an App Announcement post. */
    fun threadMediaId(announcementId: Long): Long = THREAD_MEDIA_ID_BASE + announcementId.coerceAtLeast(1L)

    fun encodeReaction(emoji: String): String = "$REACTION_PREFIX${emoji.trim()}"

    fun parseReactionEmoji(content: String): String? {
        val trimmed = content.trim()
        if (!trimmed.startsWith(REACTION_PREFIX)) return null
        val candidate = trimmed.removePrefix(REACTION_PREFIX).trim()
        return candidate.takeIf { it.isNotEmpty() }
    }

    /**
     * Accepts any emoji (including ZWJ sequences, skin tones, and flags) entered from the
     * user's keyboard while rejecting plain prose or empty strings.
     */
    fun isValidEmojiInput(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_EMOJI_UTF16_LEN) return false
        if (trimmed.any { it.isWhitespace() }) return false
        val codePoints = trimmed.codePoints().toArray()
        if (codePoints.isEmpty() || codePoints.size > MAX_EMOJI_CODE_POINTS) return false
        return codePoints.any { cp ->
            val isEmojiRange = cp in 0x1F000..0x1FAFF ||
                cp in 0x2600..0x27BF ||
                cp in 0x2300..0x23FF ||
                cp in 0x2B00..0x2BFF ||
                cp in 0x1F1E6..0x1F1FF ||
                cp == 0x2764 ||
                cp == 0x2B50 ||
                cp == 0x203C ||
                cp == 0x2049 ||
                cp == 0x2122 ||
                cp == 0x2139 ||
                cp == 0x3030 ||
                cp == 0x303D ||
                cp == 0x3297 ||
                cp == 0x3299
            isEmojiRange || Character.getType(cp) == Character.OTHER_SYMBOL.toInt()
        }
    }

    /**
     * Splits raw Commentum thread entries into Discord-style reaction count pills and clean
     * human-readable replies (with nested replies also stripped of reaction markers).
     */
    fun aggregateThread(
        comments: List<CommentItem>,
        currentIdentity: CommentumIdentity?,
    ): AnnouncementThreadSnapshot {
        val reactionOrder = LinkedHashMap<String, MutableList<CommentItem>>()
        val replies = mutableListOf<CommentItem>()

        fun processItem(item: CommentItem, isTopLevel: Boolean) {
            if (item.isDeleted) return
            val emoji = parseReactionEmoji(item.content)
            if (emoji != null) {
                reactionOrder.getOrPut(emoji) { mutableListOf() }.add(item)
                return
            }
            if (isTopLevel) {
                val filteredNested = item.replies.filter { nested ->
                    !nested.isDeleted && parseReactionEmoji(nested.content) == null
                }
                item.replies.forEach { nested ->
                    if (!nested.isDeleted) {
                        parseReactionEmoji(nested.content)?.let { nestedEmoji ->
                            reactionOrder.getOrPut(nestedEmoji) { mutableListOf() }.add(nested)
                        }
                    }
                }
                replies += item.copy(
                    replies = filteredNested,
                    replyCount = filteredNested.size,
                )
            }
        }

        comments.forEach { processItem(it, isTopLevel = true) }

        val reactions = reactionOrder.entries
            .map { (emoji, items) ->
                val uniqueByAuthor = LinkedHashMap<String, CommentItem>(items.size)
                items.forEach { uniqueByAuthor.putIfAbsent(it.qualifiedAuthorId, it) }
                val mine = uniqueByAuthor.values.firstOrNull { it.isAuthoredBy(currentIdentity) }
                EmojiReactionSummary(
                    emoji = emoji,
                    count = uniqueByAuthor.size,
                    reactedByMe = mine != null,
                    myCommentId = mine?.commentId,
                )
            }
            .sortedByDescending { it.count }
            .toImmutableList()

        val totalReplyCount = replies.sumOf { 1 + it.replies.size }
        return AnnouncementThreadSnapshot(
            reactions = reactions,
            replies = replies.toImmutableList(),
            totalReplyCount = totalReplyCount,
        )
    }
}

@Immutable
data class EmojiReactionSummary(
    val emoji: String,
    val count: Int,
    val reactedByMe: Boolean,
    val myCommentId: Long? = null,
)

@Immutable
data class AnnouncementThreadSnapshot(
    val reactions: ImmutableList<EmojiReactionSummary> = persistentListOf(),
    val replies: ImmutableList<CommentItem> = persistentListOf(),
    val totalReplyCount: Int = 0,
)

@Immutable
data class AnnouncementEngagementState(
    val isLoading: Boolean = false,
    val isSubmitting: Boolean = false,
    val snapshot: AnnouncementThreadSnapshot = AnnouncementThreadSnapshot(),
)

enum class StaffModAction(val label: String) {
    WARN("Warn"),
    MUTE("Mute"),
    BAN("Ban"),
}
