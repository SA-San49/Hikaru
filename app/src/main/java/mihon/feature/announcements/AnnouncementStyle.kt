package mihon.feature.announcements

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Precision
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val AnnouncementCardShape = RoundedCornerShape(20.dp)
internal val AnnouncementCoverShape = RoundedCornerShape(12.dp)
internal val AnnouncementHeroShape = RoundedCornerShape(24.dp)
internal val AnnouncementHeroHeight = 228.dp
internal val HeroPosterWidth = 84.dp
internal val HeroPosterHeight = 120.dp
internal val HeroPosterShape = RoundedCornerShape(12.dp)

private const val MINUTE_MS = 60 * 1000L
private const val HOUR_MS = 60 * MINUTE_MS
private const val DAY_MS = 24 * HOUR_MS
internal const val WEEK_MS = 7 * DAY_MS

private const val MILLION = 1_000_000
private const val MILLION_F = 1_000_000f
private const val THOUSAND = 1_000
private const val THOUSAND_F = 1_000f
private const val LONG_MONTH_DAYS = 30
private const val HOURS_IN_DAY = 24
private const val MINUTES_IN_HOUR = 60
private const val HEX_LENGTH = 6
private const val HEX_RADIX = 16
private const val ALPHA_OPAQUE_MASK = 0xFF000000L

internal val FeaturedScrim = Brush.verticalGradient(
    0f to Color.Black.copy(alpha = 0.25f),
    0.42f to Color.Black.copy(alpha = 0.45f),
    1f to Color.Black.copy(alpha = 0.90f),
)

internal val FeaturedSideScrim = Brush.horizontalGradient(
    0f to Color.Black.copy(alpha = 0.50f),
    0.7f to Color.Transparent,
)

private val StarColor = Color(0xFFFFC107)
private val GlassFill = Color.White.copy(alpha = 0.16f)
private val GlassEdge = Color.White.copy(alpha = 0.24f)

private val TvColor = Color(0xFF4F8EF7)
private val TvShortColor = Color(0xFF3FA7D6)
private val MovieColor = Color(0xFFF05D7B)
private val OnaColor = Color(0xFF9B7BFF)
private val OvaColor = Color(0xFFC07BE0)
private val SpecialColor = Color(0xFF26B6A4)
private val MusicColor = Color(0xFFF2A93B)

private val SequelColor = Color(0xFFF2A93B)
private val AdaptationColor = Color(0xFF5B8DEF)
private val SpinOffColor = Color(0xFF9B7BFF)
private val AlternativeColor = Color(0xFF26B6A4)
private val OriginalColor = Color(0xFF52B788)
private val RelatedColor = Color(0xFF8FA3B0)

internal fun Modifier.glassPill(): Modifier = this
    .background(GlassFill, CircleShape)
    .border(0.75.dp, GlassEdge, CircleShape)

internal fun AnnouncementCategory.displayName(): String = when (this) {
    AnnouncementCategory.TV -> "TV"
    AnnouncementCategory.MOVIE -> "Movie"
    AnnouncementCategory.ONA -> "ONA"
    AnnouncementCategory.OVA -> "OVA"
    AnnouncementCategory.SPECIAL -> "Special"
    AnnouncementCategory.TV_SHORT -> "TV Short"
    AnnouncementCategory.MUSIC -> "Music"
}

internal fun AnnouncementCategory.shortName(): String = displayName()

internal fun AnnouncementCategory.accent(): Color = when (this) {
    AnnouncementCategory.TV -> TvColor
    AnnouncementCategory.TV_SHORT -> TvShortColor
    AnnouncementCategory.MOVIE -> MovieColor
    AnnouncementCategory.ONA -> OnaColor
    AnnouncementCategory.OVA -> OvaColor
    AnnouncementCategory.SPECIAL -> SpecialColor
    AnnouncementCategory.MUSIC -> MusicColor
}

internal fun AnnouncementRelationKind.displayName(): String = when (this) {
    AnnouncementRelationKind.SEQUEL -> "Sequel"
    AnnouncementRelationKind.ADAPTATION -> "Adaptation"
    AnnouncementRelationKind.SPIN_OFF -> "Spin-off"
    AnnouncementRelationKind.ALTERNATIVE -> "Alternative"
    AnnouncementRelationKind.ORIGINAL -> "Original"
    AnnouncementRelationKind.RELATED -> "Related"
}

internal fun AnnouncementRelationKind.accent(): Color = when (this) {
    AnnouncementRelationKind.SEQUEL -> SequelColor
    AnnouncementRelationKind.ADAPTATION -> AdaptationColor
    AnnouncementRelationKind.SPIN_OFF -> SpinOffColor
    AnnouncementRelationKind.ALTERNATIVE -> AlternativeColor
    AnnouncementRelationKind.ORIGINAL -> OriginalColor
    AnnouncementRelationKind.RELATED -> RelatedColor
}

internal fun AnnouncementEntry.coverTint(): Color? {
    val hex = coverColor?.removePrefix("#")?.takeIf { it.length == HEX_LENGTH } ?: return null
    val rgb = hex.toLongOrNull(HEX_RADIX) ?: return null
    return Color(ALPHA_OPAQUE_MASK or rgb)
}

internal fun String?.parseHexColor(): Color? {
    val hex = this?.removePrefix("#")?.takeIf { it.length == HEX_LENGTH } ?: return null
    val rgb = hex.toLongOrNull(HEX_RADIX) ?: return null
    return Color(ALPHA_OPAQUE_MASK or rgb)
}

internal enum class ReleaseUrgency { NOW, SOON, LATER, UNKNOWN }

@Immutable
internal data class ReleaseInfo(val label: String, val urgency: ReleaseUrgency)

private val shortDateFormatter: DateTimeFormatter by lazy {
    DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.getDefault())
}

private val longDateFormatter: DateTimeFormatter by lazy {
    DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.getDefault())
}

internal fun releaseInfo(entry: AnnouncementEntry, now: Long = System.currentTimeMillis()): ReleaseInfo {
    val exact = entry.exactReleaseDate
        ?: return AnnouncementTextBuilder.seasonLabel(entry.season, entry.expectedYear)
            ?.let { ReleaseInfo(it, ReleaseUrgency.LATER) }
            ?: ReleaseInfo("Date TBA", ReleaseUrgency.UNKNOWN)
    val remaining = exact - now
    if (remaining <= 0) return ReleaseInfo("Out now", ReleaseUrgency.NOW)
    val days = remaining / DAY_MS
    val hours = (remaining / HOUR_MS) % HOURS_IN_DAY
    val minutes = (remaining / MINUTE_MS) % MINUTES_IN_HOUR
    val label = when {
        days >= LONG_MONTH_DAYS -> shortDateFormatter.format(Instant.ofEpochMilli(exact).atZone(ZoneOffset.UTC))
        days > 0 -> "In ${days}d ${hours}h"
        hours > 0 -> "In ${hours}h ${minutes}m"
        else -> "In ${minutes.coerceAtLeast(1)}m"
    }
    return ReleaseInfo(label, if (remaining < WEEK_MS) ReleaseUrgency.SOON else ReleaseUrgency.LATER)
}

internal fun releaseDateText(entry: AnnouncementEntry): String? =
    entry.exactReleaseDate?.let { longDateFormatter.format(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC)) }

internal fun AnnouncementEntry.isUpcomingWithDate(now: Long = System.currentTimeMillis()): Boolean =
    exactReleaseDate?.let { it > now } == true

internal fun formatCompactNumber(value: Int): String = when {
    value >= MILLION -> String.format(Locale.US, "%.1fM", value / MILLION_F).replace(".0M", "M")
    value >= THOUSAND -> String.format(Locale.US, "%.1fK", value / THOUSAND_F).replace(".0K", "K")
    else -> value.toString()
}

internal fun AnnouncementEntry.sourceLabel(): String =
    if (fetchedFrom.startsWith("MAL")) "MAL" else "AniList"

@Composable
internal fun CategoryPill(
    category: AnnouncementCategory,
    modifier: Modifier = Modifier,
    onImage: Boolean = false,
) {
    val accent = category.accent()
    val content = if (onImage) Color.White else MaterialTheme.colorScheme.onSurface
    Row(
        modifier = modifier
            .then(if (onImage) Modifier.glassPill() else Modifier.background(accent.copy(alpha = 0.16f), CircleShape))
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(accent, CircleShape),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = category.shortName(),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = content,
            maxLines = 1,
        )
    }
}

@Composable
internal fun RelationKindPill(
    relationKind: AnnouncementRelationKind,
    modifier: Modifier = Modifier,
    onImage: Boolean = false,
    customLabel: String? = null,
) {
    val accent = relationKind.accent()
    val content = if (onImage) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier
            .then(
                if (onImage) {
                    Modifier.glassPill()
                } else {
                    Modifier
                        .background(accent.copy(alpha = 0.12f), CircleShape)
                        .border(0.75.dp, accent.copy(alpha = 0.25f), CircleShape)
                },
            )
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = customLabel ?: relationKind.displayName(),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ReleasePill(
    info: ReleaseInfo,
    modifier: Modifier = Modifier,
    onImage: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val urgent = info.urgency == ReleaseUrgency.NOW || info.urgency == ReleaseUrgency.SOON
    val (background, content) = when {
        urgent -> colors.primary to colors.onPrimary
        onImage -> Color.Transparent to Color.White
        info.urgency == ReleaseUrgency.LATER -> colors.secondaryContainer to colors.onSecondaryContainer
        else -> colors.surfaceContainerHighest to colors.onSurfaceVariant
    }
    Row(
        modifier = modifier
            .then(if (onImage && !urgent) Modifier.glassPill() else Modifier.background(background, CircleShape))
            .padding(start = 8.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (info.urgency == ReleaseUrgency.NOW) Icons.Filled.PlayArrow else Icons.Outlined.Schedule,
            contentDescription = null,
            tint = content,
            modifier = Modifier.size(13.dp),
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = info.label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private const val ANNOUNCEMENT_CROSSFADE_MS = 120
private const val MIN_DECODE_PX = 96
private const val MAX_DECODE_PX = 2160
private const val BACKDROP_MAX_LONG_EDGE_PX = 360

@Composable
internal fun AnnouncementCover(
    url: String?,
    contentDescription: String?,
    placeholder: Color,
    modifier: Modifier = Modifier,
    shape: Shape = AnnouncementCoverShape,
    outlined: Boolean = false,
    borderColor: Color? = null,
    blurBackdrop: Boolean = false,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val stroke = borderColor ?: if (outlined) MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f) else null
    val base = modifier
        .clip(shape)
        .background(placeholder)
    val containerModifier = if (stroke != null) base.border(1.dp, stroke, shape) else base

    BoxWithConstraints(modifier = containerModifier) {
        val maxEdge = if (blurBackdrop) BACKDROP_MAX_LONG_EDGE_PX else MAX_DECODE_PX
        val rawW = remember(maxWidth, density) {
            if (maxWidth.value.isFinite() && maxWidth.value > 0f) {
                with(density) { maxWidth.roundToPx() }.coerceAtLeast(MIN_DECODE_PX)
            } else {
                0
            }
        }
        val rawH = remember(maxHeight, density) {
            if (maxHeight.value.isFinite() && maxHeight.value > 0f) {
                with(density) { maxHeight.roundToPx() }.coerceAtLeast(MIN_DECODE_PX)
            } else {
                0
            }
        }
        // Preserve exact aspect ratio when clamping to display/backdrop max long edge.
        val (targetWidthPx, targetHeightPx) = remember(rawW, rawH, maxEdge) {
            if (rawW <= 0 || rawH <= 0) {
                0 to 0
            } else {
                val longest = maxOf(rawW, rawH)
                if (longest <= maxEdge) {
                    rawW to rawH
                } else {
                    val scale = maxEdge.toFloat() / longest.toFloat()
                    (rawW * scale).toInt().coerceAtLeast(MIN_DECODE_PX) to
                        (rawH * scale).toInt().coerceAtLeast(MIN_DECODE_PX)
                }
            }
        }
        val request = remember(context, url, targetWidthPx, targetHeightPx, blurBackdrop) {
            url?.takeIf { it.isNotBlank() }?.let { imgUrl ->
                val model: Any = if (targetWidthPx > 0 && targetHeightPx > 0) {
                    AnnouncementImageRequest(
                        url = imgUrl,
                        targetWidthPx = targetWidthPx,
                        targetHeightPx = targetHeightPx,
                        backdrop = blurBackdrop,
                    )
                } else {
                    imgUrl
                }
                ImageRequest.Builder(context)
                    .data(model)
                    .apply {
                        if (targetWidthPx > 0 && targetHeightPx > 0) {
                            size(targetWidthPx, targetHeightPx)
                        }
                    }
                    .precision(Precision.EXACT)
                    .crossfade(ANNOUNCEMENT_CROSSFADE_MS)
                    .build()
            }
        }
        val imageModifier = if (blurBackdrop) {
            Modifier.fillMaxSize().blur(18.dp)
        } else {
            Modifier.fillMaxSize()
        }
        AsyncImage(
            model = request,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            filterQuality = FilterQuality.High,
            modifier = imageModifier,
        )
    }
}

@Composable
internal fun ScoreBadge(
    score: Int,
    modifier: Modifier = Modifier,
    onImage: Boolean = false,
) {
    val content = if (onImage) Color.White else MaterialTheme.colorScheme.onSurface
    Row(
        modifier = modifier
            .then(
                if (onImage) {
                    Modifier.glassPill()
                } else {
                    Modifier.background(StarColor.copy(alpha = 0.16f), CircleShape)
                },
            )
            .padding(start = 6.dp, end = 8.dp, top = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.Star,
            contentDescription = "Score",
            tint = StarColor,
            modifier = Modifier.size(12.dp),
        )
        Spacer(modifier = Modifier.width(3.dp))
        Text(
            text = "$score%",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = content,
            maxLines = 1,
        )
    }
}
