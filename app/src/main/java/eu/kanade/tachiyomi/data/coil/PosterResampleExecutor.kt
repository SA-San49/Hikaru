package eu.kanade.tachiyomi.data.coil

import android.graphics.Bitmap
import android.os.Process
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Shared background executor and in-flight deduplication coordinator for parallel schedule
 * poster resampling and disk pre-caching.
 */
class PosterResampleExecutor(
    val isLowResourceDevice: Boolean,
) {
    data class ResampledPoster(
        val bitmap: Bitmap,
        val encodedBytes: ByteArray,
        val mimeType: String,
    )

    private val threadId = AtomicInteger(1)
    private val workerCount = if (isLowResourceDevice) LOW_RESOURCE_WORKERS else STANDARD_WORKERS

    private val helperDispatcher: CoroutineDispatcher = Executors.newFixedThreadPool(workerCount) { runnable ->
        Thread(
            {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            },
            "PosterResample-${threadId.getAndIncrement()}",
        ).apply {
            isDaemon = true
        }
    }.asCoroutineDispatcher()

    private val resampleSemaphore = Semaphore(workerCount)
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    val maxLongEdgePx: Int
        get() = if (isLowResourceDevice) LOW_RESOURCE_MAX_LONG_EDGE else STANDARD_MAX_LONG_EDGE

    val preloadDownloadConcurrency: Int
        get() = if (isLowResourceDevice) LOW_RESOURCE_DOWNLOAD_CONCURRENCY else STANDARD_DOWNLOAD_CONCURRENCY

    /**
     * Runs [block] deduplicated by [cacheKey]. If another coroutine is already processing the
     * same [cacheKey], awaits its completion and checks [onCacheHit] before recomputing.
     */
    suspend fun <T> runDeduplicated(
        cacheKey: String,
        onCacheHit: () -> T?,
        block: suspend () -> T,
    ): T {
        onCacheHit()?.let { return it }

        val created = CompletableDeferred<Boolean>()
        val existing = inFlight.putIfAbsent(cacheKey, created)
        if (existing != null) {
            val completed = existing.await()
            if (completed) {
                onCacheHit()?.let { return it }
            }
        }

        try {
            val result = block()
            if (existing == null) {
                created.complete(true)
            }
            return result
        } catch (e: CancellationException) {
            if (existing == null) {
                created.complete(false)
            }
            throw e
        } catch (e: Exception) {
            if (existing == null) {
                created.complete(false)
            }
            throw e
        } finally {
            if (existing == null) {
                inFlight.remove(cacheKey, created)
            }
        }
    }

    /**
     * Resamples [rawBytes] in parallel background workers without blocking on UI idle handlers,
     * returning both the decoded [Bitmap] for immediate display and compressed bytes for disk caching.
     */
    suspend fun resampleToBitmapAndBytes(
        rawBytes: ByteArray,
        targetWidthPx: Int,
        targetHeightPx: Int,
    ): ResampledPoster? {
        val (clampedW, clampedH) = AdaptivePosterResampler.clampDimensions(
            targetWidth = targetWidthPx,
            targetHeight = targetHeightPx,
            maxLongEdgePx = maxLongEdgePx,
        )
        return resampleSemaphore.withPermit {
            withContext(helperDispatcher) {
                currentCoroutineContext().ensureActive()
                val bitmap = AdaptivePosterResampler.resampleBytesToBitmap(
                    rawBytes = rawBytes,
                    targetWidth = clampedW,
                    targetHeight = clampedH,
                ) ?: return@withContext null
                val encoded = AdaptivePosterResampler.encodeCompressedBitmap(
                    bitmap = bitmap,
                    longestEdgePx = max(clampedW, clampedH),
                )
                if (encoded == null) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    return@withContext null
                }
                ResampledPoster(
                    bitmap = bitmap,
                    encodedBytes = encoded,
                    mimeType = AdaptivePosterResampler.processedMimeType(),
                )
            }
        }
    }

    /**
     * Resamples [rawBytes] directly to compressed bytes (used during background preloading so
     * memory pressure stays minimal while all posters are prepared in parallel).
     */
    suspend fun resampleBytes(
        rawBytes: ByteArray,
        targetWidthPx: Int,
        targetHeightPx: Int,
    ): ByteArray? {
        val (clampedW, clampedH) = AdaptivePosterResampler.clampDimensions(
            targetWidth = targetWidthPx,
            targetHeight = targetHeightPx,
            maxLongEdgePx = maxLongEdgePx,
        )
        return resampleSemaphore.withPermit {
            withContext(helperDispatcher) {
                currentCoroutineContext().ensureActive()
                AdaptivePosterResampler.resampleBytesToCompressedBytes(
                    rawBytes = rawBytes,
                    targetWidth = clampedW,
                    targetHeight = clampedH,
                )
            }
        }
    }

    suspend fun fitRawToCardBitmap(
        rawBytes: ByteArray,
        targetWidthPx: Int,
        targetHeightPx: Int,
    ): Bitmap? {
        val (clampedW, clampedH) = AdaptivePosterResampler.clampDimensions(
            targetWidth = targetWidthPx,
            targetHeight = targetHeightPx,
            maxLongEdgePx = maxLongEdgePx,
        )
        return resampleSemaphore.withPermit {
            withContext(helperDispatcher) {
                currentCoroutineContext().ensureActive()
                AdaptivePosterResampler.fitRawBytesToCardBitmap(
                    rawBytes = rawBytes,
                    targetWidth = clampedW,
                    targetHeight = clampedH,
                )
            }
        }
    }

    companion object {
        @Volatile
        var shared: PosterResampleExecutor? = null

        private const val LOW_RESOURCE_WORKERS = 3
        private const val STANDARD_WORKERS = 4
        private const val LOW_RESOURCE_DOWNLOAD_CONCURRENCY = 4
        private const val STANDARD_DOWNLOAD_CONCURRENCY = 6
        private const val LOW_RESOURCE_MAX_LONG_EDGE = 1440
        private const val STANDARD_MAX_LONG_EDGE = 2160
    }
}
