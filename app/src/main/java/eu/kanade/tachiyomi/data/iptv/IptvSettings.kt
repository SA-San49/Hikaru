package eu.kanade.tachiyomi.data.iptv

import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
enum class IptvLatencyProfile(val label: String, val subtitle: String, val cacheSecs: Int, val readaheadSecs: Int, val maxBytes: Long, val backBytes: Long, val probeSize: Int, val analyzeSecs: String, val timeoutSecs: Int, val reconnectDelayMax: Int, val catchUpLagSecs: Double) {
    ULTRA_FAST("Ultra-Fast", "Fast channel switching, lighter buffer", 3, 4, 16L * 1024 * 1024, 4L * 1024 * 1024, 262_144, "1.0", 10, 2, 8.0),
    BALANCED("Balanced", "Reliable startup & smooth live playback", 6, 8, 32L * 1024 * 1024, 8L * 1024 * 1024, 524_288, "2.0", 15, 3, 14.0),
    STABLE("Stable", "Extra buffer for unstable connections", 12, 16, 64L * 1024 * 1024, 16L * 1024 * 1024, 1_048_576, "3.0", 25, 5, 28.0),
}

@Serializable
enum class IptvStreamTypeFilter(val label: String) {
    ALL("All"),
    LIVE_ONLY("Live"),
    VOD_ONLY("VOD"),
}

@Serializable
enum class IptvQualityFilter(val label: String, val minHeight: Int) {
    ALL("Any", 0),
    HD_720P("720p+", 720),
    FHD_1080P("1080p+", 1080),
    UHD_4K("4K", 2160),
}

@Serializable
enum class IptvSortOrder(val label: String) {
    SMART("Recommended"),
    NAME_ASC("Name A–Z"),
    NUMBER("Channel #"),
    QUALITY("Quality"),
    COUNTRY("Country"),
}

@Serializable
enum class IptvViewMode(val label: String) {
    LIST("Cards"),
    COMPACT("Compact"),
    GRID("Grid"),
}

@Serializable
data class IptvFilterSettings(
    val preferredLanguages: Set<String> = emptySet(),
    val strictLanguageFilter: Boolean = false,
    val ipRecommendationsEnabled: Boolean = false,
    val manualCountryCode: String? = null,
    val selectedCountries: Set<String> = emptySet(),
    val streamType: IptvStreamTypeFilter = IptvStreamTypeFilter.ALL,
    val minQuality: IptvQualityFilter = IptvQualityFilter.ALL,
    val hideUndefinedGroups: Boolean = false,
    val hideWithoutLogos: Boolean = false,
    val deduplicateByName: Boolean = false,
    val showResolutionBadges: Boolean = true,
    val sortOrder: IptvSortOrder = IptvSortOrder.SMART,
    val viewMode: IptvViewMode = IptvViewMode.LIST,
    val gridColumns: Int = 0,
    val latencyProfile: IptvLatencyProfile = IptvLatencyProfile.BALANCED,
    val autoReconnect: Boolean = true,
    val liveCatchUp: Boolean = true,
    val preferHardwareDecoding: Boolean = true,
) {
    fun effectiveCountry(geo: IpGeoCache?): String? =
        manualCountryCode?.trim()?.uppercase(Locale.US)?.takeIf { it.length == 2 }
            ?: if (ipRecommendationsEnabled) geo?.countryCode?.uppercase(Locale.US)?.takeIf { it.length == 2 } else null

    fun hasActiveChanges(): Boolean =
        activeFilterCount() > 0 || manualCountryCode != null || sortOrder != IptvSortOrder.SMART || preferredLanguages.isNotEmpty() || strictLanguageFilter

    fun activeFilterCount(): Int {
        var count = 0
        if (preferredLanguages.isNotEmpty() && strictLanguageFilter) count++
        if (selectedCountries.isNotEmpty()) count++
        if (streamType != IptvStreamTypeFilter.ALL) count++
        if (minQuality != IptvQualityFilter.ALL) count++
        if (hideUndefinedGroups) count++
        if (hideWithoutLogos) count++
        if (deduplicateByName) count++
        return count
    }

    fun resetFiltersOnly(): IptvFilterSettings = copy(
        preferredLanguages = emptySet(),
        strictLanguageFilter = false,
        manualCountryCode = null,
        selectedCountries = emptySet(),
        streamType = IptvStreamTypeFilter.ALL,
        minQuality = IptvQualityFilter.ALL,
        hideUndefinedGroups = false,
        hideWithoutLogos = false,
        deduplicateByName = false,
        sortOrder = IptvSortOrder.SMART,
    )
}

@Serializable
data class IpGeoCache(
    val countryCode: String,
    val countryName: String,
    val fetchedAtMs: Long,
)

@Serializable
data class IptvPreferencesState(
    val settings: IptvFilterSettings = IptvFilterSettings(),
    val geoCache: IpGeoCache? = null,
)

object IptvChannelMeta {
    private val RES_TAG_REGEX = Regex("""\s*[\(\[]\s*(?:2160p|1440p|1080p|1080i|720p|576p|480p|360p|4K|UHD|FHD|HD|SD|Geo-blocked|Not 24/7)\s*[\)\]]""", RegexOption.IGNORE_CASE)
    private val EXTRA_TAG_REGEX = Regex("""\s{2,}""")
    private val UNDEFINED_GROUPS = setOf("", "undefined", "unknown", "uncategorized", "n/a", "none", "other", "general")
    private val LANG_ALIASES = mapOf(
        "en" to "eng", "eng" to "eng", "hi" to "hin", "hin" to "hin", "ar" to "ara", "ara" to "ara",
        "ja" to "jpn", "jpn" to "jpn", "es" to "spa", "spa" to "spa", "fr" to "fra", "fre" to "fra", "fra" to "fra",
        "de" to "deu", "ger" to "deu", "deu" to "deu", "pt" to "por", "por" to "por", "tr" to "tur", "tur" to "tur",
        "ko" to "kor", "kor" to "kor", "ru" to "rus", "rus" to "rus", "it" to "ita", "ita" to "ita",
        "bn" to "ben", "ben" to "ben", "ta" to "tam", "tam" to "tam", "te" to "tel", "tel" to "tel",
        "ur" to "urd", "urd" to "urd", "ml" to "mal", "mal" to "mal", "mr" to "mar", "mar" to "mar",
        "pa" to "pan", "pan" to "pan", "gu" to "guj", "guj" to "guj", "kn" to "kan", "kan" to "kan",
        "zh" to "zho", "chi" to "zho", "zho" to "zho", "id" to "ind", "ind" to "ind", "fa" to "fas", "per" to "fas", "fas" to "fas",
        "pl" to "pol", "pol" to "pol", "nl" to "nld", "dut" to "nld", "nld" to "nld", "ca" to "cat", "cat" to "cat",
    )
    private val LANG_LABELS = mapOf(
        "eng" to "English", "hin" to "Hindi", "ara" to "Arabic", "jpn" to "Japanese", "spa" to "Spanish",
        "fra" to "French", "deu" to "German", "por" to "Portuguese", "tur" to "Turkish", "kor" to "Korean",
        "rus" to "Russian", "ita" to "Italian", "ben" to "Bengali", "tam" to "Tamil", "tel" to "Telugu",
        "urd" to "Urdu", "mal" to "Malayalam", "mar" to "Marathi", "pan" to "Punjabi", "guj" to "Gujarati",
        "kan" to "Kannada", "zho" to "Chinese", "ind" to "Indonesian", "fas" to "Persian", "pol" to "Polish",
        "nld" to "Dutch", "cat" to "Catalan",
    )
    val popularLanguages = listOf("eng", "hin", "ara", "jpn", "spa", "fra", "deu", "por", "tur", "kor", "ben", "tam", "tel", "urd")

    private val Q_4K = Regex("""\b(2160p|4k|uhd)\b""")
    private val Q_2K = Regex("""\b(1440p|2k)\b""")
    private val Q_FHD = Regex("""\b(1080p|1080i|fhd)\b""")
    private val Q_HD = Regex("""\b(720p|hd)\b""")
    private val Q_SD = Regex("""\b(576p|480p|sd)\b""")
    private val RES_DIM_REGEX = Regex("""(\d{3,4})\s*[xX×]\s*(\d{3,4})""")
    private val Q_HEIGHT_NUM = Regex("""\b(\d{3,4})[pi]\b""")

    fun parseResolutionHeight(resolution: String?, qualityLabel: String?): Int {
        if (!resolution.isNullOrBlank()) {
            RES_DIM_REGEX.find(resolution)?.groupValues?.getOrNull(2)?.toIntOrNull()?.takeIf { it in 120..4320 }?.let { return it }
            Q_HEIGHT_NUM.find(resolution.lowercase(Locale.US))?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 120..4320 }?.let { return it }
        }
        if (!qualityLabel.isNullOrBlank()) {
            val lower = qualityLabel.trim().lowercase(Locale.US)
            Q_HEIGHT_NUM.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 120..4320 }?.let { return it }
            extractQualityHeight(lower).takeIf { it > 0 }?.let { return it }
        }
        return 0
    }

    fun resolveQualityHeight(name: String, resolution: String?, qualityLabel: String?): Int =
        parseResolutionHeight(resolution, qualityLabel).takeIf { it > 0 } ?: extractQualityHeight(name)

    fun extractQualityHeight(name: String): Int {
        val lower = name.lowercase(Locale.US)
        return when {
            Q_4K.containsMatchIn(lower) -> 2160
            Q_2K.containsMatchIn(lower) -> 1440
            Q_FHD.containsMatchIn(lower) -> 1080
            Q_HD.containsMatchIn(lower) -> 720
            Q_SD.containsMatchIn(lower) -> 480
            else -> 0
        }
    }

    fun formatQualityBadge(height: Int): String? = when {
        height >= 2160 -> "4K"
        height >= 1440 -> "2K"
        height >= 1080 -> "1080p"
        height >= 720 -> "720p"
        height >= 576 -> "576p"
        height >= 480 -> "SD"
        height in 1..479 -> "${height}p"
        else -> null
    }

    fun isLowBitrateForHeight(height: Int, bitrateKbps: Int): Boolean {
        if (bitrateKbps <= 0) return false
        return when {
            height >= 2160 -> bitrateKbps < 8000
            height >= 1440 -> bitrateKbps < 5000
            height >= 1080 -> bitrateKbps < 3200
            height >= 720 -> bitrateKbps < 1500
            else -> false
        }
    }

    fun formatAccurateQualityBadge(height: Int, isVerified: Boolean, bitrateKbps: Int = 0): String? {
        val base = formatQualityBadge(height) ?: return null
        return when {
            !isVerified -> "~$base"
            isLowBitrateForHeight(height, bitrateKbps) -> "$base · Low"
            else -> base
        }
    }

    fun cleanDisplayName(raw: String): String =
        raw.replace(RES_TAG_REGEX, "").replace(EXTRA_TAG_REGEX, " ").trim().ifEmpty { raw.trim() }

    private val DYNAMIC_LANG_MAP: Map<String, String> by lazy {
        val map = HashMap<String, String>(LANG_ALIASES)
        LANG_LABELS.forEach { (iso3, label) -> map.putIfAbsent(label.lowercase(Locale.US), iso3) }
        Locale.getISOLanguages().forEach { iso2 ->
            val locale = Locale.forLanguageTag(iso2)
            val iso3 = runCatching { locale.isO3Language.lowercase(Locale.US) }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: return@forEach
            val canonical = LANG_ALIASES[iso3] ?: LANG_ALIASES[iso2.lowercase(Locale.US)] ?: iso3
            map.putIfAbsent(iso2.lowercase(Locale.US), canonical)
            map.putIfAbsent(iso3, canonical)
            val display = locale.getDisplayLanguage(Locale.US).lowercase(Locale.US)
            if (display.isNotBlank()) map.putIfAbsent(display, canonical)
        }
        map
    }

    fun normalizeLangCode(raw: String): String {
        val clean = raw.trim().lowercase(Locale.US)
        if (clean.isEmpty()) return ""
        return DYNAMIC_LANG_MAP[clean]
            ?: runCatching {
                val base = clean.substringBefore('-').substringBefore('_')
                DYNAMIC_LANG_MAP[base] ?: Locale.forLanguageTag(base).isO3Language.lowercase(Locale.US)
            }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: clean
    }

    fun extractLanguageCodes(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        if (raw.indexOfAny(LANG_DELIMITERS) < 0) {
            val single = normalizeLangCode(raw)
            return if (single.isEmpty()) emptySet() else setOf(single)
        }
        val out = LinkedHashSet<String>(2)
        var start = 0
        val len = raw.length
        for (i in 0..len) {
            if (i == len || raw[i] in LANG_DELIMITERS) {
                if (i > start) {
                    val code = normalizeLangCode(raw.substring(start, i))
                    if (code.isNotEmpty()) out.add(code)
                }
                start = i + 1
            }
        }
        return if (out.isEmpty()) emptySet() else out
    }

    fun formatLanguageLabel(code: String): String {
        val norm = normalizeLangCode(code)
        LANG_LABELS[norm]?.let { return it }
        val display = runCatching { Locale.forLanguageTag(norm).getDisplayLanguage(Locale.US) }.getOrNull()
        return if (!display.isNullOrBlank() && !display.equals(norm, true)) display else norm.uppercase(Locale.US)
    }

    private val LANG_DELIMITERS = charArrayOf(';', ',', '/', '|')
    private val MULTI_CODE_SPLIT = Regex("[;,/|\\s]+")

    fun isValidRegionCode(raw: String?): Boolean {
        val clean = raw?.trim()?.uppercase(Locale.US) ?: return false
        return clean.length == 2 && clean.all { it in 'A'..'Z' }
    }

    fun extractCountryCodes(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        val trimmed = raw.trim()
        if (trimmed.length == 2 && trimmed[0].isLetter() && trimmed[1].isLetter()) {
            val upper = trimmed.uppercase(Locale.US)
            return if (isValidRegionCode(upper)) setOf(upper) else emptySet()
        }
        return trimmed.split(MULTI_CODE_SPLIT)
            .map { it.trim().uppercase(Locale.US) }
            .filter { isValidRegionCode(it) }
            .toSet()
    }

    fun formatCountryLabel(code: String): String {
        val upper = code.trim().uppercase(Locale.US)
        if (!isValidRegionCode(upper)) return upper
        val name = runCatching { Locale.Builder().setRegion(upper).build().getDisplayCountry(Locale.US) }.getOrNull()
        return name?.takeIf { it.isNotBlank() && !it.equals(upper, true) } ?: upper
    }

    fun isUndefinedGroup(groupTitle: String): Boolean =
        groupTitle.trim().lowercase(Locale.US) in UNDEFINED_GROUPS

    fun recommendationScore(
        channel: IptvChannel,
        settings: IptvFilterSettings,
        effectiveCountry: String?,
        qualityHeight: Int,
        langCodes: Set<String>,
        countryCodes: Set<String> = extractCountryCodes(channel.country),
        isUndefined: Boolean = isUndefinedGroup(channel.groupTitle),
    ): Int {
        var score = 0
        if (!effectiveCountry.isNullOrBlank() && effectiveCountry in countryCodes) score += 120
        if (settings.preferredLanguages.isNotEmpty() && langCodes.any { it in settings.preferredLanguages }) score += 80
        if (!channel.isVod) score += 15
        if (!channel.logoUrl.isNullOrBlank()) score += 10
        if (!isUndefined) score += 8
        score += when {
            qualityHeight >= 2160 -> 20
            qualityHeight >= 1080 -> 16
            qualityHeight >= 720 -> 10
            else -> 0
        }
        return score
    }
}
