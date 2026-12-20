package mihon.feature.airingschedule.notification

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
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
 * AlarmManager wake-up bridge for Schedule auto-refresh, Announcements auto-refresh, and
 * Airing Alert series sync.
 *
 * WorkManager periodic jobs alone can be deferred indefinitely on aggressive OEM battery
 * savers when an app goes unopened for days or weeks. AlarmManager (`setExactAndAllowWhileIdle`
 * with `setAndAllowWhileIdle` fallback) wakes the process at the scheduled interval, re-arms
 * the next alarm immediately, and hands execution off to a network-constrained WorkManager job
 * so offline devices automatically hold the refresh until connectivity returns.
 */
class AutoRefreshAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val appContext = context.applicationContext
        val pendingResult = goAsync()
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
        private const val ALERT_SYNC_INTERVAL_HOURS = 12L
        private const val ALERT_SYNC_RETRY_MINUTES = 30L
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
            armAlarm(context, REQUEST_SCHEDULE, ACTION_SCHEDULE_REFRESH, triggerAt)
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
            armAlarm(context, REQUEST_ANNOUNCEMENTS, ACTION_ANNOUNCEMENTS_REFRESH, triggerAt)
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
            armAlarm(context, REQUEST_ALERT_SYNC, ACTION_ALERT_SYNC, triggerAt)
        }

        /** Short follow-up wakeup after a series episode airs so the next episode alarm gets armed even under Doze. */
        fun scheduleAlertSyncSoon(context: Context) {
            if (ScheduleNotifications.seriesMediaIds().isEmpty()) return
            val triggerAt = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(ALERT_SYNC_RETRY_MINUTES)
            armAlarm(context, REQUEST_ALERT_SYNC, ACTION_ALERT_SYNC, triggerAt)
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

        private fun armAlarm(context: Context, requestCode: Int, action: String, triggerAtMillis: Long) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                requestCode,
                buildIntent(context, action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            runCatching {
                val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
                if (canExact) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
                }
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
            runCatching { alarmManager.cancel(pendingIntent) }
        }
    }
}
