package eu.kanade.tachiyomi.ui.comments

import androidx.compose.runtime.Immutable
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.data.comments.AnnouncementDraftPayload
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.CommentumForbiddenException
import eu.kanade.tachiyomi.data.comments.CommentumUnauthorizedException
import eu.kanade.tachiyomi.data.comments.StaffCreatePayload
import eu.kanade.tachiyomi.data.comments.StaffUpdatePayload
import eu.kanade.tachiyomi.data.comments.UserListQuery
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncementAnalytics
import eu.kanade.tachiyomi.data.comments.model.CommentItem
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Immutable
enum class ManagementTab(val label: String) {
    REPORTS("Reports"),
    USERS("Moderation"),
    ANNOUNCEMENTS("Notices"),
    STAFF("Staff"),
}

@Immutable
enum class UserDirectoryFilter(val label: String) {
    ALL("All"),
    BANNED("Banned"),
    MUTED("Muted"),
    SHADOW_BANNED("Shadow"),
    STAFF("Staff"),
    FLAGGED("Flagged"),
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
    val reportSearchQuery: String = "",
    val isLoadingReports: Boolean = false,
    val reportsError: String? = null,
    // Users, stats & flagged queue
    val userStats: CommentUserStats? = null,
    val users: ImmutableList<CommentModerationUser> = persistentListOf(),
    val userFilter: UserDirectoryFilter = UserDirectoryFilter.ALL,
    val userSearchQuery: String = "",
    val isLoadingUsers: Boolean = false,
    val usersError: String? = null,
    val moderationQueue: ImmutableList<CommentItem> = persistentListOf(),
    val isLoadingModerationQueue: Boolean = false,
    val moderationQueueError: String? = null,
    val inspectedUserHistory: CommentUserHistory? = null,
    val isLoadingHistory: Boolean = false,
    // Announcements
    val announcements: ImmutableList<CommentAnnouncement> = persistentListOf(),
    val announcementStatusFilter: String = "all",
    val announcementSearchQuery: String = "",
    val isLoadingAnnouncements: Boolean = false,
    val announcementsError: String? = null,
    val selectedAnalytics: CommentAnnouncementAnalytics? = null,
    val showCreateAnnouncementDialog: Boolean = false,
    val editingAnnouncementDetail: CommentAnnouncement? = null,
    val announcementDialogError: String? = null,
    // Staff
    val staff: ImmutableList<CommentStaffMember> = persistentListOf(),
    val staffSearchQuery: String = "",
    val isLoadingStaff: Boolean = false,
    val staffError: String? = null,
    val showCreateStaffDialog: Boolean = false,
    val editingStaffMember: CommentStaffMember? = null,
    val staffDialogError: String? = null,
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

    private var usersJob: Job? = null
    private var usersBundleJob: Job? = null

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
                    val existingIdentity = state.value.identity
                    if (!roleState.isUnauthorized && existingIdentity != null && existingIdentity.isStaff) {
                        mutableState.update {
                            it.copy(
                                isVerifyingRole = false,
                                statusMessage = roleState.message,
                            )
                        }
                    } else {
                        mutableState.update {
                            it.copy(
                                isVerifyingRole = false,
                                identity = null,
                                visibleTabs = persistentListOf(),
                                accessError = roleState.message,
                            )
                        }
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
                            accessError = "Sign in with AniList to verify staff access.",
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
            ManagementTab.USERS -> loadUsersTabSequentially()
            ManagementTab.ANNOUNCEMENTS -> loadAnnouncements(state.value.announcementStatusFilter)
            ManagementTab.STAFF -> loadStaff()
        }
    }

    // region Reports

    fun setReportSearchQuery(query: String) {
        mutableState.update { it.copy(reportSearchQuery = query) }
    }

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

    private fun loadUsersTabSequentially() {
        usersBundleJob?.cancel()
        usersJob?.cancel()
        val filter = state.value.userFilter
        val query = state.value.userSearchQuery
        usersBundleJob = screenModelScope.launch {
            if (filter == UserDirectoryFilter.FLAGGED) {
                executeLoadModerationQueue()
                executeLoadUserStats()
            } else {
                executeLoadUsers(filter, query)
                executeLoadUserStats()
                executeLoadModerationQueue()
            }
        }
    }

    private suspend fun executeLoadUserStats() {
        runCatching { repository.getUserStats() }
            .onSuccess { stats ->
                mutableState.update { it.copy(userStats = stats) }
            }
    }

    fun loadModerationQueue() {
        screenModelScope.launch {
            executeLoadModerationQueue()
        }
    }

    private suspend fun executeLoadModerationQueue() {
        mutableState.update { it.copy(isLoadingModerationQueue = true, moderationQueueError = null) }
        runCatching { repository.getModerationQueue() }
            .onSuccess { list ->
                mutableState.update {
                    it.copy(
                        isLoadingModerationQueue = false,
                        moderationQueue = list.filterNot { item -> item.isDeleted }.toImmutableList(),
                    )
                }
            }
            .onFailure { err ->
                mutableState.update {
                    it.copy(
                        isLoadingModerationQueue = false,
                        moderationQueueError = err.message ?: "Failed to load flagged queue.",
                    )
                }
                syncRoleAfterAuthError(err)
            }
    }

    fun setUserFilter(filter: UserDirectoryFilter) {
        mutableState.update { it.copy(userFilter = filter, userSearchQuery = "") }
        if (filter == UserDirectoryFilter.FLAGGED) {
            loadModerationQueue()
        } else {
            loadUsersImmediate(filter, "")
        }
    }

    fun searchUsers(query: String) {
        mutableState.update { it.copy(userSearchQuery = query) }
        val activeFilter = state.value.userFilter
        if (activeFilter == UserDirectoryFilter.FLAGGED) return
        val trimmed = query.trim()
        usersJob?.cancel()
        if (trimmed.length == 1) {
            // Avoid redundant server round trips on single-character keystrokes
            return
        }
        usersJob = screenModelScope.launch {
            if (trimmed.length >= MIN_SEARCH_CHARS) {
                delay(SEARCH_DEBOUNCE_MS)
            }
            executeLoadUsers(activeFilter, trimmed)
        }
    }

    private fun loadUsersImmediate(filter: UserDirectoryFilter, query: String) {
        usersJob?.cancel()
        usersJob = screenModelScope.launch {
            executeLoadUsers(filter, query)
        }
    }

    private suspend fun executeLoadUsers(filter: UserDirectoryFilter, query: String) {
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
                    UserDirectoryFilter.STAFF,
                    UserDirectoryFilter.FLAGGED,
                    -> UserListQuery(limit = STAFF_LIST_LIMIT)
                }
                val all = repository.listUsers(listQuery)
                if (filter == UserDirectoryFilter.STAFF) {
                    all.filter { it.role.isStaff }
                } else {
                    all
                }
            }
        }
        result
            .onSuccess { list ->
                mutableState.update {
                    it.copy(isLoadingUsers = false, users = list.toImmutableList())
                }
            }
            .onFailure { err ->
                mutableState.update {
                    it.copy(
                        isLoadingUsers = false,
                        usersError = err.message ?: "Failed to load users.",
                    )
                }
                syncRoleAfterAuthError(err)
            }
    }

    fun inspectUserHistory(user: CommentModerationUser) {
        screenModelScope.launch {
            mutableState.update { it.copy(isLoadingHistory = true) }
            runCatching { repository.getUserHistory(user.userId, user.clientType) }
                .onSuccess { history ->
                    mutableState.update { it.copy(isLoadingHistory = false, inspectedUserHistory = history) }
                }
                .onFailure { err ->
                    mutableState.update {
                        it.copy(
                            isLoadingHistory = false,
                            statusMessage = err.message ?: "Failed to load user history.",
                        )
                    }
                    syncRoleAfterAuthError(err)
                }
        }
    }

    fun dismissUserHistory() {
        mutableState.update { it.copy(inspectedUserHistory = null, isLoadingHistory = false) }
    }

    fun warnUser(user: CommentModerationUser, reason: String) = runAction(
        successMessage = "Warned @${user.username}.",
        onSuccess = { refreshUsersSection(user) },
    ) {
        repository.warnUser(user.userId, user.clientType, reason)
    }

    fun unwarnUser(user: CommentModerationUser, reason: String) = runAction(
        successMessage = "Cleared warning for @${user.username}.",
        onSuccess = { refreshUsersSection(user) },
    ) {
        repository.unwarnUser(user.userId, user.clientType, reason)
    }

    fun muteUser(user: CommentModerationUser, reason: String, durationHours: Int?) = runAction(
        successMessage = "Muted @${user.username}.",
        onSuccess = { refreshUsersSection(user) },
    ) {
        repository.muteUser(user.userId, user.clientType, reason, durationHours)
    }

    fun unmuteUser(user: CommentModerationUser, reason: String) = runAction(
        successMessage = "Unmuted @${user.username}.",
        onSuccess = { refreshUsersSection(user) },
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
        successMessage = if (shadowBan) "Shadow banned @${user.username}." else "Banned @${user.username}.",
        onSuccess = { refreshUsersSection(user) },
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
        onSuccess = { refreshUsersSection(user) },
    ) {
        repository.unbanUser(user.userId, user.clientType, reason)
    }

    fun changeUserRole(user: CommentModerationUser, newRole: CommentumRole, reason: String?) = runAction(
        successMessage = "Updated @${user.username} to ${newRole.displayLabel}.",
        onSuccess = { refreshUsersSection(user) },
    ) {
        repository.changeUserRole(user.userId, user.clientType, newRole, reason)
    }

    fun deleteUserComment(commentId: Long, owner: CommentModerationUser) = runAction(
        successMessage = "Comment deleted.",
        onSuccess = { inspectUserHistory(owner) },
    ) {
        repository.deleteComment(commentId, asModerator = true)
    }

    fun deleteFlaggedComment(commentId: Long) = runAction(
        successMessage = "Flagged comment deleted.",
        onSuccess = {
            mutableState.update { st ->
                st.copy(moderationQueue = st.moderationQueue.filterNot { it.commentId == commentId }.toImmutableList())
            }
            usersBundleJob?.cancel()
            usersBundleJob = screenModelScope.launch {
                executeLoadModerationQueue()
                executeLoadUserStats()
            }
        },
    ) {
        repository.deleteComment(commentId, asModerator = true)
    }

    private fun refreshUsersSection(affectedUser: CommentModerationUser) {
        val filter = state.value.userFilter
        val query = state.value.userSearchQuery
        val shouldReloadHistory = state.value.inspectedUserHistory?.user?.qualifiedId == affectedUser.qualifiedId
        usersBundleJob?.cancel()
        usersJob?.cancel()
        usersBundleJob = screenModelScope.launch {
            executeLoadUsers(filter, query)
            executeLoadUserStats()
            if (shouldReloadHistory) {
                inspectUserHistory(affectedUser)
            }
        }
    }

    // endregion

    // region Announcements

    fun setAnnouncementSearchQuery(query: String) {
        mutableState.update { it.copy(announcementSearchQuery = query) }
    }

    fun setAnnouncementStatusFilter(status: String) {
        mutableState.update { it.copy(announcementStatusFilter = status) }
        loadAnnouncements(status)
    }

    fun loadAnnouncements(status: String = state.value.announcementStatusFilter) {
        screenModelScope.launch {
            mutableState.update { it.copy(isLoadingAnnouncements = true, announcementsError = null) }
            runCatching { repository.listAnnouncements(status) }
                .onSuccess { list ->
                    val deletedIds = repository.currentDeletedAnnouncementIds()
                    mutableState.update {
                        it.copy(
                            isLoadingAnnouncements = false,
                            announcements = list.filterNot { ann -> ann.id in deletedIds }.toImmutableList(),
                        )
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

    fun openCreateAnnouncementDialog() {
        mutableState.update {
            it.copy(showCreateAnnouncementDialog = true, announcementDialogError = null)
        }
    }

    fun dismissCreateAnnouncementDialog() {
        mutableState.update {
            it.copy(showCreateAnnouncementDialog = false, announcementDialogError = null)
        }
    }

    fun loadAnnouncementForEdit(announcement: CommentAnnouncement) {
        screenModelScope.launch {
            mutableState.update { it.copy(announcementDialogError = null) }
            val detailed = runCatching { repository.getAnnouncementDetail(announcement.id) }
                .getOrNull() ?: announcement
            mutableState.update { it.copy(editingAnnouncementDetail = detailed) }
        }
    }

    fun dismissAnnouncementEditor() {
        mutableState.update { it.copy(editingAnnouncementDetail = null, announcementDialogError = null) }
    }

    fun createAnnouncement(draft: AnnouncementDraftPayload) {
        if (state.value.isSubmittingAction) return
        screenModelScope.launch {
            mutableState.update { it.copy(isSubmittingAction = true, announcementDialogError = null) }
            runCatching { repository.createAnnouncement(draft) }
                .onSuccess {
                    mutableState.update {
                        it.copy(
                            isSubmittingAction = false,
                            showCreateAnnouncementDialog = false,
                            announcementDialogError = null,
                            statusMessage = if (draft.publishImmediately) {
                                "Announcement published across all anime."
                            } else {
                                "Announcement draft saved."
                            },
                        )
                    }
                    loadAnnouncements()
                }
                .onFailure { err ->
                    mutableState.update {
                        it.copy(
                            isSubmittingAction = false,
                            announcementDialogError = err.message ?: "Failed to save announcement.",
                        )
                    }
                    syncRoleAfterAuthError(err)
                }
        }
    }

    fun updateAnnouncement(announcementId: Long, draft: AnnouncementDraftPayload) {
        if (state.value.isSubmittingAction) return
        screenModelScope.launch {
            mutableState.update { it.copy(isSubmittingAction = true, announcementDialogError = null) }
            runCatching { repository.updateAnnouncement(announcementId, draft) }
                .onSuccess {
                    mutableState.update {
                        it.copy(
                            isSubmittingAction = false,
                            editingAnnouncementDetail = null,
                            announcementDialogError = null,
                            statusMessage = "Announcement updated.",
                        )
                    }
                    loadAnnouncements()
                }
                .onFailure { err ->
                    mutableState.update {
                        it.copy(
                            isSubmittingAction = false,
                            announcementDialogError = err.message ?: "Failed to update announcement.",
                        )
                    }
                    syncRoleAfterAuthError(err)
                }
        }
    }

    fun publishAnnouncement(announcementId: Long) = runAction(
        successMessage = "Announcement published across all anime.",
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
        successMessage = "Announcement deleted across all anime.",
        onSuccess = {
            mutableState.update { st ->
                st.copy(
                    announcements = st.announcements.filterNot { it.id == announcementId }.toImmutableList(),
                    editingAnnouncementDetail = st.editingAnnouncementDetail?.takeUnless { it.id == announcementId },
                    selectedAnalytics = st.selectedAnalytics?.takeUnless { it.announcementId == announcementId },
                )
            }
            loadAnnouncements()
        },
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

    fun setStaffSearchQuery(query: String) {
        mutableState.update { it.copy(staffSearchQuery = query) }
    }

    fun openCreateStaffDialog() {
        mutableState.update { it.copy(showCreateStaffDialog = true, staffDialogError = null) }
    }

    fun dismissCreateStaffDialog() {
        mutableState.update { it.copy(showCreateStaffDialog = false, staffDialogError = null) }
    }

    fun openEditStaffDialog(member: CommentStaffMember) {
        mutableState.update { it.copy(editingStaffMember = member, staffDialogError = null) }
    }

    fun dismissEditStaffDialog() {
        mutableState.update { it.copy(editingStaffMember = null, staffDialogError = null) }
    }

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

    fun createStaff(payload: StaffCreatePayload) {
        if (state.value.isSubmittingAction) return
        screenModelScope.launch {
            mutableState.update { it.copy(isSubmittingAction = true, staffDialogError = null) }
            runCatching { repository.createStaff(payload) }
                .onSuccess {
                    mutableState.update {
                        it.copy(
                            isSubmittingAction = false,
                            showCreateStaffDialog = false,
                            staffDialogError = null,
                            statusMessage = "Created staff account @${payload.username.trim()}.",
                        )
                    }
                    loadStaff()
                }
                .onFailure { err ->
                    mutableState.update {
                        it.copy(
                            isSubmittingAction = false,
                            staffDialogError = err.message ?: "Failed to create staff account.",
                        )
                    }
                    syncRoleAfterAuthError(err)
                }
        }
    }

    fun updateStaff(staffId: Long, payload: StaffUpdatePayload) {
        if (state.value.isSubmittingAction) return
        screenModelScope.launch {
            mutableState.update { it.copy(isSubmittingAction = true, staffDialogError = null) }
            runCatching { repository.updateStaff(staffId, payload) }
                .onSuccess {
                    mutableState.update {
                        it.copy(
                            isSubmittingAction = false,
                            editingStaffMember = null,
                            staffDialogError = null,
                            statusMessage = "Staff member updated.",
                        )
                    }
                    loadStaff()
                }
                .onFailure { err ->
                    mutableState.update {
                        it.copy(
                            isSubmittingAction = false,
                            staffDialogError = err.message ?: "Failed to update staff member.",
                        )
                    }
                    syncRoleAfterAuthError(err)
                }
        }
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
        if (err is CommentumUnauthorizedException || err is CommentumForbiddenException) {
            refreshRoleAndActiveTab()
        }
    }

    companion object {
        private const val MIN_SEARCH_CHARS = 2
        private const val SEARCH_DEBOUNCE_MS = 280L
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
