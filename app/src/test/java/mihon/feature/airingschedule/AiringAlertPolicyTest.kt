package mihon.feature.airingschedule

import mihon.feature.airingschedule.notification.AiringAlertPolicy
import mihon.feature.airingschedule.notification.AiringAlertPolicy.SeriesDecision
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AiringAlertPolicyTest {

    @Test
    fun `series keeps scheduling while a next episode is known`() {
        assertEquals(SeriesDecision.SCHEDULE, AiringAlertPolicy.seriesDecision("RELEASING", 7))
        assertEquals(SeriesDecision.SCHEDULE, AiringAlertPolicy.seriesDecision("NOT_YET_RELEASED", 1))
        assertEquals(SeriesDecision.SCHEDULE, AiringAlertPolicy.seriesDecision(null, 3))
    }

    @Test
    fun `series waits on hiatus or unknown next airing instead of ending`() {
        assertEquals(SeriesDecision.WAIT, AiringAlertPolicy.seriesDecision("RELEASING", null))
        assertEquals(SeriesDecision.WAIT, AiringAlertPolicy.seriesDecision("HIATUS", null))
        assertEquals(SeriesDecision.WAIT, AiringAlertPolicy.seriesDecision(null, null))
    }

    @Test
    fun `series ends once finished or cancelled`() {
        assertEquals(SeriesDecision.END, AiringAlertPolicy.seriesDecision("FINISHED", null))
        assertEquals(SeriesDecision.END, AiringAlertPolicy.seriesDecision("CANCELLED", null))
        assertEquals(SeriesDecision.END, AiringAlertPolicy.seriesDecision("finished", 12))
    }

    @Test
    fun `final episode detection`() {
        assertTrue(AiringAlertPolicy.isFinalEpisode(12, 12))
        assertTrue(AiringAlertPolicy.isFinalEpisode(13, 12))
        assertFalse(AiringAlertPolicy.isFinalEpisode(11, 12))
        assertFalse(AiringAlertPolicy.isFinalEpisode(12, null))
        assertFalse(AiringAlertPolicy.isFinalEpisode(1, 0))
    }

    @Test
    fun `delay matches the custom delay setting`() {
        assertNull(AiringAlertPolicy.effectiveDelayMinutes(null))
        assertNull(AiringAlertPolicy.effectiveDelayMinutes(0L))
        assertEquals(45L, AiringAlertPolicy.effectiveDelayMinutes(45L))
        assertEquals(-15L, AiringAlertPolicy.effectiveDelayMinutes(-15L))
    }

    @Test
    fun `custom delay parser clamps bounds and defaults invalid input to zero`() {
        assertEquals(0L, SchedulePreferences.parseCustomDelayMinutes(""))
        assertEquals(0L, SchedulePreferences.parseCustomDelayMinutes("abc"))
        assertEquals(30L, SchedulePreferences.parseCustomDelayMinutes(" 30 "))
        assertEquals(-20L, SchedulePreferences.parseCustomDelayMinutes("-20"))
        assertEquals(1440L, SchedulePreferences.parseCustomDelayMinutes("9999"))
        assertEquals(-1440L, SchedulePreferences.parseCustomDelayMinutes("-9999"))
        assertEquals(1_000L + 30 * 60, SchedulePreferences.adjustedAirTime(1_000L, 30L))
    }

    @Test
    fun `notify time is official time plus delay`() {
        assertEquals(1_000L, AiringAlertPolicy.notifyAtSeconds(1_000L, null))
        assertEquals(1_000L + 90 * 60, AiringAlertPolicy.notifyAtSeconds(1_000L, 90L))
        assertEquals(1_000L - 10 * 60, AiringAlertPolicy.notifyAtSeconds(1_000L, -10L))
    }
}
