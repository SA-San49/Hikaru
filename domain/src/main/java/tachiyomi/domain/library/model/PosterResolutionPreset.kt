package tachiyomi.domain.library.model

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
private const val MAX_CARD_SCALE_MULTIPLIER = 1.35f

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
            "Auto (${resolveForDisplay(displayShortEdgePx).shortLabel})"
        } else {
            shortLabel
        }
    }

    /**
     * Resolves target pixel dimensions tailored strictly to an individual card's on-screen pixel
     * footprint ([cardWidthPx] x [cardHeightPx]) so small cards are never overloaded with full
     * display-sized posters while adapting cleanly to card scaling.
     */
    fun resolveCardTargetDimensions(
        cardWidthPx: Int,
        cardHeightPx: Int,
        displayShortEdgePx: Int,
    ): Pair<Int, Int> {
        val safeCardW = cardWidthPx.coerceAtLeast(1)
        val safeCardH = cardHeightPx.coerceAtLeast(1)
        if (this == AUTO) {
            return safeCardW to safeCardH
        }
        val safeDisplay = displayShortEdgePx.coerceAtLeast(HEIGHT_360)
        val presetLongEdge = targetLongEdgePx ?: safeDisplay
        val relativeScale = (presetLongEdge.toFloat() / safeDisplay.toFloat())
            .coerceIn(MIN_CARD_SCALE_MULTIPLIER, MAX_CARD_SCALE_MULTIPLIER)
        val targetW = (safeCardW * relativeScale).roundToInt().coerceAtLeast(1)
        val targetH = (safeCardH * relativeScale).roundToInt().coerceAtLeast(1)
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
