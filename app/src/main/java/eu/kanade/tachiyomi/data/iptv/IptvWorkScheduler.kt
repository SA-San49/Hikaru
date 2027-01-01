package eu.kanade.tachiyomi.data.iptv

import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates bounded, low-priority background pools and launch-window yielding for IPTV.
 *
 * Isolates playlist downloads, cache decoding, JSON persistence, and large list indexing/sorting
 * away from the UI thread and global coroutine dispatchers so video playback and player animations
 * always retain CPU and I/O headroom.
 */
object IptvWorkScheduler {
    private const val LAUNCH_GUARD_MS = 3_500L
    private const val LAUNCH_POLL_MS = 120L

    private fun lowPriorityFactory(prefix: String, niceOffset: Int = Process.THREAD_PRIORITY_BACKGROUND): ThreadFactory {
        val nextId = AtomicInteger(1)
        return ThreadFactory { runnable ->
            Thread(
                {
                    runCatching { Process.setThreadPriority(niceOffset) }
                    runnable.run()
                },
                "$prefix-${nextId.getAndIncrement()}",
            ).apply {
                isDaemon = true
                priority = (Thread.NORM_PRIORITY - 2).coerceAtLeast(Thread.MIN_PRIORITY)
            }
        }
    }

    private val networkExecutor = ThreadPoolExecutor(
        2,
        2,
        45L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        lowPriorityFactory("hikaru-iptv-net"),
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val ioExecutor = ThreadPoolExecutor(
        2,
        2,
        45L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        lowPriorityFactory("hikaru-iptv-io"),
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val computeThreads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(1, 2)
    private val computeExecutor = ThreadPoolExecutor(
        computeThreads,
        computeThreads,
        45L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        lowPriorityFactory("hikaru-iptv-cpu"),
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val proxyCleanupExecutor = Executors.newSingleThreadExecutor(
        lowPriorityFactory("hikaru-iptv-cleanup", Process.THREAD_PRIORITY_LESS_FAVORABLE),
    )

    /** Bounded low-priority pool for blocking IPTV HTTP playlist downloads so they never starve disk writes. */
    val networkDispatcher: CoroutineDispatcher = networkExecutor.asCoroutineDispatcher()

    /** Bounded low-priority pool reserved for fast local IPTV cache reads and state/prefs/quality writes. */
    val ioDispatcher: CoroutineDispatcher = ioExecutor.asCoroutineDispatcher()

    /** Bounded low-priority pool for M3U parsing, indexing, filtering, deduplication, and sorting. */
    val computeDispatcher: CoroutineDispatcher = computeExecutor.asCoroutineDispatcher()

    private val activePlayerSessions = AtomicInteger(0)
    private val launchGuardUntilMs = AtomicLong(0L)

    /** Signals that a channel launch is in progress so non-urgent background work briefly yields. */
    fun markPlayerLaunching(durationMs: Long = LAUNCH_GUARD_MS) {
        val target = SystemClock.elapsedRealtime() + durationMs.coerceIn(500L, 6_000L)
        while (true) {
            val prev = launchGuardUntilMs.get()
            if (target <= prev) return
            if (launchGuardUntilMs.compareAndSet(prev, target)) return
        }
    }

    fun clearPlayerLaunching() {
        launchGuardUntilMs.set(0L)
    }

    fun enterPlayerSession() {
        activePlayerSessions.incrementAndGet()
    }

    fun exitPlayerSession() {
        while (true) {
            val cur = activePlayerSessions.get()
            if (cur <= 0) return
            if (activePlayerSessions.compareAndSet(cur, cur - 1)) return
        }
    }

    val isPlaybackActive: Boolean
        get() = activePlayerSessions.get() > 0

    val isLaunchWindowActive: Boolean
        get() = SystemClock.elapsedRealtime() < launchGuardUntilMs.get()

    /**
     * Suspends briefly while a player Activity is launching or spinning up its first frame.
     * Automatically expires so background tasks can never deadlock if a launch fails silently.
     */
    suspend fun awaitIdleIfLaunching() {
        while (true) {
            val remaining = launchGuardUntilMs.get() - SystemClock.elapsedRealtime()
            if (remaining <= 0L) return
            delay(remaining.coerceAtMost(LAUNCH_POLL_MS))
        }
    }

    /** Offloads short, non-blocking cleanup tasks (such as cancelling proxy calls) off the UI thread. */
    fun runCleanupAsync(block: () -> Unit) {
        runCatching {
            proxyCleanupExecutor.execute {
                runCatching { block() }
            }
        }
    }
}
