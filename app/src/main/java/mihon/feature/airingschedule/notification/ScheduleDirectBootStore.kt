package mihon.feature.airingschedule.notification

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import mihon.feature.airingschedule.SchedulePreferences

/**
 * Lightweight Device-Encrypted (DE) mirror of scheduled episode alarms and notification title
 * preferences. Because standard SharedPreferences live in Credential-Encrypted (CE) storage
 * that Android keeps locked until the user enters their PIN after a reboot, this store lets
 * [ScheduleBootReceiver] re-arm every [AlarmManager.setAlarmClock] alarm immediately on
 * `LOCKED_BOOT_COMPLETED` and lets [ScheduleAlarmReceiver] post alerts even before unlock —
 * with ZERO dependency on Injekt, CE storage, WorkManager, or the app database.
 */
object ScheduleDirectBootStore {

    private const val PREFS_NAME = "hikaru_schedule_direct_boot_alarms"
    private const val KEY_ALARMS = "pending_alarms_json"
    private const val KEY_DELAY_MINUTES = "delay_minutes"
    private const val KEY_PRIMARY_SOURCE = "primary_source"
    private const val KEY_TITLE_LANGUAGE = "title_language"
    private const val KEY_DELIVERED = "delivered_keys"
    private const val KEY_LAST_BOOT_RESTORE_MS = "last_boot_restore_ms"
    private const val KEY_LAST_BOOT_RESTORE_COUNT = "last_boot_restore_count"
    private const val KEY_LAST_BOOT_ACTION = "last_boot_action"
    private const val MAX_DELIVERED_KEYS = 600
    private const val MILLIS_PER_SECOND = 1000L

    private val lock = Any()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Serializable
    data class DirectBootAlarm(
        val mediaId: Int,
        val episode: Int,
        val airingAt: Long,
        val totalEpisodes: Int? = null,
        val title: String,
        val titleEnglish: String? = null,
        val titleRomaji: String? = null,
        val titleNative: String? = null,
        val coverUrl: String? = null,
    )

    data class DirectBootTitleSpec(
        val primaryTitle: String,
        val altEnglishBelow: String?,
        val englishOnlyCentered: Boolean,
    )

    data class StatusSnapshot(
        val protectedAlarmCount: Int,
        val lastBootRestoreMs: Long,
        val lastBootRestoreCount: Int,
        val lastBootAction: String,
    )

    private fun prefs(context: Context) = context
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun alarmKey(mediaId: Int, episode: Int): String = "$mediaId:$episode"

    private fun compactTitleKey(title: String?): String {
        if (title.isNullOrBlank()) return ""
        val sb = StringBuilder(title.length)
        for (ch in title) {
            if (ch.isLetterOrDigit()) sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    private fun canonicalKeys(
        mediaId: Int,
        episode: Int,
        titles: Collection<String>,
    ): Set<String> {
        val keys = LinkedHashSet<String>(titles.size + 1)
        keys += alarmKey(mediaId, episode)
        titles.forEach { raw ->
            val compact = compactTitleKey(raw)
            if (compact.length >= 3) {
                keys += "t:$compact:$episode"
            }
        }
        return keys
    }

    private fun canScheduleExactAlarmsDirectBoot(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return runCatching { alarmManager.canScheduleExactAlarms() }.getOrDefault(false)
    }

    fun saveSnapshot(
        context: Context,
        alarms: List<DirectBootAlarm>,
        delayMinutes: Long,
        primarySource: String,
        titleLanguage: String,
        deliveredKeys: Set<String>,
        replaceDelivered: Boolean = false,
    ) {
        synchronized(lock) {
            runCatching {
                val p = prefs(context)
                // Preserve any keys that fired while locked before CE merged them, unless the caller
                // explicitly cancelled/cleared delivered keys.
                val existingDe = if (replaceDelivered) {
                    emptySet()
                } else {
                    p.getStringSet(KEY_DELIVERED, emptySet())?.toSet().orEmpty()
                }
                val mergedDelivered = LinkedHashSet<String>(deliveredKeys.size + existingDe.size)
                mergedDelivered.addAll(existingDe)
                mergedDelivered.addAll(deliveredKeys)
                val trimmed = mergedDelivered.toList().takeLast(MAX_DELIVERED_KEYS).toSet()
                p.edit()
                    .putString(KEY_ALARMS, json.encodeToString(alarms))
                    .putLong(KEY_DELAY_MINUTES, delayMinutes)
                    .putString(KEY_PRIMARY_SOURCE, primarySource)
                    .putString(KEY_TITLE_LANGUAGE, titleLanguage)
                    .putStringSet(KEY_DELIVERED, trimmed)
                    .commit()
            }
        }
    }

    fun syncPreferences(
        context: Context,
        delayMinutes: Long,
        primarySource: String,
        titleLanguage: String,
    ) {
        synchronized(lock) {
            runCatching {
                prefs(context).edit()
                    .putLong(KEY_DELAY_MINUTES, delayMinutes)
                    .putString(KEY_PRIMARY_SOURCE, primarySource)
                    .putString(KEY_TITLE_LANGUAGE, titleLanguage)
                    .commit()
            }
        }
    }

    fun readDeliveredKeys(context: Context): Set<String> = synchronized(lock) {
        runCatching {
            prefs(context).getStringSet(KEY_DELIVERED, emptySet())?.toSet().orEmpty()
        }.getOrDefault(emptySet())
    }

    fun isDeliveredDirectBoot(
        context: Context,
        mediaId: Int,
        episode: Int,
        titles: Collection<String>,
    ): Boolean = synchronized(lock) {
        val existing = readDeliveredKeys(context)
        canonicalKeys(mediaId, episode, titles).any { it in existing }
    }

    fun markDeliveredDirectBoot(
        context: Context,
        mediaId: Int,
        episode: Int,
        titles: Collection<String>,
    ) {
        synchronized(lock) {
            runCatching {
                val p = prefs(context)
                val existing = p.getStringSet(KEY_DELIVERED, emptySet())?.toSet().orEmpty()
                val newKeys = canonicalKeys(mediaId, episode, titles)
                val merged = LinkedHashSet<String>(existing.size + newKeys.size)
                merged.addAll(existing)
                merged.addAll(newKeys)
                val trimmed = merged.toList().takeLast(MAX_DELIVERED_KEYS).toSet()
                p.edit().putStringSet(KEY_DELIVERED, trimmed).commit()
            }
        }
    }

    fun resolveDirectBootTitle(
        context: Context,
        title: String,
        titleEnglish: String?,
        titleRomaji: String?,
        titleNative: String?,
    ): DirectBootTitleSpec {
        val p = runCatching { prefs(context) }.getOrNull()
        val source = p?.getString(KEY_PRIMARY_SOURCE, SchedulePreferences.ScheduleSource.ANILIST.name)
            ?: SchedulePreferences.ScheduleSource.ANILIST.name
        val lang = p?.getString(KEY_TITLE_LANGUAGE, SchedulePreferences.TitleLanguage.USER_PREFERRED.name)
            ?: SchedulePreferences.TitleLanguage.USER_PREFERRED.name

        val english = titleEnglish?.trim()?.takeIf { it.isNotEmpty() }
        val romaji = titleRomaji?.trim()?.takeIf { it.isNotEmpty() }
        val native = titleNative?.trim()?.takeIf { it.isNotEmpty() }
        val fallback = title.trim().takeIf { it.isNotEmpty() } ?: "Anime"

        val useEnglishOnly = source == SchedulePreferences.ScheduleSource.LIVECHART.name ||
            lang == SchedulePreferences.TitleLanguage.ENGLISH.name
        if (useEnglishOnly) {
            return DirectBootTitleSpec(
                primaryTitle = english ?: fallback,
                altEnglishBelow = null,
                englishOnlyCentered = true,
            )
        }
        val chosen = when (lang) {
            SchedulePreferences.TitleLanguage.ROMAJI.name -> romaji ?: fallback
            SchedulePreferences.TitleLanguage.NATIVE.name -> native ?: fallback
            else -> romaji ?: fallback
        }
        val altBelow = english?.takeIf { !it.equals(chosen, ignoreCase = true) }
        return DirectBootTitleSpec(
            primaryTitle = chosen,
            altEnglishBelow = altBelow,
            englishOnlyCentered = false,
        )
    }

    /**
     * Re-arms every upcoming alarm directly from Device-Encrypted storage using the exact same
     * URI & requestCode as [ScheduleNotifications], so alarms reappear immediately after reboot
     * even before the user unlocks the phone.
     */
    fun rearmFromDirectBoot(context: Context, action: String): Int = synchronized(lock) {
        val p = runCatching { prefs(context) }.getOrNull() ?: return@synchronized 0
        val raw = p.getString(KEY_ALARMS, null).orEmpty()
        if (raw.isBlank()) return@synchronized 0
        val alarms = runCatching {
            json.decodeFromString<List<DirectBootAlarm>>(raw)
        }.getOrDefault(emptyList())
        if (alarms.isEmpty()) return@synchronized 0

        val delayMinutes = p.getLong(KEY_DELAY_MINUTES, 0L)
        val delivered = p.getStringSet(KEY_DELIVERED, emptySet())?.toSet().orEmpty()
        val nowSeconds = System.currentTimeMillis() / MILLIS_PER_SECOND
        val exactAllowed = canScheduleExactAlarmsDirectBoot(context)
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return@synchronized 0

        var armedCount = 0
        alarms.forEach { alarm ->
            val triggerAtSeconds = AiringAlertPolicy.notifyAtSeconds(alarm.airingAt, delayMinutes)
            if (triggerAtSeconds <= nowSeconds) return@forEach
            val titles = listOfNotNull(
                alarm.title,
                alarm.titleEnglish,
                alarm.titleRomaji,
                alarm.titleNative,
            )
            if (canonicalKeys(alarm.mediaId, alarm.episode, titles).any { it in delivered }) {
                return@forEach
            }

            val reqCode = alarmKey(alarm.mediaId, alarm.episode).hashCode()
            val dataUri = Uri.parse("hikaru://schedule-alarm/${alarm.mediaId}/${alarm.episode}")
            val intent = Intent(context, ScheduleAlarmReceiver::class.java).apply {
                data = dataUri
                putExtra(ScheduleAlarmReceiver.EXTRA_MEDIA_ID, alarm.mediaId)
                putExtra(ScheduleAlarmReceiver.EXTRA_EPISODE, alarm.episode)
                putExtra(ScheduleAlarmReceiver.EXTRA_TITLE, alarm.title)
                putExtra(ScheduleAlarmReceiver.EXTRA_TITLE_ENGLISH, alarm.titleEnglish)
                putExtra(ScheduleAlarmReceiver.EXTRA_TITLE_ROMAJI, alarm.titleRomaji)
                putExtra(ScheduleAlarmReceiver.EXTRA_TITLE_NATIVE, alarm.titleNative)
                putExtra(ScheduleAlarmReceiver.EXTRA_COVER_URL, alarm.coverUrl)
                putExtra(ScheduleAlarmReceiver.EXTRA_TOTAL_EPISODES, alarm.totalEpisodes ?: -1)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val showIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val showPendingIntent = PendingIntent.getActivity(
                context,
                reqCode,
                showIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val triggerAtMillis = triggerAtSeconds * MILLIS_PER_SECOND
            val ok = runCatching {
                if (exactAllowed) {
                    val info = AlarmManager.AlarmClockInfo(triggerAtMillis, showPendingIntent)
                    alarmManager.setAlarmClock(info, pendingIntent)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
                }
            }.recoverCatching {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
            }.isSuccess
            if (ok) armedCount++
        }

        runCatching {
            p.edit()
                .putLong(KEY_LAST_BOOT_RESTORE_MS, System.currentTimeMillis())
                .putInt(KEY_LAST_BOOT_RESTORE_COUNT, armedCount)
                .putString(KEY_LAST_BOOT_ACTION, action.substringAfterLast('.'))
                .commit()
        }
        armedCount
    }

    fun getStatusSnapshot(context: Context): StatusSnapshot = synchronized(lock) {
        val p = runCatching { prefs(context) }.getOrNull()
            ?: return@synchronized StatusSnapshot(0, 0L, 0, "")
        val raw = p.getString(KEY_ALARMS, null).orEmpty()
        val nowSeconds = System.currentTimeMillis() / MILLIS_PER_SECOND
        val delayMinutes = p.getLong(KEY_DELAY_MINUTES, 0L)
        val count = if (raw.isBlank()) {
            0
        } else {
            runCatching {
                json.decodeFromString<List<DirectBootAlarm>>(raw)
                    .count { AiringAlertPolicy.notifyAtSeconds(it.airingAt, delayMinutes) > nowSeconds }
            }.getOrDefault(0)
        }
        StatusSnapshot(
            protectedAlarmCount = count,
            lastBootRestoreMs = p.getLong(KEY_LAST_BOOT_RESTORE_MS, 0L),
            lastBootRestoreCount = p.getInt(KEY_LAST_BOOT_RESTORE_COUNT, 0),
            lastBootAction = p.getString(KEY_LAST_BOOT_ACTION, "").orEmpty(),
        )
    }
}
