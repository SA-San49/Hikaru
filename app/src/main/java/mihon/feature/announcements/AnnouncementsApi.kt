package mihon.feature.announcements

import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.LocalDate
import java.time.ZoneOffset

@Suppress("TooManyFunctions")
class AnnouncementsApi(
    private val trackerManager: TrackerManager = Injekt.get(),
    private val networkHelper: NetworkHelper = Injekt.get(),
    private val json: Json = Injekt.get(),
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun fetchAnnouncements(maxPages: Int = MAX_PAGES): List<AnnouncementEntry> = withIOContext {
        val pageLimit = maxPages.coerceIn(1, MAX_PAGES)
        val seenIds = mutableSetOf<Int>()
        val results = mutableListOf<AnnouncementEntry>()
        for (page in 1..pageLimit) {
            val pageResult = fetchPage(page, QUERY_POPULARITY)
            for (dto in pageResult.media) {
                if (seenIds.add(dto.id)) {
                    dto.toAnnouncementEntry()?.let { results.add(it) }
                }
            }
            if (!pageResult.hasNextPage) break
        }
        results
    }

    suspend fun fetchNewestAnnouncements(): List<AnnouncementEntry> = withIOContext {
        val pageResult = fetchPage(1, QUERY_NEWEST_IDS)
        pageResult.media.mapNotNull { it.toAnnouncementEntry() }
    }

    suspend fun fetchMediaDetail(mediaId: Int): AnnouncementDetail? = withIOContext {
        if (mediaId <= 0) return@withIOContext null
        val requestBody = GraphQlRequest(
            query = QUERY_MEDIA_DETAIL,
            variables = mapOf("id" to mediaId),
        )
        val request = Request.Builder()
            .url(ANILIST_GRAPHQL_URL)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post(json.encodeToString(requestBody).toRequestBody(jsonMediaType))
            .build()
        val media = trackerManager.aniList.api.newPublicCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("AniList detail query failed: HTTP ${response.code}")
            }
            val body = response.body.string()
            apiJson.decodeFromString<GraphQlDetailResponse>(body).data?.media
        } ?: return@withIOContext null

        val detail = media.toAnnouncementDetail() ?: return@withIOContext null
        val extraTrailers = media.idMal?.let { fetchJikanPromoTrailers(it) }.orEmpty()
        val mergedTrailers = mergeTrailers(detail.trailers, extraTrailers)
        detail.copy(trailers = mergedTrailers)
    }

    private fun fetchPage(page: Int, query: String): PageResult {
        val requestBody = GraphQlRequest(
            query = query,
            variables = mapOf("page" to page, "perPage" to PER_PAGE),
        )
        val request = Request.Builder()
            .url(ANILIST_GRAPHQL_URL)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post(json.encodeToString(requestBody).toRequestBody(jsonMediaType))
            .build()
        return trackerManager.aniList.api.newPublicCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("AniList announcements query failed: HTTP ${response.code}")
            }
            val body = response.body.string()
            val pageData = apiJson.decodeFromString<GraphQlResponse>(body).data?.page
            PageResult(
                media = pageData?.media.orEmpty(),
                hasNextPage = pageData?.pageInfo?.hasNextPage == true,
            )
        }
    }

    private fun fetchJikanPromoTrailers(malId: Int): List<AnnouncementTrailer> {
        return try {
            val request = Request.Builder()
                .url("https://api.jikan.moe/v4/anime/$malId/videos")
                .build()
            networkHelper.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val parsed = apiJson.decodeFromString<JikanVideosResponse>(response.body.string())
                parsed.data?.promo.orEmpty().mapNotNull { promo ->
                    val ytId = promo.trailer?.youtubeId?.takeIf { it.isNotBlank() }
                        ?: promo.trailer?.embedUrl?.let { extractYouTubeId(it) }
                        ?: promo.trailer?.url?.let { extractYouTubeId(it) }
                        ?: return@mapNotNull null
                    val title = promo.title?.trim()?.takeIf { it.isNotEmpty() } ?: "Trailer"
                    val thumb = promo.trailer?.images?.maximumImageUrl
                        ?: promo.trailer?.images?.largeImageUrl
                        ?: promo.trailer?.images?.imageUrl
                        ?: youtubeThumbnail(ytId)
                    buildYouTubeTrailer(id = ytId, title = title, thumbnail = thumb)
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.DEBUG, e) { "Jikan trailer supplement skipped for malId=$malId" }
            emptyList()
        }
    }

    private fun MediaDto.toAnnouncementEntry(): AnnouncementEntry? {
        val titleText = AnnouncementTextBuilder.preferredTitle(
            english = title.english,
            romaji = title.romaji,
            userPreferred = title.userPreferred,
            native = title.native,
        ) ?: return null
        val romajiText = title.romaji?.trim()?.takeIf { it.isNotEmpty() && !it.equals(titleText, ignoreCase = true) }
        val edges = relations?.edges.orEmpty()
        val animeEdges = edges.filter { it.node.type == "ANIME" }
        val adaptationEdge = edges.firstOrNull { it.relationType == "ADAPTATION" }
        val relationTypes = edges.mapNotNull { it.relationType }
        val relationKind = AnnouncementTextBuilder.classifyRelationKind(source = source, relationTypes = relationTypes)
        val relatedEdge = selectPrimaryAnimeRelation(animeEdges)
        val relatedTitle = relatedEdge?.node?.title?.let {
            AnnouncementTextBuilder.preferredTitle(it.english, it.romaji, it.userPreferred, it.native)
        }
        val adaptationTitle = adaptationEdge?.node?.title?.let {
            AnnouncementTextBuilder.preferredTitle(it.english, it.romaji, it.userPreferred, it.native)
        }
        val adaptationType = AnnouncementTextBuilder.sourceLabel(source)
            ?: adaptationEdge?.node?.format?.let { AnnouncementTextBuilder.sourceLabel(it) }
        val exactReleaseDate = resolveExactReleaseMillis(nextAiringEpisode, startDate)

        return AnnouncementEntry(
            mediaId = id,
            title = titleText,
            romajiTitle = romajiText,
            nativeTitle = title.native?.trim()?.takeIf { it.isNotEmpty() },
            category = AnnouncementTextBuilder.categoryForFormat(format),
            relationKind = relationKind,
            format = format,
            source = source,
            status = status,
            description = AnnouncementTextBuilder.cleanDescription(description),
            adaptationSourceType = adaptationType,
            adaptationSourceTitle = adaptationTitle,
            adaptationSourceMediaId = adaptationEdge?.node?.id,
            expectedYear = seasonYear ?: startDate?.year,
            season = season,
            episodes = episodes,
            duration = duration,
            relatedAniListMediaId = relatedEdge?.node?.id,
            relatedTitle = relatedTitle,
            relatedYear = relatedEdge?.node?.seasonYear ?: relatedEdge?.node?.startDate?.year,
            coverImageUrl = coverImage?.extraLarge ?: coverImage?.large ?: coverImage?.medium,
            bannerImageUrl = bannerImage,
            exactReleaseDate = exactReleaseDate,
            fetchedFrom = "AniList API",
            popularity = popularity,
            favourites = favourites,
            score = averageScore,
            genres = genres.filter { it.isNotBlank() },
            studios = studios?.nodes.orEmpty().mapNotNull { it.name?.trim()?.takeIf(String::isNotEmpty) },
            isAdult = isAdult,
            coverColor = coverImage?.color,
        )
    }

    private fun MediaDetailDto.toAnnouncementDetail(): AnnouncementDetail? {
        val titleText = AnnouncementTextBuilder.preferredTitle(
            english = title.english,
            romaji = title.romaji,
            userPreferred = title.userPreferred,
            native = title.native,
        ) ?: return null
        val romajiText = title.romaji?.trim()?.takeIf { it.isNotEmpty() && !it.equals(titleText, ignoreCase = true) }
        val edges = relations?.edges.orEmpty()
        val adaptationEdge = edges.firstOrNull { it.relationType == "ADAPTATION" }
        val relationTypes = edges.mapNotNull { it.relationType }
        val relationKind = AnnouncementTextBuilder.classifyRelationKind(source = source, relationTypes = relationTypes)
        val adaptationTitle = adaptationEdge?.node?.title?.let {
            AnnouncementTextBuilder.preferredTitle(it.english, it.romaji, it.userPreferred, it.native)
        }
        val adaptationType = AnnouncementTextBuilder.sourceLabel(source)
            ?: adaptationEdge?.node?.format?.let { AnnouncementTextBuilder.sourceLabel(it) }

        val linkList = externalLinks.mapNotNull { link ->
            val linkUrl = link.url?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            AnnouncementExternalLink(
                id = link.id,
                site = link.site?.trim()?.takeIf { it.isNotEmpty() } ?: "Link",
                url = linkUrl,
                type = link.type,
                language = link.language,
                color = link.color,
            )
        }

        val initialTrailers = buildTrailersFromAniList(trailer, linkList)
        val mappedRelations = edges.mapNotNull { edge ->
            val relType = edge.relationType ?: return@mapNotNull null
            val node = edge.node
            val relTitle = AnnouncementTextBuilder.preferredTitle(
                english = node.title.english,
                romaji = node.title.romaji,
                userPreferred = node.title.userPreferred,
                native = node.title.native,
            ) ?: return@mapNotNull null
            val relRomaji = node.title.romaji?.trim()?.takeIf {
                it.isNotEmpty() && !it.equals(relTitle, ignoreCase = true)
            }
            AnnouncementRelation(
                mediaId = node.id,
                relationType = relType,
                title = relTitle,
                romajiTitle = relRomaji,
                mediaType = node.type,
                format = node.format,
                coverImageUrl = node.coverImage?.large ?: node.coverImage?.medium,
                expectedYear = node.seasonYear ?: node.startDate?.year,
                status = node.status,
            )
        }

        val mappedCharacters = characters?.edges.orEmpty().mapNotNull { edge ->
            val node = edge.node ?: return@mapNotNull null
            val charName = node.name?.let { it.full ?: it.userPreferred }?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val charImage = normalizeImageUrl(node.image?.large ?: node.image?.medium)
            val charUrl = node.siteUrl ?: "https://anilist.co/character/${node.id}"
            val vas = edge.voiceActors.mapNotNull { va ->
                val vaName = va.name?.let { it.full ?: it.userPreferred }?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val lang = va.languageV2?.trim()?.takeIf { it.isNotEmpty() }
                if (lang != null) "$vaName ($lang)" else vaName
            }
            val vaFallbackImg = edge.voiceActors.firstNotNullOfOrNull { normalizeImageUrl(it.image?.large ?: it.image?.medium) }
            AnnouncementCredit(
                id = node.id,
                name = charName,
                role = vas.joinToString(", ").ifBlank { edge.role?.lowercase()?.replaceFirstChar(Char::uppercase) },
                character = charName,
                imageUrl = charImage ?: vaFallbackImg,
                url = charUrl,
            )
        }

        val mappedStaff = staff?.edges.orEmpty().mapNotNull { edge ->
            val node = edge.node ?: return@mapNotNull null
            val staffName = node.name?.let { it.full ?: it.userPreferred }?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val staffUrl = node.siteUrl ?: "https://anilist.co/staff/${node.id}"
            AnnouncementCredit(
                id = node.id,
                name = staffName,
                role = edge.role?.trim()?.takeIf { it.isNotEmpty() },
                character = null,
                imageUrl = normalizeImageUrl(node.image?.large ?: node.image?.medium),
                url = staffUrl,
            )
        }

        val mappedStudios = studios?.edges.orEmpty().mapNotNull { edge ->
            val sNode = edge.node ?: return@mapNotNull null
            val sName = sNode.name?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            AnnouncementStudio(
                id = sNode.id,
                name = sName,
                isMain = edge.isMain,
                siteUrl = sNode.siteUrl,
            )
        }

        val mappedTags = tags.mapNotNull { t ->
            val name = t.name?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            AnnouncementTag(
                name = name,
                rank = t.rank ?: 0,
                isMediaSpoiler = t.isMediaSpoiler,
                category = t.category,
            )
        }

        return AnnouncementDetail(
            mediaId = id,
            idMal = idMal,
            siteUrl = siteUrl,
            title = titleText,
            romajiTitle = romajiText,
            nativeTitle = title.native?.trim()?.takeIf { it.isNotEmpty() },
            category = AnnouncementTextBuilder.categoryForFormat(format),
            relationKind = relationKind,
            format = format,
            source = source,
            status = status,
            description = AnnouncementTextBuilder.cleanDescription(description),
            adaptationSourceType = adaptationType,
            adaptationSourceTitle = adaptationTitle,
            adaptationSourceMediaId = adaptationEdge?.node?.id,
            episodes = episodes,
            duration = duration,
            season = season,
            seasonYear = seasonYear ?: startDate?.year,
            averageScore = averageScore,
            meanScore = meanScore,
            popularity = popularity,
            favourites = favourites,
            trending = trending,
            coverImageUrl = coverImage?.extraLarge ?: coverImage?.large ?: coverImage?.medium,
            bannerImageUrl = bannerImage,
            coverColor = coverImage?.color,
            exactReleaseDate = resolveExactReleaseMillis(nextAiringEpisode, startDate),
            nextAiringEpisodeNumber = nextAiringEpisode?.episode,
            genres = genres.filter { it.isNotBlank() },
            tags = mappedTags,
            studios = mappedStudios,
            trailers = initialTrailers,
            externalLinks = linkList,
            relations = mappedRelations,
            characters = mappedCharacters,
            staff = mappedStaff,
        )
    }

    private fun buildTrailersFromAniList(
        trailer: TrailerDto?,
        links: List<AnnouncementExternalLink>,
    ): List<AnnouncementTrailer> {
        val list = mutableListOf<AnnouncementTrailer>()
        val tId = trailer?.id?.trim()?.takeIf { it.isNotEmpty() }
        val tSite = trailer?.site?.trim()?.lowercase()
        if (tId != null && tSite == "youtube") {
            list += buildYouTubeTrailer(
                id = tId,
                title = "Official Trailer",
                thumbnail = trailer.thumbnail ?: youtubeThumbnail(tId),
            )
        } else if (tId != null && tSite == "dailymotion") {
            list += AnnouncementTrailer(
                id = tId,
                site = "dailymotion",
                title = "Official Trailer",
                thumbnailUrl = trailer.thumbnail,
                embedUrl = "https://www.dailymotion.com/embed/video/$tId?autoplay=1",
                externalUrl = "https://www.dailymotion.com/video/$tId",
            )
        }
        links.forEachIndexed { index, link ->
            val ytId = extractYouTubeId(link.url)
            if (ytId != null) {
                list += buildYouTubeTrailer(
                    id = ytId,
                    title = if (link.site.equals("YouTube", ignoreCase = true)) "Trailer ${index + 1}" else link.site,
                    thumbnail = youtubeThumbnail(ytId),
                )
            }
        }
        return mergeTrailers(list, emptyList())
    }

    private fun mergeTrailers(
        primary: List<AnnouncementTrailer>,
        secondary: List<AnnouncementTrailer>,
    ): List<AnnouncementTrailer> {
        val seen = mutableSetOf<String>()
        val merged = mutableListOf<AnnouncementTrailer>()
        for (item in primary + secondary) {
            val key = "${item.site}:${item.id}"
            if (seen.add(key)) {
                merged += item
            }
        }
        return merged
    }

    companion object {
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        private const val PER_PAGE = 50
        private const val MAX_PAGES = 3
        private const val MILLIS_PER_SECOND = 1000L

        internal val apiJson = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            isLenient = true
        }

        private val YT_ID_REGEX = Regex(
            """(?:youtube\.com/(?:watch\?v=|embed/|shorts/)|youtu\.be/)([A-Za-z0-9_-]{6,})""",
        )

        internal fun extractYouTubeId(url: String): String? {
            return YT_ID_REGEX.find(url)?.groupValues?.getOrNull(1)
        }

        private fun youtubeThumbnail(videoId: String): String =
            "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

        private fun buildYouTubeTrailer(id: String, title: String, thumbnail: String?): AnnouncementTrailer {
            return AnnouncementTrailer(
                id = id,
                site = "youtube",
                title = title,
                thumbnailUrl = thumbnail,
                embedUrl = "https://www.youtube-nocookie.com/embed/$id?autoplay=1&playsinline=1&rel=0",
                externalUrl = "https://www.youtube.com/watch?v=$id",
            )
        }

        private fun normalizeImageUrl(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
        }

        private fun selectPrimaryAnimeRelation(animeEdges: List<RelationEdgeDto>): RelationEdgeDto? {
            return animeEdges.firstOrNull { it.relationType == "PREQUEL" }
                ?: animeEdges.firstOrNull { it.relationType == "PARENT" }
                ?: animeEdges.firstOrNull { it.relationType in setOf("SIDE_STORY", "SPIN_OFF") }
                ?: animeEdges.firstOrNull { it.relationType in setOf("ALTERNATIVE", "REMAKE") }
                ?: animeEdges.firstOrNull { it.relationType in setOf("SEQUEL", "CHARACTER", "SUMMARY") }
        }

        private fun resolveExactReleaseMillis(
            nextAiringEpisode: NextAiringEpisodeDto?,
            startDate: StartDateDto?,
        ): Long? {
            val airingAt = nextAiringEpisode?.airingAt
            if (airingAt != null && airingAt > 0L) {
                return airingAt * MILLIS_PER_SECOND
            }
            val year = startDate?.year ?: return null
            val month = startDate.month ?: return null
            val day = startDate.day ?: return null
            return runCatching {
                LocalDate.of(year, month, day)
                    .atStartOfDay(ZoneOffset.UTC)
                    .toInstant()
                    .toEpochMilli()
            }.getOrNull()
        }

        private const val FEED_MEDIA_FIELDS = """
            id
            title { english romaji userPreferred native }
            format
            source
            status
            episodes
            duration
            season
            seasonYear
            averageScore
            popularity
            favourites
            genres
            isAdult
            description(asHtml: false)
            startDate { year month day }
            nextAiringEpisode { airingAt episode }
            coverImage { extraLarge large medium color }
            bannerImage
            studios(isMain: true) { nodes { name } }
            relations {
                edges {
                    relationType(version: 2)
                    node {
                        id
                        type
                        format
                        seasonYear
                        title { english romaji userPreferred native }
                        startDate { year }
                    }
                }
            }
        """

        private const val QUERY_POPULARITY = """
            query Announcements(${'$'}page: Int, ${'$'}perPage: Int) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    pageInfo { hasNextPage }
                    media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """

        private const val QUERY_NEWEST_IDS = """
            query AnnouncementsNewest(${'$'}page: Int, ${'$'}perPage: Int) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    pageInfo { hasNextPage }
                    media(status: NOT_YET_RELEASED, sort: [ID_DESC], type: ANIME) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """

        private const val QUERY_MEDIA_DETAIL = """
            query AnnouncementDetail(${'$'}id: Int) {
                Media(id: ${'$'}id, type: ANIME) {
                    id
                    idMal
                    siteUrl
                    title { english romaji userPreferred native }
                    format
                    source
                    status
                    episodes
                    duration
                    season
                    seasonYear
                    averageScore
                    meanScore
                    popularity
                    favourites
                    trending
                    genres
                    description(asHtml: false)
                    bannerImage
                    coverImage { extraLarge large medium color }
                    startDate { year month day }
                    nextAiringEpisode { airingAt episode timeUntilAiring }
                    tags { name rank isMediaSpoiler category }
                    studios {
                        edges {
                            isMain
                            node { id name siteUrl }
                        }
                    }
                    trailer { id site thumbnail }
                    externalLinks { id site url type language color }
                    relations {
                        edges {
                            relationType(version: 2)
                            node {
                                id
                                type
                                format
                                status
                                seasonYear
                                startDate { year }
                                coverImage { large medium }
                                title { english romaji userPreferred native }
                            }
                        }
                    }
                    characters(sort: [ROLE, RELEVANCE, ID], perPage: 18) {
                        edges {
                            role
                            node {
                                id
                                name { full userPreferred }
                                image { large medium }
                                siteUrl
                            }
                            voiceActors(language: JAPANESE, sort: [RELEVANCE, ID]) {
                                id
                                name { full userPreferred }
                                languageV2
                                image { large medium }
                                siteUrl
                            }
                        }
                    }
                    staff(sort: [RELEVANCE, ID], perPage: 12) {
                        edges {
                            role
                            node {
                                id
                                name { full userPreferred }
                                image { large medium }
                                siteUrl
                            }
                        }
                    }
                }
            }
        """
    }
}

@Serializable
private data class GraphQlRequest(val query: String, val variables: Map<String, Int>)

@Serializable
private data class GraphQlResponse(val data: PageDataWrapper? = null)

@Serializable
private data class PageDataWrapper(
    @SerialName("Page") val page: PageData? = null,
)

@Serializable
private data class PageData(
    val pageInfo: PageInfoDto? = null,
    val media: List<MediaDto> = emptyList(),
)

@Serializable
private data class PageInfoDto(val hasNextPage: Boolean = false)

@Serializable
private data class MediaDto(
    val id: Int,
    val title: TitleDto,
    val format: String? = null,
    val source: String? = null,
    val status: String? = null,
    val episodes: Int? = null,
    val duration: Int? = null,
    val season: String? = null,
    val seasonYear: Int? = null,
    val averageScore: Int? = null,
    val popularity: Int? = null,
    val favourites: Int? = null,
    val genres: List<String> = emptyList(),
    val isAdult: Boolean = false,
    val description: String? = null,
    val startDate: StartDateDto? = null,
    val nextAiringEpisode: NextAiringEpisodeDto? = null,
    val coverImage: CoverImageDto? = null,
    val bannerImage: String? = null,
    val studios: StudioNodesDto? = null,
    val relations: RelationsDto? = null,
)

@Serializable
private data class StudioNodesDto(val nodes: List<StudioSimpleDto> = emptyList())

@Serializable
private data class StudioSimpleDto(val name: String? = null)

@Serializable
private data class NextAiringEpisodeDto(
    val airingAt: Long? = null,
    val episode: Int? = null,
    val timeUntilAiring: Int? = null,
)

@Serializable
private data class TitleDto(
    val english: String? = null,
    val romaji: String? = null,
    val userPreferred: String? = null,
    val native: String? = null,
)

private data class PageResult(
    val media: List<MediaDto>,
    val hasNextPage: Boolean,
)

@Serializable
private data class StartDateDto(
    val year: Int? = null,
    val month: Int? = null,
    val day: Int? = null,
)

@Serializable
private data class CoverImageDto(
    val extraLarge: String? = null,
    val large: String? = null,
    val medium: String? = null,
    val color: String? = null,
)

@Serializable
private data class RelationsDto(val edges: List<RelationEdgeDto> = emptyList())

@Serializable
private data class RelationEdgeDto(
    val relationType: String? = null,
    val node: RelationNodeDto,
)

@Serializable
private data class RelationNodeDto(
    val id: Int,
    val title: TitleDto,
    val startDate: StartDateDto? = null,
    val seasonYear: Int? = null,
    val type: String? = null,
    val format: String? = null,
    val status: String? = null,
    val coverImage: CoverImageDto? = null,
)

@Serializable
private data class GraphQlDetailResponse(val data: DetailDataWrapper? = null)

@Serializable
private data class DetailDataWrapper(
    @SerialName("Media") val media: MediaDetailDto? = null,
)

@Serializable
private data class MediaDetailDto(
    val id: Int,
    val idMal: Int? = null,
    val siteUrl: String? = null,
    val title: TitleDto,
    val format: String? = null,
    val source: String? = null,
    val status: String? = null,
    val episodes: Int? = null,
    val duration: Int? = null,
    val season: String? = null,
    val seasonYear: Int? = null,
    val averageScore: Int? = null,
    val meanScore: Int? = null,
    val popularity: Int? = null,
    val favourites: Int? = null,
    val trending: Int? = null,
    val genres: List<String> = emptyList(),
    val description: String? = null,
    val bannerImage: String? = null,
    val coverImage: CoverImageDto? = null,
    val startDate: StartDateDto? = null,
    val nextAiringEpisode: NextAiringEpisodeDto? = null,
    val tags: List<TagDto> = emptyList(),
    val studios: StudioEdgesDto? = null,
    val trailer: TrailerDto? = null,
    val externalLinks: List<ExternalLinkDto> = emptyList(),
    val relations: RelationsDto? = null,
    val characters: CharacterConnectionDto? = null,
    val staff: StaffConnectionDto? = null,
)

@Serializable
private data class TagDto(
    val name: String? = null,
    val rank: Int? = null,
    val isMediaSpoiler: Boolean = false,
    val category: String? = null,
)

@Serializable
private data class StudioEdgesDto(val edges: List<StudioEdgeDto> = emptyList())

@Serializable
private data class StudioEdgeDto(
    val isMain: Boolean = false,
    val node: StudioNodeDto? = null,
)

@Serializable
private data class StudioNodeDto(
    val id: Int? = null,
    val name: String? = null,
    val siteUrl: String? = null,
)

@Serializable
private data class TrailerDto(
    val id: String? = null,
    val site: String? = null,
    val thumbnail: String? = null,
)

@Serializable
private data class ExternalLinkDto(
    val id: Int? = null,
    val site: String? = null,
    val url: String? = null,
    val type: String? = null,
    val language: String? = null,
    val color: String? = null,
)

@Serializable
private data class CharacterConnectionDto(val edges: List<CharacterEdgeDto> = emptyList())

@Serializable
private data class CharacterEdgeDto(
    val role: String? = null,
    val node: PersonNodeDto? = null,
    val voiceActors: List<PersonNodeDto> = emptyList(),
)

@Serializable
private data class StaffConnectionDto(val edges: List<StaffEdgeDto> = emptyList())

@Serializable
private data class StaffEdgeDto(
    val role: String? = null,
    val node: PersonNodeDto? = null,
)

@Serializable
private data class PersonNodeDto(
    val id: Int? = null,
    val name: PersonNameDto? = null,
    val languageV2: String? = null,
    val image: PersonImageDto? = null,
    val siteUrl: String? = null,
)

@Serializable
private data class PersonNameDto(
    val full: String? = null,
    val userPreferred: String? = null,
)

@Serializable
private data class PersonImageDto(
    val large: String? = null,
    val medium: String? = null,
)

@Serializable
private data class JikanVideosResponse(val data: JikanVideosDataDto? = null)

@Serializable
private data class JikanVideosDataDto(val promo: List<JikanPromoDto> = emptyList())

@Serializable
private data class JikanPromoDto(
    val title: String? = null,
    val trailer: JikanPromoTrailerDto? = null,
)

@Serializable
private data class JikanPromoTrailerDto(
    @SerialName("youtube_id") val youtubeId: String? = null,
    val url: String? = null,
    @SerialName("embed_url") val embedUrl: String? = null,
    val images: JikanTrailerImagesDto? = null,
)

@Serializable
private data class JikanTrailerImagesDto(
    @SerialName("image_url") val imageUrl: String? = null,
    @SerialName("large_image_url") val largeImageUrl: String? = null,
    @SerialName("maximum_image_url") val maximumImageUrl: String? = null,
)
