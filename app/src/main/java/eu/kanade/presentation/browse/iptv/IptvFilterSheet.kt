package eu.kanade.presentation.browse.iptv

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.ViewAgenda
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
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
    var countryQuery by remember { mutableStateOf("") }
    var langQuery by remember { mutableStateOf("") }
    val filteredCountries = remember(availableCountries, countryQuery) {
        val q = countryQuery.trim()
        if (q.isEmpty()) availableCountries
        else availableCountries.filter { (code, _) -> code.contains(q, true) || IptvChannelMeta.formatCountryLabel(code).contains(q, true) }
    }
    val allLanguages = remember(availableLanguages) {
        if (availableLanguages.isNotEmpty()) availableLanguages else IptvChannelMeta.popularLanguages.map { it to 0 }
    }
    val filteredLanguages = remember(allLanguages, langQuery) {
        val q = langQuery.trim()
        if (q.isEmpty()) allLanguages
        else allLanguages.filter { (code, _) -> code.contains(q, true) || IptvChannelMeta.formatLanguageLabel(code).contains(q, true) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Sheet header
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("IPTV Filters & Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    val active = settings.activeFilterCount()
                    Text(
                        text = if (active > 0) "$active active · ${nf.format(matchedCount)} matching" else "${nf.format(matchedCount)} channels ready",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onResetFilters) {
                    Icon(Icons.Outlined.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Reset")
                }
            }
            HorizontalDivider(modifier = Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Column(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                // 1. Region & IP Recommendations
                SheetSection(Icons.Outlined.Public, "Region & Recommendations") {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("IP location recommendations", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        text = when {
                                            isDetectingLocation -> "Detecting country..."
                                            effectiveCountry != null && settings.manualCountryCode != null -> "Manual: ${IptvChannelMeta.formatCountryLabel(effectiveCountry)} ($effectiveCountry)"
                                            geoInfo != null -> "Detected: ${geoInfo.countryName} (${geoInfo.countryCode})"
                                            else -> "Opt-in: sends IP to ipwho.is / get.geojs.io for country only"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (isDetectingLocation) {
                                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                } else {
                                    IconButton(onClick = onDetectLocation) {
                                        Icon(Icons.Outlined.Refresh, contentDescription = "Detect region", modifier = Modifier.size(20.dp))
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
                                OutlinedTextField(value = countryQuery, onValueChange = { countryQuery = it }, placeholder = { Text("Search countries...") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                Text("Override region", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    FilterChip(selected = settings.manualCountryCode == null, onClick = { onUpdate { it.copy(manualCountryCode = null) } }, label = { Text("Auto") })
                                    filteredCountries.forEach { (code, _) ->
                                        FilterChip(
                                            selected = settings.manualCountryCode == code,
                                            onClick = { onUpdate { it.copy(manualCountryCode = if (it.manualCountryCode == code) null else code) } },
                                            label = { Text(IptvChannelMeta.formatCountryLabel(code), maxLines = 1) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (filteredCountries.isNotEmpty()) {
                        Text("Filter by country", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            filteredCountries.forEach { (code, count) ->
                                val selected = code in settings.selectedCountries
                                FilterChip(
                                    selected = selected,
                                    onClick = { onUpdate { it.copy(selectedCountries = if (selected) it.selectedCountries - code else it.selectedCountries + code) } },
                                    label = { Text("$code ($count)", maxLines = 1) },
                                )
                            }
                        }
                    }
                }

                // 2. Preferred Languages
                SheetSection(Icons.Outlined.Language, "Preferred Languages") {
                    SheetSwitchRow(
                        title = "Filter strictly to preferred",
                        subtitle = if (settings.strictLanguageFilter) "Hides other languages" else "Boosts preferred languages to the top",
                        checked = settings.strictLanguageFilter,
                        onCheckedChange = { checked -> onUpdate { it.copy(strictLanguageFilter = checked) } },
                    )
                    OutlinedTextField(value = langQuery, onValueChange = { langQuery = it }, placeholder = { Text("Search languages...") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        filteredLanguages.forEach { (code, count) ->
                            val norm = IptvChannelMeta.normalizeLangCode(code)
                            val selected = norm in settings.preferredLanguages
                            val label = IptvChannelMeta.formatLanguageLabel(norm)
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    onUpdate {
                                        val next = if (selected) it.preferredLanguages - norm else it.preferredLanguages + norm
                                        it.copy(preferredLanguages = next)
                                    }
                                },
                                label = { Text(if (count > 0) "$label ($count)" else label, maxLines = 1) },
                            )
                        }
                    }
                }

                // 3. Content & Quality
                SheetSection(Icons.Outlined.Tune, "Content & Quality") {
                    Text("Stream type", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        IptvStreamTypeFilter.entries.forEachIndexed { i, entry ->
                            SegmentedButton(
                                selected = settings.streamType == entry,
                                onClick = { onUpdate { it.copy(streamType = entry) } },
                                shape = SegmentedButtonDefaults.itemShape(i, IptvStreamTypeFilter.entries.size),
                            ) { Text(entry.label, maxLines = 1, softWrap = false) }
                        }
                    }
                    Text("Minimum quality", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        IptvQualityFilter.entries.forEachIndexed { i, entry ->
                            SegmentedButton(
                                selected = settings.minQuality == entry,
                                onClick = { onUpdate { it.copy(minQuality = entry) } },
                                shape = SegmentedButtonDefaults.itemShape(i, IptvQualityFilter.entries.size),
                            ) { Text(entry.label, maxLines = 1, softWrap = false) }
                        }
                    }
                    Text("Sort order", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        IptvSortOrder.entries.forEach { order ->
                            FilterChip(
                                selected = settings.sortOrder == order,
                                onClick = { onUpdate { it.copy(sortOrder = order) } },
                                label = { Text(order.label, maxLines = 1) },
                            )
                        }
                    }
                    SheetSwitchRow("Hide Undefined groups", "Clean out uncategorized playlist noise", settings.hideUndefinedGroups) { v -> onUpdate { it.copy(hideUndefinedGroups = v) } }
                    SheetSwitchRow("Only channels with logos", "Hide entries missing artwork", settings.hideWithoutLogos) { v -> onUpdate { it.copy(hideWithoutLogos = v) } }
                    SheetSwitchRow("Deduplicate by name", "Keep highest-quality mirror per channel", settings.deduplicateByName) { v -> onUpdate { it.copy(deduplicateByName = v) } }
                    SheetSwitchRow("Show quality badges", "Display 4K / 1080p / 720p tags", settings.showResolutionBadges) { v -> onUpdate { it.copy(showResolutionBadges = v) } }
                }

                // 4. Playback & Low-Latency Live
                SheetSection(Icons.Outlined.Speed, "Live Playback Performance") {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        IptvLatencyProfile.entries.forEachIndexed { i, profile ->
                            SegmentedButton(
                                selected = settings.latencyProfile == profile,
                                onClick = { onUpdate { it.copy(latencyProfile = profile) } },
                                shape = SegmentedButtonDefaults.itemShape(i, IptvLatencyProfile.entries.size),
                            ) { Text(profile.label, maxLines = 1, softWrap = false) }
                        }
                    }
                    Text(settings.latencyProfile.subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SheetSwitchRow("Auto-reconnect on drop", "Recover seamlessly when streams stall", settings.autoReconnect) { v -> onUpdate { it.copy(autoReconnect = v) } }
                    SheetSwitchRow("Live-edge catch-up", "Subtle 1.05x sync when lagging behind live", settings.liveCatchUp) { v -> onUpdate { it.copy(liveCatchUp = v) } }
                    SheetSwitchRow("Hardware decoding", "Use MediaCodec for smoother playback", settings.preferHardwareDecoding) { v -> onUpdate { it.copy(preferHardwareDecoding = v) } }
                }

                // 5. Layout
                SheetSection(Icons.Outlined.ViewAgenda, "Layout") {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        IptvViewMode.entries.forEachIndexed { i, mode ->
                            SegmentedButton(
                                selected = settings.viewMode == mode,
                                onClick = { onUpdate { it.copy(viewMode = mode) } },
                                shape = SegmentedButtonDefaults.itemShape(i, IptvViewMode.entries.size),
                            ) { Text(mode.label, maxLines = 1, softWrap = false) }
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
            ) {
                Text("Show ${nf.format(matchedCount)} channels")
            }
            Spacer(modifier = Modifier.height(6.dp))
        }
    }
}

@Composable
private fun SheetSection(
    icon: ImageVector,
    title: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
        }
        content()
    }
}

@Composable
private fun SheetSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onCheckedChange(!checked) }.padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
