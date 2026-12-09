package mihon.feature.anilistcomments.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Gavel
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay
import mihon.feature.anilistcomments.AniListCommentsSessionStore
import mihon.feature.anilistcomments.AniListCommentsStateHolder
import mihon.feature.anilistcomments.AniListCommentsUiState
import mihon.feature.anilistcomments.AniListForumThread
import mihon.feature.anilistcomments.CommentEpisodeOption
import mihon.feature.anilistcomments.CommentItemAction
import mihon.feature.anilistcomments.ComposerAction
import mihon.feature.anilistcomments.DiscoveryAction
import mihon.feature.anilistcomments.GifPickerAction
import mihon.feature.anilistcomments.ThreadDiscoveryMode
import mihon.feature.anilistcomments.ThreadDiscoveryState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

private val SheetHorizontalPadding = 16.dp
private val SmallGap = 6.dp
private val MediumGap = 8.dp
private val LargeGap = 12.dp
private val SectionGap = 16.dp
private val EntryPillCorner = 12.dp
private val ThreadCardCorner = 12.dp
private val BadgeCorner = 6.dp
private val LockIconSize = 42.dp
private val SmallIconSize = 16.dp
private val ChipIconSize = 16.dp
private val BorderThin = 1.dp
private const val DIVIDER_ALPHA = 0.25f
private const val BORDER_ALPHA = 0.45f
private const val SHEET_HEIGHT_FRACTION = 0.92f
private const val LOCKED_HEIGHT_FRACTION = 0.56f
private const val STATUS_NOTICE_DURATION_MS = 4800L
private const val ACTIVE_FILTER_GOLD_HEX = 0xFFE5B84BL

private data class SheetUiCallbacks(
    val onToggleInlineSearch: () -> Unit,
    val onOpenFilter: () -> Unit,
    val onOpenGuidelines: () -> Unit,
    val onOpenImage: () -> Unit,
    val onDismiss: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AniListCommentsSheet(
    animeId: Long,
    animeTitle: String,
    trackedAniListId: Int?,
    currentEpisodeNumber: Int?,
    episodes: ImmutableList<CommentEpisodeOption>,
    onSignInClick: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sessionStore = remember { Injekt.get<AniListCommentsSessionStore>() }
    val stateHolder = remember(animeId) {
        sessionStore.getOrCreate(
            animeId = animeId,
            animeTitle = animeTitle,
            trackedAniListId = trackedAniListId,
            currentEpisodeNumber = currentEpisodeNumber,
        )
    }
    LaunchedEffect(trackedAniListId, currentEpisodeNumber) {
        stateHolder.updateScreenContext(
            newTrackedAniListId = trackedAniListId,
            newEpisodeNumber = currentEpisodeNumber,
        )
    }

    val uiState by stateHolder.state.collectAsState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var showFilterDialog by remember { mutableStateOf(false) }
    var showGuidelinesDialog by remember { mutableStateOf(false) }
    var showImageDialog by remember { mutableStateOf(false) }
    var showInlineSearch by remember { mutableStateOf(false) }

    LaunchedEffect(uiState.statusNotice) {
        if (uiState.statusNotice != null) {
            delay(STATUS_NOTICE_DURATION_MS)
            stateHolder.clearStatusNotice()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier,
    ) {
        if (!uiState.isLoggedIn) {
            LockedAniListCommentsContent(
                onSignInClick = onSignInClick,
                onDismiss = onDismiss,
            )
        } else {
            val callbacks = SheetUiCallbacks(
                onToggleInlineSearch = {
                    showInlineSearch = !showInlineSearch
                    if (!showInlineSearch) stateHolder.updateInlineSearch("")
                },
                onOpenFilter = { showFilterDialog = true },
                onOpenGuidelines = { showGuidelinesDialog = true },
                onOpenImage = { showImageDialog = true },
                onDismiss = onDismiss,
            )
            UnlockedAniListCommentsContent(
                uiState = uiState,
                animeTitle = animeTitle,
                episodes = episodes,
                showInlineSearch = showInlineSearch,
                callbacks = callbacks,
                stateHolder = stateHolder,
            )
        }
    }

    if (showFilterDialog) {
        FilterSortCommentsDialog(
            initialFilter = uiState.filter,
            episodes = episodes,
            onDismiss = { showFilterDialog = false },
            onApply = { updated ->
                showFilterDialog = false
                stateHolder.applyFilter(updated)
            },
        )
    }

    if (uiState.gifPicker.isOpen) {
        GifPickerDialog(
            dialogState = uiState.gifPicker,
            onAction = stateHolder::onGifPickerAction,
        )
    }

    if (showImageDialog) {
        ImageInsertDialog(
            onDismiss = { showImageDialog = false },
            onInsertMarkdown = { snippet ->
                showImageDialog = false
                stateHolder.onComposerAction(ComposerAction.AppendSnippet(snippet))
            },
        )
    }

    if (showGuidelinesDialog) {
        CommunityGuidelinesDialog(onDismiss = { showGuidelinesDialog = false })
    }
}

@Composable
private fun LockedAniListCommentsContent(
    onSignInClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight(LOCKED_HEIGHT_FRACTION)
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = SheetHorizontalPadding, vertical = SmallGap),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Comments",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            IconButton(onClick = onDismiss) {
                Icon(imageVector = Icons.Outlined.Close, contentDescription = "Close")
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = SectionGap),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.Lock,
                contentDescription = null,
                modifier = Modifier.size(LockIconSize),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(LargeGap))
            Text(
                text = "Sign in with AniList",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(SmallGap))
            Text(
                text = "Hikaru Comments requires an AniList account to view, vote, and post comments.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(SectionGap))
            Button(onClick = onSignInClick) {
                Text(text = "Sign in with AniList")
            }
        }
    }
}

@Composable
private fun UnlockedAniListCommentsContent(
    uiState: AniListCommentsUiState,
    animeTitle: String,
    episodes: ImmutableList<CommentEpisodeOption>,
    showInlineSearch: Boolean,
    callbacks: SheetUiCallbacks,
    stateHolder: AniListCommentsStateHolder,
) {
    val mentionCandidates = remember(uiState.comments.rawComments) {
        buildList {
            uiState.comments.rawComments.forEach { comment ->
                add(comment.author.name)
                comment.childComments.forEach { reply -> add(reply.author.name) }
            }
        }.distinct().toImmutableList()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight(SHEET_HEIGHT_FRACTION)
            .imePadding()
            .navigationBarsPadding(),
    ) {
        CommentsSheetHeader(
            commentCount = uiState.comments.totalCount,
            hasActiveFilter = uiState.filter.hasActiveFilterOrCustomSort,
            showInlineSearch = showInlineSearch,
            onOpenFilter = callbacks.onOpenFilter,
            onToggleSearch = callbacks.onToggleInlineSearch,
            onOpenGuidelines = callbacks.onOpenGuidelines,
            onDismiss = callbacks.onDismiss,
        )

        AnimatedVisibility(visible = showInlineSearch) {
            OutlinedTextField(
                value = uiState.filter.searchQuery,
                onValueChange = stateHolder::updateInlineSearch,
                placeholder = { Text("Search comments or @users...") },
                singleLine = true,
                trailingIcon = {
                    if (uiState.filter.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { stateHolder.updateInlineSearch("") }) {
                            Icon(imageVector = Icons.Outlined.Close, contentDescription = "Clear search")
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SheetHorizontalPadding, vertical = SmallGap),
            )
        }

        DiscoveryModeRow(
            activeMode = uiState.discovery.mode,
            onSelectMode = { mode -> stateHolder.onDiscoveryAction(DiscoveryAction.SelectMode(mode)) },
        )

        ReadOnlyEntryBar(
            discovery = uiState.discovery,
            fallbackTitle = animeTitle,
            onToggleThreadPicker = {
                stateHolder.onDiscoveryAction(DiscoveryAction.TogglePicker(!uiState.discovery.showThreadPicker))
            },
        )

        AnimatedVisibility(visible = uiState.statusNotice != null) {
            uiState.statusNotice?.let { notice ->
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(BadgeCorner),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = SheetHorizontalPadding, vertical = SmallGap),
                ) {
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = LargeGap, vertical = SmallGap),
                    )
                }
            }
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = DIVIDER_ALPHA),
            modifier = Modifier.padding(top = SmallGap),
        )

        Box(modifier = Modifier.weight(1f)) {
            if (uiState.discovery.showThreadPicker && uiState.discovery.mode != ThreadDiscoveryMode.HIKARU) {
                ThreadPickerPane(
                    discovery = uiState.discovery,
                    errorMessage = uiState.errorMessage,
                    onDiscoveryAction = stateHolder::onDiscoveryAction,
                )
            } else {
                CommentsListPane(
                    uiState = uiState,
                    onCommentAction = stateHolder::onCommentAction,
                    onLoadMore = stateHolder::loadMoreComments,
                    onRetry = { stateHolder.onDiscoveryAction(DiscoveryAction.Refresh) },
                    onBrowseFamous = {
                        stateHolder.onDiscoveryAction(
                            DiscoveryAction.SelectMode(ThreadDiscoveryMode.FAMOUS_DISCUSSIONS),
                        )
                    },
                )
            }
        }

        val activeThread = uiState.discovery.activeThread
        val canLazyStartHikaru = uiState.discovery.mode == ThreadDiscoveryMode.HIKARU &&
            activeThread == null &&
            uiState.discovery.matchedMedia != null &&
            !uiState.discovery.isLoadingThreads

        if (!uiState.discovery.showThreadPicker && (activeThread != null || canLazyStartHikaru)) {
            if (activeThread != null && activeThread.stats.isLocked) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "This AniList thread is locked for new replies.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(LargeGap),
                    )
                }
            } else {
                CommentComposerBar(
                    viewer = uiState.viewer,
                    composer = uiState.composer,
                    mentionCandidates = mentionCandidates,
                    episodes = episodes,
                    onComposerAction = stateHolder::onComposerAction,
                    onOpenImageDialog = callbacks.onOpenImage,
                    onOpenGifPicker = {
                        stateHolder.onGifPickerAction(GifPickerAction.Open)
                    },
                    isStartingNewThread = canLazyStartHikaru,
                )
            }
        }
    }
}

@Composable
private fun CommentsSheetHeader(
    commentCount: Int,
    hasActiveFilter: Boolean,
    showInlineSearch: Boolean,
    onOpenFilter: () -> Unit,
    onToggleSearch: () -> Unit,
    onOpenGuidelines: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = SheetHorizontalPadding, end = SmallGap, top = SmallGap, bottom = SmallGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Comments",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.width(MediumGap))
        Text(
            text = commentCount.toString(),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.weight(1f))
        IconButton(onClick = onOpenFilter) {
            Icon(
                imageVector = Icons.Outlined.FilterList,
                contentDescription = "Filter and sort",
                tint = if (hasActiveFilter) {
                    Color(ACTIVE_FILTER_GOLD_HEX)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        IconButton(onClick = onToggleSearch) {
            Icon(
                imageVector = Icons.Outlined.Search,
                contentDescription = "Search comments",
                tint = if (showInlineSearch) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        IconButton(onClick = onOpenGuidelines) {
            Icon(
                imageVector = Icons.Outlined.Gavel,
                contentDescription = "Community guidelines",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onDismiss) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = "Close comments",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DiscoveryModeRow(
    activeMode: ThreadDiscoveryMode,
    onSelectMode: (ThreadDiscoveryMode) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SheetHorizontalPadding),
        horizontalArrangement = Arrangement.spacedBy(MediumGap),
    ) {
        FilterChip(
            selected = activeMode == ThreadDiscoveryMode.HIKARU,
            onClick = { onSelectMode(ThreadDiscoveryMode.HIKARU) },
            label = { Text("光 Hikaru") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Outlined.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(ChipIconSize),
                )
            },
        )
        FilterChip(
            selected = activeMode == ThreadDiscoveryMode.FAMOUS_DISCUSSIONS,
            onClick = { onSelectMode(ThreadDiscoveryMode.FAMOUS_DISCUSSIONS) },
            label = { Text("Famous") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Outlined.Forum,
                    contentDescription = null,
                    modifier = Modifier.size(ChipIconSize),
                )
            },
        )
        FilterChip(
            selected = activeMode == ThreadDiscoveryMode.GLOBAL_SEARCH,
            onClick = { onSelectMode(ThreadDiscoveryMode.GLOBAL_SEARCH) },
            label = { Text("Global") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Outlined.Public,
                    contentDescription = null,
                    modifier = Modifier.size(ChipIconSize),
                )
            },
        )
    }
}

@Composable
private fun ReadOnlyEntryBar(
    discovery: ThreadDiscoveryState,
    fallbackTitle: String,
    onToggleThreadPicker: () -> Unit,
) {
    val label = when {
        discovery.mode == ThreadDiscoveryMode.GLOBAL_SEARCH &&
            discovery.activeThread != null &&
            !discovery.showThreadPicker -> discovery.activeThread.title
        discovery.mode == ThreadDiscoveryMode.FAMOUS_DISCUSSIONS &&
            discovery.activeThread != null &&
            !discovery.showThreadPicker -> discovery.activeThread.title
        else -> discovery.matchedMedia?.bestTitle ?: fallbackTitle
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SheetHorizontalPadding, vertical = SmallGap),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MediumGap),
    ) {
        Surface(
            shape = RoundedCornerShape(EntryPillCorner),
            border = BorderStroke(
                BorderThin,
                MaterialTheme.colorScheme.outline.copy(alpha = BORDER_ALPHA),
            ),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = LargeGap, vertical = MediumGap),
            )
        }

        if (discovery.mode != ThreadDiscoveryMode.HIKARU && !discovery.showThreadPicker) {
            OutlinedButton(
                onClick = onToggleThreadPicker,
                contentPadding = PaddingValues(horizontal = LargeGap, vertical = SmallGap),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.List,
                    contentDescription = null,
                    modifier = Modifier.size(SmallIconSize),
                )
                Spacer(modifier = Modifier.width(SmallGap))
                Text(text = "Threads")
            }
        }
    }
}

@Composable
private fun ThreadPickerPane(
    discovery: ThreadDiscoveryState,
    errorMessage: String?,
    onDiscoveryAction: (DiscoveryAction) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (discovery.mode == ThreadDiscoveryMode.GLOBAL_SEARCH) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SheetHorizontalPadding, vertical = MediumGap),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MediumGap),
            ) {
                OutlinedTextField(
                    value = discovery.globalQuery,
                    onValueChange = { onDiscoveryAction(DiscoveryAction.UpdateGlobalQuery(it)) },
                    placeholder = { Text("Search AniList forum threads...") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = { onDiscoveryAction(DiscoveryAction.SubmitGlobalSearch) },
                    enabled = !discovery.isLoadingThreads,
                ) {
                    Text("Search")
                }
            }
        }

        when {
            discovery.isLoadingThreads -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
            errorMessage != null -> {
                CommentsEmptyOrError(
                    message = errorMessage,
                    actionLabel = "Retry",
                    onAction = { onDiscoveryAction(DiscoveryAction.Refresh) },
                )
            }
            discovery.threads.isEmpty() -> {
                val emptyText = if (discovery.mode == ThreadDiscoveryMode.FAMOUS_DISCUSSIONS) {
                    "No AniList discussions found for this anime yet. Switch to 光 Hikaru to start one!"
                } else {
                    "No AniList threads matched your search."
                }
                CommentsEmptyOrError(message = emptyText, actionLabel = null, onAction = {})
            }
            else -> {
                LazyColumn(
                    contentPadding = PaddingValues(SheetHorizontalPadding),
                    verticalArrangement = Arrangement.spacedBy(MediumGap),
                ) {
                    items(discovery.threads, key = { it.id }) { thread ->
                        ThreadListItemCard(
                            thread = thread,
                            isActive = thread.id == discovery.activeThread?.id,
                            onClick = { onDiscoveryAction(DiscoveryAction.OpenThread(thread)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ThreadListItemCard(
    thread: AniListForumThread,
    isActive: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(ThreadCardCorner),
        color = if (isActive) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(ThreadCardCorner))
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(LargeGap),
            verticalArrangement = Arrangement.spacedBy(SmallGap),
        ) {
            Text(
                text = thread.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LargeGap),
            ) {
                Text(
                    text = "@${thread.author.name}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SmallGap),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Forum,
                        contentDescription = null,
                        modifier = Modifier.size(SmallIconSize),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = thread.stats.replyCount.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SmallGap),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Visibility,
                        contentDescription = null,
                        modifier = Modifier.size(SmallIconSize),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = thread.stats.viewCount.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun CommentsListPane(
    uiState: AniListCommentsUiState,
    onCommentAction: (CommentItemAction) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onBrowseFamous: () -> Unit,
) {
    when {
        uiState.comments.isLoading || uiState.discovery.isLoadingThreads -> {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
        }
        uiState.errorMessage != null -> {
            CommentsEmptyOrError(
                message = uiState.errorMessage,
                actionLabel = "Retry",
                onAction = onRetry,
            )
        }
        uiState.discovery.activeThread == null && uiState.discovery.mode == ThreadDiscoveryMode.HIKARU -> {
            CommentsEmptyOrError(
                message = "No 光 Hikaru discussion yet.\nSend the first comment below to start the shared thread, " +
                    "or browse existing Famous anime threads.",
                actionLabel = "Browse Famous Threads",
                onAction = onBrowseFamous,
            )
        }
        uiState.comments.visibleComments.isEmpty() -> {
            val emptyMessage = if (uiState.filter.hasActiveFilterOrCustomSort) {
                "No comments match the active filter or search."
            } else {
                "No comments yet. Be the first to post in this thread!"
            }
            CommentsEmptyOrError(
                message = emptyMessage,
                actionLabel = null,
                onAction = onRetry,
            )
        }
        else -> {
            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                items(uiState.comments.visibleComments, key = { it.id }) { comment ->
                    CommentItemCard(
                        comment = comment,
                        viewerId = uiState.viewer?.id,
                        blurProfanity = uiState.filter.blurProfanity,
                        onAction = onCommentAction,
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = DIVIDER_ALPHA),
                    )
                }
                if (uiState.comments.hasMore) {
                    item(key = "load_more") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(LargeGap),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (uiState.comments.isLoadingMore) {
                                CircularProgressIndicator()
                            } else {
                                TextButton(onClick = onLoadMore) {
                                    Text("Load more comments")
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
private fun CommentsEmptyOrError(
    message: String,
    actionLabel: String?,
    onAction: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight()
            .padding(SectionGap),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (actionLabel != null) {
            Spacer(modifier = Modifier.height(LargeGap))
            OutlinedButton(onClick = onAction) {
                val icon = if (actionLabel == "Retry") Icons.Outlined.Refresh else Icons.Outlined.Forum
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(SmallIconSize),
                )
                Spacer(modifier = Modifier.width(SmallGap))
                Text(actionLabel)
            }
        }
    }
}
