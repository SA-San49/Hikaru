package mihon.feature.announcements

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.app.NotificationCompat
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.notification.HikaruNotificationStyler
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.system.notify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object AnnouncementNotifications {
    private const val CHANNEL_ID = "announcements_release_date"
    private const val NOTIFICATION_ID_BASE = 90_000
    private const val COVER_FETCH_TIMEOUT_MS = 2_500L
    private const val MAX_BATCH_NOTIFICATIONS = 5
    private var channelEnsured = false
    private val notifScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Synchronized
    private fun ensureChannel(context: Context) {
        if (channelEnsured || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Announcement release dates",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Notifies when a watchlisted announcement gets a confirmed release date"
        }
        context.getSystemService(NotificationManager::class.java)
            ?.createNotificationChannel(channel)
        channelEnsured = true
    }

    fun notifyConfirmedReleaseDates(
        context: Context = Injekt.get(),
        entries: List<AnnouncementEntry>,
    ) {
        if (entries.isEmpty()) return
        ensureChannel(context)
        val hideContent = runCatching {
            Injekt.get<SecurityPreferences>().hideNotificationContent().get()
        }.getOrDefault(false)

        if (hideContent) {
            postPrivacySafeReleaseNotice(context, entries.size)
            return
        }

        val appContext = context.applicationContext
        notifScope.launch {
            entries.take(MAX_BATCH_NOTIFICATIONS).forEach { entry ->
                postSingleReleaseNotification(appContext, entry)
            }
        }
    }

    fun notifyReleaseDateConfirmed(
        entry: AnnouncementEntry,
        context: Context = Injekt.get(),
    ) {
        notifyConfirmedReleaseDates(context, listOf(entry))
    }

    private suspend fun postSingleReleaseNotification(
        context: Context,
        entry: AnnouncementEntry,
    ) {
        val posterBitmap = entry.coverImageUrl?.takeIf { it.isNotBlank() }?.let { url ->
            withTimeoutOrNull(COVER_FETCH_TIMEOUT_MS) {
                HikaruNotificationStyler.loadHighResPoster(context, url)
            }
        }
        val subtitle = formatReleaseSubtitle(entry)
        val detail = entry.description.ifBlank {
            "A watchlisted announcement now has a confirmed release date."
        }
        val tapIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_BASE + entry.mediaId,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        context.notify(NOTIFICATION_ID_BASE + entry.mediaId, CHANNEL_ID) {
            setSmallIcon(R.drawable.ic_splash_logo)
            setPriority(NotificationCompat.PRIORITY_HIGH)
            setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            setAutoCancel(true)
            setContentIntent(tapIntent)
            HikaruNotificationStyler.applyRichPosterNotification(
                builder = this,
                context = context,
                title = entry.title,
                subtitle = subtitle,
                detailText = detail,
                badgeText = "RELEASE DATE CONFIRMED",
                posterBitmap = posterBitmap,
                subText = "Announcements",
            )
        }
    }

    private fun formatReleaseSubtitle(entry: AnnouncementEntry): String {
        val epochMs = entry.exactReleaseDate
        if (epochMs != null && epochMs > 0L) {
            return runCatching {
                Instant.ofEpochMilli(epochMs)
                    .atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH))
            }.getOrDefault("Release date confirmed")
        }
        return entry.expectedYear?.let { "Expected $it" } ?: "Release date confirmed"
    }

    private fun postPrivacySafeReleaseNotice(context: Context, count: Int) {
        val appIcon = BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher)
            ?.let { HikaruNotificationStyler.toCrispRoundedPoster(it) }
        val subtitle = if (count == 1) {
            "A watchlisted anime has a confirmed release date"
        } else {
            "$count watchlisted anime have confirmed release dates"
        }
        context.notify(NOTIFICATION_ID_BASE, CHANNEL_ID) {
            setSmallIcon(R.drawable.ic_splash_logo)
            setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            setAutoCancel(true)
            HikaruNotificationStyler.applyRichPosterNotification(
                builder = this,
                context = context,
                title = "Release Date Update",
                subtitle = subtitle,
                badgeText = "ANNOUNCEMENTS",
                posterBitmap = appIcon,
                subText = "Announcements",
            )
        }
    }
}
