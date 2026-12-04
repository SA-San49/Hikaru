package eu.kanade.tachiyomi.network

import okhttp3.Dns
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class CachingDnsTest {

    @Test
    fun `lookup caches fresh entries without hitting delegate again`() {
        val calls = AtomicInteger(0)
        val now = AtomicLong(1_000L)
        val expected = listOf(InetAddress.getByName("93.184.216.34"))
        val dns = CachingDns(
            delegate = Dns {
                calls.incrementAndGet()
                expected
            },
            freshTtlMs = 60_000L,
            staleTtlMs = 300_000L,
            clockMs = { now.get() },
        )

        assertEquals(expected, dns.lookup("Example.COM"))
        assertEquals(expected, dns.lookup("example.com."))
        assertEquals(1, calls.get())
    }

    @Test
    fun `lookup coalesces concurrent requests for the same host`() {
        val calls = AtomicInteger(0)
        val expected = listOf(InetAddress.getByName("1.1.1.1"))
        val delegateStarted = CountDownLatch(1)
        val releaseDelegate = CountDownLatch(1)
        val dns = CachingDns(
            delegate = Dns {
                calls.incrementAndGet()
                delegateStarted.countDown()
                releaseDelegate.await()
                expected
            },
            clockMs = { 1_000L },
        )

        val pool = Executors.newFixedThreadPool(4)
        val futures = (1..4).map {
            pool.submit<List<InetAddress>> { dns.lookup("cdn.example.org") }
        }
        delegateStarted.await()
        releaseDelegate.countDown()

        futures.forEach { assertEquals(expected, it.get()) }
        assertEquals(1, calls.get())
        pool.shutdown()
    }

    @Test
    fun `orderAddresses interleaves IPv4 ahead of IPv6`() {
        val v6 = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val v4 = InetAddress.getByName("93.184.216.34")
        val dns = CachingDns(delegate = Dns.SYSTEM, clockMs = { 1_000L })

        val ordered = dns.orderAddresses(listOf(v6, v4))
        assertTrue(ordered.first() is Inet4Address)
        assertEquals(listOf(v4, v6), ordered)
    }
}
