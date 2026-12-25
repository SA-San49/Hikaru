package mihon.feature.airingschedule

import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum
import tachiyomi.domain.library.model.PosterResolutionPreset

@Suppress("TooManyFunctions")
class SchedulePreferences(
    private val preferenceStore: PreferenceStore,
) {
    enum class TitleLanguage { USER_PREFERRED, ENGLISH, ROMAJI, NATIVE }
    enum class ScheduleSource { ANILIST, LIVECHART }
    enum class AutoRefreshFrequency {
        EVERY_1_DAY,
        EVERY_2_DAYS,
        EVERY_3_DAYS,
        EVERY_4_DAYS,
        EVERY_5_DAYS,
        EVERY_6_DAYS,
        EVERY_7_DAYS,
    }
    enum class ViewMode { WEEKLY, MONTHLY }

    fun viewMode() = preferenceStore.getEnum(
        "schedule_view_mode",
        ViewMode.WEEKLY,
    )

    fun showOnlyLibrary() = preferenceStore.getBoolean(
        "schedule_show_only_favorite_sources",
        false,
    )

    fun titleLanguage() = preferenceStore.getEnum(
        "schedule_title_language",
        TitleLanguage.USER_PREFERRED,
    )

    fun primarySource() = preferenceStore.getEnum(
        "schedule_primary_source",
        ScheduleSource.ANILIST,
    )

    fun lastActiveScheduleSource() = preferenceStore.getString(
        "schedule_last_active_source",
        "",
    )

    fun lastScheduleSourceStatus() = preferenceStore.getString(
        "schedule_last_source_status",
        "",
    )

    fun lastScheduleSourceWorking() = preferenceStore.getBoolean(
        "schedule_last_source_working",
        true,
    )

    fun lastScheduleSourceCheckedAt() = preferenceStore.getLong(
        "schedule_last_source_checked_at",
        0L,
    )

    fun showAdultContent() = preferenceStore.getBoolean(
        "schedule_show_adult_content",
        false,
    )

    fun adaptivePosterResolution() = preferenceStore.getBoolean(
        "schedule_adaptive_poster_resolution",
        false,
    )

    fun adaptivePosterResolutionPreset() = preferenceStore.getEnum(
        "schedule_adaptive_poster_resolution_preset",
        PosterResolutionPreset.AUTO,
    )

    fun posterCardScalePercent() = preferenceStore.getInt(
        "schedule_poster_card_scale_percent",
        DEFAULT_POSTER_CARD_SCALE_PERCENT,
    )

    /**
     * User-entered custom upload delay in minutes (stored as a string for EditTextPreference).
     * 0 means official air time (no shift); positive values mean later; negative values mean early.
     */
    fun customUploadDelayMinutes() = preferenceStore.getString(
        "schedule_custom_delay_minutes",
        "0",
    )

    fun effectiveCustomDelayMinutes(): Long? =
        parseCustomDelayMinutes(customUploadDelayMinutes().get()).takeIf { it != 0L }

    fun scheduleAutoRefreshEnabled() = preferenceStore.getBoolean(
        "schedule_auto_refresh_enabled",
        true,
    )

    fun scheduleAutoRefreshFrequency() = preferenceStore.getEnum(
        "schedule_auto_refresh_frequency",
        AutoRefreshFrequency.EVERY_7_DAYS,
    )

    fun scheduleLastAutoRefresh() = preferenceStore.getLong(
        "schedule_last_auto_refresh",
        0L,
    )

    fun preloadNextWeekSchedule() = preferenceStore.getBoolean(
        "schedule_preload_next_week",
        false,
    )

    /** Media ids for which the user wants a single alert for the next upcoming episode. */
    fun notifyOnceMediaIds() = preferenceStore.getStringSet(
        "schedule_notify_once_media_ids",
        emptySet(),
    )

    /** Media ids for which the user wants alerts for every episode until the series finishes. */
    fun notifySeriesMediaIds() = preferenceStore.getStringSet(
        "schedule_notify_series_media_ids",
        emptySet(),
    )

    /**
     * Legacy composite "mediaId:episode" keys for alarms scheduled by older builds. New alarms
     * are tracked in [pendingScheduleAlarms]; this set is only read so old alarms can still be
     * cancelled after an update.
     */
    fun scheduledAlarmKeys() = preferenceStore.getStringSet(
        "schedule_scheduled_alarm_keys",
        emptySet(),
    )

    /**
     * JSON map of "mediaId:episode" -> pending alarm (full schedule entry + trigger time).
     */
    fun pendingScheduleAlarms() = preferenceStore.getString(
        "schedule_pending_alarms_v2",
        "{}",
    )

    /**
     * JSON map of "mediaId" -> title metadata + optional resolved AniList id so single-tap
     * and long-press bells survive switching primary source between AniList and LiveChart.
     */
    fun notifySubscriptionsMeta() = preferenceStore.getString(
        "schedule_notify_subscriptions_meta_v1",
        "{}",
    )

    /**
     * Tracks "mediaId:episode" keys that already posted a schedule alert so redundant
     * AlarmManager / WorkManager / overdue-recovery triggers never double-post.
     */
    fun deliveredScheduleAlarmKeys() = preferenceStore.getStringSet(
        "schedule_delivered_alarm_keys_v1",
        emptySet(),
    )

    /**
     * JSON list of the user's manual schedule picks.
     */
    fun manualMatches() = preferenceStore.getString(
        "schedule_manual_matches_v1",
        "[]",
    )

    fun recordFetchResult(result: ScheduleFetchResult) {
        val activeName = sourceLabel(result.activeSource)
        val requestedName = sourceLabel(result.requestedSource)
        lastActiveScheduleSource().set(result.activeSource.name)
        lastScheduleSourceCheckedAt().set(result.fetchedAtMillis)
        if (!result.usedFallback) {
            lastScheduleSourceWorking().set(true)
            lastScheduleSourceStatus().set("Working (${result.entries.size} episodes loaded)")
        } else {
            lastScheduleSourceWorking().set(false)
            val reason = result.primaryError?.takeIf { it.isNotBlank() } ?: "unavailable"
            lastScheduleSourceStatus().set(
                "Using $activeName (fallback) • $requestedName failed: $reason",
            )
        }
    }

    fun recordFetchFailure(requestedSource: ScheduleSource, errorMessage: String?) {
        lastActiveScheduleSource().set(requestedSource.name)
        lastScheduleSourceWorking().set(false)
        lastScheduleSourceCheckedAt().set(System.currentTimeMillis())
        val reason = errorMessage?.take(120)?.takeIf { it.isNotBlank() } ?: "Connection failed"
        lastScheduleSourceStatus().set("Not working • $reason")
    }

    companion object {
        const val MIN_POSTER_CARD_SCALE_PERCENT = 25
        const val MAX_POSTER_CARD_SCALE_PERCENT = 180
        const val DEFAULT_POSTER_CARD_SCALE_PERCENT = 100
        const val POSTER_CARD_SCALE_STEP_PERCENT = 5

        fun clampPosterCardScalePercent(percent: Int): Int =
            percent.coerceIn(MIN_POSTER_CARD_SCALE_PERCENT, MAX_POSTER_CARD_SCALE_PERCENT)

        fun parseCustomDelayMinutes(raw: String): Long =
            raw.trim().toLongOrNull()?.coerceIn(-24 * 60L, 24 * 60L) ?: 0L

        fun adjustedAirTime(officialAirAt: Long, delayMinutes: Long): Long =
            officialAirAt + (delayMinutes * 60L)

        fun sourceLabel(source: ScheduleSource): String = when (source) {
            ScheduleSource.ANILIST -> "AniList"
            ScheduleSource.LIVECHART -> "LiveChart"
        }
    }
}
