package mihon.feature.announcements

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val CoverWidth = 92.dp
private val CoverHeight = 132.dp
private const val TINT_LIGHT_ALPHA = 0.14f
private const val TINT_DARK_ALPHA = 0.08f
private const val BORDER_ALPHA = 0.25f

@Composable
fun AnnouncementCard(
    entry: AnnouncementEntry,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    libraryMatch: LibraryRelationMatch? = null,
) {
    val colors = MaterialTheme.colorScheme
    val release = releaseInfo(entry)
    val coverTint = entry.coverTint()
    val placeholder = coverTint ?: colors.surfaceContainerHighest
    val container = coverTint?.copy(alpha = TINT_DARK_ALPHA) ?: colors.surfaceContainerLow
    val border = coverTint?.copy(alpha = TINT_LIGHT_ALPHA) ?: colors.outlineVariant.copy(alpha = BORDER_ALPHA)

    val subtitle = entry.romajiTitle?.takeIf { !it.equals(entry.title, ignoreCase = true) }
    val descriptionPreview = entry.description.ifBlank {
        when {
            entry.adaptationSourceTitle != null && entry.adaptationSourceType != null ->
                "Adapted from ${entry.adaptationSourceType}: ${entry.adaptationSourceTitle}"
            entry.adaptationSourceType != null ->
                "Based on ${entry.adaptationSourceType}"
            entry.relatedTitle != null ->
                "Related to ${entry.relatedTitle}"
            else -> ""
        }
    }
    val relationPillText = if (entry.relationKind == AnnouncementRelationKind.ADAPTATION && entry.adaptationSourceType != null) {
        entry.adaptationSourceType
    } else {
        null
    }

    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = AnnouncementCardShape,
        color = container,
        border = BorderStroke(1.dp, border),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Box {
                AnnouncementCover(
                    url = entry.coverImageUrl,
                    contentDescription = entry.title,
                    placeholder = placeholder,
                    outlined = true,
                    modifier = Modifier.size(width = CoverWidth, height = CoverHeight),
                )
                if (entry.isEffectiveAdult()) {
                    AdultBadge(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp),
                    )
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = CoverHeight)
                    .padding(start = 14.dp, top = 2.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CategoryPill(category = entry.category)
                        RelationKindPill(
                            relationKind = entry.relationKind,
                            customLabel = relationPillText,
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        val score = entry.score
                        if (score != null && score > 0) {
                            ScoreBadge(score = score)
                        }
                    }
                    Text(
                        text = entry.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        lineHeight = 20.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    if (libraryMatch != null) {
                        Surface(
                            shape = CircleShape,
                            color = colors.primaryContainer,
                            modifier = Modifier.padding(top = 5.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Bookmarks,
                                    contentDescription = null,
                                    tint = colors.onPrimaryContainer,
                                    modifier = Modifier.size(11.dp),
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = libraryMatch.badgeText,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onPrimaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    if (subtitle != null) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant.copy(alpha = 0.8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    if (descriptionPreview.isNotBlank()) {
                        Text(
                            text = descriptionPreview,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ReleasePill(info = release)
                    val mainStudio = entry.studios.firstOrNull()
                    if (!mainStudio.isNullOrBlank()) {
                        Text(
                            text = mainStudio,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .padding(horizontal = 8.dp),
                        )
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    val popularity = entry.popularity
                    if (popularity != null && popularity > 0) {
                        Icon(
                            imageVector = Icons.Filled.Favorite,
                            contentDescription = "Tracking",
                            tint = colors.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.size(12.dp),
                        )
                        Text(
                            text = formatCompactNumber(popularity),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            modifier = Modifier.padding(start = 3.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun FeaturedAnnouncementCard(
    entry: AnnouncementEntry,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val release = releaseInfo(entry)
    val placeholder = entry.coverTint() ?: colors.surfaceContainerHighest
    val date = releaseDateText(entry)
    val hasRealBanner = !entry.bannerImageUrl.isNullOrBlank()
    val showPoster = !entry.coverImageUrl.isNullOrBlank()
    val studioLine = buildString {
        entry.studios.firstOrNull()?.let { append(it) }
        if (entry.episodes != null && entry.episodes > 0) {
            if (isNotEmpty()) append(" · ")
            append("${entry.episodes} eps")
        }
    }

    Surface(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .height(AnnouncementHeroHeight),
        shape = AnnouncementHeroShape,
        color = placeholder,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            AnnouncementCover(
                url = if (hasRealBanner) entry.bannerImageUrl else entry.coverImageUrl,
                contentDescription = null,
                placeholder = placeholder,
                shape = AnnouncementHeroShape,
                blurBackdrop = !hasRealBanner,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(FeaturedScrim),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(FeaturedSideScrim),
            )
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "UP NEXT",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 1.2.sp,
                    color = colors.onPrimary,
                    modifier = Modifier
                        .background(colors.primary, CircleShape)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
                CategoryPill(category = entry.category, onImage = true)
                RelationKindPill(relationKind = entry.relationKind, onImage = true)
                if (entry.isEffectiveAdult()) {
                    AdultBadge()
                }
                Spacer(modifier = Modifier.weight(1f))
                val score = entry.score
                if (score != null && score > 0) {
                    ScoreBadge(score = score, onImage = true)
                }
            }
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                if (showPoster) {
                    AnnouncementCover(
                        url = entry.coverImageUrl,
                        contentDescription = entry.title,
                        placeholder = placeholder,
                        shape = HeroPosterShape,
                        borderColor = Color.White.copy(alpha = 0.35f),
                        modifier = Modifier.size(width = HeroPosterWidth, height = HeroPosterHeight),
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.ExtraBold,
                        lineHeight = 26.sp,
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (studioLine.isNotEmpty()) {
                        Text(
                            text = studioLine,
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    if (date != null) {
                        Text(
                            text = date,
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White.copy(alpha = 0.78f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    ReleasePill(
                        info = release,
                        onImage = true,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun AdultBadge(modifier: Modifier = Modifier) {
    Text(
        text = "18+",
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onErrorContainer,
        modifier = modifier
            .background(MaterialTheme.colorScheme.errorContainer, CircleShape)
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}
