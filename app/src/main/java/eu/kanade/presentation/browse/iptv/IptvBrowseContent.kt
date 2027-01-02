package eu.kanade.presentation.browse.iptv

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.AppBarTitle
import eu.kanade.presentation.components.SearchToolbar
import eu.kanade.tachiyomi.data.iptv.IptvChannel
import eu.kanade.tachiyomi.data.iptv.IptvChannelMeta
import eu.kanade.tachiyomi.data.iptv.IptvMeasuredQuality
import eu.kanade.tachiyomi.data.iptv.IptvQualityFilter
import eu.kanade.tachiyomi.data.iptv.IptvRepoUrlHelper
import eu.kanade.tachiyomi.data.iptv.IptvRepository
import eu.kanade.tachiyomi.data.iptv.IptvSortOrder
import eu.kanade.tachiyomi.data.iptv.IptvStreamTypeFilter
import eu.kanade.tachiyomi.data.iptv.IptvViewMode
import eu.kanade.tachiyomi.data.iptv.IptvWorkScheduler
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.yield
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.text.NumberFormat
import java.util.Locale

private const val GROUP_ALL_SENTINEL = "__iptv_all_groups__"
private const val SEARCH_DEBOUNCE_MS = 150L
private const val MIN_QUALITY_LOW_BITRATE_HIGHLIGHT = 0
private const val INITIAL_RENDER_LIMIT = 90
private const val RENDER_PAGE_STEP = 90
private const val RENDER_PREFETCH_THRESHOLD = 20
private const val INDEX_CHUNK_SIZE = 512

private enum class IptvScopeFilter(val label: String) {
    ALL("All"),
    FAVORITES("Favorites"),
    RECENT("Recent"),
}

@Immutable
private data class IndexedChannel(
    val channel: IptvChannel,
    val displayName: String,
    val displayNameLower: String,
    val subtitle: String,
    val recMeta: String,
    val qualityHeight: Int,
    val qualityBadge: String?,
    val isQualityVerified: Boolean,
    val isLowBitrate: Boolean,
    val langCodes: Set<String>,
    val countryCodes: Set<String>,
    val countryCode: String?,
    val isUndefinedGroup: Boolean,
)

@Immutable
private data class IptvUiSnapshot(
    val totalIndexedCount: Int = 0,
    val repoCounts: Map<String, Int> = emptyMap(),
    val availableLanguages: List<Pair<String, Int>> = emptyList(),
    val availableCountries: List<Pair<String, Int>> = emptyList(),
    val filteredWithoutGroup: List<IndexedChannel> = emptyList(),
    val groups: List<Pair<String, Int>> = listOf(GROUP_ALL_SENTINEL to 0),
    val recommended: List<IndexedChannel> = emptyList(),
    val isComputing: Boolean = false,
    val hasReadySnapshot: Boolean = false,
    val appliedQuery: String = "",
    val isSourceComplete: Boolean = false,
)

private fun indexIptvChannel(ch: IptvChannel): IndexedChannel {
    val displayName = IptvChannelMeta.cleanDisplayName(ch.name)
    val displayNameLower = displayName.lowercase(Locale.US)
    val metaQh = IptvChannelMeta.parseResolutionHeight(ch.resolution, ch.qualityLabel)
    val effQh = if (metaQh > 0) metaQh else IptvChannelMeta.extractQualityHeight(ch.name)
    val hasMeta = metaQh > MIN_QUALITY_LOW_BITRATE_HIGHLIGHT
    val langCodes = IptvChannelMeta.extractLanguageCodes(ch.language)
    val countryCodes = IptvChannelMeta.extractCountryCodes(ch.country)
    val countryCode = countryCodes.firstOrNull()
    val isUndefinedGroup = IptvChannelMeta.isUndefinedGroup(ch.groupTitle)

    val subtitleParts = ArrayList<String>(3)
    if (!isUndefinedGroup && ch.groupTitle.isNotBlank()) subtitleParts.add(ch.groupTitle)
    if (countryCode != null) subtitleParts.add(countryCode)
    if (langCodes.isNotEmpty()) {
        val langLabel = langCodes.take(2).joinToString("/") { it.uppercase(Locale.US) }
        subtitleParts.add(langLabel)
    }
    val subtitle = if (subtitleParts.isEmpty()) "" else subtitleParts.joinToString(" · ")

    val firstLang = langCodes.firstOrNull()?.uppercase(Locale.US)
    val recMeta = when {
        countryCode != null && firstLang != null -> "$countryCode · $firstLang"
        countryCode != null -> countryCode
        firstLang != null -> firstLang
        else -> ""
    }

    return IndexedChannel(
        channel = ch,
        displayName = displayName,
        displayNameLower = displayNameLower,
        subtitle = subtitle,
        recMeta = recMeta,
        qualityHeight = effQh,
        qualityBadge = IptvChannelMeta.formatAccurateQualityBadge(effQh, isVerified = hasMeta),
        isQualityVerified = hasMeta,
        isLowBitrate = false,
        langCodes = langCodes,
        countryCodes = countryCodes,
        countryCode = countryCode,
        isUndefinedGroup = isUndefinedGroup,
    )
}

private fun formatCompactCount(count: Int): String = when {
    count >= 10_000 -> "${count / 1000}k"
    count >= 1_000 -> String.format(Locale.US, "%.1fk", count / 1000.0).removeSuffix(".0k").let {
        if (it.endsWith("k")) it else "${it}k"
    }
    else -> count.toString()
}

private fun sortWithPrecomputedScores(
    list: List<IndexedChannel>,
    settings: eu.kanade.tachiyomi.data.iptv.IptvFilterSettings,
    effectiveCountry: String?,
): List<IndexedChannel> {
    if (list.size <= 1) return list
    val scored = ArrayList<Pair<IndexedChannel, Int>>(list.size)
    for (ic in list) {
        val score = IptvChannelMeta.recommendationScore(
            channel = ic.channel,
            settings = settings,
            effectiveCountry = effectiveCountry,
            qualityHeight = ic.qualityHeight,
            langCodes = ic.langCodes,
            countryCodes = ic.countryCodes,
            isUndefined = ic.isUndefinedGroup,
        )
        scored.add(ic to score)
    }
    scored.sortByDescending { it.second }
    return scored.map { it.first }
}

private fun buildRecommended(
    filteredWithoutGroup: List<IndexedChannel>,
    settings: eu.kanade.tachiyomi.data.iptv.IptvFilterSettings,
    effectiveCountry: String?,
): List<IndexedChannel> {
    if (effectiveCountry == null && settings.preferredLanguages.isEmpty()) return emptyList()
    val candidates = ArrayList<Pair<IndexedChannel, Int>>()
    for (ic in filteredWithoutGroup) {
        val matchCountry = !effectiveCountry.isNullOrBlank() && effectiveCountry in ic.countryCodes
        val matchLang = settings.preferredLanguages.isNotEmpty() && ic.langCodes.any { it in settings.preferredLanguages }
        if (matchCountry || matchLang) {
            val score = IptvChannelMeta.recommendationScore(
                channel = ic.channel,
                settings = settings,
                effectiveCountry = effectiveCountry,
                qualityHeight = ic.qualityHeight,
                langCodes = ic.langCodes,
                countryCodes = ic.countryCodes,
                isUndefined = ic.isUndefinedGroup,
            )
            candidates.add(ic to score)
        }
    }
    if (candidates.isEmpty()) return emptyList()
    candidates.sortByDescending { it.second }
    return candidates.take(12).map { it.first }
}

@Composable
fun IptvBrowseContent(
    onSwitchToRegular: () -> Unit,
    onManageRepos: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember { Injekt.get<IptvRepository>() }
    val repos by repository.repos.collectAsState()
    val channels by repository.channels.collectAsState()
    val favoriteIds by repository.favoriteIds.collectAsState()
    val recentIds by repository.recentIds.collectAsState()
    val isRefreshing by repository.isRefreshing.collectAsState()
    val settings by repository.settings.collectAsState()
    val geoInfo by repository.geoInfo.collectAsState()
    val isDetectingLocation by repository.isDetectingLocation.collectAsState()
    val qualityMap by repository.qualityMap.collectAsState()
    val isLoadingCache by repository.isLoadingCache.collectAsState()

    var searchQuery by rememberSaveable { mutableStateOf<String?>(null) }
    var debouncedQuery by remember { mutableStateOf("") }
    var scopeFilterName by rememberSaveable { mutableStateOf(IptvScopeFilter.ALL.name) }
    var selectedRepoId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedGroup by rememberSaveable { mutableStateOf(GROUP_ALL_SENTINEL) }
    var showRepoMenu by remember { mutableStateOf(false) }
    var showFilterSheet by remember { mutableStateOf(false) }

    LaunchedEffect(searchQuery) {
        val raw = searchQuery?.trim().orEmpty()
        if (raw.isEmpty()) {
            debouncedQuery = ""
        } else {
            delay(SEARCH_DEBOUNCE_MS)
            debouncedQuery = raw
        }
    }

    val nf = remember { NumberFormat.getIntegerInstance() }
    val scopeFilter = remember(scopeFilterName) {
        IptvScopeFilter.entries.firstOrNull { it.name == scopeFilterName } ?: IptvScopeFilter.ALL
    }
    val effectiveCountry = remember(settings, geoInfo) { settings.effectiveCountry(geoInfo) }
    val activeFilterCount = remember(settings) { settings.activeFilterCount() }

    LaunchedEffect(repository) {
        repository.ensureLoaded()
        if (repository.settings.value.ipRecommendationsEnabled) launch { repository.refreshIpGeo() }
    }

    val visibleRepos = remember(repos) { repos.filter { it.isVisible } }
    LaunchedEffect(visibleRepos, selectedRepoId) {
        if (selectedRepoId != null && visibleRepos.none { it.id == selectedRepoId }) selectedRepoId = null
    }

    // Index raw channels on the bounded low-priority compute pool; publish an initial slice fast
    // on cold start and yield periodically so UI rendering and playback never stutter.
    var baseIndexedAll by remember { mutableStateOf<List<IndexedChannel>>(emptyList()) }
    var indexedChannelsRef by remember { mutableStateOf<List<eu.kanade.tachiyomi.data.iptv.IptvChannel>?>(null) }
    LaunchedEffect(channels) {
        val prev = baseIndexedAll
        val source = channels
        if (source.isEmpty()) {
            baseIndexedAll = emptyList()
            indexedChannelsRef = source
            return@LaunchedEffect
        }
        val firstSliceReady = if (prev.isEmpty() && source.size > INITIAL_RENDER_LIMIT * 2) {
            val head = withContext(IptvWorkScheduler.computeDispatcher) {
                val n = INITIAL_RENDER_LIMIT.coerceAtMost(source.size)
                val out = ArrayList<IndexedChannel>(n)
                for (i in 0 until n) out.add(indexIptvChannel(source[i]))
                out
            }
            baseIndexedAll = head
            head
        } else {
            emptyList()
        }
        val indexed = withContext(IptvWorkScheduler.computeDispatcher) {
            val ctx = currentCoroutineContext()
            val reuseSource = if (prev.isNotEmpty()) prev else firstSliceReady
            val reuseById = if (reuseSource.isEmpty()) null else HashMap<String, IndexedChannel>(reuseSource.size).also { map ->
                for (ic in reuseSource) map[ic.channel.id] = ic
            }
            val out = ArrayList<IndexedChannel>(source.size)
            for (i in source.indices) {
                if ((i and (INDEX_CHUNK_SIZE - 1)) == 0 && i > 0) {
                    ctx.ensureActive()
                    yield()
                }
                val ch = source[i]
                val existing = reuseById?.get(ch.id)
                if (existing != null &&
                    existing.channel.name == ch.name &&
                    existing.channel.groupTitle == ch.groupTitle &&
                    existing.channel.country == ch.country &&
                    existing.channel.language == ch.language &&
                    existing.channel.resolution == ch.resolution &&
                    existing.channel.qualityLabel == ch.qualityLabel
                ) {
                    out.add(if (existing.channel == ch) existing else existing.copy(channel = ch))
                } else {
                    out.add(indexIptvChannel(ch))
                }
            }
            out
        }
        baseIndexedAll = indexed
        indexedChannelsRef = source
    }

    // Only re-run the list pipeline when favorites/recents actually affect the active scope.
    val effectiveFavorites = if (scopeFilter == IptvScopeFilter.FAVORITES) favoriteIds else emptySet()
    val effectiveRecents = if (scopeFilter == IptvScopeFilter.RECENT) recentIds else emptyList()

    // Keep previous UI snapshot while recomputing filters/facets/sorting on the bounded low-priority compute pool.
    var uiSnapshot by remember { mutableStateOf(IptvUiSnapshot()) }
    LaunchedEffect(
        baseIndexedAll,
        indexedChannelsRef,
        isLoadingCache,
        isRefreshing,
        qualityMap,
        selectedRepoId,
        scopeFilter,
        effectiveFavorites,
        effectiveRecents,
        settings,
        effectiveCountry,
        debouncedQuery,
    ) {
        // Capture immutable snapshots before switching dispatchers so mid-loop Compose state updates can never race.
        val indexSnapshot = baseIndexedAll
        val qualitySnapshot = qualityMap
        val isIndexedReady = indexSnapshot.isNotEmpty() || (indexedChannelsRef != null && channels.isEmpty() && !isLoadingCache && !isRefreshing)
        val isSourceComplete = indexedChannelsRef === channels && !isLoadingCache && !isRefreshing && indexSnapshot.isNotEmpty()
        val needsFavs = scopeFilter == IptvScopeFilter.FAVORITES
        val needsRecent = scopeFilter == IptvScopeFilter.RECENT
        uiSnapshot = uiSnapshot.copy(isComputing = indexSnapshot.isNotEmpty())
        val next = withContext(IptvWorkScheduler.computeDispatcher) {
            val ctx = currentCoroutineContext()
            val indexedAll = if (qualitySnapshot.isEmpty()) {
                indexSnapshot
            } else {
                var patched: ArrayList<IndexedChannel>? = null
                for (i in indexSnapshot.indices) {
                    val ic = indexSnapshot[i]
                    val q: IptvMeasuredQuality? = qualitySnapshot[ic.channel.id]
                    if (q != null && q.height > 0) {
                        if (patched == null) {
                            patched = ArrayList(indexSnapshot)
                        }
                        val lowBr = IptvChannelMeta.isLowBitrateForHeight(q.height, q.bitrateKbps)
                        patched[i] = ic.copy(
                            qualityHeight = q.height,
                            qualityBadge = IptvChannelMeta.formatAccurateQualityBadge(q.height, isVerified = true, bitrateKbps = q.bitrateKbps),
                            isQualityVerified = true,
                            isLowBitrate = lowBr,
                        )
                    }
                }
                patched ?: indexSnapshot
            }
            ctx.ensureActive()

            val repoCounts = HashMap<String, Int>()
            for (ic in indexedAll) {
                val rid = ic.channel.repoId
                repoCounts[rid] = (repoCounts[rid] ?: 0) + 1
            }

            val byRepo = if (selectedRepoId == null) {
                indexedAll
            } else {
                indexedAll.filter { it.channel.repoId == selectedRepoId }
            }
            ctx.ensureActive()

            val langCounts = HashMap<String, Int>()
            val countryCounts = HashMap<String, Int>()
            for (ic in byRepo) {
                for (l in ic.langCodes) langCounts[l] = (langCounts[l] ?: 0) + 1
                for (c in ic.countryCodes) countryCounts[c] = (countryCounts[c] ?: 0) + 1
            }
            val availableLanguages = langCounts.entries.sortedByDescending { it.value }.map { it.key to it.value }
            val availableCountries = countryCounts.entries.sortedByDescending { it.value }.map { it.key to it.value }
            yield()

            val scopedIndexed = when {
                needsFavs -> byRepo.filter { it.channel.id in effectiveFavorites }
                needsRecent -> {
                    val byId = HashMap<String, IndexedChannel>(byRepo.size)
                    for (ic in byRepo) byId[ic.channel.id] = ic
                    effectiveRecents.mapNotNull { byId[it] }
                }
                else -> byRepo
            }

            val q = debouncedQuery
            var list = scopedIndexed.filter { ic ->
                val ch = ic.channel
                if (settings.streamType == IptvStreamTypeFilter.LIVE_ONLY && ch.isVod) return@filter false
                if (settings.streamType == IptvStreamTypeFilter.VOD_ONLY && !ch.isVod) return@filter false
                if (settings.minQuality.minHeight > 0 && ic.qualityHeight < settings.minQuality.minHeight) return@filter false
                if (settings.hideUndefinedGroups && ic.isUndefinedGroup) return@filter false
                if (settings.hideWithoutLogos && ch.logoUrl.isNullOrBlank()) return@filter false
                if (settings.selectedCountries.isNotEmpty() && ic.countryCodes.none { it in settings.selectedCountries }) return@filter false
                if (settings.strictLanguageFilter && settings.preferredLanguages.isNotEmpty() && ic.langCodes.none { it in settings.preferredLanguages }) return@filter false
                if (q.isNotEmpty()) {
                    val matches = ch.name.contains(q, ignoreCase = true) ||
                        ic.displayName.contains(q, ignoreCase = true) ||
                        ch.groupTitle.contains(q, ignoreCase = true) ||
                        ic.countryCodes.any { it.contains(q, ignoreCase = true) } ||
                        ch.country?.contains(q, ignoreCase = true) == true ||
                        ch.language?.contains(q, ignoreCase = true) == true ||
                        ch.tvgId?.contains(q, ignoreCase = true) == true
                    if (!matches) return@filter false
                }
                true
            }

            if (settings.deduplicateByName) {
                val bestByName = LinkedHashMap<String, IndexedChannel>(list.size)
                for (ic in list) {
                    val key = ic.displayNameLower
                    val existing = bestByName[key]
                    if (existing == null) {
                        bestByName[key] = ic
                    } else {
                        val existingRank = existing.qualityHeight * 10 + (if (existing.channel.logoUrl.isNullOrBlank()) 0 else 2) + (if (existing.channel.isVod) 0 else 1)
                        val candidateRank = ic.qualityHeight * 10 + (if (ic.channel.logoUrl.isNullOrBlank()) 0 else 2) + (if (ic.channel.isVod) 0 else 1)
                        if (candidateRank > existingRank) bestByName[key] = ic
                    }
                }
                list = ArrayList(bestByName.values)
            }

            ctx.ensureActive()
            yield()
            val sorted = if (scopeFilter == IptvScopeFilter.RECENT) {
                list
            } else {
                when (settings.sortOrder) {
                    IptvSortOrder.SMART -> sortWithPrecomputedScores(list, settings, effectiveCountry)
                    IptvSortOrder.NAME_ASC -> list.sortedBy { it.displayNameLower }
                    IptvSortOrder.NUMBER -> list.sortedBy { it.channel.number }
                    IptvSortOrder.QUALITY -> list.sortedWith(compareByDescending<IndexedChannel> { it.qualityHeight }.thenBy { it.displayNameLower })
                    IptvSortOrder.COUNTRY -> list.sortedWith(compareBy<IndexedChannel> { it.countryCode ?: "ZZ" }.thenBy { it.displayNameLower })
                }
            }

            val groupCounts = HashMap<String, Int>()
            for (ic in sorted) {
                val g = ic.channel.groupTitle
                groupCounts[g] = (groupCounts[g] ?: 0) + 1
            }
            val groups = ArrayList<Pair<String, Int>>(groupCounts.size + 1)
            groups.add(GROUP_ALL_SENTINEL to sorted.size)
            groupCounts.entries.sortedByDescending { it.value }.forEach { groups.add(it.key to it.value) }

            val recommended = buildRecommended(sorted, settings, effectiveCountry)

            IptvUiSnapshot(
                totalIndexedCount = indexedAll.size,
                repoCounts = repoCounts,
                availableLanguages = availableLanguages,
                availableCountries = availableCountries,
                filteredWithoutGroup = sorted,
                groups = groups,
                recommended = recommended,
                isComputing = false,
                hasReadySnapshot = isIndexedReady,
                appliedQuery = debouncedQuery,
                isSourceComplete = isSourceComplete,
            )
        }
        uiSnapshot = next
    }

    val filteredWithoutGroup = uiSnapshot.filteredWithoutGroup
    val groups = uiSnapshot.groups
    val recommended = uiSnapshot.recommended
    val repoCounts = uiSnapshot.repoCounts
    val availableLanguages = uiSnapshot.availableLanguages
    val availableCountries = uiSnapshot.availableCountries

    LaunchedEffect(
        uiSnapshot.isSourceComplete,
        uiSnapshot.isComputing,
        uiSnapshot.appliedQuery,
        groups,
        selectedGroup,
        searchQuery,
    ) {
        if (
            uiSnapshot.isSourceComplete &&
            !uiSnapshot.isComputing &&
            searchQuery.isNullOrBlank() &&
            uiSnapshot.appliedQuery.isEmpty() &&
            selectedGroup != GROUP_ALL_SENTINEL &&
            groups.none { it.first == selectedGroup }
        ) {
            selectedGroup = GROUP_ALL_SENTINEL
        }
    }

    // Group chip switching is instant and stays off-thread for very large lists.
    val filteredChannels by produceState(
        initialValue = if (selectedGroup == GROUP_ALL_SENTINEL) filteredWithoutGroup else emptyList(),
        filteredWithoutGroup,
        selectedGroup,
    ) {
        value = if (selectedGroup == GROUP_ALL_SENTINEL) {
            filteredWithoutGroup
        } else {
            withContext(IptvWorkScheduler.computeDispatcher) {
                filteredWithoutGroup.filter { it.channel.groupTitle == selectedGroup }
            }
        }
    }

    // Progressive lazy window: keep Compose slot tables light on huge playlists and expand smoothly on scroll.
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    var visibleLimit by remember { mutableIntStateOf(INITIAL_RENDER_LIMIT) }
    LaunchedEffect(selectedRepoId, scopeFilter, selectedGroup, debouncedQuery, settings.sortOrder, settings.viewMode) {
        visibleLimit = INITIAL_RENDER_LIMIT
    }
    val displayedChannels = remember(filteredChannels, visibleLimit) {
        if (filteredChannels.size <= visibleLimit) filteredChannels else filteredChannels.subList(0, visibleLimit)
    }
    LaunchedEffect(listState, filteredChannels.size, settings.viewMode) {
        if (settings.viewMode == IptvViewMode.GRID) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= (info.totalItemsCount - RENDER_PREFETCH_THRESHOLD) && info.totalItemsCount > 0
        }
            .distinctUntilChanged()
            .filter { it }
            .collect {
                if (visibleLimit < filteredChannels.size) {
                    visibleLimit = (visibleLimit + RENDER_PAGE_STEP).coerceAtMost(filteredChannels.size)
                }
            }
    }
    LaunchedEffect(gridState, filteredChannels.size, settings.viewMode) {
        if (settings.viewMode != IptvViewMode.GRID) return@LaunchedEffect
        snapshotFlow {
            val info = gridState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= (info.totalItemsCount - RENDER_PREFETCH_THRESHOLD) && info.totalItemsCount > 0
        }
            .distinctUntilChanged()
            .filter { it }
            .collect {
                if (visibleLimit < filteredChannels.size) {
                    visibleLimit = (visibleLimit + RENDER_PAGE_STEP).coerceAtMost(filteredChannels.size)
                }
            }
    }

    fun playChannel(ic: IndexedChannel) {
        val channel = ic.channel
        if (!IptvRepoUrlHelper.isAllowedStreamUrl(channel.streamUrl)) {
            context.toast("Unsupported stream URL scheme")
            return
        }
        IptvWorkScheduler.markPlayerLaunching()
        val headers = buildMap {
            channel.userAgent?.let { put("User-Agent", it) }
            channel.referrer?.let { put("Referer", it) }
            channel.origin?.let { put("Origin", it) }
        }
        val intent = PlayerActivity.newDirectIntent(
            context = context,
            title = ic.displayName,
            videoUrl = channel.streamUrl,
            sourceLabel = channel.repoName.ifBlank { "IPTV" },
            headers = headers,
            isIptv = true,
            isLiveStream = !channel.isVod,
            iptvLatencyProfile = settings.latencyProfile.name,
            iptvAutoReconnect = settings.autoReconnect,
            iptvLiveCatchUp = settings.liveCatchUp,
            iptvPreferHwDec = settings.preferHardwareDecoding,
            iptvChannelId = channel.id,
        )
        context.startActivity(intent)
        repository.scheduleRecent(channel.id)
    }

    fun playExternal(channel: IptvChannel) {
        if (!IptvRepoUrlHelper.isAllowedStreamUrl(channel.streamUrl)) {
            context.toast("Unsupported stream URL scheme")
            return
        }
        val mime = if (channel.streamUrl.substringBefore('?').endsWith(".m3u8", true)) "application/x-mpegURL" else "video/*"
        val headerPairs = buildList {
            channel.userAgent?.let { add("User-Agent"); add(it) }
            channel.referrer?.let { add("Referer"); add(it) }
            channel.origin?.let { add("Origin"); add(it) }
        }
        val extIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(channel.streamUrl), mime)
            if (headerPairs.isNotEmpty()) putExtra("headers", headerPairs.toTypedArray())
            channel.userAgent?.let { putExtra("user-agent", it) }
        }
        runCatching {
            IptvWorkScheduler.markPlayerLaunching(1_500L)
            context.startActivity(Intent.createChooser(extIntent, channel.name))
            repository.scheduleRecent(channel.id)
        }.onFailure { context.toast("No external player found") }
    }

    Scaffold(
        modifier = modifier,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            SearchToolbar(
                titleContent = {
                    val subtitle = if (visibleRepos.isEmpty()) {
                        null
                    } else {
                        buildString {
                            append("${nf.format(filteredChannels.size)} channels")
                            effectiveCountry?.let { append(" · $it") }
                        }
                    }
                    AppBarTitle(title = "Live TV", subtitle = subtitle)
                },
                searchEnabled = visibleRepos.isNotEmpty(),
                searchQuery = searchQuery,
                onChangeSearchQuery = { searchQuery = it },
                actions = {
                    AppBarActions(
                        persistentListOf(
                            AppBar.Action(
                                title = "Filters & Settings",
                                onClick = { showFilterSheet = true },
                                iconContent = {
                                    BadgedBox(
                                        badge = {
                                            if (activeFilterCount > 0) {
                                                Badge(
                                                    containerColor = MaterialTheme.colorScheme.primary,
                                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                                ) {
                                                    Text("$activeFilterCount")
                                                }
                                            }
                                        },
                                    ) {
                                        Icon(Icons.Outlined.Tune, "Filters & Settings")
                                    }
                                },
                            ),
                            AppBar.OverflowAction("Refresh playlists") { scope.launch { repository.refreshAll() } },
                            AppBar.OverflowAction("Manage IPTV sources", onManageRepos),
                            AppBar.OverflowAction("Switch to Extensions", onSwitchToRegular),
                        ),
                    )
                },
            )
        },
    ) { paddingValues ->
        if (visibleRepos.isEmpty()) {
            val hasHiddenSources = repos.isNotEmpty()
            IptvEmptyState(
                title = if (hasHiddenSources) "All IPTV sources are hidden" else "No IPTV sources yet",
                message = if (hasHiddenSources) {
                    "Enable at least one playlist in Manage sources to view Live TV channels."
                } else {
                    "Add an M3U/M3U8 playlist, JSON catalog, or Xtream Codes server to start watching Live TV."
                },
                actionLabel = if (hasHiddenSources) "Manage sources" else "Add source",
                onAction = onManageRepos,
                modifier = Modifier.fillMaxSize().padding(paddingValues),
            )
            return@Scaffold
        }

        Column(modifier = Modifier.fillMaxSize().padding(paddingValues)) {
            if (isRefreshing || isLoadingCache || uiSnapshot.isComputing) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(2.dp))
            }

            // Primary row: calm tonal segmented switcher + compact source dropdown when multiple repos exist.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MaterialTheme.padding.medium, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TonalSegmentedBar(
                    options = IptvScopeFilter.entries,
                    selected = scopeFilter,
                    labelFor = { it.label },
                    onSelect = { scopeFilterName = it.name },
                    modifier = Modifier.weight(1f),
                )

                if (visibleRepos.size > 1) {
                    val cs = MaterialTheme.colorScheme
                    val activeRepoName = visibleRepos.firstOrNull { it.id == selectedRepoId }?.name ?: "All sources"
                    val isScoped = selectedRepoId != null
                    Box {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isScoped) cs.secondaryContainer else cs.surfaceContainerHigh,
                            modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { showRepoMenu = true },
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    activeRepoName,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium,
                                    color = if (isScoped) cs.onSecondaryContainer else cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 104.dp),
                                )
                                Icon(
                                    Icons.Outlined.KeyboardArrowDown,
                                    "Choose source",
                                    tint = if (isScoped) cs.onSecondaryContainer else cs.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        DropdownMenu(expanded = showRepoMenu, onDismissRequest = { showRepoMenu = false }) {
                            val entries = listOf(Triple<String?, String, Int>(null, "All sources", uiSnapshot.totalIndexedCount)) +
                                visibleRepos.map { Triple(it.id, it.name, repoCounts[it.id] ?: 0) }
                            entries.forEachIndexed { idx, (id, name, count) ->
                                if (idx == 1) HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = cs.outlineVariant.copy(alpha = 0.4f))
                                DropdownMenuItem(
                                    text = {
                                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text(
                                                name,
                                                fontWeight = if (selectedRepoId == id) FontWeight.SemiBold else FontWeight.Normal,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            Spacer(Modifier.width(12.dp))
                                            Text(formatCompactCount(count), color = cs.onSurfaceVariant)
                                        }
                                    },
                                    onClick = { selectedRepoId = id; showRepoMenu = false },
                                )
                            }
                        }
                    }
                }
            }

            if (groups.size > 2) {
                val cs = MaterialTheme.colorScheme
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = MaterialTheme.padding.medium, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    itemsIndexed(
                        items = groups,
                        key = { index, item -> if (index == 0) GROUP_ALL_SENTINEL else "grp_${item.first}" },
                        contentType = { _, _ -> "iptv_group" },
                    ) { _, (group, count) ->
                        val selected = selectedGroup == group
                        val fg = if (selected) cs.onSecondaryContainer else cs.onSurfaceVariant
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) cs.secondaryContainer else cs.surfaceContainer,
                            modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { selectedGroup = group },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    if (group == GROUP_ALL_SENTINEL) "All" else group,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = fg,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                                Text(
                                    formatCompactCount(count),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = fg.copy(alpha = if (selected) 0.72f else 0.65f),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }

            // Compact active filter strip (only shown when user has narrowed results).
            val hasQuickTags = settings.streamType != IptvStreamTypeFilter.ALL ||
                settings.minQuality.minHeight > 0 ||
                settings.selectedCountries.isNotEmpty() ||
                (settings.strictLanguageFilter && settings.preferredLanguages.isNotEmpty())
            if (hasQuickTags) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = MaterialTheme.padding.medium, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (settings.streamType != IptvStreamTypeFilter.ALL) {
                        ActiveFilterTag(settings.streamType.label) {
                            scope.launch { repository.updateSettings { it.copy(streamType = IptvStreamTypeFilter.ALL) } }
                        }
                    }
                    if (settings.minQuality.minHeight > 0) {
                        ActiveFilterTag(settings.minQuality.label) {
                            scope.launch { repository.updateSettings { it.copy(minQuality = IptvQualityFilter.ALL) } }
                        }
                    }
                    if (settings.strictLanguageFilter) {
                        settings.preferredLanguages.take(3).forEach { code ->
                            ActiveFilterTag(IptvChannelMeta.formatLanguageLabel(code)) {
                                scope.launch { repository.updateSettings { it.copy(preferredLanguages = it.preferredLanguages - code) } }
                            }
                        }
                    }
                    settings.selectedCountries.take(3).forEach { code ->
                        ActiveFilterTag(IptvChannelMeta.formatCountryLabel(code)) {
                            scope.launch { repository.updateSettings { it.copy(selectedCountries = it.selectedCountries - code) } }
                        }
                    }
                    TextButton(
                        onClick = { scope.launch { repository.resetFilters() } },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        modifier = Modifier.height(28.dp),
                    ) {
                        Text("Clear", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            Spacer(Modifier.height(4.dp))
            if (filteredChannels.isEmpty()) {
                val busy = isRefreshing || isLoadingCache || uiSnapshot.isComputing
                val hasSearch = !searchQuery.isNullOrBlank()
                val emptyMsg = when {
                    busy -> "Syncing channels from your IPTV sources..."
                    hasSearch -> "No channels match \"$searchQuery\"."
                    scopeFilter == IptvScopeFilter.FAVORITES -> "Tap the star on any channel to keep it here."
                    scopeFilter == IptvScopeFilter.RECENT -> "Channels you open will show up here for quick access."
                    activeFilterCount > 0 -> "No channels match your active filters."
                    else -> "No channels loaded yet. Refresh to sync your playlists."
                }
                val emptyAction = when {
                    busy -> null
                    activeFilterCount > 0 && hasSearch -> "Clear search & filters"
                    hasSearch -> "Clear search"
                    activeFilterCount > 0 -> "Clear filters"
                    else -> "Refresh"
                }
                IptvEmptyState(
                    title = if (busy) "Loading channels" else "Nothing here yet",
                    message = emptyMsg,
                    actionLabel = emptyAction,
                    onAction = {
                        scope.launch {
                            if (hasSearch) searchQuery = null
                            if (activeFilterCount > 0) repository.resetFilters() else if (!hasSearch) repository.refreshAll()
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                val showRecs = scopeFilter == IptvScopeFilter.ALL && selectedGroup == GROUP_ALL_SENTINEL && searchQuery.isNullOrBlank() && recommended.isNotEmpty()
                if (settings.viewMode == IptvViewMode.GRID) {
                    LazyVerticalGrid(
                        state = gridState,
                        columns = if (settings.gridColumns in 2..6) GridCells.Fixed(settings.gridColumns) else GridCells.Adaptive(112.dp),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = MaterialTheme.padding.medium, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (showRecs) {
                            item(key = "iptv_recommended_strip_grid", span = { GridItemSpan(maxLineSpan) }, contentType = "iptv_rec_strip") {
                                RecommendedStrip(effectiveCountry, recommended, settings.showResolutionBadges, ::playChannel)
                            }
                        }
                        gridItems(
                            items = displayedChannels,
                            key = { it.channel.id },
                            contentType = { "iptv_grid" },
                        ) { ic ->
                            IptvChannelGridCard(
                                indexed = ic,
                                isFavorite = ic.channel.id in favoriteIds,
                                showBadge = settings.showResolutionBadges,
                                onPlay = { playChannel(ic) },
                                onToggleFavorite = { scope.launch { repository.toggleFavorite(ic.channel.id) } },
                            )
                        }
                    }
                } else {
                    val isCompact = settings.viewMode == IptvViewMode.COMPACT
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = MaterialTheme.padding.medium, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(if (isCompact) 6.dp else 10.dp),
                    ) {
                        if (showRecs) {
                            item(key = "iptv_recommended_strip", contentType = "iptv_rec_strip") {
                                RecommendedStrip(effectiveCountry, recommended, settings.showResolutionBadges, ::playChannel)
                            }
                        }
                        items(
                            items = displayedChannels,
                            key = { it.channel.id },
                            contentType = { "iptv_row" },
                        ) { ic ->
                            IptvChannelRow(
                                indexed = ic,
                                compact = isCompact,
                                showBadge = settings.showResolutionBadges,
                                isFavorite = ic.channel.id in favoriteIds,
                                onPlay = { playChannel(ic) },
                                onToggleFavorite = { scope.launch { repository.toggleFavorite(ic.channel.id) } },
                                onPlayExternal = { playExternal(ic.channel) },
                                onCopyUrl = {
                                    val safe = IptvRepoUrlHelper.redactQueryCredentials(ic.channel.streamUrl)
                                    context.copyToClipboard(safe, safe)
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showFilterSheet) {
        IptvFilterSheet(
            settings = settings,
            geoInfo = geoInfo,
            isDetectingLocation = isDetectingLocation,
            availableLanguages = availableLanguages,
            availableCountries = availableCountries,
            matchedCount = filteredChannels.size,
            onUpdate = { transform ->
                scope.launch {
                    if (!repository.updateSettings(transform)) context.toast("Could not save IPTV settings")
                }
            },
            onDetectLocation = { scope.launch { repository.refreshIpGeo(force = true) } },
            onResetFilters = { scope.launch { repository.resetFilters() } },
            onDismiss = { showFilterSheet = false },
        )
    }
}

@Composable
private fun ActiveFilterTag(label: String, onRemove: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = cs.primaryContainer.copy(alpha = 0.72f),
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onRemove),
    ) {
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, color = cs.onPrimaryContainer, maxLines = 1)
            Icon(Icons.Outlined.Close, "Remove $label", tint = cs.onPrimaryContainer.copy(alpha = 0.8f), modifier = Modifier.size(13.dp))
        }
    }
}

@Composable
private fun LiveStatusDot(isVod: Boolean) {
    val color = if (isVod) MaterialTheme.colorScheme.tertiary else Color(0xFF43A047)
    Box(Modifier.size(6.dp).clip(CircleShape).background(color))
}

@Composable
private fun RecommendedStrip(
    effectiveCountry: String?,
    recommended: List<IndexedChannel>,
    showBadge: Boolean,
    onPlay: (IndexedChannel) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Outlined.Public, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
            Text(
                effectiveCountry?.let { "For ${IptvChannelMeta.formatCountryLabel(it)}" } ?: "Recommended",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(
                items = recommended,
                key = { "rec_${it.channel.id}" },
                contentType = { "iptv_rec" },
            ) { ic ->
                IptvRecommendedCard(ic, showBadge) { onPlay(ic) }
            }
        }
    }
}

@Composable
private fun IptvChannelLogo(
    logoUrl: String?,
    contentDescription: String,
    logoSize: Dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val sizePx = with(LocalDensity.current) { logoSize.roundToPx().coerceAtLeast(1) }
    var loaded by remember(logoUrl) { mutableStateOf(false) }
    val request = remember(logoUrl, sizePx, context) {
        if (logoUrl.isNullOrBlank()) {
            null
        } else {
            ImageRequest.Builder(context)
                .data(logoUrl)
                .memoryCacheKey(logoUrl)
                .diskCacheKey(logoUrl)
                .size(sizePx)
                .crossfade(false)
                .build()
        }
    }
    Box(
        modifier = modifier
            .size(logoSize)
            .clip(RoundedCornerShape(12.dp))
            .background(if (loaded) Color.White.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        if (!loaded) Icon(Icons.Outlined.LiveTv, null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f), modifier = Modifier.size(22.dp))
        if (request != null) {
            AsyncImage(
                model = request,
                contentDescription = contentDescription,
                contentScale = ContentScale.Fit,
                onSuccess = { loaded = true },
                onError = { loaded = false },
                modifier = Modifier.fillMaxSize().padding(6.dp),
            )
        }
    }
}

@Composable
private fun IptvRecommendedCard(
    indexed: IndexedChannel,
    showBadge: Boolean,
    onPlay: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = cs.surfaceContainerHigh,
        modifier = Modifier.width(120.dp).clip(RoundedCornerShape(16.dp)).clickable(onClick = onPlay),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                IptvChannelLogo(indexed.channel.logoUrl, indexed.displayName, 48.dp, Modifier.align(Alignment.Center))
                val recBadge = indexed.qualityBadge
                if (showBadge && recBadge != null) {
                    val bg = if (indexed.isLowBitrate) cs.errorContainer else if (indexed.isQualityVerified) cs.primaryContainer else cs.surfaceContainerHighest
                    val fg = if (indexed.isLowBitrate) cs.onErrorContainer else if (indexed.isQualityVerified) cs.onPrimaryContainer else cs.onSurfaceVariant
                    Surface(shape = RoundedCornerShape(6.dp), color = bg, modifier = Modifier.align(Alignment.TopEnd)) {
                        Text(recBadge, style = MaterialTheme.typography.labelSmall, color = fg, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
                    }
                }
            }
            Text(
                indexed.displayName,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            if (indexed.recMeta.isNotEmpty()) {
                Text(indexed.recMeta, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

@Composable
private fun IptvChannelGridCard(
    indexed: IndexedChannel,
    isFavorite: Boolean,
    showBadge: Boolean,
    onPlay: () -> Unit,
    onToggleFavorite: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = cs.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onPlay),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                IptvChannelLogo(indexed.channel.logoUrl, indexed.displayName, 56.dp, Modifier.align(Alignment.Center))
                IconButton(onClick = onToggleFavorite, modifier = Modifier.align(Alignment.TopEnd).size(26.dp)) {
                    Icon(
                        if (isFavorite) Icons.Outlined.Star else Icons.Outlined.StarOutline,
                        if (isFavorite) "Remove favorite" else "Add favorite",
                        tint = if (isFavorite) cs.primary else cs.onSurfaceVariant.copy(alpha = 0.7f),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Text(
                indexed.displayName,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                val qBadge = indexed.qualityBadge
                LiveStatusDot(indexed.channel.isVod)
                Text(if (indexed.channel.isVod) "VOD" else "LIVE", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                if (showBadge && qBadge != null) {
                    val qColor = if (indexed.isLowBitrate) cs.error else if (indexed.isQualityVerified) cs.primary else cs.onSurfaceVariant
                    Text(
                        "· ${qBadge.replace(" · Low", "!")}",
                        style = MaterialTheme.typography.labelSmall,
                        color = qColor,
                        fontWeight = if (indexed.isQualityVerified) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun IptvChannelRow(
    indexed: IndexedChannel,
    compact: Boolean,
    showBadge: Boolean,
    isFavorite: Boolean,
    onPlay: () -> Unit,
    onToggleFavorite: () -> Unit,
    onPlayExternal: () -> Unit,
    onCopyUrl: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val channel = indexed.channel
    var menuExpanded by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(if (compact) 12.dp else 16.dp)
    Surface(
        shape = shape,
        color = cs.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().clip(shape).clickable(onClick = onPlay),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = if (compact) 8.dp else 12.dp, bottom = if (compact) 8.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IptvChannelLogo(channel.logoUrl, indexed.displayName, if (compact) 38.dp else 48.dp)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    indexed.displayName,
                    style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    LiveStatusDot(channel.isVod)
                    val rowStatus = if (channel.isVod) "VOD" else "LIVE"
                    val rowStatusColor = if (channel.isVod) cs.tertiary else cs.onSurfaceVariant
                    Text(rowStatus, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = rowStatusColor)
                    if (showBadge && indexed.qualityBadge != null) {
                        val bg = if (indexed.isLowBitrate) cs.errorContainer else if (indexed.isQualityVerified) cs.secondaryContainer else cs.surfaceContainerHighest
                        val fg = if (indexed.isLowBitrate) cs.onErrorContainer else if (indexed.isQualityVerified) cs.onSecondaryContainer else cs.onSurfaceVariant
                        Surface(shape = RoundedCornerShape(5.dp), color = bg) {
                            Text(indexed.qualityBadge, style = MaterialTheme.typography.labelSmall, color = fg, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
                        }
                    }
                    if (indexed.subtitle.isNotEmpty()) {
                        Text(
                            "· ${indexed.subtitle}",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            IconButton(onClick = onToggleFavorite) {
                Icon(
                    if (isFavorite) Icons.Outlined.Star else Icons.Outlined.StarOutline,
                    if (isFavorite) "Remove favorite" else "Add favorite",
                    tint = if (isFavorite) cs.primary else cs.onSurfaceVariant,
                )
            }
            Box {
                IconButton(onClick = { menuExpanded = true }) { Icon(Icons.Outlined.MoreVert, "Channel options") }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    DropdownMenuItem(
                        text = { Text("Play in external player") },
                        leadingIcon = { Icon(Icons.AutoMirrored.Outlined.OpenInNew, null) },
                        onClick = { menuExpanded = false; onPlayExternal() },
                    )
                    DropdownMenuItem(
                        text = { Text("Copy stream URL") },
                        leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                        onClick = { menuExpanded = false; onCopyUrl() },
                    )
                }
            }
        }
    }
}

@Composable
private fun IptvEmptyState(
    title: String,
    message: String,
    actionLabel: String?,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.size(64.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.LiveTv, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(30.dp))
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (actionLabel != null) {
            Spacer(Modifier.height(20.dp))
            Button(onClick = onAction, shape = RoundedCornerShape(12.dp)) { Text(actionLabel) }
        }
    }
}
