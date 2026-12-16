package eu.kanade.tachiyomi.data.coil

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Looper
import android.os.MessageQueue
import android.os.Process
import android.os.SystemClock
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
 * 1. Schedule per-card ringing-free poster resampling ([resampleBytes]).
 * 2. App-wide Real-ESRGAN NCNN Vulkan GPU AI upscaling ([upscalePosterWithAi]) using a dedicated
 *    serialized GPU compute lane + parallel decode/encode workers.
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

    private val gpuDispatcher: CoroutineDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(
            {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            },
            "PosterGpuAi-1",
        ).apply {
            isDaemon = true
        }
    }.asCoroutineDispatcher()

    private val warmupScope = CoroutineScope(SupervisorJob() + gpuDispatcher)
    private val resampleSemaphore = Semaphore(workerCount)
    private val gpuSemaphore = Semaphore(GPU_QUEUE_PERMITS)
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
     * ringing-free resampling on the background helper pool bounded by [resampleSemaphore].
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
     * Upscales [rawBytes] on Vulkan GPU using Real-ESRGAN AnimeVideo v3 (`2x` or `4x`).
     * Uses surface-aware input sizing so small grid thumbnails complete in a single GPU pass in
     * milliseconds while enlarged/fullscreen covers receive un-crushed source pixels for maximum
     * visible AI detail.
     */
    suspend fun upscalePosterWithAi(
        rawBytes: ByteArray,
        scale: Int,
        surfaceTier: GlobalPosterSurfaceTier = GlobalPosterSurfaceTier.FULL,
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
                surfaceTier = surfaceTier,
            )
            val decoded = withContext(helperDispatcher) {
                currentCoroutineContext().ensureActive()
                decodePreparedInputBitmap(rawBytes, srcW, srcH, inW, inH)
            }
            if (decoded != null) {
                val startMs = SystemClock.elapsedRealtime()
                val upscaled = try {
                    gpuSemaphore.withPermit {
                        withContext(gpuDispatcher) {
                            currentCoroutineContext().ensureActive()
                            RealEsrganNative.upscaleBitmap(decoded, safeScale)
                        }
                    }
                } finally {
                    if (!decoded.isRecycled) decoded.recycle()
                }
                if (upscaled != null) {
                    val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
                    RealEsrganNative.recordRunTelemetry(
                        RealEsrganNative.AiRunTelemetry(
                            usedGpuAi = true,
                            engineName = RealEsrganNative.getGpuName().ifBlank { "Vulkan GPU" },
                            scale = safeScale,
                            srcWidth = inW,
                            srcHeight = inH,
                            outWidth = upscaled.width,
                            outHeight = upscaled.height,
                            durationMs = elapsedMs,
                            fallbackReason = null,
                        ),
                    )
                    return try {
                        withContext(helperDispatcher) {
                            currentCoroutineContext().ensureActive()
                            encodeAiBitmap(upscaled)
                        }
                    } finally {
                        if (!upscaled.isRecycled) upscaled.recycle()
                    }
                }
            }
        }

        val fallbackReason = RealEsrganNative.getLastError().ifBlank {
            if (!hasGpu) "Vulkan GPU unavailable" else "GPU upscale returned null"
        }
        val (fallbackW, fallbackH) = AdaptivePosterResampler.clampDimensions(
            targetWidth = srcW * safeScale,
            targetHeight = srcH * safeScale,
            maxLongEdgePx = maxLongEdgePx,
        )
        val fallbackStartMs = SystemClock.elapsedRealtime()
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

        RealEsrganNative.recordRunTelemetry(
            RealEsrganNative.AiRunTelemetry(
                usedGpuAi = false,
                engineName = "CPU Fallback",
                scale = safeScale,
                srcWidth = srcW,
                srcHeight = srcH,
                outWidth = fallbackW,
                outHeight = fallbackH,
                durationMs = (SystemClock.elapsedRealtime() - fallbackStartMs).coerceAtLeast(1L),
                fallbackReason = fallbackReason,
            ),
        )
        return ProcessedPosterPayload(
            bytes = fallbackBytes,
            mimeType = AdaptivePosterResampler.processedMimeType(),
        )
    }

    private fun decodePreparedInputBitmap(
        rawBytes: ByteArray,
        srcW: Int,
        srcH: Int,
        inW: Int,
        inH: Int,
    ): Bitmap? {
        val sampleSize = AdaptivePosterResampler.computeSampleSize(srcW, srcH, inW, inH)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts) ?: return null
        if (decoded.width <= inW && decoded.height <= inH) {
            return decoded
        }
        return try {
            val scaled = AdaptivePosterResampler.resampleBitmap(decoded, inW, inH)
            scaled
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    private fun encodeAiBitmap(upscaled: Bitmap): ProcessedPosterPayload {
        val hasAlpha = upscaled.hasAlpha()
        val stream = ByteArrayOutputStream(DEFAULT_COMPRESS_BUFFER_BYTES)
        val (format, quality, mime) = when {
            hasAlpha -> Triple(Bitmap.CompressFormat.PNG, PNG_QUALITY, MIME_PNG)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                Triple(Bitmap.CompressFormat.WEBP_LOSSY, WEBP_CRISP_QUALITY, MIME_WEBP)
            else -> Triple(Bitmap.CompressFormat.JPEG, JPEG_HIGH_QUALITY, MIME_JPEG)
        }
        upscaled.compress(format, quality, stream)
        return ProcessedPosterPayload(bytes = stream.toByteArray(), mimeType = mime)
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

        private const val LOW_RESOURCE_WORKERS = 2
        private const val STANDARD_WORKERS = 3
        private const val GPU_QUEUE_PERMITS = 1
        private const val MAIN_IDLE_WAIT_TIMEOUT_MS = 16L
        private const val LOW_RESOURCE_MAX_LONG_EDGE = 1440
        private const val STANDARD_MAX_LONG_EDGE = 2160

        private const val GRID_MAX_IN_SHORT_2X = 224
        private const val GRID_MAX_IN_LONG_2X = 336
        private const val GRID_MAX_IN_SHORT_4X = 240
        private const val GRID_MAX_IN_LONG_4X = 360

        private const val MEDIUM_MAX_IN_SHORT_2X = 480
        private const val MEDIUM_MAX_IN_LONG_2X = 720
        private const val MEDIUM_MAX_IN_SHORT_4X = 360
        private const val MEDIUM_MAX_IN_LONG_4X = 540

        private const val FULL_MAX_IN_SHORT_2X_LOW = 640
        private const val FULL_MAX_IN_LONG_2X_LOW = 960
        private const val FULL_MAX_IN_SHORT_2X_HIGH = 720
        private const val FULL_MAX_IN_LONG_2X_HIGH = 1080

        private const val FULL_MAX_IN_SHORT_4X_LOW = 480
        private const val FULL_MAX_IN_LONG_4X_LOW = 720
        private const val FULL_MAX_IN_SHORT_4X_HIGH = 540
        private const val FULL_MAX_IN_LONG_4X_HIGH = 810

        private const val DEFAULT_COMPRESS_BUFFER_BYTES = 96 * 1024
        private const val JPEG_HIGH_QUALITY = 97
        private const val WEBP_CRISP_QUALITY = 96
        private const val PNG_QUALITY = 100
        private const val MIME_JPEG = "image/jpeg"
        private const val MIME_WEBP = "image/webp"
        private const val MIME_PNG = "image/png"

        /**
         * Resolves Real-ESRGAN input dimensions tailored by [surfaceTier]:
         * - [GlobalPosterSurfaceTier.GRID]: bounds input so small grid cards finish in 1 GPU tile (~65 ms).
         * - [GlobalPosterSurfaceTier.MEDIUM]: crisp 360p-480p input for detail headers.
         * - [GlobalPosterSurfaceTier.FULL]: preserves full ~460x650 source detail without pre-shrinking so
         *   2x/4x AI reconstruction produces unmistakably crisp lines when expanded fullscreen.
         */
        internal fun computeAiInputDimensions(
            srcWidth: Int,
            srcHeight: Int,
            scale: Int,
            isLowEndDevice: Boolean,
            surfaceTier: GlobalPosterSurfaceTier = GlobalPosterSurfaceTier.FULL,
        ): Pair<Int, Int> {
            val safeW = srcWidth.coerceAtLeast(1)
            val safeH = srcHeight.coerceAtLeast(1)
            val safeScale = if (scale >= SCALE_4X) SCALE_4X else SCALE_2X
            val (maxInShort, maxInLong) = when (surfaceTier) {
                GlobalPosterSurfaceTier.GRID -> if (safeScale == SCALE_2X) {
                    GRID_MAX_IN_SHORT_2X to GRID_MAX_IN_LONG_2X
                } else {
                    GRID_MAX_IN_SHORT_4X to GRID_MAX_IN_LONG_4X
                }
                GlobalPosterSurfaceTier.MEDIUM -> if (safeScale == SCALE_2X) {
                    MEDIUM_MAX_IN_SHORT_2X to MEDIUM_MAX_IN_LONG_2X
                } else {
                    MEDIUM_MAX_IN_SHORT_4X to MEDIUM_MAX_IN_LONG_4X
                }
                GlobalPosterSurfaceTier.FULL -> when {
                    safeScale == SCALE_2X && isLowEndDevice ->
                        FULL_MAX_IN_SHORT_2X_LOW to FULL_MAX_IN_LONG_2X_LOW
                    safeScale == SCALE_2X ->
                        FULL_MAX_IN_SHORT_2X_HIGH to FULL_MAX_IN_LONG_2X_HIGH
                    isLowEndDevice ->
                        FULL_MAX_IN_SHORT_4X_LOW to FULL_MAX_IN_LONG_4X_LOW
                    else ->
                        FULL_MAX_IN_SHORT_4X_HIGH to FULL_MAX_IN_LONG_4X_HIGH
                }
            }
            val srcShort = min(safeW, safeH).toFloat()
            val srcLong = max(safeW, safeH).toFloat()
            val shrink = min(1f, min(maxInShort / srcShort, maxInLong / srcLong))
            val outW = (safeW * shrink).roundToInt().coerceAtLeast(1)
            val outH = (safeH * shrink).roundToInt().coerceAtLeast(1)
            return outW to outH
        }
    }
}
