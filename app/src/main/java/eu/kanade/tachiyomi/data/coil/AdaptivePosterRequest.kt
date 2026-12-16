package eu.kanade.tachiyomi.data.coil

import android.content.Context
import coil3.key.Keyer
import coil3.request.Options
import tachiyomi.domain.library.model.PosterResolutionPreset
import kotlin.math.min

/**
 * Coil model representing a schedule poster URL with its verified card pixel dimensions.
 * Supports both Adaptive Poster Resolution (ringing-free area/cubic resampling) and standard
 * card-bounded direct decoding while isolating both in the dedicated schedule poster disk cache.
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
        const val PROCESSED_KEY_PREFIX = "adaptive_poster_v4"
        const val RAW_CARD_KEY_PREFIX = "schedule_card_v4"
    }
}

class AdaptivePosterKeyer : Keyer<AdaptivePosterRequest> {
    override fun key(data: AdaptivePosterRequest, options: Options): String =
        data.processedCacheKey()
}

fun Context.displayShortEdgePx(): Int {
    val metrics = resources.displayMetrics
    return min(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
}

fun Context.displayResolutionPx(): Pair<Int, Int> {
    val metrics = resources.displayMetrics
    return metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
}
