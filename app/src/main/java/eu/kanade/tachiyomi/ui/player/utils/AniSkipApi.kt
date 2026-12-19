package eu.kanade.tachiyomi.ui.player.utils

import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.jsonMime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import logcat.LogPriority
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class AniSkipApi(
    private val client: OkHttpClient = Injekt.get<NetworkHelper>().client,
) {
    fun getResult(malId: Int, episodeNumber: Int, episodeLength: Long): List<TimeStamp>? {
        if (malId <= 0 || episodeNumber <= 0) return null
        val exactMatch = fetchSkipTimes(malId, episodeNumber, episodeLength.coerceAtLeast(0L))
        if (!exactMatch.isNullOrEmpty() || episodeLength <= 0L) {
            return exactMatch
        }
        // Streams often differ by a few seconds from AniSkip's recorded runtime;
        // retrying with episodeLength=0 disables strict runtime matching.
        return fetchSkipTimes(malId, episodeNumber, 0L)
    }

    private fun fetchSkipTimes(malId: Int, episodeNumber: Int, episodeLength: Long): List<TimeStamp>? {
        val url =
            "https://api.aniskip.com/v2/skip-times/$malId/$episodeNumber?types[]=ed" +
                "&types[]=mixed-ed&types[]=mixed-op&types[]=op&types[]=recap&episodeLength=$episodeLength"
        return try {
            client.newCall(GET(url)).execute().use { response ->
                if (!response.isSuccessful) {
                    logcat(LogPriority.DEBUG) {
                        "AniSkip HTTP ${response.code} for malId=$malId ep=$episodeNumber len=$episodeLength"
                    }
                    return null
                }
                parseSkipTimes(response.body.string())
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) {
                "AniSkip request failed for malId=$malId ep=$episodeNumber"
            }
            null
        }
    }

    fun getMalIdFromAL(id: Long): Long {
        if (id <= 0L) return 0L
        val query = """
            query (${'$'}id: Int) {
                Media(id: ${'$'}id, type: ANIME) {
                    idMal
                }
            }
        """.trimIndent()
        val payload = buildJsonObject {
            put("query", query)
            putJsonObject("variables") {
                put("id", id)
            }
        }
        return queryAniListMalId(payload.toString())
    }

    fun searchMalIdByTitle(title: String): Long {
        val cleaned = cleanTitleForLookup(title)
        if (cleaned.isBlank()) return 0L
        val query = """
            query (${'$'}search: String) {
                Media(search: ${'$'}search, type: ANIME, sort: [SEARCH_MATCH]) {
                    idMal
                }
            }
        """.trimIndent()
        val payload = buildJsonObject {
            put("query", query)
            putJsonObject("variables") {
                put("search", cleaned)
            }
        }
        return queryAniListMalId(payload.toString())
    }

    private fun queryAniListMalId(payloadJson: String): Long {
        return try {
            client.newCall(
                POST(
                    ANILIST_GRAPHQL_URL,
                    body = payloadJson.toRequestBody(jsonMime),
                ),
            ).execute().use { response ->
                if (!response.isSuccessful) return 0L
                val parsed = aniSkipJson.decodeFromString<AniListMalLookupResponse>(response.body.string())
                parsed.data?.media?.idMal ?: 0L
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "AniList MAL ID lookup failed" }
            0L
        }
    }

    companion object {
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        private val TRAILING_PARENS_REGEX = Regex("""\s*[\(\[](?:TV|SUB|DUB|UNCENSORED|BD|1080P|720P)[\)\]]\s*$""", RegexOption.IGNORE_CASE)

        internal val aniSkipJson = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            isLenient = true
        }

        internal fun parseSkipTimes(rawJson: String): List<TimeStamp>? {
            if (rawJson.isBlank()) return null
            val res = aniSkipJson.decodeFromString<AniSkipResponse>(rawJson)
            if (!res.found) return null
            return res.results
                ?.filter { it.interval.endTime > it.interval.startTime }
                ?.map {
                    TimeStamp(
                        start = it.interval.startTime,
                        end = it.interval.endTime,
                        name = it.skipType.getString(),
                        type = it.skipType.toChapterType(),
                    )
                }
                ?.takeIf { it.isNotEmpty() }
        }

        internal fun cleanTitleForLookup(title: String): String {
            return title
                .replace(TRAILING_PARENS_REGEX, "")
                .trim()
        }
    }
}

@Serializable
data class AniSkipResponse(
    val found: Boolean = false,
    val results: List<Stamp>? = null,
)

@Serializable
data class Stamp(
    val interval: AniSkipInterval,
    val skipType: SkipType,
)

@Serializable
enum class SkipType {
    @SerialName("op")
    OP,

    @SerialName("ed")
    ED,

    @SerialName("recap")
    RECAP,

    @SerialName("mixed-op")
    MIXED_OP,

    @SerialName("mixed-ed")
    MIXED_ED,
    ;

    fun getString(): String {
        return when (this) {
            OP -> "Opening"
            ED -> "Ending"
            RECAP -> "Recap"
            MIXED_OP -> "Mixed-op"
            MIXED_ED -> "Mixed-ed"
        }
    }

    fun toChapterType(): ChapterType {
        return when (this) {
            OP -> ChapterType.Opening
            ED -> ChapterType.Ending
            RECAP -> ChapterType.Recap
            MIXED_OP -> ChapterType.MixedOp
            MIXED_ED -> ChapterType.Ending
        }
    }
}

@Serializable
data class AniSkipInterval(
    val startTime: Double,
    val endTime: Double,
)

@Serializable
private data class AniListMalLookupResponse(
    val data: AniListMalLookupData? = null,
)

@Serializable
private data class AniListMalLookupData(
    @SerialName("Media")
    val media: AniListMalMedia? = null,
)

@Serializable
private data class AniListMalMedia(
    val idMal: Long? = null,
)
