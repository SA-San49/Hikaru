package mihon.feature.announcements

import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonArray
import logcat.LogPriority
import mihon.feature.airingschedule.AniListHttpHelper
import tachiyomi.core.common.util.system.logcat
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap

@Suppress("TooManyFunctions")
class AnnouncementsApi(private val client: OkHttpClient) {

    data class MediaDigest(
        val id: Int,
        val popularity: Int? = null,
        val nextAiringAt: Long? = null,
        val startDateKey: String = "",
        val episodes: Int? = null,
        val titleHash: Int = 0,
    ) {
        fun signature(): String = "${popularity ?: 0}:${nextAiringAt ?: 0L}:$startDateKey:${episodes ?: 0}:$titleHash"
    }

    private val aniZipTitleCache = ConcurrentHashMap<Int, String>()

    suspend fun fetchUpcomingPage(
        page: Int,
        isAdult: Boolean,
        scope: AnnouncementFetchScope = AnnouncementFetchScope.AUTO,
    ): PagedUpcomingResult = withContext(Dispatchers.IO) {
        val maxFuzzyDate = scope.yearsAhead?.let { computeMaxFuzzyDate(it) }
        val query = when {
            isAdult && maxFuzzyDate != null -> QUERY_POPULARITY_ADULT_WITH_MAX_DATE
            isAdult -> QUERY_POPULARITY_ADULT
            maxFuzzyDate != null -> QUERY_POPULARITY_WITH_MAX_DATE
            else -> QUERY_POPULARITY
        }
        val result = fetchPage(
            query = query,
            page = page.coerceAtLeast(1),
            perPage = PER_PAGE,
            startDateLesser = maxFuzzyDate,
        )
        val entries = result.media.mapNotNull { it.toAnnouncementEntry() }.map { entry ->
            if (isAdult) entry.copy(isAdult = true) else entry
        }
        PagedUpcomingResult(
            entries = entries,
            hasNextPage = result.hasNextPage,
            currentPage = page.coerceAtLeast(1),
        )
    }

    data class PagedUpcomingResult(
        val entries: List<AnnouncementEntry>,
        val hasNextPage: Boolean,
        val currentPage: Int,
    )

    suspend fun fetchUpcoming(scope: AnnouncementFetchScope = AnnouncementFetchScope.AUTO): List<AnnouncementEntry> =
        withContext(Dispatchers.IO) {
            val targetCount = scope.maxEntries
            val yearsAhead = scope.yearsAhead
            val maxFuzzyDate = yearsAhead?.let { computeMaxFuzzyDate(it) }
            val dateArg = if (maxFuzzyDate != null) ", startDate_lesser: $maxFuzzyDate" else ""
            val totalPages = ((targetCount + PER_PAGE - 1) / PER_PAGE).coerceIn(1, 6)

            // AniList enforces max query complexity 500; each full FEED_MEDIA_FIELDS page costs ~90.
            // Batch at most 3 pages per aliased call (complexity ~270 <= 500) — cuts 6 round-trips to 2.
            val byId = LinkedHashMap<Int, MediaDto>(targetCount + 100)
            val pageChunks = (1..totalPages).chunked(MAX_POP_PAGES_PER_BATCH)
            for (chunk in pageChunks) {
                val popQuery = buildString {
                    append("query UpcomingPopBatch {")
                    for (p in chunk) {
                        append("p").append(p)
                            .append(": Page(page: ").append(p).append(", perPage: ").append(PER_PAGE).append(") {")
                            .append("pageInfo { hasNextPage } ")
                            .append("media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME, isAdult: false")
                            .append(dateArg).append(") { ")
                            .append(FEED_MEDIA_FIELDS)
                            .append(" } } ")
                    }
                    append("}")
                }
                val popResults = fetchAliasedMediaMap(popQuery, estimatedCost = chunk.size)
                for (p in chunk) {
                    popResults["p$p"]?.forEach { dto ->
                        if (byId.size < targetCount) byId[dto.id] = dto
                    }
                }
            }

            // Batch soonest-airing SFW (2 pages) + adult popularity (1 page) + adult soonest (1 page)
            // in a single aliased HTTP call (4 round-trips -> 1).
            val extraQuery = buildString {
                append("query UpcomingSoonAdultBatch {")
                append("s1: Page(page: 1, perPage: ").append(PER_PAGE).append(") { ")
                    .append("media(status: NOT_YET_RELEASED, sort: [START_DATE], type: ANIME, isAdult: false")
                    .append(dateArg).append(") { ").append(FEED_MEDIA_FIELDS).append(" } } ")
                append("s2: Page(page: 2, perPage: ").append(PER_PAGE).append(") { ")
                    .append("media(status: NOT_YET_RELEASED, sort: [START_DATE], type: ANIME, isAdult: false")
                    .append(dateArg).append(") { ").append(FEED_MEDIA_FIELDS).append(" } } ")
                append("a1: Page(page: 1, perPage: ").append(ADULT_PER_PAGE).append(") { ")
                    .append("media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME, isAdult: true")
                    .append(dateArg).append(") { ").append(FEED_MEDIA_FIELDS).append(" } } ")
                append("as1: Page(page: 1, perPage: ").append(ADULT_PER_PAGE).append(") { ")
                    .append("media(status: NOT_YET_RELEASED, sort: [START_DATE], type: ANIME, isAdult: true")
                    .append(dateArg).append(") { ").append(FEED_MEDIA_FIELDS).append(" } } ")
                append("}")
            }
            val extraResults = runCatching {
                fetchAliasedMediaMap(extraQuery, estimatedCost = 4)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                logcat(LogPriority.WARN, e) {
                    "AnnouncementsApi: extra soonest/adult batch failed"
                }
            }.getOrDefault(emptyMap())

            listOf("s1", "s2").forEach { key ->
                extraResults[key].orEmpty().forEach { dto ->
                    byId.putIfAbsent(dto.id, dto)
                }
            }
            val sfwEntries = byId.values.mapNotNull { it.toAnnouncementEntry() }
            val resultById = LinkedHashMap<Int, AnnouncementEntry>(sfwEntries.size + 60)
            sfwEntries.forEach { resultById[it.mediaId] = it }
            listOf("a1", "as1").forEach { key ->
                extraResults[key].orEmpty().mapNotNull { it.toAnnouncementEntry() }.forEach { adultEntry ->
                    resultById[adultEntry.mediaId] = adultEntry.copy(isAdult = true)
                }
            }
            resultById.values.filter { entry ->
                val st = entry.status?.uppercase()
                st == null || st == "NOT_YET_RELEASED"
            }
        }

    private suspend fun fetchAliasedMediaMap(query: String, estimatedCost: Int): Map<String, List<MediaDto>> {
        val raw = executeGraphQl(
            request = GraphQlIntRequest(query = query, variables = emptyMap()),
            estimatedCost = estimatedCost,
        ) ?: return emptyMap()
        val root = apiJson.parseToJsonElement(raw) as? JsonObject ?: return emptyMap()
        val graphQlError = AniListHttpHelper.parseGraphQlErrors(raw)
        val dataObj = root["data"] as? JsonObject
            ?: throw IllegalStateException(graphQlError ?: "AniList response missing data")
        val out = LinkedHashMap<String, List<MediaDto>>(dataObj.size)
        for ((alias, elem) in dataObj) {
            val pageObj = elem as? JsonObject ?: continue
            val mediaElem = pageObj["media"] as? JsonArray ?: continue
            val parsed = runCatching {
                mediaElem.map { item -> apiJson.decodeFromJsonElement(MediaDto.serializer(), item) }
            }.getOrDefault(emptyList())
            out[alias] = parsed
        }
        return out
    }

    suspend fun fetchUpcomingDigests(scope: AnnouncementFetchScope): List<MediaDigest> = withContext(Dispatchers.IO) {
        val targetCount = scope.maxEntries
        val maxFuzzyDate = scope.yearsAhead?.let { computeMaxFuzzyDate(it) }
        val dateArg = if (maxFuzzyDate != null) ", startDate_lesser: $maxFuzzyDate" else ""
        val totalPages = ((targetCount + PER_PAGE - 1) / PER_PAGE).coerceIn(1, 6)
        val digestFields = "id popularity episodes title { english romaji } startDate { year month day } nextAiringEpisode { airingAt }"
        val batchedQuery = buildString {
            append("query UpcomingDigestsBatch {")
            for (p in 1..totalPages) {
                append("p").append(p)
                    .append(": Page(page: ").append(p).append(", perPage: ").append(PER_PAGE).append(") { ")
                    .append("media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME, isAdult: false")
                    .append(dateArg).append(") { ").append(digestFields).append(" } } ")
            }
            append("a1: Page(page: 1, perPage: ").append(ADULT_PER_PAGE).append(") { ")
                .append("media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME, isAdult: true")
                .append(dateArg).append(") { ").append(digestFields).append(" } } ")
            append("}")
        }
        val raw = executeGraphQl(
            request = GraphQlIntRequest(query = batchedQuery, variables = emptyMap()),
            estimatedCost = totalPages + 1,
        ) ?: return@withContext emptyList()
        val root = apiJson.parseToJsonElement(raw) as? JsonObject ?: return@withContext emptyList()
        val dataObj = root["data"] as? JsonObject ?: return@withContext emptyList()
        val byId = LinkedHashMap<Int, MediaDigest>(targetCount + ADULT_PER_PAGE)
        fun appendAlias(alias: String, respectTarget: Boolean) {
            val pageObj = dataObj[alias] as? JsonObject ?: return
            val mediaArr = pageObj["media"] as? JsonArray ?: return
            mediaArr.forEach { item ->
                val dto = runCatching {
                    apiJson.decodeFromJsonElement(DigestMediaDto.serializer(), item)
                }.getOrNull() ?: return@forEach
                if (respectTarget && byId.size >= targetCount) return@forEach
                if (byId.containsKey(dto.id)) return@forEach
                val dateKey = listOfNotNull(dto.startDate?.year, dto.startDate?.month, dto.startDate?.day)
                    .joinToString("-")
                byId[dto.id] = MediaDigest(
                    id = dto.id,
                    popularity = dto.popularity,
                    nextAiringAt = dto.nextAiringEpisode?.airingAt,
                    startDateKey = dateKey,
                    episodes = dto.episodes,
                    titleHash = (dto.title.english ?: dto.title.romaji.orEmpty()).hashCode(),
                )
            }
        }
        for (p in 1..totalPages) appendAlias("p$p", respectTarget = true)
        appendAlias("a1", respectTarget = false)
        byId.values.toList()
    }

    suspend fun fetchMediaByIds(ids: List<Int>): List<AnnouncementEntry> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext emptyList()
        val chunks = ids.distinct().chunked(PER_PAGE)
        val dtos = coroutineScope {
            chunks.map { batch ->
                async {
                    runCatching { fetchFeedBatch(batch) }.getOrDefault(emptyList())
                }
            }.awaitAll().flatten()
        }
        dtos.mapNotNull { it.toAnnouncementEntry() }
    }

    suspend fun fetchMediaDetailCore(mediaId: Int): AnnouncementDetail? = withContext(Dispatchers.IO) {
        val body = executeGraphQl(
            request = GraphQlIntRequest(
                query = QUERY_MEDIA_DETAIL,
                variables = mapOf("id" to mediaId),
            ),
        ) ?: return@withContext null
        val parsed = apiJson.decodeFromString(GraphQlDetailResponse.serializer(), body)
        parsed.data?.media?.toAnnouncementDetail()
    }

    suspend fun fetchMediaDetailsBatch(mediaIds: List<Int>): List<AnnouncementDetail> = withContext(Dispatchers.IO) {
        if (mediaIds.isEmpty()) return@withContext emptyList()
        val body = executeGraphQl(
            request = GraphQlIdListRequest(
                query = QUERY_MEDIA_DETAIL_BATCH,
                variables = GraphQlIdListVariables(ids = mediaIds.distinct().take(BATCH_DETAIL_LIMIT)),
            ),
        ) ?: return@withContext emptyList()
        val parsed = apiJson.decodeFromString(GraphQlDetailBatchResponse.serializer(), body)
        parsed.data?.page?.media.orEmpty().mapNotNull { it.toAnnouncementDetail() }
    }

    suspend fun fetchJikanTrailers(idMal: Int): List<AnnouncementTrailer> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("https://api.jikan.moe/v4/anime/$idMal/videos")
                .header("Accept", "application/json")
                .get()
                .build()
            val body = client.newCall(req).await().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body.string()
            } ?: return@withContext emptyList()
            val parsed = apiJson.decodeFromString(JikanVideosResponse.serializer(), body)
            parsed.data?.promo.orEmpty().mapNotNull { promo ->
                val tr = promo.trailer ?: return@mapNotNull null
                val ytId = tr.youtubeId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: tr.url?.let(::extractYouTubeId)
                    ?: tr.embedUrl?.let(::extractYouTubeId)
                    ?: return@mapNotNull null
                val thumb = tr.images?.maximumImageUrl
                    ?: tr.images?.largeImageUrl
                    ?: tr.images?.imageUrl
                    ?: youtubeThumbnail(ytId)
                buildYouTubeTrailer(
                    id = ytId,
                    title = promo.title?.trim()?.takeIf { it.isNotEmpty() } ?: "Promotional Video",
                    thumbnail = thumb,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun fetchReverseRelationsBatch(anilistIds: List<Int>): Map<Int, List<AnnouncementRelation>> =
        withContext(Dispatchers.IO) {
            if (anilistIds.isEmpty()) return@withContext emptyMap()
            val result = LinkedHashMap<Int, List<AnnouncementRelation>>()
            val chunks = anilistIds.distinct().chunked(PER_PAGE)
            coroutineScope {
                val pages = chunks.map { chunk ->
                    async {
                        runCatching { fetchReverseRelationsPage(chunk) }.getOrDefault(emptyMap())
                    }
                }.awaitAll()
                pages.forEach { partial -> result.putAll(partial) }
            }
            result
        }

    suspend fun resolveAniZipEnglishTitle(anilistId: Int): String? = withContext(Dispatchers.IO) {
        if (anilistId <= 0) return@withContext null
        aniZipTitleCache[anilistId]?.let { cached ->
            return@withContext cached.ifEmpty { null }
        }
        val title = try {
            val req = Request.Builder()
                .url("https://api.ani.zip/mappings?anilist_id=$anilistId")
                .header("Accept", "application/json")
                .get()
                .build()
            val body = client.newCall(req).await().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body.string()
            }
            if (body.isNullOrBlank()) null else parseAniZipEnglishTitle(body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        aniZipTitleCache[anilistId] = title.orEmpty()
        title
    }

    fun mergeTrailers(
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

    private suspend fun fetchPage(
        query: String,
        page: Int,
        perPage: Int,
        startDateLesser: Int? = null,
    ): PageResult {
        val vars = buildMap {
            put("page", page)
            put("perPage", perPage)
            if (startDateLesser != null) {
                put("startDateLesser", startDateLesser)
            }
        }
        val body = executeGraphQl(GraphQlIntRequest(query = query, variables = vars))
            ?: return PageResult(emptyList(), hasNextPage = false)
        val parsed = apiJson.decodeFromString(GraphQlResponse.serializer(), body)
        val pageData = parsed.data?.page
        return PageResult(
            media = pageData?.media.orEmpty(),
            hasNextPage = pageData?.pageInfo?.hasNextPage ?: false,
        )
    }

    private suspend fun fetchDigestPage(
        query: String,
        page: Int,
        perPage: Int,
        startDateLesser: Int? = null,
    ): List<MediaDigest> {
        val vars = buildMap {
            put("page", page)
            put("perPage", perPage)
            if (startDateLesser != null) {
                put("startDateLesser", startDateLesser)
            }
        }
        val body = executeGraphQl(GraphQlIntRequest(query = query, variables = vars)) ?: return emptyList()
        val parsed = apiJson.decodeFromString(GraphQlDigestResponse.serializer(), body)
        return parsed.data?.page?.media.orEmpty().map { dto ->
            val dateKey = listOfNotNull(dto.startDate?.year, dto.startDate?.month, dto.startDate?.day)
                .joinToString("-")
            MediaDigest(
                id = dto.id,
                popularity = dto.popularity,
                nextAiringAt = dto.nextAiringEpisode?.airingAt,
                startDateKey = dateKey,
                episodes = dto.episodes,
                titleHash = (dto.title.english ?: dto.title.romaji.orEmpty()).hashCode(),
            )
        }
    }

    private suspend fun fetchFeedBatch(ids: List<Int>): List<MediaDto> {
        val body = executeGraphQl(
            GraphQlIdListRequest(
                query = QUERY_MEDIA_BY_IDS,
                variables = GraphQlIdListVariables(ids = ids),
            ),
        ) ?: return emptyList()
        val parsed = apiJson.decodeFromString(GraphQlResponse.serializer(), body)
        return parsed.data?.page?.media.orEmpty()
    }

    private suspend fun fetchReverseRelationsPage(ids: List<Int>): Map<Int, List<AnnouncementRelation>> {
        val body = executeGraphQl(
            GraphQlIdListRequest(
                query = QUERY_REVERSE_RELATIONS,
                variables = GraphQlIdListVariables(ids = ids),
            ),
        ) ?: return emptyMap()
        val parsed = apiJson.decodeFromString(GraphQlReverseRelResponse.serializer(), body)
        return parsed.data?.page?.media.orEmpty().associate { node ->
            val edges = node.relations?.edges.orEmpty().mapNotNull { edge ->
                val relNode = edge.node
                if (relNode.type != null && relNode.type != "ANIME") return@mapNotNull null
                val relTitle = AnnouncementTextBuilder.preferredTitle(
                    english = relNode.title.english,
                    romaji = relNode.title.romaji,
                    userPreferred = relNode.title.userPreferred,
                    native = relNode.title.native,
                    synonyms = relNode.synonyms,
                ) ?: return@mapNotNull null
                AnnouncementRelation(
                    mediaId = relNode.id,
                    relationType = edge.relationType ?: "RELATED",
                    title = relTitle,
                    romajiTitle = relNode.title.romaji,
                    mediaType = relNode.type,
                    format = relNode.format,
                    coverImageUrl = relNode.coverImage?.extraLarge ?: relNode.coverImage?.large ?: relNode.coverImage?.medium,
                    expectedYear = relNode.seasonYear ?: relNode.startDate?.year,
                    status = relNode.status,
                )
            }
            node.id to edges
        }
    }

    private suspend inline fun <reified T> executeGraphQl(request: T, estimatedCost: Int = 1): String? {
        val payload = apiJson.encodeToString(kotlinx.serialization.serializer<T>(), request)
        return try {
            GRAPHQL_SEMAPHORE.withPermit {
                AniListHttpHelper.executePost(
                    client = client,
                    payloadJson = payload,
                    estimatedCost = estimatedCost,
                    allowWebViewFallback = true,
                    url = ANILIST_GRAPHQL_URL,
                ).body
            }
        } catch (e: AniListHttpHelper.RetryableAniListException) {
            if (e.code == HTTP_TOO_MANY_REQUESTS) throw RateLimitedException(e.retryAfterMs)
            throw e
        }
    }

    suspend fun fetchAniListIdsByMal(malIds: Collection<Int>): Map<Int, Int> = withContext(Dispatchers.IO) {
        val distinct = malIds.filter { it > 0 }.distinct()
        if (distinct.isEmpty()) return@withContext emptyMap()
        val result = LinkedHashMap<Int, Int>(distinct.size)
        for (chunk in distinct.chunked(BATCH_QUERY_SIZE)) {
            val raw = runCatching {
                executeGraphQl(
                    GraphQlIdListRequest(
                        query = QUERY_IDS_BY_MAL,
                        variables = GraphQlIdListVariables(chunk),
                    ),
                )
            }.getOrNull() ?: continue
            val parsed = runCatching {
                apiJson.decodeFromString(GraphQlMalMappingResponse.serializer(), raw)
            }.getOrNull() ?: continue
            parsed.data?.page?.media.orEmpty().forEach { item ->
                val malId = item.idMal
                if (malId != null && malId > 0 && item.id > 0) {
                    result[malId] = item.id
                }
            }
        }
        result
    }

    private fun parseAniZipEnglishTitle(raw: String): String? {
        val root = runCatching { apiJson.decodeFromString(JsonElement.serializer(), raw) }.getOrNull()
            as? JsonObject ?: return null
        val titles = root["titles"] as? JsonObject ?: return null
        val en = (titles["en"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        if (en != null) return en
        return (titles["x-jat"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf {
            it.isNotEmpty() && AnnouncementTextBuilder.isLikelyEnglishTitle(it)
        }
    }

    private fun MediaDto.toAnnouncementEntry(): AnnouncementEntry? {
        val edges = relations?.edges.orEmpty()
        val adaptationEdge = edges.firstOrNull {
            it.relationType == "ADAPTATION" || (it.node.type == "MANGA" && it.relationType == "SOURCE")
        }
        val animeEdges = edges.filter { it.node.type == "ANIME" || it.node.type == null }
        val primaryAnimeRel = selectPrimaryAnimeRelation(animeEdges)
        val relatedEn = animeEdges
            .firstOrNull { it.relationType == "PREQUEL" || it.relationType == "PARENT" }
            ?.node?.title?.english

        val primaryTitle = AnnouncementTextBuilder.preferredTitle(
            english = title.english,
            romaji = title.romaji,
            userPreferred = title.userPreferred,
            native = title.native,
            synonyms = synonyms,
            relatedEnglishTitle = relatedEn,
        ) ?: return null

        val hasEn = AnnouncementTextBuilder.hasConfirmedEnglishTitle(
            english = title.english,
            userPreferred = title.userPreferred,
            romaji = title.romaji,
            synonyms = synonyms,
        ) || (relatedEn != null && AnnouncementTextBuilder.extractSeasonOrPartSuffix(title.romaji) != null)

        val romaji = title.romaji?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals(primaryTitle, ignoreCase = true)
        }
        val relationKind = AnnouncementTextBuilder.classifyRelationKind(
            source = source,
            relationTypes = edges.mapNotNull { it.relationType },
        )

        val adaptationTitle = adaptationEdge?.node?.let { node ->
            AnnouncementTextBuilder.preferredTitle(
                english = node.title.english,
                romaji = node.title.romaji,
                userPreferred = node.title.userPreferred,
                native = node.title.native,
                synonyms = node.synonyms,
            )
        }
        val adaptationType = AnnouncementTextBuilder.sourceLabel(source)
            ?: adaptationEdge?.node?.format?.let { AnnouncementTextBuilder.sourceLabel(it) }

        val relatedTitle = primaryAnimeRel?.node?.let { node ->
            AnnouncementTextBuilder.preferredTitle(
                english = node.title.english,
                romaji = node.title.romaji,
                userPreferred = node.title.userPreferred,
                native = node.title.native,
                synonyms = node.synonyms,
            )
        }

        val mappedRelations = edges.mapNotNull { edge ->
            val node = edge.node
            val relTitle = AnnouncementTextBuilder.preferredTitle(
                english = node.title.english,
                romaji = node.title.romaji,
                userPreferred = node.title.userPreferred,
                native = node.title.native,
                synonyms = node.synonyms,
            ) ?: return@mapNotNull null
            AnnouncementRelation(
                mediaId = node.id,
                relationType = edge.relationType ?: "RELATED",
                title = relTitle,
                romajiTitle = node.title.romaji?.trim()?.takeIf { !it.equals(relTitle, ignoreCase = true) },
                mediaType = node.type,
                format = node.format,
                coverImageUrl = node.coverImage?.extraLarge ?: node.coverImage?.large ?: node.coverImage?.medium,
                expectedYear = node.seasonYear ?: node.startDate?.year,
                status = node.status,
            )
        }

        val linkList = externalLinks.mapNotNull { link ->
            val url = link.url?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            AnnouncementExternalLink(
                id = link.id,
                site = link.site?.trim()?.takeIf { it.isNotEmpty() } ?: "Link",
                url = url,
                type = link.type,
                language = link.language,
                color = link.color,
            )
        }
        val trailers = buildTrailersFromAniList(trailer, linkList)
        val mappedTags = tags.mapNotNull { t ->
            val name = t.name?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            AnnouncementTag(
                name = name,
                rank = t.rank ?: 0,
                isMediaSpoiler = t.isMediaSpoiler,
                category = t.category,
            )
        }
        val mappedRankings = rankings
            .filter { !it.type.equals("RATED", ignoreCase = true) && (it.rank ?: 0) > 0 }
            .map { r ->
                AnnouncementRanking(
                    rank = r.rank ?: 0,
                    type = r.type ?: "POPULAR",
                    allTime = r.allTime,
                    context = r.context.orEmpty(),
                    season = r.season,
                    year = r.year,
                )
            }

        return AnnouncementEntry(
            mediaId = id,
            idMal = idMal,
            siteUrl = siteUrl ?: "https://anilist.co/anime/$id",
            title = primaryTitle,
            romajiTitle = romaji,
            nativeTitle = title.native?.trim()?.takeIf { it.isNotEmpty() },
            synonyms = synonyms.filter { it.isNotBlank() },
            hasEnglishTitle = hasEn,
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
            relatedAniListMediaId = primaryAnimeRel?.node?.id,
            relatedTitle = relatedTitle,
            relatedYear = primaryAnimeRel?.node?.seasonYear ?: primaryAnimeRel?.node?.startDate?.year,
            coverImageUrl = coverImage?.extraLarge ?: coverImage?.large ?: coverImage?.medium,
            bannerImageUrl = bannerImage,
            exactReleaseDate = resolveExactReleaseMillis(nextAiringEpisode, startDate),
            popularity = popularity,
            favourites = favourites,
            score = averageScore,
            trending = trending,
            countryOfOrigin = countryOfOrigin,
            isLicensed = isLicensed,
            hashtag = hashtag?.trim()?.takeIf { it.isNotEmpty() },
            genres = genres.filter { it.isNotBlank() },
            studios = studios?.nodes.orEmpty().mapNotNull { it.name?.trim()?.takeIf(String::isNotEmpty) },
            isAdult = AnnouncementAdultClassifier.isAdult(
                isAdultFlag = isAdult,
                genres = genres,
                tags = mappedTags,
                studios = studios?.nodes.orEmpty().mapNotNull { it.name?.trim()?.takeIf(String::isNotEmpty) },
                durationMinutes = duration,
            ),
            coverColor = coverImage?.color,
            tags = mappedTags,
            trailers = trailers,
            externalLinks = linkList,
            relations = mappedRelations,
            rankings = mappedRankings,
        )
    }

    private fun MediaDetailDto.toAnnouncementDetail(): AnnouncementDetail? {
        val edges = relations?.edges.orEmpty()
        val animeEdges = edges.filter { it.node.type == "ANIME" || it.node.type == null }
        val relatedEn = animeEdges
            .firstOrNull { it.relationType == "PREQUEL" || it.relationType == "PARENT" }
            ?.node?.title?.english

        val titleText = AnnouncementTextBuilder.preferredTitle(
            english = title.english,
            romaji = title.romaji,
            userPreferred = title.userPreferred,
            native = title.native,
            synonyms = synonyms,
            relatedEnglishTitle = relatedEn,
        ) ?: return null

        val hasEn = AnnouncementTextBuilder.hasConfirmedEnglishTitle(
            english = title.english,
            userPreferred = title.userPreferred,
            romaji = title.romaji,
            synonyms = synonyms,
        ) || (relatedEn != null && AnnouncementTextBuilder.extractSeasonOrPartSuffix(title.romaji) != null)

        val romajiText = title.romaji?.trim()?.takeIf { !it.equals(titleText, ignoreCase = true) }

        val adaptationEdge = edges.firstOrNull {
            it.relationType == "ADAPTATION" || (it.node.type == "MANGA" && it.relationType == "SOURCE")
        }
        val adaptationType = AnnouncementTextBuilder.sourceLabel(source)
            ?: adaptationEdge?.node?.format?.let { AnnouncementTextBuilder.sourceLabel(it) }
        val adaptationTitle = adaptationEdge?.node?.let { node ->
            AnnouncementTextBuilder.preferredTitle(
                english = node.title.english,
                romaji = node.title.romaji,
                userPreferred = node.title.userPreferred,
                native = node.title.native,
                synonyms = node.synonyms,
            )
        }

        val relationKind = AnnouncementTextBuilder.classifyRelationKind(
            source = source,
            relationTypes = edges.mapNotNull { it.relationType },
        )

        val mappedRelations = edges.mapNotNull { edge ->
            val node = edge.node
            val relTitle = AnnouncementTextBuilder.preferredTitle(
                english = node.title.english,
                romaji = node.title.romaji,
                userPreferred = node.title.userPreferred,
                native = node.title.native,
                synonyms = node.synonyms,
            ) ?: return@mapNotNull null
            AnnouncementRelation(
                mediaId = node.id,
                relationType = edge.relationType ?: "RELATED",
                title = relTitle,
                romajiTitle = node.title.romaji?.trim()?.takeIf { !it.equals(relTitle, ignoreCase = true) },
                mediaType = node.type,
                format = node.format,
                coverImageUrl = node.coverImage?.extraLarge ?: node.coverImage?.large ?: node.coverImage?.medium,
                expectedYear = node.seasonYear ?: node.startDate?.year,
                status = node.status,
            )
        }

        val linkList = externalLinks.mapNotNull { link ->
            val url = link.url?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            AnnouncementExternalLink(
                id = link.id,
                site = link.site?.trim()?.takeIf { it.isNotEmpty() } ?: "Link",
                url = url,
                type = link.type,
                language = link.language,
                color = link.color,
            )
        }

        val initialTrailers = buildTrailersFromAniList(trailer, linkList)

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
            val vaFallbackImg = edge.voiceActors.firstNotNullOfOrNull {
                normalizeImageUrl(it.image?.large ?: it.image?.medium)
            }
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

        val mappedRankings = rankings
            .filter { !it.type.equals("RATED", ignoreCase = true) && (it.rank ?: 0) > 0 }
            .map { r ->
                AnnouncementRanking(
                    rank = r.rank ?: 0,
                    type = r.type ?: "POPULAR",
                    allTime = r.allTime,
                    context = r.context.orEmpty(),
                    season = r.season,
                    year = r.year,
                )
            }

        val mappedStatusDist = stats?.statusDistribution.orEmpty().mapNotNull { stat ->
            val st = stat.status?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val amount = stat.amount ?: 0
            if (amount <= 0) return@mapNotNull null
            AnnouncementStatusStat(status = st, amount = amount)
        }

        val mappedRecs = recommendations?.nodes.orEmpty().mapNotNull { node ->
            val rec = node.mediaRecommendation ?: return@mapNotNull null
            val recTitle = AnnouncementTextBuilder.preferredTitle(
                english = rec.title.english,
                romaji = rec.title.romaji,
                userPreferred = rec.title.userPreferred,
                native = rec.title.native,
                synonyms = rec.synonyms,
            ) ?: return@mapNotNull null
            AnnouncementRecommendation(
                mediaId = rec.id,
                title = recTitle,
                format = rec.format,
                coverImageUrl = rec.coverImage?.extraLarge ?: rec.coverImage?.large ?: rec.coverImage?.medium,
                coverColor = rec.coverImage?.color,
            )
        }

        val mappedSchedule = airingSchedule?.nodes.orEmpty()
            .filter { (it.airingAt ?: 0L) > 0L && (it.episode ?: 0) > 0 }
            .map { AnnouncementAiringNode(episode = it.episode ?: 0, airingAt = it.airingAt ?: 0L) }

        return AnnouncementDetail(
            mediaId = id,
            idMal = idMal,
            siteUrl = siteUrl,
            title = titleText,
            romajiTitle = romajiText,
            nativeTitle = title.native?.trim()?.takeIf { it.isNotEmpty() },
            synonyms = synonyms.filter { it.isNotBlank() },
            hasEnglishTitle = hasEn,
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
            averageScore = null,
            meanScore = null,
            popularity = popularity,
            favourites = favourites,
            trending = trending,
            countryOfOrigin = countryOfOrigin,
            isLicensed = isLicensed,
            hashtag = hashtag?.trim()?.takeIf { it.isNotEmpty() },
            coverImageUrl = coverImage?.extraLarge ?: coverImage?.large ?: coverImage?.medium,
            bannerImageUrl = bannerImage,
            coverColor = coverImage?.color,
            exactReleaseDate = resolveExactReleaseMillis(nextAiringEpisode, startDate),
            nextAiringEpisodeNumber = nextAiringEpisode?.episode,
            isAdult = AnnouncementAdultClassifier.isAdult(
                isAdultFlag = isAdult,
                genres = genres,
                tags = mappedTags,
                studios = mappedStudios.map { it.name },
                durationMinutes = duration,
            ),
            genres = genres.filter { it.isNotBlank() },
            tags = mappedTags,
            studios = mappedStudios,
            trailers = initialTrailers,
            externalLinks = linkList,
            relations = mappedRelations,
            rankings = mappedRankings,
            statusDistribution = mappedStatusDist,
            recommendations = mappedRecs,
            upcomingSchedule = mappedSchedule,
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

    companion object {
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        private const val PER_PAGE = 50
        private const val MAX_POP_PAGES_PER_BATCH = 3
        private const val BATCH_DETAIL_LIMIT = 10
        private const val FUZZY_YEAR_MULTIPLIER = 10000
        private const val FUZZY_END_MONTH_DAY = 1231
        private const val MILLIS_PER_SECOND = 1000L

        internal val apiJson = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            isLenient = true
        }

        private val YT_ID_REGEX = Regex(
            """(?:youtube\.com/(?:watch\?v=|embed/|shorts/)|youtu\.be/)([A-Za-z0-9_-]{6,})""",
        )

        internal fun extractYouTubeId(url: String): String? =
            YT_ID_REGEX.find(url)?.groupValues?.getOrNull(1)

        private fun computeMaxFuzzyDate(yearsAhead: Int): Int {
            val targetYear = LocalDate.now(ZoneOffset.UTC).year + yearsAhead
            return targetYear * FUZZY_YEAR_MULTIPLIER + FUZZY_END_MONTH_DAY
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
            idMal
            siteUrl
            title { english romaji userPreferred native }
            synonyms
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
            trending
            countryOfOrigin
            isLicensed
            hashtag
            genres
            isAdult
            description(asHtml: false)
            startDate { year month day }
            nextAiringEpisode { airingAt episode }
            coverImage { extraLarge large medium color }
            bannerImage
            studios(isMain: true) { nodes { name } }
            tags { name rank isMediaSpoiler category }
            trailer { id site thumbnail }
            externalLinks { id site url type language color }
            rankings { rank type allTime context season year }
            relations {
                edges {
                    relationType(version: 2)
                    node {
                        id
                        type
                        format
                        status
                        seasonYear
                        coverImage { extraLarge large medium }
                        title { english romaji userPreferred native }
                        synonyms
                        startDate { year }
                    }
                }
            }
        """

        private const val DETAIL_MEDIA_FIELDS = """
            id
            idMal
            siteUrl
            title { english romaji userPreferred native }
            synonyms
            format
            source
            status
            episodes
            duration
            season
            seasonYear
            popularity
            favourites
            trending
            countryOfOrigin
            isLicensed
            hashtag
            genres
            isAdult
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
            rankings { rank type allTime context season year }
            stats { statusDistribution { status amount } }
            airingSchedule(notYetAired: true, perPage: 50) {
                nodes { episode airingAt }
            }
            recommendations(sort: [RATING_DESC], perPage: 8) {
                nodes {
                    mediaRecommendation {
                        id
                        format
                        title { english romaji userPreferred native }
                        synonyms
                        coverImage { extraLarge large medium color }
                    }
                }
            }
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
                        coverImage { extraLarge large medium }
                        title { english romaji userPreferred native }
                        synonyms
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
        """

        private const val ADULT_PER_PAGE = 50
        private const val QUERY_SOONEST_ADULT = """
            query AnnouncementsSoonestAdult(${'$'}page: Int, ${'$'}perPage: Int) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    pageInfo { hasNextPage }
                    media(status: NOT_YET_RELEASED, sort: [START_DATE], type: ANIME, isAdult: true) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """
        private const val QUERY_SOONEST_ADULT_WITH_MAX_DATE = """
            query AnnouncementsSoonestAdult(${'$'}page: Int, ${'$'}perPage: Int, ${'$'}startDateLesser: FuzzyDateInt) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    pageInfo { hasNextPage }
                    media(status: NOT_YET_RELEASED, sort: [START_DATE], type: ANIME, isAdult: true, startDate_lesser: ${'$'}startDateLesser) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """
        private const val QUERY_POPULARITY_ADULT = """
            query AnnouncementsAdult(${'$'}page: Int, ${'$'}perPage: Int) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    pageInfo { hasNextPage }
                    media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME, isAdult: true) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """
        private const val QUERY_POPULARITY_ADULT_WITH_MAX_DATE = """
            query AnnouncementsAdult(${'$'}page: Int, ${'$'}perPage: Int, ${'$'}startDateLesser: FuzzyDateInt) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    pageInfo { hasNextPage }
                    media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME, isAdult: true, startDate_lesser: ${'$'}startDateLesser) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """
        private const val QUERY_IDS_ADULT = """
            query AnnouncementDigestsAdult(${'$'}page: Int, ${'$'}perPage: Int) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME, isAdult: true) {
                        id
                        popularity
                        episodes
                        title { english romaji }
                        startDate { year month day }
                        nextAiringEpisode { airingAt }
                    }
                }
            }
        """
        private const val QUERY_IDS_ADULT_WITH_MAX_DATE = """
            query AnnouncementDigestsAdult(${'$'}page: Int, ${'$'}perPage: Int, ${'$'}startDateLesser: FuzzyDateInt) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME, isAdult: true, startDate_lesser: ${'$'}startDateLesser) {
                        id
                        popularity
                        episodes
                        title { english romaji }
                        startDate { year month day }
                        nextAiringEpisode { airingAt }
                    }
                }
            }
        """
        private const val QUERY_SOONEST = """
            query AnnouncementsSoonest(${'$'}page: Int, ${'$'}perPage: Int) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    pageInfo { hasNextPage }
                    media(status: NOT_YET_RELEASED, sort: [START_DATE], type: ANIME, isAdult: false) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """
        private const val QUERY_SOONEST_WITH_MAX_DATE = """
            query AnnouncementsSoonest(${'$'}page: Int, ${'$'}perPage: Int, ${'$'}startDateLesser: FuzzyDateInt) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    pageInfo { hasNextPage }
                    media(status: NOT_YET_RELEASED, sort: [START_DATE], type: ANIME, isAdult: false, startDate_lesser: ${'$'}startDateLesser) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """
        private const val QUERY_POPULARITY = """
            query Announcements(${'$'}page: Int, ${'$'}perPage: Int) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    pageInfo { hasNextPage }
                    media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME, isAdult: false) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """

        private const val QUERY_POPULARITY_WITH_MAX_DATE = """
            query Announcements(${'$'}page: Int, ${'$'}perPage: Int, ${'$'}startDateLesser: FuzzyDateInt) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    pageInfo { hasNextPage }
                    media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME, isAdult: false, startDate_lesser: ${'$'}startDateLesser) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """

        private const val QUERY_NEWEST_IDS = """
            query AnnouncementsNewest(${'$'}page: Int, ${'$'}perPage: Int) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    pageInfo { hasNextPage }
                    media(status: NOT_YET_RELEASED, sort: [ID_DESC], type: ANIME, isAdult: false) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """

        private const val QUERY_NEWEST_WITH_MAX_DATE = """
            query AnnouncementsNewest(${'$'}page: Int, ${'$'}perPage: Int, ${'$'}startDateLesser: FuzzyDateInt) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    pageInfo { hasNextPage }
                    media(status: NOT_YET_RELEASED, sort: [ID_DESC], type: ANIME, isAdult: false, startDate_lesser: ${'$'}startDateLesser) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """

        private const val QUERY_IDS_AUTO = """
            query AnnouncementDigests(${'$'}page: Int, ${'$'}perPage: Int) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME, isAdult: false) {
                        id
                        popularity
                        episodes
                        title { english romaji }
                        startDate { year month day }
                        nextAiringEpisode { airingAt }
                    }
                }
            }
        """

        private const val QUERY_IDS_WITH_MAX_DATE = """
            query AnnouncementDigests(${'$'}page: Int, ${'$'}perPage: Int, ${'$'}startDateLesser: FuzzyDateInt) {
                Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                    media(status: NOT_YET_RELEASED, sort: [POPULARITY_DESC], type: ANIME, isAdult: false, startDate_lesser: ${'$'}startDateLesser) {
                        id
                        popularity
                        episodes
                        title { english romaji }
                        startDate { year month day }
                        nextAiringEpisode { airingAt }
                    }
                }
            }
        """

        private const val QUERY_MEDIA_BY_IDS = """
            query AnnouncementsByIds(${'$'}ids: [Int]) {
                Page(page: 1, perPage: 50) {
                    pageInfo { hasNextPage }
                    media(id_in: ${'$'}ids, type: ANIME) {
                        $FEED_MEDIA_FIELDS
                    }
                }
            }
        """

        private const val QUERY_MEDIA_DETAIL = """
            query AnnouncementDetail(${'$'}id: Int) {
                Media(id: ${'$'}id, type: ANIME) {
                    $DETAIL_MEDIA_FIELDS
                }
            }
        """

        private const val QUERY_MEDIA_DETAIL_BATCH = """
            query AnnouncementDetailBatch(${'$'}ids: [Int]) {
                Page(page: 1, perPage: 10) {
                    media(id_in: ${'$'}ids, type: ANIME) {
                        $DETAIL_MEDIA_FIELDS
                    }
                }
            }
        """

        private const val GRAPHQL_CONCURRENCY = 2
        private const val GRAPHQL_MAX_ATTEMPTS = 3
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val MAX_RETRY_WAIT_MS = 8_000L
        private const val BASE_RETRY_WAIT_MS = 1_200L
        private const val BATCH_QUERY_SIZE = 50
        private val HTTP_SERVER_ERROR_RANGE = 500..599
        private val GRAPHQL_SEMAPHORE = Semaphore(GRAPHQL_CONCURRENCY)

        private const val QUERY_IDS_BY_MAL = """
            query ResolveIdsByMal(${'$'}ids: [Int]) {
                Page(page: 1, perPage: 50) {
                    media(idMal_in: ${'$'}ids, type: ANIME) {
                        id
                        idMal
                    }
                }
            }
        """

        private const val QUERY_REVERSE_RELATIONS = """
            query ReverseLibraryRelations(${'$'}ids: [Int]) {
                Page(page: 1, perPage: 50) {
                    media(id_in: ${'$'}ids, type: ANIME) {
                        id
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
                                    coverImage { extraLarge large medium }
                                    title { english romaji userPreferred native }
                                    synonyms
                                }
                            }
                        }
                    }
                }
            }
        """
    }
}

@Serializable
private data class GraphQlIntRequest(val query: String, val variables: Map<String, Int>)

@Serializable
private data class GraphQlIdListRequest(val query: String, val variables: GraphQlIdListVariables)

@Serializable
private data class GraphQlIdListVariables(val ids: List<Int>)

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
private data class GraphQlDigestResponse(val data: DigestPageWrapper? = null)

@Serializable
private data class DigestPageWrapper(@SerialName("Page") val page: DigestPageData? = null)

@Serializable
private data class DigestPageData(val media: List<DigestMediaDto> = emptyList())

@Serializable
private data class DigestMediaDto(
    val id: Int,
    val popularity: Int? = null,
    val episodes: Int? = null,
    val title: TitleDto,
    val startDate: StartDateDto? = null,
    val nextAiringEpisode: NextAiringEpisodeDto? = null,
)

@Serializable
private data class GraphQlReverseRelResponse(val data: ReverseRelPageWrapper? = null)

@Serializable
private data class ReverseRelPageWrapper(@SerialName("Page") val page: ReverseRelPageData? = null)

@Serializable
private data class ReverseRelPageData(val media: List<ReverseRelMediaDto> = emptyList())

@Serializable
private data class ReverseRelMediaDto(
    val id: Int,
    val relations: RelationsDto? = null,
)

@Serializable
private data class MediaDto(
    val id: Int,
    val idMal: Int? = null,
    val siteUrl: String? = null,
    val title: TitleDto,
    val synonyms: List<String> = emptyList(),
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
    val trending: Int? = null,
    val countryOfOrigin: String? = null,
    val isLicensed: Boolean? = null,
    val hashtag: String? = null,
    val genres: List<String> = emptyList(),
    val isAdult: Boolean = false,
    val description: String? = null,
    val startDate: StartDateDto? = null,
    val nextAiringEpisode: NextAiringEpisodeDto? = null,
    val coverImage: CoverImageDto? = null,
    val bannerImage: String? = null,
    val studios: StudioNodesDto? = null,
    val tags: List<TagDto> = emptyList(),
    val trailer: TrailerDto? = null,
    val externalLinks: List<ExternalLinkDto> = emptyList(),
    val rankings: List<RankingDto> = emptyList(),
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
    val synonyms: List<String> = emptyList(),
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
private data class GraphQlDetailBatchResponse(val data: DetailBatchPageWrapper? = null)

@Serializable
private data class DetailBatchPageWrapper(@SerialName("Page") val page: DetailBatchPageData? = null)

@Serializable
private data class DetailBatchPageData(val media: List<MediaDetailDto> = emptyList())

@Serializable
private data class MediaDetailDto(
    val id: Int,
    val idMal: Int? = null,
    val siteUrl: String? = null,
    val title: TitleDto,
    val synonyms: List<String> = emptyList(),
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
    val countryOfOrigin: String? = null,
    val isLicensed: Boolean? = null,
    val hashtag: String? = null,
    val genres: List<String> = emptyList(),
    val isAdult: Boolean = false,
    val description: String? = null,
    val bannerImage: String? = null,
    val coverImage: CoverImageDto? = null,
    val startDate: StartDateDto? = null,
    val nextAiringEpisode: NextAiringEpisodeDto? = null,
    val tags: List<TagDto> = emptyList(),
    val studios: StudioEdgesDto? = null,
    val trailer: TrailerDto? = null,
    val externalLinks: List<ExternalLinkDto> = emptyList(),
    val rankings: List<RankingDto> = emptyList(),
    val stats: StatsDto? = null,
    val airingSchedule: AiringScheduleConnectionDto? = null,
    val recommendations: RecommendationConnectionDto? = null,
    val relations: RelationsDto? = null,
    val characters: CharacterConnectionDto? = null,
    val staff: StaffConnectionDto? = null,
)

@Serializable
private data class RankingDto(
    val rank: Int? = null,
    val type: String? = null,
    val allTime: Boolean = false,
    val context: String? = null,
    val season: String? = null,
    val year: Int? = null,
)

@Serializable
private data class StatsDto(
    val statusDistribution: List<StatusStatDto> = emptyList(),
)

@Serializable
private data class StatusStatDto(
    val status: String? = null,
    val amount: Int? = null,
)

@Serializable
private data class AiringScheduleConnectionDto(
    val nodes: List<AiringScheduleNodeDto> = emptyList(),
)

@Serializable
private data class AiringScheduleNodeDto(
    val episode: Int? = null,
    val airingAt: Long? = null,
)

@Serializable
private data class RecommendationConnectionDto(
    val nodes: List<RecommendationNodeDto> = emptyList(),
)

@Serializable
private data class RecommendationNodeDto(
    val mediaRecommendation: RecommendationMediaDto? = null,
)

@Serializable
private data class RecommendationMediaDto(
    val id: Int,
    val format: String? = null,
    val title: TitleDto,
    val synonyms: List<String> = emptyList(),
    val coverImage: CoverImageDto? = null,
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


class RateLimitedException(val retryAfterMs: Long) :
    IllegalStateException("AniList rate limit reached (HTTP 429)")

private class RetryableHttpException(val code: Int, val waitMs: Long) :
    IllegalStateException("AniList HTTP $code")

@Serializable
private data class GraphQlMalMappingResponse(val data: GraphQlMalMappingData? = null)

@Serializable
private data class GraphQlMalMappingData(@SerialName("Page") val page: MalMappingPageData? = null)

@Serializable
private data class MalMappingPageData(val media: List<MalMappingNode> = emptyList())

@Serializable
private data class MalMappingNode(val id: Int, val idMal: Int? = null)
