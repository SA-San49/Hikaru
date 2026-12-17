package mihon.feature.announcements

import android.os.Parcelable
import eu.kanade.tachiyomi.animesource.model.Credit
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable

/**
 * Exact AniList MediaFormat classification for upcoming anime announcements.
 */
@Serializable
enum class AnnouncementCategory {
    TV,
    MOVIE,
    ONA,
    OVA,
    SPECIAL,
    TV_SHORT,
    MUSIC,
}

/**
 * Relation-driven classification derived strictly from AniList relations and source metadata.
 */
@Serializable
enum class AnnouncementRelationKind {
    SEQUEL,
    ADAPTATION,
    SPIN_OFF,
    ALTERNATIVE,
    ORIGINAL,
    RELATED,
}

@Serializable
enum class AnnouncementSort {
    AIRING_SOON,
    LATEST_ADDED,
    POPULARITY,
    SCORE,
    TITLE,
}

@Serializable
enum class AnnouncementAutoRefresh {
    OFF,
    SIX_HOURS,
    TWELVE_HOURS,
    ONE_DAY,
    TWO_DAYS,
    FIVE_DAYS,
    SEVEN_DAYS,
}

fun AnnouncementAutoRefresh.durationMillis(): Long? = when (this) {
    AnnouncementAutoRefresh.OFF -> null
    AnnouncementAutoRefresh.SIX_HOURS -> 6 * 60 * 60 * 1000L
    AnnouncementAutoRefresh.TWELVE_HOURS -> 12 * 60 * 60 * 1000L
    AnnouncementAutoRefresh.ONE_DAY -> 24 * 60 * 60 * 1000L
    AnnouncementAutoRefresh.TWO_DAYS -> 2 * 24 * 60 * 60 * 1000L
    AnnouncementAutoRefresh.FIVE_DAYS -> 5 * 24 * 60 * 60 * 1000L
    AnnouncementAutoRefresh.SEVEN_DAYS -> 7 * 24 * 60 * 60 * 1000L
}

@Serializable
@Parcelize
data class AnnouncementEntry(
    val mediaId: Int,
    val title: String,
    val romajiTitle: String? = null,
    val nativeTitle: String? = null,
    val category: AnnouncementCategory,
    val relationKind: AnnouncementRelationKind = AnnouncementRelationKind.RELATED,
    val format: String? = null,
    val source: String? = null,
    val status: String? = null,
    val description: String = "",
    val adaptationSourceType: String? = null,
    val adaptationSourceTitle: String? = null,
    val adaptationSourceMediaId: Int? = null,
    val expectedYear: Int? = null,
    val season: String? = null,
    val episodes: Int? = null,
    val duration: Int? = null,
    val relatedAniListMediaId: Int? = null,
    val relatedTitle: String? = null,
    val relatedYear: Int? = null,
    val coverImageUrl: String? = null,
    val bannerImageUrl: String? = null,
    val exactReleaseDate: Long? = null,
    val fetchedFrom: String = "AniList",
    val popularity: Int? = null,
    val favourites: Int? = null,
    val score: Int? = null,
    val genres: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
    val isAdult: Boolean = false,
    /** Dominant cover colour from AniList (e.g. "#e4a15d"), used as an instant placeholder. */
    val coverColor: String? = null,
) : Parcelable

@Serializable
data class AnnouncementTag(
    val name: String,
    val rank: Int = 0,
    val isMediaSpoiler: Boolean = false,
    val category: String? = null,
)

@Serializable
data class AnnouncementStudio(
    val id: Int? = null,
    val name: String,
    val isMain: Boolean = false,
    val siteUrl: String? = null,
)

@Serializable
data class AnnouncementTrailer(
    val id: String,
    val site: String,
    val title: String = "Trailer",
    val thumbnailUrl: String? = null,
    val embedUrl: String,
    val externalUrl: String,
)

@Serializable
data class AnnouncementExternalLink(
    val id: Int? = null,
    val site: String,
    val url: String,
    val type: String? = null,
    val language: String? = null,
    val color: String? = null,
)

@Serializable
data class AnnouncementRelation(
    val mediaId: Int,
    val relationType: String,
    val title: String,
    val romajiTitle: String? = null,
    val mediaType: String? = null,
    val format: String? = null,
    val coverImageUrl: String? = null,
    val expectedYear: Int? = null,
    val status: String? = null,
)

@Serializable
data class AnnouncementCredit(
    val id: Int? = null,
    val name: String,
    val role: String? = null,
    val character: String? = null,
    val imageUrl: String? = null,
    val url: String? = null,
) {
    fun toCredit(): Credit = Credit(
        name = name,
        role = role,
        character = character,
        image_url = imageUrl,
        url = url,
    )
}

@Serializable
data class AnnouncementDetail(
    val mediaId: Int,
    val idMal: Int? = null,
    val siteUrl: String? = null,
    val title: String,
    val romajiTitle: String? = null,
    val nativeTitle: String? = null,
    val category: AnnouncementCategory,
    val relationKind: AnnouncementRelationKind,
    val format: String? = null,
    val source: String? = null,
    val status: String? = null,
    val description: String = "",
    val adaptationSourceType: String? = null,
    val adaptationSourceTitle: String? = null,
    val adaptationSourceMediaId: Int? = null,
    val episodes: Int? = null,
    val duration: Int? = null,
    val season: String? = null,
    val seasonYear: Int? = null,
    val averageScore: Int? = null,
    val meanScore: Int? = null,
    val popularity: Int? = null,
    val favourites: Int? = null,
    val trending: Int? = null,
    val coverImageUrl: String? = null,
    val bannerImageUrl: String? = null,
    val coverColor: String? = null,
    val exactReleaseDate: Long? = null,
    val nextAiringEpisodeNumber: Int? = null,
    val genres: List<String> = emptyList(),
    val tags: List<AnnouncementTag> = emptyList(),
    val studios: List<AnnouncementStudio> = emptyList(),
    val trailers: List<AnnouncementTrailer> = emptyList(),
    val externalLinks: List<AnnouncementExternalLink> = emptyList(),
    val relations: List<AnnouncementRelation> = emptyList(),
    val characters: List<AnnouncementCredit> = emptyList(),
    val staff: List<AnnouncementCredit> = emptyList(),
)
