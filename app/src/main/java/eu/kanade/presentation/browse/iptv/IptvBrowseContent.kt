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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.AppBarTitle
import eu.kanade.presentation.components.SearchToolbar
import eu.kanade.tachiyomi.data.iptv.IptvChannel
import eu.kanade.tachiyomi.data.iptv.IptvRepoUrlHelper
import eu.kanade.tachiyomi.data.iptv.IptvRepository
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.launch
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

private enum class IptvScopeFilter(val label: String) {
    ALL("All"),
    FAVORITES("Favorites"),
    RECENT("Recent"),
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

    var searchQuery by rememberSaveable { mutableStateOf<String?>(null) }
    var scopeFilterName by rememberSaveable { mutableStateOf(IptvScopeFilter.ALL.name) }
    var selectedRepoId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedGroup by rememberSaveable { mutableStateOf("All") }
    var showRepoMenu by remember { mutableStateOf(false) }

    val scopeFilter = remember(scopeFilterName) {
        IptvScopeFilter.entries.firstOrNull { it.name == scopeFilterName } ?: IptvScopeFilter.ALL
    }

    LaunchedEffect(repository) {
        repository.ensureLoaded()
    }

    val visibleRepos = remember(repos) { repos.filter { it.isVisible } }

    // Reset repo filter if the selected repo was hidden or removed.
    LaunchedEffect(visibleRepos, selectedRepoId) {
        if (selectedRepoId != null && visibleRepos.none { it.id == selectedRepoId }) {
            selectedRepoId = null
        }
    }

    val scopedChannels = remember(channels, selectedRepoId, scopeFilter, favoriteIds, recentIds) {
        val byRepo = if (selectedRepoId == null) channels else channels.filter { it.repoId == selectedRepoId }
        when (scopeFilter) {
            IptvScopeFilter.ALL -> byRepo
            IptvScopeFilter.FAVORITES -> byRepo.filter { it.id in favoriteIds }
            IptvScopeFilter.RECENT -> {
                val byId = byRepo.associateBy { it.id }
                recentIds.mapNotNull { byId[it] }
            }
        }
    }

    val groups = remember(scopedChannels) {
        val counts = HashMap<String, Int>()
        scopedChannels.forEach { ch ->
            counts[ch.groupTitle] = (counts[ch.groupTitle] ?: 0) + 1
        }
        listOf("All" to scopedChannels.size) +
            counts.entries.sortedByDescending { it.value }.take(40).map { it.key to it.value }
    }

    LaunchedEffect(groups, selectedGroup) {
        if (selectedGroup != "All" && groups.none { it.first == selectedGroup }) {
            selectedGroup = "All"
        }
    }

    val filteredChannels = remember(scopedChannels, selectedGroup, searchQuery) {
        val byGroup = if (selectedGroup == "All") {
            scopedChannels
        } else {
            scopedChannels.filter { it.groupTitle == selectedGroup }
        }
        val query = searchQuery?.trim().orEmpty()
        if (query.isEmpty()) {
            byGroup
        } else {
            byGroup.filter { ch ->
                ch.name.contains(query, ignoreCase = true) ||
                    ch.groupTitle.contains(query, ignoreCase = true) ||
                    ch.country?.contains(query, ignoreCase = true) == true ||
                    ch.language?.contains(query, ignoreCase = true) == true ||
                    ch.tvgId?.contains(query, ignoreCase = true) == true
            }
        }
    }

    Scaffold(
        modifier = modifier,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            SearchToolbar(
                titleContent = {
                    AppBarTitle(
                        title = "Live TV",
                        subtitle = if (visibleRepos.isNotEmpty()) "${filteredChannels.size} channels" else null,
                    )
                },
                searchEnabled = visibleRepos.isNotEmpty(),
                searchQuery = searchQuery,
                onChangeSearchQuery = { searchQuery = it },
                actions = {
                    AppBarActions(
                        persistentListOf(
                            AppBar.Action(
                                title = "Refresh IPTV playlists",
                                icon = Icons.Outlined.Refresh,
                                onClick = { scope.launch { repository.refreshAll() } },
                            ),
                            AppBar.Action(
                                title = "Manage IPTV repos",
                                icon = Icons.Outlined.Settings,
                                onClick = onManageRepos,
                            ),
                            AppBar.Action(
                                title = "Switch to Extensions",
                                icon = Icons.Outlined.Explore,
                                iconTint = MaterialTheme.colorScheme.primary,
                                onClick = onSwitchToRegular,
                            ),
                        ),
                    )
                },
            )
        },
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
        ) {
            if (isRefreshing) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (visibleRepos.isEmpty()) {
                IptvEmptyState(
                    title = "No IPTV repos added",
                    message = "Add an M3U/M3U8 playlist, JSON IPTV repo catalog, or Xtream Codes server in Extension repos to browse and watch live TV.",
                    actionLabel = "Add IPTV Repo",
                    onAction = onManageRepos,
                    modifier = Modifier.fillMaxSize(),
                )
                return@Column
            }

            // Scope chips (All / Favorites / Recent) + Repo selector
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = MaterialTheme.padding.medium, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IptvScopeFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = scopeFilter == filter,
                        onClick = { scopeFilterName = filter.name },
                        label = { Text(filter.label) },
                    )
                }

                if (visibleRepos.size > 1) {
                    Box {
                        val activeRepoName = visibleRepos.firstOrNull { it.id == selectedRepoId }?.name ?: "All Repos"
                        FilterChip(
                            selected = selectedRepoId != null,
                            onClick = { showRepoMenu = true },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.FilterList,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            label = {
                                Text(
                                    text = activeRepoName,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                        DropdownMenu(
                            expanded = showRepoMenu,
                            onDismissRequest = { showRepoMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("All Repos") },
                                onClick = {
                                    selectedRepoId = null
                                    showRepoMenu = false
                                },
                            )
                            visibleRepos.forEach { repo ->
                                DropdownMenuItem(
                                    text = { Text(repo.name) },
                                    onClick = {
                                        selectedRepoId = repo.id
                                        showRepoMenu = false
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Category chips (group-title)
            if (groups.size > 2) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = MaterialTheme.padding.medium),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    groups.forEach { (group, count) ->
                        FilterChip(
                            selected = selectedGroup == group,
                            onClick = { selectedGroup = group },
                            label = { Text("$group ($count)") },
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
            }

            if (filteredChannels.isEmpty()) {
                val emptyMsg = when {
                    isRefreshing -> "Loading channels from your IPTV repos..."
                    !searchQuery.isNullOrBlank() -> "No channels match "$searchQuery"."
                    scopeFilter == IptvScopeFilter.FAVORITES -> "No favorite channels yet. Tap the star on any channel to save it."
                    scopeFilter == IptvScopeFilter.RECENT -> "Channels you watch will appear here."
                    else -> "No channels loaded yet. Tap refresh to sync your IPTV repos."
                }
                IptvEmptyState(
                    title = if (isRefreshing) "Syncing IPTV" else "No channels found",
                    message = emptyMsg,
                    actionLabel = if (isRefreshing) null else "Refresh",
                    onAction = { scope.launch { repository.refreshAll() } },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = MaterialTheme.padding.medium,
                        end = MaterialTheme.padding.medium,
                        top = 6.dp,
                        bottom = 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(items = filteredChannels, key = { it.id }) { channel ->
                        IptvChannelRow(
                            channel = channel,
                            isFavorite = channel.id in favoriteIds,
                            onPlay = {
                                if (!IptvRepoUrlHelper.isAllowedStreamUrl(channel.streamUrl)) {
                                    context.toast("Unsupported stream URL scheme")
                                    return@IptvChannelRow
                                }
                                scope.launch { repository.recordRecent(channel.id) }
                                val headers = buildMap {
                                    channel.userAgent?.let { put("User-Agent", it) }
                                    channel.referrer?.let { put("Referer", it) }
                                    channel.origin?.let { put("Origin", it) }
                                }
                                val intent = PlayerActivity.newDirectIntent(
                                    context = context,
                                    title = channel.name,
                                    videoUrl = channel.streamUrl,
                                    sourceLabel = channel.repoName.ifBlank { "IPTV" },
                                    headers = headers,
                                    isIptv = true,
                                    isLiveStream = !channel.isVod,
                                )
                                context.startActivity(intent)
                            },
                            onToggleFavorite = {
                                scope.launch { repository.toggleFavorite(channel.id) }
                            },
                            onPlayExternal = {
                                if (!IptvRepoUrlHelper.isAllowedStreamUrl(channel.streamUrl)) {
                                    context.toast("Unsupported stream URL scheme")
                                    return@IptvChannelRow
                                }
                                val mime = when {
                                    channel.streamUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true) -> "application/x-mpegURL"
                                    else -> "video/*"
                                }
                                val extIntent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(Uri.parse(channel.streamUrl), mime)
                                }
                                runCatching {
                                    context.startActivity(Intent.createChooser(extIntent, channel.name))
                                }.onFailure {
                                    context.toast("No external player found")
                                }
                            },
                            onCopyUrl = {
                                val safe = IptvRepoUrlHelper.redactQueryCredentials(channel.streamUrl)
                                context.copyToClipboard(safe, safe)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun IptvChannelRow(
    channel: IptvChannel,
    isFavorite: Boolean,
    onPlay: () -> Unit,
    onToggleFavorite: () -> Unit,
    onPlayExternal: () -> Unit,
    onCopyUrl: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onPlay),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.LiveTv,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
                if (!channel.logoUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = channel.logoUrl,
                        contentDescription = channel.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(4.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = channel.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = if (channel.isVod) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.errorContainer
                        },
                    ) {
                        Text(
                            text = if (channel.isVod) "VOD" else "LIVE",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (channel.isVod) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onErrorContainer
                            },
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                val meta = remember(channel) {
                    buildList {
                        add(channel.groupTitle)
                        channel.country?.takeIf { it.isNotBlank() }?.let { add(it) }
                        channel.language?.takeIf { it.isNotBlank() }?.let { add(it) }
                    }.joinToString(" · ")
                }
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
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
                    Icon(
                        imageVector = Icons.Outlined.MoreVert,
                        contentDescription = "Channel options",
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Play in external player") },
                        leadingIcon = { Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onPlayExternal()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Copy stream URL") },
                        leadingIcon = { Icon(Icons.Outlined.ContentCopy, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onCopyUrl()
                        },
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
        Icon(
            imageVector = Icons.Outlined.LiveTv,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(48.dp),
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (actionLabel != null) {
            Spacer(modifier = Modifier.height(16.dp))
            Button(onClick = onAction) {
                Text(text = actionLabel)
            }
        }
    }
}
