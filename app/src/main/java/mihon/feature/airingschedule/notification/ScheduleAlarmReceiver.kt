package mihon.feature.airingschedule.notification

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.PowerManager
import android.os.UserManager
import eu.kanade.tachiyomi.App
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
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
import mihon.feature.airingschedule.SchedulePreferences
import java.util.concurrent.ConcurrentHashMap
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
                val userManager = appContext.getSystemService(Context.USER_SERVICE) as? UserManager
                if (userManager != null && !userManager.isUserUnlocked) {
                    deliverDirectBootAlert(appContext, payload)
                } else {
                    runCatching { (appContext as? App)?.ensureFullInitialized() }
                    deliverScheduleAlert(appContext, payload)
                }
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
        private val deliveryLock = Any()
        private val inFlightKeys = ConcurrentHashMap.newKeySet<String>()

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

        private data class NotificationTitleSpec(
            val primaryTitle: String,
            val altEnglishBelow: String?,
            val englishOnlyCentered: Boolean,
        )

        /**
         * Resolves notification title strictly from CURRENT primary source & preferred language:
         *  - LiveChart (English hardcoded) -> English title ONLY (no Romaji below).
         *  - AniList + English -> English title ONLY (no Romaji below).
         *  - AniList + Romaji / User Preferred / Native -> chosen title first, English subtitle below.
         */
        private fun resolveNotificationTitleSpec(payload: AlertPayload): NotificationTitleSpec {
            val prefs = runCatching { Injekt.get<SchedulePreferences>() }.getOrNull()
            val source = runCatching { prefs?.primarySource()?.get() }.getOrNull()
                ?: SchedulePreferences.ScheduleSource.ANILIST
            val lang = runCatching { prefs?.titleLanguage()?.get() }.getOrNull()
                ?: SchedulePreferences.TitleLanguage.USER_PREFERRED

            val english = payload.titleEnglish?.trim()?.takeIf { it.isNotEmpty() }
            val romaji = payload.titleRomaji?.trim()?.takeIf { it.isNotEmpty() }
            val native = payload.titleNative?.trim()?.takeIf { it.isNotEmpty() }
            val fallback = payload.title.trim().takeIf { it.isNotEmpty() } ?: "Anime"

            val useEnglishOnly = source == SchedulePreferences.ScheduleSource.LIVECHART ||
                lang == SchedulePreferences.TitleLanguage.ENGLISH
            if (useEnglishOnly) {
                val chosenEn = english ?: fallback
                return NotificationTitleSpec(
                    primaryTitle = chosenEn,
                    altEnglishBelow = null,
                    englishOnlyCentered = true,
                )
            }

            val chosen = when (lang) {
                SchedulePreferences.TitleLanguage.ROMAJI -> romaji ?: fallback
                SchedulePreferences.TitleLanguage.NATIVE -> native ?: fallback
                SchedulePreferences.TitleLanguage.USER_PREFERRED -> romaji ?: fallback
                SchedulePreferences.TitleLanguage.ENGLISH -> english ?: fallback
            }
            val altBelow = english?.takeIf { !it.equals(chosen, ignoreCase = true) }
            return NotificationTitleSpec(
                primaryTitle = chosen,
                altEnglishBelow = altBelow,
                englishOnlyCentered = false,
            )
        }

        private fun canPostToChannel(context: Context): Boolean {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return false
                val channel = nm.getNotificationChannel(Notifications.CHANNEL_AIRING_SCHEDULE)
                if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
                    return false
                }
            }
            return true
        }

        private fun isNotificationActive(context: Context, notificationId: Int): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return false
            return runCatching {
                nm.activeNotifications.any { it.id == notificationId }
            }.getOrDefault(true)
        }

        private fun deliverDirectBootAlert(appContext: Context, payload: AlertPayload) {
            val allTitles = listOfNotNull(
                payload.title,
                payload.titleEnglish,
                payload.titleRomaji,
                payload.titleNative,
            )
            if (ScheduleDirectBootStore.isDeliveredDirectBoot(appContext, payload.mediaId, payload.episode, allTitles)) {
                return
            }
            val titleSpec = ScheduleDirectBootStore.resolveDirectBootTitle(
                context = appContext,
                title = payload.title,
                titleEnglish = payload.titleEnglish,
                titleRomaji = payload.titleRomaji,
                titleNative = payload.titleNative,
            )
            val totalLabel = payload.totalEpisodes?.let { "Episode ${payload.episode} of $it" }
                ?: "Episode ${payload.episode}"
            val detail = if (!titleSpec.englishOnlyCentered && titleSpec.altEnglishBelow != null) {
                "${titleSpec.altEnglishBelow} • $totalLabel • Tap to open"
            } else {
                "$totalLabel • Tap to open"
            }
            val notificationId = Notifications.ID_AIRING_SCHEDULE_BASE -
                (("${payload.mediaId}:${payload.episode}".hashCode() and Int.MAX_VALUE) % 10000)
            val openIntent = Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val contentIntent = PendingIntent.getActivity(
                appContext,
                "${payload.mediaId}:${payload.episode}".hashCode(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val posted = runCatching {
                appContext.notify(notificationId, Notifications.CHANNEL_AIRING_SCHEDULE) {
                    setSmallIcon(R.drawable.ic_splash_logo)
                    setPriority(NotificationCompat.PRIORITY_HIGH)
                    setCategory(NotificationCompat.CATEGORY_REMINDER)
                    setAutoCancel(true)
                    setOnlyAlertOnce(true)
                    setContentIntent(contentIntent)
                    HikaruNotificationStyler.applyRichPosterNotification(
                        builder = this,
                        context = appContext,
                        title = titleSpec.primaryTitle,
                        subtitle = "Episode ${payload.episode} has aired!",
                        detailText = detail,
                        badgeText = "EPISODE ${payload.episode} AIRED",
                        posterBitmap = null,
                        subText = "Airing Schedule",
                    )
                }
            }.isSuccess
            if (posted) {
                ScheduleDirectBootStore.markDeliveredDirectBoot(
                    appContext,
                    payload.mediaId,
                    payload.episode,
                    allTitles,
                )
            }
        }

        suspend fun deliverScheduleAlert(appContext: Context, payload: AlertPayload) {
            val allTitles = listOfNotNull(
                payload.title,
                payload.titleEnglish,
                payload.titleRomaji,
                payload.titleNative,
            )
            val resolvedAniId = ScheduleNotifications.getMeta(payload.mediaId)?.resolvedAniListId
                ?: payload.mediaId.takeIf { it > 0 }
            val dedupKeys = ScheduleNotifications.canonicalDedupKeys(
                mediaId = payload.mediaId,
                episode = payload.episode,
                titles = allTitles,
                resolvedAniListId = resolvedAniId,
            )
            // Atomic cross-ID + cross-title guard against rapid switch/cancel/re-add double fires.
            val acquired = synchronized(deliveryLock) {
                if (dedupKeys.any { it in inFlightKeys }) {
                    false
                } else {
                    inFlightKeys.addAll(dedupKeys)
                    true
                }
            }
            if (!acquired) return
            try {
                if (ScheduleNotifications.isDelivered(payload.mediaId, payload.episode, allTitles, resolvedAniId)) {
                    ScheduleNotifications.onAlarmFired(
                        appContext,
                        payload.mediaId,
                        payload.episode,
                        payload.totalEpisodes,
                    )
                    return
                }

                val titleSpec = resolveNotificationTitleSpec(payload)
                val livePayload = payload.copy(title = titleSpec.primaryTitle)
                val resolution = resolveLibraryMatchAndSeen(livePayload)
                if (resolution.shouldSkip) {
                    ScheduleNotifications.markDeliveredIfNew(payload.mediaId, payload.episode, allTitles, resolvedAniId)
                    ScheduleNotifications.onAlarmFired(
                        appContext,
                        payload.mediaId,
                        payload.episode,
                        payload.totalEpisodes,
                    )
                    return
                }

                if (!canPostToChannel(appContext)) {
                    // Do NOT permanently mark delivered if OS notifications are blocked.
                    return
                }

                val hideContent = runCatching {
                    Injekt.get<SecurityPreferences>().hideNotificationContent().get()
                }.getOrDefault(false)

                val notifId = ScheduleNotifications.notificationId(payload.mediaId, payload.episode)
                val posted = if (hideContent) {
                    postPrivacySafeNotification(appContext, livePayload, resolution.matchedAnimeId)
                } else {
                    val cachedPosterFile = livePayload.coverUrl?.takeIf { it.isNotBlank() }?.let { url ->
                        runCatching { SchedulePosterCacheManager.shared(appContext).readRawFile(url) }.getOrNull()
                    }
                    val initialPoster = if (cachedPosterFile != null || !livePayload.coverUrl.isNullOrBlank()) {
                        withTimeoutOrNull(INITIAL_COVER_WAIT_MS) {
                            HikaruNotificationStyler.loadHighResPoster(
                                context = appContext,
                                data = livePayload.coverUrl,
                                cachedFile = cachedPosterFile,
                            )
                        }
                    } else {
                        null
                    }
                    val ok = postRichNotification(appContext, livePayload, titleSpec, initialPoster, resolution.matchedAnimeId)
                    if (ok && initialPoster == null && !livePayload.coverUrl.isNullOrBlank()) {
                        val upgradedPoster = withTimeoutOrNull(UPGRADE_COVER_WAIT_MS) {
                            HikaruNotificationStyler.loadHighResPoster(
                                context = appContext,
                                data = livePayload.coverUrl,
                                cachedFile = null,
                            )
                        }
                        if (upgradedPoster != null) {
                            postRichNotification(appContext, livePayload, titleSpec, upgradedPoster, resolution.matchedAnimeId)
                        }
                    }
                    ok
                }

                // Verify the notification actually reached NotificationManager before marking delivered.
                if (posted && isNotificationActive(appContext, notifId)) {
                    ScheduleNotifications.markDeliveredIfNew(payload.mediaId, payload.episode, allTitles, resolvedAniId)
                    ScheduleNotifications.onAlarmFired(
                        appContext,
                        payload.mediaId,
                        payload.episode,
                        payload.totalEpisodes,
                    )
                }
            } finally {
                synchronized(deliveryLock) {
                    inFlightKeys.removeAll(dedupKeys)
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
        ): Boolean {
            val notificationId = ScheduleNotifications.notificationId(payload.mediaId, payload.episode)
            val appIcon = BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher)
                ?.let { HikaruNotificationStyler.toCrispRoundedPoster(it) }
            val contentIntent = createContentIntent(context, payload, matchedAnimeId, hideContent = true)
            return runCatching {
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
            }.isSuccess
        }

        private fun postRichNotification(
            context: Context,
            payload: AlertPayload,
            titleSpec: NotificationTitleSpec,
            posterBitmap: Bitmap?,
            matchedAnimeId: Long?,
        ): Boolean {
            val notificationId = ScheduleNotifications.notificationId(payload.mediaId, payload.episode)
            val contentIntent = createContentIntent(context, payload, matchedAnimeId, hideContent = false)
            val subtitle = context.stringResource(MR.strings.notification_episode_aired, payload.episode)
            val totalLabel = payload.totalEpisodes?.let { "Episode ${payload.episode} of $it" }
                ?: "Episode ${payload.episode}"
            val statusPart = if (matchedAnimeId != null) {
                "$totalLabel • In your library"
            } else {
                "$totalLabel • Tap to find sources"
            }
            val actionHint = if (!titleSpec.englishOnlyCentered && titleSpec.altEnglishBelow != null) {
                "${titleSpec.altEnglishBelow} • $statusPart"
            } else {
                statusPart
            }

            return runCatching {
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
            }.isSuccess
        }
    }
}
