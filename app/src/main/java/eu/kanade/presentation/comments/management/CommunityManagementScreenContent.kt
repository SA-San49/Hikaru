package eu.kanade.presentation.comments.management

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.comments.AnnouncementDraftPayload
import eu.kanade.tachiyomi.data.comments.StaffCreatePayload
import eu.kanade.tachiyomi.data.comments.StaffUpdatePayload
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
import eu.kanade.tachiyomi.data.comments.model.CommentModerationUser
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import eu.kanade.tachiyomi.ui.comments.CommunityManagementState
import eu.kanade.tachiyomi.ui.comments.ManagementTab
import eu.kanade.tachiyomi.ui.comments.UserDirectoryFilter

@Immutable
data class CommunityManagementActions(
    val onBack: () -> Unit,
    val onRefreshAll: () -> Unit,
    val onRefreshTab: () -> Unit,
    val onSelectTab: (ManagementTab) -> Unit,
    val onClearStatus: () -> Unit,
    val onResolveReport: (Long, String, Boolean, String?) -> Unit,
    val onSelectUserFilter: (UserDirectoryFilter) -> Unit,
    val onSearchUsers: (String) -> Unit,
    val onInspectUserHistory: (CommentModerationUser) -> Unit,
    val onDismissUserHistory: () -> Unit,
    val onWarnUser: (CommentModerationUser, String) -> Unit,
    val onUnwarnUser: (CommentModerationUser, String) -> Unit,
    val onMuteUser: (CommentModerationUser, String, Int?) -> Unit,
    val onUnmuteUser: (CommentModerationUser, String) -> Unit,
    val onBanUser: (CommentModerationUser, String, Int?, Boolean, Boolean) -> Unit,
    val onUnbanUser: (CommentModerationUser, String) -> Unit,
    val onChangeUserRole: (CommentModerationUser, CommentumRole, String?) -> Unit,
    val onDeleteUserComment: (Long, CommentModerationUser) -> Unit,
    val onSelectAnnouncementStatus: (String) -> Unit,
    val onCreateAnnouncement: (AnnouncementDraftPayload) -> Unit,
    val onLoadAnnouncementForEdit: (CommentAnnouncement) -> Unit,
    val onDismissAnnouncementEditor: () -> Unit,
    val onUpdateAnnouncement: (Long, AnnouncementDraftPayload) -> Unit,
    val onPublishAnnouncement: (Long) -> Unit,
    val onArchiveAnnouncement: (Long) -> Unit,
    val onDeleteAnnouncement: (Long) -> Unit,
    val onViewAnnouncementAnalytics: (Long) -> Unit,
    val onDismissAnalytics: () -> Unit,
    val onCreateStaff: (StaffCreatePayload) -> Unit,
    val onUpdateStaff: (Long, StaffUpdatePayload) -> Unit,
    val onDeleteStaff: (Long) -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CommunityManagementScreenContent(
    state: CommunityManagementState,
    actions: CommunityManagementActions,
    modifier: Modifier = Modifier,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        actions.onClearStatus()
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = state.identity?.role?.managementPanelTitle ?: "Community Management",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = actions.onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
                actions = {
                    IconButton(onClick = actions.onRefreshTab) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = "Refresh",
                        )
                    }
                },
            )
        },
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
        ) {
            if (state.isSubmittingAction) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            when {
                state.isVerifyingRole -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator()
                            Text(
                                text = "Verifying account role with Commentum...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                !state.hasStaffAccess || state.identity == null -> {
                    AccessDeniedPlaceholder(
                        message = state.accessError ?: "Staff permissions required.",
                        onRetry = actions.onRefreshAll,
                    )
                }
                else -> {
                    VerifiedStaffBanner(identity = state.identity)
                    if (state.visibleTabs.isNotEmpty()) {
                        val selectedIndex = state.visibleTabs.indexOf(state.selectedTab).coerceAtLeast(0)
                        PrimaryScrollableTabRow(
                            selectedTabIndex = selectedIndex,
                            edgePadding = 16.dp,
                        ) {
                            state.visibleTabs.forEach { tab ->
                                Tab(
                                    selected = tab == state.selectedTab,
                                    onClick = { actions.onSelectTab(tab) },
                                    text = { Text(tab.label, maxLines = 1) },
                                )
                            }
                        }
                    }
                    when (state.selectedTab) {
                        ManagementTab.REPORTS -> ManagementReportsTab(
                            reports = state.reports,
                            isLoading = state.isLoadingReports,
                            error = state.reportsError,
                            isSubmitting = state.isSubmittingAction,
                            onRefresh = actions.onRefreshTab,
                            onResolveReport = actions.onResolveReport,
                        )
                        ManagementTab.USERS -> ManagementUsersTab(
                            actorIdentity = state.identity,
                            stats = state.userStats,
                            users = state.users,
                            activeFilter = state.userFilter,
                            searchQuery = state.userSearchQuery,
                            isLoading = state.isLoadingUsers,
                            error = state.usersError,
                            inspectedHistory = state.inspectedUserHistory,
                            isLoadingHistory = state.isLoadingHistory,
                            isSubmitting = state.isSubmittingAction,
                            actions = actions,
                        )
                        ManagementTab.ANNOUNCEMENTS -> ManagementAnnouncementsTab(
                            actorRole = state.role,
                            announcements = state.announcements,
                            statusFilter = state.announcementStatusFilter,
                            isLoading = state.isLoadingAnnouncements,
                            error = state.announcementsError,
                            analytics = state.selectedAnalytics,
                            editingDetail = state.editingAnnouncementDetail,
                            isSubmitting = state.isSubmittingAction,
                            actions = actions,
                        )
                        ManagementTab.STAFF -> ManagementStaffTab(
                            actorRole = state.role,
                            staff = state.staff,
                            isLoading = state.isLoadingStaff,
                            error = state.staffError,
                            isSubmitting = state.isSubmittingAction,
                            onRefresh = actions.onRefreshTab,
                            onCreateStaff = actions.onCreateStaff,
                            onUpdateStaff = actions.onUpdateStaff,
                            onDeleteStaff = actions.onDeleteStaff,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VerifiedStaffBanner(identity: CommentumIdentity) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.AdminPanelSettings,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "@${identity.username.ifBlank { identity.userId }}",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${identity.provider.displayName} · ID ${identity.userId}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    text = identity.role.displayLabel.uppercase(),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun AccessDeniedPlaceholder(
    message: String,
    onRetry: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(44.dp),
            )
            Text(
                text = "Staff Access Required",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Button(onClick = onRetry) {
                Text("Re-verify Role")
            }
        }
    }
}
