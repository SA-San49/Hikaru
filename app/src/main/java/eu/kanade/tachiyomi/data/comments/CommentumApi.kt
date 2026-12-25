package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncementAnalytics
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentModerationUser
import eu.kanade.tachiyomi.data.comments.model.CommentPublicUser
import eu.kanade.tachiyomi.data.comments.model.CommentReportQueueItem
import eu.kanade.tachiyomi.data.comments.model.CommentReportReason
import eu.kanade.tachiyomi.data.comments.model.CommentSort
import eu.kanade.tachiyomi.data.comments.model.CommentStaffMember
import eu.kanade.tachiyomi.data.comments.model.CommentUserHistory
import eu.kanade.tachiyomi.data.comments.model.CommentUserStats
import eu.kanade.tachiyomi.data.comments.model.CommentsPage
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumProvider
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import eu.kanade.tachiyomi.data.comments.model.ResolvedCommentMedia
import eu.kanade.tachiyomi.data.comments.model.VoteResult
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.lang.withIOContext
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

open class CommentumApiException(
    val statusCode: Int,
    override val message: String,
) : IOException(message) {
    val isUnauthorized: Boolean get() = statusCode == HTTP_UNAUTHORIZED
    val isForbidden: Boolean get() = statusCode == HTTP_FORBIDDEN
    val isNotFound: Boolean get() = statusCode == HTTP_NOT_FOUND
    val isRateLimited: Boolean get() = statusCode == HTTP_TOO_MANY_REQUESTS
    val isRetryable: Boolean get() = statusCode >= HTTP_SERVER_ERROR || statusCode == HTTP_REQUEST_TIMEOUT

    companion object {
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
        const val HTTP_REQUEST_TIMEOUT = 408
        const val HTTP_TOO_MANY_REQUESTS = 429
        const val HTTP_SERVER_ERROR = 500
    }
}

class CommentumUnauthorizedException(
    message: String = "Session expired or invalid. Please sign in again.",
) : CommentumApiException(HTTP_UNAUTHORIZED, message)

class CommentumForbiddenException(
    message: String = "You do not have permission to perform this action.",
) : CommentumApiException(HTTP_FORBIDDEN, message)

class CommentumRateLimitException(
    val retryAfterSeconds: Long,
    message: String = "Too many requests. Try again in ${retryAfterSeconds}s.",
) : CommentumApiException(HTTP_TOO_MANY_REQUESTS, message)

class CommentumTransientAuthException(
    message: String = "Comment server is temporarily busy verifying your AniList session. Please retry in a moment.",
) : CommentumApiException(HTTP_TOO_MANY_REQUESTS, message)

enum class DirectAnilistTokenStatus {
    VALID,
    EXPIRED_OR_REVOKED,
    INDETERMINATE,
}

data class AnnouncementDraftPayload(
    val title: String,
    val shortDescription: String,
    val fullContent: String,
    val category: String = "general",
    val priority: Int = 0,
    val pinned: Boolean = false,
    val featured: Boolean = false,
    val appOnly: Boolean = false,
    val publishImmediately: Boolean = false,
)

data class StaffCreatePayload(
    val username: String,
    val password: String,
    val role: CommentumRole,
    val displayName: String,
    val linkedClientType: String? = null,
    val linkedUserId: String? = null,
    val linkedUsername: String? = null,
)

data class StaffUpdatePayload(
    val displayName: String? = null,
    val role: CommentumRole? = null,
    val isActive: Boolean? = null,
    val linkedClientType: String? = null,
    val linkedUserId: String? = null,
    val linkedUsername: String? = null,
    val password: String? = null,
)

data class UserListQuery(
    val targetClientType: String? = null,
    val role: CommentumRole? = null,
    val banned: Boolean? = null,
    val muted: Boolean? = null,
    val shadowBanned: Boolean? = null,
    val page: Int = 1,
    val limit: Int = 50,
)

/**
 * HTTP client for Hikaru's deployed Commentum v2 Supabase Edge Functions backend.
 *
 * Security invariants:
 * - Zero Supabase service-role keys or privileged static secrets.
 * - All authenticated operations transmit the user's verified AniList OAuth token.
 * - Public media comment reads work without authentication.
 */
@Suppress("TooManyFunctions")
class CommentumApi(
    networkHelper: NetworkHelper,
    private val json: Json,
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    private val client = networkHelper.client.newBuilder()
        .cache(null)
        .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val rateLimitUntilMs = AtomicLong(0L)

    // region Public & Comment CRUD

    suspend fun getMediaComments(
        mediaId: Long,
        clientType: String = CommentumProvider.ANILIST.apiValue,
        page: Int = 1,
        limit: Int = CommentsPage.DEFAULT_PAGE_LIMIT,
        sort: CommentSort = CommentSort.NEWEST,
        currentIdentity: CommentumIdentity? = null,
    ): CommentsPage = withIOContext {
        val url = "$baseUrl/media".toHttpUrl().newBuilder()
            .addQueryParameter("media_id", mediaId.toString())
            .addQueryParameter("client_type", clientType)
            .addQueryParameter("page", page.coerceAtLeast(1).toString())
            .addQueryParameter("limit", limit.coerceIn(1, MAX_PAGE_LIMIT).toString())
            .addQueryParameter("sort", sort.apiValue)
            .build()
        val request = Request.Builder()
            .url(url)
            .noCache()
            .get()
            .build()
        val body = executeWithGuards(request)
        CommentumApiParser.parseMediaPage(body, json, currentIdentity)
    }

    suspend fun createComment(
        session: CommentumOAuthSession,
        identity: CommentumIdentity,
        media: ResolvedCommentMedia,
        content: String,
        parentId: Long? = null,
        episodeTag: Int? = null,
    ): CommentItem = withIOContext {
        val mediaInfo = buildMap<String, JsonElement> {
            put("media_id", JsonPrimitive(media.mediaId.toString()))
            put("type", JsonPrimitive("ANIME"))
            put("title", JsonPrimitive(media.title))
            media.year?.let { put("year", JsonPrimitive(it)) }
            media.posterUrl?.takeIf { it.isNotBlank() }?.let { put("poster", JsonPrimitive(it)) }
        }
        val userInfo = buildMap<String, JsonElement> {
            put("user_id", JsonPrimitive(identity.userId))
            put("username", JsonPrimitive(identity.username))
            identity.avatarUrl?.takeIf { it.isNotBlank() }?.let { put("avatar", JsonPrimitive(it)) }
        }
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive("create"))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            put("content", JsonPrimitive(content))
            parentId?.let { put("parent_id", JsonPrimitive(it)) }
            episodeTag?.let { put("tag", JsonPrimitive(it.toString())) }
            put("media_info", JsonObject(mediaInfo))
            put("user_info", JsonObject(userInfo))
        }
        val body = postJson("$baseUrl/comments", JsonObject(payload))
        CommentumApiParser.parseCommentFromEnvelope(body, json, identity)
            ?: throw CommentumApiException(CommentumApiException.HTTP_SERVER_ERROR, "Invalid comment response.")
    }

    suspend fun editComment(
        session: CommentumOAuthSession,
        identity: CommentumIdentity,
        commentId: Long,
        content: String,
    ): CommentItem? = withIOContext {
        val payload = JsonObject(
            mapOf(
                "action" to JsonPrimitive("edit"),
                "client_type" to JsonPrimitive(session.provider.apiValue),
                "access_token" to JsonPrimitive(session.accessToken),
                "comment_id" to JsonPrimitive(commentId),
                "content" to JsonPrimitive(content),
            ),
        )
        val body = postJson("$baseUrl/comments", payload)
        CommentumApiParser.parseCommentFromEnvelope(body, json, identity)
    }

    suspend fun deleteComment(
        session: CommentumOAuthSession,
        commentId: Long,
        asModerator: Boolean = false,
    ) = withIOContext {
        val action = if (asModerator) "mod_delete" else "delete"
        val payload = JsonObject(
            mapOf(
                "action" to JsonPrimitive(action),
                "client_type" to JsonPrimitive(session.provider.apiValue),
                "access_token" to JsonPrimitive(session.accessToken),
                "comment_id" to JsonPrimitive(commentId),
            ),
        )
        postJson("$baseUrl/comments", payload)
    }

    suspend fun voteComment(
        session: CommentumOAuthSession,
        commentId: Long,
        voteType: Int,
    ): VoteResult = withIOContext {
        val payload = JsonObject(
            mapOf(
                "comment_id" to JsonPrimitive(commentId),
                "client_type" to JsonPrimitive(session.provider.apiValue),
                "access_token" to JsonPrimitive(session.accessToken),
                "vote_type" to JsonPrimitive(CommentItem.voteIntToApi(voteType)),
            ),
        )
        val body = postJson("$baseUrl/votes", payload)
        CommentumApiParser.parseVoteResult(body, json)
    }

    // endregion

    // region Reports

    suspend fun createReport(
        session: CommentumOAuthSession,
        identity: CommentumIdentity,
        commentId: Long,
        reason: CommentReportReason,
        notes: String? = null,
    ) = withIOContext {
        val reporterInfo = buildMap<String, JsonElement> {
            put("user_id", JsonPrimitive(identity.userId))
            put("username", JsonPrimitive(identity.username))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            identity.avatarUrl?.takeIf { it.isNotBlank() }?.let { put("avatar", JsonPrimitive(it)) }
        }
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive("create"))
            put("comment_id", JsonPrimitive(commentId))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            put("reason", JsonPrimitive(reason.apiValue))
            notes?.trim()?.takeIf { it.isNotEmpty() }?.let { put("notes", JsonPrimitive(it)) }
            put("reporter_info", JsonObject(reporterInfo))
        }
        postJson("$baseUrl/reports", JsonObject(payload))
    }

    suspend fun getReportsQueue(session: CommentumOAuthSession): List<CommentReportQueueItem> = withIOContext {
        val payload = JsonObject(
            mapOf(
                "action" to JsonPrimitive("get_queue"),
                "client_type" to JsonPrimitive(session.provider.apiValue),
                "access_token" to JsonPrimitive(session.accessToken),
            ),
        )
        val body = postJson("$baseUrl/reports", payload)
        CommentumApiParser.parseReportsQueue(body, json)
    }

    suspend fun resolveReport(
        session: CommentumOAuthSession,
        commentId: Long,
        resolution: String,
        deleteComment: Boolean,
        reviewNotes: String? = null,
    ) = withIOContext {
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive("resolve"))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            put("comment_id", JsonPrimitive(commentId))
            put("resolution", JsonPrimitive(resolution))
            put("delete_comment", JsonPrimitive(deleteComment))
            reviewNotes?.trim()?.takeIf { it.isNotEmpty() }?.let { put("review_notes", JsonPrimitive(it)) }
        }
        postJson("$baseUrl/reports", JsonObject(payload))
    }

    // endregion

    // region Thread & Comment Moderation (/moderation)

    suspend fun setCommentPinned(
        session: CommentumOAuthSession,
        commentId: Long,
        pinned: Boolean,
        reason: String? = null,
    ) = withIOContext {
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive(if (pinned) "pin_comment" else "unpin_comment"))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            put("comment_id", JsonPrimitive(commentId))
            reason?.trim()?.takeIf { it.isNotEmpty() }?.let { put("reason", JsonPrimitive(it)) }
        }
        postJson("$baseUrl/moderation", JsonObject(payload))
    }

    suspend fun setThreadLocked(
        session: CommentumOAuthSession,
        commentId: Long,
        locked: Boolean,
        reason: String? = null,
    ) = withIOContext {
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive(if (locked) "lock_thread" else "unlock_thread"))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            put("comment_id", JsonPrimitive(commentId))
            reason?.trim()?.takeIf { it.isNotEmpty() }?.let { put("reason", JsonPrimitive(it)) }
        }
        postJson("$baseUrl/moderation", JsonObject(payload))
    }

    suspend fun getModerationQueue(
        session: CommentumOAuthSession,
        identity: CommentumIdentity?,
    ): List<CommentItem> = withIOContext {
        val payload = JsonObject(
            mapOf(
                "action" to JsonPrimitive("get_queue"),
                "client_type" to JsonPrimitive(session.provider.apiValue),
                "access_token" to JsonPrimitive(session.accessToken),
            ),
        )
        val body = postJson("$baseUrl/moderation", payload)
        CommentumApiParser.parseModerationQueueComments(body, json, identity)
    }

    suspend fun unwarnUser(
        session: CommentumOAuthSession,
        targetUserId: String,
        targetClientType: String,
        reason: String,
    ) = withIOContext {
        val payload = JsonObject(
            mapOf(
                "action" to JsonPrimitive("unwarn_user"),
                "client_type" to JsonPrimitive(session.provider.apiValue),
                "access_token" to JsonPrimitive(session.accessToken),
                "target_user_id" to JsonPrimitive(targetUserId),
                "target_client_type" to JsonPrimitive(targetClientType),
                "reason" to JsonPrimitive(reason),
            ),
        )
        postJson("$baseUrl/moderation", payload)
    }

    // endregion

    // region Users, Roles & Sanctions (/users)

    suspend fun getRole(session: CommentumOAuthSession): CommentumIdentity = withIOContext {
        val payload = JsonObject(
            mapOf(
                "action" to JsonPrimitive("get_role"),
                "client_type" to JsonPrimitive(session.provider.apiValue),
                "access_token" to JsonPrimitive(session.accessToken),
            ),
        )
        val body = postJson("$baseUrl/users", payload)
        CommentumApiParser.parseRoleIdentity(body, json, session.provider, session.fingerprint)
    }

    suspend fun getProfile(
        session: CommentumOAuthSession,
        baseIdentity: CommentumIdentity,
    ): CommentumIdentity = withIOContext {
        val payload = JsonObject(
            mapOf(
                "action" to JsonPrimitive("get_profile"),
                "client_type" to JsonPrimitive(session.provider.apiValue),
                "access_token" to JsonPrimitive(session.accessToken),
            ),
        )
        val body = postJson("$baseUrl/users", payload)
        CommentumApiParser.parseProfileIntoIdentity(body, json, baseIdentity)
    }

    suspend fun searchUsersPublic(
        session: CommentumOAuthSession,
        query: String,
        targetClientType: String? = null,
    ): List<CommentPublicUser> = withIOContext {
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive("search_users_public"))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            put("username", JsonPrimitive(query.trim()))
            targetClientType?.let { put("target_client_type", JsonPrimitive(it)) }
        }
        val body = postJson("$baseUrl/users", JsonObject(payload))
        CommentumApiParser.parsePublicUsers(body, json)
    }

    suspend fun getUserStats(
        session: CommentumOAuthSession,
        targetClientType: String? = null,
    ): CommentUserStats = withIOContext {
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive("get_user_stats"))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            targetClientType?.let { put("target_client_type", JsonPrimitive(it)) }
        }
        val body = postJson("$baseUrl/users", JsonObject(payload))
        CommentumApiParser.parseUserStats(body, json)
    }

    suspend fun listUsers(
        session: CommentumOAuthSession,
        query: UserListQuery = UserListQuery(),
    ): List<CommentModerationUser> = withIOContext {
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive("list_users"))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            put("page", JsonPrimitive(query.page.coerceAtLeast(1)))
            put("limit", JsonPrimitive(query.limit.coerceIn(1, MAX_USER_LIST_LIMIT)))
            query.targetClientType?.let { put("target_client_type", JsonPrimitive(it)) }
            query.role?.let { put("role", JsonPrimitive(it.apiValue)) }
            query.banned?.let { put("banned", JsonPrimitive(it)) }
            query.muted?.let { put("muted", JsonPrimitive(it)) }
            query.shadowBanned?.let { put("shadow_banned", JsonPrimitive(it)) }
        }
        val body = postJson("$baseUrl/users", JsonObject(payload))
        CommentumApiParser.parseModerationUsers(body, json)
    }

    suspend fun searchUsers(
        session: CommentumOAuthSession,
        username: String,
        targetClientType: String? = null,
    ): List<CommentModerationUser> = withIOContext {
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive("search_users"))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            put("username", JsonPrimitive(username.trim()))
            targetClientType?.let { put("target_client_type", JsonPrimitive(it)) }
        }
        val body = postJson("$baseUrl/users", JsonObject(payload))
        CommentumApiParser.parseModerationUsers(body, json)
    }

    suspend fun getUserHistory(
        session: CommentumOAuthSession,
        targetUserId: String,
        targetClientType: String,
        currentIdentity: CommentumIdentity?,
    ): CommentUserHistory? = withIOContext {
        val payload = JsonObject(
            mapOf(
                "action" to JsonPrimitive("get_user_history"),
                "client_type" to JsonPrimitive(session.provider.apiValue),
                "access_token" to JsonPrimitive(session.accessToken),
                "target_user_id" to JsonPrimitive(targetUserId),
                "target_client_type" to JsonPrimitive(targetClientType),
            ),
        )
        val body = postJson("$baseUrl/users", payload)
        CommentumApiParser.parseUserHistory(body, json, currentIdentity)
    }

    suspend fun warnUser(
        session: CommentumOAuthSession,
        targetUserId: String,
        targetClientType: String,
        reason: String,
        deleteCommentId: Long? = null,
    ) = withIOContext {
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive("warn_user"))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            put("target_user_id", JsonPrimitive(targetUserId))
            put("target_client_type", JsonPrimitive(targetClientType))
            put("reason", JsonPrimitive(reason))
            deleteCommentId?.let { put("delete_comment_id", JsonPrimitive(it)) }
        }
        postJson("$baseUrl/users", JsonObject(payload))
    }

    suspend fun muteUser(
        session: CommentumOAuthSession,
        targetUserId: String,
        targetClientType: String,
        reason: String,
        durationHours: Int? = null,
        deleteCommentId: Long? = null,
    ) = withIOContext {
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive("mute_user"))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            put("target_user_id", JsonPrimitive(targetUserId))
            put("target_client_type", JsonPrimitive(targetClientType))
            put("reason", JsonPrimitive(reason))
            durationHours?.let { put("duration", JsonPrimitive(it)) }
            deleteCommentId?.let { put("delete_comment_id", JsonPrimitive(it)) }
        }
        postJson("$baseUrl/users", JsonObject(payload))
    }

    suspend fun unmuteUser(
        session: CommentumOAuthSession,
        targetUserId: String,
        targetClientType: String,
        reason: String,
    ) = withIOContext {
        val payload = JsonObject(
            mapOf(
                "action" to JsonPrimitive("unmute_user"),
                "client_type" to JsonPrimitive(session.provider.apiValue),
                "access_token" to JsonPrimitive(session.accessToken),
                "target_user_id" to JsonPrimitive(targetUserId),
                "target_client_type" to JsonPrimitive(targetClientType),
                "reason" to JsonPrimitive(reason),
            ),
        )
        postJson("$baseUrl/users", payload)
    }

    suspend fun banUser(
        session: CommentumOAuthSession,
        targetUserId: String,
        targetClientType: String,
        reason: String,
        durationHours: Int? = null,
        shadowBan: Boolean = false,
        deleteAllComments: Boolean = false,
        deleteCommentId: Long? = null,
    ) = withIOContext {
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive("ban_user"))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            put("target_user_id", JsonPrimitive(targetUserId))
            put("target_client_type", JsonPrimitive(targetClientType))
            put("reason", JsonPrimitive(reason))
            durationHours?.let { put("duration", JsonPrimitive(it)) }
            put("shadow_ban", JsonPrimitive(shadowBan))
            put("delete_all_comments", JsonPrimitive(deleteAllComments))
            deleteCommentId?.let { put("delete_comment_id", JsonPrimitive(it)) }
        }
        postJson("$baseUrl/users", JsonObject(payload))
    }

    suspend fun unbanUser(
        session: CommentumOAuthSession,
        targetUserId: String,
        targetClientType: String,
        reason: String,
    ) = withIOContext {
        val payload = JsonObject(
            mapOf(
                "action" to JsonPrimitive("unban_user"),
                "client_type" to JsonPrimitive(session.provider.apiValue),
                "access_token" to JsonPrimitive(session.accessToken),
                "target_user_id" to JsonPrimitive(targetUserId),
                "target_client_type" to JsonPrimitive(targetClientType),
                "reason" to JsonPrimitive(reason),
            ),
        )
        postJson("$baseUrl/users", payload)
    }

    suspend fun changeUserRole(
        session: CommentumOAuthSession,
        targetUserId: String,
        targetClientType: String,
        newRole: CommentumRole,
        reason: String? = null,
    ) = withIOContext {
        val payload = buildMap<String, JsonElement> {
            put("action", JsonPrimitive("change_role"))
            put("client_type", JsonPrimitive(session.provider.apiValue))
            put("access_token", JsonPrimitive(session.accessToken))
            put("target_user_id", JsonPrimitive(targetUserId))
            put("target_client_type", JsonPrimitive(targetClientType))
            put("role", JsonPrimitive(newRole.apiValue))
            reason?.trim()?.takeIf { it.isNotEmpty() }?.let { put("reason", JsonPrimitive(it)) }
        }
        postJson("$baseUrl/users", JsonObject(payload))
    }

    // endregion

    // region Announcements & Dashboard Staff (/announcements)

    suspend fun getPublishedAnnouncements(
        session: CommentumOAuthSession?,
        limit: Int = PUBLIC_ANNOUNCEMENTS_LIMIT,
    ): List<CommentAnnouncement> = withIOContext {
        val urlBuilder = "$baseUrl/announcements".toHttpUrl().newBuilder()
            .addQueryParameter("app_id", HIKARU_APP_ID)
            .addQueryParameter("status", "published")
            .addQueryParameter("include_read", "true")
            .addQueryParameter("limit", limit.coerceIn(1, ANNOUNCEMENTS_PAGE_LIMIT).toString())
            .addQueryParameter("_ts", System.currentTimeMillis().toString())
        val reqBuilder = Request.Builder().url(urlBuilder.build()).noCache().get()
        if (session != null) {
            reqBuilder
                .header("x-client-type", session.provider.apiValue)
                .header("x-access-token", session.accessToken)
        }
        val body = executeWithGuards(reqBuilder.build())
        CommentumApiParser.parseAnnouncements(body, json, fallbackStatus = "published")
    }

    suspend fun getPublicAnnouncementDetail(
        session: CommentumOAuthSession?,
        announcementId: Long,
    ): CommentAnnouncement? = withIOContext {
        val url = "$baseUrl/announcements/$announcementId".toHttpUrl().newBuilder()
            .addQueryParameter("app_id", HIKARU_APP_ID)
            .addQueryParameter("_ts", System.currentTimeMillis().toString())
            .build()
        val reqBuilder = Request.Builder().url(url).noCache().get()
        if (session != null) {
            reqBuilder
                .header("x-client-type", session.provider.apiValue)
                .header("x-access-token", session.accessToken)
        }
        val body = executeWithGuards(reqBuilder.build())
        CommentumApiParser.parseAnnouncementEnvelope(body, json)
    }

    suspend fun markAnnouncementViewed(
        session: CommentumOAuthSession?,
        identity: CommentumIdentity?,
        announcementId: Long,
    ) = withIOContext {
        val bodyMap = buildMap<String, JsonElement> {
            put("app_id", JsonPrimitive(HIKARU_APP_ID))
            if (session != null && identity != null && identity.userId.isNotBlank()) {
                put("client_type", JsonPrimitive(session.provider.apiValue))
                put("access_token", JsonPrimitive(session.accessToken))
                put("user_id", JsonPrimitive(identity.userId))
            }
        }
        postJson("$baseUrl/announcements/$announcementId/view", JsonObject(bodyMap))
    }

    suspend fun markAnnouncementRead(
        session: CommentumOAuthSession,
        announcementId: Long,
    ) = withIOContext {
        val payload = JsonObject(
            mapOf(
                "app_id" to JsonPrimitive(HIKARU_APP_ID),
                "client_type" to JsonPrimitive(session.provider.apiValue),
                "access_token" to JsonPrimitive(session.accessToken),
            ),
        )
        postJson("$baseUrl/announcements/$announcementId/read", payload)
    }

    suspend fun listAnnouncements(
        session: CommentumOAuthSession,
        status: String = "all",
    ): List<CommentAnnouncement> = withIOContext {
        val url = "$baseUrl/announcements".toHttpUrl().newBuilder()
            .addQueryParameter("app_id", HIKARU_APP_ID)
            .addQueryParameter("status", status)
            .addQueryParameter("include_read", "true")
            .addQueryParameter("limit", ANNOUNCEMENTS_PAGE_LIMIT.toString())
            .addQueryParameter("_ts", System.currentTimeMillis().toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .noCache()
            .header("x-client-type", session.provider.apiValue)
            .header("x-access-token", session.accessToken)
            .get()
            .build()
        val body = executeWithGuards(request)
        CommentumApiParser.parseAnnouncements(body, json, fallbackStatus = status)
    }

    suspend fun getAnnouncementDetail(
        session: CommentumOAuthSession,
        announcementId: Long,
    ): CommentAnnouncement? = withIOContext {
        val url = "$baseUrl/announcements/$announcementId".toHttpUrl().newBuilder()
            .addQueryParameter("app_id", HIKARU_APP_ID)
            .addQueryParameter("_ts", System.currentTimeMillis().toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .noCache()
            .header("x-client-type", session.provider.apiValue)
            .header("x-access-token", session.accessToken)
            .get()
            .build()
        val body = executeWithGuards(request)
        CommentumApiParser.parseAnnouncementEnvelope(body, json)
    }

    private fun encodeShortDescription(raw: String, appOnly: Boolean): String {
        val cleaned = raw.replace(APP_ONLY_MARKER, "").trim()
        return if (appOnly) "$cleaned$APP_ONLY_MARKER" else cleaned
    }

    suspend fun createAnnouncement(
        session: CommentumOAuthSession,
        draft: AnnouncementDraftPayload,
    ): CommentAnnouncement? = withIOContext {
        val payload = JsonObject(
            mapOf(
                "app_id" to JsonPrimitive(HIKARU_APP_ID),
                "title" to JsonPrimitive(draft.title.trim()),
                "short_description" to JsonPrimitive(encodeShortDescription(draft.shortDescription, draft.appOnly)),
                "full_content" to JsonPrimitive(draft.fullContent.replace(APP_ONLY_MARKER, "").trim()),
                "category" to JsonPrimitive(draft.category),
                "priority" to JsonPrimitive(draft.priority),
                "pinned" to JsonPrimitive(draft.pinned),
                "featured" to JsonPrimitive(draft.featured),
                "app_only" to JsonPrimitive(draft.appOnly),
                "placement" to JsonPrimitive(if (draft.appOnly) "app" else "all"),
                "scope" to JsonPrimitive(if (draft.appOnly) "app" else "all"),
                "publish" to JsonPrimitive(draft.publishImmediately),
            ),
        )
        val body = sendAnnouncementJson("POST", "$baseUrl/announcements", session, payload)
        CommentumApiParser.parseAnnouncementEnvelope(body, json)
    }

    suspend fun updateAnnouncement(
        session: CommentumOAuthSession,
        announcementId: Long,
        draft: AnnouncementDraftPayload,
    ): CommentAnnouncement? = withIOContext {
        val payload = JsonObject(
            mapOf(
                "title" to JsonPrimitive(draft.title.trim()),
                "short_description" to JsonPrimitive(encodeShortDescription(draft.shortDescription, draft.appOnly)),
                "full_content" to JsonPrimitive(draft.fullContent.replace(APP_ONLY_MARKER, "").trim()),
                "category" to JsonPrimitive(draft.category),
                "priority" to JsonPrimitive(draft.priority),
                "pinned" to JsonPrimitive(draft.pinned),
                "featured" to JsonPrimitive(draft.featured),
                "app_only" to JsonPrimitive(draft.appOnly),
                "placement" to JsonPrimitive(if (draft.appOnly) "app" else "all"),
                "scope" to JsonPrimitive(if (draft.appOnly) "app" else "all"),
            ),
        )
        val body = sendAnnouncementJson("PATCH", "$baseUrl/announcements/$announcementId", session, payload)
        CommentumApiParser.parseAnnouncementEnvelope(body, json)
    }

    suspend fun publishAnnouncement(
        session: CommentumOAuthSession,
        announcementId: Long,
    ) = withIOContext {
        sendAnnouncementJson("POST", "$baseUrl/announcements/$announcementId/publish", session, JsonObject(emptyMap()))
    }

    suspend fun archiveAnnouncement(
        session: CommentumOAuthSession,
        announcementId: Long,
    ) = withIOContext {
        sendAnnouncementJson("POST", "$baseUrl/announcements/$announcementId/archive", session, JsonObject(emptyMap()))
    }

    suspend fun deleteAnnouncement(
        session: CommentumOAuthSession,
        announcementId: Long,
    ) = withIOContext {
        val request = Request.Builder()
            .url("$baseUrl/announcements/$announcementId")
            .header("x-client-type", session.provider.apiValue)
            .header("x-access-token", session.accessToken)
            .delete()
            .build()
        executeWithGuards(request)
    }

    suspend fun getAnnouncementAnalytics(
        session: CommentumOAuthSession,
        announcementId: Long,
    ): CommentAnnouncementAnalytics? = withIOContext {
        val url = "$baseUrl/announcements/$announcementId/analytics".toHttpUrl().newBuilder()
            .addQueryParameter("app_id", HIKARU_APP_ID)
            .addQueryParameter("_ts", System.currentTimeMillis().toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .noCache()
            .header("x-client-type", session.provider.apiValue)
            .header("x-access-token", session.accessToken)
            .get()
            .build()
        val body = executeWithGuards(request)
        CommentumApiParser.parseAnnouncementAnalytics(body, json)
    }

    suspend fun listStaff(session: CommentumOAuthSession): List<CommentStaffMember> = withIOContext {
        val url = "$baseUrl/announcements/staff".toHttpUrl().newBuilder()
            .addQueryParameter("_ts", System.currentTimeMillis().toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .noCache()
            .header("x-client-type", session.provider.apiValue)
            .header("x-access-token", session.accessToken)
            .get()
            .build()
        val body = executeWithGuards(request)
        CommentumApiParser.parseStaffList(body, json)
    }

    suspend fun createStaff(
        session: CommentumOAuthSession,
        payload: StaffCreatePayload,
    ): CommentStaffMember? = withIOContext {
        val bodyMap = buildMap<String, JsonElement> {
            put("username", JsonPrimitive(payload.username.trim()))
            put("password", JsonPrimitive(payload.password))
            put("role", JsonPrimitive(payload.role.apiValue))
            put("display_name", JsonPrimitive(payload.displayName.trim().ifBlank { payload.username.trim() }))
            payload.linkedClientType?.takeIf { it.isNotBlank() }?.let {
                put("linked_client_type", JsonPrimitive(it.trim().lowercase()))
            }
            payload.linkedUserId?.takeIf { it.isNotBlank() }?.let {
                put("linked_user_id", JsonPrimitive(it.trim()))
            }
            payload.linkedUsername?.takeIf { it.isNotBlank() }?.let {
                put("linked_username", JsonPrimitive(it.trim()))
            }
        }
        val body = sendAnnouncementJson("POST", "$baseUrl/announcements/staff", session, JsonObject(bodyMap))
        CommentumApiParser.parseStaffEnvelope(body, json)
    }

    suspend fun updateStaff(
        session: CommentumOAuthSession,
        staffId: Long,
        payload: StaffUpdatePayload,
    ): CommentStaffMember? = withIOContext {
        val bodyMap = buildMap<String, JsonElement> {
            payload.displayName?.let { put("display_name", JsonPrimitive(it.trim())) }
            payload.role?.let { put("role", JsonPrimitive(it.apiValue)) }
            payload.isActive?.let { put("is_active", JsonPrimitive(it)) }
            payload.linkedClientType?.let { put("linked_client_type", JsonPrimitive(it.trim().lowercase())) }
            payload.linkedUserId?.let { put("linked_user_id", JsonPrimitive(it.trim())) }
            payload.linkedUsername?.let { put("linked_username", JsonPrimitive(it.trim())) }
            payload.password?.takeIf { it.isNotBlank() }?.let { put("password", JsonPrimitive(it)) }
        }
        val body = sendAnnouncementJson("PATCH", "$baseUrl/announcements/staff/$staffId", session, JsonObject(bodyMap))
        CommentumApiParser.parseStaffEnvelope(body, json)
    }

    suspend fun deleteStaff(
        session: CommentumOAuthSession,
        staffId: Long,
    ) = withIOContext {
        val request = Request.Builder()
            .url("$baseUrl/announcements/staff/$staffId")
            .header("x-client-type", session.provider.apiValue)
            .header("x-access-token", session.accessToken)
            .delete()
            .build()
        executeWithGuards(request)
    }

    // endregion

    /**
     * Queries AniList directly from the user's device to distinguish a genuinely expired/revoked
     * OAuth token from a transient 401 caused by Supabase Edge Functions hitting AniList rate limits.
     */
    suspend fun verifyAnilistTokenDirectly(accessToken: String): DirectAnilistTokenStatus = withIOContext {
        if (accessToken.isBlank()) return@withIOContext DirectAnilistTokenStatus.EXPIRED_OR_REVOKED
        val payload = JsonObject(mapOf("query" to JsonPrimitive("query { Viewer { id } }")))
        val request = Request.Builder()
            .url(ANILIST_GRAPHQL_URL)
            .noCache()
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        runCatching {
            client.newCall(request).await().use { response ->
                val body = response.body.string()
                val code = response.code
                val invalidTokenBody = body.contains("Invalid token", ignoreCase = true)
                when {
                    code == HTTP_OK && body.contains("\"Viewer\"") && !body.contains("\"Viewer\":null") -> {
                        DirectAnilistTokenStatus.VALID
                    }
                    code == CommentumApiException.HTTP_UNAUTHORIZED || (code == HTTP_BAD_REQUEST && invalidTokenBody) -> {
                        DirectAnilistTokenStatus.EXPIRED_OR_REVOKED
                    }
                    else -> DirectAnilistTokenStatus.INDETERMINATE
                }
            }
        }.getOrDefault(DirectAnilistTokenStatus.INDETERMINATE)
    }

    suspend fun fetchViewerAniListProfile(accessToken: String): LiveAniListProfile? = withIOContext {
        if (accessToken.isBlank()) return@withIOContext null
        val payload = JsonObject(
            mapOf("query" to JsonPrimitive("query { Viewer { id name avatar { large medium } } }")),
        )
        val request = Request.Builder()
            .url(ANILIST_GRAPHQL_URL)
            .noCache()
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        runCatching {
            client.newCall(request).await().use { response ->
                if (response.code == CommentumApiException.HTTP_TOO_MANY_REQUESTS) {
                    AniListProfileCache.noteRateLimited(response.header("Retry-After")?.toLongOrNull())
                    return@use null
                }
                if (!response.isSuccessful) return@use null
                val body = response.body.string()
                val viewer = (json.parseToJsonElement(body) as? JsonObject)
                    ?.get("data") as? JsonObject
                val userObj = viewer?.get("Viewer") as? JsonObject ?: return@use null
                val id = userObj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@use null
                val name = userObj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val avatarObj = userObj["avatar"] as? JsonObject
                val avatarUrl = avatarObj?.get("large")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: avatarObj?.get("medium")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                LiveAniListProfile(userId = id, name = name, avatarUrl = avatarUrl)
            }
        }.getOrNull()
    }

    suspend fun fetchAniListProfilesBatch(userIds: List<String>): List<LiveAniListProfile> = withIOContext {
        val validIds = userIds.mapNotNull { it.trim().toLongOrNull()?.takeIf { n -> n > 0L } }.distinct()
        if (validIds.isEmpty()) return@withIOContext emptyList()
        val fields = validIds.joinToString(" ") { id ->
            "u$id: User(id: $id) { id name avatar { large medium } }"
        }
        val payload = JsonObject(mapOf("query" to JsonPrimitive("query { $fields }")))
        val request = Request.Builder()
            .url(ANILIST_GRAPHQL_URL)
            .noCache()
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        runCatching {
            client.newCall(request).await().use { response ->
                if (response.code == CommentumApiException.HTTP_TOO_MANY_REQUESTS) {
                    AniListProfileCache.noteRateLimited(response.header("Retry-After")?.toLongOrNull())
                    return@use emptyList()
                }
                if (!response.isSuccessful) return@use emptyList()
                val body = response.body.string()
                val dataObj = (json.parseToJsonElement(body) as? JsonObject)
                    ?.get("data") as? JsonObject ?: return@use emptyList()
                validIds.mapNotNull { id ->
                    val userObj = dataObj["u$id"] as? JsonObject ?: return@mapNotNull null
                    val resolvedId = userObj["id"]?.jsonPrimitive?.contentOrNull ?: id.toString()
                    val name = userObj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val avatarObj = userObj["avatar"] as? JsonObject
                    val avatarUrl = avatarObj?.get("large")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: avatarObj?.get("medium")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    LiveAniListProfile(userId = resolvedId, name = name, avatarUrl = avatarUrl)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun Request.Builder.noCache(): Request.Builder = this
        .cacheControl(CacheControl.FORCE_NETWORK)
        .header("Cache-Control", "no-cache, no-store, must-revalidate")
        .header("Pragma", "no-cache")

    private suspend fun postJson(url: String, body: JsonObject): String {
        val request = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return executeWithGuards(request)
    }

    private suspend fun sendAnnouncementJson(
        method: String,
        url: String,
        session: CommentumOAuthSession,
        body: JsonObject,
    ): String {
        val request = Request.Builder()
            .url(url)
            .header("x-client-type", session.provider.apiValue)
            .header("x-access-token", session.accessToken)
            .method(method, body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return executeWithGuards(request)
    }

    private suspend fun executeWithGuards(request: Request): String {
        val now = System.currentTimeMillis()
        val blockedUntil = rateLimitUntilMs.get()
        if (now < blockedUntil) {
            val remaining = ((blockedUntil - now) / MILLIS_PER_SECOND).coerceAtLeast(1L)
            throw CommentumRateLimitException(remaining)
        }
        client.newCall(request).await().use { response ->
            val rawBody = response.body.string()
            val code = response.code
            if (code == CommentumApiException.HTTP_UNAUTHORIZED) {
                throw CommentumUnauthorizedException(
                    CommentumApiParser.parseErrorMessage(code, rawBody, json),
                )
            }
            if (code == CommentumApiException.HTTP_FORBIDDEN) {
                throw CommentumForbiddenException(
                    CommentumApiParser.parseErrorMessage(code, rawBody, json),
                )
            }
            if (code == CommentumApiException.HTTP_TOO_MANY_REQUESTS) {
                val retryAfter = response.header("Retry-After")?.toLongOrNull() ?: DEFAULT_RETRY_AFTER_SECONDS
                val clamped = retryAfter.coerceIn(MIN_RETRY_AFTER_SECONDS, MAX_RETRY_AFTER_SECONDS)
                rateLimitUntilMs.set(System.currentTimeMillis() + clamped * MILLIS_PER_SECOND)
                throw CommentumRateLimitException(
                    retryAfterSeconds = clamped,
                    message = CommentumApiParser.parseErrorMessage(code, rawBody, json),
                )
            }
            if (!response.isSuccessful) {
                throw CommentumApiException(
                    statusCode = code,
                    message = CommentumApiParser.parseErrorMessage(code, rawBody, json),
                )
            }
            return rawBody
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://zlozrvndksllbijznuho.supabase.co/functions/v1"
        const val HIKARU_APP_ID = "hikaru"
        const val APP_ONLY_MARKER = "\u200B\u2060\u200B"
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        private const val HTTP_OK = 200
        private const val HTTP_BAD_REQUEST = 400
        private const val TIMEOUT_SECONDS = 25L
        private const val MAX_PAGE_LIMIT = 50
        private const val MAX_USER_LIST_LIMIT = 100
        private const val ANNOUNCEMENTS_PAGE_LIMIT = 50
        private const val PUBLIC_ANNOUNCEMENTS_LIMIT = 25
        private const val MILLIS_PER_SECOND = 1000L
        private const val DEFAULT_RETRY_AFTER_SECONDS = 15L
        private const val MIN_RETRY_AFTER_SECONDS = 1L
        private const val MAX_RETRY_AFTER_SECONDS = 120L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
