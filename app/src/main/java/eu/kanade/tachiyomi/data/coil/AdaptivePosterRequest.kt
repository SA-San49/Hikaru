package eu.kanade.tachiyomi.data.coil

import coil3.key.Keyer
import coil3.request.Options
import tachiyomi.domain.library.model.PosterResolutionPreset

/**
 * Coil model representing a poster URL coupled with its requested resolution preset and exact
 * target pixel dimensions so [AdaptivePosterFetcher] can resample once and cache cleanly per tier.
 */
data class AdaptivePosterRequest(
    val url: String,
    val targetWidthPx: Int,
    val targetHeightPx: Int,
    val presetKey: String = PosterResolutionPreset.AUTO.name,
) {
    fun processedCacheKey(): String =
        "$PROCESSED_KEY_PREFIX:$presetKey:${targetWidthPx}x${targetHeightPx}:$url"

    companion object {
        const val PROCESSED_KEY_PREFIX = "adaptive_poster_v2"
    }
}

class AdaptivePosterKeyer : Keyer<AdaptivePosterRequest> {
    override fun key(data: AdaptivePosterRequest, options: Options): String =
        data.processedCacheKey()
}
