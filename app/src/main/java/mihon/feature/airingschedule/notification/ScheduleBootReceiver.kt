package mihon.feature.airingschedule.notification

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import mihon.feature.airingschedule.ScheduleDataRefreshWorker

/**
 * AlarmManager forgets every alarm on reboot, app update and when the exact-alarm permission is
 * re-granted. This restores the Schedule tab alerts in those cases so a followed series keeps
 * notifying without the user having to open the app.
 */
class ScheduleBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            ACTION_QUICKBOOT_POWERON,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
            -> Unit
            else -> return
        }
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
        if (userManager != null && !userManager.isUserUnlocked) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        receiverScope.launch {
            try {
                runCatching { ScheduleNotifications.restoreAsync(appContext) }
                runCatching { ScheduleDataRefreshWorker.ensureScheduled(appContext) }
                runCatching { AiringAlertSyncWorker.ensurePeriodic(appContext) }
                runCatching { mihon.feature.announcements.AnnouncementsAutoRefreshWorker.ensureScheduled(appContext) }
                runCatching { AutoRefreshAlarmReceiver.ensureAllScheduled(appContext) }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
