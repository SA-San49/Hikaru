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
import eu.kanade.tachiyomi.data.iptv.IptvChannelHealth
import eu.kanade.tachiyomi.data.iptv.IptvHealthStatus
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    val isQualityVerified: Boolean,
    val isLowBitrate: Boolean,
    val health: IptvChannelHealth?,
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
    val healthMap by repository.healthMap.collectAsState()
    val scanProgress by repository.scanProgress.collectAsState()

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
    LaunchedEffect(channels, visibleRepos.size) {
        if (channels.isNotEmpty() && visibleRepos.isNotEmpty()) {
            val favSet = favoriteIds
            val recSet = recentIds.toSet()
            val prioritized = buildList {
                addAll(channels.filter { it.id in favSet || it.id in recSet })
                addAll(channels.filterNot { it.id in favSet || it.id in recSet })
            }
            repository.startHealthScan(prioritized, force = false)
        }
    }

    val visibleRepos = remember(repos) { repos.filter { it.isVisible } }
    LaunchedEffect(visibleRepos, selectedRepoId) {
        if (selectedRepoId != null && visibleRepos.none { it.id == selectedRepoId }) selectedRepoId = null
    }

    // Pre-index metadata once per playlist refresh so filtering 11,000+ channels stays instant.
    val baseIndexedAll = remember(channels) {
        channels.map { ch ->
            val nameQh = IptvChannelMeta.extractQualityHeight(ch.name)
            IndexedChannel(
                channel = ch,
                displayName = IptvChannelMeta.cleanDisplayName(ch.name),
                qualityHeight = nameQh,
                qualityBadge = IptvChannelMeta.formatAccurateQualityBadge(nameQh, isVerified = false),
                isQualityVerified = false,
                isLowBitrate = false,
                health = null,
                langCodes = IptvChannelMeta.extractLanguageCodes(ch.language),
                countryCode = ch.country?.trim()?.uppercase(Locale.US)?.takeIf { IptvChannelMeta.isValidRegionCode(it) },
                isUndefinedGroup = IptvChannelMeta.isUndefinedGroup(ch.groupTitle),
            )
        }
    }
    val indexedAll = remember(baseIndexedAll, healthMap) {
        if (healthMap.isEmpty()) baseIndexedAll
        else baseIndexedAll.map { ic ->
            val h = healthMap[ic.channel.id] ?: return@map ic
            val verified = h.measuredHeight > 0
            val effQh = if (verified) h.measuredHeight else ic.qualityHeight
            val lowBr = verified && IptvChannelMeta.isLowBitrateForHeight(effQh, h.measuredBitrateKbps)
            ic.copy(
                qualityHeight = effQh,
                qualityBadge = IptvChannelMeta.formatAccurateQualityBadge(effQh, verified, h.measuredBitrateKbps),
                isQualityVerified = verified,
                isLowBitrate = lowBr,
                health = h,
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

    val filteredWithoutGroup by produceState(
        if (settings.activeFilterCount() == 0 && searchQuery.isNullOrBlank()) scopedIndexed else emptyList(),
        scopedIndexed, scopeFilter, settings, effectiveCountry, searchQuery,
    ) {
        value = withContext(Dispatchers.Default) {
            val query = searchQuery?.trim().orEmpty()
            var list = scopedIndexed.filter { ic ->
            val ch = ic.channel
            if (settings.streamType == IptvStreamTypeFilter.LIVE_ONLY && ch.isVod) return@filter false
            if (settings.streamType == IptvStreamTypeFilter.VOD_ONLY && !ch.isVod) return@filter false
            if (settings.minQuality.minHeight > 0 && ic.qualityHeight < settings.minQuality.minHeight) return@filter false
            if (settings.hideUndefinedGroups && ic.isUndefinedGroup) return@filter false
            if (settings.hideWithoutLogos && ch.logoUrl.isNullOrBlank()) return@filter false
            if (settings.hideOfflineChannels && ic.health?.status == IptvHealthStatus.OFFLINE) return@filter false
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
                    val healthBoost = when (it.health?.status) {
                        IptvHealthStatus.ONLINE -> 60
                        IptvHealthStatus.SLOW -> 20
                        IptvHealthStatus.OFFLINE -> -200
                        else -> 0
                    }
                    IptvChannelMeta.recommendationScore(it.channel, settings, effectiveCountry, it.qualityHeight, it.langCodes) + healthBoost
                }
                IptvSortOrder.NAME_ASC -> list.sortedBy { it.displayName.lowercase(Locale.US) }
                IptvSortOrder.NUMBER -> list.sortedBy { it.channel.number }
                IptvSortOrder.QUALITY -> list.sortedWith(compareByDescending<IndexedChannel> { it.qualityHeight }.thenBy { it.displayName.lowercase(Locale.US) })
                IptvSortOrder.COUNTRY -> list.sortedWith(compareBy<IndexedChannel> { it.countryCode ?: "ZZ" }.thenBy { it.displayName.lowercase(Locale.US) })
            }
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
            iptvChannelId = channel.id,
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
                                    BadgedBox(badge = { if (activeFilterCount > 0) Badge(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) { Text("$activeFilterCount") } }) {
                                        Icon(Icons.Outlined.Tune, "Filters & Settings")
                                    }
                                },
                            ),
                            AppBar.OverflowAction("Refresh playlists") { scope.launch { repository.refreshAll() } },
                            AppBar.OverflowAction(if (scanProgress.isScanning) "Stop health scan" else "Scan channel health") {
                                if (scanProgress.isScanning) repository.cancelHealthScan()
                                else repository.startHealthScan(filteredChannels.map { it.channel } + channels, force = true)
                            },
                            AppBar.OverflowAction("Manage IPTV sources", onManageRepos),
                            AppBar.OverflowAction("Switch to Extensions", onSwitchToRegular),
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
            } else if (scanProgress.isScanning && scanProgress.total > 0) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.padding.medium, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LinearProgressIndicator(progress = { (scanProgress.scanned.toFloat() / scanProgress.total).coerceIn(0f, 1f) }, modifier = Modifier.weight(1f).height(3.dp))
                    Text("${scanProgress.onlineCount} live · ${scanProgress.scanned}/${scanProgress.total}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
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
                        Surface(shape = RoundedCornerShape(12.dp), color = if (isScoped) cs.secondaryContainer else cs.surfaceContainerHigh, modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { showRepoMenu = true }) {
                            Row(modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(activeRepoName, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = if (isScoped) cs.onSecondaryContainer else cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 104.dp))
                                Icon(Icons.Outlined.KeyboardArrowDown, "Choose source", tint = if (isScoped) cs.onSecondaryContainer else cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
                            }
                        }
                        DropdownMenu(expanded = showRepoMenu, onDismissRequest = { showRepoMenu = false }) {
                            val entries = listOf(Triple<String?, String, Int>(null, "All sources", indexedAll.size)) + visibleRepos.map { Triple(it.id, it.name, repoCounts[it.id] ?: 0) }
                            entries.forEachIndexed { idx, (id, name, count) ->
                                if (idx == 1) HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = cs.outlineVariant.copy(alpha = 0.4f))
                                DropdownMenuItem(
                                    text = {
                                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text(name, fontWeight = if (selectedRepoId == id) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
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
                Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = MaterialTheme.padding.medium, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    groups.forEach { (group, count) ->
                        val selected = selectedGroup == group
                        val fg = if (selected) cs.onSecondaryContainer else cs.onSurfaceVariant
                        Surface(shape = RoundedCornerShape(10.dp), color = if (selected) cs.secondaryContainer else cs.surfaceContainer, modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { selectedGroup = group }) {
                            Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(if (group == GROUP_ALL_SENTINEL) "All" else group, style = MaterialTheme.typography.labelMedium, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, color = fg, maxLines = 1, softWrap = false)
                                Text(formatCompactCount(count), style = MaterialTheme.typography.labelSmall, color = fg.copy(alpha = if (selected) 0.72f else 0.65f), maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }

            // Compact active filter strip (only shown when user has narrowed results).
            val hasQuickTags = settings.streamType != IptvStreamTypeFilter.ALL ||
                settings.minQuality.minHeight > 0 ||
                settings.hideOfflineChannels ||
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
                    if (settings.streamType != IptvStreamTypeFilter.ALL) ActiveFilterTag(settings.streamType.label) { scope.launch { repository.updateSettings { it.copy(streamType = IptvStreamTypeFilter.ALL) } } }
                    if (settings.minQuality.minHeight > 0) ActiveFilterTag(settings.minQuality.label) { scope.launch { repository.updateSettings { it.copy(minQuality = IptvQualityFilter.ALL) } } }
                    if (settings.hideOfflineChannels) ActiveFilterTag("Online only") { scope.launch { repository.updateSettings { it.copy(hideOfflineChannels = false) } } }
                    if (settings.strictLanguageFilter) settings.preferredLanguages.take(3).forEach { code -> ActiveFilterTag(IptvChannelMeta.formatLanguageLabel(code)) { scope.launch { repository.updateSettings { it.copy(preferredLanguages = it.preferredLanguages - code) } } } }
                    settings.selectedCountries.take(3).forEach { code -> ActiveFilterTag(IptvChannelMeta.formatCountryLabel(code)) { scope.launch { repository.updateSettings { it.copy(selectedCountries = it.selectedCountries - code) } } } }
                    TextButton(onClick = { scope.launch { repository.resetFilters() } }, contentPadding = PaddingValues(horizontal = 8.dp), modifier = Modifier.height(28.dp)) {
                        Text("Clear", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            Spacer(Modifier.height(4.dp))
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
                val emptyAction = when {
                    isRefreshing -> null
                    activeFilterCount > 0 && hasSearch -> "Clear search & filters"
                    hasSearch -> "Clear search"
                    activeFilterCount > 0 -> "Clear filters"
                    else -> "Refresh"
                }
                IptvEmptyState(
                    title = if (isRefreshing) "Syncing playlists" else "Nothing here yet",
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
                        columns = if (settings.gridColumns in 2..6) GridCells.Fixed(settings.gridColumns) else GridCells.Adaptive(112.dp),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = MaterialTheme.padding.medium, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (showRecs) item(key = "iptv_recommended_strip_grid", span = { GridItemSpan(maxLineSpan) }) {
                            RecommendedStrip(effectiveCountry, recommended, settings.showResolutionBadges, ::playChannel)
                        }
                        gridItems(items = filteredChannels, key = { it.channel.id }) { ic ->
                            IptvChannelGridCard(ic, ic.channel.id in favoriteIds, settings.showResolutionBadges, { playChannel(ic.channel) }) { scope.launch { repository.toggleFavorite(ic.channel.id) } }
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = MaterialTheme.padding.medium, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(if (settings.viewMode == IptvViewMode.COMPACT) 6.dp else 10.dp),
                    ) {
                        if (showRecs) item(key = "iptv_recommended_strip") { RecommendedStrip(effectiveCountry, recommended, settings.showResolutionBadges, ::playChannel) }
                        items(items = filteredChannels, key = { it.channel.id }) { ic ->
                            IptvChannelRow(
                                indexed = ic,
                                compact = settings.viewMode == IptvViewMode.COMPACT,
                                showBadge = settings.showResolutionBadges,
                                isFavorite = ic.channel.id in favoriteIds,
                                onPlay = { playChannel(ic.channel) },
                                onToggleFavorite = { scope.launch { repository.toggleFavorite(ic.channel.id) } },
                                onPlayExternal = { playExternal(ic.channel) },
                                onCopyUrl = { val safe = IptvRepoUrlHelper.redactQueryCredentials(ic.channel.streamUrl); context.copyToClipboard(safe, safe) },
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
    Surface(shape = RoundedCornerShape(8.dp), color = cs.primaryContainer.copy(alpha = 0.72f), modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onRemove)) {
        Row(modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, color = cs.onPrimaryContainer, maxLines = 1)
            Icon(Icons.Outlined.Close, "Remove $label", tint = cs.onPrimaryContainer.copy(alpha = 0.8f), modifier = Modifier.size(13.dp))
        }
    }
}

@Composable
private fun LiveStatusDot(isVod: Boolean, health: IptvChannelHealth?) {
    val color = when (health?.status) {
        IptvHealthStatus.ONLINE -> Color(0xFF43A047)
        IptvHealthStatus.SLOW -> Color(0xFFFFB300)
        IptvHealthStatus.OFFLINE -> Color(0xFFE53935)
        else -> if (isVod) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    }
    Box(Modifier.size(6.dp).clip(CircleShape).background(color))
}

@Composable
private fun RecommendedStrip(effectiveCountry: String?, recommended: List<IndexedChannel>, showBadge: Boolean, onPlay: (IptvChannel) -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Outlined.Public, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
            Text(effectiveCountry?.let { "For ${IptvChannelMeta.formatCountryLabel(it)}" } ?: "Recommended", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(items = recommended, key = { "rec_${it.channel.id}" }) { ic -> IptvRecommendedCard(ic, showBadge) { onPlay(ic.channel) } }
        }
    }
}

@Composable
private fun IptvChannelLogo(logoUrl: String?, contentDescription: String, modifier: Modifier = Modifier) {
    var loaded by remember(logoUrl) { mutableStateOf(false) }
    Box(modifier = modifier.clip(RoundedCornerShape(12.dp)).background(if (loaded) Color.White.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
        if (!loaded) Icon(Icons.Outlined.LiveTv, null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f), modifier = Modifier.size(22.dp))
        if (!logoUrl.isNullOrBlank()) {
            AsyncImage(model = logoUrl, contentDescription = contentDescription, contentScale = ContentScale.Fit, onSuccess = { loaded = true }, onError = { loaded = false }, modifier = Modifier.fillMaxSize().padding(6.dp))
        }
    }
}

@Composable
private fun IptvRecommendedCard(indexed: IndexedChannel, showBadge: Boolean, onPlay: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(16.dp), color = cs.surfaceContainerHigh, modifier = Modifier.width(120.dp).clip(RoundedCornerShape(16.dp)).clickable(onClick = onPlay)) {
        Column(modifier = Modifier.padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(modifier = Modifier.fillMaxWidth()) {
                IptvChannelLogo(indexed.channel.logoUrl, indexed.displayName, Modifier.size(48.dp).align(Alignment.Center))
                val recBadge = indexed.qualityBadge
                if (showBadge && recBadge != null) {
                    val bg = if (indexed.isLowBitrate) cs.errorContainer else if (indexed.isQualityVerified) cs.primaryContainer else cs.surfaceContainerHighest
                    val fg = if (indexed.isLowBitrate) cs.onErrorContainer else if (indexed.isQualityVerified) cs.onPrimaryContainer else cs.onSurfaceVariant
                    Surface(shape = RoundedCornerShape(6.dp), color = bg, modifier = Modifier.align(Alignment.TopEnd)) {
                        Text(recBadge, style = MaterialTheme.typography.labelSmall, color = fg, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
                    }
                }
            }
            Text(indexed.displayName, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            val meta = listOfNotNull(indexed.countryCode, indexed.langCodes.firstOrNull()?.uppercase(Locale.US)).joinToString(" · ")
            if (meta.isNotEmpty()) Text(meta, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1)
        }
    }
}

@Composable
private fun IptvChannelGridCard(indexed: IndexedChannel, isFavorite: Boolean, showBadge: Boolean, onPlay: () -> Unit, onToggleFavorite: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(16.dp), color = cs.surfaceContainerLow, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onPlay)) {
        Column(modifier = Modifier.padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(modifier = Modifier.fillMaxWidth()) {
                IptvChannelLogo(indexed.channel.logoUrl, indexed.displayName, Modifier.size(56.dp).align(Alignment.Center))
                IconButton(onClick = onToggleFavorite, modifier = Modifier.align(Alignment.TopEnd).size(26.dp)) {
                    Icon(if (isFavorite) Icons.Outlined.Star else Icons.Outlined.StarOutline, if (isFavorite) "Remove favorite" else "Add favorite", tint = if (isFavorite) cs.primary else cs.onSurfaceVariant.copy(alpha = 0.7f), modifier = Modifier.size(16.dp))
                }
            }
            Text(indexed.displayName, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                val health = indexed.health
                val qBadge = indexed.qualityBadge
                LiveStatusDot(indexed.channel.isVod, health)
                val statusLabel = when (health?.status) {
                    IptvHealthStatus.OFFLINE -> "OFF"
                    IptvHealthStatus.SLOW -> "SLOW"
                    else -> if (indexed.channel.isVod) "VOD" else "LIVE"
                }
                Text(statusLabel, style = MaterialTheme.typography.labelSmall, color = if (health?.status == IptvHealthStatus.OFFLINE) Color(0xFFEF5350) else cs.onSurfaceVariant)
                if (showBadge && qBadge != null) {
                    val qColor = if (indexed.isLowBitrate) cs.error else if (indexed.isQualityVerified) cs.primary else cs.onSurfaceVariant
                    Text("· ${qBadge.replace(" · Low", "!")}", style = MaterialTheme.typography.labelSmall, color = qColor, fontWeight = if (indexed.isQualityVerified) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun IptvChannelRow(indexed: IndexedChannel, compact: Boolean, showBadge: Boolean, isFavorite: Boolean, onPlay: () -> Unit, onToggleFavorite: () -> Unit, onPlayExternal: () -> Unit, onCopyUrl: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val channel = indexed.channel
    var menuExpanded by remember { mutableStateOf(false) }
    val subtitle = remember(indexed) {
        buildList {
            if (!indexed.isUndefinedGroup) add(channel.groupTitle)
            indexed.countryCode?.let { add(it) }
            if (indexed.langCodes.isNotEmpty()) add(indexed.langCodes.take(2).joinToString("/") { it.uppercase(Locale.US) })
        }.joinToString(" · ")
    }
    val shape = RoundedCornerShape(if (compact) 12.dp else 16.dp)
    Surface(shape = shape, color = cs.surfaceContainerLow, modifier = Modifier.fillMaxWidth().clip(shape).clickable(onClick = onPlay)) {
        Row(modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = if (compact) 8.dp else 12.dp, bottom = if (compact) 8.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
            IptvChannelLogo(channel.logoUrl, indexed.displayName, Modifier.size(if (compact) 38.dp else 48.dp))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(indexed.displayName, style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val health = indexed.health
                    LiveStatusDot(channel.isVod, health)
                    val rowStatus = when (health?.status) {
                        IptvHealthStatus.ONLINE -> if (health.latencyMs > 0) "LIVE · ${health.latencyMs}ms" else "LIVE"
                        IptvHealthStatus.SLOW -> "SLOW"
                        IptvHealthStatus.OFFLINE -> "OFFLINE"
                        else -> if (channel.isVod) "VOD" else "LIVE"
                    }
                    val rowStatusColor = when (indexed.health?.status) {
                        IptvHealthStatus.ONLINE -> Color(0xFF66BB6A)
                        IptvHealthStatus.SLOW -> Color(0xFFFFCA28)
                        IptvHealthStatus.OFFLINE -> Color(0xFFEF5350)
                        else -> if (channel.isVod) cs.tertiary else cs.onSurfaceVariant
                    }
                    Text(rowStatus, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = rowStatusColor)
                    if (showBadge && indexed.qualityBadge != null) {
                        val bg = if (indexed.isLowBitrate) cs.errorContainer else if (indexed.isQualityVerified) cs.secondaryContainer else cs.surfaceContainerHighest
                        val fg = if (indexed.isLowBitrate) cs.onErrorContainer else if (indexed.isQualityVerified) cs.onSecondaryContainer else cs.onSurfaceVariant
                        Surface(shape = RoundedCornerShape(5.dp), color = bg) {
                            Text(indexed.qualityBadge, style = MaterialTheme.typography.labelSmall, color = fg, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
                        }
                    }
                    if (subtitle.isNotEmpty()) Text("· $subtitle", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            IconButton(onClick = onToggleFavorite) {
                Icon(if (isFavorite) Icons.Outlined.Star else Icons.Outlined.StarOutline, if (isFavorite) "Remove favorite" else "Add favorite", tint = if (isFavorite) cs.primary else cs.onSurfaceVariant)
            }
            Box {
                IconButton(onClick = { menuExpanded = true }) { Icon(Icons.Outlined.MoreVert, "Channel options") }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    DropdownMenuItem(text = { Text("Play in external player") }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.OpenInNew, null) }, onClick = { menuExpanded = false; onPlayExternal() })
                    DropdownMenuItem(text = { Text("Copy stream URL") }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) }, onClick = { menuExpanded = false; onCopyUrl() })
                }
            }
        }
    }
}

@Composable
private fun IptvEmptyState(title: String, message: String, actionLabel: String?, onAction: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier = modifier.padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.size(64.dp)) {
            Box(contentAlignment = Alignment.Center) { Icon(Icons.Outlined.LiveTv, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(30.dp)) }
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
