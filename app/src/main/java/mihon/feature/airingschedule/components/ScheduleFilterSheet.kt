package mihon.feature.airingschedule.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.kanade.presentation.components.AdaptiveSheet
import mihon.feature.airingschedule.SchedulePreferences
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

private val ALL_FORMATS = listOf("TV", "TV_SHORT", "MOVIE", "SPECIAL", "OVA", "ONA")

private fun formatLabel(raw: String): String = when (raw) {
    "TV" -> "TV"
    "TV_SHORT" -> "TV Short"
    "MOVIE" -> "Movie"
    "SPECIAL" -> "Special"
    "OVA" -> "OVA"
    "ONA" -> "ONA"
    else -> raw
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ScheduleFilterSheet(
    onDismissRequest: () -> Unit,
    viewMode: SchedulePreferences.ViewMode = SchedulePreferences.ViewMode.WEEKLY,
    onToggleViewMode: (SchedulePreferences.ViewMode) -> Unit = {},
    onlyFavorites: Boolean,
    onToggleOnlyFavorites: (Boolean) -> Unit,
    hideAired: Boolean,
    onToggleHideAired: (Boolean) -> Unit,
    showAdult: Boolean,
    onToggleShowAdult: (Boolean) -> Unit,
    selectedFormats: Set<String>,
    onToggleFormat: (String) -> Unit,
    onResetFilters: () -> Unit,
    favoriteSourcesCount: Int = 0,
) {
    AdaptiveSheet(onDismissRequest = onDismissRequest) {
        val scrollState = rememberScrollState()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .verticalScroll(scrollState),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(MR.strings.action_filter_schedule),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                TextButton(onClick = onResetFilters) {
                    Text(text = stringResource(MR.strings.action_reset))
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            SectionOverline("LAYOUT")
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                FilterChip(
                    selected = viewMode == SchedulePreferences.ViewMode.WEEKLY,
                    onClick = { onToggleViewMode(SchedulePreferences.ViewMode.WEEKLY) },
                    label = { Text(text = "Weekly") },
                    modifier = Modifier.weight(1f),
                )
                FilterChip(
                    selected = viewMode == SchedulePreferences.ViewMode.MONTHLY,
                    onClick = { onToggleViewMode(SchedulePreferences.ViewMode.MONTHLY) },
                    label = { Text(text = "Monthly Calendar") },
                    modifier = Modifier.weight(1f),
                )
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 14.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            )

            SectionOverline("VISIBILITY")
            Spacer(modifier = Modifier.height(10.dp))

            val librarySubtitle = if (favoriteSourcesCount > 0) {
                "Scoped to $favoriteSourcesCount favorite source(s) selected in Schedule settings"
            } else {
                "Show only anime already in your library (using Browse pinned sources if any)"
            }

            FilterSwitchRow(
                title = "In Library only",
                subtitle = librarySubtitle,
                checked = onlyFavorites,
                onCheckedChange = onToggleOnlyFavorites,
            )

            Spacer(modifier = Modifier.height(10.dp))

            FilterSwitchRow(
                title = stringResource(MR.strings.pref_schedule_filter_hide_aired),
                subtitle = stringResource(MR.strings.pref_schedule_filter_hide_aired_summary),
                checked = hideAired,
                onCheckedChange = onToggleHideAired,
            )

            Spacer(modifier = Modifier.height(10.dp))

            FilterSwitchRow(
                title = stringResource(MR.strings.pref_schedule_filter_show_adult),
                subtitle = stringResource(MR.strings.pref_schedule_filter_show_adult_summary),
                checked = showAdult,
                onCheckedChange = onToggleShowAdult,
            )

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 14.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            )

            SectionOverline(stringResource(MR.strings.pref_schedule_filter_formats).uppercase())
            Spacer(modifier = Modifier.height(8.dp))

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                ALL_FORMATS.forEach { format ->
                    val isSelected = format in selectedFormats
                    FilterChip(
                        selected = isSelected,
                        onClick = { onToggleFormat(format) },
                        label = { Text(text = formatLabel(format)) },
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SectionOverline(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(
            letterSpacing = 1.sp,
            fontSize = 11.sp,
        ),
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun FilterSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = subtitle,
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
