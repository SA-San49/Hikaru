package eu.kanade.tachiyomi.data.iptv

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedReader
import java.io.StringReader

class IptvParserTest {

    @Test
    fun parsesExtendedM3uMetadataAndHeaders() {
        val m3u = """
            #EXTM3U x-tvg-url="https://example.com/epg.xml"
            #EXTINF:-1 tvg-id="bbc.uk" tvg-name="BBC World" tvg-logo="https://example.com/bbc.png" tvg-chno="12" tvg-country="UK" tvg-language="English" group-title="News;World",News, Live
            #EXTVLCOPT:http-user-agent=CustomAgent/1.0
            #EXTVLCOPT:http-referrer=https://example.com/
            #EXTVLCOPT:http-origin=https://example.com
            https://stream.example.com/bbc/index.m3u8
            #EXTINF:-1 group-title="Movies",Sample Movie
            https://stream.example.com/movie.mp4|User-Agent=PipeAgent%2F2.0&Referer=https%3A%2F%2Fpipe.example.com
        """.trimIndent()

        val channels = IptvM3uParser.parse(
            reader = BufferedReader(StringReader(m3u)),
            repoId = "repo1",
            repoName = "Test Repo",
        )

        assertEquals(2, channels.size)
        val first = channels[0]
        assertEquals(12, first.number)
        assertEquals("News, Live", first.name)
        assertEquals("News", first.groupTitle)
        assertEquals("bbc.uk", first.tvgId)
        assertEquals("https://example.com/bbc.png", first.logoUrl)
        assertEquals("UK", first.country)
        assertEquals("English", first.language)
        assertEquals("CustomAgent/1.0", first.userAgent)
        assertEquals("https://example.com/", first.referrer)
        assertEquals("https://example.com", first.origin)
        assertFalse(first.isVod)

        val second = channels[1]
        assertEquals("PipeAgent/2.0", second.userAgent)
        assertEquals("https://pipe.example.com", second.referrer)
        assertNull(second.origin)
        assertTrue(second.isVod)
    }

    @Test
    fun rejectsUnsafeSchemesAndPreventsHeaderLeak() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="Bad",Local File
            #EXTVLCOPT:http-user-agent=SecretAgent
            file:///etc/passwd
            #EXTINF:-1 group-title="Good",Valid Channel
            https://stream.example.com/live.m3u8
            #EXTINF:-1 group-title="Dup",Valid Channel Duplicate
            https://stream.example.com/live.m3u8
        """.trimIndent()

        val channels = IptvM3uParser.parse(BufferedReader(StringReader(m3u)))
        assertEquals(1, channels.size)
        assertEquals("Valid Channel", channels[0].name)
        assertNull(channels[0].userAgent)
    }

    @Test
    fun orphanedExtvlcoptDoesNotLeakAcrossExtinf() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1,Missing Stream
            #EXTVLCOPT:http-user-agent=OrphanAgent
            #EXTINF:-1,Next Channel
            https://stream.example.com/next.m3u8
        """.trimIndent()
        val channels = IptvM3uParser.parse(BufferedReader(StringReader(m3u)))
        assertEquals(1, channels.size)
        assertEquals("Next Channel", channels[0].name)
        assertNull(channels[0].userAgent)
    }

    @Test
    fun xtreamUrlBuilderAndRedactionWorkSafely() {
        val url = IptvRepoUrlHelper.buildXtreamPlaylistUrl(
            serverUrl = "http://tv.example.com:8080",
            username = "alice",
            password = "secret-password",
            streamFormat = "m3u8",
        )!!
        assertTrue(url.contains("/get.php?"))
        assertTrue(url.contains("output=m3u8"))

        val repo = IptvRepo(
            id = "x1",
            name = "My TV",
            url = url,
            type = IptvRepoType.XTREAM,
            username = "alice",
            password = "secret-password",
        )
        val shown = IptvRepoUrlHelper.displayUrl(repo)
        assertFalse(shown.contains("secret-password"))
        assertFalse(shown.contains("alice"))

        val redacted = IptvRepoUrlHelper.redactQueryCredentials(url)
        assertFalse(redacted.contains("secret-password"))
        assertFalse(redacted.contains("alice"))

        val withGetPhp = IptvRepoUrlHelper.buildXtreamPlaylistUrl(
            serverUrl = "http://tv.example.com:8080/get.php",
            username = "alice",
            password = "secret-password",
            streamFormat = "ts",
        )!!
        assertFalse(withGetPhp.contains("/get.php/get.php"))
        assertTrue(withGetPhp.contains("output=ts"))

        val rtspRedacted = IptvRepoUrlHelper.redactQueryCredentials("rtsp://alice:secret@tv.example.com/live")
        assertFalse(rtspRedacted.contains("secret"))
        assertFalse(rtspRedacted.contains("alice"))
    }

    @Test
    fun detectsJsonRepoAndParsesCatalog() {
        assertEquals(IptvRepoType.JSON_REPO, IptvRepoUrlHelper.detectRepoType("https://example.com/iptv/index.json"))
        assertEquals(IptvRepoType.M3U, IptvRepoUrlHelper.detectRepoType("https://example.com/iptv/index.m3u8"))

        val json = Json { ignoreUnknownKeys = true }
        val catalog = json.decodeFromString<IptvCatalogJson>(
            """{"name":"My Catalog","author":"Alice","playlists":[{"name":"News","url":"https://example.com/news.m3u","category":"News"}]}""",
        )
        assertEquals("My Catalog", catalog.name)
        assertEquals(1, catalog.playlists.size)
    }
}
