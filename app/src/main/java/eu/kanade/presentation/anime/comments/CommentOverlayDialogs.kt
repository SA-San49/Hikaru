package eu.kanade.presentation.anime.comments

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Gavel
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.comments.CommentProfanityFilter
import eu.kanade.tachiyomi.data.comments.model.CommentEpisodeOption
import eu.kanade.tachiyomi.data.comments.model.CommentFilterState
import eu.kanade.tachiyomi.data.comments.model.CommentSort
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentReportReason
import eu.kanade.tachiyomi.data.comments.model.ResolvedCommentMedia
import kotlinx.collections.immutable.ImmutableList
import kotlin.coroutines.cancellation.CancellationException

// ANZ -->
private const val SEARCH_BAR_MAX_LINES = 3
private const val FILTER_BACKDROP_ALPHA = 0.62f
private const val FILTER_DIALOG_WIDTH_FRACTION = 0.92f
private val FILTER_DIALOG_MAX_WIDTH = 440.dp
private val FILTER_DIALOG_MAX_HEIGHT = 640.dp
private val FILTER_DIALOG_CORNER = 24.dp
private val FILTER_HEADER_ROW_HEIGHT = 36.dp
private val FILTER_SECTION_HEADER_HEIGHT = 32.dp
private val DIALOG_MEDIA_LIST_MAX_HEIGHT = 260.dp
private val EPISODE_LIST_HEIGHT = 128.dp
private val DIALOG_MEDIA_EMPTY_MIN_HEIGHT = 120.dp
private val DIALOG_CARD_CORNER = 12.dp
private const val DELETE_PREVIEW_MAX_LINES = 2
private val MARKDOWN_IMAGE_PREVIEW_REGEX = Regex("""!\[[^\]]*]\([^)]+\)""")
// ANZ <--

private val COMMUNITY_RULES = listOf(
    "No racism, discrimination, or hate speech.",
    "No spamming, duplicate flooding, or self-promotion.",
    "Absolutely no NSFW, explicit, or gore content.",
    "English only — no exceptions.",
    "No impersonation, harassment, or targeted abuse.",
    "No illegal content or extreme disrespect toward any fandom.",
    "Do not request or share repositories or extensions.",
    "Spoilers are allowed only inside spoiler tags (~!spoiler!~ or ||spoiler||) with a clear warning.",
    "No sexualizing or inappropriate comments about minor characters (immediate permanent ban).",
    "Maintain common decency — if it's wrong, don't post it.",
)

@Composable
fun CommentAnilistAuthCard(
    isChecking: Boolean,
    hasAnilistToken: Boolean,
    errorMessage: String?,
    onLoginOrConnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = Icons.Outlined.Lock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(36.dp),
        )
        Text(
            text = if (hasAnilistToken) "Connect to Comment Server" else "Sign in with AniList",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        )
        Text(
            text = if (hasAnilistToken) {
                "Comments are hosted on Commentum and use your AniList, MyAnimeList, or Simkl account for verified identity."
            } else {
                "Sign in with AniList, MyAnimeList, or Simkl to post, vote, report, or moderate comments."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!errorMessage.isNullOrBlank()) {
            Text(
                text = errorMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (isChecking) {
            CircularProgressIndicator(modifier = Modifier.size(28.dp))
        } else {
            Button(onClick = onLoginOrConnect) {
                Text(if (hasAnilistToken) "Connect Account" else "Sign in with AniList")
            }
        }
    }
}

@Composable
fun CommentRulesGateCard(
    onAgree: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Gavel,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = "Community Comment Rules",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            )
        }
        Text(
            text = "Violations result in comment removal or a permanent ban across Commentum.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .heightIn(max = 320.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            COMMUNITY_RULES.forEachIndexed { index, rule ->
                Text(
                    text = "${index + 1}. $rule",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        // ANZ -->
        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
        // ANZ <--
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDecline) {
                Text("Cancel")
            }
            Spacer(modifier = Modifier.size(8.dp))
            Button(onClick = onAgree) {
                Text("I Agree & Continue")
            }
        }
    }
}

// ANZ -->
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CommentFilterDialog(
    currentFilter: CommentFilterState,
    episodeOptions: ImmutableList<CommentEpisodeOption>,
    currentEpisode: Int?,
    onApply: (CommentSort, List<Int>, Boolean) -> Unit,
    onSearchQuery: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    var selectedSort by remember { mutableStateOf(currentFilter.sort) }
    val selectedEpisodes = remember {
        mutableStateListOf<Int>().apply { addAll(currentFilter.selectedEpisodes) }
    }
    var episodeQuery by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf(currentFilter.searchQuery) }
    var blurProfanity by remember { mutableStateOf(currentFilter.blurProfanity) }

    val bodyScrollState = rememberScrollState()
    val episodeListState = rememberLazyListState()

    val filteredEpisodes = remember(episodeOptions, episodeQuery) {
        val q = episodeQuery.trim()
        if (q.isEmpty()) {
            episodeOptions
        } else {
            episodeOptions.filter {
                it.episodeNumber.toString().contains(q) ||
                    it.title.contains(q, ignoreCase = true)
            }
        }
    }

    LaunchedEffect(episodeQuery) {
        if (episodeListState.firstVisibleItemIndex > 0 || episodeListState.firstVisibleItemScrollOffset > 0) {
            episodeListState.scrollToItem(0)
        }
    }

    val isCurrentEpOnly = currentEpisode != null &&
        selectedEpisodes.size == 1 &&
        selectedEpisodes.first() == currentEpisode
    val hasQueryChanges = episodeQuery.isNotEmpty() || searchQuery.isNotBlank()
    val hasChangesToReset = selectedSort != CommentSort.NEWEST ||
        selectedEpisodes.isNotEmpty() ||
        hasQueryChanges

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = FILTER_BACKDROP_ALPHA))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            )
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(FILTER_DIALOG_WIDTH_FRACTION)
                .widthIn(max = FILTER_DIALOG_MAX_WIDTH)
                .heightIn(max = FILTER_DIALOG_MAX_HEIGHT)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = RoundedCornerShape(FILTER_DIALOG_CORNER),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(FILTER_HEADER_ROW_HEIGHT),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Filter & Sort Comments",
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (hasChangesToReset) {
                        TextButton(
                            onClick = {
                                selectedSort = CommentSort.NEWEST
                                selectedEpisodes.clear()
                                episodeQuery = ""
                                searchQuery = ""
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        ) {
                            Text("Reset")
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(bodyScrollState),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Sort by",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        CommentSort.entries.forEach { sortOption ->
                            val isSelected = selectedSort == sortOption
                            FilterChip(
                                selected = isSelected,
                                onClick = { selectedSort = sortOption },
                                leadingIcon = if (isSelected) {
                                    {
                                        Icon(
                                            imageVector = Icons.Outlined.Check,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                } else {
                                    null
                                },
                                label = { Text(sortOption.filterLabel()) },
                            )
                        }
                    }

                    if (episodeOptions.isNotEmpty() || currentEpisode != null) {
                        HorizontalDivider()

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(FILTER_SECTION_HEADER_HEIGHT),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Episodes",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            if (selectedEpisodes.isNotEmpty()) {
                                TextButton(
                                    onClick = { selectedEpisodes.clear() },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                ) {
                                    Text("Clear (${selectedEpisodes.size})")
                                }
                            }
                        }

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            FilterChip(
                                selected = selectedEpisodes.isEmpty(),
                                onClick = { selectedEpisodes.clear() },
                                label = { Text("All episodes") },
                            )
                            if (currentEpisode != null) {
                                FilterChip(
                                    selected = isCurrentEpOnly,
                                    onClick = {
                                        selectedEpisodes.clear()
                                        if (!isCurrentEpOnly) {
                                            selectedEpisodes.add(currentEpisode)
                                        }
                                    },
                                    label = { Text("Current (Ep $currentEpisode)") },
                                )
                            }
                        }

                        if (episodeOptions.isNotEmpty()) {
                            OutlinedTextField(
                                value = episodeQuery,
                                onValueChange = { updated ->
                                    val hasNewline = updated.contains('\n')
                                    episodeQuery = updated.replace("\n", "")
                                    if (hasNewline) keyboardController?.hide()
                                },
                                singleLine = false,
                                minLines = 1,
                                maxLines = SEARCH_BAR_MAX_LINES,
                                placeholder = {
                                    Text(
                                        text = "Filter episode number or title",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                                trailingIcon = {
                                    if (episodeQuery.isNotEmpty()) {
                                        IconButton(onClick = { episodeQuery = "" }) {
                                            Icon(Icons.Outlined.Close, contentDescription = "Clear episode search")
                                        }
                                    }
                                },
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = { keyboardController?.hide() }),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )

                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(EPISODE_LIST_HEIGHT),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (filteredEpisodes.isEmpty()) {
                                    Text(
                                        text = "No matching episodes",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                } else {
                                    LazyColumn(
                                        state = episodeListState,
                                        modifier = Modifier.fillMaxSize(),
                                    ) {
                                        items(
                                            items = filteredEpisodes,
                                            key = { "ep_opt_${it.episodeNumber}" },
                                        ) { ep ->
                                            val checked = ep.episodeNumber in selectedEpisodes
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .clickable {
                                                        if (checked) {
                                                            selectedEpisodes.remove(ep.episodeNumber)
                                                        } else {
                                                            selectedEpisodes.add(ep.episodeNumber)
                                                        }
                                                    }
                                                    .padding(vertical = 2.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Checkbox(
                                                    checked = checked,
                                                    onCheckedChange = { isChecked ->
                                                        if (isChecked) {
                                                            if (!checked) selectedEpisodes.add(ep.episodeNumber)
                                                        } else {
                                                            selectedEpisodes.remove(ep.episodeNumber)
                                                        }
                                                    },
                                                )
                                                Text(
                                                    text = if (ep.title.isNotBlank()) {
                                                        "Ep ${ep.episodeNumber} · ${ep.title}"
                                                    } else {
                                                        "Episode ${ep.episodeNumber}"
                                                    },
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider()

                    Text(
                        text = "Search comments",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )

                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { updated ->
                            val hasNewline = updated.contains('\n')
                            searchQuery = updated.replace("\n", "")
                            if (hasNewline) keyboardController?.hide()
                        },
                        singleLine = false,
                        minLines = 1,
                        maxLines = SEARCH_BAR_MAX_LINES,
                        placeholder = {
                            Text(
                                text = "Keyword or @username",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(Icons.Outlined.Close, contentDescription = "Clear search")
                                }
                            }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { keyboardController?.hide() }),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Blur strong profanity",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Switch(
                            checked = blurProfanity,
                            onCheckedChange = { blurProfanity = it },
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Cancel")
                    }
                    Spacer(modifier = Modifier.size(8.dp))
                    Button(
                        onClick = {
                            onApply(selectedSort, selectedEpisodes.toList(), blurProfanity)
                            if (searchQuery.trim() != currentFilter.searchQuery) {
                                onSearchQuery(searchQuery.trim())
                            }
                            onDismiss()
                        },
                    ) {
                        Text("Apply")
                    }
                }
            }
        }
    }
}

private fun CommentSort.filterLabel(): String = when (this) {
    CommentSort.TOP -> "Top"
    CommentSort.NEWEST -> "Newest"
    CommentSort.OLDEST -> "Oldest"
    CommentSort.CONTROVERSIAL -> "Controversial"
}

// ANZ -->
@Composable
fun CommentMediaPickerDialog(
    initialQuery: String,
    onSearchMedia: suspend (String) -> List<ResolvedCommentMedia>,
    onSelectMedia: (ResolvedCommentMedia) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    var query by remember { mutableStateOf(initialQuery) }
    var submittedQuery by remember { mutableStateOf(initialQuery.trim()) }
    var results by remember { mutableStateOf<List<ResolvedCommentMedia>>(emptyList()) }
    var isSearching by remember { mutableStateOf(false) }
    var hasSearched by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var searchNonce by remember { mutableIntStateOf(if (initialQuery.isNotBlank()) 1 else 0) }

    val triggerSearch = {
        val trimmed = query.trim()
        if (trimmed.isNotEmpty() && !isSearching) {
            keyboardController?.hide()
            submittedQuery = trimmed
            searchNonce++
        }
    }

    LaunchedEffect(searchNonce) {
        if (searchNonce == 0 || submittedQuery.isBlank()) return@LaunchedEffect
        isSearching = true
        errorMessage = null
        runCatching { onSearchMedia(submittedQuery) }
            .onSuccess { items ->
                results = items
                hasSearched = true
            }
            .onFailure { err ->
                if (err is CancellationException) throw err
                results = emptyList()
                hasSearched = true
                errorMessage = err.message?.takeIf { it.isNotBlank() } ?: "Couldn't search AniList right now."
            }
        isSearching = false
    }

    AlertDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        title = { Text("Match AniList Entry") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { updated ->
                            if (updated.contains('\n')) {
                                query = updated.replace("\n", " ").replace("\n", "")
                                triggerSearch()
                            } else {
                                query = updated
                            }
                        },
                        singleLine = false,
                        minLines = 1,
                        maxLines = SEARCH_BAR_MAX_LINES,
                        modifier = Modifier
                            .weight(1f)
                            .animateContentSize(),
                        placeholder = {
                            Text(
                                text = "Search AniList title",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        trailingIcon = {
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { query = "" }) {
                                    Icon(Icons.Outlined.Close, contentDescription = "Clear search")
                                }
                            }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { triggerSearch() }),
                    )
                    Button(
                        enabled = !isSearching && query.isNotBlank(),
                        onClick = triggerSearch,
                    ) {
                        Text("Find")
                    }
                }
                when {
                    isSearching -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = DIALOG_MEDIA_EMPTY_MIN_HEIGHT),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(28.dp))
                                Text(
                                    text = "Searching AniList…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    errorMessage != null -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = DIALOG_MEDIA_EMPTY_MIN_HEIGHT),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = errorMessage.orEmpty(),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center,
                                )
                                Button(onClick = triggerSearch) {
                                    Icon(
                                        imageVector = Icons.Outlined.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.size(6.dp))
                                    Text("Retry")
                                }
                            }
                        }
                    }
                    !hasSearched -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = DIALOG_MEDIA_EMPTY_MIN_HEIGHT),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Enter an anime title to search AniList.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                    results.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = DIALOG_MEDIA_EMPTY_MIN_HEIGHT),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "No AniList matches found for \"$submittedQuery\".",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = "Try removing season numbers or using an alternate title.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier.heightIn(max = DIALOG_MEDIA_LIST_MAX_HEIGHT),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(results, key = { it.mediaId }) { item ->
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(DIALOG_CARD_CORNER))
                                        .clickable {
                                            onSelectMedia(item)
                                            onDismiss()
                                        },
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                ) {
                                    Column(modifier = Modifier.padding(12.dp)) {
                                        Text(
                                            text = item.title,
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val meta = listOfNotNull(
                                            item.format,
                                            item.episodes?.let { "$it eps" },
                                            "ID ${item.mediaId}",
                                        ).joinToString(" · ")
                                        Text(
                                            text = meta,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        },
    )
}

@Composable
fun CommentPreSubmitWarningDialog(
    warning: CommentProfanityFilter.PreSubmitWarning,
    onPostAnyway: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isBlocked = warning.hasRepoOrExtensionViolation
    AlertDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = if (isBlocked) Icons.Outlined.Block else Icons.Outlined.WarningAmber,
                contentDescription = null,
                tint = if (isBlocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
            )
        },
        title = {
            Text(if (isBlocked) "Blocked by Rule #7" else "Language warning")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isBlocked) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(DIALOG_CARD_CORNER),
                    ) {
                        Text(
                            text = "Mentioning or requesting extension repositories violates Community Rule #7 and cannot be posted.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                    if (warning.hasSevereProfanity) {
                        Text(
                            text = "Your draft also contains strong profanity flagged by server moderation.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    Text(
                        text = "Strong profanity may trigger an automatic ban on Commentum. " +
                            "Please review your wording before posting.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("Edit comment")
            }
        },
        dismissButton = {
            if (!isBlocked) {
                TextButton(onClick = onPostAnyway) {
                    Text("Post anyway")
                }
            }
        },
    )
}

@Composable
fun CommentDeleteDialog(
    comment: CommentItem,
    // ANZ -->
    isOwnComment: Boolean = true,
    // ANZ <--
    onConfirmDelete: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val previewText = remember(comment.content) {
        MARKDOWN_IMAGE_PREVIEW_REGEX.replace(comment.content, "[Image]")
            .replace('\n', ' ')
            .trim()
    }
    AlertDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Outlined.DeleteOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text("Delete comment?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    // ANZ -->
                    text = if (isOwnComment) {
                        "This permanently removes your comment from Commentum."
                    } else {
                        "This permanently removes @${comment.resolvedUsername}'s comment from Commentum."
                    },
                    // ANZ <--
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (previewText.isNotEmpty()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(DIALOG_CARD_CORNER),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = previewText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = DELETE_PREVIEW_MAX_LINES,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirmDelete()
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text("Delete")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
// ANZ <--

// ANZ -->
@Composable
@Suppress("LongMethod")
fun CommentWarnDialog(
    comment: CommentItem,
    onConfirmWarn: (reason: String, deleteComment: Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var reason by remember { mutableStateOf("Community guideline violation") }
    var deleteComment by remember { mutableStateOf(false) }
    AlertDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Outlined.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
            )
        },
        title = { Text("Warn @${comment.resolvedUsername}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Reason") },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { deleteComment = !deleteComment },
                ) {
                    Checkbox(
                        checked = deleteComment,
                        onCheckedChange = { deleteComment = it },
                    )
                    Text(
                        text = "Also delete this comment",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirmWarn(reason.trim().ifBlank { "Community guideline violation" }, deleteComment)
                    onDismiss()
                },
            ) {
                Text("Issue Warning")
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
@Suppress("LongMethod")
fun CommentMuteDialog(
    comment: CommentItem,
    onConfirmMute: (reason: String, durationHours: Int?, deleteComment: Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var reason by remember { mutableStateOf("Repeated rule violation") }
    var durationHoursText by remember { mutableStateOf("24") }
    var deleteComment by remember { mutableStateOf(false) }
    AlertDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Outlined.Block,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text("Mute @${comment.resolvedUsername}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Reason") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = durationHoursText,
                    onValueChange = { durationHoursText = it.filter(Char::isDigit) },
                    label = { Text("Duration in hours (blank = permanent)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { deleteComment = !deleteComment },
                ) {
                    Checkbox(
                        checked = deleteComment,
                        onCheckedChange = { deleteComment = it },
                    )
                    Text(
                        text = "Also delete this comment",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val hours = durationHoursText.toIntOrNull()?.takeIf { it > 0 }
                    onConfirmMute(reason.trim().ifBlank { "Repeated rule violation" }, hours, deleteComment)
                    onDismiss()
                },
            ) {
                Text("Mute")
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
@Suppress("LongMethod")
fun CommentBanDialog(
    comment: CommentItem,
    onConfirmBan: (reason: String, durationHours: Int?, shadowBan: Boolean, deleteAll: Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var reason by remember { mutableStateOf("Severe guideline violation") }
    var durationHoursText by remember { mutableStateOf("") }
    var shadowBan by remember { mutableStateOf(false) }
    var deleteAllComments by remember { mutableStateOf(false) }
    AlertDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Outlined.Block,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text("Ban @${comment.resolvedUsername}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Reason") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = durationHoursText,
                    onValueChange = { durationHoursText = it.filter(Char::isDigit) },
                    label = { Text("Duration in hours (blank = permanent)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { shadowBan = !shadowBan },
                ) {
                    Checkbox(checked = shadowBan, onCheckedChange = { shadowBan = it })
                    Text("Shadow ban (hide user's future posts)", style = MaterialTheme.typography.bodyMedium)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { deleteAllComments = !deleteAllComments },
                ) {
                    Checkbox(checked = deleteAllComments, onCheckedChange = { deleteAllComments = it })
                    Text("Delete all comments by user", style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val hours = durationHoursText.toIntOrNull()?.takeIf { it > 0 }
                    onConfirmBan(
                        reason.trim().ifBlank { "Severe guideline violation" },
                        hours,
                        shadowBan,
                        deleteAllComments,
                    )
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text(if (shadowBan) "Shadow Ban" else "Ban")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@Suppress("LongMethod")
fun CommentReportDialog(
    comment: CommentItem,
    onConfirmReport: (reason: CommentReportReason, notes: String?) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedReason by remember { mutableStateOf(CommentReportReason.SPAM) }
    var notes by remember { mutableStateOf("") }
    AlertDialog(
        modifier = modifier,
        onDismissRequest = onDismiss,
        title = { Text("Report @${comment.resolvedUsername}'s comment") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Select a reason for moderator review:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CommentReportReason.entries.forEach { reason ->
                        FilterChip(
                            selected = selectedReason == reason,
                            onClick = { selectedReason = reason },
                            label = { Text(reason.label) },
                        )
                    }
                }
                Text(
                    text = selectedReason.description,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("Additional notes (optional)") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirmReport(selectedReason, notes.trim().takeIf { it.isNotEmpty() })
                    onDismiss()
                },
            ) {
                Text("Submit Report")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
