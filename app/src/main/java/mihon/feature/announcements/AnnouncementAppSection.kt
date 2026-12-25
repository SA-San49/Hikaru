package mihon.feature.announcements

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AddReaction
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import androidx.compose.ui.unit.sp
import eu.kanade.presentation.anime.components.MarkdownRender
import eu.kanade.tachiyomi.data.comments.CommentTimestampFormatter
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import tachiyomi.presentation.core.components.material.PullRefresh
import tachiyomi.presentation.core.util.plus

private val AppCardShape = RoundedCornerShape(20.dp)
private val BadgeShape = RoundedCornerShape(8.dp)
private val ReactionChipShape = RoundedCornerShape(10.dp)
private val PinnedTintAlpha = 0.22f
private val BorderStrokeAlpha = 0.25f
private val DividerAlpha = 0.28f
private val PriorityHighThreshold = 5
private val PriorityUrgentThreshold = 10
private val DotSize = 8.dp
private val IconSize = 18.dp
private val SmallIconSize = 16.dp
private val AvatarSize = 26.dp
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
private const val DEFAULT_MOD_MUTE_HOURS = 24

@Composable
internal fun AppAnnouncementsSection(
    contentPadding: PaddingValues,
    state: AnnouncementsScreenModel.AppAnnouncementsState,
    onRefresh: () -> Unit,
    onToggleAnnouncement: (CommentAnnouncement) -> Unit,
    onMarkAllRead: () -> Unit,
    onToggleReaction: (CommentAnnouncement, String) -> Unit,
    onToggleReplies: (CommentAnnouncement) -> Unit,
    onSubmitReply: (CommentAnnouncement, String, Long?) -> Unit,
    onDeleteReply: (CommentAnnouncement, CommentItem, Boolean) -> Unit,
    onModerateUser: (CommentAnnouncement, CommentItem, StaffModAction, String, Int?) -> Unit,
    onRequestLogin: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var emojiPickerTarget by remember { mutableStateOf<CommentAnnouncement?>(null) }
    var moderationTarget by remember { mutableStateOf<Triple<CommentAnnouncement, CommentItem, StaffModAction>?>(null) }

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
                        val engagement = state.engagementById[item.id] ?: AnnouncementEngagementState()
                        AppAnnouncementCard(
                            announcement = item,
                            isUnread = isUnread,
                            isExpanded = state.expandedId == item.id,
                            isLoadingDetail = state.loadingDetailId == item.id,
                            engagement = engagement,
                            repliesExpanded = state.repliesExpandedId == item.id,
                            currentIdentity = state.currentIdentity,
                            isSignedIn = state.isSignedInForComments,
                            onClick = { onToggleAnnouncement(item) },
                            onToggleReaction = { emoji -> onToggleReaction(item, emoji) },
                            onOpenEmojiPicker = {
                                if (state.isSignedInForComments) {
                                    emojiPickerTarget = item
                                } else {
                                    onRequestLogin()
                                }
                            },
                            onToggleReplies = { onToggleReplies(item) },
                            onSubmitReply = { text, parentId -> onSubmitReply(item, text, parentId) },
                            onDeleteReply = { reply, asMod -> onDeleteReply(item, reply, asMod) },
                            onOpenModeration = { reply, action ->
                                moderationTarget = Triple(item, reply, action)
                            },
                            onRequestLogin = onRequestLogin,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }

    emojiPickerTarget?.let { target ->
        EmojiReactionPickerDialog(
            onDismiss = { emojiPickerTarget = null },
            onSelectEmoji = { emoji ->
                emojiPickerTarget = null
                onToggleReaction(target, emoji)
            },
        )
    }

    moderationTarget?.let { (announcement, comment, action) ->
        StaffModerationDialog(
            username = comment.resolvedUsername,
            action = action,
            onDismiss = { moderationTarget = null },
            onConfirm = { reason, hours ->
                moderationTarget = null
                onModerateUser(announcement, comment, action, reason, hours)
            },
        )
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppAnnouncementCard(
    announcement: CommentAnnouncement,
    isUnread: Boolean,
    isExpanded: Boolean,
    isLoadingDetail: Boolean,
    engagement: AnnouncementEngagementState,
    repliesExpanded: Boolean,
    currentIdentity: CommentumIdentity?,
    isSignedIn: Boolean,
    onClick: () -> Unit,
    onToggleReaction: (String) -> Unit,
    onOpenEmojiPicker: () -> Unit,
    onToggleReplies: () -> Unit,
    onSubmitReply: (String, Long?) -> Unit,
    onDeleteReply: (CommentItem, Boolean) -> Unit,
    onOpenModeration: (CommentItem, StaffModAction) -> Unit,
    onRequestLogin: () -> Unit,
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
    val publishedLabel = CommentTimestampFormatter.formatLocalDate(announcement.publishedAt)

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
            modifier = Modifier.padding(16.dp),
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
                    tint = if (isHighlighted) colors.primary else colors.onSurfaceVariant,
                    modifier = Modifier.size(IconSize),
                )
                Surface(
                    shape = BadgeShape,
                    color = colors.primaryContainer.copy(alpha = 0.7f),
                ) {
                    Text(
                        text = announcement.category.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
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
                    contentDescription = null,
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
                    if (announcement.authorName.isNotBlank()) append(announcement.authorName)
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
                if (isLoadingDetail && announcement.fullContent.isBlank() && announcement.shortDescription.isBlank()) {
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

            // Discord-style reaction pills + Reply toggle row
            HorizontalDivider(
                color = colors.outlineVariant.copy(alpha = DividerAlpha),
                modifier = Modifier.padding(top = 2.dp),
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                engagement.snapshot.reactions.forEach { reaction ->
                    ReactionPill(
                        reaction = reaction,
                        onClick = { onToggleReaction(reaction.emoji) },
                    )
                }
                Surface(
                    shape = ReactionChipShape,
                    color = colors.surfaceContainerHigh,
                    border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.4f)),
                    modifier = Modifier.clickable(onClick = onOpenEmojiPicker),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AddReaction,
                            contentDescription = "Add reaction",
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(SmallIconSize),
                        )
                    }
                }
                Spacer(modifier = Modifier.width(2.dp))
                Surface(
                    shape = ReactionChipShape,
                    color = if (repliesExpanded) colors.primaryContainer else colors.surfaceContainerHigh,
                    border = BorderStroke(
                        1.dp,
                        if (repliesExpanded) {
                            colors.primary.copy(alpha = 0.5f)
                        } else {
                            colors.outlineVariant.copy(alpha = 0.4f)
                        },
                    ),
                    modifier = Modifier.clickable(onClick = onToggleReplies),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ChatBubbleOutline,
                            contentDescription = "Replies",
                            tint = if (repliesExpanded) colors.onPrimaryContainer else colors.onSurfaceVariant,
                            modifier = Modifier.size(14.dp),
                        )
                        val count = engagement.snapshot.totalReplyCount
                        Text(
                            text = if (count > 0) "$count" else "Reply",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (repliesExpanded) colors.onPrimaryContainer else colors.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }

            if (repliesExpanded) {
                AppRepliesSection(
                    engagement = engagement,
                    currentIdentity = currentIdentity,
                    isSignedIn = isSignedIn,
                    onSubmitReply = onSubmitReply,
                    onDeleteReply = onDeleteReply,
                    onOpenModeration = onOpenModeration,
                    onRequestLogin = onRequestLogin,
                )
            }
        }
    }
}

@Composable
private fun ReactionPill(
    reaction: EmojiReactionSummary,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = ReactionChipShape,
        color = if (reaction.reactedByMe) {
            colors.primaryContainer.copy(alpha = 0.72f)
        } else {
            colors.surfaceContainerHigh
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (reaction.reactedByMe) {
                colors.primary.copy(alpha = 0.75f)
            } else {
                colors.outlineVariant.copy(alpha = 0.4f)
            },
        ),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = reaction.emoji, fontSize = 14.sp)
            Text(
                text = reaction.count.toString(),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = if (reaction.reactedByMe) colors.onPrimaryContainer else colors.onSurface,
            )
        }
    }
}

@Composable
private fun AppRepliesSection(
    engagement: AnnouncementEngagementState,
    currentIdentity: CommentumIdentity?,
    isSignedIn: Boolean,
    onSubmitReply: (String, Long?) -> Unit,
    onDeleteReply: (CommentItem, Boolean) -> Unit,
    onOpenModeration: (CommentItem, StaffModAction) -> Unit,
    onRequestLogin: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var draft by remember { mutableStateOf("") }
    var replyingTo by remember { mutableStateOf<CommentItem?>(null) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (engagement.isLoading && engagement.snapshot.replies.isEmpty()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(vertical = 4.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    text = "Loading replies…",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        } else if (engagement.snapshot.replies.isEmpty()) {
            Text(
                text = "No replies yet. Be the first to respond!",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 2.dp),
            )
        } else {
            engagement.snapshot.replies.forEach { reply ->
                AppReplyRow(
                    comment = reply,
                    currentIdentity = currentIdentity,
                    isSignedIn = isSignedIn,
                    isNested = false,
                    onReplyClick = { replyingTo = reply },
                    onDeleteClick = { asMod -> onDeleteReply(reply, asMod) },
                    onModerateClick = { action -> onOpenModeration(reply, action) },
                )
                reply.replies.forEach { child ->
                    AppReplyRow(
                        comment = child,
                        currentIdentity = currentIdentity,
                        isSignedIn = isSignedIn,
                        isNested = true,
                        onReplyClick = null,
                        onDeleteClick = { asMod -> onDeleteReply(child, asMod) },
                        onModerateClick = { action -> onOpenModeration(child, action) },
                    )
                }
            }
        }

        if (isSignedIn) {
            replyingTo?.let { target ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "Replying to ${target.resolvedUsername}",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                    )
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Cancel reply",
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier
                            .size(14.dp)
                            .clickable { replyingTo = null },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text("Write a reply…", style = MaterialTheme.typography.bodySmall) },
                    shape = RoundedCornerShape(24.dp),
                    minLines = 1,
                    maxLines = 6,
                    singleLine = false,
                    modifier = Modifier
                        .weight(1f)
                        .animateContentSize(),
                    textStyle = MaterialTheme.typography.bodySmall,
                )
                IconButton(
                    enabled = draft.isNotBlank() && !engagement.isSubmitting,
                    onClick = {
                        val text = draft.trim()
                        val parent = replyingTo?.commentId
                        if (text.isNotEmpty()) {
                            onSubmitReply(text, parent)
                            draft = ""
                            replyingTo = null
                        }
                    },
                ) {
                    if (engagement.isSubmitting) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.Send,
                            contentDescription = "Send reply",
                            tint = if (draft.isNotBlank()) colors.primary else colors.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = colors.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Log in with AniList to reply or react",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onRequestLogin) {
                        Text("Log in")
                    }
                }
            }
        }
    }
}

@Composable
private fun AppReplyRow(
    comment: CommentItem,
    currentIdentity: CommentumIdentity?,
    isSignedIn: Boolean,
    isNested: Boolean,
    onReplyClick: (() -> Unit)?,
    onDeleteClick: (Boolean) -> Unit,
    onModerateClick: (StaffModAction) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var menuExpanded by remember { mutableStateOf(false) }
    val verifiedIdentity = currentIdentity?.takeIf {
        isSignedIn && it.sessionFingerprint.isNotBlank() && it.userId.isNotBlank()
    }
    val isMine = comment.isAuthoredBy(verifiedIdentity)
    val actorRole = if (verifiedIdentity != null && verifiedIdentity.role.isStaff) {
        verifiedIdentity.role
    } else {
        CommentumRole.USER
    }
    val canModDelete = !isMine && actorRole.isStaff && actorRole.canModerate(comment.userRole)
    val canModerateUser = !isMine && actorRole.isStaff && actorRole.canModerate(comment.userRole)
    val canBan = canModerateUser && actorRole.canBanUsers
    val showMenu = isMine || canModDelete || canModerateUser

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceContainerHigh.copy(alpha = if (isNested) 0.5f else 0.72f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = if (isNested) 20.dp else 0.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    modifier = Modifier
                        .size(AvatarSize)
                        .clip(CircleShape)
                        .background(colors.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = comment.resolvedUsername.firstOrNull()?.uppercase() ?: "U",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = colors.onPrimaryContainer,
                    )
                    val avatarUrl = comment.resolvedAvatarUrl
                    if (avatarUrl != null) {
                        AsyncImage(
                            model = avatarUrl,
                            contentDescription = comment.resolvedUsername,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(AvatarSize)
                                .clip(CircleShape),
                        )
                    }
                }
                Text(
                    text = comment.resolvedUsername,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (comment.userRole.isStaff) {
                    StaffRoleBadge(role = comment.userRole)
                }
                val timeLabel = CommentTimestampFormatter.formatCommentTimestamp(comment.timestamp)
                if (timeLabel.isNotBlank()) {
                    Text(
                        text = "· $timeLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                if (onReplyClick != null) {
                    Text(
                        text = "Reply",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                        modifier = Modifier
                            .clickable(onClick = onReplyClick)
                            .padding(horizontal = 4.dp),
                    )
                }
                if (showMenu) {
                    Box {
                        Icon(
                            imageVector = Icons.Outlined.MoreVert,
                            contentDescription = "Reply options",
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier
                                .size(18.dp)
                                .clickable { menuExpanded = true },
                        )
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                        ) {
                            if (isMine) {
                                DropdownMenuItem(
                                    text = { Text("Delete") },
                                    leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null) },
                                    onClick = {
                                        menuExpanded = false
                                        onDeleteClick(false)
                                    },
                                )
                            }
                            if (canModDelete) {
                                DropdownMenuItem(
                                    text = { Text("Delete (Mod)") },
                                    leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null) },
                                    onClick = {
                                        menuExpanded = false
                                        onDeleteClick(true)
                                    },
                                )
                            }
                            if (canModerateUser) {
                                DropdownMenuItem(
                                    text = { Text("Warn user") },
                                    onClick = {
                                        menuExpanded = false
                                        onModerateClick(StaffModAction.WARN)
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Mute user") },
                                    onClick = {
                                        menuExpanded = false
                                        onModerateClick(StaffModAction.MUTE)
                                    },
                                )
                            }
                            if (canBan) {
                                DropdownMenuItem(
                                    text = { Text("Ban user", color = colors.error) },
                                    onClick = {
                                        menuExpanded = false
                                        onModerateClick(StaffModAction.BAN)
                                    },
                                )
                            }
                        }
                    }
                }
            }
            Text(
                text = comment.content,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurface,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmojiReactionPickerDialog(
    onDismiss: () -> Unit,
    onSelectEmoji: (String) -> Unit,
) {
    var customEmoji by remember { mutableStateOf("") }
    val isCustomValid = AppAnnouncementEngagement.isValidEmojiInput(customEmoji)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add reaction") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Pick a quick emoji or enter any emoji from your keyboard.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AppAnnouncementEngagement.quickEmojis.forEach { emoji ->
                        Surface(
                            shape = ReactionChipShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.clickable { onSelectEmoji(emoji) },
                        ) {
                            Text(
                                text = emoji,
                                fontSize = 20.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = customEmoji,
                    onValueChange = { customEmoji = it },
                    label = { Text("Emoji from keyboard") },
                    singleLine = true,
                    isError = customEmoji.isNotBlank() && !isCustomValid,
                    supportingText = if (customEmoji.isNotBlank() && !isCustomValid) {
                        { Text("Please enter a single emoji.") }
                    } else {
                        null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
        confirmButton = {
            TextButton(
                enabled = isCustomValid,
                onClick = { onSelectEmoji(customEmoji.trim()) },
            ) {
                Text("React")
            }
        },
    )
}

@Composable
private fun StaffModerationDialog(
    username: String,
    action: StaffModAction,
    onDismiss: () -> Unit,
    onConfirm: (reason: String, durationHours: Int?) -> Unit,
) {
    var reason by remember { mutableStateOf("") }
    val initialHours = if (action == StaffModAction.MUTE) DEFAULT_MOD_MUTE_HOURS else null
    var durationHours by remember { mutableStateOf<Int?>(initialHours) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${action.label} $username") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Reason") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (action == StaffModAction.MUTE || action == StaffModAction.BAN) {
                    Text(
                        text = "Duration",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(24 to "24h", 168 to "7d", null to "Permanent").forEach { (hrs, label) ->
                            FilterChip(
                                selected = durationHours == hrs,
                                onClick = { durationHours = hrs },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
        confirmButton = {
            TextButton(
                enabled = reason.isNotBlank(),
                onClick = { onConfirm(reason.trim(), durationHours) },
            ) {
                Text(action.label)
            }
        },
    )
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
