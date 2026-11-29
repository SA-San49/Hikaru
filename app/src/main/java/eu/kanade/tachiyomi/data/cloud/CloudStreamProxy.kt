package eu.kanade.tachiyomi.data.cloud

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
 * Localhost-only (127.0.0.1) decrypting HTTP Range proxy for MEGA AES-128-CTR streams.
 * Protected with a per-stream unguessable token so other apps on the device cannot access streams.
 */
@Suppress("MagicNumber", "ReturnCount", "CyclomaticComplexMethod")
object CloudStreamProxy {

    private const val LOOPBACK_HOST = "127.0.0.1"
    private const val SOCKET_TIMEOUT_MS = 30_000
    private const val TOKEN_BYTES = 24
    private const val AES_BLOCK_SIZE = 16
    private const val BYTE_MASK = 0xFF
    private const val MAX_REGISTERED_STREAMS = 32
    private const val BITS_PER_BYTE = 8

    private data class MegaStreamEntry(
        val remoteUrl: String,
        val aesKey: ByteArray,
        val baseNonce: ByteArray,
        val totalSize: Long,
        val mimeType: String,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    @Volatile
    private var server: LocalProxyServer? = null

    private val entries = ConcurrentHashMap<String, MegaStreamEntry>()
    private val random = SecureRandom()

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

    fun registerMegaStream(
        remoteUrl: String,
        aesKey: ByteArray,
        baseNonce: ByteArray,
        totalSize: Long,
        mimeType: String = "video/mp4",
    ): String {
        val port = ensureStarted()
        if (entries.size >= MAX_REGISTERED_STREAMS) {
            val oldest = entries.entries.minByOrNull { it.value.createdAtMs }?.key
            if (oldest != null) entries.remove(oldest)
        }
        val tokenBytes = ByteArray(TOKEN_BYTES).also { random.nextBytes(it) }
        val token = Base64.encodeToString(tokenBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        entries[token] = MegaStreamEntry(
            remoteUrl = remoteUrl,
            aesKey = aesKey.copyOf(),
            baseNonce = baseNonce.copyOf(),
            totalSize = totalSize,
            mimeType = mimeType,
        )
        return "http://$LOOPBACK_HOST:$port/mega/$token"
    }

    private class LocalProxyServer : NanoHTTPD(LOOPBACK_HOST, 0) {
        private val networkHelper: NetworkHelper by lazy { Injekt.get() }

        @Suppress("ReturnCount", "CyclomaticComplexMethod")
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri.orEmpty()
            if (!uri.startsWith("/mega/")) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
            }
            val token = uri.removePrefix("/mega/").substringBefore('/')
            val entry = entries[token]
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

            val rangeHeader = session.headers["range"]
            val (start, end, isPartial) = parseRange(rangeHeader, total)
                ?: return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "").apply {
                    addHeader("Content-Range", "bytes */$total")
                }

            val reqBuilder = Request.Builder().url(entry.remoteUrl)
            if (start > 0L || end < total - 1L) {
                reqBuilder.header("Range", "bytes=$start-$end")
            }
            val upstream = try {
                networkHelper.downloadClient.newCall(reqBuilder.build()).execute()
            } catch (e: IOException) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.message ?: "Upstream error")
            }

            if (!upstream.isSuccessful) {
                upstream.close()
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Upstream ${upstream.code}")
            }
            val bodyStream = upstream.body?.byteStream()
            if (bodyStream == null) {
                upstream.close()
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Empty upstream")
            }

            val cipher = buildCtrCipher(entry.aesKey, entry.baseNonce, start)
            val skipInBlock = (start % AES_BLOCK_SIZE).toInt()
            if (skipInBlock > 0) {
                cipher.update(ByteArray(skipInBlock))
            }
            val decryptStream = MegaCtrInputStream(bodyStream, upstream, cipher)
            val contentLength = (end - start) + 1L
            val status = if (isPartial) Response.Status.PARTIAL_CONTENT else Response.Status.OK
            return newFixedLengthResponse(status, entry.mimeType, decryptStream, contentLength).apply {
                addHeader("Accept-Ranges", "bytes")
                if (isPartial) {
                    addHeader("Content-Range", "bytes $start-$end/$total")
                }
            }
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

        private fun buildCtrCipher(key: ByteArray, baseNonce: ByteArray, byteOffset: Long): Cipher {
            val blockIndex = byteOffset / AES_BLOCK_SIZE
            val iv = ByteArray(AES_BLOCK_SIZE)
            System.arraycopy(baseNonce, 0, iv, 0, minOf(baseNonce.size, AES_BLOCK_SIZE))
            // Add big-endian 64-bit block counter into lower 8 bytes of the 16-byte MEGA IV.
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
    ) : FilterInputStream(input) {
        private val oneByte = ByteArray(1)

        override fun read(): Int {
            val n = read(oneByte, 0, 1)
            return if (n < 0) -1 else oneByte[0].toInt() and BYTE_MASK
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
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
}
