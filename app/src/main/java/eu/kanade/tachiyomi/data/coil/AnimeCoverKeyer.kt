package eu.kanade.tachiyomi.data.coil

import coil3.getOrDefault
import coil3.key.Keyer
import coil3.request.Options
import eu.kanade.domain.anime.model.hasCustomCover
import eu.kanade.tachiyomi.data.cache.CoverCache
import tachiyomi.domain.anime.model.AnimeCover
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import tachiyomi.domain.anime.model.Anime as DomainAnime

private fun globalPosterKeySuffix(options: Options): String {
    if (!options.extras.getOrDefault(GlobalPosterResolutionExtras.ENABLED_KEY)) return ""
    val preset = options.extras.getOrDefault(GlobalPosterResolutionExtras.PRESET_KEY)
    val w = options.extras.getOrDefault(GlobalPosterResolutionExtras.TARGET_WIDTH_KEY)
    val h = options.extras.getOrDefault(GlobalPosterResolutionExtras.TARGET_HEIGHT_KEY)
    if (w <= 0 || h <= 0) return ""
    return ";gpr=$preset:${w}x$h"
}

class AnimeKeyer : Keyer<DomainAnime> {
    override fun key(data: DomainAnime, options: Options): String {
        val base = if (data.hasCustomCover()) {
            "${data.id};${data.coverLastModified}"
        } else {
            "${data.thumbnailUrl};${data.coverLastModified}"
        }
        return base + globalPosterKeySuffix(options)
    }
}

class AnimeCoverKeyer(
    private val coverCache: CoverCache = Injekt.get(),
) : Keyer<AnimeCover> {
    override fun key(data: AnimeCover, options: Options): String {
        val base = if (coverCache.getCustomCoverFile(data.animeId).exists()) {
            "${data.animeId};${data.lastModified}"
        } else {
            "${data.url};${data.lastModified}"
        }
        return base + globalPosterKeySuffix(options)
    }
}
