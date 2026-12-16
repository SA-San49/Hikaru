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
    if (!options.extras.getOrDefault(GlobalPosterQualityExtras.ENABLED_KEY)) return ""
    val mode = options.extras.getOrDefault(GlobalPosterQualityExtras.MODE_KEY)
    val scale = options.extras.getOrDefault(GlobalPosterQualityExtras.SCALE_KEY)
    val surfaceTier = options.extras.getOrDefault(GlobalPosterQualityExtras.SURFACE_TIER_KEY)
    return ";gpq=$mode:${scale}x:$surfaceTier"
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
