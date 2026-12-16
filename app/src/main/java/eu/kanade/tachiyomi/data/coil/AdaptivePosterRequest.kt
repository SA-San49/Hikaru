package eu.kanade.tachiyomi.data.coil

import coil3.key.Keyer
import coil3.request.Options
import tachiyomi.domain.library.model.PosterResolutionPreset

/**
 * Coil model representing a poster URL coupled with either:
 * - Schedule per-card resampling ([aiScale] == null), cached per card pixel target, or
 * - Global Poster Quality AI GPU upscaling ([aiScale] == 2 or 4), cached per AI scale tier.
 */
data class AdaptivePosterRequest(
    val url: String,
    val targetWidthPx: Int,
    val targetHeightPx: Int,
    val presetKey: String = PosterResolutionPreset.AUTO.name,
    val aiScale: Int? = null,
) {
    fun processedCacheKey(): String {
        return if (aiScale != null) {
            "$AI_PROCESSED_KEY_PREFIX:${aiScale}x:$url"
        } else {
            "$PROCESSED_KEY_PREFIX:$presetKey:${targetWidthPx}x${targetHeightPx}:$url"
        }
    }

    companion object {
        const val PROCESSED_KEY_PREFIX = "adaptive_poster_v2"
        const val AI_PROCESSED_KEY_PREFIX = "global_ai_v1"
    }
}

class AdaptivePosterKeyer : Keyer<AdaptivePosterRequest> {
    override fun key(data: AdaptivePosterRequest, options: Options): String =
        data.processedCacheKey()
}
