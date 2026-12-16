package eu.kanade.tachiyomi.data.coil

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import coil3.key.Keyer
import coil3.request.Options
import tachiyomi.domain.library.model.PosterResolutionPreset
import kotlin.math.max
import kotlin.math.min

/**
 * Coil model representing a schedule poster URL with its verified card pixel dimensions.
 * Supports both Adaptive Poster Resolution (smooth cubic B-spline resampling) and standard
 * card-fitted decoding while isolating both in the dedicated schedule poster disk cache.
 */
data class AdaptivePosterRequest(
    val url: String,
    val targetWidthPx: Int,
    val targetHeightPx: Int,
    val presetKey: String = PosterResolutionPreset.AUTO.name,
    val adaptiveEnabled: Boolean = true,
) {
    fun processedCacheKey(): String {
        return if (adaptiveEnabled) {
            "$PROCESSED_KEY_PREFIX:$presetKey:${targetWidthPx}x${targetHeightPx}:$url"
        } else {
            "$RAW_CARD_KEY_PREFIX:${targetWidthPx}x${targetHeightPx}:$url"
        }
    }

    companion object {
        const val PROCESSED_KEY_PREFIX = "adaptive_poster_v5"
        const val RAW_CARD_KEY_PREFIX = "schedule_card_v5"
    }
}

class AdaptivePosterKeyer : Keyer<AdaptivePosterRequest> {
    override fun key(data: AdaptivePosterRequest, options: Options): String =
        data.processedCacheKey()
}

fun Context.displayShortEdgePx(): Int {
    val (widthPx, heightPx) = displayResolutionPx()
    return min(widthPx, heightPx).coerceAtLeast(1)
}

/**
 * Returns the device's real physical display resolution in pixels, accounting for current
 * orientation without subtracting navigation/status bars.
 */
fun Context.displayResolutionPx(): Pair<Int, Int> {
    val metrics = resources.displayMetrics
    val isLandscape = metrics.widthPixels > metrics.heightPixels
    val displayManager = getSystemService(DisplayManager::class.java)
    val mode = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.mode
    if (mode != null && mode.physicalWidth > 0 && mode.physicalHeight > 0) {
        val shortEdge = min(mode.physicalWidth, mode.physicalHeight)
        val longEdge = max(mode.physicalWidth, mode.physicalHeight)
        return if (isLandscape) longEdge to shortEdge else shortEdge to longEdge
    }
    return metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
}
