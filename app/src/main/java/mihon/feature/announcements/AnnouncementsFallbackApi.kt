package mihon.feature.announcements

import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okhttp3.Request
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Uses Jikan's structured upcoming-season endpoint when AniList is unavailable.
 */
class AnnouncementsFallbackApi(
    private val networkHelper: NetworkHelper = Injekt.get(),
    private val json: Json = Injekt.get(),
) {

    fun fetchAnnouncements(): List<AnnouncementEntry> {
        return try {
            fetchInternal()
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) {
                "AnnouncementsFallbackApi: Jikan fetch failed, returning empty list"
            }
            emptyList()
        }
    }

    private fun fetchInternal(): List<AnnouncementEntry> {
        val request = Request.Builder()
            .url("https://api.jikan.moe/v4/seasons/upcoming")
            .build()
        val body = networkHelper.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.body.string()
        }
        val parsed = fallbackJson.decodeFromString<JikanUpcomingResponse>(body)
        return parsed.data.mapNotNull { it.toAnnouncementEntry() }
    }

    private fun JikanAnimeDto.toAnnouncementEntry(): AnnouncementEntry? {
        val titleText = AnnouncementTextBuilder.preferredTitle(
            english = titleEnglish,
            romaji = title,
            userPreferred = title,
        ) ?: return null
        val romajiText = title?.trim()?.takeIf { it.isNotEmpty() && !it.equals(titleText, ignoreCase = true) }
        val category = AnnouncementTextBuilder.categoryForFormat(type)
        val relationKind = AnnouncementTextBuilder.classifyRelationKind(
            source = source?.uppercase()?.replace(' ', '_'),
            relationTypes = emptyList(),
        )
        return AnnouncementEntry(
            // Keep fallback ids in a separate namespace so a MAL id cannot
            // collide with an AniList id in the cache or watchlist.
            mediaId = -malId,
            title = titleText,
            romajiTitle = romajiText,
            category = category,
            relationKind = relationKind,
            format = type?.uppercase(),
            source = source,
            description = AnnouncementTextBuilder.cleanDescription(synopsis),
            adaptationSourceType = AnnouncementTextBuilder.sourceLabel(source?.uppercase()?.replace(' ', '_')),
            expectedYear = year,
            episodes = episodes,
            coverImageUrl = images?.jpg?.largeImageUrl ?: images?.jpg?.imageUrl,
            bannerImageUrl = null,
            exactReleaseDate = null,
            fetchedFrom = "MAL (Jikan, fallback)",
            popularity = members,
            favourites = favorites,
            score = score?.let { (it * TEN).toInt() },
            genres = genres.mapNotNull { it.name?.trim()?.takeIf(String::isNotEmpty) },
            studios = studios.mapNotNull { it.name?.trim()?.takeIf(String::isNotEmpty) },
        )
    }

    companion object {
        private const val TEN = 10.0
        private val fallbackJson = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            isLenient = true
        }
    }
}

@Serializable
private data class JikanUpcomingResponse(val data: List<JikanAnimeDto> = emptyList())

@Serializable
private data class JikanAnimeDto(
    @SerialName("mal_id") val malId: Int,
    val title: String? = null,
    @SerialName("title_english") val titleEnglish: String? = null,
    val type: String? = null,
    val source: String? = null,
    val synopsis: String? = null,
    val year: Int? = null,
    val episodes: Int? = null,
    val score: Double? = null,
    val members: Int? = null,
    val favorites: Int? = null,
    val genres: List<JikanNameDto> = emptyList(),
    val studios: List<JikanNameDto> = emptyList(),
    val images: JikanImagesDto? = null,
)

@Serializable
private data class JikanNameDto(val name: String? = null)

@Serializable
private data class JikanImagesDto(val jpg: JikanJpgDto? = null)

@Serializable
private data class JikanJpgDto(
    @SerialName("image_url") val imageUrl: String? = null,
    @SerialName("large_image_url") val largeImageUrl: String? = null,
)
