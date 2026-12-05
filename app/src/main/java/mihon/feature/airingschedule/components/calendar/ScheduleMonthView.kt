package mihon.feature.airingschedule.components.calendar

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import mihon.core.designsystem.utils.isExpandedWidthWindow
import mihon.feature.airingschedule.AiringScheduleEntry
import mihon.feature.airingschedule.SchedulePreferences
import mihon.feature.airingschedule.UploadDelayTracker
import mihon.feature.airingschedule.components.BellNotifyState
import mihon.feature.airingschedule.components.ScheduleAnimeCard
import mihon.feature.airingschedule.match.ScheduleLibraryMatch
import tachiyomi.presentation.core.components.material.padding
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun ScheduleMonthView(
    entries: List<AiringScheduleEntry>,
    titleLanguage: SchedulePreferences.TitleLanguage = SchedulePreferences.TitleLanguage.USER_PREFERRED,
    sourceDelays: Map<String, Long> = emptyMap(),
    manualDelayMinutes: Long? = null,
    favoriteSourceIds: Set<String> = emptySet(),
    pinnedSources: Set<String> = emptySet(),
    libraryMatches: Map<Int, ScheduleLibraryMatch> = emptyMap(),
    resolvedDelays: Map<Int, Long> = emptyMap(),
    onceMediaIds: Set<String> = emptySet(),
    seriesMediaIds: Set<String> = emptySet(),
    onToggleAlert: (AiringScheduleEntry) -> Unit,
    onLongClickAlert: (AiringScheduleEntry) -> Unit,
    onEntryClick: (AiringScheduleEntry, String) -> Unit,
    onEntryLongClick: (AiringScheduleEntry, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val zone = remember { ZoneId.systemDefault() }
    var selectedYearMonth by remember { mutableStateOf(YearMonth.now(zone)) }
    var selectedDate by remember { mutableStateOf<LocalDate?>(LocalDate.now(zone)) }
    val listState = rememberLazyListState()

    var currentEpochSecond by remember { mutableStateOf(Instant.now().epochSecond) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            currentEpochSecond = Instant.now().epochSecond
        }
    }

    // Group entries by their delay-adjusted LocalDate so Monthly View matches Weekly View
    val entriesByDate = remember(entries, resolvedDelays, zone) {
        entries.groupBy { entry ->
            val delay = resolvedDelays[entry.mediaId]
            val adjusted = if (delay != null) UploadDelayTracker.adjustedAirTime(entry.airingAt, delay) else entry.airingAt
            Instant.ofEpochSecond(adjusted).atZone(zone).toLocalDate()
        }
    }

    val eventsByDate = remember(entriesByDate) {
        entriesByDate.mapValues { it.value.size }
    }

    val displayDates = remember(entriesByDate, selectedYearMonth, selectedDate) {
        if (selectedDate != null &&
            selectedDate?.year == selectedYearMonth.year &&
            selectedDate?.month == selectedYearMonth.month
        ) {
            listOfNotNull(selectedDate).filter { entriesByDate.containsKey(it) }
        } else {
            entriesByDate.keys
                .filter { it.year == selectedYearMonth.year && it.month == selectedYearMonth.month }
                .sorted()
        }
    }

    val calendarCard: @Composable (Modifier) -> Unit = { cardModifier ->
        Surface(
            modifier = cardModifier,
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        ) {
            Calendar(
                selectedYearMonth = selectedYearMonth,
                events = eventsByDate,
                selectedDate = selectedDate,
                setSelectedYearMonth = {
                    selectedYearMonth = it
                    selectedDate = null
                },
                onClickDay = { date ->
                    selectedDate = if (selectedDate == date) null else date
                },
                modifier = Modifier.padding(10.dp),
            )
        }
    }

    if (isExpandedWidthWindow()) {
        Row(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = MaterialTheme.padding.medium, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                calendarCard(Modifier.fillMaxWidth())
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1.2f).fillMaxHeight(),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (displayDates.isEmpty()) {
                    item(key = "empty_period") {
                        EmptyMonthPeriodCard()
                    }
                }
                displayDates.forEach { date ->
                    val dayEntries = entriesByDate[date].orEmpty().sortedBy { entry ->
                        val d = resolvedDelays[entry.mediaId]
                        if (d != null) UploadDelayTracker.adjustedAirTime(entry.airingAt, d) else entry.airingAt
                    }
                    item(key = "header_$date") {
                        MonthDateHeader(date = date, count = dayEntries.size)
                    }
                    items(
                        items = dayEntries,
                        key = { "entry_${it.scheduleId}" },
                    ) { entry ->
                        MonthScheduleItem(
                            entry = entry,
                            titleLanguage = titleLanguage,
                            sourceDelays = sourceDelays,
                            manualDelayMinutes = manualDelayMinutes,
                            favoriteSourceIds = favoriteSourceIds,
                            pinnedSources = pinnedSources,
                            libraryMatches = libraryMatches,
                            resolvedDelayMinutes = resolvedDelays[entry.mediaId],
                            onceMediaIds = onceMediaIds,
                            seriesMediaIds = seriesMediaIds,
                            currentEpochSecond = currentEpochSecond,
                            onToggleAlert = onToggleAlert,
                            onLongClickAlert = onLongClickAlert,
                            onEntryClick = onEntryClick,
                            onEntryLongClick = onEntryLongClick,
                        )
                    }
                }
            }
        }
    } else {
        LazyColumn(
            state = listState,
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            item(key = "calendar_card") {
                calendarCard(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
            if (displayDates.isEmpty()) {
                item(key = "empty_period") {
                    EmptyMonthPeriodCard()
                }
            }
            displayDates.forEach { date ->
                val dayEntries = entriesByDate[date].orEmpty().sortedBy { entry ->
                    val d = resolvedDelays[entry.mediaId]
                    if (d != null) UploadDelayTracker.adjustedAirTime(entry.airingAt, d) else entry.airingAt
                }
                item(key = "header_$date") {
                    MonthDateHeader(date = date, count = dayEntries.size)
                }
                items(
                    items = dayEntries,
                    key = { "entry_${it.scheduleId}" },
                ) { entry ->
                    MonthScheduleItem(
                        entry = entry,
                        titleLanguage = titleLanguage,
                        sourceDelays = sourceDelays,
                        manualDelayMinutes = manualDelayMinutes,
                        favoriteSourceIds = favoriteSourceIds,
                        pinnedSources = pinnedSources,
                        libraryMatches = libraryMatches,
                        resolvedDelayMinutes = resolvedDelays[entry.mediaId],
                        onceMediaIds = onceMediaIds,
                        seriesMediaIds = seriesMediaIds,
                        currentEpochSecond = currentEpochSecond,
                        onToggleAlert = onToggleAlert,
                        onLongClickAlert = onLongClickAlert,
                        onEntryClick = onEntryClick,
                        onEntryLongClick = onEntryLongClick,
                    )
                }
            }
        }
    }
}

@Composable
private fun MonthScheduleItem(
    entry: AiringScheduleEntry,
    titleLanguage: SchedulePreferences.TitleLanguage,
    sourceDelays: Map<String, Long>,
    manualDelayMinutes: Long?,
    favoriteSourceIds: Set<String>,
    pinnedSources: Set<String>,
    libraryMatches: Map<Int, ScheduleLibraryMatch>,
    resolvedDelayMinutes: Long?,
    onceMediaIds: Set<String>,
    seriesMediaIds: Set<String>,
    currentEpochSecond: Long,
    onToggleAlert: (AiringScheduleEntry) -> Unit,
    onLongClickAlert: (AiringScheduleEntry) -> Unit,
    onEntryClick: (AiringScheduleEntry, String) -> Unit,
    onEntryLongClick: (AiringScheduleEntry, String) -> Unit,
) {
    val bellState = when {
        entry.mediaId.toString() in seriesMediaIds -> BellNotifyState.SERIES
        entry.mediaId.toString() in onceMediaIds -> BellNotifyState.ONCE
        else -> BellNotifyState.NONE
    }
    val isInLibrary = libraryMatches[entry.mediaId]?.inLibrary == true
    ScheduleAnimeCard(
        entry = entry,
        titleLanguage = titleLanguage,
        sourceDelays = sourceDelays,
        manualDelayMinutes = manualDelayMinutes,
        favoriteSourceIds = favoriteSourceIds,
        pinnedSourceIds = pinnedSources,
        isInLibrary = isInLibrary,
        notifyState = bellState,
        currentTimeEpochSecond = currentEpochSecond,
        resolvedDelayMinutes = resolvedDelayMinutes,
        onSearchClick = { title -> onEntryClick(entry, title) },
        onAddToLibraryClick = { title -> onEntryClick(entry, title) },
        onLongClick = { title -> onEntryLongClick(entry, title) },
        onToggleNotifyOnce = { onToggleAlert(entry) },
        onToggleNotifySeries = { onLongClickAlert(entry) },
    )
}

@Composable
private fun EmptyMonthPeriodCard() {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
    ) {
        Text(
            text = "No airing episodes scheduled for this date",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp),
        )
    }
}

@Composable
private fun MonthDateHeader(
    date: LocalDate,
    count: Int,
    modifier: Modifier = Modifier,
) {
    val formatter = remember { DateTimeFormatter.ofPattern("EEEE, MMM d") }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            text = date.format(formatter),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
        ) {
            Text(
                text = if (count == 1) "1 episode" else "$count episodes",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}
