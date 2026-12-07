package mihon.feature.anilistcomments.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.outlined.AlternateEmail
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.GifBox
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.SentimentSatisfiedAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.collections.immutable.ImmutableList
import mihon.feature.anilistcomments.AniListViewerProfile
import mihon.feature.anilistcomments.CommentEpisodeOption
import mihon.feature.anilistcomments.ComposerAction
import mihon.feature.anilistcomments.ComposerState

private val ComposerAvatarSize = 36
private val PillCornerRadius = 24.dp
private val ChipCornerRadius = 10.dp
private val ComposerIconButtonSize = 32.dp
private val ComposerIconSize = 20.dp
private val SmallCloseIconSize = 16.dp
private val SendProgressSize = 18.dp
private val SendProgressStroke = 2.dp
private val ComposerHorizontalPadding = 12.dp
private val ComposerVerticalPadding = 8.dp
private val PillHorizontalPadding = 14.dp
private val PillVerticalPadding = 8.dp
private val ChipHorizontalPadding = 10.dp
private val ChipVerticalPadding = 4.dp
private val SmallGap = 6.dp
private val MediumGap = 8.dp
private val EmojiTextSize = 20.sp
private const val INPUT_MAX_LINES = 4
private const val BANNER_BG_ALPHA = 0.25f

private val QUICK_EMOJIS = listOf(
    "❤️",
    "😂",
    "🎉",
    "😢",
    "😮",
    "😅",
    "😊",
    "🔥",
    "👍",
    "💀",
    "😭",
    "✨",
)

@Composable
fun CommentComposerBar(
    viewer: AniListViewerProfile?,
    composer: ComposerState,
    mentionCandidates: ImmutableList<String>,
    episodes: ImmutableList<CommentEpisodeOption>,
    onComposerAction: (ComposerAction) -> Unit,
    onOpenImageDialog: () -> Unit,
    onOpenGifPicker: () -> Unit,
    modifier: Modifier = Modifier,
    isStartingNewThread: Boolean = false,
) {
    var showEmojiRow by remember { mutableStateOf(false) }
    var showMentionRow by remember { mutableStateOf(false) }
    var showEpisodeTagRow by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = BANNER_BG_ALPHA))

        ComposerTargetBanner(
            composer = composer,
            onCancel = { onComposerAction(ComposerAction.CancelTarget) },
        )

        AnimatedVisibility(visible = showEmojiRow) {
            QuickEmojiRow(
                onSelectEmoji = { emoji ->
                    onComposerAction(ComposerAction.AppendSnippet(emoji))
                },
            )
        }

        AnimatedVisibility(visible = showMentionRow && mentionCandidates.isNotEmpty()) {
            QuickMentionRow(
                usernames = mentionCandidates,
                onSelectMention = { username ->
                    onComposerAction(ComposerAction.AppendSnippet("@$username"))
                    showMentionRow = false
                },
            )
        }

        AnimatedVisibility(visible = showEpisodeTagRow && episodes.isNotEmpty()) {
            QuickEpisodeTagRow(
                episodes = episodes,
                selectedEpisode = composer.selectedEpisodeTag,
                onSelectEpisode = { epNum ->
                    onComposerAction(ComposerAction.SetEpisodeTag(epNum))
                    showEpisodeTagRow = false
                },
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ComposerHorizontalPadding, vertical = ComposerVerticalPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CommentAvatar(
                avatarUrl = viewer?.avatarUrl,
                username = viewer?.name ?: "You",
                sizeDp = ComposerAvatarSize,
            )
            Spacer(modifier = Modifier.width(MediumGap))
            Surface(
                shape = RoundedCornerShape(PillCornerRadius),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.weight(1f),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (episodes.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = PillHorizontalPadding, top = SmallGap, end = PillHorizontalPadding),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val tagLabel = composer.selectedEpisodeTag?.let { "Ep $it" } ?: "+ Tag episode"
                            Surface(
                                shape = RoundedCornerShape(ChipCornerRadius),
                                color = if (composer.selectedEpisodeTag != null) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                modifier = Modifier
                                    .clip(RoundedCornerShape(ChipCornerRadius))
                                    .clickable { showEpisodeTagRow = !showEpisodeTagRow },
                            ) {
                                Text(
                                    text = tagLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (composer.selectedEpisodeTag != null) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(
                                        horizontal = ChipHorizontalPadding,
                                        vertical = ChipVerticalPadding,
                                    ),
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = PillHorizontalPadding,
                                end = SmallGap,
                                top = PillVerticalPadding,
                                bottom = PillVerticalPadding,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            if (composer.text.isEmpty()) {
                                val placeholder = when {
                                    composer.editingComment != null -> "Edit comment..."
                                    composer.replyingTo != null -> "Reply..."
                                    isStartingNewThread -> "Start the 光 Hikaru discussion..."
                                    else -> "Add comment..."
                                }
                                Text(
                                    text = placeholder,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            BasicTextField(
                                value = composer.text,
                                onValueChange = { onComposerAction(ComposerAction.UpdateText(it)) },
                                textStyle = MaterialTheme.typography.bodyMedium.copy(
                                    color = MaterialTheme.colorScheme.onSurface,
                                ),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                maxLines = INPUT_MAX_LINES,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        IconButton(
                            onClick = onOpenImageDialog,
                            modifier = Modifier.size(ComposerIconButtonSize),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Image,
                                contentDescription = "Insert image",
                                modifier = Modifier.size(ComposerIconSize),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = onOpenGifPicker,
                            modifier = Modifier.size(ComposerIconButtonSize),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.GifBox,
                                contentDescription = "Insert GIF",
                                modifier = Modifier.size(ComposerIconSize),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = {
                                showEmojiRow = !showEmojiRow
                                if (showEmojiRow) showMentionRow = false
                            },
                            modifier = Modifier.size(ComposerIconButtonSize),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.SentimentSatisfiedAlt,
                                contentDescription = "Emoji reactions",
                                modifier = Modifier.size(ComposerIconSize),
                                tint = if (showEmojiRow) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        IconButton(
                            onClick = {
                                if (mentionCandidates.isEmpty()) {
                                    onComposerAction(ComposerAction.AppendSnippet("@"))
                                } else {
                                    showMentionRow = !showMentionRow
                                    if (showMentionRow) showEmojiRow = false
                                }
                            },
                            modifier = Modifier.size(ComposerIconButtonSize),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AlternateEmail,
                                contentDescription = "Mention user",
                                modifier = Modifier.size(ComposerIconSize),
                                tint = if (showMentionRow) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        if (composer.text.isNotBlank() || composer.isPosting) {
                            IconButton(
                                onClick = { onComposerAction(ComposerAction.Submit) },
                                enabled = !composer.isPosting && composer.text.isNotBlank(),
                                modifier = Modifier.size(ComposerIconButtonSize),
                            ) {
                                if (composer.isPosting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(SendProgressSize),
                                        strokeWidth = SendProgressStroke,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.Send,
                                        contentDescription = "Send comment",
                                        modifier = Modifier.size(ComposerIconSize),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerTargetBanner(
    composer: ComposerState,
    onCancel: () -> Unit,
) {
    val label = when {
        composer.editingComment != null -> "Editing comment"
        composer.replyingTo != null -> "Replying to @${composer.replyingTo.author.name}"
        else -> null
    } ?: return

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = BANNER_BG_ALPHA))
            .padding(horizontal = ComposerHorizontalPadding, vertical = SmallGap),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
        )
        Icon(
            imageVector = Icons.Outlined.Close,
            contentDescription = "Cancel",
            modifier = Modifier
                .size(SmallCloseIconSize)
                .clip(CircleShape)
                .clickable(onClick = onCancel),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun QuickEmojiRow(onSelectEmoji: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = ComposerHorizontalPadding, vertical = SmallGap),
        horizontalArrangement = Arrangement.spacedBy(MediumGap),
    ) {
        QUICK_EMOJIS.forEach { emoji ->
            Text(
                text = emoji,
                fontSize = EmojiTextSize,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable { onSelectEmoji(emoji) }
                    .padding(horizontal = SmallGap, vertical = ChipVerticalPadding),
            )
        }
    }
}

@Composable
private fun QuickMentionRow(
    usernames: ImmutableList<String>,
    onSelectMention: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = ComposerHorizontalPadding, vertical = SmallGap),
        horizontalArrangement = Arrangement.spacedBy(SmallGap),
    ) {
        usernames.forEach { username ->
            Surface(
                shape = RoundedCornerShape(ChipCornerRadius),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier
                    .clip(RoundedCornerShape(ChipCornerRadius))
                    .clickable { onSelectMention(username) },
            ) {
                Text(
                    text = "@$username",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = ChipHorizontalPadding, vertical = ChipVerticalPadding),
                )
            }
        }
    }
}

@Composable
private fun QuickEpisodeTagRow(
    episodes: ImmutableList<CommentEpisodeOption>,
    selectedEpisode: Int?,
    onSelectEpisode: (Int?) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = ComposerHorizontalPadding, vertical = SmallGap),
        horizontalArrangement = Arrangement.spacedBy(SmallGap),
    ) {
        Surface(
            shape = RoundedCornerShape(ChipCornerRadius),
            color = if (selectedEpisode == null) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            modifier = Modifier
                .clip(RoundedCornerShape(ChipCornerRadius))
                .clickable { onSelectEpisode(null) },
        ) {
            Text(
                text = "No tag",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = ChipHorizontalPadding, vertical = ChipVerticalPadding),
            )
        }
        episodes.forEach { ep ->
            val selected = selectedEpisode == ep.number
            Surface(
                shape = RoundedCornerShape(ChipCornerRadius),
                color = if (selected) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                modifier = Modifier
                    .clip(RoundedCornerShape(ChipCornerRadius))
                    .clickable { onSelectEpisode(ep.number) },
            ) {
                Text(
                    text = "Ep ${ep.number}",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(horizontal = ChipHorizontalPadding, vertical = ChipVerticalPadding),
                )
            }
        }
    }
}
