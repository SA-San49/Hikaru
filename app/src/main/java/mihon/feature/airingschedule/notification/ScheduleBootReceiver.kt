package mihon.feature.airingschedule.notification

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.UserManager
import eu.kanade.tachiyomi.App
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import mihon.feature.airingschedule.ScheduleDataRefreshWorker

/**
 * AlarmManager wipes every alarm on reboot, shutdown/power-on, app update, and exact-alarm
 * permission changes. This receiver is `directBootAware` so it restores every upcoming alarm in
 * two reliable stages:
 *  1. Immediately on `LOCKED_BOOT_COMPLETED` (before PIN unlock) using Device-Encrypted storage
 *     ([ScheduleDirectBootStore]) — zero Injekt / CE storage / DB access.
 *  2. Once the user unlocks (`BOOT_COMPLETED` / unlocked triggers), performs full verification,
 *     merges any alerts delivered while locked, handles overdue alerts missed while powered off,
 *     and re-registers periodic background workers under a short partial wake lock.
 */
class ScheduleBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        when (action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            ACTION_QUICKBOOT_POWERON,
            ACTION_HTC_QUICKBOOT_POWERON,
            Intent.ACTION_REBOOT,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
            -> Unit
            else -> return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val wakeLock = acquireWakeLock(appContext)
        receiverScope.launch {
            try {
                // Stage 1: Direct-Boot-safe immediate restoration from Device-Encrypted mirror.
                runCatching {
                    ScheduleDirectBootStore.rearmFromDirectBoot(appContext, action)
                }

                // Stage 2: Full restoration once Credential-Encrypted storage is unlocked.
                val userManager = appContext.getSystemService(Context.USER_SERVICE) as? UserManager
                if (userManager != null && !userManager.isUserUnlocked) {
                    return@launch
                }

                runCatching { (appContext as? App)?.ensureFullInitialized() }
                runCatching { App.ensureWorkManagerInitialized(appContext) }
                runCatching { ScheduleNotifications.restoreAsync(appContext) }
                runCatching { ScheduleDataRefreshWorker.ensureScheduled(appContext) }
                runCatching { AiringAlertSyncWorker.ensurePeriodic(appContext) }
                runCatching { mihon.feature.announcements.AnnouncementsAutoRefreshWorker.ensureScheduled(appContext) }
                runCatching { AutoRefreshAlarmReceiver.cancelAll(appContext) }
            } finally {
                releaseWakeLock(wakeLock)
                pendingResult.finish()
            }
        }
    }

    private fun acquireWakeLock(context: Context): PowerManager.WakeLock? = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@runCatching null
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hikaru:schedule_boot_restore").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }.getOrNull()

    private fun releaseWakeLock(wakeLock: PowerManager.WakeLock?) {
        runCatching {
            if (wakeLock != null && wakeLock.isHeld) {
                wakeLock.release()
            }
        }
    }

    companion object {
        private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        private const val ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON"
        private const val WAKE_LOCK_TIMEOUT_MS = 15_000L
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
