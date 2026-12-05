package mihon.feature.airingschedule.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class CountdownBadgeColors(
    val background: Color,
    val content: Color,
)

/**
 * Computes a countdown badge background that is always the opposite of the active theme,
 * working identically across all premade themes, Monet dynamic themes, light/dark modes,
 * AMOLED themes, and custom user color themes.
 *
 * - For chromatic themes, inverts the theme's primary RGB color (complementary color) and
 *   guarantees sufficient contrast against [cardSurfaceColor] by adjusting lightness along the
 *   inverted hue if needed.
 * - For achromatic themes (Monochrome / YinYang / neutral grays), inverts the light/dark polarity
 *   relative to [cardSurfaceColor].
 * - Always picks a high-contrast foreground (near-black or pure white) for the countdown text.
 */
object ScheduleCountdownColors {

    private val DarkInk = Color(0xFF111111)
    private val LightInk = Color(0xFFFFFFFF)
    private val LightPillFallback = Color(0xFFF5F5F5)
    private val DarkPillFallback = Color(0xFF1F1F1F)

    fun resolve(themePrimary: Color, cardSurfaceColor: Color): CountdownBadgeColors {
        val r = themePrimary.red.coerceIn(0f, 1f)
        val g = themePrimary.green.coerceIn(0f, 1f)
        val b = themePrimary.blue.coerceIn(0f, 1f)
        val chroma = max(r, max(g, b)) - min(r, min(g, b))
        val cardIsDark = cardSurfaceColor.luminance() < 0.5f

        val rawBg = if (chroma < 0.08f) {
            if (cardIsDark) LightPillFallback else DarkPillFallback
        } else {
            val inverted = Color(
                red = 1f - r,
                green = 1f - g,
                blue = 1f - b,
                alpha = 1f,
            )
            if (contrastRatio(inverted, cardSurfaceColor) >= 2.6f) {
                inverted
            } else {
                adjustLightnessPreservingHue(
                    color = inverted,
                    targetLightness = if (cardIsDark) 0.68f else 0.34f,
                    minSaturation = 0.55f,
                )
            }
        }

        val darkContrast = contrastRatio(rawBg, DarkInk)
        val lightContrast = contrastRatio(rawBg, LightInk)
        val content = if (darkContrast >= lightContrast) DarkInk else LightInk

        return CountdownBadgeColors(
            background = rawBg,
            content = content,
        )
    }

    internal fun contrastRatio(first: Color, second: Color): Float {
        val l1 = first.luminance()
        val l2 = second.luminance()
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05f) / (darker + 0.05f)
    }

    private fun adjustLightnessPreservingHue(
        color: Color,
        targetLightness: Float,
        minSaturation: Float,
    ): Color {
        val r = color.red
        val g = color.green
        val b = color.blue
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC

        val hue = when {
            delta < 1e-5f -> 0f
            maxC == r -> (((g - b) / delta) % 6f) * 60f
            maxC == g -> (((b - r) / delta) + 2f) * 60f
            else -> (((r - g) / delta) + 4f) * 60f
        }.let { if (it < 0f) it + 360f else it }

        val origLightness = (maxC + minC) / 2f
        val origSaturation = if (delta < 1e-5f) {
            0f
        } else {
            delta / (1f - abs(2f * origLightness - 1f)).coerceAtLeast(1e-5f)
        }
        val saturation = max(origSaturation, minSaturation).coerceIn(0f, 1f)
        val lightness = targetLightness.coerceIn(0f, 1f)

        val c = (1f - abs(2f * lightness - 1f)) * saturation
        val x = c * (1f - abs((hue / 60f) % 2f - 1f))
        val m = lightness - c / 2f

        val (rp, gp, bp) = when {
            hue < 60f -> Triple(c, x, 0f)
            hue < 120f -> Triple(x, c, 0f)
            hue < 180f -> Triple(0f, c, x)
            hue < 240f -> Triple(0f, x, c)
            hue < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }

        return Color(
            red = (rp + m).coerceIn(0f, 1f),
            green = (gp + m).coerceIn(0f, 1f),
            blue = (bp + m).coerceIn(0f, 1f),
            alpha = 1f,
        )
    }
}
