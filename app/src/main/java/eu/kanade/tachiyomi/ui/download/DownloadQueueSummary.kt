package eu.kanade.tachiyomi.ui.download

import eu.kanade.tachiyomi.data.download.model.Download
import kotlin.math.ceil
import kotlin.math.max

internal data class DownloadQueueSummary(
    val remainingCount: Int = 0,
    val activeCount: Int = 0,
    val waitingCount: Int = 0,
    val failedCount: Int = 0,
    val progressPercent: Int = 0,
    val progressFraction: Float = 0f,
    val speedBytesPerSecond: Long = 0L,
    val etaSeconds: Long? = null,
)

internal object DownloadQueueEtaEstimator {

    private const val PERCENT_MAX = 100.0
    private const val PERCENT_MAX_INT = 100
    private const val MIN_REMAINING_FRACTION = 0.01

    /** Estimates the time until the queue drains, using active download ETAs as a service-time sample. */
    fun estimate(
        activeEtasSeconds: List<Long>,
        waitingCount: Int,
        maxConcurrentDownloads: Int,
        activeCount: Int = activeEtasSeconds.size,
    ): Long? {
        val etas = activeEtasSeconds.filter { it >= 0L }.sorted()
        if (etas.isEmpty()) return null

        val medianEta = etas[etas.size / 2]
        val concurrentLimit = maxConcurrentDownloads.coerceAtLeast(1)
        val remainingCount = max(etas.size, activeCount) + waitingCount.coerceAtLeast(0)
        val waves = (remainingCount + concurrentLimit - 1) / concurrentLimit
        val queueEstimate = if (waves == 0) 0L else {
            medianEta.coerceAtMost(Long.MAX_VALUE / waves) * waves
        }
        return max(etas.last(), queueEstimate)
    }

    /**
     * Byte-accurate queue ETA using real remaining bytes across active + queued items
     * divided by combined active throughput, falling back to service-time waves for
     * downloads whose total size is unknown.
     */
    fun estimateFromDownloads(
        downloads: List<Download>,
        maxConcurrentDownloads: Int,
    ): Long? {
        val active = downloads.filter {
            it.status == Download.State.DOWNLOADING ||
                it.status == Download.State.MERGING ||
                it.status == Download.State.DECRYPTING ||
                it.status == Download.State.FINALIZING
        }
        val waiting = downloads.filter {
            it.status == Download.State.QUEUE || it.status == Download.State.PAUSED
        }
        val downloading = active.filter { it.status == Download.State.DOWNLOADING }
        val activeEtas = downloading.mapNotNull { it.etaSecondsRemaining }
        val combinedSpeed = downloading.sumOf { it.speedBytesPerSecond.coerceAtLeast(0.0) }
        if (combinedSpeed <= 0.0) {
            return estimate(
                activeEtasSeconds = activeEtas,
                waitingCount = waiting.size,
                maxConcurrentDownloads = maxConcurrentDownloads,
                activeCount = active.size,
            )
        }

        var knownRemainingBytes = 0.0
        var unknownItemsCount = 0
        val knownActiveFullSeconds = mutableListOf<Long>()

        for (item in downloading + waiting) {
            val total = item.totalSize
            val downloaded = item.downloadedBytesCount.coerceAtLeast(0L)
            if (total > 0L) {
                val rem = (total - downloaded).coerceAtLeast(0L).toDouble()
                knownRemainingBytes += rem
                if (item.status == Download.State.DOWNLOADING && item.speedBytesPerSecond > 0.0) {
                    val fullSecs = ceil(total / item.speedBytesPerSecond).toLong().coerceAtLeast(1L)
                    knownActiveFullSeconds += fullSecs
                }
            } else {
                val eta = item.etaSecondsRemaining
                if (eta != null && item.status == Download.State.DOWNLOADING && item.progress in 1 until PERCENT_MAX_INT) {
                    val remFraction = ((PERCENT_MAX - item.progress) / PERCENT_MAX)
                        .coerceAtLeast(MIN_REMAINING_FRACTION)
                    val fullSecs = ceil(eta / remFraction).toLong().coerceAtLeast(1L)
                    knownActiveFullSeconds += fullSecs
                    knownRemainingBytes += eta * item.speedBytesPerSecond.coerceAtLeast(0.0)
                } else {
                    unknownItemsCount++
                }
            }
        }

        val bytesEta = if (knownRemainingBytes > 0.0) {
            ceil(knownRemainingBytes / combinedSpeed).toLong().coerceAtLeast(1L)
        } else {
            0L
        }
        val unknownEta = if (unknownItemsCount > 0) {
            val sampleEtas = (knownActiveFullSeconds + activeEtas).sorted()
            estimate(
                activeEtasSeconds = sampleEtas,
                waitingCount = max(0, unknownItemsCount - active.size),
                maxConcurrentDownloads = maxConcurrentDownloads,
                activeCount = minOf(active.size, unknownItemsCount),
            ) ?: 0L
        } else {
            0L
        }

        if (waiting.isEmpty() && active.size == 1 && downloading.size == 1) {
            return downloading.first().etaSecondsRemaining ?: bytesEta.takeIf { it > 0L }
        }
        val maxSingleActiveEta = activeEtas.maxOrNull() ?: 0L
        val combinedEta = max(maxSingleActiveEta, bytesEta + unknownEta)
        return combinedEta.takeIf { it > 0L } ?: activeEtas.maxOrNull()
    }
}
