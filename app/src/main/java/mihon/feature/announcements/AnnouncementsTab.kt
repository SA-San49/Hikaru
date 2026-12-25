package mihon.feature.announcements

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ExperimentalFoundationApi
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AdaptiveSheet
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.PullRefresh
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.plus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val SECTION_VIEW_MARK_DELAY_MS = 500L
private val SECTION_SWITCHER_CORNER = 16.dp
private val SECTION_ITEM_CORNER = 12.dp
private val STATE_ICON_SIZE = 72.dp
private val STATE_INNER_ICON_SIZE = 36.dp
private val UNREAD_DOT_SIZE = 8.dp

object AnnouncementsTab {

    @Composable
    fun Content(
        contentPadding: PaddingValues,
        screenModel: AnnouncementsScreenModel,
        snackbarHostState: SnackbarHostState? = null,
    ) {
        LaunchedEffect(screenModel) {
            screenModel.ensureLoaded()
        }

        LaunchedEffect(Unit) {
            screenModel.refreshIfAutoDue()
        }

        LaunchedEffect(screenModel, snackbarHostState) {
            if (snackbarHostState != null) {
                screenModel.snackbarMessages.collect { message ->
                    snackbarHostState.showSnackbar(message)
                }
            }
        }

        val state by screenModel.state.collectAsState()
        val appState by screenModel.appState.collectAsState()
        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()
        val pagerState = rememberPagerState(
            initialPage = screenModel.selectedSectionIndex,
            pageCount = { 2 },
        )

        LaunchedEffect(pagerState.currentPage) {
            screenModel.selectSection(pagerState.currentPage)
        }

        LaunchedEffect(pagerState.currentPage, appState.items) {
            if (pagerState.currentPage == AnnouncementsScreenModel.SECTION_APP && appState.items.isNotEmpty()) {
                delay(SECTION_VIEW_MARK_DELAY_MS)
                screenModel.markAppSectionViewed()
            }
        }

        Column(modifier = Modifier.fillMaxSize()) {
            SectionSwitcherBar(
                selectedIndex = pagerState.currentPage,
                hasUnreadApp = appState.hasUnreadBadge,
                onSelect = { target ->
                    scope.launch { pagerState.animateScrollToPage(target) }
                },
            )

            val showRefreshBar = if (pagerState.currentPage == AnnouncementsScreenModel.SECTION_APP) {
                appState.isRefreshing
            } else {
                screenModel.isRefreshing
            }
            if (showRefreshBar) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) { page ->
                if (page == AnnouncementsScreenModel.SECTION_ANIME) {
                    when (val current = state) {
                        is AnnouncementsScreenModel.State.Loading -> LoadingState(contentPadding)
                        is AnnouncementsScreenModel.State.Error -> ErrorState(
                            contentPadding = contentPadding,
                            hasCache = current.cachedEntries.isNotEmpty(),
                            onRetry = { screenModel.load(forceRefresh = true) },
                            onShowCached = { screenModel.showCachedData() },
                        )
                        is AnnouncementsScreenModel.State.Success -> SuccessState(
                            contentPadding = contentPadding,
                            state = current,
                            isRefreshing = screenModel.isRefreshing,
                            onRefresh = { screenModel.load(forceRefresh = true) },
                            onCardClick = { entry -> navigator.push(AnnouncementDetailScreen(entry)) },
                            onSelectCategory = screenModel::selectCategory,
                            onToggleSequel = { screenModel.setSequelOnly(!current.sequelOnly) },
                            onToggleLibraryRadar = { screenModel.setLibraryRadarOnly(!current.libraryRadarOnly) },
                            onOpenFilters = screenModel::openFilters,
                            onClearFilters = screenModel::clearFilters,
                            onLoadMore = { force -> screenModel.loadMoreAnnouncements(forceRecheck = force) },
                        )
                    }
                } else {
                    AppAnnouncementsSection(
                        contentPadding = contentPadding,
                        state = appState,
                        onRefresh = { screenModel.loadAppAnnouncements(forceRefresh = true) },
                        onToggleAnnouncement = screenModel::toggleAppAnnouncement,
                        onMarkAllRead = screenModel::markAllAppAnnouncementsRead,
                        onToggleReaction = screenModel::toggleAppReaction,
                        onToggleReplies = screenModel::toggleAppReplies,
                        onSubmitReply = screenModel::submitAppReply,
                        onDeleteReply = screenModel::deleteAppReply,
                        onModerateUser = screenModel::moderateAppReplyUser,
                        onRequestLogin = screenModel::requestCommentLoginNotice,
                    )
                }
            }
        }

        if (screenModel.showFiltersDialog && state is AnnouncementsScreenModel.State.Success) {
            AnnouncementsFilterSheet(
                state = state as AnnouncementsScreenModel.State.Success,
                onDismissRequest = screenModel::closeFilters,
                onSelectCategory = screenModel::selectCategory,
                onSelectSort = screenModel::setSort,
                onSelectScope = screenModel::setFetchScope,
                onSetSequelOnly = screenModel::setSequelOnly,
                onSetLibraryRadarOnly = screenModel::setLibraryRadarOnly,
                onSetIncludeAdult = screenModel::setIncludeAdult,
                onSetLockBanner = screenModel::setLockBanner,
                onSetShowCatalog = screenModel::setShowCatalog,
                onSetAutoRefresh = screenModel::setAutoRefresh,
                onSetNotifyReleaseDates = screenModel::setNotifyReleaseDates,
                onSetFullCacheLoadedTitles = screenModel::setFullCacheLoadedTitles,
                onReset = screenModel::resetFilters,
            )
        }
    }

    @Composable
    private fun SectionSwitcherBar(
        selectedIndex: Int,
        hasUnreadApp: Boolean,
        onSelect: (Int) -> Unit,
    ) {
        val colors = MaterialTheme.colorScheme
        Surface(
            shape = RoundedCornerShape(SECTION_SWITCHER_CORNER),
            color = colors.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SwitcherPill(
                    label = "Anime",
                    icon = Icons.Outlined.Movie,
                    selected = selectedIndex == AnnouncementsScreenModel.SECTION_ANIME,
                    showUnreadDot = false,
                    onClick = { onSelect(AnnouncementsScreenModel.SECTION_ANIME) },
                    modifier = Modifier.weight(1f),
                )
                SwitcherPill(
                    label = "App",
                    icon = Icons.Outlined.Campaign,
                    selected = selectedIndex == AnnouncementsScreenModel.SECTION_APP,
                    showUnreadDot = hasUnreadApp,
                    onClick = { onSelect(AnnouncementsScreenModel.SECTION_APP) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    @Composable
    private fun SwitcherPill(
        label: String,
        icon: ImageVector,
        selected: Boolean,
        showUnreadDot: Boolean,
        onClick: () -> Unit,
        modifier: Modifier = Modifier,
    ) {
        val colors = MaterialTheme.colorScheme
        val container by animateColorAsState(
            targetValue = if (selected) colors.primaryContainer else Color.Transparent,
            label = "sectionContainer",
        )
        val content by animateColorAsState(
            targetValue = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
            label = "sectionContent",
        )
        Row(
            modifier = modifier
                .clip(RoundedCornerShape(SECTION_ITEM_CORNER))
                .background(container)
                .clickable(onClick = onClick)
                .padding(vertical = 10.dp, horizontal = 12.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = content,
                maxLines = 1,
            )
            if (showUnreadDot) {
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(UNREAD_DOT_SIZE)
                        .clip(CircleShape)
                        .background(colors.error),
                )
            }
        }
    }

    // region Anime Success

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun SuccessState(
        contentPadding: PaddingValues,
        state: AnnouncementsScreenModel.State.Success,
        isRefreshing: Boolean,
        onRefresh: () -> Unit,
        onCardClick: (AnnouncementEntry) -> Unit,
        onSelectCategory: (AnnouncementCategory?) -> Unit,
        onToggleSequel: () -> Unit,
        onToggleLibraryRadar: () -> Unit,
        onOpenFilters: () -> Unit,
        onClearFilters: () -> Unit,
        onLoadMore: (Boolean) -> Unit,
    ) {
        val entries = state.filteredEntries
        val carouselSource = remember(state.allEntries, entries, state.includeAdult, state.hasContentFilters) {
            val base = if (state.hasContentFilters) entries else state.allEntries
            carouselSourceEntries(base, includeAdult = state.includeAdult)
        }
        val carousel = rememberCarouselEntries(carouselSource, enabled = true)
        val rest = remember(entries, carousel, state.libraryRadarOnly) {
            if (carousel.isEmpty() || state.libraryRadarOnly || entries.size <= CAROUSEL_MAX_ITEMS) {
                entries
            } else {
                val shown = carousel.mapTo(HashSet(carousel.size * 2)) { it.mediaId }
                entries.filter { it.mediaId !in shown }
            }
        }
        val releasingThisWeek = remember(entries) {
            val now = System.currentTimeMillis()
            entries.count { entry -> entry.exactReleaseDate?.let { it > now && it - now < WEEK_MS } == true }
        }
        val categoryCounts = remember(state.categoryCounts) { state.categoryCounts.toImmutableMap() }

        PullRefresh(
            refreshing = isRefreshing,
            enabled = true,
            onRefresh = onRefresh,
            indicatorPadding = contentPadding,
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = contentPadding + PaddingValues(bottom = 16.dp),
            ) {
                item(key = "summary", contentType = "summary") {
                    SummaryRow(
                        count = entries.size,
                        releasingThisWeek = releasingThisWeek,
                        sort = state.sort,
                        onOpenFilters = onOpenFilters,
                    )
                }
                item(key = "quick_filters", contentType = "quick_filters") {
                    QuickCategoryRow(
                        selected = state.selectedCategory,
                        counts = categoryCounts,
                        sequelSelected = state.sequelOnly,
                        sequelCount = state.sequelCount,
                        libraryRadarSelected = state.libraryRadarOnly,
                        libraryRadarCount = state.libraryMatchCount,
                        isScanningLibrary = state.isScanningLibrary,
                        onToggleSequel = onToggleSequel,
                        onToggleLibraryRadar = onToggleLibraryRadar,
                        onSelect = onSelectCategory,
                    )
                }
                if (carousel.isNotEmpty() && state.lockBanner) {
                    stickyHeader(key = "featured", contentType = "featured") {
                        FeaturedAnnouncementCarousel(
                            entries = carousel,
                            onEntryClick = onCardClick,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.background)
                                .padding(top = 4.dp, bottom = 8.dp),
                        )
                    }
                } else if (carousel.isNotEmpty()) {
                    item(key = "featured", contentType = "featured") {
                        FeaturedAnnouncementCarousel(
                            entries = carousel,
                            onEntryClick = onCardClick,
                            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                        )
                    }
                }
                if (state.showCatalog) {
                    if (entries.isEmpty()) {
                        item(key = "empty", contentType = "empty") {
                            EmptyState(
                                hasFilters = state.hasContentFilters,
                                onClearFilters = onClearFilters,
                                onRefresh = onRefresh,
                            )
                        }
                    }
                    if (rest.isNotEmpty()) {
                        item(key = "catalog_header", contentType = "section_header") {
                            SectionHeader(
                                title = "Browse all",
                                trailing = if (rest.size == 1) "1 title" else "${rest.size} titles",
                            )
                        }
                    }
                    items(
                        items = rest,
                        key = { it.mediaId },
                        contentType = { "announcement" },
                    ) { entry ->
                        AnnouncementCard(
                            entry = entry,
                            onClick = { onCardClick(entry) },
                            libraryMatch = state.libraryMatches[entry.mediaId],
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                    if (rest.isNotEmpty()) {
                        item(key = "load_more_footer", contentType = "footer") {
                            LaunchedEffect(rest.size, state.loadMoreStatus, state.hasMorePages) {
                                if (state.hasMorePages &&
                                    state.loadMoreStatus == AnnouncementsScreenModel.LoadMoreStatus.IDLE
                                ) {
                                    onLoadMore(false)
                                }
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 18.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                when (state.loadMoreStatus) {
                                    AnnouncementsScreenModel.LoadMoreStatus.LOADING -> {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(24.dp),
                                            strokeWidth = 2.5.dp,
                                        )
                                        Text(
                                            text = "Loading more titles from AniList… (${entries.size} shown)",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    AnnouncementsScreenModel.LoadMoreStatus.END_REACHED -> {
                                        Text(
                                            text = state.loadMoreMessage
                                                ?: "All ${entries.size} titles loaded — no more left from AniList.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            text = if (state.includeAdult) {
                                                "Include 18+ is ON · ${state.allEntries.size} total loaded"
                                            } else {
                                                "Include 18+ is OFF · ${entries.size} shown (${state.allEntries.size} total loaded)"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        FilledTonalButton(onClick = { onLoadMore(true) }) {
                                            Text("Check AniList again")
                                        }
                                    }
                                    AnnouncementsScreenModel.LoadMoreStatus.RATE_LIMITED,
                                    AnnouncementsScreenModel.LoadMoreStatus.ERROR,
                                    -> {
                                        Text(
                                            text = state.loadMoreMessage
                                                ?: "Couldn't load more titles from AniList.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                        FilledTonalButton(onClick = { onLoadMore(true) }) {
                                            Text("Retry")
                                        }
                                    }
                                    AnnouncementsScreenModel.LoadMoreStatus.IDLE -> {
                                        if (!state.loadMoreMessage.isNullOrBlank()) {
                                            Text(
                                                text = state.loadMoreMessage,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        if (state.hasMorePages) {
                                            TextButton(onClick = { onLoadMore(false) }) {
                                                Text("Load more from AniList (${entries.size} shown)")
                                            }
                                        }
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
    private fun QuickCategoryRow(
        selected: AnnouncementCategory?,
        counts: ImmutableMap<AnnouncementCategory, Int>,
        sequelSelected: Boolean,
        sequelCount: Int,
        libraryRadarSelected: Boolean,
        libraryRadarCount: Int,
        isScanningLibrary: Boolean,
        onToggleSequel: () -> Unit,
        onToggleLibraryRadar: () -> Unit,
        onSelect: (AnnouncementCategory?) -> Unit,
    ) {
        val categories = remember(counts, selected) {
            AnnouncementCategory.entries.filter { (counts[it] ?: 0) > 0 || it == selected }
        }
        val total = remember(counts) { counts.values.sum() }
        val radarAccent = MaterialTheme.colorScheme.tertiary
        val sequelAccent = Color(0xFFFFB300)
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp, bottom = 10.dp),
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "all") {
                CategoryChip(
                    label = "All",
                    count = total,
                    selected = selected == null && !sequelSelected && !libraryRadarSelected,
                    accent = null,
                    onClick = {
                        if (sequelSelected) onToggleSequel()
                        if (libraryRadarSelected) onToggleLibraryRadar()
                        onSelect(null)
                    },
                )
            }
            item(key = "sequel") {
                CategoryChip(
                    label = "Sequel",
                    count = sequelCount,
                    selected = sequelSelected,
                    accent = sequelAccent,
                    onClick = onToggleSequel,
                )
            }
            if (libraryRadarCount > 0 || libraryRadarSelected || isScanningLibrary) {
                item(key = "library_radar") {
                    CategoryChip(
                        label = "Library Radar",
                        count = libraryRadarCount,
                        selected = libraryRadarSelected,
                        accent = radarAccent,
                        onClick = onToggleLibraryRadar,
                    )
                }
            }
            items(categories, key = { it.name }) { category ->
                CategoryChip(
                    label = category.shortName(),
                    count = counts[category] ?: 0,
                    selected = selected == category,
                    accent = category.accent(),
                    onClick = { onSelect(if (selected == category) null else category) },
                )
            }
        }
    }

    @Composable
    private fun CategoryChip(
        label: String,
        count: Int,
        selected: Boolean,
        accent: Color?,
        onClick: () -> Unit,
    ) {
        val colors = MaterialTheme.colorScheme
        val container by animateColorAsState(
            targetValue = if (selected) colors.primary else colors.surfaceContainerHigh,
            label = "chipContainer",
        )
        val content by animateColorAsState(
            targetValue = if (selected) colors.onPrimary else colors.onSurface,
            label = "chipContent",
        )
        Surface(
            selected = selected,
            onClick = onClick,
            shape = CircleShape,
            color = container,
            contentColor = content,
        ) {
            Row(
                modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (accent != null) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(if (selected) content else accent, CircleShape),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = count.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = content,
                    maxLines = 1,
                    modifier = Modifier
                        .background(content.copy(alpha = 0.14f), CircleShape)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
        }
    }

    @Composable
    private fun SummaryRow(
        count: Int,
        releasingThisWeek: Int,
        sort: AnnouncementSort,
        onOpenFilters: () -> Unit,
    ) {
        val colors = MaterialTheme.colorScheme
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Upcoming anime",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                )
                Text(
                    text = buildString {
                        append(if (count == 1) "1 announcement" else "$count announcements")
                        if (releasingThisWeek > 0) append(" · $releasingThisWeek this week")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Surface(
                onClick = onOpenFilters,
                shape = CircleShape,
                color = colors.secondaryContainer,
                contentColor = colors.onSecondaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(start = 12.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Tune,
                        contentDescription = "Sort and filter",
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = sort.displayName(),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                    )
                }
            }
        }
    }

    @Composable
    private fun SectionHeader(title: String, trailing: String?) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            if (trailing != null) {
                Text(
                    text = trailing,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    @Composable
    private fun EmptyState(
        hasFilters: Boolean,
        onClearFilters: () -> Unit,
        onRefresh: () -> Unit,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 32.dp, vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            StateIcon(
                icon = Icons.Outlined.SearchOff,
                container = MaterialTheme.colorScheme.surfaceContainerHigh,
                content = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = if (hasFilters) "Nothing matches these filters" else "No announcements yet",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 16.dp),
            )
            Text(
                text = if (hasFilters) {
                    "Try another format or release year."
                } else {
                    "Upcoming anime seasons, movies and specials will show up here."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 6.dp),
            )
            FilledTonalButton(
                onClick = if (hasFilters) onClearFilters else onRefresh,
                modifier = Modifier.padding(top = 20.dp),
            ) {
                Text(text = if (hasFilters) "Clear filters" else "Refresh")
            }
        }
    }

    // endregion

    // region Loading / Error

    @Composable
    private fun LoadingState(contentPadding: PaddingValues) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                Text(
                    text = "Loading upcoming anime…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
        }
    }

    @Composable
    private fun ErrorState(
        contentPadding: PaddingValues,
        hasCache: Boolean,
        onRetry: () -> Unit,
        onShowCached: () -> Unit,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            StateIcon(
                icon = Icons.Outlined.CloudOff,
                container = MaterialTheme.colorScheme.errorContainer,
                content = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                text = "Couldn't load announcements",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 16.dp),
            )
            Text(
                text = "Check your connection and try again.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 6.dp),
            )
            Button(
                onClick = onRetry,
                modifier = Modifier.padding(top = 20.dp),
            ) {
                Text(text = "Try again")
            }
            if (hasCache) {
                TextButton(
                    onClick = onShowCached,
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    Text(text = "Show saved announcements")
                }
            }
        }
    }

    @Composable
    private fun StateIcon(
        icon: ImageVector,
        container: Color,
        content: Color,
    ) {
        Box(
            modifier = Modifier
                .size(STATE_ICON_SIZE)
                .background(container, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(STATE_INNER_ICON_SIZE),
            )
        }
    }

    // endregion

    // region Filter sheet

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun AnnouncementsFilterSheet(
        state: AnnouncementsScreenModel.State.Success,
        onDismissRequest: () -> Unit,
        onSelectCategory: (AnnouncementCategory?) -> Unit,
        onSelectSort: (AnnouncementSort) -> Unit,
        onSelectScope: (AnnouncementFetchScope) -> Unit,
        onSetSequelOnly: (Boolean) -> Unit,
        onSetLibraryRadarOnly: (Boolean) -> Unit,
        onSetIncludeAdult: (Boolean) -> Unit,
        onSetLockBanner: (Boolean) -> Unit,
        onSetShowCatalog: (Boolean) -> Unit,
        onSetAutoRefresh: (AnnouncementAutoRefresh) -> Unit,
        onSetNotifyReleaseDates: (Boolean) -> Unit,
        onSetFullCacheLoadedTitles: (Boolean) -> Unit,
        onReset: () -> Unit,
    ) {
        AdaptiveSheet(onDismissRequest = onDismissRequest) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(MR.strings.action_filter),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    TextButton(onClick = onReset) {
                        Text(text = stringResource(MR.strings.action_reset))
                    }
                }
                SheetSection(title = stringResource(MR.strings.action_sort)) {
                    AnnouncementSort.entries.forEach { sort ->
                        FilterChip(
                            selected = state.sort == sort,
                            onClick = { onSelectSort(sort) },
                            label = { Text(sort.displayName()) },
                        )
                    }
                }
                SheetSection(title = "Format") {
                    FilterChip(
                        selected = state.selectedCategory == null,
                        onClick = { onSelectCategory(null) },
                        label = { Text("All") },
                    )
                    AnnouncementCategory.entries.forEach { category ->
                        FilterChip(
                            selected = state.selectedCategory == category,
                            onClick = { onSelectCategory(category) },
                            label = { Text(category.displayName()) },
                            leadingIcon = {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .background(category.accent(), CircleShape),
                                )
                            },
                        )
                    }
                }
                SheetSection(title = "Announcement fetch scope") {
                    AnnouncementFetchScope.entries.forEach { scope ->
                        FilterChip(
                            selected = state.fetchScope == scope,
                            onClick = { onSelectScope(scope) },
                            label = { Text(scope.label) },
                        )
                    }
                }
                FilterSwitchRow(
                    title = "Sequel only",
                    description = "Show only upcoming sequels (${state.sequelCount})",
                    checked = state.sequelOnly,
                    onCheckedChange = onSetSequelOnly,
                )
                FilterSwitchRow(
                    title = "Library Radar",
                    description = "Show only upcoming anime related to your library (${state.libraryMatchCount})",
                    checked = state.libraryRadarOnly,
                    onCheckedChange = onSetLibraryRadarOnly,
                )
                if (state.isScanningLibrary || !state.libraryScanStatus.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (state.isScanningLibrary) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                        Text(
                            text = state.libraryScanStatus.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                FilterSwitchRow(
                    title = "Include 18+ content",
                    description = "Show adult and NSFW announcements",
                    checked = state.includeAdult,
                    onCheckedChange = onSetIncludeAdult,
                )
                FilterSwitchRow(
                    title = "Lock banner",
                    description = "Keep the Airing soon banner fixed while scrolling",
                    checked = state.lockBanner,
                    onCheckedChange = onSetLockBanner,
                )
                FilterSwitchRow(
                    title = "Show announcement catalog",
                    description = "Show or hide the announcement cards below the banner",
                    checked = state.showCatalog,
                    onCheckedChange = onSetShowCatalog,
                )
                FilterSwitchRow(
                    title = "Release date notifications",
                    description = "Notify when an upcoming anime confirms a release date during auto-refresh",
                    checked = state.notifyReleaseDates,
                    onCheckedChange = onSetNotifyReleaseDates,
                )
                FilterSwitchRow(
                    title = "Full cache loaded titles",
                    description = "Save every loaded title beyond 300/50 in compressed cache and reuse it without re-asking AniList",
                    checked = state.fullCacheLoadedTitles,
                    onCheckedChange = onSetFullCacheLoadedTitles,
                )
                val sessionOnlyCount = (state.allEntries.size - state.cachedSavedCount - state.cachedTempCount)
                    .coerceAtLeast(0)
                Text(
                    text = when {
                        state.cachedTempCount > 0 ->
                            "Cache: ${state.cachedSavedCount} saved · ${state.cachedTempCount} temp (5m)"
                        sessionOnlyCount > 0 ->
                            "Cache: ${state.cachedSavedCount} saved · $sessionOnlyCount in view (not saved)"
                        else ->
                            "Cache: ${state.cachedSavedCount} saved · no temp pages"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp, start = 4.dp, end = 4.dp),
                )
                SheetSection(title = "Auto refresh") {
                    AnnouncementAutoRefresh.entries.forEach { refresh ->
                        FilterChip(
                            selected = state.autoRefresh == refresh,
                            onClick = { onSetAutoRefresh(refresh) },
                            label = { Text(refresh.displayName()) },
                        )
                    }
                }
                AutoRefreshStatusCard(
                    autoRefresh = state.autoRefresh,
                    lastAutoRefreshAt = state.lastAutoRefreshAt,
                    lastAutoRefreshNewCount = state.lastAutoRefreshNewCount,
                    lastAutoRefreshSucceeded = state.lastAutoRefreshSucceeded,
                )
                val resultCount = state.filteredEntries.size
                Button(
                    onClick = onDismissRequest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 24.dp)
                        .height(48.dp),
                ) {
                    Text(
                        text = if (resultCount == 1) "Show 1 result" else "Show $resultCount results",
                    )
                }
            }
        }
    }

    @Composable
    private fun FilterSwitchRow(
        title: String,
        description: String,
        checked: Boolean,
        onCheckedChange: (Boolean) -> Unit,
    ) {
        Surface(
            onClick = { onCheckedChange(!checked) },
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 20.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = checked,
                    onCheckedChange = onCheckedChange,
                )
            }
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun SheetSection(
        title: String,
        content: @Composable () -> Unit,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 20.dp, bottom = 8.dp),
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            content()
        }
    }

    // endregion

    private fun AnnouncementSort.displayName(): String = when (this) {
        AnnouncementSort.AIRING_SOON -> "Airing soon"
        AnnouncementSort.LATEST_ADDED -> "Latest added"
        AnnouncementSort.POPULARITY -> "Popularity"
        AnnouncementSort.SCORE -> "Score"
        AnnouncementSort.TITLE -> "Title"
    }

    @Composable
    private fun AutoRefreshStatusCard(
        autoRefresh: AnnouncementAutoRefresh,
        lastAutoRefreshAt: Long,
        lastAutoRefreshNewCount: Int,
        lastAutoRefreshSucceeded: Boolean,
    ) {
        val lastText = remember(lastAutoRefreshAt) { formatAutoRefreshTime(lastAutoRefreshAt) }
        val statusText = when {
            autoRefresh == AnnouncementAutoRefresh.OFF ->
                "Background auto-refresh: Off • Last auto-refresh: $lastText"
            lastAutoRefreshAt <= 0L ->
                "Background auto-refresh: Scheduled (${autoRefresh.displayName()}) • Not run yet"
            !lastAutoRefreshSucceeded ->
                "Background auto-refresh: Last attempt failed • $lastText"
            lastAutoRefreshNewCount > 0 ->
                "Last auto-refresh: $lastText • Found $lastAutoRefreshNewCount new"
            else ->
                "Last auto-refresh: $lastText • Up to date (no new titles)"
        }
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp),
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
    }

    private fun formatAutoRefreshTime(epochMillis: Long): String {
        if (epochMillis <= 0L) return "never"
        return Instant.ofEpochMilli(epochMillis)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("MMM d, HH:mm"))
    }

    private fun AnnouncementAutoRefresh.displayName(): String = when (this) {
        AnnouncementAutoRefresh.OFF -> "Off"
        AnnouncementAutoRefresh.SIX_HOURS -> "6h"
        AnnouncementAutoRefresh.TWELVE_HOURS -> "12h"
        AnnouncementAutoRefresh.ONE_DAY -> "24h"
        AnnouncementAutoRefresh.TWO_DAYS -> "2d"
        AnnouncementAutoRefresh.FIVE_DAYS -> "5d"
        AnnouncementAutoRefresh.SEVEN_DAYS -> "7d"
    }
}
