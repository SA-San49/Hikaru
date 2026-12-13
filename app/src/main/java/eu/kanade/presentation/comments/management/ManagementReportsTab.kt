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
import eu.kanade.tachiyomi.data.comments.model.CommentReportQueueItem
import kotlinx.collections.immutable.ImmutableList

private const val MAX_PREVIEW_LINES = 5

@Composable
internal fun ManagementReportsTab(
    reports: ImmutableList<CommentReportQueueItem>,
    isLoading: Boolean,
    error: String?,
    isSubmitting: Boolean,
    onRefresh: () -> Unit,
    onResolveReport: (commentId: Long, resolution: String, deleteComment: Boolean, reviewNotes: String?) -> Unit,
) {
    var pendingAction by remember { mutableStateOf<PendingReportResolution?>(null) }

    when {
        isLoading && reports.isEmpty() -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
        error != null && reports.isEmpty() -> {
            ManagementErrorState(message = error, onRetry = onRefresh)
        }
        reports.isEmpty() -> {
            ManagementEmptyState(
                title = "No pending reports",
                subtitle = "All reported comments have been reviewed.",
            )
        }
        else -> {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(reports, key = { it.commentId }) { item ->
                    ReportQueueCard(
                        item = item,
                        enabled = !isSubmitting,
                        onDismissReport = {
                            pendingAction = PendingReportResolution(item, "dismissed", deleteComment = false)
                        },
                        onResolveKeep = {
                            pendingAction = PendingReportResolution(item, "resolved", deleteComment = false)
                        },
                        onResolveDelete = {
                            pendingAction = PendingReportResolution(item, "resolved", deleteComment = true)
                        },
                    )
                }
            }
        }
    }

    pendingAction?.let { action ->
        ResolveReportConfirmDialog(
            action = action,
            onConfirm = { notes ->
                onResolveReport(action.item.commentId, action.resolution, action.deleteComment, notes)
                pendingAction = null
            },
            onDismiss = { pendingAction = null },
        )
    }
}

private data class PendingReportResolution(
    val item: CommentReportQueueItem,
    val resolution: String,
    val deleteComment: Boolean,
)

@Composable
private fun ReportQueueCard(
    item: CommentReportQueueItem,
    enabled: Boolean,
    onDismissReport: () -> Unit,
    onResolveKeep: () -> Unit,
    onResolveDelete: () -> Unit,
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
                    text = "@${item.authorUsername} · ${item.authorClientType.uppercase()}",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Text(
                        text = "${item.totalReports} report(s)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }
            if (item.mediaTitle.isNotBlank()) {
                Text(
                    text = "Media: ${item.mediaTitle}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = item.content.ifBlank { "[empty]" },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = MAX_PREVIEW_LINES,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(10.dp),
                )
            }
            item.reports.take(3).forEach { rep ->
                val notePart = rep.notes?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
                Text(
                    text = "• ${rep.reason.uppercase()} by @${rep.reporterUsername}$notePart",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Comment #${action.item.commentId} by @${action.item.authorUsername}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("Moderator review notes (optional)") },
                    maxLines = 3,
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

@Composable
internal fun ManagementErrorState(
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
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Button(onClick = onRetry) {
                Text("Retry")
            }
        }
    }
}

@Composable
internal fun ManagementEmptyState(
    title: String,
    subtitle: String,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
