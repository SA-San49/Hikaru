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
import androidx.compose.foundation.lazy.items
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.AppBarTitle
import eu.kanade.presentation.components.SearchToolbar
import eu.kanade.tachiyomi.data.iptv.IptvChannel
import eu.kanade.tachiyomi.data.iptv.IptvChannelMeta
import eu.kanade.tachiyomi.data.iptv.IptvQualityFilter
import eu.kanade.tachiyomi.data.iptv.IptvRepoUrlHelper
import eu.kanade.tachiyomi.data.iptv.IptvRepository
import eu.kanade.tachiyomi.data.iptv.IptvSortOrder
import eu.kanade.tachiyomi.data.iptv.IptvStreamTypeFilter
import eu.kanade.tachiyomi.data.iptv.IptvViewMode
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.launch
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.text.NumberFormat
import java.util.Locale

private const val GROUP_ALL_SENTINEL = "__iptv_all_groups__"

private enum class IptvScopeFilter(val label: String) {
    ALL("All"),
    FAVORITES("Favorites"),
    RECENT("Recent"),
}

private data class IndexedChannel(
    val channel: IptvChannel,
    val displayName: String,
    val qualityHeight: Int,
    val qualityBadge: String?,
    val langCodes: Set<String>,
    val countryCode: String?,
    val isUndefinedGroup: Boolean,
)

private fun formatCompactCount(count: Int): String = when {
    count >= 10_000 -> "${count / 1000}k"
    count >= 1_000 -> String.format(Locale.US, "%.1fk", count / 1000.0).removeSuffix(".0k").let {
        if (it.endsWith("k")) it else "${it}k"
    }
    else -> count.toString()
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

    var searchQuery by rememberSaveable { mutableStateOf<String?>(null) }
    var scopeFilterName by rememberSaveable { mutableStateOf(IptvScopeFilter.ALL.name) }
    var selectedRepoId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedGroup by rememberSaveable { mutableStateOf(GROUP_ALL_SENTINEL) }
    var showRepoMenu by remember { mutableStateOf(false) }
    var showFilterSheet by remember { mutableStateOf(false) }

    val nf = remember { NumberFormat.getIntegerInstance() }
    val scopeFilter = remember(scopeFilterName) {
        IptvScopeFilter.entries.firstOrNull { it.name == scopeFilterName } ?: IptvScopeFilter.ALL
    }
    val effectiveCountry = remember(settings, geoInfo) { settings.effectiveCountry(geoInfo) }
    val activeFilterCount = remember(settings) { settings.activeFilterCount() }

    LaunchedEffect(repository) {
        repository.ensureLoaded()
        if (repository.settings.value.ipRecommendationsEnabled) repository.refreshIpGeo()
    }

    val visibleRepos = remember(repos) { repos.filter { it.isVisible } }
    LaunchedEffect(visibleRepos, selectedRepoId) {
        if (selectedRepoId != null && visibleRepos.none { it.id == selectedRepoId }) selectedRepoId = null
    }

    // Pre-index metadata once per playlist refresh so filtering 11,000+ channels stays instant.
    val indexedAll = remember(channels) {
        channels.map { ch ->
            val qh = IptvChannelMeta.extractQualityHeight(ch.name)
            IndexedChannel(
                channel = ch,
                displayName = IptvChannelMeta.cleanDisplayName(ch.name),
                qualityHeight = qh,
                qualityBadge = IptvChannelMeta.formatQualityBadge(qh),
                langCodes = IptvChannelMeta.extractLanguageCodes(ch.language),
                countryCode = ch.country?.trim()?.uppercase(Locale.US)?.takeIf { IptvChannelMeta.isValidRegionCode(it) },
                isUndefinedGroup = IptvChannelMeta.isUndefinedGroup(ch.groupTitle),
            )
        }
    }

    val byRepo = remember(indexedAll, selectedRepoId) {
        if (selectedRepoId == null) indexedAll else indexedAll.filter { it.channel.repoId == selectedRepoId }
    }

    // Compute available filter facets from the active playlist scope so counts stay accurate.
    val availableLanguages = remember(byRepo) {
        val counts = HashMap<String, Int>()
        byRepo.forEach { ic -> ic.langCodes.forEach { counts[it] = (counts[it] ?: 0) + 1 } }
        counts.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }
    val availableCountries = remember(byRepo) {
        val counts = HashMap<String, Int>()
        byRepo.forEach { ic -> ic.countryCode?.let { counts[it] = (counts[it] ?: 0) + 1 } }
        counts.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }
    val repoCounts = remember(indexedAll) {
        val counts = HashMap<String, Int>()
        indexedAll.forEach { ic -> counts[ic.channel.repoId] = (counts[ic.channel.repoId] ?: 0) + 1 }
        counts
    }

    val scopedIndexed = remember(byRepo, scopeFilter, favoriteIds, recentIds) {
        when (scopeFilter) {
            IptvScopeFilter.ALL -> byRepo
            IptvScopeFilter.FAVORITES -> byRepo.filter { it.channel.id in favoriteIds }
            IptvScopeFilter.RECENT -> {
                val byId = byRepo.associateBy { it.channel.id }
                recentIds.mapNotNull { byId[it] }
            }
        }
    }

    val filteredWithoutGroup = remember(scopedIndexed, scopeFilter, settings, effectiveCountry, searchQuery) {
        val query = searchQuery?.trim().orEmpty()
        var list = scopedIndexed.filter { ic ->
            val ch = ic.channel
            if (settings.streamType == IptvStreamTypeFilter.LIVE_ONLY && ch.isVod) return@filter false
            if (settings.streamType == IptvStreamTypeFilter.VOD_ONLY && !ch.isVod) return@filter false
            if (settings.minQuality.minHeight > 0 && ic.qualityHeight < settings.minQuality.minHeight) return@filter false
            if (settings.hideUndefinedGroups && ic.isUndefinedGroup) return@filter false
            if (settings.hideWithoutLogos && ch.logoUrl.isNullOrBlank()) return@filter false
            if (settings.selectedCountries.isNotEmpty() && ic.countryCode !in settings.selectedCountries) return@filter false
            if (settings.strictLanguageFilter && settings.preferredLanguages.isNotEmpty() && ic.langCodes.none { it in settings.preferredLanguages }) return@filter false
            if (query.isNotEmpty()) {
                val matches = ch.name.contains(query, true) ||
                    ic.displayName.contains(query, true) ||
                    ch.groupTitle.contains(query, true) ||
                    ic.countryCode?.contains(query, true) == true ||
                    ch.language?.contains(query, true) == true ||
                    ch.tvgId?.contains(query, true) == true
                if (!matches) return@filter false
            }
            true
        }
        if (settings.deduplicateByName) {
            list = list.groupBy { it.displayName.lowercase(Locale.US) }
                .values.map { dupes ->
                    dupes.maxBy {
                        it.qualityHeight * 10 + (if (it.channel.logoUrl.isNullOrBlank()) 0 else 2) + (if (it.channel.isVod) 0 else 1)
                    }
                }
        }
        if (scopeFilter == IptvScopeFilter.RECENT) {
            list
        } else {
            when (settings.sortOrder) {
                IptvSortOrder.SMART -> list.sortedByDescending {
                    IptvChannelMeta.recommendationScore(it.channel, settings, effectiveCountry, it.qualityHeight, it.langCodes)
                }
                IptvSortOrder.NAME_ASC -> list.sortedBy { it.displayName.lowercase(Locale.US) }
                IptvSortOrder.NUMBER -> list.sortedBy { it.channel.number }
                IptvSortOrder.QUALITY -> list.sortedWith(compareByDescending<IndexedChannel> { it.qualityHeight }.thenBy { it.displayName.lowercase(Locale.US) })
                IptvSortOrder.COUNTRY -> list.sortedWith(compareBy<IndexedChannel> { it.countryCode ?: "ZZ" }.thenBy { it.displayName.lowercase(Locale.US) })
            }
        }
    }

    val groups = remember(filteredWithoutGroup) {
        val counts = HashMap<String, Int>()
        filteredWithoutGroup.forEach { ic -> counts[ic.channel.groupTitle] = (counts[ic.channel.groupTitle] ?: 0) + 1 }
        listOf(GROUP_ALL_SENTINEL to filteredWithoutGroup.size) + counts.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }
    LaunchedEffect(groups, selectedGroup) {
        if (selectedGroup != GROUP_ALL_SENTINEL && groups.none { it.first == selectedGroup }) selectedGroup = GROUP_ALL_SENTINEL
    }

    val filteredChannels = remember(filteredWithoutGroup, selectedGroup) {
        if (selectedGroup == GROUP_ALL_SENTINEL) filteredWithoutGroup else filteredWithoutGroup.filter { it.channel.groupTitle == selectedGroup }
    }

    val recommended = remember(filteredWithoutGroup, settings, effectiveCountry) {
        if (effectiveCountry == null && settings.preferredLanguages.isEmpty()) {
            emptyList()
        } else {
            filteredWithoutGroup
                .filter { ic ->
                    (!effectiveCountry.isNullOrBlank() && ic.countryCode == effectiveCountry) ||
                        (settings.preferredLanguages.isNotEmpty() && ic.langCodes.any { it in settings.preferredLanguages })
                }
                .sortedByDescending { IptvChannelMeta.recommendationScore(it.channel, settings, effectiveCountry, it.qualityHeight, it.langCodes) }
                .take(12)
        }
    }

    fun playChannel(channel: IptvChannel) {
        if (!IptvRepoUrlHelper.isAllowedStreamUrl(channel.streamUrl)) {
            context.toast("Unsupported stream URL scheme")
            return
        }
        scope.launch { repository.recordRecent(channel.id) }
        val headers = buildMap {
            channel.userAgent?.let { put("User-Agent", it) }
            channel.referrer?.let { put("Referer", it) }
            channel.origin?.let { put("Origin", it) }
        }
        val intent = PlayerActivity.newDirectIntent(
            context = context,
            title = IptvChannelMeta.cleanDisplayName(channel.name),
            videoUrl = channel.streamUrl,
            sourceLabel = channel.repoName.ifBlank { "IPTV" },
            headers = headers,
            isIptv = true,
            isLiveStream = !channel.isVod,
            iptvLatencyProfile = settings.latencyProfile.name,
            iptvAutoReconnect = settings.autoReconnect,
            iptvLiveCatchUp = settings.liveCatchUp,
            iptvPreferHwDec = settings.preferHardwareDecoding,
        )
        context.startActivity(intent)
    }

    fun playExternal(channel: IptvChannel) {
        if (!IptvRepoUrlHelper.isAllowedStreamUrl(channel.streamUrl)) {
            context.toast("Unsupported stream URL scheme")
            return
        }
        scope.launch { repository.recordRecent(channel.id) }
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
        runCatching { context.startActivity(Intent.createChooser(extIntent, channel.name)) }
            .onFailure { context.toast("No external player found") }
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
                                                ) { Text("$activeFilterCount") }
                                            }
                                        },
                                    ) {
                                        Icon(Icons.Outlined.Tune, contentDescription = "Filters & Settings")
                                    }
                                },
                            ),
                            AppBar.OverflowAction(
                                title = "Refresh playlists",
                                onClick = { scope.launch { repository.refreshAll() } },
                            ),
                            AppBar.OverflowAction(
                                title = "Manage IPTV sources",
                                onClick = onManageRepos,
                            ),
                            AppBar.OverflowAction(
                                title = "Switch to Extensions",
                                onClick = onSwitchToRegular,
                            ),
                        ),
                    )
                },
            )
        },
    ) { paddingValues ->
        if (visibleRepos.isEmpty()) {
            IptvEmptyState(
                title = "No IPTV sources yet",
                message = "Add an M3U/M3U8 playlist, JSON catalog, or Xtream Codes server to start watching Live TV.",
                actionLabel = "Add source",
                onAction = onManageRepos,
                modifier = Modifier.fillMaxSize().padding(paddingValues),
            )
            return@Scaffold
        }

        Column(modifier = Modifier.fillMaxSize().padding(paddingValues)) {
            if (isRefreshing) {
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
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.weight(1f),
                ) {
                    Row(
                        modifier = Modifier.padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        IptvScopeFilter.entries.forEach { item ->
                            val selected = scopeFilter == item
                            Surface(
                                shape = RoundedCornerShape(9.dp),
                                color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(9.dp))
                                    .clickable { scopeFilterName = item.name },
                            ) {
                                Text(
                                    text = item.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(vertical = 7.dp, horizontal = 4.dp),
                                )
                            }
                        }
                    }
                }

                if (visibleRepos.size > 1) {
                    val activeRepoName = visibleRepos.firstOrNull { it.id == selectedRepoId }?.name ?: "All sources"
                    Box {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (selectedRepoId != null) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { showRepoMenu = true },
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = activeRepoName,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium,
                                    color = if (selectedRepoId != null) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 104.dp),
                                )
                                Icon(
                                    imageVector = Icons.Outlined.KeyboardArrowDown,
                                    contentDescription = "Choose source",
                                    tint = if (selectedRepoId != null) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        DropdownMenu(expanded = showRepoMenu, onDismissRequest = { showRepoMenu = false }) {
                            DropdownMenuItem(
                                text = {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("All sources", fontWeight = if (selectedRepoId == null) FontWeight.SemiBold else FontWeight.Normal)
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Text(formatCompactCount(indexedAll.size), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                },
                                onClick = { selectedRepoId = null; showRepoMenu = false },
                            )
                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                            visibleRepos.forEach { repo ->
                                val count = repoCounts[repo.id] ?: 0
                                DropdownMenuItem(
                                    text = {
                                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text(
                                                text = repo.name,
                                                fontWeight = if (selectedRepoId == repo.id) FontWeight.SemiBold else FontWeight.Normal,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            Spacer(modifier = Modifier.width(12.dp))
                                            Text(formatCompactCount(count), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    },
                                    onClick = { selectedRepoId = repo.id; showRepoMenu = false },
                                )
                            }
                        }
                    }
                }
            }

            // Secondary row: soft borderless category strip (only when playlist has multiple categories).
            if (groups.size > 2) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = MaterialTheme.padding.medium, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    groups.forEach { (group, count) ->
                        val selected = selectedGroup == group
                        val label = if (group == GROUP_ALL_SENTINEL) "All" else group
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { selectedGroup = group },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                                Text(
                                    text = formatCompactCount(count),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.72f) else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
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
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp),
                    ) {
                        Text("Clear", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            if (filteredChannels.isEmpty()) {
                val hasSearch = !searchQuery.isNullOrBlank()
                val emptyMsg = when {
                    isRefreshing -> "Syncing channels from your IPTV sources..."
                    hasSearch -> "No channels match \"$searchQuery\"."
                    scopeFilter == IptvScopeFilter.FAVORITES -> "Tap the star on any channel to keep it here."
                    scopeFilter == IptvScopeFilter.RECENT -> "Channels you open will show up here for quick access."
                    activeFilterCount > 0 -> "No channels match your active filters."
                    else -> "No channels loaded yet. Refresh to sync your playlists."
                }
                IptvEmptyState(
                    title = if (isRefreshing) "Syncing playlists" else "Nothing here yet",
                    message = emptyMsg,
                    actionLabel = when {
                        isRefreshing -> null
                        activeFilterCount > 0 && hasSearch -> "Clear search & filters"
                        hasSearch -> "Clear search"
                        activeFilterCount > 0 -> "Clear filters"
                        else -> "Refresh"
                    },
                    onAction = {
                        scope.launch {
                            if (hasSearch) searchQuery = null
                            if (activeFilterCount > 0) repository.resetFilters()
                            else if (!hasSearch) repository.refreshAll()
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                val showRecs = scopeFilter == IptvScopeFilter.ALL &&
                    selectedGroup == GROUP_ALL_SENTINEL &&
                    searchQuery.isNullOrBlank() &&
                    recommended.isNotEmpty()
                if (settings.viewMode == IptvViewMode.GRID) {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(112.dp),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = MaterialTheme.padding.medium, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (showRecs) {
                            item(key = "iptv_recommended_strip_grid", span = { GridItemSpan(maxLineSpan) }) {
                                RecommendedStrip(
                                    effectiveCountry = effectiveCountry,
                                    recommended = recommended,
                                    showBadge = settings.showResolutionBadges,
                                    onPlay = ::playChannel,
                                )
                            }
                        }
                        gridItems(items = filteredChannels, key = { it.channel.id }) { ic ->
                            IptvChannelGridCard(
                                indexed = ic,
                                isFavorite = ic.channel.id in favoriteIds,
                                showBadge = settings.showResolutionBadges,
                                onPlay = { playChannel(ic.channel) },
                                onToggleFavorite = { scope.launch { repository.toggleFavorite(ic.channel.id) } },
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = MaterialTheme.padding.medium, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(if (settings.viewMode == IptvViewMode.COMPACT) 6.dp else 10.dp),
                    ) {
                        if (showRecs) {
                            item(key = "iptv_recommended_strip") {
                                RecommendedStrip(
                                    effectiveCountry = effectiveCountry,
                                    recommended = recommended,
                                    showBadge = settings.showResolutionBadges,
                                    onPlay = ::playChannel,
                                )
                            }
                        }
                        items(items = filteredChannels, key = { it.channel.id }) { ic ->
                            IptvChannelRow(
                                indexed = ic,
                                compact = settings.viewMode == IptvViewMode.COMPACT,
                                showBadge = settings.showResolutionBadges,
                                isFavorite = ic.channel.id in favoriteIds,
                                onPlay = { playChannel(ic.channel) },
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
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onRemove),
    ) {
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 1,
            )
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = "Remove $label",
                tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                modifier = Modifier.size(13.dp),
            )
        }
    }
}

@Composable
private fun RecommendedStrip(
    effectiveCountry: String?,
    recommended: List<IndexedChannel>,
    showBadge: Boolean,
    onPlay: (IptvChannel) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Outlined.Public, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
            val recTitle = effectiveCountry?.let { "For ${IptvChannelMeta.formatCountryLabel(it)}" } ?: "Recommended"
            Text(recTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(items = recommended, key = { "rec_${it.channel.id}" }) { ic ->
                IptvRecommendedCard(ic, showBadge) { onPlay(ic.channel) }
            }
        }
    }
}

@Composable
private fun IptvChannelLogo(logoUrl: String?, contentDescription: String, modifier: Modifier = Modifier) {
    var loaded by remember(logoUrl) { mutableStateOf(false) }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (loaded) Color.White.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        if (!loaded) {
            Icon(
                imageVector = Icons.Outlined.LiveTv,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(22.dp),
            )
        }
        if (!logoUrl.isNullOrBlank()) {
            AsyncImage(
                model = logoUrl,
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
private fun IptvRecommendedCard(indexed: IndexedChannel, showBadge: Boolean, onPlay: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.width(120.dp).clip(RoundedCornerShape(16.dp)).clickable(onClick = onPlay),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                IptvChannelLogo(indexed.channel.logoUrl, indexed.displayName, Modifier.size(48.dp).align(Alignment.Center))
                if (showBadge && indexed.qualityBadge != null) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.align(Alignment.TopEnd),
                    ) {
                        Text(
                            text = indexed.qualityBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
            }
            Text(
                text = indexed.displayName,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            val meta = listOfNotNull(indexed.countryCode, indexed.langCodes.firstOrNull()?.uppercase(Locale.US)).joinToString(" · ")
            if (meta.isNotEmpty()) {
                Text(meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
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
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onPlay),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                IptvChannelLogo(indexed.channel.logoUrl, indexed.displayName, Modifier.size(56.dp).align(Alignment.Center))
                Icon(
                    imageVector = if (isFavorite) Icons.Outlined.Star else Icons.Outlined.StarOutline,
                    contentDescription = if (isFavorite) "Remove favorite" else "Add favorite",
                    tint = if (isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.7f),
                    modifier = Modifier.size(18.dp).align(Alignment.TopEnd).clip(CircleShape).clickable(onClick = onToggleFavorite),
                )
            }
            Text(
                text = indexed.displayName,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (indexed.channel.isVod) MaterialTheme.colorScheme.tertiary else Color(0xFFE53935)),
                )
                Text(
                    text = if (indexed.channel.isVod) "VOD" else "LIVE",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (showBadge && indexed.qualityBadge != null) {
                    Text(
                        text = "· ${indexed.qualityBadge}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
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
    val channel = indexed.channel
    var menuExpanded by remember { mutableStateOf(false) }
    val subtitle = remember(indexed) {
        buildList {
            if (!indexed.isUndefinedGroup) add(channel.groupTitle)
            indexed.countryCode?.let { add(it) }
            if (indexed.langCodes.isNotEmpty()) add(indexed.langCodes.take(2).joinToString("/") { it.uppercase(Locale.US) })
        }.joinToString(" · ")
    }

    Surface(
        shape = RoundedCornerShape(if (compact) 12.dp else 16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(if (compact) 12.dp else 16.dp)).clickable(onClick = onPlay),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = if (compact) 8.dp else 12.dp, bottom = if (compact) 8.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IptvChannelLogo(channel.logoUrl, indexed.displayName, Modifier.size(if (compact) 38.dp else 48.dp))
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = indexed.displayName,
                    style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (channel.isVod) MaterialTheme.colorScheme.tertiary else Color(0xFFE53935)),
                    )
                    Text(
                        text = if (channel.isVod) "VOD" else "LIVE",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (channel.isVod) MaterialTheme.colorScheme.tertiary else Color(0xFFEF5350),
                    )
                    if (showBadge && indexed.qualityBadge != null) {
                        Surface(shape = RoundedCornerShape(5.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                            Text(
                                text = indexed.qualityBadge,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                    if (subtitle.isNotEmpty()) {
                        Text(
                            text = "· $subtitle",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            IconButton(onClick = onToggleFavorite) {
                Icon(
                    imageVector = if (isFavorite) Icons.Outlined.Star else Icons.Outlined.StarOutline,
                    contentDescription = if (isFavorite) "Remove favorite" else "Add favorite",
                    tint = if (isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(Icons.Outlined.MoreVert, contentDescription = "Channel options")
                }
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
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.size(64.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.LiveTv, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(30.dp))
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(modifier = Modifier.height(6.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (actionLabel != null) {
            Spacer(modifier = Modifier.height(20.dp))
            Button(onClick = onAction, shape = RoundedCornerShape(12.dp)) { Text(actionLabel) }
        }
    }
}
