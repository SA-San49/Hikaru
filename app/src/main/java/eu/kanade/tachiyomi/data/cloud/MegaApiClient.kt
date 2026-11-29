package eu.kanade.tachiyomi.data.cloud

import android.content.Context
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

@Suppress("TooManyFunctions", "MagicNumber", "ReturnCount", "CyclomaticComplexMethod", "NestedBlockDepth")
object MegaApiClient {

    private const val API_ENDPOINT = "https://g.api.mega.co.nz/cs"
    private const val PBKDF2_ITERATIONS = 100_000
    private const val PBKDF2_KEY_BITS = 256
    private const val AES_KEY_BYTES = 16
    private const val FILE_KEY_BYTES = 32
    private const val SID_BYTES = 43
    private const val NODE_CACHE_TTL_MS = 60_000L
    private const val V1_ITERATIONS = 65_536
    private const val V1_HASH_ROUNDS = 16_384
    private const val NODE_TYPE_FILE = 0
    private const val NODE_TYPE_FOLDER = 1
    private const val NODE_TYPE_ROOT = 2

    private data class CachedTree(
        val fetchedAtMs: Long,
        val rootId: String,
        val byParent: Map<String, List<CloudEntry>>,
    )

    private val seq = AtomicInteger(1)
    private val treeCache = ConcurrentHashMap<String, CachedTree>()
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun signIn(
        context: Context,
        email: String,
        password: String,
        mfaCode: String = "",
    ): Result<CloudSession> = withContext(Dispatchers.IO) {
        val cleanEmail = email.trim().lowercase(Locale.US)
        if (cleanEmail.isBlank() || password.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Enter your MEGA email and password."))
        }
        runCatching {
            val preLogin = apiCall(
                payload = JSONObject().put("a", "us0").put("user", cleanEmail),
                sid = null,
            )
            val version = preLogin.optInt("v", 1)
            val (aesKey, userHash) = if (version == 2) {
                val saltB64 = preLogin.optString("s")
                if (saltB64.isBlank()) throw IOException("MEGA account salt missing")
                deriveV2Credentials(password, megaBase64Decode(saltB64))
            } else {
                deriveV1Credentials(cleanEmail, password)
            }

            val loginReq = JSONObject()
                .put("a", "us")
                .put("user", cleanEmail)
                .put("uh", userHash)
            val cleanMfa = mfaCode.trim()
            if (cleanMfa.isNotEmpty()) {
                loginReq.put("mfa", cleanMfa)
            }
            val loginRes = apiCall(payload = loginReq, sid = null)
            val encMasterKey = megaBase64Decode(loginRes.optString("k"))
            if (encMasterKey.size != AES_KEY_BYTES) {
                throw IOException("Unexpected MEGA master key response")
            }
            val masterKey = aesEcbDecrypt(encMasterKey, aesKey)
            val csid = loginRes.optString("csid")
            val privk = loginRes.optString("privk")
            if (csid.isBlank() || privk.isBlank()) {
                throw IOException("MEGA session key missing")
            }
            val sid = decryptSid(privk, csid, masterKey)
            val session = CloudSession(
                provider = CloudProvider.MEGA,
                accessToken = sid,
                accountLabel = cleanEmail,
                apiHost = "g.api.mega.co.nz",
                extraSecret = Base64.encodeToString(masterKey, Base64.NO_WRAP),
                authVariant = "mega_v$version",
            )
            treeCache.remove(sid)
            CloudStorageStore.saveSession(context, session)
            session
        }
    }

    fun clearCache(sid: String) {
        treeCache.remove(sid)
    }

    suspend fun listFolder(
        session: CloudSession,
        folderId: String,
        forceRefresh: Boolean = false,
    ): List<CloudEntry> = withContext(Dispatchers.IO) {
        val tree = loadTree(session, forceRefresh)
        val targetId = folderId.ifBlank { tree.rootId }
        tree.byParent[targetId].orEmpty()
    }

    suspend fun resolveStream(
        session: CloudSession,
        entry: CloudEntry,
    ): CloudStreamTarget = withContext(Dispatchers.IO) {
        val rawNodeKey = Base64.decode(entry.extraKey, Base64.NO_WRAP)
        if (rawNodeKey.size < FILE_KEY_BYTES) {
            throw IOException("Missing MEGA file decryption key")
        }
        val fileAesKey = ByteArray(AES_KEY_BYTES) { i ->
            (rawNodeKey[i].toInt() xor rawNodeKey[i + AES_KEY_BYTES].toInt()).toByte()
        }
        val baseNonce = ByteArray(AES_KEY_BYTES)
        System.arraycopy(rawNodeKey, AES_KEY_BYTES, baseNonce, 0, 8)

        val res = apiCall(
            payload = JSONObject()
                .put("a", "g")
                .put("g", 1)
                .put("n", entry.id),
            sid = session.accessToken,
        )
        val downloadUrl = res.optString("g")
        val size = res.optLong("s", entry.sizeBytes)
        if (downloadUrl.isBlank()) {
            throw IOException("MEGA did not return a download link for this file")
        }
        val mime = guessVideoMime(entry.name)
        val localProxyUrl = CloudStreamProxy.registerMegaStream(
            remoteUrl = downloadUrl,
            aesKey = fileAesKey,
            baseNonce = baseNonce,
            totalSize = size,
            mimeType = mime,
        )
        CloudStreamTarget(
            url = localProxyUrl,
            fileName = entry.name,
            sizeBytes = size,
        )
    }

    @Suppress("CyclomaticComplexMethod")
    private fun loadTree(session: CloudSession, forceRefresh: Boolean): CachedTree {
        val now = System.currentTimeMillis()
        val cached = treeCache[session.accessToken]
        if (!forceRefresh && cached != null && now - cached.fetchedAtMs < NODE_CACHE_TTL_MS) {
            return cached
        }
        val masterKey = Base64.decode(session.extraSecret, Base64.NO_WRAP)
        val res = apiCall(
            payload = JSONObject().put("a", "f").put("c", 1),
            sid = session.accessToken,
        )
        val nodes = res.optJSONArray("f") ?: JSONArray()
        var rootId = ""
        val grouped = LinkedHashMap<String, MutableList<CloudEntry>>()

        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            val type = node.optInt("t", -1)
            val handle = node.optString("h")
            if (handle.isBlank()) continue
            if (type == NODE_TYPE_ROOT) {
                rootId = handle
                continue
            }
            if (type != NODE_TYPE_FILE && type != NODE_TYPE_FOLDER) continue
            val parentId = node.optString("p")
            val keyField = node.optString("k")
            val encKeyB64 = keyField.substringAfter(':', "")
            if (encKeyB64.isBlank()) continue
            val encKeyBytes = runCatching { megaBase64Decode(encKeyB64) }.getOrNull() ?: continue
            if (encKeyBytes.size != AES_KEY_BYTES && encKeyBytes.size != FILE_KEY_BYTES) continue

            val decKey = aesEcbDecrypt(encKeyBytes, masterKey)
            val attrKey = if (decKey.size == FILE_KEY_BYTES) {
                ByteArray(AES_KEY_BYTES) { idx ->
                    (decKey[idx].toInt() xor decKey[idx + AES_KEY_BYTES].toInt()).toByte()
                }
            } else {
                decKey
            }
            val name = decryptNodeName(node.optString("a"), attrKey).ifBlank { handle }
            val entry = CloudEntry(
                id = handle,
                name = name,
                isFolder = type == NODE_TYPE_FOLDER,
                sizeBytes = node.optLong("s", 0L),
                modifiedMs = node.optLong("ts", 0L) * 1000L,
                extraKey = Base64.encodeToString(decKey, Base64.NO_WRAP),
            )
            grouped.getOrPut(parentId) { mutableListOf() }.add(entry)
        }

        val sorted = grouped.mapValues { (_, list) ->
            list.sortedWith(compareByDescending<CloudEntry> { it.isFolder }.thenBy { it.name.lowercase(Locale.US) })
        }
        return CachedTree(now, rootId, sorted).also { treeCache[session.accessToken] = it }
    }

    private fun apiCall(payload: JSONObject, sid: String?): JSONObject {
        val id = seq.getAndIncrement()
        val url = if (sid.isNullOrBlank()) {
            "$API_ENDPOINT?id=$id"
        } else {
            "$API_ENDPOINT?id=$id&sid=$sid"
        }
        val body = JSONArray().put(payload).toString().toRequestBody(jsonMediaType)
        val req = Request.Builder().url(url).post(body).build()
        networkHelper.client.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty().trim()
            if (!res.isSuccessful) throw IOException("MEGA HTTP ${res.code}")
            if (raw.startsWith("[")) {
                val arr = JSONArray(raw)
                val first = arr.opt(0)
                if (first is Int) throw IOException(explainMegaError(first))
                if (first is JSONObject) return first
            }
            val code = raw.toIntOrNull()
            if (code != null) throw IOException(explainMegaError(code))
            throw IOException("Unexpected response from MEGA")
        }
    }

    private fun explainMegaError(code: Int): String = when (code) {
        -2 -> "Invalid MEGA request parameters."
        -3 -> "MEGA is temporarily busy; try again in a moment."
        -9 -> "MEGA email or password is incorrect."
        -15 -> "MEGA session expired; please sign in again."
        -16 -> "MEGA account is blocked or suspended."
        -17 -> "MEGA transfer quota exceeded."
        -26 -> "2FA verification required — enter your 6-digit authenticator code."
        else -> "MEGA error ($code)"
    }

    private fun deriveV2Credentials(password: String, salt: ByteArray): Pair<ByteArray, String> {
        val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, PBKDF2_KEY_BITS)
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512").generateSecret(spec).encoded
        val aesKey = derived.copyOfRange(0, AES_KEY_BYTES)
        val uhBytes = derived.copyOfRange(AES_KEY_BYTES, FILE_KEY_BYTES)
        return aesKey to megaBase64Encode(uhBytes)
    }

    private fun deriveV1Credentials(email: String, password: String): Pair<ByteArray, String> {
        val pwBytes = password.toByteArray(Charsets.UTF_8)
        val paddedLen = ((pwBytes.size + 3) / 4) * 4
        val padded = pwBytes.copyOf(paddedLen)
        val pkey = ByteBuffer.allocate(AES_KEY_BYTES).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0x93C467E3.toInt())
            putInt(0x7DB0C7A4)
            putInt(0xD1BE3F81.toInt())
            putInt(0x0152CB56)
        }.array()
        var current = pkey
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        for (round in 0 until V1_ITERATIONS) {
            var offset = 0
            while (offset < padded.size) {
                val blockKey = ByteArray(AES_KEY_BYTES)
                val count = minOf(AES_KEY_BYTES, padded.size - offset)
                System.arraycopy(padded, offset, blockKey, 0, count)
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(blockKey, "AES"))
                current = cipher.doFinal(current)
                offset += AES_KEY_BYTES
            }
        }
        val hash = ByteArray(AES_KEY_BYTES)
        val emailBytes = email.toByteArray(Charsets.UTF_8)
        for (i in emailBytes.indices) {
            hash[i and 15] = (hash[i and 15].toInt() xor emailBytes[i].toInt()).toByte()
        }
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(current, "AES"))
        var h = hash
        for (i in 0 until V1_HASH_ROUNDS) {
            h = cipher.doFinal(h)
        }
        val uh = ByteArray(8)
        System.arraycopy(h, 0, uh, 0, 4)
        System.arraycopy(h, 8, uh, 4, 4)
        return current to megaBase64Encode(uh)
    }

    private fun decryptSid(privkB64: String, csidB64: String, masterKey: ByteArray): String {
        val privkBytes = aesEcbDecrypt(megaBase64Decode(privkB64), masterKey)
        val (p, o1) = readMpi(privkBytes, 0)
        val (q, o2) = readMpi(privkBytes, o1)
        val (d, _) = readMpi(privkBytes, o2)
        val n = p.multiply(q)
        val (encSid, _) = readMpi(megaBase64Decode(csidB64), 0)
        val decInt = encSid.modPow(d, n)
        var raw = decInt.toByteArray()
        if (raw.isNotEmpty() && raw[0] == 0.toByte()) {
            raw = raw.copyOfRange(1, raw.size)
        }
        val expectedLen = (n.bitLength() + 7) / 8
        val padded = if (raw.size < expectedLen) {
            ByteArray(expectedLen - raw.size) + raw
        } else {
            raw
        }
        return megaBase64Encode(padded.copyOfRange(0, minOf(SID_BYTES, padded.size)))
    }

    private fun readMpi(data: ByteArray, offset: Int): Pair<BigInteger, Int> {
        val bitLen = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        val byteLen = (bitLen + 7) / 8
        val slice = data.copyOfRange(offset + 2, offset + 2 + byteLen)
        return BigInteger(1, slice) to (offset + 2 + byteLen)
    }

    private fun decryptNodeName(encAttrB64: String, attrKey: ByteArray): String {
        if (encAttrB64.isBlank()) return ""
        return runCatching {
            val enc = megaBase64Decode(encAttrB64)
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(attrKey, "AES"), IvParameterSpec(ByteArray(AES_KEY_BYTES)))
            val plain = String(cipher.doFinal(enc), Charsets.UTF_8).trimEnd('\u0000')
            if (!plain.startsWith("MEGA{")) return ""
            JSONObject(plain.removePrefix("MEGA")).optString("n")
        }.getOrDefault("")
    }

    private fun aesEcbDecrypt(data: ByteArray, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(data)
    }

    private fun megaBase64Decode(s: String): ByteArray {
        val normalized = s.replace('-', '+').replace('_', '/')
        val pad = (4 - (normalized.length % 4)) % 4
        return Base64.decode(normalized + "=".repeat(pad), Base64.DEFAULT)
    }

    private fun megaBase64Encode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun guessVideoMime(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "ts" -> "video/mp2t"
        else -> "video/mp4"
    }
}
