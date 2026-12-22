package mihon.feature.airingschedule

import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.jsonMime
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.lang.withIOContext
import uy.kohesive.injekt.injectLazy
import java.io.IOException
import java.time.YearMonth
import java.time.ZoneId
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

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
 * Always preserves `isAdult = true` entries in the returned list so the user can toggle
 * "Show 18+ anime" instantaneously without losing entries from the cache. When LiveChart is active
 * (LiveChart's public timetable is SFW-only) and [includeAdult] is requested, AniList's adult
 * airings for the same window are merged in on a best-effort basis so 18+ works on both sources.
 */
class AiringScheduleRepository {
    private val networkHelper: NetworkHelper by injectLazy()
    private val json: Json by injectLazy()
    private val liveChartRepository = LiveChartScheduleRepository()
    // Strip CloudflareInterceptor for AniList's JSON GraphQL POST endpoint: WebView JS-challenge
    // bypass only supports GET HTML pages and turns transient HTTP 403/503 responses into
    // spurious "Failed to bypass Cloudflare" failures.
    private val client by lazy {
        networkHelper.client.newBuilder()
            .apply { interceptors().removeAll { it is CloudflareInterceptor } }
            .build()
    }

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
            primaryError = primaryError?.message?.take(120) ?: "Returned no entries",
        )
    }

    /**
     * Directly probes [source] without falling back, so Schedule Settings can accurately report
     * whether the user's selected primary source is working right now.
     */
    suspend fun testSource(
        source: SchedulePreferences.ScheduleSource,
        rangeStart: Long,
        rangeEnd: Long,
    ): Result<Int> = withIOContext {
        try {
            val entries = when (source) {
                SchedulePreferences.ScheduleSource.ANILIST ->
                    getAniListSchedule(rangeStart, rangeEnd, maxPages = 2)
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
                // LiveChart's timetable is SFW-only; fetch LiveChart and AniList 18+ airings
                // in parallel so "Show 18+ anime" adds zero extra serial latency.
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
                    (liveChartDeferred.await() + adultDeferred.await()).sortedBy { it.airingAt }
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
        if (maxPages == 1) {
            val firstPage = fetchPageWithRetry(rangeStart, rangeEnd, page = 1)
            val entries = mutableListOf<AiringScheduleEntry>()
            appendInRangeEntries(
                entries = firstPage.entries,
                rangeStart = rangeStart,
                rangeEnd = rangeEnd,
                seenScheduleIds = HashSet(),
                target = entries,
            )
            return entries
        }

        val allEntries = mutableListOf<AiringScheduleEntry>()
        val seenScheduleIds = HashSet<Int>()
        var nextPage = 1
        var isFirstBatch = true

        while (maxPages == null || nextPage <= maxPages) {
            val batchSize = if (isFirstBatch) INITIAL_PAGE_BATCH_SIZE else PAGE_BATCH_SIZE
            val endPage = maxPages?.let { min(it, nextPage + batchSize - 1) }
                ?: (nextPage + batchSize - 1)
            val batchPages = (nextPage..endPage).toList()
            val batchResults = coroutineScope {
                batchPages.map { p ->
                    async {
                        val outcome = if (p == nextPage) {
                            Result.success(fetchPageWithRetry(rangeStart, rangeEnd, p))
                        } else {
                            try {
                                Result.success(fetchPageWithRetry(rangeStart, rangeEnd, p))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Result.failure(e)
                            }
                        }
                        p to outcome
                    }
                }.awaitAll()
            }.sortedBy { it.first }

            var shouldContinue = true
            for ((_, outcome) in batchResults) {
                val pageResult = outcome.getOrThrow()
                val addedNew = appendInRangeEntries(
                    entries = pageResult.entries,
                    rangeStart = rangeStart,
                    rangeEnd = rangeEnd,
                    seenScheduleIds = seenScheduleIds,
                    target = allEntries,
                )
                if (!pageResult.hasNextPage || (!addedNew && pageResult.entries.isEmpty())) {
                    shouldContinue = false
                    break
                }
            }
            if (!shouldContinue) break
            isFirstBatch = false
            nextPage = endPage + 1
            delay(INTER_BATCH_DELAY_MS)
        }

        return allEntries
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

    private suspend fun fetchPageWithRetry(
        rangeStart: Long,
        rangeEnd: Long,
        page: Int,
    ): PageResult {
        var attempt = 0
        var lastError: Exception? = null
        while (attempt < MAX_RETRIES) {
            try {
                return fetchPage(rangeStart, rangeEnd, page)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RetryAfterHttpException) {
                lastError = e
                if (e.code !in RETRYABLE_HTTP_CODES) throw e
                attempt++
                if (attempt < MAX_RETRIES) {
                    delay(e.retryAfterMs ?: backoffDelayMs(attempt))
                }
            } catch (e: HttpException) {
                lastError = e
                if (e.code !in RETRYABLE_HTTP_CODES) throw e
                attempt++
                if (attempt < MAX_RETRIES) {
                    delay(backoffDelayMs(attempt))
                }
            } catch (e: IOException) {
                lastError = e
                attempt++
                if (attempt < MAX_RETRIES) {
                    delay(backoffDelayMs(attempt))
                }
            } catch (e: Exception) {
                lastError = e
                break
            }
        }
        throw lastError ?: IOException("Failed to fetch airing schedule")
    }

    private fun backoffDelayMs(attempt: Int): Long {
        val exponential = BASE_DELAY_MS * 2.0.pow(attempt - 1).toLong()
        val jitter = Random.nextLong(0, 500)
        return min(exponential + jitter, MAX_DELAY_MS)
    }

    private suspend fun fetchPage(
        rangeStart: Long,
        rangeEnd: Long,
        page: Int,
    ): PageResult {
        val payload = buildJsonObject {
            put("query", AIRING_SCHEDULE_QUERY)
            putJsonObject("variables") {
                put("weekStart", rangeStart.toInt())
                put("weekEnd", rangeEnd.toInt())
                put("page", page)
            }
        }
        with(json) {
            val request = okhttp3.Request.Builder()
                .url(API_URL)
                .header("Accept", "application/json")
                .post(payload.toString().toRequestBody(jsonMime))
                .build()
            val response = client.newCall(request).await()
            response.use { res ->
                if (!res.isSuccessful) {
                    val retryAfterSec = res.header("Retry-After")?.toLongOrNull()
                    val retryAfterMs = retryAfterSec?.takeIf { it > 0L }?.let {
                        min(it * 1000L, MAX_DELAY_MS)
                    }
                    val code = res.code
                    val rawBody = runCatching { res.body.string() }.getOrDefault("")
                    val parsedMsg = runCatching {
                        json.decodeFromString(ALScheduleResponse.serializer(), rawBody)
                            .errors.orEmpty().mapNotNull { it.message }.joinToString("; ")
                    }.getOrDefault("")
                    val isHtmlChallenge = rawBody.contains("cloudflare", ignoreCase = true) ||
                        rawBody.contains("<html", ignoreCase = true)
                    val message = when {
                        parsedMsg.isNotBlank() -> "AniList API error: $parsedMsg"
                        code == 429 -> "AniList rate limit (HTTP 429)"
                        code == 403 && isHtmlChallenge -> "AniList blocked request (HTTP 403)"
                        else -> "AniList HTTP $code"
                    }
                    if (code in RETRYABLE_HTTP_CODES) {
                        throw RetryAfterHttpException(code, retryAfterMs, message)
                    }
                    throw IOException(message)
                }

                val result = res.parseAs<ALScheduleResponse>()

                if (!result.errors.isNullOrEmpty()) {
                    val errorMsg = result.errors.mapNotNull { it.message }.joinToString("; ")
                    throw IOException("AniList GraphQL error: $errorMsg")
                }

                val pageData = result.data?.page
                    ?: throw IOException("AniList response missing Page data")

                return PageResult(
                    entries = pageData.airingSchedules.mapNotNull { it.toEntry() },
                    hasNextPage = pageData.pageInfo?.hasNextPage ?: false,
                )
            }
        }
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
        )
    }

    private data class PageResult(val entries: List<AiringScheduleEntry>, val hasNextPage: Boolean)

    companion object {
        private const val API_URL = "https://graphql.anilist.co/"
        private const val AIRING_SCHEDULE_QUERY =
            "query AiringSchedule(\$weekStart:Int,\$weekEnd:Int,\$page:Int)" +
                "{Page(page:\$page,perPage:50){pageInfo{hasNextPage}" +
                "airingSchedules(airingAt_greater:\$weekStart,airingAt_lesser:\$weekEnd,sort:TIME)" +
                "{id airingAt episode media{id title{userPreferred english romaji native}" +
                "coverImage{extraLarge large medium}episodes status averageScore format isAdult genres}}}}"
        private val RETRYABLE_HTTP_CODES = setOf(429, 500, 502, 503, 504, 520, 521, 522, 524)
        private const val MAX_RETRIES = 4
        private const val BASE_DELAY_MS = 1200L
        private const val MAX_DELAY_MS = 20_000L
        private const val INTER_BATCH_DELAY_MS = 150L
        private const val INITIAL_PAGE_BATCH_SIZE = 2
        private const val PAGE_BATCH_SIZE = 3
    }

    private class RetryAfterHttpException(
        val code: Int,
        val retryAfterMs: Long?,
        override val message: String,
    ) : IOException(message)
}

private fun SchedulePreferences.ScheduleSource.displayName(): String = when (this) {
    SchedulePreferences.ScheduleSource.ANILIST -> "AniList"
    SchedulePreferences.ScheduleSource.LIVECHART -> "LiveChart"
}

@Serializable
private data class ALScheduleResponse(
    val data: ALScheduleData? = null,
    val errors: List<ALGraphQLError>? = null,
)

@Serializable
private data class ALGraphQLError(
    val message: String? = null,
)

@Serializable
private data class ALScheduleData(
    @SerialName("Page") val page: ALPage? = null,
)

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
