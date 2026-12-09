package eu.kanade.tachiyomi.data.track.anilist

import android.os.SystemClock
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/**
 * Enforces gentle outbound pacing for AniList GraphQL requests.
 *
 * AniList enforces an undocumented short-window burst limiter on top of its degraded 30 req/min
 * budget. Spacing outbound requests by at least [MIN_REQUEST_GAP_MS] and reading
 * `X-RateLimit-Remaining` / `Retry-After` headers keeps requests smooth and prevents accidental
 * 429/403 bursts.
 */
internal class AnilistPacingInterceptor : Interceptor {

    private val lock = Any()
    private var nextAllowedAtMs: Long = 0L

    override fun intercept(chain: Interceptor.Chain): Response {
        val call = chain.call()
        if (call.isCanceled()) throw IOException("Canceled")

        val waitMs = reserveSlot()
        if (waitMs > 0L) {
            parkWait(waitMs, call::isCanceled)
        }

        val response = chain.proceed(chain.request())
        updatePacingFromResponse(response)
        return response
    }

    private fun reserveSlot(): Long = synchronized(lock) {
        val now = SystemClock.elapsedRealtime()
        val scheduledAt = maxOf(now, nextAllowedAtMs)
        nextAllowedAtMs = scheduledAt + MIN_REQUEST_GAP_MS
        (scheduledAt - now).coerceAtLeast(0L)
    }

    private fun updatePacingFromResponse(response: Response) {
        val remaining = response.header(HEADER_RATE_REMAINING)?.trim()?.toIntOrNull()
        val retryAfterSec = response.header(HEADER_RETRY_AFTER)?.trim()?.toLongOrNull()
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            when {
                response.code == HTTP_TOO_MANY_REQUESTS && retryAfterSec != null && retryAfterSec > 0L -> {
                    val cappedDelayMs = (retryAfterSec * MILLIS_PER_SECOND).coerceAtMost(MAX_INLINE_BACKOFF_MS)
                    nextAllowedAtMs = maxOf(nextAllowedAtMs, now + cappedDelayMs)
                }
                remaining != null && remaining <= LOW_REMAINING_THRESHOLD -> {
                    nextAllowedAtMs = maxOf(nextAllowedAtMs, now + LOW_REMAINING_CUSHION_MS)
                }
            }
        }
    }

    private fun parkWait(waitMs: Long, isCanceled: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + waitMs
        while (true) {
            if (isCanceled()) throw IOException("Canceled")
            val leftMs = deadline - SystemClock.elapsedRealtime()
            if (leftMs <= 0L) return
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(leftMs.coerceAtMost(PARK_SLICE_MS)))
            if (Thread.interrupted()) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while pacing AniList request")
            }
        }
    }

    companion object {
        private const val MIN_REQUEST_GAP_MS = 150L
        private const val LOW_REMAINING_THRESHOLD = 2
        private const val LOW_REMAINING_CUSHION_MS = 1_500L
        private const val MAX_INLINE_BACKOFF_MS = 5_000L
        private const val PARK_SLICE_MS = 250L
        private const val MILLIS_PER_SECOND = 1_000L
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HEADER_RATE_REMAINING = "X-RateLimit-Remaining"
        private const val HEADER_RETRY_AFTER = "Retry-After"
    }
}
