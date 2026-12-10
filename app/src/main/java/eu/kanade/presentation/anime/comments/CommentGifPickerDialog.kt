package eu.kanade.presentation.anime.comments

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.LocalFireDepartment
import androidx.compose.material.icons.outlined.Mood
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import eu.kanade.tachiyomi.data.comments.GifAspectFilter
import eu.kanade.tachiyomi.data.comments.GifContentType
import eu.kanade.tachiyomi.data.comments.GifProviderFilter
import eu.kanade.tachiyomi.data.comments.GifSearchPage
import eu.kanade.tachiyomi.data.comments.GifSearchRequest
import eu.kanade.tachiyomi.data.comments.GifSortMode
import eu.kanade.tachiyomi.data.comments.KlipyGifItem
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tachiyomi.core.common.util.lang.withIOContext

private const val GIF_SEARCH_DEBOUNCE_MS = 320L
private const val SUGGESTION_DEBOUNCE_MS = 220L
private const val SHEET_HEIGHT_FRACTION = 0.88f
private const val BACKDROP_ALPHA = 0.62f
private const val MIN_ASPECT_RATIO = 0.65f
private const val MAX_ASPECT_RATIO = 1.95f
private const val PREFETCH_REMAINING_TILES = 6
private const val SKELETON_COUNT = 8
private const val MAX_DEVICE_GIFS = 120
private const val STICKER_TILE_PADDING_DP = 6
private const val BADGE_BG_ALPHA = 0.68f
private const val HEART_BG_ALPHA = 0.56f
private const val SKELETON_TALL_RATIO = 0.95f
private const val SKELETON_WIDE_RATIO = 1.35f
private const val DEFAULT_DEVICE_GIF_DIM = 220

private val QUICK_MOOD_TAGS = persistentListOf(
    "Anime",
    "Peak",
    "Hype",
    "Laugh",
    "Cry",
    "Shocked",
    "Fight",
    "Smug",
    "Cute",
    "Dance",
    "Clap",
    "Angry",
    "Sad",
    "Cringe",
    "Blush",
    "Facepalm",
    "Sleep",
    "Celebrate",
)

private enum class GifLibraryTab(val label: String, val icon: ImageVector) {
    TRENDING("Trending", Icons.Outlined.LocalFireDepartment),
    ANIME("Anime", Icons.Outlined.AutoAwesome),
    STICKERS("Stickers", Icons.Outlined.EmojiEmotions),
    MEMES("Memes", Icons.Outlined.Mood),
    DEVICE("Android GIFs", Icons.Outlined.PhoneAndroid),
    SAVED("Saved", Icons.Outlined.FavoriteBorder),
}

@Immutable
data class CommentGifPickerCallbacks(
    val onSearchCatalog: suspend (GifSearchRequest) -> Result<GifSearchPage>,
    val onLoadSuggestions: suspend (String) -> List<String>,
    val onSelectGif: (KlipyGifItem) -> Unit,
    val onSelectDirectUrl: (String) -> Unit,
    val onAttachDeviceUri: (Uri) -> Unit,
    val onToggleFavorite: (KlipyGifItem) -> Unit,
    val onDismiss: () -> Unit,
)

@Immutable
private data class GifFilterOptions(
    val provider: GifProviderFilter = GifProviderFilter.ALL,
    val contentType: GifContentType = GifContentType.ALL,
    val aspect: GifAspectFilter = GifAspectFilter.ANY,
    val sort: GifSortMode = GifSortMode.TRENDING,
    val safeOnly: Boolean = true,
) {
    val isCustomized: Boolean
        get() = this != DEFAULT

    companion object {
        val DEFAULT = GifFilterOptions()
    }
}

@Immutable
private data class DeviceGifEntry(
    val id: Long,
    val uri: Uri,
    val name: String,
    val width: Int,
    val height: Int,
)

@Composable
fun CommentGifPickerModal(
    animeTitle: String,
    recentGifs: ImmutableList<KlipyGifItem>,
    favoriteGifs: ImmutableList<KlipyGifItem>,
    callbacks: CommentGifPickerCallbacks,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val coroutineScope = rememberCoroutineScope()

    var activeTab by remember { mutableStateOf(GifLibraryTab.TRENDING) }
    var query by remember { mutableStateOf("") }
    var filterOptions by remember { mutableStateOf(GifFilterOptions()) }
    var showFilters by remember { mutableStateOf(false) }
    var showUrlBar by remember { mutableStateOf(false) }
    var directUrlInput by remember { mutableStateOf("") }
    var suggestions by remember { mutableStateOf<ImmutableList<String>>(persistentListOf()) }

    var gifs by remember { mutableStateOf<ImmutableList<KlipyGifItem>>(persistentListOf()) }
    var nextCursor by remember { mutableStateOf<String?>(null) }
    var currentPage by remember { mutableIntStateOf(1) }
    var hasMore by remember { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(true) }
    var isLoadingMore by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var retryNonce by remember { mutableIntStateOf(0) }

    var deviceGifs by remember { mutableStateOf<ImmutableList<DeviceGifEntry>>(persistentListOf()) }
    var isLoadingDevice by remember { mutableStateOf(false) }

    val favoriteUrls = remember(favoriteGifs) { favoriteGifs.map { it.url }.toImmutableSet() }
    val gridState = rememberLazyStaggeredGridState()

    val deviceGifLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri: Uri? ->
        if (uri != null) {
            callbacks.onAttachDeviceUri(uri)
            callbacks.onDismiss()
        }
    }

    // Fetch live autocomplete suggestions when user types
    LaunchedEffect(query) {
        val trimmed = query.trim()
        if (trimmed.length < 2) {
            suggestions = persistentListOf()
            return@LaunchedEffect
        }
        delay(SUGGESTION_DEBOUNCE_MS)
        suggestions = callbacks.onLoadSuggestions(trimmed).toImmutableList()
    }

    // Load local Android MediaStore GIFs when Device tab is opened
    LaunchedEffect(activeTab, retryNonce) {
        if (activeTab == GifLibraryTab.DEVICE) {
            isLoadingDevice = true
            deviceGifs = loadAndroidDeviceGifs(context).toImmutableList()
            isLoadingDevice = false
        }
    }

    // Primary catalog loader across KLIPY, Nekos.best, OtakuGIFs, Imgflip
    LaunchedEffect(activeTab, query, filterOptions, retryNonce) {
        if (activeTab == GifLibraryTab.DEVICE || activeTab == GifLibraryTab.SAVED) {
            isLoading = false
            return@LaunchedEffect
        }
        if (query.isNotBlank()) {
            delay(GIF_SEARCH_DEBOUNCE_MS)
        }
        isLoading = true
        isLoadingMore = false
        errorMessage = null
        currentPage = 1
        nextCursor = null
        val req = buildCatalogRequest(
            activeTab = activeTab,
            query = query,
            filter = filterOptions,
            animeTitle = animeTitle,
            page = 1,
            cursor = null,
        )
        callbacks.onSearchCatalog(req)
            .onSuccess { page ->
                gifs = page.items.toImmutableList()
                nextCursor = page.nextCursor
                hasMore = page.hasMore
                errorMessage = null
            }
            .onFailure { err ->
                gifs = persistentListOf()
                hasMore = false
                errorMessage = err.message ?: "Unable to load GIFs."
            }
        isLoading = false
    }

    // Infinite scroll prefetch
    val shouldLoadMore by remember(hasMore, isLoading, isLoadingMore, gifs.size, activeTab) {
        derivedStateOf {
            if (activeTab == GifLibraryTab.DEVICE || activeTab == GifLibraryTab.SAVED) {
                false
            } else if (!hasMore || gifs.isEmpty()) {
                false
            } else if (isLoading || isLoadingMore) {
                false
            } else {
                val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= (gifs.size - PREFETCH_REMAINING_TILES).coerceAtLeast(0)
            }
        }
    }

    LaunchedEffect(shouldLoadMore) {
        if (!shouldLoadMore) return@LaunchedEffect
        isLoadingMore = true
        val targetPage = currentPage + 1
        val req = buildCatalogRequest(
            activeTab = activeTab,
            query = query,
            filter = filterOptions,
            animeTitle = animeTitle,
            page = targetPage,
            cursor = nextCursor,
        )
        callbacks.onSearchCatalog(req)
            .onSuccess { page ->
                val seen = gifs.map { it.url }.toHashSet()
                val appended = page.items.filter { seen.add(it.url) }
                if (appended.isNotEmpty()) {
                    gifs = (gifs + appended).toImmutableList()
                    currentPage = targetPage
                    nextCursor = page.nextCursor
                    hasMore = page.hasMore
                } else {
                    hasMore = false
                }
            }
            .onFailure {
                hasMore = false
            }
        isLoadingMore = false
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = BACKDROP_ALPHA))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = callbacks.onDismiss,
            )
            .statusBarsPadding()
            .imePadding(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 640.dp)
                .fillMaxHeight(SHEET_HEIGHT_FRACTION)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 4.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding(),
            ) {
                // Drag handle
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp, bottom = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 40.dp, height = 4.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.36f)),
                    )
                }

                GifPickerHeaderRow(
                    showFilters = showFilters,
                    hasActiveFilters = filterOptions.isCustomized,
                    showUrlBar = showUrlBar,
                    onToggleFilters = { showFilters = !showFilters },
                    onToggleUrlBar = { showUrlBar = !showUrlBar },
                    onDismiss = callbacks.onDismiss,
                )

                // Modern search input
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    placeholder = { Text("Search GIFs, anime, stickers, memes...") },
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Outlined.Close, contentDescription = "Clear search")
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboardController?.hide() }),
                    shape = RoundedCornerShape(28.dp),
                )

                // Optional direct GIF URL paste bar
                AnimatedVisibility(
                    visible = showUrlBar,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    DirectGifUrlBar(
                        value = directUrlInput,
                        onValueChange = { directUrlInput = it },
                        onAttach = {
                            val trimmed = directUrlInput.trim()
                            if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
                                callbacks.onSelectDirectUrl(trimmed)
                                callbacks.onDismiss()
                            }
                        },
                    )
                }

                // Live autocomplete suggestion chips
                AnimatedVisibility(visible = suggestions.isNotEmpty()) {
                    LazyRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(suggestions, key = { "sug_$it" }) { suggestion ->
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                                modifier = Modifier.clickable {
                                    query = suggestion
                                    keyboardController?.hide()
                                },
                            ) {
                                Text(
                                    text = suggestion,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Library Mode Tabs
                GifLibraryTabsRow(
                    activeTab = activeTab,
                    onSelectTab = { tab ->
                        activeTab = tab
                        coroutineScope.launch { gridState.scrollToItem(0) }
                    },
                )

                // Expandable Advanced Filters Panel
                AnimatedVisibility(
                    visible = showFilters && activeTab != GifLibraryTab.DEVICE && activeTab != GifLibraryTab.SAVED,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    AdvancedGifFilterPanel(
                        options = filterOptions,
                        onOptionsChange = { filterOptions = it },
                    )
                }

                // Quick Reaction & Mood Chips (for online catalog tabs)
                if (activeTab != GifLibraryTab.DEVICE && activeTab != GifLibraryTab.SAVED) {
                    QuickMoodChipsRow(
                        animeTitle = animeTitle,
                        activeQuery = query,
                        onSelectTag = { tag ->
                            query = if (query.equals(tag, ignoreCase = true)) "" else tag
                            keyboardController?.hide()
                        },
                    )
                }

                HorizontalDivider(
                    modifier = Modifier.padding(top = 6.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )

                // Main Content Area
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    when (activeTab) {
                        GifLibraryTab.DEVICE -> DeviceGifsPane(
                            deviceGifs = deviceGifs,
                            query = query,
                            isLoading = isLoadingDevice,
                            onPickFromAndroidSystem = { deviceGifLauncher.launch("image/gif") },
                            onSelectDeviceGif = { entry ->
                                callbacks.onAttachDeviceUri(entry.uri)
                                callbacks.onDismiss()
                            },
                        )

                        GifLibraryTab.SAVED -> SavedGifsPane(
                            favoriteGifs = favoriteGifs,
                            recentGifs = recentGifs,
                            query = query,
                            favoriteUrls = favoriteUrls,
                            onSelectGif = { item ->
                                callbacks.onSelectGif(item)
                                callbacks.onDismiss()
                            },
                            onToggleFavorite = callbacks.onToggleFavorite,
                        )

                        else -> CatalogGifsPane(
                            gifs = gifs,
                            gridState = gridState,
                            isLoading = isLoading,
                            isLoadingMore = isLoadingMore,
                            errorMessage = errorMessage,
                            favoriteUrls = favoriteUrls,
                            onRetry = { retryNonce++ },
                            onSelectGif = { item ->
                                callbacks.onSelectGif(item)
                                callbacks.onDismiss()
                            },
                            onToggleFavorite = callbacks.onToggleFavorite,
                        )
                    }
                }

                // Multi-provider footer
                Text(
                    text = "KLIPY · Nekos.best · OtakuGIFs · Imgflip · Android GIFs",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun GifPickerHeaderRow(
    showFilters: Boolean,
    hasActiveFilters: Boolean,
    showUrlBar: Boolean,
    onToggleFilters: () -> Unit,
    onToggleUrlBar: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "GIFs & Stickers",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            )
            Text(
                text = "Multi-provider library & Android GIFs",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onToggleUrlBar) {
                Icon(
                    imageVector = Icons.Outlined.Link,
                    contentDescription = "Paste GIF URL",
                    tint = if (showUrlBar) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Box {
                IconButton(onClick = onToggleFilters) {
                    Icon(
                        imageVector = Icons.Outlined.Tune,
                        contentDescription = "Advanced GIF filters",
                        tint = if (showFilters || hasActiveFilters) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                if (hasActiveFilters) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 10.dp, end = 10.dp)
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary),
                    )
                }
            }
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "Close GIF picker",
                )
            }
        }
    }
}

@Composable
private fun DirectGifUrlBar(
    value: String,
    onValueChange: (String) -> Unit,
    onAttach: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            placeholder = { Text("https://... direct GIF or WebP link") },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.weight(1f),
        )
        Button(
            onClick = onAttach,
            enabled = value.trim().startsWith("https://") || value.trim().startsWith("http://"),
        ) {
            Text("Use")
        }
    }
}

@Composable
private fun GifLibraryTabsRow(
    activeTab: GifLibraryTab,
    onSelectTab: (GifLibraryTab) -> Unit,
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(GifLibraryTab.entries, key = { it.name }) { tab ->
            val selected = tab == activeTab
            FilterChip(
                selected = selected,
                onClick = { onSelectTab(tab) },
                leadingIcon = {
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                label = { Text(tab.label, style = MaterialTheme.typography.labelMedium) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
            )
        }
    }
}

@Composable
private fun QuickMoodChipsRow(
    animeTitle: String,
    activeQuery: String,
    onSelectTag: (String) -> Unit,
) {
    val tags = remember(animeTitle) {
        val cleanTitle = animeTitle.trim()
        if (cleanTitle.isNotEmpty()) {
            (listOf(cleanTitle) + QUICK_MOOD_TAGS).distinctBy { it.lowercase() }.toImmutableList()
        } else {
            QUICK_MOOD_TAGS
        }
    }
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(tags, key = { "mood_$it" }) { tag ->
            val selected = activeQuery.equals(tag, ignoreCase = true)
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                modifier = Modifier.clickable { onSelectTag(tag) },
            ) {
                Text(
                    text = tag,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .widthIn(max = 140.dp)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun AdvancedGifFilterPanel(
    options: GifFilterOptions,
    onOptionsChange: (GifFilterOptions) -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Advanced GIF Filters",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (options.isCustomized) {
                    TextButton(
                        onClick = { onOptionsChange(GifFilterOptions()) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text("Reset")
                    }
                }
            }

            FilterChipStrip(
                title = "Source",
                items = GifProviderFilter.entries.toImmutableList(),
                selected = options.provider,
                labelOf = { it.label },
                onSelect = { onOptionsChange(options.copy(provider = it)) },
            )
            FilterChipStrip(
                title = "Format",
                items = GifContentType.entries.toImmutableList(),
                selected = options.contentType,
                labelOf = { it.label },
                onSelect = { onOptionsChange(options.copy(contentType = it)) },
            )
            FilterChipStrip(
                title = "Shape",
                items = GifAspectFilter.entries.toImmutableList(),
                selected = options.aspect,
                labelOf = { it.label },
                onSelect = { onOptionsChange(options.copy(aspect = it)) },
            )
            FilterChipStrip(
                title = "Sort",
                items = GifSortMode.entries.toImmutableList(),
                selected = options.sort,
                labelOf = { it.label },
                onSelect = { onOptionsChange(options.copy(sort = it)) },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Strict SFW filter",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Switch(
                    checked = options.safeOnly,
                    onCheckedChange = { onOptionsChange(options.copy(safeOnly = it)) },
                )
            }
        }
    }
}

@Composable
private fun <T> FilterChipStrip(
    title: String,
    items: ImmutableList<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.widthIn(min = 48.dp),
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(items) { item ->
                val isSelected = item == selected
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier.clickable { onSelect(item) },
                ) {
                    Text(
                        text = labelOf(item),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun CatalogGifsPane(
    gifs: ImmutableList<KlipyGifItem>,
    gridState: LazyStaggeredGridState,
    isLoading: Boolean,
    isLoadingMore: Boolean,
    errorMessage: String?,
    favoriteUrls: ImmutableSet<String>,
    onRetry: () -> Unit,
    onSelectGif: (KlipyGifItem) -> Unit,
    onToggleFavorite: (KlipyGifItem) -> Unit,
) {
    when {
        isLoading && gifs.isEmpty() -> {
            GifGridSkeleton()
        }
        errorMessage != null && gifs.isEmpty() -> {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(24.dp),
            ) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Button(onClick = onRetry) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text("Retry", modifier = Modifier.padding(start = 6.dp))
                }
            }
        }
        gifs.isEmpty() -> {
            Text(
                text = "No GIFs found. Try another keyword or switch provider.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(24.dp),
            )
        }
        else -> {
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Adaptive(minSize = 148.dp),
                state = gridState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalItemSpacing = 8.dp,
            ) {
                items(gifs, key = { it.id }) { item ->
                    GifMasonryTile(
                        item = item,
                        isFavorite = item.url in favoriteUrls,
                        onSelect = { onSelectGif(item) },
                        onToggleFavorite = { onToggleFavorite(item) },
                    )
                }
                if (isLoadingMore) {
                    item(span = StaggeredGridItemSpan.FullLine, key = "gif_loading_more") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceGifsPane(
    deviceGifs: ImmutableList<DeviceGifEntry>,
    query: String,
    isLoading: Boolean,
    onPickFromAndroidSystem: () -> Unit,
    onSelectDeviceGif: (DeviceGifEntry) -> Unit,
) {
    val filtered = remember(deviceGifs, query) {
        val q = query.trim()
        if (q.isEmpty()) deviceGifs else deviceGifs.filter { it.name.contains(q, ignoreCase = true) }.toImmutableList()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = "Every Android GIF Supported",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Text(
                        text = "Browse local GIFs or insert directly from Gboard / Samsung Keyboard.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                    )
                }
                OutlinedButton(onClick = onPickFromAndroidSystem) {
                    Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text("Browse", modifier = Modifier.padding(start = 6.dp))
                }
            }
        }

        when {
            isLoading -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            filtered.isEmpty() -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(16.dp),
                ) {
                    Text(
                        text = "No GIF files found in MediaStore.\nTap Browse to pick any GIF from your phone.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Button(onClick = onPickFromAndroidSystem) {
                        Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Pick GIF from Android Files", modifier = Modifier.padding(start = 6.dp))
                    }
                }
            }
            else -> LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Adaptive(minSize = 148.dp),
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalItemSpacing = 8.dp,
            ) {
                items(filtered, key = { "dev_${it.id}" }) { entry ->
                    val ratio = (entry.width.toFloat() / entry.height.coerceAtLeast(1).toFloat())
                        .coerceIn(MIN_ASPECT_RATIO, MAX_ASPECT_RATIO)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(ratio)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                            .clickable { onSelectDeviceGif(entry) },
                    ) {
                        AsyncImage(
                            model = entry.uri,
                            contentDescription = entry.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                        SourceBadgePill(
                            label = "Device",
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(6.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SavedGifsPane(
    favoriteGifs: ImmutableList<KlipyGifItem>,
    recentGifs: ImmutableList<KlipyGifItem>,
    query: String,
    favoriteUrls: ImmutableSet<String>,
    onSelectGif: (KlipyGifItem) -> Unit,
    onToggleFavorite: (KlipyGifItem) -> Unit,
) {
    val trimmed = query.trim()
    val filteredFavorites = remember(favoriteGifs, trimmed) {
        if (trimmed.isEmpty()) {
            favoriteGifs
        } else {
            favoriteGifs.filter {
                it.title.contains(trimmed, ignoreCase = true) || it.source.contains(trimmed, ignoreCase = true)
            }.toImmutableList()
        }
    }
    val filteredRecents = remember(recentGifs, trimmed) {
        if (trimmed.isEmpty()) {
            recentGifs
        } else {
            recentGifs.filter {
                it.title.contains(trimmed, ignoreCase = true) || it.source.contains(trimmed, ignoreCase = true)
            }.toImmutableList()
        }
    }

    if (filteredFavorites.isEmpty() && filteredRecents.isEmpty()) {
        Text(
            text = "No saved or recent GIFs yet.\nTap the heart on any GIF to save it here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(24.dp),
        )
        return
    }

    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Adaptive(minSize = 148.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalItemSpacing = 8.dp,
    ) {
        if (filteredFavorites.isNotEmpty()) {
            item(span = StaggeredGridItemSpan.FullLine, key = "saved_fav_header") {
                Text(
                    text = "Favorites (${filteredFavorites.size})",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            items(filteredFavorites, key = { "fav_${it.url}" }) { item ->
                GifMasonryTile(
                    item = item,
                    isFavorite = true,
                    onSelect = { onSelectGif(item) },
                    onToggleFavorite = { onToggleFavorite(item) },
                )
            }
        }
        if (filteredRecents.isNotEmpty()) {
            item(span = StaggeredGridItemSpan.FullLine, key = "saved_rec_header") {
                Text(
                    text = "Recently Used (${filteredRecents.size})",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                )
            }
            items(filteredRecents, key = { "rec_${it.url}" }) { item ->
                GifMasonryTile(
                    item = item,
                    isFavorite = item.url in favoriteUrls,
                    onSelect = { onSelectGif(item) },
                    onToggleFavorite = { onToggleFavorite(item) },
                )
            }
        }
    }
}

@Composable
private fun GifMasonryTile(
    item: KlipyGifItem,
    isFavorite: Boolean,
    onSelect: () -> Unit,
    onToggleFavorite: () -> Unit,
) {
    val context = LocalContext.current
    val aspectRatio = remember(item.width, item.height) {
        (item.width.toFloat() / item.height.coerceAtLeast(1).toFloat())
            .coerceIn(MIN_ASPECT_RATIO, MAX_ASPECT_RATIO)
    }
    val imageRequest = remember(item.previewUrl) {
        ImageRequest.Builder(context)
            .data(item.previewUrl)
            .crossfade(true)
            .build()
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(aspectRatio)
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (item.isSticker) {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
            )
            .border(
                width = 0.5.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onSelect),
    ) {
        AsyncImage(
            model = imageRequest,
            contentDescription = item.title.ifBlank { "GIF" },
            contentScale = if (item.isSticker) ContentScale.Fit else ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .padding(if (item.isSticker) STICKER_TILE_PADDING_DP.dp else 0.dp),
        )

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(32.dp)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color.Black.copy(alpha = 0.45f)),
                    ),
                ),
        )

        SourceBadgePill(
            label = item.source,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(6.dp),
        )

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp)
                .size(28.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = HEART_BG_ALPHA))
                .clickable(onClick = onToggleFavorite),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isFavorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                contentDescription = if (isFavorite) "Remove favorite GIF" else "Save favorite GIF",
                tint = if (isFavorite) MaterialTheme.colorScheme.error else Color.White,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun SourceBadgePill(
    label: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = BADGE_BG_ALPHA))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            maxLines = 1,
        )
    }
}

@Composable
private fun GifGridSkeleton() {
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Adaptive(minSize = 148.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalItemSpacing = 8.dp,
        userScrollEnabled = false,
    ) {
        items(SKELETON_COUNT, key = { "gif_skel_$it" }) { idx ->
            val ratio = if (idx % 2 == 0) SKELETON_WIDE_RATIO else SKELETON_TALL_RATIO
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(ratio)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)),
            )
        }
    }
}

private fun buildCatalogRequest(
    activeTab: GifLibraryTab,
    query: String,
    filter: GifFilterOptions,
    animeTitle: String,
    page: Int,
    cursor: String?,
): GifSearchRequest {
    val trimmed = query.trim()
    val effectiveContentType = when (activeTab) {
        GifLibraryTab.STICKERS -> GifContentType.STICKERS
        GifLibraryTab.MEMES -> GifContentType.MEMES
        GifLibraryTab.ANIME -> if (filter.contentType == GifContentType.ALL) GifContentType.GIFS else filter.contentType
        else -> filter.contentType
    }
    val effectiveQuery = when {
        trimmed.isNotEmpty() -> trimmed
        activeTab == GifLibraryTab.ANIME -> animeTitle.trim().ifBlank { "anime" }
        else -> ""
    }
    return GifSearchRequest(
        query = effectiveQuery,
        provider = filter.provider,
        contentType = effectiveContentType,
        aspectFilter = filter.aspect,
        sortMode = filter.sort,
        safeOnly = filter.safeOnly,
        page = page,
        cursor = cursor,
        animeHint = if (activeTab == GifLibraryTab.ANIME) animeTitle else "",
    )
}

private suspend fun loadAndroidDeviceGifs(context: Context): List<DeviceGifEntry> = withIOContext {
    runCatching {
        val result = ArrayList<DeviceGifEntry>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
        )
        val selection = "${MediaStore.Images.Media.MIME_TYPE} = ?"
        val selectionArgs = arrayOf("image/gif")
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            sortOrder,
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val wCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
            val hCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
            while (cursor.moveToNext() && result.size < MAX_DEVICE_GIFS) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol).orEmpty()
                val width = cursor.getInt(wCol).takeIf { it > 0 } ?: DEFAULT_DEVICE_GIF_DIM
                val height = cursor.getInt(hCol).takeIf { it > 0 } ?: DEFAULT_DEVICE_GIF_DIM
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                result.add(DeviceGifEntry(id = id, uri = uri, name = name, width = width, height = height))
            }
        }
        result
    }.getOrDefault(emptyList())
}
