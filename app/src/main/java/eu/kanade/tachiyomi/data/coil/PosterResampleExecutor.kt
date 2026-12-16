package eu.kanade.tachiyomi.data.coil

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Looper
import android.os.MessageQueue
import android.os.Process
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shared background executor and deduplication coordinator for:
 * 1. Schedule per-card Lanczos-3 poster resampling ([resampleBytes]).
 * 2. App-wide Real-ESRGAN NCNN Vulkan GPU AI upscaling ([upscalePosterWithAi]) running parallel
 *    compute workers for instant 2x / 4x cover enhancement.
 */
class PosterResampleExecutor(
    val isLowResourceDevice: Boolean,
    private val appContext: Context? = null,
) {

    data class ProcessedPosterPayload(
        val bytes: ByteArray,
        val mimeType: String,
    )

    private val threadId = AtomicInteger(1)
    private val workerCount = if (isLowResourceDevice) LOW_RESOURCE_WORKERS else STANDARD_WORKERS
    private val gpuWorkerCount = if (isLowResourceDevice) LOW_RESOURCE_GPU_WORKERS else STANDARD_GPU_WORKERS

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

    private val gpuDispatcher: CoroutineDispatcher = Executors.newFixedThreadPool(gpuWorkerCount) { runnable ->
        Thread(
            {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            },
            "PosterGpuAi-${threadId.getAndIncrement()}",
        ).apply {
            isDaemon = true
        }
    }.asCoroutineDispatcher()

    private val warmupScope = CoroutineScope(SupervisorJob() + gpuDispatcher)
    private val resampleSemaphore = Semaphore(workerCount)
    private val gpuSemaphore = Semaphore(gpuWorkerCount)
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    val maxLongEdgePx: Int
        get() = if (isLowResourceDevice) LOW_RESOURCE_MAX_LONG_EDGE else STANDARD_MAX_LONG_EDGE

    fun warmupGpuAsync() {
        val ctx = appContext ?: return
        warmupScope.launch {
            RealEsrganNative.warmup(ctx)
        }
    }

    /**
     * Runs [block] deduplicated by [cacheKey]. If another coroutine is already processing the
     * same [cacheKey], awaits its completion and tries [onCacheHit] before recomputing.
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
     * Waits briefly for a main-thread idle window so UI scrolling stays smooth, then executes
     * Lanczos-3 resampling on the background helper pool bounded by [resampleSemaphore].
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
        awaitMainThreadIdleBriefly()
        return resampleSemaphore.withPermit {
            withContext(helperDispatcher) {
                currentCoroutineContext().ensureActive()
                AdaptivePosterResampler.resampleBytesToCompressedBytes(
                    rawBytes = rawBytes,
                    targetWidth = clampedW,
                    targetHeight = clampedH,
                    yieldHook = { Thread.yield() },
                )
            }
        }
    }

    /**
     * Upscales [rawBytes] on Vulkan GPU using Real-ESRGAN AnimeVideo v3 (`2x` or `4x`), running
     * up to [gpuWorkerCount] jobs in parallel. Falls back to Lanczos-3 automatically on CPU-only
     * devices where hardware Vulkan is unavailable.
     */
    suspend fun upscalePosterWithAi(
        rawBytes: ByteArray,
        scale: Int,
    ): ProcessedPosterPayload? {
        if (rawBytes.isEmpty()) return null
        val safeScale = if (scale >= SCALE_4X) SCALE_4X else SCALE_2X

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        val ctx = appContext
        val hasGpu = if (ctx != null) {
            RealEsrganNative.initialize(ctx)
        } else {
            RealEsrganNative.isVulkanAvailable()
        }

        if (hasGpu) {
            val isWeakGpu = isLowResourceDevice || RealEsrganNative.isLowEndGpu()
            val (inW, inH) = computeAiInputDimensions(
                srcWidth = srcW,
                srcHeight = srcH,
                scale = safeScale,
                isLowEndDevice = isWeakGpu,
            )
            val gpuPayload = gpuSemaphore.withPermit {
                withContext(gpuDispatcher) {
                    currentCoroutineContext().ensureActive()
                    runGpuUpscale(rawBytes, srcW, srcH, inW, inH, safeScale)
                }
            }
            if (gpuPayload != null) {
                return gpuPayload
            }
        }

        val (fallbackW, fallbackH) = AdaptivePosterResampler.clampDimensions(
            targetWidth = srcW * safeScale,
            targetHeight = srcH * safeScale,
            maxLongEdgePx = maxLongEdgePx,
        )
        val fallbackBytes = resampleSemaphore.withPermit {
            withContext(helperDispatcher) {
                currentCoroutineContext().ensureActive()
                AdaptivePosterResampler.resampleBytesToCompressedBytes(
                    rawBytes = rawBytes,
                    targetWidth = fallbackW,
                    targetHeight = fallbackH,
                    yieldHook = { Thread.yield() },
                )
            }
        } ?: return null

        return ProcessedPosterPayload(
            bytes = fallbackBytes,
            mimeType = AdaptivePosterResampler.processedMimeType(),
        )
    }

    private fun runGpuUpscale(
        rawBytes: ByteArray,
        srcW: Int,
        srcH: Int,
        inW: Int,
        inH: Int,
        scale: Int,
    ): ProcessedPosterPayload? {
        val sampleSize = AdaptivePosterResampler.computeSampleSize(srcW, srcH, inW, inH)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts) ?: return null
        var preparedInput: Bitmap? = null
        var upscaled: Bitmap? = null
        try {
            preparedInput = if (decoded.width > inW || decoded.height > inH) {
                Bitmap.createScaledBitmap(decoded, inW, inH, true)
            } else {
                decoded
            }
            upscaled = RealEsrganNative.upscaleBitmap(preparedInput, scale) ?: return null
            val hasAlpha = upscaled.hasAlpha()
            val stream = ByteArrayOutputStream(DEFAULT_COMPRESS_BUFFER_BYTES)
            val format = if (hasAlpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val quality = if (hasAlpha) PNG_QUALITY else JPEG_FAST_QUALITY
            upscaled.compress(format, quality, stream)
            val mime = if (hasAlpha) MIME_PNG else MIME_JPEG
            return ProcessedPosterPayload(bytes = stream.toByteArray(), mimeType = mime)
        } finally {
            upscaled?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            if (preparedInput != null && preparedInput !== decoded && !preparedInput.isRecycled) {
                preparedInput.recycle()
            }
            if (!decoded.isRecycled) {
                decoded.recycle()
            }
        }
    }

    private suspend fun awaitMainThreadIdleBriefly() {
        withTimeoutOrNull(MAIN_IDLE_WAIT_TIMEOUT_MS) {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val queue = Looper.myQueue()
                    val handler = MessageQueue.IdleHandler {
                        if (cont.isActive) {
                            cont.resume(Unit)
                        }
                        false
                    }
                    queue.addIdleHandler(handler)
                    cont.invokeOnCancellation {
                        queue.removeIdleHandler(handler)
                    }
                }
            }
        }
    }

    companion object {
        @Volatile
        var shared: PosterResampleExecutor? = null

        private const val SCALE_2X = 2
        private const val SCALE_4X = 4

        private const val LOW_RESOURCE_WORKERS = 1
        private const val STANDARD_WORKERS = 2
        private const val LOW_RESOURCE_GPU_WORKERS = 2
        private const val STANDARD_GPU_WORKERS = 3
        private const val MAIN_IDLE_WAIT_TIMEOUT_MS = 16L
        private const val LOW_RESOURCE_MAX_LONG_EDGE = 1440
        private const val STANDARD_MAX_LONG_EDGE = 2160

        private const val MAX_OUT_SHORT_2X_LOW = 720
        private const val MAX_OUT_SHORT_2X_HIGH = 960
        private const val MAX_OUT_LONG_2X_LOW = 1440
        private const val MAX_OUT_LONG_2X_HIGH = 1920

        private const val MAX_OUT_SHORT_4X_LOW = 1080
        private const val MAX_OUT_SHORT_4X_HIGH = 1440
        private const val MAX_OUT_LONG_4X_LOW = 1620
        private const val MAX_OUT_LONG_4X_HIGH = 2160

        private const val DEFAULT_COMPRESS_BUFFER_BYTES = 65_536
        private const val JPEG_FAST_QUALITY = 92
        private const val PNG_QUALITY = 100
        private const val MIME_JPEG = "image/jpeg"
        private const val MIME_PNG = "image/png"

        /**
         * Bounds the neural network input dimensions before GPU inference so output resolution
         * stays ultra-crisp (720p-1440p) while completing in milliseconds even on Vivo Y20.
         */
        internal fun computeAiInputDimensions(
            srcWidth: Int,
            srcHeight: Int,
            scale: Int,
            isLowEndDevice: Boolean,
        ): Pair<Int, Int> {
            val safeW = srcWidth.coerceAtLeast(1)
            val safeH = srcHeight.coerceAtLeast(1)
            val safeScale = if (scale >= SCALE_4X) SCALE_4X else SCALE_2X
            val maxOutShort = when {
                safeScale == SCALE_2X && isLowEndDevice -> MAX_OUT_SHORT_2X_LOW
                safeScale == SCALE_2X -> MAX_OUT_SHORT_2X_HIGH
                isLowEndDevice -> MAX_OUT_SHORT_4X_LOW
                else -> MAX_OUT_SHORT_4X_HIGH
            }
            val maxOutLong = when {
                safeScale == SCALE_2X && isLowEndDevice -> MAX_OUT_LONG_2X_LOW
                safeScale == SCALE_2X -> MAX_OUT_LONG_2X_HIGH
                isLowEndDevice -> MAX_OUT_LONG_4X_LOW
                else -> MAX_OUT_LONG_4X_HIGH
            }
            val maxInShort = (maxOutShort / safeScale).coerceAtLeast(1)
            val maxInLong = (maxOutLong / safeScale).coerceAtLeast(1)
            val srcShort = min(safeW, safeH).toFloat()
            val srcLong = max(safeW, safeH).toFloat()
            val shrink = min(1f, min(maxInShort / srcShort, maxInLong / srcLong))
            val outW = (safeW * shrink).roundToInt().coerceAtLeast(1)
            val outH = (safeH * shrink).roundToInt().coerceAtLeast(1)
            return outW to outH
        }
    }
}
