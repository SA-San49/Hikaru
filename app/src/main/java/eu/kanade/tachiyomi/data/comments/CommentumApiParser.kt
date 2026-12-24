package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncementAnalytics
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentModerationActionRecord
import eu.kanade.tachiyomi.data.comments.model.CommentModerationUser
import eu.kanade.tachiyomi.data.comments.model.CommentPublicUser
import eu.kanade.tachiyomi.data.comments.model.CommentReportDetail
import eu.kanade.tachiyomi.data.comments.model.CommentReportQueueItem
import eu.kanade.tachiyomi.data.comments.model.CommentStaffMember
import eu.kanade.tachiyomi.data.comments.model.CommentUserHistory
import eu.kanade.tachiyomi.data.comments.model.CommentUserStats
import eu.kanade.tachiyomi.data.comments.model.CommentsPage
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumProvider
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import eu.kanade.tachiyomi.data.comments.model.VoteResult
import kotlinx.collections.immutable.toImmutableList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

@Suppress("TooManyFunctions")
internal object CommentumApiParser {

    private const val MAX_PLAIN_ERROR_LENGTH = 180

    fun parseErrorMessage(statusCode: Int, body: String, json: Json): String {
        val trimmed = body.trim()
        if (trimmed.isNotEmpty()) {
            val extracted = runCatching {
                val root = json.parseToJsonElement(trimmed).jsonObject
                extractStringField(root, "error")
                    ?: extractStringField(root, "message")
                    ?: extractStringField(root, "detail")
            }.getOrNull()
            if (!extracted.isNullOrBlank()) return extracted
            val looksLikeHtml = trimmed.startsWith("<") && trimmed.contains(">")
            if (!looksLikeHtml) {
                return trimmed.replace(Regex("\\s+"), " ").take(MAX_PLAIN_ERROR_LENGTH)
            }
        }
        return "Request failed (HTTP $statusCode)"
    }

    private fun extractStringField(obj: JsonObject, key: String): String? {
        val el = obj[key] ?: return null
        if (el is JsonNull) return null
        return when (el) {
            is JsonPrimitive -> el.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            is JsonObject -> {
                el["message"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    ?: el["error"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
            else -> null
        }
    }

    fun parseMediaPage(
        rawBody: String,
        json: Json,
        identity: CommentumIdentity?,
    ): CommentsPage {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val commentsArray = root["comments"] as? JsonArray ?: JsonArray(emptyList())
        val parsedComments = commentsArray.mapNotNull { el ->
            (el as? JsonObject)?.let { parseComment(it, identity) }
        }
        val pagination = root["pagination"] as? JsonObject
        val stats = root["stats"] as? JsonObject
        val page = pagination?.intField("page") ?: 1
        val limit = pagination?.intField("limit") ?: CommentsPage.DEFAULT_PAGE_LIMIT
        val total = pagination?.intField("total") ?: parsedComments.size
        val totalPages = (pagination?.intField("totalPages") ?: 1).coerceAtLeast(1)
        val mediaCount = stats?.intField("commentCount") ?: total
        return CommentsPage(
            comments = parsedComments,
            page = page,
            limit = limit,
            total = total,
            totalPages = totalPages,
            mediaCommentCount = mediaCount,
        )
    }

    fun parseCommentFromEnvelope(
        rawBody: String,
        json: Json,
        identity: CommentumIdentity?,
    ): CommentItem? {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val commentObj = root["comment"] as? JsonObject ?: root
        if (commentObj["id"] == null && commentObj["comment_id"] == null) return null
        return parseComment(commentObj, identity)
    }

    fun parseComment(
        obj: JsonObject,
        identity: CommentumIdentity?,
    ): CommentItem {
        val id = obj.longField("id") ?: obj.longField("comment_id") ?: 0L
        val clientType = obj.strField("client_type")
            ?: obj.strField("clientType")
            ?: CommentumProvider.ANILIST.apiValue
        val userId = obj.strField("user_id") ?: obj.strField("userId") ?: ""
        val mediaId = obj.longField("media_id") ?: obj.longField("mediaId") ?: 0L
        val parentId = obj.longField("parent_id") ?: obj.longField("parent_comment_id")
        val content = obj.strField("content").orEmpty()
        val createdAt = obj.strField("created_at") ?: obj.strField("timestamp").orEmpty()
        val updatedAt = obj.strField("updated_at").orEmpty()
        val deleted = obj.boolField("deleted")
        val pinned = obj.boolField("pinned")
        val locked = obj.boolField("locked")
        val edited = obj.boolField("edited")
        val editCount = obj.intField("edit_count") ?: 0
        val upvotes = obj.intField("upvotes") ?: 0
        val downvotes = obj.intField("downvotes") ?: 0
        val voteScore = obj.intField("vote_score") ?: (upvotes - downvotes)
        val linkedAnilistUsername = ((obj["linked_accounts"] as? JsonObject)
            ?.get("anilist") as? JsonObject)
            ?.strField("username")
            ?.takeIf { it.isNotBlank() }
        val username = if (clientType.equals(CommentumProvider.ANILIST.apiValue, ignoreCase = true)) {
            linkedAnilistUsername ?: obj.strField("username").orEmpty()
        } else {
            obj.strField("username").orEmpty()
        }
        val avatar = obj.strField("user_avatar") ?: obj.strField("profile_picture_url")
        val role = CommentumRole.fromApi(obj.strField("user_role") ?: obj.strField("role"))
        val tagsList = parseTags(obj)
        val parsedTag = obj.intField("tag")
            ?: tagsList.firstNotNullOfOrNull { parseEpisodeTagNumber(it) }
        val userVotes = parseUserVotes(obj["user_votes"])
        val resolvedVote = CommentItem.resolveUserVote(userVotes, clientType, identity)
        val repliesArray = obj["replies"] as? JsonArray ?: JsonArray(emptyList())
        val parsedReplies = repliesArray.mapNotNull { el ->
            (el as? JsonObject)?.let { parseComment(it, identity) }
        }
        val explicitReplyCount = obj.intField("reply_count") ?: parsedReplies.size
        return CommentItem(
            commentId = id,
            clientType = clientType,
            userId = userId,
            mediaId = mediaId,
            parentCommentId = parentId,
            content = content,
            timestamp = createdAt,
            updatedAt = updatedAt,
            deleted = deleted,
            pinned = pinned,
            locked = locked,
            edited = edited,
            editCount = editCount,
            tag = parsedTag,
            tags = tagsList,
            upvotes = upvotes,
            downvotes = downvotes,
            voteScore = voteScore,
            userVoteType = resolvedVote,
            username = username,
            profilePictureUrl = avatar,
            userRole = role,
            replyCount = maxOf(explicitReplyCount, parsedReplies.size),
            replies = parsedReplies,
            userVotes = userVotes,
        )
    }

    private fun parseTags(obj: JsonObject): List<String> {
        val rawTags = obj["tags"] as? JsonArray
        if (rawTags != null) {
            return rawTags.mapNotNull { it.asNonBlankString() }
        }
        val singleTag = obj.strField("tag")
        return if (!singleTag.isNullOrBlank()) listOf(singleTag) else emptyList()
    }

    private fun parseEpisodeTagNumber(raw: String): Int? {
        val trimmed = raw.trim()
        trimmed.toIntOrNull()?.let { return it }
        val match = Regex("""(?i)^(?:ep|episode)\s*#?\s*(\d+)$""").find(trimmed)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun parseUserVotes(el: JsonElement?): Map<String, String> {
        val obj = el as? JsonObject ?: return emptyMap()
        val result = LinkedHashMap<String, String>(obj.size)
        for ((k, v) in obj) {
            val value = v.asNonBlankString()
            if (value != null) {
                result[k] = value
            }
        }
        return result
    }

    fun parseVoteResult(rawBody: String, json: Json): VoteResult {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val upvotes = root.intField("upvotes") ?: 0
        val downvotes = root.intField("downvotes") ?: 0
        val voteScore = root.intField("voteScore") ?: root.intField("vote_score") ?: (upvotes - downvotes)
        val userVote = CommentItem.voteStringToInt(root.strField("userVote") ?: root.strField("user_vote"))
        return VoteResult(
            voteScore = voteScore,
            upvotes = upvotes,
            downvotes = downvotes,
            userVoteType = userVote,
        )
    }

    fun parseRoleIdentity(
        rawBody: String,
        json: Json,
        provider: CommentumProvider,
        fingerprint: String,
    ): CommentumIdentity {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val userObj = root["user"] as? JsonObject
        val modObj = root["moderator"] as? JsonObject
        val roleRaw = root.strField("role")
            ?: userObj?.strField("role")
            ?: modObj?.strField("role")
        val userId = userObj?.strField("id")
            ?: modObj?.strField("id")
            ?: ""
        val username = userObj?.strField("username")
            ?: modObj?.strField("username")
            ?: ""
        val avatar = userObj?.strField("avatar") ?: userObj?.strField("user_avatar")
        return CommentumIdentity(
            provider = provider,
            userId = userId,
            username = username,
            avatarUrl = avatar,
            role = CommentumRole.fromApi(roleRaw),
            isBanned = userObj?.boolField("banned") == true,
            isMuted = userObj?.boolField("muted") == true,
            isShadowBanned = userObj?.boolField("shadow_banned") == true,
            warnings = userObj?.intField("warnings") ?: 0,
            sessionFingerprint = fingerprint,
        )
    }

    fun parseProfileIntoIdentity(
        rawBody: String,
        json: Json,
        base: CommentumIdentity,
    ): CommentumIdentity {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val userObj = root["user"] as? JsonObject ?: root["profile"] as? JsonObject ?: return base
        val profileRole = (userObj.strField("role") ?: userObj.strField("user_role"))?.let(CommentumRole::fromApi)
        // Only authoritative get_role may grant staff permissions; profile may only match or downgrade.
        val mergedRole = if (profileRole != null && profileRole.rank < base.role.rank) {
            profileRole
        } else {
            base.role
        }
        return base.copy(
            userId = userObj.strField("id")?.takeIf { it.isNotBlank() } ?: base.userId,
            username = userObj.strField("username")?.takeIf { it.isNotBlank() } ?: base.username,
            avatarUrl = userObj.strField("avatar") ?: userObj.strField("user_avatar") ?: base.avatarUrl,
            role = mergedRole,
            isBanned = if (userObj.containsKey("banned")) userObj.boolField("banned") else base.isBanned,
            isMuted = if (userObj.containsKey("muted")) userObj.boolField("muted") else base.isMuted,
            isShadowBanned = if (userObj.containsKey("shadow_banned")) userObj.boolField("shadow_banned") else base.isShadowBanned,
            warnings = userObj.intField("warnings") ?: base.warnings,
        )
    }

    fun parsePublicUsers(rawBody: String, json: Json): List<CommentPublicUser> {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val arr = root["users"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj.strField("id") ?: return@mapNotNull null
            val username = obj.strField("username") ?: return@mapNotNull null
            CommentPublicUser(
                userId = id,
                username = username,
                avatarUrl = obj.strField("avatar"),
                clientType = obj.strField("client_type") ?: CommentumProvider.ANILIST.apiValue,
            )
        }
    }

    fun parseReportsQueue(rawBody: String, json: Json): List<CommentReportQueueItem> {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val arr = root["reports"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val commentId = obj.longField("commentId") ?: obj.longField("comment_id") ?: return@mapNotNull null
            val author = obj["author"] as? JsonObject
            val media = obj["media"] as? JsonObject
            val detailsArr = obj["reports"] as? JsonArray ?: JsonArray(emptyList())
            val details = detailsArr.mapNotNull { d ->
                val dObj = d as? JsonObject ?: return@mapNotNull null
                CommentReportDetail(
                    reporterId = dObj.strField("reporter_id").orEmpty(),
                    reporterUsername = dObj.strField("reporter_username") ?: "User",
                    reporterAvatar = dObj.strField("reporter_avatar"),
                    reason = dObj.strField("reason") ?: "other",
                    notes = dObj.strField("notes"),
                    status = dObj.strField("status") ?: "pending",
                    createdAt = dObj.strField("created_at").orEmpty(),
                )
            }.toImmutableList()
            CommentReportQueueItem(
                commentId = commentId,
                content = obj.strField("content").orEmpty(),
                authorId = author?.strField("id").orEmpty(),
                authorUsername = author?.strField("username") ?: "User",
                authorAvatar = author?.strField("avatar"),
                authorClientType = author?.strField("client_type") ?: CommentumProvider.ANILIST.apiValue,
                mediaId = media?.strField("id").orEmpty(),
                mediaTitle = media?.strField("title").orEmpty(),
                createdAt = obj.strField("createdAt") ?: obj.strField("created_at").orEmpty(),
                totalReports = obj.intField("totalReports") ?: details.size,
                reportStatus = obj.strField("reportStatus") ?: "pending",
                reports = details,
            )
        }
    }

    fun parseModerationUsers(rawBody: String, json: Json): List<CommentModerationUser> {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val arr = root["users"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            (el as? JsonObject)?.let(::parseModerationUser)
        }
    }

    fun parseModerationUser(obj: JsonObject): CommentModerationUser {
        return CommentModerationUser(
            userId = obj.strField("id") ?: obj.strField("user_id") ?: obj.strField("commentum_user_id").orEmpty(),
            username = obj.strField("username") ?: obj.strField("commentum_username") ?: "User",
            avatarUrl = obj.strField("avatar") ?: obj.strField("commentum_user_avatar"),
            clientType = obj.strField("client_type")
                ?: obj.strField("commentum_client_type")
                ?: CommentumProvider.ANILIST.apiValue,
            role = CommentumRole.fromApi(obj.strField("role") ?: obj.strField("commentum_user_role")),
            banned = obj.boolField("banned") || obj.boolField("commentum_user_banned"),
            bannedUntil = obj.strField("banned_until") ?: obj.strField("commentum_user_banned_until"),
            muted = obj.boolField("muted") || obj.boolField("commentum_user_muted"),
            mutedUntil = obj.strField("muted_until") ?: obj.strField("commentum_user_muted_until"),
            shadowBanned = obj.boolField("shadow_banned") || obj.boolField("commentum_user_shadow_banned"),
            shadowBannedUntil = obj.strField("shadow_banned_until")
                ?: obj.strField("commentum_user_shadow_banned_until"),
            warnings = obj.intField("warnings") ?: obj.intField("commentum_user_warnings") ?: 0,
            commentCount = obj.intField("comment_count") ?: obj.intField("commentCount") ?: 0,
            createdAt = obj.strField("created_at"),
        )
    }

    fun parseUserHistory(rawBody: String, json: Json, identity: CommentumIdentity?): CommentUserHistory? {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val userObj = root["user"] as? JsonObject ?: return null
        val user = parseModerationUser(userObj)
        val historyArr = root["history"] as? JsonArray ?: JsonArray(emptyList())
        val actionsList = mutableListOf<CommentModerationActionRecord>()
        val historyComments = mutableListOf<CommentItem>()
        historyArr.forEachIndexed { idx, el ->
            val obj = el as? JsonObject ?: return@forEachIndexed
            val actionType = obj.strField("action") ?: obj.strField("action_type") ?: "action"
            if (actionType.equals("comment", ignoreCase = true) && obj["content"] != null) {
                historyComments.add(
                    parseComment(obj, identity).copy(
                        userId = user.userId,
                        username = user.username,
                        clientType = user.clientType,
                    ),
                )
            } else {
                actionsList.add(
                    CommentModerationActionRecord(
                        id = obj.strField("id") ?: "hist-$idx",
                        action = actionType,
                        reason = obj.strField("reason") ?: obj.strField("moderation_reason"),
                        moderatorName = obj.strField("moderator_username")
                            ?: obj.strField("moderator_name")
                            ?: obj.strField("moderator_id"),
                        createdAt = obj.strField("created_at") ?: obj.strField("timestamp").orEmpty(),
                    ),
                )
            }
        }
        val explicitCommentsArr = root["comments"] as? JsonArray ?: JsonArray(emptyList())
        val explicitComments = explicitCommentsArr.mapNotNull { el ->
            (el as? JsonObject)?.let { parseComment(it, identity) }
        }
        val mergedComments = (explicitComments + historyComments)
            .distinctBy { it.commentId }
            .toImmutableList()
        val count = root.intField("commentCount") ?: mergedComments.size
        return CommentUserHistory(
            user = user,
            actions = actionsList.toImmutableList(),
            recentComments = mergedComments,
            commentCount = count,
        )
    }

    fun parseUserStats(rawBody: String, json: Json): CommentUserStats {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val statsEl = root["stats"]
        val statsObj = when (statsEl) {
            is JsonObject -> statsEl
            is JsonArray -> statsEl.firstOrNull() as? JsonObject
            else -> null
        } ?: return CommentUserStats()
        return CommentUserStats(
            totalUsers = statsObj.intField("total_users") ?: statsObj.intField("totalUsers") ?: 0,
            activeUsers = statsObj.intField("active_users") ?: statsObj.intField("activeUsers") ?: 0,
            bannedUsers = statsObj.intField("banned_users") ?: statsObj.intField("bannedUsers") ?: 0,
            mutedUsers = statsObj.intField("muted_users") ?: statsObj.intField("mutedUsers") ?: 0,
            shadowBannedUsers = statsObj.intField("shadow_banned_users")
                ?: statsObj.intField("shadowBannedUsers")
                ?: 0,
            totalComments = statsObj.intField("total_comments") ?: statsObj.intField("totalComments") ?: 0,
            rawSummary = statsObj.toString(),
        )
    }

    fun parseAnnouncements(
        rawBody: String,
        json: Json,
        fallbackStatus: String? = null,
    ): List<CommentAnnouncement> {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val arr = root["announcements"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            (el as? JsonObject)?.let { parseAnnouncement(it, fallbackStatus) }
        }
    }

    fun parseAnnouncementEnvelope(rawBody: String, json: Json): CommentAnnouncement? {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val obj = root["announcement"] as? JsonObject ?: root
        if (obj["id"] == null) return null
        return parseAnnouncement(obj)
    }

    fun parseAnnouncement(
        obj: JsonObject,
        fallbackStatus: String? = null,
    ): CommentAnnouncement {
        val inferredStatus = fallbackStatus?.takeIf { it != "all" }
            ?: if (obj.strField("published_at") != null) "published" else "draft"
        val rawAuthorRole = obj.strField("author_role")
            ?: obj.strField("role")
            ?: obj.strField("staff_role")
        val resolvedRole = rawAuthorRole
            ?.let { CommentumRole.fromApi(it) }
            ?.takeIf { it.isStaff }
        val rawShort = obj.strField("short_description").orEmpty()
        val rawFull = obj.strField("full_content").orEmpty()
        val rawCategory = obj.strField("category") ?: "general"
        val rawPlacement = obj.strField("placement") ?: obj.strField("scope")
        val isAppOnly = obj.boolField("app_only") ||
            rawPlacement.equals("app", ignoreCase = true) ||
            rawPlacement.equals("app_only", ignoreCase = true) ||
            rawCategory.equals("app", ignoreCase = true) ||
            rawCategory.equals("app_only", ignoreCase = true) ||
            rawShort.contains(CommentumApi.APP_ONLY_MARKER) ||
            rawFull.contains(CommentumApi.APP_ONLY_MARKER)
        return CommentAnnouncement(
            id = obj.longField("id") ?: 0L,
            appId = obj.strField("app_id") ?: "hikaru",
            title = obj.strField("title").orEmpty(),
            shortDescription = rawShort.replace(CommentumApi.APP_ONLY_MARKER, "").trim(),
            fullContent = rawFull.replace(CommentumApi.APP_ONLY_MARKER, "").trim(),
            category = rawCategory,
            status = obj.strField("status") ?: inferredStatus,
            priority = obj.intField("priority") ?: 0,
            pinned = obj.boolField("pinned"),
            featured = obj.boolField("featured"),
            appOnly = isAppOnly,
            authorName = obj.strField("author_name").orEmpty(),
            authorId = obj.strField("author_id")
                ?: obj.strField("user_id")
                ?: obj.strField("created_by"),
            authorAvatar = obj.strField("author_avatar") ?: obj.strField("avatar_url"),
            authorRole = resolvedRole,
            viewCount = obj.intField("view_count") ?: 0,
            isRead = obj.boolField("is_read"),
            publishedAt = obj.strField("published_at"),
            expiresAt = obj.strField("expires_at"),
        )
    }

    fun parseModerationQueueComments(
        rawBody: String,
        json: Json,
        identity: CommentumIdentity?,
    ): List<CommentItem> {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val arr = root["comments"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            (el as? JsonObject)?.let { parseComment(it, identity) }
        }
    }

    fun parseAnnouncementAnalytics(rawBody: String, json: Json): CommentAnnouncementAnalytics? {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val ann = root["announcement"] as? JsonObject
        val analytics = root["analytics"] as? JsonObject ?: root
        val id = ann?.longField("id") ?: analytics.longField("announcement_id") ?: 0L
        val title = ann?.strField("title") ?: analytics.strField("title").orEmpty()
        val views = ann?.intField("view_count") ?: analytics.intField("view_count") ?: 0
        val reads = analytics.intField("total_reads")
            ?: analytics.intField("read_count")
            ?: (root["reads"] as? JsonArray)?.size
            ?: 0
        return CommentAnnouncementAnalytics(
            announcementId = id,
            title = title,
            viewCount = views,
            readCount = reads,
        )
    }

    fun parseStaffList(rawBody: String, json: Json): List<CommentStaffMember> {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val arr = root["staff"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            (el as? JsonObject)?.let(::parseStaffMember)
        }
    }

    fun parseStaffEnvelope(rawBody: String, json: Json): CommentStaffMember? {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val obj = root["staff"] as? JsonObject ?: root
        if (obj["id"] == null) return null
        return parseStaffMember(obj)
    }

    fun parseStaffMember(obj: JsonObject): CommentStaffMember {
        return CommentStaffMember(
            id = obj.longField("id") ?: 0L,
            username = obj.strField("username").orEmpty(),
            displayName = obj.strField("display_name") ?: obj.strField("username").orEmpty(),
            role = CommentumRole.fromApi(obj.strField("role")),
            avatarUrl = obj.strField("avatar_url"),
            linkedClientType = obj.strField("linked_client_type"),
            linkedUserId = obj.strField("linked_user_id"),
            linkedUsername = obj.strField("linked_username"),
            isActive = if (obj.containsKey("is_active")) obj.boolField("is_active") else true,
            lastLoginAt = obj.strField("last_login_at"),
        )
    }

    private fun JsonObject.strField(key: String): String? = this[key]?.asNonBlankString()

    private fun JsonObject.intField(key: String): Int? {
        val prim = this[key] as? JsonPrimitive ?: return null
        if (prim is JsonNull) return null
        return prim.intOrNull ?: prim.contentOrNull?.toIntOrNull()
    }

    private fun JsonObject.longField(key: String): Long? {
        val prim = this[key] as? JsonPrimitive ?: return null
        if (prim is JsonNull) return null
        return prim.longOrNull ?: prim.contentOrNull?.toLongOrNull()
    }

    private fun JsonObject.boolField(key: String): Boolean {
        val prim = this[key] as? JsonPrimitive ?: return false
        if (prim is JsonNull) return false
        prim.booleanOrNull?.let { return it }
        prim.intOrNull?.let { return it != 0 }
        return prim.contentOrNull.equals("true", ignoreCase = true)
    }

    private fun JsonElement.asNonBlankString(): String? {
        val prim = this as? JsonPrimitive ?: return null
        if (prim is JsonNull) return null
        return prim.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }
}
