package mihon.feature.airingschedule.notification

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * WorkManager safety-net mirror for each scheduled episode alarm. On devices with aggressive
 * OEM battery optimization or revoked exact-alarm privileges, AlarmManager broadcasts can be
 * delayed or dropped while the app is closed; this worker fires independently at the same
 * trigger time and coordinates with [ScheduleNotifications.markDeliveredIfNew] so alerts fire
 * reliably and at most once.
 */
class ScheduleBackupAlertWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val mediaId = inputData.getInt(ScheduleAlarmReceiver.EXTRA_MEDIA_ID, -1)
        val episode = inputData.getInt(ScheduleAlarmReceiver.EXTRA_EPISODE, -1)
        val title = inputData.getString(ScheduleAlarmReceiver.EXTRA_TITLE) ?: return Result.success()
        if (mediaId == -1 || episode == -1) return Result.success()

        val payload = ScheduleAlarmReceiver.AlertPayload(
            mediaId = mediaId,
            episode = episode,
            title = title,
            titleEnglish = inputData.getString(ScheduleAlarmReceiver.EXTRA_TITLE_ENGLISH),
            titleRomaji = inputData.getString(ScheduleAlarmReceiver.EXTRA_TITLE_ROMAJI),
            titleNative = inputData.getString(ScheduleAlarmReceiver.EXTRA_TITLE_NATIVE),
            coverUrl = inputData.getString(ScheduleAlarmReceiver.EXTRA_COVER_URL),
            totalEpisodes = inputData.getInt(ScheduleAlarmReceiver.EXTRA_TOTAL_EPISODES, -1)
                .takeIf { it > 0 },
        )
        ScheduleAlarmReceiver.deliverScheduleAlert(applicationContext, payload)
        return Result.success()
    }

    companion object {
        private fun uniqueName(mediaId: Int, episode: Int): String =
            "schedule_backup_alert_${mediaId}_$episode"

        fun enqueue(
            context: Context,
            payload: ScheduleAlarmReceiver.AlertPayload,
            delayMillis: Long,
        ) {
            val data = Data.Builder()
                .putInt(ScheduleAlarmReceiver.EXTRA_MEDIA_ID, payload.mediaId)
                .putInt(ScheduleAlarmReceiver.EXTRA_EPISODE, payload.episode)
                .putString(ScheduleAlarmReceiver.EXTRA_TITLE, payload.title)
                .putString(ScheduleAlarmReceiver.EXTRA_TITLE_ENGLISH, payload.titleEnglish)
                .putString(ScheduleAlarmReceiver.EXTRA_TITLE_ROMAJI, payload.titleRomaji)
                .putString(ScheduleAlarmReceiver.EXTRA_TITLE_NATIVE, payload.titleNative)
                .putString(ScheduleAlarmReceiver.EXTRA_COVER_URL, payload.coverUrl)
                .putInt(ScheduleAlarmReceiver.EXTRA_TOTAL_EPISODES, payload.totalEpisodes ?: -1)
                .build()

            val request = OneTimeWorkRequestBuilder<ScheduleBackupAlertWorker>()
                .setInputData(data)
                .setInitialDelay(delayMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .build()

            runCatching {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    uniqueName(payload.mediaId, payload.episode),
                    ExistingWorkPolicy.REPLACE,
                    request,
                )
            }
        }

        fun cancel(context: Context, mediaId: Int, episode: Int) {
            runCatching {
                WorkManager.getInstance(context).cancelUniqueWork(uniqueName(mediaId, episode))
            }
        }
    }
}
