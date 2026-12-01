package eu.kanade.tachiyomi.data.cloud

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Direct MEGA JSON API client implementing MEGA v1 & v2 login (with 2FA/MFA support),
 * exact go-mega RSA session ID decryption (no leading-zero shift), X-Hashcash proof-of-work
 * solver for HTTP 402 challenges, personal & shared node tree decryption, storage quota lookup,
 * and fast buffered HTTPS streaming via CloudStreamProxy.
 *
 * Protocol verified against github.com/t3rm1n4l/go-mega and github.com/rclone/rclone/backend/mega.
 */
@Suppress("TooManyFunctions", "MagicNumber")
object MegaApiClient {
    private const val API_ENDPOINT = "https://g.api.mega.co.nz/cs"
    private const val JSON_MIME = "application/json"
    private const val PBKDF2_ITERATIONS = 100_000
    private const val PBKDF2_KEY_BITS = 256
    private const val AES_KEY_SIZE = 16
    private const val FILE_KEY_SIZE = 32
    private const val SID_BYTES = 43
    private const val NODE_TYPE_FILE = 0
    private const val NODE_TYPE_FOLDER = 1
    private const val NODE_TYPE_ROOT = 2
    private const val NODE_TYPE_INBOX = 3
    private const val NODE_TYPE_TRASH = 4
    private const val ERR_EAGAIN = -3
    private const val ERR_MFA_REQUIRED = -26
    private const val ERR_INVALID_ARGS = -2
    private const val ERR_EACCESS = -11
    private const val ERR_ENOENT = -9
    private const val ERR_ESID = -15
    private const val ERR_EOVERQUOTA = -17
    private const val ERR_EBLOCKED = -16
    private const val MAX_API_RETRIES = 4
    private const val HASHCASH_REPLICATIONS = 262_144
    private const val HASHCASH_SLOT_SIZE = 48
    private const val HASHCASH_MAX_MILLIS = 15_000L

    private val seqNo = AtomicInteger(SecureRandom().nextInt(1_000_000) + 1)
    private val jsonMediaType = JSON_MIME.toMediaType()

    // Clean dedicated OkHttp client with no stray browser cookies or Cloudflare interceptors
    // that can trigger HTTP 403 rejections from g.api.mega.co.nz.
    private val megaHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    data class MegaTree(
        val rootId: String,
        val byParent: Map<String, List<CloudEntry>>,
    )

    suspend fun login(
        email: String,
        password: String,
        mfaCode: String = "",
    ): Result<CloudSession> = withContext(Dispatchers.IO) {
        runCatching {
            val normalizedEmail = email.trim().lowercase()
            require(normalizedEmail.isNotBlank() && password.isNotEmpty()) {
                "Enter your MEGA email and password"
            }
            val preResp = callApi(JSONArray().put(JSONObject().put("a", "us0").put("user", normalizedEmail)))
            val preFirst = preResp.get(0)
            if (preFirst is Number) {
                throw IOException(megaErrorMessage(preFirst.toInt()))
            }
            val preObj = preFirst as JSONObject
            val version = preObj.optInt("v", 1)
            val authPayload = JSONObject()
                .put("a", "us")
                .put("user", normalizedEmail)
            if (mfaCode.trim().isNotBlank()) {
                authPayload.put("mfa", mfaCode.trim())
            }
            val passwordAesKey: ByteArray
            if (version == 2) {
                val saltB64 = preObj.optString("s")
                require(saltB64.isNotBlank()) { "MEGA v2 prelogin missing salt" }
                val salt = b64UrlDecode(saltB64)
                val derived = pbkdf2HmacSha512(password, salt)
                passwordAesKey = derived.copyOfRange(0, AES_KEY_SIZE)
                val userHash = b64UrlEncode(derived.copyOfRange(AES_KEY_SIZE, FILE_KEY_SIZE))
                val sessionKey = ByteArray(AES_KEY_SIZE).also { SecureRandom().nextBytes(it) }
                authPayload.put("uh", userHash)
                authPayload.put("sek", b64UrlEncode(sessionKey))
            } else {
                passwordAesKey = prepareV1Key(password)
                authPayload.put("uh", stringHashV1(normalizedEmail, passwordAesKey))
            }

            val loginArr = callApi(JSONArray().put(authPayload))
            val first = loginArr.get(0)
            if (first is Number) {
                throw IOException(megaErrorMessage(first.toInt()))
            }
            val loginObj = first as JSONObject
            val encMasterKey = b64UrlDecode(loginObj.getString("k"))
            val masterKey = aesEcbDecrypt(encMasterKey, passwordAesKey)
            val privk = b64UrlDecode(loginObj.getString("privk"))
            val csid = b64UrlDecode(loginObj.getString("csid"))
            val sidBytes = decryptSid(privk, csid, masterKey)
            val sid = b64UrlEncode(sidBytes)
            val userHandle = loginObj.optString("u")

            val baseSession = CloudSession(
                provider = CloudProvider.MEGA,
                accessToken = sid,
                accountLabel = normalizedEmail,
                apiHost = userHandle,
                extraSecret = b64UrlEncode(masterKey),
                authVariant = "v$version",
            )
            val quota = runCatching { fetchQuota(baseSession) }.getOrNull()
            if (quota != null && quota.hasValidQuota) {
                baseSession.copy(
                    quotaUsedBytes = quota.usedBytes,
                    quotaTotalBytes = quota.totalBytes,
                )
            } else {
                baseSession
            }
        }
    }

    suspend fun fetchQuota(session: CloudSession): CloudQuota = withContext(Dispatchers.IO) {
        val resp = callApi(
            JSONArray().put(
                JSONObject()
                    .put("a", "uq")
                    .put("xfer", 1)
                    .put("strg", 1),
            ),
            sid = session.accessToken,
        )
        val first = resp.opt(0)
        if (first !is JSONObject) return@withContext CloudQuota()
        CloudQuota(
            usedBytes = first.optLong("cstrg", -1L),
            totalBytes = first.optLong("mstrg", -1L),
        )
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    suspend fun loadTree(session: CloudSession): Result<MegaTree> = withContext(Dispatchers.IO) {
        runCatching {
            val masterKey = b64UrlDecode(session.extraSecret)
            require(masterKey.size == AES_KEY_SIZE) { "MEGA session key missing; please sign in again" }
            val resp = callApi(
                JSONArray().put(JSONObject().put("a", "f").put("c", 1).put("r", 1)),
                sid = session.accessToken,
            )
            val first = resp.get(0)
            if (first is Number) {
                throw IOException(megaErrorMessage(first.toInt()))
            }
            val rootObj = first as JSONObject
            val nodes = rootObj.optJSONArray("f") ?: JSONArray()
            val shareKeys = HashMap<String, ByteArray>()
            val okArray = rootObj.optJSONArray("ok")
            if (okArray != null) {
                for (i in 0 until okArray.length()) {
                    val ok = okArray.optJSONObject(i) ?: continue
                    val handle = ok.optString("h")
                    val encSk = ok.optString("k")
                    if (handle.isNotBlank() && encSk.isNotBlank()) {
                        runCatching {
                            val dec = aesEcbDecrypt(b64UrlDecode(encSk), masterKey)
                            if (dec.size == AES_KEY_SIZE) shareKeys[handle] = dec
                        }
                    }
                }
            }

            var rootId = ""
            var inboxId = ""
            var trashId = ""
            val allHandles = HashSet<String>(nodes.length())
            val byParent = HashMap<String, MutableList<CloudEntry>>()

            // First pass: collect special container handles & shared folder keys.
            for (i in 0 until nodes.length()) {
                val n = nodes.optJSONObject(i) ?: continue
                val handle = n.optString("h")
                if (handle.isNotBlank()) allHandles += handle
                when (n.optInt("t", -1)) {
                    NODE_TYPE_ROOT -> rootId = handle
                    NODE_TYPE_INBOX -> inboxId = handle
                    NODE_TYPE_TRASH -> trashId = handle
                }
                val sKey = n.optString("sk")
                if (sKey.isNotBlank() && handle.isNotBlank()) {
                    runCatching {
                        val dec = aesEcbDecrypt(b64UrlDecode(sKey), masterKey)
                        if (dec.size == AES_KEY_SIZE) shareKeys[handle] = dec
                    }
                }
            }

            // Second pass: decrypt personal & shared files/folders (excluding Trash).
            for (i in 0 until nodes.length()) {
                val n = nodes.optJSONObject(i) ?: continue
                val type = n.optInt("t", -1)
                if (type != NODE_TYPE_FILE && type != NODE_TYPE_FOLDER) continue
                val handle = n.optString("h")
                val rawParent = n.optString("p")
                if (trashId.isNotBlank() && rawParent == trashId) continue
                val keyField = n.optString("k")
                val nodeOwner = n.optString("u")
                val decryptedNodeKey = decryptNodeKey(
                    keyField = keyField,
                    nodeOwner = nodeOwner,
                    myHandle = session.apiHost,
                    masterKey = masterKey,
                    shareKeys = shareKeys,
                    expectedSize = if (type == NODE_TYPE_FILE) FILE_KEY_SIZE else AES_KEY_SIZE,
                ) ?: continue

                val fileKey: ByteArray
                val nonce: ByteArray
                if (type == NODE_TYPE_FILE && decryptedNodeKey.size >= FILE_KEY_SIZE) {
                    fileKey = ByteArray(AES_KEY_SIZE)
                    for (j in 0 until AES_KEY_SIZE) {
                        fileKey[j] = (decryptedNodeKey[j].toInt() xor decryptedNodeKey[j + AES_KEY_SIZE].toInt()).toByte()
                    }
                    nonce = ByteArray(AES_KEY_SIZE)
                    System.arraycopy(decryptedNodeKey, AES_KEY_SIZE, nonce, 0, 8)
                } else {
                    fileKey = decryptedNodeKey.copyOf(AES_KEY_SIZE)
                    nonce = ByteArray(AES_KEY_SIZE)
                }

                val name = decryptNodeName(n.optString("a"), fileKey).ifBlank { handle }
                val effectiveParent = when {
                    rawParent.isNotBlank() && rawParent in allHandles && rawParent != inboxId -> rawParent
                    rootId.isNotBlank() -> rootId
                    else -> rawParent
                }
                val entry = CloudEntry(
                    id = handle,
                    name = name,
                    isFolder = type == NODE_TYPE_FOLDER,
                    sizeBytes = n.optLong("s", 0L),
                    modifiedAtMs = n.optLong("ts", 0L) * 1000L,
                    mimeType = guessMimeType(name),
                    cryptoKey = b64UrlEncode(fileKey),
                    cryptoIv = b64UrlEncode(nonce),
                )
                byParent.getOrPut(effectiveParent) { mutableListOf() }.add(entry)
            }

            byParent.values.forEach { list ->
                list.sortWith(compareBy<CloudEntry> { !it.isFolder }.thenBy { it.name.lowercase() })
            }
            MegaTree(rootId = rootId, byParent = byParent)
        }
    }

    suspend fun resolveStream(
        session: CloudSession,
        entry: CloudEntry,
    ): Result<CloudStreamTarget> = withContext(Dispatchers.IO) {
        runCatching {
            val resp = callApi(
                JSONArray().put(
                    JSONObject()
                        .put("a", "g")
                        .put("g", 1)
                        .put("ssl", 2)
                        .put("n", entry.id),
                ),
                sid = session.accessToken,
            )
            val first = resp.get(0)
            if (first is Number) {
                throw IOException(megaErrorMessage(first.toInt()))
            }
            val obj = first as JSONObject
            val errCode = obj.optInt("e", 0)
            if (errCode != 0) {
                throw IOException(megaErrorMessage(errCode))
            }
            val rawUrl = obj.optString("g")
            require(rawUrl.isNotBlank()) { "MEGA did not return a download link" }
            val httpsUrl = if (rawUrl.startsWith("http://", ignoreCase = true)) {
                "https://" + rawUrl.removePrefix("http://")
            } else {
                rawUrl
            }
            val size = obj.optLong("s", entry.sizeBytes)
            val aesKey = b64UrlDecode(entry.cryptoKey)
            val baseNonce = b64UrlDecode(entry.cryptoIv)
            val localUrl = CloudStreamProxy.registerMegaStream(
                remoteUrl = httpsUrl,
                aesKey = aesKey,
                baseNonce = baseNonce,
                totalSize = size,
                mimeType = guessMimeType(entry.name),
            )
            CloudStreamTarget(
                url = localUrl,
                fileName = entry.name,
                sizeBytes = size,
            )
        }
    }

    @Suppress("ReturnCount")
    private fun decryptNodeKey(
        keyField: String,
        nodeOwner: String,
        myHandle: String,
        masterKey: ByteArray,
        shareKeys: Map<String, ByteArray>,
        expectedSize: Int,
    ): ByteArray? {
        if (keyField.isBlank()) return null
        val segments = keyField.split('/')
        for (segment in segments) {
            val colon = segment.indexOf(':')
            if (colon <= 0) continue
            val handle = segment.substring(0, colon)
            val keyB64 = segment.substring(colon + 1)
            if (handle == nodeOwner || (myHandle.isNotBlank() && handle == myHandle)) {
                val decrypted = runCatching { aesEcbDecrypt(b64UrlDecode(keyB64), masterKey) }.getOrNull()
                if (decrypted != null && decrypted.size >= expectedSize) return decrypted
            }
        }
        for (segment in segments) {
            val colon = segment.indexOf(':')
            if (colon <= 0) continue
            val handle = segment.substring(0, colon)
            val keyB64 = segment.substring(colon + 1)
            val shareKey = shareKeys[handle] ?: continue
            val decrypted = runCatching { aesEcbDecrypt(b64UrlDecode(keyB64), shareKey) }.getOrNull()
            if (decrypted != null && decrypted.size >= expectedSize) return decrypted
        }
        val firstKey = segments.firstOrNull()?.substringAfter(':', "").orEmpty()
        if (firstKey.isBlank()) return null
        val decrypted = runCatching { aesEcbDecrypt(b64UrlDecode(firstKey), masterKey) }.getOrNull()
        return decrypted?.takeIf { it.size >= expectedSize }
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private fun callApi(payload: JSONArray, sid: String? = null): JSONArray {
        val bodyStr = payload.toString()
        var lastError: IOException? = null
        var backoffMs = 250L

        for (attempt in 0 until MAX_API_RETRIES) {
            if (attempt > 0) {
                runCatching { Thread.sleep(backoffMs) }
                backoffMs = (backoffMs * 2L).coerceAtMost(2_500L)
            }
            val url = buildString {
                append(API_ENDPOINT)
                append("?id=")
                append(seqNo.getAndIncrement())
                if (!sid.isNullOrBlank()) {
                    append("&sid=")
                    append(sid)
                }
            }
            var hashcashHeader: String? = null
            repeat(2) { challengeStep ->
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("Content-Type", JSON_MIME)
                    .header("Accept", JSON_MIME)
                    .post(bodyStr.toRequestBody(jsonMediaType))
                if (!hashcashHeader.isNullOrBlank()) {
                    reqBuilder.header("X-Hashcash", hashcashHeader)
                }
                try {
                    megaHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.code == 402 && challengeStep == 0) {
                            val challenge = resp.header("X-Hashcash").orEmpty()
                            val solved = solveHashcashHeader(challenge)
                            if (!solved.isNullOrBlank()) {
                                hashcashHeader = solved
                                return@repeat
                            }
                            lastError = IOException("MEGA requested a verification challenge (HTTP 402)")
                            return@use
                        }
                        val raw = resp.body?.string().orEmpty().trim()
                        if (resp.code == 403 || resp.code == 429 || resp.code >= 500) {
                            lastError = IOException("MEGA temporarily rejected request (HTTP ${resp.code})")
                            return@use
                        }
                        if (!resp.isSuccessful) {
                            throw IOException("MEGA HTTP ${resp.code}")
                        }
                        if (raw.startsWith("-")) {
                            val code = raw.toIntOrNull() ?: -1
                            if (code == ERR_EAGAIN) {
                                lastError = IOException("MEGA busy (-3), retrying")
                                return@use
                            }
                            throw IOException(megaErrorMessage(code))
                        }
                        if (!raw.startsWith("[")) {
                            lastError = IOException("Unexpected MEGA response")
                            return@use
                        }
                        val arr = JSONArray(raw)
                        if (arr.length() == 1 && arr.opt(0) is Number && arr.optInt(0) == ERR_EAGAIN) {
                            lastError = IOException("MEGA busy (-3), retrying")
                            return@use
                        }
                        return arr
                    }
                } catch (e: IOException) {
                    lastError = e
                }
            }
        }
        throw lastError ?: IOException("MEGA request failed")
    }

    /**
     * Implements MEGA's X-Hashcash proof-of-work challenge matching t3rm1n4l/go-mega/hashcash.go.
     */
    @Suppress("ReturnCount")
    private fun solveHashcashHeader(header: String): String? {
        val parts = header.split(':')
        if (parts.size != 4) return null
        if (parts[0].toIntOrNull() != 1) return null
        val easiness = parts[1].toIntOrNull() ?: return null
        if (easiness !in 0..255) return null
        val token = parts[3]
        if (token.isBlank()) return null

        val rawToken = runCatching { b64UrlDecode(token) }.getOrNull() ?: return null
        val padRem = rawToken.size % AES_KEY_SIZE
        val paddedToken = if (padRem == 0) rawToken else rawToken.copyOf(rawToken.size + (AES_KEY_SIZE - padRem))
        val threshold = ((((easiness and 63) shl 1) + 1).toLong() shl (((easiness ushr 6) * 7) + 3)) and 0xFFFF_FFFFL

        val buffer = ByteArray(4 + HASHCASH_REPLICATIONS * HASHCASH_SLOT_SIZE)
        val copyLen = minOf(paddedToken.size, HASHCASH_SLOT_SIZE)
        for (i in 0 until HASHCASH_REPLICATIONS) {
            System.arraycopy(paddedToken, 0, buffer, 4 + i * HASHCASH_SLOT_SIZE, copyLen)
        }

        val sha256 = MessageDigest.getInstance("SHA-256")
        val deadline = System.currentTimeMillis() + HASHCASH_MAX_MILLIS
        var iterations = 0
        while (true) {
            iterations++
            if (iterations % 64 == 0 && System.currentTimeMillis() > deadline) return null
            var overflow = true
            for (j in 0 until 4) {
                val next = (buffer[j].toInt() and 0xFF) + 1
                buffer[j] = (next and 0xFF).toByte()
                if ((next and 0xFF) != 0) {
                    overflow = false
                    break
                }
            }
            if (overflow) return null
            sha256.reset()
            val digest = sha256.digest(buffer)
            val hashVal = ((digest[0].toLong() and 0xFF) shl 24) or
                ((digest[1].toLong() and 0xFF) shl 16) or
                ((digest[2].toLong() and 0xFF) shl 8) or
                (digest[3].toLong() and 0xFF)
            if (hashVal <= threshold) {
                val cash = b64UrlEncode(buffer.copyOfRange(0, 4))
                return "1:$token:$cash"
            }
        }
    }

    private fun decryptNodeName(attrB64: String, fileKey: ByteArray): String {
        if (attrB64.isBlank()) return ""
        return runCatching {
            val enc = b64UrlDecode(attrB64)
            val cipher = Cipher.getInstance("AES/CBC/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(fileKey, "AES"), IvParameterSpec(ByteArray(AES_KEY_SIZE)))
            }
            val plain = String(cipher.doFinal(enc), Charsets.UTF_8)
                .trimEnd('\u0000')
            if (!plain.startsWith("MEGA")) return ""
            val body = plain.removePrefix("MEGA")
            val jsonEnd = body.lastIndexOf('}')
            val cleanJson = if (jsonEnd > 0) body.substring(0, jsonEnd + 1) else body
            JSONObject(cleanJson).optString("n")
        }.getOrDefault("")
    }

    /**
     * Exact match for t3rm1n4l/go-mega decryptSessionId:
     * Go's big.Int.Bytes() returns the minimal big-endian unsigned byte slice without
     * prepending leading zeros, and MEGA takes the first 43 bytes directly (`r[:43]`).
     */
    private fun decryptSid(encPrivk: ByteArray, encCsid: ByteArray, masterKey: ByteArray): ByteArray {
        val privk = aesEcbDecrypt(encPrivk, masterKey)
        var offset = 0
        val (p, o1) = readMpi(privk, offset)
        offset = o1
        val (q, o2) = readMpi(privk, offset)
        offset = o2
        val (d, _) = readMpi(privk, offset)
        val n = p.multiply(q)
        val (c, _) = readMpi(encCsid, 0)
        val decInt = c.modPow(d, n)
        val raw = decInt.toByteArray()
        val unsigned = if (raw.size > 1 && raw[0] == 0.toByte()) {
            raw.copyOfRange(1, raw.size)
        } else {
            raw
        }
        return unsigned.copyOfRange(0, minOf(SID_BYTES, unsigned.size))
    }

    private fun readMpi(buf: ByteArray, start: Int): Pair<BigInteger, Int> {
        val bits = ((buf[start].toInt() and 0xFF) shl 8) or (buf[start + 1].toInt() and 0xFF)
        val len = (bits + 7) / 8
        val bytes = buf.copyOfRange(start + 2, start + 2 + len)
        return BigInteger(1, bytes) to (start + 2 + len)
    }

    private fun pbkdf2HmacSha512(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, PBKDF2_KEY_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512").generateSecret(spec).encoded
    }

    private fun prepareV1Key(password: String): ByteArray {
        val pwBytes = password.toByteArray(Charsets.UTF_8)
        val paddedLen = ((pwBytes.size + 3) / 4) * 4
        val padded = pwBytes.copyOf(maxOf(paddedLen, 4))
        var pkey = byteArrayOf(
            0x93.toByte(), 0xC4.toByte(), 0x67, 0xE3.toByte(),
            0x7D, 0xB0.toByte(), 0xC7.toByte(), 0xA4.toByte(),
            0xD1.toByte(), 0xBE.toByte(), 0x3F, 0x81.toByte(),
            0x01, 0x52, 0xCB.toByte(), 0x56,
        )
        repeat(65536) {
            var pos = 0
            while (pos < padded.size) {
                val block = ByteArray(AES_KEY_SIZE)
                val take = minOf(AES_KEY_SIZE, padded.size - pos)
                System.arraycopy(padded, pos, block, 0, take)
                pkey = aesEcbEncrypt(pkey, block)
                pos += AES_KEY_SIZE
            }
        }
        return pkey
    }

    private fun stringHashV1(email: String, aesKey: ByteArray): String {
        val src = email.toByteArray(Charsets.UTF_8)
        val h = ByteArray(AES_KEY_SIZE)
        for (i in src.indices) {
            h[i % AES_KEY_SIZE] = (h[i % AES_KEY_SIZE].toInt() xor src[i].toInt()).toByte()
        }
        var cur = h
        repeat(16384) {
            cur = aesEcbEncrypt(cur, aesKey)
        }
        val out = ByteArray(8)
        System.arraycopy(cur, 0, out, 0, 4)
        System.arraycopy(cur, 8, out, 4, 4)
        return b64UrlEncode(out)
    }

    private fun aesEcbEncrypt(data: ByteArray, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(data)
    }

    private fun aesEcbDecrypt(data: ByteArray, key: ByteArray): ByteArray {
        val alignedLen = (data.size / AES_KEY_SIZE) * AES_KEY_SIZE
        val input = if (alignedLen == data.size) data else data.copyOf(alignedLen)
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(input)
    }

    private fun b64UrlDecode(s: String): ByteArray {
        val clean = s.replace('-', '+').replace('_', '/')
        val pad = (4 - (clean.length % 4)) % 4
        return Base64.decode(clean + "=".repeat(pad), Base64.DEFAULT)
    }

    private fun b64UrlEncode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun guessMimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "ts" -> "video/mp2t"
        "flv" -> "video/x-flv"
        "wmv" -> "video/x-ms-wmv"
        "3gp" -> "video/3gpp"
        "mpg", "mpeg" -> "video/mpeg"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "avif" -> "image/avif"
        "heic" -> "image/heic"
        else -> "application/octet-stream"
    }

    private fun megaErrorMessage(code: Int): String = when (code) {
        ERR_MFA_REQUIRED -> "Two-factor authentication required — enter your 6-digit 2FA code"
        ERR_ENOENT -> "Invalid MEGA email or password"
        ERR_EACCESS -> "Access denied by MEGA"
        ERR_ESID -> "MEGA session expired — please sign in again"
        ERR_EBLOCKED -> "MEGA account temporarily blocked"
        ERR_EOVERQUOTA -> "MEGA transfer quota exceeded"
        ERR_INVALID_ARGS -> "Invalid MEGA request parameters"
        else -> "MEGA error ($code)"
    }
}
