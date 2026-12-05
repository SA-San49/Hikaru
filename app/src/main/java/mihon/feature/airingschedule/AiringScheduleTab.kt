package mihon.feature.airingschedule

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.ViewWeek
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import cafe.adriel.voyager.navigator.tab.LocalTabNavigator
import cafe.adriel.voyager.navigator.tab.TabOptions
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.domain.ui.model.NavItem
import eu.kanade.presentation.util.Tab
import eu.kanade.tachiyomi.ui.anime.AnimeScreen
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.GlobalSearchScreen
import eu.kanade.tachiyomi.ui.more.MoreTab
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mihon.feature.airingschedule.components.BellNotifyState
import mihon.feature.airingschedule.components.ScheduleAnimeCard
import mihon.feature.airingschedule.components.ScheduleFilterSheet
import mihon.feature.airingschedule.components.calendar.ScheduleMonthView
import mihon.feature.airingschedule.match.ScheduleLibraryMatch
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import tachiyomi.presentation.core.util.collectAsState as collectAsStatePref

private val orderedDays = listOf(
    DayOfWeek.MONDAY,
    DayOfWeek.TUESDAY,
    DayOfWeek.WEDNESDAY,
    DayOfWeek.THURSDAY,
    DayOfWeek.FRIDAY,
    DayOfWeek.SATURDAY,
    DayOfWeek.SUNDAY,
)

data object AiringScheduleTab : Tab {

    override val options: TabOptions
        @Composable
        get() {
            return TabOptions(
                index = 5u,
                title = stringResource(MR.strings.label_schedule_short),
                icon = rememberVectorPainter(Icons.Outlined.DateRange),
            )
        }

    override suspend fun onReselect(navigator: Navigator) {}

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val tabNavigator = LocalTabNavigator.current
        val uiPreferences = remember { Injekt.get<UiPreferences>() }
        val bottomNavTabs by uiPreferences.bottomNavTabs().collectAsStatePref()
        val isTabInBottomBar = remember(bottomNavTabs) {
            val visibleNavItems = bottomNavTabs
                .mapNotNull { id -> NavItem.fromId(id) }
                .filter { it.tab.isEnabled() }
            visibleNavItems.any { it.tab::class == AiringScheduleTab::class }
        }
        val screenModel = rememberScreenModel { AiringScheduleScreenModel() }
        val state by screenModel.state.collectAsState()
        val scope = rememberCoroutineScope()

        // Tap: manual pick -> library match -> Global Search scoped to Schedule favorite sources.
        val onEntryClick: (AiringScheduleEntry, String) -> Unit = { entry, title ->
            scope.launch {
                when (val action = screenModel.resolveTap(entry, title)) {
                    is AiringScheduleScreenModel.ScheduleTapAction.OpenAnime ->
                        navigator.push(AnimeScreen(action.animeId))
                    is AiringScheduleScreenModel.ScheduleTapAction.GlobalSearch ->
                        navigator.push(
                            GlobalSearchScreen(
                                searchQuery = action.query,
                                scheduleBinding = action.binding,
                                preferredSourceIds = state.favoriteSourceIds,
                            ),
                        )
                }
            }
        }

        // Long-press: always re-pick the anime for this entry from Global Search.
        val onEntryLongClick: (AiringScheduleEntry, String) -> Unit = { entry, title ->
            val action = screenModel.repickAction(entry, title)
            navigator.push(
                GlobalSearchScreen(
                    searchQuery = action.query,
                    scheduleBinding = action.binding,
                    preferredSourceIds = state.favoriteSourceIds,
                ),
            )
        }

        var showFilterSheet by remember { mutableStateOf(false) }

        val todayIndex = orderedDays.indexOf(state.selectedDay).coerceAtLeast(0)
        val pagerState = rememberPagerState(initialPage = todayIndex) { orderedDays.size }

        LaunchedEffect(pagerState.currentPage) {
            screenModel.selectDay(orderedDays[pagerState.currentPage])
        }

        Scaffold(
            contentWindowInsets = WindowInsets(0),
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        if (!isTabInBottomBar) {
                            IconButton(onClick = { tabNavigator.current = MoreTab }) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                    contentDescription = stringResource(MR.strings.action_bar_up_description),
                                )
                            }
                        }
                    },
                    title = {
                        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                text = stringResource(MR.strings.label_airing_schedule),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val weekRange = buildWeekRangeLabel(state.weekStartDate, state.weekEndDate)
                            if (weekRange.isNotEmpty()) {
                                Text(
                                    text = weekRange.uppercase(Locale.getDefault()),
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        letterSpacing = 0.8.sp,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    },
                    actions = {
                        ScheduleViewToggle(
                            viewMode = state.viewMode,
                            onSelectMode = screenModel::setViewMode,
                        )
                        Spacer(modifier = Modifier.width(2.dp))
                        IconButton(onClick = { showFilterSheet = true }) {
                            Box {
                                Icon(
                                    imageVector = Icons.Outlined.FilterList,
                                    contentDescription = stringResource(MR.strings.action_filter_schedule),
                                    tint = if (state.hasActiveFilters) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                )
                                if (state.hasActiveFilters) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .offset(x = 2.dp, y = (-2).dp)
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.primary),
                                    )
                                }
                            }
                        }
                        IconButton(
                            onClick = { screenModel.loadSchedule(forceRefresh = true) },
                            enabled = !state.isLoading,
                        ) {
                            if (state.isLoading && state.allFilteredEntries.isNotEmpty()) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Outlined.Refresh,
                                    contentDescription = stringResource(MR.strings.cd_refresh_schedule),
                                )
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                )
            },
        ) { paddingValues ->
            when {
                state.isLoading && state.scheduleByDay.isEmpty() && state.allFilteredEntries.isEmpty() ->
                    LoadingScreen(modifier = Modifier.padding(paddingValues))
                state.error != null && state.scheduleByDay.isEmpty() && state.allFilteredEntries.isEmpty() ->
                    ScheduleErrorContent(
                        error = state.error!!,
                        onRetry = { screenModel.loadSchedule(forceRefresh = true) },
                        modifier = Modifier.padding(paddingValues),
                    )
                state.viewMode == SchedulePreferences.ViewMode.MONTHLY -> {
                    ScheduleMonthView(
                        entries = state.allFilteredEntries,
                        titleLanguage = state.titleLanguage,
                        sourceDelays = state.sourceDelays,
                        manualDelayMinutes = state.manualDelayMinutes,
                        favoriteSourceIds = state.favoriteSourceIds,
                        pinnedSources = state.pinnedSourceIds,
                        libraryMatches = state.libraryMatches,
                        resolvedDelays = state.resolvedDelays,
                        onceMediaIds = state.notifyOnceMediaIds,
                        seriesMediaIds = state.notifySeriesMediaIds,
                        onToggleAlert = { entry -> screenModel.toggleNotifyOnce(entry) },
                        onLongClickAlert = { entry -> screenModel.toggleNotifySeries(entry) },
                        onEntryClick = onEntryClick,
                        onEntryLongClick = onEntryLongClick,
                        modifier = Modifier.padding(paddingValues),
                    )
                }
                else -> Column(modifier = Modifier.padding(paddingValues)) {
                    ScheduleDayStrip(
                        pagerState = pagerState,
                        weekStartDate = state.weekStartDate,
                        scheduleByDay = state.scheduleByDay,
                        onDayClick = { index -> scope.launch { pagerState.animateScrollToPage(index) } },
                    )
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize(),
                    ) { pageIndex ->
                        val day = orderedDays[pageIndex]
                        val dayDate = state.weekStartDate?.plusDays(pageIndex.toLong())
                        val entries = state.scheduleByDay[day].orEmpty()
                        ScheduleDayContent(
                            day = day,
                            dayDate = dayDate,
                            entries = entries,
                            titleLanguage = state.titleLanguage,
                            sourceDelays = state.sourceDelays,
                            manualDelayMinutes = state.manualDelayMinutes,
                            favoriteSourceIds = state.favoriteSourceIds,
                            pinnedSourceIds = state.pinnedSourceIds,
                            libraryMatches = state.libraryMatches,
                            resolvedDelays = state.resolvedDelays,
                            onlyFavorites = state.onlyFavorites,
                            activeDelayLabel = state.activeDelayLabel,
                            onToggleOnlyFavorites = screenModel::setFilterOnlyFavorites,
                            onEntryClick = onEntryClick,
                            onEntryLongClick = onEntryLongClick,
                            notifyOnceMediaIds = state.notifyOnceMediaIds,
                            notifySeriesMediaIds = state.notifySeriesMediaIds,
                            onToggleNotifyOnce = { entry -> screenModel.toggleNotifyOnce(entry) },
                            onToggleNotifySeries = { entry -> screenModel.toggleNotifySeries(entry) },
                        )
                    }
                }
            }
        }

        if (showFilterSheet) {
            ScheduleFilterSheet(
                onDismissRequest = { showFilterSheet = false },
                viewMode = state.viewMode,
                onToggleViewMode = screenModel::setViewMode,
                onlyFavorites = state.onlyFavorites,
                onToggleOnlyFavorites = screenModel::setFilterOnlyFavorites,
                hideAired = state.hideAired,
                onToggleHideAired = screenModel::setFilterHideAired,
                showAdult = state.showAdult,
                onToggleShowAdult = screenModel::setFilterShowAdult,
                selectedFormats = state.selectedFormats,
                onToggleFormat = screenModel::toggleFilterFormat,
                onResetFilters = screenModel::resetFilters,
                favoriteSourcesCount = state.favoriteSourceIds.size,
            )
        }
    }
}

private fun buildWeekRangeLabel(start: LocalDate?, end: LocalDate?): String {
    if (start == null || end == null) return ""
    val fmt = DateTimeFormatter.ofPattern("MMM d")
    return "${start.format(fmt)} – ${end.format(fmt)}"
}

@Composable
private fun ScheduleViewToggle(
    viewMode: SchedulePreferences.ViewMode,
    onSelectMode: (SchedulePreferences.ViewMode) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Row(
            modifier = Modifier.padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ViewModeSegmentButton(
                icon = Icons.Outlined.ViewWeek,
                contentDescription = "Weekly view",
                selected = viewMode == SchedulePreferences.ViewMode.WEEKLY,
                onClick = { onSelectMode(SchedulePreferences.ViewMode.WEEKLY) },
            )
            ViewModeSegmentButton(
                icon = Icons.Outlined.CalendarMonth,
                contentDescription = "Monthly calendar view",
                selected = viewMode == SchedulePreferences.ViewMode.MONTHLY,
                onClick = { onSelectMode(SchedulePreferences.ViewMode.MONTHLY) },
            )
        }
    }
}

@Composable
private fun ViewModeSegmentButton(
    icon: ImageVector,
    contentDescription: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val containerColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        label = "segmentBg",
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        label = "segmentFg",
    )
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(9.dp))
            .background(containerColor)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = contentColor,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun ScheduleDayStrip(
    pagerState: PagerState,
    weekStartDate: LocalDate?,
    scheduleByDay: Map<DayOfWeek, List<AiringScheduleEntry>>,
    onDayClick: (Int) -> Unit,
) {
    val today = remember { LocalDate.now().dayOfWeek }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            orderedDays.forEachIndexed { index, day ->
                val isSelected = pagerState.currentPage == index
                val isToday = day == today
                val dayDate = weekStartDate?.plusDays(index.toLong())
                val count = scheduleByDay[day]?.size ?: 0
                val dayShort = day.getDisplayName(TextStyle.SHORT, Locale.getDefault())
                    .take(3)
                    .uppercase(Locale.getDefault())

                val tileBg by animateColorAsState(
                    targetValue = when {
                        isSelected -> MaterialTheme.colorScheme.primary
                        isToday -> MaterialTheme.colorScheme.surfaceContainerHigh
                        count > 0 -> MaterialTheme.colorScheme.surfaceContainerLow
                        else -> Color.Transparent
                    },
                    label = "dayTileBg",
                )
                val primaryTextColor by animateColorAsState(
                    targetValue = when {
                        isSelected -> MaterialTheme.colorScheme.onPrimary
                        isToday -> MaterialTheme.colorScheme.primary
                        count > 0 -> MaterialTheme.colorScheme.onSurface
                        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                    },
                    label = "dayTileFg",
                )
                val secondaryTextColor by animateColorAsState(
                    targetValue = when {
                        isSelected -> MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f)
                        isToday -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    label = "dayTileSubFg",
                )
                val border = when {
                    isSelected -> null
                    isToday -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                    count > 0 -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    else -> null
                }

                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { onDayClick(index) },
                    shape = RoundedCornerShape(14.dp),
                    color = tileBg,
                    border = border,
                ) {
                    Column(
                        modifier = Modifier.padding(vertical = 8.dp, horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = dayShort,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 10.sp,
                                letterSpacing = 0.5.sp,
                            ),
                            fontWeight = if (isSelected || isToday) FontWeight.Bold else FontWeight.Medium,
                            color = secondaryTextColor,
                            maxLines = 1,
                        )
                        Text(
                            text = dayDate?.dayOfMonth?.toString() ?: "–",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = 16.sp,
                                fontFeatureSettings = "tnum",
                            ),
                            fontWeight = if (isSelected || isToday) FontWeight.ExtraBold else FontWeight.SemiBold,
                            color = primaryTextColor,
                            maxLines = 1,
                        )
                        if (count > 0) {
                            Text(
                                text = "$count",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.sp,
                                    fontFeatureSettings = "tnum",
                                ),
                                fontWeight = FontWeight.Bold,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.9f)
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                maxLines = 1,
                            )
                        } else {
                            Spacer(modifier = Modifier.height(14.dp))
                        }
                    }
                }
            }
        }
        HorizontalDivider(
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
        )
    }
}

@Composable
private fun ScheduleDayContent(
    day: DayOfWeek,
    dayDate: LocalDate?,
    entries: List<AiringScheduleEntry>,
    titleLanguage: SchedulePreferences.TitleLanguage,
    sourceDelays: Map<String, Long>,
    manualDelayMinutes: Long?,
    favoriteSourceIds: Set<String>,
    pinnedSourceIds: Set<String>,
    libraryMatches: Map<Int, ScheduleLibraryMatch>,
    resolvedDelays: Map<Int, Long>,
    onlyFavorites: Boolean,
    activeDelayLabel: String?,
    onToggleOnlyFavorites: (Boolean) -> Unit,
    onEntryClick: (AiringScheduleEntry, String) -> Unit,
    onEntryLongClick: (AiringScheduleEntry, String) -> Unit,
    notifyOnceMediaIds: Set<String>,
    notifySeriesMediaIds: Set<String>,
    onToggleNotifyOnce: (AiringScheduleEntry) -> Unit,
    onToggleNotifySeries: (AiringScheduleEntry) -> Unit,
) {
    var currentEpochSecond by remember { mutableStateOf(Instant.now().epochSecond) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            currentEpochSecond = Instant.now().epochSecond
        }
    }

    val sortedEntries = remember(entries, resolvedDelays) {
        entries.sortedBy { entry ->
            val delayMin = resolvedDelays[entry.mediaId]
            if (delayMin != null) UploadDelayTracker.adjustedAirTime(entry.airingAt, delayMin) else entry.airingAt
        }
    }
    val (airedEntries, upcomingEntries) = remember(sortedEntries, resolvedDelays, currentEpochSecond) {
        sortedEntries.partition { entry ->
            val delayMin = resolvedDelays[entry.mediaId]
            val effectiveAirAt = if (delayMin != null) {
                UploadDelayTracker.adjustedAirTime(entry.airingAt, delayMin)
            } else {
                entry.airingAt
            }
            effectiveAirAt <= currentEpochSecond
        }
    }

    val listState = rememberLazyListState()
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "day_overview_$day") {
            ScheduleDaySummaryHeader(
                day = day,
                dayDate = dayDate,
                totalCount = sortedEntries.size,
                upcomingCount = upcomingEntries.size,
                onlyFavorites = onlyFavorites,
                activeDelayLabel = activeDelayLabel,
                onToggleOnlyFavorites = onToggleOnlyFavorites,
            )
        }

        if (sortedEntries.isEmpty()) {
            item(key = "empty_day_$day") {
                Box(modifier = Modifier.fillParentMaxHeight(0.75f).fillMaxWidth()) {
                    EmptyScreen(stringRes = MR.strings.information_no_airing_today)
                }
            }
            return@LazyColumn
        }

        val showSectionHeaders = upcomingEntries.isNotEmpty() && airedEntries.isNotEmpty()

        if (upcomingEntries.isNotEmpty()) {
            if (showSectionHeaders) {
                item(key = "section_upcoming") {
                    ScheduleSectionHeader(
                        label = "UP NEXT",
                        count = upcomingEntries.size,
                        accent = true,
                    )
                }
            }
            items(items = upcomingEntries, key = { "up_${it.scheduleId}" }) { entry ->
                ScheduleEntryRow(
                    entry = entry,
                    titleLanguage = titleLanguage,
                    sourceDelays = sourceDelays,
                    manualDelayMinutes = manualDelayMinutes,
                    favoriteSourceIds = favoriteSourceIds,
                    pinnedSourceIds = pinnedSourceIds,
                    libraryMatches = libraryMatches,
                    resolvedDelays = resolvedDelays,
                    notifyOnceMediaIds = notifyOnceMediaIds,
                    notifySeriesMediaIds = notifySeriesMediaIds,
                    currentEpochSecond = currentEpochSecond,
                    onEntryClick = onEntryClick,
                    onEntryLongClick = onEntryLongClick,
                    onToggleNotifyOnce = onToggleNotifyOnce,
                    onToggleNotifySeries = onToggleNotifySeries,
                )
            }
        }

        if (airedEntries.isNotEmpty()) {
            if (showSectionHeaders) {
                item(key = "section_aired") {
                    ScheduleSectionHeader(
                        label = "AIRED EARLIER",
                        count = airedEntries.size,
                        accent = false,
                    )
                }
            }
            items(items = airedEntries, key = { "aired_${it.scheduleId}" }) { entry ->
                ScheduleEntryRow(
                    entry = entry,
                    titleLanguage = titleLanguage,
                    sourceDelays = sourceDelays,
                    manualDelayMinutes = manualDelayMinutes,
                    favoriteSourceIds = favoriteSourceIds,
                    pinnedSourceIds = pinnedSourceIds,
                    libraryMatches = libraryMatches,
                    resolvedDelays = resolvedDelays,
                    notifyOnceMediaIds = notifyOnceMediaIds,
                    notifySeriesMediaIds = notifySeriesMediaIds,
                    currentEpochSecond = currentEpochSecond,
                    onEntryClick = onEntryClick,
                    onEntryLongClick = onEntryLongClick,
                    onToggleNotifyOnce = onToggleNotifyOnce,
                    onToggleNotifySeries = onToggleNotifySeries,
                )
            }
        }
    }
}

@Composable
private fun ScheduleDaySummaryHeader(
    day: DayOfWeek,
    dayDate: LocalDate?,
    totalCount: Int,
    upcomingCount: Int,
    onlyFavorites: Boolean,
    activeDelayLabel: String?,
    onToggleOnlyFavorites: (Boolean) -> Unit,
) {
    val dateLabel = remember(day, dayDate) {
        val dayName = day.getDisplayName(TextStyle.FULL, Locale.getDefault())
        if (dayDate != null) {
            "$dayName, ${dayDate.format(DateTimeFormatter.ofPattern("MMM d"))}"
        } else {
            dayName
        }
    }
    val subline = when {
        totalCount == 0 -> "No releases scheduled"
        upcomingCount == 0 -> "$totalCount ${if (totalCount == 1) "episode" else "episodes"} · All aired"
        upcomingCount == totalCount -> "$totalCount upcoming ${if (totalCount == 1) "episode" else "episodes"}"
        else -> "$totalCount episodes · $upcomingCount up next"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f).padding(end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = dateLabel,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subline,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (activeDelayLabel != null) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Schedule,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = activeDelayLabel,
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                        )
                    }
                }
            }

            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onToggleOnlyFavorites(!onlyFavorites) },
                shape = RoundedCornerShape(10.dp),
                color = if (onlyFavorites) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                border = if (onlyFavorites) {
                    BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
                } else {
                    BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = if (onlyFavorites) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                        contentDescription = null,
                        tint = if (onlyFavorites) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "Library",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (onlyFavorites) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun ScheduleSectionHeader(
    label: String,
    count: Int,
    accent: Boolean,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                letterSpacing = 1.sp,
                fontSize = 11.sp,
            ),
            fontWeight = FontWeight.Bold,
            color = if (accent) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Text(
            text = "$count",
            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
    }
}

@Composable
private fun ScheduleEntryRow(
    entry: AiringScheduleEntry,
    titleLanguage: SchedulePreferences.TitleLanguage,
    sourceDelays: Map<String, Long>,
    manualDelayMinutes: Long?,
    favoriteSourceIds: Set<String>,
    pinnedSourceIds: Set<String>,
    libraryMatches: Map<Int, ScheduleLibraryMatch>,
    resolvedDelays: Map<Int, Long>,
    notifyOnceMediaIds: Set<String>,
    notifySeriesMediaIds: Set<String>,
    currentEpochSecond: Long,
    onEntryClick: (AiringScheduleEntry, String) -> Unit,
    onEntryLongClick: (AiringScheduleEntry, String) -> Unit,
    onToggleNotifyOnce: (AiringScheduleEntry) -> Unit,
    onToggleNotifySeries: (AiringScheduleEntry) -> Unit,
) {
    val mediaKey = entry.mediaId.toString()
    val notifyState = when {
        mediaKey in notifySeriesMediaIds -> BellNotifyState.SERIES
        mediaKey in notifyOnceMediaIds -> BellNotifyState.ONCE
        else -> BellNotifyState.NONE
    }
    val isInLibrary = libraryMatches[entry.mediaId]?.inLibrary == true
    ScheduleAnimeCard(
        entry = entry,
        titleLanguage = titleLanguage,
        sourceDelays = sourceDelays,
        manualDelayMinutes = manualDelayMinutes,
        favoriteSourceIds = favoriteSourceIds,
        pinnedSourceIds = pinnedSourceIds,
        isInLibrary = isInLibrary,
        notifyState = notifyState,
        currentTimeEpochSecond = currentEpochSecond,
        resolvedDelayMinutes = resolvedDelays[entry.mediaId],
        onSearchClick = { title -> onEntryClick(entry, title) },
        onAddToLibraryClick = { title -> onEntryClick(entry, title) },
        onLongClick = { title -> onEntryLongClick(entry, title) },
        onToggleNotifyOnce = { onToggleNotifyOnce(entry) },
        onToggleNotifySeries = { onToggleNotifySeries(entry) },
    )
}

@Composable
private fun ScheduleErrorContent(
    error: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
            ) {
                Text(
                    text = stringResource(MR.strings.schedule_error_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(4.dp))
                FilledTonalButton(onClick = onRetry) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 6.dp).size(18.dp),
                    )
                    Text(stringResource(MR.strings.action_retry))
                }
            }
        }
    }
}
