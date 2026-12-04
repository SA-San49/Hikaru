package eu.kanade.tachiyomi.util.system

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebViewShieldTest {

    @Test
    fun `isBlockedHost matches exact and subdomain ad hosts`() {
        assertTrue(WebViewShield.isBlockedHost("popads.net"))
        assertTrue(WebViewShield.isBlockedHost("cdn.popads.net"))
        assertTrue(WebViewShield.isBlockedHost("a.b.doubleclick.net"))
        assertTrue(WebViewShield.isBlockedHost("highperformanceformat.com"))
        assertFalse(WebViewShield.isBlockedHost("challenges.cloudflare.com"))
        assertFalse(WebViewShield.isBlockedHost("anilist.co"))
        assertFalse(WebViewShield.isBlockedHost("hianime.to"))
    }

    @Test
    fun `isAuthOrChallengeHost allows cloudflare and oauth providers`() {
        assertTrue(WebViewShield.isAuthOrChallengeHost("challenges.cloudflare.com"))
        assertTrue(WebViewShield.isAuthOrChallengeHost("accounts.google.com"))
        assertTrue(WebViewShield.isAuthOrChallengeHost("anilist.co"))
        assertFalse(WebViewShield.isAuthOrChallengeHost("random-popup-site.xyz"))
    }

    @Test
    fun `registrableDomain handles standard and multi-part public suffixes`() {
        assertEquals("example.com", WebViewShield.registrableDomain("sub.www.example.com"))
        assertEquals("bbc.co.uk", WebViewShield.registrableDomain("www.bbc.co.uk"))
        assertEquals("gov.uk", WebViewShield.registrableDomain("gov.uk"))
        assertEquals("service.gov.uk", WebViewShield.registrableDomain("www.service.gov.uk"))
        assertEquals("hianime.to", WebViewShield.registrableDomain("hianime.to"))
    }

    @Test
    fun `registrableDomain isolates multi-tenant hosts and IP literals`() {
        assertNotEquals(
            WebViewShield.registrableDomain("victim.github.io"),
            WebViewShield.registrableDomain("attacker.github.io"),
        )
        assertNotEquals(
            WebViewShield.registrableDomain("site-a.pages.dev"),
            WebViewShield.registrableDomain("site-b.pages.dev"),
        )
        assertEquals("bucket-a.s3.amazonaws.com", WebViewShield.registrableDomain("cdn.bucket-a.s3.amazonaws.com"))
        assertNotEquals(
            WebViewShield.registrableDomain("bucket-a.s3.amazonaws.com"),
            WebViewShield.registrableDomain("bucket-b.s3.amazonaws.com"),
        )
        assertEquals("192.168.0.1", WebViewShield.registrableDomain("192.168.0.1"))
        assertNotEquals(
            WebViewShield.registrableDomain("192.168.0.1"),
            WebViewShield.registrableDomain("10.0.0.1"),
        )
        assertEquals("::1", WebViewShield.registrableDomain("::1"))
    }

    @Test
    fun `isScamDialogMessage catches common virus and prize traps`() {
        assertTrue(WebViewShield.isScamDialogMessage("Warning! Your Android is infected with 4 viruses!"))
        assertTrue(WebViewShield.isScamDialogMessage("Congratulations! Claim your prize now"))
        assertFalse(WebViewShield.isScamDialogMessage("Are you sure you want to log out?"))
    }
}
