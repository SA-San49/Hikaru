package eu.kanade.tachiyomi.data.sync.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.network.NetworkHelper
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import logcat.logcat
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.i18n.sy.SYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private data class DriveAppDataFile(
    val id: String,
    val name: String,
    val deviceId: String,
)

class GoogleDriveSyncService(context: Context, json: Json, syncPreferences: SyncPreferences) : SyncService(
    context,
    json,
    syncPreferences,
) {
    constructor(context: Context) : this(
        context,
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        },
        Injekt.get<SyncPreferences>(),
    )

    enum class DeleteSyncDataStatus {
        NOT_INITIALIZED,
        NO_FILES,
        SUCCESS,
        ERROR,
    }

    private val remoteFileName = "Hikaru_sync.proto.gz"
    private val legacyRemoteFileName = "AniZen_sync.proto.gz"

    private val googleDriveService: GoogleDriveService = Injekt.get()
    private val networkHelper: NetworkHelper = Injekt.get()
    private val protoBuf: ProtoBuf = Injekt.get()

    override suspend fun doSync(syncData: SyncData): Backup? {
        beforeSync()

        try {
            val remoteSData = pullSyncData()

            if (remoteSData != null) {
                val localDeviceId = syncPreferences.uniqueDeviceID()
                val lastSyncDeviceId = remoteSData.deviceId

                logcat(LogPriority.DEBUG, "SyncService") {
                    "Local device ID: $localDeviceId, Last sync device ID: $lastSyncDeviceId"
                }

                return if (lastSyncDeviceId == localDeviceId) {
                    pushSyncData(syncData)
                    syncData.backup
                } else {
                    val mergedSyncData = mergeSyncData(syncData, remoteSData)
                    pushSyncData(mergedSyncData)
                    mergedSyncData.backup
                }
            }

            pushSyncData(syncData)
            return syncData.backup
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, "SyncService") { "Error syncing: ${e.message}" }
            return null
        }
    }

    private suspend fun beforeSync() {
        googleDriveService.refreshToken()
    }

    private fun requireAccessToken(): String {
        val token = googleDriveService.currentAccessToken()
        if (token.isBlank()) {
            throw IOException(context.stringResource(SYMR.strings.google_drive_not_signed_in))
        }
        return token
    }

    private suspend fun pullSyncData(): SyncData? = withIOContext {
        val accessToken = requireAccessToken()
        val fileList = getAppDataFileList(accessToken).ifEmpty {
            getAppDataFileList(accessToken, legacyRemoteFileName)
        }
        if (fileList.isEmpty()) {
            logcat(LogPriority.INFO) { "No files found in app data" }
            return@withIOContext null
        }

        val target = fileList[0]
        logcat(LogPriority.DEBUG) { "Google Drive File ID: ${target.id}" }

        try {
            val req = Request.Builder()
                .url("$DRIVE_FILES_URL/${enc(target.id)}?alt=media")
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()
            networkHelper.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code}: ${resp.body.string().take(MAX_ERROR_CHARS)}")
                }
                GZIPInputStream(resp.body.byteStream()).use { gzipInputStream ->
                    val byteArray = gzipInputStream.readBytes()
                    val backup = protoBuf.decodeFromByteArray(Backup.serializer(), byteArray)
                    SyncData(deviceId = target.deviceId, backup = backup)
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e) { "Error downloading file" }
            throw IOException("Failed to download sync data: ${e.message}", e)
        }
    }

    private suspend fun pushSyncData(syncData: SyncData) = withIOContext {
        val accessToken = requireAccessToken()
        val fileList = getAppDataFileList(accessToken).ifEmpty {
            getAppDataFileList(accessToken, legacyRemoteFileName)
        }
        val backup = syncData.backup ?: return@withIOContext

        val byteArray = protoBuf.encodeToByteArray(Backup.serializer(), backup)
        if (byteArray.isEmpty()) {
            throw IllegalStateException(context.stringResource(MR.strings.empty_backup_error))
        }

        val gzipBytes = ByteArrayOutputStream().use { bos ->
            GZIPOutputStream(bos).use { gzip -> gzip.write(byteArray) }
            bos.toByteArray()
        }

        val existingFileId = fileList.firstOrNull()?.id
        val metadata = JSONObject().apply {
            put("name", remoteFileName)
            put("mimeType", OCTET_STREAM_MIME)
            put("appProperties", JSONObject().put("deviceId", syncData.deviceId))
            if (existingFileId == null) {
                put("parents", JSONArray().put("appDataFolder"))
            }
        }

        val boundary = "hikaru_sync_${System.currentTimeMillis()}"
        val multipartBytes = buildMultipartRelatedBody(boundary, metadata.toString(), gzipBytes)
        val body = multipartBytes.toRequestBody("multipart/related; boundary=$boundary".toMediaType())

        val req = if (existingFileId != null) {
            Request.Builder()
                .url("$DRIVE_UPLOAD_URL/${enc(existingFileId)}?uploadType=multipart&fields=id")
                .header("Authorization", "Bearer $accessToken")
                .patch(body)
                .build()
        } else {
            Request.Builder()
                .url("$DRIVE_UPLOAD_URL?uploadType=multipart&fields=id")
                .header("Authorization", "Bearer $accessToken")
                .post(body)
                .build()
        }

        networkHelper.client.newCall(req).execute().use { resp ->
            val respBody = resp.body.string()
            if (!resp.isSuccessful) {
                throw IOException("Failed to upload sync data (HTTP ${resp.code}): ${respBody.take(MAX_ERROR_CHARS)}")
            }
            val uploadedId = runCatching { JSONObject(respBody).optString("id") }.getOrDefault(existingFileId.orEmpty())
            logcat(LogPriority.DEBUG) {
                if (existingFileId != null) {
                    "Updated existing sync data file in Google Drive with file ID: $uploadedId"
                } else {
                    "Created new sync data file in Google Drive with file ID: $uploadedId"
                }
            }
        }
    }

    private fun buildMultipartRelatedBody(
        boundary: String,
        metadataJson: String,
        gzipBytes: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val crlf = "\r\n"
        out.write("--$boundary$crlf".toByteArray(Charsets.UTF_8))
        out.write("Content-Type: application/json; charset=UTF-8$crlf$crlf".toByteArray(Charsets.UTF_8))
        out.write(metadataJson.toByteArray(Charsets.UTF_8))
        out.write("$crlf--$boundary$crlf".toByteArray(Charsets.UTF_8))
        out.write("Content-Type: $OCTET_STREAM_MIME$crlf$crlf".toByteArray(Charsets.UTF_8))
        out.write(gzipBytes)
        out.write("$crlf--$boundary--$crlf".toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }

    private fun getAppDataFileList(
        accessToken: String,
        fileName: String = remoteFileName,
    ): List<DriveAppDataFile> {
        return try {
            val query = "trashed = false and name = '$fileName'"
            val url = buildString {
                append(DRIVE_FILES_URL)
                append("?spaces=appDataFolder")
                append("&q=").append(enc(query))
                append("&fields=").append(enc("files(id,name,createdTime,appProperties)"))
            }
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()
            networkHelper.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    logcat(LogPriority.ERROR) { "Failed listing appDataFolder: HTTP ${resp.code}" }
                    return emptyList()
                }
                val root = JSONObject(resp.body.string())
                val arr = root.optJSONArray("files") ?: JSONArray()
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("id")
                        if (id.isBlank()) continue
                        val appProps = obj.optJSONObject("appProperties")
                        add(
                            DriveAppDataFile(
                                id = id,
                                name = obj.optString("name"),
                                deviceId = appProps?.optString("deviceId").orEmpty(),
                            ),
                        )
                    }
                }.also { list ->
                    logcat { "AppData folder file list: $list" }
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e) { "Error no sync data found in appData folder" }
            emptyList()
        }
    }

    suspend fun deleteSyncDataFromGoogleDrive(): DeleteSyncDataStatus {
        if (!googleDriveService.isSignedIn()) {
            logcat(LogPriority.ERROR) { "Google Drive service not initialized" }
            return DeleteSyncDataStatus.NOT_INITIALIZED
        }
        googleDriveService.refreshToken()

        return withIOContext {
            try {
                val accessToken = requireAccessToken()
                val appDataFileList = (
                    getAppDataFileList(accessToken) +
                        getAppDataFileList(accessToken, legacyRemoteFileName)
                    ).distinctBy { it.id }

                if (appDataFileList.isEmpty()) {
                    this@GoogleDriveSyncService
                        .logcat(LogPriority.DEBUG) { "No sync data file found in appData folder of Google Drive" }
                    DeleteSyncDataStatus.NO_FILES
                } else {
                    for (file in appDataFileList) {
                        val req = Request.Builder()
                            .url("$DRIVE_FILES_URL/${enc(file.id)}")
                            .header("Authorization", "Bearer $accessToken")
                            .delete()
                            .build()
                        networkHelper.client.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful && resp.code != HTTP_NOT_FOUND) {
                                throw IOException("Failed deleting ${file.id}: HTTP ${resp.code}")
                            }
                        }
                        this@GoogleDriveSyncService.logcat(
                            LogPriority.DEBUG,
                        ) { "Deleted sync data file in appData folder of Google Drive with file ID: ${file.id}" }
                    }
                    DeleteSyncDataStatus.SUCCESS
                }
            } catch (e: Exception) {
                this@GoogleDriveSyncService.logcat(LogPriority.ERROR, throwable = e) {
                    "Error occurred while interacting with Google Drive"
                }
                DeleteSyncDataStatus.ERROR
            }
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        private const val DRIVE_FILES_URL = "https://www.googleapis.com/drive/v3/files"
        private const val DRIVE_UPLOAD_URL = "https://www.googleapis.com/upload/drive/v3/files"
        private const val OCTET_STREAM_MIME = "application/octet-stream"
        private const val HTTP_NOT_FOUND = 404
        private const val MAX_ERROR_CHARS = 300
    }
}

@Suppress("TooManyFunctions")
class GoogleDriveService(private val context: Context) {

    private data class PendingSyncOAuth(
        val state: String,
        val codeVerifier: String,
        val redirectUri: String,
    )

    companion object {
        const val DONE_DEEP_LINK_SCHEME = "eu.kanade.google.oauth"
        private const val DONE_DEEP_LINK = "eu.kanade.google.oauth://done"
        private const val GOOGLE_AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
        private const val GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token"
        private const val SYNC_SCOPES =
            "https://www.googleapis.com/auth/drive.file https://www.googleapis.com/auth/drive.appdata"
        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val DEFAULT_LOOPBACK_PORT = 53682
        private const val OAUTH_STATE_TTL_MS = 10 * 60 * 1000L
        private const val AUTO_SHUTDOWN_MS = 10 * 60 * 1000L
        private const val POST_RESPONSE_SHUTDOWN_MS = 3_000L
        private const val OAUTH_STATE_BYTES = 32
        private const val PKCE_VERIFIER_BYTES = 48
        private const val SOCKET_TIMEOUT_MS = 10_000
    }

    private val syncPreferences: SyncPreferences = Injekt.get()
    private val networkHelper: NetworkHelper = Injekt.get()
    private val secureRandom = SecureRandom()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var pendingAttempt: PendingSyncOAuth? = null

    @Volatile
    private var callbackServer: SyncLoopbackServer? = null

    @Volatile
    private var timeoutJob: Job? = null

    fun isSignedIn(): Boolean =
        syncPreferences.googleDriveRefreshToken().get().isNotBlank() ||
            syncPreferences.googleDriveAccessToken().get().isNotBlank()

    fun currentAccessToken(): String = syncPreferences.googleDriveAccessToken().get()

    private fun resolveClientCredentials(): Pair<String, String> {
        val clientId = BuildConfig.GOOGLE_DRIVE_CLIENT_ID.trim()
        val clientSecret = BuildConfig.GOOGLE_DRIVE_CLIENT_SECRET.trim()
        if (clientId.isBlank()) {
            throw IllegalStateException("Google Drive credentials are not configured in this build.")
        }
        return clientId to clientSecret
    }

    fun getSignInIntent(): Intent {
        val authorizationUrl = generateAuthorizationUrl()
        return Intent(Intent.ACTION_VIEW).apply {
            data = Uri.parse(authorizationUrl)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun generateAuthorizationUrl(): String {
        val (clientId, _) = resolveClientCredentials()
        val redirectUri = startLoopbackCallbackServer()

        val state = randomUrlSafe(OAUTH_STATE_BYTES)
        val codeVerifier = randomUrlSafe(PKCE_VERIFIER_BYTES)
        val codeChallenge = pkceChallenge(codeVerifier)

        pendingAttempt = PendingSyncOAuth(
            state = state,
            codeVerifier = codeVerifier,
            redirectUri = redirectUri,
        )
        syncPreferences.googleDriveOAuthState().set(state)
        syncPreferences.googleDriveOAuthStateIssuedAt().set(System.currentTimeMillis())

        return buildString {
            append(GOOGLE_AUTH_URL)
            append("?client_id=").append(enc(clientId))
            append("&redirect_uri=").append(enc(redirectUri))
            append("&response_type=code")
            append("&scope=").append(enc(SYNC_SCOPES))
            append("&access_type=offline")
            append("&prompt=consent")
            append("&state=").append(enc(state))
            append("&code_challenge=").append(enc(codeChallenge))
            append("&code_challenge_method=S256")
        }
    }

    @Synchronized
    private fun startLoopbackCallbackServer(): String {
        stopCallbackServer()
        val created = try {
            SyncLoopbackServer(DEFAULT_LOOPBACK_PORT).also {
                it.start(SOCKET_TIMEOUT_MS, false)
            }
        } catch (_: Exception) {
            SyncLoopbackServer(0).also {
                it.start(SOCKET_TIMEOUT_MS, false)
            }
        }
        callbackServer = created
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(AUTO_SHUTDOWN_MS)
            synchronized(this@GoogleDriveService) {
                if (callbackServer === created) {
                    stopCallbackServer()
                }
            }
        }
        return "http://$LOOPBACK_HOST:${created.listeningPort}/"
    }

    @Synchronized
    private fun stopCallbackServer() {
        timeoutJob?.cancel()
        timeoutJob = null
        runCatching { callbackServer?.stop() }
        callbackServer = null
    }

    private fun scheduleServerShutdown(target: SyncLoopbackServer) {
        scope.launch {
            delay(POST_RESPONSE_SHUTDOWN_MS)
            synchronized(this@GoogleDriveService) {
                if (callbackServer === target) {
                    stopCallbackServer()
                }
            }
        }
    }

    fun consumeOAuthState(candidate: String?): Boolean {
        val expected = syncPreferences.googleDriveOAuthState().get()
        val issuedAt = syncPreferences.googleDriveOAuthStateIssuedAt().get()
        syncPreferences.googleDriveOAuthState().set("")
        syncPreferences.googleDriveOAuthStateIssuedAt().set(0L)
        if (expected.isEmpty() || candidate.isNullOrEmpty()) {
            return false
        }
        if (System.currentTimeMillis() - issuedAt > OAUTH_STATE_TTL_MS) {
            return false
        }
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            candidate.toByteArray(Charsets.UTF_8),
        )
    }

    internal suspend fun refreshToken() = withIOContext {
        val refreshToken = syncPreferences.googleDriveRefreshToken().get()
        if (refreshToken.isBlank()) {
            throw IOException(context.stringResource(SYMR.strings.google_drive_not_signed_in))
        }
        val (clientId, clientSecret) = resolveClientCredentials()
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("refresh_token", refreshToken)
            .add("grant_type", "refresh_token")
        if (clientSecret.isNotBlank()) {
            form.add("client_secret", clientSecret)
        }
        val req = Request.Builder()
            .url(GOOGLE_TOKEN_URL)
            .post(form.build())
            .build()

        try {
            networkHelper.client.newCall(req).execute().use { resp ->
                val raw = resp.body.string()
                val json = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
                if (!resp.isSuccessful) {
                    val errorCode = json.optString("error")
                    val errorDesc = json.optString("error_description").ifBlank { errorCode }
                    if (errorCode == "invalid_grant") {
                        this@GoogleDriveService.logcat(LogPriority.ERROR) {
                            "Refresh token is invalid, prompt user to sign in again"
                        }
                    } else {
                        this@GoogleDriveService.logcat(LogPriority.ERROR) {
                            "Failed to refresh access token: $errorDesc"
                        }
                    }
                    throw IOException(errorDesc.ifBlank { "HTTP ${resp.code}" })
                }
                val newAccessToken = json.optString("access_token")
                if (newAccessToken.isBlank()) {
                    throw IOException("Google did not return an access token")
                }
                syncPreferences.googleDriveAccessToken().set(newAccessToken)
                val newRefreshToken = json.optString("refresh_token")
                if (newRefreshToken.isNotBlank()) {
                    syncPreferences.googleDriveRefreshToken().set(newRefreshToken)
                }
            }
        } catch (e: IOException) {
            this@GoogleDriveService.logcat(LogPriority.ERROR, throwable = e) {
                "Failed to refresh access token"
            }
            throw e
        }
    }

    fun handleAuthorizationCode(
        authorizationCode: String,
        activity: Activity,
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit,
    ) {
        try {
            val attempt = pendingAttempt
            pendingAttempt = null
            exchangeAuthorizationCode(
                authorizationCode = authorizationCode,
                redirectUri = attempt?.redirectUri.orEmpty(),
                codeVerifier = attempt?.codeVerifier.orEmpty(),
            )
            activity.runOnUiThread { onSuccess() }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e) { "Failed to handle authorization code" }
            activity.runOnUiThread { onFailure(e.localizedMessage ?: "Unknown error") }
        }
    }

    private fun exchangeAuthorizationCode(
        authorizationCode: String,
        redirectUri: String,
        codeVerifier: String,
    ) {
        val (clientId, clientSecret) = resolveClientCredentials()
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("code", authorizationCode)
            .add("grant_type", "authorization_code")
        if (redirectUri.isNotBlank()) {
            form.add("redirect_uri", redirectUri)
        }
        if (codeVerifier.isNotBlank()) {
            form.add("code_verifier", codeVerifier)
        }
        if (clientSecret.isNotBlank()) {
            form.add("client_secret", clientSecret)
        }
        val req = Request.Builder()
            .url(GOOGLE_TOKEN_URL)
            .post(form.build())
            .build()

        networkHelper.client.newCall(req).execute().use { resp ->
            val raw = resp.body.string()
            val json = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
            if (!resp.isSuccessful) {
                val msg = json.optString("error_description")
                    .ifBlank { json.optString("error") }
                    .ifBlank { "HTTP ${resp.code}" }
                throw IOException(msg)
            }
            val accessToken = json.optString("access_token")
            if (accessToken.isBlank()) {
                throw IOException("Google did not return an access token")
            }
            val refreshToken = json.optString("refresh_token")
            syncPreferences.googleDriveAccessToken().set(accessToken)
            if (refreshToken.isNotBlank()) {
                syncPreferences.googleDriveRefreshToken().set(refreshToken)
            }
        }
    }

    private inner class SyncLoopbackServer(port: Int) : NanoHTTPD(LOOPBACK_HOST, port) {
        @Suppress("ReturnCount")
        override fun serve(session: IHTTPSession): Response {
            val path = session.uri.orEmpty()
            if (path == "/favicon.ico") {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "")
            }
            val params = session.parameters.mapValues { it.value.firstOrNull().orEmpty() }
            val returnedError = params["error_description"]?.ifBlank { null } ?: params["error"]
            val returnedCode = params["code"]
            val returnedState = params["state"]
            val attempt = pendingAttempt
            pendingAttempt = null
            scheduleServerShutdown(this)

            if (!returnedError.isNullOrBlank()) {
                return outcomeResponse(
                    isSuccess = false,
                    message = returnedError,
                )
            }
            if (!consumeOAuthState(returnedState) || attempt == null || returnedCode.isNullOrBlank()) {
                return outcomeResponse(
                    isSuccess = false,
                    message = "Invalid or expired sign-in attempt",
                )
            }
            return try {
                exchangeAuthorizationCode(
                    authorizationCode = returnedCode,
                    redirectUri = attempt.redirectUri,
                    codeVerifier = attempt.codeVerifier,
                )
                outcomeResponse(
                    isSuccess = true,
                    message = "Google Drive Sync connected. Returning to Hikaru...",
                )
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, throwable = e) { "Google Drive sync code exchange failed" }
                outcomeResponse(
                    isSuccess = false,
                    message = e.message ?: "Sign-in failed",
                )
            }
        }

        private fun outcomeResponse(isSuccess: Boolean, message: String): Response {
            val redirectUrl = if (isSuccess) {
                "$DONE_DEEP_LINK?status=ok"
            } else {
                "$DONE_DEEP_LINK?status=error&error=${enc(message)}"
            }
            val safeTitle = if (isSuccess) "Connected to Google Drive" else "Google Drive sign-in failed"
            val safeMsg = htmlEscape(message)
            val badgeColor = if (isSuccess) "#16a34a" else "#dc2626"
            val badgeText = if (isSuccess) "Success" else "Sign-in issue"
            val html = """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8" />
                  <meta name="viewport" content="width=device-width,initial-scale=1" />
                  <title>$safeTitle</title>
                  <style>
                    body{font-family:system-ui,-apple-system,sans-serif;background:#111318;color:#f1f3f8;
                    display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:24px;}
                    .card{max-width:420px;width:100%;background:#1b1f27;border-radius:20px;padding:28px;
                    text-align:center;box-shadow:0 16px 40px rgba(0,0,0,.45);}
                    .pill{display:inline-block;padding:5px 12px;border-radius:999px;font-size:12px;
                    font-weight:600;background:$badgeColor;color:#fff;margin-bottom:14px;}
                    h2{margin:0 0 10px 0;font-size:20px;}
                    p{margin:0 0 22px 0;color:#b2bac8;font-size:14px;line-height:1.5;}
                    a.btn{display:inline-block;background:#3b82f6;color:#fff;text-decoration:none;
                    padding:12px 22px;border-radius:12px;font-weight:600;font-size:14px;}
                  </style>
                </head>
                <body>
                  <div class="card">
                    <div class="pill">$badgeText</div>
                    <h2>$safeTitle</h2>
                    <p>$safeMsg</p>
                    <a class="btn" href="$redirectUrl">Return to Hikaru</a>
                  </div>
                  <script>
                    setTimeout(function(){ window.location.replace("$redirectUrl"); }, 450);
                  </script>
                </body>
                </html>
            """.trimIndent()
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).apply {
                addHeader("Cache-Control", "no-store")
                addHeader("X-Content-Type-Options", "nosniff")
            }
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

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun htmlEscape(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }
}
