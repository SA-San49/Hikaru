package eu.kanade.tachiyomi.data.cloud

import android.net.Uri
import android.util.Base64
import eu.kanade.tachiyomi.network.NetworkHelper
import fi.iki.elonen.NanoHTTPD
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Localhost-only (127.0.0.1) streaming proxy for MPV and downloads:
 * - /mega/<token>: Fetches MEGA storage CDN chunks using MEGA's path-range syntax
 *   (<downloadUrl>/<start>-<end>, matching t3rm1n4l/go-mega) and decrypts AES-128-CTR on the fly.
 * - /http/<token>: Proxies HTTPS cloud streams that require Authorization / Cookie / custom
 *   headers (Google Drive, TeraBox, Dropbox fallback) with full HTTP Range seeking.
 */
object CloudStreamProxy {
    private const val LOOPBACK_HOST = "127.0.0.1"
    private const val AES_BLOCK_SIZE = 16
    private const val TOKEN_BYTES = 18
    private const val SOCKET_TIMEOUT_MS = 30_000
    private const val MAX_REGISTERED_STREAMS = 32
    private const val BYTE_MASK = 0xFF
    private const val BITS_PER_BYTE = 8
    private const val HTTP_OK = 200
    private const val HTTP_PARTIAL = 206
    private const val HTTP_SERVER_ERR = 500
    private const val MAX_MEGA_RETRIES = 2

    private data class MegaStreamEntry(
        val remoteUrl: String,
        val aesKey: ByteArray,
        val baseNonce: ByteArray,
        val totalSize: Long,
        val mimeType: String,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private data class HttpStreamEntry(
        val remoteUrl: String,
        val headers: Map<String, String>,
        val totalSize: Long,
        val mimeType: String,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private val megaEntries = ConcurrentHashMap<String, MegaStreamEntry>()
    private val httpEntries = ConcurrentHashMap<String, HttpStreamEntry>()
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
        if (megaEntries.size >= MAX_REGISTERED_STREAMS) {
            megaEntries.entries.minByOrNull { it.value.createdAtMs }?.key?.let { megaEntries.remove(it) }
        }
        val token = nextToken()
        megaEntries[token] = MegaStreamEntry(
            remoteUrl = safeUrl.trimEnd('/'),
            aesKey = aesKey.copyOf(),
            baseNonce = baseNonce.copyOf(),
            totalSize = totalSize,
            mimeType = mimeType,
        )
        return "http://$LOOPBACK_HOST:$port/mega/$token"
    }

    fun registerHttpStream(
        remoteUrl: String,
        headers: Map<String, String>,
        totalSize: Long = 0L,
        mimeType: String = "video/mp4",
    ): String {
        val safeUrl = requireHttpsUrl(remoteUrl)
        val port = ensureStarted()
        if (httpEntries.size >= MAX_REGISTERED_STREAMS) {
            httpEntries.entries.minByOrNull { it.value.createdAtMs }?.key?.let { httpEntries.remove(it) }
        }
        val token = nextToken()
        httpEntries[token] = HttpStreamEntry(
            remoteUrl = safeUrl,
            headers = headers.toMap(),
            totalSize = totalSize,
            mimeType = mimeType,
        )
        return "http://$LOOPBACK_HOST:$port/http/$token"
    }

    private class LocalProxyServer : NanoHTTPD(LOOPBACK_HOST, 0) {
        private val networkHelper: NetworkHelper by lazy { Injekt.get() }

        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri.orEmpty()
            return when {
                uri.startsWith("/mega/") -> serveMega(session, uri.removePrefix("/mega/").substringBefore('/'))
                uri.startsWith("/http/") -> serveHttp(session, uri.removePrefix("/http/").substringBefore('/'))
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
            }
        }

        @Suppress("ReturnCount", "CyclomaticComplexMethod")
        private fun serveMega(session: IHTTPSession, token: String): Response {
            val entry = megaEntries[token]
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Expired stream")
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

            // MEGA storage nodes use path-based byte ranges (<g>/<start>-<end>) and return HTTP 200.
            // Align to 16-byte AES block boundary when seeking to an unaligned offset.
            val skipInBlock = (start % AES_BLOCK_SIZE).toInt()
            val alignedStart = start - skipInBlock
            val megaChunkUrl = "${entry.remoteUrl}/$alignedStart-$end"
            val upstream = executeMegaRequest(megaChunkUrl)
                ?: return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "MEGA upstream error")

            val bodyStream = upstream.body?.byteStream()
            if (!upstream.isSuccessful || bodyStream == null) {
                val code = upstream.code
                upstream.close()
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "MEGA HTTP $code")
            }

            val cipher = buildCtrCipher(entry.aesKey, entry.baseNonce, alignedStart)
            val decryptStream = MegaCtrInputStream(bodyStream, upstream, cipher, skipInBlock)
            val contentLength = (end - start) + 1L
            val status = if (isPartial) Response.Status.PARTIAL_CONTENT else Response.Status.OK
            return newFixedLengthResponse(status, entry.mimeType, decryptStream, contentLength).apply {
                addHeader("Accept-Ranges", "bytes")
                if (isPartial) {
                    addHeader("Content-Range", "bytes $start-$end/$total")
                }
            }
        }

        private fun executeMegaRequest(url: String): okhttp3.Response? {
            repeat(MAX_MEGA_RETRIES) { attempt ->
                try {
                    val req = Request.Builder().url(url).get().build()
                    val resp = networkHelper.downloadClient.newCall(req).execute()
                    if (resp.isSuccessful || resp.code < HTTP_SERVER_ERR || attempt == MAX_MEGA_RETRIES - 1) {
                        return resp
                    }
                    resp.close()
                } catch (_: IOException) {
                    if (attempt == MAX_MEGA_RETRIES - 1) return null
                }
            }
            return null
        }

        @Suppress("ReturnCount", "CyclomaticComplexMethod")
        private fun serveHttp(session: IHTTPSession, token: String): Response {
            val entry = httpEntries[token]
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Expired stream")
            if (session.method == Method.HEAD && entry.totalSize > 0L) {
                return newFixedLengthResponse(Response.Status.OK, entry.mimeType, "").apply {
                    addHeader("Accept-Ranges", "bytes")
                    addHeader("Content-Length", entry.totalSize.toString())
                }
            }

            val reqBuilder = Request.Builder().url(entry.remoteUrl).get()
            entry.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            val incomingRange = session.headers["range"]
            if (!incomingRange.isNullOrBlank()) {
                reqBuilder.header("Range", incomingRange)
            }

            val upstream = try {
                networkHelper.downloadClient.newCall(reqBuilder.build()).execute()
            } catch (e: IOException) {
                return newFixedLengthResponse(
                    Response.Status.INTERNAL_ERROR,
                    MIME_PLAINTEXT,
                    e.message ?: "Upstream error",
                )
            }
            val body = upstream.body
            if (!upstream.isSuccessful || body == null) {
                val code = upstream.code
                upstream.close()
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Upstream HTTP $code")
            }

            val contentType = upstream.header("Content-Type")?.takeIf { it.isNotBlank() } ?: entry.mimeType
            val contentLength = body.contentLength()
            val status = when (upstream.code) {
                HTTP_PARTIAL -> Response.Status.PARTIAL_CONTENT
                HTTP_OK -> Response.Status.OK
                else -> Response.Status.OK
            }
            val closingStream = ResponseClosingInputStream(body.byteStream(), upstream)
            val response = if (contentLength >= 0L) {
                newFixedLengthResponse(status, contentType, closingStream, contentLength)
            } else {
                newChunkedResponse(status, contentType, closingStream)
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
            // MEGA AES-CTR places the 64-bit big-endian block counter in bytes 8..15.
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

    private class MegaCtrInputStream(
        input: InputStream,
        private val response: okhttp3.Response,
        private val cipher: Cipher,
        private var bytesToDiscard: Int,
    ) : FilterInputStream(input) {
        private val oneByte = ByteArray(1)

        private fun discardLeadingBytesIfNeeded() {
            if (bytesToDiscard <= 0) return
            val tmp = ByteArray(bytesToDiscard)
            var remaining = bytesToDiscard
            while (remaining > 0) {
                val n = super.read(tmp, 0, remaining)
                if (n <= 0) break
                cipher.update(tmp, 0, n)
                remaining -= n
            }
            bytesToDiscard = 0
        }

        override fun read(): Int {
            val n = read(oneByte, 0, 1)
            return if (n < 0) -1 else oneByte[0].toInt() and BYTE_MASK
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            discardLeadingBytesIfNeeded()
            val n = super.read(b, off, len)
            if (n <= 0) return n
            val dec = cipher.update(b, off, n) ?: return n
            System.arraycopy(dec, 0, b, off, dec.size)
            return dec.size
        }

        override fun close() {
            runCatching { super.close() }
            runCatching { response.close() }
        }
    }

    private class ResponseClosingInputStream(
        input: InputStream,
        private val response: okhttp3.Response,
    ) : FilterInputStream(input) {
        override fun close() {
            runCatching { super.close() }
            runCatching { response.close() }
        }
    }
}
