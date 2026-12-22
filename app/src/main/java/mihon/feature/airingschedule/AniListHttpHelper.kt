package mihon.feature.airingschedule

import android.annotation.SuppressLint
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.network.jsonMime
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Shared AniList GraphQL HTTP transport used by both Schedule and Announcements:
 *  1. Dynamic rate-limit coordination respecting AniList's live headers (currently 30 req/min
 *     degraded mode, automatically scaling back up if AniList restores 90 req/min).
 *  2. Direct OkHttp client without WebView CloudflareInterceptor blocking JSON POST calls,
 *     with browser-consistent Origin/Referer/Accept headers.
 *  3. Real, unmasked HTTP / GraphQL / Cloudflare error formatting (no hardcoded fake messages).
 *  4. On-demand one-shot hidden Chromium WebView fetch bridge triggered ONLY when OkHttp receives
 *     a real HTTP 403/503 Cloudflare challenge (15s timeout, immediate destroy()).
 */
object AniListHttpHelper {

    const val GRAPHQL_URL = "https://graphql.anilist.co/"
    private const val SITE_URL = "https://anilist.co/"
    private const val CONNECT_TIMEOUT_SEC = 15L
    private const val READ_TIMEOUT_SEC = 20L
    private const val CALL_TIMEOUT_SEC = 30L
    private const val WEBVIEW_BRIDGE_TIMEOUT_MS = 15_000L
    private const val WEBVIEW_CHALLENGE_SETTLE_MS = 1_200L
    private const val WEBVIEW_MAX_CHALLENGE_POLLS = 10
    private const val DEFAULT_FALLBACK_LIMIT = 30
    private const val RATE_WINDOW_MS = 60_000L
    private const val MAX_RATE_WAIT_MS = 25_000L
    private const val SAFETY_BUFFER_TOKENS = 2
    private const val MAX_RETRIES = 2
    private const val DEFAULT_RETRY_DELAY_MS = 2_000L
    private const val MAX_ERROR_SNIPPET = 180

    private val titleTagRegex = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val whitespaceRegex = Regex("""\s+""")
    private val errorJson = Json { ignoreUnknownKeys = true; isLenient = true }
    private val webViewMutex = Mutex()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var cachedDirectClient: OkHttpClient? = null

    @Volatile
    private var cachedSourceClientId: Int = 0

    // Tracks AniList's live rate-limit window dynamically across both Schedule and Announcements.
    private val rateLock = Any()
    private var limitPerWindow: Int = DEFAULT_FALLBACK_LIMIT
    private var remainingTokens: Int = DEFAULT_FALLBACK_LIMIT
    private var windowResetAtMs: Long = 0L

    data class GraphQlHttpResponse(
        val code: Int,
        val body: String,
        val server: String? = null,
        val cfRay: String? = null,
        val viaWebView: Boolean = false,
    )

    fun createDirectClient(networkHelper: NetworkHelper): OkHttpClient {
        val source = networkHelper.client
        val sourceId = System.identityHashCode(source)
        cachedDirectClient?.let { cached ->
            if (cachedSourceClientId == sourceId) return cached
        }
        return synchronized(this) {
            cachedDirectClient?.takeIf { cachedSourceClientId == sourceId } ?: run {
                val built = source.newBuilder()
                    .apply { interceptors().removeAll { it is CloudflareInterceptor } }
                    .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .callTimeout(CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .build()
                cachedDirectClient = built
                cachedSourceClientId = sourceId
                built
            }
        }
    }

    /** Records AniList rate-limit headers from any response (OkHttp or WebView). */
    fun recordRateLimitHeaders(
        limitHeader: String?,
        remainingHeader: String?,
        resetHeader: String?,
        retryAfterHeader: String?,
        httpCode: Int,
    ) {
        val now = System.currentTimeMillis()
        synchronized(rateLock) {
            val parsedLimit = limitHeader?.trim()?.toIntOrNull()?.takeIf { it > 0 }
            if (parsedLimit != null) {
                limitPerWindow = parsedLimit
            }
            val parsedRemaining = remainingHeader?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
            val parsedResetSec = resetHeader?.trim()?.toLongOrNull()?.takeIf { it > 0L }
            val parsedRetrySec = retryAfterHeader?.trim()?.toLongOrNull()?.takeIf { it > 0L }

            if (parsedRemaining != null) {
                remainingTokens = parsedRemaining
            } else if (httpCode == 429) {
                remainingTokens = 0
            }

            when {
                parsedRetrySec != null -> {
                    windowResetAtMs = maxOf(windowResetAtMs, now + parsedRetrySec * 1000L)
                }
                parsedResetSec != null -> {
                    // AniList sends epoch seconds in X-RateLimit-Reset when present.
                    val candidateMs = if (parsedResetSec > 1_000_000_000L) {
                        parsedResetSec * 1000L
                    } else {
                        now + parsedResetSec * 1000L
                    }
                    windowResetAtMs = candidateMs
                }
                windowResetAtMs <= now -> {
                    windowResetAtMs = now + RATE_WINDOW_MS
                }
            }
        }
    }

    /** Pauses gently only when remaining tokens approach zero under AniList's live cap. */
    suspend fun awaitRateLimitPermit(estimatedCost: Int = 1) {
        val waitMs = synchronized(rateLock) {
            val now = System.currentTimeMillis()
            if (windowResetAtMs in 1..now) {
                remainingTokens = limitPerWindow
                windowResetAtMs = 0L
            }
            val cost = estimatedCost.coerceAtLeast(1)
            val needsWait = remainingTokens <= SAFETY_BUFFER_TOKENS ||
                (remainingTokens < cost && windowResetAtMs > now)
            if (needsWait && windowResetAtMs > now) {
                (windowResetAtMs - now).coerceIn(250L, MAX_RATE_WAIT_MS)
            } else {
                remainingTokens = (remainingTokens - cost).coerceAtLeast(0)
                if (windowResetAtMs <= now) {
                    windowResetAtMs = now + RATE_WINDOW_MS
                }
                0L
            }
        }
        if (waitMs > 0L) {
            delay(waitMs)
        }
    }

    fun currentRateLimitSnapshot(): String = synchronized(rateLock) {
        "$remainingTokens/$limitPerWindow"
    }

    fun isCloudflareOrWafChallenge(
        code: Int,
        rawBody: String,
        server: String?,
        cfMitigated: String?,
    ): Boolean {
        if (code != 403 && code != 503 && code != 429) return false
        if (code == 429) return false
        if (cfMitigated.equals("challenge", ignoreCase = true)) return true
        if (rawBody.contains("Just a moment", ignoreCase = true)) return true
        if (rawBody.contains("__cf_chl_", ignoreCase = true)) return true
        if (rawBody.contains("cf-browser-verification", ignoreCase = true)) return true
        if (rawBody.contains("Attention Required! | Cloudflare", ignoreCase = true)) return true
        if (server.equals("cloudflare", ignoreCase = true) && rawBody.contains("<html", ignoreCase = true)) {
            return true
        }
        return false
    }

    /**
     * Formats the ACTUAL error returned by AniList / Cloudflare / HTTP layer without masking or
     * inventing hardcoded error claims.
     */
    fun formatRealHttpError(
        code: Int,
        rawBody: String,
        server: String? = null,
        cfRay: String? = null,
        viaWebView: Boolean = false,
    ): String {
        val graphQlError = parseGraphQlErrors(rawBody)
        if (!graphQlError.isNullOrBlank()) {
            return "HTTP $code: $graphQlError"
        }

        val parts = mutableListOf<String>()
        parts += if (viaWebView) "HTTP $code (WebView)" else "HTTP $code"
        if (!server.isNullOrBlank()) parts += "Server: ${server.trim()}"
        if (!cfRay.isNullOrBlank()) parts += "CF-Ray: ${cfRay.trim()}"

        val htmlTitle = titleTagRegex.find(rawBody)?.groupValues?.getOrNull(1)
            ?.replace(whitespaceRegex, " ")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
        val snippet = htmlTitle ?: rawBody
            .replace(whitespaceRegex, " ")
            .trim()
            .takeIf { it.isNotBlank() && !it.startsWith("<") }
            ?.take(MAX_ERROR_SNIPPET)
        if (!snippet.isNullOrBlank()) {
            parts += snippet.take(MAX_ERROR_SNIPPET)
        }
        return parts.joinToString(" · ")
    }

    fun parseGraphQlErrors(rawBody: String): String? {
        if (rawBody.isBlank() || !rawBody.trimStart().startsWith("{")) return null
        return runCatching {
            val root = errorJson.parseToJsonElement(rawBody) as? JsonObject ?: return null
            val errors = root["errors"] as? JsonArray ?: return null
            errors.mapNotNull { elem ->
                (elem as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull?.trim()
            }.filter { it.isNotBlank() }
                .distinct()
                .joinToString("; ")
                .ifBlank { null }
        }.getOrNull()
    }

    /**
     * Executes an AniList GraphQL POST with:
     *  - Dynamic rate-limit spacing
     *  - Direct OkHttp with browser-consistent headers
     *  - Retry on HTTP 429 / transient 5xx using Retry-After / reset headers
     *  - One-shot hidden Chromium WebView fallback ONLY on HTTP 403/503 Cloudflare HTML blocks
     */
    suspend fun executePost(
        client: OkHttpClient,
        payloadJson: String,
        estimatedCost: Int = 1,
        allowWebViewFallback: Boolean = true,
        url: String = GRAPHQL_URL,
    ): GraphQlHttpResponse {
        var lastException: Exception? = null
        var webViewAttempted = false

        for (attempt in 0..MAX_RETRIES) {
            awaitRateLimitPermit(estimatedCost)
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Origin", "https://anilist.co")
                .header("Referer", "https://anilist.co/")
                .post(payloadJson.toRequestBody(jsonMime))
                .build()

            val response = try {
                client.newCall(request).await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lastException = e
                if (attempt < MAX_RETRIES) {
                    delay(DEFAULT_RETRY_DELAY_MS * (attempt + 1))
                    continue
                }
                throw e
            }

            val parsed = response.use { res ->
                val rawBody = runCatching { res.body.string() }.getOrDefault("")
                val server = res.header("Server")
                val cfRay = res.header("CF-Ray")
                val cfMitigated = res.header("cf-mitigated")
                val limitH = res.header("X-RateLimit-Limit")
                val remH = res.header("X-RateLimit-Remaining")
                val resetH = res.header("X-RateLimit-Reset")
                val retryAfterH = res.header("Retry-After")
                recordRateLimitHeaders(limitH, remH, resetH, retryAfterH, res.code)
                RawResponse(
                    code = res.code,
                    isSuccessful = res.isSuccessful,
                    body = rawBody,
                    server = server,
                    cfRay = cfRay,
                    cfMitigated = cfMitigated,
                    retryAfterSec = retryAfterH?.toLongOrNull(),
                )
            }

            if (parsed.isSuccessful) {
                return GraphQlHttpResponse(
                    code = parsed.code,
                    body = parsed.body,
                    server = parsed.server,
                    cfRay = parsed.cfRay,
                )
            }

            if (parsed.code == 429) {
                val waitMs = parsed.retryAfterSec?.takeIf { it > 0L }
                    ?.let { min(it * 1000L, MAX_RATE_WAIT_MS) }
                    ?: (DEFAULT_RETRY_DELAY_MS * (attempt + 1))
                lastException = RetryableAniListException(
                    code = 429,
                    retryAfterMs = waitMs,
                    message = formatRealHttpError(parsed.code, parsed.body, parsed.server, parsed.cfRay),
                )
                if (attempt < MAX_RETRIES) {
                    delay(waitMs)
                    continue
                }
                throw lastException
            }

            val isCfBlock = isCloudflareOrWafChallenge(
                code = parsed.code,
                rawBody = parsed.body,
                server = parsed.server,
                cfMitigated = parsed.cfMitigated,
            )

            if (isCfBlock && allowWebViewFallback && !webViewAttempted) {
                webViewAttempted = true
                val webViewRes = tryWebViewFetch(url, payloadJson)
                if (webViewRes != null) {
                    if (webViewRes.code in 200..299 && webViewRes.body.trimStart().startsWith("{")) {
                        return webViewRes
                    }
                    // Surface the actual response from the WebView bridge if it also failed.
                    throw AniListHttpException(
                        code = webViewRes.code,
                        message = formatRealHttpError(
                            code = webViewRes.code,
                            rawBody = webViewRes.body,
                            server = webViewRes.server ?: parsed.server,
                            cfRay = webViewRes.cfRay ?: parsed.cfRay,
                            viaWebView = true,
                        ),
                    )
                }
                // WebView returned null (unavailable/timeout) -> surface the original real OkHttp error.
                throw AniListHttpException(
                    code = parsed.code,
                    message = formatRealHttpError(parsed.code, parsed.body, parsed.server, parsed.cfRay),
                )
            }

            if (parsed.code in RETRYABLE_SERVER_CODES && attempt < MAX_RETRIES) {
                lastException = RetryableAniListException(
                    code = parsed.code,
                    retryAfterMs = DEFAULT_RETRY_DELAY_MS * (attempt + 1),
                    message = formatRealHttpError(parsed.code, parsed.body, parsed.server, parsed.cfRay),
                )
                delay(DEFAULT_RETRY_DELAY_MS * (attempt + 1))
                continue
            }

            throw AniListHttpException(
                code = parsed.code,
                message = formatRealHttpError(parsed.code, parsed.body, parsed.server, parsed.cfRay),
            )
        }

        throw lastException ?: IOException("AniList request failed without response")
    }

    /**
     * One-shot hidden Chromium WebView fallback: clears any Cloudflare JS challenge on
     * https://anilist.co/, flushes cookies into CookieManager, then executes a real Chromium
     * `fetch()` POST to graphql.anilist.co with `credentials: 'omit'` (matching AniList's
     * `Access-Control-Allow-Origin: *` CORS header). Always destroys the WebView in `finally`.
     */
    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private suspend fun tryWebViewFetch(
        url: String,
        payloadJson: String,
    ): GraphQlHttpResponse? = webViewMutex.withLock {
        val appContext = runCatching { Injekt.get<Application>() }.getOrNull() ?: return@withLock null
        val resultDeferred = CompletableDeferred<GraphQlHttpResponse?>()
        var webViewRef: WebView? = null

        try {
            mainHandler.post {
                val created = runCatching {
                    WebView(appContext).apply {
                        setDefaultSettings()
                        settings.loadsImagesAutomatically = false
                        settings.blockNetworkImage = true
                        addJavascriptInterface(
                            BridgeCallback { jsonStr ->
                                if (resultDeferred.isCompleted) return@BridgeCallback
                                val parsed = runCatching {
                                    val obj = JSONObject(jsonStr)
                                    val code = obj.optInt("status", 0)
                                    val body = obj.optString("body", "")
                                    val server = obj.optString("server", "").ifBlank { null }
                                    val cfRay = obj.optString("cfRay", "").ifBlank { null }
                                    recordRateLimitHeaders(
                                        limitHeader = obj.optString("rlLimit", "").ifBlank { null },
                                        remainingHeader = obj.optString("rlRem", "").ifBlank { null },
                                        resetHeader = obj.optString("rlReset", "").ifBlank { null },
                                        retryAfterHeader = obj.optString("retryAfter", "").ifBlank { null },
                                        httpCode = code,
                                    )
                                    if (code > 0) {
                                        GraphQlHttpResponse(
                                            code = code,
                                            body = body,
                                            server = server,
                                            cfRay = cfRay,
                                            viaWebView = true,
                                        )
                                    } else {
                                        null
                                    }
                                }.getOrNull()
                                resultDeferred.complete(parsed)
                            },
                            BRIDGE_NAME,
                        )
                    }
                }.getOrNull()
                if (created == null) {
                    resultDeferred.complete(null)
                    return@post
                }
                webViewRef = created

                var fetchDispatched = false
                fun dispatchFetch(view: WebView, attempt: Int) {
                    if (resultDeferred.isCompleted || fetchDispatched) return
                    view.evaluateJavascript("document.title") { rawTitle ->
                        val title = rawTitle.orEmpty()
                        val stillChallenged = title.contains("Just a moment", ignoreCase = true) ||
                            title.contains("Attention Required", ignoreCase = true)
                        if (stillChallenged && attempt < WEBVIEW_MAX_CHALLENGE_POLLS) {
                            mainHandler.postDelayed({ dispatchFetch(view, attempt + 1) }, WEBVIEW_CHALLENGE_SETTLE_MS)
                            return@evaluateJavascript
                        }
                        if (fetchDispatched || resultDeferred.isCompleted) return@evaluateJavascript
                        fetchDispatched = true
                        runCatching { CookieManager.getInstance().flush() }
                        val escapedUrl = JSONObject.quote(url)
                        val escapedBody = JSONObject.quote(payloadJson)
                        // AniList responds with Access-Control-Allow-Origin: * (no credentials header),
                        // so credentials MUST be 'omit' to avoid Chromium CORS rejection.
                        val js = """
                            (async () => {
                                try {
                                    const res = await fetch($escapedUrl, {
                                        method: 'POST',
                                        credentials: 'omit',
                                        headers: {
                                            'Content-Type': 'application/json',
                                            'Accept': 'application/json'
                                        },
                                        body: $escapedBody
                                    });
                                    const body = await res.text();
                                    window.$BRIDGE_NAME.onResult(JSON.stringify({
                                        status: res.status,
                                        body: body,
                                        server: res.headers.get('server') || '',
                                        cfRay: res.headers.get('cf-ray') || '',
                                        rlLimit: res.headers.get('x-ratelimit-limit') || '',
                                        rlRem: res.headers.get('x-ratelimit-remaining') || '',
                                        rlReset: res.headers.get('x-ratelimit-reset') || '',
                                        retryAfter: res.headers.get('retry-after') || ''
                                    }));
                                } catch (e) {
                                    window.$BRIDGE_NAME.onResult(JSON.stringify({
                                        status: 0,
                                        body: String(e)
                                    }));
                                }
                            })();
                        """.trimIndent()
                        view.evaluateJavascript(js, null)
                    }
                }

                created.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, loadedUrl: String?) {
                        dispatchFetch(view, attempt = 0)
                    }

                    override fun onReceivedError(
                        view: WebView,
                        request: WebResourceRequest,
                        error: WebResourceError,
                    ) {
                        if (request.isForMainFrame && !resultDeferred.isCompleted) {
                            resultDeferred.complete(null)
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView,
                        request: WebResourceRequest,
                        errorResponse: WebResourceResponse,
                    ) {
                        // A 403/503 on the main frame during CF JS challenge is expected; let page JS run.
                        if (request.isForMainFrame && errorResponse.statusCode !in setOf(403, 503)) {
                            if (!resultDeferred.isCompleted) {
                                resultDeferred.complete(null)
                            }
                        }
                    }
                }

                created.loadUrl(SITE_URL)
            }

            withTimeoutOrNull(WEBVIEW_BRIDGE_TIMEOUT_MS) {
                resultDeferred.await()
            }
        } finally {
            mainHandler.post {
                webViewRef?.let { wv ->
                    runCatching { wv.stopLoading() }
                    runCatching { wv.removeJavascriptInterface(BRIDGE_NAME) }
                    runCatching { wv.destroy() }
                }
                webViewRef = null
            }
        }
    }

    private class BridgeCallback(private val callback: (String) -> Unit) {
        @JavascriptInterface
        fun onResult(json: String) {
            callback(json)
        }
    }

    private data class RawResponse(
        val code: Int,
        val isSuccessful: Boolean,
        val body: String,
        val server: String?,
        val cfRay: String?,
        val cfMitigated: String?,
        val retryAfterSec: Long?,
    )

    class AniListHttpException(
        val code: Int,
        override val message: String,
    ) : IOException(message)

    class RetryableAniListException(
        val code: Int,
        val retryAfterMs: Long,
        override val message: String,
    ) : IOException(message)

    private val RETRYABLE_SERVER_CODES = setOf(500, 502, 503, 504, 520, 521, 522, 524)
    private const val BRIDGE_NAME = "HikaruAniListBridge"
}
