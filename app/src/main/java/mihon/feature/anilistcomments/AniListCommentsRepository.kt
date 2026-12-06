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
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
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

class AniListCommentsRepository(
    private val trackerManager: TrackerManager = Injekt.get(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    val isLoggedIn: Boolean
        get() = trackerManager.aniList.isLoggedIn

    val isLoggedInFlow: Flow<Boolean>
        get() = trackerManager.aniList.isLoggedInFlow

    suspend fun fetchViewer(): AniListViewerProfile? = withIOContext {
        if (!isLoggedIn) return@withIOContext null
        val data = executeGraphQl(query = VIEWER_QUERY, variables = buildJsonObject {})
        AniListCommentsJsonParser.parseViewer(data["Viewer"] as? JsonObject)
    }

    suspend fun getMediaById(mediaId: Int): AniListMatchedMedia? = withIOContext {
        val variables = buildJsonObject { put("id", mediaId) }
        val data = executeGraphQl(query = MEDIA_BY_ID_QUERY, variables = variables)
        AniListCommentsJsonParser.parseMedia(data["Media"] as? JsonObject)
    }

    suspend fun searchMedia(query: String, perPage: Int = DEFAULT_MEDIA_SEARCH_LIMIT): ImmutableList<AniListMatchedMedia> =
        withIOContext {
            val cleaned = query.trim()
            if (cleaned.isEmpty()) return@withIOContext emptyList<AniListMatchedMedia>().toImmutableList()
            val variables = buildJsonObject {
                put("search", cleaned)
                put("perPage", perPage)
            }
            val data = executeGraphQl(query = SEARCH_MEDIA_QUERY, variables = variables)
            val page = data["Page"] as? JsonObject
            val mediaArray = page?.get("media")?.jsonArray
            mediaArray
                ?.mapNotNull { element -> AniListCommentsJsonParser.parseMedia(element as? JsonObject) }
                ?.toImmutableList()
                ?: emptyList<AniListMatchedMedia>().toImmutableList()
        }

    /**
     * Resolves the shared Hikaru thread using formula:
     * `[Anime Title] | 光 Hikaru [AniList Media ID]`.
     * Searches AniList first; if none exists, creates the shared thread automatically so every
     * Hikaru user lands on and participates in the exact same thread.
     */
    suspend fun findOrCreateHikaruThread(
        media: AniListMatchedMedia,
        fallbackAnimeTitle: String,
    ): AniListForumThread = withIOContext {
        val searchToken = HikaruThreadFormula.buildSearchToken(media.mediaId)

        val scopedMatches = queryThreads(
            mediaCategoryId = media.mediaId,
            search = searchToken,
            page = 1,
            perPage = HIKARU_SEARCH_PER_PAGE,
            sort = listOf("REPLIED_AT_DESC"),
        )
        scopedMatches.items.firstOrNull { thread ->
            HikaruThreadFormula.matchesHikaruThread(thread.title, media.mediaId)
        }?.let { return@withIOContext it }

        val globalMatches = queryThreads(
            mediaCategoryId = null,
            search = searchToken,
            page = 1,
            perPage = HIKARU_SEARCH_PER_PAGE,
            sort = listOf("REPLIED_AT_DESC"),
        )
        globalMatches.items.firstOrNull { thread ->
            HikaruThreadFormula.matchesHikaruThread(thread.title, media.mediaId)
        }?.let { return@withIOContext it }

        val recentMediaThreads = queryThreads(
            mediaCategoryId = media.mediaId,
            search = null,
            page = 1,
            perPage = DEFAULT_THREADS_PER_PAGE,
            sort = listOf("CREATED_AT_DESC"),
        )
        recentMediaThreads.items.firstOrNull { thread ->
            HikaruThreadFormula.matchesHikaruThread(thread.title, media.mediaId)
        }?.let { return@withIOContext it }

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
        val data = executeGraphQl(query = SAVE_COMMENT_MUTATION, variables = variables)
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
        val data = executeGraphQl(query = SAVE_COMMENT_MUTATION, variables = variables)
        val commentObj = data["SaveThreadComment"] as? JsonObject
        AniListCommentsJsonParser.parseComment(
            obj = commentObj,
            threadId = threadId,
            dislikedIds = dislikedIds,
        ) ?: error("AniList did not return the updated comment")
    }

    suspend fun deleteComment(commentId: Int): Boolean = withIOContext {
        val variables = buildJsonObject { put("id", commentId) }
        val data = executeGraphQl(query = DELETE_COMMENT_MUTATION, variables = variables)
        val resultObj = data["DeleteThreadComment"] as? JsonObject
        resultObj?.get("deleted")?.jsonPrimitive?.booleanOrNull == true
    }

    suspend fun toggleCommentLike(commentId: Int): Pair<Int, Boolean> = withIOContext {
        val variables = buildJsonObject { put("id", commentId) }
        val data = executeGraphQl(query = TOGGLE_COMMENT_LIKE_MUTATION, variables = variables)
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
        val data = executeGraphQl(query = CREATE_THREAD_MUTATION, variables = variables)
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

    private suspend fun executeGraphQl(query: String, variables: JsonObject): JsonObject {
        val payload = buildJsonObject {
            put("query", query)
            put("variables", variables)
        }
        val request = POST(
            url = ANILIST_GRAPHQL_URL,
            body = payload.toString().toRequestBody(jsonMime),
        )
        val response = trackerManager.aniList.api.newAuthCall(request).await()
        response.use { res ->
            val rawBody = res.body.string()
            if (res.code == HTTP_TOO_MANY_REQUESTS) {
                error("AniList rate limit reached. Please wait a moment and retry.")
            }
            if (res.code == HTTP_UNAUTHORIZED) {
                error("Your AniList session expired. Please sign in again.")
            }
            val root = try {
                json.parseToJsonElement(rawBody).jsonObject
            } catch (e: Exception) {
                if (!res.isSuccessful) {
                    error("AniList request failed (HTTP ${res.code})")
                }
                throw e
            }
            val errors = root["errors"]?.jsonArray
            if (errors != null && errors.isNotEmpty()) {
                val message = errors.firstOrNull()
                    ?.jsonObject
                    ?.get("message")
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?: "AniList returned an error"
                error(message)
            }
            if (!res.isSuccessful) {
                error("AniList request failed (HTTP ${res.code})")
            }
            return root["data"] as? JsonObject ?: error("Empty response from AniList")
        }
    }

    companion object {
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co/"
        private const val OTAKU_GIFS_BASE_URL = "https://api.otakugifs.xyz/gif"
        private const val ANIME_CATEGORY_ID = 1
        private const val COMMENTS_PER_PAGE = 25
        private const val MAX_ANILIST_COMMENT_PAGE = 200
        private const val DEFAULT_THREADS_PER_PAGE = 20
        private const val HIKARU_SEARCH_PER_PAGE = 10
        private const val DEFAULT_MEDIA_SEARCH_LIMIT = 15
        private const val DEFAULT_GIF_FETCH_COUNT = 6
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_TOO_MANY_REQUESTS = 429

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
