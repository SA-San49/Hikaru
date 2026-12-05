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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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
 * Periodic WorkManager job that automatically refreshes the weekly airing schedule
 * from the selected primary schedule source and caches it locally. Frequency is configurable by
 * the user (1–7 days). Disabled by default.
 */
class ScheduleDataRefreshWorker(
    private val context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val schedulePrefs = Injekt.get<SchedulePreferences>()
        val primarySource = schedulePrefs.primarySource().get()
        try {
            val forceRefresh = inputData.getBoolean(INPUT_FORCE_REFRESH, false)
            if (!forceRefresh && !schedulePrefs.scheduleAutoRefreshEnabled().get()) {
                return@withContext Result.success()
            }

            val repository = AiringScheduleRepository()
            val includeAdult = schedulePrefs.showAdultContent().get()
            val titleLanguage = schedulePrefs.titleLanguage().get()

            val zone = ZoneId.systemDefault()
            val now = ZonedDateTime.now(zone)
            val weekStart = now.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                .toLocalDate().atStartOfDay(zone)
            val weekEnd = weekStart.plusDays(7)

            val result = repository.getScheduleWithStatus(
                rangeStart = weekStart.toEpochSecond(),
                rangeEnd = weekEnd.toEpochSecond(),
                includeAdult = includeAdult,
                titleLanguage = titleLanguage,
                primarySource = primarySource,
            )

            schedulePrefs.recordFetchResult(result)

            writeCache(
                context = context,
                weekStartEpoch = weekStart.toEpochSecond(),
                entries = result.entries,
                titleLanguage = titleLanguage,
                primarySource = primarySource,
                includesAdult = includeAdult || result.activeSource == SchedulePreferences.ScheduleSource.ANILIST,
            )

            // Also keep the current month's calendar disk cache warm so Monthly Calendar opens instantly.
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
            }

            val seriesIds = schedulePrefs.notifySeriesMediaIds().get()
            if (seriesIds.isNotEmpty()) {
                val delayMinutes = ScheduleNotifications.currentDelayMinutes()
                result.entries
                    .filter { it.mediaId.toString() in seriesIds && ScheduleNotifications.isUpcoming(it, delayMinutes) }
                    .forEach { ScheduleNotifications.ensureScheduled(context, it) }
            }

            schedulePrefs.scheduleLastAutoRefresh().set(System.currentTimeMillis())
            Result.success()
        } catch (e: Exception) {
            schedulePrefs.recordFetchFailure(primarySource, e.message)
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "ScheduleDataRefreshWorker"
        private const val IMMEDIATE_WORK_NAME = "ScheduleDataRefreshWorker.immediate"
        private const val INPUT_FORCE_REFRESH = "force_refresh"
        private val cacheJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        private fun Context.cacheFile() = File(filesDir, "schedule_cache.json")

        private fun Context.monthCacheFile(yearMonth: YearMonth): File {
            val dir = File(filesDir, "schedule_month_cache")
            return File(dir, "${yearMonth}.json")
        }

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
                .setInitialDelay(300, TimeUnit.MILLISECONDS)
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

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }

        suspend fun readCache(context: Context): ScheduleCacheData? = withContext(Dispatchers.IO) {
            try {
                val file = context.cacheFile()
                if (!file.exists()) return@withContext null
                val cache = cacheJson.decodeFromString(ScheduleCacheData.serializer(), file.readText())
                cache.takeIf { it.cacheVersion == ScheduleCacheData.CURRENT_VERSION }
            } catch (_: Exception) {
                null
            }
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
                val file = context.cacheFile()
                file.parentFile?.mkdirs()
                file.writeText(cacheJson.encodeToString(ScheduleCacheData.serializer(), cacheData))
                syncLibraryNextUpdate(entries)
            } catch (_: Exception) {
                // Best-effort cache write
            }
        }

        suspend fun readMonthCache(
            context: Context,
            yearMonth: YearMonth,
        ): ScheduleMonthCacheData? = withContext(Dispatchers.IO) {
            try {
                val file = context.monthCacheFile(yearMonth)
                if (!file.exists()) return@withContext null
                val cache = cacheJson.decodeFromString(ScheduleMonthCacheData.serializer(), file.readText())
                cache.takeIf { it.cacheVersion == ScheduleCacheData.CURRENT_VERSION }
            } catch (_: Exception) {
                null
            }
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
                val file = context.monthCacheFile(yearMonth)
                file.parentFile?.mkdirs()
                file.writeText(cacheJson.encodeToString(ScheduleMonthCacheData.serializer(), cacheData))
                pruneOldMonthCaches(file.parentFile)
            } catch (_: Exception) {
                // Best-effort monthly cache write
            }
        }

        private fun pruneOldMonthCaches(dir: File?) {
            val files = dir?.listFiles()?.filter { it.name.endsWith(".json") } ?: return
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

                val nowEpoch = System.currentTimeMillis() / 1000L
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
                        val nextUpdateMillis = matchedEntry.airingAt * 1000L
                        if (item.anime.nextUpdate != nextUpdateMillis) {
                            updates.add(
                                tachiyomi.domain.anime.model.AnimeUpdate(
                                    id = item.anime.id,
                                    nextUpdate = nextUpdateMillis,
                                ),
                            )
                        }
                    } else if (item.anime.nextUpdate in 1 until ((nowEpoch - 86400L * 7) * 1000L)) {
                        updates.add(
                            tachiyomi.domain.anime.model.AnimeUpdate(
                                id = item.anime.id,
                                nextUpdate = 0L,
                            ),
                        )
                    }
                }

                if (updates.isNotEmpty()) {
                    animeRepository.updateAll(updates)
                }
            }
        }

        fun isCacheFresh(cacheData: ScheduleCacheData, frequency: SchedulePreferences.AutoRefreshFrequency): Boolean {
            val maxAge = frequency.toDays() * 24L * 60L * 60L * 1000L
            val age = System.currentTimeMillis() - cacheData.fetchedAt
            return age < maxAge
        }

        fun isMonthCacheFresh(
            cacheData: ScheduleMonthCacheData,
            frequency: SchedulePreferences.AutoRefreshFrequency,
            autoRefreshEnabled: Boolean,
        ): Boolean {
            val maxAge = if (autoRefreshEnabled) {
                frequency.toDays() * 24L * 60L * 60L * 1000L
            } else {
                TimeUnit.HOURS.toMillis(12)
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

        private const val MAX_CACHED_MONTHS = 6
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
        const val CURRENT_VERSION = 6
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
