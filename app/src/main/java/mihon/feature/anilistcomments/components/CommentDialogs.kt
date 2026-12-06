package mihon.feature.anilistcomments.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableSet
import mihon.feature.anilistcomments.AniListCommentsRepository
import mihon.feature.anilistcomments.AniListMatchedMedia
import mihon.feature.anilistcomments.CommentContentParser
import mihon.feature.anilistcomments.CommentEpisodeOption
import mihon.feature.anilistcomments.CommentFilterState
import mihon.feature.anilistcomments.CommentSortMode
import mihon.feature.anilistcomments.GifPickerAction
import mihon.feature.anilistcomments.GifPickerDialogState
import mihon.feature.anilistcomments.MediaMatchAction
import mihon.feature.anilistcomments.MediaMatchDialogState

private val DialogSectionGap = 12.dp
private val SmallGap = 6.dp
private val MediumGap = 8.dp
private val EpisodeListMaxHeight = 200.dp
private val EpisodeRowPadding = 4.dp
private val MatchListMaxHeight = 260.dp
private val MatchCoverWidth = 42.dp
private val MatchCoverHeight = 60.dp
private val CoverCornerRadius = 6.dp
private val GifGridMaxHeight = 250.dp
private val GifCardCornerRadius = 8.dp
private val ImagePreviewMaxHeight = 140.dp
private val ChipIconSize = 16.dp
private val BorderWidthThin = 1.dp
private const val GIF_GRID_COLUMNS = 2
private const val GIF_ASPECT_RATIO = 1.3f
private const val IMAGE_WIDTH_SMALL = 160
private const val IMAGE_WIDTH_MEDIUM = 220
private const val IMAGE_WIDTH_FULL = 0
private const val BORDER_ALPHA = 0.35f

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FilterSortCommentsDialog(
    initialFilter: CommentFilterState,
    episodes: ImmutableList<CommentEpisodeOption>,
    onDismiss: () -> Unit,
    onApply: (CommentFilterState) -> Unit,
) {
    var sortMode by remember(initialFilter) { mutableStateOf(initialFilter.sortMode) }
    var onlyCurrentEpisode by remember(initialFilter) { mutableStateOf(initialFilter.onlyCurrentEpisode) }
    var selectedEpisodes by remember(initialFilter) { mutableStateOf(initialFilter.selectedEpisodes) }
    var blurProfanity by remember(initialFilter) { mutableStateOf(initialFilter.blurProfanity) }
    var episodeQuery by remember { mutableStateOf("") }

    val filteredEpisodes = remember(episodes, episodeQuery) {
        val q = episodeQuery.trim()
        if (q.isEmpty()) {
            episodes
        } else {
            episodes.filter { ep ->
                ep.number.toString().contains(q) || ep.title.contains(q, ignoreCase = true)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = "Filter & Sort") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(DialogSectionGap),
            ) {
                Text(
                    text = "Sort by",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MediumGap),
                    verticalArrangement = Arrangement.spacedBy(SmallGap),
                ) {
                    CommentSortMode.entries.forEach { mode ->
                        val label = when (mode) {
                            CommentSortMode.TOP -> "Top"
                            CommentSortMode.NEWEST -> "Newest"
                            CommentSortMode.OLDEST -> "Oldest"
                            CommentSortMode.LOWEST -> "Lowest"
                        }
                        val selected = sortMode == mode
                        FilterChip(
                            selected = selected,
                            onClick = { sortMode = mode },
                            label = { Text(label) },
                            leadingIcon = if (selected) {
                                {
                                    Icon(
                                        imageVector = Icons.Outlined.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(ChipIconSize),
                                    )
                                }
                            } else {
                                null
                            },
                        )
                    }
                }

                Text(
                    text = "Episodes",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MediumGap),
                    verticalArrangement = Arrangement.spacedBy(SmallGap),
                ) {
                    val allSelected = !onlyCurrentEpisode && selectedEpisodes.isEmpty()
                    FilterChip(
                        selected = allSelected,
                        onClick = {
                            onlyCurrentEpisode = false
                            selectedEpisodes = persistentSetOf()
                        },
                        label = { Text("All episodes") },
                    )
                    val currentEp = initialFilter.currentEpisodeNumber
                    if (currentEp != null) {
                        FilterChip(
                            selected = onlyCurrentEpisode,
                            onClick = {
                                onlyCurrentEpisode = !onlyCurrentEpisode
                                if (onlyCurrentEpisode) selectedEpisodes = persistentSetOf()
                            },
                            label = { Text("Current (Ep $currentEp)") },
                        )
                    }
                }

                if (episodes.isNotEmpty()) {
                    OutlinedTextField(
                        value = episodeQuery,
                        onValueChange = { episodeQuery = it },
                        placeholder = { Text("Filter episode number or title") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Surface(
                        shape = RoundedCornerShape(GifCardCornerRadius),
                        border = BorderStroke(
                            BorderWidthThin,
                            MaterialTheme.colorScheme.outline.copy(alpha = BORDER_ALPHA),
                        ),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = EpisodeListMaxHeight),
                    ) {
                        LazyColumn(modifier = Modifier.fillMaxWidth()) {
                            items(filteredEpisodes, key = { it.number }) { ep ->
                                val checked = ep.number in selectedEpisodes
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            onlyCurrentEpisode = false
                                            selectedEpisodes = if (checked) {
                                                (selectedEpisodes - ep.number).toImmutableSet()
                                            } else {
                                                (selectedEpisodes + ep.number).toImmutableSet()
                                            }
                                        }
                                        .padding(horizontal = MediumGap, vertical = EpisodeRowPadding),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { isChecked ->
                                            onlyCurrentEpisode = false
                                            selectedEpisodes = if (isChecked) {
                                                (selectedEpisodes + ep.number).toImmutableSet()
                                            } else {
                                                (selectedEpisodes - ep.number).toImmutableSet()
                                            }
                                        },
                                    )
                                    Spacer(modifier = Modifier.width(SmallGap))
                                    Text(
                                        text = "Ep ${ep.number} · ${ep.title}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Blur strong profanity",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Switch(
                        checked = blurProfanity,
                        onCheckedChange = { blurProfanity = it },
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onApply(
                        initialFilter.copy(
                            sortMode = sortMode,
                            onlyCurrentEpisode = onlyCurrentEpisode,
                            selectedEpisodes = selectedEpisodes,
                            blurProfanity = blurProfanity,
                        ),
                    )
                },
            ) {
                Text("Apply")
            }
        },
    )
}

@Composable
fun MatchAniListEntryDialog(
    dialogState: MediaMatchDialogState,
    activeMediaId: Int?,
    onAction: (MediaMatchAction) -> Unit,
) {
    AlertDialog(
        onDismissRequest = { onAction(MediaMatchAction.Close) },
        title = { Text("Match AniList Entry") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(DialogSectionGap),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MediumGap),
                ) {
                    OutlinedTextField(
                        value = dialogState.query,
                        onValueChange = { onAction(MediaMatchAction.UpdateQuery(it)) },
                        singleLine = true,
                        placeholder = { Text("Search AniList anime...") },
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = { onAction(MediaMatchAction.Search) },
                        enabled = !dialogState.isSearching && dialogState.query.isNotBlank(),
                    ) {
                        Text("Find")
                    }
                }

                when {
                    dialogState.isSearching -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = DialogSectionGap),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                    dialogState.results.isEmpty() -> {
                        Text(
                            text = "No matching anime found on AniList.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = MatchListMaxHeight),
                            verticalArrangement = Arrangement.spacedBy(MediumGap),
                        ) {
                            items(dialogState.results, key = { it.mediaId }) { media ->
                                MediaMatchRow(
                                    media = media,
                                    isSelected = media.mediaId == activeMediaId,
                                    onClick = { onAction(MediaMatchAction.Select(media)) },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onAction(MediaMatchAction.Close) }) {
                Text("Close")
            }
        },
    )
}

@Composable
private fun MediaMatchRow(
    media: AniListMatchedMedia,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(GifCardCornerRadius),
        color = if (isSelected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(GifCardCornerRadius))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MediumGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AsyncImage(
                model = media.coverUrl,
                contentDescription = media.bestTitle,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .width(MatchCoverWidth)
                    .height(MatchCoverHeight)
                    .clip(RoundedCornerShape(CoverCornerRadius))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            )
            Spacer(modifier = Modifier.width(DialogSectionGap))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = media.bestTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val metaText = buildString {
                    append("AniList #${media.mediaId}")
                    if (media.episodes != null && media.episodes > 0) {
                        append(" · ${media.episodes} eps")
                    }
                }
                Text(
                    text = metaText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun GifPickerDialog(
    dialogState: GifPickerDialogState,
    onAction: (GifPickerAction) -> Unit,
) {
    var customGifUrl by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { onAction(GifPickerAction.Close) },
        title = { Text("Insert Anime GIF") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(MediumGap),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(SmallGap),
                ) {
                    AniListCommentsRepository.POPULAR_GIF_REACTIONS.forEach { reaction ->
                        FilterChip(
                            selected = dialogState.selectedReaction == reaction,
                            onClick = { onAction(GifPickerAction.SelectReaction(reaction)) },
                            label = { Text(reaction.replaceFirstChar { it.uppercaseChar() }) },
                        )
                    }
                }

                when {
                    dialogState.isLoading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(GifGridMaxHeight),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                    dialogState.items.isEmpty() -> {
                        Text(
                            text = "Could not load GIFs right now. You can paste a direct GIF link below.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    else -> {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(GIF_GRID_COLUMNS),
                            horizontalArrangement = Arrangement.spacedBy(MediumGap),
                            verticalArrangement = Arrangement.spacedBy(MediumGap),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = GifGridMaxHeight),
                        ) {
                            items(dialogState.items, key = { it.url }) { gif ->
                                AsyncImage(
                                    model = gif.url,
                                    contentDescription = gif.reaction,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(GIF_ASPECT_RATIO)
                                        .clip(RoundedCornerShape(GifCardCornerRadius))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .clickable { onAction(GifPickerAction.PickUrl(gif.url)) },
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SmallGap),
                ) {
                    OutlinedTextField(
                        value = customGifUrl,
                        onValueChange = { customGifUrl = it },
                        placeholder = { Text("Or paste https://...gif URL") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = {
                            val trimmed = customGifUrl.trim()
                            if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
                                onAction(GifPickerAction.PickUrl(trimmed))
                            }
                        },
                        enabled = customGifUrl.trim().let {
                            it.startsWith("https://") || it.startsWith("http://")
                        },
                    ) {
                        Text("Add")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onAction(GifPickerAction.Close) }) {
                Text("Close")
            }
        },
    )
}

@Composable
fun ImageInsertDialog(
    onDismiss: () -> Unit,
    onInsertMarkdown: (String) -> Unit,
) {
    var imageUrl by remember { mutableStateOf("") }
    var selectedWidth by remember { mutableIntStateOf(IMAGE_WIDTH_MEDIUM) }
    val validUrl = imageUrl.trim().let { it.startsWith("https://") || it.startsWith("http://") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Insert Image or GIF") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(MediumGap),
            ) {
                OutlinedTextField(
                    value = imageUrl,
                    onValueChange = { imageUrl = it },
                    label = { Text("Image URL") },
                    placeholder = { Text("https://example.com/image.png") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(SmallGap)) {
                    FilterChip(
                        selected = selectedWidth == IMAGE_WIDTH_SMALL,
                        onClick = { selectedWidth = IMAGE_WIDTH_SMALL },
                        label = { Text("Small") },
                    )
                    FilterChip(
                        selected = selectedWidth == IMAGE_WIDTH_MEDIUM,
                        onClick = { selectedWidth = IMAGE_WIDTH_MEDIUM },
                        label = { Text("Medium") },
                    )
                    FilterChip(
                        selected = selectedWidth == IMAGE_WIDTH_FULL,
                        onClick = { selectedWidth = IMAGE_WIDTH_FULL },
                        label = { Text("Full") },
                    )
                }
                if (validUrl) {
                    AsyncImage(
                        model = imageUrl.trim(),
                        contentDescription = "Image preview",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = ImagePreviewMaxHeight)
                            .clip(RoundedCornerShape(GifCardCornerRadius))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val widthArg = selectedWidth.takeIf { it > 0 }
                    onInsertMarkdown(CommentContentParser.formatImageMarkdown(imageUrl.trim(), widthArg))
                },
                enabled = validUrl,
            ) {
                Text("Insert")
            }
        },
    )
}

@Composable
fun CommunityGuidelinesDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Community Guidelines") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MediumGap)) {
                Text(
                    text = "Comments are powered directly by your AniList account and shared on AniList forums.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "• Tag spoilers using ~!spoiler text!~ so other viewers aren't spoiled.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = "• Be respectful — harassment, spam, and hate speech violate AniList rules.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = "• Default 光 Hikaru threads use the shared format: [Anime Title] | 光 Hikaru [AniList ID].",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("Got it")
            }
        },
    )
}
