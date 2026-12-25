package mihon.feature.announcements

import android.content.Context
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.delay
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
    private val client = mihon.feature.airingschedule.AniListHttpHelper.createDirectClient(networkHelper)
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

    data class LoadMoreOutcome(
        val newEntries: List<AnnouncementEntry>,
        val hasNextPage: Boolean,
        val hasNextPageMain: Boolean = hasNextPage,
        val hasNextPageAdult: Boolean = false,
        val page: Int,
        val fromCache: Boolean = false,
    )

    data class CacheStats(
        val savedCount: Int,
        val tempCount: Int,
    )

    private data class CachedOverflowPage(
        val entries: List<AnnouncementEntry>,
        val hasNextPage: Boolean,
        val hasNextPageMain: Boolean,
        val hasNextPageAdult: Boolean,
        val includeAdult: Boolean,
        val savedAt: Long,
    )

    @Serializable
    data class CompressedFeedEnvelope(
        val fetchedAt: Long,
        val scopeName: String,
        val signaturesById: Map<Int, String> = emptyMap(),
        val entries: List<AnnouncementEntry>,
        val persistedOverflowPages: Set<Int> = emptySet(),
        val enrichmentAttemptedAt: Map<Int, Long> = emptyMap(),
    )

    @Serializable
    data class CompressedNotesEnvelope(
        val updatedAt: Long,
        val notes: List<AnnouncementNote>,
    )

    private val feedLock = Any()
    private val notesLock = Any()

    @Volatile
    private var feedMemoryLoaded = false

    @Volatile
    private var notesMemoryLoaded = false

    private val entriesByIdCache = ConcurrentHashMap<Int, AnnouncementEntry>()
    private val signaturesByIdCache = ConcurrentHashMap<Int, String>()
    private val notesByIdCache = ConcurrentHashMap<Int, AnnouncementNote>()
    private val persistedOverflowPages = ConcurrentHashMap.newKeySet<Int>()
    private val enrichmentAttemptedAt = ConcurrentHashMap<Int, Long>()

    @Volatile
    private var cachedScopeName: String = ""

    fun isAutoRefreshDue(): Boolean {
        val intervalMs = preferences.autoRefresh().get().durationMillis() ?: return false
        val lastFetched = preferences.lastFetchedAt().get()
        val now = System.currentTimeMillis()
        if (lastFetched <= 0L || lastFetched > now) return true
        return now - lastFetched >= intervalMs
    }

    suspend fun getAnnouncements(forceRefresh: Boolean = false): Result = withIOContext {
        ensureFeedLoadedInMemory()
        ensureNotesLoadedInMemory()
        purgeExpiredTempCaches()

        val previousById = synchronized(feedLock) { LinkedHashMap(entriesByIdCache) }
        val cached = sortCoreDisplay(pruneAired(previousById.values.toList()))
        val requestedScope = preferences.fetchScope().get()
        val scopeExpanded = isScopeExpanded(cachedScopeName, requestedScope)
        val autoDue = isAutoRefreshDue()

        if (!forceRefresh && !scopeExpanded && cached.isNotEmpty()) {
            // Always show cached announcements immediately on cold reopen (never block on AniList).
            // Background periodic auto-refresh handles scheduled updates without stalling the UI.
            enrichTitlesInBackground(cached)
            return@withIOContext Result.Success(mergeWithActiveOverflow(cached), fromCache = true)
        }

        if (!scopeExpanded && cached.isNotEmpty()) {
            val diffResult = runCatching {
                performIncrementalAutoRefresh(requestedScope)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                logcat(LogPriority.WARN, e) { "Incremental refresh failed, falling back to cache" }
            }.getOrNull()
            if (diffResult != null && diffResult.isNotEmpty()) {
                val newCount = countNewEntries(previousById, diffResult)
                if (!forceRefresh && autoDue) {
                    recordAutoRefreshOutcome(succeeded = true, newCount = newCount)
                }
                checkWatchlistForConfirmedDates(diffResult, previousById = previousById)
                enrichTitlesInBackground(diffResult)
                return@withIOContext Result.Success(mergeWithActiveOverflow(diffResult), fromCache = false)
            }
        }

        try {
            val fetched = fetchPrimaryOrFallback(requestedScope)
            if (fetched.isFallback) {
                // Never overwrite AniList's persistent cache with fallback (LiveChart/Jikan) entries.
                val cleanedFallback = sortCoreDisplay(pruneAired(fetched.entries))
                if (cached.isNotEmpty()) {
                    if (!forceRefresh && autoDue) {
                        recordAutoRefreshOutcome(succeeded = false, newCount = 0)
                    }
                    val err = fetched.primaryError ?: IllegalStateException("AniList unavailable")
                    return@withIOContext Result.Failure(err, mergeWithActiveOverflow(cached))
                }
                writeFallbackEnvelope(cleanedFallback)
                if (!forceRefresh && autoDue) {
                    recordAutoRefreshOutcome(succeeded = false, newCount = 0)
                }
                return@withIOContext Result.Success(cleanedFallback, fromCache = false)
            }
            clearFallbackEnvelope()
            val cleaned = storeCoreAndRecordNotes(fetched.entries, requestedScope)
            if (!forceRefresh && autoDue) {
                val newCount = countNewEntries(previousById, cleaned)
                recordAutoRefreshOutcome(succeeded = true, newCount = newCount)
            }
            checkWatchlistForConfirmedDates(cleaned, previousById = previousById)
            enrichTitlesInBackground(cleaned)
            Result.Success(mergeWithActiveOverflow(cleaned), fromCache = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!forceRefresh && autoDue) {
                recordAutoRefreshOutcome(succeeded = false, newCount = 0)
            }
            logcat(LogPriority.WARN, e) { "Failed to refresh announcements" }
            val fallbackCached = if (cached.isEmpty()) readFallbackEnvelope() else emptyList()
            if (fallbackCached.isNotEmpty()) {
                Result.Success(fallbackCached, fromCache = true)
            } else {
                Result.Failure(e, mergeWithActiveOverflow(cached))
            }
        }
    }

    /**
     * Fetches the next page of NOT_YET_RELEASED titles beyond the 300/50 persistent core so
     * scrolling never stops prematurely. Overflow titles stay strictly in a 5-minute in-memory
     * temporary cache (never bloating persistent disk cache), while tiny index notes are recorded
     * in `notes.json.gz` for future auto-refresh, release alerts, sequel/format metadata, and sorting.
     */
    suspend fun loadMorePage(
        page: Int,
        includeAdult: Boolean,
    ): LoadMoreOutcome = withIOContext {
        ensureFeedLoadedInMemory()
        ensureNotesLoadedInMemory()
        purgeExpiredTempCaches()
        val fullCache = preferences.fullCacheLoadedTitles().get()
        var targetPage = page
        // Skip straight past already-persisted pages when Full Cache is enabled to avoid empty churn.
        if (fullCache) {
            while (targetPage in persistedOverflowPages) {
                targetPage++
            }
        }

        // 1. Check active 5-min in-memory temp page cache first (0 network calls).
        tempOverflowPages[targetPage]?.let { cachedPage ->
            val coversAdult = !includeAdult || cachedPage.includeAdult
            if (coversAdult && System.currentTimeMillis() - cachedPage.savedAt <= TEMP_CACHE_TTL_MS) {
                val hasNext = cachedPage.hasNextPageMain || (includeAdult && cachedPage.hasNextPageAdult)
                return@withIOContext LoadMoreOutcome(
                    newEntries = cachedPage.entries,
                    hasNextPage = hasNext,
                    hasNextPageMain = cachedPage.hasNextPageMain,
                    hasNextPageAdult = cachedPage.hasNextPageAdult,
                    page = targetPage,
                    fromCache = true,
                )
            }
        }

        // Enforce gentle pacing so continuous scrolling never trips AniList's rate limit.
        val waitMs = MIN_LOAD_MORE_INTERVAL_MS - (System.currentTimeMillis() - lastLoadMoreRequestAt)
        if (waitMs > 0L) delay(waitMs)
        lastLoadMoreRequestAt = System.currentTimeMillis()

        val scope = preferences.fetchScope().get()
        val mainPage = api.fetchUpcomingPage(page = targetPage, isAdult = false, scope = scope)
        val adultPage = if (includeAdult && targetPage <= MAX_ADULT_EXTRA_PAGES) {
            runCatching {
                api.fetchUpcomingPage(page = targetPage, isAdult = true, scope = scope)
            }.getOrNull()
        } else {
            null
        }
        val combined = pruneAired(mainPage.entries + adultPage?.entries.orEmpty())
            .distinctBy { it.mediaId }
        val hasNextMain = mainPage.hasNextPage
        val hasNextAdult = includeAdult && (adultPage?.hasNextPage == true)
        val hasNext = hasNextMain || hasNextAdult
        val now = System.currentTimeMillis()
        val pinnedIds = preferences.watchlistMediaIds().get()

        // Always record tiny index notes for future auto-refresh and release alerts.
        synchronized(notesLock) {
            combined.forEach { entry ->
                recordNoteLocked(entry, now, isPinned = entry.mediaId.toString() in pinnedIds)
            }
            pruneAiredNotesLocked(now)
            writeNotesEnvelopeLocked()
        }

        // Prefer already-cached versions of any duplicate IDs instead of overwriting enriched titles.
        val resolvedEntries = combined.map { fresh ->
            entriesByIdCache[fresh.mediaId] ?: tempOverflowById[fresh.mediaId] ?: fresh
        }

        if (fullCache) {
            synchronized(feedLock) {
                resolvedEntries.forEach { entry ->
                    entriesByIdCache.putIfAbsent(entry.mediaId, entry)
                    signaturesByIdCache.putIfAbsent(entry.mediaId, entrySignature(entry))
                }
                persistedOverflowPages += targetPage
                writeFeedEnvelope(entriesByIdCache, scope, updateTimestamp = false)
            }
        } else {
            resolvedEntries.forEach { entry ->
                if (!entriesByIdCache.containsKey(entry.mediaId)) {
                    tempOverflowById[entry.mediaId] = entry
                    tempOverflowTimestamps[entry.mediaId] = now
                }
            }
        }

        tempOverflowPages[targetPage] = CachedOverflowPage(
            entries = resolvedEntries,
            hasNextPage = hasNext,
            hasNextPageMain = hasNextMain,
            hasNextPageAdult = hasNextAdult,
            includeAdult = includeAdult,
            savedAt = now,
        )

        LoadMoreOutcome(
            newEntries = resolvedEntries,
            hasNextPage = hasNext,
            hasNextPageMain = hasNextMain,
            hasNextPageAdult = hasNextAdult,
            page = targetPage,
            fromCache = false,
        )
    }

    /**
     * Promotes a title (even one from temporary overflow beyond 300/50) into the persistent
     * cache whenever the user adds it to a tracker or enables release-date notification.
     */
    fun pinEntryToPersistentCache(entry: AnnouncementEntry) {
        ensureFeedLoadedInMemory()
        ensureNotesLoadedInMemory()
        val now = System.currentTimeMillis()
        synchronized(feedLock) {
            entriesByIdCache[entry.mediaId] = entry
            signaturesByIdCache[entry.mediaId] = entrySignature(entry)
            writeFeedEnvelope(entriesByIdCache, preferences.fetchScope().get(), updateTimestamp = false)
        }
        synchronized(notesLock) {
            recordNoteLocked(entry, now, isPinned = true)
            writeNotesEnvelopeLocked()
        }
    }

    suspend fun performBackgroundAutoRefresh(): AutoRefreshOutcome = withIOContext {
        ensureFeedLoadedInMemory()
        ensureNotesLoadedInMemory()
        val previousById = synchronized(feedLock) { LinkedHashMap(entriesByIdCache) }
        val requestedScope = preferences.fetchScope().get()
        val scopeExpanded = isScopeExpanded(cachedScopeName, requestedScope)
        try {
            val refreshed = if (!scopeExpanded && previousById.isNotEmpty()) {
                performIncrementalAutoRefresh(requestedScope)
                    ?: run {
                        val fetched = fetchPrimaryOrFallback(requestedScope)
                        if (fetched.isFallback) {
                            throw (fetched.primaryError ?: IllegalStateException("AniList unavailable during auto-refresh"))
                        }
                        clearFallbackEnvelope()
                        storeCoreAndRecordNotes(fetched.entries, requestedScope)
                    }
            } else {
                val fetched = fetchPrimaryOrFallback(requestedScope)
                if (fetched.isFallback) {
                    throw (fetched.primaryError ?: IllegalStateException("AniList unavailable during auto-refresh"))
                }
                clearFallbackEnvelope()
                storeCoreAndRecordNotes(fetched.entries, requestedScope)
            }
            val newCount = countNewEntries(previousById, refreshed)
            val confirmedCount = checkWatchlistForConfirmedDates(refreshed, previousById = previousById)
            recordAutoRefreshOutcome(succeeded = true, newCount = newCount)
            enrichTitlesInBackground(refreshed)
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

    private fun storeCoreAndRecordNotes(
        fetched: List<AnnouncementEntry>,
        requestedScope: AnnouncementFetchScope,
    ): List<AnnouncementEntry> {
        val now = System.currentTimeMillis()
        val cleaned = pruneAired(fetched)
        val pinnedIds = preferences.watchlistMediaIds().get()

        // Record compact notes for ALL seen titles (even those evicted from the 300/50 core).
        synchronized(notesLock) {
            cleaned.forEach { entry ->
                recordNoteLocked(entry, now, isPinned = entry.mediaId.toString() in pinnedIds)
            }
            pruneAiredNotesLocked(now)
            writeNotesEnvelopeLocked()
        }

        val fullCache = preferences.fullCacheLoadedTitles().get()
        val (core, overflow) = selectCoreAndOverflow(cleaned, pinnedIds)
        val persistedEntries = if (fullCache) {
            val combined = LinkedHashMap<Int, AnnouncementEntry>(entriesByIdCache.size + cleaned.size)
            pruneAired(entriesByIdCache.values.toList()).forEach { combined[it.mediaId] = it }
            cleaned.forEach { combined[it.mediaId] = it }
            sortCoreDisplay(combined.values.toList())
        } else {
            core
        }
        val byId = LinkedHashMap<Int, AnnouncementEntry>(persistedEntries.size)
        val sigs = LinkedHashMap<Int, String>(persistedEntries.size)
        persistedEntries.forEach { entry ->
            byId[entry.mediaId] = entry
            sigs[entry.mediaId] = entrySignature(entry)
        }
        synchronized(feedLock) {
            entriesByIdCache.clear()
            entriesByIdCache.putAll(byId)
            signaturesByIdCache.clear()
            signaturesByIdCache.putAll(sigs)
            cachedScopeName = requestedScope.name
            writeFeedEnvelope(byId, requestedScope, updateTimestamp = true)
        }
        if (!fullCache) {
            // Any non-core titles fetched in this session expire after 5 minutes in temp memory.
            overflow.forEach { entry ->
                tempOverflowById[entry.mediaId] = entry
                tempOverflowTimestamps[entry.mediaId] = now
            }
        }
        return persistedEntries
    }

    /**
     * Selects up to 300 mainstream (non-18+) and 50 adult (18+) entries prioritizing confirmed
     * release dates airing soonest-to-latest, then unconfirmed by popularity. Pinned titles
     * (tracker or release-date alert enabled) are ALWAYS preserved even when 300/50 are full.
     */
    private fun selectCoreAndOverflow(
        entries: List<AnnouncementEntry>,
        pinnedIds: Set<String>,
    ): Pair<List<AnnouncementEntry>, List<AnnouncementEntry>> {
        val comparator = compareBy<AnnouncementEntry> { it.exactReleaseDate == null }
            .thenBy { it.exactReleaseDate ?: Long.MAX_VALUE }
            .thenByDescending { it.popularity ?: -1 }
            .thenBy { it.mediaId }

        val pinnedEntries = entries.filter { it.mediaId.toString() in pinnedIds }
        val nonPinned = entries.filter { it.mediaId.toString() !in pinnedIds }

        val sfwSorted = nonPinned.filter { !it.isEffectiveAdult() }.sortedWith(comparator)
        val adultSorted = nonPinned.filter { it.isEffectiveAdult() }.sortedWith(comparator)

        val coreSfw = sfwSorted.take(MAIN_FEED_LIMIT)
        val coreAdult = adultSorted.take(ADULT_FEED_LIMIT)
        val overflow = sfwSorted.drop(MAIN_FEED_LIMIT) + adultSorted.drop(ADULT_FEED_LIMIT)

        val coreById = LinkedHashMap<Int, AnnouncementEntry>(coreSfw.size + coreAdult.size + pinnedEntries.size)
        (coreSfw + coreAdult + pinnedEntries).forEach { coreById[it.mediaId] = it }
        return sortCoreDisplay(coreById.values.toList()) to overflow
    }

    private fun sortCoreDisplay(entries: List<AnnouncementEntry>): List<AnnouncementEntry> =
        entries.sortedWith(
            compareBy<AnnouncementEntry> { it.exactReleaseDate == null }
                .thenBy { it.exactReleaseDate ?: Long.MAX_VALUE }
                .thenByDescending { it.popularity ?: -1 }
                .thenBy { it.title.lowercase() },
        )

    private fun countNewEntries(
        previousById: Map<Int, AnnouncementEntry>,
        currentEntries: List<AnnouncementEntry>,
    ): Int = currentEntries.count { !previousById.containsKey(it.mediaId) }

    private fun recordAutoRefreshOutcome(succeeded: Boolean, newCount: Int) {
        preferences.lastAutoRefreshAt().set(System.currentTimeMillis())
        preferences.lastAutoRefreshNewCount().set(newCount)
        preferences.lastAutoRefreshSucceeded().set(succeeded)
    }

    /**
     * Smart auto-refresh:
     * - Skips re-fetching already-confirmed entries in the 300/50 core.
     * - Re-checks ONLY unconfirmed IDs (core + pinned + lightweight notes beyond 300/50!).
     * - Probes top digests for brand-new NOT_YET_RELEASED announcements.
     * - Notifies if any unconfirmed title (even beyond 300/50) gains a confirmed release date.
     */
    private suspend fun performIncrementalAutoRefresh(scope: AnnouncementFetchScope): List<AnnouncementEntry>? {
        ensureNotesLoadedInMemory()
        val now = System.currentTimeMillis()
        val previousNotes = synchronized(notesLock) { HashMap(notesByIdCache) }
        val pinnedIds = preferences.watchlistMediaIds().get()

        // 1. Gather unconfirmed IDs from core + notes (capped per pass so we stay gentle on AniList).
        val unconfirmedIds = LinkedHashSet<Int>()
        entriesByIdCache.values.forEach { entry ->
            if (entry.exactReleaseDate == null) unconfirmedIds += entry.mediaId
        }
        previousNotes.values.forEach { note ->
            if (!note.c && unconfirmedIds.size < MAX_UNCONFIRMED_CHECK_PER_REFRESH) {
                unconfirmedIds += note.id
            }
        }

        // 2. Also fetch fresh top digests to catch newly announced or rescheduled shows.
        val digestsAttempt = runCatching { api.fetchUpcomingDigests(scope) }
        val digests = digestsAttempt.getOrDefault(emptyList())
        val digestsFailed = digestsAttempt.isFailure || digests.isEmpty()
        val idsToFetch = LinkedHashSet<Int>(unconfirmedIds)
        val newSigs = LinkedHashMap<Int, String>(signaturesByIdCache)
        for (digest in digests) {
            val sig = digest.signature()
            val prevSig = signaturesByIdCache[digest.id]
            val prevNote = previousNotes[digest.id]
            newSigs[digest.id] = sig
            val isNew = !entriesByIdCache.containsKey(digest.id) && prevNote == null
            val sigChanged = prevSig != null && prevSig != sig
            val unconfirmedChanged = prevNote != null && !prevNote.c && prevSig != sig
            if (isNew || sigChanged || unconfirmedChanged) {
                idsToFetch += digest.id
            }
        }

        if (digestsFailed && idsToFetch.isEmpty()) return null

        val fetchAttempt = if (idsToFetch.isNotEmpty()) {
            runCatching { api.fetchMediaByIds(idsToFetch.take(MAX_UNCONFIRMED_CHECK_PER_REFRESH)) }
        } else {
            kotlin.Result.success(emptyList<AnnouncementEntry>())
        }
        val fetchedUpdates = fetchAttempt.getOrDefault(emptyList())
        // Do not falsely claim "Up to date" when digests failed and the ID refresh also failed/returned nothing.
        if (digestsFailed && (fetchAttempt.isFailure || fetchedUpdates.isEmpty())) {
            return null
        }

        // Detect newly confirmed dates even for titles BEYOND the 300/50 core (using notes!).
        val newlyConfirmedFromNotes = mutableListOf<AnnouncementEntry>()
        val alreadyNotified = preferences.notifiedReleaseDateMediaIds().get()
        val includeAdult = preferences.includeAdult().get()
        fetchedUpdates.forEach { entry ->
            val oldNote = previousNotes[entry.mediaId]
            val becameConfirmed = entry.exactReleaseDate != null && (oldNote == null || !oldNote.c)
            if (becameConfirmed && (includeAdult || !entry.isEffectiveAdult()) && entry.mediaId.toString() !in alreadyNotified) {
                val isWatched = entry.mediaId.toString() in pinnedIds
                if (isWatched || (oldNote != null && !oldNote.c)) {
                    newlyConfirmedFromNotes += entry
                }
            }
        }

        // Merge updated entries with existing core (plus any pinned) and re-apply 300/50 confirmed-first cap.
        val mergedById = LinkedHashMap<Int, AnnouncementEntry>(entriesByIdCache.size + fetchedUpdates.size)
        entriesByIdCache.values.forEach { mergedById[it.mediaId] = it }
        fetchedUpdates.forEach { mergedById[it.mediaId] = it }
        val cleanedAll = pruneAired(mergedById.values.toList())

        synchronized(notesLock) {
            cleanedAll.forEach { entry ->
                recordNoteLocked(entry, now, isPinned = entry.mediaId.toString() in pinnedIds)
            }
            pruneAiredNotesLocked(now)
            writeNotesEnvelopeLocked()
        }

        val fullCache = preferences.fullCacheLoadedTitles().get()
        val kept = if (fullCache) sortCoreDisplay(cleanedAll) else selectCoreAndOverflow(cleanedAll, pinnedIds).first
        val coreMap = LinkedHashMap<Int, AnnouncementEntry>(kept.size)
        kept.forEach {
            coreMap[it.mediaId] = it
            newSigs[it.mediaId] = entrySignature(it)
        }
        synchronized(feedLock) {
            entriesByIdCache.clear()
            entriesByIdCache.putAll(coreMap)
            signaturesByIdCache.clear()
            signaturesByIdCache.putAll(newSigs)
            cachedScopeName = scope.name
            writeFeedEnvelope(coreMap, scope, updateTimestamp = true)
        }

        if (newlyConfirmedFromNotes.isNotEmpty() && preferences.notifyReleaseDates().get()) {
            preferences.notifiedReleaseDateMediaIds().set(
                alreadyNotified + newlyConfirmedFromNotes.map { it.mediaId.toString() },
            )
            AnnouncementNotifications.notifyConfirmedReleaseDates(context, newlyConfirmedFromNotes)
        }
        return kept
    }

    private data class FetchedAnnouncements(
        val entries: List<AnnouncementEntry>,
        val isFallback: Boolean,
        val primaryError: Throwable? = null,
    )

    private suspend fun fetchPrimaryOrFallback(scope: AnnouncementFetchScope): FetchedAnnouncements {
        var primaryError: Throwable? = null
        val primary = try {
            api.fetchUpcoming(scope)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            primaryError = e
            logcat(LogPriority.WARN, e) { "AniList announcements query failed, checking isolated fallback" }
            null
        }
        if (!primary.isNullOrEmpty()) {
            return FetchedAnnouncements(entries = primary, isFallback = false)
        }
        val fallback = fallbackApi.fetchAnnouncements()
        if (fallback.isNotEmpty()) {
            return FetchedAnnouncements(entries = fallback, isFallback = true, primaryError = primaryError)
        }
        if (primaryError != null) throw primaryError
        return FetchedAnnouncements(entries = emptyList(), isFallback = false)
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

    /**
     * Loads full rich detail for an opened anime strictly into a 5-minute in-memory temporary
     * cache (never written to disk). Evicted immediately when leaving the detail screen or
     * when the app goes to background.
     */
    fun observeMediaDetail(entry: AnnouncementEntry): Flow<AnnouncementDetail> = flow {
        if (entry.mediaId <= 0) {
            emit(entry.toInitialDetail())
            return@flow
        }
        val cached = getTempDetail(entry.mediaId)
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
            putTempDetail(latest)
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
                putTempDetail(enriched)
                emit(enriched)
            }
        }
    }.flowOn(Dispatchers.IO)

    suspend fun getMediaDetail(
        mediaId: Int,
        forceRefresh: Boolean = false,
    ): AnnouncementDetail? = withIOContext {
        if (mediaId <= 0) return@withIOContext null
        if (!forceRefresh) {
            getTempDetail(mediaId)?.let { return@withIOContext it }
        }
        val fetched = runCatching { api.fetchMediaDetailCore(mediaId) }.getOrNull()
        if (fetched != null) {
            putTempDetail(fetched)
        }
        fetched
    }

    /** Immediately removes rich metadata for [mediaId] from temporary memory when leaving the page. */
    fun evictDetailFromMemory(mediaId: Int) {
        tempDetailsById.remove(mediaId)
        tempDetailTimestamps.remove(mediaId)
    }

    fun getCached(): List<AnnouncementEntry>? {
        ensureFeedLoadedInMemory()
        purgeExpiredTempCaches()
        if (entriesByIdCache.isEmpty()) return null
        return mergeWithActiveOverflow(sortCoreDisplay(pruneAired(entriesByIdCache.values.toList())))
    }

    fun findCached(mediaId: Int): AnnouncementEntry? {
        ensureFeedLoadedInMemory()
        purgeExpiredTempCaches()
        return entriesByIdCache[mediaId] ?: tempOverflowById[mediaId]
    }

    fun toggleWatchlist(mediaId: Int) {
        val key = mediaId.toString()
        val current = preferences.watchlistMediaIds().get()
        val adding = key !in current
        preferences.watchlistMediaIds().set(if (adding) current + key else current - key)
        if (adding) {
            findCached(mediaId)?.let { pinEntryToPersistentCache(it) }
        }
    }

    fun isWatchlisted(mediaId: Int): Boolean =
        mediaId.toString() in preferences.watchlistMediaIds().get()

    fun totalKnownNotesCount(): Int {
        ensureNotesLoadedInMemory()
        return notesByIdCache.size
    }

    fun cacheStats(): CacheStats {
        ensureFeedLoadedInMemory()
        purgeExpiredTempCaches()
        return CacheStats(
            savedCount = entriesByIdCache.size,
            tempCount = tempOverflowById.size,
        )
    }

    fun getNextUnloadedPage(basePage: Int = 7): Int {
        ensureFeedLoadedInMemory()
        purgeExpiredTempCaches()
        val maxKnown = buildSet {
            addAll(persistedOverflowPages)
            addAll(tempOverflowPages.keys)
        }.maxOrNull() ?: (basePage - 1)
        return maxOf(basePage, maxKnown + 1)
    }

    fun setFullCacheLoadedTitles(enabled: Boolean): List<AnnouncementEntry> {
        ensureFeedLoadedInMemory()
        purgeExpiredTempCaches()
        val scope = preferences.fetchScope().get()
        if (enabled) {
            synchronized(feedLock) {
                tempOverflowById.values.forEach { entry ->
                    entriesByIdCache.putIfAbsent(entry.mediaId, entry)
                    signaturesByIdCache.putIfAbsent(entry.mediaId, entrySignature(entry))
                }
                persistedOverflowPages.addAll(tempOverflowPages.keys)
                writeFeedEnvelope(entriesByIdCache, scope, updateTimestamp = false)
            }
            return sortCoreDisplay(pruneAired(entriesByIdCache.values.toList()))
        } else {
            val pinnedIds = preferences.watchlistMediaIds().get()
            synchronized(feedLock) {
                val (core, _) = selectCoreAndOverflow(pruneAired(entriesByIdCache.values.toList()), pinnedIds)
                entriesByIdCache.clear()
                signaturesByIdCache.clear()
                core.forEach {
                    entriesByIdCache[it.mediaId] = it
                    signaturesByIdCache[it.mediaId] = entrySignature(it)
                }
                persistedOverflowPages.clear()
                writeFeedEnvelope(entriesByIdCache, scope, updateTimestamp = false)
            }
            return mergeWithActiveOverflow(sortCoreDisplay(pruneAired(entriesByIdCache.values.toList())))
        }
    }

    private fun enrichTitlesInBackground(entries: List<AnnouncementEntry>) {
        if (entries.isEmpty()) return
        backgroundScope.launch {
            runCatching { enrichMissingEnglishTitles(entries) }
        }
    }

    private suspend fun enrichMissingEnglishTitles(entries: List<AnnouncementEntry>) {
        val now = System.currentTimeMillis()
        val candidates = entries
            .asSequence()
            .filter { it.mediaId > 0 && !it.hasEnglishTitle }
            .filter {
                val lastAttempt = enrichmentAttemptedAt[it.mediaId] ?: 0L
                now - lastAttempt > ANIZIP_COOLDOWN_MS
            }
            .sortedByDescending { it.popularity ?: 0 }
            .take(ANIZIP_BATCH_COUNT)
            .toList()
        if (candidates.isEmpty()) return
        var anyUpdated = false
        for (item in candidates) {
            enrichmentAttemptedAt[item.mediaId] = now
            val enTitle = api.resolveAniZipEnglishTitle(item.mediaId)
            if (!enTitle.isNullOrBlank()) {
                val updatedEntry = applyEnglishTitleToEntry(item, enTitle)
                if (entriesByIdCache.containsKey(item.mediaId)) {
                    entriesByIdCache[item.mediaId] = updatedEntry
                    anyUpdated = true
                }
            }
        }
        // Persist attempted timestamps (and any newly-resolved English titles) so reopening won't re-query.
        if (anyUpdated || candidates.isNotEmpty()) {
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

    private fun mergeWithActiveOverflow(core: List<AnnouncementEntry>): List<AnnouncementEntry> {
        if (tempOverflowById.isEmpty()) return core
        val merged = LinkedHashMap<Int, AnnouncementEntry>(core.size + tempOverflowById.size)
        core.forEach { merged[it.mediaId] = it }
        tempOverflowById.values.forEach { entry ->
            merged.putIfAbsent(entry.mediaId, entry)
        }
        return pruneAired(merged.values.toList())
    }

    private fun ensureFeedLoadedInMemory() {
        if (feedMemoryLoaded) return
        synchronized(feedLock) {
            if (feedMemoryLoaded) return
            // Migrate clean AniList-only upcoming entries from v6 -> v7, purging polluted LiveChart/RELEASING rows.
            val currentFeedFile = File(cacheDir(), FEED_CACHE_FILE)
            val legacyV6Dir = File(context.filesDir, LEGACY_CACHE_DIR_V6)
            if (legacyV6Dir.exists()) {
                val legacyFeed = File(legacyV6Dir, FEED_CACHE_FILE)
                if (!currentFeedFile.exists() && legacyFeed.exists()) {
                    val oldEnv = CompressedJsonCache.readGzip(legacyFeed, CompressedFeedEnvelope.serializer())
                    if (oldEnv != null) {
                        val cleanOnly = pruneAired(oldEnv.entries.filter { !isFallbackEntry(it) })
                        if (cleanOnly.isNotEmpty()) {
                            val cleanMap = LinkedHashMap<Int, AnnouncementEntry>(cleanOnly.size)
                            cleanOnly.forEach { cleanMap[it.mediaId] = it }
                            val migratedScope = runCatching {
                                AnnouncementFetchScope.valueOf(oldEnv.scopeName)
                            }.getOrDefault(AnnouncementFetchScope.AUTO)
                            writeFeedEnvelope(cleanMap, migratedScope, updateTimestamp = false)
                        }
                    }
                }
                runCatching { legacyV6Dir.deleteRecursively() }
            }
            listOf(
                File(context.filesDir, LEGACY_CACHE_DIR_V5),
                File(context.cacheDir, LEGACY_CACHE_DIR_V5),
            ).forEach { legacyDir ->
                if (legacyDir.exists()) {
                    runCatching { legacyDir.deleteRecursively() }
                }
            }
            val legacyDetails = File(cacheDir(), LEGACY_DETAIL_CACHE_FILE)
            if (legacyDetails.exists()) {
                runCatching { legacyDetails.delete() }
            }
            val envelope = readFeedEnvelope()
            if (envelope != null) {
                val pruned = pruneAired(envelope.entries.filter { !isFallbackEntry(it) })
                pruned.forEach { entriesByIdCache[it.mediaId] = it }
                signaturesByIdCache.putAll(envelope.signaturesById)
                persistedOverflowPages.clear()
                persistedOverflowPages.addAll(envelope.persistedOverflowPages)
                enrichmentAttemptedAt.clear()
                val cutoff = System.currentTimeMillis() - ANIZIP_COOLDOWN_MS
                envelope.enrichmentAttemptedAt.forEach { (id, ts) ->
                    if (ts >= cutoff) enrichmentAttemptedAt[id] = ts
                }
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
                        val (core, _) = selectCoreAndOverflow(pruneAired(decoded), preferences.watchlistMediaIds().get())
                        val map = LinkedHashMap<Int, AnnouncementEntry>(core.size)
                        core.forEach { map[it.mediaId] = it }
                        entriesByIdCache.putAll(map)
                        writeFeedEnvelope(map, AnnouncementFetchScope.AUTO, updateTimestamp = false)
                    }
                    preferences.legacyCacheBlob().set("")
                }
            }
            feedMemoryLoaded = true
        }
    }

    private fun ensureNotesLoadedInMemory() {
        if (notesMemoryLoaded) return
        synchronized(notesLock) {
            if (notesMemoryLoaded) return
            val file = File(cacheDir(), NOTES_CACHE_FILE)
            val envelope = CompressedJsonCache.readGzip(file, CompressedNotesEnvelope.serializer())
            if (envelope != null) {
                val cutoff = System.currentTimeMillis() - GRACE_AFTER_AIRING_MILLIS
                envelope.notes.forEach { note ->
                    if (note.a == null || note.a >= cutoff) {
                        notesByIdCache[note.id] = note
                    }
                }
            }
            notesMemoryLoaded = true
        }
    }

    private fun recordNoteLocked(entry: AnnouncementEntry, now: Long, isPinned: Boolean) {
        val prev = notesByIdCache[entry.mediaId]
        notesByIdCache[entry.mediaId] = AnnouncementNote(
            id = entry.mediaId,
            c = entry.exactReleaseDate != null,
            a = entry.exactReleaseDate,
            h = entry.isEffectiveAdult(),
            q = entry.isSequelEntry(),
            f = entry.category.name,
            p = isPinned || (prev?.p == true),
            t = now,
        )
    }

    private fun pruneAiredNotesLocked(now: Long) {
        val cutoff = now - GRACE_AFTER_AIRING_MILLIS
        val expired = notesByIdCache.values.filter { it.a != null && it.a < cutoff }.map { it.id }
        expired.forEach { notesByIdCache.remove(it) }
    }

    private fun writeNotesEnvelopeLocked() {
        val envelope = CompressedNotesEnvelope(
            updatedAt = System.currentTimeMillis(),
            notes = notesByIdCache.values.toList(),
        )
        runCatching {
            CompressedJsonCache.writeGzip(
                targetFile = File(cacheDir(), NOTES_CACHE_FILE),
                serializer = CompressedNotesEnvelope.serializer(),
                value = envelope,
            )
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
            persistedOverflowPages = HashSet(persistedOverflowPages),
            enrichmentAttemptedAt = HashMap(enrichmentAttemptedAt),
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

    private fun entrySignature(entry: AnnouncementEntry): String = buildString {
        append(entry.popularity ?: 0)
        append(':')
        append(entry.exactReleaseDate ?: 0L)
        append(':')
        append(entry.episodes ?: 0)
        append(':')
        append(entry.title.hashCode())
    }

    private fun cacheDir(): File = File(context.filesDir, CACHE_DIR_NAME)

    private fun isScopeExpanded(previousName: String, requested: AnnouncementFetchScope): Boolean {
        if (previousName.isEmpty()) return requested != AnnouncementFetchScope.AUTO
        val previous = runCatching { AnnouncementFetchScope.valueOf(previousName) }.getOrNull()
            ?: return true
        return previous != requested && requested.ordinal > previous.ordinal
    }

    private fun isFallbackEntry(entry: AnnouncementEntry): Boolean {
        val src = entry.fetchedFrom.lowercase()
        return "fallback" in src || "livechart" in src || "jikan" in src
    }

    private fun pruneAired(entries: List<AnnouncementEntry>): List<AnnouncementEntry> {
        val now = System.currentTimeMillis()
        val cutoff = now - GRACE_AFTER_AIRING_MILLIS
        return entries.filter { entry ->
            val upperStatus = entry.status?.uppercase()
            if (upperStatus != null && upperStatus in NON_UPCOMING_STATUSES) {
                return@filter false
            }
            entry.exactReleaseDate == null || entry.exactReleaseDate >= cutoff
        }
    }

    private fun writeFallbackEnvelope(entries: List<AnnouncementEntry>) {
        if (entries.isEmpty()) return
        runCatching {
            val dir = cacheDir().apply { mkdirs() }
            val file = File(dir, FALLBACK_CACHE_FILE)
            val env = CompressedFeedEnvelope(
                fetchedAt = System.currentTimeMillis(),
                scopeName = AnnouncementFetchScope.AUTO.name,
                entries = entries,
            )
            CompressedJsonCache.writeGzip(file, CompressedFeedEnvelope.serializer(), env)
        }
    }

    private fun readFallbackEnvelope(): List<AnnouncementEntry> {
        val file = File(cacheDir(), FALLBACK_CACHE_FILE)
        val env = CompressedJsonCache.readGzip(file, CompressedFeedEnvelope.serializer()) ?: return emptyList()
        return sortCoreDisplay(pruneAired(env.entries))
    }

    private fun clearFallbackEnvelope() {
        runCatching { File(cacheDir(), FALLBACK_CACHE_FILE).delete() }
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
        private const val CACHE_DIR_NAME = "announcements_cache_v7"
        private const val LEGACY_CACHE_DIR_V6 = "announcements_cache_v6"
        private const val LEGACY_CACHE_DIR_V5 = "announcements_cache_v5"
        private const val MIN_LOAD_MORE_INTERVAL_MS = 1_200L
        private const val FEED_CACHE_FILE = "entries.json.gz"
        private const val FALLBACK_CACHE_FILE = "fallback_entries.json.gz"
        private val NON_UPCOMING_STATUSES = setOf("RELEASING", "FINISHED", "CANCELLED", "HIATUS")
        private const val NOTES_CACHE_FILE = "notes.json.gz"
        private const val LEGACY_DETAIL_CACHE_FILE = "details.json.gz"

        const val MAIN_FEED_LIMIT = 300
        const val ADULT_FEED_LIMIT = 50
        private const val MAX_ADULT_EXTRA_PAGES = 4
        private const val MAX_UNCONFIRMED_CHECK_PER_REFRESH = 150

        private const val GRACE_AFTER_AIRING_MILLIS = 12L * 60L * 60L * 1000L
        const val TEMP_CACHE_TTL_MS = 5L * 60L * 1000L
        private const val EXTERNAL_TIMEOUT_MS = 2_500L
        private const val ANIZIP_BATCH_COUNT = 25
        private const val ANIZIP_COOLDOWN_MS = 7L * 24L * 60L * 60L * 1000L

        // Strict 5-minute in-memory-only temporary caches (wiped on leave and on App.onStop).
        private val tempDetailsById = ConcurrentHashMap<Int, AnnouncementDetail>()
        private val tempDetailTimestamps = ConcurrentHashMap<Int, Long>()
        private val tempOverflowById = ConcurrentHashMap<Int, AnnouncementEntry>()
        private val tempOverflowTimestamps = ConcurrentHashMap<Int, Long>()
        private val tempOverflowPages = ConcurrentHashMap<Int, CachedOverflowPage>()
        @Volatile
        private var lastLoadMoreRequestAt = 0L

        fun getTempDetail(mediaId: Int): AnnouncementDetail? {
            val detail = tempDetailsById[mediaId] ?: return null
            val savedAt = tempDetailTimestamps[mediaId] ?: 0L
            if (System.currentTimeMillis() - savedAt > TEMP_CACHE_TTL_MS) {
                tempDetailsById.remove(mediaId)
                tempDetailTimestamps.remove(mediaId)
                return null
            }
            return detail
        }

        private fun putTempDetail(detail: AnnouncementDetail) {
            purgeExpiredTempCaches()
            tempDetailsById[detail.mediaId] = detail
            tempDetailTimestamps[detail.mediaId] = System.currentTimeMillis()
        }

        fun purgeExpiredTempCaches() {
            val now = System.currentTimeMillis()
            tempDetailTimestamps.entries.toList().forEach { (id, ts) ->
                if (now - ts > TEMP_CACHE_TTL_MS) {
                    tempDetailsById.remove(id)
                    tempDetailTimestamps.remove(id)
                }
            }
            tempOverflowTimestamps.entries.toList().forEach { (id, ts) ->
                if (now - ts > TEMP_CACHE_TTL_MS) {
                    tempOverflowById.remove(id)
                    tempOverflowTimestamps.remove(id)
                }
            }
            tempOverflowPages.entries.toList().forEach { (page, cachedPage) ->
                if (now - cachedPage.savedAt > TEMP_CACHE_TTL_MS) {
                    tempOverflowPages.remove(page)
                }
            }
        }

        /** Wipes all temporary rich detail and overflow caches immediately (called on App.onStop). */
        fun clearAllTemporaryCaches() {
            tempDetailsById.clear()
            tempDetailTimestamps.clear()
            tempOverflowById.clear()
            tempOverflowTimestamps.clear()
            tempOverflowPages.clear()
        }
    }
}
