package eu.kanade.tachiyomi.data.cloud

import android.net.Uri
import android.util.Base64
import fi.iki.elonen.NanoHTTPD
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Localhost-only (127.0.0.1) ultra-fast streaming proxy with:
 * - Dedicated HTTP/2 OkHttpClient (no Cloudflare/rate-limit middleware overhead, 12 concurrent reqs/host)
 * - Progressive chunk streaming (bytes delivered to MPV as soon as each 16 KB packet arrives)
 * - Separate high-priority demand pool & low-priority prefetch pool so seeks/moov reads never wait
 * - Instant pre-warming of chunk 0 (header) and last chunk (MP4 moov / MKV Cues) on registration
 * - Adaptive chunk sizing (512 KB / 1 MB / 2 MB) with ~16 MB sliding read-ahead cache
 */
@Suppress("MagicNumber", "TooManyFunctions")
object CloudStreamProxy {
    private const val LOOPBACK_HOST = "127.0.0.1"
    private const val AES_BLOCK_SIZE = 16
    private const val TOKEN_BYTES = 18
    private const val SOCKET_TIMEOUT_MS = 30_000
    private const val MAX_REGISTERED_STREAMS = 32

    private const val SMALL_FILE_THRESHOLD = 32L * 1024L * 1024L
    private const val LARGE_FILE_THRESHOLD = 256L * 1024L * 1024L
    private const val CHUNK_SIZE_SMALL = 512 * 1024 // 512 KB
    private const val CHUNK_SIZE_MEDIUM = 1024 * 1024 // 1 MB
    private const val CHUNK_SIZE_LARGE = 2 * 1024 * 1024 // 2 MB

    private const val MAX_CACHED_BYTES = 18L * 1024L * 1024L
    private const val PREFETCH_AHEAD_BYTES = 12L * 1024L * 1024L
    private const val READ_BUFFER_SIZE = 32 * 1024
    private const val CHUNK_WAIT_TIMEOUT_MS = 45_000L
    private const val MAX_FETCH_RETRIES = 3
    private const val BYTE_MASK = 0xFF
    private const val BITS_PER_BYTE = 8

    private val streamClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 12
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val demandPool = Executors.newFixedThreadPool(6) { r ->
        Thread(r, "CloudStreamDemand").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY - 1
        }
    }

    private val prefetchPool = Executors.newFixedThreadPool(6) { r ->
        Thread(r, "CloudStreamPrefetch").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    private fun chooseChunkSize(totalSize: Long): Int = when {
        totalSize <= 0L -> CHUNK_SIZE_MEDIUM
        totalSize <= SMALL_FILE_THRESHOLD -> CHUNK_SIZE_SMALL
        totalSize <= LARGE_FILE_THRESHOLD -> CHUNK_SIZE_MEDIUM
        else -> CHUNK_SIZE_LARGE
    }

    private class ProgressiveChunk(val expectedSize: Int) {
        val buffer = ByteArray(expectedSize.coerceAtLeast(1))
        private val lock = Object()

        @Volatile
        var loadedBytes: Int = 0
            private set

        @Volatile
        var finished: Boolean = false
            private set

        @Volatile
        var error: Throwable? = null
            private set

        fun append(src: ByteArray, offset: Int, count: Int) {
            if (count <= 0) return
            synchronized(lock) {
                val space = buffer.size - loadedBytes
                val toCopy = minOf(count, space)
                if (toCopy > 0) {
                    System.arraycopy(src, offset, buffer, loadedBytes, toCopy)
                    loadedBytes += toCopy
                    lock.notifyAll()
                }
            }
        }

        fun markFinished() {
            synchronized(lock) {
                finished = true
                lock.notifyAll()
            }
        }

        fun markFailed(err: Throwable) {
            synchronized(lock) {
                error = err
                finished = true
                lock.notifyAll()
            }
        }

        fun resetForRetry() {
            synchronized(lock) {
                loadedBytes = 0
                error = null
                finished = false
            }
        }

        /**
         * Blocks until at least one byte at [offsetInChunk] is available or chunk completes/fails.
         * Returns number of readable bytes starting at [offsetInChunk], or -1 on EOF.
         */
        @Suppress("ReturnCount")
        fun awaitAvailable(offsetInChunk: Int): Int {
            val deadline = System.currentTimeMillis() + CHUNK_WAIT_TIMEOUT_MS
            synchronized(lock) {
                while (loadedBytes <= offsetInChunk && !finished) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L) {
                        throw IOException("Cloud stream chunk timed out")
                    }
                    try {
                        lock.wait(minOf(remaining, 1000L))
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Stream read interrupted", ie)
                    }
                }
                error?.let { err ->
                    if (loadedBytes <= offsetInChunk) {
                        throw (err as? IOException) ?: IOException(err.message ?: "Chunk failed", err)
                    }
                }
                val avail = loadedBytes - offsetInChunk
                return if (avail > 0) avail else -1
            }
        }
    }

    private sealed class StreamEntry(
        val remoteUrl: String,
        val totalSize: Long,
        val mimeType: String,
        val chunkSize: Int = chooseChunkSize(totalSize),
        val createdAtMs: Long = System.currentTimeMillis(),
    ) {
        val chunkCache = ConcurrentHashMap<Long, ProgressiveChunk>()
        val maxCachedChunks: Int = (MAX_CACHED_BYTES / chunkSize).toInt().coerceAtLeast(8)
        val prefetchAheadChunks: Int = (PREFETCH_AHEAD_BYTES / chunkSize).toInt().coerceAtLeast(4)
        val totalChunks: Long = if (totalSize > 0L) (totalSize + chunkSize - 1L) / chunkSize else 0L

        fun pruneCache(currentChunk: Long) {
            if (chunkCache.size <= maxCachedChunks) return
            val lastChunk = (totalChunks - 1L).coerceAtLeast(0L)
            val keepMin = (currentChunk - 1L).coerceAtLeast(0L)
            val keepMax = currentChunk + prefetchAheadChunks + 2L
            val iterator = chunkCache.entries.iterator()
            while (iterator.hasNext() && chunkCache.size > maxCachedChunks) {
                val e = iterator.next()
                // Always keep chunk 0 (header) and last chunk (MP4 moov / MKV Cues) pinned in RAM
                if (e.key == 0L || e.key == lastChunk) continue
                if (e.key < keepMin || e.key > keepMax) {
                    iterator.remove()
                }
            }
        }
    }

    private class MegaStreamEntry(
        remoteUrl: String,
        val aesKey: ByteArray,
        val baseNonce: ByteArray,
        totalSize: Long,
        mimeType: String,
    ) : StreamEntry(remoteUrl, totalSize, mimeType)

    private class HttpStreamEntry(
        remoteUrl: String,
        val headers: Map<String, String>,
        totalSize: Long,
        mimeType: String,
    ) : StreamEntry(remoteUrl, totalSize, mimeType)

    private val entries = ConcurrentHashMap<String, StreamEntry>()
    private val random = SecureRandom()

    @Volatile
    private var server: LocalProxyServer? = null

    @Synchronized
    private fun ensureStarted(): Int {
        val current = server
        if (current != null && current.isAlive) return current.listeningPort
        runCatching { current?.stop() }
        val created = LocalProxyServer()
        created.start(SOCKET_TIMEOUT_MS, true)
        server = created
        return created.listeningPort
    }

    private fun nextToken(): String {
        val bytes = ByteArray(TOKEN_BYTES).also { random.nextBytes(it) }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun evictOldestIfFull() {
        if (entries.size >= MAX_REGISTERED_STREAMS) {
            entries.entries.minByOrNull { it.value.createdAtMs }?.key?.let { entries.remove(it) }
        }
    }

    private fun requireHttpsUrl(rawUrl: String): String {
        val normalized = if (rawUrl.startsWith("http://", ignoreCase = true)) {
            "https://" + rawUrl.removePrefix("http://")
        } else {
            rawUrl
        }
        require(normalized.startsWith("https://", ignoreCase = true)) {
            "Only HTTPS remote streams are permitted"
        }
        val host = Uri.parse(normalized).host.orEmpty().lowercase()
        require(host.isNotBlank() && !isPrivateOrLoopbackHost(host)) {
            "Disallowed remote stream host"
        }
        return normalized
    }

    private fun isPrivateOrLoopbackHost(host: String): Boolean {
        if (host == "localhost" || host == "::1" || host == "[::1]") return true
        if (host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.")) return true
        if (host.startsWith("169.254.") || host.startsWith("0.")) return true
        if (host.startsWith("172.")) {
            val secondOctet = host.removePrefix("172.").substringBefore('.').toIntOrNull()
            if (secondOctet != null && secondOctet in 16..31) return true
        }
        return false
    }

    fun registerMegaStream(
        remoteUrl: String,
        aesKey: ByteArray,
        baseNonce: ByteArray,
        totalSize: Long,
        mimeType: String = "video/mp4",
    ): String {
        val safeUrl = requireHttpsUrl(remoteUrl)
        val port = ensureStarted()
        evictOldestIfFull()
        val token = nextToken()
        val entry = MegaStreamEntry(
            remoteUrl = safeUrl.trimEnd('/'),
            aesKey = aesKey.copyOf(),
            baseNonce = baseNonce.copyOf(),
            totalSize = totalSize,
            mimeType = mimeType,
        )
        entries[token] = entry
        prewarmEntry(entry)
        return "http://$LOOPBACK_HOST:$port/stream/$token"
    }

    fun registerHttpStream(
        remoteUrl: String,
        headers: Map<String, String> = emptyMap(),
        totalSize: Long = 0L,
        mimeType: String = "video/mp4",
    ): String {
        val safeUrl = requireHttpsUrl(remoteUrl)
        val port = ensureStarted()
        evictOldestIfFull()
        val token = nextToken()
        val entry = HttpStreamEntry(
            remoteUrl = safeUrl,
            headers = headers.toMap(),
            totalSize = totalSize,
            mimeType = mimeType,
        )
        entries[token] = entry
        if (totalSize > 0L) {
            prewarmEntry(entry)
        }
        return "http://$LOOPBACK_HOST:$port/stream/$token"
    }

    /**
     * Pre-warms chunk 0 (container header), chunk 1, and last chunk (MP4 moov / MKV Cues)
     * in parallel immediately when Play is tapped, while MPV is initializing.
     */
    private fun prewarmEntry(entry: StreamEntry) {
        if (entry.totalChunks <= 0L) return
        scheduleChunk(entry, 0L, highPriority = true)
        val last = entry.totalChunks - 1L
        if (last > 0L) {
            scheduleChunk(entry, last, highPriority = true)
        }
        if (entry.totalChunks > 2L) {
            scheduleChunk(entry, 1L, highPriority = false)
        }
    }

    private fun scheduleChunk(
        entry: StreamEntry,
        chunkIdx: Long,
        highPriority: Boolean,
    ): ProgressiveChunk {
        val existing = entry.chunkCache[chunkIdx]
        if (existing != null && existing.error == null) {
            return existing
        }
        val chunkStart = chunkIdx * entry.chunkSize.toLong()
        val chunkEnd = minOf(entry.totalSize - 1L, chunkStart + entry.chunkSize.toLong() - 1L)
        val expectedSize = ((chunkEnd - chunkStart) + 1L).toInt().coerceAtLeast(1)
        val created = ProgressiveChunk(expectedSize)
        val prev = if (existing != null && existing.error != null) {
            entry.chunkCache.replace(chunkIdx, existing, created)
            created
        } else {
            entry.chunkCache.putIfAbsent(chunkIdx, created) ?: created
        }
        if (prev === created) {
            val pool = if (highPriority) demandPool else prefetchPool
            pool.execute {
                streamChunkIntoBuffer(entry, chunkIdx, chunkStart, chunkEnd, created)
            }
        }
        return prev
    }

    @Suppress("TooGenericExceptionCaught")
    private fun streamChunkIntoBuffer(
        entry: StreamEntry,
        chunkIdx: Long,
        start: Long,
        end: Long,
        target: ProgressiveChunk,
    ) {
        var lastErr: Throwable? = null
        repeat(MAX_FETCH_RETRIES) { attempt ->
            if (attempt > 0) {
                target.resetForRetry()
            }
            try {
                when (entry) {
                    is MegaStreamEntry -> streamMegaChunk(entry, start, end, target)
                    is HttpStreamEntry -> streamHttpChunk(entry, start, end, target)
                }
                target.markFinished()
                return
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        val finalErr = lastErr ?: IOException("Cloud chunk download failed")
        entry.chunkCache.remove(chunkIdx, target)
        target.markFailed(finalErr)
    }

    private fun streamMegaChunk(
        entry: MegaStreamEntry,
        start: Long,
        end: Long,
        target: ProgressiveChunk,
    ) {
        // Chunk sizes are multiples of 512 KB -> always 16-byte AES block aligned.
        val url = "${entry.remoteUrl}/$start-$end"
        val req = Request.Builder().url(url).get().build()
        streamClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("MEGA chunk HTTP ${resp.code}")
            }
            val bodyStream = resp.body?.byteStream() ?: throw IOException("Empty MEGA chunk")
            val cipher = buildCtrCipher(entry.aesKey, entry.baseNonce, start)
            val rawBuf = ByteArray(READ_BUFFER_SIZE)
            while (true) {
                val n = bodyStream.read(rawBuf)
                if (n < 0) break
                if (n > 0) {
                    val decrypted = cipher.update(rawBuf, 0, n)
                    if (decrypted != null && decrypted.isNotEmpty()) {
                        target.append(decrypted, 0, decrypted.size)
                    }
                }
            }
            val tail = cipher.doFinal()
            if (tail != null && tail.isNotEmpty()) {
                target.append(tail, 0, tail.size)
            }
        }
    }

    private fun streamHttpChunk(
        entry: HttpStreamEntry,
        start: Long,
        end: Long,
        target: ProgressiveChunk,
    ) {
        val reqBuilder = Request.Builder()
            .url(entry.remoteUrl)
            .header("Range", "bytes=$start-$end")
            .get()
        entry.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        streamClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Cloud chunk HTTP ${resp.code}")
            }
            val bodyStream = resp.body?.byteStream() ?: throw IOException("Empty cloud chunk")
            val buf = ByteArray(READ_BUFFER_SIZE)
            while (true) {
                val n = bodyStream.read(buf)
                if (n < 0) break
                if (n > 0) {
                    target.append(buf, 0, n)
                }
            }
        }
    }

    private fun buildCtrCipher(key: ByteArray, baseNonce: ByteArray, alignedByteOffset: Long): Cipher {
        val blockIndex = alignedByteOffset / AES_BLOCK_SIZE
        val iv = ByteArray(AES_BLOCK_SIZE)
        System.arraycopy(baseNonce, 0, iv, 0, minOf(baseNonce.size, AES_BLOCK_SIZE))
        var carry = blockIndex
        for (i in AES_BLOCK_SIZE - 1 downTo AES_BLOCK_SIZE / 2) {
            val sum = (iv[i].toInt() and BYTE_MASK).toLong() + (carry and BYTE_MASK.toLong())
            iv[i] = (sum and BYTE_MASK.toLong()).toByte()
            carry = (carry ushr BITS_PER_BYTE) + (sum ushr BITS_PER_BYTE)
        }
        return Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }
    }

    private class LocalProxyServer : NanoHTTPD(LOOPBACK_HOST, 0) {
        @Suppress("ReturnCount")
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri.orEmpty()
            val token = when {
                uri.startsWith("/stream/") -> uri.removePrefix("/stream/").substringBefore('/')
                uri.startsWith("/mega/") -> uri.removePrefix("/mega/").substringBefore('/')
                uri.startsWith("/http/") -> uri.removePrefix("/http/").substringBefore('/')
                else -> return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
            }
            val entry = entries[token]
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Expired stream")

            if (entry is HttpStreamEntry && entry.totalSize <= 0L) {
                return servePassthroughHttp(session, entry)
            }

            val total = entry.totalSize
            if (total <= 0L) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Unknown size")
            }
            if (session.method == Method.HEAD) {
                return newFixedLengthResponse(Response.Status.OK, entry.mimeType, "").apply {
                    addHeader("Accept-Ranges", "bytes")
                    addHeader("Content-Length", total.toString())
                }
            }
            val (start, end, isPartial) = parseRange(session.headers["range"], total)
                ?: return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "").apply {
                    addHeader("Content-Range", "bytes */$total")
                }

            val contentLength = (end - start) + 1L
            val stream = BufferedChunkInputStream(
                entry = entry,
                startOffset = start,
                endOffset = end,
            )
            val status = if (isPartial) Response.Status.PARTIAL_CONTENT else Response.Status.OK
            return newFixedLengthResponse(status, entry.mimeType, stream, contentLength).apply {
                addHeader("Accept-Ranges", "bytes")
                if (isPartial) {
                    addHeader("Content-Range", "bytes $start-$end/$total")
                }
            }
        }

        @Suppress("ReturnCount")
        private fun servePassthroughHttp(session: IHTTPSession, entry: HttpStreamEntry): Response {
            val reqBuilder = Request.Builder().url(entry.remoteUrl).get()
            entry.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            session.headers["range"]?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("Range", it) }
            val upstream = try {
                streamClient.newCall(reqBuilder.build()).execute()
            } catch (e: IOException) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.message ?: "Error")
            }
            val body = upstream.body
            if (!upstream.isSuccessful || body == null) {
                val code = upstream.code
                upstream.close()
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "HTTP $code")
            }
            val contentType = upstream.header("Content-Type")?.takeIf { it.isNotBlank() } ?: entry.mimeType
            val len = body.contentLength()
            val status = if (upstream.code == 206) Response.Status.PARTIAL_CONTENT else Response.Status.OK
            val closing = object : InputStream() {
                private val inner = body.byteStream()
                override fun read(): Int = inner.read()
                override fun read(b: ByteArray, off: Int, l: Int): Int = inner.read(b, off, l)
                override fun close() {
                    runCatching { inner.close() }
                    runCatching { upstream.close() }
                }
            }
            val response = if (len >= 0L) {
                newFixedLengthResponse(status, contentType, closing, len)
            } else {
                newChunkedResponse(status, contentType, closing)
            }
            response.addHeader("Accept-Ranges", "bytes")
            upstream.header("Content-Range")?.let { response.addHeader("Content-Range", it) }
            return response
        }

        private fun parseRange(header: String?, total: Long): Triple<Long, Long, Boolean>? {
            if (header.isNullOrBlank() || !header.startsWith("bytes=")) {
                return Triple(0L, total - 1L, false)
            }
            val spec = header.removePrefix("bytes=").substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val startStr = spec.substring(0, dash).trim()
            val endStr = spec.substring(dash + 1).trim()
            val start = if (startStr.isEmpty()) {
                val suffix = endStr.toLongOrNull() ?: return null
                (total - suffix).coerceAtLeast(0L)
            } else {
                startStr.toLongOrNull() ?: return null
            }
            val end = if (endStr.isEmpty() || startStr.isEmpty()) {
                total - 1L
            } else {
                (endStr.toLongOrNull() ?: return null).coerceAtMost(total - 1L)
            }
            if (start < 0L || start > end || start >= total) return null
            return Triple(start, end, true)
        }
    }

    private class BufferedChunkInputStream(
        private val entry: StreamEntry,
        startOffset: Long,
        private val endOffset: Long,
    ) : InputStream() {
        private var pos = startOffset
        private val single = ByteArray(1)
        private var lastScheduledPrefetchChunk = -1L

        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n < 0) -1 else single[0].toInt() and BYTE_MASK
        }

        @Suppress("ReturnCount")
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos > endOffset || len <= 0) return -1
            val chunkSize = entry.chunkSize.toLong()
            val chunkIdx = pos / chunkSize
            val offsetInChunk = (pos % chunkSize).toInt()

            val primary = scheduleChunk(entry, chunkIdx, highPriority = true)

            if (chunkIdx != lastScheduledPrefetchChunk) {
                lastScheduledPrefetchChunk = chunkIdx
                entry.pruneCache(chunkIdx)
                // Only prefetch ahead when reading forward (not tiny tail probe requests)
                val remainingTotal = endOffset - pos + 1L
                if (remainingTotal > chunkSize / 2L) {
                    val maxAhead = minOf(entry.totalChunks - 1L, chunkIdx + entry.prefetchAheadChunks)
                    for (ahead in (chunkIdx + 1L)..maxAhead) {
                        scheduleChunk(entry, ahead, highPriority = false)
                    }
                }
            }

            val available = primary.awaitAvailable(offsetInChunk)
            if (available <= 0) return -1
            val remainingInRange = (endOffset - pos + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val toCopy = minOf(len, remainingInRange, available)
            if (toCopy <= 0) return -1
            System.arraycopy(primary.buffer, offsetInChunk, b, off, toCopy)
            pos += toCopy
            return toCopy
        }
    }
}
