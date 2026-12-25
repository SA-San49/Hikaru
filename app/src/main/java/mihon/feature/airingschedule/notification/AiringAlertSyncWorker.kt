package mihon.feature.airingschedule.notification

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import mihon.feature.airingschedule.LiveChartAniListIdMap
import mihon.feature.airingschedule.ScheduleDataRefreshWorker
import java.util.concurrent.TimeUnit

/**
 * Keeps "notify every episode" (long-press) subscriptions alive independently of the weekly
 * schedule. For every followed series it asks AniList for the *next* airing episode and arms an
 * alarm for it, and ends the subscription once the show is finished or cancelled.
 *
 * Runs periodically (every [PERIODIC_HOURS] hours while any series is followed), right after an
 * alert fires, on app start and after reboot.
 */
class AiringAlertSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        // Re-register anything AlarmManager may have lost.
        runCatching { ScheduleNotifications.restoreAsync(context) }

        val seriesIds = ScheduleNotifications.seriesMediaIds()
        if (seriesIds.isEmpty()) {
            cancelPeriodic(context)
            return Result.success()
        }

        var failed = false

        val aniListIds = seriesIds.filter { it > 0 }
        if (aniListIds.isNotEmpty()) {
            try {
                val infoById = AniListNextEpisodeLookup().fetch(aniListIds)
                for (mediaId in aniListIds) {
                    // Missing from the response (e.g. temporarily unavailable): keep it, retry later.
                    val info = infoById[mediaId] ?: continue
                    when (AiringAlertPolicy.seriesDecision(info.status, info.nextEpisode?.episode)) {
                        AiringAlertPolicy.SeriesDecision.SCHEDULE -> {
                            ScheduleNotifications.ensureScheduled(context, info.nextEpisode!!)
                        }
                        AiringAlertPolicy.SeriesDecision.END -> {
                            // Let an already-armed final-episode alert fire first; the receiver
                            // (or the next sync) ends the subscription afterwards.
                            if (!ScheduleNotifications.hasPendingAlarm(mediaId)) {
                                ScheduleNotifications.endSeries(context, mediaId)
                            }
                        }
                        AiringAlertPolicy.SeriesDecision.WAIT -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            }
        }

        // LiveChart entries use negative ids; try resolving them to AniList ids via saved title
        // metadata so weekly follow-ups survive forever even if the user never opens the app.
        val localIds = seriesIds.filter { it < 0 }.toSet()
        if (localIds.isNotEmpty()) {
            val lookup = AniListNextEpisodeLookup()
            val cachedEntries = runCatching {
                ScheduleDataRefreshWorker.readCache(context)?.entries.orEmpty()
            }.getOrDefault(emptyList())
            var needsWeeklyRefresh = false
            for (localId in localIds) {
                val meta = ScheduleNotifications.getMeta(localId)
                val cachedMatch = cachedEntries.filter {
                    it.mediaId == localId ||
                        (meta?.titles?.isNotEmpty() == true &&
                            mihon.feature.airingschedule.util.ScheduleTitleMatcher
                                .candidateTitlesFromEntry(it)
                                .any { name ->
                                    mihon.feature.airingschedule.util.ScheduleTitleMatcher.matchesAny(name, meta.titles)
                                })
                }.filter { ScheduleNotifications.isUpcoming(it) }.minByOrNull { it.airingAt }
                if (cachedMatch != null) {
                    ScheduleNotifications.ensureScheduled(context, cachedMatch)
                }

                // Prefer a previously-resolved AniList id, otherwise search by title.
                val resolvedId = meta?.resolvedAniListId?.takeIf { it > 0 }
                val info = runCatching {
                    if (resolvedId != null) {
                        lookup.fetch(listOf(resolvedId))[resolvedId]
                    } else if (!meta?.titles.isNullOrEmpty()) {
                        lookup.resolveByTitle(meta!!.titles)?.also { found ->
                            ScheduleNotifications.updateResolvedAniListId(localId, found.mediaId)
                            if (localId < 0 && found.mediaId > 0) {
                                LiveChartAniListIdMap.put(context, -localId, found.mediaId)
                            }
                        }
                    } else {
                        null
                    }
                }.onFailure { failed = true }.getOrNull()

                if (info != null) {
                    when (AiringAlertPolicy.seriesDecision(info.status, info.nextEpisode?.episode)) {
                        AiringAlertPolicy.SeriesDecision.SCHEDULE -> {
                            val nextEp = info.nextEpisode!!
                            ScheduleNotifications.migrateCrossSourceAlarm(context, localId, nextEp)
                            ScheduleNotifications.ensureScheduled(context, nextEp)
                        }
                        AiringAlertPolicy.SeriesDecision.END -> {
                            if (!ScheduleNotifications.hasPendingAlarm(localId) &&
                                !ScheduleNotifications.hasPendingAlarm(info.mediaId)
                            ) {
                                ScheduleNotifications.endSeries(context, localId)
                            }
                        }
                        AiringAlertPolicy.SeriesDecision.WAIT -> Unit
                    }
                } else if (cachedMatch == null) {
                    needsWeeklyRefresh = true
                }
            }
            if (needsWeeklyRefresh) {
                runCatching { ScheduleDataRefreshWorker.enqueueImmediate(context) }
            }
        }

        return if (failed && runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
    }

    companion object {
        private const val PERIODIC_WORK_NAME = "AiringAlertSyncPeriodic"
        private const val ONE_TIME_WORK_NAME = "AiringAlertSyncNow"
        private const val PERIODIC_HOURS = 12L
        private const val MAX_ATTEMPTS = 5

        private val networkConstraints
            get() = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

        /** Starts the periodic sync if it isn't already scheduled. */
        fun ensurePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<AiringAlertSyncWorker>(PERIODIC_HOURS, TimeUnit.HOURS)
                .setConstraints(networkConstraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            runCatching {
                WorkManager.getInstance(context)
                    .enqueueUniquePeriodicWork(PERIODIC_WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
        }

        /** Runs a sync as soon as the network allows, optionally after [initialDelayMinutes]. */
        fun enqueueNow(context: Context, initialDelayMinutes: Long = 0L) {
            val request = OneTimeWorkRequestBuilder<AiringAlertSyncWorker>()
                .setConstraints(networkConstraints)
                .setInitialDelay(initialDelayMinutes, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            runCatching {
                WorkManager.getInstance(context)
                    .enqueueUniqueWork(ONE_TIME_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
            }
        }

        private fun cancelPeriodic(context: Context) {
            runCatching { WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK_NAME) }
        }

        /** Stops all syncing (no followed series left). */
        fun cancelAll(context: Context) {
            runCatching {
                val wm = WorkManager.getInstance(context)
                wm.cancelUniqueWork(PERIODIC_WORK_NAME)
                wm.cancelUniqueWork(ONE_TIME_WORK_NAME)
            }
        }
    }
}
