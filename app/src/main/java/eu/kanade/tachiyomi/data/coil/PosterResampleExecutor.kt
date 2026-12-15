package eu.kanade.tachiyomi.data.coil

import android.os.Looper
import android.os.MessageQueue
import android.os.Process
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Shared low-priority background executor and deduplication coordinator for Lanczos-3 poster
 * resampling across both Schedule posters ([AdaptivePosterFetcher]) and global posters
 * ([AnimeCoverFetcher]).
 */
class PosterResampleExecutor(
    val isLowResourceDevice: Boolean,
) {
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

    /**
     * Runs [block] deduplicated by [cacheKey]. If another coroutine is already resampling the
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

        private const val LOW_RESOURCE_WORKERS = 1
        private const val STANDARD_WORKERS = 2
        private const val MAIN_IDLE_WAIT_TIMEOUT_MS = 16L
        private const val LOW_RESOURCE_MAX_LONG_EDGE = 1440
        private const val STANDARD_MAX_LONG_EDGE = 2160
    }
}
