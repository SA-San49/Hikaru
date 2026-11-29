package eu.kanade.tachiyomi.data.cloud

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.URLEncoder
import java.util.Locale

@Suppress("TooManyFunctions", "TooGenericExceptionCaught", "ReturnCount", "CyclomaticComplexMethod")
object CloudStorageClient {

    private const val GDRIVE_FOLDER_MIME = "application/vnd.google-apps.folder"
    private const val GDRIVE_LIST_URL = "https://www.googleapis.com/drive/v3/files"
    private const val DROPBOX_LIST_URL = "https://api.dropboxapi.com/2/files/list_folder"
    private const val DROPBOX_TEMP_LINK_URL = "https://api.dropboxapi.com/2/files/get_temporary_link"
    private const val COPY_BUFFER_SIZE = 65_536
    private const val PROGRESS_STEP_BYTES = 262_144L
    private const val MILLIS_PER_SECOND = 1000L
    private const val PAGE_SIZE = 100
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }

    suspend fun listFolder(
        context: Context,
        provider: CloudProvider,
        folderId: String = "",
        forceRefresh: Boolean = false,
    ): List<CloudEntry> = withContext(Dispatchers.IO) {
        val session = CloudOAuthManager.ensureValidSession(context, provider)
        when (provider) {
            CloudProvider.GOOGLE_DRIVE -> listGoogleDrive(session, folderId)
            CloudProvider.DROPBOX -> listDropbox(session, folderId)
            CloudProvider.PCLOUD -> listPCloud(session, folderId)
            CloudProvider.MEGA -> MegaApiClient.listFolder(session, folderId, forceRefresh)
            CloudProvider.TERABOX -> listTeraBox(session, folderId)
        }
    }

    suspend fun resolveStream(
        context: Context,
        provider: CloudProvider,
        entry: CloudEntry,
    ): CloudStreamTarget = withContext(Dispatchers.IO) {
        val session = CloudOAuthManager.ensureValidSession(context, provider)
        when (provider) {
            CloudProvider.GOOGLE_DRIVE -> CloudStreamTarget(
                url = "https://www.googleapis.com/drive/v3/files/${Uri.encode(entry.id)}?alt=media",
                headers = mapOf("Authorization" to "Bearer ${session.accessToken}"),
                fileName = entry.name,
                sizeBytes = entry.sizeBytes,
            )
            CloudProvider.DROPBOX -> resolveDropboxStream(session, entry)
            CloudProvider.PCLOUD -> resolvePCloudStream(session, entry)
            CloudProvider.MEGA -> MegaApiClient.resolveStream(session, entry)
            CloudProvider.TERABOX -> resolveTeraBoxStream(session, entry)
        }
    }

    suspend fun signInTeraBoxCookie(
        context: Context,
        ndusCookie: String,
    ): Result<CloudSession> = withContext(Dispatchers.IO) {
        val clean = ndusCookie.trim().removePrefix("ndus=").substringBefore(';').trim()
        if (clean.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Enter your TeraBox ndus cookie value."))
        }
        runCatching {
            val session = CloudSession(
                provider = CloudProvider.TERABOX,
                accessToken = clean,
                accountLabel = "TeraBox (Web Session)",
                apiHost = "www.terabox.com",
                authVariant = "cookie",
            )
            // Verify the cookie can list the root folder before saving.
            listTeraBoxCookie(session, "/")
            CloudStorageStore.saveSession(context, session)
            session
        }
    }

    suspend fun downloadEntry(
        context: Context,
        provider: CloudProvider,
        entry: CloudEntry,
        onProgress: (Float) -> Unit,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val target = resolveStream(context, provider, entry)
            val safeName = sanitizeFilename(target.fileName.ifBlank { entry.name })
            val reqBuilder = Request.Builder().url(target.url)
            target.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            networkHelper.downloadClient.newCall(reqBuilder.build()).execute().use { res ->
                if (!res.isSuccessful) throw IOException("Download failed (HTTP ${res.code})")
                val body = res.body ?: throw IOException("Empty download body")
                val total = maxOf(body.contentLength(), target.sizeBytes, entry.sizeBytes)
                writeToDownloads(context, provider.displayName, safeName) { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(COPY_BUFFER_SIZE)
                        var copied = 0L
                        var lastStep = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            copied += n
                            if (total > 0L && copied - lastStep >= PROGRESS_STEP_BYTES) {
                                lastStep = copied
                                onProgress((copied.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                            }
                        }
                        onProgress(1f)
                    }
                }
            }
            context.toast("Saved $safeName")
            safeName
        }
    }

    private fun listGoogleDrive(session: CloudSession, folderId: String): List<CloudEntry> {
        val parent = folderId.ifBlank { "root" }
        val query = "'$parent' in parents and trashed = false"
        val fields = "files(id,name,mimeType,size,modifiedTime)"
        val url = Uri.parse(GDRIVE_LIST_URL).buildUpon()
            .appendQueryParameter("q", query)
            .appendQueryParameter("fields", fields)
            .appendQueryParameter("orderBy", "folder,name")
            .appendQueryParameter("pageSize", PAGE_SIZE.toString())
            .build()
            .toString()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${session.accessToken}")
            .build()
        val json = executeJson(req)
        val files = json.optJSONArray("files") ?: JSONArray()
        return buildList {
            for (i in 0 until files.length()) {
                val obj = files.optJSONObject(i) ?: continue
                val mime = obj.optString("mimeType")
                add(
                    CloudEntry(
                        id = obj.optString("id"),
                        name = obj.optString("name"),
                        isFolder = mime == GDRIVE_FOLDER_MIME,
                        sizeBytes = obj.optString("size").toLongOrNull() ?: 0L,
                        mimeType = mime,
                    ),
                )
            }
        }
    }

    private fun listDropbox(session: CloudSession, folderPath: String): List<CloudEntry> {
        val body = JSONObject()
            .put("path", folderPath)
            .put("recursive", false)
            .put("include_deleted", false)
            .toString()
            .toRequestBody(jsonMediaType)
        val req = Request.Builder()
            .url(DROPBOX_LIST_URL)
            .header("Authorization", "Bearer ${session.accessToken}")
            .post(body)
            .build()
        val json = executeJson(req)
        val entries = json.optJSONArray("entries") ?: JSONArray()
        return buildList {
            for (i in 0 until entries.length()) {
                val obj = entries.optJSONObject(i) ?: continue
                val tag = obj.optString(".tag")
                val pathLower = obj.optString("path_lower")
                val pathDisplay = obj.optString("path_display").ifBlank { pathLower }
                add(
                    CloudEntry(
                        id = pathDisplay,
                        name = obj.optString("name"),
                        isFolder = tag == "folder",
                        sizeBytes = obj.optLong("size", 0L),
                        path = pathDisplay,
                    ),
                )
            }
        }.sortedWith(compareByDescending<CloudEntry> { it.isFolder }.thenBy { it.name.lowercase(Locale.US) })
    }

    private fun resolveDropboxStream(session: CloudSession, entry: CloudEntry): CloudStreamTarget {
        val body = JSONObject()
            .put("path", entry.path.ifBlank { entry.id })
            .toString()
            .toRequestBody(jsonMediaType)
        val req = Request.Builder()
            .url(DROPBOX_TEMP_LINK_URL)
            .header("Authorization", "Bearer ${session.accessToken}")
            .post(body)
            .build()
        val json = executeJson(req)
        val link = json.optString("link")
        if (link.isBlank()) throw IOException("Dropbox did not return a temporary stream link")
        return CloudStreamTarget(url = link, fileName = entry.name, sizeBytes = entry.sizeBytes)
    }

    private fun listPCloud(session: CloudSession, folderId: String): List<CloudEntry> {
        val host = session.apiHost.ifBlank { "api.pcloud.com" }
        val fid = folderId.ifBlank { "0" }
        val url = "https://$host/listfolder?folderid=${Uri.encode(fid)}"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${session.accessToken}")
            .build()
        val json = executeJson(req)
        val result = json.optInt("result", 0)
        if (result != 0) throw IOException(json.optString("error").ifBlank { "pCloud error $result" })
        val contents = json.optJSONObject("metadata")?.optJSONArray("contents") ?: JSONArray()
        return buildList {
            for (i in 0 until contents.length()) {
                val obj = contents.optJSONObject(i) ?: continue
                val isFolder = obj.optBoolean("isfolder", false)
                val id = if (isFolder) {
                    obj.optLong("folderid", 0L).toString()
                } else {
                    obj.optLong("fileid", 0L).toString()
                }
                add(
                    CloudEntry(
                        id = id,
                        name = obj.optString("name"),
                        isFolder = isFolder,
                        sizeBytes = obj.optLong("size", 0L),
                        mimeType = obj.optString("contenttype"),
                    ),
                )
            }
        }.sortedWith(compareByDescending<CloudEntry> { it.isFolder }.thenBy { it.name.lowercase(Locale.US) })
    }

    private fun resolvePCloudStream(session: CloudSession, entry: CloudEntry): CloudStreamTarget {
        val host = session.apiHost.ifBlank { "api.pcloud.com" }
        val url = "https://$host/getfilelink?fileid=${Uri.encode(entry.id)}"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${session.accessToken}")
            .build()
        val json = executeJson(req)
        val result = json.optInt("result", 0)
        if (result != 0) throw IOException(json.optString("error").ifBlank { "pCloud error $result" })
        val hosts = json.optJSONArray("hosts")
        val firstHost = hosts?.optString(0).orEmpty()
        val path = json.optString("path")
        if (firstHost.isBlank() || path.isBlank()) throw IOException("pCloud did not return a file link")
        return CloudStreamTarget(
            url = "https://$firstHost$path",
            fileName = entry.name,
            sizeBytes = entry.sizeBytes,
        )
    }

    private fun listTeraBox(session: CloudSession, folderPath: String): List<CloudEntry> {
        val dir = folderPath.ifBlank { "/" }
        return if (session.authVariant == "cookie") {
            listTeraBoxCookie(session, dir)
        } else {
            listTeraBoxOAuth(session, dir)
        }
    }

    private fun listTeraBoxOAuth(session: CloudSession, dir: String): List<CloudEntry> {
        val host = session.apiHost.ifBlank { "www.terabox.com" }
        val encodedDir = URLEncoder.encode(dir, "UTF-8")
        val url = "https://$host/rest/2.0/xpan/file?method=list&dir=$encodedDir&limit=$PAGE_SIZE"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${session.accessToken}")
            .build()
        val json = executeJson(req)
        val errno = json.optInt("errno", 0)
        if (errno != 0) throw IOException("TeraBox API error $errno")
        return parseTeraBoxList(json.optJSONArray("list"))
    }

    private fun listTeraBoxCookie(session: CloudSession, dir: String): List<CloudEntry> {
        val host = session.apiHost.ifBlank { "www.terabox.com" }
        val encodedDir = URLEncoder.encode(dir, "UTF-8")
        val url = "https://$host/api/list?dir=$encodedDir&order=name&desc=0&num=$PAGE_SIZE&page=1&web=1"
        val req = Request.Builder()
            .url(url)
            .header("Cookie", "ndus=${session.accessToken}")
            .header("User-Agent", networkHelper.defaultUserAgentProvider())
            .header("Referer", "https://$host/main")
            .build()
        val json = executeJson(req)
        val errno = json.optInt("errno", 0)
        if (errno != 0) throw IOException("TeraBox session error ($errno); verify your ndus cookie.")
        return parseTeraBoxList(json.optJSONArray("list"))
    }

    private fun parseTeraBoxList(list: JSONArray?): List<CloudEntry> {
        if (list == null) return emptyList()
        return buildList {
            for (i in 0 until list.length()) {
                val obj = list.optJSONObject(i) ?: continue
                val isDir = obj.optInt("isdir", 0) == 1
                val path = obj.optString("path")
                val fsId = obj.optLong("fs_id", 0L).toString()
                add(
                    CloudEntry(
                        id = if (isDir) path else fsId,
                        name = obj.optString("server_filename").ifBlank { path.substringAfterLast('/') },
                        isFolder = isDir,
                        sizeBytes = obj.optLong("size", 0L),
                        modifiedMs = obj.optLong("server_mtime", 0L) * MILLIS_PER_SECOND,
                        path = path,
                        extraKey = obj.optString("dlink"),
                    ),
                )
            }
        }.sortedWith(compareByDescending<CloudEntry> { it.isFolder }.thenBy { it.name.lowercase(Locale.US) })
    }

    private fun resolveTeraBoxStream(session: CloudSession, entry: CloudEntry): CloudStreamTarget {
        val host = session.apiHost.ifBlank { "www.terabox.com" }
        if (entry.extraKey.startsWith("https://")) {
            val headers = if (session.authVariant == "cookie") {
                mapOf(
                    "Cookie" to "ndus=${session.accessToken}",
                    "User-Agent" to networkHelper.defaultUserAgentProvider(),
                    "Referer" to "https://$host/main",
                )
            } else {
                mapOf("Authorization" to "Bearer ${session.accessToken}")
            }
            return CloudStreamTarget(
                url = entry.extraKey,
                headers = headers,
                fileName = entry.name,
                sizeBytes = entry.sizeBytes,
            )
        }
        val fsidsParam = URLEncoder.encode("[${entry.id}]", "UTF-8")
        val url = if (session.authVariant == "cookie") {
            "https://$host/api/filemetas?fsids=$fsidsParam&dlink=1&web=1"
        } else {
            "https://$host/rest/2.0/xpan/multimedia?method=filemetas&fsids=$fsidsParam&dlink=1"
        }
        val reqBuilder = Request.Builder().url(url)
        if (session.authVariant == "cookie") {
            reqBuilder
                .header("Cookie", "ndus=${session.accessToken}")
                .header("User-Agent", networkHelper.defaultUserAgentProvider())
                .header("Referer", "https://$host/main")
        } else {
            reqBuilder.header("Authorization", "Bearer ${session.accessToken}")
        }
        val json = executeJson(reqBuilder.build())
        val first = json.optJSONArray("list")?.optJSONObject(0)
            ?: json.optJSONArray("info")?.optJSONObject(0)
        val dlink = first?.optString("dlink").orEmpty()
        if (dlink.isBlank()) throw IOException("TeraBox did not return a direct stream link")
        val headers = if (session.authVariant == "cookie") {
            mapOf(
                "Cookie" to "ndus=${session.accessToken}",
                "User-Agent" to networkHelper.defaultUserAgentProvider(),
                "Referer" to "https://$host/main",
            )
        } else {
            mapOf("Authorization" to "Bearer ${session.accessToken}")
        }
        return CloudStreamTarget(url = dlink, headers = headers, fileName = entry.name, sizeBytes = entry.sizeBytes)
    }

    private fun executeJson(request: Request): JSONObject {
        networkHelper.client.newCall(request).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            val parsed = runCatching { JSONObject(raw) }.getOrNull()
            if (!res.isSuccessful) {
                val msg = parsed?.optString("error_summary")
                    ?.ifBlank { parsed.optJSONObject("error")?.optString("message").orEmpty() }
                    ?.ifBlank { parsed.optString("error_description") }
                    .orEmpty()
                throw IOException(msg.ifBlank { "Cloud API error (HTTP ${res.code})" })
            }
            return parsed ?: throw IOException("Invalid JSON response from cloud provider")
        }
    }

    private fun sanitizeFilename(raw: String): String {
        val cleaned = raw
            .replace("..", "_")
            .replace('/', '_')
            .replace('\\', '_')
            .replace(Regex("[\\u0000-\\u001F:*?\"<>|]"), "_")
            .trim()
            .trim('.')
        return cleaned.ifBlank { "cloud_video.mp4" }
    }

    private fun writeToDownloads(
        context: Context,
        providerFolder: String,
        fileName: String,
        writer: (OutputStream) -> Unit,
    ) {
        val safeSubdir = sanitizeFilename(providerFolder)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Hikaru/$safeSubdir")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.applicationContext.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Could not create destination file in Downloads")
            try {
                resolver.openOutputStream(uri)?.use(writer)
                    ?: throw IOException("Could not open destination output stream")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Hikaru/$safeSubdir",
            ).apply { mkdirs() }
            val dest = File(dir, fileName)
            FileOutputStream(dest).use(writer)
        }
    }
}
