package eu.kanade.tachiyomi.data.coil

import coil3.key.Keyer
import coil3.request.Options

/**
 * Request model representing a schedule poster targeted to its exact on-screen pixel box
 * ([targetWidthPx] x [targetHeightPx]) so [AdaptivePosterFetcher] can resample once and reuse
 * the exact-resolution result from Coil's memory and disk caches.
 */
data class AdaptivePosterRequest(
    val url: String,
    val targetWidthPx: Int,
    val targetHeightPx: Int,
) {
    fun processedCacheKey(): String =
        "adaptive_poster:${targetWidthPx}x${targetHeightPx}:$url"
}

class AdaptivePosterKeyer : Keyer<AdaptivePosterRequest> {
    override fun key(data: AdaptivePosterRequest, options: Options): String =
        data.processedCacheKey()
}
