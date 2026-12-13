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
import eu.kanade.tachiyomi.data.comments.AnnouncementDraftPayload
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncementAnalytics
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import kotlinx.collections.immutable.ImmutableList

private val ANNOUNCEMENT_STATUS_FILTERS = listOf("all", "published", "draft", "archived")
private val ANNOUNCEMENT_CATEGORIES = listOf("general", "update", "maintenance", "event", "community")

@Composable
@Suppress("LongMethod", "LongParameterList")
internal fun ManagementAnnouncementsTab(
    actorRole: CommentumRole,
    announcements: ImmutableList<CommentAnnouncement>,
    statusFilter: String,
    isLoading: Boolean,
    error: String?,
    analytics: CommentAnnouncementAnalytics?,
    editingDetail: CommentAnnouncement?,
    isSubmitting: Boolean,
    actions: CommunityManagementActions,
) {
    var showCreateDialog by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<CommentAnnouncement?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LazyRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(ANNOUNCEMENT_STATUS_FILTERS) { status ->
                    FilterChip(
                        selected = statusFilter == status,
                        onClick = { actions.onSelectAnnouncementStatus(status) },
                        label = { Text(status.replaceFirstChar(Char::uppercase)) },
                    )
                }
            }
            Button(
                onClick = { showCreateDialog = true },
                enabled = !isSubmitting,
                modifier = Modifier.padding(start = 8.dp),
            ) {
                Text("New")
            }
        }
        when {
            isLoading && announcements.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            error != null && announcements.isEmpty() -> {
                ManagementErrorState(message = error, onRetry = actions.onRefreshTab)
            }
            announcements.isEmpty() -> {
                ManagementEmptyState(
                    title = "No announcements",
                    subtitle = "Create an announcement for Hikaru users.",
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(announcements, key = { it.id }) { item ->
                        AnnouncementCard(
                            item = item,
                            canPublishOrDelete = actorRole.canPublishOrDeleteAnnouncements,
                            enabled = !isSubmitting,
                            onEdit = { actions.onLoadAnnouncementForEdit(item) },
                            onPublish = { actions.onPublishAnnouncement(item.id) },
                            onArchive = { actions.onArchiveAnnouncement(item.id) },
                            onAnalytics = { actions.onViewAnnouncementAnalytics(item.id) },
                            onDelete = { deleteTarget = item },
                        )
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        AnnouncementEditorDialog(
            existing = null,
            canPublish = actorRole.canPublishOrDeleteAnnouncements,
            onSave = { draft ->
                actions.onCreateAnnouncement(draft)
                showCreateDialog = false
            },
            onDismiss = { showCreateDialog = false },
        )
    }

    editingDetail?.let { detail ->
        AnnouncementEditorDialog(
            existing = detail,
            canPublish = false,
            onSave = { draft -> actions.onUpdateAnnouncement(detail.id, draft) },
            onDismiss = actions.onDismissAnnouncementEditor,
        )
    }

    analytics?.let { data ->
        AlertDialog(
            onDismissRequest = actions.onDismissAnalytics,
            title = { Text("Announcement Analytics") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(data.title, style = MaterialTheme.typography.titleSmall)
                    Text("Views: ${data.viewCount}", style = MaterialTheme.typography.bodyMedium)
                    Text("Marked Read: ${data.readCount}", style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {
                TextButton(onClick = actions.onDismissAnalytics) { Text("Close") }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete announcement?") },
            text = { Text("Permanently delete \"${target.title}\"? This cannot be undone.") },
            confirmButton = {
                Button(
                    onClick = {
                        actions.onDeleteAnnouncement(target.id)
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
@Suppress("LongParameterList")
private fun AnnouncementCard(
    item: CommentAnnouncement,
    canPublishOrDelete: Boolean,
    enabled: Boolean,
    onEdit: () -> Unit,
    onPublish: () -> Unit,
    onArchive: () -> Unit,
    onAnalytics: () -> Unit,
    onDelete: () -> Unit,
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
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = item.status.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            Text(
                text = item.shortDescription,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${item.category.uppercase()} · Priority ${item.priority} · ${item.viewCount} views",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(onClick = onEdit, enabled = enabled) { Text("Edit") }
                OutlinedButton(onClick = onAnalytics, enabled = enabled) { Text("Stats") }
                if (canPublishOrDelete) {
                    if (item.status != "published") {
                        Button(onClick = onPublish, enabled = enabled) { Text("Publish") }
                    } else {
                        OutlinedButton(onClick = onArchive, enabled = enabled) { Text("Archive") }
                    }
                    OutlinedButton(onClick = onDelete, enabled = enabled) {
                        Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@Suppress("LongMethod")
private fun AnnouncementEditorDialog(
    existing: CommentAnnouncement?,
    canPublish: Boolean,
    onSave: (AnnouncementDraftPayload) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember { mutableStateOf(existing?.title.orEmpty()) }
    var shortDesc by remember { mutableStateOf(existing?.shortDescription.orEmpty()) }
    var fullContent by remember { mutableStateOf(existing?.fullContent.orEmpty()) }
    var category by remember { mutableStateOf(existing?.category ?: "general") }
    var pinned by remember { mutableStateOf(existing?.pinned == true) }
    var featured by remember { mutableStateOf(existing?.featured == true) }
    var publishNow by remember { mutableStateOf(false) }

    val canSubmit = title.isNotBlank() && shortDesc.isNotBlank() && fullContent.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "New Announcement" else "Edit Announcement") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = shortDesc,
                    onValueChange = { shortDesc = it },
                    label = { Text("Short summary") },
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = fullContent,
                    onValueChange = { fullContent = it },
                    label = { Text("Full content (Markdown)") },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ANNOUNCEMENT_CATEGORIES.forEach { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { category = cat },
                            label = { Text(cat) },
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { pinned = !pinned },
                ) {
                    Checkbox(checked = pinned, onCheckedChange = { pinned = it })
                    Text("Pin announcement")
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { featured = !featured },
                ) {
                    Checkbox(checked = featured, onCheckedChange = { featured = it })
                    Text("Featured")
                }
                if (existing == null && canPublish) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { publishNow = !publishNow },
                    ) {
                        Checkbox(checked = publishNow, onCheckedChange = { publishNow = it })
                        Text("Publish immediately")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = canSubmit,
                onClick = {
                    onSave(
                        AnnouncementDraftPayload(
                            title = title,
                            shortDescription = shortDesc,
                            fullContent = fullContent,
                            category = category,
                            pinned = pinned,
                            featured = featured,
                            publishImmediately = publishNow,
                        ),
                    )
                },
            ) {
                Text(if (existing == null) "Save" else "Update")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
