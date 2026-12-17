package mihon.feature.airingschedule

import androidx.compose.ui.graphics.Color
import mihon.feature.airingschedule.components.ScheduleCountdownColors
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScheduleCountdownColorsTest {

    @Test
    fun `chromatic red theme produces cyan opposite countdown background`() {
        val result = ScheduleCountdownColors.resolve(
            themePrimary = Color(0xFFFF0000),
            cardSurfaceColor = Color(0xFF131313),
        )
        assertEquals(Color(0xFF00FFFF), result.background)
        assertTrue(ScheduleCountdownColors.contrastRatio(result.background, result.content) >= 4.5f)
    }

    @Test
    fun `chromatic blue custom theme produces warm orange opposite background`() {
        val result = ScheduleCountdownColors.resolve(
            themePrimary = Color(0xFF1E88E5),
            cardSurfaceColor = Color(0xFFF5F5F5),
        )
        assertTrue(result.background.red > result.background.blue)
        assertTrue(ScheduleCountdownColors.contrastRatio(result.background, result.content) >= 4.5f)
        assertTrue(ScheduleCountdownColors.contrastRatio(result.background, Color(0xFFF5F5F5)) >= 2.5f)
    }

    @Test
    fun `achromatic dark theme inverts to light pill and light theme inverts to dark pill`() {
        val darkResult = ScheduleCountdownColors.resolve(
            themePrimary = Color(0xFFFFFFFF),
            cardSurfaceColor = Color(0xFF1E1E1E),
        )
        val lightResult = ScheduleCountdownColors.resolve(
            themePrimary = Color(0xFF000000),
            cardSurfaceColor = Color(0xFFFAFAFA),
        )
        assertTrue(darkResult.background.red > 0.9f)
        assertTrue(lightResult.background.red < 0.2f)
        assertTrue(ScheduleCountdownColors.contrastRatio(darkResult.background, darkResult.content) >= 4.5f)
        assertTrue(ScheduleCountdownColors.contrastRatio(lightResult.background, lightResult.content) >= 4.5f)
    }

    @Test
    fun `pastel dark mode primary shifts opposite lightness for clear contrast against dark card`() {
        val cardColor = Color(0xFF2B2320)
        val result = ScheduleCountdownColors.resolve(
            themePrimary = Color(0xFFFFB59D),
            cardSurfaceColor = cardColor,
        )
        assertTrue(ScheduleCountdownColors.contrastRatio(result.background, cardColor) >= 2.5f)
        assertTrue(ScheduleCountdownColors.contrastRatio(result.background, result.content) >= 4.5f)
    }
}
