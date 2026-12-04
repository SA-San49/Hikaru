package eu.kanade.tachiyomi.network

import android.os.SystemClock
import okhttp3.Dns
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Thread-safe TTL DNS cache with single-flight request coalescing, stale-while-revalidate,
 * and IPv4-preferred Happy-Eyeballs ordering.
 *
 * Eliminates repeated 300ms-2000ms DNS stalls on slow/VPN networks when extensions,
 * cover CDNs, and video hosters open multiple connections to the same hosts.
 */
class CachingDns(
    private val delegate: Dns,
    private val freshTtlMs: Long = DEFAULT_FRESH_TTL_MS,
    private val staleTtlMs: Long = DEFAULT_STALE_TTL_MS,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) : Dns {

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val resolvedAtMs: Long,
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<List<InetAddress>>>()
    private val refreshExecutor: ExecutorService = Executors.newFixedThreadPool(REFRESH_THREADS) { runnable ->
        Thread(runnable, "hikaru-dns-refresh").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val key = hostname.trim().lowercase(Locale.ENGLISH).trimEnd('.')
        if (key.isEmpty()) {
            throw UnknownHostException("Empty hostname")
        }

        // Fast-path IP literals without polluting cache
        if (isIpLiteral(key)) {
            return delegate.lookup(hostname)
        }

        val now = clockMs()
        val cached = cache[key]
        if (cached != null) {
            val ageMs = now - cached.resolvedAtMs
            if (ageMs < freshTtlMs) {
                return cached.addresses
            }
            if (ageMs < staleTtlMs) {
                triggerBackgroundRefresh(key, hostname)
                return cached.addresses
            }
        }

        return resolveCoalesced(key, hostname, staleFallback = cached?.addresses)
    }

    fun clear() {
        cache.clear()
    }

    private fun triggerBackgroundRefresh(key: String, hostname: String) {
        if (inFlight.containsKey(key)) return
        val future = CompletableFuture<List<InetAddress>>()
        if (inFlight.putIfAbsent(key, future) != null) return

        refreshExecutor.execute {
            try {
                val ordered = orderAddresses(delegate.lookup(hostname))
                if (ordered.isNotEmpty()) {
                    evictIfOversized()
                    cache[key] = CacheEntry(ordered, clockMs())
                }
                future.complete(ordered)
            } catch (e: Exception) {
                future.completeExceptionally(e)
            } finally {
                inFlight.remove(key, future)
            }
        }
    }

    private fun resolveCoalesced(
        key: String,
        hostname: String,
        staleFallback: List<InetAddress>?,
    ): List<InetAddress> {
        val newFuture = CompletableFuture<List<InetAddress>>()
        val existing = inFlight.putIfAbsent(key, newFuture)
        if (existing != null) {
            return awaitFuture(existing, hostname, staleFallback)
        }

        return try {
            val resolved = orderAddresses(delegate.lookup(hostname))
            if (resolved.isEmpty()) {
                throw UnknownHostException("Broken system behaviour for dns lookup of $hostname")
            }
            evictIfOversized()
            cache[key] = CacheEntry(resolved, clockMs())
            newFuture.complete(resolved)
            resolved
        } catch (e: UnknownHostException) {
            newFuture.completeExceptionally(e)
            staleFallback ?: throw e
        } catch (e: Exception) {
            val wrapped = UnknownHostException("DNS lookup failed for $hostname").apply { initCause(e) }
            newFuture.completeExceptionally(wrapped)
            staleFallback ?: throw wrapped
        } finally {
            inFlight.remove(key, newFuture)
        }
    }

    private fun awaitFuture(
        future: CompletableFuture<List<InetAddress>>,
        hostname: String,
        staleFallback: List<InetAddress>?,
    ): List<InetAddress> {
        return try {
            val result = future.get(LOOKUP_WAIT_TIMEOUT_SECS, TimeUnit.SECONDS)
            if (result.isNotEmpty()) result else (staleFallback ?: throw UnknownHostException(hostname))
        } catch (e: ExecutionException) {
            staleFallback ?: throw UnknownHostException("DNS lookup failed for $hostname").apply {
                initCause(e.cause ?: e)
            }
        } catch (e: Exception) {
            staleFallback ?: throw UnknownHostException("DNS lookup interrupted for $hostname").apply {
                initCause(e)
            }
        }
    }

    private fun evictIfOversized() {
        if (cache.size < MAX_CACHE_ENTRIES) return
        val cutoff = clockMs() - staleTtlMs
        cache.entries.removeIf { it.value.resolvedAtMs < cutoff }
        if (cache.size >= MAX_CACHE_ENTRIES) {
            val iterator = cache.keys.iterator()
            var removed = 0
            while (iterator.hasNext() && removed < EVICT_BATCH_SIZE) {
                iterator.next()
                iterator.remove()
                removed++
            }
        }
    }

    internal fun orderAddresses(addresses: List<InetAddress>): List<InetAddress> {
        if (addresses.size <= 1) return addresses
        val ipv4 = ArrayList<InetAddress>(addresses.size)
        val ipv6 = ArrayList<InetAddress>(addresses.size)
        for (addr in addresses) {
            when (addr) {
                is Inet4Address -> ipv4.add(addr)
                is Inet6Address -> ipv6.add(addr)
                else -> ipv4.add(addr)
            }
        }
        if (ipv4.isEmpty() || ipv6.isEmpty()) return addresses

        // Interleave IPv4-first (v4, v6, v4, v6...) so OkHttp fastFallback connects
        // immediately on VPNs that blackhole IPv6 while keeping dual-stack fallback fast.
        val result = ArrayList<InetAddress>(addresses.size)
        var i = 0
        var j = 0
        while (i < ipv4.size || j < ipv6.size) {
            if (i < ipv4.size) result.add(ipv4[i++])
            if (j < ipv6.size) result.add(ipv6[j++])
        }
        return result
    }

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true
        var dots = 0
        for (ch in host) {
            if (ch == '.') {
                dots++
            } else if (ch !in '0'..'9') {
                return false
            }
        }
        return dots == IPV4_DOT_COUNT
    }

    companion object {
        const val DEFAULT_FRESH_TTL_MS = 5L * 60L * 1000L // 5 minutes
        const val DEFAULT_STALE_TTL_MS = 30L * 60L * 1000L // 30 minutes
        private const val MAX_CACHE_ENTRIES = 512
        private const val EVICT_BATCH_SIZE = 64
        private const val REFRESH_THREADS = 2
        private const val LOOKUP_WAIT_TIMEOUT_SECS = 15L
        private const val IPV4_DOT_COUNT = 3
    }
}
