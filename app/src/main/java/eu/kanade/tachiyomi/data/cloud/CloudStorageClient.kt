package eu.kanade.tachiyomi.data.cloud

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Unified read-only client for folder browsing, instant full-storage media indexing, and
 * ultra-fast progressive-chunked streaming across Google Drive, Dropbox, and MEGA.
 * Only folders, video files, and image files are exposed.
 */
@Suppress("MagicNumber", "TooManyFunctions", "CyclomaticComplexMethod", "NestedBlockDepth", "ReturnCount")
object CloudStorageClient {
    const val GOOGLE_DRIVE_ROOT = "root"
    const val GOOGLE_DRIVE_SHARED = "sharedWithMe"

    private const val GOOGLE_FOLDER_MIME = "application/vnd.google-apps.folder"
    private const val GOOGLE_SHORTCUT_MIME = "application/vnd.google-apps.shortcut"
    private const val GOOGLE_PAGE_SIZE = 200
    private const val GOOGLE_BULK_PAGE_SIZE = 1000
    private const val DROPBOX_PAGE_SIZE = 500
    private const val DROPBOX_BULK_PAGE_SIZE = 2000
    private const val MAX_PAGES = 10
    private const val MAX_BULK_PAGES = 5
    private const val TEMP_LINK_CACHE_TTL_MS = 10L * 60L * 1000L

    private val DRIVE_ID_REGEX = Regex("^[A-Za-z0-9._-]{1,256}$")

    // Dedicated clean OkHttpClient for cloud REST APIs (avoids Cloudflare/cookie middleware overhead)
    private val apiClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val megaTreeCache = ConcurrentHashMap<String, MegaApiClient.MegaTree>()
    private val dropboxTempLinkCache = ConcurrentHashMap<String, Pair<String, Long>>()
    private val megaStreamCache = ConcurrentHashMap<String, Pair<CloudStreamTarget, Long>>()

    data class ScannedMedia(
        val videos: List<CloudEntry>,
        val images: List<CloudEntry>,
    )

    fun invalidateCache(provider: CloudProvider? = null) {
        if (provider == null || provider == CloudProvider.MEGA) {
            megaTreeCache.clear()
            megaStreamCache.clear()
        }
        if (provider == null || provider == CloudProvider.DROPBOX) {
            dropboxTempLinkCache.clear()
        }
    }

    fun rootFolderId(provider: CloudProvider): String = when (provider) {
        CloudProvider.GOOGLE_DRIVE -> GOOGLE_DRIVE_ROOT
        CloudProvider.DROPBOX -> ""
        CloudProvider.MEGA -> ""
    }

    suspend fun listFolder(
        context: Context,
        provider: CloudProvider,
        folderId: String,
        forceRefresh: Boolean = false,
    ): Result<List<CloudEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val saved = CloudStorageStore.sessionFor(context, provider)
                ?: throw IOException("Not signed in to ${provider.displayName}")
            val session = CloudOAuthManager.refreshIfNeeded(context, saved)
            val raw = when (provider) {
                CloudProvider.GOOGLE_DRIVE -> listGoogleDrive(session, folderId.ifBlank { GOOGLE_DRIVE_ROOT })
                CloudProvider.DROPBOX -> listDropbox(session, folderId)
                CloudProvider.MEGA -> listMega(session, folderId, forceRefresh)
            }
            raw.filter { it.isAllowedMedia }
        }
    }

    /**
     * Single-shot / bulk full-storage media indexing for the provider's single Cloud Browse Extension.
     * - Google Drive: direct Drive v3 query for all video/image files across My Drive & Shared drives.
     * - Dropbox: single-shot `/2/files/list_folder` with `recursive = true`.
     * - MEGA: single in-memory traversal of `MegaTree` from `rootId`.
     */
    @Suppress("UnusedParameter")
    suspend fun collectRecursiveMedia(
        context: Context,
        provider: CloudProvider,
        rootFolderId: String,
        maxDepth: Int = 6,
        forceRefresh: Boolean = false,
    ): Result<ScannedMedia> = withContext(Dispatchers.IO) {
        runCatching {
            val saved = CloudStorageStore.sessionFor(context, provider)
                ?: throw IOException("Not signed in to ${provider.displayName}")
            val session = CloudOAuthManager.refreshIfNeeded(context, saved)
            when (provider) {
                CloudProvider.GOOGLE_DRIVE -> collectGoogleDriveMedia(session)
                CloudProvider.DROPBOX -> collectDropboxMedia(session)
                CloudProvider.MEGA -> collectMegaMedia(session, forceRefresh)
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
                CloudProvider.MEGA -> resolveMegaStreamCached(session, entry)
            }
        }
    }

    // -----------------------------------------------------------------------
    // Google Drive
    // -----------------------------------------------------------------------

    private suspend fun collectGoogleDriveMedia(session: CloudSession): ScannedMedia = coroutineScope {
        val folderNamesDeferred = async(Dispatchers.IO) {
            runCatching { fetchGoogleDriveFolderNames(session) }.getOrDefault(emptyMap())
        }
        val mediaDeferred = async(Dispatchers.IO) {
            fetchGoogleDriveAllMedia(session)
        }
        val folderNames = folderNamesDeferred.await()
        val rawItems = mediaDeferred.await()

        val videos = ArrayList<CloudEntry>()
        val images = ArrayList<CloudEntry>()
        val seenIds = HashSet<String>()

        for ((entry, parentId) in rawItems) {
            if (!seenIds.add(entry.id)) continue
            val parentName = parentId.takeIf { it.isNotBlank() }?.let { folderNames[it] }.orEmpty()
            val tagged = if (parentName.isNotBlank()) entry.copy(path = parentName) else entry
            when {
                tagged.isVideo -> videos.add(tagged)
                tagged.isImage -> images.add(tagged)
            }
        }
        ScannedMedia(videos = videos, images = images)
    }

    private fun fetchGoogleDriveFolderNames(session: CloudSession): Map<String, String> {
        val map = HashMap<String, String>()
        val query = "mimeType = '$GOOGLE_FOLDER_MIME' and trashed = false"
        val fields = "nextPageToken,files(id,name)"
        var pageToken = ""
        repeat(2) {
            val url = buildString {
                append("https://www.googleapis.com/drive/v3/files")
                append("?q=").append(enc(query))
                append("&fields=").append(enc(fields))
                append("&pageSize=").append(GOOGLE_BULK_PAGE_SIZE)
                append("&supportsAllDrives=true&includeItemsFromAllDrives=true")
                if (pageToken.isNotBlank()) append("&pageToken=").append(enc(pageToken))
            }
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${session.accessToken}")
                .get()
                .build()
            apiClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return map
                val root = JSONObject(resp.body?.string().orEmpty())
                val files = root.optJSONArray("files") ?: JSONArray()
                for (i in 0 until files.length()) {
                    val f = files.optJSONObject(i) ?: continue
                    val id = f.optString("id")
                    val name = f.optString("name")
                    if (id.isNotBlank() && name.isNotBlank()) {
                        map[id] = name
                    }
                }
                pageToken = root.optString("nextPageToken")
                if (pageToken.isBlank()) return map
            }
        }
        return map
    }

    private fun fetchGoogleDriveAllMedia(session: CloudSession): List<Pair<CloudEntry, String>> {
        val results = ArrayList<Pair<CloudEntry, String>>()
        val query = "(mimeType contains 'video/' or mimeType contains 'image/') and trashed = false"
        val fields = "nextPageToken,files(id,name,mimeType,size,modifiedTime,parents,thumbnailLink)"
        var pageToken = ""

        repeat(MAX_BULK_PAGES) {
            val url = buildString {
                append("https://www.googleapis.com/drive/v3/files")
                append("?q=").append(enc(query))
                append("&fields=").append(enc(fields))
                append("&pageSize=").append(GOOGLE_BULK_PAGE_SIZE)
                append("&orderBy=").append(enc("modifiedTime desc"))
                append("&supportsAllDrives=true&includeItemsFromAllDrives=true")
                if (pageToken.isNotBlank()) append("&pageToken=").append(enc(pageToken))
            }
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${session.accessToken}")
                .get()
                .build()
            apiClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) throw IOException("Google Drive session expired — please sign in again")
                if (!resp.isSuccessful) throw IOException(extractGoogleError(raw, resp.code))
                val root = JSONObject(raw)
                val files = root.optJSONArray("files") ?: JSONArray()
                for (i in 0 until files.length()) {
                    val f = files.optJSONObject(i) ?: continue
                    val id = f.optString("id")
                    val name = f.optString("name")
                    val mime = f.optString("mimeType")
                    if (id.isBlank() || name.isBlank()) continue
                    if (mime.startsWith("application/vnd.google-apps.")) continue
                    val parentId = f.optJSONArray("parents")?.optString(0).orEmpty()
                    val entry = CloudEntry(
                        id = id,
                        name = name,
                        isFolder = false,
                        sizeBytes = f.optString("size").toLongOrNull() ?: 0L,
                        mimeType = mime.ifBlank { guessMime(name) },
                        modifiedAtMs = parseIso8601(f.optString("modifiedTime")),
                        thumbnailUrl = f.optString("thumbnailLink"),
                    )
                    if (entry.isVideo || entry.isImage) {
                        results.add(entry to parentId)
                    }
                }
                pageToken = root.optString("nextPageToken")
                if (pageToken.isBlank()) return results
            }
        }
        return results
    }

    private fun listGoogleDrive(session: CloudSession, folderId: String): List<CloudEntry> {
        val query = when (folderId) {
            GOOGLE_DRIVE_ROOT -> "'root' in parents and trashed = false"
            GOOGLE_DRIVE_SHARED -> "sharedWithMe = true and trashed = false"
            else -> {
                require(DRIVE_ID_REGEX.matches(folderId)) { "Invalid Google Drive folder ID" }
                "'$folderId' in parents and trashed = false"
            }
        }
        val fields = "nextPageToken,files(id,name,mimeType,size,modifiedTime,thumbnailLink," +
            "shortcutDetails(targetId,targetMimeType))"
        val entries = ArrayList<CloudEntry>()
        var pageToken = ""

        for (page in 0 until MAX_PAGES) {
            val url = buildString {
                append("https://www.googleapis.com/drive/v3/files")
                append("?q=").append(enc(query))
                append("&fields=").append(enc(fields))
                append("&pageSize=").append(GOOGLE_PAGE_SIZE)
                append("&orderBy=").append(enc("folder,name_natural"))
                append("&supportsAllDrives=true&includeItemsFromAllDrives=true")
                if (pageToken.isNotBlank()) append("&pageToken=").append(enc(pageToken))
            }
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${session.accessToken}")
                .get()
                .build()
            apiClient.newCall(req).execute().use { resp ->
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
                            thumbnailUrl = f.optString("thumbnailLink"),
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

    private fun collectDropboxMedia(session: CloudSession): ScannedMedia {
        val videos = ArrayList<CloudEntry>()
        val images = ArrayList<CloudEntry>()
        val seenIds = HashSet<String>()
        var cursor = ""
        var hasMore = true

        for (page in 0 until MAX_BULK_PAGES) {
            if (!hasMore) break
            val (endpoint, payload) = if (page == 0) {
                "https://api.dropboxapi.com/2/files/list_folder" to JSONObject().apply {
                    put("path", "")
                    put("recursive", true)
                    put("limit", DROPBOX_BULK_PAGE_SIZE)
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
            apiClient.newCall(req).execute().use { resp ->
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
                    if (item.optString(".tag") != "file") continue
                    val pathLower = item.optString("path_lower").ifBlank { item.optString("path_display") }
                    val name = item.optString("name")
                    if (pathLower.isBlank() || name.isBlank() || !seenIds.add(pathLower)) continue
                    val pathDisplay = item.optString("path_display").ifBlank { pathLower }
                    val entry = CloudEntry(
                        id = pathLower,
                        name = name,
                        isFolder = false,
                        sizeBytes = item.optLong("size", 0L),
                        mimeType = guessMime(name),
                        modifiedAtMs = parseIso8601(item.optString("server_modified")),
                        path = pathDisplay,
                    )
                    when {
                        entry.isVideo -> videos.add(entry)
                        entry.isImage -> images.add(entry)
                    }
                }
                hasMore = root.optBoolean("has_more", false)
                cursor = root.optString("cursor")
                if (cursor.isBlank()) hasMore = false
            }
        }
        return ScannedMedia(videos = videos, images = images)
    }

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
            apiClient.newCall(req).execute().use { resp ->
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
        val now = System.currentTimeMillis()
        val cachedLink = dropboxTempLinkCache[targetPath]?.takeIf { now - it.second < TEMP_LINK_CACHE_TTL_MS }?.first
        val tempLink = cachedLink ?: runCatching {
            val payload = JSONObject().put("path", targetPath).toString()
            val req = Request.Builder()
                .url("https://api.dropboxapi.com/2/files/get_temporary_link")
                .header("Authorization", "Bearer ${session.accessToken}")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            apiClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching ""
                JSONObject(resp.body?.string().orEmpty()).optString("link")
            }
        }.getOrDefault("").also { link ->
            if (link.startsWith("https://", ignoreCase = true)) {
                dropboxTempLinkCache[targetPath] = link to now
            }
        }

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
    // MEGA
    // -----------------------------------------------------------------------

    private suspend fun collectMegaMedia(session: CloudSession, forceRefresh: Boolean): ScannedMedia {
        val cacheKey = session.accessToken
        val tree = if (!forceRefresh) {
            megaTreeCache[cacheKey]
        } else {
            null
        } ?: MegaApiClient.loadTree(session).getOrThrow().also {
            megaTreeCache[cacheKey] = it
        }

        val videos = ArrayList<CloudEntry>()
        val images = ArrayList<CloudEntry>()
        val seenIds = HashSet<String>()
        val visited = HashSet<String>()
        val queue = ArrayDeque<Pair<String, String>>()
        queue.add(tree.rootId to "")

        while (queue.isNotEmpty()) {
            val (folderId, folderName) = queue.removeFirst()
            if (!visited.add(folderId)) continue
            val children = tree.byParent[folderId].orEmpty()
            for (child in children) {
                when {
                    child.isFolder -> queue.add(child.id to child.name)
                    child.isVideo -> if (seenIds.add(child.id)) {
                        videos.add(if (folderName.isNotBlank()) child.copy(path = folderName) else child)
                    }
                    child.isImage -> if (seenIds.add(child.id)) {
                        images.add(if (folderName.isNotBlank()) child.copy(path = folderName) else child)
                    }
                }
            }
        }
        return ScannedMedia(videos = videos, images = images)
    }

    private suspend fun listMega(
        session: CloudSession,
        folderId: String,
        forceRefresh: Boolean,
    ): List<CloudEntry> {
        val cacheKey = session.accessToken
        val tree = if (!forceRefresh) {
            megaTreeCache[cacheKey]
        } else {
            null
        } ?: MegaApiClient.loadTree(session).getOrThrow().also {
            megaTreeCache[cacheKey] = it
        }
        val targetParent = folderId.ifBlank { tree.rootId }
        return tree.byParent[targetParent].orEmpty()
    }

    private suspend fun resolveMegaStreamCached(session: CloudSession, entry: CloudEntry): CloudStreamTarget {
        val key = "${session.accessToken.hashCode()}:${entry.id}"
        val now = System.currentTimeMillis()
        megaStreamCache[key]?.takeIf { now - it.second < TEMP_LINK_CACHE_TTL_MS }?.let { return it.first }
        val resolved = MegaApiClient.resolveStream(session, entry).getOrThrow()
        megaStreamCache[key] = resolved to now
        return resolved
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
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
