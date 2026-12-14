package eu.kanade.presentation.comments.management

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import eu.kanade.tachiyomi.data.comments.StaffCreatePayload
import eu.kanade.tachiyomi.data.comments.StaffUpdatePayload
import eu.kanade.tachiyomi.data.comments.model.CommentStaffMember
import eu.kanade.tachiyomi.data.comments.model.CommentumProvider
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import eu.kanade.tachiyomi.ui.comments.CommunityManagementState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

private const val MIN_STAFF_PASSWORD_LENGTH = 8
private val OUTER_PAD_H = 16.dp
private val OUTER_PAD_V = 8.dp
private val CARD_CORNER = 14.dp
private val DIALOG_CORNER = 22.dp
private val DIALOG_MAX_HEIGHT = 640.dp
private val CARD_PAD = 14.dp
private val DIALOG_PAD = 20.dp
private val ITEM_GAP = 8.dp
private val LIST_GAP = 10.dp
private val TINY_GAP = 6.dp
private val BUTTON_PROGRESS_SIZE = 16.dp
private val BUTTON_PROGRESS_STROKE = 2.dp

@Composable
@Suppress("LongMethod")
internal fun ManagementStaffTab(
    state: CommunityManagementState,
    actions: CommunityManagementActions,
    modifier: Modifier = Modifier,
) {
    var deleteTarget by remember { mutableStateOf<CommentStaffMember?>(null) }
    val assignableRoles = remember(state.role) {
        state.role.assignableDashboardStaffRoles().toImmutableList()
    }
    val filteredStaff = remember(state.staff, state.staffSearchQuery) {
        val q = state.staffSearchQuery.trim()
        if (q.isEmpty()) {
            state.staff
        } else {
            state.staff.filter { member ->
                member.username.contains(q, ignoreCase = true) ||
                    member.displayName.contains(q, ignoreCase = true) ||
                    member.role.displayLabel.contains(q, ignoreCase = true) ||
                    member.linkedUserId.orEmpty().contains(q, ignoreCase = true) ||
                    member.linkedUsername.orEmpty().contains(q, ignoreCase = true)
            }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = OUTER_PAD_H, vertical = OUTER_PAD_V),
            horizontalArrangement = Arrangement.spacedBy(ITEM_GAP),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ManagementSearchBar(
                query = state.staffSearchQuery,
                onQueryChange = actions.onStaffSearchChange,
                placeholder = "Search staff, role, or AniList ID…",
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = actions.onOpenCreateStaff,
                enabled = !state.isSubmittingAction && assignableRoles.isNotEmpty(),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Add,
                    contentDescription = null,
                    modifier = Modifier.size(BUTTON_PROGRESS_SIZE),
                )
                Spacer(modifier = Modifier.size(TINY_GAP))
                Text("Add", maxLines = 1)
            }
        }

        when {
            state.isLoadingStaff && state.staff.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.staffError != null && state.staff.isEmpty() -> {
                ManagementErrorState(message = state.staffError, onRetry = actions.onRefreshTab)
            }
            state.staff.isEmpty() -> {
                ManagementEmptyState(
                    title = "No staff accounts",
                    subtitle = "Tap + Add to create a dashboard staff account linked to AniList.",
                )
            }
            filteredStaff.isEmpty() -> {
                ManagementEmptyState(
                    title = "No matching staff",
                    subtitle = "Try another username, role, or AniList ID.",
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = OUTER_PAD_H, vertical = OUTER_PAD_V),
                    verticalArrangement = Arrangement.spacedBy(LIST_GAP),
                ) {
                    items(filteredStaff, key = { it.id }) { member ->
                        val isHighRank = member.role.rank >= CommentumRole.SUPER_ADMIN.rank
                        val canEditMember = state.role == CommentumRole.OWNER || !isHighRank
                        val canDeleteMember = state.role.canDeleteStaff && member.role != CommentumRole.OWNER
                        StaffMemberCard(
                            member = member,
                            canEdit = canEditMember,
                            canDelete = canDeleteMember,
                            enabled = !state.isSubmittingAction,
                            onEdit = { actions.onOpenEditStaff(member) },
                            onDelete = { deleteTarget = member },
                        )
                    }
                }
            }
        }
    }

    if (state.showCreateStaffDialog) {
        CreateStaffDialog(
            allowedRoles = assignableRoles,
            isSubmitting = state.isSubmittingAction,
            errorMessage = state.staffDialogError,
            onCreate = actions.onCreateStaff,
            onDismiss = actions.onDismissCreateStaff,
        )
    }

    state.editingStaffMember?.let { target ->
        EditStaffDialog(
            member = target,
            allowedRoles = assignableRoles,
            isSubmitting = state.isSubmittingAction,
            errorMessage = state.staffDialogError,
            onSave = { payload -> actions.onUpdateStaff(target.id, payload) },
            onDismiss = actions.onDismissEditStaff,
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete staff account?") },
            text = { Text("Remove staff account @${target.username} (${target.role.displayLabel})?") },
            confirmButton = {
                Button(
                    onClick = {
                        actions.onDeleteStaff(target.id)
                        deleteTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("Delete")
                }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Cancel") } },
        )
    }
}

@Composable
@Suppress("LongMethod")
private fun StaffMemberCard(
    member: CommentStaffMember,
    canEdit: Boolean,
    canDelete: Boolean,
    enabled: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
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
                        text = "${member.displayName} (@${member.username})",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val linkedLabel = when {
                        !member.linkedUserId.isNullOrBlank() && !member.linkedUsername.isNullOrBlank() ->
                            "AniList: @${member.linkedUsername} (#${member.linkedUserId})"
                        !member.linkedUserId.isNullOrBlank() ->
                            "AniList #${member.linkedUserId}"
                        else -> "No linked AniList account"
                    }
                    Text(
                        text = linkedLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.size(ITEM_GAP))
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(TINY_GAP / 2),
                ) {
                    ManagementStatusBadge(
                        text = member.role.displayLabel.uppercase(),
                        isPrimary = true,
                    )
                    if (!member.isActive) {
                        ManagementStatusBadge(text = "INACTIVE", isError = true)
                    }
                }
            }
            if (canEdit || canDelete) {
                Row(horizontalArrangement = Arrangement.spacedBy(ITEM_GAP)) {
                    if (canEdit) {
                        OutlinedButton(onClick = onEdit, enabled = enabled) { Text("Edit") }
                    }
                    if (canDelete) {
                        OutlinedButton(onClick = onDelete, enabled = enabled) {
                            Text("Delete", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@Suppress("LongMethod")
private fun CreateStaffDialog(
    allowedRoles: ImmutableList<CommentumRole>,
    isSubmitting: Boolean,
    errorMessage: String?,
    onCreate: (StaffCreatePayload) -> Unit,
    onDismiss: () -> Unit,
) {
    var username by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var role by remember { mutableStateOf(allowedRoles.firstOrNull() ?: CommentumRole.MODERATOR) }
    var linkedUserId by remember { mutableStateOf("") }
    var linkedUsername by remember { mutableStateOf("") }

    val canSubmit = !isSubmitting &&
        username.trim().isNotEmpty() &&
        password.length >= MIN_STAFF_PASSWORD_LENGTH

    Dialog(
        onDismissRequest = { if (!isSubmitting) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .managementDialogBounds()
                .heightIn(max = DIALOG_MAX_HEIGHT)
                .imePadding(),
            shape = RoundedCornerShape(DIALOG_CORNER),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = TINY_GAP,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(DIALOG_PAD),
                verticalArrangement = Arrangement.spacedBy(LIST_GAP),
            ) {
                Text(
                    text = "Create Staff Account",
                    style = MaterialTheme.typography.titleLarge,
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(ITEM_GAP),
                ) {
                    ManagementDialogErrorBanner(message = errorMessage)
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Dashboard username") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = displayName,
                        onValueChange = { displayName = it },
                        label = { Text("Display name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Password (min $MIN_STAFF_PASSWORD_LENGTH chars)") },
                        singleLine = true,
                        visualTransformation = if (showPassword) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { showPassword = !showPassword }) {
                                Icon(
                                    imageVector = if (showPassword) {
                                        Icons.Outlined.VisibilityOff
                                    } else {
                                        Icons.Outlined.Visibility
                                    },
                                    contentDescription = if (showPassword) "Hide password" else "Show password",
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "Staff role",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(TINY_GAP),
                        verticalArrangement = Arrangement.spacedBy(TINY_GAP / 2),
                    ) {
                        allowedRoles.forEach { r ->
                            FilterChip(
                                selected = role == r,
                                onClick = { role = r },
                                label = { Text(r.displayLabel) },
                            )
                        }
                    }
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Linked AniList Account (optional)",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        ManagementStatusBadge(text = "AniList", isPrimary = true)
                    }
                    OutlinedTextField(
                        value = linkedUserId,
                        onValueChange = { linkedUserId = it },
                        label = { Text("AniList User ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = linkedUsername,
                        onValueChange = { linkedUsername = it },
                        label = { Text("AniList username") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss, enabled = !isSubmitting) {
                        Text("Cancel")
                    }
                    Spacer(modifier = Modifier.size(ITEM_GAP))
                    Button(
                        enabled = canSubmit,
                        onClick = {
                            val cleanLinkedId = linkedUserId.trim().takeIf { it.isNotEmpty() }
                            val cleanLinkedUser = linkedUsername.trim().takeIf { it.isNotEmpty() }
                            onCreate(
                                StaffCreatePayload(
                                    username = username.trim(),
                                    displayName = displayName.trim().ifBlank { username.trim() },
                                    password = password,
                                    role = role,
                                    linkedClientType = if (cleanLinkedId != null) {
                                        CommentumProvider.ANILIST.apiValue
                                    } else {
                                        null
                                    },
                                    linkedUserId = cleanLinkedId,
                                    linkedUsername = cleanLinkedUser,
                                ),
                            )
                        },
                    ) {
                        if (isSubmitting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(BUTTON_PROGRESS_SIZE),
                                strokeWidth = BUTTON_PROGRESS_STROKE,
                            )
                        } else {
                            Text("Create")
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@Suppress("LongMethod")
private fun EditStaffDialog(
    member: CommentStaffMember,
    allowedRoles: ImmutableList<CommentumRole>,
    isSubmitting: Boolean,
    errorMessage: String?,
    onSave: (StaffUpdatePayload) -> Unit,
    onDismiss: () -> Unit,
) {
    var displayName by remember(member.id) { mutableStateOf(member.displayName) }
    var role by remember(member.id) { mutableStateOf(member.role) }
    var isActive by remember(member.id) { mutableStateOf(member.isActive) }
    var linkedUserId by remember(member.id) { mutableStateOf(member.linkedUserId.orEmpty()) }

    Dialog(
        onDismissRequest = { if (!isSubmitting) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .managementDialogBounds()
                .heightIn(max = DIALOG_MAX_HEIGHT)
                .imePadding(),
            shape = RoundedCornerShape(DIALOG_CORNER),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = TINY_GAP,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(DIALOG_PAD),
                verticalArrangement = Arrangement.spacedBy(LIST_GAP),
            ) {
                Text(
                    text = "Edit @${member.username}",
                    style = MaterialTheme.typography.titleLarge,
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(ITEM_GAP),
                ) {
                    ManagementDialogErrorBanner(message = errorMessage)
                    OutlinedTextField(
                        value = displayName,
                        onValueChange = { displayName = it },
                        label = { Text("Display name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "Staff role",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(TINY_GAP),
                        verticalArrangement = Arrangement.spacedBy(TINY_GAP / 2),
                    ) {
                        allowedRoles.forEach { r ->
                            FilterChip(
                                selected = role == r,
                                onClick = { role = r },
                                label = { Text(r.displayLabel) },
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { isActive = !isActive },
                    ) {
                        Checkbox(checked = isActive, onCheckedChange = { isActive = it })
                        Text("Account active", style = MaterialTheme.typography.bodyMedium)
                    }
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Linked AniList User ID",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        ManagementStatusBadge(text = "AniList", isPrimary = true)
                    }
                    OutlinedTextField(
                        value = linkedUserId,
                        onValueChange = { linkedUserId = it },
                        label = { Text("AniList User ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss, enabled = !isSubmitting) {
                        Text("Cancel")
                    }
                    Spacer(modifier = Modifier.size(ITEM_GAP))
                    Button(
                        enabled = !isSubmitting,
                        onClick = {
                            val cleanLinkedId = linkedUserId.trim().takeIf { it.isNotEmpty() }
                            onSave(
                                StaffUpdatePayload(
                                    displayName = displayName.trim().takeIf { it.isNotEmpty() },
                                    role = if (role != member.role) role else null,
                                    isActive = isActive,
                                    linkedClientType = if (cleanLinkedId != null) {
                                        CommentumProvider.ANILIST.apiValue
                                    } else {
                                        null
                                    },
                                    linkedUserId = cleanLinkedId,
                                ),
                            )
                        },
                    ) {
                        if (isSubmitting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(BUTTON_PROGRESS_SIZE),
                                strokeWidth = BUTTON_PROGRESS_STROKE,
                            )
                        } else {
                            Text("Save")
                        }
                    }
                }
            }
        }
    }
}
