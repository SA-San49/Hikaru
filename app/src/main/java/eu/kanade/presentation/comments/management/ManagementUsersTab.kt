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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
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
import eu.kanade.tachiyomi.data.comments.model.CommentModerationUser
import eu.kanade.tachiyomi.data.comments.model.CommentUserHistory
import eu.kanade.tachiyomi.data.comments.model.CommentUserStats
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import eu.kanade.tachiyomi.ui.comments.UserDirectoryFilter
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

private val HISTORY_MAX_HEIGHT = 360.dp

@Composable
@Suppress("LongMethod", "LongParameterList")
internal fun ManagementUsersTab(
    actorIdentity: CommentumIdentity,
    stats: CommentUserStats?,
    users: ImmutableList<CommentModerationUser>,
    activeFilter: UserDirectoryFilter,
    searchQuery: String,
    isLoading: Boolean,
    error: String?,
    inspectedHistory: CommentUserHistory?,
    isLoadingHistory: Boolean,
    isSubmitting: Boolean,
    actions: CommunityManagementActions,
) {
    var warnTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var unwarnTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var muteTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var unmuteTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var banTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var unbanTarget by remember { mutableStateOf<CommentModerationUser?>(null) }
    var roleTarget by remember { mutableStateOf<CommentModerationUser?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        if (stats != null && (stats.totalUsers > 0 || stats.totalComments > 0)) {
            UserStatsStrip(stats = stats)
        }
        OutlinedTextField(
            value = searchQuery,
            onValueChange = actions.onSearchUsers,
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            placeholder = { Text("Search users by username (min 2 chars)") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(UserDirectoryFilter.entries) { filter ->
                FilterChip(
                    selected = activeFilter == filter && searchQuery.isBlank(),
                    onClick = { actions.onSelectUserFilter(filter) },
                    label = { Text(filter.label) },
                )
            }
        }
        when {
            isLoading && users.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            error != null && users.isEmpty() -> {
                ManagementErrorState(message = error, onRetry = actions.onRefreshTab)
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
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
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
                            onInspect = { actions.onInspectUserHistory(user) },
                            onWarn = { warnTarget = user },
                            onUnwarn = { unwarnTarget = user },
                            onMute = { muteTarget = user },
                            onUnmute = { unmuteTarget = user },
                            onBan = { banTarget = user },
                            onUnban = { unbanTarget = user },
                            onChangeRole = { roleTarget = user },
                        )
                    }
                }
            }
        }
    }

    if (isLoadingHistory) {
        AlertDialog(
            onDismissRequest = actions.onDismissUserHistory,
            title = { Text("Loading user history...") },
            text = {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            },
            confirmButton = {},
        )
    }

    inspectedHistory?.let { history ->
        UserHistoryDialog(
            history = history,
            canDeleteComments = history.user.qualifiedId != actorIdentity.qualifiedId &&
                actorIdentity.role.canModerate(history.user.role),
            onDeleteComment = { commentId -> actions.onDeleteUserComment(commentId, history.user) },
            onDismiss = actions.onDismissUserHistory,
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
            defaultReason = "Mute lifted by moderator",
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
            defaultReason = "Ban lifted by administrator",
            isDestructive = false,
            onConfirm = { reason ->
                actions.onUnbanUser(target, reason)
                unbanTarget = null
            },
            onDismiss = { unbanTarget = null },
        )
    }

    roleTarget?.let { target ->
        val options = actorIdentity.role.assignableRolesFor(target.role)
        if (options.isNotEmpty()) {
            ChangeRoleDialog(
                user = target,
                allowedRoles = options.toImmutableList(),
                onConfirm = { nextRole, reason ->
                    actions.onChangeUserRole(target, nextRole, reason)
                    roleTarget = null
                },
                onDismiss = { roleTarget = null },
            )
        }
    }
}

@Composable
private fun UserStatsStrip(stats: CommentUserStats) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatChip(label = "Users", value = stats.totalUsers, modifier = Modifier.weight(1f))
        StatChip(label = "Banned", value = stats.bannedUsers, modifier = Modifier.weight(1f))
        StatChip(label = "Muted", value = stats.mutedUsers, modifier = Modifier.weight(1f))
        StatChip(label = "Comments", value = stats.totalComments, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun StatChip(label: String, value: Int, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 6.dp),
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
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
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
                        text = "${user.clientType.uppercase()} · ID ${user.userId} · ${user.role.displayLabel}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onInspect, enabled = enabled) {
                    Text("History")
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (user.banned) StatusTag("BANNED", isError = true)
                if (user.shadowBanned) StatusTag("SHADOW BANNED", isError = true)
                if (user.muted) StatusTag("MUTED", isError = false)
                if (user.warnings > 0) StatusTag("${user.warnings} WARNING(S)", isError = false)
            }
            if (canModerate || canChangeRole) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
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
private fun StatusTag(text: String, isError: Boolean) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (isError) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.tertiaryContainer
        },
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (isError) {
                MaterialTheme.colorScheme.onErrorContainer
            } else {
                MaterialTheme.colorScheme.onTertiaryContainer
            },
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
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
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Moderation Actions (${history.actions.size})",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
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
                        Text(
                            text = "• ${rec.action}$reasonPart",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Text(
                    text = "Recent Comments (${history.commentCount})",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                )
                if (history.recentComments.isEmpty()) {
                    Text(
                        text = "No recent comments found.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    history.recentComments.forEach { c ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = c.content.ifBlank { "[deleted]" },
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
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
                maxLines = 3,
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Reason") },
                    maxLines = 3,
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Reason") },
                    maxLines = 3,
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
                    modifier = Modifier.fillMaxWidth().clickable { shadowBan = !shadowBan },
                ) {
                    Checkbox(checked = shadowBan, onCheckedChange = { shadowBan = it })
                    Text("Shadow ban", style = MaterialTheme.typography.bodyMedium)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { deleteAll = !deleteAll },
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
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Current role: ${user.role.displayLabel}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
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
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(selectedRole, reason.trim().takeIf { it.isNotEmpty() }) },
                enabled = selectedRole != user.role,
            ) {
                Text("Update Role")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
