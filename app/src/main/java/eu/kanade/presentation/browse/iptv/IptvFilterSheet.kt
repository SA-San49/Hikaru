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
    DISCOVER("Discover"), DISPLAY("Display"), PLAYBACK("Playback"),
}

@OptIn(ExperimentalMaterial3Api::class)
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
    val cs = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val effectiveCountry = settings.effectiveCountry(geoInfo)
    val nf = remember { NumberFormat.getIntegerInstance() }
    var activeTab by remember { mutableStateOf(FilterSheetTab.DISCOVER) }
    var regionOpen by remember { mutableStateOf(false) }
    var countryOpen by remember { mutableStateOf(false) }
    var langOpen by remember { mutableStateOf(false) }
    var regionQuery by remember { mutableStateOf("") }
    var countryQuery by remember { mutableStateOf("") }
    var langQuery by remember { mutableStateOf("") }

    val allLangs = remember(availableLanguages) {
        availableLanguages.ifEmpty { IptvChannelMeta.popularLanguages.map { it to 0 } }
    }
    val regionItems = remember(availableCountries, regionQuery, settings.manualCountryCode) {
        filterAndPin(availableCountries, regionQuery, { it == settings.manualCountryCode }, IptvChannelMeta::formatCountryLabel)
    }
    val countryItems = remember(availableCountries, countryQuery, settings.selectedCountries) {
        filterAndPin(availableCountries, countryQuery, { it in settings.selectedCountries }, IptvChannelMeta::formatCountryLabel)
    }
    val langItems = remember(allLangs, langQuery, settings.preferredLanguages) {
        filterAndPin(allLangs, langQuery, { IptvChannelMeta.normalizeLangCode(it) in settings.preferredLanguages }, IptvChannelMeta::formatLanguageLabel)
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = cs.surfaceContainerLow) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Filters & Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    val active = settings.activeFilterCount()
                    val subtitle = if (active > 0) "$active filter${if (active == 1) "" else "s"} active · ${nf.format(matchedCount)} channels" else "${nf.format(matchedCount)} channels"
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                TextButton(onClick = onResetFilters, enabled = settings.hasActiveChanges()) { Text("Reset") }
            }

            TonalSegmentedBar(FilterSheetTab.entries, activeTab, { it.label }, { activeTab = it }, modifier = Modifier.padding(horizontal = 24.dp, vertical = 14.dp))
            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

            Column(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                when (activeTab) {
                    FilterSheetTab.DISCOVER -> {
                        SettingsGroupCard("Stream") {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                LabeledSegmentedOption("Type", IptvStreamTypeFilter.entries, settings.streamType, { it.label }) { v -> onUpdate { it.copy(streamType = v) } }
                                LabeledSegmentedOption("Minimum quality", IptvQualityFilter.entries, settings.minQuality, { it.label }) { v -> onUpdate { it.copy(minQuality = v) } }
                            }
                        }

                        SettingsGroupCard("Region") {
                            val status = when {
                                isDetectingLocation -> "Detecting country..."
                                settings.manualCountryCode != null -> "Using ${IptvChannelMeta.formatCountryLabel(settings.manualCountryCode)} (manual)"
                                settings.ipRecommendationsEnabled && geoInfo != null -> "Detected ${geoInfo.countryName} (${geoInfo.countryCode})"
                                settings.ipRecommendationsEnabled -> "Tap refresh to detect your country"
                                else -> "Off · uses country-only IP lookup"
                            }
                            val toggleIp: (Boolean) -> Unit = { enabled ->
                                onUpdate { it.copy(ipRecommendationsEnabled = enabled) }
                                if (enabled) onDetectLocation()
                            }
                            Row(Modifier.fillMaxWidth().clickable { toggleIp(!settings.ipRecommendationsEnabled) }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Outlined.Public, null, tint = cs.primary, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("Local recommendations", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(status, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                                }
                                if (isDetectingLocation) {
                                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(10.dp))
                                } else if (settings.ipRecommendationsEnabled) {
                                    IconButton(onClick = onDetectLocation) { Icon(Icons.Outlined.Refresh, "Refresh region", modifier = Modifier.size(20.dp)) }
                                }
                                Switch(checked = settings.ipRecommendationsEnabled, onCheckedChange = toggleIp)
                            }
                            if (availableCountries.isNotEmpty()) {
                                CardDivider()
                                SearchableFacetPicker(
                                    "Override region", settings.manualCountryCode?.let(IptvChannelMeta::formatCountryLabel) ?: "Auto", "Search countries...",
                                    regionOpen, regionQuery, regionItems, { regionOpen = !regionOpen }, { regionQuery = it },
                                    { settings.manualCountryCode == it }, { code, _ -> IptvChannelMeta.formatCountryLabel(code) },
                                    { code -> onUpdate { it.copy(manualCountryCode = if (it.manualCountryCode == code) null else code) } },
                                    "Auto", settings.manualCountryCode == null, { onUpdate { it.copy(manualCountryCode = null) } },
                                )
                                CardDivider()
                                SearchableFacetPicker(
                                    "Filter by country", summarizeSelection(settings.selectedCountries, "All countries", IptvChannelMeta::formatCountryLabel), "Search countries...",
                                    countryOpen, countryQuery, countryItems, { countryOpen = !countryOpen }, { countryQuery = it },
                                    { it in settings.selectedCountries }, { code, count -> "${IptvChannelMeta.formatCountryLabel(code)} · $count" },
                                    { code -> onUpdate { it.copy(selectedCountries = if (code in it.selectedCountries) it.selectedCountries - code else it.selectedCountries + code) } },
                                )
                            }
                        }

                        SettingsGroupCard("Languages") {
                            SheetSwitchItem("Only show preferred", if (settings.strictLanguageFilter) "Hiding other languages" else "Boosting preferred languages in Recommended sort", settings.strictLanguageFilter, Icons.Outlined.Language) { v ->
                                onUpdate { it.copy(strictLanguageFilter = v) }
                            }
                            CardDivider()
                            SearchableFacetPicker(
                                "Preferred languages", summarizeSelection(settings.preferredLanguages, "Any language", IptvChannelMeta::formatLanguageLabel), "Search languages...",
                                langOpen, langQuery, langItems, { langOpen = !langOpen }, { langQuery = it },
                                { IptvChannelMeta.normalizeLangCode(it) in settings.preferredLanguages },
                                { code, count -> IptvChannelMeta.formatLanguageLabel(IptvChannelMeta.normalizeLangCode(code)).let { if (count > 0) "$it · $count" else it } },
                                { code -> val norm = IptvChannelMeta.normalizeLangCode(code); onUpdate { it.copy(preferredLanguages = if (norm in it.preferredLanguages) it.preferredLanguages - norm else it.preferredLanguages + norm) } },
                            )
                        }

                        if (effectiveCountry != null && settings.selectedCountries.isEmpty()) {
                            Text("Tip: channels from ${IptvChannelMeta.formatCountryLabel(effectiveCountry)} are boosted automatically in Recommended sort.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
                        }
                    }

                    FilterSheetTab.DISPLAY -> {
                        SettingsGroupCard("Channel layout") {
                            Row(modifier = Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(
                                    Triple(IptvViewMode.LIST, Icons.Outlined.ViewAgenda, "Cards"),
                                    Triple(IptvViewMode.COMPACT, Icons.Outlined.ViewList, "Compact"),
                                    Triple(IptvViewMode.GRID, Icons.Outlined.GridView, "Grid"),
                                ).forEach { (mode, icon, label) ->
                                    val sel = settings.viewMode == mode
                                    val tint = if (sel) cs.onPrimaryContainer else cs.onSurfaceVariant
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (sel) cs.primaryContainer else cs.surfaceContainerHighest.copy(alpha = 0.6f),
                                        modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable { onUpdate { it.copy(viewMode = mode) } },
                                    ) {
                                        Column(modifier = Modifier.padding(vertical = 14.dp, horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Icon(icon, null, tint = tint, modifier = Modifier.size(22.dp))
                                            Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium, color = tint)
                                        }
                                    }
                                }
                            }
                            AnimatedVisibility(visible = settings.viewMode == IptvViewMode.GRID) {
                                Column(modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LabeledSegmentedOption(
                                        "Channels per row",
                                        listOf(0, 2, 3, 4, 5, 6),
                                        settings.gridColumns.takeIf { it in 2..6 } ?: 0,
                                        { if (it == 0) "Auto" else "$it" },
                                    ) { cols -> onUpdate { it.copy(gridColumns = cols) } }
                                }
                            }
                        }
                        SettingsGroupCard("Sort order") {
                            IptvSortOrder.entries.forEachIndexed { idx, order ->
                                SelectionOptionRow(order.label, null, settings.sortOrder == order, null) { onUpdate { it.copy(sortOrder = order) } }
                                if (idx < IptvSortOrder.entries.lastIndex) CardDivider()
                            }
                        }
                        SettingsGroupCard("List cleanup") {
                            SheetSwitchItem("Hide uncategorized groups", "Filter out Undefined and General noise", settings.hideUndefinedGroups) { v -> onUpdate { it.copy(hideUndefinedGroups = v) } }
                            CardDivider()
                            SheetSwitchItem("Only channels with logos", "Hide entries missing artwork", settings.hideWithoutLogos) { v -> onUpdate { it.copy(hideWithoutLogos = v) } }
                            CardDivider()
                            SheetSwitchItem("Hide offline channels", "Hide channels that failed health scan", settings.hideOfflineChannels) { v -> onUpdate { it.copy(hideOfflineChannels = v) } }
                            CardDivider()
                            SheetSwitchItem("Deduplicate mirrors", "Keep highest quality stream per name", settings.deduplicateByName) { v -> onUpdate { it.copy(deduplicateByName = v) } }
                            CardDivider()
                            SheetSwitchItem("Show quality badges", "Display 4K / 1080p / 720p tags", settings.showResolutionBadges) { v -> onUpdate { it.copy(showResolutionBadges = v) } }
                        }
                    }

                    FilterSheetTab.PLAYBACK -> {
                        SettingsGroupCard("Buffering profile") {
                            IptvLatencyProfile.entries.forEachIndexed { idx, profile ->
                                SelectionOptionRow(profile.label, "${profile.subtitle} · ${profile.cacheSecs}s cache", settings.latencyProfile == profile, Icons.Outlined.Speed) {
                                    onUpdate { it.copy(latencyProfile = profile) }
                                }
                                if (idx < IptvLatencyProfile.entries.lastIndex) CardDivider()
                            }
                        }
                        SettingsGroupCard("Live stability") {
                            SheetSwitchItem("Auto-reconnect on stall", "Retry cleanly when live streams drop", settings.autoReconnect) { v -> onUpdate { it.copy(autoReconnect = v) } }
                            CardDivider()
                            SheetSwitchItem("Live-edge catch-up", "Gentle 1.05× sync when behind live", settings.liveCatchUp) { v -> onUpdate { it.copy(liveCatchUp = v) } }
                            CardDivider()
                            SheetSwitchItem("Hardware decoding", "Use MediaCodec for smoother video", settings.preferHardwareDecoding) { v -> onUpdate { it.copy(preferHardwareDecoding = v) } }
                        }
                    }
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))
            Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp)) {
                Button(onClick = onDismiss, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                    Text("Show ${nf.format(matchedCount)} channel${if (matchedCount == 1) "" else "s"}", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

private fun filterAndPin(items: List<Pair<String, Int>>, rawQuery: String, isSelected: (String) -> Boolean, formatLabel: (String) -> String): List<Pair<String, Int>> {
    val q = rawQuery.trim()
    if (q.isEmpty()) {
        val (pinned, rest) = items.partition { isSelected(it.first) }
        return (pinned + rest).take(18)
    }
    return items.filter { (code, _) -> code.contains(q, true) || formatLabel(code).contains(q, true) }.take(24)
}

private fun summarizeSelection(codes: Set<String>, emptyLabel: String, formatter: (String) -> String): String = when {
    codes.isEmpty() -> emptyLabel
    codes.size <= 2 -> codes.joinToString(", ", transform = formatter)
    else -> "${codes.size} selected"
}

@Composable
private fun SettingsGroupCard(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title.uppercase(), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 4.dp))
        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth()) { content() }
        }
    }
}

@Composable
private fun CardDivider() = HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.32f))

@Composable
private fun <T> LabeledSegmentedOption(label: String, options: List<T>, selected: T, labelFor: (T) -> String, onSelect: (T) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TonalSegmentedBar(options, selected, labelFor, onSelect, MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f))
    }
}

@Composable
internal fun <T> TonalSegmentedBar(options: List<T>, selected: T, labelFor: (T) -> String, onSelect: (T) -> Unit, containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(12.dp), color = containerColor, modifier = modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(3.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            options.forEach { entry ->
                val sel = selected == entry
                Surface(
                    shape = RoundedCornerShape(9.dp),
                    color = if (sel) cs.primaryContainer else Color.Transparent,
                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(9.dp)).clickable { onSelect(entry) },
                ) {
                    Text(
                        text = labelFor(entry),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (sel) cs.onPrimaryContainer else cs.onSurfaceVariant,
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchableFacetPicker(
    title: String, summary: String, placeholder: String, expanded: Boolean, query: String, items: List<Pair<String, Int>>,
    onToggleExpand: () -> Unit, onQueryChange: (String) -> Unit, isSelected: (String) -> Boolean, labelFor: (String, Int) -> String,
    onSelect: (String) -> Unit, leadingResetLabel: String? = null, leadingResetSelected: Boolean = false, onLeadingReset: (() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    Row(modifier = Modifier.fillMaxWidth().clickable(onClick = onToggleExpand).padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(summary, style = MaterialTheme.typography.bodySmall, color = cs.primary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(6.dp))
        Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
    }
    AnimatedVisibility(visible = expanded) {
        Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text(placeholder, style = MaterialTheme.typography.bodyMedium) },
                leadingIcon = { Icon(Icons.Outlined.Search, null, modifier = Modifier.size(18.dp)) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = cs.primary.copy(alpha = 0.6f), unfocusedBorderColor = cs.outlineVariant.copy(alpha = 0.4f), focusedContainerColor = cs.surfaceContainerLow, unfocusedContainerColor = cs.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (leadingResetLabel != null && onLeadingReset != null) SelectableTag(leadingResetLabel, leadingResetSelected, onLeadingReset)
                items.forEach { (code, count) -> SelectableTag(labelFor(code, count), isSelected(code)) { onSelect(code) } }
            }
        }
    }
}

@Composable
private fun SelectionOptionRow(title: String, subtitle: String?, selected: Boolean, leadingIcon: ImageVector?, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        if (leadingIcon != null) {
            Icon(leadingIcon, null, tint = if (selected) cs.primary else cs.onSurfaceVariant, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, color = if (selected) cs.primary else cs.onSurface)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
        if (selected) Icon(Icons.Outlined.Check, null, tint = cs.primary, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun SelectableTag(label: String, selected: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) cs.primaryContainer else cs.surfaceContainerHighest.copy(alpha = 0.7f),
        modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick),
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, color = if (selected) cs.onPrimaryContainer else cs.onSurface, maxLines = 1, modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp))
    }
}

@Composable
private fun SheetSwitchItem(title: String, subtitle: String, checked: Boolean, leadingIcon: ImageVector? = null, onCheckedChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().clickable { onCheckedChange(!checked) }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (leadingIcon != null) {
            Icon(leadingIcon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
