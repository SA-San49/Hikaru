package mihon.feature.airingschedule.notification

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import eu.kanade.tachiyomi.data.notification.Notifications
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mihon.feature.airingschedule.AiringScheduleEntry
import eu.kanade.tachiyomi.ui.main.MainActivity
import mihon.feature.airingschedule.SchedulePreferences
import mihon.feature.airingschedule.util.ScheduleTitleMatcher
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Manages the notification bells ("notify next episode" and "notify every episode") in the
 * Schedule tab. Notifications are delivered by [ScheduleAlarmReceiver] and backed up by
 * [ScheduleBackupAlertWorker] so alerts fire reliably even when the app is closed.
 */
@Suppress("TooManyFunctions")
object ScheduleNotifications {

    private val schedulePreferences: SchedulePreferences by lazy { Injekt.get() }
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()

    @Volatile
    private var lastAppContext: Context? = null

    private fun rememberContext(context: Context) {
        lastAppContext = context.applicationContext
    }

    private fun syncDirectBootMirrorLocked(
        context: Context?,
        pendingMap: Map<String, PendingAlarm>? = null,
        replaceDelivered: Boolean = false,
    ) {
        val ctx = context?.applicationContext ?: lastAppContext ?: return
        val map = pendingMap ?: readPending()
        val langEnum = runCatching { schedulePreferences.titleLanguage().get() }
            .getOrDefault(SchedulePreferences.TitleLanguage.USER_PREFERRED)
        val alarms = map.values.map { p ->
            val e = p.entry
            ScheduleDirectBootStore.DirectBootAlarm(
                mediaId = e.mediaId,
                episode = e.episode,
                airingAt = e.airingAt,
                totalEpisodes = e.totalEpisodes,
                title = e.displayTitle(langEnum).ifBlank { e.titleUserPreferred },
                titleEnglish = e.titleEnglish,
                titleRomaji = e.titleRomaji,
                titleNative = e.titleNative,
                coverUrl = e.coverImageUrl,
            )
        }
        val source = runCatching { schedulePreferences.primarySource().get().name }
            .getOrDefault(SchedulePreferences.ScheduleSource.ANILIST.name)
        val delivered = runCatching { schedulePreferences.deliveredScheduleAlarmKeys().get() }
            .getOrDefault(emptySet())
        ScheduleDirectBootStore.saveSnapshot(
            context = ctx,
            alarms = alarms,
            delayMinutes = currentDelayMinutes() ?: 0L,
            primarySource = source,
            titleLanguage = langEnum.name,
            deliveredKeys = delivered,
            replaceDelivered = replaceDelivered,
        )
    }

    fun syncDirectBootMirror(context: Context) = locked {
        rememberContext(context)
        syncDirectBootMirrorLocked(context)
    }

    private fun mergeDirectBootDeliveredLocked(context: Context) {
        val deDelivered = ScheduleDirectBootStore.readDeliveredKeys(context)
        if (deDelivered.isEmpty()) return
        val pref = schedulePreferences.deliveredScheduleAlarmKeys()
        val existing = pref.get()
        if (deDelivered.all { it in existing }) return
        val merged = LinkedHashSet<String>(existing.size + deDelivered.size)
        merged.addAll(existing)
        merged.addAll(deDelivered)
        pref.set(merged.toList().takeLast(MAX_DELIVERED_KEYS).toSet())
    }

    private inline fun <T> locked(crossinline block: () -> T): T = synchronized(lock) { block() }

    @Serializable
    data class PendingAlarm(
        val entry: AiringScheduleEntry,
        val triggerAtSeconds: Long,
    )

    @Serializable
    data class SubscriptionMeta(
        val mediaId: Int,
        val titles: List<String> = emptyList(),
        val resolvedAniListId: Int? = null,
    )

    fun alarmKey(mediaId: Int, episode: Int): String = "$mediaId:$episode"

    /**
     * Compact alphanumeric key that ignores spaces, punctuation, and case so LiveChart variants
     * like "Tantei wa Mou, Shindeiru. Season2" match AniList "Tantei wa Mou, Shindeiru. Season 2".
     */
    fun compactTitleKey(title: String?): String {
        if (title.isNullOrBlank()) return ""
        val sb = StringBuilder(title.length)
        for (ch in title) {
            if (ch.isLetterOrDigit()) sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    fun canonicalDedupKeys(
        mediaId: Int,
        episode: Int,
        titles: Collection<String> = emptyList(),
        resolvedAniListId: Int? = null,
    ): Set<String> {
        val keys = LinkedHashSet<String>(titles.size + 2)
        keys += alarmKey(mediaId, episode)
        if (resolvedAniListId != null && resolvedAniListId > 0) {
            keys += alarmKey(resolvedAniListId, episode)
        }
        titles.forEach { raw ->
            val compact = compactTitleKey(raw)
            if (compact.length >= 3) {
                keys += "t:$compact:$episode"
            }
        }
        return keys
    }

    private fun entriesReferToSameTitle(a: Collection<String>, b: Collection<String>): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        val aCompact = a.mapNotNull { compactTitleKey(it).takeIf { k -> k.length >= 3 } }.toSet()
        if (aCompact.isNotEmpty() && b.any { compactTitleKey(it) in aCompact }) return true
        return a.any { ScheduleTitleMatcher.matchesAny(it, b) }
    }

    fun requestCode(mediaId: Int, episode: Int): Int = alarmKey(mediaId, episode).hashCode()

    private fun backupRequestCode(mediaId: Int, episode: Int): Int =
        "${alarmKey(mediaId, episode)}:exact".hashCode()

    private fun alarmDataUri(mediaId: Int, episode: Int): Uri =
        Uri.parse("hikaru://schedule-alarm/$mediaId/$episode")

    private fun backupAlarmDataUri(mediaId: Int, episode: Int): Uri =
        Uri.parse("hikaru://schedule-alarm/$mediaId/$episode?mirror=exact")

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return alarmManager.canScheduleExactAlarms()
    }

    fun requestExactAlarmPermission(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${context.packageName}")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
        }
    }

    // region Timing

    fun currentDelayMinutes(): Long? =
        AiringAlertPolicy.effectiveDelayMinutes(
            customDelayMinutes = schedulePreferences.effectiveCustomDelayMinutes(),
        )

    fun notifyAtSeconds(entry: AiringScheduleEntry, delayMinutes: Long? = currentDelayMinutes()): Long =
        AiringAlertPolicy.notifyAtSeconds(entry.airingAt, delayMinutes)

    fun isUpcoming(entry: AiringScheduleEntry, delayMinutes: Long? = currentDelayMinutes()): Boolean =
        notifyAtSeconds(entry, delayMinutes) > nowSeconds()

    private fun nowSeconds(): Long = System.currentTimeMillis() / MILLIS_PER_SECOND

    // endregion

    // region Subscription state

    fun isOnce(mediaId: Int): Boolean = mediaId.toString() in schedulePreferences.notifyOnceMediaIds().get()

    fun isSeries(mediaId: Int): Boolean = mediaId.toString() in schedulePreferences.notifySeriesMediaIds().get()

    fun setOnce(mediaId: Int, enabled: Boolean) = locked {
        val pref = schedulePreferences.notifyOnceMediaIds()
        val key = mediaId.toString()
        pref.set(if (enabled) pref.get() + key else pref.get() - key)
        if (!enabled) pruneUnusedMetaLocked()
    }

    fun setSeries(mediaId: Int, enabled: Boolean) = locked {
        val pref = schedulePreferences.notifySeriesMediaIds()
        val key = mediaId.toString()
        pref.set(if (enabled) pref.get() + key else pref.get() - key)
        if (!enabled) pruneUnusedMetaLocked()
    }

    fun seriesMediaIds(): Set<Int> =
        schedulePreferences.notifySeriesMediaIds().get().mapNotNull { it.toIntOrNull() }.toSet()

    fun onceMediaIds(): Set<Int> =
        schedulePreferences.notifyOnceMediaIds().get().mapNotNull { it.toIntOrNull() }.toSet()

    fun hasActiveSeries(): Boolean = seriesMediaIds().isNotEmpty()

    private fun readMetaLocked(): MutableMap<String, SubscriptionMeta> = runCatching {
        json.decodeFromString<Map<String, SubscriptionMeta>>(schedulePreferences.notifySubscriptionsMeta().get())
    }.getOrDefault(emptyMap()).toMutableMap()

    private fun writeMetaLocked(map: Map<String, SubscriptionMeta>) {
        schedulePreferences.notifySubscriptionsMeta().set(json.encodeToString(map))
    }

    private fun candidateTitles(entry: AiringScheduleEntry): List<String> =
        ScheduleTitleMatcher.candidateTitlesFromEntry(entry).filter { it.isNotBlank() }.distinct()

    fun rememberMeta(entry: AiringScheduleEntry) = locked {
        val key = entry.mediaId.toString()
        val metaMap = readMetaLocked()
        val existing = metaMap[key]
        val mergedTitles = ((existing?.titles.orEmpty()) + candidateTitles(entry))
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(12)
        val aniListId = if (entry.mediaId > 0) entry.mediaId else existing?.resolvedAniListId
        metaMap[key] = SubscriptionMeta(
            mediaId = entry.mediaId,
            titles = mergedTitles,
            resolvedAniListId = aniListId,
        )
        writeMetaLocked(metaMap)
    }

    fun getMeta(mediaId: Int): SubscriptionMeta? = locked {
        readMetaLocked()[mediaId.toString()]
    }

    fun updateResolvedAniListId(mediaId: Int, aniListId: Int) = locked {
        if (aniListId <= 0) return@locked
        val key = mediaId.toString()
        val metaMap = readMetaLocked()
        val existing = metaMap[key] ?: SubscriptionMeta(mediaId = mediaId)
        if (existing.resolvedAniListId != aniListId) {
            metaMap[key] = existing.copy(resolvedAniListId = aniListId)
            writeMetaLocked(metaMap)
        }
    }

    private fun pruneUnusedMetaLocked() {
        val activeKeys = schedulePreferences.notifyOnceMediaIds().get() +
            schedulePreferences.notifySeriesMediaIds().get()
        val metaMap = readMetaLocked()
        val filtered = metaMap.filterKeys { it in activeKeys }
        if (filtered.size != metaMap.size) writeMetaLocked(filtered)
    }

    private fun matchingSubscribedIdsLocked(
        entry: AiringScheduleEntry,
        subscribedIds: Set<String>,
    ): Set<Int> {
        if (subscribedIds.isEmpty()) return emptySet()
        val matched = mutableSetOf<Int>()
        val directKey = entry.mediaId.toString()
        if (directKey in subscribedIds) {
            matched += entry.mediaId
        }
        val metaMap = readMetaLocked()
        val entryTitles = candidateTitles(entry)
        subscribedIds.forEach { rawId ->
            val id = rawId.toIntOrNull() ?: return@forEach
            val meta = metaMap[rawId] ?: return@forEach
            if (entry.mediaId > 0 && meta.resolvedAniListId == entry.mediaId) {
                matched += id
            } else if (meta.titles.isNotEmpty() && entriesReferToSameTitle(entryTitles, meta.titles)) {
                matched += id
            }
        }
        return matched
    }

    fun matchesSubscribedOnce(entry: AiringScheduleEntry): Boolean = locked {
        matchingSubscribedIdsLocked(entry, schedulePreferences.notifyOnceMediaIds().get()).isNotEmpty()
    }

    fun matchesSubscribedSeries(entry: AiringScheduleEntry): Boolean = locked {
        matchingSubscribedIdsLocked(entry, schedulePreferences.notifySeriesMediaIds().get()).isNotEmpty()
    }

    fun effectiveOnceIds(entries: List<AiringScheduleEntry>): Set<String> = locked {
        val once = schedulePreferences.notifyOnceMediaIds().get()
        if (once.isEmpty()) return@locked emptySet()
        val result = once.toMutableSet()
        entries.forEach { entry ->
            if (matchingSubscribedIdsLocked(entry, once).isNotEmpty()) {
                result += entry.mediaId.toString()
            }
        }
        result
    }

    fun effectiveSeriesIds(entries: List<AiringScheduleEntry>): Set<String> = locked {
        val series = schedulePreferences.notifySeriesMediaIds().get()
        if (series.isEmpty()) return@locked emptySet()
        val result = series.toMutableSet()
        entries.forEach { entry ->
            if (matchingSubscribedIdsLocked(entry, series).isNotEmpty()) {
                result += entry.mediaId.toString()
            }
        }
        result
    }

    fun matchingSeriesIds(entry: AiringScheduleEntry): Set<Int> = locked {
        matchingSubscribedIdsLocked(entry, schedulePreferences.notifySeriesMediaIds().get())
    }

    fun matchingOnceIds(entry: AiringScheduleEntry): Set<Int> = locked {
        matchingSubscribedIdsLocked(entry, schedulePreferences.notifyOnceMediaIds().get())
    }

    fun cancelMatching(context: Context, entry: AiringScheduleEntry) = locked {
        rememberContext(context)
        val oncePref = schedulePreferences.notifyOnceMediaIds()
        val seriesPref = schedulePreferences.notifySeriesMediaIds()
        val entryTitles = candidateTitles(entry)
        val pendingSnapshot = readPending()
        // Catch any orphaned pending alarms under another ID (e.g. legacy negative LiveChart ID)
        // that refer to the exact same anime title even if metaMap did not link them yet.
        val orphanPendingIds = pendingSnapshot.values
            .filter { p -> entriesReferToSameTitle(entryTitles, candidateTitles(p.entry)) }
            .map { it.entry.mediaId }
            .toSet()
        val ids = matchingSubscribedIdsLocked(entry, oncePref.get()) +
            matchingSubscribedIdsLocked(entry, seriesPref.get()) +
            orphanPendingIds +
            entry.mediaId
        val keySet = ids.map { it.toString() }.toSet()
        oncePref.set(oncePref.get() - keySet)
        seriesPref.set(seriesPref.get() - keySet)
        ids.forEach { id ->
            cancelAllForMediaLocked(context, id)
        }
        // Also clear title-scoped delivered keys for this entry so an explicit cancel + re-add
        // of an upcoming episode never gets suppressed as already delivered.
        val entryCompactSet = entryTitles.mapNotNull { compactTitleKey(it).takeIf { k -> k.length >= 3 } }.toSet()
        if (entryCompactSet.isNotEmpty()) {
            val delPref = schedulePreferences.deliveredScheduleAlarmKeys()
            val filtered = delPref.get().filterNot { k ->
                k.startsWith("t:") && k.substringAfter("t:").substringBeforeLast(':') in entryCompactSet
            }.toSet()
            if (filtered.size != delPref.get().size) delPref.set(filtered)
        }
        pruneUnusedMetaLocked()
        syncDirectBootMirrorLocked(context, replaceDelivered = true)
    }

    // endregion

    // region Pending alarm & dedup store

    private fun readPending(): MutableMap<String, PendingAlarm> = runCatching {
        json.decodeFromString<Map<String, PendingAlarm>>(schedulePreferences.pendingScheduleAlarms().get())
    }.getOrDefault(emptyMap()).toMutableMap()

    private fun writePending(map: Map<String, PendingAlarm>) {
        schedulePreferences.pendingScheduleAlarms().set(json.encodeToString(map))
        syncDirectBootMirrorLocked(null, map)
    }

    fun isDelivered(
        mediaId: Int,
        episode: Int,
        titles: Collection<String> = emptyList(),
        resolvedAniListId: Int? = null,
    ): Boolean = locked {
        val existing = schedulePreferences.deliveredScheduleAlarmKeys().get()
        val keys = canonicalDedupKeys(mediaId, episode, titles, resolvedAniListId)
        keys.any { it in existing }
    }

    fun markDeliveredIfNew(
        mediaId: Int,
        episode: Int,
        titles: Collection<String> = emptyList(),
        resolvedAniListId: Int? = null,
    ): Boolean = locked {
        val pref = schedulePreferences.deliveredScheduleAlarmKeys()
        val existing = pref.get()
        val keys = canonicalDedupKeys(mediaId, episode, titles, resolvedAniListId)
        if (keys.any { it in existing }) return@locked false
        val merged = LinkedHashSet<String>(existing.size + keys.size)
        merged.addAll(existing)
        merged.addAll(keys)
        val trimmed = merged.toList().takeLast(MAX_DELIVERED_KEYS).toSet()
        pref.set(trimmed)
        lastAppContext?.let { ctx ->
            ScheduleDirectBootStore.markDeliveredDirectBoot(ctx, mediaId, episode, titles)
        }
        true
    }

    fun unmarkDelivered(mediaId: Int, episode: Int) = locked {
        val key = alarmKey(mediaId, episode)
        val pref = schedulePreferences.deliveredScheduleAlarmKeys()
        val existing = pref.get()
        if (key in existing) {
            pref.set(existing - key)
        }
    }

    private fun isAlarmPendingInSystem(context: Context, mediaId: Int, episode: Int): Boolean {
        val primaryIntent = Intent(context, ScheduleAlarmReceiver::class.java).apply {
            data = alarmDataUri(mediaId, episode)
        }
        val primaryExists = PendingIntent.getBroadcast(
            context,
            requestCode(mediaId, episode),
            primaryIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) != null
        if (primaryExists) return true
        val backupIntent = Intent(context, ScheduleAlarmReceiver::class.java).apply {
            data = backupAlarmDataUri(mediaId, episode)
        }
        return PendingIntent.getBroadcast(
            context,
            backupRequestCode(mediaId, episode),
            backupIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) != null
    }

    private fun clearDeliveredForMediaLocked(mediaId: Int) {
        val prefix = "$mediaId:"
        val pref = schedulePreferences.deliveredScheduleAlarmKeys()
        val filtered = pref.get().filterNot { it.startsWith(prefix) }.toSet()
        if (filtered.size != pref.get().size) {
            pref.set(filtered)
        }
    }

    fun hasPendingAlarm(mediaId: Int): Boolean = locked {
        readPending().values.any { it.entry.mediaId == mediaId } ||
            schedulePreferences.scheduledAlarmKeys().get().any { it.startsWith("$mediaId:") }
    }

    fun pendingEpisodeFor(mediaId: Int): Int? = locked {
        readPending().values
            .filter { it.entry.mediaId == mediaId }
            .minByOrNull { it.triggerAtSeconds }
            ?.entry
            ?.episode
    }

    // endregion

    // region Arming / cancelling

    fun ensureScheduled(context: Context, entry: AiringScheduleEntry): Boolean = locked {
        rememberContext(context)
        val triggerAt = notifyAtSeconds(entry)
        if (triggerAt <= nowSeconds()) return@locked false

        val key = alarmKey(entry.mediaId, entry.episode)
        val pending = readPending()
        val entryTitles = candidateTitles(entry)
        val metaMap = readMetaLocked()

        // Cancel ANY duplicate pending alarm for the exact same (anime, episode) under another ID
        // (e.g. rapid AniList <-> LiveChart switching or cancel/re-add race conditions).
        val duplicateKeys = pending.entries.filter { (otherKey, otherAlarm) ->
            if (otherKey == key || otherAlarm.entry.episode != entry.episode) return@filter false
            val otherAniId = metaMap[otherAlarm.entry.mediaId.toString()]?.resolvedAniListId
                ?: otherAlarm.entry.mediaId.takeIf { it > 0 }
            val sameAniId = entry.mediaId > 0 && otherAniId == entry.mediaId
            sameAniId || entriesReferToSameTitle(entryTitles, candidateTitles(otherAlarm.entry))
        }.map { it.key }
        var removedDuplicates = false
        duplicateKeys.forEach { dupKey ->
            pending.remove(dupKey)?.let { dup ->
                cancelAlarm(context, dup.entry.mediaId, dup.entry.episode)
                removeKeysLocked(dup.entry.mediaId, dup.entry.episode)
                removedDuplicates = true
            }
        }
        if (removedDuplicates) {
            writePending(pending)
        }

        if (pending[key]?.triggerAtSeconds == triggerAt && isAlarmPendingInSystem(context, entry.mediaId, entry.episode)) {
            return@locked true
        }

        val armed = setAlarm(context, entry, triggerAt)
        if (armed) {
            pending[key] = PendingAlarm(entry, triggerAt)
            writePending(pending)
        }
        armed
    }

    private fun toPayload(entry: AiringScheduleEntry): ScheduleAlarmReceiver.AlertPayload {
        val titleLanguage = runCatching { schedulePreferences.titleLanguage().get() }
            .getOrDefault(SchedulePreferences.TitleLanguage.USER_PREFERRED)
        return ScheduleAlarmReceiver.AlertPayload(
            mediaId = entry.mediaId,
            episode = entry.episode,
            title = entry.displayTitle(titleLanguage).ifBlank { entry.titleUserPreferred },
            titleEnglish = entry.titleEnglish,
            titleRomaji = entry.titleRomaji,
            titleNative = entry.titleNative,
            coverUrl = entry.coverImageUrl,
            totalEpisodes = entry.totalEpisodes,
        )
    }

    private fun setAlarm(context: Context, entry: AiringScheduleEntry, triggerAtSeconds: Long): Boolean {
        val payload = toPayload(entry)
        val triggerAtMillis = triggerAtSeconds * MILLIS_PER_SECOND
        val delayMillis = (triggerAtMillis - System.currentTimeMillis()).coerceAtLeast(0L)

        // Only schedule a WorkManager backup if exact alarms aren't permitted (saves wakeups/battery).
        val exactAllowed = canScheduleExactAlarms(context)
        if (!exactAllowed) {
            ScheduleBackupAlertWorker.enqueue(context, payload, delayMillis)
        } else {
            ScheduleBackupAlertWorker.cancel(context, entry.mediaId, entry.episode)
        }

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return true
        val intent = Intent(context, ScheduleAlarmReceiver::class.java).apply {
            data = alarmDataUri(entry.mediaId, entry.episode)
            putExtra(ScheduleAlarmReceiver.EXTRA_MEDIA_ID, payload.mediaId)
            putExtra(ScheduleAlarmReceiver.EXTRA_EPISODE, payload.episode)
            putExtra(ScheduleAlarmReceiver.EXTRA_TITLE, payload.title)
            putExtra(ScheduleAlarmReceiver.EXTRA_TITLE_ENGLISH, payload.titleEnglish)
            putExtra(ScheduleAlarmReceiver.EXTRA_TITLE_ROMAJI, payload.titleRomaji)
            putExtra(ScheduleAlarmReceiver.EXTRA_TITLE_NATIVE, payload.titleNative)
            putExtra(ScheduleAlarmReceiver.EXTRA_COVER_URL, payload.coverUrl)
            putExtra(ScheduleAlarmReceiver.EXTRA_TOTAL_EPISODES, payload.totalEpisodes ?: -1)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode(entry.mediaId, entry.episode),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val showIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val showPendingIntent = PendingIntent.getActivity(
            context,
            requestCode(entry.mediaId, entry.episode),
            showIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val backupIntent = Intent(context, ScheduleAlarmReceiver::class.java).apply {
            data = backupAlarmDataUri(entry.mediaId, entry.episode)
            putExtra(ScheduleAlarmReceiver.EXTRA_MEDIA_ID, payload.mediaId)
            putExtra(ScheduleAlarmReceiver.EXTRA_EPISODE, payload.episode)
            putExtra(ScheduleAlarmReceiver.EXTRA_TITLE, payload.title)
            putExtra(ScheduleAlarmReceiver.EXTRA_TITLE_ENGLISH, payload.titleEnglish)
            putExtra(ScheduleAlarmReceiver.EXTRA_TITLE_ROMAJI, payload.titleRomaji)
            putExtra(ScheduleAlarmReceiver.EXTRA_TITLE_NATIVE, payload.titleNative)
            putExtra(ScheduleAlarmReceiver.EXTRA_COVER_URL, payload.coverUrl)
            putExtra(ScheduleAlarmReceiver.EXTRA_TOTAL_EPISODES, payload.totalEpisodes ?: -1)
        }
        val backupPendingIntent = PendingIntent.getBroadcast(
            context,
            backupRequestCode(entry.mediaId, entry.episode),
            backupIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return runCatching {
            if (exactAllowed) {
                val alarmClockInfo = AlarmManager.AlarmClockInfo(triggerAtMillis, showPendingIntent)
                alarmManager.setAlarmClock(alarmClockInfo, pendingIntent)
                // Cancel any legacy +15s duplicate mirror alarm left over from older versions.
                runCatching {
                    alarmManager.cancel(backupPendingIntent)
                    backupPendingIntent.cancel()
                }
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
            }
        }.recoverCatching {
            // Fallback in case a custom OEM ROM throws SecurityException on setAlarmClock.
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
        }.isSuccess
    }

    private fun cancelAlarm(context: Context, mediaId: Int, episode: Int) {
        ScheduleBackupAlertWorker.cancel(context, mediaId, episode)
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, ScheduleAlarmReceiver::class.java).apply {
            data = alarmDataUri(mediaId, episode)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode(mediaId, episode),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching {
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
        }
        val backupIntent = Intent(context, ScheduleAlarmReceiver::class.java).apply {
            data = backupAlarmDataUri(mediaId, episode)
        }
        val backupPendingIntent = PendingIntent.getBroadcast(
            context,
            backupRequestCode(mediaId, episode),
            backupIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching {
            alarmManager.cancel(backupPendingIntent)
            backupPendingIntent.cancel()
        }
    }

    fun cancel(context: Context, entry: AiringScheduleEntry) = locked {
        rememberContext(context)
        cancelAlarm(context, entry.mediaId, entry.episode)
        removeKeysLocked(entry.mediaId, entry.episode)
    }

    fun cancelAllForMedia(context: Context, mediaId: Int) = locked {
        cancelAllForMediaLocked(context, mediaId)
    }

    private fun cancelAllForMediaLocked(context: Context, mediaId: Int) {
        val pending = readPending()
        val episodes = pending.values.filter { it.entry.mediaId == mediaId }.map { it.entry.episode } +
            schedulePreferences.scheduledAlarmKeys().get()
                .filter { it.startsWith("$mediaId:") }
                .mapNotNull { it.substringAfter(':').toIntOrNull() }
        episodes.distinct().forEach { episode ->
            cancelAlarm(context, mediaId, episode)
            removeKeysLocked(mediaId, episode)
        }
        clearDeliveredForMediaLocked(mediaId)
    }

    fun cancelAllForMedia(context: Context, mediaId: Int, entries: List<AiringScheduleEntry>) {
        entries.filter { it.mediaId == mediaId }.forEach { cancel(context, it) }
        cancelAllForMedia(context, mediaId)
    }

    fun removeAlarmKey(mediaId: Int, episode: Int) = locked { removeKeysLocked(mediaId, episode) }

    private fun removeKeysLocked(mediaId: Int, episode: Int) {
        val key = alarmKey(mediaId, episode)
        val pending = readPending()
        if (pending.remove(key) != null) writePending(pending)
        val legacy = schedulePreferences.scheduledAlarmKeys().get()
        if (key in legacy) schedulePreferences.scheduledAlarmKeys().set(legacy - key)
    }

    private fun rearmAndCollectOverdueLocked(context: Context): List<ScheduleAlarmReceiver.AlertPayload> {
        rememberContext(context)
        mergeDirectBootDeliveredLocked(context)
        val pending = readPending()
        val delay = currentDelayMinutes()
        val now = nowSeconds()
        val updated = mutableMapOf<String, PendingAlarm>()
        val overdue = mutableListOf<ScheduleAlarmReceiver.AlertPayload>()
        val delivered = schedulePreferences.deliveredScheduleAlarmKeys().get()
        val rearmMeta = readMetaLocked()
        fun metaMapForRearm(id: Int): Int? = rearmMeta[id.toString()]?.resolvedAniListId

        pending.forEach { (key, alarm) ->
            val triggerAt = AiringAlertPolicy.notifyAtSeconds(alarm.entry.airingAt, delay)
            when {
                triggerAt > now -> {
                    if (alarm.triggerAtSeconds != triggerAt || !isAlarmPendingInSystem(context, alarm.entry.mediaId, alarm.entry.episode)) {
                        cancelAlarm(context, alarm.entry.mediaId, alarm.entry.episode)
                    }
                    if (setAlarm(context, alarm.entry, triggerAt)) {
                        updated[key] = PendingAlarm(alarm.entry, triggerAt)
                    }
                }
                AiringAlertPolicy.isWithinMissedGrace(triggerAt, now) &&
                    key !in delivered &&
                    canonicalDedupKeys(
                        alarm.entry.mediaId,
                        alarm.entry.episode,
                        candidateTitles(alarm.entry),
                        metaMapForRearm(alarm.entry.mediaId),
                    ).none { it in delivered } -> {
                    // Cancel stale future alarm in case delay was shortened past now.
                    cancelAlarm(context, alarm.entry.mediaId, alarm.entry.episode)
                    val payload = toPayload(alarm.entry)
                    val payloadKeys = canonicalDedupKeys(
                        payload.mediaId,
                        payload.episode,
                        listOfNotNull(payload.title, payload.titleEnglish, payload.titleRomaji, payload.titleNative),
                    )
                    if (overdue.none { existing ->
                            canonicalDedupKeys(
                                existing.mediaId,
                                existing.episode,
                                listOfNotNull(existing.title, existing.titleEnglish, existing.titleRomaji, existing.titleNative),
                            ).any { it in payloadKeys }
                        }
                    ) {
                        overdue.add(payload)
                    }
                }
                else -> {
                    cancelAlarm(context, alarm.entry.mediaId, alarm.entry.episode)
                }
            }
        }
        writePending(updated)
        syncDirectBootMirrorLocked(context, updated)

        val legacy = schedulePreferences.scheduledAlarmKeys().get()
        val armedMedia = updated.values.map { it.entry.mediaId.toString() }.toSet() +
            legacy.map { it.substringBefore(':') }.toSet()
        val armedEntries = updated.values.map { it.entry }
        val metaMap = readMetaLocked()
        val oncePref = schedulePreferences.notifyOnceMediaIds()
        val once = oncePref.get()
        val stillArmed = once.filter { rawId ->
            if (rawId in armedMedia) return@filter true
            val meta = metaMap[rawId] ?: return@filter false
            armedEntries.any { armed ->
                (armed.mediaId > 0 && meta.resolvedAniListId == armed.mediaId) ||
                    (meta.titles.isNotEmpty() && candidateTitles(armed).any { ScheduleTitleMatcher.matchesAny(it, meta.titles) })
            }
        }.toSet()
        if (stillArmed.size != once.size) {
            oncePref.set(stillArmed)
            pruneUnusedMetaLocked()
        }

        return overdue
    }

    /** Returns how many pending/overdue alarms were processed (used by Settings toast). */
    fun rearmAll(context: Context): Int {
        val overdue = locked { rearmAndCollectOverdueLocked(context) }
        overdue.forEach { payload ->
            ScheduleBackupAlertWorker.enqueue(context, payload, delayMillis = 0L)
        }
        return locked { readPending().size } + overdue.size
    }

    /**
     * Migrates a once/series bell subscription and its metadata from [staleMediaId] to
     * [newEntry.mediaId] when switching between LiveChart and AniList, then cancels any stale
     * pending alarm under the old id so the bell UI stays synced and cancellable.
     */
    fun migrateCrossSourceAlarm(context: Context, staleMediaId: Int, newEntry: AiringScheduleEntry) = locked {
        val oldKey = staleMediaId.toString()
        val newKey = newEntry.mediaId.toString()
        val metaMap = readMetaLocked()
        val oldMeta = metaMap[oldKey]
        val newMeta = metaMap[newKey]
        val mergedTitles = ((oldMeta?.titles.orEmpty()) + (newMeta?.titles.orEmpty()) + candidateTitles(newEntry))
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(12)
        val resolvedAniListId = when {
            newEntry.mediaId > 0 -> newEntry.mediaId
            oldMeta?.resolvedAniListId != null && oldMeta.resolvedAniListId > 0 -> oldMeta.resolvedAniListId
            newMeta?.resolvedAniListId != null && newMeta.resolvedAniListId > 0 -> newMeta.resolvedAniListId
            else -> null
        }
        metaMap[newKey] = SubscriptionMeta(
            mediaId = newEntry.mediaId,
            titles = mergedTitles,
            resolvedAniListId = resolvedAniListId,
        )
        if (staleMediaId != newEntry.mediaId) {
            val oncePref = schedulePreferences.notifyOnceMediaIds()
            val onceSet = oncePref.get()
            if (oldKey in onceSet) {
                oncePref.set((onceSet - oldKey) + newKey)
            }
            val seriesPref = schedulePreferences.notifySeriesMediaIds()
            val seriesSet = seriesPref.get()
            if (oldKey in seriesSet) {
                seriesPref.set((seriesSet - oldKey) + newKey)
            }
            metaMap.remove(oldKey)
            writeMetaLocked(metaMap)
            cancelAllForMediaLocked(context, staleMediaId)
        } else {
            writeMetaLocked(metaMap)
        }
    }

    /** Cancels any stale alarm held under a different mediaId (e.g. LiveChart vs AniList). */
    fun replaceCrossSourceAlarm(context: Context, staleMediaId: Int, newEntry: AiringScheduleEntry) {
        migrateCrossSourceAlarm(context, staleMediaId, newEntry)
    }

    private fun hasUnarmedSeriesLocked(): Boolean {
        val seriesIds = seriesMediaIds()
        if (seriesIds.isEmpty()) return false
        val now = nowSeconds()
        val pendingValues = readPending().values.filter { it.triggerAtSeconds > now }
        val metaMap = readMetaLocked()
        return seriesIds.any { id ->
            val meta = metaMap[id.toString()]
            pendingValues.none { p ->
                p.entry.mediaId == id ||
                    (p.entry.mediaId > 0 && meta?.resolvedAniListId == p.entry.mediaId) ||
                    (meta != null && meta.titles.isNotEmpty() && candidateTitles(p.entry).any { ScheduleTitleMatcher.matchesAny(it, meta.titles) })
            }
        }
    }

    fun restore(context: Context) {
        rearmAll(context)
        if (seriesMediaIds().isNotEmpty()) {
            AiringAlertSyncWorker.ensurePeriodic(context)
            if (locked { hasUnarmedSeriesLocked() }) {
                AiringAlertSyncWorker.enqueueNow(context)
            }
        } else {
            AiringAlertSyncWorker.cancelAll(context)
        }
    }

    suspend fun restoreAsync(context: Context) {
        val overdue = locked { rearmAndCollectOverdueLocked(context) }
        overdue.forEach { payload ->
            runCatching { ScheduleAlarmReceiver.deliverScheduleAlert(context.applicationContext, payload) }
        }
        if (seriesMediaIds().isNotEmpty()) {
            AiringAlertSyncWorker.ensurePeriodic(context)
            if (locked { hasUnarmedSeriesLocked() }) {
                AiringAlertSyncWorker.enqueueNow(context)
            }
        } else {
            AiringAlertSyncWorker.cancelAll(context)
        }
    }

    // endregion

    // region Lifecycle hooks

    fun onAlarmFired(context: Context, mediaId: Int, episode: Int, totalEpisodes: Int?) {
        cancelAlarm(context, mediaId, episode)
        removeAlarmKey(mediaId, episode)
        if (isOnce(mediaId) && !hasPendingAlarm(mediaId)) {
            setOnce(mediaId, false)
        }
        if (mediaId > 0) {
            locked {
                val oncePref = schedulePreferences.notifyOnceMediaIds()
                val metaMap = readMetaLocked()
                val resolvedMatches = oncePref.get().filter { rawId ->
                    metaMap[rawId]?.resolvedAniListId == mediaId &&
                        rawId.toIntOrNull()?.let { id ->
                            !readPending().values.any { it.entry.mediaId == id }
                        } == true
                }.toSet()
                if (resolvedMatches.isNotEmpty()) {
                    oncePref.set(oncePref.get() - resolvedMatches)
                    pruneUnusedMetaLocked()
                }
            }
        }
        val matchingSeries = locked {
            val series = schedulePreferences.notifySeriesMediaIds().get()
            val metaMap = readMetaLocked()
            val ids = mutableSetOf<Int>()
            if (mediaId.toString() in series) ids += mediaId
            series.forEach { rawId ->
                val meta = metaMap[rawId] ?: return@forEach
                if (mediaId > 0 && meta.resolvedAniListId == mediaId) {
                    rawId.toIntOrNull()?.let { ids += it }
                }
            }
            ids
        }
        if (matchingSeries.isNotEmpty()) {
            if (AiringAlertPolicy.isFinalEpisode(episode, totalEpisodes)) {
                matchingSeries.forEach { endSeries(context, it) }
                if (mediaId !in matchingSeries) cancelAllForMedia(context, mediaId)
            } else {
                AiringAlertSyncWorker.enqueueNow(context, initialDelayMinutes = NEXT_EPISODE_LOOKUP_DELAY_MIN)
            }
        }
    }

    fun markHandledEarly(context: Context, entry: AiringScheduleEntry) {
        cancel(context, entry)
        if (isOnce(entry.mediaId) && !hasPendingAlarm(entry.mediaId)) {
            setOnce(entry.mediaId, false)
        }
        if (isSeries(entry.mediaId)) {
            AiringAlertSyncWorker.enqueueNow(context, initialDelayMinutes = NEXT_EPISODE_LOOKUP_DELAY_MIN)
        }
    }

    fun endSeries(context: Context, mediaId: Int) {
        setSeries(mediaId, false)
        cancelAllForMedia(context, mediaId)
        if (seriesMediaIds().isEmpty()) AiringAlertSyncWorker.cancelAll(context)
    }

    // endregion

    fun notificationId(mediaId: Int, episode: Int): Int {
        return Notifications.ID_AIRING_SCHEDULE_BASE -
            ((requestCode(mediaId, episode) and Int.MAX_VALUE) % NOTIFICATION_ID_SPAN)
    }

    fun dismissNotification(context: Context, mediaId: Int, episode: Int) {
        val notifId = notificationId(mediaId, episode)
        NotificationManagerCompat.from(context).cancel(notifId)
    }

    private const val NEXT_EPISODE_LOOKUP_DELAY_MIN = 3L
    private const val MILLIS_PER_SECOND = 1000L
    private const val MAX_DELIVERED_KEYS = 600
    private const val NOTIFICATION_ID_SPAN = 10000
}
