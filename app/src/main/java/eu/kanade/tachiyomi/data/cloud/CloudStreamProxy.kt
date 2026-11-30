package eu.kanade.tachiyomi.data.cloud

import android.net.Uri
import android.util.Base64
import eu.kanade.tachiyomi.network.NetworkHelper
import fi.iki.elonen.NanoHTTPD
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Localhost-only (127.0.0.1) high-speed streaming proxy with adaptive 15 MB sliding read-ahead
 * chunk buffering (concurrent background chunk prefetching) for fast video startup and smooth
 * seeking across Google Drive, Dropbox, MEGA (AES-CTR path-range), OneDrive, and pCloud.
 */
@Suppress("MagicNumber")
object CloudStreamProxy {
    private const val LOOPBACK_HOST = "127.0.0.1"
    private const val AES_BLOCK_SIZE = 16
    private const val TOKEN_BYTES = 18
    private const val SOCKET_TIMEOUT_MS = 30_000
    private const val MAX_REGISTERED_STREAMS = 32
    private const val CHUNK_SIZE_BYTES = 1024 * 1024 // 1 MB per chunk
    private const val MAX_CACHED_CHUNKS = 15 // 15 MB sliding read-ahead window
    private const val PREFETCH_AHEAD_CHUNKS = 4 // Keep 4 MB actively prefetched ahead in parallel
    private const val CHUNK_FETCH_TIMEOUT_SECS = 45L
    private const val MAX_FETCH_RETRIES = 2
    private const val BYTE_MASK = 0xFF
    private const val BITS_PER_BYTE = 8

    private val prefetchPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "CloudStreamPrefetch").apply { isDaemon = true }
    }

    private sealed class StreamEntry(
        val remoteUrl: String,
        val totalSize: Long,
        val mimeType: String,
        val createdAtMs: Long = System.currentTimeMillis(),
    ) {
        val chunkCache = ConcurrentHashMap<Long, CompletableFuture<ByteArray>>()

        fun pruneCache(currentChunk: Long) {
            if (chunkCache.size <= MAX_CACHED_CHUNKS) return
            val keepMin = (currentChunk - 2L).coerceAtLeast(0L)
            val keepMax = currentChunk + MAX_CACHED_CHUNKS
            val iterator = chunkCache.entries.iterator()
            while (iterator.hasNext() && chunkCache.size > MAX_CACHED_CHUNKS) {
                val e = iterator.next()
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
        entries[token] = MegaStreamEntry(
            remoteUrl = safeUrl.trimEnd('/'),
            aesKey = aesKey.copyOf(),
            baseNonce = baseNonce.copyOf(),
            totalSize = totalSize,
            mimeType = mimeType,
        )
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
        entries[token] = HttpStreamEntry(
            remoteUrl = safeUrl,
            headers = headers.toMap(),
            totalSize = totalSize,
            mimeType = mimeType,
        )
        return "http://$LOOPBACK_HOST:$port/stream/$token"
    }

    private class LocalProxyServer : NanoHTTPD(LOOPBACK_HOST, 0) {
        private val networkHelper: NetworkHelper by lazy { Injekt.get() }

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

            // If totalSize is unknown for an HTTP entry, stream directly with passthrough headers.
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
                fetcher = ::getOrScheduleChunk,
            )
            val status = if (isPartial) Response.Status.PARTIAL_CONTENT else Response.Status.OK
            return newFixedLengthResponse(status, entry.mimeType, stream, contentLength).apply {
                addHeader("Accept-Ranges", "bytes")
                if (isPartial) {
                    addHeader("Content-Range", "bytes $start-$end/$total")
                }
            }
        }

        private fun getOrScheduleChunk(entry: StreamEntry, chunkIdx: Long): CompletableFuture<ByteArray> {
            val totalChunks = (entry.totalSize + CHUNK_SIZE_BYTES - 1L) / CHUNK_SIZE_BYTES
            entry.pruneCache(chunkIdx)
            val primary = scheduleSingleChunk(entry, chunkIdx)
            // Kick off parallel read-ahead chunks up to 4 MB ahead so MPV never stalls.
            val maxAhead = minOf(totalChunks - 1L, chunkIdx + PREFETCH_AHEAD_CHUNKS)
            for (ahead in (chunkIdx + 1L)..maxAhead) {
                scheduleSingleChunk(entry, ahead)
            }
            return primary
        }

        private fun scheduleSingleChunk(entry: StreamEntry, chunkIdx: Long): CompletableFuture<ByteArray> {
            return entry.chunkCache.computeIfAbsent(chunkIdx) {
                val future = CompletableFuture<ByteArray>()
                prefetchPool.execute {
                    try {
                        val data = fetchChunkSync(entry, chunkIdx)
                        future.complete(data)
                    } catch (e: Exception) {
                        entry.chunkCache.remove(chunkIdx, future)
                        future.completeExceptionally(e)
                    }
                }
                future
            }
        }

        private fun fetchChunkSync(entry: StreamEntry, chunkIdx: Long): ByteArray {
            val chunkStart = chunkIdx * CHUNK_SIZE_BYTES
            val chunkEnd = minOf(entry.totalSize - 1L, chunkStart + CHUNK_SIZE_BYTES - 1L)
            return when (entry) {
                is MegaStreamEntry -> fetchMegaChunk(entry, chunkStart, chunkEnd)
                is HttpStreamEntry -> fetchHttpChunk(entry, chunkStart, chunkEnd)
            }
        }

        private fun fetchMegaChunk(entry: MegaStreamEntry, start: Long, end: Long): ByteArray {
            // Chunk starts are always multiples of 1 MB -> always 16-byte AES aligned.
            val url = "${entry.remoteUrl}/$start-$end"
            var lastErr: IOException? = null
            repeat(MAX_FETCH_RETRIES) {
                try {
                    val req = Request.Builder().url(url).get().build()
                    networkHelper.downloadClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            lastErr = IOException("MEGA chunk HTTP ${resp.code}")
                            return@use
                        }
                        val encrypted = resp.body?.bytes() ?: throw IOException("Empty MEGA chunk")
                        val cipher = buildCtrCipher(entry.aesKey, entry.baseNonce, start)
                        return cipher.doFinal(encrypted)
                    }
                } catch (e: IOException) {
                    lastErr = e
                }
            }
            throw lastErr ?: IOException("MEGA chunk download failed")
        }

        private fun fetchHttpChunk(entry: HttpStreamEntry, start: Long, end: Long): ByteArray {
            var lastErr: IOException? = null
            repeat(MAX_FETCH_RETRIES) {
                try {
                    val reqBuilder = Request.Builder()
                        .url(entry.remoteUrl)
                        .header("Range", "bytes=$start-$end")
                        .get()
                    entry.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                    networkHelper.downloadClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            lastErr = IOException("Cloud chunk HTTP ${resp.code}")
                            return@use
                        }
                        return resp.body?.bytes() ?: throw IOException("Empty cloud chunk")
                    }
                } catch (e: IOException) {
                    lastErr = e
                }
            }
            throw lastErr ?: IOException("Cloud chunk download failed")
        }

        @Suppress("ReturnCount")
        private fun servePassthroughHttp(session: IHTTPSession, entry: HttpStreamEntry): Response {
            val reqBuilder = Request.Builder().url(entry.remoteUrl).get()
            entry.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            session.headers["range"]?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("Range", it) }
            val upstream = try {
                networkHelper.downloadClient.newCall(reqBuilder.build()).execute()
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
    }

    private class BufferedChunkInputStream(
        private val entry: StreamEntry,
        startOffset: Long,
        private val endOffset: Long,
        private val fetcher: (StreamEntry, Long) -> CompletableFuture<ByteArray>,
    ) : InputStream() {
        private var pos = startOffset
        private val single = ByteArray(1)

        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n < 0) -1 else single[0].toInt() and BYTE_MASK
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos > endOffset || len <= 0) return -1
            val chunkIdx = pos / CHUNK_SIZE_BYTES
            val offsetInChunk = (pos % CHUNK_SIZE_BYTES).toInt()
            val chunkBytes = try {
                fetcher(entry, chunkIdx).get(CHUNK_FETCH_TIMEOUT_SECS, TimeUnit.SECONDS)
            } catch (e: Exception) {
                throw IOException(e.message ?: "Chunk read timed out", e)
            }
            if (offsetInChunk >= chunkBytes.size) return -1
            val remainingInRange = (endOffset - pos + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val availableInChunk = chunkBytes.size - offsetInChunk
            val toCopy = minOf(len, remainingInRange, availableInChunk)
            if (toCopy <= 0) return -1
            System.arraycopy(chunkBytes, offsetInChunk, b, off, toCopy)
            pos += toCopy
            return toCopy
        }
    }
}
