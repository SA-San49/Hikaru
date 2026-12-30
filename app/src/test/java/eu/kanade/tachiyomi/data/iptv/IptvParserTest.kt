package eu.kanade.tachiyomi.data.iptv

import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedReader
import java.io.StringReader

class IptvParserTest {
    @Test
    fun parsesExtendedM3uMetadataHeadersAndVod() {
        val m3u = """
            #EXTM3U x-tvg-url="https://example.com/epg.xml"
            #EXTINF:-1 tvg-id="bbc.uk" tvg-name="BBC World" tvg-logo="https://example.com/bbc.png" tvg-chno="12" tvg-country="UK" tvg-language="English" group-title="News;World",News, Live
            #EXTVLCOPT:http-user-agent=CustomAgent/1.0
            #EXTVLCOPT:http-referrer=https://example.com/
            #EXTVLCOPT:http-origin=https://example.com
            https://stream.example.com/bbc/index.m3u8
            #EXTINF:3600 tvg-type="vod" group-title="Docs",Feature Doc
            https://stream.example.com/vod/doc/master.m3u8|User-Agent=PipeAgent%2F2.0&Referer=https%3A%2F%2Fpipe.example.com
        """.trimIndent()
        val channels = IptvM3uParser.parse(BufferedReader(StringReader(m3u)), "repo1", "Test Repo")
        assertEquals(2, channels.size)
        val first = channels[0]
        assertEquals(12, first.number)
        assertEquals("News, Live", first.name)
        assertEquals("News", first.groupTitle)
        assertEquals("bbc.uk", first.tvgId)
        assertEquals("https://example.com/bbc.png", first.logoUrl)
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
            #EXTINF:-1,Local File
            #EXTVLCOPT:http-user-agent=SecretAgent
            file:///etc/passwd
            #EXTINF:-1,Orphaned
            #EXTVLCOPT:http-user-agent=OrphanAgent
            #EXTINF:-1,Valid Channel
            https://stream.example.com/live.m3u8
            #EXTINF:-1,Duplicate
            https://stream.example.com/live.m3u8
        """.trimIndent()
        val channels = IptvM3uParser.parse(BufferedReader(StringReader(m3u)))
        assertEquals(1, channels.size)
        assertEquals("Valid Channel", channels[0].name)
        assertNull(channels[0].userAgent)
    }

    @Test
    fun xtreamUrlBuilderAndRedactionWorkSafely() {
        assertNull(IptvRepoUrlHelper.buildXtreamPlaylistUrl("http://tv.example.com:8080", "alice", "secret", "m3u8"))
        val url = IptvRepoUrlHelper.buildXtreamPlaylistUrl("https://tv.example.com:8443/get.php", "alice", "secret-pw", "ts", allowInsecureHttp = false)!!
        val parsed = url.toHttpUrlOrNull()!!
        assertEquals("/get.php", parsed.encodedPath)
        assertEquals("alice", parsed.queryParameter("username"))
        assertEquals("secret-pw", parsed.queryParameter("password"))
        assertEquals("ts", parsed.queryParameter("output"))

        val repo = IptvRepo("x1", "My TV", url, IptvRepoType.XTREAM, username = "alice", password = "secret-pw")
        val copy = IptvRepoUrlHelper.copyUrl(repo)
        assertEquals("https://tv.example.com:8443", copy)
        assertFalse(IptvRepoUrlHelper.displayUrl(repo).contains("secret-pw"))

        val redacted = IptvRepoUrlHelper.redactQueryCredentials(url)
        val rp = redacted.toHttpUrlOrNull()!!
        assertEquals("https", rp.scheme)
        assertEquals("tv.example.com", rp.host)
        assertEquals("/get.php", rp.encodedPath)
        assertEquals("m3u_plus", rp.queryParameter("type"))
        assertEquals("ts", rp.queryParameter("output"))
        assertEquals("***", rp.queryParameter("password"))
        assertEquals("***", rp.queryParameter("username"))

        val xtreamPath = IptvRepoUrlHelper.redactQueryCredentials("https://tv.example.com/live/alice/secret-pw/99.ts?auth_token=abc")
        assertFalse(xtreamPath.contains("secret-pw"))
        assertFalse(xtreamPath.contains("alice"))
        assertFalse(xtreamPath.contains("abc"))

        val rtsp = IptvRepoUrlHelper.redactQueryCredentials("rtsp://alice:secret@tv.example.com/live?auth_token=xyz&channel=1")
        assertFalse(rtsp.contains("secret"))
        assertFalse(rtsp.contains("xyz"))
        assertTrue(rtsp.startsWith("rtsp://***@tv.example.com/live?"))
        assertTrue(rtsp.contains("channel=1"))
    }

    @Test
    fun detectsPrivateHostsAndParsesCatalog() {
        assertTrue(IptvRepoUrlHelper.isPrivateOrLoopbackHost("127.0.0.1"))
        assertTrue(IptvRepoUrlHelper.isPrivateOrLoopbackHost("192.168.1.5"))
        assertEquals(IptvRepoType.JSON_REPO, IptvRepoUrlHelper.detectRepoType("https://example.com/iptv/index.json"))
        val catalog = Json { ignoreUnknownKeys = true }.decodeFromString<IptvCatalogJson>(
            """{"name":"Catalog","author":"Alice","playlists":[{"name":"News","url":"https://example.com/news.m3u","category":"News"}]}""",
        )
        assertEquals("Catalog", catalog.name)
        assertEquals("https://example.com/news.m3u", catalog.playlists[0].url)
        assertEquals("News", catalog.playlists[0].category)
    }

    @Test
    fun channelMetaQualityLanguageCountryAndRecommendations() {
        assertEquals(2160, IptvChannelMeta.extractQualityHeight("Sony 4K UHD"))
        assertEquals(1080, IptvChannelMeta.extractQualityHeight("Al Mashhad (1080p)"))
        assertEquals(720, IptvChannelMeta.extractQualityHeight("Ajman TV HD"))
        assertEquals("Al Arabiya Business", IptvChannelMeta.cleanDisplayName("Al Arabiya Business (1080p) [Geo-blocked]"))
        assertEquals(setOf("ara", "eng"), IptvChannelMeta.extractLanguageCodes("ara;en"))
        assertEquals(setOf("eng", "fra"), IptvChannelMeta.extractLanguageCodes("English;fre"))
        assertEquals("1!", IptvChannelMeta.formatCountryLabel("1!"))
        assertEquals("India IPTV", IptvRepoUrlHelper.deriveRepoName("https://iptv-org.github.io/iptv/countries/in.m3u"))
        assertTrue(IptvChannelMeta.isUndefinedGroup("Undefined"))
        assertTrue(IptvChannelMeta.isUndefinedGroup("General"))
        assertFalse(IptvFilterSettings().ipRecommendationsEnabled)

        val localCh = IptvChannel("1", 1, "India News (1080p)", "https://a.example/1.m3u8", "News", logoUrl = "https://a.example/1.png", country = "IN", language = "hin;eng")
        val otherCh = IptvChannel("2", 2, "Other TV", "https://a.example/2.m3u8", "Undefined", country = "ZZ", language = "cat")
        val prefs = IptvFilterSettings(preferredLanguages = setOf("eng"), strictLanguageFilter = true, minQuality = IptvQualityFilter.HD_720P)
        assertEquals(2, prefs.activeFilterCount())
        assertEquals(0, IptvChannelMeta.extractQualityHeight("4Kids TV"))
        assertEquals(0, IptvChannelMeta.extractQualityHeight("2Kings News"))
        val prefsScore = IptvFilterSettings(preferredLanguages = setOf("eng"))
        val base = IptvChannel("3", 3, "News (1080p)", "https://a.example/3.m3u8", "News", logoUrl = "https://a.example/3.png", country = "ZZ", language = "cat")
        val sameCountry = base.copy(country = "IN")
        val sameLang = base.copy(language = "eng")
        assertTrue(IptvChannelMeta.recommendationScore(sameCountry, prefsScore, "IN", 1080, setOf("cat")) > IptvChannelMeta.recommendationScore(base, prefsScore, "IN", 1080, setOf("cat")))
        assertTrue(IptvChannelMeta.recommendationScore(sameLang, prefsScore, "IN", 1080, setOf("eng")) > IptvChannelMeta.recommendationScore(base, prefsScore, "IN", 1080, setOf("cat")))
        val localScore = IptvChannelMeta.recommendationScore(localCh, prefs, "IN", 1080, setOf("hin", "eng"))
        val otherScore = IptvChannelMeta.recommendationScore(otherCh, prefs, "IN", 0, setOf("cat"))
        assertTrue(localScore > otherScore)
    }

    @Test
    fun filterResetAndSafeLatencyProfilesWork() {
        val customized = IptvFilterSettings(
            preferredLanguages = setOf("hin"),
            strictLanguageFilter = true,
            ipRecommendationsEnabled = true,
            manualCountryCode = "IN",
            selectedCountries = setOf("IN"),
            streamType = IptvStreamTypeFilter.LIVE_ONLY,
            minQuality = IptvQualityFilter.FHD_1080P,
            hideUndefinedGroups = true,
            hideWithoutLogos = true,
            deduplicateByName = true,
            sortOrder = IptvSortOrder.QUALITY,
        )
        assertTrue(customized.hasActiveChanges())
        assertEquals(7, customized.activeFilterCount())
        val reset = customized.resetFiltersOnly()
        assertFalse(reset.hasActiveChanges())
        assertEquals(0, reset.activeFilterCount())
        assertNull(reset.manualCountryCode)
        assertTrue(reset.ipRecommendationsEnabled)
        IptvLatencyProfile.entries.forEach { profile ->
            assertTrue(profile.probeSize >= 262_144)
            assertTrue(profile.analyzeSecs.toDouble() >= 1.0)
            assertTrue(profile.timeoutSecs >= 10)
        }
    }

    @Test
    fun parsesInlineHeadersResolutionQualityDefaultsAndSrt() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="1Plus1.ua@SD" tvg-resolution="1920x1080" tvg-quality="1080p" http-user-agent="InlineAgent/1.0" http-referrer="https://ref.example.com/" http-origin="https://ref.example.com" group-title="News",1+1 Marafon
            https://stream.example.com/1plus1.m3u8
            #EXTINF:-1 tvg-resolution="1024x576" tvg-quality="576p" http-user-agent="InlineAgent/1.0",Override Test
            #EXTVLCOPT:http-user-agent=VlcAgent/2.0
            srt://102.89.119.176:4001
        """.trimIndent()
        val initialBatches = mutableListOf<Int>()
        val channels = IptvM3uParser.parse(
            BufferedReader(StringReader(m3u)),
            repoId = "r1",
            repoName = "Hikaru IPTV",
            initialBatchSize = 1,
            onInitialBatch = { initialBatches.add(it.size) },
        )
        assertEquals(listOf(1), initialBatches)
        assertEquals(2, channels.size)
        val first = channels[0]
        assertEquals("1920x1080", first.resolution)
        assertEquals("1080p", first.qualityLabel)
        assertEquals("InlineAgent/1.0", first.userAgent)
        assertEquals("https://ref.example.com/", first.referrer)
        assertEquals("https://ref.example.com", first.origin)
        assertEquals(1080, IptvChannelMeta.resolveQualityHeight(first.name, first.resolution, first.qualityLabel))
        assertEquals(576, IptvChannelMeta.parseResolutionHeight(channels[1].resolution, channels[1].qualityLabel))
        assertEquals("576p", IptvChannelMeta.formatQualityBadge(576))
        assertEquals("VlcAgent/2.0", channels[1].userAgent)
        assertTrue(IptvRepoUrlHelper.isAllowedStreamUrl("srt://102.89.119.176:4001"))

        assertEquals("~1080p", IptvChannelMeta.formatAccurateQualityBadge(1080, isVerified = false))
        assertEquals("1080p · Low", IptvChannelMeta.formatAccurateQualityBadge(1080, isVerified = true, bitrateKbps = 2998))
        assertEquals("1080p", IptvChannelMeta.formatAccurateQualityBadge(1080, isVerified = true, bitrateKbps = 5500))
        assertTrue(IptvChannelMeta.isLowBitrateForHeight(2160, 4500))
        assertFalse(IptvChannelMeta.isLowBitrateForHeight(720, 2200))

        assertTrue(IptvPresets.starterPresets.isEmpty())
        val defaults = IptvDefaultRepos.createDefaults()
        assertEquals(3, defaults.size)
        assertEquals(1, defaults.count { it.isVisible })
        assertTrue(defaults.first { it.isVisible }.url.contains("Hikaru-IPTV(Working).m3u"))
        assertEquals(2, defaults.count { !it.isVisible })

        val s = IptvFilterSettings(gridColumns = 4)
        assertEquals(4, s.resetFiltersOnly().gridColumns)
        val strictOnly = IptvFilterSettings(strictLanguageFilter = true)
        assertTrue(strictOnly.hasActiveChanges())
        assertFalse(strictOnly.resetFiltersOnly().strictLanguageFilter)
        assertEquals(setOf("US", "CA", "GB"), IptvChannelMeta.extractCountryCodes("US;ca, GB"))
        val multiCountryCh = base.copy(country = "US;IN")
        assertTrue(IptvChannelMeta.recommendationScore(multiCountryCh, prefsScore, "IN", 1080, setOf("cat")) > IptvChannelMeta.recommendationScore(base, prefsScore, "IN", 1080, setOf("cat")))
    }
}
