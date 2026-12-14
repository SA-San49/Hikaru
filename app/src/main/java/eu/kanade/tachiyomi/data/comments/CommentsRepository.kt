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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    val currentIdentity: CommentumIdentity?
        get() = (_roleState.value as? CommentumRoleState.Verified)?.identity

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
        if (!force && sameAccount && now - lastVerifiedAtMs < ROLE_FRESH_WINDOW_MS) {
            return@withLock CommentumRoleState.Verified(existing!!)
        }
        if (!sameAccount) {
            // Immediately drop stale role from any previous account before hitting network.
            _roleState.value = CommentumRoleState.Loading
        }
        return@withLock runCatching {
            val (baseIdentity, profileIdentity) = coroutineScope {
                val roleDeferred = async { api.getRole(session) }
                val profileDeferred = async {
                    runCatching {
                        api.getProfile(
                            session = session,
                            baseIdentity = CommentumIdentity(
                                provider = session.provider,
                                userId = "",
                                username = session.trackerUsername,
                                sessionFingerprint = session.fingerprint,
                            ),
                        )
                    }.getOrNull()
                }
                roleDeferred.await() to profileDeferred.await()
            }
            val enriched = if (profileIdentity != null) {
                baseIdentity.copy(
                    avatarUrl = profileIdentity.avatarUrl ?: baseIdentity.avatarUrl,
                    username = profileIdentity.username.takeIf { it.isNotBlank() } ?: baseIdentity.username,
                )
            } else {
                baseIdentity
            }
            lastVerifiedAtMs = System.currentTimeMillis()
            val verified = CommentumRoleState.Verified(enriched)
            _roleState.value = verified
            verified
        }.getOrElse { err ->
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
        return api.getMediaComments(
            mediaId = mediaId,
            clientType = provider.apiValue,
            page = page,
            limit = limit,
            sort = sort,
            currentIdentity = currentIdentity,
        )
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
        withVerifiedSession { session, _ ->
            api.deleteComment(session, commentId, asModerator = asModerator)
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

    suspend fun getPublishedAnnouncements(): List<CommentAnnouncement> {
        return api.getPublishedAnnouncements(authProvider.activeSession())
    }

    suspend fun getPublicAnnouncementDetail(announcementId: Long): CommentAnnouncement? {
        return api.getPublicAnnouncementDetail(authProvider.activeSession(), announcementId)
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
            if (status != "all") {
                return@withStaffSession api.listAnnouncements(session, status)
            }
            coroutineScope {
                val allDeferred = async { api.listAnnouncements(session, "all") }
                val pubDeferred = async { runCatching { api.listAnnouncements(session, "published") }.getOrDefault(emptyList()) }
                val draftDeferred = async { runCatching { api.listAnnouncements(session, "draft") }.getOrDefault(emptyList()) }
                val archivedDeferred = async { runCatching { api.listAnnouncements(session, "archived") }.getOrDefault(emptyList()) }

                val pubIds = pubDeferred.await().mapTo(HashSet()) { it.id }
                val draftIds = draftDeferred.await().mapTo(HashSet()) { it.id }
                val archivedIds = archivedDeferred.await().mapTo(HashSet()) { it.id }

                allDeferred.await().map { item ->
                    val exactStatus = when (item.id) {
                        in pubIds -> "published"
                        in draftIds -> "draft"
                        in archivedIds -> "archived"
                        else -> if (item.publishedAt != null) "archived" else "draft"
                    }
                    item.copy(status = exactStatus)
                }
            }
        }

    suspend fun getAnnouncementDetail(announcementId: Long): CommentAnnouncement? =
        withStaffSession { session, _ -> api.getAnnouncementDetail(session, announcementId) }

    suspend fun createAnnouncement(draft: AnnouncementDraftPayload): CommentAnnouncement? =
        withStaffSession { session, _ -> api.createAnnouncement(session, draft) }

    suspend fun updateAnnouncement(
        announcementId: Long,
        draft: AnnouncementDraftPayload,
    ): CommentAnnouncement? = withStaffSession { session, _ ->
        api.updateAnnouncement(session, announcementId, draft)
    }

    suspend fun publishAnnouncement(announcementId: Long) =
        withStaffSession { session, _ -> api.publishAnnouncement(session, announcementId) }

    suspend fun archiveAnnouncement(announcementId: Long) =
        withStaffSession { session, _ -> api.archiveAnnouncement(session, announcementId) }

    suspend fun deleteAnnouncement(announcementId: Long) =
        withStaffSession { session, _ -> api.deleteAnnouncement(session, announcementId) }

    suspend fun getAnnouncementAnalytics(announcementId: Long): CommentAnnouncementAnalytics? =
        withStaffSession { session, _ -> api.getAnnouncementAnalytics(session, announcementId) }

    suspend fun listStaff(): List<CommentStaffMember> =
        withStaffSession { session, _ -> api.listStaff(session) }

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

    private suspend fun <T> withVerifiedSession(
        block: suspend (CommentumOAuthSession, CommentumIdentity) -> T,
    ): T {
        val session = authProvider.activeSession()
            ?: throw CommentumUnauthorizedException("Sign in with AniList to continue.")
        val current = currentIdentity?.takeIf { it.sessionFingerprint == session.fingerprint }
            ?: when (val state = refreshRole(force = true)) {
                is CommentumRoleState.Verified -> state.identity
                is CommentumRoleState.Error -> throw CommentumUnauthorizedException(state.message)
                else -> throw CommentumUnauthorizedException("Sign in with AniList to continue.")
            }
        return try {
            block(session, current)
        } catch (err: CommentumUnauthorizedException) {
            clearSessionState()
            throw err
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
        private const val ROLE_FRESH_WINDOW_MS = 60_000L
        private const val MIN_MENTION_SEARCH_LENGTH = 2
    }
}
