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
import eu.kanade.tachiyomi.data.comments.model.CommentumRoleState
import eu.kanade.tachiyomi.data.comments.model.ResolvedCommentMedia
import eu.kanade.tachiyomi.data.comments.model.VoteResult
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Single repository layer between Hikaru UI and Commentum v2 API.
 *
 * Manages live backend role verification (`POST /users` `get_role`), clears role state on logout
 * or account switch, and re-verifies role automatically on 401/403 responses.
 */
@Suppress("TooManyFunctions")
class CommentsRepository(
    private val api: CommentumApi,
    private val authProvider: CommentumAuthProvider,
) {
    private val _roleState = MutableStateFlow<CommentumRoleState>(CommentumRoleState.Idle)
    val roleState: StateFlow<CommentumRoleState> = _roleState.asStateFlow()

    private val roleMutex = Mutex()
    private var lastVerifiedAtMs: Long = 0L
    private var cachedStaffMembers: List<CommentStaffMember> = emptyList()
    private var cachedStaffAtMs: Long = 0L

    private val _deletedAnnouncementIds = MutableStateFlow<Set<Long>>(emptySet())
    private val _announcementSyncVersion = MutableStateFlow(0L)
    val announcementSyncVersion: StateFlow<Long> = _announcementSyncVersion.asStateFlow()

    fun currentDeletedAnnouncementIds(): Set<Long> = _deletedAnnouncementIds.value

    fun currentAnnouncementSyncVersion(): Long = _announcementSyncVersion.value

    fun notifyAnnouncementDeleted(announcementId: Long) {
        _deletedAnnouncementIds.update { it + announcementId }
        _announcementSyncVersion.update { it + 1L }
    }

    fun notifyAnnouncementsChanged() {
        _announcementSyncVersion.update { it + 1L }
    }

    val currentIdentity: CommentumIdentity?
        get() {
            val session = authProvider.activeSession() ?: return null
            val verified = (_roleState.value as? CommentumRoleState.Verified)?.identity ?: return null
            return verified.takeIf {
                it.sessionFingerprint.isNotBlank() && it.sessionFingerprint == session.fingerprint
            }
        }

    val currentRole: CommentumRole
        get() = currentIdentity?.role ?: CommentumRole.USER

    fun availableProviders(): List<CommentumProvider> =
        authProvider.availableSessions().map { it.provider }

    fun hasAnyLoggedInProvider(): Boolean = authProvider.hasAnyLoggedInProvider()

    fun activeOAuthSession(): CommentumOAuthSession? = authProvider.activeSession()

    fun clearSessionState() {
        lastVerifiedAtMs = 0L
        _roleState.value = CommentumRoleState.SignedOut
    }

    suspend fun switchProvider(provider: CommentumProvider): CommentumRoleState {
        authProvider.setPreferredProvider(provider)
        clearSessionState()
        return refreshRole(force = true)
    }

    /**
     * Resolves the authenticated user's verified role from Commentum v2 (`POST /users` `get_role`).
     * Immediately clears cached state when signed out or when the active tracker account changes.
     */
    suspend fun refreshRole(force: Boolean = false): CommentumRoleState = roleMutex.withLock {
        val session = authProvider.activeSession()
        if (session == null) {
            lastVerifiedAtMs = 0L
            _roleState.value = CommentumRoleState.SignedOut
            return@withLock CommentumRoleState.SignedOut
        }
        val existing = (_roleState.value as? CommentumRoleState.Verified)?.identity
        val sameAccount = existing != null && existing.sessionFingerprint == session.fingerprint
        val now = System.currentTimeMillis()
        if (!force && sameAccount && !existing?.avatarUrl.isNullOrBlank() && now - lastVerifiedAtMs < ROLE_FRESH_WINDOW_MS) {
            // Still check lightweight live AniList viewer profile once per minute so avatar/name
            // changes on AniList appear immediately in the composer and across comments.
            val cachedViewer = AniListProfileCache.getFreshViewer(existing!!.userId)
            if (cachedViewer != null) {
                val refreshed = existing.copy(
                    username = cachedViewer.name.ifBlank { existing.username },
                    avatarUrl = cachedViewer.avatarUrl ?: existing.avatarUrl,
                )
                if (refreshed != existing) {
                    _roleState.value = CommentumRoleState.Verified(refreshed)
                }
                return@withLock CommentumRoleState.Verified(refreshed)
            }
            val liveViewer = runCatching { api.fetchViewerAniListProfile(session.accessToken) }.getOrNull()
            if (liveViewer != null) {
                AniListProfileCache.putViewer(liveViewer)
                val updated = existing.copy(
                    userId = liveViewer.userId.ifBlank { existing.userId },
                    username = liveViewer.name.ifBlank { existing.username },
                    avatarUrl = liveViewer.avatarUrl ?: existing.avatarUrl,
                )
                val verified = CommentumRoleState.Verified(updated)
                _roleState.value = verified
                return@withLock verified
            }
            return@withLock CommentumRoleState.Verified(existing)
        }
        if (!sameAccount) {
            // Immediately drop stale role from any previous account before hitting network.
            _roleState.value = CommentumRoleState.Loading
        }
        val knownAvatar = existing?.takeIf { sameAccount }?.avatarUrl
        return@withLock runCatching {
            val (baseIdentity, liveViewer) = coroutineScope {
                val roleDeferred = async { executeWithAuthRecovery(session) { api.getRole(session) } }
                val viewerDeferred = async {
                    runCatching { api.fetchViewerAniListProfile(session.accessToken) }.getOrNull()
                }
                roleDeferred.await() to viewerDeferred.await()
            }
            if (liveViewer != null) {
                AniListProfileCache.putViewer(liveViewer)
            }
            val enriched = baseIdentity.copy(
                userId = liveViewer?.userId?.takeIf { it.isNotBlank() } ?: baseIdentity.userId,
                username = liveViewer?.name?.takeIf { it.isNotBlank() } ?: baseIdentity.username,
                avatarUrl = liveViewer?.avatarUrl?.takeIf { it.isNotBlank() }
                    ?: baseIdentity.avatarUrl?.takeIf { it.isNotBlank() }
                    ?: knownAvatar,
            )
            lastVerifiedAtMs = System.currentTimeMillis()
            val verified = CommentumRoleState.Verified(enriched)
            _roleState.value = verified
            verified
        }.getOrElse { err ->
            if (err is CommentumTransientAuthException && sameAccount && existing != null) {
                return@getOrElse CommentumRoleState.Verified(existing)
            }
            lastVerifiedAtMs = 0L
            val isUnauth = err is CommentumUnauthorizedException
            val errorState = CommentumRoleState.Error(
                message = err.message ?: "Failed to verify account role.",
                isUnauthorized = isUnauth,
            )
            _roleState.value = errorState
            errorState
        }
    }

    suspend fun getMediaComments(
        mediaId: Long,
        page: Int = 1,
        limit: Int = CommentsPage.DEFAULT_PAGE_LIMIT,
        sort: CommentSort = CommentSort.NEWEST,
    ): CommentsPage {
        val provider = activeOAuthSession()?.provider ?: CommentumProvider.ANILIST
        val pageResult = api.getMediaComments(
            mediaId = mediaId,
            clientType = provider.apiValue,
            page = page,
            limit = limit,
            sort = sort,
            currentIdentity = currentIdentity,
        )
        val liveComments = AniListProfileCache.resolveAndApply(
            comments = pageResult.comments,
            viewerIdentity = currentIdentity,
            fetchBatch = api::fetchAniListProfilesBatch,
        )
        return pageResult.copy(comments = liveComments)
    }

    suspend fun createComment(
        media: ResolvedCommentMedia,
        content: String,
        parentId: Long? = null,
        episodeTag: Int? = null,
    ): CommentItem = withVerifiedSession { session, identity ->
        api.createComment(
            session = session,
            identity = identity,
            media = media,
            content = content,
            parentId = parentId,
            episodeTag = episodeTag,
        )
    }

    suspend fun editComment(commentId: Long, content: String): CommentItem? =
        withVerifiedSession { session, identity ->
            api.editComment(session, identity, commentId, content)
        }

    suspend fun deleteComment(commentId: Long, asModerator: Boolean = false) =
        if (asModerator) {
            withStaffSession { session, _ ->
                api.deleteComment(session, commentId, asModerator = true)
            }
        } else {
            withVerifiedSession { session, _ ->
                api.deleteComment(session, commentId, asModerator = false)
            }
        }

    suspend fun voteComment(commentId: Long, voteType: Int): VoteResult =
        withVerifiedSession { session, _ ->
            api.voteComment(session, commentId, voteType)
        }

    suspend fun createReport(
        commentId: Long,
        reason: CommentReportReason,
        notes: String? = null,
    ) = withVerifiedSession { session, identity ->
        api.createReport(session, identity, commentId, reason, notes)
    }

    suspend fun searchUsersForMention(query: String): List<CommentPublicUser> {
        val session = authProvider.activeSession() ?: return emptyList()
        if (query.trim().length < MIN_MENTION_SEARCH_LENGTH) return emptyList()
        return runCatching { api.searchUsersPublic(session, query) }.getOrDefault(emptyList())
    }

    suspend fun getPublishedAnnouncements(includeAuth: Boolean = true): List<CommentAnnouncement> {
        val session = if (includeAuth) authProvider.activeSession() else null
        val list = if (session != null) {
            runCatching { api.getPublishedAnnouncements(session) }
                .getOrElse { api.getPublishedAnnouncements(session = null) }
        } else {
            api.getPublishedAnnouncements(session = null)
        }
        val deleted = _deletedAnnouncementIds.value
        val visible = if (deleted.isEmpty()) list else list.filterNot { it.id in deleted }
        return enrichAnnouncementStaffRoles(visible, allowNetworkFetch = session != null)
    }

    suspend fun getPublicAnnouncementDetail(announcementId: Long): CommentAnnouncement? {
        val session = authProvider.activeSession()
        val detail = if (session != null) {
            try {
                api.getPublicAnnouncementDetail(session, announcementId)
            } catch (_: CommentumUnauthorizedException) {
                api.getPublicAnnouncementDetail(session = null, announcementId = announcementId)
            } catch (_: CommentumRateLimitException) {
                api.getPublicAnnouncementDetail(session = null, announcementId = announcementId)
            }
        } else {
            api.getPublicAnnouncementDetail(session = null, announcementId = announcementId)
        }
        return detail?.let { enrichSingleAnnouncementStaffRole(it, allowNetworkFetch = session != null) }
    }

    suspend fun markAnnouncementViewed(announcementId: Long) {
        api.markAnnouncementViewed(authProvider.activeSession(), currentIdentity, announcementId)
    }

    suspend fun markAnnouncementRead(announcementId: Long) {
        val session = authProvider.activeSession() ?: return
        api.markAnnouncementRead(session, announcementId)
    }

    suspend fun getModerationQueue(): List<CommentItem> =
        withStaffSession { session, identity -> api.getModerationQueue(session, identity) }

    // region Staff & Community Management Operations

    suspend fun getReportsQueue(): List<CommentReportQueueItem> =
        withStaffSession { session, _ -> api.getReportsQueue(session) }

    suspend fun resolveReport(
        commentId: Long,
        resolution: String,
        deleteComment: Boolean,
        reviewNotes: String? = null,
    ) = withStaffSession { session, _ ->
        api.resolveReport(session, commentId, resolution, deleteComment, reviewNotes)
    }

    suspend fun setCommentPinned(commentId: Long, pinned: Boolean, reason: String? = null) =
        withStaffSession { session, _ ->
            api.setCommentPinned(session, commentId, pinned, reason)
        }

    suspend fun setThreadLocked(commentId: Long, locked: Boolean, reason: String? = null) =
        withStaffSession { session, _ ->
            api.setThreadLocked(session, commentId, locked, reason)
        }

    suspend fun getUserStats(targetClientType: String? = null): CommentUserStats =
        withStaffSession { session, _ -> api.getUserStats(session, targetClientType) }

    suspend fun listUsers(query: UserListQuery = UserListQuery()): List<CommentModerationUser> =
        withStaffSession { session, _ -> api.listUsers(session, query) }

    suspend fun searchUsers(
        username: String,
        targetClientType: String? = null,
    ): List<CommentModerationUser> = withStaffSession { session, _ ->
        api.searchUsers(session, username, targetClientType)
    }

    suspend fun getUserHistory(
        targetUserId: String,
        targetClientType: String,
    ): CommentUserHistory? = withStaffSession { session, identity ->
        api.getUserHistory(session, targetUserId, targetClientType, identity)
    }

    suspend fun warnUser(
        targetUserId: String,
        targetClientType: String,
        reason: String,
        deleteCommentId: Long? = null,
    ) = withStaffSession { session, _ ->
        api.warnUser(session, targetUserId, targetClientType, reason, deleteCommentId)
    }

    suspend fun unwarnUser(
        targetUserId: String,
        targetClientType: String,
        reason: String,
    ) = withStaffSession { session, _ ->
        api.unwarnUser(session, targetUserId, targetClientType, reason)
    }

    suspend fun muteUser(
        targetUserId: String,
        targetClientType: String,
        reason: String,
        durationHours: Int? = null,
        deleteCommentId: Long? = null,
    ) = withStaffSession { session, _ ->
        api.muteUser(session, targetUserId, targetClientType, reason, durationHours, deleteCommentId)
    }

    suspend fun unmuteUser(
        targetUserId: String,
        targetClientType: String,
        reason: String,
    ) = withStaffSession { session, _ ->
        api.unmuteUser(session, targetUserId, targetClientType, reason)
    }

    suspend fun banUser(
        targetUserId: String,
        targetClientType: String,
        reason: String,
        durationHours: Int? = null,
        shadowBan: Boolean = false,
        deleteAllComments: Boolean = false,
        deleteCommentId: Long? = null,
    ) = withStaffSession { session, _ ->
        api.banUser(
            session = session,
            targetUserId = targetUserId,
            targetClientType = targetClientType,
            reason = reason,
            durationHours = durationHours,
            shadowBan = shadowBan,
            deleteAllComments = deleteAllComments,
            deleteCommentId = deleteCommentId,
        )
    }

    suspend fun unbanUser(
        targetUserId: String,
        targetClientType: String,
        reason: String,
    ) = withStaffSession { session, _ ->
        api.unbanUser(session, targetUserId, targetClientType, reason)
    }

    suspend fun changeUserRole(
        targetUserId: String,
        targetClientType: String,
        newRole: CommentumRole,
        reason: String? = null,
    ) = withStaffSession { session, _ ->
        api.changeUserRole(session, targetUserId, targetClientType, newRole, reason)
    }

    suspend fun listAnnouncements(status: String = "all"): List<CommentAnnouncement> =
        withStaffSession { session, _ ->
            val deleted = _deletedAnnouncementIds.value
            if (status != "all") {
                return@withStaffSession api.listAnnouncements(session, status)
                    .filterNot { it.id in deleted }
            }
            val all = api.listAnnouncements(session, "all")
                .filterNot { it.id in deleted }
            if (all.isEmpty()) return@withStaffSession emptyList()

            // Unauthenticated published read consumes zero AniList Viewer calls.
            val pubIds = runCatching {
                api.getPublishedAnnouncements(session = null, limit = PUBLIC_ANNOUNCEMENTS_RESOLVE_LIMIT)
            }.getOrDefault(emptyList()).mapTo(HashSet()) { it.id }

            val hasNonPublished = all.any { it.id !in pubIds }
            val draftIds = if (hasNonPublished) {
                runCatching {
                    executeWithAuthRecovery(session) { api.listAnnouncements(session, "draft") }
                }.getOrDefault(emptyList()).mapTo(HashSet()) { it.id }
            } else {
                emptySet()
            }

            val resolved = all.map { item ->
                val exactStatus = resolveAnnouncementStatus(item, pubIds, draftIds)
                item.copy(status = exactStatus)
            }
            enrichAnnouncementStaffRoles(resolved, allowNetworkFetch = true)
        }

    private fun resolveAnnouncementStatus(
        item: CommentAnnouncement,
        publishedIds: Set<Long>,
        draftIds: Set<Long>,
    ): String = when {
        item.id in publishedIds -> "published"
        item.id in draftIds -> "draft"
        item.status.equals("draft", ignoreCase = true) -> "draft"
        item.status.equals("archived", ignoreCase = true) -> "archived"
        item.publishedAt != null -> "archived"
        else -> "draft"
    }

    suspend fun getAnnouncementDetail(announcementId: Long): CommentAnnouncement? =
        withStaffSession { session, _ ->
            api.getAnnouncementDetail(session, announcementId)
                ?.let { enrichSingleAnnouncementStaffRole(it, allowNetworkFetch = true) }
        }

    suspend fun createAnnouncement(draft: AnnouncementDraftPayload): CommentAnnouncement? =
        withStaffSession { session, _ ->
            api.createAnnouncement(session, draft).also { created ->
                if (created != null) {
                    _deletedAnnouncementIds.update { it - created.id }
                }
                notifyAnnouncementsChanged()
            }
        }

    suspend fun updateAnnouncement(
        announcementId: Long,
        draft: AnnouncementDraftPayload,
    ): CommentAnnouncement? = withStaffSession { session, _ ->
        api.updateAnnouncement(session, announcementId, draft).also {
            notifyAnnouncementsChanged()
        }
    }

    suspend fun publishAnnouncement(announcementId: Long) =
        withStaffSession { session, _ ->
            api.publishAnnouncement(session, announcementId)
            _deletedAnnouncementIds.update { it - announcementId }
            notifyAnnouncementsChanged()
        }

    suspend fun archiveAnnouncement(announcementId: Long) =
        withStaffSession { session, _ ->
            api.archiveAnnouncement(session, announcementId)
            notifyAnnouncementsChanged()
        }

    suspend fun deleteAnnouncement(announcementId: Long) =
        withStaffSession { session, _ ->
            api.deleteAnnouncement(session, announcementId)
            notifyAnnouncementDeleted(announcementId)
        }

    suspend fun getAnnouncementAnalytics(announcementId: Long): CommentAnnouncementAnalytics? =
        withStaffSession { session, _ -> api.getAnnouncementAnalytics(session, announcementId) }

    suspend fun listStaff(): List<CommentStaffMember> =
        withStaffSession { session, _ ->
            api.listStaff(session).also { members ->
                cachedStaffMembers = members
                cachedStaffAtMs = System.currentTimeMillis()
            }
        }

    private suspend fun getCachedOrFetchStaff(allowNetworkFetch: Boolean): List<CommentStaffMember> {
        val now = System.currentTimeMillis()
        if (cachedStaffMembers.isNotEmpty() && now - cachedStaffAtMs < STAFF_CACHE_TTL_MS) {
            return cachedStaffMembers
        }
        val canFetchStaff = allowNetworkFetch && currentRole.canAccessStaffPanel
        if (!canFetchStaff) return cachedStaffMembers
        val session = authProvider.activeSession() ?: return cachedStaffMembers
        return runCatching { api.listStaff(session) }.getOrNull()?.also { fetched ->
            cachedStaffMembers = fetched
            cachedStaffAtMs = now
        } ?: cachedStaffMembers
    }

    private suspend fun enrichAnnouncementStaffRoles(
        announcements: List<CommentAnnouncement>,
        allowNetworkFetch: Boolean,
    ): List<CommentAnnouncement> {
        if (announcements.isEmpty()) return announcements
        val staff = if (announcements.any { it.authorRole == null }) {
            getCachedOrFetchStaff(allowNetworkFetch)
        } else {
            cachedStaffMembers
        }
        val identity = currentIdentity
        return announcements.map { item ->
            if (item.authorRole != null) {
                item
            } else {
                val matched = resolveAuthorStaffRole(item, staff, identity)
                if (matched != null) item.copy(authorRole = matched) else item
            }
        }
    }

    private suspend fun enrichSingleAnnouncementStaffRole(
        announcement: CommentAnnouncement,
        allowNetworkFetch: Boolean,
    ): CommentAnnouncement {
        if (announcement.authorRole != null) return announcement
        val staff = getCachedOrFetchStaff(allowNetworkFetch)
        val matched = resolveAuthorStaffRole(announcement, staff, currentIdentity)
        return if (matched != null) announcement.copy(authorRole = matched) else announcement
    }

    private fun resolveAuthorStaffRole(
        announcement: CommentAnnouncement,
        staffMembers: List<CommentStaffMember>,
        identity: CommentumIdentity?,
    ): CommentumRole? {
        val authorId = announcement.authorId?.trim()?.takeIf { it.isNotEmpty() }
        val authorName = announcement.authorName.trim().lowercase()

        if (identity != null && identity.isStaff) {
            val idMatch = authorId != null &&
                (authorId == identity.userId || authorId == identity.qualifiedId)
            val nameMatch = authorName.isNotEmpty() && authorName == identity.username.trim().lowercase()
            if (idMatch || nameMatch) return identity.role
        }

        val staffMatch = staffMembers.firstOrNull { member ->
            val byId = authorId != null && (
                authorId == member.id.toString() ||
                    authorId == member.linkedUserId ||
                    authorId == "${member.linkedClientType}:${member.linkedUserId}"
                )
            val byName = authorName.isNotEmpty() && (
                authorName == member.username.trim().lowercase() ||
                    authorName == member.displayName.trim().lowercase() ||
                    authorName == member.linkedUsername?.trim()?.lowercase()
                )
            byId || byName
        }
        return staffMatch?.role?.takeIf { it.isStaff }
    }

    suspend fun createStaff(payload: StaffCreatePayload): CommentStaffMember? =
        withStaffSession { session, _ -> api.createStaff(session, payload) }

    suspend fun updateStaff(
        staffId: Long,
        payload: StaffUpdatePayload,
    ): CommentStaffMember? = withStaffSession { session, _ ->
        api.updateStaff(session, staffId, payload)
    }

    suspend fun deleteStaff(staffId: Long) =
        withStaffSession { session, _ -> api.deleteStaff(session, staffId) }

    // endregion

    private suspend fun <T> executeWithAuthRecovery(
        session: CommentumOAuthSession,
        block: suspend () -> T,
    ): T {
        for (attempt in 0..AUTH_RETRY_ATTEMPTS) {
            try {
                return block()
            } catch (err: CommentumUnauthorizedException) {
                val directStatus = api.verifyAnilistTokenDirectly(session.accessToken)
                if (directStatus == DirectAnilistTokenStatus.EXPIRED_OR_REVOKED) {
                    clearSessionState()
                    throw err
                }
                if (attempt < AUTH_RETRY_ATTEMPTS) {
                    delay(AUTH_RETRY_BASE_DELAY_MS * (attempt + 1))
                }
            }
        }
        throw CommentumTransientAuthException()
    }

    private suspend fun <T> withVerifiedSession(
        block: suspend (CommentumOAuthSession, CommentumIdentity) -> T,
    ): T {
        val session = authProvider.activeSession()
            ?: throw CommentumUnauthorizedException("Sign in with AniList to continue.")
        val current = currentIdentity?.takeIf { it.sessionFingerprint == session.fingerprint }
            ?: when (val state = refreshRole(force = true)) {
                is CommentumRoleState.Verified -> state.identity
                is CommentumRoleState.Error -> if (state.isUnauthorized) {
                    throw CommentumUnauthorizedException(state.message)
                } else {
                    throw CommentumTransientAuthException(state.message)
                }
                else -> throw CommentumUnauthorizedException("Sign in with AniList to continue.")
            }
        return try {
            executeWithAuthRecovery(session) { block(session, current) }
        } catch (err: CommentumForbiddenException) {
            // Role may have been revoked on the backend; force fresh verification.
            refreshRole(force = true)
            throw err
        }
    }

    private suspend fun <T> withStaffSession(
        block: suspend (CommentumOAuthSession, CommentumIdentity) -> T,
    ): T = withVerifiedSession { session, identity ->
        if (!identity.isStaff) {
            throw CommentumForbiddenException("Staff permissions required for this action.")
        }
        block(session, identity)
    }

    companion object {
        private const val ROLE_FRESH_WINDOW_MS = 300_000L
        private const val MIN_MENTION_SEARCH_LENGTH = 2
        private const val PUBLIC_ANNOUNCEMENTS_RESOLVE_LIMIT = 50
        private const val AUTH_RETRY_ATTEMPTS = 2
        private const val AUTH_RETRY_BASE_DELAY_MS = 650L
    }
}

private const val STAFF_CACHE_TTL_MS = 10L * 60L * 1000L
