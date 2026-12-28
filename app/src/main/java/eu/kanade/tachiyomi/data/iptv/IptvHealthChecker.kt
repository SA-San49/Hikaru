package eu.kanade.tachiyomi.data.iptv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fast two-stage IPTV stream health & real-quality prober.
 *
 * Stage 1: Bounded concurrent HTTP GET with Range: bytes=0-16383 and a per-host circuit breaker
 *          (dead hosts short-circuit after 3 consecutive network failures so thousands of channels
 *          on a down domain finish instantaneously).
 * Stage 2: For HLS playlists (#EXTM3U), parses the real max RESOLUTION=WxH and BANDWIDTH= from
 *          variant headers so inaccurate name-based quality badges are replaced before playback.
 */
class IptvHealthChecker(baseClient: OkHttpClient) {

    private val probeClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(2500L, TimeUnit.MILLISECONDS)
        .readTimeout(3000L, TimeUnit.MILLISECONDS)
        .callTimeout(4500L, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(false)
        .connectionPool(okhttp3.ConnectionPool(32, 30, TimeUnit.SECONDS))
        .dispatcher(
            okhttp3.Dispatcher().apply {
                maxRequests = MAX_CONCURRENCY * 2
                maxRequestsPerHost = 6
            },
        )
        .build()

    suspend fun scanBatch(
        channels: List<IptvChannel>,
        existing: Map<String, IptvChannelHealth>,
        force: Boolean = false,
        onBatchUpdate: (updates: Map<String, IptvChannelHealth>, progress: IptvScanProgress) -> Unit,
    ) = coroutineScope {
        val now = System.currentTimeMillis()
        val targets = if (force) {
            channels
        } else {
            channels.filter { ch ->
                val prev = existing[ch.id] ?: return@filter true
                val age = now - prev.checkedAtMs
                when (prev.status) {
                    IptvHealthStatus.UNKNOWN -> true
                    IptvHealthStatus.OFFLINE -> age >= OFFLINE_TTL_MS
                    IptvHealthStatus.ONLINE, IptvHealthStatus.SLOW -> age >= ONLINE_TTL_MS
                }
            }
        }
        val total = targets.size
        if (total == 0) {
            onBatchUpdate(emptyMap(), IptvScanProgress(isScanning = false, scanned = 0, total = 0, onlineCount = 0, offlineCount = 0))
            return@coroutineScope
        }

        val sem = Semaphore(MAX_CONCURRENCY)
        val hostFailures = ConcurrentHashMap<String, AtomicInteger>()
        val scanned = AtomicInteger(0)
        val online = AtomicInteger(0)
        val offline = AtomicInteger(0)

        targets.chunked(FLUSH_BATCH_SIZE).forEach { chunk ->
            val chunkUpdates = ConcurrentHashMap<String, IptvChannelHealth>()
            chunk.map { ch ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val res = probeChannel(ch, existing[ch.id], hostFailures)
                        chunkUpdates[ch.id] = res
                        scanned.incrementAndGet()
                        if (res.status == IptvHealthStatus.OFFLINE) offline.incrementAndGet() else online.incrementAndGet()
                    }
                }
            }.awaitAll()
            onBatchUpdate(
                HashMap(chunkUpdates),
                IptvScanProgress(
                    isScanning = scanned.get() < total,
                    scanned = scanned.get(),
                    total = total,
                    onlineCount = online.get(),
                    offlineCount = offline.get(),
                ),
            )
        }
        onBatchUpdate(
            emptyMap(),
            IptvScanProgress(
                isScanning = false,
                scanned = total,
                total = total,
                onlineCount = online.get(),
                offlineCount = offline.get(),
            ),
        )
    }

    internal fun probeChannel(
        channel: IptvChannel,
        previous: IptvChannelHealth?,
        hostFailures: ConcurrentHashMap<String, AtomicInteger>,
    ): IptvChannelHealth {
        val now = System.currentTimeMillis()
        if (!IptvRepoUrlHelper.isAllowedStreamUrl(channel.streamUrl)) {
            return offlineResult(now, previous, 0)
        }
        val host = runCatching { URI(channel.streamUrl).host?.lowercase(Locale.US) }.getOrNull()
        if (!host.isNullOrBlank() && (hostFailures[host]?.get() ?: 0) >= HOST_FAIL_THRESHOLD) {
            return offlineResult(now, previous, 0)
        }

        val headers = Headers.Builder().apply {
            IptvRepoUrlHelper.sanitizeHeaderValue(channel.userAgent)?.let { add("User-Agent", it) }
            IptvRepoUrlHelper.sanitizeHeaderValue(channel.referrer)?.let { add("Referer", it) }
            IptvRepoUrlHelper.sanitizeHeaderValue(channel.origin)?.let { add("Origin", it) }
            add("Range", "bytes=0-16383")
        }.build()

        val req = Request.Builder()
            .url(channel.streamUrl)
            .headers(headers)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .get()
            .build()

        val startNs = System.nanoTime()
        return try {
            probeClient.newCall(req).execute().use { resp ->
                val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                if (!host.isNullOrBlank()) hostFailures[host]?.set(0)
                if (!resp.isSuccessful && resp.code != 206) {
                    return@use offlineResult(now, previous, resp.code)
                }
                val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                val bodyBytes = resp.body.byteStream().use { input ->
                    val buf = ByteArray(PROBE_READ_BYTES)
                    var totalRead = 0
                    while (totalRead < buf.size) {
                        val n = input.read(buf, totalRead, buf.size - totalRead)
                        if (n <= 0) break
                        totalRead += n
                        if (totalRead >= 1024 && !contentType.contains("mpegurl") && !channel.streamUrl.contains(".m3u", true)) break
                    }
                    buf.copyOf(totalRead)
                }
                if (bodyBytes.isEmpty()) return@use offlineResult(now, previous, resp.code)
                val prefix = String(bodyBytes, 0, bodyBytes.size.coerceAtMost(512), Charsets.UTF_8).trimStart().lowercase(Locale.US)
                if (prefix.startsWith("<!doctype") || prefix.startsWith("<html") || (contentType.contains("text/html") && !prefix.startsWith("#extm3u"))) {
                    return@use offlineResult(now, previous, resp.code)
                }

                var height = previous?.measuredHeight ?: 0
                var bitrateKbps = previous?.measuredBitrateKbps ?: 0
                var playbackVerified = previous?.isPlaybackVerified ?: false
                if (prefix.startsWith("#extm3u") || contentType.contains("mpegurl")) {
                    val manifestText = String(bodyBytes, Charsets.UTF_8)
                    val parsed = parseHlsManifestMetrics(manifestText)
                    if (!parsed.hasPlayableEntry) return@use offlineResult(now, previous, resp.code)
                    if (!playbackVerified && parsed.maxHeight > 0) height = parsed.maxHeight
                    if (!playbackVerified && parsed.maxBitrateKbps > 0) bitrateKbps = parsed.maxBitrateKbps
                }
                val status = if (latencyMs >= SLOW_THRESHOLD_MS) IptvHealthStatus.SLOW else IptvHealthStatus.ONLINE
                IptvChannelHealth(
                    status = status,
                    latencyMs = latencyMs,
                    checkedAtMs = now,
                    measuredHeight = height,
                    measuredBitrateKbps = bitrateKbps,
                    isPlaybackVerified = playbackVerified,
                    httpCode = resp.code,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            if (!host.isNullOrBlank()) hostFailures.computeIfAbsent(host) { AtomicInteger(0) }.incrementAndGet()
            offlineResult(now, previous, 0)
        } catch (_: Exception) {
            offlineResult(now, previous, 0)
        }
    }

    private fun offlineResult(now: Long, previous: IptvChannelHealth?, httpCode: Int): IptvChannelHealth =
        IptvChannelHealth(
            status = IptvHealthStatus.OFFLINE,
            latencyMs = 0,
            checkedAtMs = now,
            measuredHeight = previous?.measuredHeight ?: 0,
            measuredBitrateKbps = previous?.measuredBitrateKbps ?: 0,
            isPlaybackVerified = previous?.isPlaybackVerified ?: false,
            httpCode = httpCode,
        )

    data class HlsManifestMetrics(
        val hasPlayableEntry: Boolean,
        val maxHeight: Int,
        val maxBitrateKbps: Int,
    )

    companion object {
        private const val MAX_CONCURRENCY = 24
        private const val FLUSH_BATCH_SIZE = 96
        private const val PROBE_READ_BYTES = 16 * 1024
        private const val HOST_FAIL_THRESHOLD = 3
        private const val SLOW_THRESHOLD_MS = 1500
        const val ONLINE_TTL_MS = 6L * 60 * 60 * 1000
        const val OFFLINE_TTL_MS = 2L * 60 * 60 * 1000

        private val STREAM_INF_RES_REGEX = Regex("""RESOLUTION\s*=\s*\d+x(\d+)""", RegexOption.IGNORE_CASE)
        private val STREAM_INF_BW_REGEX = Regex("""BANDWIDTH\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)

        fun parseHlsManifestMetrics(manifest: String): HlsManifestMetrics {
            var maxH = 0
            var maxBw = 0
            var hasEntry = false
            manifest.lineSequence().forEach { raw ->
                val line = raw.trim()
                if (line.startsWith("#EXT-X-STREAM-INF", true)) {
                    hasEntry = true
                    STREAM_INF_RES_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { if (it > maxH) maxH = it }
                    STREAM_INF_BW_REGEX.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { bps ->
                        val kbps = (bps / 1000L).toInt()
                        if (kbps > maxBw) maxBw = kbps
                    }
                } else if (line.startsWith("#EXTINF", true) || (line.isNotEmpty() && !line.startsWith("#"))) {
                    hasEntry = true
                }
            }
            return HlsManifestMetrics(hasPlayableEntry = hasEntry, maxHeight = maxH, maxBitrateKbps = maxBw)
        }
    }
}
