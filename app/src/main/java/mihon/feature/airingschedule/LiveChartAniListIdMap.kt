package mihon.feature.airingschedule

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mihon.feature.airingschedule.notification.AniListNextEpisodeLookup
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import tachiyomi.core.common.storage.CompressedJsonCache
import java.io.File
import java.time.LocalDate
import java.time.Month
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent LiveChart anime ID -> AniList media ID mapping.
 *
 * LiveChart's `/schedule` page omits AniList links, whereas seasonal pages
 * (`/fall-2026/tv`, `/winter-2027/tv`, `/tba/tv`, etc.) embed both `data-anime-id`
 * and `anilist.co/anime/<id>` inside each `<article>`. Caching those pairs lets
 * LiveChart schedule entries share canonical positive AniList media IDs with AniList
 * schedule entries so bell notifications stay linked across both source switches
 * (AniList <-> LiveChart) and preferred title language switches.
 */
object LiveChartAniListIdMap {

    private const val MAP_FILE_NAME = "livechart_anilist_id_map.json.gz"
    private const val REFRESH_INTERVAL_MS = 12L * 60L * 60L * 1000L
    private const val MISS_RETRY_COOLDOWN_MS = 10L * 60L * 1000L
    private val ANILIST_ID_REGEX = Regex("""anilist\.co/anime/(\d+)""")
    private val mapJson = Json { ignoreUnknownKeys = true }

    private val memoryMap = ConcurrentHashMap<Int, Int>()
    private val loadMutex = Mutex()
    private val refreshMutex = Mutex()

    @Volatile
    private var loadedFromDisk = false

    @Volatile
    private var lastFullRefreshAt = 0L

    @Volatile
    private var lastMissRefreshAt = 0L

    @Volatile
    private var dirty = false

    @Serializable
    private data class PersistedMap(
        val updatedAt: Long = 0L,
        val entries: Map<String, Int> = emptyMap(),
    )

    fun get(liveChartId: Int): Int? = memoryMap[liveChartId]?.takeIf { it > 0 }

    fun put(context: Context, liveChartId: Int, aniListId: Int) {
        if (liveChartId <= 0 || aniListId <= 0) return
        if (memoryMap.put(liveChartId, aniListId) != aniListId) {
            dirty = true
            persistSnapshot(context)
        }
    }

    /** Opportunistically ingests `lcId -> aniListId` pairs from any fetched LiveChart seasonal HTML. */
    fun recordFromHtml(context: Context, html: String): Int {
        if (html.isBlank()) return 0
        val extracted = extractPairsFromHtml(html)
        if (extracted.isEmpty()) return 0
        var added = 0
        extracted.forEach { (lcId, aniListId) ->
            if (lcId > 0 && aniListId > 0 && memoryMap.put(lcId, aniListId) != aniListId) {
                added++
            }
        }
        if (added > 0) {
            dirty = true
            persistSnapshot(context)
        }
        return added
    }

    internal fun extractPairsFromHtml(html: String): Map<Int, Int> {
        val doc = Jsoup.parse(html, "https://www.livechart.me/")
        val pairs = LinkedHashMap<Int, Int>()
        doc.select("article[data-anime-id]").forEach { card ->
            val lcId = card.attr("data-anime-item-id").toIntOrNull()
                ?: card.attr("data-anime-id").toIntOrNull()
                ?: return@forEach
            val href = card.selectFirst("a.anilist[href*='anilist.co/anime/']")?.attr("href")
                ?: card.selectFirst("a[href*='anilist.co/anime/']")?.attr("href")
                ?: return@forEach
            val aniListId = ANILIST_ID_REGEX.find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: return@forEach
            if (lcId > 0 && aniListId > 0) {
                pairs[lcId] = aniListId
            }
        }
        return pairs
    }

    suspend fun ensureLoaded(context: Context) {
        if (loadedFromDisk) return
        loadMutex.withLock {
            if (loadedFromDisk) return
            withContext(Dispatchers.IO) {
                val file = File(context.filesDir, MAP_FILE_NAME)
                val persisted = CompressedJsonCache.readGzip(file, PersistedMap.serializer(), mapJson)
                if (persisted != null) {
                    persisted.entries.forEach { (k, v) ->
                        val lcId = k.toIntOrNull()
                        if (lcId != null && lcId > 0 && v > 0) {
                            memoryMap[lcId] = v
                        }
                    }
                    lastFullRefreshAt = persisted.updatedAt
                }
                loadedFromDisk = true
            }
        }
    }

    /**
     * Ensures LiveChart seasonal pages (prev/current/next season + TBA) have been scraped
     * recently, or refreshes early if [missingLiveChartIds] contains unmapped IDs and cooldown elapsed.
     */
    suspend fun ensureSeasonalMappingsLoaded(
        context: Context,
        directClient: OkHttpClient,
        cfClient: OkHttpClient,
        missingLiveChartIds: Collection<Int> = emptyList(),
    ) {
        ensureLoaded(context)
        val now = System.currentTimeMillis()
        val stale = memoryMap.isEmpty() || now - lastFullRefreshAt >= REFRESH_INTERVAL_MS
        val hasMissing = missingLiveChartIds.any { it > 0 && !memoryMap.containsKey(it) }
        val canRetryMissing = hasMissing && now - lastMissRefreshAt >= MISS_RETRY_COOLDOWN_MS
        if (!stale && !canRetryMissing) return

        refreshMutex.withLock {
            val checkNow = System.currentTimeMillis()
            val stillStale = memoryMap.isEmpty() || checkNow - lastFullRefreshAt >= REFRESH_INTERVAL_MS
            val stillMissing = missingLiveChartIds.any { it > 0 && !memoryMap.containsKey(it) } &&
                checkNow - lastMissRefreshAt >= MISS_RETRY_COOLDOWN_MS
            if (!stillStale && !stillMissing) return

            withContext(Dispatchers.IO) {
                val urls = buildSeasonalUrls(LocalDate.now())
                var fetchedAny = false
                for (url in urls) {
                    val html = fetchHtml(url, directClient, cfClient) ?: continue
                    fetchedAny = true
                    extractPairsFromHtml(html).forEach { (lcId, aniListId) ->
                        if (memoryMap.put(lcId, aniListId) != aniListId) {
                            dirty = true
                        }
                    }
                }
                val doneAt = System.currentTimeMillis()
                lastMissRefreshAt = doneAt
                if (fetchedAny) {
                    lastFullRefreshAt = doneAt
                    dirty = true
                }
                if (dirty) {
                    persistSnapshot(context)
                }
            }
        }
    }

    /** Looks up a single LiveChart anime ID via cached map first, then AniList title search. */
    suspend fun resolveAndPersist(
        context: Context,
        liveChartId: Int,
        titleCandidates: Collection<String>,
        lookup: AniListNextEpisodeLookup = AniListNextEpisodeLookup(),
    ): Int? {
        ensureLoaded(context)
        if (liveChartId > 0) {
            get(liveChartId)?.let { return it }
        }
        val info = lookup.resolveByTitle(titleCandidates) ?: return null
        if (liveChartId > 0 && info.mediaId > 0) {
            put(context, liveChartId, info.mediaId)
        }
        return info.mediaId.takeIf { it > 0 }
    }

    internal fun buildSeasonalUrls(today: LocalDate): List<String> {
        val currentSeason = seasonIndex(today.month)
        val seasons = listOf("winter", "spring", "summer", "fall")
        fun urlFor(offset: Int): String {
            val total = today.year * 4 + currentSeason + offset
            val yr = total / 4
            val s = seasons[(total % 4 + 4) % 4]
            return "https://www.livechart.me/$s-$yr/all"
        }
        return listOf(
            urlFor(-2),
            urlFor(-1),
            urlFor(0),
            urlFor(1),
            "https://www.livechart.me/tba/all",
        ).distinct()
    }

    private fun seasonIndex(month: Month): Int = when (month) {
        Month.JANUARY, Month.FEBRUARY, Month.MARCH -> 0
        Month.APRIL, Month.MAY, Month.JUNE -> 1
        Month.JULY, Month.AUGUST, Month.SEPTEMBER -> 2
        Month.OCTOBER, Month.NOVEMBER, Month.DECEMBER -> 3
    }

    private fun fetchHtml(url: String, directClient: OkHttpClient, cfClient: OkHttpClient): String? {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Referer", "https://www.livechart.me/")
            .build()
        val directResult = runCatching {
            directClient.newCall(request).execute().use { res ->
                val body = res.body.string()
                if (res.isSuccessful) {
                    body to false
                } else {
                    val cf = AniListHttpHelper.isCloudflareOrWafChallenge(
                        res.code,
                        body,
                        res.header("Server"),
                        res.header("cf-mitigated"),
                    )
                    null to cf
                }
            }
        }.getOrNull() ?: return null
        if (directResult.first != null) return directResult.first
        if (!directResult.second) return null
        return runCatching {
            cfClient.newCall(request).execute().use { res ->
                if (res.isSuccessful) res.body.string() else null
            }
        }.getOrNull()
    }

    private fun persistSnapshot(context: Context) {
        runCatching {
            val entries = HashMap<String, Int>(memoryMap.size)
            memoryMap.forEach { (lcId, aniId) -> entries[lcId.toString()] = aniId }
            val file = File(context.filesDir, MAP_FILE_NAME)
            CompressedJsonCache.writeGzip(
                targetFile = file,
                serializer = PersistedMap.serializer(),
                value = PersistedMap(updatedAt = lastFullRefreshAt, entries = entries),
                json = mapJson,
            )
            dirty = false
        }
    }
}
