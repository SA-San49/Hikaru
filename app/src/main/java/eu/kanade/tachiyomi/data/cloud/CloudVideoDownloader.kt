package eu.kanade.tachiyomi.data.cloud

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.content.edit
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import logcat.LogPriority
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.anime.model.Anime
import tachiyomi.domain.episode.model.Episode
import tachiyomi.domain.storage.service.StorageManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Direct Cloud Storage downloader wired directly into Hikaru's Download Queue,
 * matching TelegramVideoDownloader: live queue progress/speed/ETA, cancel,
 * post-download delete, and multi-select batch download/delete.
 */
@Suppress("TooManyFunctions", "MagicNumber")
object CloudVideoDownloader {

    enum class Status {
        QUEUED,
        DOWNLOADING,
        COMPLETED,
        FAILED,
    }

    data class DownloadItemState(
        val key: String,
        val title: String,
        val status: Status,
        val progress: Float = 0f,
        val error: String? = null,
        val filePath: String? = null,
        val mediaUri: String? = null,
    )

    private data class SavedTarget(
        val filePath: String? = null,
        val mediaUri: String? = null,
    )

    private data class QueuedPayload(
        val provider: CloudProvider,
        val folderTitle: String,
        val entry: CloudEntry,
    )

    private class CloudDirectSource(
        private val provider: CloudProvider,
        private val folderTitle: String,
    ) : HttpSource() {
        override val name: String = "${provider.displayName} • $folderTitle"
        override val baseUrl: String = "https://${provider.id}.cloud.hikaru"
        override val lang: String = "all"
        override val supportsLatest: Boolean = false
        override val id: Long = stableNegativeId("cloud_src:${provider.id}:$folderTitle")

        override fun equals(other: Any?): Boolean =
            other is CloudDirectSource && other.id == id

        override fun hashCode(): Int = id.hashCode()

        override fun popularAnimeRequest(page: Int): Request = throw UnsupportedOperationException()
        override fun popularAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()
        override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()
        override fun latestUpdatesParse(response: Response): AnimesPage = throw UnsupportedOperationException()
        override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request =
            throw UnsupportedOperationException()
        override fun searchAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()
        override fun animeDetailsParse(response: Response): SAnime = throw UnsupportedOperationException()
        override fun episodeListParse(response: Response): List<SEpisode> = throw UnsupportedOperationException()
        override fun episodeVideoParse(response: Response): SEpisode = throw UnsupportedOperationException()
        override fun hosterListParse(response: Response): List<Hoster> = throw UnsupportedOperationException()
        override fun videoListParse(response: Response, hoster: Hoster): List<Video> =
            throw UnsupportedOperationException()
        override fun videoListParse(response: Response): List<Video> = throw UnsupportedOperationException()
        override fun videoUrlParse(response: Response): String = throw UnsupportedOperationException()
    }

    const val DIRECT_URL_PREFIX = "/cloud/direct/"
    private const val PREF_NAME = "cloud_direct_downloads"
    private const val COPY_BUFFER_BYTES = 131_072
    private const val PROGRESS_STEP_BYTES = 262_144L
    private const val NOTIFY_INTERVAL_MS = 350L
    private const val FULL_PROGRESS = 1f
    private const val MAX_UNIQUE_ATTEMPTS = 99
    private const val FNV_OFFSET = -3750763034362895579L
    private const val FNV_PRIME = 1099511628211L
    private const val LONG_POSITIVE_MASK = 0x7FFF_FFFF_FFFF_FFFFL

    private val storageManager by lazy { Injekt.get<StorageManager>() }
    private val networkHelper by lazy { Injekt.get<NetworkHelper>() }
    private val downloadManager by lazy { Injekt.get<DownloadManager>() }
    private val payloads = ConcurrentHashMap<String, QueuedPayload>()

    private val _states = MutableStateFlow<Map<String, DownloadItemState>>(emptyMap())
    val states: StateFlow<Map<String, DownloadItemState>> = _states.asStateFlow()

    fun keyFor(provider: CloudProvider, entryId: String): String =
        "${provider.id}:${fnv64Hex(entryId)}"

    fun syncWithDisk(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val persisted = LinkedHashMap<String, DownloadItemState>()
        val staleKeys = mutableListOf<String>()
        prefs.all.forEach { (key, raw) ->
            val rawStr = raw as? String ?: return@forEach
            val obj = runCatching { JSONObject(rawStr) }.getOrNull() ?: return@forEach
            val path = obj.optString("path").takeIf { it.isNotBlank() }
            val uri = obj.optString("uri").takeIf { it.isNotBlank() }
            val title = obj.optString("title").ifBlank { key }
            if (targetExists(context, path, uri)) {
                persisted[key] = DownloadItemState(
                    key = key,
                    title = title,
                    status = Status.COMPLETED,
                    progress = FULL_PROGRESS,
                    filePath = path,
                    mediaUri = uri,
                )
            } else {
                staleKeys += key
            }
        }
        if (staleKeys.isNotEmpty()) {
            prefs.edit { staleKeys.forEach(::remove) }
        }
        _states.update { current ->
            val active = current.filterValues {
                it.status == Status.QUEUED || it.status == Status.DOWNLOADING
            }
            persisted + active
        }
    }

    fun enqueue(
        context: Context,
        provider: CloudProvider,
        folderTitle: String,
        entries: List<CloudEntry>,
    ) {
        val files = entries.filterNot { it.isFolder }
        if (files.isEmpty()) return
        val appContext = context.applicationContext
        syncWithDisk(appContext)
        val toQueue = files.filter { entry ->
            val st = _states.value[keyFor(provider, entry.id)]?.status
            st != Status.QUEUED && st != Status.DOWNLOADING && st != Status.COMPLETED
        }
        if (toQueue.isEmpty()) {
            showToast(appContext, "Already downloaded or in queue")
            return
        }
        val cleanFolder = folderTitle.trim().ifBlank { provider.displayName }
        val downloads = toQueue.map { entry ->
            val key = keyFor(provider, entry.id)
            payloads[key] = QueuedPayload(provider, cleanFolder, entry)
            setState(DownloadItemState(key = key, title = entry.name, status = Status.QUEUED))
            createQueueDownload(
                key = key,
                provider = provider,
                folderTitle = cleanFolder,
                entry = entry,
            )
        }
        downloadManager.enqueueDirectDownloads(downloads)
        showToast(
            appContext,
            if (downloads.size == 1) {
                "Added to queue: ${toQueue.first().name}"
            } else {
                "Added ${downloads.size} files to queue"
            },
        )
    }

    fun cancelQueued(key: String) {
        val dl = downloadManager.queueState.value.firstOrNull {
            it.anime.url == "$DIRECT_URL_PREFIX$key"
        }
        if (dl != null) {
            downloadManager.cancelQueuedDownloads(listOf(dl))
        }
        onDownloadCancelled(key)
    }

    fun onDownloadCancelled(key: String) {
        payloads.remove(key)
        _states.update { current -> current - key }
    }

    @Suppress("TooGenericExceptionCaught")
    fun deleteDownloaded(context: Context, key: String, showToast: Boolean = true): Boolean {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val state = _states.value[key]
        var filePath = state?.filePath
        var mediaUri = state?.mediaUri
        var title = state?.title ?: key
        if (filePath.isNullOrBlank() && mediaUri.isNullOrBlank()) {
            prefs.getString(key, null)?.let { raw ->
                runCatching { JSONObject(raw) }.getOrNull()?.let { obj ->
                    filePath = obj.optString("path").takeIf { it.isNotBlank() }
                    mediaUri = obj.optString("uri").takeIf { it.isNotBlank() }
                    title = obj.optString("title").ifBlank { title }
                }
            }
        }
        var deleted = false
        if (!filePath.isNullOrBlank()) {
            deleted = runCatching { File(filePath).let { !it.exists() || it.delete() } }.getOrDefault(false)
        }
        if (!deleted && !mediaUri.isNullOrBlank()) {
            deleted = runCatching {
                val parsed = Uri.parse(mediaUri)
                UniFile.fromUri(appContext, parsed)?.delete() == true ||
                    appContext.contentResolver.delete(parsed, null, null) > 0
            }.getOrDefault(false)
        }
        prefs.edit { remove(key) }
        _states.update { current -> current - key }
        if (showToast) {
            showToast(appContext, if (deleted) "Deleted $title" else "Removed $title")
        }
        return deleted
    }

    fun deleteMultiple(context: Context, keys: List<String>) {
        if (keys.isEmpty()) return
        keys.forEach { key -> deleteDownloaded(context, key, showToast = false) }
        showToast(
            context,
            if (keys.size == 1) "Deleted 1 file" else "Deleted ${keys.size} files",
        )
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun runQueuedDownload(
        context: Context,
        download: Download,
        onProgressUpdate: () -> Unit,
    ) {
        val key = download.anime.url.removePrefix(DIRECT_URL_PREFIX)
        val payload = payloads[key] ?: throw IOException("Cloud download metadata missing; please retry")
        val entry = payload.entry
        try {
            setState(DownloadItemState(key = key, title = entry.name, status = Status.DOWNLOADING))
            val stream = CloudStorageClient.resolveStream(context, payload.provider, entry)
                .getOrElse { err -> throw IOException(err.message ?: "Unable to resolve download URL", err) }

            val reqBuilder = Request.Builder().url(stream.url)
            stream.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            val safeName = DiskUtil.buildValidFilename(entry.name.ifBlank { "download.bin" })
            val mime = entry.mimeType.ifBlank { guessMime(safeName) }

            val saved = networkHelper.client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("Download HTTP ${resp.code}")
                val body = resp.body
                val total = body.contentLength().takeIf { it > 0L }
                    ?: stream.sizeBytes.takeIf { it > 0L }
                    ?: entry.sizeBytes
                if (total > 0L) download.totalSize = total
                saveStreamToDownloads(
                    context = context,
                    providerName = payload.provider.displayName,
                    folderTitle = payload.folderTitle,
                    fileName = safeName,
                    mimeType = mime,
                    totalBytes = total,
                ) { output ->
                    copyWithProgress(body.byteStream(), output, total, key, entry.name, download, onProgressUpdate)
                }
            }

            persistSaved(context, key, entry.name, saved)
            setState(
                DownloadItemState(
                    key = key,
                    title = entry.name,
                    status = Status.COMPLETED,
                    progress = FULL_PROGRESS,
                    filePath = saved.filePath,
                    mediaUri = saved.mediaUri,
                ),
            )
            payloads.remove(key)
        } catch (e: CancellationException) {
            onDownloadCancelled(key)
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Cloud download failed: ${entry.name}" }
            setState(
                DownloadItemState(
                    key = key,
                    title = entry.name,
                    status = Status.FAILED,
                    error = e.message ?: "Download failed",
                ),
            )
            throw e
        }
    }

    @Suppress("LongParameterList")
    private suspend fun copyWithProgress(
        input: InputStream,
        output: OutputStream,
        totalBytes: Long,
        key: String,
        title: String,
        download: Download,
        onProgressUpdate: () -> Unit,
    ) {
        val buf = ByteArray(COPY_BUFFER_BYTES)
        var copied = 0L
        var nextReportAt = PROGRESS_STEP_BYTES
        var lastNotifyAt = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buf)
            if (read <= 0) break
            output.write(buf, 0, read)
            copied += read
            val now = System.currentTimeMillis()
            if (copied >= nextReportAt || now - lastNotifyAt >= NOTIFY_INTERVAL_MS) {
                nextReportAt = copied + PROGRESS_STEP_BYTES
                lastNotifyAt = now
                val effectiveTotal = if (totalBytes > 0L) maxOf(totalBytes, copied) else copied
                download.update(copied, effectiveTotal, false)
                val ratio = if (totalBytes > 0L) {
                    (copied.toFloat() / totalBytes.toFloat()).coerceIn(0f, FULL_PROGRESS)
                } else {
                    0f
                }
                setState(
                    DownloadItemState(
                        key = key,
                        title = title,
                        status = Status.DOWNLOADING,
                        progress = ratio,
                    ),
                )
                onProgressUpdate()
            }
        }
        output.flush()
        val finalTotal = if (totalBytes > 0L) maxOf(totalBytes, copied) else copied
        download.update(copied, finalTotal, false)
        onProgressUpdate()
    }

    private fun createQueueDownload(
        key: String,
        provider: CloudProvider,
        folderTitle: String,
        entry: CloudEntry,
    ): Download {
        val syntheticId = stableNegativeId("cloud_dl:$key")
        val anime = Anime.create().copy(
            id = syntheticId,
            source = stableNegativeId("cloud_src:${provider.id}:$folderTitle"),
            url = "$DIRECT_URL_PREFIX$key",
            ogTitle = folderTitle,
        )
        val episode = Episode.create().copy(
            id = syntheticId,
            animeId = syntheticId,
            url = "$DIRECT_URL_PREFIX$key",
            name = entry.name,
            dateUpload = entry.modifiedAtMs,
        )
        val dl = Download(
            source = CloudDirectSource(provider, folderTitle),
            anime = anime,
            episode = episode,
        )
        dl.video = Video(
            url = "$DIRECT_URL_PREFIX$key",
            videoUrl = "$DIRECT_URL_PREFIX$key",
            quality = provider.displayName,
        )
        dl.engineType = "Normal"
        if (entry.sizeBytes > 0L) dl.totalSize = entry.sizeBytes
        return dl
    }

    @Suppress("ReturnCount", "LongParameterList")
    private suspend fun saveStreamToDownloads(
        context: Context,
        providerName: String,
        folderTitle: String,
        fileName: String,
        mimeType: String,
        totalBytes: Long,
        writer: suspend (OutputStream) -> Unit,
    ): SavedTarget {
        val safeProvider = DiskUtil.buildValidFilename(providerName.ifBlank { "Cloud" })
        val safeFolder = DiskUtil.buildValidFilename(folderTitle.ifBlank { safeProvider })
        val baseDownloads = storageManager.getDownloadsDirectory()
        if (baseDownloads != null && baseDownloads.exists()) {
            val provDir = baseDownloads.createDirectory(safeProvider) ?: baseDownloads
            val subDir = provDir.createDirectory(safeFolder) ?: provDir
            val uniqueName = uniqueUniFilename(subDir, fileName)
            val target = subDir.createFile(uniqueName)
                ?: throw IOException("Cannot create download file: $uniqueName")
            target.openOutputStream().use { writer(it) }
            return SavedTarget(filePath = target.filePath, mediaUri = target.uri.toString())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/Hikaru/$safeProvider/$safeFolder",
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (totalBytes > 0L) put(MediaStore.MediaColumns.SIZE, totalBytes)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Cannot create MediaStore download entry")
            try {
                resolver.openOutputStream(uri)?.use { writer(it) }
                    ?: throw IOException("Cannot open download output stream")
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                return SavedTarget(mediaUri = uri.toString())
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        }
        val publicRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(publicRoot, "Hikaru/$safeProvider/$safeFolder")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Cannot create download directory")
        val outFile = uniqueLocalFile(dir, fileName)
        outFile.outputStream().use { writer(it) }
        MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), null, null)
        return SavedTarget(filePath = outFile.absolutePath)
    }

    private fun persistSaved(context: Context, key: String, title: String, saved: SavedTarget) {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val obj = JSONObject().apply {
            put("title", title)
            saved.filePath?.let { put("path", it) }
            saved.mediaUri?.let { put("uri", it) }
        }
        prefs.edit { putString(key, obj.toString()) }
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun targetExists(context: Context, path: String?, uriStr: String?): Boolean {
        if (!path.isNullOrBlank() && File(path).exists()) return true
        if (!uriStr.isNullOrBlank()) {
            return runCatching {
                val uri = Uri.parse(uriStr)
                UniFile.fromUri(context, uri)?.exists() == true ||
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } == true
            }.getOrDefault(false)
        }
        return false
    }

    @Suppress("ReturnCount")
    private fun uniqueUniFilename(dir: UniFile, rawName: String): String {
        if (dir.findFile(rawName) == null) return rawName
        val dot = rawName.lastIndexOf('.')
        val stem = if (dot > 0) rawName.substring(0, dot) else rawName
        val ext = if (dot > 0) rawName.substring(dot) else ""
        for (i in 1..MAX_UNIQUE_ATTEMPTS) {
            val candidate = "$stem ($i)$ext"
            if (dir.findFile(candidate) == null) return candidate
        }
        return "${stem}_${System.currentTimeMillis()}$ext"
    }

    @Suppress("ReturnCount")
    private fun uniqueLocalFile(dir: File, rawName: String): File {
        val first = File(dir, rawName)
        if (!first.exists()) return first
        val dot = rawName.lastIndexOf('.')
        val stem = if (dot > 0) rawName.substring(0, dot) else rawName
        val ext = if (dot > 0) rawName.substring(dot) else ""
        for (i in 1..MAX_UNIQUE_ATTEMPTS) {
            val candidate = File(dir, "$stem ($i)$ext")
            if (!candidate.exists()) return candidate
        }
        return File(dir, "${stem}_${System.currentTimeMillis()}$ext")
    }

    private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "ts" -> "video/mp2t"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "video/mp4"
    }

    private fun stableNegativeId(key: String): Long {
        var h = FNV_OFFSET
        for (ch in key) {
            h = h xor ch.code.toLong()
            h *= FNV_PRIME
        }
        return -(h and LONG_POSITIVE_MASK).coerceAtLeast(1L)
    }

    private fun fnv64Hex(raw: String): String {
        var h = FNV_OFFSET
        for (ch in raw) {
            h = h xor ch.code.toLong()
            h *= FNV_PRIME
        }
        return java.lang.Long.toUnsignedString(h, 16)
    }

    private fun showToast(context: Context, message: String) {
        val appContext = context.applicationContext
        if (Looper.myLooper() == Looper.getMainLooper()) {
            appContext.toast(message)
        } else {
            Handler(Looper.getMainLooper()).post { appContext.toast(message) }
        }
    }

    private fun setState(state: DownloadItemState) {
        _states.update { current -> current + (state.key to state) }
    }
}
