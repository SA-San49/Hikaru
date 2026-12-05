package mihon.feature.airingschedule.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import mihon.feature.airingschedule.AiringScheduleEntry
import mihon.feature.airingschedule.SchedulePreferences
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val timeFormatter12h = DateTimeFormatter.ofPattern("h:mm a")
private val EpisodeOverlayScrim = Color(0xE6141418)
private val PureWhiteCountdown = Color(0xFFFFFFFF)
private val ScoreGold = Color(0xFFFFC107)

@Composable
fun ScheduleAnimeCard(
    entry: AiringScheduleEntry,
    titleLanguage: SchedulePreferences.TitleLanguage,
    customDelayMinutes: Long?,
    isInLibrary: Boolean,
    notifyState: BellNotifyState,
    onSearchClick: (String) -> Unit,
    onAddToLibraryClick: (String) -> Unit,
    onLongClick: ((String) -> Unit)? = null,
    onToggleNotifyOnce: () -> Unit,
    onToggleNotifySeries: () -> Unit,
    currentTimeEpochSecond: Long = Instant.now().epochSecond,
    modifier: Modifier = Modifier,
) {
    val zone = ZoneId.systemDefault()
    val displayTitle = remember(entry, titleLanguage) { entry.displayTitle(titleLanguage) }

    val effectiveDelay = customDelayMinutes?.takeIf { it != 0L }
    val adjustedAiringAt = effectiveDelay?.let { SchedulePreferences.adjustedAirTime(entry.airingAt, it) }
        ?: entry.airingAt
    val isAdjustedAired = adjustedAiringAt <= currentTimeEpochSecond

    val displayAirTime = remember(adjustedAiringAt, zone) {
        Instant.ofEpochSecond(adjustedAiringAt)
            .atZone(zone)
            .format(timeFormatter12h)
    }
    val countdown = remember(adjustedAiringAt, currentTimeEpochSecond) {
        formatCountdown(adjustedAiringAt, currentTimeEpochSecond)
    }

    val containerColor = if (isAdjustedAired) {
        MaterialTheme.colorScheme.surfaceContainerLowest
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val borderColor = if (isAdjustedAired) {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(
                onClick = { onSearchClick(displayTitle) },
                onLongClick = onLongClick?.let { cb -> { cb(displayTitle) } },
            ),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isInLibrary) {
                Box(
                    modifier = Modifier
                        .width(3.5.dp)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.primary),
                )
            }

            Row(
                modifier = Modifier
                    .weight(1f)
                    .padding(
                        start = if (isInLibrary) 10.dp else 12.dp,
                        top = 11.dp,
                        bottom = 11.dp,
                        end = 8.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ScheduleAnimeCover(
                    coverUrl = entry.coverImageUrl,
                    title = displayTitle,
                    episode = entry.episode,
                    isAdult = entry.isAdult,
                )

                Spacer(modifier = Modifier.width(12.dp))

                ScheduleAnimeInfo(
                    modifier = Modifier.weight(1f),
                    title = displayTitle,
                    hasAired = isAdjustedAired,
                    displayAirTime = displayAirTime,
                    delayMinutes = effectiveDelay,
                    countdown = countdown,
                    episode = entry.episode,
                    totalEpisodes = entry.totalEpisodes,
                    format = entry.format,
                    averageScore = entry.averageScore,
                    isInLibrary = isInLibrary,
                )

                Spacer(modifier = Modifier.width(4.dp))

                ScheduleAnimeActions(
                    hasAired = isAdjustedAired,
                    isInLibrary = isInLibrary,
                    notifyState = notifyState,
                    onSearchClick = { onSearchClick(displayTitle) },
                    onAddToLibraryClick = { onAddToLibraryClick(displayTitle) },
                    onToggleNotifyOnce = onToggleNotifyOnce,
                    onToggleNotifySeries = onToggleNotifySeries,
                )
            }
        }
    }
}

@Composable
private fun ScheduleAnimeCover(
    coverUrl: String?,
    title: String,
    episode: Int,
    isAdult: Boolean,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = Modifier
            .size(width = 68.dp, height = 98.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f), shape),
    ) {
        AsyncImage(
            model = coverUrl,
            contentDescription = title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
        )
        if (episode > 0) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(5.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(EpisodeOverlayScrim)
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "EP $episode",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.sp,
                        letterSpacing = 0.3.sp,
                        fontFeatureSettings = "tnum",
                    ),
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        if (isAdult) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.error)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "18+",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                    color = MaterialTheme.colorScheme.onError,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun ScheduleAnimeInfo(
    title: String,
    hasAired: Boolean,
    displayAirTime: String,
    delayMinutes: Long?,
    countdown: String?,
    episode: Int,
    totalEpisodes: Int?,
    format: String?,
    averageScore: Int?,
    isInLibrary: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Tier 1: Air time + optional custom delay offset + crisp pure white countdown (no background)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Text(
                text = displayAirTime,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontFeatureSettings = "tnum",
                ),
                fontWeight = FontWeight.Bold,
                color = if (hasAired) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.primary
                },
                maxLines = 1,
                softWrap = false,
            )

            if (delayMinutes != null) {
                val sign = if (delayMinutes > 0) "+" else ""
                Text(
                    text = "${sign}${delayMinutes}m",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFeatureSettings = "tnum",
                    ),
                    color = MaterialTheme.colorScheme.secondary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
            }

            if (hasAired) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Text(
                        text = "AIRED",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 10.sp,
                            letterSpacing = 0.5.sp,
                        ),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            } else if (countdown != null) {
                // Pure white countdown text with no background pill and no blur/shadow effect
                Text(
                    text = "in $countdown",
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontFeatureSettings = "tnum",
                    ),
                    fontWeight = FontWeight.Bold,
                    color = PureWhiteCountdown,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        // Tier 2: Crisp editorial title
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 15.sp,
                lineHeight = 20.sp,
            ),
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            color = if (hasAired) {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        )

        // Tier 3: Clean metadata row with golden yellow score star & score
        ScheduleAnimeMetaRow(
            format = format,
            episode = episode,
            totalEpisodes = totalEpisodes,
            averageScore = averageScore,
            isInLibrary = isInLibrary,
        )
    }
}

@Composable
private fun ScheduleAnimeMetaRow(
    format: String?,
    episode: Int,
    totalEpisodes: Int?,
    averageScore: Int?,
    isInLibrary: Boolean,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val parts = buildList {
            format?.let { add(it.replace("_", " ")) }
            if (episode > 0 && totalEpisodes != null) {
                add("Ep $episode/$totalEpisodes")
            } else if (episode > 0) {
                add("Ep $episode")
            }
        }
        if (parts.isNotEmpty()) {
            Text(
                text = parts.joinToString(" · "),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        averageScore?.let { score ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Filled.Star,
                    contentDescription = null,
                    tint = ScoreGold,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = "${score / 10.0}",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFeatureSettings = "tnum",
                    ),
                    fontWeight = FontWeight.Bold,
                    color = ScoreGold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        if (isInLibrary) {
            Text(
                text = "Library",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun ScheduleAnimeActions(
    hasAired: Boolean,
    isInLibrary: Boolean,
    notifyState: BellNotifyState,
    onSearchClick: () -> Unit,
    onAddToLibraryClick: () -> Unit,
    onToggleNotifyOnce: () -> Unit,
    onToggleNotifySeries: () -> Unit,
) {
    Column(
        modifier = Modifier.clickable(
            indication = null,
            interactionSource = remember { MutableInteractionSource() },
        ) { },
        verticalArrangement = Arrangement.spacedBy(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FilledTonalIconButton(
            onClick = onSearchClick,
            modifier = Modifier.size(34.dp),
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = if (hasAired || isInLibrary) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                contentColor = if (hasAired || isInLibrary) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            ),
        ) {
            Icon(
                imageVector = if (hasAired || isInLibrary) Icons.Outlined.PlayArrow else Icons.Outlined.Search,
                contentDescription = if (hasAired || isInLibrary) "Open / Watch episode" else "Find in sources",
                modifier = Modifier.size(18.dp),
            )
        }
        IconButton(
            onClick = onAddToLibraryClick,
            modifier = Modifier.size(34.dp),
        ) {
            Icon(
                imageVector = if (isInLibrary) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                contentDescription = if (isInLibrary) "Already in library" else "Add to library",
                modifier = Modifier.size(18.dp),
                tint = if (isInLibrary) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        EpisodeBell(
            state = notifyState,
            onTap = onToggleNotifyOnce,
            onLongPress = onToggleNotifySeries,
        )
    }
}

private fun formatCountdown(
    airingAtEpochSeconds: Long,
    nowSeconds: Long = System.currentTimeMillis() / 1000L,
): String? {
    val diff = airingAtEpochSeconds - nowSeconds
    if (diff <= 0) return null
    val hours = diff / 3600
    val minutes = (diff % 3600) / 60
    return when {
        hours >= 24 -> {
            val days = hours / 24
            val remHours = hours % 24
            if (remHours > 0) "${days}d ${remHours}h" else "${days}d"
        }
        hours > 0 -> "${hours}h ${minutes}m"
        else -> "${minutes.coerceAtLeast(1)}m"
    }
}
