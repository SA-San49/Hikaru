package mihon.feature.airingschedule.notification

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import mihon.feature.airingschedule.ScheduleDataRefreshWorker
import mihon.feature.airingschedule.SchedulePreferences
import mihon.feature.announcements.AnnouncementsAutoRefreshWorker
import mihon.feature.announcements.AnnouncementsPreferences
import mihon.feature.announcements.durationMillis
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.TimeUnit

/**
 * AlarmManager (`setAlarmClock`) wake-up bridge for Schedule auto-refresh, Announcements
 * auto-refresh, and Airing Alert series sync.
 *
 * WorkManager periodic jobs alone can be deferred indefinitely on aggressive OEM battery
 * savers when an app goes unopened for days or weeks. `setAlarmClock()` wakes the process at
 * the scheduled interval with the highest OS priority, acquires a short WakeLock while handing
 * work off to a network-constrained WorkManager job (so offline devices automatically wait until
 * connectivity returns), and immediately re-arms the next alarm so the chain never stops.
 */
class AutoRefreshAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        val wakeLock = acquireWakeLock(appContext)
        receiverScope.launch {
            try {
                when (action) {
                    ACTION_SCHEDULE_REFRESH -> {
                        val prefs = runCatching { Injekt.get<SchedulePreferences>() }.getOrNull()
                        if (prefs != null && prefs.scheduleAutoRefreshEnabled().get()) {
                            scheduleScheduleRefresh(appContext, forceFromNow = true)
                            ScheduleDataRefreshWorker.enqueueImmediate(appContext)
                        } else {
                            cancelAlarm(appContext, REQUEST_SCHEDULE, ACTION_SCHEDULE_REFRESH)
                        }
                    }
                    ACTION_ANNOUNCEMENTS_REFRESH -> {
                        val prefs = runCatching { Injekt.get<AnnouncementsPreferences>() }.getOrNull()
                        val interval = prefs?.autoRefresh()?.get()?.durationMillis()
                        if (interval != null) {
                            scheduleAnnouncementsRefresh(appContext, forceFromNow = true)
                            AnnouncementsAutoRefreshWorker.enqueueImmediate(appContext)
                        } else {
                            cancelAlarm(appContext, REQUEST_ANNOUNCEMENTS, ACTION_ANNOUNCEMENTS_REFRESH)
                        }
                    }
                    ACTION_ALERT_SYNC -> {
                        runCatching { ScheduleNotifications.restoreAsync(appContext) }
                        if (ScheduleNotifications.seriesMediaIds().isNotEmpty()) {
                            scheduleAlertSync(appContext, forceFromNow = true)
                            AiringAlertSyncWorker.enqueueNow(appContext)
                        } else {
                            cancelAlarm(appContext, REQUEST_ALERT_SYNC, ACTION_ALERT_SYNC)
                        }
                    }
                }
            } finally {
                releaseWakeLock(wakeLock)
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_SCHEDULE_REFRESH = "app.hikaru.action.AUTO_REFRESH_SCHEDULE"
        const val ACTION_ANNOUNCEMENTS_REFRESH = "app.hikaru.action.AUTO_REFRESH_ANNOUNCEMENTS"
        const val ACTION_ALERT_SYNC = "app.hikaru.action.AIRING_ALERT_SYNC"

        private const val REQUEST_SCHEDULE = 41001
        private const val REQUEST_ANNOUNCEMENTS = 41002
        private const val REQUEST_ALERT_SYNC = 41003

        private const val MIN_DELAY_MS = 60_000L
        private const val RETRY_DELAY_MINUTES = 30L
        private const val ALERT_SYNC_INTERVAL_HOURS = 12L
        private const val ALERT_SYNC_RETRY_MINUTES = 30L
        private const val WAKE_LOCK_TIMEOUT_MS = 10_000L
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private fun acquireWakeLock(context: Context): PowerManager.WakeLock? = runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Hikaru:AutoRefreshWake").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.getOrNull()

        private fun releaseWakeLock(wakeLock: PowerManager.WakeLock?) {
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock.release()
            }
        }

        fun ensureAllScheduled(context: Context) {
            val appContext = context.applicationContext
            runCatching { scheduleScheduleRefresh(appContext, forceFromNow = false) }
            runCatching { scheduleAnnouncementsRefresh(appContext, forceFromNow = false) }
            runCatching {
                if (ScheduleNotifications.seriesMediaIds().isNotEmpty()) {
                    scheduleAlertSync(appContext, forceFromNow = false)
                } else {
                    cancelAlarm(appContext, REQUEST_ALERT_SYNC, ACTION_ALERT_SYNC)
                }
            }
        }

        fun scheduleScheduleRefresh(context: Context, forceFromNow: Boolean = false) {
            val prefs = runCatching { Injekt.get<SchedulePreferences>() }.getOrNull() ?: return
            if (!prefs.scheduleAutoRefreshEnabled().get()) {
                cancelAlarm(context, REQUEST_SCHEDULE, ACTION_SCHEDULE_REFRESH)
                return
            }
            val intervalMs = frequencyToMillis(prefs.scheduleAutoRefreshFrequency().get())
            val lastRun = prefs.scheduleLastAutoRefresh().get()
            val now = System.currentTimeMillis()
            val triggerAt = if (forceFromNow || lastRun <= 0L) {
                now + intervalMs
            } else {
                val next = lastRun + intervalMs
                if (next <= now) now + MIN_DELAY_MS else next
            }
            armAlarmClock(context, REQUEST_SCHEDULE, ACTION_SCHEDULE_REFRESH, triggerAt)
        }

        fun scheduleScheduleRefreshRetry(context: Context) {
            val prefs = runCatching { Injekt.get<SchedulePreferences>() }.getOrNull() ?: return
            if (!prefs.scheduleAutoRefreshEnabled().get()) return
            val triggerAt = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(RETRY_DELAY_MINUTES)
            armAlarmClock(context, REQUEST_SCHEDULE, ACTION_SCHEDULE_REFRESH, triggerAt)
        }

        fun scheduleAnnouncementsRefresh(context: Context, forceFromNow: Boolean = false) {
            val prefs = runCatching { Injekt.get<AnnouncementsPreferences>() }.getOrNull() ?: return
            val intervalMs = prefs.autoRefresh().get().durationMillis()
            if (intervalMs == null) {
                cancelAlarm(context, REQUEST_ANNOUNCEMENTS, ACTION_ANNOUNCEMENTS_REFRESH)
                return
            }
            val lastRun = maxOf(prefs.lastAutoRefreshAt().get(), prefs.lastFetchedAt().get())
            val now = System.currentTimeMillis()
            val triggerAt = if (forceFromNow || lastRun <= 0L) {
                now + intervalMs
            } else {
                val next = lastRun + intervalMs
                if (next <= now) now + MIN_DELAY_MS else next
            }
            armAlarmClock(context, REQUEST_ANNOUNCEMENTS, ACTION_ANNOUNCEMENTS_REFRESH, triggerAt)
        }

        fun scheduleAnnouncementsRefreshRetry(context: Context) {
            val prefs = runCatching { Injekt.get<AnnouncementsPreferences>() }.getOrNull() ?: return
            if (prefs.autoRefresh().get().durationMillis() == null) return
            val triggerAt = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(RETRY_DELAY_MINUTES)
            armAlarmClock(context, REQUEST_ANNOUNCEMENTS, ACTION_ANNOUNCEMENTS_REFRESH, triggerAt)
        }

        fun scheduleAlertSync(context: Context, forceFromNow: Boolean = false) {
            if (ScheduleNotifications.seriesMediaIds().isEmpty()) {
                cancelAlarm(context, REQUEST_ALERT_SYNC, ACTION_ALERT_SYNC)
                return
            }
            if (!forceFromNow && isAlarmPending(context, REQUEST_ALERT_SYNC, ACTION_ALERT_SYNC)) {
                return
            }
            val triggerAt = System.currentTimeMillis() + TimeUnit.HOURS.toMillis(ALERT_SYNC_INTERVAL_HOURS)
            armAlarmClock(context, REQUEST_ALERT_SYNC, ACTION_ALERT_SYNC, triggerAt)
        }

        /** Short follow-up wakeup after a series episode airs so the next episode alarm gets armed even under Doze. */
        fun scheduleAlertSyncSoon(context: Context) {
            if (ScheduleNotifications.seriesMediaIds().isEmpty()) return
            val triggerAt = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(ALERT_SYNC_RETRY_MINUTES)
            armAlarmClock(context, REQUEST_ALERT_SYNC, ACTION_ALERT_SYNC, triggerAt)
        }

        private fun frequencyToMillis(freq: SchedulePreferences.AutoRefreshFrequency): Long = when (freq) {
            SchedulePreferences.AutoRefreshFrequency.EVERY_1_DAY -> TimeUnit.DAYS.toMillis(1)
            SchedulePreferences.AutoRefreshFrequency.EVERY_2_DAYS -> TimeUnit.DAYS.toMillis(2)
            SchedulePreferences.AutoRefreshFrequency.EVERY_3_DAYS -> TimeUnit.DAYS.toMillis(3)
            SchedulePreferences.AutoRefreshFrequency.EVERY_4_DAYS -> TimeUnit.DAYS.toMillis(4)
            SchedulePreferences.AutoRefreshFrequency.EVERY_5_DAYS -> TimeUnit.DAYS.toMillis(5)
            SchedulePreferences.AutoRefreshFrequency.EVERY_6_DAYS -> TimeUnit.DAYS.toMillis(6)
            SchedulePreferences.AutoRefreshFrequency.EVERY_7_DAYS -> TimeUnit.DAYS.toMillis(7)
        }

        private fun buildIntent(context: Context, action: String): Intent =
            Intent(context, AutoRefreshAlarmReceiver::class.java).apply {
                this.action = action
                data = Uri.parse("hikaru://auto-refresh/$action")
            }

        private fun armAlarmClock(context: Context, requestCode: Int, action: String, triggerAtMillis: Long) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                requestCode,
                buildIntent(context, action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val showIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val showPendingIntent = PendingIntent.getActivity(
                context,
                requestCode,
                showIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            runCatching {
                val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
                if (canExact) {
                    val info = AlarmManager.AlarmClockInfo(triggerAtMillis, showPendingIntent)
                    alarmManager.setAlarmClock(info, pendingIntent)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
                }
            }.recoverCatching {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
            }
        }

        private fun isAlarmPending(context: Context, requestCode: Int, action: String): Boolean {
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                buildIntent(context, action),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            ) != null
        }

        private fun cancelAlarm(context: Context, requestCode: Int, action: String) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                requestCode,
                buildIntent(context, action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            runCatching {
                alarmManager.cancel(pendingIntent)
                pendingIntent.cancel()
            }
        }
    }
}
