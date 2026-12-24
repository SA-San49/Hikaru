package eu.kanade.tachiyomi.data.comments.model

import android.net.Uri
import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.serialization.Serializable

@Immutable
data class CommentItem(
    val commentId: Long,
    val clientType: String = "anilist",
    val userId: String = "",
    val mediaId: Long = 0L,
    val parentCommentId: Long? = null,
    val content: String = "",
    val timestamp: String = "",
    val updatedAt: String = "",
    val deleted: Boolean = false,
    val pinned: Boolean = false,
    val locked: Boolean = false,
    val edited: Boolean = false,
    val editCount: Int = 0,
    val tag: Int? = null,
    val tags: List<String> = emptyList(),
    val upvotes: Int = 0,
    val downvotes: Int = 0,
    val voteScore: Int = 0,
    val userVoteType: Int = VOTE_NONE,
    val username: String = "",
    val profilePictureUrl: String? = null,
    val userRole: CommentumRole = CommentumRole.USER,
    val replyCount: Int = 0,
    val replies: List<CommentItem> = emptyList(),
    val userVotes: Map<String, String> = emptyMap(),
) {
    val resolvedUsername: String
        get() = username.takeIf { it.isNotBlank() } ?: "User"

    val resolvedAvatarUrl: String?
        get() = profilePictureUrl?.takeIf { it.isNotBlank() }

    val isDeleted: Boolean
        get() = deleted || content == DELETED_PLACEHOLDER

    val provider: CommentumProvider?
        get() = CommentumProvider.fromApi(clientType)

    val qualifiedAuthorId: String
        get() = "${clientType.lowercase()}:$userId"

    fun isAuthoredBy(identity: CommentumIdentity?): Boolean {
        if (identity == null || userId.isBlank()) return false
        return clientType.equals(identity.provider.apiValue, ignoreCase = true) &&
            userId == identity.userId
    }

    companion object {
        const val DELETED_PLACEHOLDER = "[deleted]"
        const val VOTE_UP = 1
        const val VOTE_DOWN = -1
        const val VOTE_NONE = 0

        /**
         * Resolves the authenticated user's vote from Commentum v2's user_votes JSON map.
         * Prefers provider-qualified key "<provider>:<userId>" and only falls back to legacy
         * bare "<userId>" when the comment belongs to the exact same provider.
         */
        fun resolveUserVote(
            userVotes: Map<String, String>,
            commentClientType: String,
            identity: CommentumIdentity?,
        ): Int {
            if (identity == null || userVotes.isEmpty()) return VOTE_NONE
            val qualifiedKey = "${identity.provider.apiValue}:${identity.userId}"
            val rawVote = userVotes[qualifiedKey] ?: if (
                commentClientType.equals(identity.provider.apiValue, ignoreCase = true)
            ) {
                userVotes[identity.userId]
            } else {
                null
            }
            return voteStringToInt(rawVote)
        }

        fun voteStringToInt(raw: String?): Int = when (raw?.trim()?.lowercase()) {
            "upvote", "up", "1" -> VOTE_UP
            "downvote", "down", "-1" -> VOTE_DOWN
            else -> VOTE_NONE
        }

        fun voteIntToApi(voteType: Int): String = when (voteType) {
            VOTE_UP -> "upvote"
            VOTE_DOWN -> "downvote"
            else -> "remove"
        }
    }
}

@Immutable
data class CommentsPage(
    val comments: List<CommentItem> = emptyList(),
    val page: Int = 1,
    val limit: Int = DEFAULT_PAGE_LIMIT,
    val total: Int = 0,
    val totalPages: Int = 1,
    val mediaCommentCount: Int = 0,
) {
    companion object {
        const val DEFAULT_PAGE_LIMIT = 20
    }
}

@Immutable
data class VoteResult(
    val voteScore: Int,
    val upvotes: Int,
    val downvotes: Int,
    val userVoteType: Int,
)

enum class CommentSort(val apiValue: String, val label: String) {
    TOP("top", "Top"),
    NEWEST("newest", "Newest"),
    OLDEST("oldest", "Oldest"),
    CONTROVERSIAL("controversial", "Controversial"),
}

@Immutable
enum class CommentReportReason(
    val apiValue: String,
    val label: String,
    val description: String,
) {
    SPAM("spam", "Spam", "Unsolicited promotion, bots, or repetitive junk"),
    OFFENSIVE("offensive", "Offensive", "Hate speech, slurs, or abusive content"),
    HARASSMENT("harassment", "Harassment", "Targeted attacks or bullying"),
    SPOILER("spoiler", "Unmarked Spoiler", "Major plot reveals without spoiler tags"),
    NSFW("nsfw", "NSFW", "Explicit or age-inappropriate material"),
    OFF_TOPIC("off_topic", "Off-topic", "Unrelated to this anime or discussion"),
    OTHER("other", "Other", "Other community guideline violation"),
}

@Immutable
@Serializable
data class ResolvedCommentMedia(
    val mediaId: Long,
    val title: String,
    val format: String? = null,
    val episodes: Int? = null,
    val year: Int? = null,
    val posterUrl: String? = null,
    val matchConfidence: Double = 1.0,
    val isManualOverride: Boolean = false,
)

@Immutable
data class CommentThreadUi(
    val comment: CommentItem,
    val replies: ImmutableList<CommentItem> = persistentListOf(),
    val repliesExpanded: Boolean = false,
    val isLoadingReplies: Boolean = false,
    val repliesPage: Int = 1,
    val repliesTotalPages: Int = 1,
    val repliesError: String? = null,
    val repliesExhausted: Boolean = true,
) {
    private val hasPendingReplyPages: Boolean
        get() = repliesExpanded && repliesPage < repliesTotalPages

    val hasMoreReplies: Boolean
        get() = !repliesExhausted && (comment.replyCount > replies.size || hasPendingReplyPages)
}

@Immutable
data class CommentAttachment(
    val id: String,
    val fileName: String,
    val mimeType: String,
    val previewUri: Uri?,
    val uploadedUrl: String? = null,
    val markdownAlt: String = "image",
    val isUploading: Boolean = true,
    val errorMessage: String? = null,
)

@Immutable
data class CommentEpisodeOption(
    val episodeNumber: Int,
    val title: String,
    val seen: Boolean,
    val episodeId: Long,
)

@Immutable
data class CommentMentionSuggestion(
    val id: String,
    val insertText: String,
    val primaryLabel: String,
    val secondaryLabel: String? = null,
    val isCurrentEpisode: Boolean = false,
    val isEpisode: Boolean = false,
)

@Immutable
data class CommentFilterState(
    val sort: CommentSort = CommentSort.NEWEST,
    val selectedEpisodes: ImmutableList<Int> = persistentListOf(),
    val searchQuery: String = "",
    val blurProfanity: Boolean = true,
) {
    val isDefault: Boolean
        get() = sort == CommentSort.NEWEST && selectedEpisodes.isEmpty() && searchQuery.isBlank()
}

@Immutable
data class CommentPublicUser(
    val userId: String,
    val username: String,
    val avatarUrl: String?,
    val clientType: String,
)

@Immutable
data class CommentReportDetail(
    val reporterId: String,
    val reporterUsername: String,
    val reporterAvatar: String?,
    val reason: String,
    val notes: String?,
    val status: String,
    val createdAt: String,
)

@Immutable
data class CommentReportQueueItem(
    val commentId: Long,
    val content: String,
    val authorId: String,
    val authorUsername: String,
    val authorAvatar: String?,
    val authorClientType: String,
    val mediaId: String,
    val mediaTitle: String,
    val createdAt: String,
    val totalReports: Int,
    val reportStatus: String,
    val reports: ImmutableList<CommentReportDetail> = persistentListOf(),
)

@Immutable
data class CommentModerationUser(
    val userId: String,
    val username: String,
    val avatarUrl: String?,
    val clientType: String,
    val role: CommentumRole,
    val banned: Boolean = false,
    val bannedUntil: String? = null,
    val muted: Boolean = false,
    val mutedUntil: String? = null,
    val shadowBanned: Boolean = false,
    val shadowBannedUntil: String? = null,
    val warnings: Int = 0,
    val commentCount: Int = 0,
    val createdAt: String? = null,
) {
    val qualifiedId: String
        get() = "${clientType.lowercase()}:$userId"
}

@Immutable
data class CommentModerationActionRecord(
    val id: String,
    val action: String,
    val reason: String?,
    val moderatorName: String?,
    val createdAt: String,
)

@Immutable
data class CommentUserHistory(
    val user: CommentModerationUser,
    val actions: ImmutableList<CommentModerationActionRecord> = persistentListOf(),
    val recentComments: ImmutableList<CommentItem> = persistentListOf(),
    val commentCount: Int = 0,
)

@Immutable
data class CommentUserStats(
    val totalUsers: Int = 0,
    val activeUsers: Int = 0,
    val bannedUsers: Int = 0,
    val mutedUsers: Int = 0,
    val shadowBannedUsers: Int = 0,
    val totalComments: Int = 0,
    val rawSummary: String = "",
)

@Immutable
data class CommentAnnouncement(
    val id: Long,
    val appId: String,
    val title: String,
    val shortDescription: String,
    val fullContent: String = "",
    val category: String = "general",
    val status: String = "draft",
    val priority: Int = 0,
    val pinned: Boolean = false,
    val featured: Boolean = false,
    val appOnly: Boolean = false,
    val authorName: String = "",
    val authorId: String? = null,
    val authorAvatar: String? = null,
    val authorRole: CommentumRole? = null,
    val viewCount: Int = 0,
    val isRead: Boolean = false,
    val publishedAt: String? = null,
    val expiresAt: String? = null,
)

@Immutable
data class CommentAnnouncementAnalytics(
    val announcementId: Long,
    val title: String,
    val viewCount: Int,
    val readCount: Int,
)

@Immutable
data class CommentStaffMember(
    val id: Long,
    val username: String,
    val displayName: String,
    val role: CommentumRole,
    val avatarUrl: String? = null,
    val linkedClientType: String? = null,
    val linkedUserId: String? = null,
    val linkedUsername: String? = null,
    val isActive: Boolean = true,
    val lastLoginAt: String? = null,
)
