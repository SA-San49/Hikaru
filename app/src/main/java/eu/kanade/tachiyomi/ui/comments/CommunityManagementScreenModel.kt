package eu.kanade.tachiyomi.ui.comments

import androidx.compose.runtime.Immutable
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.data.comments.AnnouncementDraftPayload
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.StaffCreatePayload
import eu.kanade.tachiyomi.data.comments.StaffUpdatePayload
import eu.kanade.tachiyomi.data.comments.UserListQuery
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncementAnalytics
import eu.kanade.tachiyomi.data.comments.model.CommentModerationUser
import eu.kanade.tachiyomi.data.comments.model.CommentReportQueueItem
import eu.kanade.tachiyomi.data.comments.model.CommentStaffMember
import eu.kanade.tachiyomi.data.comments.model.CommentUserHistory
import eu.kanade.tachiyomi.data.comments.model.CommentUserStats
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import eu.kanade.tachiyomi.data.comments.model.CommentumRoleState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Immutable
enum class ManagementTab(val label: String) {
    REPORTS("Reports"),
    USERS("Moderation"),
    ANNOUNCEMENTS("Announcements"),
    STAFF("Staff"),
}

@Immutable
enum class UserDirectoryFilter(val label: String) {
    ALL("All"),
    BANNED("Banned"),
    MUTED("Muted"),
    SHADOW_BANNED("Shadow"),
    STAFF("Staff"),
}

@Immutable
data class CommunityManagementState(
    val isVerifyingRole: Boolean = true,
    val identity: CommentumIdentity? = null,
    val accessError: String? = null,
    val visibleTabs: ImmutableList<ManagementTab> = persistentListOf(),
    val selectedTab: ManagementTab = ManagementTab.REPORTS,
    val isSubmittingAction: Boolean = false,
    val statusMessage: String? = null,
    // Reports
    val reports: ImmutableList<CommentReportQueueItem> = persistentListOf(),
    val isLoadingReports: Boolean = false,
    val reportsError: String? = null,
    // Users & stats
    val userStats: CommentUserStats? = null,
    val users: ImmutableList<CommentModerationUser> = persistentListOf(),
    val userFilter: UserDirectoryFilter = UserDirectoryFilter.ALL,
    val userSearchQuery: String = "",
    val isLoadingUsers: Boolean = false,
    val usersError: String? = null,
    val inspectedUserHistory: CommentUserHistory? = null,
    val isLoadingHistory: Boolean = false,
    // Announcements
    val announcements: ImmutableList<CommentAnnouncement> = persistentListOf(),
    val announcementStatusFilter: String = "all",
    val isLoadingAnnouncements: Boolean = false,
    val announcementsError: String? = null,
    val selectedAnalytics: CommentAnnouncementAnalytics? = null,
    val editingAnnouncementDetail: CommentAnnouncement? = null,
    // Staff
    val staff: ImmutableList<CommentStaffMember> = persistentListOf(),
    val isLoadingStaff: Boolean = false,
    val staffError: String? = null,
) {
    val role: CommentumRole
        get() = identity?.role ?: CommentumRole.USER

    val hasStaffAccess: Boolean
        get() = identity != null && role.isStaff
}

@Suppress("TooManyFunctions")
class CommunityManagementScreenModel(
    private val repository: CommentsRepository = Injekt.get(),
) : StateScreenModel<CommunityManagementState>(CommunityManagementState()) {

    init {
        refreshRoleAndActiveTab()
    }

    fun refreshRoleAndActiveTab() {
        screenModelScope.launch {
            mutableState.update { it.copy(isVerifyingRole = true, accessError = null) }
            when (val roleState = repository.refreshRole(force = true)) {
                is CommentumRoleState.Verified -> {
                    val identity = roleState.identity
                    val tabs = computeTabsForRole(identity.role)
                    val nextTab = if (state.value.selectedTab in tabs) {
                        state.value.selectedTab
                    } else {
                        tabs.firstOrNull() ?: ManagementTab.REPORTS
                    }
                    mutableState.update {
                        it.copy(
                            isVerifyingRole = false,
                            identity = identity,
                            accessError = if (identity.isStaff) {
                                null
                            } else {
                                "Moderator or higher account role is required to access Community Management."
                            },
                            visibleTabs = tabs.toImmutableList(),
                            selectedTab = nextTab,
                        )
                    }
                    if (identity.isStaff) {
                        loadTabData(nextTab)
                    }
                }
                is CommentumRoleState.Error -> {
                    mutableState.update {
                        it.copy(
                            isVerifyingRole = false,
                            identity = null,
                            visibleTabs = persistentListOf(),
                            accessError = roleState.message,
                        )
                    }
                }
                CommentumRoleState.SignedOut,
                CommentumRoleState.Idle,
                CommentumRoleState.Loading,
                -> {
                    mutableState.update {
                        it.copy(
                            isVerifyingRole = false,
                            identity = null,
                            visibleTabs = persistentListOf(),
                            accessError = "Sign in with AniList, MyAnimeList, or Simkl to verify staff access.",
                        )
                    }
                }
            }
        }
    }

    fun selectTab(tab: ManagementTab) {
        if (tab !in state.value.visibleTabs) return
        mutableState.update { it.copy(selectedTab = tab) }
        loadTabData(tab)
    }

    fun refreshCurrentTab() {
        if (!state.value.hasStaffAccess) {
            refreshRoleAndActiveTab()
            return
        }
        loadTabData(state.value.selectedTab)
    }

    fun clearStatusMessage() {
        mutableState.update { it.copy(statusMessage = null) }
    }

    private fun loadTabData(tab: ManagementTab) {
        when (tab) {
            ManagementTab.REPORTS -> loadReports()
            ManagementTab.USERS -> {
                loadUserStats()
                loadUsers(state.value.userFilter, state.value.userSearchQuery)
            }
            ManagementTab.ANNOUNCEMENTS -> loadAnnouncements(state.value.announcementStatusFilter)
            ManagementTab.STAFF -> loadStaff()
        }
    }

    // region Reports

    fun loadReports() {
        screenModelScope.launch {
            mutableState.update { it.copy(isLoadingReports = true, reportsError = null) }
            runCatching { repository.getReportsQueue() }
                .onSuccess { list ->
                    mutableState.update {
                        it.copy(isLoadingReports = false, reports = list.toImmutableList())
                    }
                }
                .onFailure { err ->
                    mutableState.update {
                        it.copy(isLoadingReports = false, reportsError = err.message ?: "Failed to load reports.")
                    }
                    syncRoleAfterAuthError(err)
                }
        }
    }

    fun resolveReport(
        commentId: Long,
        resolution: String,
        deleteComment: Boolean,
        reviewNotes: String?,
    ) = runAction(
        successMessage = if (deleteComment) "Report resolved and comment deleted." else "Report $resolution.",
        onSuccess = { loadReports() },
    ) {
        repository.resolveReport(
            commentId = commentId,
            resolution = resolution,
            deleteComment = deleteComment,
            reviewNotes = reviewNotes,
        )
    }

    // endregion

    // region Users & Moderation

    private fun loadUserStats() {
        screenModelScope.launch {
            runCatching { repository.getUserStats() }
                .onSuccess { stats ->
                    mutableState.update { it.copy(userStats = stats) }
                }
        }
    }

    fun setUserFilter(filter: UserDirectoryFilter) {
        mutableState.update { it.copy(userFilter = filter, userSearchQuery = "") }
        loadUsers(filter, "")
    }

    fun searchUsers(query: String) {
        mutableState.update { it.copy(userSearchQuery = query) }
        loadUsers(state.value.userFilter, query)
    }

    fun loadUsers(filter: UserDirectoryFilter, query: String) {
        screenModelScope.launch {
            mutableState.update { it.copy(isLoadingUsers = true, usersError = null) }
            val trimmed = query.trim()
            val result = runCatching {
                if (trimmed.length >= MIN_SEARCH_CHARS) {
                    repository.searchUsers(trimmed)
                } else {
                    val listQuery = when (filter) {
                        UserDirectoryFilter.ALL -> UserListQuery()
                        UserDirectoryFilter.BANNED -> UserListQuery(banned = true)
                        UserDirectoryFilter.MUTED -> UserListQuery(muted = true)
                        UserDirectoryFilter.SHADOW_BANNED -> UserListQuery(shadowBanned = true)
                        UserDirectoryFilter.STAFF -> UserListQuery(limit = STAFF_LIST_LIMIT)
                    }
                    val all = repository.listUsers(listQuery)
                    if (filter == UserDirectoryFilter.STAFF) {
                        all.filter { it.role.isStaff }
                    } else {
                        all
                    }
                }
            }
            result.onSuccess { list ->
                mutableState.update {
                    it.copy(isLoadingUsers = false, users = list.toImmutableList())
                }
            }.onFailure { err ->
                mutableState.update {
                    it.copy(isLoadingUsers = false, usersError = err.message ?: "Failed to load users.")
                }
                syncRoleAfterAuthError(err)
            }
        }
    }

    fun inspectUserHistory(user: CommentModerationUser) {
        screenModelScope.launch {
            mutableState.update { it.copy(isLoadingHistory = true, inspectedUserHistory = null) }
            runCatching { repository.getUserHistory(user.userId, user.clientType) }
                .onSuccess { history ->
                    mutableState.update {
                        it.copy(
                            isLoadingHistory = false,
                            inspectedUserHistory = history ?: CommentUserHistory(user = user),
                        )
                    }
                }
                .onFailure { err ->
                    mutableState.update {
                        it.copy(
                            isLoadingHistory = false,
                            statusMessage = err.message ?: "Failed to load user history.",
                        )
                    }
                }
        }
    }

    fun dismissUserHistory() {
        mutableState.update { it.copy(inspectedUserHistory = null, isLoadingHistory = false) }
    }

    fun warnUser(user: CommentModerationUser, reason: String) = runAction(
        successMessage = "Warned @${user.username}.",
        onSuccess = { loadUsers(state.value.userFilter, state.value.userSearchQuery) },
    ) {
        repository.warnUser(user.userId, user.clientType, reason)
    }

    fun unwarnUser(user: CommentModerationUser, reason: String) = runAction(
        successMessage = "Removed warning for @${user.username}.",
        onSuccess = { loadUsers(state.value.userFilter, state.value.userSearchQuery) },
    ) {
        repository.unwarnUser(user.userId, user.clientType, reason)
    }

    fun muteUser(user: CommentModerationUser, reason: String, durationHours: Int?) = runAction(
        successMessage = "Muted @${user.username}.",
        onSuccess = {
            loadUserStats()
            loadUsers(state.value.userFilter, state.value.userSearchQuery)
        },
    ) {
        repository.muteUser(user.userId, user.clientType, reason, durationHours)
    }

    fun unmuteUser(user: CommentModerationUser, reason: String) = runAction(
        successMessage = "Unmuted @${user.username}.",
        onSuccess = {
            loadUserStats()
            loadUsers(state.value.userFilter, state.value.userSearchQuery)
        },
    ) {
        repository.unmuteUser(user.userId, user.clientType, reason)
    }

    fun banUser(
        user: CommentModerationUser,
        reason: String,
        durationHours: Int?,
        shadowBan: Boolean,
        deleteAllComments: Boolean,
    ) = runAction(
        successMessage = if (shadowBan) "Shadow-banned @${user.username}." else "Banned @${user.username}.",
        onSuccess = {
            loadUserStats()
            loadUsers(state.value.userFilter, state.value.userSearchQuery)
        },
    ) {
        repository.banUser(
            targetUserId = user.userId,
            targetClientType = user.clientType,
            reason = reason,
            durationHours = durationHours,
            shadowBan = shadowBan,
            deleteAllComments = deleteAllComments,
        )
    }

    fun unbanUser(user: CommentModerationUser, reason: String) = runAction(
        successMessage = "Unbanned @${user.username}.",
        onSuccess = {
            loadUserStats()
            loadUsers(state.value.userFilter, state.value.userSearchQuery)
        },
    ) {
        repository.unbanUser(user.userId, user.clientType, reason)
    }

    fun changeUserRole(user: CommentModerationUser, nextRole: CommentumRole, reason: String?) = runAction(
        successMessage = "Updated @${user.username} to ${nextRole.displayLabel}.",
        onSuccess = { loadUsers(state.value.userFilter, state.value.userSearchQuery) },
    ) {
        repository.changeUserRole(user.userId, user.clientType, nextRole, reason)
    }

    fun deleteUserComment(commentId: Long, owner: CommentModerationUser) = runAction(
        successMessage = "Comment deleted.",
        onSuccess = { inspectUserHistory(owner) },
    ) {
        repository.deleteComment(commentId, asModerator = true)
    }

    // endregion

    // region Announcements

    fun setAnnouncementStatusFilter(status: String) {
        mutableState.update { it.copy(announcementStatusFilter = status) }
        loadAnnouncements(status)
    }

    fun loadAnnouncements(status: String = state.value.announcementStatusFilter) {
        screenModelScope.launch {
            mutableState.update { it.copy(isLoadingAnnouncements = true, announcementsError = null) }
            runCatching { repository.listAnnouncements(status) }
                .onSuccess { list ->
                    mutableState.update {
                        it.copy(isLoadingAnnouncements = false, announcements = list.toImmutableList())
                    }
                }
                .onFailure { err ->
                    mutableState.update {
                        it.copy(
                            isLoadingAnnouncements = false,
                            announcementsError = err.message ?: "Failed to load announcements.",
                        )
                    }
                    syncRoleAfterAuthError(err)
                }
        }
    }

    fun loadAnnouncementForEdit(announcement: CommentAnnouncement) {
        screenModelScope.launch {
            val detailed = runCatching { repository.getAnnouncementDetail(announcement.id) }
                .getOrNull() ?: announcement
            mutableState.update { it.copy(editingAnnouncementDetail = detailed) }
        }
    }

    fun dismissAnnouncementEditor() {
        mutableState.update { it.copy(editingAnnouncementDetail = null) }
    }

    fun createAnnouncement(draft: AnnouncementDraftPayload) = runAction(
        successMessage = if (draft.publishImmediately) "Announcement published." else "Announcement draft saved.",
        onSuccess = { loadAnnouncements() },
    ) {
        repository.createAnnouncement(draft)
    }

    fun updateAnnouncement(announcementId: Long, draft: AnnouncementDraftPayload) = runAction(
        successMessage = "Announcement updated.",
        onSuccess = {
            mutableState.update { it.copy(editingAnnouncementDetail = null) }
            loadAnnouncements()
        },
    ) {
        repository.updateAnnouncement(announcementId, draft)
    }

    fun publishAnnouncement(announcementId: Long) = runAction(
        successMessage = "Announcement published.",
        onSuccess = { loadAnnouncements() },
    ) {
        repository.publishAnnouncement(announcementId)
    }

    fun archiveAnnouncement(announcementId: Long) = runAction(
        successMessage = "Announcement archived.",
        onSuccess = { loadAnnouncements() },
    ) {
        repository.archiveAnnouncement(announcementId)
    }

    fun deleteAnnouncement(announcementId: Long) = runAction(
        successMessage = "Announcement deleted.",
        onSuccess = { loadAnnouncements() },
    ) {
        repository.deleteAnnouncement(announcementId)
    }

    fun viewAnnouncementAnalytics(announcementId: Long) {
        screenModelScope.launch {
            runCatching { repository.getAnnouncementAnalytics(announcementId) }
                .onSuccess { analytics ->
                    mutableState.update { it.copy(selectedAnalytics = analytics) }
                }
                .onFailure { err ->
                    mutableState.update {
                        it.copy(statusMessage = err.message ?: "Failed to load analytics.")
                    }
                }
        }
    }

    fun dismissAnalytics() {
        mutableState.update { it.copy(selectedAnalytics = null) }
    }

    // endregion

    // region Staff (Super Admin & Owner)

    fun loadStaff() {
        screenModelScope.launch {
            mutableState.update { it.copy(isLoadingStaff = true, staffError = null) }
            runCatching { repository.listStaff() }
                .onSuccess { list ->
                    mutableState.update {
                        it.copy(isLoadingStaff = false, staff = list.toImmutableList())
                    }
                }
                .onFailure { err ->
                    mutableState.update {
                        it.copy(isLoadingStaff = false, staffError = err.message ?: "Failed to load staff.")
                    }
                    syncRoleAfterAuthError(err)
                }
        }
    }

    fun createStaff(payload: StaffCreatePayload) = runAction(
        successMessage = "Created staff account @${payload.username.trim()}.",
        onSuccess = { loadStaff() },
    ) {
        repository.createStaff(payload)
    }

    fun updateStaff(staffId: Long, payload: StaffUpdatePayload) = runAction(
        successMessage = "Staff member updated.",
        onSuccess = { loadStaff() },
    ) {
        repository.updateStaff(staffId, payload)
    }

    fun deleteStaff(staffId: Long) = runAction(
        successMessage = "Staff account deleted.",
        onSuccess = { loadStaff() },
    ) {
        repository.deleteStaff(staffId)
    }

    // endregion

    private fun runAction(
        successMessage: String,
        onSuccess: () -> Unit,
        block: suspend () -> Unit,
    ) {
        if (state.value.isSubmittingAction) return
        screenModelScope.launch {
            mutableState.update { it.copy(isSubmittingAction = true) }
            runCatching { block() }
                .onSuccess {
                    mutableState.update {
                        it.copy(isSubmittingAction = false, statusMessage = successMessage)
                    }
                    onSuccess()
                }
                .onFailure { err ->
                    mutableState.update {
                        it.copy(
                            isSubmittingAction = false,
                            statusMessage = err.message ?: "Action failed.",
                        )
                    }
                    syncRoleAfterAuthError(err)
                }
        }
    }

    private fun syncRoleAfterAuthError(err: Throwable) {
        if (err is eu.kanade.tachiyomi.data.comments.CommentumUnauthorizedException ||
            err is eu.kanade.tachiyomi.data.comments.CommentumForbiddenException
        ) {
            refreshRoleAndActiveTab()
        }
    }

    companion object {
        private const val MIN_SEARCH_CHARS = 2
        private const val STAFF_LIST_LIMIT = 100

        fun computeTabsForRole(role: CommentumRole): List<ManagementTab> {
            if (!role.isStaff) return emptyList()
            val tabs = mutableListOf(ManagementTab.REPORTS, ManagementTab.USERS)
            if (role.canAccessAnnouncementsPanel) {
                tabs.add(ManagementTab.ANNOUNCEMENTS)
            }
            if (role.canAccessStaffPanel) {
                tabs.add(ManagementTab.STAFF)
            }
            return tabs
        }
    }
}
