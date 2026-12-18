package mihon.feature.announcements

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.anime.components.MarkdownRender
import eu.kanade.tachiyomi.data.comments.CommentTimestampFormatter
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import tachiyomi.presentation.core.components.material.PullRefresh
import tachiyomi.presentation.core.util.plus

private val AppCardShape = RoundedCornerShape(20.dp)
private val BadgeShape = RoundedCornerShape(8.dp)
private val PinnedTintAlpha = 0.22f
private val BorderStrokeAlpha = 0.25f
private val DividerAlpha = 0.28f
private val PriorityHighThreshold = 5
private val PriorityUrgentThreshold = 10
private val DotSize = 8.dp
private val IconSize = 18.dp
private val SmallIconSize = 16.dp
private val StateIconBoxSize = 68.dp
private val StateIconInnerSize = 34.dp
private val UrgentColor = Color(0xFFE53935)
private val HighColor = Color(0xFFF57C00)
private val OwnerRoleColor = Color(0xFFFFB300)
private val AppOwnerRoleColor = Color(0xFFEC407A)
private val SuperAdminRoleColor = Color(0xFFAB47BC)
private val AdminRoleColor = Color(0xFF42A5F5)
private val ModeratorRoleColor = Color(0xFF26A69A)
private val StaffFallbackColor = Color(0xFF7E8CA4)
private const val ROLE_BADGE_ALPHA = 0.16f

@Composable
internal fun AppAnnouncementsSection(
    contentPadding: PaddingValues,
    state: AnnouncementsScreenModel.AppAnnouncementsState,
    onRefresh: () -> Unit,
    onToggleAnnouncement: (CommentAnnouncement) -> Unit,
    onMarkAllRead: () -> Unit,
    modifier: Modifier = Modifier,
) {
    PullRefresh(
        refreshing = state.isRefreshing,
        enabled = true,
        onRefresh = onRefresh,
        indicatorPadding = contentPadding,
        modifier = modifier,
    ) {
        when {
            state.isLoading && state.items.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(contentPadding),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
            state.error != null && state.items.isEmpty() -> {
                AppErrorState(
                    contentPadding = contentPadding,
                    message = state.error,
                    onRetry = onRefresh,
                )
            }
            state.items.isEmpty() -> {
                AppEmptyState(
                    contentPadding = contentPadding,
                    onRefresh = onRefresh,
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = contentPadding + PaddingValues(bottom = 20.dp),
                ) {
                    item(key = "app_header") {
                        AppSectionSummary(
                            totalCount = state.items.size,
                            unreadCount = state.unreadCount,
                            onMarkAllRead = onMarkAllRead,
                        )
                    }
                    items(
                        items = state.items,
                        key = { it.id },
                        contentType = { "app_announcement" },
                    ) { item ->
                        val isUnread = !item.isRead && item.id.toString() !in state.readIds
                        AppAnnouncementCard(
                            announcement = item,
                            isUnread = isUnread,
                            isExpanded = state.expandedId == item.id,
                            isLoadingDetail = state.loadingDetailId == item.id,
                            onClick = { onToggleAnnouncement(item) },
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppSectionSummary(
    totalCount: Int,
    unreadCount: Int,
    onMarkAllRead: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "App announcements",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
            )
            val subtitle = buildString {
                append(if (totalCount == 1) "1 announcement" else "$totalCount announcements")
                if (unreadCount > 0) append(" · $unreadCount unread")
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        if (unreadCount > 0) {
            TextButton(onClick = onMarkAllRead) {
                Icon(
                    imageVector = Icons.Outlined.DoneAll,
                    contentDescription = null,
                    modifier = Modifier.size(SmallIconSize),
                )
                Spacer(modifier = Modifier.size(6.dp))
                Text("Mark all read")
            }
        }
    }
}

@Composable
private fun AppAnnouncementCard(
    announcement: CommentAnnouncement,
    isUnread: Boolean,
    isExpanded: Boolean,
    isLoadingDetail: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val isHighlighted = announcement.pinned || announcement.featured
    val container = if (isHighlighted) {
        colors.secondaryContainer.copy(alpha = PinnedTintAlpha)
    } else {
        colors.surfaceContainerLow
    }
    val borderColor = when {
        isUnread -> colors.primary.copy(alpha = 0.45f)
        isHighlighted -> colors.secondary.copy(alpha = 0.35f)
        else -> colors.outlineVariant.copy(alpha = BorderStrokeAlpha)
    }
    val publishedLabel = CommentTimestampFormatter.formatCommentTimestamp(announcement.publishedAt)

    Surface(
        onClick = onClick,
        shape = AppCardShape,
        color = container,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Campaign,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(IconSize),
                )
                Surface(
                    shape = BadgeShape,
                    color = colors.primaryContainer,
                ) {
                    Text(
                        text = announcement.category.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onPrimaryContainer,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                if (announcement.priority >= PriorityUrgentThreshold) {
                    PriorityChip(label = "URGENT", color = UrgentColor)
                } else if (announcement.priority >= PriorityHighThreshold) {
                    PriorityChip(label = "HIGH", color = HighColor)
                }
                if (announcement.pinned) {
                    Icon(
                        imageVector = Icons.Outlined.PushPin,
                        contentDescription = "Pinned",
                        tint = colors.primary,
                        modifier = Modifier.size(SmallIconSize),
                    )
                }
                if (announcement.featured) {
                    Surface(
                        shape = BadgeShape,
                        color = colors.tertiaryContainer,
                    ) {
                        Text(
                            text = "FEATURED",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onTertiaryContainer,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                if (isUnread) {
                    Box(
                        modifier = Modifier
                            .size(DotSize)
                            .clip(CircleShape)
                            .background(colors.error),
                    )
                }
                Icon(
                    imageVector = if (isExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (isExpanded) "Collapse" else "Expand",
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(IconSize),
                )
            }

            Text(
                text = announcement.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = colors.onSurface,
                maxLines = if (isExpanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                StaffRoleBadge(role = announcement.authorRole)
                val metaLine = buildString {
                    if (announcement.authorName.isNotBlank()) {
                        append(announcement.authorName)
                    }
                    if (publishedLabel.isNotBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append(publishedLabel)
                    }
                }
                if (metaLine.isNotEmpty()) {
                    Text(
                        text = metaLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }

            if (announcement.shortDescription.isNotBlank() && (!isExpanded || announcement.fullContent.isBlank())) {
                Text(
                    text = announcement.shortDescription,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = if (isExpanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (isExpanded) {
                HorizontalDivider(
                    color = colors.outlineVariant.copy(alpha = DividerAlpha),
                    modifier = Modifier.padding(vertical = 4.dp),
                )
                if (isLoadingDetail && announcement.fullContent.isBlank()) {
                    Row(
                        modifier = Modifier.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = "Loading details…",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                } else {
                    val bodyText = announcement.fullContent.ifBlank { announcement.shortDescription }
                    if (bodyText.isNotBlank()) {
                        MarkdownRender(
                            content = bodyText,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PriorityChip(label: String, color: Color) {
    Surface(
        shape = BadgeShape,
        color = color.copy(alpha = 0.16f),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = color,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun AppEmptyState(
    contentPadding: PaddingValues,
    onRefresh: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(StateIconBoxSize)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.Campaign,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(StateIconInnerSize),
            )
        }
        Text(
            text = "No app announcements yet",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 16.dp),
        )
        Text(
            text = "Release notes, updates, and team notices will show up here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 6.dp),
        )
        FilledTonalButton(
            onClick = onRefresh,
            modifier = Modifier.padding(top = 20.dp),
        ) {
            Text("Refresh")
        }
    }
}

@Composable
private fun AppErrorState(
    contentPadding: PaddingValues,
    message: String,
    onRetry: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(StateIconBoxSize)
                .background(MaterialTheme.colorScheme.errorContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(StateIconInnerSize),
            )
        }
        Text(
            text = "Couldn't load app announcements",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 16.dp),
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 6.dp),
        )
        FilledTonalButton(
            onClick = onRetry,
            modifier = Modifier.padding(top = 20.dp),
        ) {
            Text("Retry")
        }
    }
}

internal fun staffRoleBadgeLabel(role: CommentumRole?): String = when (role) {
    CommentumRole.OWNER -> "OWNER"
    CommentumRole.APP_OWNER -> "APP OWNER"
    CommentumRole.SUPER_ADMIN -> "SUPER ADMIN"
    CommentumRole.ADMIN -> "ADMIN"
    CommentumRole.MODERATOR -> "MODERATOR"
    CommentumRole.USER, null -> "STAFF"
}

private fun staffRoleBadgeColor(role: CommentumRole?): Color = when (role) {
    CommentumRole.OWNER -> OwnerRoleColor
    CommentumRole.APP_OWNER -> AppOwnerRoleColor
    CommentumRole.SUPER_ADMIN -> SuperAdminRoleColor
    CommentumRole.ADMIN -> AdminRoleColor
    CommentumRole.MODERATOR -> ModeratorRoleColor
    CommentumRole.USER, null -> StaffFallbackColor
}

@Composable
private fun StaffRoleBadge(
    role: CommentumRole?,
    modifier: Modifier = Modifier,
) {
    val accent = staffRoleBadgeColor(role)
    Surface(
        shape = BadgeShape,
        color = accent.copy(alpha = ROLE_BADGE_ALPHA),
        modifier = modifier,
    ) {
        Text(
            text = staffRoleBadgeLabel(role),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = accent,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}
