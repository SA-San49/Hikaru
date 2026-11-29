package eu.kanade.tachiyomi.data.cloud

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.security.MessageDigest

data class PendingOAuthAttempt(
    val provider: CloudProvider,
    val state: String,
    val codeVerifier: String,
    val redirectUri: String,
    val clientId: String,
    val clientSecret: String,
    val issuedAtMs: Long,
)

@Suppress("TooManyFunctions")
object CloudStorageStore {
    private const val PREF_FILE = "cloud_storage_prefs"
    private const val KEY_SESSION_PREFIX = "session_"
    private const val KEY_CLIENT_ID_PREFIX = "client_id_"
    private const val KEY_CLIENT_SECRET_PREFIX = "client_secret_"
    private const val KEY_PENDING_OAUTH = "pending_oauth_attempt"
    private const val OAUTH_STATE_TTL_MS = 10L * 60L * 1000L

    private val _sessions = MutableStateFlow<Map<CloudProvider, CloudSession>>(emptyMap())
    val sessions: StateFlow<Map<CloudProvider, CloudSession>> = _sessions.asStateFlow()

    @Volatile
    private var loaded = false

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val p = prefs(context)
            val map = LinkedHashMap<CloudProvider, CloudSession>()
            CloudProvider.entries.forEach { provider ->
                readSession(p, provider)?.let { map[provider] = it }
            }
            _sessions.value = map
            loaded = true
        }
    }

    fun sessionFor(context: Context, provider: CloudProvider): CloudSession? {
        ensureLoaded(context)
        return _sessions.value[provider]
    }

    fun isConnected(context: Context, provider: CloudProvider): Boolean =
        sessionFor(context, provider)?.accessToken?.isNotBlank() == true

    fun saveSession(context: Context, session: CloudSession) {
        ensureLoaded(context)
        val json = JSONObject().apply {
            put("accessToken", session.accessToken)
            put("refreshToken", session.refreshToken)
            put("expiresAtMs", session.expiresAtMs)
            put("accountLabel", session.accountLabel)
            put("apiHost", session.apiHost)
            put("extraSecret", session.extraSecret)
            put("authVariant", session.authVariant)
            put("quotaUsedBytes", session.quotaUsedBytes)
            put("quotaTotalBytes", session.quotaTotalBytes)
        }.toString()
        prefs(context).edit {
            putString(KEY_SESSION_PREFIX + session.provider.id, json)
        }
        _sessions.value = _sessions.value + (session.provider to session)
    }

    fun clearSession(context: Context, provider: CloudProvider) {
        ensureLoaded(context)
        prefs(context).edit {
            remove(KEY_SESSION_PREFIX + provider.id)
        }
        _sessions.value = _sessions.value - provider
    }

    fun getClientId(context: Context, provider: CloudProvider): String {
        val saved = prefs(context).getString(KEY_CLIENT_ID_PREFIX + provider.id, "").orEmpty().trim()
        if (saved.isNotBlank()) return saved
        if (provider == CloudProvider.GOOGLE_DRIVE) {
            return readBundledGoogleClientConfig(context)?.first.orEmpty()
        }
        return ""
    }

    fun getClientSecret(context: Context, provider: CloudProvider): String {
        val saved = prefs(context).getString(KEY_CLIENT_SECRET_PREFIX + provider.id, "").orEmpty().trim()
        if (saved.isNotBlank()) return saved
        if (provider == CloudProvider.GOOGLE_DRIVE) {
            return readBundledGoogleClientConfig(context)?.second.orEmpty()
        }
        return ""
    }

    fun saveClientConfig(
        context: Context,
        provider: CloudProvider,
        clientId: String,
        clientSecret: String = "",
    ) {
        prefs(context).edit {
            putString(KEY_CLIENT_ID_PREFIX + provider.id, clientId.trim())
            if (provider.supportsClientSecret) {
                putString(KEY_CLIENT_SECRET_PREFIX + provider.id, clientSecret.trim())
            }
        }
    }

    fun savePendingOAuthAttempt(context: Context, attempt: PendingOAuthAttempt) {
        val json = JSONObject().apply {
            put("provider", attempt.provider.id)
            put("state", attempt.state)
            put("codeVerifier", attempt.codeVerifier)
            put("redirectUri", attempt.redirectUri)
            put("clientId", attempt.clientId)
            put("clientSecret", attempt.clientSecret)
            put("issuedAtMs", attempt.issuedAtMs)
        }.toString()
        prefs(context).edit {
            putString(KEY_PENDING_OAUTH, json)
        }
    }

    fun clearPendingOAuthAttempt(context: Context) {
        prefs(context).edit { remove(KEY_PENDING_OAUTH) }
    }

    /**
     * Atomically validates and consumes the single-use OAuth state issued by this app.
     * Rejects missing, mismatched, or expired callbacks so another app cannot forge a sign-in.
     */
    @Suppress("ReturnCount")
    fun consumePendingOAuthAttempt(
        context: Context,
        expectedProvider: CloudProvider?,
        returnedState: String?,
    ): PendingOAuthAttempt? {
        val p = prefs(context)
        val raw = p.getString(KEY_PENDING_OAUTH, null)
        p.edit { remove(KEY_PENDING_OAUTH) }
        if (raw.isNullOrBlank() || returnedState.isNullOrBlank()) return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val provider = CloudProvider.fromId(obj.optString("provider")) ?: return null
        if (expectedProvider != null && expectedProvider != provider) return null
        val savedState = obj.optString("state")
        val issuedAt = obj.optLong("issuedAtMs", 0L)
        val now = System.currentTimeMillis()
        if (savedState.isBlank() || issuedAt <= 0L || now - issuedAt > OAUTH_STATE_TTL_MS) {
            return null
        }
        val stateMatches = MessageDigest.isEqual(
            savedState.toByteArray(Charsets.UTF_8),
            returnedState.toByteArray(Charsets.UTF_8),
        )
        if (!stateMatches) return null
        return PendingOAuthAttempt(
            provider = provider,
            state = savedState,
            codeVerifier = obj.optString("codeVerifier"),
            redirectUri = obj.optString("redirectUri"),
            clientId = obj.optString("clientId"),
            clientSecret = obj.optString("clientSecret"),
            issuedAtMs = issuedAt,
        )
    }

    private fun readSession(p: SharedPreferences, provider: CloudProvider): CloudSession? {
        val raw = p.getString(KEY_SESSION_PREFIX + provider.id, null) ?: return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val token = obj.optString("accessToken")
        if (token.isBlank()) return null
        return CloudSession(
            provider = provider,
            accessToken = token,
            refreshToken = obj.optString("refreshToken"),
            expiresAtMs = obj.optLong("expiresAtMs", 0L),
            accountLabel = obj.optString("accountLabel"),
            apiHost = obj.optString("apiHost"),
            extraSecret = obj.optString("extraSecret"),
            authVariant = obj.optString("authVariant"),
            quotaUsedBytes = obj.optLong("quotaUsedBytes", -1L),
            quotaTotalBytes = obj.optLong("quotaTotalBytes", -1L),
        )
    }

    private fun readBundledGoogleClientConfig(context: Context): Pair<String, String>? {
        return runCatching {
            val raw = context.applicationContext.assets
                .open("client_secrets.json")
                .bufferedReader()
                .use { it.readText() }
            val root = JSONObject(raw)
            val section = root.optJSONObject("installed") ?: root.optJSONObject("web") ?: return null
            val cid = section.optString("client_id").trim()
            val secret = section.optString("client_secret").trim()
            if (cid.isBlank()) null else cid to secret
        }.getOrNull()
    }
}
