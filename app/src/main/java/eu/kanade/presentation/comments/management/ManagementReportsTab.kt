package eu.kanade.presentation.comments.management

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import eu.kanade.tachiyomi.data.comments.model.CommentReportQueueItem
import eu.kanade.tachiyomi.ui.comments.CommunityManagementState

private const val MAX_PREVIEW_LINES = 4
private const val MAX_REPORTER_ITEMS = 3
private const val NOTES_MAX_LINES = 3
private val CARD_CORNER = 14.dp
private val CONTENT_BOX_CORNER = 10.dp
private val OUTER_PAD_H = 16.dp
private val OUTER_PAD_V = 8.dp
private val LIST_SPACING = 10.dp
private val CARD_PAD = 14.dp
private val ITEM_GAP = 8.dp
private val SMALL_GAP = 4.dp

private data class PendingReportResolution(
    val item: CommentReportQueueItem,
    val resolution: String,
    val deleteComment: Boolean,
)

@Composable
@Suppress("LongMethod")
internal fun ManagementReportsTab(
    state: CommunityManagementState,
    actions: CommunityManagementActions,
    modifier: Modifier = Modifier,
) {
    var pendingResolution by remember { mutableStateOf<PendingReportResolution?>(null) }
    val filteredReports = remember(state.reports, state.reportSearchQuery) {
        val q = state.reportSearchQuery.trim()
        if (q.isEmpty()) {
            state.reports
        } else {
            state.reports.filter { item -> matchesReportQuery(item, q) }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        ManagementSearchBar(
            query = state.reportSearchQuery,
            onQueryChange = actions.onReportSearchChange,
            placeholder = "Search reported user, comment, media, or reason…",
            modifier = Modifier.padding(horizontal = OUTER_PAD_H, vertical = OUTER_PAD_V),
        )

        when {
            state.isLoadingReports && state.reports.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.reportsError != null && state.reports.isEmpty() -> {
                ManagementErrorState(
                    message = state.reportsError,
                    onRetry = actions.onRefreshTab,
                )
            }
            state.reports.isEmpty() -> {
                ManagementEmptyState(
                    title = "No pending reports",
                    subtitle = "All reported comments have been reviewed.",
                )
            }
            filteredReports.isEmpty() -> {
                ManagementEmptyState(
                    title = "No matching reports",
                    subtitle = "Try a different username, media title, or reason.",
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = OUTER_PAD_H, vertical = OUTER_PAD_V),
                    verticalArrangement = Arrangement.spacedBy(LIST_SPACING),
                ) {
                    items(filteredReports, key = { it.commentId }) { item ->
                        ReportQueueCard(
                            item = item,
                            enabled = !state.isSubmittingAction,
                            onDismissReport = {
                                pendingResolution = PendingReportResolution(item, "dismissed", false)
                            },
                            onResolveKeep = {
                                pendingResolution = PendingReportResolution(item, "resolved", false)
                            },
                            onResolveDelete = {
                                pendingResolution = PendingReportResolution(item, "resolved", true)
                            },
                        )
                    }
                }
            }
        }
    }

    pendingResolution?.let { action ->
        ResolveReportConfirmDialog(
            action = action,
            onConfirm = { notes ->
                actions.onResolveReport(
                    action.item.commentId,
                    action.resolution,
                    action.deleteComment,
                    notes,
                )
                pendingResolution = null
            },
            onDismiss = { pendingResolution = null },
        )
    }
}

private fun matchesReportQuery(item: CommentReportQueueItem, query: String): Boolean {
    if (item.authorUsername.contains(query, ignoreCase = true)) return true
    if (item.content.contains(query, ignoreCase = true)) return true
    if (item.mediaTitle.contains(query, ignoreCase = true)) return true
    return item.reports.any { rep ->
        rep.reason.contains(query, ignoreCase = true) ||
            rep.reporterUsername.contains(query, ignoreCase = true) ||
            rep.notes.orEmpty().contains(query, ignoreCase = true)
    }
}

@Composable
@Suppress("LongMethod")
private fun ReportQueueCard(
    item: CommentReportQueueItem,
    enabled: Boolean,
    onDismissReport: () -> Unit,
    onResolveKeep: () -> Unit,
    onResolveDelete: () -> Unit,
) {
    val timeLabel = CommentTimestampFormatter.formatCommentTimestamp(item.createdAt)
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
                        text = "@${item.authorUsername}",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (timeLabel.isNotBlank()) {
                        Text(
                            text = timeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                ManagementStatusBadge(
                    text = "${item.totalReports} report(s)",
                    isError = true,
                )
            }

            if (item.mediaTitle.isNotBlank()) {
                Text(
                    text = "Media: ${item.mediaTitle}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Surface(
                shape = RoundedCornerShape(CONTENT_BOX_CORNER),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = item.content.ifBlank { "[empty]" },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = MAX_PREVIEW_LINES,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(LIST_SPACING),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(SMALL_GAP)) {
                item.reports.take(MAX_REPORTER_ITEMS).forEach { rep ->
                    val notePart = rep.notes?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
                    Text(
                        text = "• ${rep.reason.uppercase()} by @${rep.reporterUsername}$notePart",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ITEM_GAP),
            ) {
                OutlinedButton(
                    onClick = onDismissReport,
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Dismiss", maxLines = 1)
                }
                OutlinedButton(
                    onClick = onResolveKeep,
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Resolve", maxLines = 1)
                }
                Button(
                    onClick = onResolveDelete,
                    enabled = enabled,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Delete", maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun ResolveReportConfirmDialog(
    action: PendingReportResolution,
    onConfirm: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var notes by remember { mutableStateOf("") }
    val title = when {
        action.deleteComment -> "Resolve & Delete Comment?"
        action.resolution == "dismissed" -> "Dismiss Report?"
        else -> "Resolve Report?"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(ITEM_GAP)) {
                Text(
                    text = "Comment #${action.item.commentId} by @${action.item.authorUsername}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("Moderator review notes (optional)") },
                    maxLines = NOTES_MAX_LINES,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(notes.trim().takeIf { it.isNotEmpty() }) },
                colors = if (action.deleteComment) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    )
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) {
                Text(if (action.deleteComment) "Delete Comment" else "Confirm")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
