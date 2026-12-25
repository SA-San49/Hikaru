package mihon.feature.announcements

import android.content.Intent
import android.net.Uri
import android.os.Parcelable
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.outlined.Business
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.anime.components.CastRow
import eu.kanade.presentation.anime.components.CreditDetailsDialog
import eu.kanade.tachiyomi.animesource.model.Credit
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceScreen
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.GlobalSearchScreen
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.parcelize.Parcelize
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

private val HERO_HEIGHT_BASE = 290.dp
private val HERO_POSTER_WIDTH = 112.dp
private val HERO_POSTER_HEIGHT = 160.dp
private val RELATION_THUMB_WIDTH = 52.dp
private val RELATION_THUMB_HEIGHT = 72.dp
private val DIALOG_CORNER = 16.dp
private val CARD_CORNER = 18.dp
private val TILE_CORNER = 14.dp
private const val DESCRIPTION_COLLAPSED_LINES = 5
private const val STATS_PER_ROW = 3
private const val BORDER_ALPHA = 0.25f

@Parcelize
data class AnnouncementDetailScreen(private val entry: AnnouncementEntry) : Screen, Parcelable {

    @Composable
    override fun Content() {
        val repository = remember { AnnouncementsRepository() }
        val trackerSyncHelper = remember { AnnouncementTrackerSyncHelper() }
        val extensionManager = remember { Injekt.get<ExtensionManager>() }
        val installedExtensions by extensionManager.installedExtensionsFlow.collectAsState()
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow

        val loggedInTrackers = remember { trackerSyncHelper.availableLoggedInTrackers().toImmutableList() }
        var isWatchlisted by remember { mutableStateOf(repository.isWatchlisted(entry.mediaId)) }
        var detail by remember(entry.mediaId) { mutableStateOf(entry.toInitialDetail()) }
        var isEnriching by remember(entry.mediaId) { mutableStateOf(entry.mediaId > 0) }
        var searchChooserQuery by remember { mutableStateOf<String?>(null) }
        var selectedCredits by remember { mutableStateOf<Pair<List<Credit>, Int>?>(null) }
        var showTrackerDialog by remember { mutableStateOf(false) }

        DisposableEffect(entry.mediaId) {
            onDispose {
                repository.evictDetailFromMemory(entry.mediaId)
            }
        }
        LaunchedEffect(entry.mediaId) {
            if (entry.mediaId <= 0) {
                isEnriching = false
                return@LaunchedEffect
            }
            isEnriching = true
            try {
                repository.observeMediaDetail(entry).collect { updated ->
                    detail = updated
                }
            } finally {
                isEnriching = false
            }
        }

        val placeholder = entry.coverTint() ?: MaterialTheme.colorScheme.surfaceContainerHighest
        val displayTitle = detail.title.ifBlank { entry.title }
        val displayRomaji = detail.romajiTitle ?: entry.romajiTitle
        val rawBanner = (detail.bannerImageUrl ?: entry.bannerImageUrl)?.takeIf { it.isNotBlank() }
        val displayCover = detail.coverImageUrl ?: entry.coverImageUrl
        val hasRealBanner = rawBanner != null
        val displayBanner = rawBanner ?: displayCover
        val displayDescription = detail.description.ifBlank { entry.description }
        val displayGenres = detail.genres.ifEmpty { entry.genres }.toImmutableList()
        val displayStudios = detail.studios.ifEmpty {
            entry.studios.map { AnnouncementStudio(name = it, isMain = true) }
        }
        val mainStudioText = displayStudios
            .sortedByDescending { it.isMain }
            .joinToString(", ") { it.name }
            .takeIf { it.isNotBlank() }

        Scaffold { contentPadding ->
            Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                ) {
                    DetailHeroHeader(
                        entry = entry,
                        title = displayTitle,
                        romajiTitle = displayRomaji,
                        studioLine = mainStudioText,
                        bannerUrl = displayBanner,
                        hasRealBanner = hasRealBanner,
                        coverUrl = displayCover,
                        placeholder = placeholder,
                        topInset = contentPadding.calculateTopPadding(),
                        isAdultContent = entry.isEffectiveAdult() || detail.isEffectiveAdult(),
                    )

                    if (isEnriching) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 4.dp),
                        )
                    }

                    Column(
                        modifier = Modifier.padding(
                            start = 20.dp,
                            end = 20.dp,
                            top = 16.dp,
                            bottom = 28.dp + contentPadding.calculateBottomPadding(),
                        ),
                    ) {
                        DetailReleaseCard(entry = entry)

                        DetailWatchlistButton(
                            isWatchlisted = isWatchlisted,
                            hasLoggedInTrackers = loggedInTrackers.isNotEmpty(),
                            onClick = {
                                if (loggedInTrackers.isNotEmpty()) {
                                    showTrackerDialog = true
                                } else {
                                    val nowWatchlisted = !isWatchlisted
                                    repository.toggleWatchlist(entry.mediaId)
                                    if (nowWatchlisted) repository.pinEntryToPersistentCache(entry)
                                    isWatchlisted = nowWatchlisted
                                }
                            },
                            modifier = Modifier.padding(top = 12.dp),
                        )

                        DetailHighlightBadgesRow(
                            rankings = detail.rankings.toImmutableList(),
                            hashtag = detail.hashtag ?: entry.hashtag,
                            isLicensed = detail.isLicensed ?: entry.isLicensed,
                            trending = detail.trending ?: entry.trending,
                            modifier = Modifier.padding(top = 14.dp),
                        )

                        DetailStatsGrid(
                            entry = entry,
                            detail = detail,
                            modifier = Modifier.padding(top = 16.dp),
                        )

                        val distribution = detail.statusDistribution.toImmutableList()
                        if (distribution.isNotEmpty()) {
                            CommunityHypeCard(
                                distribution = distribution,
                                modifier = Modifier.padding(top = 14.dp),
                            )
                        }

                        val upcomingSchedule = detail.upcomingSchedule.toImmutableList()
                        if (upcomingSchedule.isNotEmpty()) {
                            DetailSectionTitle("Upcoming Episodes")
                            UpcomingAiringScheduleCard(nodes = upcomingSchedule)
                        }

                        val adaptationType = detail.adaptationSourceType ?: entry.adaptationSourceType
                        val adaptationTitle = detail.adaptationSourceTitle ?: entry.adaptationSourceTitle
                        AdaptationSourceCallout(
                            relationKind = detail.relationKind,
                            sourceType = adaptationType,
                            sourceTitle = adaptationTitle,
                            onSearchClick = adaptationTitle?.let { q -> { searchChooserQuery = q } },
                            modifier = Modifier.padding(top = 18.dp),
                        )

                        DetailSectionTitle("Synopsis")
                        ExpandableSynopsis(
                            description = displayDescription.ifBlank {
                                "Synopsis has not been added on AniList yet."
                            },
                        )

                        val trailers = detail.trailers.toImmutableList()
                        if (trailers.isNotEmpty()) {
                            DetailSectionTitle("Trailers")
                            TrailerPlayerSection(trailers = trailers)
                        }

                        val tags = detail.tags.toImmutableList()
                        if (displayGenres.isNotEmpty() || tags.isNotEmpty()) {
                            DetailSectionTitle("Genres & Tags")
                            GenresAndTagsBlock(genres = displayGenres, tags = tags)
                        }

                        val characters = remember(detail) {
                            detail.characters.map { it.toCredit() }.toImmutableList()
                        }
                        if (characters.isNotEmpty()) {
                            DetailSectionTitle("Characters")
                            CastRow(
                                cast = characters,
                                onClick = { clicked ->
                                    val idx = characters.indexOf(clicked).coerceAtLeast(0)
                                    selectedCredits = characters to idx
                                },
                            )
                        }

                        val staff = remember(detail) {
                            detail.staff.map { it.toCredit() }.toImmutableList()
                        }
                        if (staff.isNotEmpty()) {
                            DetailSectionTitle("Staff")
                            CastRow(
                                cast = staff,
                                onClick = { clicked ->
                                    val idx = staff.indexOf(clicked).coerceAtLeast(0)
                                    selectedCredits = staff to idx
                                },
                            )
                        }

                        val relations = remember(detail, entry) {
                            val rich = detail.relations
                            if (rich.isNotEmpty()) {
                                rich.toImmutableList()
                            } else {
                                buildFallbackRelations(entry).toImmutableList()
                            }
                        }
                        if (relations.isNotEmpty()) {
                            DetailSectionTitle("Relations")
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                relations.forEach { rel ->
                                    RelationItemCard(
                                        relation = rel,
                                        onClick = {
                                            if (rel.mediaType == "ANIME") {
                                                searchChooserQuery = rel.title
                                            } else {
                                                runCatching {
                                                    val url = "https://anilist.co/manga/${rel.mediaId}"
                                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }

                        val recommendations = detail.recommendations.toImmutableList()
                        if (recommendations.isNotEmpty()) {
                            DetailSectionTitle("Similar & Recommended")
                            RecommendationsRow(
                                recommendations = recommendations,
                                onRecommendationClick = { rec -> searchChooserQuery = rec.title },
                            )
                        }

                        val externalLinks = detail.externalLinks.toImmutableList()
                        if (externalLinks.isNotEmpty() || entry.mediaId > 0) {
                            DetailSectionTitle("Links")
                            ExternalLinksSection(
                                links = externalLinks,
                                anilistUrl = detail.siteUrl ?: "https://anilist.co/anime/${entry.mediaId}",
                                mediaId = entry.mediaId,
                                onOpenUrl = { url ->
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                    }
                                },
                            )
                        }
                    }
                }

                DetailBackButton(
                    onClick = navigator::pop,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 16.dp, top = contentPadding.calculateTopPadding() + 12.dp),
                )
            }
        }

        val activeQuery = searchChooserQuery
        if (activeQuery != null) {
            SourceChooserDialog(
                query = activeQuery,
                extensions = installedExtensions.toImmutableList(),
                onDismiss = { searchChooserQuery = null },
                onSelectExtension = { extension ->
                    searchChooserQuery = null
                    val sourceId = extension.sources.firstOrNull()?.id ?: return@SourceChooserDialog
                    navigator.push(BrowseSourceScreen(sourceId, activeQuery))
                },
                onSearchAllSources = {
                    searchChooserQuery = null
                    navigator.push(GlobalSearchScreen(activeQuery))
                },
            )
        }

        val activeCreditSelection = selectedCredits
        if (activeCreditSelection != null) {
            CreditDetailsDialog(
                cast = activeCreditSelection.first,
                initialIndex = activeCreditSelection.second,
                onDismissRequest = { selectedCredits = null },
                onSearch = { query ->
                    selectedCredits = null
                    navigator.push(GlobalSearchScreen(query))
                },
            )
        }

        if (showTrackerDialog) {
            val enrichedEntry = remember(entry, detail) {
                entry.copy(
                    idMal = detail.idMal ?: entry.idMal,
                    siteUrl = detail.siteUrl ?: entry.siteUrl,
                    title = detail.title.ifBlank { entry.title },
                    romajiTitle = detail.romajiTitle ?: entry.romajiTitle,
                    nativeTitle = detail.nativeTitle ?: entry.nativeTitle,
                    synonyms = detail.synonyms.ifEmpty { entry.synonyms },
                    episodes = detail.episodes ?: entry.episodes,
                )
            }
            WatchlistAndTrackerDialog(
                entry = enrichedEntry,
                isWatchlisted = isWatchlisted,
                loggedInTrackers = loggedInTrackers,
                syncHelper = trackerSyncHelper,
                onToggleAppWatchlist = { enabled ->
                    if (repository.isWatchlisted(entry.mediaId) != enabled) {
                        repository.toggleWatchlist(entry.mediaId)
                    }
                    if (enabled) repository.pinEntryToPersistentCache(entry)
                    isWatchlisted = repository.isWatchlisted(entry.mediaId)
                },
                onDismiss = { showTrackerDialog = false },
            )
        }
    }
}

private fun buildFallbackRelations(entry: AnnouncementEntry): List<AnnouncementRelation> {
    val list = mutableListOf<AnnouncementRelation>()
    if (entry.adaptationSourceMediaId != null && entry.adaptationSourceTitle != null) {
        list += AnnouncementRelation(
            mediaId = entry.adaptationSourceMediaId,
            relationType = "ADAPTATION",
            title = entry.adaptationSourceTitle,
            mediaType = "MANGA",
            format = entry.adaptationSourceType,
        )
    }
    if (entry.relatedAniListMediaId != null && entry.relatedTitle != null) {
        list += AnnouncementRelation(
            mediaId = entry.relatedAniListMediaId,
            relationType = if (entry.relationKind == AnnouncementRelationKind.SEQUEL) "PREQUEL" else "RELATED",
            title = entry.relatedTitle,
            mediaType = "ANIME",
            expectedYear = entry.relatedYear,
        )
    }
    return list
}

@Composable
private fun DetailHeroHeader(
    entry: AnnouncementEntry,
    title: String,
    romajiTitle: String?,
    studioLine: String?,
    bannerUrl: String?,
    hasRealBanner: Boolean = true,
    coverUrl: String?,
    placeholder: Color,
    topInset: Dp,
    isAdultContent: Boolean = false,
) {
    val background = MaterialTheme.colorScheme.background
    val scrim = remember(background) {
        Brush.verticalGradient(
            0f to Color.Black.copy(alpha = 0.45f),
            0.3f to Color.Transparent,
            0.62f to background.copy(alpha = 0.72f),
            1f to background,
        )
    }
    val seasonCaption = AnnouncementTextBuilder.seasonLabel(entry.season, entry.expectedYear)
    val subCaption = buildString {
        if (!studioLine.isNullOrBlank()) append(studioLine)
        if (!seasonCaption.isNullOrBlank()) {
            if (isNotEmpty()) append(" · ")
            append(seasonCaption)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(HERO_HEIGHT_BASE + topInset),
    ) {
        AnnouncementCover(
            url = bannerUrl,
            contentDescription = null,
            placeholder = placeholder,
            shape = RoundedCornerShape(0.dp),
            blurBackdrop = !hasRealBanner,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(scrim),
        )
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = 20.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            AnnouncementCover(
                url = coverUrl,
                contentDescription = title,
                placeholder = placeholder,
                shape = RoundedCornerShape(DIALOG_CORNER),
                outlined = true,
                modifier = Modifier.size(width = HERO_POSTER_WIDTH, height = HERO_POSTER_HEIGHT),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 16.dp, bottom = 2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CategoryPill(category = entry.category)
                    RelationKindPill(relationKind = entry.relationKind)
                    if (isAdultContent) {
                        Text(
                            text = "18+",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier
                                .background(MaterialTheme.colorScheme.errorContainer, CircleShape)
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 8.dp),
                )
                if (!romajiTitle.isNullOrBlank()) {
                    Text(
                        text = romajiTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (subCaption.isNotEmpty()) {
                    Text(
                        text = subCaption,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun DetailReleaseCard(entry: AnnouncementEntry) {
    val colors = MaterialTheme.colorScheme
    val release = releaseInfo(entry)
    val highlighted = release.urgency == ReleaseUrgency.SOON || release.urgency == ReleaseUrgency.NOW
    val container = if (highlighted) colors.primaryContainer else colors.surfaceContainerLow
    val content = if (highlighted) colors.onPrimaryContainer else colors.onSurface
    val (headline, supporting) = when {
        entry.exactReleaseDate == null && entry.expectedYear != null ->
            "Expected in ${AnnouncementTextBuilder.seasonLabel(entry.season, entry.expectedYear) ?: entry.expectedYear}" to
                "Exact air date not announced yet"
        entry.exactReleaseDate == null -> "Release date TBA" to "Confirmed air dates appear automatically once announced"
        release.urgency == ReleaseUrgency.NOW -> "Out now" to releaseDateText(entry).orEmpty()
        release.label.startsWith("In ") ->
            "Releases ${release.label.replaceFirstChar { it.lowercase() }}" to releaseDateText(entry).orEmpty()
        else -> "Releases ${release.label}" to releaseDateText(entry).orEmpty()
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(container, RoundedCornerShape(CARD_CORNER))
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .background(if (highlighted) colors.primary else colors.secondaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.Schedule,
                contentDescription = null,
                tint = if (highlighted) colors.onPrimary else colors.onSecondaryContainer,
                modifier = Modifier.size(22.dp),
            )
        }
        Column(modifier = Modifier.padding(start = 14.dp)) {
            Text(
                text = headline,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = content,
            )
            if (supporting.isNotEmpty()) {
                Text(
                    text = supporting,
                    style = MaterialTheme.typography.bodySmall,
                    color = content.copy(alpha = 0.75f),
                )
            }
        }
    }
}

@Composable
private fun DetailWatchlistButton(
    isWatchlisted: Boolean,
    hasLoggedInTrackers: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val buttonModifier = modifier
        .fillMaxWidth()
        .heightIn(min = 50.dp)
    if (isWatchlisted) {
        FilledTonalButton(onClick = onClick, modifier = buttonModifier) {
            Icon(Icons.Filled.NotificationsActive, contentDescription = null)
            Text(
                text = if (hasLoggedInTrackers) "Watching · Trackers" else "Watching for release date",
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    } else {
        Button(onClick = onClick, modifier = buttonModifier) {
            Icon(Icons.Outlined.Notifications, contentDescription = null)
            Text(
                text = if (hasLoggedInTrackers) "Add to watchlist / Tracker" else "Add to watchlist",
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

private data class StatTileData(
    val label: String,
    val value: String,
    val icon: ImageVector? = null,
)

@Composable
private fun DetailStatsGrid(
    entry: AnnouncementEntry,
    detail: AnnouncementDetail,
    modifier: Modifier = Modifier,
) {
    val popularity = detail.popularity ?: entry.popularity
    val favourites = detail.favourites ?: entry.favourites
    val episodes = detail.episodes ?: entry.episodes
    val duration = detail.duration ?: entry.duration
    val country = AnnouncementTextBuilder.countryName(detail.countryOfOrigin ?: entry.countryOfOrigin)
    val studio = detail.studios.firstOrNull { it.isMain }?.name
        ?: detail.studios.firstOrNull()?.name
        ?: entry.studios.firstOrNull()

    val tiles = buildList {
        add(StatTileData("Tracking", popularity?.takeIf { it > 0 }?.let(::formatCompactNumber) ?: "—", Icons.Filled.People))
        add(StatTileData("Favourites", favourites?.takeIf { it > 0 }?.let(::formatCompactNumber) ?: "—", Icons.Filled.Favorite))
        add(StatTileData("Origin", country ?: "TBA", Icons.Outlined.Public))
        add(StatTileData("Episodes", episodes?.takeIf { it > 0 }?.toString() ?: "TBA"))
        add(StatTileData("Duration", duration?.takeIf { it > 0 }?.let { "$it min" } ?: "TBA"))
        add(StatTileData("Studio", studio ?: "TBA", Icons.Outlined.Business))
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        tiles.chunked(STATS_PER_ROW).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowItems.forEach { item ->
                    DetailStatTile(
                        label = item.label,
                        value = item.value,
                        icon = item.icon,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun DetailStatTile(
    label: String,
    value: String,
    icon: ImageVector?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(TILE_CORNER))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
            }
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun AdaptationSourceCallout(
    relationKind: AnnouncementRelationKind,
    sourceType: String?,
    sourceTitle: String?,
    onSearchClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val label = when {
        sourceType != null && sourceTitle != null -> "Adapted from $sourceType"
        sourceType != null -> "Based on $sourceType"
        relationKind == AnnouncementRelationKind.ORIGINAL -> "Original Anime"
        else -> return
    }
    val subText = sourceTitle ?: if (relationKind == AnnouncementRelationKind.ORIGINAL) {
        "Original screenplay & anime production"
    } else {
        "Source material classification from AniList"
    }

    Surface(
        shape = RoundedCornerShape(TILE_CORNER),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = BORDER_ALPHA)),
        modifier = modifier
            .fillMaxWidth()
            .then(if (onSearchClick != null) Modifier.clickable(onClick = onSearchClick) else Modifier),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.secondary,
                )
                Text(
                    text = subText,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ExpandableSynopsis(description: String) {
    var expanded by remember(description) { mutableStateOf(false) }
    var hasOverflow by remember(description) { mutableStateOf(false) }
    Column(modifier = Modifier.animateContentSize()) {
        Text(
            text = description,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (expanded) Int.MAX_VALUE else DESCRIPTION_COLLAPSED_LINES,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { result ->
                if (!expanded) {
                    hasOverflow = result.hasVisualOverflow
                }
            },
        )
        if (hasOverflow || expanded) {
            TextButton(
                onClick = { expanded = !expanded },
                modifier = Modifier.align(Alignment.End),
            ) {
                Text(if (expanded) "Show less" else "Read more")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GenresAndTagsBlock(
    genres: ImmutableList<String>,
    tags: ImmutableList<AnnouncementTag>,
) {
    var showSpoilers by remember { mutableStateOf(false) }
    val spoilerCount = remember(tags) { tags.count { it.isMediaSpoiler } }
    val visibleTags = remember(tags, showSpoilers) {
        if (showSpoilers) tags else tags.filterNot { it.isMediaSpoiler }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (genres.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                genres.forEach { genre ->
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Text(
                            text = genre,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
        if (visibleTags.isNotEmpty() || spoilerCount > 0) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                visibleTags.forEach { tag ->
                    val container = if (tag.isMediaSpoiler) {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    }
                    val content = if (tag.isMediaSpoiler) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = container,
                    ) {
                        val label = if (tag.rank > 0) "${tag.name} · ${tag.rank}%" else tag.name
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall,
                            color = content,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }
                if (spoilerCount > 0) {
                    FilterChip(
                        selected = showSpoilers,
                        onClick = { showSpoilers = !showSpoilers },
                        leadingIcon = {
                            Icon(
                                imageVector = if (showSpoilers) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        label = {
                            Text(if (showSpoilers) "Hide spoilers" else "Show spoilers ($spoilerCount)")
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun RelationItemCard(
    relation: AnnouncementRelation,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(CARD_CORNER),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!relation.coverImageUrl.isNullOrBlank()) {
                AnnouncementCover(
                    url = relation.coverImageUrl,
                    contentDescription = relation.title,
                    placeholder = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.size(width = RELATION_THUMB_WIDTH, height = RELATION_THUMB_HEIGHT),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(width = RELATION_THUMB_WIDTH, height = RELATION_THUMB_HEIGHT)
                        .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Movie,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 14.dp),
            ) {
                Text(
                    text = AnnouncementTextBuilder.relationLabel(relation.relationType).uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = relation.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
                val meta = buildString {
                    relation.format?.let { append(AnnouncementTextBuilder.formatLabel(it)) }
                    relation.expectedYear?.let {
                        if (isNotEmpty()) append(" · ")
                        append(it)
                    }
                }
                if (meta.isNotEmpty()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }

            Icon(
                imageVector = if (relation.mediaType == "ANIME") {
                    Icons.Outlined.Search
                } else {
                    Icons.AutoMirrored.Outlined.OpenInNew
                },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExternalLinksSection(
    links: ImmutableList<AnnouncementExternalLink>,
    anilistUrl: String,
    mediaId: Int,
    onOpenUrl: (String) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (mediaId > 0) {
            Surface(
                onClick = { onOpenUrl(anilistUrl) },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "AniList",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
        links.forEach { link ->
            val accent = link.color.parseHexColor() ?: MaterialTheme.colorScheme.secondary
            Surface(
                onClick = { onOpenUrl(link.url) },
                shape = CircleShape,
                color = accent.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, accent.copy(alpha = BORDER_ALPHA)),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = link.site,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun DetailSectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 24.dp, bottom = 8.dp),
    )
}

@Composable
private fun DetailBackButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = Color.Black.copy(alpha = 0.42f),
        contentColor = Color.White,
        modifier = modifier.size(40.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                contentDescription = "Back",
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
private fun SourceChooserDialog(
    query: String,
    extensions: ImmutableList<Extension.Installed>,
    onDismiss: () -> Unit,
    onSelectExtension: (Extension.Installed) -> Unit,
    onSearchAllSources: () -> Unit,
) {
    val sorted = remember(extensions) { extensions.sortedBy { it.name.lowercase() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Search related anime") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Choose a source to search for “$query”.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(4.dp))
                sorted.forEach { extension ->
                    Surface(
                        onClick = { onSelectExtension(extension) },
                        shape = RoundedCornerShape(TILE_CORNER),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = extension.name,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        )
                    }
                }
                if (sorted.isEmpty()) {
                    Text(
                        text = "No installed anime extensions were found.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                FilledTonalButton(
                    onClick = onSearchAllSources,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Search all sources")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
