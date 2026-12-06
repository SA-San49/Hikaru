package mihon.feature.anilistcomments.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import eu.kanade.tachiyomi.util.system.openInBrowser
import mihon.feature.anilistcomments.AniListThreadComment
import mihon.feature.anilistcomments.CommentContentParser
import mihon.feature.anilistcomments.CommentItemAction
import mihon.feature.anilistcomments.CommentSegment

private val AvatarSizeRoot = 36.dp
private val AvatarSizeReply = 28.dp
private val ReplyIndent = 32.dp
private val CardHorizontalPadding = 16.dp
private val CardVerticalPadding = 10.dp
private val EpisodeChipRadius = 6.dp
private val EpisodeChipHorizontalPadding = 7.dp
private val EpisodeChipVerticalPadding = 2.dp
private val ActionIconSize = 16.dp
private val MoreButtonSize = 28.dp
private val MoreIconSize = 18.dp
private val MediaImageCornerRadius = 10.dp
private val MediaImageMaxHeight = 240.dp
private val SpoilerCornerRadius = 8.dp
private val GifBadgeCornerRadius = 4.dp
private val SmallSpacing = 4.dp
private val MediumSpacing = 8.dp
private val LargeSpacing = 12.dp
private val ActionRowSpacing = 16.dp
private const val COLLAPSED_MAX_LINES = 5
private const val LONG_TEXT_THRESHOLD = 280
private const val EPISODE_CHIP_ALPHA = 0.22f
private const val SUBTLE_TEXT_ALPHA = 0.72f
private const val SPOILER_BG_ALPHA = 0.45f
private const val GIF_BADGE_BG_ALPHA = 0.72f

@Composable
fun CommentAvatar(
    avatarUrl: String?,
    username: String,
    sizeDp: Int,
    modifier: Modifier = Modifier,
) {
    val size = sizeDp.dp
    val initial = remember(username) {
        username.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        if (!avatarUrl.isNullOrBlank()) {
            AsyncImage(
                model = avatarUrl,
                contentDescription = username,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(size)
                    .clip(CircleShape),
            )
        }
    }
}

@Composable
fun CommentItemCard(
    comment: AniListThreadComment,
    viewerId: Int?,
    blurProfanity: Boolean,
    onAction: (CommentItemAction) -> Unit,
    modifier: Modifier = Modifier,
    isNestedReply: Boolean = false,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var menuExpanded by remember { mutableStateOf(false) }
    var repliesExpanded by rememberSaveable(comment.id) { mutableStateOf(false) }

    val formattedDate = remember(comment.meta.createdAt) {
        CommentContentParser.formatCommentDate(comment.meta.createdAt)
    }
    val isOwnComment = viewerId != null && viewerId > 0 && comment.author.id == viewerId
    val avatarSize = if (isNestedReply) AvatarSizeReply else AvatarSizeRoot
    val startPadding = if (isNestedReply) ReplyIndent else CardHorizontalPadding

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = startPadding,
                end = CardHorizontalPadding,
                top = CardVerticalPadding,
                bottom = CardVerticalPadding,
            ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            CommentAvatar(
                avatarUrl = comment.author.avatarUrl,
                username = comment.author.name,
                sizeDp = avatarSize.value.toInt(),
            )
            Spacer(modifier = Modifier.width(LargeSpacing))
            Column(modifier = Modifier.weight(1f)) {
                CommentHeaderRow(
                    comment = comment,
                    formattedDate = formattedDate,
                    isOwnComment = isOwnComment,
                    menuExpanded = menuExpanded,
                    onMenuExpandedChange = { menuExpanded = it },
                    onAction = onAction,
                    onCopy = { clipboard.setText(AnnotatedString(comment.displayBody)) },
                    onOpenOnAniList = {
                        val url = comment.meta.siteUrl
                        if (!url.isNullOrBlank() && (url.startsWith("https://") || url.startsWith("http://"))) {
                            context.openInBrowser(url)
                        }
                    },
                )
                Spacer(modifier = Modifier.height(SmallSpacing))
                CommentRichBody(
                    text = comment.displayBody,
                    blurProfanity = blurProfanity,
                )
                Spacer(modifier = Modifier.height(MediumSpacing))
                CommentActionsRow(
                    comment = comment,
                    onLike = { onAction(CommentItemAction.ToggleLike(comment.id)) },
                    onDislike = { onAction(CommentItemAction.ToggleDislike(comment.id)) },
                    onReply = { onAction(CommentItemAction.Reply(comment)) },
                )
                if (comment.childComments.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(SmallSpacing))
                    val replyLabel = if (repliesExpanded) {
                        "Hide replies"
                    } else if (comment.childComments.size == 1) {
                        "View 1 reply"
                    } else {
                        "View ${comment.childComments.size} replies"
                    }
                    Text(
                        text = replyLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(EpisodeChipRadius))
                            .clickable { repliesExpanded = !repliesExpanded }
                            .padding(vertical = SmallSpacing, horizontal = SmallSpacing),
                    )
                }
            }
        }
        if (repliesExpanded && comment.childComments.isNotEmpty()) {
            Spacer(modifier = Modifier.height(SmallSpacing))
            comment.childComments.forEach { reply ->
                CommentItemCard(
                    comment = reply,
                    viewerId = viewerId,
                    blurProfanity = blurProfanity,
                    onAction = onAction,
                    isNestedReply = true,
                )
            }
        }
    }
}

@Composable
private fun CommentHeaderRow(
    comment: AniListThreadComment,
    formattedDate: String,
    isOwnComment: Boolean,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    onAction: (CommentItemAction) -> Unit,
    onCopy: () -> Unit,
    onOpenOnAniList: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "@${comment.author.name}",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = SUBTLE_TEXT_ALPHA),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (comment.episodeTag != null) {
            Spacer(modifier = Modifier.width(MediumSpacing))
            Surface(
                shape = RoundedCornerShape(EpisodeChipRadius),
                color = MaterialTheme.colorScheme.primary.copy(alpha = EPISODE_CHIP_ALPHA),
            ) {
                Text(
                    text = "Ep ${comment.episodeTag}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(
                        horizontal = EpisodeChipHorizontalPadding,
                        vertical = EpisodeChipVerticalPadding,
                    ),
                )
            }
        }
        if (formattedDate.isNotEmpty()) {
            Spacer(modifier = Modifier.width(MediumSpacing))
            Text(
                text = "· $formattedDate",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        Box {
            IconButton(
                onClick = { onMenuExpandedChange(true) },
                modifier = Modifier.size(MoreButtonSize),
            ) {
                Icon(
                    imageVector = Icons.Outlined.MoreVert,
                    contentDescription = "Comment options",
                    modifier = Modifier.size(MoreIconSize),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { onMenuExpandedChange(false) },
            ) {
                if (isOwnComment) {
                    DropdownMenuItem(
                        text = { Text("Edit") },
                        onClick = {
                            onMenuExpandedChange(false)
                            onAction(CommentItemAction.Edit(comment))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                        onClick = {
                            onMenuExpandedChange(false)
                            onAction(CommentItemAction.Delete(comment.id))
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text("Copy text") },
                    onClick = {
                        onMenuExpandedChange(false)
                        onCopy()
                    },
                )
                if (!comment.meta.siteUrl.isNullOrBlank()) {
                    DropdownMenuItem(
                        text = { Text("Open on AniList") },
                        onClick = {
                            onMenuExpandedChange(false)
                            onOpenOnAniList()
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text("Hide comment") },
                    onClick = {
                        onMenuExpandedChange(false)
                        onAction(CommentItemAction.Hide(comment.id))
                    },
                )
            }
        }
    }
}

@Composable
private fun CommentRichBody(
    text: String,
    blurProfanity: Boolean,
) {
    val segments = remember(text) { CommentContentParser.parseSegments(text) }
    var expanded by rememberSaveable(text) { mutableStateOf(false) }
    val mentionColor = MaterialTheme.colorScheme.primary

    Column(verticalArrangement = Arrangement.spacedBy(MediumSpacing)) {
        segments.forEach { segment ->
            when (segment) {
                is CommentSegment.Text -> {
                    val processed = remember(segment.value, blurProfanity) {
                        val cleaned = segment.value.trim()
                        if (blurProfanity) CommentContentParser.maskStrongProfanity(cleaned) else cleaned
                    }
                    if (processed.isNotEmpty()) {
                        val annotated = remember(processed, mentionColor) {
                            buildAnnotatedString {
                                append(processed)
                                CommentContentParser.findMentionRanges(processed).forEach { range ->
                                    addStyle(
                                        style = SpanStyle(
                                            color = mentionColor,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        start = range.first,
                                        end = range.last + 1,
                                    )
                                }
                            }
                        }
                        val isLong = processed.length > LONG_TEXT_THRESHOLD
                        Text(
                            text = annotated,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = if (expanded || !isLong) Int.MAX_VALUE else COLLAPSED_MAX_LINES,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (isLong) {
                            Text(
                                text = if (expanded) "Show less" else "Read more",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(EpisodeChipRadius))
                                    .clickable { expanded = !expanded }
                                    .padding(vertical = SmallSpacing),
                            )
                        }
                    }
                }
                is CommentSegment.Spoiler -> {
                    SpoilerBlock(
                        content = if (blurProfanity) {
                            CommentContentParser.maskStrongProfanity(segment.content)
                        } else {
                            segment.content
                        },
                    )
                }
                is CommentSegment.MediaImage -> {
                    CommentMediaPreview(url = segment.url, isGif = segment.isGif)
                }
            }
        }
    }
}

@Composable
private fun SpoilerBlock(content: String) {
    var revealed by rememberSaveable(content) { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(SpoilerCornerRadius),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = SPOILER_BG_ALPHA),
        modifier = Modifier
            .clip(RoundedCornerShape(SpoilerCornerRadius))
            .clickable { revealed = !revealed },
    ) {
        if (revealed) {
            Text(
                text = content,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = LargeSpacing, vertical = MediumSpacing),
            )
        } else {
            Row(
                modifier = Modifier.padding(horizontal = LargeSpacing, vertical = MediumSpacing),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MediumSpacing),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Visibility,
                    contentDescription = "Reveal spoiler",
                    modifier = Modifier.size(ActionIconSize),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "Spoiler · Tap to reveal",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun CommentMediaPreview(
    url: String,
    isGif: Boolean,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = MediaImageMaxHeight)
            .clip(RoundedCornerShape(MediaImageCornerRadius))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        AsyncImage(
            model = url,
            contentDescription = if (isGif) "Comment GIF" else "Comment image",
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = MediaImageMaxHeight),
        )
        if (isGif) {
            Surface(
                shape = RoundedCornerShape(GifBadgeCornerRadius),
                color = Color.Black.copy(alpha = GIF_BADGE_BG_ALPHA),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(MediumSpacing),
            ) {
                Text(
                    text = "GIF",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = EpisodeChipHorizontalPadding, vertical = EpisodeChipVerticalPadding),
                )
            }
        }
    }
}

@Composable
private fun CommentActionsRow(
    comment: AniListThreadComment,
    onLike: () -> Unit,
    onDislike: () -> Unit,
    onReply: () -> Unit,
) {
    val activeColor = MaterialTheme.colorScheme.primary
    val inactiveColor = MaterialTheme.colorScheme.onSurfaceVariant

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ActionRowSpacing),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SmallSpacing),
            modifier = Modifier
                .clip(RoundedCornerShape(EpisodeChipRadius))
                .clickable(onClick = onLike)
                .padding(vertical = SmallSpacing, horizontal = SmallSpacing),
        ) {
            Icon(
                imageVector = if (comment.votes.isLiked) Icons.Filled.ThumbUp else Icons.Outlined.ThumbUp,
                contentDescription = "Like",
                modifier = Modifier.size(ActionIconSize),
                tint = if (comment.votes.isLiked) activeColor else inactiveColor,
            )
            if (comment.votes.likeCount > 0) {
                Text(
                    text = comment.votes.likeCount.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (comment.votes.isLiked) activeColor else inactiveColor,
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SmallSpacing),
            modifier = Modifier
                .clip(RoundedCornerShape(EpisodeChipRadius))
                .clickable(onClick = onDislike)
                .padding(vertical = SmallSpacing, horizontal = SmallSpacing),
        ) {
            Icon(
                imageVector = if (comment.votes.isDisliked) Icons.Filled.ThumbDown else Icons.Outlined.ThumbDown,
                contentDescription = "Dislike",
                modifier = Modifier.size(ActionIconSize),
                tint = if (comment.votes.isDisliked) activeColor else inactiveColor,
            )
            if (comment.votes.dislikeCount > 0) {
                Text(
                    text = comment.votes.dislikeCount.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (comment.votes.isDisliked) activeColor else inactiveColor,
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SmallSpacing),
            modifier = Modifier
                .clip(RoundedCornerShape(EpisodeChipRadius))
                .clickable(onClick = onReply)
                .padding(vertical = SmallSpacing, horizontal = SmallSpacing),
        ) {
            Icon(
                imageVector = Icons.Outlined.ChatBubbleOutline,
                contentDescription = "Reply",
                modifier = Modifier.size(ActionIconSize),
                tint = inactiveColor,
            )
            Text(
                text = "Reply",
                style = MaterialTheme.typography.labelMedium,
                color = inactiveColor,
            )
        }
    }
}
