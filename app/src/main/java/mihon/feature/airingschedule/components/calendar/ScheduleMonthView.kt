package mihon.feature.airingschedule.components.calendar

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
import androidx.compose.material3.Badge
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import mihon.feature.airingschedule.components.BellNotifyState
import mihon.feature.airingschedule.components.ScheduleAnimeCard
import mihon.feature.airingschedule.components.SchedulePosterOptions
import mihon.feature.airingschedule.match.ScheduleLibraryMatch
import tachiyomi.presentation.core.components.material.padding
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun ScheduleMonthView(
    selectedYearMonth: YearMonth,
    onSelectYearMonth: (YearMonth) -> Unit,
    entries: List<AiringScheduleEntry>,
    isLoading: Boolean = false,
    error: String? = null,
    onRetry: () -> Unit = {},
    titleLanguage: SchedulePreferences.TitleLanguage = SchedulePreferences.TitleLanguage.USER_PREFERRED,
    customDelayMinutes: Long? = null,
    posterOptions: SchedulePosterOptions = SchedulePosterOptions(),
    libraryMatches: Map<Int, ScheduleLibraryMatch> = emptyMap(),
    onceMediaIds: Set<String> = emptySet(),
    seriesMediaIds: Set<String> = emptySet(),
    onToggleAlert: (AiringScheduleEntry) -> Unit,
    onLongClickAlert: (AiringScheduleEntry) -> Unit,
    onEntryClick: (AiringScheduleEntry, String) -> Unit,
    onEntryLongClick: (AiringScheduleEntry, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val zone = remember { ZoneId.systemDefault() }
    val today = remember(zone) { LocalDate.now(zone) }
    var selectedDate by remember { mutableStateOf<LocalDate?>(today) }
    val listState = rememberLazyListState()

    var currentEpochSecond by remember { mutableStateOf(Instant.now().epochSecond) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            currentEpochSecond = Instant.now().epochSecond
        }
    }

    val entriesByDate = remember(entries, customDelayMinutes, zone) {
        entries.groupBy { entry ->
            val adjustedAirAt = customDelayMinutes?.let {
                SchedulePreferences.adjustedAirTime(entry.airingAt, it)
            } ?: entry.airingAt
            Instant.ofEpochSecond(adjustedAirAt).atZone(zone).toLocalDate()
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

    if (isExpandedWidthWindow()) {
        Row(
            modifier = modifier.fillMaxSize().padding(horizontal = MaterialTheme.padding.medium),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight(),
            ) {
                Calendar(
                    selectedYearMonth = selectedYearMonth,
                    events = eventsByDate,
                    selectedDate = selectedDate,
                    setSelectedYearMonth = { nextMonth ->
                        onSelectYearMonth(nextMonth)
                        selectedDate = if (nextMonth == YearMonth.from(today)) today else null
                    },
                    onClickDay = { date ->
                        selectedDate = if (selectedDate == date) null else date
                    },
                )
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1.2f).fillMaxHeight(),
                contentPadding = PaddingValues(vertical = MaterialTheme.padding.small),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (isLoading && entries.isEmpty()) {
                    item(key = "month_loading") {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                } else if (error != null && entries.isEmpty()) {
                    item(key = "month_error") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = error,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = onRetry) {
                                Text("Retry")
                            }
                        }
                    }
                } else if (displayDates.isEmpty()) {
                    item(key = "month_empty") {
                        Text(
                            text = "No airing episodes scheduled for this period",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
                displayDates.forEach { date ->
                    val dayEntries = entriesByDate[date].orEmpty().sortedBy { it.airingAt }
                    item(key = "header_${date}") {
                        MonthDateHeader(date = date, count = dayEntries.size)
                    }
                    items(
                        items = dayEntries,
                        key = { "entry_${it.scheduleId}" },
                    ) { entry ->
                        val bellState = when {
                            entry.mediaId.toString() in seriesMediaIds -> BellNotifyState.SERIES
                            entry.mediaId.toString() in onceMediaIds -> BellNotifyState.ONCE
                            else -> BellNotifyState.NONE
                        }
                        val isInLibrary = libraryMatches[entry.mediaId]?.inLibrary == true
                        ScheduleAnimeCard(
                            entry = entry,
                            titleLanguage = titleLanguage,
                            customDelayMinutes = customDelayMinutes,
                            posterOptions = posterOptions,
                            isInLibrary = isInLibrary,
                            notifyState = bellState,
                            currentTimeEpochSecond = currentEpochSecond,
                            onSearchClick = { onEntryClick(entry, it) },
                            onAddToLibraryClick = { onEntryClick(entry, it) },
                            onLongClick = { onEntryLongClick(entry, it) },
                            onToggleNotifyOnce = { onToggleAlert(entry) },
                            onToggleNotifySeries = { onLongClickAlert(entry) },
                        )
                    }
                }
            }
        }
    } else {
        LazyColumn(
            state = listState,
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 80.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "calendar_header_widget") {
                Calendar(
                    selectedYearMonth = selectedYearMonth,
                    events = eventsByDate,
                    selectedDate = selectedDate,
                    setSelectedYearMonth = { nextMonth ->
                        onSelectYearMonth(nextMonth)
                        selectedDate = if (nextMonth == YearMonth.from(today)) today else null
                    },
                    onClickDay = { date ->
                        selectedDate = if (selectedDate == date) null else date
                    },
                )
            }

            if (isLoading && entries.isEmpty()) {
                item(key = "month_loading") {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            } else if (error != null && entries.isEmpty()) {
                item(key = "month_error") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onRetry) {
                            Text("Retry")
                        }
                    }
                }
            } else if (displayDates.isEmpty()) {
                item(key = "month_empty") {
                    Text(
                        text = "No airing episodes scheduled for this date",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            displayDates.forEach { date ->
                val dayEntries = entriesByDate[date].orEmpty().sortedBy { it.airingAt }
                item(key = "header_${date}") {
                    MonthDateHeader(date = date, count = dayEntries.size)
                }
                items(
                    items = dayEntries,
                    key = { "entry_${it.scheduleId}" },
                ) { entry ->
                    val bellState = when {
                        entry.mediaId.toString() in seriesMediaIds -> BellNotifyState.SERIES
                        entry.mediaId.toString() in onceMediaIds -> BellNotifyState.ONCE
                        else -> BellNotifyState.NONE
                    }
                    val isInLibrary = libraryMatches[entry.mediaId]?.inLibrary == true
                    ScheduleAnimeCard(
                        entry = entry,
                        titleLanguage = titleLanguage,
                        customDelayMinutes = customDelayMinutes,
                        posterOptions = posterOptions,
                        isInLibrary = isInLibrary,
                        notifyState = bellState,
                        currentTimeEpochSecond = currentEpochSecond,
                        onSearchClick = { onEntryClick(entry, it) },
                        onAddToLibraryClick = { onEntryClick(entry, it) },
                        onLongClick = { onEntryLongClick(entry, it) },
                        onToggleNotifyOnce = { onToggleAlert(entry) },
                        onToggleNotifySeries = { onLongClickAlert(entry) },
                    )
                }
            }
        }
    }
}

@Composable
private fun MonthDateHeader(
    date: LocalDate,
    count: Int,
    modifier: Modifier = Modifier,
) {
    val formatter = remember { DateTimeFormatter.ofPattern("EEEE, MMMM d") }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = MaterialTheme.padding.medium, vertical = 6.dp),
    ) {
        Text(
            text = date.format(formatter),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Badge(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ) {
            Text("$count")
        }
    }
}
