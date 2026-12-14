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
import androidx.compose.material.icons.outlined.Badge
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.ManageAccounts
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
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
import eu.kanade.tachiyomi.data.comments.model.CommentStaffMember
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import eu.kanade.tachiyomi.ui.comments.CommunityManagementState
import eu.kanade.tachiyomi.ui.comments.ManagementTab
import eu.kanade.tachiyomi.ui.comments.UserDirectoryFilter

private val BANNER_CORNER = 14.dp
private val ROLE_BADGE_CORNER = 8.dp
private val BANNER_PAD_H = 16.dp
private val BANNER_PAD_V = 8.dp
private val BANNER_INNER_H = 14.dp
private val BANNER_INNER_V = 10.dp
private val BANNER_ICON_SIZE = 22.dp
private val TAB_ICON_SIZE = 18.dp
private val DENIED_ICON_SIZE = 44.dp
private val SPACING_LARGE = 24.dp
private val SPACING_MEDIUM = 12.dp
private val SPACING_SMALL = 10.dp
private val SPACING_TINY = 6.dp
private val PROGRESS_HEIGHT = 2.dp
private val REPORT_BADGE_CAP = 99

@Immutable
data class CommunityManagementActions(
    val onBack: () -> Unit,
    val onRefreshAll: () -> Unit,
    val onRefreshTab: () -> Unit,
    val onSelectTab: (ManagementTab) -> Unit,
    val onClearStatus: () -> Unit,
    val onReportSearchChange: (String) -> Unit,
    val onResolveReport: (commentId: Long, resolution: String, deleteComment: Boolean, reviewNotes: String?) -> Unit,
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
    val onDeleteFlaggedComment: (Long) -> Unit,
    val onRefreshModerationQueue: () -> Unit,
    val onAnnouncementSearchChange: (String) -> Unit,
    val onSelectAnnouncementStatus: (String) -> Unit,
    val onOpenCreateAnnouncement: () -> Unit,
    val onDismissCreateAnnouncement: () -> Unit,
    val onCreateAnnouncement: (AnnouncementDraftPayload) -> Unit,
    val onLoadAnnouncementForEdit: (CommentAnnouncement) -> Unit,
    val onDismissAnnouncementEditor: () -> Unit,
    val onUpdateAnnouncement: (Long, AnnouncementDraftPayload) -> Unit,
    val onPublishAnnouncement: (Long) -> Unit,
    val onArchiveAnnouncement: (Long) -> Unit,
    val onDeleteAnnouncement: (Long) -> Unit,
    val onViewAnnouncementAnalytics: (Long) -> Unit,
    val onDismissAnalytics: () -> Unit,
    val onStaffSearchChange: (String) -> Unit,
    val onOpenCreateStaff: () -> Unit,
    val onDismissCreateStaff: () -> Unit,
    val onOpenEditStaff: (CommentStaffMember) -> Unit,
    val onDismissEditStaff: () -> Unit,
    val onCreateStaff: (StaffCreatePayload) -> Unit,
    val onUpdateStaff: (Long, StaffUpdatePayload) -> Unit,
    val onDeleteStaff: (Long) -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("LongMethod")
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
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                Snackbar(
                    snackbarData = data,
                    shape = RoundedCornerShape(SPACING_MEDIUM),
                )
            }
        },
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
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(PROGRESS_HEIGHT),
                )
            }
            when {
                state.isVerifyingRole -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(SPACING_MEDIUM),
                        ) {
                            CircularProgressIndicator()
                            Text(
                                text = "Verifying account role with Commentum…",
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
                        PrimaryTabRow(selectedTabIndex = selectedIndex) {
                            state.visibleTabs.forEach { tab ->
                                val icon = when (tab) {
                                    ManagementTab.REPORTS -> Icons.Outlined.Flag
                                    ManagementTab.USERS -> Icons.Outlined.ManageAccounts
                                    ManagementTab.ANNOUNCEMENTS -> Icons.Outlined.Campaign
                                    ManagementTab.STAFF -> Icons.Outlined.Badge
                                }
                                val title = if (tab == ManagementTab.REPORTS && state.reports.isNotEmpty()) {
                                    val countText = if (state.reports.size > REPORT_BADGE_CAP) {
                                        "$REPORT_BADGE_CAP+"
                                    } else {
                                        state.reports.size.toString()
                                    }
                                    "${tab.label} ($countText)"
                                } else {
                                    tab.label
                                }
                                Tab(
                                    selected = tab == state.selectedTab,
                                    onClick = { actions.onSelectTab(tab) },
                                    icon = {
                                        Icon(
                                            imageVector = icon,
                                            contentDescription = tab.label,
                                            modifier = Modifier.size(TAB_ICON_SIZE),
                                        )
                                    },
                                    text = {
                                        Text(
                                            text = title,
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                )
                            }
                        }
                    }
                    when (state.selectedTab) {
                        ManagementTab.REPORTS -> ManagementReportsTab(
                            state = state,
                            actions = actions,
                        )
                        ManagementTab.USERS -> ManagementUsersTab(
                            state = state,
                            actions = actions,
                        )
                        ManagementTab.ANNOUNCEMENTS -> ManagementAnnouncementsTab(
                            state = state,
                            actions = actions,
                        )
                        ManagementTab.STAFF -> ManagementStaffTab(
                            state = state,
                            actions = actions,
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
        shape = RoundedCornerShape(BANNER_CORNER),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = BANNER_PAD_H, vertical = BANNER_PAD_V),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = BANNER_INNER_H, vertical = BANNER_INNER_V),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SPACING_SMALL),
        ) {
            Icon(
                imageVector = Icons.Outlined.AdminPanelSettings,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(BANNER_ICON_SIZE),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "@${identity.username.ifBlank { identity.userId }}",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "AniList · ID ${identity.userId}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(ROLE_BADGE_CORNER),
            ) {
                Text(
                    text = identity.role.displayLabel.uppercase(),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = BANNER_PAD_V, vertical = BANNER_PAD_V / 2),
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
            .padding(SPACING_LARGE),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(SPACING_SMALL),
        ) {
            Icon(
                imageVector = Icons.Outlined.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(DENIED_ICON_SIZE),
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
            Spacer(modifier = Modifier.height(SPACING_TINY))
            Button(onClick = onRetry) {
                Text("Re-verify Role")
            }
        }
    }
}
