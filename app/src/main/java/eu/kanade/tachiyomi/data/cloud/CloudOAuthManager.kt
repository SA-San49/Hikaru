package eu.kanade.tachiyomi.data.cloud

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

@Suppress("TooManyFunctions", "TooGenericExceptionCaught", "ReturnCount", "CyclomaticComplexMethod")
object CloudOAuthManager {

    private const val RANDOM_BYTES = 32
    private const val TOKEN_EXPIRY_BUFFER_MS = 120_000L
    private const val MILLIS_PER_SECOND = 1000L
    private const val GOOGLE_AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val GOOGLE_USERINFO_URL = "https://www.googleapis.com/oauth2/v2/userinfo"
    private const val GOOGLE_DRIVE_SCOPE =
        "https://www.googleapis.com/auth/drive.readonly https://www.googleapis.com/auth/userinfo.email"
    private const val DROPBOX_AUTH_URL = "https://www.dropbox.com/oauth2/authorize"
    private const val DROPBOX_TOKEN_URL = "https://api.dropboxapi.com/oauth2/token"
    private const val DROPBOX_ACCOUNT_URL = "https://api.dropboxapi.com/2/users/get_current_account"
    private const val PCLOUD_AUTH_URL = "https://my.pcloud.com/oauth2/authorize"
    private const val PCLOUD_US_HOST = "api.pcloud.com"
    private const val PCLOUD_EU_HOST = "eapi.pcloud.com"
    private const val TERABOX_AUTH_URL = "https://www.terabox.com/oauth/authorize"
    private const val TERABOX_TOKEN_URL = "https://www.terabox.com/oauth/token"
    private const val TERABOX_DEFAULT_HOST = "www.terabox.com"

    private val ALLOWED_PCLOUD_HOSTS = setOf(PCLOUD_US_HOST, PCLOUD_EU_HOST)
    private val ALLOWED_TERABOX_SUFFIXES = listOf("terabox.com", "1024tera.com", "teraboxapp.com")
    private val secureRandom = SecureRandom()
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }

    fun buildBrowserSignInIntent(context: Context, provider: CloudProvider): Intent {
        require(provider.authMode == CloudAuthMode.BROWSER_OAUTH) {
            "${provider.displayName} uses direct API login"
        }
        val clientId = CloudStorageStore.getClientId(context, provider)
        if (clientId.isBlank()) {
            throw IllegalStateException("Enter your ${provider.clientIdLabel} first.")
        }
        val clientSecret = CloudStorageStore.getClientSecret(context, provider)
        val state = randomUrlSafeToken()
        val codeVerifier = randomUrlSafeToken()
        val codeChallenge = sha256Base64Url(codeVerifier)
        val redirectUri = resolveRedirectUri(provider, clientId)

        CloudStorageStore.savePendingOAuthAttempt(
            context,
            PendingOAuthAttempt(
                provider = provider,
                state = state,
                codeVerifier = codeVerifier,
                redirectUri = redirectUri,
                clientId = clientId,
                clientSecret = clientSecret,
                issuedAtMs = System.currentTimeMillis(),
            ),
        )

        val authUri = buildAuthorizationUri(
            provider = provider,
            clientId = clientId,
            clientSecret = clientSecret,
            redirectUri = redirectUri,
            state = state,
            codeChallenge = codeChallenge,
        )
        return Intent(Intent.ACTION_VIEW, authUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    suspend fun handleCallback(context: Context, callbackUri: Uri?): Result<CloudSession> =
        withContext(Dispatchers.IO) {
            if (callbackUri == null) {
                return@withContext Result.failure(IllegalArgumentException("Empty OAuth callback"))
            }
            val params = extractCallbackParams(callbackUri)
            val err = params["error_description"] ?: params["error"]
            if (!err.isNullOrBlank()) {
                return@withContext Result.failure(IOException("Sign-in cancelled or failed: $err"))
            }
            val providerHint = CloudProvider.fromId(callbackUri.pathSegments.firstOrNull())
            val attempt = CloudStorageStore.consumePendingOAuthAttempt(
                context = context,
                expectedProvider = providerHint,
                returnedState = params["state"],
            ) ?: return@withContext Result.failure(
                SecurityException("Invalid or expired sign-in state; please start sign-in again."),
            )

            try {
                val session = when (attempt.provider) {
                    CloudProvider.GOOGLE_DRIVE -> completeGoogleAuth(attempt, params)
                    CloudProvider.DROPBOX -> completeDropboxAuth(attempt, params)
                    CloudProvider.PCLOUD -> completePCloudAuth(attempt, params)
                    CloudProvider.TERABOX -> completeTeraBoxAuth(attempt, params)
                    CloudProvider.MEGA -> throw IllegalStateException("MEGA uses direct API login")
                }
                CloudStorageStore.saveSession(context, session)
                Result.success(session)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    @Suppress("ReturnCount")
    suspend fun ensureValidSession(context: Context, provider: CloudProvider): CloudSession {
        val current = CloudStorageStore.sessionFor(context, provider)
            ?: throw IOException("Not signed in to ${provider.displayName}")
        val needsRefresh = current.expiresAtMs > 0L &&
            System.currentTimeMillis() + TOKEN_EXPIRY_BUFFER_MS >= current.expiresAtMs
        if (!needsRefresh || current.refreshToken.isBlank()) return current

        return withContext(Dispatchers.IO) {
            val clientId = CloudStorageStore.getClientId(context, provider)
            val clientSecret = CloudStorageStore.getClientSecret(context, provider)
            val tokenUrl = when (provider) {
                CloudProvider.GOOGLE_DRIVE -> GOOGLE_TOKEN_URL
                CloudProvider.DROPBOX -> DROPBOX_TOKEN_URL
                CloudProvider.TERABOX -> TERABOX_TOKEN_URL
                else -> return@withContext current
            }
            val form = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", current.refreshToken)
                .add("client_id", clientId)
            if (clientSecret.isNotBlank()) {
                form.add("client_secret", clientSecret)
            }
            val json = postFormJson(tokenUrl, form.build())
            val newAccess = json.optString("access_token")
            if (newAccess.isBlank()) return@withContext current
            val expiresIn = json.optLong("expires_in", 0L)
            val newRefresh = json.optString("refresh_token").ifBlank { current.refreshToken }
            val updated = current.copy(
                accessToken = newAccess,
                refreshToken = newRefresh,
                expiresAtMs = if (expiresIn > 0L) {
                    System.currentTimeMillis() + expiresIn * MILLIS_PER_SECOND
                } else {
                    current.expiresAtMs
                },
            )
            CloudStorageStore.saveSession(context, updated)
            updated
        }
    }

    private fun resolveRedirectUri(provider: CloudProvider, clientId: String): String {
        if (provider == CloudProvider.GOOGLE_DRIVE && clientId.endsWith(".apps.googleusercontent.com")) {
            val prefix = clientId.removeSuffix(".apps.googleusercontent.com")
            if (prefix == "705695545139-mmm6o1b0c10li512pleehqgs4pgahn8k") {
                return "com.googleusercontent.apps.$prefix:/oauth2redirect"
            }
        }
        return provider.redirectUri
    }

    private fun buildAuthorizationUri(
        provider: CloudProvider,
        clientId: String,
        clientSecret: String,
        redirectUri: String,
        state: String,
        codeChallenge: String,
    ): Uri {
        return when (provider) {
            CloudProvider.GOOGLE_DRIVE -> Uri.parse(GOOGLE_AUTH_URL).buildUpon()
                .appendQueryParameter("client_id", clientId)
                .appendQueryParameter("redirect_uri", redirectUri)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("scope", GOOGLE_DRIVE_SCOPE)
                .appendQueryParameter("access_type", "offline")
                .appendQueryParameter("prompt", "consent")
                .appendQueryParameter("code_challenge", codeChallenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("state", state)
                .build()

            CloudProvider.DROPBOX -> Uri.parse(DROPBOX_AUTH_URL).buildUpon()
                .appendQueryParameter("client_id", clientId)
                .appendQueryParameter("redirect_uri", redirectUri)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("token_access_type", "offline")
                .appendQueryParameter("code_challenge", codeChallenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("state", state)
                .build()

            CloudProvider.PCLOUD -> {
                val responseType = if (clientSecret.isNotBlank()) "code" else "token"
                Uri.parse(PCLOUD_AUTH_URL).buildUpon()
                    .appendQueryParameter("client_id", clientId)
                    .appendQueryParameter("redirect_uri", redirectUri)
                    .appendQueryParameter("response_type", responseType)
                    .appendQueryParameter("state", state)
                    .build()
            }

            CloudProvider.TERABOX -> Uri.parse(TERABOX_AUTH_URL).buildUpon()
                .appendQueryParameter("client_id", clientId)
                .appendQueryParameter("redirect_uri", redirectUri)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("code_challenge", codeChallenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("state", state)
                .build()

            CloudProvider.MEGA -> throw IllegalStateException("MEGA uses direct API login")
        }
    }

    private fun completeGoogleAuth(
        attempt: PendingOAuthAttempt,
        params: Map<String, String>,
    ): CloudSession {
        val code = params["code"].orEmpty()
        if (code.isBlank()) throw IOException("Google did not return an authorization code")
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("client_id", attempt.clientId)
            .add("redirect_uri", attempt.redirectUri)
            .add("code_verifier", attempt.codeVerifier)
        if (attempt.clientSecret.isNotBlank()) {
            form.add("client_secret", attempt.clientSecret)
        }
        val tokenJson = postFormJson(GOOGLE_TOKEN_URL, form.build())
        val accessToken = tokenJson.optString("access_token")
        if (accessToken.isBlank()) {
            throw IOException(tokenJson.optString("error_description").ifBlank { "Token exchange failed" })
        }
        val refreshToken = tokenJson.optString("refresh_token")
        val expiresIn = tokenJson.optLong("expires_in", 0L)
        val email = fetchGoogleEmail(accessToken).ifBlank { "Google Drive account" }
        return CloudSession(
            provider = CloudProvider.GOOGLE_DRIVE,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = if (expiresIn > 0L) System.currentTimeMillis() + expiresIn * MILLIS_PER_SECOND else 0L,
            accountLabel = email,
            apiHost = "www.googleapis.com",
        )
    }

    private fun completeDropboxAuth(
        attempt: PendingOAuthAttempt,
        params: Map<String, String>,
    ): CloudSession {
        val code = params["code"].orEmpty()
        if (code.isBlank()) throw IOException("Dropbox did not return an authorization code")
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("client_id", attempt.clientId)
            .add("redirect_uri", attempt.redirectUri)
            .add("code_verifier", attempt.codeVerifier)
            .build()
        val tokenJson = postFormJson(DROPBOX_TOKEN_URL, form)
        val accessToken = tokenJson.optString("access_token")
        if (accessToken.isBlank()) {
            throw IOException(tokenJson.optString("error_description").ifBlank { "Dropbox token exchange failed" })
        }
        val refreshToken = tokenJson.optString("refresh_token")
        val expiresIn = tokenJson.optLong("expires_in", 0L)
        val email = fetchDropboxEmail(accessToken).ifBlank { "Dropbox account" }
        return CloudSession(
            provider = CloudProvider.DROPBOX,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = if (expiresIn > 0L) System.currentTimeMillis() + expiresIn * MILLIS_PER_SECOND else 0L,
            accountLabel = email,
            apiHost = "api.dropboxapi.com",
        )
    }

    private fun completePCloudAuth(
        attempt: PendingOAuthAttempt,
        params: Map<String, String>,
    ): CloudSession {
        val rawHost = params["hostname"].orEmpty().lowercase()
        val locationId = params["locationid"].orEmpty()
        val apiHost = when {
            rawHost in ALLOWED_PCLOUD_HOSTS -> rawHost
            locationId == "2" -> PCLOUD_EU_HOST
            else -> PCLOUD_US_HOST
        }
        val directToken = params["access_token"].orEmpty()
        val accessToken = if (directToken.isNotBlank()) {
            directToken
        } else {
            val code = params["code"].orEmpty()
            if (code.isBlank()) throw IOException("pCloud did not return a token or authorization code")
            val form = FormBody.Builder()
                .add("client_id", attempt.clientId)
                .add("client_secret", attempt.clientSecret)
                .add("code", code)
                .build()
            val tokenJson = postFormJson("https://$apiHost/oauth2_token", form)
            tokenJson.optString("access_token").ifBlank {
                throw IOException(tokenJson.optString("error").ifBlank { "pCloud token exchange failed" })
            }
        }
        val email = fetchPCloudEmail(apiHost, accessToken).ifBlank { "pCloud account" }
        return CloudSession(
            provider = CloudProvider.PCLOUD,
            accessToken = accessToken,
            accountLabel = email,
            apiHost = apiHost,
        )
    }

    private fun completeTeraBoxAuth(
        attempt: PendingOAuthAttempt,
        params: Map<String, String>,
    ): CloudSession {
        val directToken = params["access_token"].orEmpty()
        var refreshToken = ""
        var expiresIn = 0L
        val accessToken = if (directToken.isNotBlank()) {
            directToken
        } else {
            val code = params["code"].orEmpty()
            if (code.isBlank()) throw IOException("TeraBox did not return an authorization code")
            val form = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("client_id", attempt.clientId)
                .add("redirect_uri", attempt.redirectUri)
                .add("code_verifier", attempt.codeVerifier)
            if (attempt.clientSecret.isNotBlank()) {
                form.add("client_secret", attempt.clientSecret)
            }
            val tokenJson = postFormJson(TERABOX_TOKEN_URL, form.build())
            refreshToken = tokenJson.optString("refresh_token")
            expiresIn = tokenJson.optLong("expires_in", 0L)
            tokenJson.optString("access_token").ifBlank {
                throw IOException(tokenJson.optString("error_description").ifBlank { "TeraBox token exchange failed" })
            }
        }
        val host = validateTeraBoxHost(params["api_host"] ?: params["domain"]) ?: TERABOX_DEFAULT_HOST
        return CloudSession(
            provider = CloudProvider.TERABOX,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = if (expiresIn > 0L) System.currentTimeMillis() + expiresIn * MILLIS_PER_SECOND else 0L,
            accountLabel = "TeraBox (OAuth)",
            apiHost = host,
            authVariant = "oauth",
        )
    }

    private fun validateTeraBoxHost(candidate: String?): String? {
        val host = candidate?.trim()?.lowercase()?.removePrefix("https://")?.substringBefore('/') ?: return null
        if (host.isBlank()) return null
        return host.takeIf { h ->
            ALLOWED_TERABOX_SUFFIXES.any { suffix -> h == suffix || h.endsWith(".$suffix") }
        }
    }

    private fun fetchGoogleEmail(accessToken: String): String {
        val req = Request.Builder()
            .url(GOOGLE_USERINFO_URL)
            .header("Authorization", "Bearer $accessToken")
            .build()
        return runCatching {
            networkHelper.client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use ""
                JSONObject(res.body?.string().orEmpty()).optString("email")
            }
        }.getOrDefault("")
    }

    private fun fetchDropboxEmail(accessToken: String): String {
        val req = Request.Builder()
            .url(DROPBOX_ACCOUNT_URL)
            .header("Authorization", "Bearer $accessToken")
            .post("null".toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return runCatching {
            networkHelper.client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use ""
                val json = JSONObject(res.body?.string().orEmpty())
                json.optString("email")
                    .ifBlank { json.optJSONObject("name")?.optString("display_name").orEmpty() }
            }
        }.getOrDefault("")
    }

    private fun fetchPCloudEmail(apiHost: String, accessToken: String): String {
        val req = Request.Builder()
            .url("https://$apiHost/userinfo")
            .header("Authorization", "Bearer $accessToken")
            .build()
        return runCatching {
            networkHelper.client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use ""
                JSONObject(res.body?.string().orEmpty()).optString("email")
            }
        }.getOrDefault("")
    }

    private fun postFormJson(url: String, formBody: FormBody): JSONObject {
        val req = Request.Builder().url(url).post(formBody).build()
        networkHelper.client.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            val json = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
            if (!res.isSuccessful && json.length() == 0) {
                throw IOException("HTTP ${res.code} from OAuth token endpoint")
            }
            return json
        }
    }

    private fun extractCallbackParams(uri: Uri): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        uri.queryParameterNames.forEach { key ->
            uri.getQueryParameter(key)?.let { value -> map[key] = value }
        }
        val fragment = uri.encodedFragment
        if (!fragment.isNullOrBlank()) {
            fragment.split('&').forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val key = Uri.decode(pair.substring(0, idx))
                    val value = Uri.decode(pair.substring(idx + 1))
                    map.putIfAbsent(key, value)
                }
            }
        }
        return map
    }

    private fun randomUrlSafeToken(): String {
        val bytes = ByteArray(RANDOM_BYTES)
        secureRandom.nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun sha256Base64Url(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}
