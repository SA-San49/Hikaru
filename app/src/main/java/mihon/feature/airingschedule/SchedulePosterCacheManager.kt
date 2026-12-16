package mihon.feature.airingschedule

import android.content.Context
import coil3.ImageLoader
import eu.kanade.tachiyomi.data.coil.SchedulePosterKeyer
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.util.system.DeviceUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Dedicated disk & lifecycle manager for Schedule posters (`filesDir/schedule_poster_cache`).
 *
 * Keeps schedule posters isolated from Coil's volatile 100 MB LRU `cacheDir/image_cache` so
 * posters never vanish after resets or library browsing, while completely purging and replacing
 * cached files + Coil caches when:
 * 1. A week ends (old-week title caches are totally removed from disk and app cache).
 * 2. The user switches primary schedule source (old source posters are removed & re-cached).
 */
class SchedulePosterCacheManager private constructor(
    private val appContext: Context,
) {

    private val rootDir = File(appContext.filesDir, CACHE_DIR_NAME)
    private val rawDir = File(rootDir, RAW_DIR_NAME)
    private val metadataFile = File(rootDir, METADATA_FILE_NAME)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val stateLock = Any()
    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeCounter = AtomicLong(0L)
    private val inFlightDownloads = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    @Volatile
    private var preloadJob: Job? = null

    @Volatile
    private var metadataLoaded = false

    @Volatile
    private var metadataState: CacheMetadata = CacheMetadata()

    private fun getMetadataLocked(): CacheMetadata {
        if (!metadataLoaded) {
            metadataState = loadMetadataFromDisk()
            metadataLoaded = true
            // Remove legacy processed directory if left over from an older version.
            File(rootDir, LEGACY_PROCESSED_DIR_NAME).takeIf { it.exists() }?.deleteRecursively()
        }
        return metadataState
    }

    fun readRawFile(url: String): File? {
        if (url.isBlank()) return null
        val file = cacheFile(rawDir, url)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    suspend fun awaitInFlightDownload(url: String) {
        inFlightDownloads[url]?.await()
    }

    fun writeRawBytes(
        url: String,
        bytes: ByteArray,
        weekStartEpoch: Long? = null,
    ): File {
        val file = cacheFile(rawDir, url)
        writeBytesAtomically(file, bytes)
        if (weekStartEpoch != null) {
            synchronized(stateLock) {
                val current = getMetadataLocked()
                val existing = current.weekUrls[weekStartEpoch].orEmpty()
                if (url !in existing) {
                    val updatedWeeks = current.weekUrls.toMutableMap()
                    updatedWeeks[weekStartEpoch] = (existing + url).distinct()
                    metadataState = current.copy(weekUrls = updatedWeeks)
                    saveMetadataLocked()
                }
            }
        }
        return file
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
            metadataState = current.copy(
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
                metadataState = current.copy(monthUrls = merged)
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
            metadataState = current.copy(weekUrls = updatedWeeks)
            saveMetadataLocked()
        }

        if (urlsToDelete.isNotEmpty()) {
            for (url in urlsToDelete) {
                cacheFile(rawDir, url).delete()
            }
            evictFromCoilCaches(
                imageLoader = imageLoader,
                urls = urlsToDelete,
                evictAllScheduleKeys = false,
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
            metadataState = current.copy(weekUrls = updatedWeeks)
            saveMetadataLocked()
        }

        if (urlsToDelete.isNotEmpty()) {
            for (url in urlsToDelete) {
                cacheFile(rawDir, url).delete()
            }
            evictFromCoilCaches(
                imageLoader = imageLoader,
                urls = urlsToDelete,
                evictAllScheduleKeys = false,
            )
        }
    }

    /**
     * Invalidation Case (2): Primary source switched -> completely purge the previous source's
     * schedule poster cache from disk and Coil memory/disk caches so the new source re-caches cleanly.
     */
    fun invalidateForSourceChange(
        newSource: SchedulePreferences.ScheduleSource,
        imageLoader: ImageLoader? = null,
    ) {
        val urlsToEvict = mutableSetOf<String>()
        synchronized(stateLock) {
            val current = getMetadataLocked()
            if (current.activeSource == newSource.name) {
                return
            }
            preloadJob?.cancel()
            preloadJob = null
            current.weekUrls.values.forEach { urlsToEvict.addAll(it) }
            rawDir.deleteRecursively()
            rawDir.mkdirs()
            metadataState = CacheMetadata(activeSource = newSource.name)
            saveMetadataLocked()
        }
        evictFromCoilCaches(
            imageLoader = imageLoader,
            urls = urlsToEvict,
            evictAllScheduleKeys = true,
        )
    }

    fun launchPreload(
        entries: List<AiringScheduleEntry>,
        weekStartEpoch: Long,
        schedulePrefs: SchedulePreferences,
        callFactory: Call.Factory,
    ) {
        if (entries.isEmpty()) return
        preloadJob?.cancel()
        preloadJob = preloadScope.launch {
            preloadEntries(
                entries = entries,
                weekStartEpoch = weekStartEpoch,
                schedulePrefs = schedulePrefs,
                callFactory = callFactory,
            )
        }
    }

    suspend fun preloadEntries(
        entries: List<AiringScheduleEntry>,
        weekStartEpoch: Long,
        schedulePrefs: SchedulePreferences,
        callFactory: Call.Factory,
    ) = withContext(Dispatchers.IO) {
        if (entries.isEmpty()) return@withContext
        val source = schedulePrefs.primarySource().get()
        registerWeekEntries(weekStartEpoch, source, entries)
        val prioritizedUrls = prioritizeUrls(entries)
        if (prioritizedUrls.isEmpty()) return@withContext

        val concurrency = if (DeviceUtil.isLowRamDevice(appContext)) {
            LOW_RESOURCE_DOWNLOAD_CONCURRENCY
        } else {
            STANDARD_DOWNLOAD_CONCURRENCY
        }
        val downloadSemaphore = Semaphore(concurrency)
        coroutineScope {
            prioritizedUrls.map { url ->
                async {
                    downloadSemaphore.withPermit {
                        ensurePosterCached(
                            url = url,
                            weekStartEpoch = weekStartEpoch,
                            callFactory = callFactory,
                        )
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun ensurePosterCached(
        url: String,
        weekStartEpoch: Long,
        callFactory: Call.Factory,
    ) {
        if (readRawFile(url) != null) return
        val created = CompletableDeferred<Boolean>()
        val existing = inFlightDownloads.putIfAbsent(url, created)
        if (existing != null) {
            existing.await()
            return
        }
        try {
            if (readRawFile(url) == null) {
                val bytes = downloadRawBytes(url = url, callFactory = callFactory)
                if (bytes.isNotEmpty()) {
                    writeRawBytes(url = url, bytes = bytes, weekStartEpoch = weekStartEpoch)
                }
            }
            created.complete(true)
        } catch (e: CancellationException) {
            created.complete(false)
            throw e
        } catch (_: Exception) {
            created.complete(false)
        } finally {
            inFlightDownloads.remove(url, created)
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
        evictAllScheduleKeys: Boolean,
    ) {
        if (imageLoader == null) return
        val keysToEvict = HashSet<String>(urls.size * 2).apply {
            for (url in urls) {
                add(url)
                add("${SchedulePosterKeyer.KEY_PREFIX}:$url")
            }
        }
        runCatching {
            imageLoader.memoryCache?.let { memCache ->
                memCache.keys.filter { memKey ->
                    val isScheduleKey = memKey.key.startsWith(SchedulePosterKeyer.KEY_PREFIX)
                    memKey.key in keysToEvict || (evictAllScheduleKeys && isScheduleKey)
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
        return try {
            if (!metadataFile.isFile) {
                CacheMetadata()
            } else {
                json.decodeFromString(CacheMetadata.serializer(), metadataFile.readText())
            }
        } catch (_: Exception) {
            CacheMetadata()
        }
    }

    private fun saveMetadataLocked() {
        try {
            rootDir.mkdirs()
            val seq = writeCounter.incrementAndGet()
            val tmp = File(rootDir, "$METADATA_FILE_NAME.$seq.tmp")
            tmp.writeText(json.encodeToString(CacheMetadata.serializer(), metadataState))
            if (metadataFile.exists()) {
                metadataFile.delete()
            }
            if (!tmp.renameTo(metadataFile)) {
                metadataFile.writeText(json.encodeToString(CacheMetadata.serializer(), metadataState))
                tmp.delete()
            }
        } catch (_: IOException) {
            // Best-effort metadata persistence
        }
    }

    @Serializable
    private data class CacheMetadata(
        val activeSource: String = "",
        val weekUrls: Map<Long, List<String>> = emptyMap(),
        val monthUrls: List<String> = emptyList(),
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
        private const val LEGACY_PROCESSED_DIR_NAME = "processed"
        private const val METADATA_FILE_NAME = "metadata.json"
        private const val IMAGE_EXT = ".img"
        private const val LOW_RESOURCE_DOWNLOAD_CONCURRENCY = 4
        private const val STANDARD_DOWNLOAD_CONCURRENCY = 6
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
