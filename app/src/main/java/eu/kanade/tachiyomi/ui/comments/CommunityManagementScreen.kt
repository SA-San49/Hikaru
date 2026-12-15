package eu.kanade.tachiyomi.ui.comments

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.comments.management.CommunityManagementActions
import eu.kanade.presentation.comments.management.CommunityManagementScreenContent
import eu.kanade.presentation.util.Screen

class CommunityManagementScreen : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel { CommunityManagementScreenModel() }
        val state by screenModel.state.collectAsState()

        val actions = remember(screenModel, navigator) {
            CommunityManagementActions(
                onBack = { navigator.pop() },
                onRefreshAll = screenModel::refreshRoleAndActiveTab,
                onRefreshTab = screenModel::refreshCurrentTab,
                onSelectTab = screenModel::selectTab,
                onClearStatus = screenModel::clearStatusMessage,
                onReportSearchChange = screenModel::setReportSearchQuery,
                onResolveReport = screenModel::resolveReport,
                onSelectUserFilter = screenModel::setUserFilter,
                onSearchUsers = screenModel::searchUsers,
                onInspectUserHistory = screenModel::inspectUserHistory,
                onDismissUserHistory = screenModel::dismissUserHistory,
                onWarnUser = screenModel::warnUser,
                onUnwarnUser = screenModel::unwarnUser,
                onMuteUser = screenModel::muteUser,
                onUnmuteUser = screenModel::unmuteUser,
                onBanUser = screenModel::banUser,
                onUnbanUser = screenModel::unbanUser,
                onChangeUserRole = screenModel::changeUserRole,
                onDeleteUserComment = screenModel::deleteUserComment,
                onDeleteFlaggedComment = screenModel::deleteFlaggedComment,
                onRefreshModerationQueue = screenModel::loadModerationQueue,
                onAnnouncementSearchChange = screenModel::setAnnouncementSearchQuery,
                onSelectAnnouncementStatus = screenModel::setAnnouncementStatusFilter,
                onOpenCreateAnnouncement = screenModel::openCreateAnnouncementDialog,
                onDismissCreateAnnouncement = screenModel::dismissCreateAnnouncementDialog,
                onCreateAnnouncement = screenModel::createAnnouncement,
                onLoadAnnouncementForEdit = screenModel::loadAnnouncementForEdit,
                onDismissAnnouncementEditor = screenModel::dismissAnnouncementEditor,
                onUpdateAnnouncement = screenModel::updateAnnouncement,
                onPublishAnnouncement = screenModel::publishAnnouncement,
                onArchiveAnnouncement = screenModel::archiveAnnouncement,
                onDeleteAnnouncement = screenModel::deleteAnnouncement,
                onViewAnnouncementAnalytics = screenModel::viewAnnouncementAnalytics,
                onDismissAnalytics = screenModel::dismissAnalytics,
                onStaffSearchChange = screenModel::setStaffSearchQuery,
                onOpenCreateStaff = screenModel::openCreateStaffDialog,
                onDismissCreateStaff = screenModel::dismissCreateStaffDialog,
                onOpenEditStaff = screenModel::openEditStaffDialog,
                onDismissEditStaff = screenModel::dismissEditStaffDialog,
                onCreateStaff = screenModel::createStaff,
                onUpdateStaff = screenModel::updateStaff,
                onDeleteStaff = screenModel::deleteStaff,
            )
        }

        CommunityManagementScreenContent(
            state = state,
            actions = actions,
        )
    }
}
