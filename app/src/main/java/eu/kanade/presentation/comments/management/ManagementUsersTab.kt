package eu.kanade.presentation.comments.management

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.comments.CommentTimestampFormatter
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentModerationUser
import eu.kanade.tachiyomi.data.comments.model.CommentUserHistory
import eu.kanade.tachiyomi.data.comments.model.CommentUserStats
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import eu.kanade.tachiyomi.ui.comments.CommunityManagementState
import eu.kanade.tachiyomi.ui.comments.UserDirectoryFilter
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

private const val REASON_MAX_LINES = 3
private const val COMMENT_PREVIEW_MAX_LINES = 3
private val HISTORY_MAX_HEIGHT = 380.dp
private val OUTER_PAD_H = 16.dp
private val OUTER_PAD_V = 8.dp
private val CHIP_PAD_V = 4.dp
private val STATS_PAD_V = 6.dp
private val CARD_CORNER = 14.dp
private val STAT_CORNER = 12.dp
private val INNER_CARD_CORNER = 10.dp
private val CARD_PAD = 14.dp
private val INNER_PAD = 10.dp
private val ITEM_GAP = 8.dp
private val LIST_GAP = 10.dp
private val TINY_GAP = 6.dp
private val PROGRESS_HEIGHT = 2.dp

@Composable
@Suppress("LongMethod")
internal fun ManagementUsersTab(
    state: CommunityManagementState,
    actions: CommunityManagementActions,
    modifier: Modifier = Modifier,
) {
    val actorIdentity = state.identity ?: return
    var warnTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var unwarnTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var muteTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var unmuteTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var banTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var unbanTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var roleTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var deleteFlaggedTarget by remember { mutableStateOf<CommentItem?>(null) }

    val visibleUsers = remember(state.users, state.userSearchQuery) {
        val trimmed = state.userSearchQuery.trim()
        if (trimmed.length == 1) {
            state.users.filter {
                it.username.contains(trimmed, ignoreCase = true) ||
                    it.userId.contains(trimmed, ignoreCase = true)
            }.toImmutableList()
        } else {
            state.users
        }
    }

    val visibleFlagged = remember(state.moderationQueue, state.userSearchQuery) {
        val trimmed = state.userSearchQuery.trim()
        if (trimmed.isEmpty()) {
            state.moderationQueue
        } else {
            state.moderationQueue.filter { item ->
                item.resolvedUsername.contains(trimmed, ignoreCase = true) ||
                    item.content.contains(trimmed, ignoreCase = true) ||
                    item.mediaTitle.orEmpty().contains(trimmed, ignoreCase = true)
            }.toImmutableList()
        }
    }

    val isFlaggedFilter = state.userFilter == UserDirectoryFilter.FLAGGED
    val isRefreshingList = if (isFlaggedFilter) state.isLoadingModerationQueue else state.isLoadingUsers

    Column(modifier = modifier.fillMaxSize()) {
        if (state.userStats != null) {
            UserStatsStrip(
                stats = state.userStats,
                flaggedCount = state.moderationQueue.size,
            )
        }
        ManagementSearchBar(
            query = state.userSearchQuery,
            onQueryChange = actions.onSearchUsers,
            placeholder = if (isFlaggedFilter) {
                "Filter flagged comments…"
            } else {
                "Search @username (min 2 chars)…"
            },
            modifier = Modifier.padding(horizontal = OUTER_PAD_H, vertical = STATS_PAD_V),
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = OUTER_PAD_H, vertical = CHIP_PAD_V),
            horizontalArrangement = Arrangement.spacedBy(ITEM_GAP),
        ) {
            items(UserDirectoryFilter.entries) { filter ->
                val chipLabel = if (filter == UserDirectoryFilter.FLAGGED && state.moderationQueue.isNotEmpty()) {
                    "${filter.label} (${state.moderationQueue.size})"
                } else {
                    filter.label
                }
                FilterChip(
                    selected = state.userFilter == filter,
                    onClick = { actions.onSelectUserFilter(filter) },
                    label = { Text(chipLabel) },
                )
            }
        }
        if (isRefreshingList) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(PROGRESS_HEIGHT),
            )
        }

        if (isFlaggedFilter) {
            FlaggedQueueContent(
                items = visibleFlagged,
                hasAnyQueueItems = state.moderationQueue.isNotEmpty(),
                isLoading = state.isLoadingModerationQueue,
                error = state.moderationQueueError,
                isSubmitting = state.isSubmittingAction,
                onRetry = actions.onRefreshModerationQueue,
                onDelete = { deleteFlaggedTarget = it },
            )
        } else {
            UserDirectoryContent(
                actorIdentity = actorIdentity,
                users = visibleUsers,
                hasLoadedUsers = state.users.isNotEmpty(),
                isLoading = state.isLoadingUsers,
                error = state.usersError,
                isSubmitting = state.isSubmittingAction,
                onRetry = actions.onRefreshTab,
                onInspect = actions.onInspectUserHistory,
                onWarn = { warnTarget = it },
                onUnwarn = { unwarnTarget = it },
                onMute = { muteTarget = it },
                onUnmute = { unmuteTarget = it },
                onBan = { banTarget = it },
                onUnban = { unbanTarget = it },
                onChangeRole = { roleTarget = it },
            )
        }
    }

    if (state.isLoadingHistory) {
        AlertDialog(
            onDismissRequest = actions.onDismissUserHistory,
            title = { Text("Loading user history…") },
            text = {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            },
            confirmButton = {},
        )
    }

    state.inspectedUserHistory?.let { history ->
        UserHistoryDialog(
            history = history,
            canDeleteComments = history.user.qualifiedId != actorIdentity.qualifiedId &&
                actorIdentity.role.canModerate(history.user.role),
            onDeleteComment = { commentId -> actions.onDeleteUserComment(commentId, history.user) },
            onDismiss = actions.onDismissUserHistory,
        )
    }

    deleteFlaggedTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteFlaggedTarget = null },
            title = { Text("Delete flagged comment?") },
            text = { Text("Permanently remove @${target.resolvedUsername}'s flagged comment?") },
            confirmButton = {
                Button(
                    onClick = {
                        actions.onDeleteFlaggedComment(target.commentId)
                        deleteFlaggedTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteFlaggedTarget = null }) { Text("Cancel") }
            },
        )
    }

    warnTarget?.let { target ->
        SimpleReasonDialog(
            title = "Warn @${target.username}",
            confirmLabel = "Warn",
            defaultReason = "Community guideline violation",
            isDestructive = false,
            onConfirm = { reason ->
                actions.onWarnUser(target, reason)
                warnTarget = null
            },
            onDismiss = { warnTarget = null },
        )
    }

    unwarnTarget?.let { target ->
        SimpleReasonDialog(
            title = "Remove Warning (@${target.username})",
            confirmLabel = "Remove Warning",
            defaultReason = "Warning reviewed and cleared",
            isDestructive = false,
            onConfirm = { reason ->
                actions.onUnwarnUser(target, reason)
                unwarnTarget = null
            },
            onDismiss = { unwarnTarget = null },
        )
    }

    muteTarget?.let { target ->
        MuteUserDialog(
            user = target,
            onConfirm = { reason, hours ->
                actions.onMuteUser(target, reason, hours)
                muteTarget = null
            },
            onDismiss = { muteTarget = null },
        )
    }

    unmuteTarget?.let { target ->
        SimpleReasonDialog(
            title = "Unmute @${target.username}",
            confirmLabel = "Unmute",
            defaultReason = "Mute expired or appealed",
            isDestructive = false,
            onConfirm = { reason ->
                actions.onUnmuteUser(target, reason)
                unmuteTarget = null
            },
            onDismiss = { unmuteTarget = null },
        )
    }

    banTarget?.let { target ->
        BanUserManagementDialog(
            user = target,
            onConfirm = { reason, hours, shadow, deleteAll ->
                actions.onBanUser(target, reason, hours, shadow, deleteAll)
                banTarget = null
            },
            onDismiss = { banTarget = null },
        )
    }

    unbanTarget?.let { target ->
        SimpleReasonDialog(
            title = "Unban @${target.username}",
            confirmLabel = "Unban",
            defaultReason = "Ban lifted after review",
            isDestructive = false,
            onConfirm = { reason ->
                actions.onUnbanUser(target, reason)
                unbanTarget = null
            },
            onDismiss = { unbanTarget = null },
        )
    }

    roleTarget?.let { target ->
        val allowedRoles = actorIdentity.role.assignableRolesFor(target.role)
        if (allowedRoles.isNotEmpty()) {
            ChangeRoleDialog(
                user = target,
                allowedRoles = allowedRoles.toImmutableList(),
                onConfirm = { newRole, reason ->
                    actions.onChangeUserRole(target, newRole, reason)
                    roleTarget = null
                },
                onDismiss = { roleTarget = null },
            )
        }
    }
}

@Composable
@Suppress("LongMethod")
private fun FlaggedQueueContent(
    items: ImmutableList<CommentItem>,
    hasAnyQueueItems: Boolean,
    isLoading: Boolean,
    error: String?,
    isSubmitting: Boolean,
    onRetry: () -> Unit,
    onDelete: (CommentItem) -> Unit,
) {
    when {
        isLoading && items.isEmpty() -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
        error != null && items.isEmpty() -> {
            ManagementErrorState(message = error, onRetry = onRetry)
        }
        !hasAnyQueueItems -> {
            ManagementEmptyState(
                title = "No flagged comments",
                subtitle = "No comments are currently waiting in the moderation queue.",
            )
        }
        items.isEmpty() -> {
            ManagementEmptyState(
                title = "No matching flagged comments",
                subtitle = "Try another keyword or clear your search.",
            )
        }
        else -> {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = OUTER_PAD_H, vertical = OUTER_PAD_V),
                verticalArrangement = Arrangement.spacedBy(LIST_GAP),
            ) {
                items(items, key = { "flagged_${it.commentId}" }) { item ->
                    val timeLabel = CommentTimestampFormatter.formatCommentTimestamp(item.timestamp)
                    Surface(
                        shape = RoundedCornerShape(CARD_CORNER),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(CARD_PAD),
                            verticalArrangement = Arrangement.spacedBy(ITEM_GAP),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "@${item.resolvedUsername}",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    modifier = Modifier.weight(1f),
                                )
                                ManagementStatusBadge(
                                    text = "${item.reportCount} report(s)",
                                    isError = true,
                                )
                            }
                            if (timeLabel.isNotBlank()) {
                                Text(
                                    text = timeLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(INNER_CARD_CORNER),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = item.content.ifBlank { "[empty]" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = COMMENT_PREVIEW_MAX_LINES,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(INNER_PAD),
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                Button(
                                    onClick = { onDelete(item) },
                                    enabled = !isSubmitting,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError,
                                    ),
                                ) {
                                    Text("Delete Comment")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
@Suppress("LongParameterList", "LongMethod")
private fun UserDirectoryContent(
    actorIdentity: CommentumIdentity,
    users: ImmutableList<CommentModerationUser>,
    hasLoadedUsers: Boolean,
    isLoading: Boolean,
    error: String?,
    isSubmitting: Boolean,
    onRetry: () -> Unit,
    onInspect: (CommentModerationUser) -> Unit,
    onWarn: (CommentModerationUser) -> Unit,
    onUnwarn: (CommentModerationUser) -> Unit,
    onMute: (CommentModerationUser) -> Unit,
    onUnmute: (CommentModerationUser) -> Unit,
    onBan: (CommentModerationUser) -> Unit,
    onUnban: (CommentModerationUser) -> Unit,
    onChangeRole: (CommentModerationUser) -> Unit,
) {
    when {
        isLoading && !hasLoadedUsers -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
        error != null && !hasLoadedUsers -> {
            ManagementErrorState(message = error, onRetry = onRetry)
        }
        users.isEmpty() -> {
            ManagementEmptyState(
                title = "No users found",
                subtitle = "Try another filter or search query.",
            )
        }
        else -> {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = OUTER_PAD_H, vertical = OUTER_PAD_V),
                verticalArrangement = Arrangement.spacedBy(LIST_GAP),
            ) {
                items(users, key = { it.qualifiedId }) { user ->
                    val isSelf = user.qualifiedId == actorIdentity.qualifiedId
                    val canMod = !isSelf && actorIdentity.role.canModerate(user.role)
                    val assignableRoles = if (isSelf) {
                        emptyList()
                    } else {
                        actorIdentity.role.assignableRolesFor(user.role)
                    }
                    ModerationUserCard(
                        user = user,
                        canModerate = canMod,
                        canBan = canMod && actorIdentity.role.canBanUsers,
                        canChangeRole = assignableRoles.isNotEmpty(),
                        enabled = !isSubmitting,
                        onInspect = { onInspect(user) },
                        onWarn = { onWarn(user) },
                        onUnwarn = { onUnwarn(user) },
                        onMute = { onMute(user) },
                        onUnmute = { onUnmute(user) },
                        onBan = { onBan(user) },
                        onUnban = { onUnban(user) },
                        onChangeRole = { onChangeRole(user) },
                    )
                }
            }
        }
    }
}

@Composable
private fun UserStatsStrip(
    stats: CommentUserStats,
    flaggedCount: Int,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = OUTER_PAD_H, vertical = STATS_PAD_V),
        horizontalArrangement = Arrangement.spacedBy(ITEM_GAP),
    ) {
        StatChip(label = "Users", value = stats.totalUsers, modifier = Modifier.weight(1f))
        StatChip(label = "Banned", value = stats.bannedUsers, modifier = Modifier.weight(1f))
        StatChip(label = "Muted", value = stats.mutedUsers, modifier = Modifier.weight(1f))
        StatChip(label = "Flagged", value = flaggedCount, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun StatChip(label: String, value: Int, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(STAT_CORNER),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(vertical = OUTER_PAD_V, horizontal = TINY_GAP),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = value.toString(),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@Suppress("LongParameterList", "LongMethod")
private fun ModerationUserCard(
    user: CommentModerationUser,
    canModerate: Boolean,
    canBan: Boolean,
    canChangeRole: Boolean,
    enabled: Boolean,
    onInspect: () -> Unit,
    onWarn: () -> Unit,
    onUnwarn: () -> Unit,
    onMute: () -> Unit,
    onUnmute: () -> Unit,
    onBan: () -> Unit,
    onUnban: () -> Unit,
    onChangeRole: () -> Unit,
) {
    val joinedDate = CommentTimestampFormatter.formatLocalDate(user.createdAt)
    val metaParts = buildList {
        add(user.clientType.uppercase())
        add("ID ${user.userId}")
        add(user.role.displayLabel)
        if (joinedDate.isNotBlank()) add("Joined $joinedDate")
    }
    Surface(
        shape = RoundedCornerShape(CARD_CORNER),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(CARD_PAD),
            verticalArrangement = Arrangement.spacedBy(ITEM_GAP),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "@${user.username}",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onInspect, enabled = enabled) {
                    Text("History")
                }
            }
            val isSanctioned = user.banned || user.shadowBanned || user.muted
            if (isSanctioned || user.warnings > 0) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(TINY_GAP),
                    verticalArrangement = Arrangement.spacedBy(CHIP_PAD_V),
                ) {
                    if (user.banned) ManagementStatusBadge("BANNED", isError = true)
                    if (user.shadowBanned) ManagementStatusBadge("SHADOW BANNED", isError = true)
                    if (user.muted) ManagementStatusBadge("MUTED")
                    if (user.warnings > 0) ManagementStatusBadge("${user.warnings} WARNING(S)")
                }
            }
            if (canModerate || canChangeRole) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(TINY_GAP),
                    verticalArrangement = Arrangement.spacedBy(TINY_GAP),
                ) {
                    if (canModerate) {
                        OutlinedButton(onClick = onWarn, enabled = enabled) { Text("Warn") }
                        if (user.warnings > 0) {
                            OutlinedButton(onClick = onUnwarn, enabled = enabled) { Text("Unwarn") }
                        }
                        if (user.muted) {
                            OutlinedButton(onClick = onUnmute, enabled = enabled) { Text("Unmute") }
                        } else {
                            OutlinedButton(onClick = onMute, enabled = enabled) { Text("Mute") }
                        }
                    }
                    if (canBan) {
                        if (user.banned || user.shadowBanned) {
                            OutlinedButton(onClick = onUnban, enabled = enabled) { Text("Unban") }
                        } else {
                            Button(
                                onClick = onBan,
                                enabled = enabled,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                ),
                            ) {
                                Text("Ban")
                            }
                        }
                    }
                    if (canChangeRole) {
                        OutlinedButton(onClick = onChangeRole, enabled = enabled) { Text("Role") }
                    }
                }
            }
        }
    }
}

@Composable
@Suppress("LongMethod")
private fun UserHistoryDialog(
    history: CommentUserHistory,
    canDeleteComments: Boolean,
    onDeleteComment: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("@${history.user.username} (${history.user.role.displayLabel})") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = HISTORY_MAX_HEIGHT)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(ITEM_GAP),
            ) {
                Text(
                    text = "Moderation Actions (${history.actions.size})",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                )
                if (history.actions.isEmpty()) {
                    Text(
                        text = "No moderation actions recorded.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    history.actions.forEach { rec ->
                        val reasonPart = rec.reason?.let { ": $it" }.orEmpty()
                        val timePart = CommentTimestampFormatter.formatLocalDateTime(rec.createdAt)
                            .takeIf { it.isNotBlank() }
                            ?.let { " · $it" }
                            .orEmpty()
                        Text(
                            text = "• ${rec.action.uppercase()}$reasonPart$timePart",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                HorizontalDivider()
                Text(
                    text = "Recent Comments (${history.commentCount})",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                )
                if (history.recentComments.isEmpty()) {
                    Text(
                        text = "No recent comments found.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    history.recentComments.forEach { c ->
                        val cTime = CommentTimestampFormatter.formatCommentTimestamp(c.timestamp)
                        Surface(
                            shape = RoundedCornerShape(INNER_CARD_CORNER),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(INNER_PAD),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(ITEM_GAP),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = c.content.ifBlank { "[deleted]" },
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = COMMENT_PREVIEW_MAX_LINES,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (cTime.isNotBlank()) {
                                        Text(
                                            text = cTime,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (canDeleteComments && !c.isDeleted) {
                                    TextButton(onClick = { onDeleteComment(c.commentId) }) {
                                        Text("Delete", color = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

@Composable
private fun SimpleReasonDialog(
    title: String,
    confirmLabel: String,
    defaultReason: String,
    isDestructive: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var reason by remember { mutableStateOf(defaultReason) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = reason,
                onValueChange = { reason = it },
                label = { Text("Reason") },
                maxLines = REASON_MAX_LINES,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(reason.trim().ifBlank { defaultReason }) },
                colors = if (isDestructive) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    )
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun MuteUserDialog(
    user: CommentModerationUser,
    onConfirm: (String, Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    var reason by remember { mutableStateOf("Repeated rule violation") }
    var hoursText by remember { mutableStateOf("24") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Mute @${user.username}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(ITEM_GAP)) {
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Reason") },
                    maxLines = REASON_MAX_LINES,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = hoursText,
                    onValueChange = { hoursText = it.filter(Char::isDigit) },
                    label = { Text("Duration hours (blank = permanent)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val hours = hoursText.toIntOrNull()?.takeIf { it > 0 }
                    onConfirm(reason.trim().ifBlank { "Repeated rule violation" }, hours)
                },
            ) {
                Text("Mute")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
@Suppress("LongMethod")
private fun BanUserManagementDialog(
    user: CommentModerationUser,
    onConfirm: (String, Int?, Boolean, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var reason by remember { mutableStateOf("Severe guideline violation") }
    var hoursText by remember { mutableStateOf("") }
    var shadowBan by remember { mutableStateOf(false) }
    var deleteAll by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Ban @${user.username}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(ITEM_GAP)) {
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Reason") },
                    maxLines = REASON_MAX_LINES,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = hoursText,
                    onValueChange = { hoursText = it.filter(Char::isDigit) },
                    label = { Text("Duration hours (blank = permanent)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { shadowBan = !shadowBan },
                ) {
                    Checkbox(checked = shadowBan, onCheckedChange = { shadowBan = it })
                    Text("Shadow ban", style = MaterialTheme.typography.bodyMedium)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { deleteAll = !deleteAll },
                ) {
                    Checkbox(checked = deleteAll, onCheckedChange = { deleteAll = it })
                    Text("Delete all comments by user", style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val hours = hoursText.toIntOrNull()?.takeIf { it > 0 }
                    onConfirm(reason.trim().ifBlank { "Severe guideline violation" }, hours, shadowBan, deleteAll)
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text(if (shadowBan) "Shadow Ban" else "Ban")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChangeRoleDialog(
    user: CommentModerationUser,
    allowedRoles: ImmutableList<CommentumRole>,
    onConfirm: (CommentumRole, String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedRole by remember {
        mutableStateOf(allowedRoles.firstOrNull { it != user.role } ?: allowedRoles.first())
    }
    var reason by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Change role for @${user.username}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(LIST_GAP)) {
                Text(
                    text = "Current role: ${user.role.displayLabel}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(TINY_GAP),
                    verticalArrangement = Arrangement.spacedBy(TINY_GAP),
                ) {
                    allowedRoles.forEach { candidate ->
                        FilterChip(
                            selected = selectedRole == candidate,
                            onClick = { selectedRole = candidate },
                            label = { Text(candidate.displayLabel) },
                        )
                    }
                }
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Reason (optional)") },
                    maxLines = REASON_MAX_LINES,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(selectedRole, reason.trim().takeIf { it.isNotEmpty() })
                },
            ) {
                Text("Update Role")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
