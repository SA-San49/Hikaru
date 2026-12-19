package mihon.feature.announcements

import android.content.Context
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import logcat.LogPriority
import tachiyomi.core.common.storage.CompressedJsonCache
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@Suppress("TooManyFunctions")
class AnnouncementsRepository(
    private val context: Context = Injekt.get(),
    networkHelper: NetworkHelper = Injekt.get(),
    private val preferences: AnnouncementsPreferences = Injekt.get(),
) {
    private val client = networkHelper.client
    private val api = AnnouncementsApi(client)
    private val fallbackApi = AnnouncementsFallbackApi(networkHelper)
    private val libraryScanner = LibraryRelationScanner(context = context, api = api)
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    sealed interface Result {
        data class Success(val entries: List<AnnouncementEntry>, val fromCache: Boolean) : Result
        data class Failure(val error: Throwable, val cachedEntries: List<AnnouncementEntry>) : Result
    }

    data class AutoRefreshOutcome(
        val succeeded: Boolean,
        val newCount: Int,
        val confirmedReleaseDateCount: Int,
        val entries: List<AnnouncementEntry>,
    )

    @Serializable
    data class CompressedFeedEnvelope(
        val fetchedAt: Long,
        val scopeName: String,
        val signaturesById: Map<Int, String> = emptyMap(),
        val entries: List<AnnouncementEntry>,
    )

    @Serializable
    data class CompressedDetailEnvelope(
        val updatedAt: Long,
        val details: List<AnnouncementDetail>,
    )

    private val feedLock = Any()
    private val detailLock = Any()

    @Volatile
    private var feedMemoryLoaded = false

    @Volatile
    private var detailMemoryLoaded = false

    private val entriesByIdCache = ConcurrentHashMap<Int, AnnouncementEntry>()
    private val signaturesByIdCache = ConcurrentHashMap<Int, String>()
    private val detailsByIdCache = ConcurrentHashMap<Int, AnnouncementDetail>()
    private val detailTimestamps = ConcurrentHashMap<Int, Long>()

    @Volatile
    private var cachedScopeName: String = ""

    fun isAutoRefreshDue(): Boolean {
        val intervalMs = preferences.autoRefresh().get().durationMillis() ?: return false
        val lastFetched = preferences.lastFetchedAt().get()
        if (lastFetched <= 0L) return true
        return System.currentTimeMillis() - lastFetched >= intervalMs
    }

    suspend fun getAnnouncements(forceRefresh: Boolean = false): Result = withIOContext {
        ensureFeedLoadedInMemory()
        val previousById = synchronized(feedLock) { LinkedHashMap(entriesByIdCache) }
        val cached = pruneAired(previousById.values.toList())
        val requestedScope = preferences.fetchScope().get()
        val scopeExpanded = isScopeExpanded(cachedScopeName, requestedScope)

        val autoDue = isAutoRefreshDue()
        if (!forceRefresh && !scopeExpanded && !autoDue && cached.isNotEmpty()) {
            scheduleBackgroundEnhancements(cached)
            return@withIOContext Result.Success(cached, fromCache = true)
        }

        if (!forceRefresh && !scopeExpanded && autoDue && cached.isNotEmpty()) {
            val diffResult = runCatching {
                performIncrementalAutoRefresh(requestedScope)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                logcat(LogPriority.WARN, e) { "Incremental auto-refresh failed, falling back to cache" }
            }.getOrNull()
            if (diffResult != null && diffResult.isNotEmpty()) {
                val newCount = countNewEntries(previousById, diffResult)
                recordAutoRefreshOutcome(succeeded = true, newCount = newCount)
                checkWatchlistForConfirmedDates(diffResult, previousById = previousById)
                scheduleBackgroundEnhancements(diffResult)
                return@withIOContext Result.Success(diffResult, fromCache = false)
            }
            recordAutoRefreshOutcome(succeeded = false, newCount = 0)
            if (cached.isNotEmpty()) {
                return@withIOContext Result.Success(cached, fromCache = true)
            }
        }

        try {
            val fetched = fetchPrimaryOrFallback(requestedScope)
            val cleaned = storeFullFeed(fetched, requestedScope)
            if (!forceRefresh && autoDue) {
                val newCount = countNewEntries(previousById, cleaned)
                recordAutoRefreshOutcome(succeeded = true, newCount = newCount)
            }
            checkWatchlistForConfirmedDates(cleaned, previousById = previousById)
            scheduleBackgroundEnhancements(cleaned)
            Result.Success(cleaned, fromCache = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!forceRefresh && autoDue) {
                recordAutoRefreshOutcome(succeeded = false, newCount = 0)
            }
            logcat(LogPriority.WARN, e) { "Failed to refresh announcements" }
            Result.Failure(e, cached)
        }
    }

    suspend fun performBackgroundAutoRefresh(): AutoRefreshOutcome = withIOContext {
        ensureFeedLoadedInMemory()
        val previousById = synchronized(feedLock) { LinkedHashMap(entriesByIdCache) }
        val requestedScope = preferences.fetchScope().get()
        val scopeExpanded = isScopeExpanded(cachedScopeName, requestedScope)

        try {
            val refreshed = if (!scopeExpanded && previousById.isNotEmpty()) {
                performIncrementalAutoRefresh(requestedScope)
                    ?: storeFullFeed(fetchPrimaryOrFallback(requestedScope), requestedScope)
            } else {
                storeFullFeed(fetchPrimaryOrFallback(requestedScope), requestedScope)
            }
            val newCount = countNewEntries(previousById, refreshed)
            val confirmedCount = checkWatchlistForConfirmedDates(refreshed, previousById = previousById)
            recordAutoRefreshOutcome(succeeded = true, newCount = newCount)
            scheduleBackgroundEnhancements(refreshed)
            AutoRefreshOutcome(
                succeeded = true,
                newCount = newCount,
                confirmedReleaseDateCount = confirmedCount,
                entries = refreshed,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordAutoRefreshOutcome(succeeded = false, newCount = 0)
            logcat(LogPriority.WARN, e) { "Background announcements auto-refresh failed" }
            AutoRefreshOutcome(
                succeeded = false,
                newCount = 0,
                confirmedReleaseDateCount = 0,
                entries = emptyList(),
            )
        }
    }

    private fun storeFullFeed(
        fetched: List<AnnouncementEntry>,
        requestedScope: AnnouncementFetchScope,
    ): List<AnnouncementEntry> {
        val cleaned = pruneAired(fetched)
        val byId = LinkedHashMap<Int, AnnouncementEntry>(cleaned.size)
        val sigs = LinkedHashMap<Int, String>(cleaned.size)
        cleaned.forEach { entry ->
            byId[entry.mediaId] = entry
            sigs[entry.mediaId] = buildString {
                append(entry.popularity ?: 0)
                append(':')
                append(entry.exactReleaseDate ?: 0L)
                append(':')
                append(entry.episodes ?: 0)
                append(':')
                append(entry.title.hashCode())
            }
        }
        synchronized(feedLock) {
            entriesByIdCache.clear()
            entriesByIdCache.putAll(byId)
            signaturesByIdCache.clear()
            signaturesByIdCache.putAll(sigs)
            cachedScopeName = requestedScope.name
            writeFeedEnvelope(byId, requestedScope, updateTimestamp = true)
        }
        pruneRefreshedDetails(byId.keys)
        return cleaned
    }

    private fun countNewEntries(
        previousById: Map<Int, AnnouncementEntry>,
        currentEntries: List<AnnouncementEntry>,
    ): Int = currentEntries.count { !previousById.containsKey(it.mediaId) }

    private fun recordAutoRefreshOutcome(succeeded: Boolean, newCount: Int) {
        preferences.lastAutoRefreshAt().set(System.currentTimeMillis())
        preferences.lastAutoRefreshNewCount().set(newCount)
        preferences.lastAutoRefreshSucceeded().set(succeeded)
    }

    private suspend fun performIncrementalAutoRefresh(scope: AnnouncementFetchScope): List<AnnouncementEntry>? {
        val digests = api.fetchUpcomingDigests(scope)
        if (digests.isEmpty()) return null

        val targetIds = LinkedHashSet<Int>(digests.size)
        val idsToFetch = mutableListOf<Int>()
        val newSigs = LinkedHashMap<Int, String>(digests.size)

        for (digest in digests) {
            targetIds += digest.id
            val sig = digest.signature()
            newSigs[digest.id] = sig
            val hasEntry = entriesByIdCache.containsKey(digest.id)
            val prevSig = signaturesByIdCache[digest.id]
            if (!hasEntry || prevSig != sig) {
                idsToFetch += digest.id
            }
        }

        val fetchedMissing = if (idsToFetch.isNotEmpty()) {
            api.fetchMediaByIds(idsToFetch)
        } else {
            emptyList()
        }

        val updatedMap = LinkedHashMap<Int, AnnouncementEntry>(targetIds.size)
        for (id in targetIds) {
            entriesByIdCache[id]?.let { updatedMap[id] = it }
        }
        fetchedMissing.forEach { entry ->
            updatedMap[entry.mediaId] = entry
        }

        val cleanedList = pruneAired(updatedMap.values.toList())
        val cleanedMap = LinkedHashMap<Int, AnnouncementEntry>(cleanedList.size)
        cleanedList.forEach { cleanedMap[it.mediaId] = it }

        synchronized(feedLock) {
            entriesByIdCache.clear()
            entriesByIdCache.putAll(cleanedMap)
            signaturesByIdCache.clear()
            signaturesByIdCache.putAll(newSigs)
            cachedScopeName = scope.name
            writeFeedEnvelope(cleanedMap, scope, updateTimestamp = true)
        }
        pruneRefreshedDetails(cleanedMap.keys)
        return cleanedList
    }

    private suspend fun fetchPrimaryOrFallback(scope: AnnouncementFetchScope): List<AnnouncementEntry> {
        val primary = runCatching { api.fetchUpcoming(scope) }
            .onFailure { err ->
                if (err is CancellationException) throw err
                logcat(LogPriority.WARN, err) { "AniList announcements query failed, falling back to Jikan" }
            }
            .getOrNull()
        if (!primary.isNullOrEmpty()) return primary
        return fallbackApi.fetchAnnouncements()
    }

    suspend fun getLibraryMatches(
        entries: List<AnnouncementEntry>,
        forceRefresh: Boolean = false,
        onProgress: ((LibraryRelationScanner.ScanProgress, Map<Int, LibraryRelationMatch>) -> Unit)? = null,
    ): Map<Int, LibraryRelationMatch> = withIOContext {
        libraryScanner.scanAndMatch(
            entries = entries,
            forceRefreshRelations = forceRefresh,
            onProgress = onProgress,
        )
    }

    fun observeMediaDetail(entry: AnnouncementEntry): Flow<AnnouncementDetail> = flow {
        if (entry.mediaId <= 0) {
            emit(entry.toInitialDetail())
            return@flow
        }
        ensureDetailLoadedInMemory()
        val cached = getCachedDetail(entry.mediaId)
        emit(cached ?: entry.toInitialDetail())

        coroutineScope {
            val detailDeferred = async {
                runCatching { api.fetchMediaDetailCore(entry.mediaId) }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        logcat(LogPriority.WARN, e) { "Detail fetch failed for ${entry.mediaId}" }
                    }
                    .getOrNull()
            }
            val aniZipDeferred = async {
                if (!entry.hasEnglishTitle) {
                    withTimeoutOrNull(EXTERNAL_TIMEOUT_MS) {
                        api.resolveAniZipEnglishTitle(entry.mediaId)
                    }
                } else {
                    null
                }
            }
            val jikanDeferred = async {
                val malId = entry.idMal ?: cached?.idMal
                if (malId != null && malId > 0) {
                    withTimeoutOrNull(EXTERNAL_TIMEOUT_MS) {
                        api.fetchJikanTrailers(malId)
                    }.orEmpty()
                } else {
                    emptyList()
                }
            }

            val coreDetail = detailDeferred.await()
            var latest = coreDetail ?: cached ?: entry.toInitialDetail()
            if (jikanDeferred.isCompleted) {
                val extra = runCatching { jikanDeferred.await() }.getOrDefault(emptyList())
                if (extra.isNotEmpty()) {
                    latest = latest.copy(trailers = api.mergeTrailers(latest.trailers, extra))
                }
            }
            if (aniZipDeferred.isCompleted) {
                val enTitle = runCatching { aniZipDeferred.await() }.getOrNull()
                if (!enTitle.isNullOrBlank() && !latest.hasEnglishTitle) {
                    latest = applyEnglishTitle(latest, enTitle)
                    updateCachedEntryTitle(entry.mediaId, enTitle)
                }
            }
            saveDetail(latest)
            emit(latest)

            val remainingJikan = runCatching { jikanDeferred.await() }.getOrDefault(emptyList())
            val remainingAniZip = runCatching { aniZipDeferred.await() }.getOrNull()
            var enriched = latest
            var changed = false
            if (remainingJikan.isNotEmpty()) {
                val mergedTrailers = api.mergeTrailers(enriched.trailers, remainingJikan)
                if (mergedTrailers.size > enriched.trailers.size) {
                    enriched = enriched.copy(trailers = mergedTrailers)
                    changed = true
                }
            }
            if (!remainingAniZip.isNullOrBlank() && !enriched.hasEnglishTitle) {
                enriched = applyEnglishTitle(enriched, remainingAniZip)
                updateCachedEntryTitle(entry.mediaId, remainingAniZip)
                changed = true
            }
            if (changed) {
                saveDetail(enriched)
                emit(enriched)
            }
        }
    }.flowOn(Dispatchers.IO)

    suspend fun getMediaDetail(
        mediaId: Int,
        forceRefresh: Boolean = false,
    ): AnnouncementDetail? = withIOContext {
        if (mediaId <= 0) return@withIOContext null
        ensureDetailLoadedInMemory()
        if (!forceRefresh) {
            getCachedDetail(mediaId)?.let { return@withIOContext it }
        }
        val fetched = runCatching { api.fetchMediaDetailCore(mediaId) }.getOrNull()
        if (fetched != null) {
            saveDetail(fetched)
        }
        fetched
    }

    fun getCached(): List<AnnouncementEntry>? {
        ensureFeedLoadedInMemory()
        if (entriesByIdCache.isEmpty()) return null
        return pruneAired(entriesByIdCache.values.toList())
    }

    fun findCached(mediaId: Int): AnnouncementEntry? {
        ensureFeedLoadedInMemory()
        return entriesByIdCache[mediaId]
    }

    fun toggleWatchlist(mediaId: Int) {
        val key = mediaId.toString()
        val current = preferences.watchlistMediaIds().get()
        preferences.watchlistMediaIds().set(if (key in current) current - key else current + key)
    }

    fun isWatchlisted(mediaId: Int): Boolean =
        mediaId.toString() in preferences.watchlistMediaIds().get()

    private fun scheduleBackgroundEnhancements(entries: List<AnnouncementEntry>) {
        if (entries.isEmpty()) return
        backgroundScope.launch {
            runCatching { prefetchSpotlightDetails(entries) }
            runCatching { enrichMissingEnglishTitles(entries) }
        }
    }

    private suspend fun prefetchSpotlightDetails(entries: List<AnnouncementEntry>) {
        ensureDetailLoadedInMemory()
        val now = System.currentTimeMillis()
        val spotlightIds = entries
            .asSequence()
            .filter { it.exactReleaseDate != null && it.exactReleaseDate >= now - ONE_DAY_MILLIS }
            .sortedBy { it.exactReleaseDate }
            .map { it.mediaId }
            .filter { it > 0 && detailsByIdCache[it] == null }
            .take(SPOTLIGHT_PREFETCH_COUNT)
            .toList()
        if (spotlightIds.isEmpty()) return
        val fetched = runCatching { api.fetchMediaDetailsBatch(spotlightIds) }.getOrElse { emptyList() }
        if (fetched.isEmpty()) return
        synchronized(detailLock) {
            val timestamp = System.currentTimeMillis()
            fetched.forEach { detail ->
                detailsByIdCache[detail.mediaId] = detail
                detailTimestamps[detail.mediaId] = timestamp
            }
            writeDetailEnvelopeLocked()
        }
    }

    private suspend fun enrichMissingEnglishTitles(entries: List<AnnouncementEntry>) {
        val candidates = entries
            .asSequence()
            .filter { it.mediaId > 0 && !it.hasEnglishTitle }
            .sortedByDescending { it.popularity ?: 0 }
            .take(ANIZIP_BATCH_COUNT)
            .toList()
        if (candidates.isEmpty()) return
        var anyUpdated = false
        for (item in candidates) {
            val enTitle = api.resolveAniZipEnglishTitle(item.mediaId)
            if (!enTitle.isNullOrBlank()) {
                val updatedEntry = applyEnglishTitleToEntry(item, enTitle)
                entriesByIdCache[item.mediaId] = updatedEntry
                anyUpdated = true
            }
        }
        if (anyUpdated) {
            synchronized(feedLock) {
                val map = LinkedHashMap(entriesByIdCache)
                writeFeedEnvelope(map, preferences.fetchScope().get(), updateTimestamp = false)
            }
        }
    }

    private fun updateCachedEntryTitle(mediaId: Int, englishTitle: String) {
        val existing = entriesByIdCache[mediaId] ?: return
        val updated = applyEnglishTitleToEntry(existing, englishTitle)
        entriesByIdCache[mediaId] = updated
        backgroundScope.launch {
            synchronized(feedLock) {
                writeFeedEnvelope(LinkedHashMap(entriesByIdCache), preferences.fetchScope().get(), false)
            }
        }
    }

    private fun applyEnglishTitle(detail: AnnouncementDetail, englishTitle: String): AnnouncementDetail {
        val clean = englishTitle.trim()
        if (clean.isEmpty()) return detail
        val romaji = detail.romajiTitle ?: detail.title.takeIf { !it.equals(clean, ignoreCase = true) }
        return detail.copy(
            title = clean,
            romajiTitle = romaji,
            hasEnglishTitle = true,
        )
    }

    private fun applyEnglishTitleToEntry(entry: AnnouncementEntry, englishTitle: String): AnnouncementEntry {
        val clean = englishTitle.trim()
        if (clean.isEmpty()) return entry
        val romaji = entry.romajiTitle ?: entry.title.takeIf { !it.equals(clean, ignoreCase = true) }
        return entry.copy(
            title = clean,
            romajiTitle = romaji,
            hasEnglishTitle = true,
        )
    }

    private fun ensureFeedLoadedInMemory() {
        if (feedMemoryLoaded) return
        synchronized(feedLock) {
            if (feedMemoryLoaded) return
            val envelope = readFeedEnvelope()
            if (envelope != null) {
                envelope.entries.forEach { entriesByIdCache[it.mediaId] = it }
                signaturesByIdCache.putAll(envelope.signaturesById)
                cachedScopeName = envelope.scopeName
            } else {
                val legacyRaw = preferences.legacyCacheBlob().get()
                if (legacyRaw.isNotEmpty()) {
                    val decoded = runCatching {
                        CompressedJsonCache.defaultJson.decodeFromString(
                            ListSerializer(AnnouncementEntry.serializer()),
                            legacyRaw,
                        )
                    }.getOrNull()
                    if (!decoded.isNullOrEmpty()) {
                        val map = LinkedHashMap<Int, AnnouncementEntry>(decoded.size)
                        decoded.forEach { map[it.mediaId] = it }
                        entriesByIdCache.putAll(map)
                        writeFeedEnvelope(map, AnnouncementFetchScope.AUTO, updateTimestamp = false)
                    }
                    preferences.legacyCacheBlob().set("")
                }
            }
            feedMemoryLoaded = true
        }
    }

    private fun ensureDetailLoadedInMemory() {
        if (detailMemoryLoaded) return
        synchronized(detailLock) {
            if (detailMemoryLoaded) return
            val file = File(cacheDir(), DETAIL_CACHE_FILE)
            val envelope = CompressedJsonCache.readGzip(file, CompressedDetailEnvelope.serializer())
            if (envelope != null) {
                envelope.details.forEach { detail ->
                    detailsByIdCache[detail.mediaId] = detail
                    detailTimestamps[detail.mediaId] = envelope.updatedAt
                }
            }
            detailMemoryLoaded = true
        }
    }

    private fun getCachedDetail(mediaId: Int): AnnouncementDetail? {
        ensureDetailLoadedInMemory()
        val detail = detailsByIdCache[mediaId] ?: return null
        val savedAt = detailTimestamps[mediaId] ?: 0L
        if (System.currentTimeMillis() - savedAt > DETAIL_TTL_MS) return null
        return detail
    }

    private fun saveDetail(detail: AnnouncementDetail) {
        ensureDetailLoadedInMemory()
        synchronized(detailLock) {
            detailsByIdCache[detail.mediaId] = detail
            detailTimestamps[detail.mediaId] = System.currentTimeMillis()
            val expiryCutoff = System.currentTimeMillis() - DETAIL_RETENTION_DAYS * ONE_DAY_MILLIS
            val expiredIds = detailTimestamps.entries
                .filter { it.value < expiryCutoff }
                .map { it.key }
            expiredIds.forEach { oldId ->
                detailsByIdCache.remove(oldId)
                detailTimestamps.remove(oldId)
            }
            if (detailsByIdCache.size > MAX_CACHED_DETAILS) {
                val excess = detailsByIdCache.size - MAX_CACHED_DETAILS
                detailTimestamps.entries
                    .sortedBy { it.value }
                    .take(excess)
                    .forEach { (oldId, _) ->
                        detailsByIdCache.remove(oldId)
                        detailTimestamps.remove(oldId)
                    }
            }
            writeDetailEnvelopeLocked()
        }
    }

    private fun pruneRefreshedDetails(activeIds: Set<Int>) {
        ensureDetailLoadedInMemory()
        synchronized(detailLock) {
            val staleKeys = detailsByIdCache.keys.filter { it !in activeIds }
            if (staleKeys.isNotEmpty()) {
                staleKeys.forEach { key ->
                    detailsByIdCache.remove(key)
                    detailTimestamps.remove(key)
                }
                writeDetailEnvelopeLocked()
            }
        }
    }

    private fun readFeedEnvelope(): CompressedFeedEnvelope? {
        val file = File(cacheDir(), FEED_CACHE_FILE)
        return CompressedJsonCache.readGzip(file, CompressedFeedEnvelope.serializer())
    }

    private fun writeFeedEnvelope(
        entriesMap: Map<Int, AnnouncementEntry>,
        scope: AnnouncementFetchScope,
        updateTimestamp: Boolean,
    ) {
        val envelope = CompressedFeedEnvelope(
            fetchedAt = System.currentTimeMillis(),
            scopeName = scope.name,
            signaturesById = HashMap(signaturesByIdCache),
            entries = entriesMap.values.toList(),
        )
        runCatching {
            CompressedJsonCache.writeGzip(
                targetFile = File(cacheDir(), FEED_CACHE_FILE),
                serializer = CompressedFeedEnvelope.serializer(),
                value = envelope,
            )
        }
        if (updateTimestamp) {
            preferences.lastFetchedAt().set(System.currentTimeMillis())
        }
    }

    private fun writeDetailEnvelopeLocked() {
        val envelope = CompressedDetailEnvelope(
            updatedAt = System.currentTimeMillis(),
            details = detailsByIdCache.values.toList(),
        )
        runCatching {
            CompressedJsonCache.writeGzip(
                targetFile = File(cacheDir(), DETAIL_CACHE_FILE),
                serializer = CompressedDetailEnvelope.serializer(),
                value = envelope,
            )
        }
    }

    private fun cacheDir(): File = File(context.filesDir, CACHE_DIR_NAME)

    private fun isScopeExpanded(previousName: String, requested: AnnouncementFetchScope): Boolean {
        if (previousName.isEmpty()) return requested != AnnouncementFetchScope.AUTO
        val previous = runCatching { AnnouncementFetchScope.valueOf(previousName) }.getOrNull()
            ?: return true
        return previous != requested && requested.ordinal > previous.ordinal
    }

    private fun pruneAired(entries: List<AnnouncementEntry>): List<AnnouncementEntry> {
        val now = System.currentTimeMillis()
        return entries.filter { entry ->
            entry.exactReleaseDate == null || entry.exactReleaseDate >= now - GRACE_AFTER_AIRING_MILLIS
        }
    }

    private fun checkWatchlistForConfirmedDates(
        entries: List<AnnouncementEntry>,
        previousById: Map<Int, AnnouncementEntry> = emptyMap(),
    ): Int {
        if (!preferences.notifyReleaseDates().get()) return 0
        val includeAdult = preferences.includeAdult().get()
        val watchedIds = preferences.watchlistMediaIds().get()
        val alreadyNotified = preferences.notifiedReleaseDateMediaIds().get()
        val newlyConfirmed = entries.filter { entry ->
            if (entry.exactReleaseDate == null) return@filter false
            if (!includeAdult && entry.isEffectiveAdult()) return@filter false
            val key = entry.mediaId.toString()
            if (key in alreadyNotified) return@filter false
            val isWatched = key in watchedIds
            val dateJustConfirmed = previousById.isNotEmpty() &&
                previousById[entry.mediaId]?.let { it.exactReleaseDate == null } == true
            val newEntryWithConfirmedDate = previousById.isNotEmpty() && !previousById.containsKey(entry.mediaId)
            isWatched || dateJustConfirmed || newEntryWithConfirmedDate
        }.sortedByDescending { it.mediaId.toString() in watchedIds }
        if (newlyConfirmed.isEmpty()) return 0

        preferences.notifiedReleaseDateMediaIds().set(
            alreadyNotified + newlyConfirmed.map { it.mediaId.toString() },
        )
        AnnouncementNotifications.notifyConfirmedReleaseDates(context, newlyConfirmed)
        return newlyConfirmed.size
    }

    companion object {
        private const val CACHE_DIR_NAME = "announcements_cache_v5"
        private const val FEED_CACHE_FILE = "entries.json.gz"
        private const val DETAIL_CACHE_FILE = "details.json.gz"
        private const val ONE_DAY_MILLIS = 24L * 60L * 60L * 1000L
        private const val GRACE_AFTER_AIRING_MILLIS = 12L * 60L * 60L * 1000L
        private const val DETAIL_TTL_MS = 24L * 60L * 60L * 1000L
        private const val EXTERNAL_TIMEOUT_MS = 2_500L
        private const val SPOTLIGHT_PREFETCH_COUNT = 8
        private const val ANIZIP_BATCH_COUNT = 25
        private const val MAX_CACHED_DETAILS = 500
        private const val DETAIL_RETENTION_DAYS = 90L
    }
}
