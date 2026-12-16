package tachiyomi.domain.library.model

import kotlin.math.min
import kotlin.math.roundToInt

private const val PRESET_HEIGHT_360 = 360
private const val PRESET_HEIGHT_480 = 480
private const val PRESET_HEIGHT_720 = 720
private const val PRESET_HEIGHT_1080 = 1080
private const val PRESET_HEIGHT_1440 = 1440
private const val PRESET_HEIGHT_2160 = 2160

private const val DISPLAY_BUCKET_360 = 400
private const val DISPLAY_BUCKET_480 = 540
private const val DISPLAY_BUCKET_720 = 800
private const val DISPLAY_BUCKET_1080 = 1200
private const val DISPLAY_BUCKET_1440 = 1600

private const val DEFAULT_POSTER_RATIO = 2f / 3f
private const val MIN_CARD_SCALE_MULTIPLIER = 0.45f
private const val MAX_CARD_SCALE_MULTIPLIER = 1.0f

enum class PosterResolutionPreset(
    val targetLongEdgePx: Int?,
    val label: String,
    val shortLabel: String,
) {
    AUTO(targetLongEdgePx = null, label = "Auto (Matches display)", shortLabel = "Auto"),
    P360(targetLongEdgePx = PRESET_HEIGHT_360, label = "360p", shortLabel = "360p"),
    P480(targetLongEdgePx = PRESET_HEIGHT_480, label = "480p", shortLabel = "480p"),
    P720(targetLongEdgePx = PRESET_HEIGHT_720, label = "720p", shortLabel = "720p"),
    P1080(targetLongEdgePx = PRESET_HEIGHT_1080, label = "1080p", shortLabel = "1080p"),
    P1440(targetLongEdgePx = PRESET_HEIGHT_1440, label = "1440p (2K)", shortLabel = "1440p (2K)"),
    P2160(targetLongEdgePx = PRESET_HEIGHT_2160, label = "4K", shortLabel = "4K"),
    ;

    fun effectivePreset(displayShortEdgePx: Int): PosterResolutionPreset {
        return if (this == AUTO) resolveForDisplay(displayShortEdgePx) else this
    }

    fun summaryLabel(displayShortEdgePx: Int): String {
        return if (this == AUTO) {
            "Auto (${displayShortEdgePx.coerceAtLeast(1)}p)"
        } else {
            shortLabel
        }
    }

    fun summaryLabel(displayWidthPx: Int, displayHeightPx: Int): String {
        return if (this == AUTO) {
            "Auto (${formatRealResolution(displayWidthPx, displayHeightPx)})"
        } else {
            shortLabel
        }
    }

    /**
     * Resolves target pixel dimensions bounded strictly by the card's verified physical pixel
     * footprint ([cardWidthPx] x [cardHeightPx]) on the user's display. Neither Auto nor any
     * manual preset (360p..4K) can ever exceed [cardWidthPx] x [cardHeightPx], preventing pixel
     * cramming and display-density aliasing.
     */
    fun resolveCardTargetDimensions(
        cardWidthPx: Int,
        cardHeightPx: Int,
        displayShortEdgePx: Int,
        displayWidthPx: Int = Int.MAX_VALUE,
        displayHeightPx: Int = Int.MAX_VALUE,
    ): Pair<Int, Int> {
        val (verifiedMaxW, verifiedMaxH) = verifyCardPhysicalCeiling(
            cardWidthPx = cardWidthPx,
            cardHeightPx = cardHeightPx,
            displayWidthPx = displayWidthPx,
            displayHeightPx = displayHeightPx,
        )
        if (this == AUTO) {
            return verifiedMaxW to verifiedMaxH
        }
        val safeDisplay = displayShortEdgePx.coerceAtLeast(HEIGHT_360)
        val presetLongEdge = targetLongEdgePx ?: safeDisplay
        val relativeScale = (presetLongEdge.toFloat() / safeDisplay.toFloat())
            .coerceIn(MIN_CARD_SCALE_MULTIPLIER, MAX_CARD_SCALE_MULTIPLIER)
        val targetW = (verifiedMaxW * relativeScale).roundToInt().coerceIn(1, verifiedMaxW)
        val targetH = (verifiedMaxH * relativeScale).roundToInt().coerceIn(1, verifiedMaxH)
        return targetW to targetH
    }

    fun resolveTargetDimensions(
        displayShortEdgePx: Int,
        aspectRatio: Float,
        maxLongEdgePx: Int = HEIGHT_2160,
    ): Pair<Int, Int> {
        val safeRatio = if (aspectRatio > 0f && aspectRatio.isFinite()) aspectRatio else DEFAULT_POSTER_RATIO
        val effective = effectivePreset(displayShortEdgePx)
        val longEdge = (effective.targetLongEdgePx ?: HEIGHT_1080)
            .coerceIn(HEIGHT_360, maxLongEdgePx.coerceAtLeast(HEIGHT_360))
        return if (safeRatio <= 1f) {
            val width = (longEdge * safeRatio).roundToInt().coerceAtLeast(1)
            width to longEdge
        } else {
            val height = (longEdge / safeRatio).roundToInt().coerceAtLeast(1)
            longEdge to height
        }
    }

    companion object {
        const val HEIGHT_360 = PRESET_HEIGHT_360
        const val HEIGHT_480 = PRESET_HEIGHT_480
        const val HEIGHT_720 = PRESET_HEIGHT_720
        const val HEIGHT_1080 = PRESET_HEIGHT_1080
        const val HEIGHT_1440 = PRESET_HEIGHT_1440
        const val HEIGHT_2160 = PRESET_HEIGHT_2160

        fun formatRealResolution(displayWidthPx: Int, displayHeightPx: Int): String {
            val safeW = displayWidthPx.coerceAtLeast(1)
            val safeH = displayHeightPx.coerceAtLeast(1)
            return "${safeW}×${safeH}"
        }

        /**
         * Verifies the physical pixel ceiling a card can actually render without cramming more
         * pixels than either the card box or the device display supports.
         */
        fun verifyCardPhysicalCeiling(
            cardWidthPx: Int,
            cardHeightPx: Int,
            displayWidthPx: Int,
            displayHeightPx: Int,
        ): Pair<Int, Int> {
            val safeCardW = cardWidthPx.coerceAtLeast(1)
            val safeCardH = cardHeightPx.coerceAtLeast(1)
            val safeDispW = displayWidthPx.coerceAtLeast(1)
            val safeDispH = displayHeightPx.coerceAtLeast(1)
            val downscale = min(1f, min(safeDispW.toFloat() / safeCardW.toFloat(), safeDispH.toFloat() / safeCardH.toFloat()))
            val ceilingW = (safeCardW * downscale).roundToInt().coerceIn(1, safeCardW)
            val ceilingH = (safeCardH * downscale).roundToInt().coerceIn(1, safeCardH)
            return ceilingW to ceilingH
        }

        fun resolveForDisplay(displayShortEdgePx: Int): PosterResolutionPreset {
            val shortEdge = displayShortEdgePx.coerceAtLeast(1)
            return when {
                shortEdge <= DISPLAY_BUCKET_360 -> P360
                shortEdge <= DISPLAY_BUCKET_480 -> P480
                shortEdge <= DISPLAY_BUCKET_720 -> P720
                shortEdge <= DISPLAY_BUCKET_1080 -> P1080
                shortEdge <= DISPLAY_BUCKET_1440 -> P1440
                else -> P2160
            }
        }
    }
}
