package eu.kanade.tachiyomi.data.cloud

import android.util.Base64
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.math.BigInteger
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Direct MEGA JSON API client implementing MEGA v1 & v2 login (with 2FA/MFA support),
 * RSA-encrypted session ID decryption, personal & shared node key decryption,
 * storage quota lookup, and HTTPS streaming via CloudStreamProxy.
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
    private const val ERR_MFA_REQUIRED = -26
    private const val ERR_INVALID_ARGS = -2
    private const val ERR_EACCESS = -11
    private const val ERR_ENOENT = -9
    private const val ERR_ESID = -15
    private const val ERR_EOVERQUOTA = -17
    private const val ERR_EBLOCKED = -16

    private val seqNo = AtomicInteger(SecureRandom().nextInt(1_000_000) + 1)
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val jsonMediaType = JSON_MIME.toMediaType()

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
            val preObj = preResp.getJSONObject(0)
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
            val byParent = HashMap<String, MutableList<CloudEntry>>()

            // First pass: collect root handle & shared folder keys (matching go-mega skmap).
            for (i in 0 until nodes.length()) {
                val n = nodes.optJSONObject(i) ?: continue
                if (n.optInt("t", -1) == NODE_TYPE_ROOT) {
                    rootId = n.optString("h")
                }
                val sKey = n.optString("sk")
                val handle = n.optString("h")
                if (sKey.isNotBlank() && handle.isNotBlank()) {
                    runCatching {
                        val dec = aesEcbDecrypt(b64UrlDecode(sKey), masterKey)
                        if (dec.size == AES_KEY_SIZE) shareKeys[handle] = dec
                    }
                }
            }

            // Second pass: decrypt folder/file nodes (personal + shared).
            for (i in 0 until nodes.length()) {
                val n = nodes.optJSONObject(i) ?: continue
                val type = n.optInt("t", -1)
                if (type == NODE_TYPE_ROOT || type == NODE_TYPE_INBOX || type == NODE_TYPE_TRASH) {
                    continue
                }
                if (type != NODE_TYPE_FILE && type != NODE_TYPE_FOLDER) continue
                val handle = n.optString("h")
                val parent = n.optString("p")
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
                val entry = CloudEntry(
                    id = handle,
                    name = name,
                    isFolder = type == NODE_TYPE_FOLDER,
                    sizeBytes = n.optLong("s", 0L),
                    modifiedAtMs = n.optLong("ts", 0L) * 1000L,
                    cryptoKey = b64UrlEncode(fileKey),
                    cryptoIv = b64UrlEncode(nonce),
                )
                byParent.getOrPut(parent) { mutableListOf() }.add(entry)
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

    /**
     * Handles both single-owner ("owner:key") and multi-key ("owner:key/shareHandle:key")
     * node key strings matching go-mega's addFSNode behavior.
     */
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
        // Priority 1: key encrypted with our master key (owned by us or matching nodeOwner).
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
        // Priority 2: key encrypted with a known share key in skmap.
        for (segment in segments) {
            val colon = segment.indexOf(':')
            if (colon <= 0) continue
            val handle = segment.substring(0, colon)
            val keyB64 = segment.substring(colon + 1)
            val shareKey = shareKeys[handle] ?: continue
            val decrypted = runCatching { aesEcbDecrypt(b64UrlDecode(keyB64), shareKey) }.getOrNull()
            if (decrypted != null && decrypted.size >= expectedSize) return decrypted
        }
        // Fallback: try master key on first valid segment.
        val firstKey = segments.firstOrNull()?.substringAfter(':', "").orEmpty()
        if (firstKey.isBlank()) return null
        val decrypted = runCatching { aesEcbDecrypt(b64UrlDecode(firstKey), masterKey) }.getOrNull()
        return decrypted?.takeIf { it.size >= expectedSize }
    }

    private fun callApi(payload: JSONArray, sid: String? = null): JSONArray {
        val url = buildString {
            append(API_ENDPOINT)
            append("?id=")
            append(seqNo.getAndIncrement())
            if (!sid.isNullOrBlank()) {
                append("&sid=")
                append(sid)
            }
        }
        val req = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        networkHelper.client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty().trim()
            if (!resp.isSuccessful) {
                throw IOException("MEGA HTTP ${resp.code}")
            }
            if (raw.startsWith("-")) {
                throw IOException(megaErrorMessage(raw.toIntOrNull() ?: -1))
            }
            return JSONArray(raw)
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
        val unsigned = if (raw.isNotEmpty() && raw[0] == 0.toByte()) {
            raw.copyOfRange(1, raw.size)
        } else {
            raw
        }
        val expectedLen = (n.bitLength() + 7) / 8
        val padded = ByteArray(expectedLen)
        val copyLen = minOf(unsigned.size, expectedLen)
        System.arraycopy(unsigned, unsigned.size - copyLen, padded, expectedLen - copyLen, copyLen)
        return padded.copyOfRange(0, minOf(SID_BYTES, padded.size))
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
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        else -> "video/mp4"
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
