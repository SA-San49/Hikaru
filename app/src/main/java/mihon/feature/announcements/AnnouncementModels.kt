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
    AnnouncementAutoRefresh.SIX_HOURS -> SIX_HOURS_MS
    AnnouncementAutoRefresh.TWELVE_HOURS -> TWELVE_HOURS_MS
    AnnouncementAutoRefresh.ONE_DAY -> ONE_DAY_MS
    AnnouncementAutoRefresh.TWO_DAYS -> TWO_DAYS_MS
    AnnouncementAutoRefresh.FIVE_DAYS -> FIVE_DAYS_MS
    AnnouncementAutoRefresh.SEVEN_DAYS -> SEVEN_DAYS_MS
}

private const val HOURS_TO_MS = 60L * 60L * 1000L
private const val SIX_HOURS_MS = 6L * HOURS_TO_MS
private const val TWELVE_HOURS_MS = 12L * HOURS_TO_MS
private const val ONE_DAY_MS = 24L * HOURS_TO_MS
private const val TWO_DAYS_MS = 2L * ONE_DAY_MS
private const val FIVE_DAYS_MS = 5L * ONE_DAY_MS
private const val SEVEN_DAYS_MS = 7L * ONE_DAY_MS

@Serializable
enum class AnnouncementFetchScope(
    val label: String,
    val subtitle: String,
    val maxEntries: Int,
    val yearsAhead: Int?,
) {
    AUTO("Auto", "Up to 300 confirmed + 50 18+", 300, null),
    ONE_YEAR("1 year", "Next 1 year", 300, 1),
    TWO_YEARS("2 years", "Next 2 years", 300, 2),
    THREE_YEARS("3 years", "Next 3 years", 300, 3),
    FOUR_YEARS("4 years", "Next 4 years", 300, 4),
    FIVE_YEARS("5 years", "Next 5 years", 300, 5),
}

@Serializable
@Parcelize
data class AnnouncementEntry(
    val mediaId: Int,
    val idMal: Int? = null,
    val siteUrl: String? = null,
    val title: String,
    val romajiTitle: String? = null,
    val nativeTitle: String? = null,
    val synonyms: List<String> = emptyList(),
    val hasEnglishTitle: Boolean = false,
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
    val trending: Int? = null,
    val countryOfOrigin: String? = null,
    val isLicensed: Boolean? = null,
    val hashtag: String? = null,
    val genres: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
    val isAdult: Boolean = false,
    /** Dominant cover colour from AniList (e.g. "#e4a15d"), used as an instant placeholder. */
    val coverColor: String? = null,
    val tags: List<AnnouncementTag> = emptyList(),
    val trailers: List<AnnouncementTrailer> = emptyList(),
    val externalLinks: List<AnnouncementExternalLink> = emptyList(),
    val relations: List<AnnouncementRelation> = emptyList(),
    val rankings: List<AnnouncementRanking> = emptyList(),
) : Parcelable {
    fun toInitialDetail(): AnnouncementDetail = AnnouncementDetail(
        mediaId = mediaId,
        idMal = idMal,
        siteUrl = siteUrl,
        title = title,
        romajiTitle = romajiTitle,
        nativeTitle = nativeTitle,
        synonyms = synonyms,
        hasEnglishTitle = hasEnglishTitle,
        category = category,
        relationKind = relationKind,
        format = format,
        source = source,
        status = status,
        description = description,
        adaptationSourceType = adaptationSourceType,
        adaptationSourceTitle = adaptationSourceTitle,
        adaptationSourceMediaId = adaptationSourceMediaId,
        episodes = episodes,
        duration = duration,
        season = season,
        seasonYear = expectedYear,
        averageScore = null,
        meanScore = null,
        popularity = popularity,
        favourites = favourites,
        trending = trending,
        countryOfOrigin = countryOfOrigin,
        isLicensed = isLicensed,
        hashtag = hashtag,
        coverImageUrl = coverImageUrl,
        bannerImageUrl = bannerImageUrl,
        coverColor = coverColor,
        exactReleaseDate = exactReleaseDate,
        nextAiringEpisodeNumber = null,
        isAdult = isAdult,
        genres = genres,
        tags = tags,
        studios = studios.map { AnnouncementStudio(name = it, isMain = true) },
        trailers = trailers,
        externalLinks = externalLinks,
        relations = relations,
        rankings = rankings,
    )
}

@Serializable
@Parcelize
data class AnnouncementTag(
    val name: String,
    val rank: Int = 0,
    val isMediaSpoiler: Boolean = false,
    val category: String? = null,
) : Parcelable

@Serializable
@Parcelize
data class AnnouncementStudio(
    val id: Int? = null,
    val name: String,
    val isMain: Boolean = false,
    val siteUrl: String? = null,
) : Parcelable

@Serializable
@Parcelize
data class AnnouncementTrailer(
    val id: String,
    val site: String,
    val title: String = "Trailer",
    val thumbnailUrl: String? = null,
    val embedUrl: String,
    val externalUrl: String,
) : Parcelable

@Serializable
@Parcelize
data class AnnouncementExternalLink(
    val id: Int? = null,
    val site: String,
    val url: String,
    val type: String? = null,
    val language: String? = null,
    val color: String? = null,
) : Parcelable

@Serializable
@Parcelize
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
) : Parcelable

@Serializable
@Parcelize
data class AnnouncementRanking(
    val rank: Int,
    val type: String,
    val allTime: Boolean = false,
    val context: String = "",
    val season: String? = null,
    val year: Int? = null,
) : Parcelable

@Serializable
data class AnnouncementStatusStat(
    val status: String,
    val amount: Int,
)

@Serializable
data class AnnouncementRecommendation(
    val mediaId: Int,
    val title: String,
    val format: String? = null,
    val coverImageUrl: String? = null,
    val coverColor: String? = null,
)

@Serializable
data class AnnouncementAiringNode(
    val episode: Int,
    val airingAt: Long,
)

@Serializable
data class LibraryRelationMatch(
    val libraryTitle: String,
    val relationLabel: String,
    val badgeText: String,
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
    val synonyms: List<String> = emptyList(),
    val hasEnglishTitle: Boolean = false,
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
    val countryOfOrigin: String? = null,
    val isLicensed: Boolean? = null,
    val hashtag: String? = null,
    val coverImageUrl: String? = null,
    val bannerImageUrl: String? = null,
    val coverColor: String? = null,
    val exactReleaseDate: Long? = null,
    val nextAiringEpisodeNumber: Int? = null,
    val isAdult: Boolean = false,
    val genres: List<String> = emptyList(),
    val tags: List<AnnouncementTag> = emptyList(),
    val studios: List<AnnouncementStudio> = emptyList(),
    val trailers: List<AnnouncementTrailer> = emptyList(),
    val externalLinks: List<AnnouncementExternalLink> = emptyList(),
    val relations: List<AnnouncementRelation> = emptyList(),
    val rankings: List<AnnouncementRanking> = emptyList(),
    val statusDistribution: List<AnnouncementStatusStat> = emptyList(),
    val recommendations: List<AnnouncementRecommendation> = emptyList(),
    val upcomingSchedule: List<AnnouncementAiringNode> = emptyList(),
    val characters: List<AnnouncementCredit> = emptyList(),
    val staff: List<AnnouncementCredit> = emptyList(),
)


fun AnnouncementEntry.isSequelEntry(): Boolean =
    relationKind == AnnouncementRelationKind.SEQUEL ||
        relations.any { it.relationType.equals("PREQUEL", ignoreCase = true) }


/**
 * Ultra-compact persistent index note for every NOT_YET_RELEASED AniList title ever seen
 * (both inside the 300/50 core cache and overflow titles scrolled beyond it).
 * Stored gzipped inside `notes.json.gz` so thousands of titles take only a few KB.
 */
@Serializable
data class AnnouncementNote(
    val id: Int,
    val c: Boolean = false, // confirmed exact release date
    val a: Long? = null,    // exactReleaseDate / airingAt epoch ms
    val h: Boolean = false, // isAdult (18+)
    val q: Boolean = false, // isSequel
    val f: String? = null,  // format (TV/MOVIE/OVA/ONA/SPECIAL/etc.)
    val p: Boolean = false, // pinned (tracker or release-date alert enabled)
    val t: Long = 0L,       // lastCheckedAt epoch ms
)
