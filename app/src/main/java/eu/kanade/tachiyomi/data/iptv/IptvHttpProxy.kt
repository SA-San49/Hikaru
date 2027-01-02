package eu.kanade.tachiyomi.data.iptv

import android.os.Process
import android.util.Base64
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Credentials
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

/**
 * Local loopback HTTP relay for live and VOD IPTV streams played through libmpv.
 *
 * Routes HTTP/HTTPS IPTV requests through OkHttp (inheriting Happy Eyeballs
 * fastFallback, configured DoH DNS, connection pooling, and https->http redirect
 * handling), normalizes disguised HLS manifests and image-prefixed MPEG-TS/fMP4
 * segments, auto-heals strict 401/403/416 header rejections once, and surfaces
 * exact upstream HTTP/network errors immediately so dead links fail fast.
 */
object IptvHttpProxy {

    private enum class Kind { ENTRY, PLAYLIST, SEGMENT, GENERIC }

    private class CachedManifest(
        val body: ByteArray,
        val contentType: String,
        val storedAt: Long,
    )

    private class OriginAuth(
        val scheme: String,
        val host: String,
        val port: Int,
        val username: String,
        val password: String,
        val headerValue: String,
    )

    private class SessionCookieJar : CookieJar {
        private val store = ConcurrentHashMap<String, Cookie>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val now = System.currentTimeMillis()
            for (cookie in cookies) {
                val key = "${cookie.name}|${cookie.domain}|${cookie.path}"
                if (cookie.expiresAt <= now) {
                    store.remove(key)
                } else if (store.size < MAX_COOKIES_PER_SESSION || store.containsKey(key)) {
                    store[key] = cookie
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            if (store.isEmpty()) return emptyList()
            val now = System.currentTimeMillis()
            val out = ArrayList<Cookie>()
            val it = store.entries.iterator()
            while (it.hasNext()) {
                val cookie = it.next().value
                if (cookie.expiresAt <= now) {
                    it.remove()
                } else if (cookie.matches(url)) {
                    out.add(cookie)
                }
            }
            return out
        }

        fun clear() {
            store.clear()
        }
    }

    private class Session(
        val id: String,
        val baseUrl: String,
        val client: OkHttpClient,
        val headers: Map<String, String>,
        val userAgent: String,
        val isHlsHint: Boolean,
        val isDashHint: Boolean,
        val hasExplicitAuth: Boolean,
        val entryAuth: OriginAuth?,
        val cookieJar: SessionCookieJar,
        val hasExplicitCookie: Boolean,
        val explicitCookies: Map<String, String>,
        val explicitCookieRaw: String?,
    ) {
        val closed = AtomicBoolean(false)
        val lastHttpError = AtomicInteger(0)
        val lastErrorDetail = AtomicReference<String?>(null)
        val inFlight: MutableSet<Call> = Collections.newSetFromMap(ConcurrentHashMap())
        val manifestCache = ConcurrentHashMap<String, CachedManifest>()
    }

    private const val CONNECT_TIMEOUT_SECS = 8L
    private const val READ_TIMEOUT_SECS = 15L
    private const val WRITE_TIMEOUT_SECS = 10L
    private const val SOCKET_SO_TIMEOUT_MS = 15_000
    private const val HEAD_PEEK_BYTES = 4096
    private const val MAX_PLAYLIST_BYTES = 8 * 1024 * 1024
    private const val MAX_ERR_BODY_BYTES = 2048
    private const val MAX_HEADER_LINES = 64
    private const val MAX_LINE_BYTES = 8192
    private const val MANIFEST_CACHE_TTL_MS = 4_000L
    private const val MANIFEST_CACHE_MAX = 32
    private const val MAX_COOKIES_PER_SESSION = 256
    private const val TS_PACKET_SIZE = 188
    private const val TS_SYNC_BYTE: Byte = 0x47
    private const val MAX_PREFIX_SCAN = 2048

    private val ATTR_URI_REGEX = Regex("URI=\"([^\"]+)\"")
    private val HTML_MARKERS = listOf("<!doctype html", "<html", "<head>", "<body", "<script")

    private val sessions = ConcurrentHashMap<String, Session>()
    private val serverLock = Any()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var boundPort: Int = -1
    @Volatile private var sharedPool = ConnectionPool(32, 5, TimeUnit.MINUTES)

    private val workers = ThreadPoolExecutor(
        4,
        24,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
    ) { r ->
        Thread(
            {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE) }
                r.run()
            },
            "hikaru-iptv-proxy",
        ).apply {
            isDaemon = true
            priority = (Thread.NORM_PRIORITY - 1).coerceAtLeast(Thread.MIN_PRIORITY)
        }
    }

    data class Registration(val sessionId: String, val proxyUrl: String)

    data class ProxyError(val httpCode: Int, val detail: String?) {
        val isPermanentHttp: Boolean
            get() = httpCode == 401 || httpCode == 403 || httpCode == 404 || httpCode == 410 || httpCode == 451

        fun userMessage(): String = when {
            httpCode == 404 || httpCode == 410 -> "Channel offline (HTTP $httpCode)"
            httpCode == 403 || httpCode == 401 -> "Access denied (HTTP $httpCode)"
            httpCode == 451 -> "Channel geo-blocked (HTTP 451)"
            httpCode in 500..599 -> "Server error (HTTP $httpCode)"
            !detail.isNullOrBlank() -> detail
            httpCode > 0 -> "Stream unavailable (HTTP $httpCode)"
            else -> "Channel unavailable"
        }
    }

    fun isOwnProxyUrl(url: String): Boolean {
        val port = boundPort
        if (port <= 0) return false
        return url.startsWith("http://127.0.0.1:$port/", ignoreCase = true) ||
            url.startsWith("http://localhost:$port/", ignoreCase = true)
    }

    fun lastError(sessionId: String?): ProxyError? {
        if (sessionId.isNullOrBlank()) return null
        val s = sessions[sessionId] ?: return null
        val code = s.lastHttpError.get()
        val detail = s.lastErrorDetail.get()
        return if (code > 0 || !detail.isNullOrBlank()) ProxyError(code, detail) else null
    }

    fun register(
        url: String,
        baseClient: OkHttpClient,
        headers: Map<String, String>,
        userAgent: String,
        isHls: Boolean,
        isDash: Boolean,
    ): Registration? {
        if (!isHttpUrl(url)) return null
        val port = ensureStarted() ?: return null
        val id = UUID.randomUUID().toString().replace("-", "")
        val cleanHeaders = LinkedHashMap<String, String>()
        headers.forEach { (k, v) ->
            val cleanKey = IptvRepoUrlHelper.sanitizeHeaderValue(k)
            val cleanVal = IptvRepoUrlHelper.sanitizeHeaderValue(v)
            if (cleanKey != null && cleanVal != null) {
                cleanHeaders[cleanKey] = cleanVal
            }
        }
        val cleanUa = IptvRepoUrlHelper.sanitizeHeaderValue(userAgent).orEmpty()
        val explicitCookieRaw = cleanHeaders.entries.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value
        val hasExplicitCookie = !explicitCookieRaw.isNullOrBlank()
        val explicitCookies = if (!explicitCookieRaw.isNullOrBlank()) parseCookieHeader(explicitCookieRaw) else emptyMap()
        val cookieJar = SessionCookieJar()
        val clientCookieJar = if (hasExplicitCookie) {
            object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                    cookieJar.saveFromResponse(url, cookies)
                }

                // Returning empty keeps BridgeInterceptor from overwriting our merged explicit+jar Cookie header.
                override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()
            }
        } else {
            cookieJar
        }
        // Dedicated isolated OkHttp client: per-session in-memory cookies (no WebView cookies),
        // no Cloudflare challenge, no disk cache, no verbose header logging, shared pool.
        val sessionClient = baseClient.newBuilder()
            .cookieJar(clientCookieJar)
            .cache(null)
            .connectionPool(sharedPool)
            .fastFallback(true)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(CONNECT_TIMEOUT_SECS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECS, TimeUnit.SECONDS)
            .callTimeout(0L, TimeUnit.SECONDS)
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = 64
                    maxRequestsPerHost = 24
                },
            )
            .apply {
                interceptors().removeAll { it is HttpLoggingInterceptor || it is CloudflareInterceptor }
                networkInterceptors().removeAll { it is HttpLoggingInterceptor }
            }
            .build()

        val parsedEntry = url.toHttpUrlOrNull()
        val hasExplicitAuth = cleanHeaders.keys.any { it.equals("Authorization", ignoreCase = true) }
        val entryAuth = if (!hasExplicitAuth && parsedEntry != null && (parsedEntry.username.isNotEmpty() || parsedEntry.password.isNotEmpty())) {
            OriginAuth(
                scheme = parsedEntry.scheme,
                host = parsedEntry.host,
                port = parsedEntry.port,
                username = parsedEntry.username,
                password = parsedEntry.password,
                headerValue = Credentials.basic(parsedEntry.username, parsedEntry.password, StandardCharsets.UTF_8),
            )
        } else {
            null
        }
        val session = Session(
            id = id,
            baseUrl = url,
            client = sessionClient,
            headers = cleanHeaders,
            userAgent = cleanUa,
            isHlsHint = isHls,
            isDashHint = isDash,
            hasExplicitAuth = hasExplicitAuth,
            entryAuth = entryAuth,
            cookieJar = cookieJar,
            hasExplicitCookie = hasExplicitCookie,
            explicitCookies = explicitCookies,
            explicitCookieRaw = explicitCookieRaw,
        )
        sessions[id] = session
        val extHint = when {
            isHls -> "live.m3u8"
            isDash -> "live.mpd"
            else -> entryFileName(url)
        }
        return Registration(id, "http://127.0.0.1:$port/m/$id/$extHint")
    }

    fun unregister(sessionId: String?) {
        if (sessionId.isNullOrBlank()) return
        val session = sessions.remove(sessionId) ?: return
        session.closed.set(true)
        val snapshot = session.inFlight.toList()
        session.inFlight.clear()
        session.manifestCache.clear()
        session.cookieJar.clear()
        snapshot.forEach { call -> runCatching { call.cancel() } }
    }

    private fun ensureStarted(): Int? {
        val existing = boundPort
        if (existing > 0 && serverSocket?.isClosed == false) return existing
        synchronized(serverLock) {
            val current = serverSocket
            if (boundPort > 0 && current != null && !current.isClosed) return boundPort
            return runCatching {
                val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                boundPort = ss.localPort
                val acceptThread = Thread(
                    {
                        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE) }
                        while (!ss.isClosed) {
                            val socket = runCatching { ss.accept() }.getOrNull() ?: break
                            runCatching {
                                workers.execute {
                                    try {
                                        handleSocket(socket)
                                    } catch (_: IOException) {
                                        // Normal client disconnect / broken pipe during channel switch.
                                    } catch (_: Throwable) {
                                        // Never let proxy worker failures crash the app process.
                                    } finally {
                                        runCatching { socket.close() }
                                    }
                                }
                            }.onFailure {
                                runCatching {
                                    socket.soTimeout = 2_000
                                    sendSimple(socket.getOutputStream(), 503, "Service Unavailable")
                                }
                                runCatching { socket.close() }
                            }
                        }
                    },
                    "hikaru-iptv-proxy-accept",
                ).apply { isDaemon = true }
                acceptThread.start()
                boundPort
            }.getOrNull()
        }
    }

    private fun handleSocket(socket: Socket) {
        socket.use { sock ->
            runCatching { sock.soTimeout = SOCKET_SO_TIMEOUT_MS }
            runCatching { sock.tcpNoDelay = true }
            val input = BufferedInputStream(sock.getInputStream(), 8192)
            val output = BufferedOutputStream(sock.getOutputStream(), 32 * 1024)
            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                sendSimple(output, 400, "Bad Request")
                return
            }
            val method = parts[0].uppercase(Locale.ROOT)
            if (method != "GET" && method != "HEAD") {
                sendSimple(output, 405, "Method Not Allowed")
                return
            }
            var rangeHeader: String? = null
            var ifRangeHeader: String? = null
            var lineCount = 0
            while (lineCount++ < MAX_HEADER_LINES) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val name = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                when {
                    name.equals("Range", ignoreCase = true) -> rangeHeader = IptvRepoUrlHelper.sanitizeHeaderValue(value)
                    name.equals("If-Range", ignoreCase = true) -> ifRangeHeader = IptvRepoUrlHelper.sanitizeHeaderValue(value)
                }
            }

            val rawPath = parts[1].substringBefore('?').substringBefore('#')
            val segments = rawPath.trimStart('/').split('/', limit = 3)
            if (segments.size < 3) {
                sendSimple(output, 404, "Not Found")
                return
            }
            val kind = when (segments[0]) {
                "m" -> Kind.ENTRY
                "p" -> Kind.PLAYLIST
                "s" -> Kind.SEGMENT
                "k" -> Kind.GENERIC
                else -> {
                    sendSimple(output, 404, "Not Found")
                    return
                }
            }
            val session = sessions[segments[1]]
            if (session == null || session.closed.get()) {
                sendSimple(output, 404, "Not Found")
                return
            }
            val upstreamUrl = if (kind == Kind.ENTRY) {
                session.baseUrl
            } else {
                decodeTargetUrl(segments[2])
            }
            if (upstreamUrl == null || !isHttpUrl(upstreamUrl)) {
                sendSimple(output, 400, "Bad Request")
                return
            }

            // Serve cached static VOD manifests instantly (live manifests are never cached).
            if (kind == Kind.PLAYLIST || (kind == Kind.ENTRY && session.isHlsHint)) {
                val cached = session.manifestCache[upstreamUrl]
                if (cached != null) {
                    if (System.currentTimeMillis() - cached.storedAt <= MANIFEST_CACHE_TTL_MS) {
                        writeHeaders(output, 200, "OK", cached.contentType, cached.body.size.toLong(), null, null)
                        if (method != "HEAD") output.write(cached.body)
                        output.flush()
                        return
                    } else {
                        session.manifestCache.remove(upstreamUrl)
                    }
                }
            }

            forwardUpstream(
                session = session,
                kind = kind,
                method = method,
                upstreamUrl = upstreamUrl,
                rangeHeader = rangeHeader,
                ifRangeHeader = ifRangeHeader,
                output = output,
            )
        }
    }

    private fun forwardUpstream(
        session: Session,
        kind: Kind,
        method: String,
        upstreamUrl: String,
        rangeHeader: String?,
        ifRangeHeader: String?,
        output: OutputStream,
    ) {
        val hadRefOrOrigin = session.headers.keys.any {
            it.equals("Referer", ignoreCase = true) ||
                it.equals("Referrer", ignoreCase = true) ||
                it.equals("Origin", ignoreCase = true)
        }
        val firstPair = try {
            executeCall(
                session = session,
                url = upstreamUrl,
                rangeHeader = rangeHeader,
                ifRangeHeader = ifRangeHeader,
                stripRefOrigin = false,
            )
        } catch (e: IOException) {
            if (!session.closed.get() && (kind == Kind.ENTRY || kind == Kind.PLAYLIST)) {
                session.lastErrorDetail.set(describeIoFailure(e))
            }
            runCatching { sendSimple(output, 502, "Bad Gateway") }
            return
        }
        if (firstPair == null) {
            runCatching { sendSimple(output, 502, "Bad Gateway") }
            return
        }

        // Auto-heal strict CDNs once: drop Referer/Origin on 401/403, or drop Range on 416.
        val firstCall = firstPair.first
        val firstResp = firstPair.second
        val activePair = if (!firstResp.isSuccessful && firstResp.code != 206) {
            val retryStripRef = hadRefOrOrigin && (firstResp.code == 401 || firstResp.code == 403)
            val retryNoRange = !rangeHeader.isNullOrBlank() && firstResp.code == 416
            if (retryStripRef || retryNoRange) {
                runCatching { firstResp.close() }
                session.inFlight.remove(firstCall)
                try {
                    executeCall(
                        session = session,
                        url = upstreamUrl,
                        rangeHeader = if (retryNoRange) null else rangeHeader,
                        ifRangeHeader = if (retryNoRange) null else ifRangeHeader,
                        stripRefOrigin = retryStripRef,
                    )
                } catch (e: IOException) {
                    if (!session.closed.get() && (kind == Kind.ENTRY || kind == Kind.PLAYLIST)) {
                        session.lastErrorDetail.set(describeIoFailure(e))
                    }
                    runCatching { sendSimple(output, 502, "Bad Gateway") }
                    return
                } ?: run {
                    runCatching { sendSimple(output, 502, "Bad Gateway") }
                    return
                }
            } else {
                firstPair
            }
        } else {
            firstPair
        }

        val activeCall = activePair.first
        val resp = activePair.second
        try {
            val r = resp
            val code = r.code
            val msg = r.message.ifBlank { statusText(code) }
            val ctHeader = r.header("Content-Type")
            val ctLower = ctHeader?.lowercase(Locale.ROOT).orEmpty()
            val contentRange = r.header("Content-Range")
            val rawAcceptRanges = r.header("Accept-Ranges")
            val acceptRanges = when {
                !rawAcceptRanges.isNullOrBlank() -> rawAcceptRanges
                code == 206 || !contentRange.isNullOrBlank() -> "bytes"
                else -> null
            }
            val contentLength = r.header("Content-Length")?.toLongOrNull()

            if (!r.isSuccessful && code != 206) {
                if (!session.closed.get() && (kind == Kind.ENTRY || kind == Kind.PLAYLIST)) {
                    session.lastHttpError.set(code)
                    session.lastErrorDetail.set(null)
                }
                val errBody = runCatching {
                    r.body.byteStream().use { readAtMost(it, MAX_ERR_BODY_BYTES) }
                }.getOrDefault(ByteArray(0))
                writeHeaders(output, code, msg, ctHeader ?: "text/plain", errBody.size.toLong(), null, null)
                if (method != "HEAD" && errBody.isNotEmpty()) output.write(errBody)
                output.flush()
                return
            }
            if (!session.closed.get() && (kind == Kind.ENTRY || kind == Kind.PLAYLIST)) {
                session.lastHttpError.set(0)
                session.lastErrorDetail.set(null)
            }

            val rangeFromZero = rangeHeader.isNullOrBlank() || rangeHeader.trim().equals("bytes=0-", ignoreCase = true)
            if (method == "HEAD") {
                // Disguised segments may have prefix bytes stripped on GET, so avoid advertising pre-strip length/range metadata.
                val mayStripPrefix = (rangeFromZero || code == 200) &&
                    kind == Kind.SEGMENT &&
                    (ctLower.startsWith("image/") || ctLower.startsWith("text/"))
                val safeCt = if (ctLower.startsWith("image/") && kind == Kind.SEGMENT) "video/mp2t" else ctHeader
                writeHeaders(
                    output = output,
                    code = if (mayStripPrefix && code == 206) 200 else code,
                    msg = if (mayStripPrefix && code == 206) "OK" else msg,
                    contentType = safeCt,
                    contentLength = if (mayStripPrefix) null else contentLength,
                    acceptRanges = if (mayStripPrefix) null else acceptRanges,
                    contentRange = if (mayStripPrefix) null else contentRange,
                )
                output.flush()
                return
            }

            val bodyStream = r.body.byteStream()
            val finalUrl = r.request.url.toString()

            val definitelyDirectMedia = kind == Kind.ENTRY &&
                !session.isHlsHint &&
                !session.isDashHint &&
                (ctLower.startsWith("video/") || ctLower.startsWith("audio/")) &&
                !ctLower.contains("mpegurl") &&
                !ctLower.contains("dash")
            if (definitelyDirectMedia) {
                writeHeaders(output, code, msg, ctHeader, contentLength, acceptRanges, contentRange)
                output.flush()
                copyStream(bodyStream, output)
                output.flush()
                return
            }

            val maybePlaylist = rangeFromZero && (
                kind == Kind.PLAYLIST ||
                    (kind == Kind.ENTRY && (
                        session.isHlsHint ||
                            ctLower.contains("mpegurl") ||
                            ctLower.contains("m3u8") ||
                            finalUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true) ||
                            finalUrl.contains("/hls/", ignoreCase = true) ||
                            ctLower.contains("octet-stream") ||
                            ctLower.startsWith("text/") ||
                            ctLower.startsWith("image/") ||
                            ctLower.isEmpty()
                        )) ||
                    (kind == Kind.SEGMENT && (ctLower.contains("mpegurl") || ctLower.contains("m3u8")))
                )
            val maybeDash = rangeFromZero && kind == Kind.ENTRY && (
                session.isDashHint ||
                    ctLower.contains("dash+xml") ||
                    finalUrl.substringBefore('?').endsWith(".mpd", ignoreCase = true)
                )

            val head = readAtMost(bodyStream, HEAD_PEEK_BYTES)
            if (head.isEmpty()) {
                if (!session.closed.get() && (kind == Kind.ENTRY || kind == Kind.PLAYLIST)) {
                    session.lastErrorDetail.set("Empty stream response")
                }
                sendSimple(output, 502, "Bad Gateway")
                return
            }

            if (maybePlaylist) {
                val headProbe = String(head, 0, minOf(head.size, HEAD_PEEK_BYTES), StandardCharsets.ISO_8859_1)
                if (unwrapManifestText(headProbe) != null) {
                    val maxRest = MAX_PLAYLIST_BYTES - head.size
                    val rest = readAtMost(bodyStream, maxRest + 1)
                    if (rest.size > maxRest) {
                        if (!session.closed.get() && (kind == Kind.ENTRY || kind == Kind.PLAYLIST)) {
                            session.lastErrorDetail.set("Playlist too large to proxy")
                        }
                        sendSimple(output, 502, "Bad Gateway")
                        return
                    }
                    val full = ByteArray(head.size + rest.size)
                    System.arraycopy(head, 0, full, 0, head.size)
                    System.arraycopy(rest, 0, full, head.size, rest.size)
                    val rawText = String(full, StandardCharsets.UTF_8)
                    val unwrapped = unwrapManifestText(rawText) ?: rawText
                    val parsedFinal = finalUrl.toHttpUrlOrNull()
                    val inheritedAuth = resolveInheritedAuth(upstreamUrl, parsedFinal, session.hasExplicitAuth, session.entryAuth)
                    val rewritten = rewriteM3u8(unwrapped, finalUrl, session.id, inheritedAuth, parsedFinal)
                    val outBytes = rewritten.toByteArray(StandardCharsets.UTF_8)
                    if (isStaticVodM3u8(unwrapped, finalUrl)) {
                        if (session.manifestCache.size >= MANIFEST_CACHE_MAX) {
                            session.manifestCache.clear()
                        }
                        session.manifestCache[upstreamUrl] = CachedManifest(
                            body = outBytes,
                            contentType = "application/vnd.apple.mpegurl",
                            storedAt = System.currentTimeMillis(),
                        )
                    }
                    writeHeaders(output, 200, "OK", "application/vnd.apple.mpegurl", outBytes.size.toLong(), null, null)
                    output.write(outBytes)
                    output.flush()
                    return
                }
            }

            if (maybeDash && looksLikeXml(head)) {
                writeHeaders(output, code, msg, "application/dash+xml", contentLength, acceptRanges, contentRange)
                output.write(head)
                output.flush()
                copyStream(bodyStream, output)
                output.flush()
                return
            }

            // Reject HTML error/challenge pages immediately so FFmpeg never hangs probing them.
            if ((kind == Kind.ENTRY || kind == Kind.PLAYLIST) && looksLikeHtmlPage(head)) {
                if (!session.closed.get()) {
                    session.lastErrorDetail.set("Channel returned a webpage instead of a stream")
                }
                sendSimple(output, 502, "Bad Gateway")
                return
            }

            // Relay HLS keys and init segments (Kind.GENERIC) byte-for-byte without media sniffing or prefix stripping.
            val (skipOffset, normalizedMime) = if (kind != Kind.GENERIC && (rangeFromZero || code == 200)) {
                unwrapDisguisedMedia(head, ctLower)
            } else {
                0 to null
            }
            val safeCt = normalizedMime ?: if (ctLower.startsWith("image/") && kind == Kind.SEGMENT) "video/mp2t" else ctHeader
            val adjustedLen = when {
                skipOffset > 0 && contentLength != null && contentLength >= skipOffset -> contentLength - skipOffset
                skipOffset > 0 -> null
                else -> contentLength
            }
            // Stripping prefix bytes shifts byte offsets, so downgrade 206 and omit range headers.
            val outCode = if (skipOffset > 0 && code == 206) 200 else code
            val outMsg = if (skipOffset > 0 && code == 206) "OK" else msg
            val outAcceptRanges = if (skipOffset > 0) null else acceptRanges
            val outContentRange = if (skipOffset > 0) null else contentRange
            writeHeaders(output, outCode, outMsg, safeCt, adjustedLen, outAcceptRanges, outContentRange)
            if (skipOffset < head.size) {
                output.write(head, skipOffset, head.size - skipOffset)
            }
            output.flush()
            copyStream(bodyStream, output)
            output.flush()
        } finally {
            runCatching { resp.close() }
            session.inFlight.remove(activeCall)
        }
    }

    private fun executeCall(
        session: Session,
        url: String,
        rangeHeader: String?,
        ifRangeHeader: String?,
        stripRefOrigin: Boolean,
    ): Pair<Call, Response>? {
        if (session.closed.get()) return null
        val parsed = url.toHttpUrlOrNull()
        val reqUrl = if (parsed != null && (parsed.username.isNotEmpty() || parsed.password.isNotEmpty())) {
            parsed.newBuilder().username("").password("").build().toString()
        } else {
            url
        }
        val reqBuilder = Request.Builder().url(reqUrl)
        var hasUa = false
        var hasAuth = false
        session.headers.forEach { (k, v) ->
            if (stripRefOrigin && (k.equals("Referer", true) || k.equals("Referrer", true) || k.equals("Origin", true))) {
                return@forEach
            }
            if (k.equals("Cookie", true) && session.hasExplicitCookie) {
                return@forEach
            }
            if (k.equals("User-Agent", true)) hasUa = true
            if (k.equals("Authorization", true)) hasAuth = true
            runCatching { reqBuilder.header(k, v) }
        }
        if (session.hasExplicitCookie) {
            if (parsed != null) {
                val merged = LinkedHashMap<String, String>()
                session.cookieJar.loadForRequest(parsed).forEach { merged[it.name] = it.value }
                session.explicitCookies.forEach { (name, value) -> merged[name] = value }
                val headerVal = if (merged.isNotEmpty()) {
                    merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
                } else {
                    session.explicitCookieRaw
                }
                if (!headerVal.isNullOrBlank()) {
                    runCatching { reqBuilder.header("Cookie", headerVal) }
                }
            } else {
                session.explicitCookieRaw?.takeIf { it.isNotBlank() }?.let { raw ->
                    runCatching { reqBuilder.header("Cookie", raw) }
                }
            }
        }
        if (!hasAuth && parsed != null) {
            val basicAuth = if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
                Credentials.basic(parsed.username, parsed.password, StandardCharsets.UTF_8)
            } else {
                session.entryAuth?.takeIf { sameOrigin(parsed, it) }?.headerValue
            }
            if (basicAuth != null) {
                reqBuilder.header("Authorization", basicAuth)
            }
        }
        if (!hasUa && session.userAgent.isNotBlank()) {
            runCatching { reqBuilder.header("User-Agent", session.userAgent) }
        }
        if (!rangeHeader.isNullOrBlank()) {
            runCatching { reqBuilder.header("Range", rangeHeader) }
        }
        if (!ifRangeHeader.isNullOrBlank()) {
            runCatching { reqBuilder.header("If-Range", ifRangeHeader) }
        }
        // Raw identity bytes keep Content-Length, Content-Range, and binary sniffing exact.
        reqBuilder.header("Accept-Encoding", "identity")

        val call = session.client.newCall(reqBuilder.build())
        session.inFlight.add(call)
        if (session.closed.get()) {
            session.inFlight.remove(call)
            call.cancel()
            return null
        }
        return try {
            call to call.execute()
        } catch (t: Throwable) {
            session.inFlight.remove(call)
            throw t
        }
    }

    private fun describeIoFailure(e: IOException): String = when (e) {
        is UnknownHostException -> "Host could not be resolved (DNS error)"
        is ConnectException -> "Connection refused by stream server"
        is SocketTimeoutException -> "Stream server timed out"
        is SSLException -> "TLS/SSL error connecting to stream"
        else -> "Stream connection failed"
    }

    private fun parseCookieHeader(header: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        header.split(';').forEach { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) return@forEach
            val name = part.substring(0, idx).trim()
            val value = part.substring(idx + 1).trim()
            if (name.isNotEmpty()) {
                out[name] = value
            }
        }
        return out
    }

    private fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port

    private fun sameOrigin(a: HttpUrl, b: OriginAuth): Boolean =
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port

    private fun resolveInheritedAuth(
        upstreamUrl: String,
        parsedFinal: HttpUrl?,
        hasExplicitAuth: Boolean,
        entryAuth: OriginAuth?,
    ): Pair<String, String>? {
        if (hasExplicitAuth || parsedFinal == null) return null
        val parsedUpstream = upstreamUrl.toHttpUrlOrNull()
        if (
            parsedUpstream != null &&
            (parsedUpstream.username.isNotEmpty() || parsedUpstream.password.isNotEmpty()) &&
            sameOrigin(parsedUpstream, parsedFinal)
        ) {
            return parsedUpstream.username to parsedUpstream.password
        }
        if (entryAuth != null && sameOrigin(parsedFinal, entryAuth)) {
            return entryAuth.username to entryAuth.password
        }
        return null
    }

    private fun attachSameOriginAuth(
        absUrl: String,
        inheritedAuth: Pair<String, String>?,
        inheritedOrigin: HttpUrl?,
    ): String {
        if (inheritedAuth == null || inheritedOrigin == null) return absUrl
        val parsed = absUrl.toHttpUrlOrNull() ?: return absUrl
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return absUrl
        if (!sameOrigin(parsed, inheritedOrigin)) return absUrl
        return parsed.newBuilder()
            .username(inheritedAuth.first)
            .password(inheritedAuth.second)
            .build()
            .toString()
    }

    private fun isHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        return (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) &&
            trimmed.none { it.code < 0x20 || it.code == 0x7F }
    }

    private fun entryFileName(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return when {
            path.endsWith(".m3u8") || path.endsWith(".m3u") -> "live.m3u8"
            path.endsWith(".mpd") -> "live.mpd"
            path.endsWith(".ts") -> "live.ts"
            path.endsWith(".mp4") -> "stream.mp4"
            path.endsWith(".mkv") -> "stream.mkv"
            else -> "stream"
        }
    }

    private fun encodeProxyUrl(prefix: String, sessionId: String, absUrl: String, extHint: String): String {
        val b64 = Base64.encodeToString(
            absUrl.toByteArray(StandardCharsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        return "http://127.0.0.1:$boundPort/$prefix/$sessionId/$b64$extHint"
    }

    private fun decodeTargetUrl(segment: String): String? {
        // Strip appended extension hints like ".m3u8" or ".ts" added for FFmpeg demuxer hints.
        val b64 = segment.substringBefore('.')
        return runCatching {
            val bytes = Base64.decode(b64, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            val s = String(bytes, StandardCharsets.UTF_8)
            s.takeIf { isHttpUrl(it) }
        }.getOrNull()
    }

    private fun rewriteM3u8(
        text: String,
        baseUrl: String,
        sessionId: String,
        inheritedAuth: Pair<String, String>? = null,
        inheritedOrigin: HttpUrl? = null,
    ): String {
        val baseUri = inheritedOrigin ?: baseUrl.toHttpUrlOrNull()
        val lines = text.lines()
        val out = StringBuilder(text.length + 1024)
        var nextIsVariantPlaylist = false
        for (i in lines.indices) {
            val raw = lines[i].trimEnd('\r')
            if (raw.isBlank()) {
                if (i < lines.lastIndex) out.append('\n')
                continue
            }
            if (raw.startsWith("#")) {
                if (raw.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                    nextIsVariantPlaylist = true
                }
                val isPlaylistAttrTag = raw.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                    raw.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true) ||
                    raw.startsWith("#EXT-X-RENDITION-REPORT", ignoreCase = true)
                val isKeyOrMap = raw.startsWith("#EXT-X-KEY", ignoreCase = true) ||
                    raw.startsWith("#EXT-X-SESSION-KEY", ignoreCase = true) ||
                    raw.startsWith("#EXT-X-MAP", ignoreCase = true)
                val rewrittenLine = if (raw.contains("URI=\"")) {
                    ATTR_URI_REGEX.replace(raw) { m ->
                        val abs = resolveAgainst(baseUri, m.groupValues[1])?.let {
                            attachSameOriginAuth(it, inheritedAuth, inheritedOrigin)
                        }
                        if (abs == null) {
                            m.value
                        } else if (isPlaylistAttrTag) {
                            "URI=\"${encodeProxyUrl("p", sessionId, abs, ".m3u8")}\""
                        } else if (isKeyOrMap) {
                            "URI=\"${encodeProxyUrl("k", sessionId, abs, "")}\""
                        } else {
                            "URI=\"${encodeProxyUrl("s", sessionId, abs, segmentExt(abs))}\""
                        }
                    }
                } else {
                    raw
                }
                out.append(rewrittenLine)
            } else {
                val abs = resolveAgainst(baseUri, raw.trim())?.let {
                    attachSameOriginAuth(it, inheritedAuth, inheritedOrigin)
                }
                if (abs != null) {
                    if (nextIsVariantPlaylist) {
                        out.append(encodeProxyUrl("p", sessionId, abs, ".m3u8"))
                    } else {
                        out.append(encodeProxyUrl("s", sessionId, abs, segmentExt(abs)))
                    }
                } else {
                    out.append(raw)
                }
                nextIsVariantPlaylist = false
            }
            if (i < lines.lastIndex) out.append('\n')
        }
        return out.toString()
    }

    private fun resolveAgainst(baseUri: HttpUrl?, raw: String): String? {
        if (raw.isBlank()) return null
        if (raw.startsWith("data:", true) || raw.startsWith("skd:", true)) return null
        if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) return raw
        return baseUri?.resolve(raw)?.toString()?.takeIf { isHttpUrl(it) }
    }

    private fun segmentExt(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return when {
            path.endsWith(".m4s") -> ".m4s"
            path.endsWith(".mp4") -> ".mp4"
            path.endsWith(".aac") -> ".aac"
            path.endsWith(".vtt") -> ".vtt"
            path.endsWith(".m3u8") -> ".m3u8"
            else -> ".ts"
        }
    }

    private fun isStaticVodM3u8(text: String, url: String): Boolean {
        val hasVolatileToken = url.contains("token=", true) ||
            url.contains("exp=", true) ||
            url.contains("expires=", true) ||
            url.contains("sig=", true)
        if (hasVolatileToken) return false
        return text.contains("#EXT-X-ENDLIST", ignoreCase = true) ||
            text.contains("#EXT-X-PLAYLIST-TYPE:VOD", ignoreCase = true)
    }

    internal fun unwrapManifestText(rawText: String): String? {
        if (rawText.isBlank()) return null
        val noBom = if (rawText.startsWith('\uFEFF')) rawText.substring(1) else rawText
        val probe = noBom.take(HEAD_PEEK_BYTES)
        val probeLower = probe.lowercase(Locale.ROOT)
        val htmlAt = HTML_MARKERS.mapNotNull { m -> probeLower.indexOf(m).takeIf { it >= 0 } }.minOrNull()
        val extIdx = probe.indexOf("#EXTM3U")
        if (extIdx >= 0) {
            if (htmlAt != null && htmlAt < extIdx) return null
            return noBom.substring(extIdx)
        }
        if (htmlAt != null) return null
        val trimmed = noBom.trimStart()
        return if (
            trimmed.startsWith("#EXT-X-VERSION:") ||
            trimmed.startsWith("#EXT-X-TARGETDURATION:") ||
            trimmed.startsWith("#EXT-X-STREAM-INF:") ||
            trimmed.startsWith("#EXT-X-MEDIA:")
        ) {
            "#EXTM3U\n$trimmed"
        } else {
            null
        }
    }

    private fun looksLikeHtmlPage(head: ByteArray): Boolean {
        if (head.isEmpty()) return false
        val probe = String(head, 0, minOf(head.size, 512), StandardCharsets.ISO_8859_1)
            .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            .lowercase(Locale.ROOT)
        return HTML_MARKERS.any { probe.startsWith(it) }
    }

    private fun looksLikeXml(head: ByteArray): Boolean {
        var idx = 0
        while (idx < head.size && (head[idx] == ' '.code.toByte() || head[idx] == '\t'.code.toByte() ||
                head[idx] == '\r'.code.toByte() || head[idx] == '\n'.code.toByte())
        ) {
            idx++
        }
        return idx < head.size && head[idx] == '<'.code.toByte()
    }

    internal fun unwrapDisguisedMedia(head: ByteArray, ctLower: String): Pair<Int, String?> {
        if (head.isEmpty()) return 0 to null
        val disguisedCt = ctLower.startsWith("image/") || ctLower.startsWith("text/")
        if (head[0] == TS_SYNC_BYTE && (head.size < TS_PACKET_SIZE + 1 || head[TS_PACKET_SIZE] == TS_SYNC_BYTE)) {
            return 0 to if (disguisedCt) "video/mp2t" else null
        }
        if (head.size >= 3 && head[0] == 0x49.toByte() && head[1] == 0x44.toByte() && head[2] == 0x33.toByte()) {
            return 0 to if (disguisedCt) "video/mp2t" else null
        }
        if (isMp4BoxAt(head, 0)) {
            return 0 to if (disguisedCt) "video/mp4" else null
        }
        if (head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
            head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
        ) {
            return 0 to if (disguisedCt) "video/webm" else null
        }
        val hasFakeImagePrefix = isImageSignature(head)
        if (!hasFakeImagePrefix && !disguisedCt) return 0 to null

        val tsOff = findVerifiedTsSyncOffset(head)
        if (tsOff >= 0) return tsOff to "video/mp2t"
        val limit = minOf(MAX_PREFIX_SCAN, head.size - 12)
        for (off in 1..limit) {
            if (isMp4BoxAt(head, off)) return off to "video/mp4"
        }
        return 0 to null
    }

    private fun isImageSignature(b: ByteArray): Boolean {
        if (b.size < 4) return false
        val isPng = b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()
        val isJpg = b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
        val isGif = b[0] == 0x47.toByte() && b[1] == 0x49.toByte() && b[2] == 0x46.toByte()
        val isBmp = b[0] == 0x42.toByte() && b[1] == 0x4D.toByte()
        val isWebp = b.size >= 12 &&
            b[0] == 0x52.toByte() && b[1] == 0x49.toByte() && b[2] == 0x46.toByte() && b[3] == 0x46.toByte() &&
            b[8] == 0x57.toByte() && b[9] == 0x45.toByte() && b[10] == 0x42.toByte() && b[11] == 0x50.toByte()
        return isPng || isJpg || isGif || isBmp || isWebp
    }

    private fun isMp4BoxAt(bytes: ByteArray, offset: Int): Boolean {
        if (offset < 0 || offset + 8 > bytes.size) return false
        return bytes[offset + 4] == 'f'.code.toByte() &&
            bytes[offset + 5] == 't'.code.toByte() &&
            bytes[offset + 6] == 'y'.code.toByte() &&
            bytes[offset + 7] == 'p'.code.toByte()
    }

    private fun findVerifiedTsSyncOffset(bytes: ByteArray): Int {
        val maxOff = minOf(MAX_PREFIX_SCAN, bytes.size - TS_PACKET_SIZE * 2 - 1)
        if (maxOff < 0) return -1
        for (off in 0..maxOff) {
            if (bytes[off] == TS_SYNC_BYTE &&
                bytes[off + TS_PACKET_SIZE] == TS_SYNC_BYTE &&
                bytes[off + TS_PACKET_SIZE * 2] == TS_SYNC_BYTE
            ) {
                return off
            }
        }
        return -1
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder(128)
        var count = 0
        while (count < MAX_LINE_BYTES) {
            val ch = input.read()
            if (ch == -1) return if (sb.isEmpty()) null else sb.toString()
            if (ch == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(ch.toChar())
            count++
        }
        return sb.toString()
    }

    private fun readAtMost(input: InputStream, maxBytes: Int): ByteArray {
        val initial = minOf(maxBytes, 8192)
        val out = ByteArrayOutputStream(initial)
        val buf = ByteArray(initial)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
            // Flush immediately so live keyframes are never held in the loopback socket buffer.
            output.flush()
        }
    }

    private fun writeHeaders(
        output: OutputStream,
        code: Int,
        msg: String,
        contentType: String?,
        contentLength: Long?,
        acceptRanges: String?,
        contentRange: String?,
    ) {
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(code).append(' ').append(msg).append("\r\n")
        sb.append("Connection: close\r\n")
        if (!contentType.isNullOrBlank()) {
            sb.append("Content-Type: ").append(contentType).append("\r\n")
        }
        if (contentLength != null && contentLength >= 0L) {
            sb.append("Content-Length: ").append(contentLength).append("\r\n")
        }
        if (!acceptRanges.isNullOrBlank()) {
            sb.append("Accept-Ranges: ").append(acceptRanges).append("\r\n")
        }
        if (!contentRange.isNullOrBlank()) {
            sb.append("Content-Range: ").append(contentRange).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
    }

    private fun sendSimple(output: OutputStream, code: Int, msg: String) {
        writeHeaders(output, code, msg, "text/plain", 0L, null, null)
        output.flush()
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        410 -> "Gone"
        451 -> "Unavailable For Legal Reasons"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "Status $code"
    }
}
