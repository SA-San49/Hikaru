package eu.kanade.tachiyomi.data.cloud

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.domain.telegram.TelegramPreferences
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.telegram.Td
import eu.kanade.tachiyomi.data.telegram.TelegramAnimeParser
import eu.kanade.tachiyomi.data.telegram.TelegramSeriesMergeStore
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-featured Hikaru Browse Extension backed by any connected Cloud Storage provider
 * (Google Drive, Dropbox, MEGA, Microsoft OneDrive, pCloud).
 *
 * Parity with TelegramCatalogueSource:
 * - Preferred quality (Original), Auto grouping ON/OFF, Use original file name ON/OFF
 * - Smart anime grouping (leading episode numbers, Roman numerals, folder-aware)
 * - Series Merge ("Marge") & Episode Unmerge ("Unmarge") via TelegramSeriesMergeStore
 * - Local cloud image poster matching + AniList GraphQL poster fallback + pull-to-refresh re-search
 * - Instant 15 MB read-ahead buffered streaming via CloudStreamProxy
 */
@Suppress("MagicNumber", "TooManyFunctions", "LargeClass")
class CloudCatalogueSource(
    val entry: CloudBrowseSources.Entry,
) : AnimeHttpSource(), ExternalCatalogueSource {

    override val id: Long = entry.sourceId
    override val name: String = entry.title
    override val baseUrl: String = "https://${entry.provider.id}.cloud.hikaru"
    override val lang: String = "all"
    override val supportsLatest: Boolean = true
    override val supportsRelatedAnimes: Boolean = false

    private val appContext: Context by lazy { Injekt.get<Application>().applicationContext }
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val telegramPrefs: TelegramPreferences by lazy { Injekt.get() }
    private val sourcePrefs by lazy { getSourcePreferences() }

    private val scanMutex = Mutex()
    private val keepCacheOnNextRefresh = AtomicBoolean(false)
    private val videosByMsgId = ConcurrentHashMap<Long, CloudEntry>()
    private val imagesByMsgId = ConcurrentHashMap<Long, CloudEntry>()
    private val chatVideosByMsgId = ConcurrentHashMap<Long, Td.ChatVideo>()
    private val chatImagesByMsgId = ConcurrentHashMap<Long, Td.ChatImage>()
    private val seriesCache = ConcurrentHashMap<String, TelegramAnimeParser.GroupedSeries>()
    private val posterUrlCache = ConcurrentHashMap<String, String>()
    private val posterMissKeys = ConcurrentHashMap.newKeySet<String>()
    private val forcePosterRefreshKeys = ConcurrentHashMap.newKeySet<String>()
    private val itemToSeriesKey = ConcurrentHashMap<String, String>()

    @Volatile
    private var lastScanAtMs: Long = 0L

    @Volatile
    private var aniListBackoffUntilMs: Long = 0L

    override fun isAutoGroupingEnabled(): Boolean =
        sourcePrefs.getBoolean(PREF_AUTO_GROUPING, true)

    override fun useOriginalFileNameForEpisodes(): Boolean =
        sourcePrefs.getBoolean(PREF_USE_ORIGINAL_FILENAME, false)

    override fun preferredQuality(): String = DEFAULT_QUALITY

    override fun markKeepCacheOnRefresh() {
        keepCacheOnNextRefresh.set(true)
    }

    override fun invalidateSeriesPosterCache(animeUrl: String) {
        if (!animeUrl.startsWith(SERIES_URL_PREFIX)) return
        val key = TelegramSeriesMergeStore.extractSeriesKey(animeUrl)
        if (key.isBlank()) return
        forcePosterRefreshKeys += key
        posterMissKeys.remove(key)
        posterUrlCache.remove(key)
        seriesCache[key]?.let { existing ->
            existing.aliasKeys.forEach { ak ->
                forcePosterRefreshKeys += ak
                posterMissKeys.remove(ak)
                posterUrlCache.remove(ak)
            }
            val reset = existing.copy(hasRealPoster = false)
            seriesCache[key] = reset
            existing.aliasKeys.forEach { ak -> seriesCache[ak] = reset }
        }
    }

    override fun cachedAliasesFor(key: String): Set<String> =
        seriesCache[key]?.aliasKeys ?: emptySet()

    override fun cachedGroupKeyForMessage(messageId: Long): String? =
        chatVideosByMsgId[messageId]?.let { TelegramAnimeParser.parseVideo(it).groupKey }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_PREFERRED_QUALITY
            title = "Preferred quality"
            entries = arrayOf("Original (Uploaded quality)")
            entryValues = arrayOf(DEFAULT_QUALITY)
            setDefaultValue(DEFAULT_QUALITY)
            value = DEFAULT_QUALITY
            summary = "%s"
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_AUTO_GROUPING
            title = "Auto grouping"
            summary = "Automatically group related episodes into one series"
            setDefaultValue(true)
            setOnPreferenceChangeListener { _, newValue ->
                val enabled = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
                sourcePrefs.edit { putBoolean(PREF_AUTO_GROUPING, enabled) }
                ExternalCatalogueSource.notifyPreferenceChanged()
                true
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_USE_ORIGINAL_FILENAME
            title = "Use original file name at episode list"
            summary = "Show original ${entry.provider.displayName} file name instead of Episode numbers"
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, newValue ->
                val enabled = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
                sourcePrefs.edit { putBoolean(PREF_USE_ORIGINAL_FILENAME, enabled) }
                ExternalCatalogueSource.notifyPreferenceChanged()
                true
            }
        }.also(screen::addPreference)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = loadPage(page, sortByLatest = false)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = loadPage(page, sortByLatest = true)

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        ensureScanned(force = page == 1 && videosByMsgId.isEmpty())
        val all = buildSeriesList(sortByLatest = false)
        val q = query.trim().lowercase(Locale.ROOT)
        val filtered = if (q.isBlank()) {
            all
        } else {
            val tokens = q.split(Regex("[\\s_\\-]+")).filter { it.isNotBlank() }
            all.filter { s ->
                val haystack = buildString {
                    append(s.displayTitle.lowercase(Locale.ROOT))
                    append(' ')
                    append(s.seriesTitle.lowercase(Locale.ROOT))
                    s.videos.forEach { pv ->
                        append(' ')
                        append(pv.video.fileName.lowercase(Locale.ROOT))
                    }
                }
                tokens.all { tok -> haystack.contains(tok) }
            }
        }
        return slicePage(filtered, page)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        if (videosByMsgId.isEmpty()) {
            ensureScanned(force = false)
            buildSeriesList(sortByLatest = false)
        }
        val key = TelegramSeriesMergeStore.extractSeriesKey(anime.url)
        val forcePoster = forcePosterRefreshKeys.remove(key)
        val series = seriesCache[key]
        val title = series?.displayTitle?.ifBlank { anime.title } ?: anime.title
        val thumb = resolvePosterUrl(
            groupKey = key,
            series = series,
            fallbackTitle = title,
            forceRefresh = forcePoster,
        ).ifBlank { anime.thumbnail_url.orEmpty() }

        val count = series?.videos?.size ?: 0
        val desc = buildString {
            append(title)
            if (count > 0) append("\nEpisodes: $count")
            append("\nSource: ${entry.provider.displayName}")
            if (entry.folderName.isNotBlank()) append(" • ${entry.folderName}")
        }
        return SAnime.create().apply {
            url = anime.url
            this.title = title
            author = entry.provider.displayName
            artist = entry.folderName.ifBlank { entry.provider.displayName }
            description = desc
            genre = entry.provider.displayName
            status = SAnime.UNKNOWN
            thumbnail_url = thumb
            initialized = true
        }
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        if (videosByMsgId.isEmpty()) {
            ensureScanned(force = false)
            buildSeriesList(sortByLatest = false)
        }
        val uri = Uri.parse("https://cloud.hikaru" + anime.url)
        val groupKey = uri.getQueryParameter("key").orEmpty()
        val isUnmerged = TelegramSeriesMergeStore.isUnmergedEntryUrl(anime.url)
        val umsgIds = uri.getQueryParameter("umsg")
            .orEmpty()
            .split(",")
            .mapNotNull { it.trim().toLongOrNull() }
            .toSet()

        if (isUnmerged && umsgIds.isNotEmpty()) {
            val unmergedList = umsgIds.mapNotNull { mid ->
                chatVideosByMsgId[mid]?.let { v ->
                    TelegramAnimeParser.ParsedVideo(v, TelegramAnimeParser.parseVideo(v))
                }
            }
            if (unmergedList.isNotEmpty()) {
                return buildEpisodeListFromParsed(unmergedList, mergeRule = null)
            }
        }

        val mergeRule = if (isUnmerged) null else TelegramSeriesMergeStore.ruleForKey(telegramPrefs, id, groupKey)
        val excludedIds = mergeRule?.excludedMessageIds ?: emptySet()
        val allMatchKeys = linkedSetOf(groupKey).apply {
            if (mergeRule != null) {
                add(mergeRule.targetKey)
                addAll(mergeRule.memberKeys)
            }
        }

        val merged = LinkedHashMap<Long, TelegramAnimeParser.ParsedVideo>()
        for (k in allMatchKeys) {
            if (k.startsWith(ITEM_KEY_PREFIX)) {
                val mid = k.removePrefix(ITEM_KEY_PREFIX).toLongOrNull()
                if (mid != null && mid !in excludedIds) {
                    chatVideosByMsgId[mid]?.let { v ->
                        merged[mid] = TelegramAnimeParser.ParsedVideo(v, TelegramAnimeParser.parseVideo(v))
                    }
                }
            } else {
                seriesCache[k]?.videos?.forEach { pv ->
                    if (pv.video.messageId !in excludedIds) {
                        merged[pv.video.messageId] = pv
                    }
                }
            }
        }

        if (merged.isEmpty()) {
            ensureScanned(force = true)
            buildSeriesList(sortByLatest = false)
            for (k in allMatchKeys) {
                if (k.startsWith(ITEM_KEY_PREFIX)) {
                    val mid = k.removePrefix(ITEM_KEY_PREFIX).toLongOrNull()
                    if (mid != null && mid !in excludedIds) {
                        chatVideosByMsgId[mid]?.let { v ->
                            merged[mid] = TelegramAnimeParser.ParsedVideo(v, TelegramAnimeParser.parseVideo(v))
                        }
                    }
                } else {
                    seriesCache[k]?.videos?.forEach { pv ->
                        if (pv.video.messageId !in excludedIds) {
                            merged[pv.video.messageId] = pv
                        }
                    }
                }
            }
        }

        return buildEpisodeListFromParsed(merged.values.toList(), mergeRule)
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val videos = getVideoList(episode)
        val firstUrl = videos.firstOrNull()?.videoUrl.orEmpty()
        return listOf(
            Hoster(
                hosterUrl = firstUrl,
                hosterName = entry.provider.displayName,
                videoList = videos,
            ),
        )
    }

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val uri = Uri.parse("https://cloud.hikaru" + episode.url)
        val msgId = uri.getQueryParameter("msg")?.toLongOrNull() ?: 0L
        val entryId = uri.getQueryParameter("id").orEmpty()
        var cloudEntry = videosByMsgId[msgId]
            ?: videosByMsgId.values.firstOrNull { it.id == entryId }
        if (cloudEntry == null) {
            ensureScanned(force = true)
            cloudEntry = videosByMsgId[msgId]
                ?: videosByMsgId.values.firstOrNull { it.id == entryId }
        }
        val target = cloudEntry ?: throw IOException("${entry.provider.displayName} video not found")
        val stream = CloudStorageClient.resolveStream(appContext, entry.provider, target)
            .getOrElse { err -> throw IOException(err.message ?: "Unable to stream video", err) }
        return listOf(
            Video(
                url = stream.url,
                videoUrl = stream.url,
                quality = "Original",
                headers = null,
            ),
        )
    }

    private suspend fun loadPage(page: Int, sortByLatest: Boolean): AnimesPage {
        val keepCache = keepCacheOnNextRefresh.getAndSet(false)
        val stale = System.currentTimeMillis() - lastScanAtMs > SCAN_TTL_MS
        val force = page == 1 && !keepCache && (videosByMsgId.isEmpty() || stale)
        ensureScanned(force = force)
        val seriesList = buildSeriesList(sortByLatest = sortByLatest)
        return slicePage(seriesList, page)
    }

    private suspend fun ensureScanned(force: Boolean) = scanMutex.withLock {
        if (!force && videosByMsgId.isNotEmpty()) return@withLock
        val scanned = CloudStorageClient.collectRecursiveMedia(
            context = appContext,
            provider = entry.provider,
            rootFolderId = CloudStorageClient.rootFolderId(entry.provider),
            maxDepth = MAX_SCAN_DEPTH,
            forceRefresh = force,
        ).getOrElse { err ->
            throw IOException(err.message ?: "Failed to load ${entry.provider.displayName}", err)
        }

        videosByMsgId.clear()
        imagesByMsgId.clear()
        chatVideosByMsgId.clear()
        chatImagesByMsgId.clear()

        scanned.videos.forEach { ce ->
            val mid = stableMsgId(ce.id)
            videosByMsgId[mid] = ce
            chatVideosByMsgId[mid] = toChatVideo(ce, mid)
        }
        scanned.images.forEach { ce ->
            val mid = stableMsgId(ce.id)
            imagesByMsgId[mid] = ce
            chatImagesByMsgId[mid] = toChatImage(ce, mid)
        }
        lastScanAtMs = System.currentTimeMillis()
    }

    private fun parentFolderHint(ce: CloudEntry): String {
        val rawPath = ce.path.trim()
        if (rawPath.isBlank()) return ""
        val folder = if (rawPath.contains('/')) {
            val withoutFile = if (rawPath.endsWith("/" + ce.name, ignoreCase = true)) {
                rawPath.substringBeforeLast('/')
            } else {
                rawPath
            }
            withoutFile.substringAfterLast('/').trim()
        } else {
            rawPath
        }
        return if (folder.lowercase(Locale.ROOT) in GENERIC_FOLDER_NAMES) "" else folder
    }

    private fun toChatVideo(ce: CloudEntry, msgId: Long): Td.ChatVideo {
        val baseNoExt = ce.name.substringBeforeLast('.').trim()
        val needsFolderHint = GENERIC_EPISODE_FILENAME_REGEX.matches(baseNoExt)
        val folderHint = if (needsFolderHint) parentFolderHint(ce) else ""
        return Td.ChatVideo(
            chatId = id,
            messageId = msgId,
            fileId = (msgId and 0x7FFF_FFFFL).toInt().coerceAtLeast(1),
            title = ce.name,
            duration = 0,
            date = (ce.modifiedAtMs / 1000L).toInt().coerceAtLeast(0),
            size = ce.sizeBytes,
            thumb = ce.thumbnailUrl.takeIf { it.isNotBlank() },
            caption = folderHint,
            fileName = ce.name,
        )
    }

    private fun toChatImage(ce: CloudEntry, msgId: Long): Td.ChatImage {
        val folderHint = parentFolderHint(ce)
        return Td.ChatImage(
            chatId = id,
            messageId = msgId,
            fileId = (msgId and 0x7FFF_FFFFL).toInt().coerceAtLeast(1),
            fileName = ce.name,
            caption = folderHint,
        )
    }

    @Suppress("CyclomaticComplexMethod")
    private fun buildSeriesList(sortByLatest: Boolean): List<TelegramAnimeParser.GroupedSeries> {
        val autoGroup = isAutoGroupingEnabled()
        val allVideos = chatVideosByMsgId.values.toList()
        val allImages = chatImagesByMsgId.values.toList()
        if (allVideos.isEmpty()) return emptyList()

        val rawGroups = if (autoGroup) {
            TelegramAnimeParser.groupVideosAndPosters(allVideos, allImages)
        } else {
            allVideos.map { v ->
                val p = TelegramAnimeParser.parseVideo(v)
                val itemKey = "$ITEM_KEY_PREFIX${v.messageId}"
                itemToSeriesKey[itemKey] = p.groupKey
                TelegramAnimeParser.GroupedSeries(
                    groupKey = itemKey,
                    displayTitle = v.fileName.substringBeforeLast('.').ifBlank { p.displayTitle },
                    seriesTitle = p.seriesTitle,
                    baseKey = p.baseKey,
                    rawSeason = p.rawSeason,
                    effectiveSeason = p.effectiveSeason,
                    kind = p.kind,
                    videos = listOf(TelegramAnimeParser.ParsedVideo(v, p)),
                    posterFileId = 0,
                    posterFallbackThumb = null,
                    latestMessageId = v.messageId,
                    latestDate = v.date,
                    earliestMessageId = v.messageId,
                    aliasKeys = setOf(itemKey, p.groupKey),
                )
            }
        }

        val withRules = applyMergeRules(rawGroups)
        seriesCache.clear()
        withRules.forEach { s ->
            seriesCache[s.groupKey] = s
            s.aliasKeys.forEach { ak -> seriesCache[ak] = s }
        }
        return if (sortByLatest) {
            withRules.sortedByDescending { it.latestDate }
        } else {
            withRules.sortedWith(
                compareByDescending<TelegramAnimeParser.GroupedSeries> { it.videos.size }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.displayTitle },
            )
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun applyMergeRules(
        rawGroups: List<TelegramAnimeParser.GroupedSeries>,
    ): List<TelegramAnimeParser.GroupedSeries> {
        val rules = TelegramSeriesMergeStore.rulesForSource(telegramPrefs, id)
        if (rules.isEmpty()) return rawGroups

        val keyToRule = HashMap<String, TelegramSeriesMergeStore.MergedSeriesRule>()
        rules.forEach { rule ->
            keyToRule[rule.targetKey] = rule
            rule.memberKeys.forEach { mk -> keyToRule[mk] = rule }
        }

        val groupedByRule = LinkedHashMap<String, MutableList<TelegramAnimeParser.GroupedSeries>>()
        val result = ArrayList<TelegramAnimeParser.GroupedSeries>()
        val unmergedSingles = ArrayList<TelegramAnimeParser.GroupedSeries>()

        for (group in rawGroups) {
            val matchedRule = keyToRule[group.groupKey]
                ?: group.aliasKeys.firstNotNullOfOrNull { keyToRule[it] }
            if (matchedRule == null) {
                result += group
            } else {
                val excluded = matchedRule.excludedMessageIds
                val kept = group.videos.filterNot { it.video.messageId in excluded }
                val ejected = group.videos.filter { it.video.messageId in excluded }
                ejected.forEach { pv ->
                    val singleKey = "$ITEM_KEY_PREFIX${pv.video.messageId}"
                    unmergedSingles += TelegramAnimeParser.GroupedSeries(
                        groupKey = singleKey,
                        displayTitle = pv.video.fileName.substringBeforeLast('.').ifBlank { pv.parsed.displayTitle },
                        seriesTitle = pv.parsed.seriesTitle,
                        baseKey = pv.parsed.baseKey,
                        rawSeason = pv.parsed.rawSeason,
                        effectiveSeason = pv.parsed.effectiveSeason,
                        kind = pv.parsed.kind,
                        videos = listOf(pv),
                        posterFileId = group.posterFileId,
                        posterFallbackThumb = group.posterFallbackThumb,
                        latestMessageId = pv.video.messageId,
                        latestDate = pv.video.date,
                        earliestMessageId = pv.video.messageId,
                        aliasKeys = setOf(singleKey),
                        hasRealPoster = group.hasRealPoster,
                        posterChatId = group.posterChatId,
                        posterMessageId = group.posterMessageId,
                    )
                }
                if (kept.isNotEmpty()) {
                    groupedByRule.getOrPut(matchedRule.targetKey) { ArrayList() }
                        .add(group.copy(videos = kept))
                }
            }
        }

        groupedByRule.forEach { (targetKey, members) ->
            val rule = keyToRule[targetKey] ?: return@forEach
            val primary = members.firstOrNull { it.groupKey == targetKey } ?: members.first()
            val allVids = members.flatMap { it.videos }.distinctBy { it.video.messageId }
            val allAliases = LinkedHashSet<String>().apply {
                add(targetKey)
                addAll(rule.memberKeys)
                members.forEach {
                    add(it.groupKey)
                    addAll(it.aliasKeys)
                }
            }
            val posterOwner = members.firstOrNull { it.posterMessageId != 0L } ?: primary
            result += primary.copy(
                groupKey = targetKey,
                displayTitle = rule.targetTitle.ifBlank { primary.displayTitle },
                videos = allVids,
                posterFileId = posterOwner.posterFileId,
                posterMessageId = posterOwner.posterMessageId,
                hasRealPoster = posterOwner.hasRealPoster,
                latestDate = allVids.maxOfOrNull { it.video.date } ?: primary.latestDate,
                aliasKeys = allAliases,
            )
        }

        return result + unmergedSingles
    }

    private suspend fun slicePage(
        all: List<TelegramAnimeParser.GroupedSeries>,
        page: Int,
    ): AnimesPage {
        val from = ((page - 1).coerceAtLeast(0)) * PAGE_SIZE
        if (from >= all.size) return AnimesPage(emptyList(), false)
        val to = minOf(from + PAGE_SIZE, all.size)
        val slice = all.subList(from, to)

        val pageDeadline = System.currentTimeMillis() + PAGE_POSTER_DEADLINE_MS
        val sem = Semaphore(POSTER_CONCURRENCY)
        val animes = coroutineScope {
            slice.map { series ->
                async {
                    val instantThumb = resolveInstantPosterUrl(series)
                    val thumb = if (instantThumb.isNotBlank()) {
                        instantThumb
                    } else {
                        val remainingMs = pageDeadline - System.currentTimeMillis()
                        if (remainingMs <= 150L) {
                            ""
                        } else {
                            sem.withPermit {
                                val budget = minOf(POSTER_TIMEOUT_MS, pageDeadline - System.currentTimeMillis())
                                if (budget <= 100L) {
                                    ""
                                } else {
                                    withTimeoutOrNull(budget) {
                                        resolvePosterUrl(
                                            groupKey = series.groupKey,
                                            series = series,
                                            fallbackTitle = series.displayTitle,
                                            forceRefresh = false,
                                        )
                                    }.orEmpty()
                                }
                            }
                        }
                    }
                    toSAnime(series, thumb)
                }
            }.awaitAll()
        }
        return AnimesPage(animes, to < all.size)
    }

    private fun resolveInstantPosterUrl(series: TelegramAnimeParser.GroupedSeries): String {
        val lookupKey = itemToSeriesKey[series.groupKey] ?: series.groupKey
        posterUrlCache[lookupKey]?.let { return it }
        val videoThumb = series.videos.firstNotNullOfOrNull { pv ->
            videosByMsgId[pv.video.messageId]?.thumbnailUrl?.takeIf { it.startsWith("https://") }
        }
        if (!videoThumb.isNullOrBlank()) {
            posterUrlCache[lookupKey] = videoThumb
            return videoThumb
        }
        return ""
    }

    private fun toSAnime(series: TelegramAnimeParser.GroupedSeries, thumbUrl: String): SAnime {
        val isUnmergedSingle = series.groupKey.startsWith(ITEM_KEY_PREFIX) &&
            series.videos.size == 1 &&
            series.aliasKeys.size == 1
        val url = buildString {
            append(SERIES_URL_PREFIX)
            append("?key=").append(Uri.encode(series.groupKey))
            append("&title=").append(Uri.encode(series.displayTitle))
            append("&season=").append(series.effectiveSeason)
            append("&kind=").append(series.kind.name)
            if (isUnmergedSingle) {
                append("&unmerged=1&umsg=").append(series.videos.first().video.messageId)
            }
        }
        return SAnime.create().apply {
            this.url = url
            title = series.displayTitle
            thumbnail_url = thumbUrl
            author = entry.provider.displayName
            status = SAnime.UNKNOWN
        }
    }

    @Suppress("ReturnCount")
    private suspend fun resolvePosterUrl(
        groupKey: String,
        series: TelegramAnimeParser.GroupedSeries?,
        fallbackTitle: String,
        forceRefresh: Boolean,
    ): String {
        val lookupKey = itemToSeriesKey[groupKey] ?: groupKey
        if (!forceRefresh) {
            posterUrlCache[lookupKey]?.let { return it }
            if (lookupKey in posterMissKeys) return ""
        }

        // 1. Local cloud cover image matched by TelegramAnimeParser (closest match included)
        val imgMsgId = series?.posterMessageId ?: 0L
        val localImage = if (imgMsgId != 0L) imagesByMsgId[imgMsgId] else null
        if (localImage != null) {
            val stream = CloudStorageClient.resolveStream(appContext, entry.provider, localImage).getOrNull()
            if (stream != null && stream.url.isNotBlank()) {
                posterUrlCache[lookupKey] = stream.url
                posterMissKeys.remove(lookupKey)
                return stream.url
            }
        }

        // 2. Built-in cloud thumbnail (e.g. Google Drive thumbnailLink)
        val cloudThumb = series?.videos?.firstNotNullOfOrNull { pv ->
            videosByMsgId[pv.video.messageId]?.thumbnailUrl?.takeIf { it.startsWith("https://") }
        }
        if (!cloudThumb.isNullOrBlank() && !forceRefresh) {
            posterUrlCache[lookupKey] = cloudThumb
            posterMissKeys.remove(lookupKey)
            return cloudThumb
        }

        // 3. Fallback to AniList cover lookup (skip temporarily if rate-limited)
        if (System.currentTimeMillis() < aniListBackoffUntilMs) {
            return cloudThumb.orEmpty()
        }
        val rawTitle = series?.seriesTitle?.ifBlank { fallbackTitle } ?: fallbackTitle
        val query = TelegramAnimeParser.buildPosterSearchQuery(rawTitle)
        if (query.isBlank()) {
            posterMissKeys += lookupKey
            return cloudThumb.orEmpty()
        }
        val remote = fetchAniListCover(query)
        if (!remote.isNullOrBlank()) {
            posterUrlCache[lookupKey] = remote
            posterMissKeys.remove(lookupKey)
            return remote
        }
        posterMissKeys += lookupKey
        return cloudThumb.orEmpty()
    }

    private suspend fun fetchAniListCover(search: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().apply {
                put(
                    "query",
                    "query (\$s: String) { Media(search: \$s, type: ANIME) { coverImage { extraLarge large } } }",
                )
                put("variables", JSONObject().put("s", search))
            }
            val req = Request.Builder()
                .url(ANILIST_GRAPHQL_URL)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json")
                .build()
            networkHelper.client.newCall(req).execute().use { resp ->
                if (resp.code == 429) {
                    aniListBackoffUntilMs = System.currentTimeMillis() + ANILIST_BACKOFF_MS
                    return@runCatching null
                }
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body.string()
                val cover = JSONObject(body)
                    .optJSONObject("data")
                    ?.optJSONObject("Media")
                    ?.optJSONObject("coverImage")
                cover?.optString("extraLarge").orEmpty().ifBlank { cover?.optString("large").orEmpty() }
                    .takeIf { it.startsWith("https://") }
            }
        }.getOrNull()
    }

    @Suppress("CyclomaticComplexMethod")
    private fun buildEpisodeListFromParsed(
        videos: List<TelegramAnimeParser.ParsedVideo>,
        mergeRule: TelegramSeriesMergeStore.MergedSeriesRule?,
    ): List<SEpisode> {
        if (videos.isEmpty()) return emptyList()
        val useOriginalName = useOriginalFileNameForEpisodes()
        val indexed = videos.mapIndexed { idx, pv ->
            val explicitEp = pv.parsed.episodeNumber
            val slot = mergeRule?.let {
                TelegramSeriesMergeStore.selectionSlotOf(it, pv.parsed.groupKey, pv.parsed.altKeys)
            }
            val sortKey = explicitEp ?: slot?.let { (it + 1).toFloat() } ?: (idx + 1).toFloat()
            Triple(pv, explicitEp, sortKey)
        }.sortedWith(
            compareBy<Triple<TelegramAnimeParser.ParsedVideo, Float?, Float>> { it.third }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.first.video.fileName },
        )

        val usedNumbers = HashSet<Float>()
        var fallbackCounter = 1
        return indexed.map { (pv, explicitEp, sortKey) ->
            val epNum = when {
                explicitEp != null && explicitEp > 0f && explicitEp !in usedNumbers -> explicitEp
                sortKey > 0f && sortKey !in usedNumbers -> sortKey
                else -> {
                    while (fallbackCounter.toFloat() in usedNumbers) fallbackCounter++
                    fallbackCounter.toFloat()
                }
            }
            usedNumbers += epNum

            val ce = videosByMsgId[pv.video.messageId]
            val epLabel = if (useOriginalName) {
                pv.video.fileName.ifBlank { pv.video.title }
            } else {
                TelegramAnimeParser.formatEpisodeLabel(
                    epNum = epNum,
                    epEnd = pv.parsed.episodeEnd,
                    rawSeason = pv.parsed.rawSeason,
                    kind = pv.parsed.kind,
                    isFinalSeason = pv.parsed.isFinalSeason,
                    variantLabel = null,
                )
            }

            val sizeText = formatSize(pv.video.size)
            val metaParts = listOfNotNull(
                pv.parsed.qualityTag?.takeIf { it.isNotBlank() },
                sizeText.takeIf { it.isNotBlank() },
            )
            SEpisode.create().apply {
                url = buildString {
                    append(EPISODE_URL_PREFIX)
                    append("?msg=").append(pv.video.messageId)
                    append("&id=").append(Uri.encode(ce?.id.orEmpty()))
                    append("&name=").append(Uri.encode(pv.video.fileName))
                }
                name = epLabel
                episode_number = epNum
                date_upload = pv.video.date.toLong() * 1000L
                scanlator = metaParts.joinToString(" • ").ifBlank { entry.provider.displayName }
            }
        }.reversed()
    }

    private fun stableMsgId(entryId: String): Long {
        var h = FNV_OFFSET
        for (ch in entryId) {
            h = h xor ch.code.toLong()
            h *= FNV_PRIME
        }
        return (h and LONG_POSITIVE_MASK).coerceAtLeast(1L)
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
            else -> String.format(Locale.US, "%.0f KB", kb)
        }
    }

    override fun popularAnimeRequest(page: Int): Request = throw UnsupportedOperationException()
    override fun popularAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()
    override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()
    override fun latestUpdatesParse(response: Response): AnimesPage = throw UnsupportedOperationException()
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request =
        throw UnsupportedOperationException()
    override fun searchAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()
    override fun animeDetailsParse(response: Response): SAnime = throw UnsupportedOperationException()
    override fun episodeListParse(response: Response): List<SEpisode> = throw UnsupportedOperationException()
    override fun episodeVideoParse(response: Response): SEpisode = throw UnsupportedOperationException()
    override fun hosterListParse(response: Response): List<Hoster> = throw UnsupportedOperationException()
    override fun videoListParse(response: Response, hoster: Hoster): List<Video> =
        throw UnsupportedOperationException()
    override fun videoListParse(response: Response): List<Video> = throw UnsupportedOperationException()
    override fun videoUrlParse(response: Response): String = throw UnsupportedOperationException()

    companion object {
        const val SERIES_URL_PREFIX = "/cloud/series"
        const val EPISODE_URL_PREFIX = "/cloud/ep"
        private const val ITEM_KEY_PREFIX = "item:"
        private const val PREF_PREFERRED_QUALITY = "cloud_preferred_quality"
        private const val PREF_AUTO_GROUPING = "cloud_auto_grouping"
        private const val PREF_USE_ORIGINAL_FILENAME = "cloud_use_original_filename"
        private const val DEFAULT_QUALITY = "original"
        private const val PAGE_SIZE = 30
        private const val MAX_SCAN_DEPTH = 6
        private const val SCAN_TTL_MS = 180_000L
        private const val POSTER_CONCURRENCY = 6
        private const val POSTER_TIMEOUT_MS = 1_500L
        private const val PAGE_POSTER_DEADLINE_MS = 2_200L
        private const val ANILIST_BACKOFF_MS = 45_000L
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        private val GENERIC_FOLDER_NAMES = setOf(
            "root", "my drive", "shared with me", "source", "sources", "downloads",
            "download", "videos", "video", "movies", "movie", "anime", "media", "files",
        )
        private val GENERIC_EPISODE_FILENAME_REGEX = Regex(
            "^\\s*(?:(?:s\\d{1,2})?[\\s._-]*e(?:p(?:isode)?)?[\\s._-]*)?\\d{1,4}(?:\\.\\d+)?(?:v\\d)?" +
                "(?:[\\s._-]*(?:1080p|720p|480p|2160p|4k|bd|web|sub|dub|raw|x264|x265|hevc|av1))*\\s*$",
            RegexOption.IGNORE_CASE,
        )
        private const val FNV_OFFSET = -3750763034362895579L
        private const val FNV_PRIME = 1099511628211L
        private const val LONG_POSITIVE_MASK = 0x7FFF_FFFF_FFFF_FFFFL
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
