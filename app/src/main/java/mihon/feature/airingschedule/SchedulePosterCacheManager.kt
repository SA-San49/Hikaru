package mihon.feature.airingschedule

import android.content.Context
import coil3.ImageLoader
import eu.kanade.tachiyomi.data.coil.AdaptivePosterRequest
import eu.kanade.tachiyomi.data.coil.PosterResampleExecutor
import eu.kanade.tachiyomi.data.coil.displayResolutionPx
import eu.kanade.tachiyomi.data.coil.displayShortEdgePx
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import tachiyomi.core.common.storage.CompressedJsonCache
import okhttp3.Call
import okhttp3.Request
import tachiyomi.domain.library.model.PosterResolutionPreset
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Dedicated disk & lifecycle manager for Schedule posters (`filesDir/schedule_poster_cache`).
 *
 * Keeps schedule posters isolated from Coil's volatile 100 MB LRU `cacheDir/image_cache` so
 * posters never vanish after resets or library browsing, while completely purging and replacing
 * cached files + Coil caches when:
 * 1. A week ends (old-week title caches are totally removed from disk and app cache).
 * 2. The user switches primary schedule source (old source posters are removed & re-cached).
 * 3. Adaptive poster resolution settings change (old processed variants are removed & re-cached).
 */
class SchedulePosterCacheManager private constructor(
    private val appContext: Context,
) {
    private val rootDir = File(appContext.cacheDir, CACHE_DIR_NAME)
    private val rawDir = File(rootDir, RAW_DIR_NAME)
    private val processedDir = File(rootDir, PROCESSED_DIR_NAME)
    private val metadataFile = File(rootDir, METADATA_FILE_NAME)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val stateLock = Any()
    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeCounter = AtomicLong(0L)

    @Volatile
    private var preloadJob: Job? = null

    @Volatile
    private var metadataLoaded = false

    @Volatile
    private var metadata: CacheMetadata = CacheMetadata()

    private fun getMetadataLocked(): CacheMetadata {
        if (!metadataLoaded) {
            metadata = loadMetadataFromDisk()
            metadataLoaded = true
        }
        return metadata
    }

    fun readRawFile(url: String): File? {
        if (url.isBlank()) return null
        val file = cacheFile(rawDir, url)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    fun writeRawBytes(
        url: String,
        bytes: ByteArray,
        weekStartEpoch: Long? = null,
    ): File {
        val file = cacheFile(rawDir, url)
        writeBytesAtomically(file, bytes)
        synchronized(stateLock) {
            var current = getMetadataLocked()
            var changed = false
            if (weekStartEpoch != null) {
                val existing = current.weekUrls[weekStartEpoch].orEmpty()
                if (url !in existing) {
                    val updatedWeeks = current.weekUrls.toMutableMap()
                    updatedWeeks[weekStartEpoch] = (existing + url).distinct()
                    current = current.copy(weekUrls = updatedWeeks)
                    changed = true
                }
            }
            if (!current.urlToProcessedKeys.containsKey(url)) {
                val updatedKeys = current.urlToProcessedKeys.toMutableMap()
                updatedKeys[url] = emptyList()
                current = current.copy(urlToProcessedKeys = updatedKeys)
                changed = true
            }
            if (changed) {
                metadata = current
                saveMetadataLocked()
            }
        }
        return file
    }

    fun readProcessedFile(processedKey: String): File? {
        if (processedKey.isBlank()) return null
        val file = cacheFile(processedDir, processedKey)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    fun writeProcessedBytes(
        processedKey: String,
        url: String,
        bytes: ByteArray,
    ): File {
        val file = cacheFile(processedDir, processedKey)
        writeBytesAtomically(file, bytes)
        recordProcessedKey(url = url, processedKey = processedKey)
        return file
    }

    fun recordProcessedKey(url: String, processedKey: String) {
        if (url.isBlank() || processedKey.isBlank()) return
        synchronized(stateLock) {
            val current = getMetadataLocked()
            val existing = current.urlToProcessedKeys[url].orEmpty()
            if (processedKey !in existing) {
                val updated = current.urlToProcessedKeys.toMutableMap()
                updated[url] = existing + processedKey
                metadata = current.copy(urlToProcessedKeys = updated)
                saveMetadataLocked()
            }
        }
    }

    fun registerWeekEntries(
        weekStartEpoch: Long,
        source: SchedulePreferences.ScheduleSource,
        entries: List<AiringScheduleEntry>,
    ) {
        val urls = entries.mapNotNull { it.coverImageUrl.takeIf(String::isNotBlank) }.distinct()
        synchronized(stateLock) {
            val current = getMetadataLocked()
            val updatedWeeks = current.weekUrls.toMutableMap()
            updatedWeeks[weekStartEpoch] = urls
            metadata = current.copy(
                activeSource = source.name,
                weekUrls = updatedWeeks,
            )
            saveMetadataLocked()
        }
    }

    fun registerMonthEntries(entries: List<AiringScheduleEntry>) {
        val urls = entries.mapNotNull { it.coverImageUrl.takeIf(String::isNotBlank) }.distinct()
        synchronized(stateLock) {
            val current = getMetadataLocked()
            val merged = (current.monthUrls + urls).distinct()
            if (merged != current.monthUrls) {
                metadata = current.copy(monthUrls = merged)
                saveMetadataLocked()
            }
        }
    }

    /**
     * Invalidation Case (1): Week has ended -> completely remove old week's title caches
     * from both disk and Coil app caches, while keeping URLs still present in [activeWeekUrls],
     * [nextWeekUrls], or active monthly caches.
     */
    fun purgeEndedWeeks(
        currentWeekStartEpoch: Long,
        activeWeekUrls: Set<String>,
        nextWeekUrls: Set<String> = emptySet(),
        imageLoader: ImageLoader? = null,
    ) {
        val urlsToDelete = mutableSetOf<String>()
        val keysToEvict = mutableSetOf<String>()

        synchronized(stateLock) {
            val current = getMetadataLocked()
            val endedWeekEpochs = current.weekUrls.keys.filter { it < currentWeekStartEpoch }
            val protectedUrls = activeWeekUrls + nextWeekUrls + current.monthUrls
            if (endedWeekEpochs.isEmpty() && activeWeekUrls.isEmpty()) {
                return
            }

            val updatedWeeks = current.weekUrls.toMutableMap()
            for (endedEpoch in endedWeekEpochs) {
                val oldUrls = updatedWeeks.remove(endedEpoch).orEmpty()
                for (url in oldUrls) {
                    if (url !in protectedUrls) {
                        urlsToDelete += url
                    }
                }
            }

            if (activeWeekUrls.isNotEmpty()) {
                val previousCurrentUrls = updatedWeeks[currentWeekStartEpoch].orEmpty()
                for (oldUrl in previousCurrentUrls) {
                    if (oldUrl !in protectedUrls) {
                        urlsToDelete += oldUrl
                    }
                }
                updatedWeeks[currentWeekStartEpoch] = activeWeekUrls.toList()
            }

            val updatedKeyMap = current.urlToProcessedKeys.toMutableMap()
            for (url in urlsToDelete) {
                keysToEvict += url
                val pKeys = updatedKeyMap.remove(url).orEmpty()
                keysToEvict.addAll(pKeys)
            }
            metadata = current.copy(weekUrls = updatedWeeks, urlToProcessedKeys = updatedKeyMap)
            saveMetadataLocked()
        }

        if (urlsToDelete.isNotEmpty() || keysToEvict.isNotEmpty()) {
            for (url in urlsToDelete) {
                cacheFile(rawDir, url).delete()
            }
            for (key in keysToEvict) {
                cacheFile(processedDir, key).delete()
            }
            evictFromCoilCaches(
                imageLoader = imageLoader,
                urls = urlsToDelete,
                processedKeys = keysToEvict,
                evictAllCardEntries = false,
            )
        }
    }

    /**
     * Removes preloaded next-week posters when next-week preloading is turned off,
     * keeping any posters still referenced by [activeWeekUrls] or cached months.
     */
    fun purgeFutureWeeks(
        currentWeekStartEpoch: Long,
        activeWeekUrls: Set<String> = emptySet(),
        imageLoader: ImageLoader? = null,
    ) {
        val urlsToDelete = mutableSetOf<String>()
        val keysToEvict = mutableSetOf<String>()

        synchronized(stateLock) {
            val current = getMetadataLocked()
            val futureWeekEpochs = current.weekUrls.keys.filter { it > currentWeekStartEpoch }
            if (futureWeekEpochs.isEmpty()) {
                return
            }
            val currentWeekUrls = current.weekUrls[currentWeekStartEpoch].orEmpty()
            val protectedUrls = activeWeekUrls + currentWeekUrls + current.monthUrls
            val updatedWeeks = current.weekUrls.toMutableMap()
            for (futureEpoch in futureWeekEpochs) {
                val oldUrls = updatedWeeks.remove(futureEpoch).orEmpty()
                for (url in oldUrls) {
                    if (url !in protectedUrls) {
                        urlsToDelete += url
                    }
                }
            }
            val updatedKeyMap = current.urlToProcessedKeys.toMutableMap()
            for (url in urlsToDelete) {
                keysToEvict += url
                val pKeys = updatedKeyMap.remove(url).orEmpty()
                keysToEvict.addAll(pKeys)
            }
            metadata = current.copy(weekUrls = updatedWeeks, urlToProcessedKeys = updatedKeyMap)
            saveMetadataLocked()
        }

        if (urlsToDelete.isNotEmpty() || keysToEvict.isNotEmpty()) {
            for (url in urlsToDelete) {
                cacheFile(rawDir, url).delete()
            }
            for (key in keysToEvict) {
                cacheFile(processedDir, key).delete()
            }
            evictFromCoilCaches(
                imageLoader = imageLoader,
                urls = urlsToDelete,
                processedKeys = keysToEvict,
                evictAllCardEntries = false,
            )
        }
    }

    /**
     * Invalidation Case (2): User chose another primary source -> cancel stale preloads,
     * delete all old source poster caches from disk & app cache, and reset metadata for [newSource].
     */
    fun invalidateForSourceChange(
        newSource: SchedulePreferences.ScheduleSource,
        imageLoader: ImageLoader? = null,
    ) {
        val urlsToEvict = mutableSetOf<String>()
        val keysToEvict = mutableSetOf<String>()

        synchronized(stateLock) {
            val current = getMetadataLocked()
            val isEmptyForSource = current.weekUrls.isEmpty() && current.urlToProcessedKeys.isEmpty()
            if (current.activeSource == newSource.name && isEmptyForSource) {
                return
            }
            preloadJob?.cancel()
            preloadJob = null

            urlsToEvict += current.monthUrls
            current.weekUrls.values.forEach { urlsToEvict.addAll(it) }
            current.urlToProcessedKeys.forEach { (url, pKeys) ->
                urlsToEvict += url
                keysToEvict.addAll(pKeys)
            }

            rawDir.deleteRecursively()
            processedDir.deleteRecursively()
            rawDir.mkdirs()
            processedDir.mkdirs()

            metadata = CacheMetadata(
                activeSource = newSource.name,
                adaptiveSignature = current.adaptiveSignature,
            )
            saveMetadataLocked()
        }

        evictFromCoilCaches(
            imageLoader = imageLoader,
            urls = urlsToEvict,
            processedKeys = keysToEvict,
            evictAllCardEntries = true,
        )
    }

    /**
     * Invalidation Case (3): Adaptive Poster Resolution setting, preset, or card scale changed ->
     * delete all processed schedule posters from disk and Coil memory/disk caches so they are
     * cleanly replaced and re-cached under the updated resolution settings.
     */
    fun invalidateForAdaptiveChange(
        adaptiveEnabled: Boolean,
        preset: PosterResolutionPreset,
        cardScalePercent: Int,
        imageLoader: ImageLoader? = null,
    ): Boolean {
        val clampedScale = SchedulePreferences.clampPosterCardScalePercent(cardScalePercent)
        val newSig = buildAdaptiveSignature(adaptiveEnabled, preset, clampedScale)
        val urlsToEvict = mutableSetOf<String>()
        val keysToEvict = mutableSetOf<String>()

        synchronized(stateLock) {
            val current = getMetadataLocked()
            if (current.adaptiveSignature == newSig) {
                return false
            }
            preloadJob?.cancel()
            preloadJob = null

            current.weekUrls.values.forEach { urlsToEvict.addAll(it) }
            current.urlToProcessedKeys.forEach { (url, pKeys) ->
                urlsToEvict += url
                keysToEvict.addAll(pKeys)
            }

            processedDir.deleteRecursively()
            processedDir.mkdirs()

            metadata = current.copy(
                adaptiveSignature = newSig,
                urlToProcessedKeys = emptyMap(),
            )
            saveMetadataLocked()
        }

        evictFromCoilCaches(
            imageLoader = imageLoader,
            urls = urlsToEvict,
            processedKeys = keysToEvict,
            evictAllCardEntries = true,
        )
        return true
    }

    fun launchPreload(
        entries: List<AiringScheduleEntry>,
        weekStartEpoch: Long,
        schedulePrefs: SchedulePreferences,
        callFactory: Call.Factory,
        executor: PosterResampleExecutor,
    ) {
        if (entries.isEmpty()) return
        preloadJob?.cancel()
        preloadJob = preloadScope.launch {
            preloadEntries(
                entries = entries,
                weekStartEpoch = weekStartEpoch,
                schedulePrefs = schedulePrefs,
                callFactory = callFactory,
                executor = executor,
            )
        }
    }

    suspend fun preloadEntries(
        entries: List<AiringScheduleEntry>,
        weekStartEpoch: Long,
        schedulePrefs: SchedulePreferences,
        callFactory: Call.Factory,
        executor: PosterResampleExecutor,
    ) = withContext(Dispatchers.IO) {
        if (entries.isEmpty()) return@withContext

        val adaptiveEnabled = false
        val preset = PosterResolutionPreset.AUTO
        val cardScalePercent = SchedulePreferences.clampPosterCardScalePercent(
            schedulePrefs.posterCardScalePercent().get(),
        )
        val source = schedulePrefs.primarySource().get()
        val (targetW, targetH) = computeCardTargetPx(
            context = appContext,
            adaptiveEnabled = adaptiveEnabled,
            preset = preset,
            cardScalePercent = cardScalePercent,
        )

        synchronized(stateLock) {
            val current = getMetadataLocked()
            if (current.adaptiveSignature.isBlank()) {
                metadata = current.copy(
                    adaptiveSignature = buildAdaptiveSignature(adaptiveEnabled, preset, cardScalePercent),
                )
                saveMetadataLocked()
            }
        }
        registerWeekEntries(weekStartEpoch, source, entries)

        val prioritizedUrls = prioritizeUrls(entries)
        if (prioritizedUrls.isEmpty()) return@withContext

        val downloadSemaphore = Semaphore(executor.preloadDownloadConcurrency)
        coroutineScope {
            prioritizedUrls.map { url ->
                async {
                    downloadSemaphore.withPermit {
                        ensurePosterCached(
                            url = url,
                            weekStartEpoch = weekStartEpoch,
                            adaptiveEnabled = adaptiveEnabled,
                            preset = preset,
                            targetWidthPx = targetW,
                            targetHeightPx = targetH,
                            callFactory = callFactory,
                            executor = executor,
                        )
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun ensurePosterCached(
        url: String,
        weekStartEpoch: Long,
        adaptiveEnabled: Boolean,
        preset: PosterResolutionPreset,
        targetWidthPx: Int,
        targetHeightPx: Int,
        callFactory: Call.Factory,
        executor: PosterResampleExecutor,
    ) {
        val request = AdaptivePosterRequest(
            url = url,
            targetWidthPx = targetWidthPx,
            targetHeightPx = targetHeightPx,
            presetKey = if (adaptiveEnabled) preset.name else RAW_PRESET_KEY,
            adaptiveEnabled = adaptiveEnabled,
        )
        val processedKey = request.processedCacheKey()
        recordProcessedKey(url = url, processedKey = processedKey)

        if (adaptiveEnabled && readProcessedFile(processedKey) != null) {
            return
        }
        if (!adaptiveEnabled && readRawFile(url) != null) {
            return
        }

        try {
            executor.runDeduplicated(
                cacheKey = processedKey,
                onCacheHit = {
                    if (adaptiveEnabled) {
                        readProcessedFile(processedKey) != null
                    } else {
                        readRawFile(url) != null
                    }.takeIf { it }
                },
                block = {
                    val rawBytes = readRawFile(url)?.readBytes()
                        ?: downloadRawBytes(url = url, callFactory = callFactory).also { bytes ->
                            writeRawBytes(url = url, bytes = bytes, weekStartEpoch = weekStartEpoch)
                        }
                    if (adaptiveEnabled) {
                        val resampled = executor.resampleBytes(
                            rawBytes = rawBytes,
                            targetWidthPx = targetWidthPx,
                            targetHeightPx = targetHeightPx,
                        )
                        if (resampled != null) {
                            writeProcessedBytes(
                                processedKey = processedKey,
                                url = url,
                                bytes = resampled,
                            )
                        }
                    }
                    true
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Individual poster failures are non-fatal; UI fetches on demand cleanly
        }
    }

    private suspend fun downloadRawBytes(
        url: String,
        callFactory: Call.Factory,
    ): ByteArray {
        val request = Request.Builder().url(url).build()
        val response = callFactory.newCall(request).await()
        response.use { res ->
            if (!res.isSuccessful && res.code != HTTP_NOT_MODIFIED) {
                throw HttpException(res.code)
            }
            return res.body.bytes()
        }
    }

    private fun prioritizeUrls(entries: List<AiringScheduleEntry>): List<String> {
        val zone = ZoneId.systemDefault()
        val todayStart = LocalDate.now(zone).atStartOfDay(zone).toEpochSecond()
        val todayEnd = todayStart + SECONDS_PER_DAY
        val nowEpoch = System.currentTimeMillis() / MILLIS_PER_SECOND

        return entries
            .filter { it.coverImageUrl.isNotBlank() }
            .sortedWith(
                compareBy<AiringScheduleEntry>(
                    { entry ->
                        when {
                            entry.airingAt in todayStart until todayEnd -> PRIORITY_TODAY
                            entry.airingAt >= nowEpoch -> PRIORITY_UPCOMING
                            else -> PRIORITY_PAST
                        }
                    },
                    { it.airingAt },
                ),
            )
            .map { it.coverImageUrl }
            .distinct()
    }

    private fun evictFromCoilCaches(
        imageLoader: ImageLoader?,
        urls: Collection<String>,
        processedKeys: Collection<String>,
        evictAllCardEntries: Boolean,
    ) {
        if (imageLoader == null) return
        val keysToEvict = HashSet<String>(urls.size + processedKeys.size).apply {
            addAll(urls)
            addAll(processedKeys)
        }
        runCatching {
            imageLoader.memoryCache?.let { memCache ->
                memCache.keys.filter { memKey ->
                    val isScheduleCardKey = memKey.key.startsWith(AdaptivePosterRequest.PROCESSED_KEY_PREFIX) ||
                        memKey.key.startsWith(AdaptivePosterRequest.RAW_CARD_KEY_PREFIX)
                    memKey.key in keysToEvict || (evictAllCardEntries && isScheduleCardKey)
                }.forEach { memCache.remove(it) }
            }
        }
        runCatching {
            imageLoader.diskCache?.let { disk ->
                for (key in keysToEvict) {
                    disk.remove(key)
                }
            }
        }
    }

    private fun cacheFile(dir: File, key: String): File = File(dir, "${sha256Hex(key)}$IMAGE_EXT")

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val seq = writeCounter.incrementAndGet()
        val tmp = File(target.parentFile, "${target.name}.$seq.tmp")
        tmp.writeBytes(bytes)
        if (target.exists()) {
            target.delete()
        }
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }

    private fun loadMetadataFromDisk(): CacheMetadata {
        CompressedJsonCache.readGzip(metadataFile, CacheMetadata.serializer(), json)?.let { return it }
        val legacyFile = File(rootDir, LEGACY_METADATA_FILE_NAME)
        val legacy = CompressedJsonCache.readGzip(legacyFile, CacheMetadata.serializer(), json)
        if (legacy != null) {
            runCatching {
                CompressedJsonCache.writeGzip(metadataFile, CacheMetadata.serializer(), legacy, json)
            }
            legacyFile.delete()
            return legacy
        }
        return CacheMetadata()
    }

    private fun enforceCacheBudgetLocked() {
        runCatching {
            val legacyFilesDir = File(appContext.filesDir, CACHE_DIR_NAME)
            if (legacyFilesDir.exists() && legacyFilesDir.canonicalPath != rootDir.canonicalPath) {
                legacyFilesDir.deleteRecursively()
            }
        }
        val candidates = buildList {
            rawDir.listFiles()?.filter { it.isFile && it.name.endsWith(IMAGE_EXT) }?.let(::addAll)
            processedDir.listFiles()?.filter { it.isFile && it.name.endsWith(IMAGE_EXT) }?.let(::addAll)
        }
        var totalBytes = candidates.sumOf { it.length() }
        if (totalBytes <= MAX_TOTAL_CACHE_BYTES) return
        val ordered = candidates.sortedBy { it.lastModified() }
        for (file in ordered) {
            if (totalBytes <= MAX_TOTAL_CACHE_TARGET_BYTES) break
            val size = file.length()
            if (file.delete()) {
                totalBytes -= size
            }
        }
    }

    private fun saveMetadataLocked() {
        enforceCacheBudgetLocked()
        try {
            CompressedJsonCache.writeGzip(metadataFile, CacheMetadata.serializer(), metadata, json)
            File(rootDir, LEGACY_METADATA_FILE_NAME).delete()
        } catch (_: Exception) {
            // Best-effort metadata persistence
        }
    }

    @Serializable
    private data class CacheMetadata(
        val activeSource: String = "",
        val adaptiveSignature: String = "",
        val weekUrls: Map<Long, List<String>> = emptyMap(),
        val monthUrls: List<String> = emptyList(),
        val urlToProcessedKeys: Map<String, List<String>> = emptyMap(),
    )

    companion object {
        @Volatile
        private var instance: SchedulePosterCacheManager? = null

        fun shared(context: Context): SchedulePosterCacheManager {
            return instance ?: synchronized(this) {
                instance ?: SchedulePosterCacheManager(context.applicationContext).also {
                    instance = it
                }
            }
        }

        fun buildAdaptiveSignature(
            adaptiveEnabled: Boolean,
            preset: PosterResolutionPreset,
            cardScalePercent: Int,
        ): String = "$adaptiveEnabled:${preset.name}:$cardScalePercent"

        private fun computeCardTargetPx(
            context: Context,
            adaptiveEnabled: Boolean,
            preset: PosterResolutionPreset,
            cardScalePercent: Int,
        ): Pair<Int, Int> {
            val clampedScale = SchedulePreferences.clampPosterCardScalePercent(cardScalePercent)
            val scaleFactor = clampedScale / PERCENT_DIVISOR
            val density = context.resources.displayMetrics.density
            val desiredW = (BASE_POSTER_WIDTH_DP * scaleFactor * density).roundToInt().coerceAtLeast(1)
            val desiredH = (BASE_POSTER_HEIGHT_DP * scaleFactor * density).roundToInt().coerceAtLeast(1)
            val (displayW, displayH) = context.displayResolutionPx()
            val (verifiedW, verifiedH) = PosterResolutionPreset.verifyCardPhysicalCeiling(
                cardWidthPx = desiredW,
                cardHeightPx = desiredH,
                displayWidthPx = displayW,
                displayHeightPx = displayH,
            )
            return if (!adaptiveEnabled) {
                verifiedW to verifiedH
            } else {
                preset.resolveCardTargetDimensions(
                    cardWidthPx = verifiedW,
                    cardHeightPx = verifiedH,
                    displayShortEdgePx = context.displayShortEdgePx(),
                    displayWidthPx = displayW,
                    displayHeightPx = displayH,
                )
            }
        }

        private fun sha256Hex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return buildString(digest.size * 2) {
                for (b in digest) {
                    val v = b.toInt() and BYTE_MASK
                    append(HEX_CHARS[v ushr HEX_SHIFT])
                    append(HEX_CHARS[v and HEX_LOW_MASK])
                }
            }
        }

        private const val CACHE_DIR_NAME = "schedule_poster_cache"
        private const val RAW_DIR_NAME = "raw"
        private const val PROCESSED_DIR_NAME = "processed"
        private const val METADATA_FILE_NAME = "metadata.json.gz"
        private const val LEGACY_METADATA_FILE_NAME = "metadata.json"
        private const val IMAGE_EXT = ".img"
        private const val RAW_PRESET_KEY = "RAW"
        private const val MAX_TOTAL_CACHE_BYTES = 4L * 1024L * 1024L
        private const val MAX_TOTAL_CACHE_TARGET_BYTES = 3L * 1024L * 1024L

        private const val BASE_POSTER_WIDTH_DP = 56f
        private const val BASE_POSTER_HEIGHT_DP = 80f
        private const val PERCENT_DIVISOR = 100f

        private const val SECONDS_PER_DAY = 24L * 60L * 60L
        private const val MILLIS_PER_SECOND = 1000L
        private const val HTTP_NOT_MODIFIED = 304

        private const val PRIORITY_TODAY = 0
        private const val PRIORITY_UPCOMING = 1
        private const val PRIORITY_PAST = 2

        private const val BYTE_MASK = 0xFF
        private const val HEX_SHIFT = 4
        private const val HEX_LOW_MASK = 0x0F
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}
