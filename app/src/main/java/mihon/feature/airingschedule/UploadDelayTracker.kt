package mihon.feature.airingschedule

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import kotlin.math.roundToLong

/**
 * Manages learned upload delay per source.
 * A "delay" is how many minutes after AniList's official air time a source typically
 * makes an episode available. Negative values mean the source is early.
 *
 * Delays are stored as a JSON map: { "sourceId" : averageDelayMinutes }
 */
class UploadDelayTracker {

    private val prefs: SchedulePreferences by injectLazy()
    private val json: Json by injectLazy()

    /** Returns all stored delays (sourceId -> delay in minutes). */
    fun getDelays(): Map<String, Long> {
        val raw = prefs.sourceUploadDelays().get()
        return try {
            val obj = json.parseToJsonElement(raw) as? JsonObject ?: return emptyMap()
            obj.entries.associate { (k, v) -> k to v.jsonPrimitive.long }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /** Returns the stored delay for a single source, or null if unknown. */
    fun getDelay(sourceId: String): Long? = getDelays()[sourceId]

    /**
     * Records a new data point for a source.
     * [observedDelayMinutes] = time the episode appeared on the source minus AniList air time,
     * expressed in minutes. Uses an exponential moving average (alpha=0.4) to smooth samples.
     */
    fun recordObservation(sourceId: String, observedDelayMinutes: Long) {
        val delays = getDelays().toMutableMap()
        val prev = delays[sourceId]
        val updated = if (prev == null) {
            observedDelayMinutes
        } else {
            ((EMA_PREV_WEIGHT * prev) + (EMA_NEW_WEIGHT * observedDelayMinutes)).roundToLong()
        }
        delays[sourceId] = updated
        saveDelays(delays)
        logcat(LogPriority.DEBUG) { "UploadDelayTracker: Source $sourceId delay updated to ${updated}min" }
    }

    /**
     * Batch-records observations for multiple (sourceId, delayMinutes) pairs in a single
     * read -> update -> write cycle, avoiding repeated disk I/O for each entry.
     */
    fun recordObservations(observations: List<Pair<String, Long>>) {
        if (observations.isEmpty()) return
        val delays = getDelays().toMutableMap()
        for ((sourceId, observedDelayMinutes) in observations) {
            val prev = delays[sourceId]
            delays[sourceId] = if (prev == null) {
                observedDelayMinutes
            } else {
                ((EMA_PREV_WEIGHT * prev) + (EMA_NEW_WEIGHT * observedDelayMinutes)).roundToLong()
            }
        }
        saveDelays(delays)
    }

    /**
     * Computes smoothed per-source delays across the rolling 7-day observation journal.
     *
     * Note: [intervalMinutes] controls how frequently the background worker runs, NOT a cutoff
     * that discards older observations (previously, filtering by `now - intervalMinutes` wiped
     * out every episode uploaded more than 30/60 minutes ago).
     */
    fun recordFeedObservations(
        observations: List<SourceFeedObservation>,
        intervalMinutes: Long = 0L,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
    ): Boolean {
        val computed = computeSourceDelays(observations, nowEpochSeconds)
        if (computed.isEmpty()) return false
        val previous = getDelays()
        val updated = previous.toMutableMap()
        for ((sourceId, sampleDelay) in computed) {
            val prev = previous[sourceId]
            updated[sourceId] = if (prev == null) {
                sampleDelay
            } else {
                ((EMA_PREV_WEIGHT * prev) + (EMA_NEW_WEIGHT * sampleDelay)).roundToLong()
            }
        }
        if (previous == updated) return false
        saveDelays(updated)
        return true
    }

    /** Clears the stored delay for a source. */
    fun clearDelay(sourceId: String) {
        val delays = getDelays().toMutableMap()
        delays.remove(sourceId)
        saveDelays(delays)
    }

    /** Clears all stored delays. */
    fun clearAllDelays() {
        prefs.sourceUploadDelays().set("{}")
    }

    private fun saveDelays(delays: Map<String, Long>) {
        val obj = buildJsonObject {
            delays.forEach { (k, v) -> put(k, v) }
        }
        prefs.sourceUploadDelays().set(obj.toString())
    }

    companion object {
        const val MIN_PLAUSIBLE_DELAY_MINUTES = -60L
        const val MAX_PLAUSIBLE_DELAY_MINUTES = 24L * 60L
        private const val JOURNAL_WINDOW_SECONDS = SourceFeedSyncStore.RETENTION_DAYS * 24L * 60L * 60L
        private const val EMA_PREV_WEIGHT = 0.6
        private const val EMA_NEW_WEIGHT = 0.4

        /**
         * Pure helper computing a running average (EMA over chronologically ordered samples)
         * per source from valid journal observations within the 7-day rolling window.
         */
        fun computeSourceDelays(
            observations: List<SourceFeedObservation>,
            nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
        ): Map<String, Long> {
            if (observations.isEmpty()) return emptyMap()
            val windowStart = nowEpochSeconds - JOURNAL_WINDOW_SECONDS
            return observations
                .asSequence()
                .filter { it.sourceUploadAt in windowStart..(nowEpochSeconds + MAX_CLOCK_SKEW_SECONDS) }
                .filter { it.delayMinutes in MIN_PLAUSIBLE_DELAY_MINUTES..MAX_PLAUSIBLE_DELAY_MINUTES }
                .groupBy { it.sourceId }
                .mapValues { (_, items) ->
                    val sorted = items.sortedBy { it.sourceUploadAt }
                    var running = sorted.first().delayMinutes.toDouble()
                    for (idx in 1 until sorted.size) {
                        running = (EMA_PREV_WEIGHT * running) + (EMA_NEW_WEIGHT * sorted[idx].delayMinutes)
                    }
                    running.roundToLong()
                }
        }

        /**
         * Resolves the effective upload delay for a schedule entry using consistent priority order:
         * 1. User-supplied manual/custom delay (when Refresh interval == Custom)
         * 2. Matched library source delay (favorite sources first, then pinned sources)
         * 3. Global tracked source delay (favorite sources if selected, otherwise pinned sources)
         */
        fun resolveEffectiveDelay(
            manualDelayMinutes: Long?,
            delays: Map<String, Long>,
            favoriteSourceIds: Set<String>,
            pinnedSourceIds: Set<String> = emptySet(),
            matchedSourceIds: Set<String> = emptySet(),
        ): Long? {
            manualDelayMinutes?.let { return it }
            if (delays.isEmpty()) return null

            val activeSources = favoriteSourceIds.ifEmpty { pinnedSourceIds }

            if (matchedSourceIds.isNotEmpty()) {
                for (sourceId in favoriteSourceIds) {
                    if (sourceId in matchedSourceIds && delays.containsKey(sourceId)) {
                        return delays[sourceId]
                    }
                }
                for (sourceId in pinnedSourceIds) {
                    if (sourceId in matchedSourceIds && delays.containsKey(sourceId)) {
                        return delays[sourceId]
                    }
                }
                val firstMatched = matchedSourceIds.firstNotNullOfOrNull { delays[it] }
                if (firstMatched != null) return firstMatched
            }

            for (sourceId in activeSources) {
                if (delays.containsKey(sourceId)) {
                    return delays[sourceId]
                }
            }

            return if (activeSources.isEmpty()) delays.values.maxOrNull() else null
        }

        /**
         * Converts a stored delay (minutes) to the expected airing timestamp.
         * [anilistAirAt] is the Unix epoch in seconds from AniList.
         * Returns the adjusted timestamp in seconds.
         */
        fun adjustedAirTime(anilistAirAt: Long, delayMinutes: Long): Long =
            anilistAirAt + (delayMinutes * 60)

        private const val MAX_CLOCK_SKEW_SECONDS = 5L * 60L
    }
}
