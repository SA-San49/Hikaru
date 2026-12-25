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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import eu.kanade.tachiyomi.data.comments.AnnouncementDraftPayload
import eu.kanade.tachiyomi.data.comments.CommentTimestampFormatter
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
import eu.kanade.tachiyomi.ui.comments.CommunityManagementState

private const val MAX_DESC_LINES = 3
private const val CONTENT_MIN_LINES = 3
private const val CONTENT_MAX_LINES = 6
private const val PRIORITY_NORMAL = 0
private const val PRIORITY_HIGH = 5
private const val PRIORITY_URGENT = 10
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

private val ANNOUNCEMENT_STATUS_FILTERS = listOf("all", "published", "draft", "archived")
private val ANNOUNCEMENT_CATEGORIES = listOf("general", "update", "maintenance", "event", "community")
private val PRIORITY_OPTIONS = listOf(
    PRIORITY_NORMAL to "Normal",
    PRIORITY_HIGH to "High",
    PRIORITY_URGENT to "Urgent",
)

@Composable
@Suppress("LongMethod")
internal fun ManagementAnnouncementsTab(
    state: CommunityManagementState,
    actions: CommunityManagementActions,
    modifier: Modifier = Modifier,
) {
    var deleteTarget by remember { mutableStateOf<CommentAnnouncement?>(null) }
    val filteredAnnouncements = remember(state.announcements, state.announcementSearchQuery) {
        val q = state.announcementSearchQuery.trim()
        if (q.isEmpty()) {
            state.announcements
        } else {
            state.announcements.filter { item ->
                item.title.contains(q, ignoreCase = true) ||
                    item.shortDescription.contains(q, ignoreCase = true) ||
                    item.category.contains(q, ignoreCase = true) ||
                    item.status.contains(q, ignoreCase = true) ||
                    item.authorName.contains(q, ignoreCase = true)
            }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = OUTER_PAD_H, vertical = OUTER_PAD_V),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ITEM_GAP),
        ) {
            ManagementSearchBar(
                query = state.announcementSearchQuery,
                onQueryChange = actions.onAnnouncementSearchChange,
                placeholder = "Search announcements…",
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = actions.onOpenCreateAnnouncement,
                enabled = !state.isSubmittingAction,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Add,
                    contentDescription = null,
                    modifier = Modifier.size(BUTTON_PROGRESS_SIZE),
                )
                Spacer(modifier = Modifier.size(TINY_GAP))
                Text("New", maxLines = 1)
            }
        }

        LazyRow(
            contentPadding = PaddingValues(horizontal = OUTER_PAD_H, vertical = TINY_GAP / 2),
            horizontalArrangement = Arrangement.spacedBy(TINY_GAP),
        ) {
            items(ANNOUNCEMENT_STATUS_FILTERS) { status ->
                FilterChip(
                    selected = state.announcementStatusFilter == status,
                    onClick = { actions.onSelectAnnouncementStatus(status) },
                    label = { Text(status.replaceFirstChar(Char::uppercase)) },
                )
            }
        }

        when {
            state.isLoadingAnnouncements && state.announcements.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.announcementsError != null && state.announcements.isEmpty() -> {
                ManagementErrorState(message = state.announcementsError, onRetry = actions.onRefreshTab)
            }
            state.announcements.isEmpty() -> {
                ManagementEmptyState(
                    title = "No announcements",
                    subtitle = "Tap + New to publish an announcement across every anime.",
                )
            }
            filteredAnnouncements.isEmpty() -> {
                ManagementEmptyState(
                    title = "No matching announcements",
                    subtitle = "Try another keyword or status filter.",
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = OUTER_PAD_H, vertical = OUTER_PAD_V),
                    verticalArrangement = Arrangement.spacedBy(LIST_GAP),
                ) {
                    items(filteredAnnouncements, key = { it.id }) { item ->
                        AnnouncementCard(
                            item = item,
                            canPublishOrDelete = state.role.canPublishOrDeleteAnnouncements,
                            enabled = !state.isSubmittingAction,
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

    if (state.showCreateAnnouncementDialog) {
        AnnouncementEditorDialog(
            existing = null,
            canPublish = state.role.canPublishOrDeleteAnnouncements,
            isSubmitting = state.isSubmittingAction,
            errorMessage = state.announcementDialogError,
            onSave = actions.onCreateAnnouncement,
            onDismiss = actions.onDismissCreateAnnouncement,
        )
    }

    state.editingAnnouncementDetail?.let { detail ->
        AnnouncementEditorDialog(
            existing = detail,
            canPublish = false,
            isSubmitting = state.isSubmittingAction,
            errorMessage = state.announcementDialogError,
            onSave = { draft -> actions.onUpdateAnnouncement(detail.id, draft) },
            onDismiss = actions.onDismissAnnouncementEditor,
        )
    }

    state.selectedAnalytics?.let { data ->
        AlertDialog(
            onDismissRequest = actions.onDismissAnalytics,
            title = { Text("Announcement Analytics") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(TINY_GAP)) {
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
@Suppress("LongParameterList", "LongMethod")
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
    val publishedLabel = CommentTimestampFormatter.formatCommentTimestamp(item.publishedAt)
    val isPublished = item.status.equals("published", ignoreCase = true)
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
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.size(ITEM_GAP))
                ManagementStatusBadge(
                    text = item.status.uppercase(),
                    isPrimary = isPublished,
                )
            }
            if (item.shortDescription.isNotBlank()) {
                Text(
                    text = item.shortDescription,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = MAX_DESC_LINES,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(TINY_GAP),
                verticalArrangement = Arrangement.spacedBy(TINY_GAP),
            ) {
                ManagementStatusBadge(text = item.category.uppercase())
                if (item.appOnly) ManagementStatusBadge(text = "APP ONLY", isPrimary = true)
                if (item.pinned) ManagementStatusBadge(text = "PINNED", isPrimary = true)
                if (item.featured) ManagementStatusBadge(text = "FEATURED", isPrimary = true)
            }
            val metaParts = buildList {
                if (item.priority > 0) add("Priority ${item.priority}")
                add("${item.viewCount} views")
                if (publishedLabel.isNotBlank()) add(publishedLabel)
            }
            Text(
                text = metaParts.joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(TINY_GAP),
                verticalArrangement = Arrangement.spacedBy(TINY_GAP),
            ) {
                OutlinedButton(onClick = onEdit, enabled = enabled) { Text("Edit") }
                OutlinedButton(onClick = onAnalytics, enabled = enabled) { Text("Stats") }
                if (canPublishOrDelete) {
                    if (!isPublished) {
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
    isSubmitting: Boolean,
    errorMessage: String?,
    onSave: (AnnouncementDraftPayload) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember(existing?.id) { mutableStateOf(existing?.title.orEmpty()) }
    var shortDesc by remember(existing?.id) { mutableStateOf(existing?.shortDescription.orEmpty()) }
    var fullContent by remember(existing?.id) { mutableStateOf(existing?.fullContent.orEmpty()) }
    var category by remember(existing?.id) { mutableStateOf(existing?.category ?: "general") }
    var priority by remember(existing?.id) { mutableIntStateOf(existing?.priority ?: PRIORITY_NORMAL) }
    var pinned by remember(existing?.id) { mutableStateOf(existing?.pinned == true) }
    var featured by remember(existing?.id) { mutableStateOf(existing?.featured == true) }
    var appOnly by remember(existing?.id) { mutableStateOf(existing?.appOnly ?: true) }
    var publishNow by remember(existing?.id, canPublish) { mutableStateOf(existing == null && canPublish) }

    val hasRequiredFields = title.isNotBlank() && shortDesc.isNotBlank() && fullContent.isNotBlank()
    val canSubmit = !isSubmitting && hasRequiredFields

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
                    text = if (existing == null) "New Announcement" else "Edit Announcement",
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
                        minLines = CONTENT_MIN_LINES,
                        maxLines = CONTENT_MAX_LINES,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "Category",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(TINY_GAP),
                        verticalArrangement = Arrangement.spacedBy(TINY_GAP / 2),
                    ) {
                        ANNOUNCEMENT_CATEGORIES.forEach { cat ->
                            FilterChip(
                                selected = category == cat,
                                onClick = { category = cat },
                                label = { Text(cat.replaceFirstChar(Char::uppercase)) },
                            )
                        }
                    }
                    Text(
                        text = "Priority",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(TINY_GAP),
                        verticalArrangement = Arrangement.spacedBy(TINY_GAP / 2),
                    ) {
                        PRIORITY_OPTIONS.forEach { (value, label) ->
                            FilterChip(
                                selected = priority == value,
                                onClick = { priority = value },
                                label = { Text(label) },
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { pinned = !pinned },
                    ) {
                        Checkbox(checked = pinned, onCheckedChange = { pinned = it })
                        Text("Pin announcement", style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { featured = !featured },
                    ) {
                        Checkbox(checked = featured, onCheckedChange = { featured = it })
                        Text("Featured", style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { appOnly = !appOnly }
                            .padding(horizontal = TINY_GAP / 2),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "App Announcements only",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            )
                            Text(
                                text = if (appOnly) {
                                    "Only shown in Browse → Announcements → App (hidden from comments)"
                                } else {
                                    "Shown in both App Announcements and all anime comments"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = appOnly, onCheckedChange = { appOnly = it })
                    }
                    if (existing == null && canPublish) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { publishNow = !publishNow }
                                .padding(horizontal = TINY_GAP / 2),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Publish immediately",
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                )
                                Text(
                                    text = if (appOnly) {
                                        "Publishes to App Announcements right away"
                                    } else {
                                        "Shows across App Announcements and all anime comments right away"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(checked = publishNow, onCheckedChange = { publishNow = it })
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onDismiss,
                        enabled = !isSubmitting,
                    ) {
                        Text("Cancel")
                    }
                    Spacer(modifier = Modifier.size(ITEM_GAP))
                    Button(
                        enabled = canSubmit,
                        onClick = {
                            onSave(
                                AnnouncementDraftPayload(
                                    title = title,
                                    shortDescription = shortDesc,
                                    fullContent = fullContent,
                                    category = category,
                                    priority = priority,
                                    pinned = pinned,
                                    featured = featured,
                                    appOnly = appOnly,
                                    publishImmediately = publishNow,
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
                            Text(if (existing == null) "Save" else "Update")
                        }
                    }
                }
            }
        }
    }
}
