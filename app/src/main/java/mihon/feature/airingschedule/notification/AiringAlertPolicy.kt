package mihon.feature.airingschedule.notification

/**
 * Pure decision logic for the Schedule tab notification bell. Kept free of Android/Injekt
 * dependencies so it can be unit tested.
 */
object AiringAlertPolicy {

    const val MISSED_ALARM_GRACE_SECONDS: Long = 12L * 3600L
    private const val SECONDS_PER_MINUTE = 60L

    /** What the background sync should do with a "notify every episode" subscription. */
    enum class SeriesDecision {
        /** Arm an alarm for the next known episode. */
        SCHEDULE,

        /** Series is still running but no next airing date is known yet (hiatus, TBA). Keep it. */
        WAIT,

        /** Series has finished or was cancelled: drop the subscription. */
        END,
    }

    private val ENDED_STATUSES = setOf("FINISHED", "CANCELLED")

    fun seriesDecision(status: String?, nextEpisode: Int?): SeriesDecision = when {
        status?.uppercase() in ENDED_STATUSES -> SeriesDecision.END
        nextEpisode != null -> SeriesDecision.SCHEDULE
        else -> SeriesDecision.WAIT
    }

    /** True when [episode] is the last episode of a show with a known episode count. */
    fun isFinalEpisode(episode: Int, totalEpisodes: Int?): Boolean =
        totalEpisodes != null && totalEpisodes > 0 && episode >= totalEpisodes

    /**
     * Mirrors the delay the Schedule card applies to its countdown: returns the user-configured
     * custom delay when non-zero, or null when no delay applies (countdown == official air time).
     */
    fun effectiveDelayMinutes(customDelayMinutes: Long?): Long? =
        customDelayMinutes?.takeIf { it != 0L }

    /** Epoch second at which the alert should fire: the same moment the card countdown hits zero. */
    fun notifyAtSeconds(officialAiringAt: Long, delayMinutes: Long?): Long =
        if (delayMinutes == null) officialAiringAt else officialAiringAt + delayMinutes * SECONDS_PER_MINUTE

    /**
     * Only suppress a schedule notification if the user has already watched the episode;
     * metadata sync (`dateFetch > 0`) must never silence an airing notification.
     */
    fun shouldSkipNotificationForLibraryEpisode(seen: Boolean): Boolean = seen

    /**
     * Returns true when a missed alarm's trigger time fell within the grace window so
     * reboot/Doze recovery still notifies the user instead of silently dropping it.
     */
    fun isWithinMissedGrace(
        triggerAtSeconds: Long,
        nowSeconds: Long,
        graceSeconds: Long = MISSED_ALARM_GRACE_SECONDS,
    ): Boolean = nowSeconds >= triggerAtSeconds && (nowSeconds - triggerAtSeconds) <= graceSeconds
}
