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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.comments.StaffCreatePayload
import eu.kanade.tachiyomi.data.comments.StaffUpdatePayload
import eu.kanade.tachiyomi.data.comments.model.CommentStaffMember
import eu.kanade.tachiyomi.data.comments.model.CommentumProvider
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

private const val MIN_STAFF_PASSWORD_LENGTH = 8

@Composable
@Suppress("LongMethod", "LongParameterList")
internal fun ManagementStaffTab(
    actorRole: CommentumRole,
    staff: ImmutableList<CommentStaffMember>,
    isLoading: Boolean,
    error: String?,
    isSubmitting: Boolean,
    onRefresh: () -> Unit,
    onCreateStaff: (StaffCreatePayload) -> Unit,
    onUpdateStaff: (Long, StaffUpdatePayload) -> Unit,
    onDeleteStaff: (Long) -> Unit,
) {
    var showCreateDialog by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<CommentStaffMember?>(null) }
    var deleteTarget by remember { mutableStateOf<CommentStaffMember?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Dashboard Staff (${staff.size})",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            )
            Button(
                onClick = { showCreateDialog = true },
                enabled = !isSubmitting && actorRole.assignableDashboardStaffRoles().isNotEmpty(),
            ) {
                Text("Add Staff")
            }
        }
        when {
            isLoading && staff.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            error != null && staff.isEmpty() -> {
                ManagementErrorState(message = error, onRetry = onRefresh)
            }
            staff.isEmpty() -> {
                ManagementEmptyState(
                    title = "No staff accounts",
                    subtitle = "Create a dashboard staff account to link moderators or admins.",
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(staff, key = { it.id }) { member ->
                        val isHighRank = member.role.rank >= CommentumRole.SUPER_ADMIN.rank
                        val canEditMember = actorRole == CommentumRole.OWNER || !isHighRank
                        val canDeleteMember = actorRole.canDeleteStaff && member.role != CommentumRole.OWNER
                        StaffMemberCard(
                            member = member,
                            canEdit = canEditMember,
                            canDelete = canDeleteMember,
                            enabled = !isSubmitting,
                            onEdit = { editTarget = member },
                            onDelete = { deleteTarget = member },
                        )
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateStaffDialog(
            allowedRoles = actorRole.assignableDashboardStaffRoles().toImmutableList(),
            onCreate = { payload ->
                onCreateStaff(payload)
                showCreateDialog = false
            },
            onDismiss = { showCreateDialog = false },
        )
    }

    editTarget?.let { target ->
        EditStaffDialog(
            member = target,
            allowedRoles = actorRole.assignableDashboardStaffRoles().toImmutableList(),
            onSave = { payload ->
                onUpdateStaff(target.id, payload)
                editTarget = null
            },
            onDismiss = { editTarget = null },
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
                        onDeleteStaff(target.id)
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
private fun StaffMemberCard(
    member: CommentStaffMember,
    canEdit: Boolean,
    canDelete: Boolean,
    enabled: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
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
                    val linked = if (!member.linkedUserId.isNullOrBlank()) {
                        "Linked: ${member.linkedClientType.orEmpty().uppercase()} #${member.linkedUserId}"
                    } else {
                        "Not linked to tracker account"
                    }
                    Text(
                        text = "${member.role.displayLabel} · $linked",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!member.isActive) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(6.dp),
                    ) {
                        Text(
                            text = "INACTIVE",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            if (canEdit || canDelete) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
    onCreate: (StaffCreatePayload) -> Unit,
    onDismiss: () -> Unit,
) {
    var username by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var role by remember { mutableStateOf(allowedRoles.firstOrNull() ?: CommentumRole.MODERATOR) }
    var linkedProvider by remember { mutableStateOf<CommentumProvider?>(CommentumProvider.ANILIST) }
    var linkedUserId by remember { mutableStateOf("") }
    var linkedUsername by remember { mutableStateOf("") }

    val canSubmit = username.trim().isNotEmpty() && password.length >= MIN_STAFF_PASSWORD_LENGTH

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Create Staff Account") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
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
                    label = { Text("Password (min 8 chars)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    allowedRoles.forEach { candidate ->
                        FilterChip(
                            selected = role == candidate,
                            onClick = { role = candidate },
                            label = { Text(candidate.displayLabel) },
                        )
                    }
                }
                OutlinedTextField(
                    value = linkedUserId,
                    onValueChange = { linkedUserId = it },
                    label = { Text("Linked tracker User ID (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (linkedUserId.isNotBlank()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CommentumProvider.entries.forEach { p ->
                            FilterChip(
                                selected = linkedProvider == p,
                                onClick = { linkedProvider = p },
                                label = { Text(p.displayName) },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = linkedUsername,
                        onValueChange = { linkedUsername = it },
                        label = { Text("Linked tracker username (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = canSubmit,
                onClick = {
                    onCreate(
                        StaffCreatePayload(
                            username = username,
                            password = password,
                            role = role,
                            displayName = displayName.ifBlank { username },
                            linkedClientType = if (linkedUserId.isNotBlank()) linkedProvider?.apiValue else null,
                            linkedUserId = linkedUserId.trim().takeIf { it.isNotEmpty() },
                            linkedUsername = linkedUsername.trim().takeIf { it.isNotEmpty() },
                        ),
                    )
                },
            ) {
                Text("Create")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@Suppress("LongMethod")
private fun EditStaffDialog(
    member: CommentStaffMember,
    allowedRoles: ImmutableList<CommentumRole>,
    onSave: (StaffUpdatePayload) -> Unit,
    onDismiss: () -> Unit,
) {
    var displayName by remember { mutableStateOf(member.displayName) }
    var role by remember { mutableStateOf(member.role) }
    var isActive by remember { mutableStateOf(member.isActive) }
    var linkedUserId by remember { mutableStateOf(member.linkedUserId.orEmpty()) }
    var linkedProvider by remember {
        mutableStateOf(CommentumProvider.fromApi(member.linkedClientType) ?: CommentumProvider.ANILIST)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit @${member.username}") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("Display name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (member.role != CommentumRole.OWNER && allowedRoles.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        allowedRoles.forEach { candidate ->
                            FilterChip(
                                selected = role == candidate,
                                onClick = { role = candidate },
                                label = { Text(candidate.displayLabel) },
                            )
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { isActive = !isActive },
                ) {
                    Checkbox(checked = isActive, onCheckedChange = { isActive = it })
                    Text("Account active")
                }
                OutlinedTextField(
                    value = linkedUserId,
                    onValueChange = { linkedUserId = it },
                    label = { Text("Linked tracker User ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (linkedUserId.isNotBlank()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CommentumProvider.entries.forEach { p ->
                            FilterChip(
                                selected = linkedProvider == p,
                                onClick = { linkedProvider = p },
                                label = { Text(p.displayName) },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        StaffUpdatePayload(
                            displayName = displayName.trim().takeIf { it.isNotEmpty() },
                            role = if (role != member.role) role else null,
                            isActive = isActive,
                            linkedClientType = if (linkedUserId.isNotBlank()) linkedProvider.apiValue else null,
                            linkedUserId = linkedUserId.trim().takeIf { it.isNotEmpty() },
                        ),
                    )
                },
            ) {
                Text("Save")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
