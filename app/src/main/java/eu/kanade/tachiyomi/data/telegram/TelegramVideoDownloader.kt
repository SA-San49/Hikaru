package eu.kanade.tachiyomi.data.telegram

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
import kotlinx.coroutines.delay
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
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

@Suppress("TooManyFunctions")
object TelegramVideoDownloader {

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

    private sealed interface QueuedPayload {
        val channelTitle: String
        val displayTitle: String

        data class TdVideo(
            override val channelTitle: String,
            val video: Td.ChatVideo,
        ) : QueuedPayload {
            override val displayTitle: String
                get() = video.title.ifBlank { video.fileName }.ifBlank { "Video #${video.messageId}" }
        }

        data class WebVideo(
            override val channelTitle: String,
            val video: TelegramVideo,
        ) : QueuedPayload {
            override val displayTitle: String
                get() = video.title.ifBlank { "Video #${video.messageId}" }
        }
    }

    private class TelegramDirectSource(
        private val channelTitle: String,
    ) : HttpSource() {
        override val name: String = "Telegram • $channelTitle"
        override val baseUrl: String = "https://t.me"
        override val lang: String = "all"
        override val supportsLatest: Boolean = false
        override val id: Long = stableNegativeId("src:$channelTitle")

        override fun equals(other: Any?): Boolean =
            other is TelegramDirectSource && other.id == id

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

    private const val PREF_NAME = "telegram_direct_downloads"
    private const val DIRECT_URL_PREFIX = "/tg/direct/"
    private const val TD_DOWNLOAD_PRIORITY = 32
    private const val TD_POLL_TIMEOUT_MS = 250L
    private const val TD_STALL_TIMEOUT_MS = 120_000L
    private const val RETRY_DELAY_MS = 400L
    private const val NOTIFY_INTERVAL_MS = 350L
    private const val COPY_BUFFER_BYTES = 65_536
    private const val PROGRESS_STEP_BYTES = 262_144L
    private const val MAX_ACTIVE_PROGRESS = 0.99f
    private const val FULL_PROGRESS = 1f
    private const val PERCENT_DIVISOR = 100f
    private const val MILLIS_PER_SECOND = 1000L
    private const val MAX_UNIQUE_ATTEMPTS = 99
    private const val MIN_EXT_LENGTH = 2
    private const val MAX_EXT_LENGTH = 5
    private const val FNV_OFFSET = -3750763034362895579L
    private const val FNV_PRIME = 1099511628211L
    private const val LONG_POSITIVE_MASK = 0x7FFF_FFFF_FFFF_FFFFL
    private val ALLOWED_EXTENSIONS = setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "ts")

    private val storageManager by lazy { Injekt.get<StorageManager>() }
    private val networkHelper by lazy { Injekt.get<NetworkHelper>() }
    private val downloadManager by lazy { Injekt.get<DownloadManager>() }
    private val payloads = ConcurrentHashMap<String, QueuedPayload>()

    private val _states = MutableStateFlow<Map<String, DownloadItemState>>(emptyMap())
    val states: StateFlow<Map<String, DownloadItemState>> = _states.asStateFlow()

    fun keyForTd(chatId: Long, messageId: Long): String = "td:$chatId:$messageId"

    fun keyForWeb(channel: String, messageId: Long): String = "web:$channel:$messageId"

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
        val activeKeys = downloadManager.queueState.value
            .mapNotNull { dl ->
                dl.anime.url.takeIf { it.startsWith(DIRECT_URL_PREFIX) }
                    ?.removePrefix(DIRECT_URL_PREFIX)
                    ?.let { it to dl }
            }
            .toMap()
        _states.update { current ->
            val merged = LinkedHashMap(persisted)
            current.forEach { (k, st) ->
                if (st.status == Status.FAILED && k !in merged) {
                    merged[k] = st
                }
            }
            activeKeys.forEach { (k, dl) ->
                val status = when (dl.status) {
                    Download.State.DOWNLOADING,
                    Download.State.FINALIZING,
                    Download.State.MERGING,
                    Download.State.DECRYPTING,
                    -> Status.DOWNLOADING
                    Download.State.ERROR -> Status.FAILED
                    else -> Status.QUEUED
                }
                val ratio = (dl.progress / PERCENT_DIVISOR).coerceIn(0f, MAX_ACTIVE_PROGRESS)
                merged[k] = DownloadItemState(
                    key = k,
                    title = dl.episode.name,
                    status = status,
                    progress = ratio,
                )
            }
            merged
        }
    }

    fun enqueueTd(context: Context, channelTitle: String, videos: List<Td.ChatVideo>) {
        if (videos.isEmpty()) return
        val appContext = context.applicationContext
        syncWithDisk(appContext)
        val toQueue = videos.filter { video ->
            val st = _states.value[keyForTd(video.chatId, video.messageId)]?.status
            st != Status.QUEUED && st != Status.DOWNLOADING && st != Status.COMPLETED
        }
        if (toQueue.isEmpty()) {
            showToast(appContext, "Already downloaded or in queue")
            return
        }
        val downloads = toQueue.map { video ->
            val key = keyForTd(video.chatId, video.messageId)
            val payload = QueuedPayload.TdVideo(channelTitle, video)
            payloads[key] = payload
            setState(DownloadItemState(key = key, title = payload.displayTitle, status = Status.QUEUED))
            createQueueDownload(
                key = key,
                channelTitle = channelTitle,
                episodeName = payload.displayTitle,
                dateSec = video.date.toLong(),
                totalSize = video.size,
            )
        }
        downloadManager.enqueueDirectDownloads(downloads)
        showToast(
            appContext,
            if (downloads.size == 1) "Added to queue: ${toQueue.first().title}" else "Added ${downloads.size} videos to queue",
        )
    }

    fun enqueueWeb(context: Context, channelTitle: String, videos: List<TelegramVideo>) {
        if (videos.isEmpty()) return
        val appContext = context.applicationContext
        syncWithDisk(appContext)
        val toQueue = videos.filter { video ->
            val st = _states.value[keyForWeb(video.channel, video.messageId)]?.status
            st != Status.QUEUED && st != Status.DOWNLOADING && st != Status.COMPLETED
        }
        if (toQueue.isEmpty()) {
            showToast(appContext, "Already downloaded or in queue")
            return
        }
        val downloads = toQueue.map { video ->
            val key = keyForWeb(video.channel, video.messageId)
            val payload = QueuedPayload.WebVideo(channelTitle, video)
            payloads[key] = payload
            setState(DownloadItemState(key = key, title = payload.displayTitle, status = Status.QUEUED))
            createQueueDownload(
                key = key,
                channelTitle = channelTitle,
                episodeName = payload.displayTitle,
                dateSec = 0L,
                totalSize = -1L,
            )
        }
        downloadManager.enqueueDirectDownloads(downloads)
        showToast(
            appContext,
            if (downloads.size == 1) "Added to queue: ${toQueue.first().title}" else "Added ${downloads.size} videos to queue",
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
            if (keys.size == 1) "Deleted 1 video" else "Deleted ${keys.size} videos",
        )
    }

    suspend fun runQueuedDownload(
        context: Context,
        download: Download,
        onProgressUpdate: () -> Unit,
    ) {
        val key = download.anime.url.removePrefix(DIRECT_URL_PREFIX)
        val payload = payloads[key] ?: throw IOException("Telegram video metadata missing; please retry")
        when (payload) {
            is QueuedPayload.TdVideo -> runTdDownload(context, key, payload, download, onProgressUpdate)
            is QueuedPayload.WebVideo -> runWebDownload(context, key, payload, download, onProgressUpdate)
        }
    }

    private fun createQueueDownload(
        key: String,
        channelTitle: String,
        episodeName: String,
        dateSec: Long,
        totalSize: Long,
    ): Download {
        val safeChannel = channelTitle.ifBlank { "Telegram" }
        val syntheticId = stableNegativeId(key)
        val anime = Anime.create().copy(
            id = syntheticId,
            source = stableNegativeId("src:$safeChannel"),
            url = "$DIRECT_URL_PREFIX$key",
            ogTitle = safeChannel,
        )
        val episode = Episode.create().copy(
            id = syntheticId,
            animeId = syntheticId,
            url = "$DIRECT_URL_PREFIX$key",
            name = episodeName,
            dateUpload = dateSec * MILLIS_PER_SECOND,
        )
        val dl = Download(
            source = TelegramDirectSource(safeChannel),
            anime = anime,
            episode = episode,
        )
        dl.video = Video(
            url = "$DIRECT_URL_PREFIX$key",
            videoUrl = "$DIRECT_URL_PREFIX$key",
            quality = "Telegram",
        )
        dl.engineType = "Normal"
        if (totalSize > 0L) dl.totalSize = totalSize
        return dl
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runTdDownload(
        context: Context,
        key: String,
        payload: QueuedPayload.TdVideo,
        download: Download,
        onProgressUpdate: () -> Unit,
    ) {
        val video = payload.video
        var heldFileId = 0
        try {
            setState(DownloadItemState(key = key, title = payload.displayTitle, status = Status.DOWNLOADING))
            val resolved = resolveTdFile(video)
            heldFileId = resolved.first
            Td.holdFileDownload(heldFileId)
            Td.clearDownloadError(heldFileId)
            val sourceFile = waitForTdFileComplete(key, video, heldFileId, resolved.second, download, onProgressUpdate)
            currentCoroutineContext().ensureActive()
            val targetName = buildTargetFilename(
                preferredName = video.fileName,
                fallbackTitle = video.title,
                sourcePath = sourceFile.name,
                fallbackUrl = null,
            )
            download.status = Download.State.FINALIZING
            onProgressUpdate()
            val saved = saveStreamToDownloads(
                context = context,
                channelTitle = payload.channelTitle,
                fileName = targetName,
                totalBytes = sourceFile.length(),
            ) { output ->
                FileInputStream(sourceFile).use { input ->
                    copyWithProgress(input, output, sourceFile.length()) { copied, total ->
                        download.update(copied, total, false)
                        val ratio = if (total > 0L) (copied.toFloat() / total.toFloat()).coerceIn(0f, FULL_PROGRESS) else 0f
                        setState(
                            DownloadItemState(
                                key = key,
                                title = payload.displayTitle,
                                status = Status.DOWNLOADING,
                                progress = ratio,
                            ),
                        )
                        onProgressUpdate()
                    }
                }
            }
            persistSaved(context, key, payload.displayTitle, saved)
            setState(
                DownloadItemState(
                    key = key,
                    title = payload.displayTitle,
                    status = Status.COMPLETED,
                    progress = FULL_PROGRESS,
                    filePath = saved.filePath,
                    mediaUri = saved.mediaUri,
                ),
            )
            payloads.remove(key)
            showToast(context, "Saved $targetName")
        } catch (e: CancellationException) {
            onDownloadCancelled(key)
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Telegram video download failed: ${video.title}" }
            setState(
                DownloadItemState(
                    key = key,
                    title = payload.displayTitle,
                    status = Status.FAILED,
                    error = e.message ?: "Download failed",
                ),
            )
            throw e
        } finally {
            if (heldFileId != 0) {
                Td.releaseFileDownload(heldFileId)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runWebDownload(
        context: Context,
        key: String,
        payload: QueuedPayload.WebVideo,
        download: Download,
        onProgressUpdate: () -> Unit,
    ) {
        val video = payload.video
        try {
            setState(DownloadItemState(key = key, title = payload.displayTitle, status = Status.DOWNLOADING))
            val req = Request.Builder()
                .url(video.url)
                .header("User-Agent", networkHelper.defaultUserAgentProvider())
                .header("Referer", "https://t.me/")
                .build()
            var targetName = ""
            lateinit var saved: SavedTarget
            networkHelper.client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) throw IOException("HTTP ${res.code}")
                val body = res.body ?: throw IOException("Empty response body")
                val totalBytes = body.contentLength()
                if (totalBytes > 0L) download.totalSize = totalBytes
                targetName = buildTargetFilename(
                    preferredName = "",
                    fallbackTitle = video.title,
                    sourcePath = null,
                    fallbackUrl = video.url,
                )
                saved = saveStreamToDownloads(
                    context = context,
                    channelTitle = payload.channelTitle,
                    fileName = targetName,
                    totalBytes = totalBytes,
                ) { output ->
                    body.byteStream().use { input ->
                        var lastNotify = 0L
                        copyWithProgress(input, output, totalBytes) { copied, total ->
                            download.update(copied, total, false)
                            val ratio = if (total > 0L) (copied.toFloat() / total.toFloat()).coerceIn(0f, MAX_ACTIVE_PROGRESS) else 0f
                            setState(
                                DownloadItemState(
                                    key = key,
                                    title = payload.displayTitle,
                                    status = Status.DOWNLOADING,
                                    progress = ratio,
                                ),
                            )
                            val now = System.currentTimeMillis()
                            if (now - lastNotify >= NOTIFY_INTERVAL_MS) {
                                lastNotify = now
                                onProgressUpdate()
                            }
                        }
                    }
                }
            }
            persistSaved(context, key, payload.displayTitle, saved)
            setState(
                DownloadItemState(
                    key = key,
                    title = payload.displayTitle,
                    status = Status.COMPLETED,
                    progress = FULL_PROGRESS,
                    filePath = saved.filePath,
                    mediaUri = saved.mediaUri,
                ),
            )
            payloads.remove(key)
            showToast(context, "Saved $targetName")
        } catch (e: CancellationException) {
            onDownloadCancelled(key)
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Telegram web video download failed: ${video.url}" }
            setState(
                DownloadItemState(
                    key = key,
                    title = payload.displayTitle,
                    status = Status.FAILED,
                    error = e.message ?: "Download failed",
                ),
            )
            throw e
        }
    }

    private suspend fun resolveTdFile(video: Td.ChatVideo): Pair<Int, Long> {
        var fileId = video.fileId
        var knownSize = video.size
        var state = if (fileId != 0) Td.stateOf(fileId) else null
        if (fileId == 0 || state == null || !state.canBeDownloaded) {
            val fresh = Td.chatVideoById(video.chatId, video.messageId)
            if (fresh != null && fresh.fileId != 0) {
                fileId = fresh.fileId
                if (fresh.size > 0L) knownSize = fresh.size
                state = Td.stateOf(fileId)
            }
        }
        if (fileId == 0 || state == null || !state.canBeDownloaded) {
            val touched = Td.touchMessage(video.chatId, video.messageId)
            if (touched != 0) {
                fileId = touched
                state = Td.stateOf(fileId)
            }
        }
        if (fileId == 0) throw IOException("Telegram file unavailable")
        val finalSize = maxOf(knownSize, state?.size ?: 0L)
        return fileId to finalSize
    }

    @Suppress("CyclomaticComplexMethod", "LongParameterList", "ReturnCount")
    private suspend fun waitForTdFileComplete(
        key: String,
        video: Td.ChatVideo,
        fileId: Int,
        expectedSize: Long,
        download: Download,
        onProgressUpdate: () -> Unit,
    ): File {
        var state = Td.stateOf(fileId)
        val initialFile = state?.path?.takeIf { it.isNotBlank() }?.let(::File)
        if (state?.complete == true && initialFile != null && initialFile.exists()) {
            val doneSize = maxOf(expectedSize, initialFile.length())
            download.update(doneSize, doneSize, false)
            onProgressUpdate()
            return initialFile
        }
        Td.request(fileId, 0L, 0L, TD_DOWNLOAD_PRIORITY)
        var lastProgress = -1L
        var lastProgressAt = System.currentTimeMillis()
        var lastNotifyAt = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val rev = Td.revision.value
            state = Td.fileState(fileId) ?: Td.stateOf(fileId)
            val err = Td.downloadError(fileId)
            if (!err.isNullOrBlank()) {
                delay(RETRY_DELAY_MS)
                Td.clearDownloadError(fileId)
                Td.request(fileId, 0L, 0L, TD_DOWNLOAD_PRIORITY)
            }
            val total = maxOf(expectedSize, state?.size ?: 0L, 1L)
            val ready = state?.readyFromOffset ?: 0L
            val path = state?.path.orEmpty()
            val file = path.takeIf { it.isNotBlank() }?.let(::File)
            val ratio = (ready.toFloat() / total.toFloat()).coerceIn(0f, MAX_ACTIVE_PROGRESS)
            download.update(ready, total, false)
            setState(
                DownloadItemState(
                    key = key,
                    title = video.title.ifBlank { video.fileName },
                    status = Status.DOWNLOADING,
                    progress = ratio,
                ),
            )
            val now = System.currentTimeMillis()
            if (now - lastNotifyAt >= NOTIFY_INTERVAL_MS) {
                lastNotifyAt = now
                onProgressUpdate()
            }
            if (state?.complete == true && file != null && file.exists()) {
                return file
            }
            if (ready != lastProgress) {
                lastProgress = ready
                lastProgressAt = now
            } else if (now - lastProgressAt > TD_STALL_TIMEOUT_MS) {
                throw IOException("Telegram download timed out")
            }
            if (state?.active != true && state?.complete != true) {
                Td.request(fileId, 0L, 0L, TD_DOWNLOAD_PRIORITY)
            }
            Td.awaitUpdate(rev, TD_POLL_TIMEOUT_MS)
        }
    }

    private suspend fun copyWithProgress(
        input: InputStream,
        output: OutputStream,
        totalBytes: Long,
        onProgress: (Long, Long) -> Unit,
    ) {
        val buf = ByteArray(COPY_BUFFER_BYTES)
        var copied = 0L
        var nextReportAt = PROGRESS_STEP_BYTES
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buf)
            if (read <= 0) break
            output.write(buf, 0, read)
            copied += read
            if (totalBytes > 0L && copied >= nextReportAt) {
                onProgress(copied, totalBytes)
                nextReportAt = copied + PROGRESS_STEP_BYTES
            }
        }
        output.flush()
    }

    @Suppress("ReturnCount")
    private suspend fun saveStreamToDownloads(
        context: Context,
        channelTitle: String,
        fileName: String,
        totalBytes: Long,
        writer: suspend (OutputStream) -> Unit,
    ): SavedTarget {
        val safeChannel = DiskUtil.buildValidFilename(channelTitle.ifBlank { "Telegram" })
        val baseDownloads = storageManager.getDownloadsDirectory()
        if (baseDownloads != null && baseDownloads.exists()) {
            val tgDir = baseDownloads.createDirectory("Telegram") ?: baseDownloads
            val chanDir = tgDir.createDirectory(safeChannel) ?: tgDir
            val uniqueName = uniqueUniFilename(chanDir, fileName)
            val target = chanDir.createFile(uniqueName)
                ?: throw IOException("Cannot create download file: $uniqueName")
            target.openOutputStream().use { writer(it) }
            return SavedTarget(filePath = target.filePath, mediaUri = target.uri.toString())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeFromName(fileName))
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/Hikaru/Telegram/$safeChannel",
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (totalBytes > 0L) {
                    put(MediaStore.MediaColumns.SIZE, totalBytes)
                }
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Cannot create MediaStore download entry")
            try {
                resolver.openOutputStream(uri)?.use { writer(it) }
                    ?: throw IOException("Cannot open download output stream")
                val done = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
                return SavedTarget(mediaUri = uri.toString())
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        }
        val publicRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(publicRoot, "Hikaru/Telegram/$safeChannel")
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Cannot create download directory")
        }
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

    private fun buildTargetFilename(
        preferredName: String,
        fallbackTitle: String,
        sourcePath: String?,
        fallbackUrl: String?,
    ): String {
        val raw = preferredName.trim().ifBlank { fallbackTitle.trim().ifBlank { "video" } }
        val ext = extractExtension(preferredName)
            ?: extractExtension(sourcePath)
            ?: extractExtension(fallbackUrl?.substringBefore('?'))
            ?: "mp4"
        val clean = DiskUtil.buildValidFilename(raw)
        val hasExt = clean.substringAfterLast('.', "").lowercase() in ALLOWED_EXTENSIONS
        return if (hasExt) clean else "$clean.$ext"
    }

    @Suppress("ReturnCount")
    private fun extractExtension(name: String?): String? {
        if (name.isNullOrBlank()) return null
        val candidate = name.substringAfterLast('/', name).substringAfterLast('.', "").lowercase()
        if (candidate.length !in MIN_EXT_LENGTH..MAX_EXT_LENGTH) return null
        return candidate.takeIf { it in ALLOWED_EXTENSIONS }
    }

    private fun mimeFromName(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "ts" -> "video/mp2t"
        else -> "video/mp4"
    }

    private fun stableNegativeId(key: String): Long {
        var h = FNV_OFFSET
        for (ch in key) {
            h = h xor ch.code.toLong()
            h *= FNV_PRIME
        }
        val positive = (h and LONG_POSITIVE_MASK).coerceAtLeast(1L)
        return -positive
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
