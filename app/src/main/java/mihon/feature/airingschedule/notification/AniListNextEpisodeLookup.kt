package mihon.feature.airingschedule.notification

import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import mihon.feature.airingschedule.AiringScheduleEntry
import mihon.feature.airingschedule.AniListHttpHelper
import mihon.feature.airingschedule.util.ScheduleTitleMatcher
import tachiyomi.core.common.util.lang.withIOContext
import uy.kohesive.injekt.injectLazy
import java.io.IOException

/**
 * Fetches `status`, `episodes` and `nextAiringEpisode` for AniList ids, and resolves LiveChart
 * entries by title (including AniList synonyms for cross-source matching).
 */
class AniListNextEpisodeLookup {
    private val networkHelper: NetworkHelper by injectLazy()
    private val json: Json by injectLazy()
    private val client get() = AniListHttpHelper.createDirectClient(networkHelper)

    data class MediaAiringInfo(
        val mediaId: Int,
        val status: String?,
        val totalEpisodes: Int?,
        val nextEpisode: AiringScheduleEntry?,
        val candidateTitles: List<String> = emptyList(),
    )

    /** Fetches info for every id (AniList ids only, i.e. > 0), batched 50 per request. */
    suspend fun fetch(mediaIds: Collection<Int>): Map<Int, MediaAiringInfo> = withIOContext {
        mediaIds.filter { it > 0 }.distinct().chunked(PAGE_SIZE)
            .flatMap { fetchChunk(it) }
            .associateBy { it.mediaId }
    }

    /** Resolves a LiveChart-only title to AniList airing info (best-effort match by title + synonyms). */
    suspend fun resolveByTitle(titleCandidates: Collection<String>): MediaAiringInfo? = withIOContext {
        val queries = titleCandidates.map { it.trim() }.filter { it.length >= 2 }.distinct().take(4)
        for (queryTitle in queries) {
            val payload = buildJsonObject {
                put("query", SEARCH_QUERY)
                putJsonObject("variables") {
                    put("search", queryTitle)
                }
            }
            val found = runCatching {
                val res = AniListHttpHelper.executePost(
                    client = client,
                    payloadJson = payload.toString(),
                    estimatedCost = 1,
                    allowWebViewFallback = true,
                )
                val result = json.decodeFromString(LookupResponse.serializer(), res.body)
                result.data?.page?.media.orEmpty().map { m -> m.toInfo() }
            }.getOrDefault(emptyList())
            val matched = found.firstOrNull { info ->
                ScheduleTitleMatcher.matchesAny(queryTitle, info.candidateTitles)
            }
            if (matched != null) return@withIOContext matched
        }
        null
    }

    private suspend fun fetchChunk(ids: List<Int>): List<MediaAiringInfo> {
        val payload = buildJsonObject {
            put("query", QUERY)
            putJsonObject("variables") {
                putJsonArray("ids") { ids.forEach { add(it) } }
                put("perPage", PAGE_SIZE)
            }
        }
        val res = AniListHttpHelper.executePost(
            client = client,
            payloadJson = payload.toString(),
            estimatedCost = 1,
            allowWebViewFallback = true,
        )
        val result = json.decodeFromString(LookupResponse.serializer(), res.body)
        if (!result.errors.isNullOrEmpty()) {
            throw IOException("AniList GraphQL error: " + result.errors.mapNotNull { e -> e.message }.joinToString("; "))
        }
        val media = result.data?.page?.media ?: throw IOException("AniList response missing Page data")
        return media.map { it.toInfo() }
    }

    private fun LookupMedia.toInfo(): MediaAiringInfo {
        val aliases = synonyms.orEmpty().filter { it.isNotBlank() }
        val next = nextAiringEpisode?.let { n ->
            AiringScheduleEntry(
                scheduleId = n.id,
                airingAt = n.airingAt.toLong(),
                episode = n.episode,
                mediaId = id,
                titleUserPreferred = title?.userPreferred.orEmpty(),
                titleEnglish = title?.english,
                titleRomaji = title?.romaji,
                titleNative = title?.native,
                coverImageUrl = coverImage?.extraLarge?.takeIf { it.isNotBlank() }
                    ?: coverImage?.large?.takeIf { it.isNotBlank() }
                    ?: coverImage?.medium?.takeIf { it.isNotBlank() }
                    .orEmpty(),
                totalEpisodes = episodes,
                averageScore = averageScore,
                format = format,
                status = status,
                isAdult = isAdult ?: false,
                genres = genres.orEmpty(),
                titleAliases = aliases,
            )
        }
        val titles = (
            listOfNotNull(
                title?.userPreferred,
                title?.english,
                title?.romaji,
                title?.native,
            ) + aliases
            ).filter { it.isNotBlank() }.distinct()
        return MediaAiringInfo(
            mediaId = id,
            status = status,
            totalEpisodes = episodes,
            nextEpisode = next,
            candidateTitles = titles,
        )
    }

    companion object {
        private const val PAGE_SIZE = 50
        private const val QUERY =
            "query NextAiring(\$ids:[Int],\$perPage:Int){Page(page:1,perPage:\$perPage){media(id_in:\$ids,type:ANIME)" +
                "{id status episodes averageScore format isAdult genres synonyms " +
                "title{userPreferred english romaji native}" +
                "coverImage{extraLarge large medium}nextAiringEpisode{id airingAt episode}}}}"
        private const val SEARCH_QUERY =
            "query SearchNextAiring(\$search:String){Page(page:1,perPage:6){media(search:\$search,type:ANIME,sort:POPULARITY_DESC)" +
                "{id status episodes averageScore format isAdult genres synonyms " +
                "title{userPreferred english romaji native}" +
                "coverImage{extraLarge large medium}nextAiringEpisode{id airingAt episode}}}}"
    }
}

@Serializable
private data class LookupResponse(
    val data: LookupData? = null,
    val errors: List<LookupError>? = null,
)

@Serializable
private data class LookupError(val message: String? = null)

@Serializable
private data class LookupData(@SerialName("Page") val page: LookupPage? = null)

@Serializable
private data class LookupPage(val media: List<LookupMedia> = emptyList())

@Serializable
private data class LookupMedia(
    val id: Int,
    val status: String? = null,
    val episodes: Int? = null,
    val averageScore: Int? = null,
    val format: String? = null,
    val isAdult: Boolean? = null,
    val genres: List<String>? = null,
    val synonyms: List<String>? = null,
    val title: LookupTitle? = null,
    val coverImage: LookupCover? = null,
    val nextAiringEpisode: LookupNextAiring? = null,
)

@Serializable
private data class LookupTitle(
    val userPreferred: String? = null,
    val english: String? = null,
    val romaji: String? = null,
    val native: String? = null,
)

@Serializable
private data class LookupCover(
    val extraLarge: String? = null,
    val large: String? = null,
    val medium: String? = null,
)

@Serializable
private data class LookupNextAiring(
    val id: Int = 0,
    val airingAt: Int = 0,
    val episode: Int = 0,
)
