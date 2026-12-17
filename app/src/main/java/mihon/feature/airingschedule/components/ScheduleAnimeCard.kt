package mihon.feature.airingschedule.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.decode.DataSource
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Precision
import eu.kanade.tachiyomi.data.coil.AdaptivePosterRequest
import eu.kanade.tachiyomi.data.coil.displayResolutionPx
import eu.kanade.tachiyomi.data.coil.displayShortEdgePx
import tachiyomi.domain.library.model.PosterResolutionPreset
import mihon.feature.airingschedule.AiringScheduleEntry
import mihon.feature.airingschedule.SchedulePreferences
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val timeFormatter12h = DateTimeFormatter.ofPattern("h:mm a")
private val ScoreGold = Color(0xFFFFC107)

private const val BASE_POSTER_WIDTH_DP = 56f
private const val BASE_POSTER_HEIGHT_DP = 80f
private const val BASE_POSTER_CORNER_DP = 10f
private const val MIN_POSTER_CORNER_DP = 4f
private const val MAX_POSTER_CORNER_DP = 14f
private const val PERCENT_DIVISOR = 100f
private const val PLACEHOLDER_ICON_RATIO = 0.42f
private const val MIN_PLACEHOLDER_ICON_DP = 10f
private const val MAX_PLACEHOLDER_ICON_DP = 36f
private const val PLACEHOLDER_ICON_ALPHA = 0.7f
private const val POSTER_FADE_MS = 220

@Immutable
data class SchedulePosterOptions(
    val adaptiveResolution: Boolean = false,
    val resolutionPreset: PosterResolutionPreset = PosterResolutionPreset.AUTO,
    val cardScalePercent: Int = SchedulePreferences.DEFAULT_POSTER_CARD_SCALE_PERCENT,
)

fun schedulePosterDimensionsDp(scalePercent: Int): Pair<Dp, Dp> {
    val scale = SchedulePreferences.clampPosterCardScalePercent(scalePercent) / PERCENT_DIVISOR
    return (BASE_POSTER_WIDTH_DP * scale).dp to (BASE_POSTER_HEIGHT_DP * scale).dp
}

@Composable
fun ScheduleAnimeCard(
    entry: AiringScheduleEntry,
    titleLanguage: SchedulePreferences.TitleLanguage,
    customDelayMinutes: Long?,
    isInLibrary: Boolean,
    posterOptions: SchedulePosterOptions = SchedulePosterOptions(),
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
    val officialAirTime = remember(entry.airingAt, zone) {
        Instant.ofEpochSecond(entry.airingAt)
            .atZone(zone)
            .format(timeFormatter12h)
    }

    val effectiveDelay: Long? = remember(customDelayMinutes) {
        customDelayMinutes?.takeIf { it != 0L }
    }
    val adjustedAiringAt = effectiveDelay?.let {
        SchedulePreferences.adjustedAirTime(entry.airingAt, it)
    } ?: entry.airingAt
    val isAdjustedAired = adjustedAiringAt <= currentTimeEpochSecond
    val expectedUploadTime: String? = effectiveDelay?.let {
        remember(adjustedAiringAt, zone) {
            Instant.ofEpochSecond(adjustedAiringAt).atZone(zone).format(timeFormatter12h)
        }
    }
    val countdown = remember(adjustedAiringAt, currentTimeEpochSecond) {
        formatCountdown(adjustedAiringAt, currentTimeEpochSecond)
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier
                .combinedClickable(
                    onClick = { onSearchClick(displayTitle) },
                    // Long-press re-picks which source anime this schedule entry opens.
                    onLongClick = onLongClick?.let { { it(displayTitle) } },
                )
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ScheduleAnimeCover(
                coverUrl = entry.coverImageUrl,
                title = displayTitle,
                isAdult = entry.isAdult,
                posterOptions = posterOptions,
            )

            ScheduleAnimeInfo(
                modifier = Modifier.weight(1f),
                title = displayTitle,
                hasAired = isAdjustedAired,
                officialAirTime = officialAirTime,
                countdown = countdown,
                expectedUploadTime = expectedUploadTime,
                episode = entry.episode,
                totalEpisodes = entry.totalEpisodes,
                format = entry.format,
                averageScore = entry.averageScore,
            )

            Spacer(modifier = Modifier.width(2.dp))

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

@Composable
private fun ScheduleAnimeCover(
    coverUrl: String?,
    title: String,
    isAdult: Boolean,
    posterOptions: SchedulePosterOptions,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val displayShortEdgePx = remember(context, configuration) { context.displayShortEdgePx() }
    val (displayWidthPx, displayHeightPx) = remember(context, configuration) {
        context.displayResolutionPx()
    }
    val clampedScale = SchedulePreferences.clampPosterCardScalePercent(posterOptions.cardScalePercent)
    val scaleFactor = clampedScale / PERCENT_DIVISOR
    val (posterWidthDp, posterHeightDp) = schedulePosterDimensionsDp(clampedScale)
    val desiredCardWidthPx = with(density) { posterWidthDp.roundToPx() }.coerceAtLeast(1)
    val desiredCardHeightPx = with(density) { posterHeightDp.roundToPx() }.coerceAtLeast(1)
    val cornerRadius = (BASE_POSTER_CORNER_DP * scaleFactor)
        .coerceIn(MIN_POSTER_CORNER_DP, MAX_POSTER_CORNER_DP)
        .dp
    val posterShape = RoundedCornerShape(cornerRadius)

    Box {
        val placeholderBrush = Brush.verticalGradient(
            colors = listOf(
                MaterialTheme.colorScheme.primaryContainer,
                MaterialTheme.colorScheme.secondaryContainer,
            ),
        )
        BoxWithConstraints(
            modifier = Modifier
                .size(width = posterWidthDp, height = posterHeightDp)
                .clip(posterShape)
                .background(placeholderBrush),
            contentAlignment = Alignment.Center,
        ) {
            val renderedBoxWidthPx = if (constraints.hasBoundedWidth) {
                constraints.maxWidth.coerceIn(1, desiredCardWidthPx)
            } else {
                desiredCardWidthPx
            }
            val renderedBoxHeightPx = if (constraints.hasBoundedHeight) {
                constraints.maxHeight.coerceIn(1, desiredCardHeightPx)
            } else {
                desiredCardHeightPx
            }
            val (verifiedCardW, verifiedCardH) = remember(
                renderedBoxWidthPx,
                renderedBoxHeightPx,
                displayWidthPx,
                displayHeightPx,
            ) {
                PosterResolutionPreset.verifyCardPhysicalCeiling(
                    cardWidthPx = renderedBoxWidthPx,
                    cardHeightPx = renderedBoxHeightPx,
                    displayWidthPx = displayWidthPx,
                    displayHeightPx = displayHeightPx,
                )
            }
            val (targetWidthPx, targetHeightPx) = remember(
                posterOptions.resolutionPreset,
                verifiedCardW,
                verifiedCardH,
                displayShortEdgePx,
                displayWidthPx,
                displayHeightPx,
            ) {
                posterOptions.resolutionPreset.resolveCardTargetDimensions(
                    cardWidthPx = verifiedCardW,
                    cardHeightPx = verifiedCardH,
                    displayShortEdgePx = displayShortEdgePx,
                    displayWidthPx = displayWidthPx,
                    displayHeightPx = displayHeightPx,
                )
            }
            val imageModel = remember(
                coverUrl,
                posterOptions.adaptiveResolution,
                posterOptions.resolutionPreset,
                targetWidthPx,
                targetHeightPx,
                verifiedCardW,
                verifiedCardH,
                context,
            ) {
                if (coverUrl.isNullOrBlank()) {
                    null
                } else if (posterOptions.adaptiveResolution) {
                    ImageRequest.Builder(context)
                        .data(
                            AdaptivePosterRequest(
                                url = coverUrl,
                                targetWidthPx = targetWidthPx,
                                targetHeightPx = targetHeightPx,
                                presetKey = posterOptions.resolutionPreset.name,
                                adaptiveEnabled = true,
                            ),
                        )
                        .size(targetWidthPx, targetHeightPx)
                        .precision(Precision.EXACT)
                        .crossfade(POSTER_FADE_MS)
                        .build()
                } else {
                    ImageRequest.Builder(context)
                        .data(
                            AdaptivePosterRequest(
                                url = coverUrl,
                                targetWidthPx = verifiedCardW,
                                targetHeightPx = verifiedCardH,
                                presetKey = "RAW",
                                adaptiveEnabled = false,
                            ),
                        )
                        .size(verifiedCardW, verifiedCardH)
                        .precision(Precision.EXACT)
                        .crossfade(POSTER_FADE_MS)
                        .build()
                }
            }

            if (coverUrl.isNullOrBlank()) {
                val iconSize = (posterWidthDp.value * PLACEHOLDER_ICON_RATIO)
                    .coerceIn(MIN_PLACEHOLDER_ICON_DP, MAX_PLACEHOLDER_ICON_DP)
                    .dp
                Icon(
                    imageVector = Icons.Outlined.Movie,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = PLACEHOLDER_ICON_ALPHA),
                    modifier = Modifier.size(iconSize),
                )
            } else {
                var isPosterReady by remember(imageModel) { mutableStateOf(false) }
                var skipPosterFade by remember(imageModel) { mutableStateOf(false) }
                val posterAlpha by animateFloatAsState(
                    targetValue = if (isPosterReady) 1f else 0f,
                    animationSpec = tween(durationMillis = if (skipPosterFade) 0 else POSTER_FADE_MS),
                    label = "schedulePosterAlpha",
                )
                AsyncImage(
                    model = imageModel,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    filterQuality = FilterQuality.Medium,
                    onSuccess = { success ->
                        skipPosterFade = success.result.dataSource == DataSource.MEMORY_CACHE
                        isPosterReady = true
                    },
                    modifier = Modifier
                        .matchParentSize()
                        .graphicsLayer { alpha = posterAlpha },
                )
            }
        }
        if (isAdult) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .clip(RoundedCornerShape(bottomStart = 6.dp))
                    .background(MaterialTheme.colorScheme.error)
                    .padding(horizontal = 3.dp, vertical = 1.dp),
            ) {
                Text(
                    text = "18+",
                    style = MaterialTheme.typography.labelSmall,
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
    officialAirTime: String,
    countdown: String?,
    expectedUploadTime: String?,
    episode: Int,
    totalEpisodes: Int?,
    format: String?,
    averageScore: Int?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurface,
        )

        AirTimeBadgeRow(
            hasAired = hasAired,
            officialAirTime = officialAirTime,
            countdown = countdown,
            expectedUploadTime = expectedUploadTime,
            episode = episode,
            totalEpisodes = totalEpisodes,
        )

        Spacer(modifier = Modifier.height(2.dp))

        ScheduleAnimeMetaRow(format = format, averageScore = averageScore)
    }
}

@Composable
private fun AirTimeBadgeRow(
    hasAired: Boolean,
    officialAirTime: String,
    countdown: String?,
    expectedUploadTime: String?,
    episode: Int,
    totalEpisodes: Int?,
) {
    val themePrimary = MaterialTheme.colorScheme.primary
    val cardSurface = MaterialTheme.colorScheme.surfaceContainerHigh
    val countdownColors = remember(themePrimary, cardSurface) {
        ScheduleCountdownColors.resolve(
            themePrimary = themePrimary,
            cardSurfaceColor = cardSurface,
        )
    }

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = if (hasAired) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
        ) {
            Text(
                text = if (hasAired) "Aired ${expectedUploadTime ?: officialAirTime}" else expectedUploadTime ?: officialAirTime,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = if (hasAired) MaterialTheme.colorScheme.onTertiary else MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }

        if (!hasAired && countdown != null) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = countdownColors.background,
            ) {
                Text(
                    text = "in $countdown",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = countdownColors.content,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }

        if (episode > 0) {
            val episodeText = if (totalEpisodes != null) "Ep $episode / $totalEpisodes" else "Ep $episode"
            Text(
                text = episodeText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(start = 2.dp),
            )
        }
    }
}

@Composable
private fun ScheduleAnimeMetaRow(
    format: String?,
    averageScore: Int?,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        format?.let { fmt ->
            Text(
                text = fmt.replace("_", " "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    modifier = Modifier.size(12.dp),
                )
                Text(
                    text = "${score / 10.0}",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = ScoreGold,
                )
            }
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
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FilledTonalIconButton(
            onClick = onSearchClick,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = if (hasAired) Icons.Outlined.PlayCircle else Icons.Outlined.Search,
                contentDescription = if (hasAired) "Watch / Find episode" else "Find in sources",
                modifier = Modifier.size(18.dp),
            )
        }

        IconButton(
            onClick = onAddToLibraryClick,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = if (isInLibrary) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                contentDescription = if (isInLibrary) "Already in library" else "Add to library",
                modifier = Modifier.size(18.dp),
                tint = if (isInLibrary) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        EpisodeBell(
            state = notifyState,
            onTap = onToggleNotifyOnce,
            onLongPress = onToggleNotifySeries,
        )
    }
}

private fun formatCountdown(airingAtEpochSeconds: Long, nowSeconds: Long = System.currentTimeMillis() / 1000L): String? {
    val diff = airingAtEpochSeconds - nowSeconds
    if (diff <= 0) return null
    val hours = diff / 3600
    val minutes = diff % 3600 / 60
    return when {
        hours >= 24 -> {
            val days = hours / 24
            val remHours = hours % 24
            if (remHours > 0) "${days}d ${remHours}h" else "${days}d"
        }
        hours > 0 -> "${hours}h ${minutes}m"
        else -> "${minutes}m"
    }
}
