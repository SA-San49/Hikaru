package eu.kanade.tachiyomi.data.cloud

import android.content.ContentValues
import android.content.Context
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
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Unified cloud browsing, streaming, and downloading client across Google Drive,
 * Dropbox, MEGA, TeraBox, and pCloud.
 *
 * Follows rclone protocol patterns: full pagination, Shared Drives + Shortcuts +
 * acknowledgeAbuse=true on Google Drive, list_folder/continue + download fallback on Dropbox,
 * strict pCloud hostname validation, go-mega tree & path-range decryption on MEGA,
 * and automatic jsToken / filemetas dlink resolution on TeraBox.
 */
@Suppress("TooManyFunctions", "LargeClass", "MagicNumber")
object CloudStorageClient {
    const val GOOGLE_DRIVE_ROOT = "root"
    const val GOOGLE_DRIVE_SHARED = "sharedWithMe"

    private const val MAX_PAGES = 10
    private const val GOOGLE_PAGE_SIZE = 200
    private const val DROPBOX_PAGE_SIZE = 500
    private const val TERABOX_PAGE_SIZE = 200
    private const val DOWNLOAD_BUFFER_BYTES = 65_536
    private const val PCLOUD_DEFAULT_HOST = "api.pcloud.com"
    private const val TERABOX_DEFAULT_HOST = "www.terabox.com"
    private const val TERABOX_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    private const val GOOGLE_FOLDER_MIME = "application/vnd.google-apps.folder"
    private const val GOOGLE_SHORTCUT_MIME = "application/vnd.google-apps.shortcut"

    private val DRIVE_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,256}$")
    private val TERABOX_HOST_ALLOWLIST = setOf(
        "www.terabox.com",
        "www.1024tera.com",
        "www.teraboxapp.com",
        "terabox.com",
        "1024tera.com",
    )

    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val jsonMediaType = "application/json".toMediaType()

    @Volatile
    private var cachedMegaSid: String = ""

    @Volatile
    private var cachedMegaTree: MegaApiClient.MegaTree? = null

    fun invalidateCache(provider: CloudProvider? = null) {
        if (provider == null || provider == CloudProvider.MEGA) {
            cachedMegaSid = ""
            cachedMegaTree = null
        }
    }

    fun rootFolderId(provider: CloudProvider): String = when (provider) {
        CloudProvider.GOOGLE_DRIVE -> GOOGLE_DRIVE_ROOT
        CloudProvider.DROPBOX -> ""
        CloudProvider.MEGA -> ""
        CloudProvider.TERABOX -> "/"
        CloudProvider.PCLOUD -> "0"
    }

    suspend fun listFolder(
        context: Context,
        provider: CloudProvider,
        folderId: String = rootFolderId(provider),
        forceRefresh: Boolean = false,
    ): Result<List<CloudEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val saved = CloudStorageStore.sessionFor(context, provider)
                ?: throw IOException("Not signed in to ${provider.displayName}")
            val session = CloudOAuthManager.refreshIfNeeded(context, saved)
            when (provider) {
                CloudProvider.GOOGLE_DRIVE -> listGoogleDrive(session, folderId.ifBlank { GOOGLE_DRIVE_ROOT })
                CloudProvider.DROPBOX -> listDropbox(session, folderId)
                CloudProvider.MEGA -> listMega(session, folderId, forceRefresh)
                CloudProvider.TERABOX -> listTeraBox(context, session, folderId.ifBlank { "/" })
                CloudProvider.PCLOUD -> listPcloud(session, folderId.ifBlank { "0" })
            }
        }
    }

    suspend fun resolveStream(
        context: Context,
        provider: CloudProvider,
        entry: CloudEntry,
    ): Result<CloudStreamTarget> = withContext(Dispatchers.IO) {
        runCatching {
            val saved = CloudStorageStore.sessionFor(context, provider)
                ?: throw IOException("Not signed in to ${provider.displayName}")
            val session = CloudOAuthManager.refreshIfNeeded(context, saved)
            when (provider) {
                CloudProvider.GOOGLE_DRIVE -> resolveGoogleDriveStream(session, entry)
                CloudProvider.DROPBOX -> resolveDropboxStream(session, entry)
                CloudProvider.MEGA -> MegaApiClient.resolveStream(session, entry).getOrThrow()
                CloudProvider.TERABOX -> resolveTeraBoxStream(context, session, entry)
                CloudProvider.PCLOUD -> resolvePcloudStream(session, entry)
            }
        }
    }

    suspend fun downloadEntry(
        context: Context,
        provider: CloudProvider,
        entry: CloudEntry,
        onProgress: (Float) -> Unit,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val target = resolveStream(context, provider, entry).getOrThrow()
            val safeName = sanitizeFilename(target.fileName.ifBlank { entry.name })
            val reqBuilder = Request.Builder().url(target.url).get()
            target.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            networkHelper.downloadClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: throw IOException("Empty download body")
                val total = maxOf(body.contentLength(), target.sizeBytes, entry.sizeBytes)
                writeToDownloads(context, provider.displayName, safeName) { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                        var copied = 0L
                        var lastStep = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            copied += read
                            if (total > 0L && copied - lastStep >= 131_072L) {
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

    private fun sanitizeFilename(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_").trim().trim('.')
        return cleaned.ifBlank { "download" }.take(180)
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
            val baseDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Hikaru/$safeSubdir",
            ).apply { mkdirs() }
            val dest = File(baseDir, fileName).canonicalFile
            val baseCanonical = baseDir.canonicalPath + File.separator
            require(dest.path.startsWith(baseCanonical)) { "Invalid download filename" }
            FileOutputStream(dest).use(writer)
        }
    }

    // -----------------------------------------------------------------------
    // Google Drive (rclone-aligned: Shared Drives, Shortcuts, full pagination)
    // -----------------------------------------------------------------------

    private fun listGoogleDrive(session: CloudSession, folderId: String): List<CloudEntry> {
        val query = when (folderId) {
            GOOGLE_DRIVE_ROOT -> "'root' in parents and trashed = false"
            GOOGLE_DRIVE_SHARED -> "sharedWithMe = true and trashed = false"
            else -> {
                require(DRIVE_ID_REGEX.matches(folderId)) { "Invalid Google Drive folder ID" }
                "'$folderId' in parents and trashed = false"
            }
        }
        val fields =
            "nextPageToken,files(id,name,mimeType,size,modifiedTime,shortcutDetails(targetId,targetMimeType))"
        val entries = ArrayList<CloudEntry>()
        var pageToken = ""

        for (page in 0 until MAX_PAGES) {
            val url = buildString {
                append("https://www.googleapis.com/drive/v3/files?q=").append(enc(query))
                append("&fields=").append(enc(fields))
                append("&orderBy=").append(enc("folder,name_natural"))
                append("&pageSize=").append(GOOGLE_PAGE_SIZE)
                append("&supportsAllDrives=true&includeItemsFromAllDrives=true")
                if (pageToken.isNotBlank()) {
                    append("&pageToken=").append(enc(pageToken))
                }
            }
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${session.accessToken}")
                .build()
            networkHelper.client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) {
                    throw IOException("Google Drive session expired — please sign in again")
                }
                if (!resp.isSuccessful) {
                    throw IOException(extractGoogleError(raw, resp.code))
                }
                val root = JSONObject(raw)
                val files = root.optJSONArray("files") ?: JSONArray()
                for (i in 0 until files.length()) {
                    val f = files.optJSONObject(i) ?: continue
                    val rawMime = f.optString("mimeType")
                    val shortcut = if (rawMime == GOOGLE_SHORTCUT_MIME) {
                        f.optJSONObject("shortcutDetails")
                    } else {
                        null
                    }
                    val effectiveId = shortcut?.optString("targetId").orEmpty().ifBlank { f.optString("id") }
                    val effectiveMime = shortcut?.optString("targetMimeType").orEmpty().ifBlank { rawMime }
                    val isFolder = effectiveMime == GOOGLE_FOLDER_MIME
                    // Skip Google Docs/Sheets/Slides native workspace files (not downloadable as raw media).
                    if (!isFolder && effectiveMime.startsWith("application/vnd.google-apps.")) continue
                    entries.add(
                        CloudEntry(
                            id = effectiveId,
                            name = f.optString("name"),
                            isFolder = isFolder,
                            sizeBytes = f.optString("size").toLongOrNull() ?: 0L,
                            mimeType = effectiveMime,
                            modifiedAtMs = parseIso8601(f.optString("modifiedTime")),
                        ),
                    )
                }
                pageToken = root.optString("nextPageToken")
                if (pageToken.isBlank()) break
            }
        }
        entries.sortWith(compareBy<CloudEntry> { !it.isFolder }.thenBy { it.name.lowercase() })
        return entries
    }

    private fun resolveGoogleDriveStream(session: CloudSession, entry: CloudEntry): CloudStreamTarget {
        require(DRIVE_ID_REGEX.matches(entry.id)) { "Invalid Google Drive file ID" }
        val remoteUrl =
            "https://www.googleapis.com/drive/v3/files/${entry.id}" +
                "?alt=media&supportsAllDrives=true&acknowledgeAbuse=true"
        val proxyUrl = CloudStreamProxy.registerHttpStream(
            remoteUrl = remoteUrl,
            headers = mapOf("Authorization" to "Bearer ${session.accessToken}"),
            totalSize = entry.sizeBytes,
            mimeType = entry.mimeType.ifBlank { guessMime(entry.name) },
        )
        return CloudStreamTarget(
            url = proxyUrl,
            fileName = entry.name,
            sizeBytes = entry.sizeBytes,
        )
    }

    private fun extractGoogleError(raw: String, code: Int): String = runCatching {
        JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
    }.getOrDefault("").ifBlank { "Google Drive error (HTTP $code)" }

    // -----------------------------------------------------------------------
    // Dropbox (rclone-aligned: list_folder/continue + temp-link w/ fallback)
    // -----------------------------------------------------------------------

    private fun listDropbox(session: CloudSession, folderPath: String): List<CloudEntry> {
        val entries = ArrayList<CloudEntry>()
        var cursor = ""
        var hasMore = true

        for (page in 0 until MAX_PAGES) {
            if (!hasMore) break
            val (endpoint, payload) = if (page == 0) {
                "https://api.dropboxapi.com/2/files/list_folder" to JSONObject().apply {
                    put("path", folderPath)
                    put("limit", DROPBOX_PAGE_SIZE)
                    put("include_deleted", false)
                    put("include_mounted_folders", true)
                }
            } else {
                "https://api.dropboxapi.com/2/files/list_folder/continue" to JSONObject().apply {
                    put("cursor", cursor)
                }
            }
            val req = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer ${session.accessToken}")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            networkHelper.client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) {
                    throw IOException("Dropbox session expired — please sign in again")
                }
                if (!resp.isSuccessful) {
                    val summary = runCatching { JSONObject(raw).optString("error_summary") }.getOrDefault("")
                    throw IOException(summary.ifBlank { "Dropbox error (HTTP ${resp.code})" })
                }
                val root = JSONObject(raw)
                val arr = root.optJSONArray("entries") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val tag = item.optString(".tag")
                    if (tag != "folder" && tag != "file") continue
                    val pathLower = item.optString("path_lower").ifBlank { item.optString("path_display") }
                    entries.add(
                        CloudEntry(
                            id = pathLower,
                            name = item.optString("name"),
                            isFolder = tag == "folder",
                            sizeBytes = item.optLong("size", 0L),
                            modifiedAtMs = parseIso8601(item.optString("server_modified")),
                            path = item.optString("path_display").ifBlank { pathLower },
                        ),
                    )
                }
                hasMore = root.optBoolean("has_more", false)
                cursor = root.optString("cursor")
                if (cursor.isBlank()) hasMore = false
            }
        }
        entries.sortWith(compareBy<CloudEntry> { !it.isFolder }.thenBy { it.name.lowercase() })
        return entries
    }

    private fun resolveDropboxStream(session: CloudSession, entry: CloudEntry): CloudStreamTarget {
        val targetPath = entry.path.ifBlank { entry.id }
        val tempLink = runCatching {
            val payload = JSONObject().put("path", targetPath).toString()
            val req = Request.Builder()
                .url("https://api.dropboxapi.com/2/files/get_temporary_link")
                .header("Authorization", "Bearer ${session.accessToken}")
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            networkHelper.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching ""
                JSONObject(resp.body?.string().orEmpty()).optString("link")
            }
        }.getOrDefault("")

        if (tempLink.startsWith("https://", ignoreCase = true)) {
            return CloudStreamTarget(
                url = tempLink,
                fileName = entry.name,
                sizeBytes = entry.sizeBytes,
            )
        }

        // Fallback matching rclone/backend/dropbox: content.dropboxapi.com/2/files/download
        val apiArg = JSONObject().put("path", targetPath).toString()
        val proxyUrl = CloudStreamProxy.registerHttpStream(
            remoteUrl = "https://content.dropboxapi.com/2/files/download",
            headers = mapOf(
                "Authorization" to "Bearer ${session.accessToken}",
                "Dropbox-API-Arg" to apiArg,
            ),
            totalSize = entry.sizeBytes,
            mimeType = guessMime(entry.name),
        )
        return CloudStreamTarget(
            url = proxyUrl,
            fileName = entry.name,
            sizeBytes = entry.sizeBytes,
        )
    }

    // -----------------------------------------------------------------------
    // MEGA (go-mega tree cache + AES-CTR path-range proxy)
    // -----------------------------------------------------------------------

    private suspend fun listMega(
        session: CloudSession,
        folderId: String,
        forceRefresh: Boolean,
    ): List<CloudEntry> {
        val tree = if (!forceRefresh && cachedMegaSid == session.accessToken && cachedMegaTree != null) {
            cachedMegaTree!!
        } else {
            MegaApiClient.loadTree(session).getOrThrow().also {
                cachedMegaSid = session.accessToken
                cachedMegaTree = it
            }
        }
        val targetParent = folderId.ifBlank { tree.rootId }
        return tree.byParent[targetParent].orEmpty()
    }

    // -----------------------------------------------------------------------
    // pCloud (rclone-aligned: strict hostname regex + EU/US + getfilelink)
    // -----------------------------------------------------------------------

    private fun safePcloudHost(session: CloudSession): String {
        val candidate = session.apiHost.trim().lowercase()
        return if (candidate.isNotBlank() && CloudOAuthManager.isValidPcloudHost(candidate)) {
            candidate
        } else {
            PCLOUD_DEFAULT_HOST
        }
    }

    private fun listPcloud(session: CloudSession, folderId: String): List<CloudEntry> {
        val host = safePcloudHost(session)
        val fid = folderId.toLongOrNull() ?: 0L
        val req = Request.Builder()
            .url("https://$host/listfolder?folderid=$fid")
            .header("Authorization", "Bearer ${session.accessToken}")
            .build()
        networkHelper.client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("pCloud HTTP ${resp.code}")
            val root = JSONObject(raw)
            val resultCode = root.optInt("result", -1)
            if (resultCode != 0) {
                throw IOException(pcloudErrorMessage(resultCode, root.optString("error")))
            }
            val contents = root.optJSONObject("metadata")?.optJSONArray("contents") ?: JSONArray()
            val out = ArrayList<CloudEntry>(contents.length())
            for (i in 0 until contents.length()) {
                val item = contents.optJSONObject(i) ?: continue
                val isFolder = item.optBoolean("isfolder", false)
                val id = if (isFolder) {
                    item.optLong("folderid", 0L).toString()
                } else {
                    item.optLong("fileid", 0L).toString()
                }
                out.add(
                    CloudEntry(
                        id = id,
                        name = item.optString("name"),
                        isFolder = isFolder,
                        sizeBytes = item.optLong("size", 0L),
                        mimeType = item.optString("contenttype"),
                        path = item.optString("path"),
                    ),
                )
            }
            out.sortWith(compareBy<CloudEntry> { !it.isFolder }.thenBy { it.name.lowercase() })
            return out
        }
    }

    private fun resolvePcloudStream(session: CloudSession, entry: CloudEntry): CloudStreamTarget {
        val host = safePcloudHost(session)
        val fileId = entry.id.toLongOrNull() ?: throw IOException("Invalid pCloud file ID")
        val req = Request.Builder()
            .url("https://$host/getfilelink?fileid=$fileId")
            .header("Authorization", "Bearer ${session.accessToken}")
            .build()
        networkHelper.client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("pCloud HTTP ${resp.code}")
            val root = JSONObject(raw)
            val resultCode = root.optInt("result", -1)
            if (resultCode != 0) {
                throw IOException(pcloudErrorMessage(resultCode, root.optString("error")))
            }
            val hosts = root.optJSONArray("hosts")
            val cdnHost = hosts?.optString(0).orEmpty().trim()
            val path = root.optString("path")
            require(cdnHost.isNotBlank() && path.isNotBlank()) { "pCloud did not return a stream link" }
            require(CloudOAuthManager.isValidPcloudHost(cdnHost)) { "Unexpected pCloud media host" }
            return CloudStreamTarget(
                url = "https://$cdnHost$path",
                fileName = entry.name,
                sizeBytes = entry.sizeBytes,
            )
        }
    }

    private fun pcloudErrorMessage(code: Int, fallback: String): String = when (code) {
        1000, 2000 -> "pCloud session expired — please sign in again"
        2003 -> "Access denied by pCloud"
        2005, 2009 -> "Folder or file not found on pCloud"
        else -> fallback.ifBlank { "pCloud error ($code)" }
    }

    // -----------------------------------------------------------------------
    // TeraBox (auto-host + jsToken refresh + proxied Range-enabled dlink)
    // -----------------------------------------------------------------------

    private fun safeTeraBoxHost(session: CloudSession): String {
        val candidate = session.apiHost.trim().lowercase()
        return if (candidate in TERABOX_HOST_ALLOWLIST) candidate else TERABOX_DEFAULT_HOST
    }

    private suspend fun listTeraBox(
        context: Context,
        session: CloudSession,
        dirPath: String,
    ): List<CloudEntry> {
        val activeSession = if (session.authVariant == "cookie" && session.extraSecret.isBlank()) {
            CloudOAuthManager.refreshTeraBoxJsToken(context, session)
        } else {
            session
        }
        return runCatching {
            fetchTeraBoxDirectory(activeSession, dirPath)
        }.recoverCatching { firstErr ->
            if (activeSession.authVariant == "cookie") {
                val refreshed = CloudOAuthManager.refreshTeraBoxJsToken(context, activeSession)
                fetchTeraBoxDirectory(refreshed, dirPath)
            } else {
                throw firstErr
            }
        }.getOrThrow()
    }

    private fun fetchTeraBoxDirectory(session: CloudSession, dirPath: String): List<CloudEntry> {
        val host = safeTeraBoxHost(session)
        val entries = ArrayList<CloudEntry>()
        val isCookieMode = session.authVariant == "cookie"

        for (page in 1..MAX_PAGES) {
            val url = if (isCookieMode) {
                buildString {
                    append("https://$host/api/list?app_id=250528&web=1&channel=dubox&clienttype=0")
                    append("&order=name&desc=0&num=").append(TERABOX_PAGE_SIZE)
                    append("&page=").append(page)
                    append("&dir=").append(enc(dirPath))
                    if (session.extraSecret.isNotBlank()) {
                        append("&jsToken=").append(enc(session.extraSecret))
                    }
                }
            } else {
                buildString {
                    append("https://$host/rest/2.0/xpan/file?method=list")
                    append("&access_token=").append(enc(session.accessToken))
                    append("&dir=").append(enc(dirPath))
                    append("&limit=").append(TERABOX_PAGE_SIZE)
                    append("&start=").append((page - 1) * TERABOX_PAGE_SIZE)
                }
            }
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", TERABOX_USER_AGENT)
                .header("Referer", "https://$host/main")
                .apply {
                    if (isCookieMode) header("Cookie", "ndus=${session.accessToken}")
                }
                .build()
            networkHelper.client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IOException("TeraBox HTTP ${resp.code}")
                val root = JSONObject(raw)
                val errno = root.optInt("errno", -1)
                if (errno != 0) {
                    val hint = when (errno) {
                        -6 -> "TeraBox session expired — please paste a fresh ndus cookie"
                        -9 -> "TeraBox folder not found"
                        else -> "TeraBox error ($errno)"
                    }
                    throw IOException(hint)
                }
                val list = root.optJSONArray("list") ?: JSONArray()
                for (i in 0 until list.length()) {
                    val item = list.optJSONObject(i) ?: continue
                    val isDir = item.optInt("isdir", 0) == 1
                    val path = item.optString("path")
                    entries.add(
                        CloudEntry(
                            id = item.optLong("fs_id", 0L).toString(),
                            name = item.optString("server_filename"),
                            isFolder = isDir,
                            sizeBytes = item.optLong("size", 0L),
                            modifiedAtMs = item.optLong("server_mtime", 0L) * 1000L,
                            path = path,
                            downloadHint = item.optString("dlink"),
                        ),
                    )
                }
                if (list.length() < TERABOX_PAGE_SIZE) break
            }
        }
        entries.sortWith(compareBy<CloudEntry> { !it.isFolder }.thenBy { it.name.lowercase() })
        return entries
    }

    private suspend fun resolveTeraBoxStream(
        context: Context,
        session: CloudSession,
        entry: CloudEntry,
    ): CloudStreamTarget {
        val activeSession = if (session.authVariant == "cookie" && session.extraSecret.isBlank()) {
            CloudOAuthManager.refreshTeraBoxJsToken(context, session)
        } else {
            session
        }
        val host = safeTeraBoxHost(activeSession)
        val isCookieMode = activeSession.authVariant == "cookie"
        val headers = LinkedHashMap<String, String>().apply {
            put("User-Agent", TERABOX_USER_AGENT)
            put("Referer", "https://$host/main")
            if (isCookieMode) {
                put("Cookie", "ndus=${activeSession.accessToken}")
            }
        }

        var dlink = entry.downloadHint.trim()
        if (dlink.isBlank()) {
            dlink = fetchTeraBoxDlink(activeSession, host, entry.id, headers)
        }
        require(dlink.startsWith("http://", ignoreCase = true) || dlink.startsWith("https://", ignoreCase = true)) {
            "TeraBox did not return a download link for ${entry.name}"
        }
        val finalUrl = if (!isCookieMode && !dlink.contains("access_token=")) {
            val sep = if (dlink.contains('?')) '&' else '?'
            "${dlink}${sep}access_token=${enc(activeSession.accessToken)}"
        } else {
            dlink
        }
        val proxyUrl = CloudStreamProxy.registerHttpStream(
            remoteUrl = finalUrl,
            headers = headers,
            totalSize = entry.sizeBytes,
            mimeType = guessMime(entry.name),
        )
        return CloudStreamTarget(
            url = proxyUrl,
            fileName = entry.name,
            sizeBytes = entry.sizeBytes,
        )
    }

    private fun fetchTeraBoxDlink(
        session: CloudSession,
        host: String,
        fsId: String,
        headers: Map<String, String>,
    ): String {
        require(fsId.isNotBlank() && fsId.all { it.isDigit() }) { "Invalid TeraBox file ID" }
        val isCookieMode = session.authVariant == "cookie"
        val url = if (isCookieMode) {
            buildString {
                append("https://$host/api/filemetas?app_id=250528&web=1&dlink=1")
                append("&fsids=").append(enc("[$fsId]"))
                if (session.extraSecret.isNotBlank()) {
                    append("&jsToken=").append(enc(session.extraSecret))
                }
            }
        } else {
            buildString {
                append("https://$host/rest/2.0/xpan/multimedia?method=filemetas&dlink=1")
                append("&access_token=").append(enc(session.accessToken))
                append("&fsids=").append(enc("[$fsId]"))
            }
        }
        val reqBuilder = Request.Builder().url(url)
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        networkHelper.client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("TeraBox link error (HTTP ${resp.code})")
            val root = JSONObject(resp.body?.string().orEmpty())
            val list = root.optJSONArray("list") ?: root.optJSONArray("info") ?: JSONArray()
            return list.optJSONObject(0)?.optString("dlink").orEmpty()
        }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        else -> "video/mp4"
    }

    private fun parseIso8601(raw: String): Long {
        if (raw.isBlank()) return 0L
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(raw)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return 0L
    }
}
