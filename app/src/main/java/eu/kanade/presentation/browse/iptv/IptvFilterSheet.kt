package eu.kanade.presentation.browse.iptv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.ViewAgenda
import androidx.compose.material.icons.outlined.ViewList
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.iptv.IpGeoCache
import eu.kanade.tachiyomi.data.iptv.IptvChannelMeta
import eu.kanade.tachiyomi.data.iptv.IptvFilterSettings
import eu.kanade.tachiyomi.data.iptv.IptvLatencyProfile
import eu.kanade.tachiyomi.data.iptv.IptvQualityFilter
import eu.kanade.tachiyomi.data.iptv.IptvSortOrder
import eu.kanade.tachiyomi.data.iptv.IptvStreamTypeFilter
import eu.kanade.tachiyomi.data.iptv.IptvViewMode
import java.text.NumberFormat

private enum class FilterSheetTab(val label: String) {
    DISCOVER("Discover"),
    DISPLAY("Display"),
    PLAYBACK("Playback"),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun IptvFilterSheet(
    settings: IptvFilterSettings,
    geoInfo: IpGeoCache?,
    isDetectingLocation: Boolean,
    availableLanguages: List<Pair<String, Int>>,
    availableCountries: List<Pair<String, Int>>,
    matchedCount: Int,
    onUpdate: ((IptvFilterSettings) -> IptvFilterSettings) -> Unit,
    onDetectLocation: () -> Unit,
    onResetFilters: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val effectiveCountry = settings.effectiveCountry(geoInfo)
    val nf = remember { NumberFormat.getIntegerInstance() }
    var activeTab by remember { mutableStateOf(FilterSheetTab.DISCOVER) }

    var regionPickerOpen by remember { mutableStateOf(false) }
    var countryFilterOpen by remember { mutableStateOf(false) }
    var languagePickerOpen by remember { mutableStateOf(false) }
    var regionQuery by remember { mutableStateOf("") }
    var countryQuery by remember { mutableStateOf("") }
    var langQuery by remember { mutableStateOf("") }

    val allLanguages = remember(availableLanguages) {
        if (availableLanguages.isNotEmpty()) availableLanguages else IptvChannelMeta.popularLanguages.map { it to 0 }
    }
    val hasChanges = settings.hasActiveChanges()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Spacious sheet header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Filters & Settings",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val active = settings.activeFilterCount()
                    Text(
                        text = if (active > 0) "$active filter${if (active == 1) "" else "s"} active · ${nf.format(matchedCount)} channels" else "${nf.format(matchedCount)} channels",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(
                    onClick = onResetFilters,
                    enabled = hasChanges,
                ) {
                    Text("Reset")
                }
            }

            // Calm 3-tab tonal selector so users never face an overwhelming wall of controls.
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 14.dp),
            ) {
                Row(
                    modifier = Modifier.padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FilterSheetTab.entries.forEach { tab ->
                        val selected = activeTab == tab
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { activeTab = tab },
                        ) {
                            Text(
                                text = tab.label,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                modifier = Modifier.padding(vertical = 9.dp),
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                when (activeTab) {
                    FilterSheetTab.DISCOVER -> {
                        // Stream type & Minimum quality
                        SettingsGroupCard(title = "Stream") {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                TonalSegmentedOption(
                                    label = "Type",
                                    options = IptvStreamTypeFilter.entries,
                                    selected = settings.streamType,
                                    labelFor = { it.label },
                                    onSelect = { entry -> onUpdate { it.copy(streamType = entry) } },
                                )
                                TonalSegmentedOption(
                                    label = "Minimum quality",
                                    options = IptvQualityFilter.entries,
                                    selected = settings.minQuality,
                                    labelFor = { it.label },
                                    onSelect = { entry -> onUpdate { it.copy(minQuality = entry) } },
                                )
                            }
                        }

                        // Region & IP Recommendations
                        SettingsGroupCard(title = "Region") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val next = !settings.ipRecommendationsEnabled
                                        onUpdate { it.copy(ipRecommendationsEnabled = next) }
                                        if (next) onDetectLocation()
                                    }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Outlined.Public, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("Local recommendations", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    val status = when {
                                        isDetectingLocation -> "Detecting country..."
                                        settings.manualCountryCode != null -> "Using ${IptvChannelMeta.formatCountryLabel(settings.manualCountryCode)} (manual)"
                                        settings.ipRecommendationsEnabled && geoInfo != null -> "Detected ${geoInfo.countryName} (${geoInfo.countryCode})"
                                        settings.ipRecommendationsEnabled -> "Tap refresh to detect your country"
                                        else -> "Off · uses country-only IP lookup"
                                    }
                                    Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (isDetectingLocation) {
                                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                    Spacer(modifier = Modifier.width(10.dp))
                                } else if (settings.ipRecommendationsEnabled) {
                                    IconButton(onClick = onDetectLocation) {
                                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh region", modifier = Modifier.size(20.dp))
                                    }
                                }
                                Switch(
                                    checked = settings.ipRecommendationsEnabled,
                                    onCheckedChange = { enabled ->
                                        onUpdate { it.copy(ipRecommendationsEnabled = enabled) }
                                        if (enabled) onDetectLocation()
                                    },
                                )
                            }

                            if (availableCountries.isNotEmpty()) {
                                CardDivider()
                                ExpandableValueRow(
                                    title = "Override region",
                                    value = settings.manualCountryCode?.let { IptvChannelMeta.formatCountryLabel(it) } ?: "Auto",
                                    expanded = regionPickerOpen,
                                    onClick = { regionPickerOpen = !regionPickerOpen },
                                )
                                AnimatedVisibility(visible = regionPickerOpen) {
                                    Column(
                                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        CompactSearchField(
                                            value = regionQuery,
                                            onValueChange = { regionQuery = it },
                                            placeholder = "Search countries...",
                                        )
                                        val regionList = remember(availableCountries, regionQuery, settings.manualCountryCode) {
                                            val q = regionQuery.trim()
                                            if (q.isEmpty()) {
                                                val pinned = settings.manualCountryCode?.let { sel -> availableCountries.filter { it.first == sel } }.orEmpty()
                                                (pinned + availableCountries.filterNot { it.first == settings.manualCountryCode }).take(18)
                                            }
                                            else availableCountries.filter { (code, _) ->
                                                code.contains(q, true) || IptvChannelMeta.formatCountryLabel(code).contains(q, true)
                                            }.take(24)
                                        }
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            SelectableTag(
                                                label = "Auto",
                                                selected = settings.manualCountryCode == null,
                                                onClick = { onUpdate { it.copy(manualCountryCode = null) } },
                                            )
                                            regionList.forEach { (code, _) ->
                                                SelectableTag(
                                                    label = IptvChannelMeta.formatCountryLabel(code),
                                                    selected = settings.manualCountryCode == code,
                                                    onClick = {
                                                        onUpdate {
                                                            it.copy(manualCountryCode = if (it.manualCountryCode == code) null else code)
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }

                                CardDivider()
                                val countrySummary = when {
                                    settings.selectedCountries.isEmpty() -> "All countries"
                                    settings.selectedCountries.size <= 2 -> settings.selectedCountries.joinToString(", ") { IptvChannelMeta.formatCountryLabel(it) }
                                    else -> "${settings.selectedCountries.size} selected"
                                }
                                ExpandableValueRow(
                                    title = "Filter by country",
                                    value = countrySummary,
                                    expanded = countryFilterOpen,
                                    onClick = { countryFilterOpen = !countryFilterOpen },
                                )
                                AnimatedVisibility(visible = countryFilterOpen) {
                                    Column(
                                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        CompactSearchField(
                                            value = countryQuery,
                                            onValueChange = { countryQuery = it },
                                            placeholder = "Search countries...",
                                        )
                                        val countryList = remember(availableCountries, countryQuery, settings.selectedCountries) {
                                            val q = countryQuery.trim()
                                            if (q.isEmpty()) {
                                                val pinned = availableCountries.filter { it.first in settings.selectedCountries }
                                                (pinned + availableCountries.filterNot { it.first in settings.selectedCountries }).take(18)
                                            }
                                            else availableCountries.filter { (code, _) ->
                                                code.contains(q, true) || IptvChannelMeta.formatCountryLabel(code).contains(q, true)
                                            }.take(24)
                                        }
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            countryList.forEach { (code, count) ->
                                                val selected = code in settings.selectedCountries
                                                SelectableTag(
                                                    label = "${IptvChannelMeta.formatCountryLabel(code)} · $count",
                                                    selected = selected,
                                                    onClick = {
                                                        onUpdate {
                                                            it.copy(
                                                                selectedCountries = if (selected) it.selectedCountries - code else it.selectedCountries + code,
                                                            )
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Preferred Languages
                        SettingsGroupCard(title = "Languages") {
                            SheetSwitchItem(
                                title = "Only show preferred",
                                subtitle = if (settings.strictLanguageFilter) "Hiding other languages" else "Boosting preferred languages to the top",
                                checked = settings.strictLanguageFilter,
                                onCheckedChange = { checked -> onUpdate { it.copy(strictLanguageFilter = checked) } },
                                leadingIcon = Icons.Outlined.Language,
                            )
                            CardDivider()
                            val langSummary = when {
                                settings.preferredLanguages.isEmpty() -> "Any language"
                                settings.preferredLanguages.size <= 2 -> settings.preferredLanguages.joinToString(", ") { IptvChannelMeta.formatLanguageLabel(it) }
                                else -> "${settings.preferredLanguages.size} selected"
                            }
                            ExpandableValueRow(
                                title = "Preferred languages",
                                value = langSummary,
                                expanded = languagePickerOpen,
                                onClick = { languagePickerOpen = !languagePickerOpen },
                            )
                            AnimatedVisibility(visible = languagePickerOpen) {
                                Column(
                                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    CompactSearchField(
                                        value = langQuery,
                                        onValueChange = { langQuery = it },
                                        placeholder = "Search languages...",
                                    )
                                    val filteredLangs = remember(allLanguages, langQuery, settings.preferredLanguages) {
                                        val q = langQuery.trim()
                                        if (q.isEmpty()) {
                                            val pinned = allLanguages.filter { IptvChannelMeta.normalizeLangCode(it.first) in settings.preferredLanguages }
                                            val rest = allLanguages.filterNot { IptvChannelMeta.normalizeLangCode(it.first) in settings.preferredLanguages }
                                            (pinned + rest).take(18)
                                        }
                                        else allLanguages.filter { (code, _) ->
                                            code.contains(q, true) || IptvChannelMeta.formatLanguageLabel(code).contains(q, true)
                                        }.take(24)
                                    }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        filteredLangs.forEach { (code, count) ->
                                            val norm = IptvChannelMeta.normalizeLangCode(code)
                                            val selected = norm in settings.preferredLanguages
                                            val label = IptvChannelMeta.formatLanguageLabel(norm)
                                            SelectableTag(
                                                label = if (count > 0) "$label · $count" else label,
                                                selected = selected,
                                                onClick = {
                                                    onUpdate {
                                                        val next = if (selected) it.preferredLanguages - norm else it.preferredLanguages + norm
                                                        it.copy(preferredLanguages = next)
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (effectiveCountry != null && settings.selectedCountries.isEmpty()) {
                            Text(
                                text = "Tip: channels from ${IptvChannelMeta.formatCountryLabel(effectiveCountry)} are boosted automatically in Recommended sort.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                        }
                    }

                    FilterSheetTab.DISPLAY -> {
                        // Layout selector cards
                        SettingsGroupCard(title = "Channel layout") {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                listOf(
                                    Triple(IptvViewMode.LIST, Icons.Outlined.ViewAgenda, "Cards"),
                                    Triple(IptvViewMode.COMPACT, Icons.Outlined.ViewList, "Compact"),
                                    Triple(IptvViewMode.GRID, Icons.Outlined.GridView, "Grid"),
                                ).forEach { (mode, icon, label) ->
                                    val selected = settings.viewMode == mode
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f),
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable { onUpdate { it.copy(viewMode = mode) } },
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(vertical = 14.dp, horizontal = 8.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Icon(
                                                imageVector = icon,
                                                contentDescription = null,
                                                tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(22.dp),
                                            )
                                            Text(
                                                text = label,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Sort order uniform list
                        SettingsGroupCard(title = "Sort order") {
                            IptvSortOrder.entries.forEachIndexed { idx, order ->
                                val selected = settings.sortOrder == order
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onUpdate { it.copy(sortOrder = order) } }
                                        .padding(horizontal = 16.dp, vertical = 13.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = order.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (selected) {
                                        Icon(Icons.Outlined.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                                    }
                                }
                                if (idx < IptvSortOrder.entries.lastIndex) CardDivider()
                            }
                        }

                        // Cleanup & badges toggles
                        SettingsGroupCard(title = "List cleanup") {
                            SheetSwitchItem("Hide uncategorized groups", "Filter out Undefined and General noise", settings.hideUndefinedGroups) { v -> onUpdate { it.copy(hideUndefinedGroups = v) } }
                            CardDivider()
                            SheetSwitchItem("Only channels with logos", "Hide entries missing artwork", settings.hideWithoutLogos) { v -> onUpdate { it.copy(hideWithoutLogos = v) } }
                            CardDivider()
                            SheetSwitchItem("Deduplicate mirrors", "Keep highest quality stream per name", settings.deduplicateByName) { v -> onUpdate { it.copy(deduplicateByName = v) } }
                            CardDivider()
                            SheetSwitchItem("Show quality badges", "Display 4K / 1080p / 720p tags", settings.showResolutionBadges) { v -> onUpdate { it.copy(showResolutionBadges = v) } }
                        }
                    }

                    FilterSheetTab.PLAYBACK -> {
                        // Latency profile selection cards
                        SettingsGroupCard(title = "Buffering profile") {
                            IptvLatencyProfile.entries.forEachIndexed { idx, profile ->
                                val selected = settings.latencyProfile == profile
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onUpdate { it.copy(latencyProfile = profile) } }
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Speed,
                                        contentDescription = null,
                                        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp),
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = profile.label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = "${profile.subtitle} · ${profile.cacheSecs}s cache",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (selected) {
                                        Icon(Icons.Outlined.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                                    }
                                }
                                if (idx < IptvLatencyProfile.entries.lastIndex) CardDivider()
                            }
                        }

                        // Stability toggles
                        SettingsGroupCard(title = "Live stability") {
                            SheetSwitchItem("Auto-reconnect on stall", "Retry cleanly when live streams drop", settings.autoReconnect) { v -> onUpdate { it.copy(autoReconnect = v) } }
                            CardDivider()
                            SheetSwitchItem("Live-edge catch-up", "Gentle 1.05× sync when behind live", settings.liveCatchUp) { v -> onUpdate { it.copy(liveCatchUp = v) } }
                            CardDivider()
                            SheetSwitchItem("Hardware decoding", "Use MediaCodec for smoother video", settings.preferHardwareDecoding) { v -> onUpdate { it.copy(preferHardwareDecoding = v) } }
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 16.dp),
            ) {
                Button(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                ) {
                    Text(
                        text = "Show ${nf.format(matchedCount)} channel${if (matchedCount == 1) "" else "s"}",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsGroupCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                content()
            }
        }
    }
}

@Composable
private fun CardDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.32f),
    )
}

@Composable
private fun <T> TonalSegmentedOption(
    label: String,
    options: List<T>,
    selected: T,
    labelFor: (T) -> String,
    onSelect: (T) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(modifier = Modifier.padding(3.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                options.forEach { entry ->
                    val isSelected = selected == entry
                    Surface(
                        shape = RoundedCornerShape(9.dp),
                        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(9.dp))
                            .clickable { onSelect(entry) },
                    ) {
                        Text(
                            text = labelFor(entry),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ExpandableValueRow(
    title: String,
    value: String,
    expanded: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.width(6.dp))
        Icon(
            imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun CompactSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text(placeholder, style = MaterialTheme.typography.bodyMedium) },
        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SelectableTag(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f),
        modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun SheetSwitchItem(
    title: String,
    subtitle: String,
    checked: Boolean,
    leadingIcon: ImageVector? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Spacer(modifier = Modifier.width(12.dp))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
