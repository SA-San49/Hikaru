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
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import mihon.feature.airingschedule.notification.ScheduleNotifications
import mihon.feature.airingschedule.util.ScheduleTitleMatcher
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.anime.interactor.GetLibraryAnime
import tachiyomi.domain.anime.model.toSAnime
import tachiyomi.domain.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.episode.model.Episode
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Learns real episode upload delays per source by comparing official air times against:
 * 1. Library anime belonging to the user's favorite (or pinned) sources — checks both local DB
 *    episode timestamps and live source episode lists.
 * 2. The Latest Updates page of each target source (when supported).
 *
 * All matched observations are persisted in [SourceFeedSyncStore]'s 7-day rolling journal,
 * preserving first-seen timestamps for sources that omit `date_upload`.
 */
class ScheduleRefreshWorker(
    private val context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withIOContext {
        try {
            val schedulePrefs = Injekt.get<SchedulePreferences>()
            val forceSync = inputData.getBoolean(INPUT_FORCE_SYNC, false)
            if (!forceSync && !schedulePrefs.uploadDelayEnabled().get()) {
                return@withIOContext Result.success()
            }

            val favoriteSourceIds = schedulePrefs.favoriteSourceIds().get()
            val pinnedSourceIds = Injekt.get<SourcePreferences>().pinnedSources().get()
            val targetSourceIds = favoriteSourceIds.ifEmpty { pinnedSourceIds }
            if (targetSourceIds.isEmpty()) {
                schedulePrefs.sourceFeedSyncStatus().set("Select favorite sources or pin sources in Browse")
                return@withIOContext Result.success()
            }

            val recentEntries = fetchRecentEntries(schedulePrefs)
            val result = collectSourceObservations(recentEntries, targetSourceIds)
            val store = SourceFeedSyncStore(context)
            store.append(result.observations)

            val recentObservations = store.readRecent()
            val intervalMinutes = schedulePrefs.uploadDelayRefreshInterval().get().minutes
            val delayChanged = Injekt.get<UploadDelayTracker>().recordFeedObservations(
                recentObservations,
                intervalMinutes,
            )
            if (delayChanged) {
                runCatching { ScheduleNotifications.rearmAll(context) }
            }

            val nowMillis = System.currentTimeMillis()
            schedulePrefs.lastDelayCheckTime().set(nowMillis / 1000L)
            schedulePrefs.lastSourceFeedSyncTime().set(nowMillis)
            val unavailableSuffix = if (result.failedSources > 0) {
                " • ${result.failedSources} unavailable"
            } else {
                ""
            }
            schedulePrefs.sourceFeedSyncStatus().set(
                "${result.sourcesChecked}/${targetSourceIds.size} source(s) checked, " +
                    "${recentObservations.size} sample(s) in 7-day journal$unavailableSuffix",
            )
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    private suspend fun fetchRecentEntries(
        schedulePrefs: SchedulePreferences,
    ): List<AiringScheduleEntry> {
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        val nowEpoch = now.toEpochSecond()
        val windowStart = now.minusDays(LOOKBACK_DAYS).toEpochSecond()

        val liveEntries = runCatching {
            AiringScheduleRepository().getWeeklySchedule(
                weekStart = windowStart,
                weekEnd = nowEpoch,
                includeAdult = schedulePrefs.showAdultContent().get(),
                titleLanguage = schedulePrefs.titleLanguage().get(),
                primarySource = schedulePrefs.primarySource().get(),
            )
        }.getOrDefault(emptyList())

        val cachedEntries = ScheduleDataRefreshWorker.readCache(context)?.entries.orEmpty()
        val combined = (liveEntries + cachedEntries)
            .distinctBy { "${it.mediaId}:${it.episode}" }
        return combined.filter { it.airingAt in windowStart..nowEpoch }
    }

    private suspend fun collectSourceObservations(
        airedEntries: List<AiringScheduleEntry>,
        sourceIds: Set<String>,
    ): FeedObservationResult {
        if (airedEntries.isEmpty()) return FeedObservationResult(emptyList(), 0, 0)

        val sourceManager = Injekt.get<SourceManager>()
        val getLibraryAnime = Injekt.get<GetLibraryAnime>()
        val getEpisodesByAnimeId = Injekt.get<GetEpisodesByAnimeId>()

        val nowEpoch = System.currentTimeMillis() / 1000L
        val libraryBySource = runCatching { getLibraryAnime.await() }
            .getOrDefault(emptyList())
            .groupBy { it.anime.source.toString() }

        val candidateTitlesByEntry = airedEntries.associateWith {
            ScheduleTitleMatcher.candidateTitlesFromEntry(it)
        }

        val observations = mutableListOf<SourceFeedObservation>()
        var sourceCalls = 0
        var sourcesChecked = 0
        var failedSources = 0

        for (sourceId in sourceIds) {
            if (sourceCalls++ >= MAX_SOURCE_CALLS_PER_RUN) break
            val source = sourceManager.get(sourceId.toLongOrNull() ?: continue) as? AnimeCatalogueSource
                ?: continue

            var sourceSucceeded = false
            var sourceFailed = false

            // Path A: Check library anime belonging to this source (works even when supportsLatest == false)
            val sourceLibrary = libraryBySource[sourceId].orEmpty()
            val matchedLibrary = sourceLibrary.mapNotNull { item ->
                val titles = listOf(item.anime.title, item.anime.ogTitle).distinct()
                val matchedEntries = airedEntries.filter { entry ->
                    val candidates = candidateTitlesByEntry[entry].orEmpty()
                    titles.any { title -> ScheduleTitleMatcher.matchesAny(title, candidates) }
                }
                if (matchedEntries.isEmpty()) null else item to matchedEntries
            }.take(MAX_LIBRARY_ANIME_PER_SOURCE)

            for ((libItem, matchedEntries) in matchedLibrary) {
                val dbEpisodes = runCatching { getEpisodesByAnimeId.await(libItem.anime.id) }
                    .getOrDefault(emptyList())
                val dbByUrl = dbEpisodes.associateBy { it.url }

                // Check already-fetched DB episodes first (zero network cost)
                for (dbEp in dbEpisodes) {
                    val entry = matchedEntries.firstOrNull {
                        episodeMatches(it.episode, dbEp.episodeNumber.toFloat())
                    } ?: continue
                    val uploadAt = resolveUploadTimestamp(
                        dateUploadMillis = dbEp.dateUpload,
                        dateFetchMillis = dbEp.dateFetch,
                        officialAirAt = entry.airingAt,
                        fallbackEpoch = null,
                    ) ?: continue
                    observations += SourceFeedObservation(
                        eventId = "$sourceId|${libItem.anime.url}|${dbEp.url}",
                        sourceId = sourceId,
                        episodeId = dbEp.url,
                        episodeNumber = dbEp.episodeNumber.toFloat(),
                        officialAirAt = entry.airingAt,
                        sourceUploadAt = uploadAt,
                    )
                    sourceSucceeded = true
                }

                // Also fetch live episode list to catch newly uploaded episodes
                val liveEpResult = runCatching { source.getEpisodeList(libItem.anime.toSAnime()) }
                if (liveEpResult.isSuccess) {
                    sourceSucceeded = true
                    for (episode in liveEpResult.getOrDefault(emptyList())) {
                        val entry = matchedEntries.firstOrNull {
                            episodeMatches(it.episode, episode.episode_number)
                        } ?: continue
                        val dbEp: Episode? = dbByUrl[episode.url]
                        val uploadAt = resolveUploadTimestamp(
                            dateUploadMillis = episode.date_upload,
                            dateFetchMillis = dbEp?.dateFetch ?: 0L,
                            officialAirAt = entry.airingAt,
                            fallbackEpoch = nowEpoch,
                        ) ?: continue
                        observations += SourceFeedObservation(
                            eventId = "$sourceId|${libItem.anime.url}|${episode.url}",
                            sourceId = sourceId,
                            episodeId = episode.url,
                            episodeNumber = episode.episode_number,
                            officialAirAt = entry.airingAt,
                            sourceUploadAt = uploadAt,
                        )
                    }
                } else {
                    sourceFailed = true
                }
            }

            // Path B: Check Latest Updates feed when the source supports it
            if (source.supportsLatest) {
                val latestResult = runCatching {
                    source.getLatestUpdates(1).animes.take(MAX_LATEST_ANIME_PER_SOURCE)
                }
                if (latestResult.isSuccess) {
                    sourceSucceeded = true
                    val latestAnime = latestResult.getOrDefault(emptyList())
                    val matchingLatest = latestAnime.mapNotNull { anime ->
                        val matchedEntries = airedEntries.filter { entry ->
                            val candidates = candidateTitlesByEntry[entry].orEmpty()
                            ScheduleTitleMatcher.matchesAny(anime.title, candidates)
                        }
                        if (matchedEntries.isEmpty()) null else anime to matchedEntries
                    }.take(MAX_MATCHING_ANIME_PER_SOURCE)

                    for ((anime, matchedEntries) in matchingLatest) {
                        val episodes = runCatching { source.getEpisodeList(anime) }
                            .getOrNull()
                            .orEmpty()
                        for (episode in episodes) {
                            val entry = matchedEntries.firstOrNull {
                                episodeMatches(it.episode, episode.episode_number)
                            } ?: continue
                            val uploadAt = resolveUploadTimestamp(
                                dateUploadMillis = episode.date_upload,
                                dateFetchMillis = 0L,
                                officialAirAt = entry.airingAt,
                                fallbackEpoch = nowEpoch,
                            ) ?: continue
                            observations += SourceFeedObservation(
                                eventId = "$sourceId|${anime.url}|${episode.url}",
                                sourceId = sourceId,
                                episodeId = episode.url,
                                episodeNumber = episode.episode_number,
                                officialAirAt = entry.airingAt,
                                sourceUploadAt = uploadAt,
                            )
                        }
                    }
                } else {
                    sourceFailed = true
                }
            }

            if (sourceSucceeded) {
                sourcesChecked++
            } else if (sourceFailed) {
                failedSources++
            } else {
                // Source had no matching library anime and doesn't support Latest; still inspected.
                sourcesChecked++
            }
        }

        return FeedObservationResult(observations, sourcesChecked, failedSources)
    }

    private fun episodeMatches(scheduleEpisode: Int, sourceEpisodeNumber: Float): Boolean {
        if (sourceEpisodeNumber < 0f) return false
        return abs(sourceEpisodeNumber - scheduleEpisode.toFloat()) < 0.01f
    }

    private fun resolveUploadTimestamp(
        dateUploadMillis: Long,
        dateFetchMillis: Long,
        officialAirAt: Long,
        fallbackEpoch: Long?,
    ): Long? {
        if (dateUploadMillis > 0L) {
            val uploadEpoch = dateUploadMillis / 1000L
            val delay = (uploadEpoch - officialAirAt) / 60L
            if (delay in MIN_DELAY_MINUTES..MAX_DELAY_MINUTES) return uploadEpoch
        }
        if (dateFetchMillis > 0L) {
            val fetchEpoch = dateFetchMillis / 1000L
            val delay = (fetchEpoch - officialAirAt) / 60L
            if (delay in MIN_DELAY_MINUTES..MAX_DELAY_MINUTES) return fetchEpoch
        }
        if (fallbackEpoch != null) {
            val delay = (fallbackEpoch - officialAirAt) / 60L
            if (delay in MIN_DELAY_MINUTES..MAX_DELAY_MINUTES) return fallbackEpoch
        }
        return null
    }

    private data class FeedObservationResult(
        val observations: List<SourceFeedObservation>,
        val sourcesChecked: Int,
        val failedSources: Int,
    )

    companion object {
        private const val WORK_NAME = "ScheduleRefreshWorker"
                private const val IMMEDIATE_WORK_NAME = "ScheduleRefreshWorker.immediate"
        private const val INPUT_FORCE_SYNC = "force_sync"
        private const val LOOKBACK_DAYS = 7L
        private const val MAX_SOURCE_CALLS_PER_RUN = 12
        private const val MAX_LIBRARY_ANIME_PER_SOURCE = 8
        private const val MAX_LATEST_ANIME_PER_SOURCE = 50
        private const val MAX_MATCHING_ANIME_PER_SOURCE = 6
        private const val MIN_DELAY_MINUTES = -60L
        private const val MAX_DELAY_MINUTES = 24L * 60L

        fun schedule(
            context: Context,
            interval: SchedulePreferences.UploadDelayInterval,
            replaceExisting: Boolean = false,
        ) {
            val wm = WorkManager.getInstance(context)
            val minutes = interval.minutes
            if (
                interval == SchedulePreferences.UploadDelayInterval.NEVER ||
                interval == SchedulePreferences.UploadDelayInterval.CUSTOM ||
                minutes <= 0L
            ) {
                wm.cancelUniqueWork(WORK_NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<ScheduleRefreshWorker>(minutes, TimeUnit.MINUTES)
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
            val policy = if (replaceExisting) {
                ExistingPeriodicWorkPolicy.UPDATE
            } else {
                ExistingPeriodicWorkPolicy.KEEP
            }
            wm.enqueueUniquePeriodicWork(WORK_NAME, policy, request)
        }

        fun syncNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<ScheduleRefreshWorker>()
                .setInputData(Data.Builder().putBoolean(INPUT_FORCE_SYNC, true).build())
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

        fun ensureScheduled(context: Context) {
            val prefs = Injekt.get<SchedulePreferences>()
            if (prefs.uploadDelayEnabled().get()) {
                schedule(
                    context = context,
                    interval = prefs.uploadDelayRefreshInterval().get(),
                    replaceExisting = false,
                )
            } else {
                cancel(context)
            }
        }

        fun cancel(context: Context) {
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(WORK_NAME)
            wm.cancelUniqueWork(IMMEDIATE_WORK_NAME)
        }
    }
}
