package mihon.feature.airingschedule

import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import tachiyomi.core.common.util.lang.withIOContext
import uy.kohesive.injekt.injectLazy
import java.io.IOException
import java.time.YearMonth
import java.time.ZoneId

/**
 * Result of fetching an airing schedule, including live telemetry of which source actually
 * served the schedule and whether fallback was triggered.
 */
data class ScheduleFetchResult(
    val entries: List<AiringScheduleEntry>,
    val requestedSource: SchedulePreferences.ScheduleSource,
    val activeSource: SchedulePreferences.ScheduleSource,
    val usedFallback: Boolean,
    val primaryError: String? = null,
    val fetchedAtMillis: Long = System.currentTimeMillis(),
)

/**
 * Fetches weekly or full-month airing schedules from AniList or LiveChart with automatic fallback.
 *
 * Uses aliased multi-page GraphQL requests for AniList (up to 4 pages = 200 episodes in a single
 * HTTP round-trip) coordinated through [AniListHttpHelper] so both Schedule and Announcements
 * share dynamic rate-limit tracking (including degraded 30 req/min mode), real unmasked error
 * reporting, and an on-demand Chromium WebView bridge when Cloudflare blocks OkHttp.
 */
class AiringScheduleRepository {
    private val networkHelper: NetworkHelper by injectLazy()
    private val json: Json by injectLazy()
    private val liveChartRepository = LiveChartScheduleRepository()
    private val client get() = AniListHttpHelper.createDirectClient(networkHelper)

    suspend fun getWeeklySchedule(
        weekStart: Long,
        weekEnd: Long,
        includeAdult: Boolean = false,
        titleLanguage: SchedulePreferences.TitleLanguage = SchedulePreferences.TitleLanguage.ROMAJI,
        primarySource: SchedulePreferences.ScheduleSource = SchedulePreferences.ScheduleSource.ANILIST,
    ): List<AiringScheduleEntry> = getScheduleWithStatus(
        rangeStart = weekStart,
        rangeEnd = weekEnd,
        includeAdult = includeAdult,
        titleLanguage = titleLanguage,
        primarySource = primarySource,
        maxPages = null,
    ).entries

    suspend fun getMonthlySchedule(
        yearMonth: YearMonth,
        includeAdult: Boolean = false,
        titleLanguage: SchedulePreferences.TitleLanguage = SchedulePreferences.TitleLanguage.USER_PREFERRED,
        primarySource: SchedulePreferences.ScheduleSource = SchedulePreferences.ScheduleSource.ANILIST,
    ): ScheduleFetchResult {
        val zone = ZoneId.systemDefault()
        val monthStart = yearMonth.atDay(1).atStartOfDay(zone).toEpochSecond()
        val nextMonthStart = yearMonth.plusMonths(1).atDay(1).atStartOfDay(zone).toEpochSecond()
        return getScheduleWithStatus(
            rangeStart = monthStart,
            rangeEnd = nextMonthStart,
            includeAdult = includeAdult,
            titleLanguage = titleLanguage,
            primarySource = primarySource,
            maxPages = null,
        )
    }

    suspend fun getScheduleWithStatus(
        rangeStart: Long,
        rangeEnd: Long,
        includeAdult: Boolean = true,
        titleLanguage: SchedulePreferences.TitleLanguage = SchedulePreferences.TitleLanguage.USER_PREFERRED,
        primarySource: SchedulePreferences.ScheduleSource = SchedulePreferences.ScheduleSource.ANILIST,
        maxPages: Int? = null,
    ): ScheduleFetchResult = withIOContext {
        val fallbackSource = when (primarySource) {
            SchedulePreferences.ScheduleSource.ANILIST -> SchedulePreferences.ScheduleSource.LIVECHART
            SchedulePreferences.ScheduleSource.LIVECHART -> SchedulePreferences.ScheduleSource.ANILIST
        }

        var primaryError: Exception? = null
        val primaryEntries = try {
            fetchFromSource(
                source = primarySource,
                rangeStart = rangeStart,
                rangeEnd = rangeEnd,
                includeAdult = includeAdult,
                maxPages = maxPages,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            primaryError = e
            null
        }

        if (!primaryEntries.isNullOrEmpty()) {
            return@withIOContext ScheduleFetchResult(
                entries = primaryEntries,
                requestedSource = primarySource,
                activeSource = primarySource,
                usedFallback = false,
                primaryError = null,
            )
        }

        val fallbackEntries = try {
            fetchFromSource(
                source = fallbackSource,
                rangeStart = rangeStart,
                rangeEnd = rangeEnd,
                includeAdult = includeAdult,
                maxPages = maxPages,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (fallbackError: Exception) {
            primaryError?.let { error ->
                error.addSuppressed(fallbackError)
                throw error
            }
            throw fallbackError
        }

        ScheduleFetchResult(
            entries = fallbackEntries,
            requestedSource = primarySource,
            activeSource = fallbackSource,
            usedFallback = true,
            primaryError = primaryError?.message?.take(220) ?: "Returned no entries",
        )
    }

    /**
     * Directly probes [source] without falling back, so Schedule Settings accurately reports
     * whether the user's selected primary source is working and shows the real API error if not.
     */
    suspend fun testSource(
        source: SchedulePreferences.ScheduleSource,
        rangeStart: Long,
        rangeEnd: Long,
    ): Result<Int> = withIOContext {
        try {
            val entries = when (source) {
                SchedulePreferences.ScheduleSource.ANILIST ->
                    getAniListSchedule(rangeStart, rangeEnd, maxPages = 1)
                SchedulePreferences.ScheduleSource.LIVECHART ->
                    liveChartRepository.getWeeklySchedule(rangeStart, rangeEnd)
            }
            if (entries.isEmpty()) {
                Result.failure(IOException("${source.displayName()} returned 0 entries"))
            } else {
                Result.success(entries.size)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun fetchFromSource(
        source: SchedulePreferences.ScheduleSource,
        rangeStart: Long,
        rangeEnd: Long,
        includeAdult: Boolean,
        maxPages: Int?,
    ): List<AiringScheduleEntry> = when (source) {
        SchedulePreferences.ScheduleSource.ANILIST -> {
            // Always fetch all entries (including 18+) so toggling "Show 18+ anime" works
            // instantaneously from cache without losing adult entries.
            getAniListSchedule(rangeStart, rangeEnd, maxPages = maxPages)
        }
        SchedulePreferences.ScheduleSource.LIVECHART -> {
            if (!includeAdult) {
                liveChartRepository.getWeeklySchedule(
                    weekStart = rangeStart,
                    weekEnd = rangeEnd,
                )
            } else {
                coroutineScope {
                    val liveChartDeferred = async {
                        liveChartRepository.getWeeklySchedule(
                            weekStart = rangeStart,
                            weekEnd = rangeEnd,
                        )
                    }
                    val adultDeferred = async {
                        try {
                            getAniListSchedule(rangeStart, rangeEnd, maxPages = maxPages)
                                .filter { it.isAdult }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                    (liveChartDeferred.await() + adultDeferred.await())
                        .distinctBy { "${it.mediaId}:${it.episode}:${it.airingAt}" }
                        .sortedBy { it.airingAt }
                }
            }
        }
    }

    private suspend fun getAniListSchedule(
        rangeStart: Long,
        rangeEnd: Long,
        maxPages: Int? = null,
    ): List<AiringScheduleEntry> {
        if (maxPages != null && maxPages < 1) return emptyList()
        val allEntries = mutableListOf<AiringScheduleEntry>()
        val seenScheduleIds = HashSet<Int>()
        var nextPage = 1

        // Weekly schedules fit in 1 aliased call (3-4 pages = 150-200 episodes in ~350ms).
        while (maxPages == null || nextPage <= maxPages) {
            val remaining = maxPages?.let { (it - nextPage + 1).coerceAtLeast(1) }
            val chunkSize = when {
                remaining != null -> remaining.coerceAtMost(ALIASED_PAGES_PER_REQUEST)
                nextPage == 1 -> INITIAL_ALIASED_PAGES
                else -> ALIASED_PAGES_PER_REQUEST
            }
            val pageNumbers = (nextPage until (nextPage + chunkSize)).toList()
            val results = fetchAliasedPages(rangeStart, rangeEnd, pageNumbers)

            var hasMore = true
            for (pageNum in pageNumbers) {
                val pageResult = results[pageNum] ?: run {
                    hasMore = false
                    break
                }
                appendInRangeEntries(
                    entries = pageResult.entries,
                    rangeStart = rangeStart,
                    rangeEnd = rangeEnd,
                    seenScheduleIds = seenScheduleIds,
                    target = allEntries,
                )
                if (!pageResult.hasNextPage || pageResult.entries.isEmpty()) {
                    hasMore = false
                    break
                }
            }
            if (!hasMore || pageNumbers.size < 1) break
            nextPage += pageNumbers.size
        }

        return allEntries
    }

    private suspend fun fetchAliasedPages(
        rangeStart: Long,
        rangeEnd: Long,
        pageNumbers: List<Int>,
    ): Map<Int, PageResult> {
        val queryBuilder = StringBuilder("query AiringScheduleBatch(\$weekStart:Int,\$weekEnd:Int){")
        pageNumbers.forEach { p ->
            queryBuilder.append("p").append(p)
                .append(":Page(page:").append(p).append(",perPage:50){")
                .append(AIRING_SCHEDULE_PAGE_FIELDS)
                .append("}")
        }
        queryBuilder.append("}")

        val payload = buildJsonObject {
            put("query", queryBuilder.toString())
            putJsonObject("variables") {
                put("weekStart", rangeStart.toInt())
                put("weekEnd", rangeEnd.toInt())
            }
        }

        val response = AniListHttpHelper.executePost(
            client = client,
            payloadJson = payload.toString(),
            estimatedCost = pageNumbers.size,
            allowWebViewFallback = true,
        )

        val root = json.decodeFromString(JsonElement.serializer(), response.body) as? JsonObject
            ?: throw IOException("AniList returned invalid JSON")

        val graphQlError = AniListHttpHelper.parseGraphQlErrors(response.body)
        val dataObj = root["data"] as? JsonObject
        if (dataObj == null) {
            throw IOException(graphQlError ?: "AniList response missing data")
        }

        val mapped = LinkedHashMap<Int, PageResult>(pageNumbers.size)
        for (p in pageNumbers) {
            val pageElem = dataObj["p$p"] ?: continue
            val pageObj = runCatching {
                json.decodeFromJsonElement(ALPage.serializer(), pageElem)
            }.getOrNull() ?: continue
            mapped[p] = PageResult(
                entries = pageObj.airingSchedules.mapNotNull { it.toEntry() },
                hasNextPage = pageObj.pageInfo?.hasNextPage ?: false,
            )
        }
        if (mapped.isEmpty() && !graphQlError.isNullOrBlank()) {
            throw IOException(graphQlError)
        }
        return mapped
    }

    private fun appendInRangeEntries(
        entries: List<AiringScheduleEntry>,
        rangeStart: Long,
        rangeEnd: Long,
        seenScheduleIds: MutableSet<Int>,
        target: MutableList<AiringScheduleEntry>,
    ): Boolean {
        var addedNew = false
        for (entry in entries) {
            if (entry.airingAt in rangeStart until rangeEnd && seenScheduleIds.add(entry.scheduleId)) {
                target.add(entry)
                addedNew = true
            }
        }
        return addedNew
    }

    private fun ALAiringSchedule.toEntry(): AiringScheduleEntry? {
        val m = media ?: return null
        val title = m.title
        return AiringScheduleEntry(
            scheduleId = id,
            airingAt = airingAt.toLong(),
            episode = episode,
            mediaId = m.id,
            titleUserPreferred = title?.userPreferred.orEmpty(),
            titleEnglish = title?.english,
            titleRomaji = title?.romaji,
            titleNative = title?.native,
            coverImageUrl = m.coverImage?.extraLarge?.takeIf { it.isNotBlank() }
                ?: m.coverImage?.large?.takeIf { it.isNotBlank() }
                ?: m.coverImage?.medium?.takeIf { it.isNotBlank() }
                .orEmpty(),
            totalEpisodes = m.episodes,
            averageScore = m.averageScore,
            format = m.format,
            status = m.status,
            isAdult = m.isAdult ?: false,
            genres = m.genres.orEmpty(),
            titleAliases = m.synonyms.orEmpty().filter { it.isNotBlank() },
        )
    }

    private data class PageResult(val entries: List<AiringScheduleEntry>, val hasNextPage: Boolean)

    companion object {
        private const val INITIAL_ALIASED_PAGES = 4
        private const val ALIASED_PAGES_PER_REQUEST = 4
        private const val AIRING_SCHEDULE_PAGE_FIELDS =
            "pageInfo{hasNextPage}" +
                "airingSchedules(airingAt_greater:\$weekStart,airingAt_lesser:\$weekEnd,sort:TIME)" +
                "{id airingAt episode media{id title{userPreferred english romaji native}synonyms " +
                "coverImage{extraLarge large medium}episodes status averageScore format isAdult genres}}"
    }
}

private fun SchedulePreferences.ScheduleSource.displayName(): String = when (this) {
    SchedulePreferences.ScheduleSource.ANILIST -> "AniList"
    SchedulePreferences.ScheduleSource.LIVECHART -> "LiveChart"
}

@Serializable
private data class ALPage(
    val pageInfo: ALPageInfo? = null,
    val airingSchedules: List<ALAiringSchedule> = emptyList(),
)

@Serializable
private data class ALPageInfo(
    val hasNextPage: Boolean = false,
)

@Serializable
private data class ALAiringSchedule(
    val id: Int,
    val airingAt: Int,
    val episode: Int,
    val media: ALMedia? = null,
)

@Serializable
private data class ALMedia(
    val id: Int,
    val title: ALTitle? = null,
    val synonyms: List<String>? = null,
    val coverImage: ALCoverImage? = null,
    val episodes: Int? = null,
    val status: String? = null,
    val averageScore: Int? = null,
    val format: String? = null,
    val isAdult: Boolean? = null,
    val genres: List<String>? = null,
)

@Serializable
private data class ALTitle(
    val userPreferred: String? = null,
    val english: String? = null,
    val romaji: String? = null,
    val native: String? = null,
)

@Serializable
private data class ALCoverImage(
    val extraLarge: String? = null,
    val large: String? = null,
    val medium: String? = null,
)
