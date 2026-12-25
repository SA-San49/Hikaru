package mihon.feature.airingschedule

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import coil3.ImageLoader
import eu.kanade.tachiyomi.data.coil.PosterResampleExecutor
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.system.DeviceUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import tachiyomi.core.common.storage.CompressedJsonCache
import mihon.feature.airingschedule.notification.ScheduleNotifications
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.time.DayOfWeek
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.TimeUnit

/**
 * Background WorkManager job that refreshes the weekly airing schedule, warms posters in parallel,
 * optionally preloads next week's 7-day schedule in advance, and prunes expired caches.
 */
class ScheduleDataRefreshWorker(
    private val context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val schedulePrefs = Injekt.get<SchedulePreferences>()
        val primarySource = schedulePrefs.primarySource().get()
        try {
            val onlyPreloadNextWeek = inputData.getBoolean(INPUT_ONLY_PRELOAD_NEXT_WEEK, false)
            val forceRefresh = inputData.getBoolean(INPUT_FORCE_REFRESH, false)

            val repository = AiringScheduleRepository()
            val includeAdult = schedulePrefs.showAdultContent().get()
            val titleLanguage = schedulePrefs.titleLanguage().get()
            val zone = ZoneId.systemDefault()
            val now = ZonedDateTime.now(zone)
            val weekStart = now.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                .toLocalDate().atStartOfDay(zone)
            val weekEnd = weekStart.plusDays(DAYS_PER_WEEK)
            val currentWeekStartEpoch = weekStart.toEpochSecond()

            val cacheManager = SchedulePosterCacheManager.shared(context)
            val networkHelper = Injekt.get<NetworkHelper>()
            val executor = PosterResampleExecutor.shared
                ?: PosterResampleExecutor(DeviceUtil.isLowRamDevice(context)).also {
                    PosterResampleExecutor.shared = it
                }

            if (onlyPreloadNextWeek) {
                if (!schedulePrefs.preloadNextWeekSchedule().get()) {
                    clearNextWeekCache(context)
                    return@withContext Result.success()
                }
                preloadNextWeekData(
                    repository = repository,
                    schedulePrefs = schedulePrefs,
                    cacheManager = cacheManager,
                    networkHelper = networkHelper,
                    executor = executor,
                    nextWeekStartEpoch = weekEnd.toEpochSecond(),
                    nextWeekEndEpoch = weekEnd.plusDays(DAYS_PER_WEEK).toEpochSecond(),
                    includeAdult = includeAdult,
                    titleLanguage = titleLanguage,
                    primarySource = primarySource,
                )
                return@withContext Result.success()
            }

            if (!forceRefresh && !schedulePrefs.scheduleAutoRefreshEnabled().get()) {
                return@withContext Result.success()
            }

            cacheManager.invalidateForSourceChange(newSource = primarySource)

            val result = repository.getScheduleWithStatus(
                rangeStart = currentWeekStartEpoch,
                rangeEnd = weekEnd.toEpochSecond(),
                includeAdult = includeAdult,
                titleLanguage = titleLanguage,
                primarySource = primarySource,
            )

            schedulePrefs.recordFetchResult(result)
            val cachedIncludesAdult = includeAdult ||
                result.activeSource == SchedulePreferences.ScheduleSource.ANILIST

            writeCache(
                context = context,
                weekStartEpoch = currentWeekStartEpoch,
                entries = result.entries,
                titleLanguage = titleLanguage,
                primarySource = primarySource,
                includesAdult = cachedIncludesAdult,
            )

            cacheManager.preloadEntries(
                entries = result.entries,
                weekStartEpoch = currentWeekStartEpoch,
                schedulePrefs = schedulePrefs,
                callFactory = networkHelper.client,
                executor = executor,
            )

            val currentMonth = YearMonth.from(now)
            runCatching {
                val monthResult = repository.getMonthlySchedule(
                    yearMonth = currentMonth,
                    includeAdult = includeAdult,
                    titleLanguage = titleLanguage,
                    primarySource = primarySource,
                )
                writeMonthCache(
                    context = context,
                    yearMonth = currentMonth,
                    entries = monthResult.entries,
                    titleLanguage = titleLanguage,
                    primarySource = primarySource,
                    includesAdult = includeAdult || monthResult.activeSource == SchedulePreferences.ScheduleSource.ANILIST,
                )
                cacheManager.registerMonthEntries(monthResult.entries)
            }

            var nextWeekUrls = emptySet<String>()
            if (schedulePrefs.preloadNextWeekSchedule().get()) {
                runCatching {
                    val nextEntries = preloadNextWeekData(
                        repository = repository,
                        schedulePrefs = schedulePrefs,
                        cacheManager = cacheManager,
                        networkHelper = networkHelper,
                        executor = executor,
                        nextWeekStartEpoch = weekEnd.toEpochSecond(),
                        nextWeekEndEpoch = weekEnd.plusDays(DAYS_PER_WEEK).toEpochSecond(),
                        includeAdult = includeAdult,
                        titleLanguage = titleLanguage,
                        primarySource = primarySource,
                    )
                    nextWeekUrls = nextEntries.mapNotNull { it.coverImageUrl.takeIf(String::isNotBlank) }.toSet()
                }
            } else {
                clearNextWeekCache(context)
            }

            val activeUrls = result.entries.mapNotNull { it.coverImageUrl.takeIf(String::isNotBlank) }.toSet()
            cacheManager.purgeEndedWeeks(
                currentWeekStartEpoch = currentWeekStartEpoch,
                activeWeekUrls = activeUrls,
                nextWeekUrls = nextWeekUrls,
            )

            val hasTracked = schedulePrefs.notifySeriesMediaIds().get().isNotEmpty() ||
                schedulePrefs.notifyOnceMediaIds().get().isNotEmpty()
            if (hasTracked) {
                val delayMinutes = ScheduleNotifications.currentDelayMinutes()
                result.entries
                    .filter {
                        ScheduleNotifications.isUpcoming(it, delayMinutes) &&
                            (
                                ScheduleNotifications.matchesSubscribedSeries(it) ||
                                    ScheduleNotifications.matchesSubscribedOnce(it)
                                )
                    }
                    .forEach { entry ->
                        val matchedIds = ScheduleNotifications.matchingSeriesIds(entry) +
                            ScheduleNotifications.matchingOnceIds(entry)
                        matchedIds.forEach { oldId ->
                            ScheduleNotifications.migrateCrossSourceAlarm(context, oldId, entry)
                        }
                        ScheduleNotifications.ensureScheduled(context, entry)
                    }
            }

            schedulePrefs.scheduleLastAutoRefresh().set(System.currentTimeMillis())
            Result.success()
        } catch (e: Exception) {
            schedulePrefs.recordFetchFailure(primarySource, e.message)
            Result.retry()
        }
    }

    private suspend fun preloadNextWeekData(
        repository: AiringScheduleRepository,
        schedulePrefs: SchedulePreferences,
        cacheManager: SchedulePosterCacheManager,
        networkHelper: NetworkHelper,
        executor: PosterResampleExecutor,
        nextWeekStartEpoch: Long,
        nextWeekEndEpoch: Long,
        includeAdult: Boolean,
        titleLanguage: SchedulePreferences.TitleLanguage,
        primarySource: SchedulePreferences.ScheduleSource,
    ): List<AiringScheduleEntry> {
        val nextResult = repository.getScheduleWithStatus(
            rangeStart = nextWeekStartEpoch,
            rangeEnd = nextWeekEndEpoch,
            includeAdult = includeAdult,
            titleLanguage = titleLanguage,
            primarySource = primarySource,
        )
        val cachedIncludesAdult = includeAdult ||
            nextResult.activeSource == SchedulePreferences.ScheduleSource.ANILIST
        writeNextWeekCache(
            context = context,
            weekStartEpoch = nextWeekStartEpoch,
            entries = nextResult.entries,
            titleLanguage = titleLanguage,
            primarySource = primarySource,
            includesAdult = cachedIncludesAdult,
        )
        cacheManager.preloadEntries(
            entries = nextResult.entries,
            weekStartEpoch = nextWeekStartEpoch,
            schedulePrefs = schedulePrefs,
            callFactory = networkHelper.client,
            executor = executor,
        )
        return nextResult.entries
    }

    companion object {
        private const val WORK_NAME = "ScheduleDataRefreshWorker"
        private const val IMMEDIATE_WORK_NAME = "ScheduleDataRefreshWorker.immediate"
        private const val NEXT_WEEK_WORK_NAME = "ScheduleDataRefreshWorker.preloadNextWeek"
        private const val INPUT_FORCE_REFRESH = "force_refresh"
        private const val INPUT_ONLY_PRELOAD_NEXT_WEEK = "only_preload_next_week"
        private const val LEGACY_SCHEDULE_CACHE_GZ = "schedule_cache.json.gz"
        private const val LEGACY_SCHEDULE_CACHE_FILE = "schedule_cache.json"
        private const val LEGACY_NEXT_WEEK_CACHE_GZ = "next_week_schedule_cache.json.gz"
        private const val LEGACY_NEXT_WEEK_CACHE_FILE = "next_week_schedule_cache.json"
        private const val MONTH_CACHE_DIR = "schedule_month_cache"

        private fun currentSource(): SchedulePreferences.ScheduleSource =
            runCatching { Injekt.get<SchedulePreferences>().primarySource().get() }
                .getOrDefault(SchedulePreferences.ScheduleSource.ANILIST)

        private fun sourceKey(source: SchedulePreferences.ScheduleSource): String =
            source.name.lowercase()

        private fun scheduleCacheFile(context: Context, source: SchedulePreferences.ScheduleSource): File =
            File(context.filesDir, "schedule_cache_${sourceKey(source)}.json.gz")

        private fun nextWeekCacheFile(context: Context, source: SchedulePreferences.ScheduleSource): File =
            File(context.filesDir, "next_week_schedule_cache_${sourceKey(source)}.json.gz")

        private fun monthCacheDir(context: Context, source: SchedulePreferences.ScheduleSource): File =
            File(File(context.filesDir, MONTH_CACHE_DIR), sourceKey(source))
        private const val IMMEDIATE_DELAY_MS = 300L
        private const val DAYS_PER_WEEK = 7L
        private const val HOURS_PER_STALE_WINDOW = 12L
        private const val HOURS_PER_DAY = 24L
        private const val SECONDS_PER_HOUR = 3600L
        private const val MILLIS_PER_SECOND = 1000L
        private const val MAX_CACHED_MONTHS = 6
        private val cacheJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }


        fun schedule(
            context: Context,
            frequency: SchedulePreferences.AutoRefreshFrequency,
            replaceExisting: Boolean = false,
        ) {
            val days = frequency.toDays()
            val request = PeriodicWorkRequestBuilder<ScheduleDataRefreshWorker>(days, TimeUnit.DAYS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
                .build()
            val policy = if (replaceExisting) {
                ExistingPeriodicWorkPolicy.UPDATE
            } else {
                ExistingPeriodicWorkPolicy.KEEP
            }
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, policy, request)
        }

        fun enqueueImmediate(context: Context) {
            val request = OneTimeWorkRequestBuilder<ScheduleDataRefreshWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS,
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork("ScheduleDataRefreshImmediate", ExistingWorkPolicy.REPLACE, request)
        }

        fun ensureScheduled(context: Context) {
            val prefs = Injekt.get<SchedulePreferences>()
            if (prefs.scheduleAutoRefreshEnabled().get()) {
                schedule(
                    context = context,
                    frequency = prefs.scheduleAutoRefreshFrequency().get(),
                    replaceExisting = false,
                )
            } else {
                cancel(context)
            }
        }

        fun refreshNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<ScheduleDataRefreshWorker>()
                .setInputData(Data.Builder().putBoolean(INPUT_FORCE_REFRESH, true).build())
                .setInitialDelay(IMMEDIATE_DELAY_MS, TimeUnit.MILLISECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        fun preloadNextWeekNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<ScheduleDataRefreshWorker>()
                .setInputData(Data.Builder().putBoolean(INPUT_ONLY_PRELOAD_NEXT_WEEK, true).build())
                .setInitialDelay(IMMEDIATE_DELAY_MS, TimeUnit.MILLISECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                NEXT_WEEK_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }

        suspend fun readCache(
            context: Context,
            source: SchedulePreferences.ScheduleSource = currentSource(),
        ): ScheduleCacheData? = withContext(Dispatchers.IO) {
            readScheduleEnvelope(
                file = scheduleCacheFile(context, source),
                legacyGzFile = File(context.filesDir, LEGACY_SCHEDULE_CACHE_GZ),
                legacyJsonFile = File(context.filesDir, LEGACY_SCHEDULE_CACHE_FILE),
                expectedSource = source,
            )
        }

        suspend fun writeCache(
            context: Context,
            weekStartEpoch: Long,
            entries: List<AiringScheduleEntry>,
            titleLanguage: SchedulePreferences.TitleLanguage,
            primarySource: SchedulePreferences.ScheduleSource,
            includesAdult: Boolean = true,
        ) = withContext(Dispatchers.IO) {
            if (entries.isEmpty()) return@withContext
            try {
                val cacheData = ScheduleCacheData(
                    cacheVersion = ScheduleCacheData.CURRENT_VERSION,
                    fetchedAt = System.currentTimeMillis(),
                    weekStartEpoch = weekStartEpoch,
                    entries = entries,
                    titleLanguage = titleLanguage.name,
                    primarySource = primarySource.name,
                    includesAdult = includesAdult,
                )
                CompressedJsonCache.writeGzip(
                    targetFile = scheduleCacheFile(context, primarySource),
                    serializer = ScheduleCacheData.serializer(),
                    value = cacheData,
                    json = cacheJson,
                )
                File(context.filesDir, LEGACY_SCHEDULE_CACHE_FILE).delete()
                syncLibraryNextUpdate(entries)
            } catch (_: Exception) {
                // Best-effort cache write
            }
        }

        suspend fun readNextWeekCache(
            context: Context,
            source: SchedulePreferences.ScheduleSource = currentSource(),
        ): ScheduleCacheData? = withContext(Dispatchers.IO) {
            readScheduleEnvelope(
                file = nextWeekCacheFile(context, source),
                legacyGzFile = File(context.filesDir, LEGACY_NEXT_WEEK_CACHE_GZ),
                legacyJsonFile = File(context.filesDir, LEGACY_NEXT_WEEK_CACHE_FILE),
                expectedSource = source,
            )
        }

        suspend fun writeNextWeekCache(
            context: Context,
            weekStartEpoch: Long,
            entries: List<AiringScheduleEntry>,
            titleLanguage: SchedulePreferences.TitleLanguage,
            primarySource: SchedulePreferences.ScheduleSource,
            includesAdult: Boolean = true,
        ) = withContext(Dispatchers.IO) {
            if (entries.isEmpty()) return@withContext
            try {
                val cacheData = ScheduleCacheData(
                    cacheVersion = ScheduleCacheData.CURRENT_VERSION,
                    fetchedAt = System.currentTimeMillis(),
                    weekStartEpoch = weekStartEpoch,
                    entries = entries,
                    titleLanguage = titleLanguage.name,
                    primarySource = primarySource.name,
                    includesAdult = includesAdult,
                )
                CompressedJsonCache.writeGzip(
                    targetFile = nextWeekCacheFile(context, primarySource),
                    serializer = ScheduleCacheData.serializer(),
                    value = cacheData,
                    json = cacheJson,
                )
                File(context.filesDir, LEGACY_NEXT_WEEK_CACHE_FILE).delete()
            } catch (_: Exception) {
                // Best-effort next-week cache write
            }
        }

        private fun readScheduleEnvelope(
            file: File,
            legacyGzFile: File,
            legacyJsonFile: File,
            expectedSource: SchedulePreferences.ScheduleSource,
        ): ScheduleCacheData? {
            val gz = CompressedJsonCache.readGzip(file, ScheduleCacheData.serializer(), cacheJson)
            if (gz != null) {
                return gz.takeIf {
                    it.cacheVersion == ScheduleCacheData.CURRENT_VERSION &&
                        it.primarySource == expectedSource.name
                }
            }
            // Migrate legacy shared cache file only into its own matching source slot.
            for (legacyFile in listOf(legacyGzFile, legacyJsonFile)) {
                val legacy = CompressedJsonCache.readGzip(legacyFile, ScheduleCacheData.serializer(), cacheJson)
                    ?: continue
                val valid = legacy.takeIf { it.cacheVersion == ScheduleCacheData.CURRENT_VERSION }
                if (valid != null && valid.primarySource == expectedSource.name) {
                    runCatching {
                        CompressedJsonCache.writeGzip(file, ScheduleCacheData.serializer(), valid, cacheJson)
                    }
                    legacyFile.delete()
                    return valid
                }
            }
            return null
        }

        suspend fun promoteNextWeekCacheIfMatching(
            context: Context,
            currentWeekStartEpoch: Long,
            titleLanguage: SchedulePreferences.TitleLanguage,
            primarySource: SchedulePreferences.ScheduleSource,
            includeAdult: Boolean,
        ): ScheduleCacheData? = withContext(Dispatchers.IO) {
            val nextFile = nextWeekCacheFile(context, primarySource)
            val nextCache = readNextWeekCache(context, primarySource) ?: return@withContext null
            if (nextCache.weekStartEpoch < currentWeekStartEpoch) {
                nextFile.delete()
                return@withContext null
            }
            if (nextCache.weekStartEpoch != currentWeekStartEpoch) {
                return@withContext null
            }
            val matchesMeta = nextCache.titleLanguage == titleLanguage.name &&
                nextCache.primarySource == primarySource.name
            val adultOk = !includeAdult || nextCache.includesAdult
            val matchesPrefs = nextCache.entries.isNotEmpty() && matchesMeta && adultOk
            if (!matchesPrefs) {
                nextFile.delete()
                return@withContext null
            }
            writeCache(
                context = context,
                weekStartEpoch = nextCache.weekStartEpoch,
                entries = nextCache.entries,
                titleLanguage = titleLanguage,
                primarySource = primarySource,
                includesAdult = nextCache.includesAdult,
            )
            nextFile.delete()
            nextCache
        }

        fun isNextWeekCacheReady(
            cache: ScheduleCacheData?,
            nextWeekStartEpoch: Long,
            titleLanguage: SchedulePreferences.TitleLanguage,
            primarySource: SchedulePreferences.ScheduleSource,
            includeAdult: Boolean,
            frequency: SchedulePreferences.AutoRefreshFrequency,
        ): Boolean {
            if (cache == null || cache.entries.isEmpty()) return false
            if (cache.weekStartEpoch != nextWeekStartEpoch) return false
            if (cache.primarySource != primarySource.name) return false
            if (cache.titleLanguage != titleLanguage.name) return false
            if (includeAdult && !cache.includesAdult) return false
            return isCacheFresh(cache, frequency)
        }

        fun clearNextWeekCache(context: Context, imageLoader: ImageLoader? = null) {
            WorkManager.getInstance(context).cancelUniqueWork(NEXT_WEEK_WORK_NAME)
            SchedulePreferences.ScheduleSource.entries.forEach { src ->
                nextWeekCacheFile(context, src).delete()
            }
            File(context.filesDir, LEGACY_NEXT_WEEK_CACHE_GZ).delete()
            File(context.filesDir, LEGACY_NEXT_WEEK_CACHE_FILE).delete()
            val zone = ZoneId.systemDefault()
            val weekStart = ZonedDateTime.now(zone)
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                .toLocalDate()
                .atStartOfDay(zone)
                .toEpochSecond()
            SchedulePosterCacheManager.shared(context).purgeFutureWeeks(
                currentWeekStartEpoch = weekStart,
                imageLoader = imageLoader,
            )
        }

        fun clearAllScheduleDataCaches(context: Context) {
            SchedulePreferences.ScheduleSource.entries.forEach { src ->
                scheduleCacheFile(context, src).delete()
                nextWeekCacheFile(context, src).delete()
            }
            File(context.filesDir, LEGACY_SCHEDULE_CACHE_GZ).delete()
            File(context.filesDir, LEGACY_SCHEDULE_CACHE_FILE).delete()
            File(context.filesDir, LEGACY_NEXT_WEEK_CACHE_GZ).delete()
            File(context.filesDir, LEGACY_NEXT_WEEK_CACHE_FILE).delete()
            File(context.filesDir, MONTH_CACHE_DIR).deleteRecursively()
        }

        suspend fun readMonthCache(
            context: Context,
            yearMonth: YearMonth,
            source: SchedulePreferences.ScheduleSource = currentSource(),
        ): ScheduleMonthCacheData? = withContext(Dispatchers.IO) {
            val dir = monthCacheDir(context, source)
            val gzFile = File(dir, "$yearMonth.json.gz")
            val gz = CompressedJsonCache.readGzip(gzFile, ScheduleMonthCacheData.serializer(), cacheJson)
            if (gz != null) {
                return@withContext gz.takeIf {
                    it.cacheVersion == ScheduleCacheData.CURRENT_VERSION &&
                        it.primarySource == source.name
                }
            }
            val legacyRoot = File(context.filesDir, MONTH_CACHE_DIR)
            for (legacyFile in listOf(File(legacyRoot, "$yearMonth.json.gz"), File(legacyRoot, "$yearMonth.json"))) {
                val legacy = CompressedJsonCache.readGzip(legacyFile, ScheduleMonthCacheData.serializer(), cacheJson)
                    ?: continue
                val valid = legacy.takeIf { it.cacheVersion == ScheduleCacheData.CURRENT_VERSION }
                if (valid != null && valid.primarySource == source.name) {
                    runCatching {
                        CompressedJsonCache.writeGzip(gzFile, ScheduleMonthCacheData.serializer(), valid, cacheJson)
                    }
                    legacyFile.delete()
                    return@withContext valid
                }
            }
            null
        }

        suspend fun writeMonthCache(
            context: Context,
            yearMonth: YearMonth,
            entries: List<AiringScheduleEntry>,
            titleLanguage: SchedulePreferences.TitleLanguage,
            primarySource: SchedulePreferences.ScheduleSource,
            includesAdult: Boolean = true,
        ) = withContext(Dispatchers.IO) {
            if (entries.isEmpty()) return@withContext
            try {
                val cacheData = ScheduleMonthCacheData(
                    cacheVersion = ScheduleCacheData.CURRENT_VERSION,
                    yearMonth = yearMonth.toString(),
                    fetchedAt = System.currentTimeMillis(),
                    entries = entries,
                    titleLanguage = titleLanguage.name,
                    primarySource = primarySource.name,
                    includesAdult = includesAdult,
                )
                val dir = monthCacheDir(context, primarySource)
                val file = File(dir, "$yearMonth.json.gz")
                CompressedJsonCache.writeGzip(
                    targetFile = file,
                    serializer = ScheduleMonthCacheData.serializer(),
                    value = cacheData,
                    json = cacheJson,
                )
                File(dir, "$yearMonth.json").delete()
                pruneOldMonthCaches(file.parentFile)
            } catch (_: Exception) {
                // Best-effort monthly cache write
            }
        }

        private fun pruneOldMonthCaches(dir: File?) {
            val files = dir?.listFiles()?.filter {
                it.name.endsWith(".json.gz") || it.name.endsWith(".json")
            } ?: return
            if (files.size <= MAX_CACHED_MONTHS) return
            files.sortedByDescending { it.lastModified() }
                .drop(MAX_CACHED_MONTHS)
                .forEach { it.delete() }
        }

        suspend fun syncLibraryNextUpdate(entries: List<AiringScheduleEntry>) = withContext(Dispatchers.IO) {
            if (entries.isEmpty()) return@withContext
            runCatching {
                val getLibraryAnime = Injekt.get<tachiyomi.domain.anime.interactor.GetLibraryAnime>()
                val animeRepository = Injekt.get<tachiyomi.domain.anime.repository.AnimeRepository>()
                val libraryAnime = getLibraryAnime.await()
                if (libraryAnime.isEmpty()) return@withContext

                val nowEpoch = System.currentTimeMillis() / MILLIS_PER_SECOND
                val upcomingEntries = entries.filter { it.airingAt >= nowEpoch }

                val updates = mutableListOf<tachiyomi.domain.anime.model.AnimeUpdate>()
                for (item in libraryAnime) {
                    val animeTitle = item.anime.title
                    if (item.anime.status == eu.kanade.tachiyomi.animesource.model.SAnime.COMPLETED.toLong()) {
                        if (item.anime.nextUpdate > 0L) {
                            updates.add(
                                tachiyomi.domain.anime.model.AnimeUpdate(
                                    id = item.anime.id,
                                    nextUpdate = 0L,
                                ),
                            )
                        }
                        continue
                    }

                    val matchedEntry = upcomingEntries
                        .filter { entry ->
                            mihon.feature.airingschedule.util.ScheduleTitleMatcher.matchesAny(
                                animeTitle,
                                mihon.feature.airingschedule.util.ScheduleTitleMatcher.candidateTitlesFromEntry(entry),
                            )
                        }
                        .minByOrNull { it.airingAt }

                    if (matchedEntry != null) {
                        val nextUpdateMillis = matchedEntry.airingAt * MILLIS_PER_SECOND
                        if (item.anime.nextUpdate != nextUpdateMillis) {
                            updates.add(
                                tachiyomi.domain.anime.model.AnimeUpdate(
                                    id = item.anime.id,
                                    nextUpdate = nextUpdateMillis,
                                ),
                            )
                        }
                    } else {
                        val staleCutoffMillis =
                            (nowEpoch - SECONDS_PER_HOUR * HOURS_PER_DAY * DAYS_PER_WEEK) * MILLIS_PER_SECOND
                        if (item.anime.nextUpdate in 1 until staleCutoffMillis) {
                            updates.add(
                                tachiyomi.domain.anime.model.AnimeUpdate(
                                    id = item.anime.id,
                                    nextUpdate = 0L,
                                ),
                            )
                        }
                    }
                }

                if (updates.isNotEmpty()) {
                    animeRepository.updateAll(updates)
                }
            }
        }

        fun isCacheFresh(cacheData: ScheduleCacheData, frequency: SchedulePreferences.AutoRefreshFrequency): Boolean {
            val maxAge = frequency.toDays() * HOURS_PER_DAY * SECONDS_PER_HOUR * MILLIS_PER_SECOND
            val age = System.currentTimeMillis() - cacheData.fetchedAt
            return age < maxAge
        }

        fun isMonthCacheFresh(
            cacheData: ScheduleMonthCacheData,
            frequency: SchedulePreferences.AutoRefreshFrequency,
            autoRefreshEnabled: Boolean,
        ): Boolean {
            val maxAge = if (autoRefreshEnabled) {
                frequency.toDays() * HOURS_PER_DAY * SECONDS_PER_HOUR * MILLIS_PER_SECOND
            } else {
                TimeUnit.HOURS.toMillis(HOURS_PER_STALE_WINDOW)
            }
            return (System.currentTimeMillis() - cacheData.fetchedAt) < maxAge
        }

        private fun SchedulePreferences.AutoRefreshFrequency.toDays(): Long = when (this) {
            SchedulePreferences.AutoRefreshFrequency.EVERY_1_DAY -> 1L
            SchedulePreferences.AutoRefreshFrequency.EVERY_2_DAYS -> 2L
            SchedulePreferences.AutoRefreshFrequency.EVERY_3_DAYS -> 3L
            SchedulePreferences.AutoRefreshFrequency.EVERY_4_DAYS -> 4L
            SchedulePreferences.AutoRefreshFrequency.EVERY_5_DAYS -> 5L
            SchedulePreferences.AutoRefreshFrequency.EVERY_6_DAYS -> 6L
            SchedulePreferences.AutoRefreshFrequency.EVERY_7_DAYS -> 7L
        }
    }
}

@Serializable
data class ScheduleCacheData(
    val cacheVersion: Int? = null,
    val fetchedAt: Long,
    val weekStartEpoch: Long,
    val entries: List<AiringScheduleEntry>,
    val titleLanguage: String? = null,
    val primarySource: String? = null,
    val includesAdult: Boolean = true,
) {
    companion object {
        const val CURRENT_VERSION = 7
    }
}

@Serializable
data class ScheduleMonthCacheData(
    val cacheVersion: Int? = null,
    val yearMonth: String,
    val fetchedAt: Long,
    val entries: List<AiringScheduleEntry>,
    val titleLanguage: String? = null,
    val primarySource: String? = null,
    val includesAdult: Boolean = true,
)
