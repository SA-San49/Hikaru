package mihon.feature.airingschedule

import android.content.Context
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class LiveChartScheduleRepository {
    private val networkHelper: NetworkHelper by injectLazy()
    private val directClient get() = AniListHttpHelper.createDirectClient(networkHelper)
    private val cfClient get() = networkHelper.cloudflareClient

    suspend fun getWeeklySchedule(
        weekStart: Long,
        weekEnd: Long,
    ): List<AiringScheduleEntry> {
        // Always query LiveChart using UTC calendar dates derived from UTC epoch bounds.
        // LiveChart's data-timestamp values are strictly UTC Unix epoch seconds; converting to
        // device-local timezone happens only after fetching/filtering.
        val startDateUtc = Instant.ofEpochSecond(weekStart).atZone(ZoneOffset.UTC).toLocalDate()
        val endDateUtc = Instant.ofEpochSecond((weekEnd - 1).coerceAtLeast(weekStart))
            .atZone(ZoneOffset.UTC)
            .toLocalDate()

        val isSingleWeekWindow = (weekEnd - weekStart) <= SEVEN_DAYS_SECONDS
        val datesToFetch = linkedSetOf<LocalDate>().apply {
            if (isSingleWeekWindow) {
                add(startDateUtc)
                // LiveChart's 7-day UTC page starts ~16:00 UTC the previous day, so include the
                // next week anchor when endDateUtc could extend past the first page's UTC tail.
                if (endDateUtc.isAfter(startDateUtc.plusDays(DAYS_PER_WEEK - 2))) {
                    add(endDateUtc)
                }
            } else {
                var cursor: LocalDate = startDateUtc
                while (!cursor.isAfter(endDateUtc)) {
                    add(cursor)
                    cursor = cursor.plusDays(DAYS_PER_WEEK)
                }
                val last = lastOrNull()
                if (last != null && last.plusDays(DAYS_PER_WEEK - 2).isBefore(endDateUtc)) {
                    add(endDateUtc)
                }
            }
        }.toList()

        val allEntries = if (datesToFetch.size <= 1) {
            datesToFetch.flatMap { date ->
                val html = fetchSchedulePage(date)
                LiveChartScheduleParser.parse(
                    html = html,
                    weekStart = weekStart,
                    weekEnd = weekEnd,
                )
            }
        } else {
            val semaphore = Semaphore(MAX_CONCURRENT_REQUESTS)
            coroutineScope {
                datesToFetch.map { date ->
                    async {
                        semaphore.withPermit {
                            val html = fetchSchedulePage(date)
                            LiveChartScheduleParser.parse(
                                html = html,
                                weekStart = weekStart,
                                weekEnd = weekEnd,
                            )
                        }
                    }
                }.awaitAll().flatten()
            }
        }

        val filteredEntries = allEntries
            .filter { it.airingAt in weekStart until weekEnd }

        val appContext = runCatching { Injekt.get<Context>() }.getOrNull()
        val canonicalized = if (appContext != null && filteredEntries.isNotEmpty()) {
            val missingLcIds = filteredEntries
                .mapNotNull { entry -> (-entry.mediaId).takeIf { entry.mediaId < 0 } }
                .distinct()
            runCatching {
                LiveChartAniListIdMap.ensureSeasonalMappingsLoaded(
                    context = appContext,
                    directClient = directClient,
                    cfClient = cfClient,
                    missingLiveChartIds = missingLcIds,
                )
            }
            filteredEntries.map { entry ->
                if (entry.mediaId < 0) {
                    val aniListId = LiveChartAniListIdMap.get(-entry.mediaId)
                    if (aniListId != null && aniListId > 0) {
                        entry.copy(mediaId = aniListId)
                    } else {
                        entry
                    }
                } else {
                    entry
                }
            }
        } else {
            filteredEntries
        }

        val deduped = canonicalized
            .distinctBy { "${it.mediaId}:${it.episode}:${it.airingAt}" }
            .sortedBy { it.airingAt }

        if (deduped.isEmpty()) {
            throw IOException("LiveChart schedule returned no parseable entries")
        }
        return deduped
    }

    private suspend fun fetchSchedulePage(scheduleDate: LocalDate): String {
        rateLimit()
        val request = Request.Builder()
            .url("$SCHEDULE_URL?date=$scheduleDate&titles=$LIVE_CHART_TITLE_LANGUAGE")
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Referer", "https://www.livechart.me/")
            .build()

        val directRes = directClient.newCall(request).await()
        val (code, body, server, cfRay, cfMitigated, ok) = directRes.use { res ->
            LcResponse(
                code = res.code,
                body = res.body.string(),
                server = res.header("Server"),
                cfRay = res.header("CF-Ray"),
                cfMitigated = res.header("cf-mitigated"),
                isSuccessful = res.isSuccessful,
            )
        }
        if (ok) return body
        if (AniListHttpHelper.isCloudflareOrWafChallenge(code, body, server, cfMitigated)) {
            val cfRes = cfClient.newCall(request).await()
            cfRes.use { res ->
                val cfBody = res.body.string()
                if (res.isSuccessful) return cfBody
                throw IOException(
                    "LiveChart " + AniListHttpHelper.formatRealHttpError(
                        code = res.code,
                        rawBody = cfBody,
                        server = res.header("Server"),
                        cfRay = res.header("CF-Ray"),
                    ),
                )
            }
        }
        throw IOException(
            "LiveChart " + AniListHttpHelper.formatRealHttpError(
                code = code,
                rawBody = body,
                server = server,
                cfRay = cfRay,
            ),
        )
    }

    private suspend fun rateLimit() {
        requestMutex.withLock {
            val elapsed = System.currentTimeMillis() - lastRequestAt
            if (elapsed < MIN_REQUEST_INTERVAL_MS) {
                delay(MIN_REQUEST_INTERVAL_MS - elapsed)
            }
            lastRequestAt = System.currentTimeMillis()
        }
    }

    companion object {
        private const val SCHEDULE_URL = "https://www.livechart.me/schedule"
        internal const val LIVE_CHART_TITLE_LANGUAGE = "english"
        private const val MIN_REQUEST_INTERVAL_MS = 100L
        private const val MAX_CONCURRENT_REQUESTS = 3
        private const val SEVEN_DAYS_SECONDS = 7L * 24L * 60L * 60L
        private const val DAYS_PER_WEEK = 7L
        private val requestMutex = Mutex()
        private var lastRequestAt = 0L
    }
}

internal object LiveChartScheduleParser {
    private val episodeRegex = Regex("""\bEP\s*(\d+)\b""", RegexOption.IGNORE_CASE)
    private val scheduleIdRegex = Regex("""/schedules/(\d+)""")
    private const val WIDTH_SCORE_DIVISOR = 100f

    fun parse(
        html: String,
        weekStart: Long,
        weekEnd: Long,
    ): List<AiringScheduleEntry> {
        val document = Jsoup.parse(html, "https://www.livechart.me/")

        // 1. Current LiveChart markup: timeslot wrapper holds data-timestamp, child blocks hold data-anime-item-id.
        val modernEntries = parseModernMarkup(document, weekStart, weekEnd)
        if (modernEntries.isNotEmpty()) {
            return modernEntries
        }

        // 2. Legacy LiveChart markup fallback (kept for compatibility & older fixtures).
        return parseLegacyMarkup(document, weekStart, weekEnd)
    }

    private fun parseModernMarkup(
        document: org.jsoup.nodes.Document,
        weekStart: Long,
        weekEnd: Long,
    ): List<AiringScheduleEntry> {
        val results = mutableListOf<AiringScheduleEntry>()
        val timeslots = document.select("div.lc-timetable-timeslot[data-timestamp]")
        for (timeslot in timeslots) {
            val airingAt = timeslot.attr("data-timestamp").toLongOrNull()
                ?: parseTimeElementEpoch(timeslot)
                ?: continue
            if (airingAt < weekStart || airingAt >= weekEnd) continue

            val blocks = timeslot.select("div.lc-timetable-anime-block[data-anime-item-id]")
            for (block in blocks) {
                val liveChartAnimeId = block.attr("data-anime-item-id").toIntOrNull() ?: continue

                val englishTitle = block.attr("data-anime-item-english-title").trim().ifBlank { null }
                val romajiTitle = block.attr("data-anime-item-romanized-native-title").trim().ifBlank { null }
                val visibleTitle = block.selectFirst("a.lc-timetable-anime-block__title")
                    ?.text()
                    ?.trim()
                    .orEmpty()
                    .ifBlank {
                        block.selectFirst("a.lc-timetable-anime-block__title")
                            ?.attr("title")
                            ?.trim()
                            .orEmpty()
                    }
                val primaryTitle = visibleTitle.ifBlank { englishTitle ?: romajiTitle.orEmpty() }
                if (primaryTitle.isBlank()) continue

                val labelEl = block.selectFirst("a.lc-timetable-anime-block__label")
                val releaseLabel = labelEl?.text().orEmpty()
                val episode = episodeRegex
                    .find(releaseLabel)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.toIntOrNull()
                    ?: 0

                val scheduleId = labelEl
                    ?.attr("href")
                    ?.let { scheduleIdRegex.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
                    ?: block.select("a[href*='/schedules/']")
                        .firstOrNull()
                        ?.attr("href")
                        ?.let { scheduleIdRegex.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
                    ?: (liveChartAnimeId * 1000 + episode)

                val posterImg = block.selectFirst("img.lc-timetable-anime-block__poster")
                    ?: block.selectFirst("img")
                val coverImageUrl = extractBestPosterUrl(posterImg)
                val totalEpisodes = block.attr("data-anime-item-total-episodes").toIntOrNull()
                val format = inferFormat(releaseLabel)

                results += AiringScheduleEntry(
                    scheduleId = scheduleId,
                    airingAt = airingAt,
                    episode = episode,
                    mediaId = -liveChartAnimeId,
                    titleUserPreferred = primaryTitle,
                    titleEnglish = englishTitle ?: primaryTitle,
                    titleRomaji = romajiTitle ?: primaryTitle,
                    coverImageUrl = coverImageUrl,
                    totalEpisodes = totalEpisodes,
                    format = format,
                    isAdult = false,
                )
            }
        }
        return results
            .distinctBy { it.scheduleId }
            .sortedBy { it.airingAt }
    }

    private fun parseLegacyMarkup(
        document: org.jsoup.nodes.Document,
        weekStart: Long,
        weekEnd: Long,
    ): List<AiringScheduleEntry> {
        return document
            .select("div.lc-timetable-anime-block[data-schedule-anime-id]")
            .mapNotNull { element ->
                val liveChartAnimeId = element
                    .attr("data-schedule-anime-id")
                    .toIntOrNull()
                    ?: return@mapNotNull null
                val airingAt = element
                    .attr("data-schedule-anime-release-date-value")
                    .toLongOrNull()
                    ?: return@mapNotNull null
                if (airingAt < weekStart || airingAt >= weekEnd) return@mapNotNull null

                val title = element
                    .attr("data-schedule-anime-title")
                    .trim()
                    .ifBlank {
                        element.selectFirst("a.lc-tt-anime-title")
                            ?.attr("title")
                            .orEmpty()
                            .trim()
                    }
                if (title.isBlank()) return@mapNotNull null

                val releaseLabel = element
                    .selectFirst(".lc-tt-release-label")
                    ?.text()
                    .orEmpty()
                val episode = episodeRegex
                    .find(releaseLabel)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.toIntOrNull()
                    ?: 0
                val scheduleId = element
                    .select("a[href*='/schedules/']")
                    .firstOrNull()
                    ?.attr("href")
                    ?.let { scheduleIdRegex.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
                    ?: liveChartAnimeId
                val coverImageUrl = extractBestPosterUrl(
                    element.selectFirst("img[data-schedule-anime-target='poster']"),
                )
                val totalEpisodes = element
                    .attr("data-schedule-anime-total-episodes-value")
                    .toIntOrNull()

                AiringScheduleEntry(
                    scheduleId = scheduleId,
                    airingAt = airingAt,
                    episode = episode,
                    mediaId = -liveChartAnimeId,
                    titleUserPreferred = title,
                    titleEnglish = title,
                    titleRomaji = title,
                    coverImageUrl = coverImageUrl,
                    totalEpisodes = totalEpisodes,
                    isAdult = false,
                )
            }
            .distinctBy { it.scheduleId }
            .sortedBy { it.airingAt }
    }

    private fun parseTimeElementEpoch(timeslot: Element): Long? {
        val iso = timeslot.selectFirst("time[datetime]")?.attr("datetime")?.trim().orEmpty()
        if (iso.isBlank()) return null
        return runCatching {
            java.time.OffsetDateTime.parse(iso).toEpochSecond()
        }.getOrElse {
            runCatching {
                java.time.LocalDateTime.parse(iso).toEpochSecond(ZoneOffset.UTC)
            }.getOrNull()
        }
    }

    private fun extractBestPosterUrl(img: Element?): String {
        if (img == null) return ""
        val srcset = img.attr("srcset").trim()
        if (srcset.isNotBlank()) {
            val bestCandidate = srcset.split(",")
                .mapNotNull { rawEntry ->
                    val parts = rawEntry.trim().split(Regex("\\s+"))
                    val candidateUrl = parts.firstOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val descriptor = parts.getOrNull(1)?.lowercase().orEmpty()
                    val score = when {
                        descriptor.endsWith("x") -> descriptor.dropLast(1).toFloatOrNull() ?: 1f
                        descriptor.endsWith("w") -> (descriptor.dropLast(1).toFloatOrNull() ?: 0f) / WIDTH_SCORE_DIVISOR
                        else -> 1f
                    }
                    candidateUrl to score
                }
                .maxByOrNull { it.second }
                ?.first
            if (!bestCandidate.isNullOrBlank()) {
                return resolveUrl(bestCandidate)
            }
        }
        return img.absUrl("src").ifBlank { resolveUrl(img.attr("src").trim()) }
    }

    private fun resolveUrl(raw: String): String {
        if (raw.isBlank()) return ""
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        return "https://www.livechart.me/${raw.trimStart('/')}"
    }

    private fun inferFormat(releaseLabel: String): String? {
        val upper = releaseLabel.uppercase()
        return when {
            "MOVIE" in upper -> "MOVIE"
            "OVA" in upper -> "OVA"
            "ONA" in upper || "STREAMING" in upper -> "ONA"
            "SPECIAL" in upper -> "SPECIAL"
            "TV" in upper -> "TV"
            else -> null
        }
    }
}


private data class LcResponse(
    val code: Int,
    val body: String,
    val server: String?,
    val cfRay: String?,
    val cfMitigated: String?,
    val isSuccessful: Boolean,
)
