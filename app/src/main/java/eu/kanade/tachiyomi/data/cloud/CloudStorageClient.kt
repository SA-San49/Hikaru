package eu.kanade.tachiyomi.data.cloud

import android.content.Context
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
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Locale
import java.util.TimeZone

/**
 * Unified cloud browsing, recursive media scanning (for Browse Extensions), and high-speed
 * 15 MB buffered streaming across Google Drive, Dropbox, MEGA, Microsoft OneDrive, and pCloud.
 */
@Suppress("TooManyFunctions", "LargeClass", "MagicNumber")
object CloudStorageClient {
    const val GOOGLE_DRIVE_ROOT = "root"
    const val GOOGLE_DRIVE_SHARED = "sharedWithMe"
    const val ONEDRIVE_ROOT = "root"
    const val ONEDRIVE_SHARED = "sharedWithMe"

    private const val MAX_PAGES = 10
    private const val MAX_SCAN_FOLDERS = 40
    private const val GOOGLE_PAGE_SIZE = 200
    private const val DROPBOX_PAGE_SIZE = 500
    private const val ONEDRIVE_PAGE_SIZE = 200
    private const val PCLOUD_DEFAULT_HOST = "api.pcloud.com"
    private const val GOOGLE_FOLDER_MIME = "application/vnd.google-apps.folder"
    private const val GOOGLE_SHORTCUT_MIME = "application/vnd.google-apps.shortcut"
    private const val GRAPH_BASE = "https://graph.microsoft.com/v1.0"

    private val DRIVE_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,256}$")
    private val ONEDRIVE_ID_REGEX = Regex("^[A-Za-z0-9!._:-]{1,256}$")

    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val jsonMediaType = "application/json".toMediaType()

    @Volatile
    private var cachedMegaSid: String = ""

    @Volatile
    private var cachedMegaTree: MegaApiClient.MegaTree? = null

    data class ScannedMedia(
        val videos: List<CloudEntry>,
        val images: List<CloudEntry>,
    )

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
        CloudProvider.ONEDRIVE -> ONEDRIVE_ROOT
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
                CloudProvider.ONEDRIVE -> listOneDrive(session, folderId.ifBlank { ONEDRIVE_ROOT })
                CloudProvider.PCLOUD -> listPcloud(session, folderId.ifBlank { "0" })
            }
        }
    }

    /**
     * Breadth-first scan of a cloud folder (up to [maxDepth] levels deep) collecting
     * videos and local cover images for Cloud Browse Extensions.
     */
    suspend fun collectRecursiveMedia(
        context: Context,
        provider: CloudProvider,
        rootFolderId: String,
        maxDepth: Int = 3,
        forceRefresh: Boolean = false,
    ): Result<ScannedMedia> = withContext(Dispatchers.IO) {
        runCatching {
            val videos = ArrayList<CloudEntry>()
            val images = ArrayList<CloudEntry>()
            val visited = HashSet<String>()
            val queue = ArrayDeque<Triple<String, Int, String>>()
            queue.add(Triple(rootFolderId, 0, ""))
            var scannedFolders = 0

            while (queue.isNotEmpty() && scannedFolders < MAX_SCAN_FOLDERS) {
                val (fid, depth, folderLabel) = queue.removeFirst()
                if (!visited.add(fid)) continue
                val items = listFolder(
                    context = context,
                    provider = provider,
                    folderId = fid,
                    forceRefresh = forceRefresh && scannedFolders == 0,
                ).getOrElse { err ->
                    if (scannedFolders == 0) throw err else emptyList()
                }
                scannedFolders++
                for (entry in items) {
                    val tagged = if (entry.path.isBlank() && folderLabel.isNotBlank()) {
                        entry.copy(path = folderLabel)
                    } else {
                        entry
                    }
                    when {
                        entry.isFolder -> {
                            if (depth < maxDepth) {
                                queue.add(Triple(entry.id, depth + 1, entry.name))
                            }
                        }
                        entry.isVideo -> videos.add(tagged)
                        entry.isImage -> images.add(tagged)
                    }
                }
            }
            ScannedMedia(videos = videos, images = images)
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
                CloudProvider.ONEDRIVE -> resolveOneDriveStream(session, entry)
                CloudProvider.PCLOUD -> resolvePcloudStream(session, entry)
            }
        }
    }

    // -----------------------------------------------------------------------
    // Google Drive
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
                if (pageToken.isNotBlank()) append("&pageToken=").append(enc(pageToken))
            }
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${session.accessToken}")
                .build()
            networkHelper.client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) throw IOException("Google Drive session expired — please sign in again")
                if (!resp.isSuccessful) throw IOException(extractGoogleError(raw, resp.code))
                val root = JSONObject(raw)
                val files = root.optJSONArray("files") ?: JSONArray()
                for (i in 0 until files.length()) {
                    val f = files.optJSONObject(i) ?: continue
                    val rawMime = f.optString("mimeType")
                    val shortcut = if (rawMime == GOOGLE_SHORTCUT_MIME) f.optJSONObject("shortcutDetails") else null
                    val effectiveId = shortcut?.optString("targetId").orEmpty().ifBlank { f.optString("id") }
                    val effectiveMime = shortcut?.optString("targetMimeType").orEmpty().ifBlank { rawMime }
                    val isFolder = effectiveMime == GOOGLE_FOLDER_MIME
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
        return CloudStreamTarget(url = proxyUrl, fileName = entry.name, sizeBytes = entry.sizeBytes)
    }

    private fun extractGoogleError(raw: String, code: Int): String = runCatching {
        JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
    }.getOrDefault("").ifBlank { "Google Drive error (HTTP $code)" }

    // -----------------------------------------------------------------------
    // Dropbox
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
                if (resp.code == 401) throw IOException("Dropbox session expired — please sign in again")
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
                    val name = item.optString("name")
                    entries.add(
                        CloudEntry(
                            id = pathLower,
                            name = name,
                            isFolder = tag == "folder",
                            sizeBytes = item.optLong("size", 0L),
                            mimeType = if (tag == "folder") "" else guessMime(name),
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
            val proxyUrl = CloudStreamProxy.registerHttpStream(
                remoteUrl = tempLink,
                totalSize = entry.sizeBytes,
                mimeType = entry.mimeType.ifBlank { guessMime(entry.name) },
            )
            return CloudStreamTarget(url = proxyUrl, fileName = entry.name, sizeBytes = entry.sizeBytes)
        }

        val apiArg = JSONObject().put("path", targetPath).toString()
        val proxyUrl = CloudStreamProxy.registerHttpStream(
            remoteUrl = "https://content.dropboxapi.com/2/files/download",
            headers = mapOf(
                "Authorization" to "Bearer ${session.accessToken}",
                "Dropbox-API-Arg" to apiArg,
            ),
            totalSize = entry.sizeBytes,
            mimeType = entry.mimeType.ifBlank { guessMime(entry.name) },
        )
        return CloudStreamTarget(url = proxyUrl, fileName = entry.name, sizeBytes = entry.sizeBytes)
    }

    // -----------------------------------------------------------------------
    // Microsoft OneDrive (rclone-aligned: Graph API v1.0, Shared with me, nextLink)
    // -----------------------------------------------------------------------

    private fun listOneDrive(session: CloudSession, folderId: String): List<CloudEntry> {
        val entries = ArrayList<CloudEntry>()
        var nextUrl: String = when {
            folderId == ONEDRIVE_ROOT ->
                "$GRAPH_BASE/me/drive/root/children?\$top=$ONEDRIVE_PAGE_SIZE"
            folderId == ONEDRIVE_SHARED ->
                "$GRAPH_BASE/me/drive/sharedWithMe?\$top=$ONEDRIVE_PAGE_SIZE"
            folderId.contains(':') -> {
                require(ONEDRIVE_ID_REGEX.matches(folderId)) { "Invalid OneDrive item ID" }
                val (driveId, itemId) = folderId.split(':', limit = 2)
                "$GRAPH_BASE/drives/${enc(driveId)}/items/${enc(itemId)}/children?\$top=$ONEDRIVE_PAGE_SIZE"
            }
            else -> {
                require(ONEDRIVE_ID_REGEX.matches(folderId)) { "Invalid OneDrive folder ID" }
                "$GRAPH_BASE/me/drive/items/${enc(folderId)}/children?\$top=$ONEDRIVE_PAGE_SIZE"
            }
        }

        for (page in 0 until MAX_PAGES) {
            if (nextUrl.isBlank()) break
            require(nextUrl.startsWith("https://graph.microsoft.com/", ignoreCase = true)) {
                "Unexpected OneDrive pagination host"
            }
            val req = Request.Builder()
                .url(nextUrl)
                .header("Authorization", "Bearer ${session.accessToken}")
                .build()
            networkHelper.client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) throw IOException("OneDrive session expired — please sign in again")
                if (!resp.isSuccessful) {
                    val msg = runCatching {
                        JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
                    }.getOrDefault("")
                    throw IOException(msg.ifBlank { "OneDrive error (HTTP ${resp.code})" })
                }
                val root = JSONObject(raw)
                val values = root.optJSONArray("value") ?: JSONArray()
                for (i in 0 until values.length()) {
                    val item = values.optJSONObject(i) ?: continue
                    val remote = item.optJSONObject("remoteItem")
                    val effectiveObj = remote ?: item
                    val isFolder = effectiveObj.has("folder") || item.has("folder")
                    val rawId = effectiveObj.optString("id").ifBlank { item.optString("id") }
                    val remoteDriveId = remote?.optJSONObject("parentReference")?.optString("driveId").orEmpty()
                    val fullId = if (remoteDriveId.isNotBlank()) "$remoteDriveId:$rawId" else rawId
                    val name = item.optString("name").ifBlank { effectiveObj.optString("name") }
                    val mime = effectiveObj.optJSONObject("file")?.optString("mimeType").orEmpty()
                        .ifBlank { if (isFolder) "" else guessMime(name) }
                    entries.add(
                        CloudEntry(
                            id = fullId,
                            name = name,
                            isFolder = isFolder,
                            sizeBytes = effectiveObj.optLong("size", item.optLong("size", 0L)),
                            mimeType = mime,
                            modifiedAtMs = parseIso8601(item.optString("lastModifiedDateTime")),
                            downloadHint = item.optString("@microsoft.graph.downloadUrl"),
                        ),
                    )
                }
                nextUrl = root.optString("@odata.nextLink")
            }
        }
        entries.sortWith(compareBy<CloudEntry> { !it.isFolder }.thenBy { it.name.lowercase() })
        return entries
    }

    private fun resolveOneDriveStream(session: CloudSession, entry: CloudEntry): CloudStreamTarget {
        require(ONEDRIVE_ID_REGEX.matches(entry.id)) { "Invalid OneDrive file ID" }
        val itemEndpoint = if (entry.id.contains(':')) {
            val (driveId, itemId) = entry.id.split(':', limit = 2)
            "$GRAPH_BASE/drives/${enc(driveId)}/items/${enc(itemId)}"
        } else {
            "$GRAPH_BASE/me/drive/items/${enc(entry.id)}"
        }
        // Fetch a fresh pre-authenticated Graph downloadUrl (valid ~1 hour on Microsoft CDN).
        val freshDownloadUrl = runCatching {
            val req = Request.Builder()
                .url(itemEndpoint)
                .header("Authorization", "Bearer ${session.accessToken}")
                .build()
            networkHelper.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching ""
                JSONObject(resp.body?.string().orEmpty()).optString("@microsoft.graph.downloadUrl")
            }
        }.getOrDefault("").ifBlank { entry.downloadHint }

        val proxyUrl = if (freshDownloadUrl.startsWith("https://", ignoreCase = true)) {
            CloudStreamProxy.registerHttpStream(
                remoteUrl = freshDownloadUrl,
                totalSize = entry.sizeBytes,
                mimeType = entry.mimeType.ifBlank { guessMime(entry.name) },
            )
        } else {
            CloudStreamProxy.registerHttpStream(
                remoteUrl = "$itemEndpoint/content",
                headers = mapOf("Authorization" to "Bearer ${session.accessToken}"),
                totalSize = entry.sizeBytes,
                mimeType = entry.mimeType.ifBlank { guessMime(entry.name) },
            )
        }
        return CloudStreamTarget(url = proxyUrl, fileName = entry.name, sizeBytes = entry.sizeBytes)
    }

    // -----------------------------------------------------------------------
    // MEGA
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
    // pCloud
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
                val name = item.optString("name")
                out.add(
                    CloudEntry(
                        id = id,
                        name = name,
                        isFolder = isFolder,
                        sizeBytes = item.optLong("size", 0L),
                        mimeType = item.optString("contenttype").ifBlank { if (isFolder) "" else guessMime(name) },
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
            val proxyUrl = CloudStreamProxy.registerHttpStream(
                remoteUrl = "https://$cdnHost$path",
                totalSize = entry.sizeBytes,
                mimeType = entry.mimeType.ifBlank { guessMime(entry.name) },
            )
            return CloudStreamTarget(url = proxyUrl, fileName = entry.name, sizeBytes = entry.sizeBytes)
        }
    }

    private fun pcloudErrorMessage(code: Int, fallback: String): String = when (code) {
        1000, 2000 -> "pCloud session expired — please sign in again"
        2003 -> "Access denied by pCloud"
        2005, 2009 -> "Folder or file not found on pCloud"
        else -> fallback.ifBlank { "pCloud error ($code)" }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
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
