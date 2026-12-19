package mihon.feature.announcements

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.LocalFireDepartment
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material.icons.outlined.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.animation.animateContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.track.BaseTracker
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private val WIDGET_CARD_CORNER = 16.dp
private val SMALL_TILE_CORNER = 12.dp
private val REC_CARD_WIDTH = 124.dp
private val REC_POSTER_HEIGHT = 172.dp
private val HYPE_BAR_HEIGHT = 8.dp
private val TRACKER_ICON_BOX = 34.dp
private const val MAX_VISIBLE_RANKINGS = 3
private const val STATUS_MIN_FRACTION = 0.04f
private const val HYPE_PROGRESS_ALPHA = 0.14f
private const val BORDER_ALPHA = 0.25f
private const val MILLIS_PER_SECOND = 1000L

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DetailHighlightBadgesRow(
    rankings: ImmutableList<AnnouncementRanking>,
    hashtag: String?,
    isLicensed: Boolean?,
    trending: Int?,
    modifier: Modifier = Modifier,
) {
    val visibleRankings = remember(rankings) {
        rankings.filter { !it.type.equals("RATED", ignoreCase = true) }.take(MAX_VISIBLE_RANKINGS)
    }
    val hasHashtag = !hashtag.isNullOrBlank()
    val hasTrending = trending != null && trending > 0
    val hasLicensed = isLicensed == true
    if (visibleRankings.isEmpty() && !hasHashtag && !hasTrending && !hasLicensed) return

    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        visibleRankings.forEach { ranking ->
            val period = listOfNotNull(
                ranking.season?.lowercase()?.replaceFirstChar { it.uppercase() },
                ranking.year?.toString(),
            ).joinToString(" ")
            val suffix = when {
                ranking.allTime -> "all-time"
                period.isNotBlank() -> period
                else -> ranking.context
            }
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.tertiaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "#${ranking.rank} Popular $suffix".trim(),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
            }
        }
        if (hasTrending) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.LocalFireDepartment,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Trending ${formatCompactNumber(trending)}",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
        }
        if (hasLicensed) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Verified,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Licensed",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        if (hasHashtag) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Tag,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = hashtag.trim(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun CommunityHypeCard(
    distribution: ImmutableList<AnnouncementStatusStat>,
    modifier: Modifier = Modifier,
) {
    val nonZero = remember(distribution) { distribution.filter { it.amount > 0 } }
    val total = remember(nonZero) { nonZero.sumOf { it.amount } }
    if (total <= 0) return

    val planning = nonZero.firstOrNull { it.status == "PLANNING" }?.amount ?: 0
    val current = nonZero.firstOrNull { it.status == "CURRENT" }?.amount ?: 0
    val completed = nonZero.firstOrNull { it.status == "COMPLETED" }?.amount ?: 0
    val other = (total - planning - current - completed).coerceAtLeast(0)

    val segments = buildList {
        if (planning > 0) add(Triple("Planning", planning, MaterialTheme.colorScheme.primary))
        if (current > 0) add(Triple("Watching", current, MaterialTheme.colorScheme.tertiary))
        if (completed > 0) add(Triple("Completed", completed, MaterialTheme.colorScheme.secondary))
        if (other > 0) add(Triple("Other", other, MaterialTheme.colorScheme.outline))
    }
    if (segments.isEmpty()) return

    Surface(
        shape = RoundedCornerShape(WIDGET_CARD_CORNER),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Community Interest",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "${formatCompactNumber(total)} lists",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium,
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(HYPE_BAR_HEIGHT)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = HYPE_PROGRESS_ALPHA)),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                segments.forEach { (_, count, color) ->
                    val weight = (count.toFloat() / total.toFloat()).coerceAtLeast(STATUS_MIN_FRACTION)
                    Box(
                        modifier = Modifier
                            .weight(weight)
                            .height(HYPE_BAR_HEIGHT)
                            .background(color),
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                segments.forEach { (label, count, color) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(color),
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = "$label · ${formatCompactNumber(count)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

private const val COLLAPSED_EPISODE_LIMIT = 6

@Composable
internal fun UpcomingAiringScheduleCard(
    nodes: ImmutableList<AnnouncementAiringNode>,
    modifier: Modifier = Modifier,
) {
    if (nodes.isEmpty()) return
    val formatter = remember {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    }
    var expanded by remember(nodes) { mutableStateOf(false) }
    val canExpand = nodes.size > COLLAPSED_EPISODE_LIMIT
    val visibleNodes = if (expanded || !canExpand) nodes else nodes.take(COLLAPSED_EPISODE_LIMIT)

    Surface(
        shape = RoundedCornerShape(WIDGET_CARD_CORNER),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            visibleNodes.forEach { node ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Outlined.CalendarMonth,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Episode ${node.episode}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text = formatter.format(Date(node.airingAt * MILLIS_PER_SECOND)),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (canExpand) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { expanded = !expanded }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = if (expanded) {
                            "Show fewer episodes"
                        } else {
                            "Show all ${nodes.size} upcoming episodes"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = if (expanded) {
                            Icons.Outlined.KeyboardArrowUp
                        } else {
                            Icons.Outlined.KeyboardArrowDown
                        },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun RecommendationsRow(
    recommendations: ImmutableList<AnnouncementRecommendation>,
    onRecommendationClick: (AnnouncementRecommendation) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (recommendations.isEmpty()) return

    LazyRow(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(recommendations, key = { it.mediaId }) { rec ->
            val placeholder = rec.coverColor.parseHexColor()
                ?: MaterialTheme.colorScheme.surfaceContainerHigh
            Column(
                modifier = Modifier
                    .width(REC_CARD_WIDTH)
                    .clip(RoundedCornerShape(SMALL_TILE_CORNER))
                    .clickable { onRecommendationClick(rec) }
                    .padding(bottom = 4.dp),
            ) {
                AnnouncementCover(
                    url = rec.coverImageUrl,
                    contentDescription = rec.title,
                    placeholder = placeholder,
                    shape = RoundedCornerShape(SMALL_TILE_CORNER),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(REC_POSTER_HEIGHT),
                )
                Text(
                    text = rec.title,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp),
                )
                rec.format?.let { fmt ->
                    Text(
                        text = AnnouncementTextBuilder.formatLabel(fmt),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun WatchlistAndTrackerDialog(
    entry: AnnouncementEntry,
    isWatchlisted: Boolean,
    loggedInTrackers: ImmutableList<BaseTracker>,
    syncHelper: AnnouncementTrackerSyncHelper,
    onToggleAppWatchlist: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var watchlistEnabled by remember(isWatchlisted) { mutableStateOf(isWatchlisted) }
    var selectedIds by remember(loggedInTrackers) {
        mutableStateOf(loggedInTrackers.map { it.id }.toSet())
    }
    var isSyncing by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<Map<Long, AnnouncementTrackerSyncHelper.SyncItemResult>>(emptyMap()) }
    val allSelected = selectedIds.size == loggedInTrackers.size && loggedInTrackers.isNotEmpty()

    AlertDialog(
        onDismissRequest = { if (!isSyncing) onDismiss() },
        title = {
            Text(
                text = "Watchlist & Trackers",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(SMALL_TILE_CORNER),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = BORDER_ALPHA)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !isSyncing) {
                                watchlistEnabled = !watchlistEnabled
                                onToggleAppWatchlist(watchlistEnabled)
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Notifications,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 10.dp),
                        ) {
                            Text(
                                text = "Release date alert",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Notify in Hikaru when exact air date drops",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = watchlistEnabled,
                            onCheckedChange = { checked ->
                                watchlistEnabled = checked
                                onToggleAppWatchlist(checked)
                            },
                            enabled = !isSyncing,
                        )
                    }
                }

                if (loggedInTrackers.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Add to tracker as Plan to Watch",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (loggedInTrackers.size > 1) {
                            TextButton(
                                enabled = !isSyncing,
                                onClick = {
                                    selectedIds = if (allSelected) {
                                        emptySet()
                                    } else {
                                        loggedInTrackers.map { it.id }.toSet()
                                    }
                                },
                            ) {
                                Text(if (allSelected) "Clear all" else "Select all")
                            }
                        }
                    }

                    loggedInTrackers.forEach { tracker ->
                        val checked = tracker.id in selectedIds
                        val syncResult = results[tracker.id]
                        TrackerRowItem(
                            tracker = tracker,
                            checked = checked,
                            enabled = !isSyncing,
                            result = syncResult,
                            onToggle = {
                                selectedIds = if (checked) {
                                    selectedIds - tracker.id
                                } else {
                                    selectedIds + tracker.id
                                }
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !isSyncing && (selectedIds.isNotEmpty() || results.isEmpty()),
                onClick = {
                    if (selectedIds.isEmpty()) {
                        onDismiss()
                        return@Button
                    }
                    isSyncing = true
                    scope.launch {
                        if (!watchlistEnabled) {
                            watchlistEnabled = true
                            onToggleAppWatchlist(true)
                        }
                        val syncResults = syncHelper.addToTrackers(entry, selectedIds)
                        results = syncResults.associateBy { it.trackerId }
                        isSyncing = false
                    }
                },
            ) {
                if (isSyncing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Adding…")
                } else {
                    Text(
                        when {
                            results.isNotEmpty() -> "Sync again"
                            selectedIds.size > 1 -> "Add to ${selectedIds.size} trackers"
                            else -> "Add to tracker"
                        },
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                enabled = !isSyncing,
                onClick = onDismiss,
            ) {
                Text(if (results.isNotEmpty()) "Done" else "Close")
            }
        },
    )
}

@Composable
private fun TrackerRowItem(
    tracker: BaseTracker,
    checked: Boolean,
    enabled: Boolean,
    result: AnnouncementTrackerSyncHelper.SyncItemResult?,
    onToggle: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(SMALL_TILE_CORNER),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onToggle),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(TRACKER_ICON_BOX)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(tracker.getLogoColor())),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(tracker.getLogo()),
                    contentDescription = tracker.name,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 10.dp),
            ) {
                Text(
                    text = tracker.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (result != null) {
                    val statusColor = when (result.status) {
                        AnnouncementTrackerSyncHelper.SyncStatus.ADDED -> MaterialTheme.colorScheme.primary
                        AnnouncementTrackerSyncHelper.SyncStatus.NOT_FOUND,
                        AnnouncementTrackerSyncHelper.SyncStatus.FAILED,
                        -> MaterialTheme.colorScheme.error
                    }
                    val statusText = when (result.status) {
                        AnnouncementTrackerSyncHelper.SyncStatus.ADDED -> "Added as Plan to Watch"
                        AnnouncementTrackerSyncHelper.SyncStatus.NOT_FOUND -> result.message ?: "Title not found"
                        AnnouncementTrackerSyncHelper.SyncStatus.FAILED -> result.message ?: "Sync failed"
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                    )
                }
            }
            when (result?.status) {
                AnnouncementTrackerSyncHelper.SyncStatus.ADDED -> Icon(
                    imageVector = Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                AnnouncementTrackerSyncHelper.SyncStatus.NOT_FOUND,
                AnnouncementTrackerSyncHelper.SyncStatus.FAILED,
                -> Icon(
                    imageVector = Icons.Outlined.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp),
                )
                null -> Checkbox(
                    checked = checked,
                    onCheckedChange = { if (enabled) onToggle() },
                    enabled = enabled,
                )
            }
        }
    }
}
