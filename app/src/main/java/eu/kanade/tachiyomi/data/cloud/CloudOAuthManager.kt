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
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Handles browser-based OAuth 2.0 + PKCE (via rclone-style 127.0.0.1:53682 / localhost:53682
 * loopback callback server) for Google Drive, Dropbox, Microsoft OneDrive, and pCloud.
 */
@Suppress("TooManyFunctions", "LargeClass")
object CloudOAuthManager {
    private const val PKCE_VERIFIER_BYTES = 48
    private const val STATE_BYTES = 24
    private const val REFRESH_BUFFER_MS = 120_000L
    private const val MILLIS_PER_SECOND = 1000L

    private const val GOOGLE_AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val GOOGLE_ABOUT_URL =
        "https://www.googleapis.com/drive/v3/about?fields=user(emailAddress,displayName),storageQuota(usage,limit)"

    private const val DROPBOX_AUTH_URL = "https://www.dropbox.com/oauth2/authorize"
    private const val DROPBOX_TOKEN_URL = "https://api.dropboxapi.com/oauth2/token"
    private const val DROPBOX_ACCOUNT_URL = "https://api.dropboxapi.com/2/users/get_current_account"
    private const val DROPBOX_SPACE_URL = "https://api.dropboxapi.com/2/users/get_space_usage"

    // Exact Microsoft Identity Platform & Graph API endpoints from rclone/backend/onedrive
    private const val ONEDRIVE_AUTH_URL = "https://login.microsoftonline.com/common/oauth2/v2.0/authorize"
    private const val ONEDRIVE_TOKEN_URL = "https://login.microsoftonline.com/common/oauth2/v2.0/token"
    private const val ONEDRIVE_SCOPES = "Files.Read Files.Read.All offline_access User.Read"
    private const val ONEDRIVE_DRIVE_URL = "https://graph.microsoft.com/v1.0/me/drive"
    private const val ONEDRIVE_ME_URL = "https://graph.microsoft.com/v1.0/me"

    private const val PCLOUD_AUTH_URL = "https://my.pcloud.com/oauth2/authorize"
    private const val PCLOUD_DEFAULT_HOST = "api.pcloud.com"
    private val PCLOUD_HOST_REGEX = Regex("^([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+pcloud\\.com$")

    private val secureRandom = SecureRandom()
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val jsonMediaType = "application/json".toMediaType()

    fun isValidPcloudHost(host: String): Boolean =
        PCLOUD_HOST_REGEX.matches(host.trim().lowercase())

    fun startBrowserLogin(
        context: Context,
        provider: CloudProvider,
        clientId: String,
        clientSecret: String = "",
    ): Result<String> = runCatching {
        val trimmedId = clientId.trim()
        val trimmedSecret = clientSecret.trim()
        require(trimmedId.isNotBlank()) {
            "Enter your ${provider.displayName} Client ID first"
        }
        if (provider.requiresClientSecret) {
            require(trimmedSecret.isNotBlank()) {
                "Enter your ${provider.displayName} Client Secret first"
            }
        }
        CloudStorageStore.saveClientConfig(context, provider, trimmedId, trimmedSecret)

        val redirectUri = CloudOAuthCallbackServer.startForProvider(context, provider)
        val state = randomUrlSafe(STATE_BYTES)
        val verifier = randomUrlSafe(PKCE_VERIFIER_BYTES)
        val challenge = pkceChallenge(verifier)

        CloudStorageStore.savePendingOAuthAttempt(
            context,
            PendingOAuthAttempt(
                provider = provider,
                state = state,
                codeVerifier = verifier,
                redirectUri = redirectUri,
                clientId = trimmedId,
                clientSecret = trimmedSecret,
                issuedAtMs = System.currentTimeMillis(),
            ),
        )

        val authUrl = buildAuthorizeUrl(
            provider = provider,
            clientId = trimmedId,
            hasClientSecret = trimmedSecret.isNotBlank(),
            redirectUri = redirectUri,
            state = state,
            codeChallenge = challenge,
        )
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        redirectUri
    }

    suspend fun handleDeepLink(context: Context, data: Uri?): Result<CloudSession?> {
        if (data == null) return Result.failure(IOException("Missing redirect URI"))
        val path = data.pathSegments.firstOrNull().orEmpty()
        if (path == "return") {
            return Result.success(null)
        }
        val provider = CloudProvider.fromId(path)
        val params = LinkedHashMap<String, String>()
        data.queryParameterNames.forEach { key ->
            params[key] = data.getQueryParameter(key).orEmpty()
        }
        data.fragment?.split('&')?.forEach { part ->
            val idx = part.indexOf('=')
            if (idx > 0) {
                val k = Uri.decode(part.substring(0, idx))
                val v = Uri.decode(part.substring(idx + 1))
                params.putIfAbsent(k, v)
            }
        }
        return completeCallbackParams(context, provider, params)
    }

    @Suppress("ReturnCount")
    suspend fun completeCallbackParams(
        context: Context,
        expectedProvider: CloudProvider?,
        params: Map<String, String>,
    ): Result<CloudSession> = withContext(Dispatchers.IO) {
        runCatching {
            val error = params["error"]?.takeIf { it.isNotBlank() }
            if (error != null) {
                CloudStorageStore.clearPendingOAuthAttempt(context)
                val desc = params["error_description"]?.takeIf { it.isNotBlank() }
                throw IOException(if (desc != null) "$error: $desc" else "Sign-in cancelled ($error)")
            }
            val returnedState = params["state"]
            val attempt = CloudStorageStore.consumePendingOAuthAttempt(
                context = context,
                expectedProvider = expectedProvider,
                returnedState = returnedState,
            ) ?: throw IOException("Sign-in session expired or state check failed. Please try again.")

            val provider = attempt.provider
            val session = when (provider) {
                CloudProvider.GOOGLE_DRIVE -> exchangeGoogleCode(requireCode(params), attempt)
                CloudProvider.DROPBOX -> exchangeDropboxCode(requireCode(params), attempt)
                CloudProvider.ONEDRIVE -> exchangeOneDriveCode(requireCode(params), attempt)
                CloudProvider.PCLOUD -> completePcloudCallback(params, attempt)
                CloudProvider.MEGA -> throw IOException("MEGA signs in directly without browser OAuth")
            }
            CloudStorageStore.saveSession(context, session)
            session
        }
    }

    suspend fun refreshIfNeeded(context: Context, session: CloudSession): CloudSession =
        withContext(Dispatchers.IO) {
            if (session.refreshToken.isBlank() || session.expiresAtMs <= 0L) return@withContext session
            if (System.currentTimeMillis() + REFRESH_BUFFER_MS < session.expiresAtMs) return@withContext session
            val clientId = CloudStorageStore.getClientId(context, session.provider)
            val clientSecret = CloudStorageStore.getClientSecret(context, session.provider)
            if (clientId.isBlank()) return@withContext session
            val refreshed = when (session.provider) {
                CloudProvider.GOOGLE_DRIVE -> refreshGoogleToken(session, clientId, clientSecret)
                CloudProvider.DROPBOX -> refreshDropboxToken(session, clientId)
                CloudProvider.ONEDRIVE -> refreshOneDriveToken(session, clientId, clientSecret)
                else -> null
            } ?: return@withContext session
            CloudStorageStore.saveSession(context, refreshed)
            refreshed
        }

    private fun requireCode(params: Map<String, String>): String {
        val code = params["code"].orEmpty().trim()
        require(code.isNotBlank()) { "Authorization code missing from browser redirect" }
        return code
    }

    private fun buildAuthorizeUrl(
        provider: CloudProvider,
        clientId: String,
        hasClientSecret: Boolean,
        redirectUri: String,
        state: String,
        codeChallenge: String,
    ): String {
        fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
        return when (provider) {
            CloudProvider.GOOGLE_DRIVE -> buildString {
                append(GOOGLE_AUTH_URL)
                append("?client_id=").append(enc(clientId))
                append("&redirect_uri=").append(enc(redirectUri))
                append("&response_type=code")
                append("&scope=").append(
                    enc("https://www.googleapis.com/auth/drive.readonly https://www.googleapis.com/auth/userinfo.email"),
                )
                append("&access_type=offline")
                append("&prompt=consent")
                append("&code_challenge=").append(enc(codeChallenge))
                append("&code_challenge_method=S256")
                append("&state=").append(enc(state))
            }
            CloudProvider.DROPBOX -> buildString {
                append(DROPBOX_AUTH_URL)
                append("?client_id=").append(enc(clientId))
                append("&redirect_uri=").append(enc(redirectUri))
                append("&response_type=code")
                append("&token_access_type=offline")
                append("&code_challenge=").append(enc(codeChallenge))
                append("&code_challenge_method=S256")
                append("&state=").append(enc(state))
            }
            CloudProvider.ONEDRIVE -> buildString {
                append(ONEDRIVE_AUTH_URL)
                append("?client_id=").append(enc(clientId))
                append("&redirect_uri=").append(enc(redirectUri))
                append("&response_type=code")
                append("&scope=").append(enc(ONEDRIVE_SCOPES))
                append("&response_mode=query")
                append("&code_challenge=").append(enc(codeChallenge))
                append("&code_challenge_method=S256")
                append("&state=").append(enc(state))
            }
            CloudProvider.PCLOUD -> buildString {
                append(PCLOUD_AUTH_URL)
                append("?client_id=").append(enc(clientId))
                append("&redirect_uri=").append(enc(redirectUri))
                append("&response_type=").append(if (hasClientSecret) "code" else "token")
                append("&state=").append(enc(state))
            }
            CloudProvider.MEGA -> error("MEGA uses direct API sign-in")
        }
    }

    private fun exchangeGoogleCode(code: String, attempt: PendingOAuthAttempt): CloudSession {
        val form = FormBody.Builder()
            .add("client_id", attempt.clientId)
            .add("code", code)
            .add("code_verifier", attempt.codeVerifier)
            .add("redirect_uri", attempt.redirectUri)
            .add("grant_type", "authorization_code")
        if (attempt.clientSecret.isNotBlank()) {
            form.add("client_secret", attempt.clientSecret)
        }
        val json = postFormJson(GOOGLE_TOKEN_URL, form.build())
        val accessToken = json.optString("access_token")
        require(accessToken.isNotBlank()) {
            json.optString("error_description").ifBlank { "Google Drive did not return an access token" }
        }
        val refreshToken = json.optString("refresh_token")
        val expiresIn = json.optLong("expires_in", 3600L)
        val (email, quota) = fetchGoogleAbout(accessToken)
        return CloudSession(
            provider = CloudProvider.GOOGLE_DRIVE,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = System.currentTimeMillis() + expiresIn * MILLIS_PER_SECOND,
            accountLabel = email,
            quotaUsedBytes = quota.usedBytes,
            quotaTotalBytes = quota.totalBytes,
        )
    }

    private fun refreshGoogleToken(
        session: CloudSession,
        clientId: String,
        clientSecret: String,
    ): CloudSession? = runCatching {
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("refresh_token", session.refreshToken)
            .add("grant_type", "refresh_token")
        if (clientSecret.isNotBlank()) {
            form.add("client_secret", clientSecret)
        }
        val json = postFormJson(GOOGLE_TOKEN_URL, form.build())
        val accessToken = json.optString("access_token")
        if (accessToken.isBlank()) return@runCatching null
        val expiresIn = json.optLong("expires_in", 3600L)
        session.copy(
            accessToken = accessToken,
            expiresAtMs = System.currentTimeMillis() + expiresIn * MILLIS_PER_SECOND,
        )
    }.getOrNull()

    private fun fetchGoogleAbout(accessToken: String): Pair<String, CloudQuota> = runCatching {
        val req = Request.Builder()
            .url(GOOGLE_ABOUT_URL)
            .header("Authorization", "Bearer $accessToken")
            .build()
        networkHelper.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching "" to CloudQuota()
            val obj = JSONObject(resp.body?.string().orEmpty())
            val user = obj.optJSONObject("user")
            val label = user?.optString("emailAddress").orEmpty()
                .ifBlank { user?.optString("displayName").orEmpty() }
            val qObj = obj.optJSONObject("storageQuota")
            val used = qObj?.optString("usage")?.toLongOrNull() ?: -1L
            val total = qObj?.optString("limit")?.toLongOrNull() ?: -1L
            label to CloudQuota(used, total)
        }
    }.getOrDefault("" to CloudQuota())

    private fun exchangeDropboxCode(code: String, attempt: PendingOAuthAttempt): CloudSession {
        val form = FormBody.Builder()
            .add("client_id", attempt.clientId)
            .add("code", code)
            .add("code_verifier", attempt.codeVerifier)
            .add("redirect_uri", attempt.redirectUri)
            .add("grant_type", "authorization_code")
            .build()
        val json = postFormJson(DROPBOX_TOKEN_URL, form)
        val accessToken = json.optString("access_token")
        require(accessToken.isNotBlank()) {
            json.optString("error_description").ifBlank { "Dropbox did not return an access token" }
        }
        val refreshToken = json.optString("refresh_token")
        val expiresIn = json.optLong("expires_in", 14400L)
        val email = fetchDropboxEmail(accessToken)
        val quota = fetchDropboxQuota(accessToken)
        return CloudSession(
            provider = CloudProvider.DROPBOX,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = System.currentTimeMillis() + expiresIn * MILLIS_PER_SECOND,
            accountLabel = email,
            quotaUsedBytes = quota.usedBytes,
            quotaTotalBytes = quota.totalBytes,
        )
    }

    private fun refreshDropboxToken(session: CloudSession, clientId: String): CloudSession? =
        runCatching {
            val form = FormBody.Builder()
                .add("client_id", clientId)
                .add("refresh_token", session.refreshToken)
                .add("grant_type", "refresh_token")
                .build()
            val json = postFormJson(DROPBOX_TOKEN_URL, form)
            val accessToken = json.optString("access_token")
            if (accessToken.isBlank()) return@runCatching null
            val expiresIn = json.optLong("expires_in", 14400L)
            session.copy(
                accessToken = accessToken,
                expiresAtMs = System.currentTimeMillis() + expiresIn * MILLIS_PER_SECOND,
            )
        }.getOrNull()

    private fun fetchDropboxEmail(accessToken: String): String = runCatching {
        val req = Request.Builder()
            .url(DROPBOX_ACCOUNT_URL)
            .header("Authorization", "Bearer $accessToken")
            .post("null".toRequestBody(jsonMediaType))
            .build()
        networkHelper.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching ""
            val obj = JSONObject(resp.body?.string().orEmpty())
            obj.optString("email").ifBlank {
                obj.optJSONObject("name")?.optString("display_name").orEmpty()
            }
        }
    }.getOrDefault("")

    private fun fetchDropboxQuota(accessToken: String): CloudQuota = runCatching {
        val req = Request.Builder()
            .url(DROPBOX_SPACE_URL)
            .header("Authorization", "Bearer $accessToken")
            .post("null".toRequestBody(jsonMediaType))
            .build()
        networkHelper.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching CloudQuota()
            val obj = JSONObject(resp.body?.string().orEmpty())
            val used = obj.optLong("used", -1L)
            val total = obj.optJSONObject("allocation")?.optLong("allocated", -1L) ?: -1L
            CloudQuota(used, total)
        }
    }.getOrDefault(CloudQuota())

    private fun exchangeOneDriveCode(code: String, attempt: PendingOAuthAttempt): CloudSession {
        val form = FormBody.Builder()
            .add("client_id", attempt.clientId)
            .add("code", code)
            .add("code_verifier", attempt.codeVerifier)
            .add("redirect_uri", attempt.redirectUri)
            .add("grant_type", "authorization_code")
            .add("scope", ONEDRIVE_SCOPES)
        if (attempt.clientSecret.isNotBlank()) {
            form.add("client_secret", attempt.clientSecret)
        }
        val json = postFormJson(ONEDRIVE_TOKEN_URL, form.build())
        val accessToken = json.optString("access_token")
        require(accessToken.isNotBlank()) {
            json.optString("error_description").ifBlank { "OneDrive did not return an access token" }
        }
        val refreshToken = json.optString("refresh_token")
        val expiresIn = json.optLong("expires_in", 3600L)
        val (driveId, label, quota) = fetchOneDriveAccount(accessToken)
        return CloudSession(
            provider = CloudProvider.ONEDRIVE,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = System.currentTimeMillis() + expiresIn * MILLIS_PER_SECOND,
            accountLabel = label,
            apiHost = driveId,
            quotaUsedBytes = quota.usedBytes,
            quotaTotalBytes = quota.totalBytes,
        )
    }

    private fun refreshOneDriveToken(
        session: CloudSession,
        clientId: String,
        clientSecret: String,
    ): CloudSession? = runCatching {
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("refresh_token", session.refreshToken)
            .add("grant_type", "refresh_token")
            .add("scope", ONEDRIVE_SCOPES)
        if (clientSecret.isNotBlank()) {
            form.add("client_secret", clientSecret)
        }
        val json = postFormJson(ONEDRIVE_TOKEN_URL, form.build())
        val accessToken = json.optString("access_token")
        if (accessToken.isBlank()) return@runCatching null
        val expiresIn = json.optLong("expires_in", 3600L)
        session.copy(
            accessToken = accessToken,
            refreshToken = json.optString("refresh_token").ifBlank { session.refreshToken },
            expiresAtMs = System.currentTimeMillis() + expiresIn * MILLIS_PER_SECOND,
        )
    }.getOrNull()

    private fun fetchOneDriveAccount(accessToken: String): Triple<String, String, CloudQuota> {
        var driveId = ""
        var label = ""
        var quota = CloudQuota()
        runCatching {
            val req = Request.Builder()
                .url(ONEDRIVE_DRIVE_URL)
                .header("Authorization", "Bearer $accessToken")
                .build()
            networkHelper.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val obj = JSONObject(resp.body?.string().orEmpty())
                driveId = obj.optString("id")
                val user = obj.optJSONObject("owner")?.optJSONObject("user")
                label = user?.optString("email").orEmpty()
                    .ifBlank { user?.optString("displayName").orEmpty() }
                val qObj = obj.optJSONObject("quota")
                if (qObj != null) {
                    quota = CloudQuota(
                        usedBytes = qObj.optLong("used", -1L),
                        totalBytes = qObj.optLong("total", -1L),
                    )
                }
            }
        }
        if (label.isBlank()) {
            runCatching {
                val req = Request.Builder()
                    .url(ONEDRIVE_ME_URL)
                    .header("Authorization", "Bearer $accessToken")
                    .build()
                networkHelper.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val obj = JSONObject(resp.body?.string().orEmpty())
                    label = obj.optString("mail")
                        .ifBlank { obj.optString("userPrincipalName") }
                        .ifBlank { obj.optString("displayName") }
                }
            }
        }
        return Triple(driveId, label, quota)
    }

    private fun completePcloudCallback(
        params: Map<String, String>,
        attempt: PendingOAuthAttempt,
    ): CloudSession {
        val rawHost = params["hostname"].orEmpty().trim().lowercase()
        val apiHost = if (rawHost.isNotBlank() && isValidPcloudHost(rawHost)) {
            rawHost
        } else {
            PCLOUD_DEFAULT_HOST
        }
        val directToken = params["access_token"].orEmpty().trim()
        val accessToken = if (directToken.isNotBlank()) {
            directToken
        } else {
            val code = requireCode(params)
            require(attempt.clientSecret.isNotBlank()) {
                "pCloud returned an authorization code; enter your Client Secret or leave it blank for token flow"
            }
            val form = FormBody.Builder()
                .add("client_id", attempt.clientId)
                .add("client_secret", attempt.clientSecret)
                .add("code", code)
                .build()
            val json = postFormJson("https://$apiHost/oauth2_token", form)
            val token = json.optString("access_token")
            require(token.isNotBlank()) {
                json.optString("error").ifBlank { "pCloud did not return an access token" }
            }
            token
        }
        val (email, quota) = fetchPcloudUserInfo(apiHost, accessToken)
        return CloudSession(
            provider = CloudProvider.PCLOUD,
            accessToken = accessToken,
            accountLabel = email,
            apiHost = apiHost,
            quotaUsedBytes = quota.usedBytes,
            quotaTotalBytes = quota.totalBytes,
        )
    }

    private fun fetchPcloudUserInfo(apiHost: String, accessToken: String): Pair<String, CloudQuota> =
        runCatching {
            val req = Request.Builder()
                .url("https://$apiHost/userinfo")
                .header("Authorization", "Bearer $accessToken")
                .build()
            networkHelper.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching "" to CloudQuota()
                val obj = JSONObject(resp.body?.string().orEmpty())
                if (obj.optInt("result", -1) != 0) return@runCatching "" to CloudQuota()
                val email = obj.optString("email")
                val used = obj.optLong("usedquota", -1L)
                val total = obj.optLong("quota", -1L)
                email to CloudQuota(used, total)
            }
        }.getOrDefault("" to CloudQuota())

    private fun postFormJson(url: String, body: FormBody): JSONObject {
        val req = Request.Builder().url(url).post(body).build()
        networkHelper.client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val obj = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
            if (!resp.isSuccessful) {
                val msg = obj.optString("error_description")
                    .ifBlank { obj.optString("error") }
                    .ifBlank { "HTTP ${resp.code}" }
                throw IOException(msg)
            }
            return obj
        }
    }

    private fun randomUrlSafe(byteCount: Int): String {
        val bytes = ByteArray(byteCount).also { secureRandom.nextBytes(it) }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun pkceChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}
