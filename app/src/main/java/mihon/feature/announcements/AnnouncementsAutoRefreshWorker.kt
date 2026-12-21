package mihon.feature.announcements

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.TimeUnit

class AnnouncementsAutoRefreshWorker(
    context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val prefs = Injekt.get<AnnouncementsPreferences>()
            if (prefs.autoRefresh().get() == AnnouncementAutoRefresh.OFF) {
                return@withContext Result.success()
            }
            val repository = AnnouncementsRepository(context = applicationContext)
            val outcome = repository.performBackgroundAutoRefresh()
            if (outcome.succeeded) {
                mihon.feature.airingschedule.notification.AutoRefreshAlarmReceiver.scheduleAnnouncementsRefresh(
                    applicationContext,
                    forceFromNow = true,
                )
            } else {
                mihon.feature.airingschedule.notification.AutoRefreshAlarmReceiver.scheduleAnnouncementsRefreshRetry(
                    applicationContext,
                )
            }
            if (outcome.succeeded || runAttemptCount >= MAX_RETRY_ATTEMPTS) Result.success() else Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "AnnouncementsAutoRefreshWorker failed" }
            mihon.feature.airingschedule.notification.AutoRefreshAlarmReceiver.scheduleAnnouncementsRefreshRetry(
                applicationContext,
            )
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "AnnouncementsAutoRefreshWorker"
        private const val MAX_RETRY_ATTEMPTS = 4

        fun schedule(
            context: Context,
            frequency: AnnouncementAutoRefresh,
            replaceExisting: Boolean = false,
        ) {
            val intervalMs = frequency.durationMillis()
            if (intervalMs == null) {
                cancel(context)
                return
            }
            val request = PeriodicWorkRequestBuilder<AnnouncementsAutoRefreshWorker>(
                intervalMs,
                TimeUnit.MILLISECONDS,
            )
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
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, policy, request)
            mihon.feature.airingschedule.notification.AutoRefreshAlarmReceiver.scheduleAnnouncementsRefresh(
                context,
                forceFromNow = replaceExisting,
            )
        }

        fun ensureScheduled(context: Context) {
            val frequency = Injekt.get<AnnouncementsPreferences>().autoRefresh().get()
            schedule(
                context = context,
                frequency = frequency,
                replaceExisting = false,
            )
        }

        fun enqueueImmediate(context: Context) {
            val request = OneTimeWorkRequestBuilder<AnnouncementsAutoRefreshWorker>()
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
                .enqueueUniqueWork(ONE_TIME_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }

        private const val ONE_TIME_WORK_NAME = "AnnouncementsAutoRefreshImmediate"

        fun cancel(context: Context) {
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(WORK_NAME)
            wm.cancelUniqueWork(ONE_TIME_WORK_NAME)
            mihon.feature.airingschedule.notification.AutoRefreshAlarmReceiver.scheduleAnnouncementsRefresh(
                context,
                forceFromNow = false,
            )
        }
    }
}
