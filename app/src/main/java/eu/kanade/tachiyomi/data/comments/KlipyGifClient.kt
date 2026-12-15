package eu.kanade.tachiyomi.data.comments

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import tachiyomi.core.common.util.lang.withIOContext
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private const val DEFAULT_GIF_DIM = 220

@Immutable
data class KlipyGifItem(
    val id: String,
    val url: String,
    val previewUrl: String = url,
    val width: Int = DEFAULT_GIF_DIM,
    val height: Int = DEFAULT_GIF_DIM,
    val title: String = "",
    val source: String = "KLIPY",
    val isSticker: Boolean = false,
    val tags: String = "",
)

@Serializable
@Immutable
data class SavedGifEntry(
    val id: String,
    val url: String,
    val previewUrl: String = url,
    val width: Int = DEFAULT_GIF_DIM,
    val height: Int = DEFAULT_GIF_DIM,
    val title: String = "",
    val source: String = "KLIPY",
    val isSticker: Boolean = false,
) {
    fun toGifItem(): KlipyGifItem = KlipyGifItem(
        id = id,
        url = url,
        previewUrl = previewUrl,
        width = width,
        height = height,
        title = title,
        source = source,
        isSticker = isSticker,
    )
}

fun KlipyGifItem.toSavedEntry(): SavedGifEntry = SavedGifEntry(
    id = id,
    url = url,
    previewUrl = previewUrl,
    width = width,
    height = height,
    title = title,
    source = source,
    isSticker = isSticker,
)

enum class GifProviderFilter(val label: String) {
    ALL("All"),
    KLIPY("KLIPY"),
    NEKOS_BEST("Nekos.best"),
    OTAKU_GIFS("OtakuGIFs"),
    IMGFLIP("Imgflip"),
}

enum class GifContentType(val label: String) {
    ALL("All"),
    GIFS("GIFs"),
    STICKERS("Stickers"),
    MEMES("Memes"),
}

enum class GifAspectFilter(val label: String, val klipyArRange: String) {
    ANY("Any", "all"),
    WIDE("Wide", "wide"),
    SQUARE("Square", "standard"),
    TALL("Tall", "all"),
}

enum class GifSortMode(val label: String) {
    TRENDING("Trending"),
    RELEVANT("Relevant"),
    DISCOVER("Discover"),
}

@Immutable
data class GifSearchRequest(
    val query: String = "",
    val provider: GifProviderFilter = GifProviderFilter.ALL,
    val contentType: GifContentType = GifContentType.ALL,
    val aspectFilter: GifAspectFilter = GifAspectFilter.ANY,
    val sortMode: GifSortMode = GifSortMode.TRENDING,
    val safeOnly: Boolean = true,
    val page: Int = 1,
    val cursor: String? = null,
    val animeHint: String = "",
)

@Immutable
data class GifSearchPage(
    val items: List<KlipyGifItem>,
    val nextCursor: String? = null,
    val hasMore: Boolean = false,
    val suggestions: List<String> = emptyList(),
)

private data class KlipyPageResult(
    val items: List<KlipyGifItem>,
    val nextCursor: String?,
    val hasMore: Boolean,
)

private data class CachedGifPage(
    val page: GifSearchPage,
    val cachedAtMs: Long,
)

/**
 * Multi-provider GIF, sticker, meme, and anime reaction catalog client.
 * Aggregates KLIPY (GIFs, Stickers, Memes), Nekos.best (Anime GIFs), OtakuGIFs (Anime Reactions),
 * and Imgflip (Memes) in parallel using an isolated OkHttpClient so AniList tokens never leak.
 */
@Suppress("TooManyFunctions")
class KlipyGifClient(
    private val json: Json,
) {
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SEC, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(MAX_IDLE_CONNECTIONS, KEEP_ALIVE_MIN, TimeUnit.MINUTES))
            .retryOnConnectionFailure(true)
            .build()
    }

    private val pageCache = ConcurrentHashMap<String, CachedGifPage>()
    private val suggestionCache = ConcurrentHashMap<String, List<String>>()

    @Volatile
    private var cachedImgflipMemes: List<KlipyGifItem>? = null

    suspend fun loadGifs(query: String): Result<List<KlipyGifItem>> = withIOContext {
        runCatching {
            val trimmed = query.trim()
            val url = if (trimmed.isEmpty()) {
                "$BASE_URL/v2/featured?key=$API_KEY&media_filter=tinygif&limit=$DEFAULT_LIMIT&contentfilter=high"
            } else {
                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                "$BASE_URL/v2/search?key=$API_KEY&q=$encoded&media_filter=tinygif&limit=$DEFAULT_LIMIT&contentfilter=high"
            }
            val body = executeGet(url)
            parseResponse(body, json)
        }
    }

    suspend fun searchCatalog(request: GifSearchRequest): Result<GifSearchPage> = withIOContext {
        runCatching {
            val cacheKey = buildCacheKey(request)
            val now = System.currentTimeMillis()
            if (request.sortMode != GifSortMode.DISCOVER) {
                val cached = pageCache[cacheKey]
                if (cached != null && now - cached.cachedAtMs < CACHE_TTL_MS) {
                    return@runCatching cached.page
                }
            }

            val page = fetchAggregatedPage(request)
            if (page.items.isNotEmpty() && request.sortMode != GifSortMode.DISCOVER) {
                if (pageCache.size >= MAX_CACHE_ENTRIES) {
                    pageCache.clear()
                }
                pageCache[cacheKey] = CachedGifPage(page = page, cachedAtMs = now)
            }
            page
        }
    }

    suspend fun loadSuggestions(query: String): List<String> = withIOContext {
        val trimmed = query.trim()
        if (trimmed.length < 2) return@withIOContext emptyList()
        suggestionCache[trimmed.lowercase()]?.let { return@withIOContext it }
        runCatching {
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            val autoUrl = "$BASE_URL/v2/autocomplete?key=$API_KEY&q=$encoded&limit=$SUGGESTION_LIMIT"
            val suggestUrl = "$BASE_URL/v2/search_suggestions?key=$API_KEY&q=$encoded&limit=$SUGGESTION_LIMIT"
            val merged = coroutineScope {
                val a = async { runCatching { parseStringResults(executeGet(autoUrl), json) }.getOrDefault(emptyList()) }
                val s = async { runCatching { parseStringResults(executeGet(suggestUrl), json) }.getOrDefault(emptyList()) }
                (s.await() + a.await())
                    .map { it.trim() }
                    .filter { it.isNotBlank() && !it.equals(trimmed, ignoreCase = true) }
                    .distinctBy { it.lowercase() }
                    .take(SUGGESTION_LIMIT)
            }
            if (merged.isNotEmpty()) {
                if (suggestionCache.size >= MAX_CACHE_ENTRIES) suggestionCache.clear()
                suggestionCache[trimmed.lowercase()] = merged
            }
            merged
        }.getOrDefault(emptyList())
    }

    private suspend fun fetchAggregatedPage(request: GifSearchRequest): GifSearchPage = coroutineScope {
        val isFirstPage = request.page <= 1 && request.cursor.isNullOrBlank()
        val includeKlipy = request.provider == GifProviderFilter.ALL || request.provider == GifProviderFilter.KLIPY
        val includeNekos = shouldQueryNekos(request, isFirstPage)
        val includeOtaku = shouldQueryOtaku(request, isFirstPage)
        val includeImgflip = shouldQueryImgflip(request, isFirstPage)

        val klipyDeferred: Deferred<Result<KlipyPageResult>>? = if (includeKlipy) {
            async { runCatching { fetchKlipyByType(request) } }
        } else {
            null
        }
        val nekosDeferred: Deferred<List<KlipyGifItem>>? = if (includeNekos) {
            async { runCatching { fetchNekosBest(request) }.getOrDefault(emptyList()) }
        } else {
            null
        }
        val otakuDeferred: Deferred<List<KlipyGifItem>>? = if (includeOtaku) {
            async { runCatching { fetchOtakuGifs(request) }.getOrDefault(emptyList()) }
        } else {
            null
        }
        val imgflipDeferred: Deferred<List<KlipyGifItem>>? = if (includeImgflip) {
            async { runCatching { fetchImgflipMemes(request.query) }.getOrDefault(emptyList()) }
        } else {
            null
        }

        val klipyRes = klipyDeferred?.await()
        val klipyPage = klipyRes?.getOrNull()
        val nekosItems = nekosDeferred?.await().orEmpty()
        val otakuItems = otakuDeferred?.await().orEmpty()
        val imgflipItems = imgflipDeferred?.await().orEmpty()

        val combined = if (request.query.isNotBlank()) {
            val merged = (klipyPage?.items.orEmpty() + nekosItems + otakuItems + imgflipItems)
                .distinctBy { it.url }
            if (request.sortMode == GifSortMode.DISCOVER) {
                merged
            } else {
                rankByRelevance(merged, request.query)
            }
        } else {
            interleaveResults(
                primary = klipyPage?.items.orEmpty(),
                secondary = nekosItems + otakuItems,
                tertiary = imgflipItems,
            )
        }

        if (combined.isEmpty() && klipyRes?.isFailure == true) {
            throw klipyRes.exceptionOrNull() ?: IOException("Unable to load GIFs.")
        }

        val aspectFiltered = filterByAspect(combined, request.aspectFilter)
        val finalItems = when (request.sortMode) {
            GifSortMode.DISCOVER -> aspectFiltered.shuffled()
            else -> aspectFiltered
        }

        val hasMore = when (request.provider) {
            GifProviderFilter.ALL, GifProviderFilter.KLIPY -> klipyPage?.hasMore == true
            GifProviderFilter.NEKOS_BEST, GifProviderFilter.OTAKU_GIFS ->
                finalItems.isNotEmpty() && request.page < MAX_RANDOM_PROVIDER_PAGES
            GifProviderFilter.IMGFLIP -> false
        }

        GifSearchPage(
            items = finalItems,
            nextCursor = klipyPage?.nextCursor,
            hasMore = hasMore,
        )
    }

    private fun shouldQueryNekos(request: GifSearchRequest, isFirstPage: Boolean): Boolean {
        if (request.contentType == GifContentType.STICKERS || request.contentType == GifContentType.MEMES) {
            return false
        }
        if (request.provider == GifProviderFilter.NEKOS_BEST) return true
        if (request.provider != GifProviderFilter.ALL || !isFirstPage) return false
        val trimmed = request.query.trim()
        if (trimmed.isEmpty()) return true
        return trimmed.length >= MIN_SECONDARY_QUERY_LEN
    }

    private fun shouldQueryOtaku(request: GifSearchRequest, isFirstPage: Boolean): Boolean {
        if (request.contentType == GifContentType.STICKERS || request.contentType == GifContentType.MEMES) {
            return false
        }
        if (request.provider == GifProviderFilter.OTAKU_GIFS) return true
        if (request.provider != GifProviderFilter.ALL || !isFirstPage) return false
        val trimmed = request.query.trim()
        if (trimmed.isEmpty()) return true
        return matchExactOtakuReaction(trimmed) != null
    }

    private fun shouldQueryImgflip(request: GifSearchRequest, isFirstPage: Boolean): Boolean {
        if (request.provider == GifProviderFilter.IMGFLIP) return isFirstPage
        return request.provider == GifProviderFilter.ALL &&
            request.contentType == GifContentType.MEMES &&
            isFirstPage
    }

    private suspend fun fetchKlipyByType(request: GifSearchRequest): KlipyPageResult = when (request.contentType) {
        GifContentType.MEMES -> fetchKlipyMemes(request.query, request.page)
        GifContentType.STICKERS -> fetchKlipyV2(request, stickerOnly = true)
        GifContentType.GIFS -> fetchKlipyV2(request, stickerOnly = false)
        GifContentType.ALL -> {
            if (request.query.isBlank() && request.page <= 1 && request.cursor.isNullOrBlank()) {
                coroutineScope {
                    val gifs = async { fetchKlipyV2(request, stickerOnly = false) }
                    val stickers = async {
                        runCatching {
                            fetchKlipyV2(request, stickerOnly = true, limitOverride = MIXED_STICKER_LIMIT)
                        }.getOrNull()
                    }
                    val gifPage = gifs.await()
                    val stickerItems = stickers.await()?.items.orEmpty()
                    KlipyPageResult(
                        items = interleaveResults(gifPage.items, stickerItems, emptyList()),
                        nextCursor = gifPage.nextCursor,
                        hasMore = gifPage.hasMore,
                    )
                }
            } else {
                fetchKlipyV2(request, stickerOnly = false)
            }
        }
    }

    private fun fetchKlipyV2(
        request: GifSearchRequest,
        stickerOnly: Boolean,
        limitOverride: Int? = null,
    ): KlipyPageResult {
        val trimmed = request.query.trim()
        val limit = limitOverride ?: PAGE_LIMIT
        val contentFilter = if (request.safeOnly) "high" else "medium"
        val endpoint = if (trimmed.isEmpty()) "featured" else "search"
        val url = buildString {
            append("$BASE_URL/v2/$endpoint?key=$API_KEY")
            if (trimmed.isNotEmpty()) {
                append("&q=").append(URLEncoder.encode(trimmed, "UTF-8"))
            }
            append("&limit=").append(limit)
            append("&contentfilter=").append(contentFilter)
            append("&ar_range=").append(request.aspectFilter.klipyArRange)
            if (stickerOnly) {
                append("&searchfilter=sticker")
                append("&media_filter=tinygif_transparent,gif_transparent,tinygif,gif")
            } else {
                append("&media_filter=tinygif,gif")
            }
            if (!request.cursor.isNullOrBlank()) {
                append("&pos=").append(URLEncoder.encode(request.cursor, "UTF-8"))
            }
        }
        val body = executeGet(url)
        val root = json.parseToJsonElement(body).jsonObject
        val nextCursor = root["next"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "0" }
        val items = parseKlipyV2Items(body, json, isSticker = stickerOnly)
        return KlipyPageResult(
            items = items,
            nextCursor = nextCursor,
            hasMore = nextCursor != null && items.isNotEmpty(),
        )
    }

    private fun fetchKlipyMemes(query: String, page: Int): KlipyPageResult {
        val trimmed = query.trim()
        val safePage = page.coerceAtLeast(1)
        val url = if (trimmed.isEmpty()) {
            "$BASE_URL/api/v1/$API_KEY/static-memes/trending?page=$safePage&per_page=$PAGE_LIMIT"
        } else {
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            "$BASE_URL/api/v1/$API_KEY/static-memes/search?q=$encoded&page=$safePage&per_page=$PAGE_LIMIT"
        }
        val body = executeGet(url)
        val root = json.parseToJsonElement(body).jsonObject
        val dataObj = root["data"]?.jsonObject ?: return KlipyPageResult(emptyList(), null, false)
        val hasNext = dataObj["has_next"]?.jsonPrimitive?.booleanOrNull == true
        val items = parseKlipyMemesItems(dataObj)
        return KlipyPageResult(
            items = items,
            nextCursor = if (hasNext) (safePage + 1).toString() else null,
            hasMore = hasNext && items.isNotEmpty(),
        )
    }

    private fun fetchNekosBest(request: GifSearchRequest): List<KlipyGifItem> {
        val trimmed = request.query.trim()
        val tokens = tokenizeQuery(trimmed)
        val matchedCategory = matchExactNekosCategory(tokens)
        val amount = if (request.provider == GifProviderFilter.NEKOS_BEST) NEKOS_FULL_LIMIT else NEKOS_MIXED_LIMIT
        val isAnimeSearch = trimmed.isNotEmpty() && matchedCategory == null

        val url = when {
            matchedCategory != null -> "$NEKOS_BASE_URL/$matchedCategory?amount=$amount"
            trimmed.isNotEmpty() -> {
                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                "$NEKOS_BASE_URL/search?query=$encoded&type=2&amount=$amount"
            }
            request.animeHint.isNotBlank() -> {
                val encoded = URLEncoder.encode(request.animeHint.trim(), "UTF-8")
                "$NEKOS_BASE_URL/search?query=$encoded&type=2&amount=$amount"
            }
            else -> {
                val category = NEKOS_DEFAULT_ROTATION[request.page.coerceAtLeast(1) % NEKOS_DEFAULT_ROTATION.size]
                "$NEKOS_BASE_URL/$category?amount=$amount"
            }
        }
        val body = executeGet(url)
        val results = json.parseToJsonElement(body).jsonObject["results"]?.jsonArray ?: return emptyList()
        val parsed = results.mapIndexedNotNull { index, el ->
            val obj = el.jsonObject
            val gifUrl = obj["url"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                ?: return@mapIndexedNotNull null
            val animeName = obj["anime_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val dims = obj["dimensions"]?.jsonObject
            val width = dims?.get("width")?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: DEFAULT_WIDE_W
            val height = dims?.get("height")?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: DEFAULT_WIDE_H
            KlipyGifItem(
                id = "nekos_${index}_${gifUrl.hashCode()}",
                url = gifUrl,
                previewUrl = gifUrl,
                width = width,
                height = height,
                title = animeName,
                source = "Nekos.best",
                tags = matchedCategory ?: animeName,
            )
        }
        if (!isAnimeSearch) return parsed
        val significantTokens = tokens.filter { it.length >= MIN_SECONDARY_QUERY_LEN && it != "anime" }
        if (significantTokens.isEmpty()) return emptyList()
        return parsed.filter { item ->
            val nameLower = item.title.lowercase()
            significantTokens.all { token -> nameLower.contains(token) }
        }
    }

    private suspend fun fetchOtakuGifs(request: GifSearchRequest): List<KlipyGifItem> = coroutineScope {
        val trimmed = request.query.trim()
        val exactMatch = matchExactOtakuReaction(trimmed)
        val reactionsToFetch = when {
            exactMatch != null -> listOf(exactMatch)
            trimmed.isEmpty() -> {
                if (request.provider == GifProviderFilter.OTAKU_GIFS) {
                    val offset = ((request.page - 1).coerceAtLeast(0) * OTAKU_FULL_BATCH_COUNT) % OTAKU_REACTIONS.size
                    List(OTAKU_FULL_BATCH_COUNT) { idx -> OTAKU_REACTIONS[(offset + idx) % OTAKU_REACTIONS.size] }
                } else {
                    OTAKU_TRENDING_REACTIONS
                }
            }
            else -> return@coroutineScope emptyList()
        }

        val countPerReaction = when {
            exactMatch != null && request.provider == GifProviderFilter.OTAKU_GIFS -> OTAKU_FULL_BATCH_COUNT
            exactMatch != null -> OTAKU_BATCH_COUNT
            request.provider == GifProviderFilter.OTAKU_GIFS -> 2
            else -> 1
        }
        val tasks = reactionsToFetch.flatMap { reaction ->
            List(countPerReaction) { attempt ->
                async {
                    runCatching {
                        val body = executeGet("$OTAKU_BASE_URL/gif?reaction=$reaction")
                        val url = json.parseToJsonElement(body).jsonObject["url"]?.jsonPrimitive?.contentOrNull
                            ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                            ?: return@runCatching null
                        KlipyGifItem(
                            id = "otaku_${reaction}_${attempt}_${url.hashCode()}",
                            url = url,
                            previewUrl = url,
                            width = DEFAULT_WIDE_W,
                            height = DEFAULT_WIDE_H,
                            title = reaction.replaceFirstChar { it.uppercase() },
                            source = "OtakuGIFs",
                            tags = "$reaction anime",
                        )
                    }.getOrNull()
                }
            }
        }
        tasks.awaitAll().filterNotNull().distinctBy { it.url }
    }

    private fun fetchImgflipMemes(query: String): List<KlipyGifItem> {
        val allMemes = cachedImgflipMemes ?: run {
            val body = executeGet(IMGFLIP_MEMES_URL)
            val arr = json.parseToJsonElement(body)
                .jsonObject["data"]?.jsonObject
                ?.get("memes")?.jsonArray
                ?: return emptyList()
            val parsed = arr.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val url = obj["url"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: return@mapNotNull null
                val width = obj["width"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: DEFAULT_DIM
                val height = obj["height"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: DEFAULT_DIM
                KlipyGifItem(
                    id = "imgflip_$id",
                    url = url,
                    previewUrl = url,
                    width = width,
                    height = height,
                    title = name,
                    source = "Imgflip",
                    tags = name,
                )
            }
            cachedImgflipMemes = parsed
            parsed
        }

        val trimmed = query.trim()
        if (trimmed.isEmpty()) return allMemes.take(IMGFLIP_LIMIT)
        val tokens = tokenizeQuery(trimmed)
        return allMemes
            .filter { meme ->
                val lower = meme.title.lowercase()
                tokens.all { token -> lower.contains(token) }
            }
            .take(IMGFLIP_LIMIT)
    }

    private fun executeGet(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    throw IOException("GIF lookup failed (HTTP ${response.code}).")
                }
                body
            }
        } catch (e: CancellationException) {
            throw e
        }
    }

    private fun buildCacheKey(request: GifSearchRequest): String =
        "${request.provider.name}|${request.contentType.name}|${request.aspectFilter.name}|" +
            "${request.sortMode.name}|${request.safeOnly}|${request.page}|${request.cursor.orEmpty()}|" +
            "${request.query.trim().lowercase()}"

    private fun filterByAspect(items: List<KlipyGifItem>, filter: GifAspectFilter): List<KlipyGifItem> {
        if (filter == GifAspectFilter.ANY) return items
        val filtered = items.filter { item ->
            val ratio = item.width.toFloat() / item.height.coerceAtLeast(1).toFloat()
            when (filter) {
                GifAspectFilter.WIDE -> ratio >= WIDE_RATIO_THRESHOLD
                GifAspectFilter.SQUARE -> ratio in SQUARE_RATIO_MIN..SQUARE_RATIO_MAX
                GifAspectFilter.TALL -> ratio <= TALL_RATIO_THRESHOLD
                GifAspectFilter.ANY -> true
            }
        }
        return filtered.ifEmpty { items }
    }

    private fun rankByRelevance(items: List<KlipyGifItem>, query: String): List<KlipyGifItem> {
        val normalizedQuery = query.trim().lowercase()
        val tokens = tokenizeQuery(normalizedQuery)
        if (tokens.isEmpty() || items.size <= 1) return items

        return items
            .mapIndexed { index, item ->
                val score = computeRelevanceScore(item, normalizedQuery, tokens)
                IndexedScoredItem(item = item, score = score, originalIndex = index)
            }
            .sortedWith(
                compareByDescending<IndexedScoredItem> { it.score }
                    .thenBy { it.originalIndex },
            )
            .map { it.item }
    }

    private fun computeRelevanceScore(
        item: KlipyGifItem,
        normalizedQuery: String,
        tokens: List<String>,
    ): Int {
        val titleLower = item.title.lowercase()
        val tagsLower = item.tags.lowercase()
        val combined = "$titleLower $tagsLower"
        val combinedWords = tokenizeQuery(combined).toHashSet()
        var score = 0

        if (titleLower.contains(normalizedQuery)) {
            score += SCORE_EXACT_TITLE_MATCH
        } else if (tagsLower.contains(normalizedQuery)) {
            score += SCORE_EXACT_TAG_MATCH
        }

        var matchedTokens = 0
        for (token in tokens) {
            when {
                token in combinedWords -> {
                    score += SCORE_WHOLE_WORD_MATCH
                    matchedTokens++
                }
                token.length >= MIN_SECONDARY_QUERY_LEN && combined.contains(token) -> {
                    score += SCORE_PARTIAL_TOKEN_MATCH
                    matchedTokens++
                }
            }
        }

        if (matchedTokens == tokens.size && tokens.size > 1) {
            score += SCORE_ALL_TOKENS_BONUS
        }
        return score
    }

    private fun matchExactNekosCategory(tokens: List<String>): String? {
        val meaningful = tokens.filterNot { it == "anime" || it == "gif" || it == "reaction" }
        if (meaningful.size != 1) return null
        val word = meaningful.first()
        val canonical = REACTION_SYNONYMS[word] ?: word
        return canonical.takeIf { it in NEKOS_CATEGORY_SET }
    }

    private fun matchExactOtakuReaction(query: String): String? {
        val meaningful = tokenizeQuery(query).filterNot { it == "anime" || it == "gif" || it == "reaction" }
        if (meaningful.size != 1) return null
        val word = meaningful.first()
        val canonical = REACTION_SYNONYMS[word] ?: word
        return canonical.takeIf { it in OTAKU_REACTION_SET }
    }

    private fun tokenizeQuery(text: String): List<String> =
        TOKEN_SPLIT_REGEX.split(text.lowercase()).filter { it.isNotBlank() }

    private fun interleaveResults(
        primary: List<KlipyGifItem>,
        secondary: List<KlipyGifItem>,
        tertiary: List<KlipyGifItem>,
    ): List<KlipyGifItem> {
        val out = ArrayList<KlipyGifItem>(primary.size + secondary.size + tertiary.size)
        val seenUrls = HashSet<String>()
        var pIdx = 0
        var sIdx = 0
        var tIdx = 0
        fun addUnique(item: KlipyGifItem) {
            if (seenUrls.add(item.url)) out.add(item)
        }
        while (pIdx < primary.size || sIdx < secondary.size || tIdx < tertiary.size) {
            repeat(INTERLEAVE_PRIMARY_RUN) {
                if (pIdx < primary.size) addUnique(primary[pIdx++])
            }
            if (sIdx < secondary.size) addUnique(secondary[sIdx++])
            if (tIdx < tertiary.size) addUnique(tertiary[tIdx++])
        }
        return out
    }

    private fun parseKlipyMemesItems(dataObj: kotlinx.serialization.json.JsonObject): List<KlipyGifItem> {
        val arr = dataObj["data"]?.jsonArray ?: return emptyList()
        return arr.mapIndexedNotNull { index, el ->
            val obj = el.jsonObject
            val fileObj = obj["file"]?.jsonObject ?: return@mapIndexedNotNull null
            val hdObj = fileObj["hd"]?.jsonObject ?: fileObj["md"]?.jsonObject
            val smObj = fileObj["sm"]?.jsonObject ?: fileObj["md"]?.jsonObject ?: hdObj
            val fullFormat = hdObj?.get("webp")?.jsonObject
                ?: hdObj?.get("png")?.jsonObject
                ?: hdObj?.get("jpg")?.jsonObject
            val previewFormat = smObj?.get("webp")?.jsonObject
                ?: smObj?.get("png")?.jsonObject
                ?: fullFormat
            val fullUrl = fullFormat?.get("url")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                ?: return@mapIndexedNotNull null
            val previewUrl = previewFormat?.get("url")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                ?: fullUrl
            val width = fullFormat["width"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: DEFAULT_DIM
            val height = fullFormat["height"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: DEFAULT_DIM
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: "${index}_$fullUrl"
            val title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            KlipyGifItem(
                id = "klipy_meme_$id",
                url = fullUrl,
                previewUrl = previewUrl,
                width = width,
                height = height,
                title = title,
                source = "KLIPY",
                tags = title,
            )
        }
    }

    private data class IndexedScoredItem(
        val item: KlipyGifItem,
        val score: Int,
        val originalIndex: Int,
    )

    companion object {
        private const val BASE_URL = "https://api.klipy.com"
        private const val NEKOS_BASE_URL = "https://nekos.best/api/v2"
        private const val OTAKU_BASE_URL = "https://api.otakugifs.xyz"
        private const val IMGFLIP_MEMES_URL = "https://api.imgflip.com/get_memes"
        private const val API_KEY = "29Hflu9yLfJoQy9uVbrSg5pPkaGgIr7CDDpx0bCtVxQFBTnNWXb4moqYsR70Yzzv"
        private const val USER_AGENT = "Hikaru/1.0 (Android)"
        private const val DEFAULT_LIMIT = 24
        private const val PAGE_LIMIT = 36
        private const val MIXED_STICKER_LIMIT = 12
        private const val NEKOS_MIXED_LIMIT = 10
        private const val NEKOS_FULL_LIMIT = 20
        private const val OTAKU_BATCH_COUNT = 4
        private const val OTAKU_FULL_BATCH_COUNT = 6
        private const val IMGFLIP_LIMIT = 30
        private const val SUGGESTION_LIMIT = 10
        private const val TIMEOUT_SEC = 15L
        private const val MAX_IDLE_CONNECTIONS = 6
        private const val KEEP_ALIVE_MIN = 5L
        private const val CACHE_TTL_MS = 180_000L
        private const val MAX_CACHE_ENTRIES = 48
        private const val MAX_RANDOM_PROVIDER_PAGES = 5
        private const val MIN_SECONDARY_QUERY_LEN = 3
        private const val DEFAULT_DIM = 220
        private const val DEFAULT_WIDE_W = 480
        private const val DEFAULT_WIDE_H = 270
        private const val INTERLEAVE_PRIMARY_RUN = 3
        private const val WIDE_RATIO_THRESHOLD = 1.25f
        private const val SQUARE_RATIO_MIN = 0.8f
        private const val SQUARE_RATIO_MAX = 1.25f
        private const val TALL_RATIO_THRESHOLD = 0.85f
        private const val SCORE_EXACT_TITLE_MATCH = 100
        private const val SCORE_EXACT_TAG_MATCH = 70
        private const val SCORE_WHOLE_WORD_MATCH = 25
        private const val SCORE_PARTIAL_TOKEN_MATCH = 12
        private const val SCORE_ALL_TOKENS_BONUS = 60

        private val TOKEN_SPLIT_REGEX = Regex("[^a-z0-9]+")

        private val REACTION_SYNONYMS = mapOf(
            "crying" to "cry",
            "cried" to "cry",
            "tears" to "cry",
            "laughing" to "laugh",
            "lol" to "laugh",
            "lmao" to "laugh",
            "hugging" to "hug",
            "hugs" to "hug",
            "dancing" to "dance",
            "clapping" to "clap",
            "applause" to "clap",
            "blushing" to "blush",
            "smiling" to "smile",
            "waving" to "wave",
            "winking" to "wink",
            "sleeping" to "sleep",
            "sleepy" to "sleep",
            "slapping" to "slap",
            "punching" to "punch",
            "shocked" to "surprised",
            "wow" to "surprised",
            "huh" to "confused",
            "what" to "confused",
            "angry" to "mad",
            "rage" to "mad",
            "celebrating" to "celebrate",
            "hype" to "celebrate",
            "scary" to "scared",
            "afraid" to "scared",
            "cute" to "blush",
            "staring" to "stare",
            "pouting" to "pout",
        )

        private val NEKOS_CATEGORIES = listOf(
            "hug", "laugh", "cry", "slap", "dance", "smug", "blush", "stare",
            "clap", "thumbsup", "shrug", "facepalm", "angry", "happy", "bored",
            "wink", "wave", "nod", "nope", "pout", "shoot", "kick", "punch",
            "think", "yawn", "lurk", "yeet", "baka", "poke", "smile", "bite",
            "cuddle", "highfive", "kiss", "pat", "run", "sleep", "tickle",
        )
        private val NEKOS_CATEGORY_SET = NEKOS_CATEGORIES.toHashSet()

        private val NEKOS_DEFAULT_ROTATION = listOf(
            "happy", "laugh", "smug", "dance", "thumbsup", "clap", "smile",
        )

        private val OTAKU_REACTIONS = listOf(
            "celebrate", "cheers", "clap", "confused", "cool", "cry", "dance",
            "drool", "evillaugh", "facepalm", "happy", "headbang", "hug", "laugh",
            "mad", "nervous", "no", "nom", "nyah", "peek", "pout", "punch",
            "roll", "run", "sad", "scared", "shrug", "shy", "sigh", "slap",
            "sleep", "slowclap", "smack", "smile", "smug", "sorry", "stare",
            "surprised", "sweat", "thumbsup", "triggered", "wave", "wink", "yay", "yes",
        )
        private val OTAKU_REACTION_SET = OTAKU_REACTIONS.toHashSet()

        private val OTAKU_TRENDING_REACTIONS = listOf("celebrate", "laugh", "smug", "surprised")

        internal fun parseResponse(body: String, json: Json): List<KlipyGifItem> =
            parseKlipyV2Items(body, json, isSticker = false)

        internal fun parseKlipyV2Items(
            body: String,
            json: Json,
            isSticker: Boolean,
        ): List<KlipyGifItem> = runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            val results = root["results"]?.jsonArray ?: return@runCatching emptyList()
            results.mapIndexedNotNull { index, element ->
                val obj = element.jsonObject
                val formats = obj["media_formats"]?.jsonObject
                val previewFormat = if (isSticker) {
                    formats?.get("tinygif_transparent")?.jsonObject ?: formats?.get("tinygif")?.jsonObject
                } else {
                    formats?.get("tinygif")?.jsonObject
                }
                val fullFormat = if (isSticker) {
                    formats?.get("gif_transparent")?.jsonObject
                        ?: formats?.get("gif")?.jsonObject
                        ?: previewFormat
                } else {
                    formats?.get("gif")?.jsonObject ?: previewFormat
                }
                val sendUrl = fullFormat?.get("url")?.jsonPrimitive?.contentOrNull
                    ?: previewFormat?.get("url")?.jsonPrimitive?.contentOrNull
                    ?: obj["url"]?.jsonPrimitive?.contentOrNull
                val validUrl = sendUrl?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: return@mapIndexedNotNull null
                val preview = previewFormat?.get("url")?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: previewFormat?.get("preview")?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: validUrl
                val dims = (previewFormat ?: fullFormat)?.get("dims")?.jsonArray
                val width = dims?.getOrNull(0)?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: DEFAULT_DIM
                val height = dims?.getOrNull(1)?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: DEFAULT_DIM
                val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: "${index}_$validUrl"
                val title = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: obj["content_description"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                val tagsJoined = obj["tags"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    ?.joinToString(" ")
                    .orEmpty()
                KlipyGifItem(
                    id = if (isSticker) "sticker_$id" else id,
                    url = validUrl,
                    previewUrl = preview,
                    width = width,
                    height = height,
                    title = title,
                    source = if (isSticker) "KLIPY Sticker" else "KLIPY",
                    isSticker = isSticker,
                    tags = tagsJoined,
                )
            }
        }.getOrDefault(emptyList())

        internal fun parseStringResults(body: String, json: Json): List<String> = runCatching {
            json.parseToJsonElement(body).jsonObject["results"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                .orEmpty()
        }.getOrDefault(emptyList())
    }
}
