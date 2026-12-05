package mihon.feature.airingschedule

import mihon.feature.airingschedule.notification.AiringAlertPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UploadDelayTrackerTest {

    @Test
    fun `computeSourceDelays retains multi-day observations across 7-day window`() {
        val now = 1_750_000_000L
        val twoDaysAgoAir = now - 2L * 86_400L
        val fiveDaysAgoAir = now - 5L * 86_400L

        val observations = listOf(
            SourceFeedObservation(
                eventId = "s1|a1|ep1",
                sourceId = "101",
                episodeId = "ep1",
                episodeNumber = 1f,
                officialAirAt = fiveDaysAgoAir,
                sourceUploadAt = fiveDaysAgoAir + 30L * 60L,
            ),
            SourceFeedObservation(
                eventId = "s1|a1|ep2",
                sourceId = "101",
                episodeId = "ep2",
                episodeNumber = 2f,
                officialAirAt = twoDaysAgoAir,
                sourceUploadAt = twoDaysAgoAir + 80L * 60L,
            ),
        )

        val delays = UploadDelayTracker.computeSourceDelays(observations, nowEpochSeconds = now)
        // EMA: 0.6 * 30 + 0.4 * 80 = 18 + 32 = 50
        assertEquals(50L, delays["101"])
    }

    @Test
    fun `computeSourceDelays drops expired and implausible samples`() {
        val now = 1_750_000_000L
        val eightDaysAgo = now - 8L * 86_400L
        val oneDayAgo = now - 86_400L

        val observations = listOf(
            // Expired (> 7 days old)
            SourceFeedObservation(
                eventId = "old",
                sourceId = "101",
                episodeId = "ep1",
                episodeNumber = 1f,
                officialAirAt = eightDaysAgo,
                sourceUploadAt = eightDaysAgo + 45L * 60L,
            ),
            // Implausible delay (> 24h)
            SourceFeedObservation(
                eventId = "huge",
                sourceId = "102",
                episodeId = "ep2",
                episodeNumber = 2f,
                officialAirAt = oneDayAgo,
                sourceUploadAt = oneDayAgo + 30L * 3600L,
            ),
            // Valid sample
            SourceFeedObservation(
                eventId = "valid",
                sourceId = "103",
                episodeId = "ep3",
                episodeNumber = 3f,
                officialAirAt = oneDayAgo,
                sourceUploadAt = oneDayAgo + 25L * 60L,
            ),
        )

        val delays = UploadDelayTracker.computeSourceDelays(observations, nowEpochSeconds = now)
        assertNull(delays["101"])
        assertNull(delays["102"])
        assertEquals(25L, delays["103"])
    }

    @Test
    fun `resolveEffectiveDelay follows manual then matched favorite then pinned priority`() {
        val delays = mapOf("fav1" to 40L, "pin1" to 90L, "other" to 15L)

        // 1. Custom delay always wins
        assertEquals(
            60L,
            UploadDelayTracker.resolveEffectiveDelay(
                manualDelayMinutes = 60L,
                delays = delays,
                favoriteSourceIds = setOf("fav1"),
                pinnedSourceIds = setOf("pin1"),
                matchedSourceIds = setOf("pin1"),
            ),
        )

        // 2. Matched favorite source wins over matched pinned source
        assertEquals(
            40L,
            UploadDelayTracker.resolveEffectiveDelay(
                manualDelayMinutes = null,
                delays = delays,
                favoriteSourceIds = setOf("fav1"),
                pinnedSourceIds = setOf("pin1"),
                matchedSourceIds = setOf("fav1", "pin1"),
            ),
        )

        // 3. When no favorites selected, falls back to pinned source delay
        assertEquals(
            90L,
            UploadDelayTracker.resolveEffectiveDelay(
                manualDelayMinutes = null,
                delays = delays,
                favoriteSourceIds = emptySet(),
                pinnedSourceIds = setOf("pin1"),
            ),
        )
    }

    @Test
    fun `alert policy falls back to pinned sources when favorites are empty`() {
        val learned = mapOf("fav" to 30L, "pin" to 75L)
        assertEquals(
            75L,
            AiringAlertPolicy.effectiveDelayMinutes(
                uploadDelayEnabled = true,
                customDelayMinutes = null,
                favoriteSourceIds = emptySet(),
                learnedDelays = learned,
                pinnedSourceIds = setOf("pin"),
            ),
        )
        assertEquals(
            30L,
            AiringAlertPolicy.effectiveDelayMinutes(
                uploadDelayEnabled = true,
                customDelayMinutes = null,
                favoriteSourceIds = setOf("fav"),
                learnedDelays = learned,
                pinnedSourceIds = setOf("pin"),
            ),
        )
    }

    @Test
    fun `isCacheFresh respects configured auto-refresh frequency`() {
        val nowMillis = System.currentTimeMillis()
        val twoDaysOld = ScheduleCacheData(
            cacheVersion = ScheduleCacheData.CURRENT_VERSION,
            fetchedAt = nowMillis - (2L * 24L * 60L * 60L * 1000L + 60_000L),
            weekStartEpoch = 0L,
            entries = emptyList(),
        )
        assertFalse(
            ScheduleDataRefreshWorker.isCacheFresh(
                twoDaysOld,
                SchedulePreferences.AutoRefreshFrequency.EVERY_1_DAY,
            ),
        )
        assertTrue(
            ScheduleDataRefreshWorker.isCacheFresh(
                twoDaysOld,
                SchedulePreferences.AutoRefreshFrequency.EVERY_3_DAYS,
            ),
        )
    }
}
