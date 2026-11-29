package eu.kanade.tachiyomi.data.download.model

import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.ProgressListener
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tachiyomi.domain.anime.interactor.GetAnime
import tachiyomi.domain.anime.model.Anime
import tachiyomi.domain.episode.interactor.GetEpisode
import tachiyomi.domain.episode.model.Episode
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

data class Download(
    val source: HttpSource,
    val anime: Anime,
    val episode: Episode,
    val changeDownloader: Boolean = false,
    var video: Video? = null,
    var selectedAudioTracks: List<Track> = emptyList(),
    var selectedSubtitleTracks: List<Track> = emptyList(),
) : ProgressListener {

    @Transient
    private val _statusFlow = MutableStateFlow(State.NOT_DOWNLOADED)

    @Transient
    val statusFlow = _statusFlow.asStateFlow()
    var status: State = State.NOT_DOWNLOADED
        set(value) {
            if (field == value) return
            field = value
            _statusFlow.update { value }
        }

    @Transient
    private val progressStateFlow = MutableStateFlow(0)

    @Transient
    val progressFlow = progressStateFlow.asStateFlow()
    var progress: Int = 0
        set(value) {
            // PRO-LEVEL: Prevent StateFlow flood by only updating on actual integer changes
            if (field == value) return
            field = value
            progressStateFlow.update { value }
        }

    // Rich Notification Fields
    @Transient var speed: String = ""

    @Transient var eta: String = ""

    @Transient var etaSecondsRemaining: Long? = null

    @Transient var speedBytesPerSecond: Double = 0.0
    var totalSize: Long = -1L
    var totalDuration: Long = 0L

    @Transient var downloadedSize: String = ""

    @Transient var downloadedSegments: Int = 0
    var totalSegments: Int = 0

    @Transient var activeThreads: Int = 0
    var engineType: String = "" // "HLS", "DASH", or "Normal"

    @Transient var interruptedState: State? = null

    // 1DM-style granular progress
    @Transient val partProgress = ConcurrentHashMap<Int, Float>()

    @Transient val segmentProgress = ConcurrentHashMap<Int, Boolean>()

    @Transient var lastNotifiedTime: Long = 0L

    // PERFORMANCE: Atomic accumulators for lock-free metric updates
    private val totalBytesAccumulator = AtomicLong(0)
    val downloadedBytesCount: Long
        get() = totalBytesAccumulator.get()

    val exactProgressFraction: Float
        get() {
            val total = totalSize
            if (total > 0L) {
                return (totalBytesAccumulator.get().toDouble() / total.toDouble())
                    .toFloat()
                    .coerceIn(0f, 1f)
            }
            if (totalSegments > 0) {
                return (downloadedSegments.toDouble() / totalSegments.toDouble())
                    .toFloat()
                    .coerceIn(0f, 1f)
            }
            return (progress / PERCENT_MAX_DOUBLE).toFloat().coerceIn(0f, 1f)
        }

    @Transient
    private var speedWindow: ArrayDeque<Pair<Long, Long>>? = null

    @Transient
    private var lastByteGrowthTime: Long = 0L

    @Transient
    private var lastObservedBytes: Long = 0L

    @Transient
    private var lastMetricComputeTime: Long = 0L

    @Volatile
    private var ewmaSpeedBytesPerSec: Double = 0.0

    private fun ensureSpeedWindow(): ArrayDeque<Pair<Long, Long>> =
        speedWindow ?: ArrayDeque<Pair<Long, Long>>().also { speedWindow = it }

    /**
     * Updates the status of the download
     */
    override fun update(bytesRead: Long, contentLength: Long, done: Boolean) {
        if (contentLength > 0L) {
            totalSize = contentLength
        }
        val clampedBytes = bytesRead.coerceAtLeast(0L)
        totalBytesAccumulator.set(clampedBytes)

        val newProgress = when {
            totalSize > 0L -> (PERCENT_MAX_INT * clampedBytes / totalSize).toInt().coerceIn(0, PERCENT_MAX_INT)
            totalSegments > 0 -> (PERCENT_MAX_INT * downloadedSegments / totalSegments).toInt().coerceIn(0, PERCENT_MAX_INT)
            progress > 0 -> progress
            else -> 0
        }

        calculateSpeed(clampedBytes, forceMetricsRefresh = done)

        if (progress != newProgress) progress = newProgress
    }

    /**
     * Updates only the speed of the download
     */
    fun updateSpeed(bytesRead: Long) {
        val clampedBytes = bytesRead.coerceAtLeast(0L)
        totalBytesAccumulator.set(clampedBytes)
        calculateSpeed(clampedBytes, forceMetricsRefresh = false)
    }

    fun refreshMetricsIfActive(force: Boolean = false) {
        if (status != State.DOWNLOADING) return
        val currentBytes = totalBytesAccumulator.get()
        if (currentBytes > 0L) {
            calculateSpeed(currentBytes, forceMetricsRefresh = force)
        }
    }

    @Synchronized
    fun clearProgress() {
        progress = 0
        speed = ""
        eta = ""
        etaSecondsRemaining = null
        speedBytesPerSecond = 0.0
        downloadedSize = ""
        downloadedSegments = 0
        totalSegments = 0
        activeThreads = 0
        partProgress.clear()
        segmentProgress.clear()
        totalBytesAccumulator.set(0L)
        ensureSpeedWindow().clear()
        lastByteGrowthTime = 0L
        lastObservedBytes = 0L
        lastMetricComputeTime = 0L
        ewmaSpeedBytesPerSec = 0.0
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    @Synchronized
    private fun calculateSpeed(bytesRead: Long, forceMetricsRefresh: Boolean) {
        downloadedSize = if (totalSize > bytesRead) {
            "${formatSize(bytesRead)} / ${formatSize(totalSize)}"
        } else {
            formatSize(bytesRead)
        }

        if (bytesRead <= 0L) return

        val now = System.currentTimeMillis()
        val window = ensureSpeedWindow()
        if (window.isEmpty()) {
            window.addLast(now to bytesRead)
            lastByteGrowthTime = now
            lastObservedBytes = bytesRead
            lastMetricComputeTime = now
            return
        }

        if (bytesRead < lastObservedBytes) {
            window.clear()
            window.addLast(now to bytesRead)
            lastByteGrowthTime = now
            lastObservedBytes = bytesRead
            lastMetricComputeTime = now
            return
        }

        if (bytesRead > lastObservedBytes) {
            lastObservedBytes = bytesRead
            lastByteGrowthTime = now
            if (now - window.last().first >= MIN_SAMPLE_PUSH_MS) {
                window.addLast(now to bytesRead)
            } else {
                window.removeLast()
                window.addLast(now to bytesRead)
            }
        }

        val cutoff = now - SPEED_WINDOW_MS
        while (window.size > 2 && window[1].first <= cutoff) {
            window.removeFirst()
        }

        if (!forceMetricsRefresh && (now - lastMetricComputeTime) < SPEED_COMPUTE_INTERVAL_MS) {
            return
        }

        val oldest = window.first()
        val elapsedSec = (now - oldest.first) / MILLIS_PER_SECOND_DOUBLE
        if (elapsedSec < MIN_SPEED_WINDOW_SECS) {
            return
        }

        val windowBytes = (lastObservedBytes - oldest.second).coerceAtLeast(0L)
        val rawWindowSpeed = if (now - lastByteGrowthTime >= STALL_ZERO_TIMEOUT_MS) {
            0.0
        } else {
            windowBytes / elapsedSec
        }
        val smoothSpeed = if (ewmaSpeedBytesPerSec <= 0.0) {
            rawWindowSpeed
        } else if (rawWindowSpeed <= 0.0) {
            0.0
        } else {
            (EWMA_CURRENT_WEIGHT * rawWindowSpeed) + (EWMA_PREVIOUS_WEIGHT * ewmaSpeedBytesPerSec)
        }.coerceAtLeast(0.0)

        ewmaSpeedBytesPerSec = smoothSpeed
        speedBytesPerSecond = smoothSpeed
        lastMetricComputeTime = now

        speed = when {
            smoothSpeed >= BYTES_PER_MB -> "%.2f MB/s".format(smoothSpeed / BYTES_PER_MB)
            smoothSpeed >= BYTES_PER_KB -> "%.1f KB/s".format(smoothSpeed / BYTES_PER_KB)
            else -> "${smoothSpeed.toLong()} B/s"
        }

        if (totalSize > bytesRead && smoothSpeed > 0.0) {
            val remainingBytes = totalSize - bytesRead
            val remainingSeconds = ceil(remainingBytes / smoothSpeed).toLong().coerceAtLeast(1L)
            etaSecondsRemaining = remainingSeconds
            eta = formatRemainingTime(remainingSeconds)
        } else if (totalDuration > 0L && progress > 0 && smoothSpeed > 0.0) {
            val downloadedFraction = (progress / PERCENT_MAX_DOUBLE).coerceIn(MIN_PROGRESS_FRACTION, 1.0)
            val estimatedTotal = bytesRead / downloadedFraction
            val remainingBytes = (estimatedTotal - bytesRead).toLong().coerceAtLeast(0L)
            val remainingSeconds = ceil(remainingBytes / smoothSpeed).toLong().coerceAtLeast(1L)
            etaSecondsRemaining = remainingSeconds
            eta = formatRemainingTime(remainingSeconds)
        } else {
            etaSecondsRemaining = null
            eta = ""
        }
    }

    private fun formatRemainingTime(seconds: Long): String {
        return when {
            seconds >= SECONDS_PER_HOUR -> "%dh %dm %ds".format(
                seconds / SECONDS_PER_HOUR,
                (seconds % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE,
                seconds % SECONDS_PER_MINUTE,
            )
            seconds >= SECONDS_PER_MINUTE -> "%dm %ds".format(
                seconds / SECONDS_PER_MINUTE,
                seconds % SECONDS_PER_MINUTE,
            )
            else -> "%ds".format(seconds)
        }
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes >= BYTES_PER_GB -> "%.2f GB".format(bytes.toDouble() / BYTES_PER_GB)
            bytes >= BYTES_PER_MB -> "%.1f MB".format(bytes.toDouble() / BYTES_PER_MB)
            bytes >= BYTES_PER_KB -> "%.1f KB".format(bytes.toDouble() / BYTES_PER_KB)
            else -> "$bytes B"
        }
    }

    enum class State(val value: Int) {
        NOT_DOWNLOADED(0),
        QUEUE(1),
        DOWNLOADING(2),
        DOWNLOADED(3),
        ERROR(4),
        PAUSED(5),
        MERGING(6),
        DECRYPTING(7),
        FINALIZING(8),
    }

    companion object {
        private const val PERCENT_MAX_INT = 100
        private const val PERCENT_MAX_DOUBLE = 100.0
        private const val MIN_PROGRESS_FRACTION = 0.01
        private const val MILLIS_PER_SECOND_DOUBLE = 1000.0
        private const val SPEED_WINDOW_MS = 6_000L
        private const val SPEED_COMPUTE_INTERVAL_MS = 1_250L
        private const val MIN_SAMPLE_PUSH_MS = 200L
        private const val MIN_SPEED_WINDOW_SECS = 0.50
        private const val STALL_ZERO_TIMEOUT_MS = 6_500L
        private const val EWMA_CURRENT_WEIGHT = 0.35
        private const val EWMA_PREVIOUS_WEIGHT = 0.65
        private const val BYTES_PER_KB = 1024L
        private const val BYTES_PER_MB = 1024L * 1024L
        private const val BYTES_PER_GB = 1024L * 1024L * 1024L
        private const val SECONDS_PER_MINUTE = 60L
        private const val SECONDS_PER_HOUR = 3600L

        suspend fun fromEpisodeId(
            episodeId: Long,
            getEpisode: GetEpisode = Injekt.get(),
            getAnime: GetAnime = Injekt.get(),
            sourceManager: SourceManager = Injekt.get(),
        ): Download? {
            val episode = getEpisode.await(episodeId) ?: return null
            val anime = getAnime.await(episode.animeId) ?: return null
            val source = sourceManager.get(anime.source) as? HttpSource ?: return null

            return Download(source, anime, episode)
        }
    }
}
