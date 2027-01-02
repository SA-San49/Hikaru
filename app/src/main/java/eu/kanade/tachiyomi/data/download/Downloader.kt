package eu.kanade.tachiyomi.data.download

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import androidx.annotation.RequiresApi
import com.hippo.unifile.UniFile
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.Level
import com.arthenica.ffmpegkit.LogCallback
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.StatisticsCallback
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.util.storage.toFFmpegString
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.player.service.HttpServerService
import eu.kanade.tachiyomi.data.torrentServer.service.TorrentServerService
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.torrentServer.TorrentServerApi
import eu.kanade.tachiyomi.torrentServer.TorrentServerUtils
import eu.kanade.tachiyomi.ui.player.loader.EpisodeLoader
import eu.kanade.tachiyomi.ui.player.loader.HosterLoader
import tachiyomi.core.common.util.system.logcat
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.subtitles.StremioSubtitleResolver
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.activeNetworkState
import eu.kanade.tachiyomi.util.system.copyToClipboard
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.domain.anime.model.Anime
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.episode.model.Episode
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

/**
 * Pro-Level Downloader matching 1DM+ Architecture.
 * Features: FilesDir Sandbox, Startup Truncation, Micro-Chunk Queueing, Jittered Exponential Backoff.
 */
class Downloader(
    private val context: Context,
    private val provider: DownloadProvider,
    private val cache: DownloadCache,
    private val sourceManager: SourceManager = Injekt.get(),
    private val networkHelper: eu.kanade.tachiyomi.network.NetworkHelper = Injekt.get(),
) {

    private val preferences: DownloadPreferences by injectLazy()
    private val store = DownloadStore(context)
    private val _queueState = MutableStateFlow<List<Download>>(emptyList())
    val queueState = _queueState.asStateFlow()

    private val isLowRamDevice: Boolean by lazy { DeviceUtil.isLowRamDevice(context) }
    private val memorySemaphore = Semaphore(if (isLowRamDevice) 3 else 8)
    val maxConcurrentDownloads: Int
        get() = globalConcurrencyLimit(preferences.concurrentDownloads().get().coerceAtLeast(1))

    private fun globalConcurrencyLimit(maxPerSource: Int): Int = if (isLowRamDevice) {
        maxPerSource.coerceIn(1, 2)
    } else {
        (maxPerSource * 4).coerceIn(4, 16)
    }
    private val ffmpegMutex = kotlinx.coroutines.sync.Mutex()
    private val notifier by lazy { DownloadNotifier(context) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloaderJob: Job? = null
    private val activeDownloads = java.util.concurrent.ConcurrentHashMap<Long, Job>()
    
    private val _isRunningFlow = MutableStateFlow(false)
    val isRunningFlow = _isRunningFlow.asStateFlow()

    val isRunning: Boolean
        get() = _isRunningFlow.value

    val isLocalPhase: Boolean
        get() = activeDownloads.keys.isNotEmpty() && activeDownloads.keys.all { id ->
            val download = queueState.value.find { it.episode.id == id }
            download?.status == Download.State.MERGING || 
            download?.status == Download.State.DECRYPTING || 
            download?.status == Download.State.FINALIZING
        }

    init {
        launchIO {
            sourceManager.isInitialized.first { it }
            val downloads = store.restore()
            addAllToQueue(downloads)
            sweepOrphanedFiles(downloads) // Fire the janitor on startup
        }
    }

    private fun isLocalFile(file: UniFile): Boolean {
        return file.uri.scheme == "file" || file.filePath != null
    }

    private fun getLocalFile(file: UniFile): File? {
        return when {
            file.uri.scheme == "file" -> File(file.uri.path!!)
            file.filePath != null -> File(file.filePath!!)
            else -> null
        }
    }

    private fun calculateDynamicConcurrency(host: String): Int {
        if (host == "127.0.0.1" || host == "localhost") return 1
        if (host.contains("animepahe") || host.contains("sibnet") || host.contains("video.sibnet")) return 1 // Adaptive: Hosters failing with multi-threading
        
        val userThreads = preferences.downloadThreads().get().coerceAtLeast(1)
        return if (isLowRamDevice) userThreads.coerceIn(1, 4) else userThreads.coerceIn(1, 64)
    }

    fun start(): Boolean {
        if (isRunning || queueState.value.isEmpty()) return false
        
        // Resume paused or interrupted downloads by marking them as QUEUE
        _queueState.update { 
            it.forEach { download ->
                if (download.status == Download.State.PAUSED ||
                    download.status == Download.State.DOWNLOADING ||
                    download.status == Download.State.MERGING ||
                    download.status == Download.State.DECRYPTING ||
                    download.status == Download.State.FINALIZING) {
                    download.status = Download.State.QUEUE
                }
            }
            it
        }

        _isRunningFlow.value = true
        DownloadJob.start(context)
        downloaderJob = scope.launch {
            // Dynamic Queue Processing
            while (isRunning) {
                // ANZ -->
                val maxConcurrencyPerSource = preferences.concurrentDownloads().get().coerceAtLeast(1) // ANZ
                val maxGlobalConcurrency = globalConcurrencyLimit(maxConcurrencyPerSource)
                
                // Clean up completed jobs
                activeDownloads.entries.removeIf { !it.value.isActive }

                if (activeDownloads.size >= maxGlobalConcurrency) {
                    delay(500)
                    continue
                }

                // Per-Source Concurrency: Different extensions download concurrently without waiting for each other
                val download = queueState.value.firstOrNull { candidate ->
                    if (candidate.status != Download.State.QUEUE || activeDownloads.containsKey(candidate.episode.id)) {
                        false
                    } else {
                        val activeForSource = queueState.value.count {
                            activeDownloads.containsKey(it.episode.id) && it.source.id == candidate.source.id
                        }
                        activeForSource < maxConcurrencyPerSource
                    }
                }
                // ANZ <-- 
                
                if (download == null) {
                    if (activeDownloads.isEmpty()) break
                    delay(500)
                    continue
                }

                if (isNetworkConstraintFailed()) {
                    stop(getNetworkConstraintErrorString())
                    break
                }

                download.status = Download.State.DOWNLOADING
                notifyProgress(download)
                
                val job = launch {
                    try {
                        downloadEpisode(download)
                    } catch (e: Exception) {
                        if (e is CancellationException || e.cause is CancellationException) {
                            logcat(LogPriority.INFO) { "Individual download cancelled: ${download.episode.name}" }
                        } else {
                            logcat(LogPriority.ERROR, e)
                            download.status = Download.State.ERROR
                            notifyProgress(download)
                            notifier.onError(e.message)
                        }
                    } finally {
                        activeDownloads.remove(download.episode.id)
                    }
                }
                activeDownloads[download.episode.id] = job
                
                delay(100) // Cooling period to prevent CPU spikes on rapid failures
            }

            _isRunningFlow.value = false
            if (queueState.value.none { it.status == Download.State.QUEUE || it.status == Download.State.DOWNLOADING }) {
                notifier.onComplete()
            } else {
                notifier.onPaused()
            }
            DownloadJob.stop(context)
        }
        return true
    }

    fun stop(reason: String? = null) {
        if (reason != null && isLocalPhase) {
            logcat(LogPriority.INFO) { "Network offline, but keeping downloader running for local phase (merging/decrypting/finalizing)" }
            return
        }
        _isRunningFlow.value = false
        downloaderJob?.cancel()
        downloaderJob = null
        activeDownloads.clear()
        
        val hasMoreToDownload = queueState.value.any { 
            it.status == Download.State.QUEUE || 
            it.status == Download.State.DOWNLOADING ||
            it.status == Download.State.MERGING ||
            it.status == Download.State.DECRYPTING ||
            it.status == Download.State.FINALIZING
        }

        _queueState.update {
            it.forEach { download ->
                if (download.status == Download.State.DOWNLOADING || 
                    download.status == Download.State.QUEUE ||
                    download.status == Download.State.MERGING ||
                    download.status == Download.State.DECRYPTING ||
                    download.status == Download.State.FINALIZING) {
                    download.interruptedState = download.status
                    download.status = Download.State.PAUSED
                    notifier.dismissProgress(download)
                }
            }
            it
        }

        if (reason != null) notifier.onWarning(reason)
        else if (hasMoreToDownload) notifier.onPaused()
        else {
            notifier.onComplete()
            notifier.dismissAll()
        }
        DownloadJob.stop(context)
    }

    fun pause() {
        _isRunningFlow.value = false
        downloaderJob?.cancel()
        downloaderJob = null
        activeDownloads.clear()
        _queueState.update {
            it.forEach { download ->
                if (download.status == Download.State.DOWNLOADING || 
                    download.status == Download.State.QUEUE ||
                    download.status == Download.State.MERGING ||
                    download.status == Download.State.DECRYPTING ||
                    download.status == Download.State.FINALIZING) {
                    download.interruptedState = download.status
                    download.status = Download.State.PAUSED
                    notifier.dismissProgress(download)
                }
            }
            it
        }
        notifier.onPaused()
    }

    fun dismissAll() {
        notifier.dismissAll()
    }

    fun clearQueue() {
        _isRunningFlow.value = false
        downloaderJob?.cancel()
        downloaderJob = null
        activeDownloads.clear()
        val tgDirectKeys = _queueState.value
            .mapNotNull { dl -> dl.anime.url.takeIf { it.startsWith(TELEGRAM_DIRECT_PREFIX) }?.removePrefix(TELEGRAM_DIRECT_PREFIX) }
        val cloudDirectKeys = _queueState.value
            .mapNotNull { dl -> dl.anime.url.takeIf { it.startsWith(CLOUD_DIRECT_PREFIX) }?.removePrefix(CLOUD_DIRECT_PREFIX) }
        _queueState.update {
            it.forEach { download ->
                download.status = Download.State.NOT_DOWNLOADED
                download.clearProgress()
                notifier.dismissProgress(download)
            }
            store.clear()
            emptyList()
        }
        tgDirectKeys.forEach { key ->
            eu.kanade.tachiyomi.data.telegram.TelegramVideoDownloader.onDownloadCancelled(key)
        }
        cloudDirectKeys.forEach { key ->
            eu.kanade.tachiyomi.data.cloud.CloudVideoDownloader.onDownloadCancelled(key)
        }
        notifier.dismissProgress()
        notifier.dismissAll()
        stop()
    }

    fun updateQueue(downloads: List<Download>) {
        val wasRunning = isRunning

        if (downloads.isEmpty()) {
            clearQueue()
            stop()
            return
        }

        if (wasRunning) {
            pause()
        }

        _queueState.value = downloads
        store.addAll(downloads)

        if (wasRunning) {
            start()
        }
    }

    fun queueEpisodes(anime: Anime, episodes: List<Episode>, autoStart: Boolean, alt: Boolean = false, video: Video? = null) {
        val source = sourceManager.get(anime.source) as? HttpSource ?: return
        val downloads = episodes.map { Download(source, anime, it, alt, video) }
        addAllToQueue(downloads)
        if (autoStart) start()
    }

    fun addAllToQueue(downloads: List<Download>, startNow: Boolean = true) {
        _queueState.update { current ->
            val new = current.toMutableList()
            downloads.forEach { download ->
                val existing = new.find { it.episode.id == download.episode.id }
                if (existing != null) {
                    if (existing.status == Download.State.PAUSED || existing.status == Download.State.ERROR) {
                        existing.status = Download.State.QUEUE
                    }
                } else {
                    download.status = Download.State.QUEUE
                    new.add(download)
                }
            }
            store.addAll(new)
            new
        }
        if (startNow) start()
    }

    fun removeFromQueue(anime: Anime) {
        val activeIds = activeDownloads.keys.toList()
        queueState.value.filter { it.anime.id == anime.id }.forEach {
            if (it.episode.id in activeIds) {
                activeDownloads[it.episode.id]?.cancel()
                activeDownloads.remove(it.episode.id)
            }
            notifier.dismissProgress(it)
        }
        _queueState.update { current ->
            val new = current.filterNot { it.anime.id == anime.id }
            store.removeAll(current.filter { it.anime.id == anime.id })
            new
        }
        if (_queueState.value.isEmpty()) stop()
    }

    fun removeFromQueue(episodes: List<Episode>) {
        val episodeIds = episodes.map { it.id }
        val removedTgKeys = queueState.value
            .filter { it.episode.id in episodeIds && it.anime.url.startsWith(TELEGRAM_DIRECT_PREFIX) }
            .map { it.anime.url.removePrefix(TELEGRAM_DIRECT_PREFIX) }
        val removedCloudKeys = queueState.value
            .filter { it.episode.id in episodeIds && it.anime.url.startsWith(CLOUD_DIRECT_PREFIX) }
            .map { it.anime.url.removePrefix(CLOUD_DIRECT_PREFIX) }
        queueState.value.filter { it.episode.id in episodeIds }.forEach {
            if (it.episode.id in activeDownloads.keys) {
                activeDownloads[it.episode.id]?.cancel()
                activeDownloads.remove(it.episode.id)
            }
            notifier.dismissProgress(it)
        }
        _queueState.update { current ->
            val new = current.filterNot { it.episode.id in episodeIds }
            store.removeAll(current.filter { it.episode.id in episodeIds })
            new
        }
        removedTgKeys.forEach { key ->
            eu.kanade.tachiyomi.data.telegram.TelegramVideoDownloader.onDownloadCancelled(key)
        }
        removedCloudKeys.forEach { key ->
            eu.kanade.tachiyomi.data.cloud.CloudVideoDownloader.onDownloadCancelled(key)
        }
        if (_queueState.value.isEmpty()) stop()
    }

    private fun notifyProgress(download: Download) {
        _queueState.update { it }
        notifier.onProgressChange(download)
    }

    private fun isNetworkConnected(): Boolean {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val network = connectivityManager?.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private suspend fun <T> retry(
        times: Int = 5,
        initialDelay: Long = 1000,
        maxDelay: Long = 15000,
        factor: Double = 2.0,
        block: suspend () -> T
    ): T {
        var currentDelay = initialDelay
        repeat(times - 1) { attempt ->
            try {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                
                // Fast-Fail: Check internet before each retry
                if (!isNetworkConnected()) {
                    throw IOException("No internet connection")
                }
                
                return block()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (e is RangeNotSupportedException) throw e
                
                // FATAL ERROR CHECK: Do not retry dead/forbidden links
                if (e is HttpException) {
                    val code = e.code
                    if (code == 401 || code == 403 || code == 404 || code == 410) {
                        logcat(LogPriority.ERROR) { "Fatal HTTP $code. Aborting retry." }
                        throw e 
                    }
                }
                
                // Exponential Backoff with Jitter
                val jitter = Random.nextLong(0, 500)
                val backoff = (currentDelay * factor).toLong().coerceAtMost(maxDelay)
                delay(backoff + jitter)
                currentDelay = backoff
                logcat(LogPriority.WARN) { "Retry attempt ${attempt + 1} failed for network reason, backing off..." }
            }
        }
        return block()
    }

    private fun sweepOrphanedFiles(activeDownloads: List<Download>) {
        launchIO {
            try {
                val sandboxRoot = context.getExternalFilesDir("downloads") ?: return@launchIO
                if (!sandboxRoot.exists()) return@launchIO
                
                // Map the valid, active download directory names
                val allTracked = (activeDownloads + queueState.value).distinctBy { it.episode.id }
                val expectedDirs = allTracked.map {
                    provider.getEpisodeDirName(it.episode.name, it.episode.scanlator)
                }.toSet()

                // Sweep the sandbox directory
                sandboxRoot.listFiles()?.forEach { file ->
                    if (file.isDirectory && file.name !in expectedDirs) {
                        logcat(LogPriority.INFO) { "Janitor Protocol: Deleting orphaned sandbox directory: ${file.name}" }
                        file.deleteRecursively()
                    }
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to sweep orphaned files" }
            }
        }
    }

    private fun detectEngineType(video: Video): String {
        return when {
            video.videoUrl.startsWith("magnet") || video.videoUrl.endsWith(".torrent") -> "Torrent"
            // ANZ -->
            // Multi-track streams (separate video and audio tracks) must use DASH/FFmpeg muxing
            video.audioTracks.isNotEmpty() -> "DASH"
            // ANZ <--
            video.videoUrl.contains(".m3u8") || 
            video.videoUrl.contains("/oppai/") || 
            video.videoUrl.contains("/proxy/oppai/") -> "HLS"
            video.videoUrl.contains(".mpd") || 
            (video.videoUrl.contains("/playback/") && !video.videoUrl.contains(".mp4")) -> "DASH"
            else -> "Normal"
        }
    }

    private suspend fun downloadEpisode(download: Download) {
        if (download.anime.url.startsWith(TELEGRAM_DIRECT_PREFIX)) {
            downloadTelegramDirect(download)
            return
        }
        if (download.anime.url.startsWith(CLOUD_DIRECT_PREFIX)) {
            downloadCloudDirect(download)
            return
        }
        val previousState = download.interruptedState ?: download.status
        download.interruptedState = null

        val animeDir = provider.getAnimeDir(download.anime.ogTitle, download.source)
        val episodeDirname = provider.getEpisodeDirName(download.episode.name, download.episode.scanlator)
        
        // Sandbox Storage: Protected from OS Cache cleanup
        val sandboxDir = File(context.getExternalFilesDir("downloads"), episodeDirname)
        if (!sandboxDir.exists() && !sandboxDir.mkdirs()) {
            throw IOException("Failed to create sandbox directory: ${sandboxDir.absolutePath}")
        }

        // Prepare Destination Directory (Atomic _tmp approach) early to allow direct merging
        val tmpEpisodeDirname = episodeDirname + TMP_DIR_SUFFIX
        var destDir = animeDir.findFile(tmpEpisodeDirname)
        if (destDir == null) {
            destDir = animeDir.createDirectory(tmpEpisodeDirname) ?: throw IOException("Could not create temporary download folder. Check storage permissions.")
        }

        val videoFilename = DiskUtil.buildValidFilename(download.episode.name)

        notifier.onProgressChange(download)
        var httpServerLease: HttpServerService.Lease? = null
        var releaseLeaseInFinally = true
        try {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            
            // ANZ -->
            val finalExt = if (download.video?.videoUrl?.contains(".mp4") == true && download.engineType != "DASH") "mp4" else "mkv"
            // ANZ <--
            val mergedFile = File(sandboxDir, "$videoFilename.tmp")

            // RECOVERY: Handle interrupted FINALIZING state
            if (previousState == Download.State.FINALIZING && mergedFile.exists()) {
                finalizeDownload(download, UniFile.fromFile(mergedFile)!!, animeDir, episodeDirname)
                return
            }
            
            // RECOVERY: Handle interrupted MERGING state
            // If .part files exist in sandbox, the destination file is likely corrupted/incomplete
            val hasSandboxParts = sandboxDir.listFiles()?.any { it.name.contains(".part") } == true
            if (previousState == Download.State.MERGING && hasSandboxParts) {
                logcat(LogPriority.WARN) { "Recovery: Interrupted merge detected for ${download.episode.name}. Cleaning destination." }
                destDir.findFile("$videoFilename.$finalExt")?.delete()
                destDir.findFile("$videoFilename.ts")?.delete()
            }

            download.status = Download.State.DOWNLOADING
            notifyProgress(download)
            val video = retry {
                download.video ?: run {
                    val hosters = EpisodeLoader.getHosters(download.episode, download.anime, download.source as AnimeSource)
                    val defaultSelector = eu.kanade.tachiyomi.ui.player.utils.DefaultStreamPreferenceStore(
                        Injekt.get<eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences>()
                    ).getEffectiveSelector(download.anime.id)
                    if (defaultSelector.isNotBlank()) {
                        HosterLoader.resolveDefaultStream(download.source as AnimeSource, hosters, defaultSelector)
                    } else {
                        null
                    } ?: HosterLoader.getBestVideo(download.source as AnimeSource, hosters)
                } ?: throw Exception(context.stringResource(MR.strings.video_list_empty_error))
            }.also { download.video = it }

            val activeVideo = if (video.usesHttpServer()) {
                val lease = HttpServerService.acquire(context, download.source.id)
                    ?: throw IOException("Failed to start extension HTTP server")
                httpServerLease = lease
                // Preserve download.video as the original placeholder URL so retries re-acquire a fresh server.
                video.copyHttpServer(lease.port)
            } else {
                video
            }

            // Pro-Active: Set engine type early for UI and logic
            if (download.engineType.isBlank()) {
                download.engineType = detectEngineType(activeVideo)
            }

            // Check again for cancellation after slow network call
            kotlinx.coroutines.currentCoroutineContext().ensureActive()

            // Download soft subtitles EARLY and make them NON-FATAL
            try {
                downloadSubtitles(activeVideo, sandboxDir, videoFilename)
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Subtitles failed but continuing download: ${e.message}" }
            }

            if (download.changeDownloader) {
                val success = externalDownload(
                    download = download,
                    animeDir = animeDir,
                    episodeDirname = episodeDirname,
                    videoOverride = activeVideo,
                    onHandoffComplete = {
                        // External downloader fetches the URL asynchronously after handoff; keep the server alive
                        // immediately so cancellation during the post-handoff delay cannot stop it.
                        releaseLeaseInFinally = false
                    },
                )
                if (success || !releaseLeaseInFinally) {
                    return
                } else {
                    throw Exception("Could not open external downloader")
                }
            }

            val videoFile = when (download.engineType) {
                "Torrent" -> torrentDownload(download, sandboxDir, videoFilename, activeVideo = activeVideo)
                "HLS" -> nativeHlsDownload(download, sandboxDir, videoFilename, activeVideo)
                "DASH" -> UniFile.fromFile(nativeDashMuxDownload(download, sandboxDir, videoFilename, activeVideo))!!
                else -> internalDownload(download, sandboxDir, videoFilename, activeVideo)
            }

            finalizeDownload(download, videoFile, animeDir, episodeDirname)
            
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Download failed" }
            if (e !is CancellationException) {
                download.status = Download.State.ERROR
                notifyProgress(download)
                notifier.onError(e.message)
            }
        } finally {
            if (releaseLeaseInFinally) {
                HttpServerService.release(context, httpServerLease)
            }
        }
    }

    private fun checkFreeSpace(dir: File, requiredSize: Long) {
        val stats = StatFs(dir.absolutePath)
        val available = stats.availableBlocksLong * stats.blockSizeLong
        if (available < requiredSize + MIN_DISK_SPACE) {
            throw IOException(context.stringResource(MR.strings.download_insufficient_space))
        }
    }

    private suspend fun downloadSubtitles(video: Video, sandboxDir: File, videoFilename: String) {
        if (video.subtitleTracks.isEmpty()) return

        val client = networkHelper.client
        val headers = getHeaders(video)
        coroutineScope {
            video.subtitleTracks.forEach { originalTrack ->
                launch {
                    val resolvedTracks = StremioSubtitleResolver.resolve(originalTrack, headers)
                    resolvedTracks.forEach { track ->
                        val cleanUrl = track.url.substringBefore("?")
                        val subExt = when {
                            cleanUrl.endsWith(".vtt", ignoreCase = true) -> "vtt"
                            cleanUrl.endsWith(".ass", ignoreCase = true) -> "ass"
                            else -> "srt"
                        }
                        val filename = "${videoFilename}.${track.lang}.$subExt"
                        val subFile = File(sandboxDir, filename)
                        if (subFile.exists() && subFile.length() > 0) return@forEach

                        if (track.url.isBlank()) return@forEach

                        if (track.url.startsWith("file://")) {
                            try {
                                val sourceFile = File(track.url.removePrefix("file://"))
                                if (sourceFile.exists()) {
                                    sourceFile.inputStream().use { input ->
                                        java.io.FileOutputStream(subFile).use { output ->
                                            input.copyTo(output)
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                logcat(LogPriority.ERROR, e) { "Failed to copy local subtitle: ${track.url}" }
                            }
                            return@forEach
                        }

                        retry(times = 3) {
                            val req = Request.Builder().url(track.url).headers(headers).build()
                            client.newCall(req).execute().use { res ->
                                if (!res.isSuccessful) throw IOException("Failed to download subtitle: ${res.code}")
                                res.body?.byteStream()?.use { input ->
                                    java.io.FileOutputStream(subFile).use { output ->
                                        input.copyTo(output)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun finalizeDownload(download: Download, videoFile: UniFile, publicDir: UniFile, filename: String) {
        download.status = Download.State.FINALIZING
        download.progress = 0
        notifyProgress(download)

        val videoFilename = DiskUtil.buildValidFilename(download.episode.name)
        // ANZ -->
        val finalExt = if (download.video?.videoUrl?.contains(".mp4") == true && download.engineType != "DASH") "mp4" else "mkv"
        // ANZ <--
        val finalName = "$videoFilename.$finalExt"

        // Create temporary episode directory
        val tmpFilename = filename + TMP_DIR_SUFFIX
        var destDir = publicDir.findFile(tmpFilename)
        if (destDir == null) {
            destDir = publicDir.createDirectory(tmpFilename) ?: throw IOException("Could not create output download folder. Check storage permissions.")
        }

        // Check if the file is already in the destination (e.g. direct merge)
        var destFile = destDir.findFile(finalName)
        
        val isAlreadyAtDestination = destFile != null && destFile.uri == videoFile.uri
        
        if (!isAlreadyAtDestination) {
            // CRITICAL: Prevent file bloating
            if (destFile != null) destFile.delete()
            destDir.findFile("$videoFilename.tmp")?.delete()

            // FAST-PATH: Instant Rename if both are on local storage
            val localSource = getLocalFile(videoFile)
            val localDestDir = getLocalFile(destDir)
            
            if (localSource != null && localDestDir != null) {
                val localDestFile = File(localDestDir, finalName)
                if (localSource.renameTo(localDestFile)) {
                    logcat(LogPriority.INFO) { "Finalize: Instant rename success: ${localSource.name} -> ${localDestFile.name}" }
                } else {
                    // Fallback to byte copy if rename fails
                    copyUniFile(videoFile, destDir.createFile(finalName) ?: throw IOException("Could not create output file in storage folder"), download)
                }
            } else {
                // SAF Path: Direct byte-by-byte copy
                copyUniFile(videoFile, destDir.createFile(finalName) ?: throw IOException("Could not create output file in storage folder"), download)
            }
        }

        // Pro-Active: Move soft subtitles to the destination directory
        val sandboxDir = getLocalFile(videoFile)?.parentFile ?: File(context.getExternalFilesDir("downloads"), filename)
        val baseName = videoFilename
        sandboxDir.listFiles()?.forEach { file ->
            if (file.nameWithoutExtension.startsWith(baseName) && file.name != videoFile.name && 
                !file.name.endsWith(".part") && !file.name.endsWith(".tmp")) {
                val subFile = destDir.createFile(file.name)
                if (subFile != null) {
                    file.inputStream().use { input ->
                        subFile.openOutputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            }
        }
        
        // Finalize: Rename directory to final name
        val finalDir = publicDir.findFile(filename)
        finalDir?.delete() // Cleanup if somehow exists
        destDir.renameTo(filename)
        
        if (isLocalFile(videoFile)) {
            getLocalFile(videoFile)?.parentFile?.deleteRecursively()
        }

        download.status = Download.State.DOWNLOADED
        notifyProgress(download)
        
        _queueState.update { it - download }
        store.remove(download)
        notifier.dismissProgress(download)

        cache.addEpisode(filename, publicDir, download.anime)
    }

    private suspend fun copyUniFile(source: UniFile, dest: UniFile, download: Download) {
        source.openInputStream().use { input ->
            dest.openOutputStream().use { output ->
                val buffer = ByteArray(8 * 1024 * 1024)
                var bytesCopied = 0L
                val totalBytes = source.length()
                var read: Int
                var lastUpdate = System.currentTimeMillis()
                
                while (input.read(buffer).also { read = it } != -1) {
                    coroutineContext.ensureActive()
                    output.write(buffer, 0, read)
                    bytesCopied += read
                    
                    val now = System.currentTimeMillis()
                    if (now - lastUpdate > 1000 || bytesCopied == totalBytes) {
                        download.progress = ((bytesCopied.toDouble() / totalBytes.coerceAtLeast(1L)) * 100).toInt()
                        notifier.onProgressChange(download)
                        store.update(download)
                        lastUpdate = now
                    }
                }
            }
        }
    }

    private fun getHeaders(video: Video): Headers {
        val builder = (video.headers ?: Headers.headersOf()).newBuilder()
        if (builder.get("User-Agent") == null) {
            builder.add("User-Agent", networkHelper.defaultUserAgentProvider())
        }
        // PRO-LEVEL: Strip internal security headers that break cross-origin CDN requests
        builder.removeAll("Sec-Fetch-Dest")
        builder.removeAll("Sec-Fetch-Mode")
        builder.removeAll("Sec-Fetch-Site")
        builder.removeAll("Sec-Fetch-User")
        builder.removeAll("X-Requested-With")
        return builder.build()
    }

    private data class ContentRange(
        val start: Long,
        val end: Long,
        val total: Long?,
    )

    private data class RangeProbe(
        val supported: Boolean,
        val totalSize: Long,
    )

    private class RangeNotSupportedException(message: String) : IOException(message)

    private fun parseContentRange(value: String?): ContentRange? {
        val match = value?.let {
            Regex("(?i)^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$").matchEntire(it.trim())
        } ?: return null
        return ContentRange(
            start = match.groupValues[1].toLongOrNull() ?: return null,
            end = match.groupValues[2].toLongOrNull() ?: return null,
            total = match.groupValues[3].takeUnless { it == "*" }?.toLongOrNull(),
        )
    }

    private suspend fun probeRangeSupport(
        client: okhttp3.OkHttpClient,
        url: String,
        headers: Headers,
    ): RangeProbe {
        val request = Request.Builder()
            .url(url)
            .headers(headers)
            .header("Range", "bytes=0-0")
            .build()
        return executeCancellable(client, request) { response ->
            val contentRange = parseContentRange(response.header("Content-Range"))
            val contentLength = response.header("Content-Length")?.toLongOrNull() ?: -1L
            val totalSize = contentRange?.total
                ?: contentLength.takeIf { response.code == 200 }
                ?: -1L
            val supportsRanges = response.code == 206 &&
                contentRange != null &&
                contentRange.start == 0L &&
                contentRange.end == 0L &&
                contentRange.total != null &&
                contentRange.total > 0L
            RangeProbe(supportsRanges, totalSize)
        }
    }

    private suspend fun <T> executeCancellable(
        client: okhttp3.OkHttpClient,
        request: Request,
        block: (Response) -> T,
    ): T {
        val call = client.newCall(request)
        val cancellationHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause is CancellationException) call.cancel()
        }
        return try {
            call.execute().use(block)
        } finally {
            cancellationHandle.dispose()
        }
    }

    private suspend fun internalDownload(
        download: Download,
        sandboxDir: File,
        filename: String,
        video: Video = download.video!!,
    ): UniFile {
        if (!video.videoUrl.startsWith("http", ignoreCase = true)) {
            throw IllegalArgumentException("Unsupported URL scheme: ${video.videoUrl.substringBefore(":")}")
        }

        val client = networkHelper.downloadClient
        val downloadUrl = if (video.videoUrl.contains("127.0.0.1:49731/tg") && !video.videoUrl.contains("dl=1")) {
            val sep = if (video.videoUrl.contains("?")) "&" else "?"
            "${video.videoUrl}${sep}dl=1"
        } else {
            video.videoUrl
        }
        val host = Uri.parse(downloadUrl).host.orEmpty()
        val requestedThreads = calculateDynamicConcurrency(host)
        val headers = getHeaders(video)
        var size = download.totalSize

        if (size <= 0L) {
            try {
                executeCancellable(
                    client,
                    Request.Builder().url(downloadUrl).headers(headers).head().build(),
                ) { response ->
                    if (response.isSuccessful) size = response.header("Content-Length")?.toLongOrNull() ?: -1L
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.DEBUG) { "HEAD request failed: ${e.message}" }
            }
        }

        var rangeProbe = RangeProbe(supported = false, totalSize = -1L)
        if (size <= 0L || requestedThreads > 1) {
            try {
                rangeProbe = probeRangeSupport(client, downloadUrl, headers)
                if (rangeProbe.totalSize > 0L) size = rangeProbe.totalSize
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.DEBUG) { "Range support probe failed; using a single connection: ${e.message}" }
            }
        }
        download.totalSize = size
        if (size > 0L) checkFreeSpace(sandboxDir, size)

        val rangeSupported = rangeProbe.supported && rangeProbe.totalSize == size
        val threadCount = if (rangeSupported && size > 0L) {
            requestedThreads.coerceAtMost(size.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).coerceAtLeast(1)
        } else {
            1
        }
        download.activeThreads = threadCount

        val finalFile = File(sandboxDir, "$filename.tmp")
        if (size > 0L && threadCount > 1) {
            val partSize = size / threadCount
            val partFiles = (0 until threadCount).map { File(sandboxDir, "$filename.part$it") }
            val downloadedBytes = LongAdder()

            try {
                download.partProgress.clear()
                coroutineScope {
                    (0 until threadCount).map { index ->
                        async {
                            val coroutineContext = currentCoroutineContext()
                            val partFile = partFiles[index]
                            val partTotalSize = if (index == threadCount - 1) {
                                size - (index * partSize)
                            } else {
                                partSize
                            }
                            if (partFile.length() > partTotalSize) partFile.delete()
                            var localDownloaded = partFile.length()
                            downloadedBytes.add(localDownloaded)
                            download.partProgress[index] =
                                (localDownloaded.toDouble() / partTotalSize.coerceAtLeast(1L)).toFloat().coerceIn(0f, 1f)

                            retry(times = 5) {
                                val start = index * partSize + localDownloaded
                                val end = if (index == threadCount - 1) size - 1L else (index + 1L) * partSize - 1L
                                if (start > end) {
                                    if (localDownloaded == partTotalSize) {
                                        download.partProgress[index] = 1f
                                        return@retry
                                    }
                                    throw RangeNotSupportedException("Saved range part exceeds its assigned byte range")
                                }

                                val request = Request.Builder()
                                    .url(downloadUrl)
                                    .headers(headers)
                                    .header("Range", "bytes=$start-$end")
                                    .build()
                                executeCancellable(client, request) { response ->
                                    val contentRange = parseContentRange(response.header("Content-Range"))
                                        ?: throw RangeNotSupportedException("Server omitted Content-Range for a partial response")
                                    if (response.code != 206 ||
                                        contentRange.start != start ||
                                        contentRange.end != end ||
                                        contentRange.total != size
                                    ) {
                                        throw RangeNotSupportedException("Server returned an invalid Content-Range header")
                                    }
                                    val source = response.body?.source() ?: throw IOException("Empty response body")
                                    FileOutputStream(partFile, true).use { output ->
                                        val buffer = BufferPool.obtain()
                                        try {
                                            var read: Int
                                            var lastUpdate = System.currentTimeMillis()
                                            while (source.read(buffer).also { read = it } != -1) {
                                                coroutineContext.ensureActive()
                                                if (download.status == Download.State.PAUSED) throw CancellationException()
                                                output.write(buffer, 0, read)
                                                localDownloaded += read
                                                downloadedBytes.add(read.toLong())
                                                download.partProgress[index] =
                                                    (localDownloaded.toDouble() / partTotalSize.coerceAtLeast(1L)).toFloat().coerceIn(0f, 1f)

                                                val now = System.currentTimeMillis()
                                                if (now - lastUpdate >= 300L) {
                                                    download.update(downloadedBytes.sum(), size, false)
                                                    notifier.onProgressChange(download)
                                                    store.update(download)
                                                    lastUpdate = now
                                                }
                                            }
                                        } finally {
                                            BufferPool.recycle(buffer)
                                        }
                                    }
                                    if (localDownloaded != partTotalSize) {
                                        throw IOException("Range response ended before the requested bytes were received")
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }

                download.status = Download.State.MERGING
                download.progress = 0
                notifyProgress(download)
                FileOutputStream(finalFile).use { output ->
                    mergeChannels(partFiles, output.channel, download)
                }
                return UniFile.fromFile(finalFile)!!
            } catch (e: RangeNotSupportedException) {
                logcat(LogPriority.WARN) { "Server did not honor byte ranges; restarting this transfer as one stream." }
                partFiles.forEach(File::delete)
                download.clearProgress()
                download.totalSize = size
                download.activeThreads = 1
            }
        }

        // Safe single-stream path: used for servers without byte-range support and unknown sizes.
        download.partProgress.clear()
        download.activeThreads = 1
        retry {
            val start = if (finalFile.exists()) finalFile.length() else 0L
            if (size > 0L) download.partProgress[0] = (start.toFloat() / size).coerceIn(0f, 1f)
            val requestBuilder = Request.Builder().url(downloadUrl).headers(headers)
            if (start > 0L) requestBuilder.header("Range", "bytes=$start-")
            val coroutineContext = currentCoroutineContext()

            executeCancellable(client, requestBuilder.build()) { response ->
                if (response.code == 416 && start > 0L) {
                    finalFile.delete()
                    throw IOException("Range mismatch (HTTP 416); restarting download from byte 0")
                }
                if (!response.isSuccessful) throw IOException("Unexpected response code ${response.code}")
                val responseRange = parseContentRange(response.header("Content-Range"))
                if (response.code == 206) {
                    if (responseRange == null) {
                        throw IOException("Server returned a partial response without Content-Range")
                    }
                    if (responseRange.start != start || responseRange.end < responseRange.start) {
                        throw IOException("Partial response did not match the requested byte offset")
                    }
                    if (responseRange.total != null && responseRange.end >= responseRange.total) {
                        throw IOException("Partial response exceeded the source byte range")
                    }
                    if (responseRange.total != null && size > 0L && responseRange.total != size) {
                        throw IOException("Resume response size no longer matches the source")
                    }
                }
                if (size <= 0L) {
                    val contentLength = response.header("Content-Length")?.toLongOrNull() ?: -1L
                    size = responseRange?.total
                        ?: contentLength.takeIf { response.code == 200 }
                        ?: -1L
                    download.totalSize = size
                    if (size > 0L) checkFreeSpace(sandboxDir, size)
                } else if (response.code == 200) {
                    val fullContentLength = response.header("Content-Length")?.toLongOrNull() ?: -1L
                    if (fullContentLength > 0L && fullContentLength != size) {
                        size = fullContentLength
                        download.totalSize = size
                        checkFreeSpace(sandboxDir, size)
                    }
                }

                val append = start > 0L && response.code == 206
                val actualStart = if (append) start else 0L
                val source = response.body?.source() ?: throw IOException("Empty response body")
                FileOutputStream(finalFile, append).use { output ->
                    val buffer = BufferPool.obtain()
                    var totalRead = actualStart
                    try {
                        var read: Int
                        var lastUpdate = System.currentTimeMillis()
                        while (source.read(buffer).also { read = it } != -1) {
                            coroutineContext.ensureActive()
                            if (download.status == Download.State.PAUSED) throw CancellationException()
                            output.write(buffer, 0, read)
                            totalRead += read
                            if (size > 0L) {
                                download.partProgress[0] = (totalRead.toFloat() / size).coerceIn(0f, 1f)
                            }

                            val now = System.currentTimeMillis()
                            if (now - lastUpdate >= 300L) {
                                download.update(totalRead, size, false)
                                notifier.onProgressChange(download)
                                lastUpdate = now
                            }
                        }
                        if (size > 0L && totalRead < size) {
                            throw IOException("Response ended before the full file was downloaded")
                        }
                        if (size > 0L && totalRead > size) {
                            throw IOException("Response exceeded the expected source size")
                        }
                    } finally {
                        BufferPool.recycle(buffer)
                    }
                }
            }
        }
        return UniFile.fromFile(finalFile)!!
    }

    private fun resolveHlsUrl(baseUrl: String, reference: String): String {
        return if (reference.startsWith("http://", ignoreCase = true) || reference.startsWith("https://", ignoreCase = true)) {
            reference
        } else {
            runCatching { java.net.URI(baseUrl).resolve(reference).toString() }
                .getOrDefault(baseUrl.substringBeforeLast("/") + "/" + reference)
        }
    }

    private suspend fun nativeHlsDownload(
        download: Download,
        sandboxDir: File,
        filename: String,
        video: Video = download.video!!,
    ): UniFile {
        if (download.totalDuration <= 0L) {
            // HLS does not expose one content length; a non-zero duration lets Download estimate
            // remaining bytes from the completed-segment progress fraction.
            download.totalDuration = download.episode.totalSeconds.coerceAtLeast(1L)
        }
        val client = networkHelper.downloadClient
        val headers = getHeaders(video)

        var playlistUrl = video.videoUrl
        var lines: List<String>

        // RECURSIVE RESOLUTION: Handle Master Playlists by picking the first variant
        while (true) {
            lines = executeCancellable(
                client,
                Request.Builder().url(playlistUrl).headers(headers).build(),
            ) { response ->
                if (!response.isSuccessful) throw IOException("Failed to fetch playlist: ${response.code}")
                response.body?.string()?.lines().orEmpty()
            }

            val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF") }
            if (isMaster) {
                val streamInfIdx = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
                val subUrl = (if (streamInfIdx >= 0) {
                    lines.drop(streamInfIdx + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                } else {
                    null
                }) ?: lines.firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                    ?: throw IOException("No variant playlist found in master playlist")

                playlistUrl = resolveHlsUrl(playlistUrl, subUrl)
                logcat(LogPriority.INFO) { "HLS Engine: Resolved master playlist to variant: $playlistUrl" }
                continue
            }
            break
        }

        val segments = mutableListOf<String>()
        var encryptionKeyUrl: String? = null
        var encryptionIvHex: String? = null
        var mediaSequence = 0

        // Extract correct Media Sequence and AES Key
        for (line in lines) {
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSequence = line.substringAfter(":").toIntOrNull() ?: 0
            } else if (line.startsWith("#EXT-X-KEY:METHOD=AES-128")) {
                val match = Regex("URI=\"([^\"]+)\"").find(line)
                encryptionKeyUrl = match?.groupValues?.get(1)
                encryptionKeyUrl = encryptionKeyUrl?.let { resolveHlsUrl(playlistUrl, it) }
                encryptionIvHex = Regex("IV=0[xX]([0-9a-fA-F]+)").find(line)?.groupValues?.get(1)
            } else if (!line.startsWith("#") && line.isNotBlank()) {
                segments.add(resolveHlsUrl(playlistUrl, line))
            }
        }

        if (segments.isEmpty()) throw IOException("No segments found in HLS playlist")
        download.clearProgress()
        download.totalSize = -1L
        download.totalSegments = segments.size

        var secretKey: javax.crypto.spec.SecretKeySpec? = null
        val resolvedEncryptionKeyUrl = encryptionKeyUrl
        if (resolvedEncryptionKeyUrl != null) {
            val keyBytes = executeCancellable(
                client,
                Request.Builder().url(resolvedEncryptionKeyUrl).headers(headers).build(),
            ) { response ->
                if (!response.isSuccessful) throw IOException("Failed to fetch AES key: ${response.code}")
                response.body?.bytes() ?: throw IOException("Failed to read AES key")
            }
            if (keyBytes.size != 16) throw IOException("HLS AES-128 key must be 16 bytes")
            secretKey = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
        }

        val downloadedCount = java.util.concurrent.atomic.AtomicInteger()
        val downloadedBytes = java.util.concurrent.atomic.LongAdder()
        // ANZ -->
        val segmentIndex = java.util.concurrent.atomic.AtomicInteger(0) // ANZ: lock-free O(1) segment dispatch
        // ANZ <--
        val lastUpdate = AtomicLong(System.currentTimeMillis())

        val host = Uri.parse(video.videoUrl).host.orEmpty()
        val hlsThreadLimit = if (isLowRamDevice) 3 else 8
        val threadCount = calculateDynamicConcurrency(host).coerceAtMost(hlsThreadLimit)
        download.activeThreads = threadCount

        coroutineScope {
            repeat(threadCount) {
                launch {
                    // ANZ -->
                    // Reuse Cipher instance per worker thread to avoid 1500x Cipher.getInstance reflection
                    val workerCipher = if (secretKey != null) javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding") else null
                    // ANZ <--
                    while (isActive) {
                        if (download.status == Download.State.PAUSED) break
                        // ANZ -->
                        val segIdx = segmentIndex.getAndIncrement()
                        if (segIdx >= segments.size) break
                        val segUrl = segments[segIdx]
                        val segmentFile = File(sandboxDir, "seg_$segIdx.part")
                        // ANZ <--

                        if (segmentFile.exists() && segmentFile.length() > 0L) {
                            val currentCount = downloadedCount.incrementAndGet()
                            downloadedBytes.add(segmentFile.length())
                            download.downloadedSegments = currentCount
                            download.segmentProgress[segIdx] = true
                            continue
                        }

                        retry(times = 5) {
                            memorySemaphore.withPermit {
                                val request = Request.Builder().url(segUrl).headers(headers).build()
                                var data = executeCancellable(client, request) { response ->
                                    if (!response.isSuccessful) throw IOException("Segment failed: ${response.code}")
                                    response.body?.bytes()?.takeIf { it.isNotEmpty() }
                                        ?: throw IOException("HLS segment was empty")
                                }

                                coroutineContext.ensureActive()
                                if (download.status == Download.State.PAUSED) throw CancellationException()

                                // Each worker owns its Cipher instance, so decryption remains thread-safe.
                                workerCipher?.let { cipher ->
                                    val ivBytes = if (!encryptionIvHex.isNullOrBlank()) {
                                        val padded = encryptionIvHex!!.padStart(32, '0').takeLast(32)
                                        ByteArray(16) { i -> padded.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
                                    } else {
                                        val sequenceNumber = mediaSequence + segIdx
                                        java.nio.ByteBuffer.allocate(16).putLong(8, sequenceNumber.toLong()).array()
                                    }
                                    cipher.init(
                                        javax.crypto.Cipher.DECRYPT_MODE,
                                        secretKey,
                                        javax.crypto.spec.IvParameterSpec(ivBytes),
                                    )
                                    data = cipher.doFinal(data)
                                }
                                if (data.isEmpty()) throw IOException("Decrypted HLS segment was empty")

                                FileOutputStream(segmentFile).use { it.write(data) }
                                val currentCount = downloadedCount.incrementAndGet()
                                downloadedBytes.add(data.size.toLong())
                                download.downloadedSegments = currentCount
                                download.segmentProgress[segIdx] = true

                                val now = System.currentTimeMillis()
                                val previousUpdate = lastUpdate.get()
                                if (now - previousUpdate > 1000L || currentCount == segments.size) {
                                    if (currentCount == segments.size || lastUpdate.compareAndSet(previousUpdate, now)) {
                                        download.update(downloadedBytes.sum(), -1L, false)
                                        store.update(download)
                                        notifier.onProgressChange(download)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

    download.status = if (secretKey != null) Download.State.DECRYPTING else Download.State.MERGING
    download.progress = 0
    notifyProgress(download)

    val finalFile = File(sandboxDir, "$filename.ts")
    val totalMergeSize = segments.indices.sumOf { File(sandboxDir, "seg_$it.part").length() }
    checkFreeSpace(sandboxDir, totalMergeSize)

    java.io.FileOutputStream(finalFile).use { outStream ->
        val outChannel = outStream.channel
        val partFiles = segments.indices.map { File(sandboxDir, "seg_$it.part") }
        mergeChannels(partFiles, outChannel, download, totalMergeSize)
    }
    return UniFile.fromFile(finalFile)!!
}

    private fun isPackageInstalled(packageName: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
            false
        }
    }

    private suspend fun externalDownload(
        download: Download,
        animeDir: UniFile,
        episodeDirname: String,
        videoOverride: Video? = null,
        onHandoffComplete: () -> Unit = {},
    ): Boolean {
        val video = videoOverride ?: download.video ?: return false
        val url = video.videoUrl
        val packageName = preferences.externalDownloaderSelection().get()

        try {
            val intent = Intent(Intent.ACTION_VIEW)
            val animeTitle = download.anime.title
            val episodeName = download.episode.name
            val filename = DiskUtil.buildValidFilename("$animeTitle - $episodeName") + ".mp4"

            // Create the episode directory so external downloader can save inside it
            val episodeDir = animeDir.createDirectory(episodeDirname)
            val dirPath = episodeDir?.filePath ?: animeDir.filePath

            withUIContext {
                if (dirPath != null) {
                    context.copyToClipboard("Episode download location", dirPath)
                }
            }

            intent.setDataAndType(Uri.parse(url), "video/*")

            when {
                packageName.startsWith("idm.internet.download.manager") -> {
                    val headers = video.headers ?: (download.source as? HttpSource)?.headers
                    val bundle = Bundle()
                    headers?.let {
                        for (i in 0 until it.size) {
                            bundle.putString(it.name(i), it.value(i))
                        }
                    }

                    intent.apply {
                        putExtra("extra_filename", filename)
                        putExtra("extra_headers", bundle)
                        if (dirPath != null) {
                            putExtra("extra_path", dirPath)
                        }
                    }
                }
                packageName.startsWith("com.dv.adm") -> {
                    val headers = video.headers ?: (download.source as? HttpSource)?.headers
                    val bundle = Bundle()
                    headers?.let {
                        for (i in 0 until it.size) {
                            bundle.putString(it.name(i), it.value(i).replace("http", "h_ttp"))
                        }
                    }

                    intent.apply {
                        putExtra(
                            "com.dv.get.ACTION_LIST_ADD",
                            "${Uri.parse(url)}<info>$filename",
                        )
                        if (dirPath != null) {
                            putExtra("com.dv.get.ACTION_LIST_PATH", dirPath)
                        }
                        putExtra("android.media.intent.extra.HTTP_HEADERS", bundle)
                    }
                }
                else -> {
                    val headers = video.headers ?: (download.source as? HttpSource)?.headers
                    if (headers != null) {
                        val headersBundle = Bundle()
                        for (i in 0 until headers.size) {
                            headersBundle.putString(headers.name(i), headers.value(i))
                        }
                        intent.putExtra("android.media.intent.extra.HTTP_HEADERS", headersBundle)
                        
                        val headersArray = Array(headers.size) { i -> "${headers.name(i)}: ${headers.value(i)}" }
                        intent.putExtra("headers", headersArray)
                    }

                    intent.apply {
                        putExtra("title", "${download.anime.title} - ${download.episode.name}")
                        putExtra("filename", filename)
                        putExtra("extra_filename", filename)
                        if (dirPath != null) {
                            putExtra("extra_path", dirPath) // fallback 1DM
                            putExtra("com.dv.get.ext_dir", dirPath) // fallback ADM
                        }
                    }
                }
            }

            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            
            val pm = context.packageManager
            if (packageName.isNotBlank() && packageName != "None" && isPackageInstalled(packageName)) {
                intent.setPackage(packageName)
                // Attempt to find the specific downloader activity to bypass the 'Open With' dialog
                val resolveInfo = pm.queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                if (resolveInfo.isNotEmpty()) {
                    // Optimized for 1DM+: Look for Editor or Add activity first to avoid browser-only components
                    val bestMatch = resolveInfo.find { it.activityInfo.name.contains("Editor", ignoreCase = true) }
                                     ?: resolveInfo.find { it.activityInfo.name.contains("Add", ignoreCase = true) }
                                     ?: resolveInfo.find { it.activityInfo.name.contains("Download", ignoreCase = true) }
                                     ?: resolveInfo.first()
                    intent.component = ComponentName(bestMatch.activityInfo.packageName, bestMatch.activityInfo.name)
                }
            }
            
            try {
                context.startActivity(intent)
            } catch (e: Exception) {
                // Fallback to chooser if direct launch fails or component is invalid
                intent.component = null
                val chooser = Intent.createChooser(intent, "Download with...")
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
            }
            
            // Transfer lease ownership immediately after startActivity succeeds, before any cancellable delay.
            onHandoffComplete()
            // Explicitly remove from queue after successful handoff
            download.status = Download.State.DOWNLOADED
            _queueState.update { it - download }
            store.remove(download)
            notifier.dismissProgress(download)
            
            delay(1500) // Give external downloader time to register intent and prevent dropping multiple downloads
            return true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to launch external downloader: ${e.message}" }
            return false
        }
    }

    private suspend fun mergeChannels(
        partFiles: List<File>,
        outChannel: java.nio.channels.WritableByteChannel,
        download: Download,
        totalSizeOverride: Long = -1L
    ) {
        val totalMergeSize = if (totalSizeOverride > 0) totalSizeOverride else partFiles.sumOf { it.length() }
        var mergedBytes = 0L
        var lastUpdate = System.currentTimeMillis()
        // ANZ -->
        var fallbackBuffer: java.nio.ByteBuffer? = null
        // ANZ <--

        partFiles.forEach { partFile ->
            if (partFile.exists()) {
                java.io.FileInputStream(partFile).use { inStream ->
                    val inChannel = inStream.channel
                    val size = inChannel.size()
                    var remaining = size
                    var position = 0L
                    
                    while (remaining > 0) {
                        coroutineContext.ensureActive()
                        val toTransfer = Math.min(remaining, 4L * 1024 * 1024)
                        
                        // SAF COMPATIBILITY: SAF OutputStreams wrapped in Channels might not support transferTo
                        // We attempt transferTo first, then fallback to a manually managed buffer to avoid IPC overhead
                        try {
                            val transferred = inChannel.transferTo(position, toTransfer, outChannel)
                            if (transferred <= 0) {
                                // Fallback: Manual Buffered Copy
                                // ANZ -->
                                val buffer = fallbackBuffer ?: java.nio.ByteBuffer.allocateDirect(1024 * 1024).also { fallbackBuffer = it }
                                buffer.clear()
                                // ANZ <--
                                inChannel.position(position)
                                while (inChannel.read(buffer) > 0) {
                                    buffer.flip()
                                    outChannel.write(buffer)
                                    buffer.clear()
                                }
                                break
                            }
                            position += transferred
                            remaining -= transferred
                            mergedBytes += transferred
                        } catch (e: Exception) {
                            // Fallback on any Channel exception (e.g. UnsupportedOperation)
                            // ANZ -->
                            val buffer = fallbackBuffer ?: java.nio.ByteBuffer.allocateDirect(1024 * 1024).also { fallbackBuffer = it }
                            buffer.clear()
                            // ANZ <--
                            inChannel.position(position)
                            while (inChannel.read(buffer) > 0) {
                                buffer.flip()
                                outChannel.write(buffer)
                                buffer.clear()
                            }
                            mergedBytes += (size - position)
                            break
                        }

                        val now = System.currentTimeMillis()
                        if (now - lastUpdate > 500 && totalMergeSize > 0) {
                            download.progress = ((mergedBytes.toDouble() / totalMergeSize) * 100).toInt()
                            notifier.onProgressChange(download)
                            lastUpdate = now
                        }
                    }
                }
                partFile.delete()
            }
        }
    }

    private suspend fun ffmpegDownload(
        download: Download,
        sandboxDir: java.io.File,
        filename: String,
        video: Video = download.video!!,
    ): java.io.File {
        // PRO-LEVEL: Use sandboxDir for temp file to allow instant rename to final sandbox output
        val tmpFile = java.io.File(sandboxDir, "$filename.ffmpeg.tmp")
        val uniFile = UniFile.fromFile(tmpFile) ?: throw IOException("Failed to create temporary file for FFmpeg")
        val ffmpegFilename = uniFile.toFFmpegString(context)

        // PRE-FLIGHT: DASH/FFmpeg muxing requires space for [Raw Audio + Raw Video + Muxed Output]
        // We check for ~1.5x the total size as a safety margin for the muxing operation
        if (download.totalSize > 0) {
            checkFreeSpace(sandboxDir, (download.totalSize * 1.5).toLong())
        }

        val headers = video.headers ?: download.source.headers
        // ANZ -->
        val headerString = if (headers.size == 0) "" else headers.joinToString("") {
            "${it.first}: ${it.second}\r\n"
        }

        if (download.totalDuration <= 0L) { // ANZ
            if (download.episode.totalSeconds > 0) {
                download.totalDuration = download.episode.totalSeconds
            } else if (video.timestamps.isNotEmpty()) {
                val maxTimestamp = video.timestamps.maxOfOrNull { it.end }?.toLong() ?: 0L
                if (maxTimestamp > 0) {
                    download.totalDuration = maxTimestamp
                }
            } else if (video.videoUrl.contains(".mpd")) {
                download.totalDuration = extractMpdDuration(video.videoUrl, headers)
            }
        }

        val host = Uri.parse(video.videoUrl).host ?: ""
        val dashThreads = calculateDynamicConcurrency(host).coerceIn(3, 16)
        val ffmpegOptions = getFFmpegOptions(video, headerString, ffmpegFilename, dashThreads)

        // Initial UI State
        download.status = Download.State.DOWNLOADING
        download.activeThreads = dashThreads
        // ANZ <--
        notifier.onProgressChange(download)
        store.update(download)

        // ANZ -->
        val logBuffer = StringBuilder()
        val logCallback = LogCallback { log ->
            val msg = log.message ?: ""
            if (download.totalDuration <= 0L) {
                synchronized(logBuffer) {
                    logBuffer.append(msg)
                    if (logBuffer.length > 2000) {
                        logBuffer.delete(0, 1000)
                    }
                    val match = Regex("""Duration:\s*(\d+):(\d+):(\d+\.?\d*)""").find(logBuffer.toString())
                    if (match != null) {
                        val (h, m, s) = match.destructured
                        val totalSec = h.toLong() * 3600 + m.toLong() * 60 + s.toDouble().toLong()
                        if (totalSec > 0) {
                            download.totalDuration = totalSec
                        }
                    }
                }
            }
            if (log.level <= Level.AV_LOG_WARNING) {
                logcat(LogPriority.ERROR) { "FFmpeg: $msg" }
            }
        }

        var lastUpdate = System.currentTimeMillis()
        val statCallback = StatisticsCallback { s ->
            val now = System.currentTimeMillis()
            val outTime = (s.time / 1000.0).toLong()
            
            if (download.totalDuration <= 0L) {
                if (download.episode.totalSeconds > 0) {
                    download.totalDuration = download.episode.totalSeconds
                } else {
                    download.totalDuration = 1440L // Standard anime ~24 min fallback
                }
            }

            download.update(s.size, -1L, false)
            
            if (download.totalDuration > 0 && outTime > 0) {
                val timeProgress = (100 * outTime / download.totalDuration).toInt().coerceIn(0, 99)
                if (timeProgress > download.progress) {
                    download.progress = timeProgress
                }
            }
            // ANZ <--
            
            if (now - lastUpdate >= 300L) {
                lastUpdate = now
                notifier.onProgressChange(download)
                store.update(download)
            }
        }

        return suspendCancellableCoroutine { continuation ->
            val session = FFmpegKit.executeWithArgumentsAsync(
                ffmpegOptions,
                {
                    if (it.returnCode.isValueSuccess) {
                        // ANZ -->
                        download.progress = 100
                        // ANZ <--
                        val finalFile = java.io.File(sandboxDir, "$filename.mkv")
                        // INSTANT: renameTo works because both are in sandboxDir
                        if (!tmpFile.renameTo(finalFile)) {
                            // Backup: Copy if rename fails (unlikely)
                            tmpFile.copyTo(finalFile, overwrite = true)
                            tmpFile.delete()
                        }
                        continuation.resume(finalFile)
                    } else {
                        // ANZ -->
                        tmpFile.delete()
                        // ANZ <--
                        if (it.returnCode.isValueCancel) {
                            continuation.cancel()
                        } else {
                            continuation.resumeWithException(Exception("FFmpeg failed: ${it.returnCode}"))
                        }
                    }
                },
                logCallback,
                statCallback,
            )
            continuation.invokeOnCancellation {
                session.cancel()
                // ANZ -->
                tmpFile.delete()
                // ANZ <--
            }
        }
    }

    // ANZ -->
    private fun getFFmpegOptions(
        video: Video,
        headerString: String,
        ffmpegFilename: String,
        threadCount: Int = 4,
    ): Array<String> { // ANZ
        fun MutableList<String>.addNetworkOptions() {
            if (headerString.isNotBlank()) {
                add("-headers")
                add(headerString)
            }
            add("-reconnect")
            add("1")
            add("-reconnect_streamed")
            add("1")
            add("-reconnect_on_network_error")
            add("1")
            add("-reconnect_on_http_error")
            add("5xx")
            add("-reconnect_delay_max")
            add("5")
            add("-rw_timeout")
            add("15000000")
            add("-multiple_requests")
            add("1")
            add("-tcp_nodelay")
            add("1")
            add("-recv_buffer_size")
            add("1048576")
        }

        return buildList {
            add("-y")

            // Primary video input
            if (video.videoUrl.startsWith("http", ignoreCase = true)) {
                addNetworkOptions()
            }
            video.ffmpegStreamArgs.forEach { (key, value) ->
                if (key.isNotBlank()) {
                    add("-$key")
                    add(value)
                }
            }
            add("-thread_queue_size")
            add("4096")
            add("-i")
            add(video.videoUrl)

            // Audio track inputs
            video.audioTracks.forEach { track ->
                if (track.url.startsWith("http", ignoreCase = true)) {
                    addNetworkOptions()
                }
                add("-thread_queue_size")
                add("4096")
                add("-i")
                add(track.url)
            }

            // Stream mapping
            add("-map")
            add("0:v")
            video.audioTracks.indices.forEach { index ->
                add("-map")
                add("${index + 1}:a")
            }
            add("-map")
            add("0:a?")

            // Output codecs and container options
            add("-f")
            add("matroska")
            add("-c:v")
            add("copy")
            add("-c:a")
            add("copy")
            add("-reserve_index_space")
            add("100k")
            add("-max_interleave_delta")
            add("0")
            add("-cluster_size_limit")
            add("2097152")
            add("-threads")
            add(threadCount.toString())
            add("-filter_threads")
            add(threadCount.toString())

            // Track metadata
            video.audioTracks.forEachIndexed { i, t ->
                if (t.lang.isNotBlank()) {
                    add("-metadata:s:a:$i")
                    add("title=${t.lang}")
                }
            }

            video.ffmpegVideoArgs.forEach { (key, value) ->
                if (key.isNotBlank()) {
                    add("-$key")
                    add(value)
                }
            }
            // Destination file
            add(ffmpegFilename)
        }.toTypedArray()
    }

    private fun extractMpdDuration(url: String, headers: okhttp3.Headers?): Long {
        return try {
            val req = Request.Builder().url(url).apply {
                if (headers != null) headers(headers)
            }.build()
            val body = networkHelper.client.newCall(req).execute().use { it.body?.string() } ?: return 0L
            val match = Regex("""mediaPresentationDuration="PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?""").find(body)
            if (match != null) {
                val (h, m, s) = match.destructured
                val hours = h.toLongOrNull() ?: 0L
                val mins = m.toLongOrNull() ?: 0L
                val secs = s.toDoubleOrNull()?.toLong() ?: 0L
                hours * 3600 + mins * 60 + secs
            } else {
                0L
            }
        } catch (_: Exception) {
            0L
        }
    }
    // ANZ <--

    private suspend fun nativeDashMuxDownload(
        download: Download,
        sandboxDir: java.io.File,
        filename: String,
        video: Video = download.video!!,
    ): java.io.File = ffmpegDownload(download, sandboxDir, filename, video)
    private suspend fun torrentDownload(
        download: Download,
        sandboxDir: File,
        filename: String,
        destDir: UniFile? = null,
        activeVideo: Video = download.video!!,
    ): UniFile {
        retry {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            TorrentServerService.start()
            TorrentServerService.wait(10)
        }
        val sourceUrl = activeVideo.videoUrl
        val currentTorrent = retry {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            TorrentServerApi.addTorrent(
                link = sourceUrl,
                title = activeVideo.quality,
                poster = "",
                data = "",
                save = false,
            )
        }
        var index = 0
        if (sourceUrl.contains("index=")) {
            index = try {
                sourceUrl.substringAfter("index=")
                    .substringBefore("&").toInt()
            } catch (_: Exception) {
                0
            }
        }
        val torrentUrl = TorrentServerUtils.getTorrentPlayLink(currentTorrent, index)
        val resolvedTorrentVideo = activeVideo.copy(videoUrl = torrentUrl)
        return internalDownload(download, sandboxDir, filename, resolvedTorrentVideo)
    }

    private fun isNetworkConstraintFailed(): Boolean {
        val state = context.activeNetworkState()
        if (!state.isOnline) return true
        val requireWifi = preferences.downloadOnlyOverWifi().get()
        return requireWifi && !state.isWifi
    }

    private fun getNetworkConstraintErrorString(): String {
        val state = context.activeNetworkState()
        return if (!state.isOnline) {
            context.stringResource(MR.strings.download_notifier_no_network)
        } else {
            context.stringResource(MR.strings.download_notifier_text_only_wifi)
        }
    }


    private suspend fun downloadTelegramDirect(download: Download) {
        val key = download.anime.url.removePrefix(TELEGRAM_DIRECT_PREFIX)
        try {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            download.status = Download.State.DOWNLOADING
            notifyProgress(download)
            eu.kanade.tachiyomi.data.telegram.TelegramVideoDownloader.runQueuedDownload(
                context = context,
                download = download,
                onProgressUpdate = { notifyProgress(download) },
            )
            download.status = Download.State.DOWNLOADED
            notifyProgress(download)
            _queueState.update { it - download }
            store.remove(download)
            notifier.dismissProgress(download)
        } catch (e: CancellationException) {
            eu.kanade.tachiyomi.data.telegram.TelegramVideoDownloader.onDownloadCancelled(key)
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Telegram direct download failed: ${download.episode.name}" }
            download.status = Download.State.ERROR
            notifyProgress(download)
            notifier.onError(e.message)
        }
    }

    private suspend fun downloadCloudDirect(download: Download) {
        val key = download.anime.url.removePrefix(CLOUD_DIRECT_PREFIX)
        try {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            download.status = Download.State.DOWNLOADING
            notifyProgress(download)
            eu.kanade.tachiyomi.data.cloud.CloudVideoDownloader.runQueuedDownload(
                context = context,
                download = download,
                onProgressUpdate = { notifyProgress(download) },
            )
            download.status = Download.State.DOWNLOADED
            notifyProgress(download)
            _queueState.update { it - download }
            store.remove(download)
            notifier.dismissProgress(download)
        } catch (e: CancellationException) {
            eu.kanade.tachiyomi.data.cloud.CloudVideoDownloader.onDownloadCancelled(key)
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Cloud direct download failed: ${download.episode.name}" }
            download.status = Download.State.ERROR
            notifyProgress(download)
            notifier.onError(e.message)
        }
    }

    companion object {
        private const val TELEGRAM_DIRECT_PREFIX = "/tg/direct/"
        private const val CLOUD_DIRECT_PREFIX = "/cloud/direct/"
        const val TMP_DIR_SUFFIX = "_tmp"
        const val WARNING_NOTIF_TIMEOUT_MS = 30_000L
    }
}

private const val MIN_DISK_SPACE = 200L * 1024 * 1024

object BufferPool {
    private val pool = java.util.concurrent.ArrayBlockingQueue<ByteArray>(128)
    fun obtain(): ByteArray = pool.poll() ?: ByteArray(256 * 1024)
    fun recycle(buffer: ByteArray) { pool.offer(buffer) }
}
