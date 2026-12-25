package mihon.feature.announcements

import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import android.content.Context
import mihon.feature.airingschedule.AniListHttpHelper
import mihon.feature.airingschedule.LiveChartAniListIdMap
import okhttp3.Request
import org.json.JSONArray
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant
import java.time.ZoneOffset

/**
 * Multi-tier fallback for upcoming anime announcements when AniList GraphQL is unavailable:
 *  1. LiveChart upcoming HTML (`livechart.me/tba/tv` + next season) — fast, reliable, AND embeds
 *     the real AniList & MAL IDs in each card footer so cache/watchlist/library matching stay exact.
 *  2. Jikan v4 (`api.jikan.moe/v4/seasons/upcoming`) as secondary backup.
 */
class AnnouncementsFallbackApi(
    private val networkHelper: NetworkHelper = Injekt.get(),
    private val json: Json = Injekt.get(),
) {
    private val directClient get() = AniListHttpHelper.createDirectClient(networkHelper)

    fun fetchAnnouncements(): List<AnnouncementEntry> {
        val liveChart = runCatching { fetchFromLiveChart() }
            .onFailure { e ->
                logcat(LogPriority.WARN, e) { "AnnouncementsFallbackApi: LiveChart fallback failed" }
            }
            .getOrDefault(emptyList())
        if (liveChart.isNotEmpty()) return liveChart

        return runCatching { fetchFromJikan() }
            .onFailure { e ->
                logcat(LogPriority.WARN, e) { "AnnouncementsFallbackApi: Jikan fallback failed" }
            }
            .getOrDefault(emptyList())
    }

    private fun fetchFromLiveChart(): List<AnnouncementEntry> {
        val byId = LinkedHashMap<Int, AnnouncementEntry>(280)
        for (url in LIVECHART_UPCOMING_URLS) {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", "https://www.livechart.me/")
                .build()
            val html = runCatching {
                directClient.newCall(request).execute().use { res ->
                    if (!res.isSuccessful) null else res.body.string()
                }
            }.getOrNull() ?: continue
            runCatching { Injekt.get<Context>() }.getOrNull()?.let { ctx ->
                runCatching { LiveChartAniListIdMap.recordFromHtml(ctx, html) }
            }
            parseLiveChartUpcoming(html).forEach { entry ->
                byId.putIfAbsent(entry.mediaId, entry)
            }
        }
        return byId.values.toList()
    }

    private fun parseLiveChartUpcoming(html: String): List<AnnouncementEntry> {
        val doc = Jsoup.parse(html, "https://www.livechart.me/")
        val nowMs = System.currentTimeMillis()
        return doc.select("article[data-anime-id]").mapNotNull { card ->
            parseLiveChartCard(card, nowMs)
        }
    }

    private fun parseLiveChartCard(card: Element, nowMs: Long): AnnouncementEntry? {
        val lcId = card.attr("data-anime-item-id").toIntOrNull()
            ?: card.attr("data-anime-id").toIntOrNull()
            ?: return null

        val aniListHref = card.selectFirst("a.anilist[href*='anilist.co/anime/']")?.attr("href").orEmpty()
        val aniListId = ANILIST_ID_REGEX.find(aniListHref)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val malHref = card.selectFirst("a.mal[href*='myanimelist.net/anime/']")?.attr("href").orEmpty()
        val malId = MAL_ID_REGEX.find(malHref)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val englishTitle = card.attr("data-anime-item-english-title").trim().ifBlank { null }
        val romajiTitle = card.attr("data-anime-item-romanized-native-title").trim().ifBlank { null }
        val nativeTitle = card.attr("data-anime-item-native-title").trim().ifBlank { null }
        val visibleTitle = card.selectFirst("a[data-anime-item-target='preferredTitle']")?.text()?.trim()?.ifBlank { null }
        val primaryTitle = AnnouncementTextBuilder.preferredTitle(
            english = englishTitle ?: visibleTitle,
            romaji = romajiTitle,
            userPreferred = visibleTitle ?: englishTitle ?: romajiTitle,
        ) ?: return null

        val synonyms = runCatching {
            val raw = card.attr("data-anime-item-alternate-titles")
            if (raw.isBlank()) {
                emptyList()
            } else {
                val arr = JSONArray(raw)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i).trim()
                        if (s.isNotEmpty()) add(s)
                    }
                }
            }
        }.getOrDefault(emptyList())

        val premiereEpochSec = card.attr("data-anime-item-premiere-value").toLongOrNull()?.takeIf { it > 0L }
        val premierePrecision = card.attr("data-anime-item-premiere-precision").toIntOrNull() ?: 0
        val exactReleaseMillis = if (premiereEpochSec != null && premierePrecision >= 3) {
            (premiereEpochSec * 1000L).takeIf { it >= nowMs - GRACE_PAST_MILLIS }
        } else {
            null
        }
        val expectedYear = premiereEpochSec?.let {
            Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC).year
        }

        val img = card.selectFirst("img[data-anime-item-target='poster']")
        val coverUrl = extractBestSrcsetUrl(img?.attr("srcset"))
            ?: img?.attr("src")?.trim()?.takeIf { it.isNotEmpty() }

        val genres = card.select("ol.lc-anime-details-card__tags li a")
            .mapNotNull { it.text().trim().takeIf(String::isNotEmpty) }
        val studios = card.select("ol.lc-anime-details-card__studios li a")
            .mapNotNull { it.text().trim().takeIf(String::isNotEmpty) }
        val metaDivs = card.select("div.lc-anime-details-card__metadata div")
        val sourceText = metaDivs.getOrNull(0)?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val epsText = metaDivs.getOrNull(1)?.text().orEmpty()
        val episodes = EP_COUNT_REGEX.find(epsText)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val rawSynopsis = card.selectFirst("div[data-anime-item-target='synopsis']")?.text()?.trim().orEmpty()
        val synopsis = rawSynopsis.takeIf {
            it.isNotEmpty() && !it.startsWith("No synopsis added", ignoreCase = true)
        }

        val releaseState = card.selectFirst("div.lc-anime-details-card__poster-overlays__release-state")?.text().orEmpty()
        val allOverlayText = card.select("div.lc-anime-details-card__poster-overlays").text()
        // Reject cards that are already airing (EP 2+ or premiere more than 12h in the past).
        if (ALREADY_AIRING_EP_REGEX.containsMatchIn(allOverlayText) ||
            ALREADY_AIRING_EP_REGEX.containsMatchIn(releaseState)
        ) {
            return null
        }
        if (premiereEpochSec != null && premierePrecision >= 3 &&
            premiereEpochSec * 1000L < nowMs - GRACE_PAST_MILLIS
        ) {
            return null
        }
        val formatGuess = when {
            releaseState.contains("Movie", ignoreCase = true) -> "MOVIE"
            releaseState.contains("OVA", ignoreCase = true) -> "OVA"
            releaseState.contains("ONA", ignoreCase = true) -> "ONA"
            releaseState.contains("Special", ignoreCase = true) -> "SPECIAL"
            else -> "TV"
        }

        return AnnouncementEntry(
            // Prefer the real AniList ID from LiveChart's footer so cache/watchlist/library match seamlessly.
            mediaId = aniListId ?: -lcId,
            idMal = malId,
            siteUrl = aniListId?.let { "https://anilist.co/anime/$it" } ?: "https://www.livechart.me/anime/$lcId",
            title = primaryTitle,
            romajiTitle = romajiTitle?.takeIf { !it.equals(primaryTitle, ignoreCase = true) },
            nativeTitle = nativeTitle,
            synonyms = synonyms,
            hasEnglishTitle = !englishTitle.isNullOrBlank(),
            category = AnnouncementTextBuilder.categoryForFormat(formatGuess),
            relationKind = AnnouncementTextBuilder.classifyRelationKind(
                source = sourceText?.uppercase()?.replace(' ', '_'),
                relationTypes = emptyList(),
            ),
            format = formatGuess,
            source = sourceText,
            status = "NOT_YET_RELEASED",
            description = AnnouncementTextBuilder.cleanDescription(synopsis),
            adaptationSourceType = AnnouncementTextBuilder.sourceLabel(sourceText?.uppercase()?.replace(' ', '_')),
            expectedYear = expectedYear,
            episodes = episodes,
            coverImageUrl = coverUrl,
            bannerImageUrl = null,
            exactReleaseDate = exactReleaseMillis,
            fetchedFrom = "LiveChart (fallback)",
            genres = genres,
            studios = studios,
            isAdult = genres.any { it.equals("Hentai", ignoreCase = true) },
        )
    }

    private fun extractBestSrcsetUrl(srcset: String?): String? {
        if (srcset.isNullOrBlank()) return null
        val candidates = srcset.split(',')
            .mapNotNull { part ->
                val tokens = part.trim().split(Regex("""\s+"""))
                val url = tokens.firstOrNull()?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
                val scale = tokens.getOrNull(1)?.removeSuffix("x")?.toFloatOrNull() ?: 1f
                url to scale
            }
        return candidates.maxByOrNull { it.second }?.first
    }

    private fun fetchFromJikan(): List<AnnouncementEntry> {
        val request = Request.Builder()
            .url("https://api.jikan.moe/v4/seasons/upcoming")
            .build()
        val body = directClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.body.string()
        }
        val parsed = fallbackJson.decodeFromString<JikanUpcomingResponse>(body)
        return parsed.data.mapNotNull { it.toAnnouncementEntry() }
    }

    private fun JikanAnimeDto.toAnnouncementEntry(): AnnouncementEntry? {
        val titleText = AnnouncementTextBuilder.preferredTitle(
            english = titleEnglish,
            romaji = title,
            userPreferred = title,
        ) ?: return null
        val romajiText = title?.trim()?.takeIf { it.isNotEmpty() && !it.equals(titleText, ignoreCase = true) }
        val category = AnnouncementTextBuilder.categoryForFormat(type)
        val relationKind = AnnouncementTextBuilder.classifyRelationKind(
            source = source?.uppercase()?.replace(' ', '_'),
            relationTypes = emptyList(),
        )
        return AnnouncementEntry(
            mediaId = -malId,
            title = titleText,
            romajiTitle = romajiText,
            category = category,
            relationKind = relationKind,
            format = type?.uppercase(),
            source = source,
            description = AnnouncementTextBuilder.cleanDescription(synopsis),
            adaptationSourceType = AnnouncementTextBuilder.sourceLabel(source?.uppercase()?.replace(' ', '_')),
            expectedYear = year,
            episodes = episodes,
            coverImageUrl = images?.jpg?.largeImageUrl ?: images?.jpg?.imageUrl,
            bannerImageUrl = null,
            exactReleaseDate = null,
            fetchedFrom = "MAL (Jikan, fallback)",
            popularity = members,
            favourites = favorites,
            score = score?.let { (it * TEN).toInt() },
            genres = genres.mapNotNull { it.name?.trim()?.takeIf(String::isNotEmpty) },
            studios = studios.mapNotNull { it.name?.trim()?.takeIf(String::isNotEmpty) },
        )
    }

    companion object {
        private const val TEN = 10.0
        private const val GRACE_PAST_MILLIS = 12L * 60L * 60L * 1000L
        private val LIVECHART_UPCOMING_URLS = listOf(
            "https://www.livechart.me/tba/tv",
            "https://www.livechart.me/winter-2027/tv",
        )
        private val ANILIST_ID_REGEX = Regex("""anilist\.co/anime/(\d+)""")
        private val MAL_ID_REGEX = Regex("""myanimelist\.net/anime/(\d+)""")
        private val EP_COUNT_REGEX = Regex("""(\d+)\s*eps?\b""", RegexOption.IGNORE_CASE)
        private val ALREADY_AIRING_EP_REGEX = Regex("""\bEP\s*([2-9]|\d{2,})\b""", RegexOption.IGNORE_CASE)
        private val fallbackJson = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            isLenient = true
        }
    }
}

@Serializable
private data class JikanUpcomingResponse(val data: List<JikanAnimeDto> = emptyList())

@Serializable
private data class JikanAnimeDto(
    @SerialName("mal_id") val malId: Int,
    val title: String? = null,
    @SerialName("title_english") val titleEnglish: String? = null,
    val type: String? = null,
    val source: String? = null,
    val synopsis: String? = null,
    val year: Int? = null,
    val episodes: Int? = null,
    val score: Double? = null,
    val members: Int? = null,
    val favorites: Int? = null,
    val genres: List<JikanNameDto> = emptyList(),
    val studios: List<JikanNameDto> = emptyList(),
    val images: JikanImagesDto? = null,
)

@Serializable
private data class JikanNameDto(val name: String? = null)

@Serializable
private data class JikanImagesDto(val jpg: JikanJpgDto? = null)

@Serializable
private data class JikanJpgDto(
    @SerialName("image_url") val imageUrl: String? = null,
    @SerialName("large_image_url") val largeImageUrl: String? = null,
)
