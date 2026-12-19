package mihon.feature.airingschedule.notification

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.notification.HikaruNotificationStyler
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.system.notify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import mihon.feature.airingschedule.SchedulePosterCacheManager
import mihon.feature.airingschedule.match.ScheduleManualMatchStore
import mihon.feature.airingschedule.match.ScheduleMatchKeys
import mihon.feature.airingschedule.util.ScheduleDeepTitleMatcher
import tachiyomi.core.common.Constants
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.anime.interactor.GetAnime
import tachiyomi.domain.anime.interactor.GetLibraryAnime
import tachiyomi.domain.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Fires the rich notification once a schedule alarm (or its [ScheduleBackupAlertWorker]
 * fallback) reaches trigger time.
 */
class ScheduleAlarmReceiver : BroadcastReceiver() {

    data class AlertPayload(
        val mediaId: Int,
        val episode: Int,
        val title: String,
        val titleEnglish: String? = null,
        val titleRomaji: String? = null,
        val titleNative: String? = null,
        val coverUrl: String? = null,
        val totalEpisodes: Int? = null,
    )

    override fun onReceive(context: Context, intent: Intent) {
        val mediaId = intent.getIntExtra(EXTRA_MEDIA_ID, -1)
        val episode = intent.getIntExtra(EXTRA_EPISODE, -1)
        val title = intent.getStringExtra(EXTRA_TITLE) ?: return
        if (mediaId == -1 || episode == -1) return

        val payload = AlertPayload(
            mediaId = mediaId,
            episode = episode,
            title = title,
            titleEnglish = intent.getStringExtra(EXTRA_TITLE_ENGLISH),
            titleRomaji = intent.getStringExtra(EXTRA_TITLE_ROMAJI),
            titleNative = intent.getStringExtra(EXTRA_TITLE_NATIVE),
            coverUrl = intent.getStringExtra(EXTRA_COVER_URL),
            totalEpisodes = intent.getIntExtra(EXTRA_TOTAL_EPISODES, -1).takeIf { it > 0 },
        )

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val wakeLock = acquireWakeLock(appContext)
        receiverScope.launch {
            try {
                deliverScheduleAlert(appContext, payload)
            } finally {
                releaseWakeLock(wakeLock)
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val EXTRA_MEDIA_ID = "media_id"
        const val EXTRA_EPISODE = "episode"
        const val EXTRA_TITLE = "title"
        const val EXTRA_TITLE_ENGLISH = "title_english"
        const val EXTRA_TITLE_ROMAJI = "title_romaji"
        const val EXTRA_TITLE_NATIVE = "title_native"
        const val EXTRA_COVER_URL = "cover_url"
        const val EXTRA_TOTAL_EPISODES = "total_episodes"

        private const val INITIAL_COVER_WAIT_MS = 2_200L
        private const val UPGRADE_COVER_WAIT_MS = 3_500L
        private const val WAKE_LOCK_TIMEOUT_MS = 15_000L
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private fun acquireWakeLock(context: Context): PowerManager.WakeLock? = runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Hikaru:ScheduleAlert").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.getOrNull()

        private fun releaseWakeLock(wakeLock: PowerManager.WakeLock?) {
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock.release()
            }
        }

        suspend fun deliverScheduleAlert(appContext: Context, payload: AlertPayload) {
            // Ensure AlarmManager + WorkManager + overdue sweep never double-notify.
            if (!ScheduleNotifications.markDeliveredIfNew(payload.mediaId, payload.episode)) {
                return
            }

            runCatching {
                ScheduleNotifications.onAlarmFired(
                    appContext,
                    payload.mediaId,
                    payload.episode,
                    payload.totalEpisodes,
                )
            }.onFailure {
                ScheduleNotifications.removeAlarmKey(payload.mediaId, payload.episode)
            }

            val resolution = resolveLibraryMatchAndSeen(payload)
            if (resolution.shouldSkip) return

            val hideContent = runCatching {
                Injekt.get<SecurityPreferences>().hideNotificationContent().get()
            }.getOrDefault(false)

            if (hideContent) {
                postPrivacySafeNotification(appContext, payload, resolution.matchedAnimeId)
                return
            }

            val cachedPosterFile = payload.coverUrl?.takeIf { it.isNotBlank() }?.let { url ->
                runCatching { SchedulePosterCacheManager.shared(appContext).readRawFile(url) }.getOrNull()
            }

            val initialPoster = if (cachedPosterFile != null || !payload.coverUrl.isNullOrBlank()) {
                withTimeoutOrNull(INITIAL_COVER_WAIT_MS) {
                    HikaruNotificationStyler.loadHighResPoster(
                        context = appContext,
                        data = payload.coverUrl,
                        cachedFile = cachedPosterFile,
                    )
                }
            } else {
                null
            }

            postRichNotification(appContext, payload, initialPoster, resolution.matchedAnimeId)

            if (initialPoster == null && !payload.coverUrl.isNullOrBlank()) {
                val upgradedPoster = withTimeoutOrNull(UPGRADE_COVER_WAIT_MS) {
                    HikaruNotificationStyler.loadHighResPoster(
                        context = appContext,
                        data = payload.coverUrl,
                        cachedFile = null,
                    )
                }
                if (upgradedPoster != null) {
                    postRichNotification(appContext, payload, upgradedPoster, resolution.matchedAnimeId)
                }
            }
        }

        private data class LibraryResolution(
            val matchedAnimeId: Long?,
            val shouldSkip: Boolean,
        )

        private suspend fun resolveLibraryMatchAndSeen(payload: AlertPayload): LibraryResolution {
            val titleCandidates = listOfNotNull(
                payload.title,
                payload.titleEnglish,
                payload.titleRomaji,
                payload.titleNative,
            )
            var matchedAnimeId: Long? = null
            val shouldSkip = runCatching {
                val getLibraryAnime = Injekt.get<GetLibraryAnime>()
                val getEpisodesByAnimeId = Injekt.get<GetEpisodesByAnimeId>()
                val manualMatch = ScheduleManualMatchStore()
                    .index()
                    .find(
                        ScheduleMatchKeys.mediaKey(payload.mediaId),
                        ScheduleMatchKeys.titleKeys(titleCandidates),
                    )
                val manualAnimeId = manualMatch?.let { match ->
                    Injekt.get<GetAnime>().await(match.url, match.sourceId)?.id
                }
                val resolvedAnimeId = manualAnimeId ?: run {
                    val libraryAnime = getLibraryAnime.await()
                    ScheduleDeepTitleMatcher.Index(
                        libraryAnime.map { lib -> lib.anime.id to listOf(lib.anime.title, lib.anime.ogTitle) },
                    ).find(titleCandidates)?.items?.firstOrNull()
                }
                if (resolvedAnimeId != null) {
                    matchedAnimeId = resolvedAnimeId
                    val episodes = getEpisodesByAnimeId.await(resolvedAnimeId)
                    episodes.any { ep ->
                        ep.episodeNumber == payload.episode.toDouble() &&
                            AiringAlertPolicy.shouldSkipNotificationForLibraryEpisode(ep.seen)
                    }
                } else {
                    false
                }
            }.getOrDefault(false)
            return LibraryResolution(matchedAnimeId, shouldSkip)
        }

        private fun createContentIntent(
            context: Context,
            payload: AlertPayload,
            matchedAnimeId: Long?,
            hideContent: Boolean,
        ): PendingIntent {
            val intent = when {
                hideContent -> Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                matchedAnimeId != null -> Intent(context, MainActivity::class.java).apply {
                    action = Constants.SHORTCUT_ANIME
                    putExtra(Constants.ANIME_EXTRA, matchedAnimeId)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                else -> Intent(context, MainActivity::class.java).apply {
                    action = MainActivity.INTENT_ANIMESEARCH
                    putExtra(MainActivity.INTENT_SEARCH_QUERY, payload.title)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            }
            return PendingIntent.getActivity(
                context,
                ScheduleNotifications.requestCode(payload.mediaId, payload.episode),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun postPrivacySafeNotification(
            context: Context,
            payload: AlertPayload,
            matchedAnimeId: Long?,
        ) {
            val notificationId = ScheduleNotifications.notificationId(payload.mediaId, payload.episode)
            val appIcon = BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher)
                ?.let { HikaruNotificationStyler.toCrispRoundedPoster(it) }
            val contentIntent = createContentIntent(context, payload, matchedAnimeId, hideContent = true)
            runCatching {
                context.notify(notificationId, Notifications.CHANNEL_AIRING_SCHEDULE) {
                    setSmallIcon(R.drawable.ic_splash_logo)
                    setPriority(NotificationCompat.PRIORITY_HIGH)
                    setCategory(NotificationCompat.CATEGORY_REMINDER)
                    setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    setAutoCancel(true)
                    setContentIntent(contentIntent)
                    HikaruNotificationStyler.applyRichPosterNotification(
                        builder = this,
                        context = context,
                        title = context.stringResource(MR.strings.label_airing_schedule),
                        subtitle = "A new anime episode just aired",
                        badgeText = "AIRING ALERT",
                        posterBitmap = appIcon,
                        subText = "Schedule",
                    )
                }
            }
        }

        private fun postRichNotification(
            context: Context,
            payload: AlertPayload,
            posterBitmap: Bitmap?,
            matchedAnimeId: Long?,
        ) {
            val notificationId = ScheduleNotifications.notificationId(payload.mediaId, payload.episode)
            val contentIntent = createContentIntent(context, payload, matchedAnimeId, hideContent = false)
            val subtitle = context.stringResource(MR.strings.notification_episode_aired, payload.episode)
            val totalLabel = payload.totalEpisodes?.let { "Episode ${payload.episode} of $it" }
                ?: "Episode ${payload.episode}"
            val actionHint = if (matchedAnimeId != null) {
                "$totalLabel • In your library"
            } else {
                "$totalLabel • Tap to find sources"
            }

            runCatching {
                context.notify(notificationId, Notifications.CHANNEL_AIRING_SCHEDULE) {
                    setSmallIcon(R.drawable.ic_splash_logo)
                    setPriority(NotificationCompat.PRIORITY_HIGH)
                    setCategory(NotificationCompat.CATEGORY_REMINDER)
                    setAutoCancel(true)
                    setOnlyAlertOnce(true)
                    setContentIntent(contentIntent)
                    HikaruNotificationStyler.applyRichPosterNotification(
                        builder = this,
                        context = context,
                        title = payload.title,
                        subtitle = subtitle,
                        detailText = actionHint,
                        badgeText = "EPISODE ${payload.episode} AIRED",
                        posterBitmap = posterBitmap,
                        subText = "Airing Schedule",
                    )
                }
            }
        }
    }
}
