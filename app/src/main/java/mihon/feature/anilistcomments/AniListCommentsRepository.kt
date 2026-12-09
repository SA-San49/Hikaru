package mihon.feature.anilistcomments

import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.jsonMime
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.lang.withIOContext
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class AniListCommentsApiException(
    message: String,
    val isFeatureBlocked: Boolean = false,
    val statusCode: Int? = null,
) : IllegalStateException(message)

data class HikaruThreadLookupResult(
    val thread: AniListForumThread?,
    val cachedIdWasStale: Boolean,
)

class AniListCommentsRepository(
    private val trackerManager: TrackerManager = Injekt.get(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var cachedViewer: AniListViewerProfile? = null

    val isLoggedIn: Boolean
        get() = trackerManager.aniList.isLoggedIn

    val isLoggedInFlow: Flow<Boolean>
        get() = trackerManager.aniList.isLoggedInFlow

    suspend fun fetchViewer(): AniListViewerProfile? = withIOContext {
        if (!isLoggedIn) {
            cachedViewer = null
            return@withIOContext null
        }
        cachedViewer?.let { return@withIOContext it }
        val data = executeGraphQl(query = VIEWER_QUERY, variables = buildJsonObject {})
        AniListCommentsJsonParser.parseViewer(data["Viewer"] as? JsonObject)
            ?.also { cachedViewer = it }
    }

    suspend fun getMediaById(mediaId: Int): AniListMatchedMedia? = withIOContext {
        val variables = buildJsonObject { put("id", mediaId) }
        val data = executeGraphQl(query = MEDIA_BY_ID_QUERY, variables = variables)
        AniListCommentsJsonParser.parseMedia(data["Media"] as? JsonObject)
    }

    suspend fun findBestMediaMatch(animeTitle: String): AniListMatchedMedia? = withIOContext {
        val cleaned = animeTitle.trim()
        if (cleaned.isEmpty()) return@withIOContext null
        val variables = buildJsonObject {
            put("search", cleaned)
            put("perPage", DEFAULT_MEDIA_SEARCH_LIMIT)
        }
        val data = executeGraphQl(query = SEARCH_MEDIA_QUERY, variables = variables)
        val page = data["Page"] as? JsonObject
        val mediaArray = page?.get("media")?.jsonArray
        val candidates = mediaArray
            ?.mapNotNull { element -> AniListCommentsJsonParser.parseMedia(element as? JsonObject) }
            .orEmpty()
        AniListMediaMatcher.selectBestMedia(cleaned, candidates)
    }

    /**
     * Direct `Thread(id: $threadId)` lookup.
     * Returns `null` ONLY when AniList confirms the thread does not exist (HTTP 404 / Not Found),
     * while rethrowing transient network/rate-limit errors so cached thread IDs are never wiped
     * when offline.
     */
    suspend fun getThreadById(threadId: Int): AniListForumThread? = withIOContext {
        if (threadId <= 0) return@withIOContext null
        val variables = buildJsonObject { put("id", threadId) }
        val payload = buildJsonObject {
            put("query", THREAD_BY_ID_QUERY)
            put("variables", variables)
        }
        val request = POST(
            url = ANILIST_GRAPHQL_URL,
            body = payload.toString().toRequestBody(jsonMime),
        )
        val response = trackerManager.aniList.api.newAuthCall(request).await()
        response.use { res ->
            val rawBody = res.body.string()
            if (res.code == HTTP_NOT_FOUND) return@withIOContext null
            if (res.code == HTTP_TOO_MANY_REQUESTS) {
                error("AniList rate limit reached. Please wait a moment and retry.")
            }
            if (res.code == HTTP_UNAUTHORIZED) {
                error("Your AniList session expired. Please sign in again.")
            }
            val root = json.parseToJsonElement(rawBody).jsonObject
            val errors = root["errors"]?.jsonArray
            val isNotFound = errors?.any { err ->
                val obj = err.jsonObject
                obj["status"]?.jsonPrimitive?.intOrNull == HTTP_NOT_FOUND ||
                    obj["message"]?.jsonPrimitive?.contentOrNull
                        ?.contains("Not Found", ignoreCase = true) == true
            } == true
            if (isNotFound) return@withIOContext null
            if (errors != null && errors.isNotEmpty()) {
                val msg = errors.firstOrNull()
                    ?.jsonObject
                    ?.get("message")
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?: "AniList returned an error"
                error(msg)
            }
            if (!res.isSuccessful) {
                error("AniList request failed (HTTP ${res.code})")
            }
            val data = root["data"] as? JsonObject ?: return@withIOContext null
            AniListCommentsJsonParser.parseThread(data["Thread"] as? JsonObject)
        }
    }

    /**
     * Read-only 4-pass deterministic discovery for `[Anime Title] | 光 Hikaru [AniList Media ID]`.
     * NEVER calls `SaveThread` so merely opening Comments never creates empty threads on AniList.
     *
     * Pass 1: Verify `cachedThreadId` directly via `Thread(id)`.
     * Pass 2: Pure ASCII search (`Hikaru <mediaId>` & `<mediaId>`, never sending CJK `光`).
     * Pass 3: Full paginated scan on `mediaCategoryId` sorted ascending by `ID` (`perPage = 50`).
     * Pass 4: Deterministic canonical winner (unlocked first, then oldest/lowest thread ID).
     */
    suspend fun findHikaruThread(
        media: AniListMatchedMedia,
        cachedThreadId: Int?,
    ): HikaruThreadLookupResult = withIOContext {
        var cachedWasStale = false

        if (cachedThreadId != null && cachedThreadId > 0) {
            val cached = getThreadById(cachedThreadId)
            val isValidMatch = cached != null &&
                HikaruThreadFormula.matchesHikaruThread(cached.title, media.mediaId) &&
                (cached.mediaCategoryIds.isEmpty() || media.mediaId in cached.mediaCategoryIds)
            if (isValidMatch) {
                return@withIOContext HikaruThreadLookupResult(
                    thread = cached,
                    cachedIdWasStale = false,
                )
            }
            cachedWasStale = true
        }

        val candidates = mutableListOf<AniListForumThread>()

        // Pass 2 (Primary): Authoritative paginated scan on mediaCategoryId sorted oldest-first
        // (ID asc). Finds the thread in 1 single request for almost every anime, stays immune to
        // AniList search indexing lag, and avoids burst queries that trip AniList's 30 req/min cap.
        var page = 1
        var hasNext = true
        var foundUnlockedOldest = false
        while (hasNext && page <= MAX_MEDIA_SCAN_PAGES) {
            val pageResult = queryThreads(
                mediaCategoryId = media.mediaId,
                search = null,
                page = page,
                perPage = MEDIA_SCAN_PER_PAGE,
                sort = listOf("ID"),
            )
            candidates += pageResult.items
            foundUnlockedOldest = pageResult.items.any { thread ->
                !thread.stats.isLocked &&
                    HikaruThreadFormula.matchesHikaruThread(thread.title, media.mediaId)
            }
            if (foundUnlockedOldest) break
            hasNext = pageResult.hasNextPage
            page += 1
        }

        // Pass 3 (Fallback): Only query pure ASCII search tokens if the media scan did not find an
        // unlocked match (catches threads missing mediaCategoryId or anime exceeding scan cap).
        if (!foundUnlockedOldest) {
            val primaryAscii = HikaruThreadFormula.buildAsciiSearchQueries(media.mediaId).first()
            candidates += queryThreads(
                mediaCategoryId = null,
                search = primaryAscii,
                page = 1,
                perPage = HIKARU_SEARCH_PER_PAGE,
                sort = listOf("ID"),
            ).items
            if (hasNext) {
                for (query in HikaruThreadFormula.buildAsciiSearchQueries(media.mediaId)) {
                    candidates += queryThreads(
                        mediaCategoryId = media.mediaId,
                        search = query,
                        page = 1,
                        perPage = HIKARU_SEARCH_PER_PAGE,
                        sort = listOf("ID"),
                    ).items
                }
            }
        }

        val winner = HikaruThreadFormula.pickCanonicalThread(candidates, media.mediaId)
        HikaruThreadLookupResult(
            thread = winner,
            cachedIdWasStale = cachedWasStale,
        )
    }

    /**
     * Lazy thread creation invoked ONLY when sending the very first comment if no shared thread
     * exists. Runs an authoritative re-scan first to guarantee another user did not create it in
     * the meantime, preventing duplicates across devices.
     */
    suspend fun ensureHikaruThreadForPost(
        media: AniListMatchedMedia,
        fallbackAnimeTitle: String,
        cachedThreadId: Int?,
    ): AniListForumThread = withIOContext {
        val recheck = findHikaruThread(media = media, cachedThreadId = cachedThreadId)
        recheck.thread?.let { return@withIOContext it }
        val displayTitle = media.bestTitle.ifBlank { fallbackAnimeTitle }
        createHikaruThread(mediaId = media.mediaId, animeTitle = displayTitle)
    }

    suspend fun fetchFamousAnimeThreads(
        mediaId: Int,
        page: Int = 1,
        perPage: Int = DEFAULT_THREADS_PER_PAGE,
    ): PaginatedThreads = withIOContext {
        queryThreads(
            mediaCategoryId = mediaId,
            search = null,
            page = page,
            perPage = perPage,
            sort = listOf("IS_STICKY", "REPLY_COUNT_DESC", "VIEW_COUNT_DESC"),
        )
    }

    suspend fun searchGlobalThreads(
        query: String,
        page: Int = 1,
        perPage: Int = DEFAULT_THREADS_PER_PAGE,
    ): PaginatedThreads = withIOContext {
        val cleaned = query.trim().takeIf { it.isNotEmpty() }
        queryThreads(
            mediaCategoryId = null,
            search = cleaned,
            page = page,
            perPage = perPage,
            sort = listOf("REPLIED_AT_DESC"),
        )
    }

    suspend fun fetchThreadComments(
        threadId: Int,
        page: Int,
        newestFirst: Boolean,
        dislikedIds: Set<Int>,
    ): PaginatedComments = withIOContext {
        if (!newestFirst) {
            return@withIOContext fetchCommentsPageRaw(
                threadId = threadId,
                page = page.coerceAtLeast(1),
                dislikedIds = dislikedIds,
            )
        }

        val targetPage = if (page <= 0) {
            val firstPage = fetchCommentsPageRaw(
                threadId = threadId,
                page = 1,
                dislikedIds = dislikedIds,
            )
            if (firstPage.lastPage <= 1) {
                return@withIOContext firstPage.copy(
                    items = firstPage.items.reversed().toImmutableList(),
                    hasNextPage = false,
                )
            }
            firstPage.lastPage.coerceAtMost(MAX_ANILIST_COMMENT_PAGE)
        } else {
            page.coerceAtLeast(1)
        }

        val result = fetchCommentsPageRaw(
            threadId = threadId,
            page = targetPage,
            dislikedIds = dislikedIds,
        )
        result.copy(
            items = result.items.reversed().toImmutableList(),
            hasNextPage = targetPage > 1,
        )
    }

    suspend fun postComment(
        threadId: Int,
        body: String,
        episodeTag: Int?,
        parentCommentId: Int?,
        dislikedIds: Set<Int>,
    ): AniListThreadComment = withIOContext {
        val formatted = CommentContentParser.formatCommentForPost(body, episodeTag)
        val variables = buildJsonObject {
            put("threadId", threadId)
            put("comment", formatted)
            if (parentCommentId != null) {
                put("parentCommentId", parentCommentId)
            }
        }
        val data = executeGraphQl(query = SAVE_COMMENT_MUTATION, variables = variables, isMutation = true)
        val commentObj = data["SaveThreadComment"] as? JsonObject
        AniListCommentsJsonParser.parseComment(
            obj = commentObj,
            threadId = threadId,
            dislikedIds = dislikedIds,
        ) ?: error("AniList did not return the saved comment")
    }

    suspend fun editComment(
        commentId: Int,
        threadId: Int,
        body: String,
        episodeTag: Int?,
        dislikedIds: Set<Int>,
    ): AniListThreadComment = withIOContext {
        val formatted = CommentContentParser.formatCommentForPost(body, episodeTag)
        val variables = buildJsonObject {
            put("id", commentId)
            put("threadId", threadId)
            put("comment", formatted)
        }
        val data = executeGraphQl(query = SAVE_COMMENT_MUTATION, variables = variables, isMutation = true)
        val commentObj = data["SaveThreadComment"] as? JsonObject
        AniListCommentsJsonParser.parseComment(
            obj = commentObj,
            threadId = threadId,
            dislikedIds = dislikedIds,
        ) ?: error("AniList did not return the updated comment")
    }

    suspend fun deleteComment(commentId: Int): Boolean = withIOContext {
        val variables = buildJsonObject { put("id", commentId) }
        val data = executeGraphQl(query = DELETE_COMMENT_MUTATION, variables = variables, isMutation = true)
        val resultObj = data["DeleteThreadComment"] as? JsonObject
        resultObj?.get("deleted")?.jsonPrimitive?.booleanOrNull == true
    }

    suspend fun toggleCommentLike(commentId: Int): Pair<Int, Boolean> = withIOContext {
        val variables = buildJsonObject { put("id", commentId) }
        val data = executeGraphQl(query = TOGGLE_COMMENT_LIKE_MUTATION, variables = variables, isMutation = true)
        val resultObj = data["ToggleLikeV2"] as? JsonObject
        val likeCount = resultObj?.get("likeCount")?.jsonPrimitive?.intOrNull ?: 0
        val isLiked = resultObj?.get("isLiked")?.jsonPrimitive?.booleanOrNull ?: false
        likeCount to isLiked
    }

    /**
     * Fetches anime reaction GIFs from OtakuGIFs using the unauthenticated base OkHttpClient so
     * AniList OAuth tokens are never sent to third-party hosts.
     */
    suspend fun fetchGifReactions(
        reaction: String,
        count: Int = DEFAULT_GIF_FETCH_COUNT,
    ): ImmutableList<GifReactionItem> = withIOContext {
        val safeReaction = reaction.trim().lowercase().replace(nonAlphaRegex, "")
        if (safeReaction.isEmpty()) return@withIOContext emptyList<GifReactionItem>().toImmutableList()
        val unauthClient = trackerManager.aniList.api.client
        val urls = coroutineScope {
            val tasks = (0 until count).map {
                async {
                    try {
                        val url = OTAKU_GIFS_BASE_URL.toHttpUrl()
                            .newBuilder()
                            .addQueryParameter("reaction", safeReaction)
                            .addQueryParameter("format", "gif")
                            .build()
                        val response = unauthClient.newCall(GET(url.toString())).await()
                        response.use { res ->
                            if (!res.isSuccessful) return@async null
                            val bodyStr = res.body.string()
                            val parsed = json.parseToJsonElement(bodyStr).jsonObject
                            parsed["url"]?.jsonPrimitive?.contentOrNull
                                ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            tasks.awaitAll().filterNotNull().distinct()
        }
        urls.map { GifReactionItem(reaction = safeReaction, url = it) }.toImmutableList()
    }

    private suspend fun createHikaruThread(mediaId: Int, animeTitle: String): AniListForumThread {
        val title = HikaruThreadFormula.buildThreadTitle(animeTitle, mediaId)
        val body = HikaruThreadFormula.buildInitialThreadBody(animeTitle, mediaId)
        val variables = buildJsonObject {
            put("title", title)
            put("body", body)
            put("categories", buildJsonArray { add(ANIME_CATEGORY_ID) })
            put("mediaCategories", buildJsonArray { add(mediaId) })
        }
        val data = executeGraphQl(query = CREATE_THREAD_MUTATION, variables = variables, isMutation = true, isThreadCreation = true)
        val threadObj = data["SaveThread"] as? JsonObject
        return AniListCommentsJsonParser.parseThread(threadObj)
            ?: error("Could not create the Hikaru discussion thread on AniList")
    }

    private suspend fun queryThreads(
        mediaCategoryId: Int?,
        search: String?,
        page: Int,
        perPage: Int,
        sort: List<String>,
    ): PaginatedThreads {
        val variables = buildJsonObject {
            put("page", page)
            put("perPage", perPage)
            if (mediaCategoryId != null) put("mediaCategoryId", mediaCategoryId)
            if (search != null) put("search", search)
            put("sort", buildJsonArray { sort.forEach { add(it) } })
        }
        val data = executeGraphQl(query = THREADS_QUERY, variables = variables)
        return AniListCommentsJsonParser.parseThreadsPage(data["Page"] as? JsonObject)
    }

    private suspend fun fetchCommentsPageRaw(
        threadId: Int,
        page: Int,
        dislikedIds: Set<Int>,
    ): PaginatedComments {
        val variables = buildJsonObject {
            put("threadId", threadId)
            put("page", page)
            put("perPage", COMMENTS_PER_PAGE)
        }
        val data = executeGraphQl(query = THREAD_COMMENTS_QUERY, variables = variables)
        return AniListCommentsJsonParser.parseCommentsPage(
            pageObj = data["Page"] as? JsonObject,
            threadId = threadId,
            dislikedIds = dislikedIds,
        )
    }

    private suspend fun executeGraphQl(
        query: String,
        variables: JsonObject,
        isMutation: Boolean = false,
        isThreadCreation: Boolean = false,
    ): JsonObject {
        val payload = buildJsonObject {
            put("query", query)
            put("variables", variables)
        }
        val request = POST(
            url = ANILIST_GRAPHQL_URL,
            body = payload.toString().toRequestBody(jsonMime),
        )
        val firstAttempt = executeRawGraphQl(request)
        val finalAttempt = if (!isMutation && firstAttempt.first in TRANSIENT_SERVER_CODES) {
            delay(TRANSIENT_RETRY_DELAY_MS)
            executeRawGraphQl(request)
        } else {
            firstAttempt
        }
        return parseGraphQlResponse(
            statusCode = finalAttempt.first,
            retryAfterHeader = finalAttempt.second,
            rawBody = finalAttempt.third,
            isThreadCreation = isThreadCreation,
        )
    }

    private suspend fun executeRawGraphQl(request: okhttp3.Request): Triple<Int, String?, String> {
        val response = trackerManager.aniList.api.newAuthCall(request).await()
        return response.use { res ->
            Triple(res.code, res.header("Retry-After"), res.body.string())
        }
    }

    private fun parseGraphQlResponse(
        statusCode: Int,
        retryAfterHeader: String?,
        rawBody: String,
        isThreadCreation: Boolean,
    ): JsonObject {
        if (statusCode == HTTP_TOO_MANY_REQUESTS) {
            val retryAfter = retryAfterHeader?.trim()?.toLongOrNull()
            val waitHint = if (retryAfter != null && retryAfter > 0L) {
                " Please wait ${retryAfter}s and retry."
            } else {
                " Please wait a moment and retry."
            }
            throw AniListCommentsApiException(
                message = "AniList rate limit reached.$waitHint",
                statusCode = HTTP_TOO_MANY_REQUESTS,
            )
        }
        if (statusCode == HTTP_UNAUTHORIZED) {
            throw AniListCommentsApiException(
                message = "Your AniList session expired. Please sign in again.",
                statusCode = HTTP_UNAUTHORIZED,
            )
        }
        val isSuccess = statusCode in HTTP_OK_MIN..HTTP_OK_MAX
        val root = try {
            json.parseToJsonElement(rawBody).jsonObject
        } catch (e: Exception) {
            if (!isSuccess) {
                throw buildNonJsonHttpError(statusCode, isThreadCreation)
            }
            throw e
        }
        val errors = root["errors"]?.jsonArray
        if (errors != null && errors.isNotEmpty()) {
            throw buildGraphQlApiException(errors, statusCode, isThreadCreation)
        }
        if (!isSuccess) {
            throw buildNonJsonHttpError(statusCode, isThreadCreation)
        }
        return root["data"] as? JsonObject
            ?: throw AniListCommentsApiException("Empty response from AniList", statusCode = statusCode)
    }

    private fun buildGraphQlApiException(
        errors: JsonArray,
        httpStatus: Int,
        isThreadCreation: Boolean,
    ): AniListCommentsApiException {
        val firstObj = errors.firstOrNull() as? JsonObject
        val validationMessage = extractFirstValidationMessage(firstObj)
        val rawMessage = firstObj?.get("message")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val bodyStatus = firstObj?.get("status")?.jsonPrimitive?.intOrNull ?: httpStatus
        if (validationMessage != null) {
            return AniListCommentsApiException(message = validationMessage, statusCode = bodyStatus)
        }
        val isBlocked = rawMessage.contains("Feature Blocked", ignoreCase = true) ||
            bodyStatus == HTTP_FORBIDDEN
        if (isBlocked) {
            val friendly = if (isThreadCreation) {
                "AniList blocked creating a new thread on this account (anti-spam or cooldown limit). " +
                    "Switch to Famous discussions or try again later."
            } else {
                "AniList temporarily blocked this forum action on your account or IP " +
                    "(anti-spam/cooldown limit). Wait a bit or disable VPN and retry."
            }
            return AniListCommentsApiException(
                message = friendly,
                isFeatureBlocked = true,
                statusCode = bodyStatus,
            )
        }
        val finalMessage = rawMessage.ifBlank { "AniList returned an error (HTTP $bodyStatus)" }
        return AniListCommentsApiException(message = finalMessage, statusCode = bodyStatus)
    }

    private fun extractFirstValidationMessage(errorObj: JsonObject?): String? {
        val validation = errorObj?.get("validation") as? JsonObject ?: return null
        for (value in validation.values) {
            val arr = value as? JsonArray ?: continue
            val firstMsg = arr.firstOrNull()?.jsonPrimitive?.contentOrNull?.trim()
            if (!firstMsg.isNullOrBlank()) return firstMsg
        }
        return null
    }

    private fun buildNonJsonHttpError(httpStatus: Int, isThreadCreation: Boolean): AniListCommentsApiException {
        if (httpStatus == HTTP_FORBIDDEN) {
            val msg = if (isThreadCreation) {
                "AniList blocked thread creation (HTTP 403). Try Famous discussions or wait a bit."
            } else {
                "AniList rejected this request (HTTP 403). Please wait a moment or disable VPN and retry."
            }
            return AniListCommentsApiException(
                message = msg,
                isFeatureBlocked = true,
                statusCode = httpStatus,
            )
        }
        return AniListCommentsApiException(
            message = "AniList request failed (HTTP $httpStatus)",
            statusCode = httpStatus,
        )
    }

    companion object {
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co/"
        private const val OTAKU_GIFS_BASE_URL = "https://api.otakugifs.xyz/gif"
        private const val ANIME_CATEGORY_ID = 1
        private const val COMMENTS_PER_PAGE = 25
        private const val MAX_ANILIST_COMMENT_PAGE = 200
        private const val DEFAULT_THREADS_PER_PAGE = 20
        private const val HIKARU_SEARCH_PER_PAGE = 25
        private const val MEDIA_SCAN_PER_PAGE = 50
        private const val MAX_MEDIA_SCAN_PAGES = 10
        private const val DEFAULT_MEDIA_SEARCH_LIMIT = 10
        private const val DEFAULT_GIF_FETCH_COUNT = 6
        private const val HTTP_OK_MIN = 200
        private const val HTTP_OK_MAX = 299
        private const val TRANSIENT_RETRY_DELAY_MS = 1200L
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_BAD_GATEWAY = 502
        private const val HTTP_SERVICE_UNAVAILABLE = 503
        private const val HTTP_GATEWAY_TIMEOUT = 504
        private val TRANSIENT_SERVER_CODES = setOf(
            HTTP_BAD_GATEWAY,
            HTTP_SERVICE_UNAVAILABLE,
            HTTP_GATEWAY_TIMEOUT,
        )

        private val nonAlphaRegex = Regex("[^a-z]")

        val POPULAR_GIF_REACTIONS: List<String> = listOf(
            "laugh",
            "cry",
            "celebrate",
            "shocked",
            "happy",
            "smile",
            "blush",
            "thumbsup",
            "applause",
            "facepalm",
            "smug",
            "wink",
            "surprised",
            "love",
            "excited",
            "angry",
        )

        private const val VIEWER_QUERY = """
            query {
                Viewer {
                    id
                    name
                    avatar {
                        large
                        medium
                    }
                }
            }
        """

        private const val MEDIA_BY_ID_QUERY = """
            query(${"$"}id: Int!) {
                Media(id: ${"$"}id, type: ANIME) {
                    id
                    title {
                        userPreferred
                        english
                        romaji
                    }
                    coverImage {
                        large
                        medium
                    }
                    episodes
                }
            }
        """

        private const val SEARCH_MEDIA_QUERY = """
            query(${"$"}search: String!, ${"$"}perPage: Int!) {
                Page(page: 1, perPage: ${"$"}perPage) {
                    media(search: ${"$"}search, type: ANIME, sort: [SEARCH_MATCH, POPULARITY_DESC]) {
                        id
                        title {
                            userPreferred
                            english
                            romaji
                        }
                        coverImage {
                            large
                            medium
                        }
                        episodes
                    }
                }
            }
        """

        private const val THREAD_BY_ID_QUERY = """
            query(${"$"}id: Int!) {
                Thread(id: ${"$"}id) {
                    id
                    title
                    body(asHtml: false)
                    replyCount
                    viewCount
                    likeCount
                    isLiked
                    isLocked
                    isSticky
                    createdAt
                    repliedAt
                    siteUrl
                    mediaCategories {
                        id
                    }
                    user {
                        id
                        name
                        avatar {
                            large
                            medium
                        }
                    }
                }
            }
        """

        private const val THREADS_QUERY = """
            query(
                ${"$"}page: Int!,
                ${"$"}perPage: Int!,
                ${"$"}mediaCategoryId: Int,
                ${"$"}search: String,
                ${"$"}sort: [ThreadSort]
            ) {
                Page(page: ${"$"}page, perPage: ${"$"}perPage) {
                    pageInfo {
                        currentPage
                        hasNextPage
                    }
                    threads(
                        mediaCategoryId: ${"$"}mediaCategoryId,
                        search: ${"$"}search,
                        sort: ${"$"}sort
                    ) {
                        id
                        title
                        body(asHtml: false)
                        replyCount
                        viewCount
                        likeCount
                        isLiked
                        isLocked
                        isSticky
                        createdAt
                        repliedAt
                        siteUrl
                        mediaCategories {
                            id
                        }
                        user {
                            id
                            name
                            avatar {
                                large
                                medium
                            }
                        }
                    }
                }
            }
        """

        private const val CREATE_THREAD_MUTATION = """
            mutation(
                ${"$"}title: String!,
                ${"$"}body: String!,
                ${"$"}categories: [Int]!,
                ${"$"}mediaCategories: [Int]
            ) {
                SaveThread(
                    title: ${"$"}title,
                    body: ${"$"}body,
                    categories: ${"$"}categories,
                    mediaCategories: ${"$"}mediaCategories
                ) {
                    id
                    title
                    body(asHtml: false)
                    replyCount
                    viewCount
                    likeCount
                    isLiked
                    isLocked
                    isSticky
                    createdAt
                    repliedAt
                    siteUrl
                    mediaCategories {
                        id
                    }
                    user {
                        id
                        name
                        avatar {
                            large
                            medium
                        }
                    }
                }
            }
        """

        private const val THREAD_COMMENTS_QUERY = """
            query(${"$"}threadId: Int!, ${"$"}page: Int!, ${"$"}perPage: Int!) {
                Page(page: ${"$"}page, perPage: ${"$"}perPage) {
                    pageInfo {
                        total
                        perPage
                        currentPage
                        lastPage
                        hasNextPage
                    }
                    threadComments(threadId: ${"$"}threadId, sort: [ID]) {
                        id
                        threadId
                        comment(asHtml: false)
                        likeCount
                        isLiked
                        createdAt
                        updatedAt
                        siteUrl
                        childComments
                        user {
                            id
                            isBlocked
                            name
                            avatar {
                                large
                                medium
                            }
                        }
                    }
                }
            }
        """

        private const val SAVE_COMMENT_MUTATION = """
            mutation(${"$"}id: Int, ${"$"}threadId: Int!, ${"$"}comment: String!, ${"$"}parentCommentId: Int) {
                SaveThreadComment(
                    id: ${"$"}id,
                    threadId: ${"$"}threadId,
                    comment: ${"$"}comment,
                    parentCommentId: ${"$"}parentCommentId
                ) {
                    id
                    threadId
                    comment(asHtml: false)
                    likeCount
                    isLiked
                    createdAt
                    updatedAt
                    siteUrl
                    childComments
                    user {
                        id
                        isBlocked
                        name
                        avatar {
                            large
                            medium
                        }
                    }
                }
            }
        """

        private const val DELETE_COMMENT_MUTATION = """
            mutation(${"$"}id: Int!) {
                DeleteThreadComment(id: ${"$"}id) {
                    deleted
                }
            }
        """

        private const val TOGGLE_COMMENT_LIKE_MUTATION = """
            mutation(${"$"}id: Int!) {
                ToggleLikeV2(id: ${"$"}id, type: THREAD_COMMENT) {
                    ... on ThreadComment {
                        id
                        likeCount
                        isLiked
                    }
                }
            }
        """
    }
}
