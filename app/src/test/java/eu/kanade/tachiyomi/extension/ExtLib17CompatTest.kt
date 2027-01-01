package eu.kanade.tachiyomi.extension

import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeRelation
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.SEpisode
import kotlinx.coroutines.runBlocking
import eu.kanade.tachiyomi.animesource.model.HttpServer
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SAnimeSeasonUpdate
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.torrentServer.bencode.BencodeParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

class ExtLib17CompatTest {

    @Test
    fun extensionLoaderSupportsLib16And17() {
        assertTrue(16 in ExtensionLoader.LIB_VERSION_MIN..ExtensionLoader.LIB_VERSION_MAX)
        assertTrue(17 in ExtensionLoader.LIB_VERSION_MIN..ExtensionLoader.LIB_VERSION_MAX)
        assertEquals(17, ExtensionLoader.LIB_VERSION_MAX)
    }

    @Test
    fun videoHttpServerDetectionAndRewrite() {
        val placeholder = HttpServer.PLACEHOLDER_URL
        val video = Video(
            videoUrl = "$placeholder/stream.m3u8",
            videoTitle = "1080p",
            subtitleTracks = listOf(Track("$placeholder/sub.vtt", "en")),
            audioTracks = listOf(Track("$placeholder/audio.m4a", "ja")),
            mpvArgs = listOf("user-agent" to "Hikaru"),
            ffmpegStreamArgs = listOf("protocol_whitelist" to "file,http,https,tcp,tls"),
            ffmpegVideoArgs = listOf("bsf:a" to "aac_adtstoasc"),
        )
        assertTrue(video.usesHttpServer())
        val rewritten = video.copyHttpServer(49152)
        assertFalse(rewritten.usesHttpServer())
        assertEquals("http://localhost:49152/stream.m3u8", rewritten.videoUrl)
        assertEquals("http://localhost:49152/sub.vtt", rewritten.subtitleTracks.first().url)
        assertEquals("http://localhost:49152/audio.m4a", rewritten.audioTracks.first().url)
        assertEquals(listOf("user-agent" to "Hikaru"), rewritten.mpvArgs)
        assertEquals(listOf("protocol_whitelist" to "file,http,https,tcp,tls"), rewritten.ffmpegStreamArgs)
        assertEquals(listOf("bsf:a" to "aac_adtstoasc"), rewritten.ffmpegVideoArgs)
    }

    @Test
    fun videoHttpServerDoesNotMatchOtherPortsOrQueryStrings() {
        val otherPort = Video(
            videoUrl = "http://localhost:1234/stream.m3u8",
            videoTitle = "720p",
        )
        assertFalse(otherPort.usesHttpServer())

        val queryStringUrl = "https://cdn.example/video.mp4?next=http://localhost:1/a"
        val remoteWithQuery = Video(videoUrl = queryStringUrl, videoTitle = "1080p")
        assertFalse(remoteWithQuery.usesHttpServer())
        assertEquals(queryStringUrl, remoteWithQuery.copyHttpServer(49152).videoUrl)

        val rootPlaceholder = Video(videoUrl = "http://localhost:1", videoTitle = "1080p")
        assertTrue(rootPlaceholder.usesHttpServer())
        assertEquals("http://localhost:49152", rootPlaceholder.copyHttpServer(49152).videoUrl)
    }

    @Test
    fun httpServerBindsToLoopbackOnly() {
        val server = object : HttpServer() {}
        assertEquals("127.0.0.1", server.hostname)
    }

    @Test
    fun bencodeParserRejectsOversizedByteStringLength() {
        val payload = "999999999:abc".toByteArray(Charsets.US_ASCII)
        assertThrows(IllegalArgumentException::class.java) {
            BencodeParser.parse(ByteArrayInputStream(payload))
        }
    }

    @Test
    fun bencodeParserRejectsExcessiveNestingDepth() {
        val payload = ("l".repeat(128) + "e".repeat(128)).toByteArray(Charsets.US_ASCII)
        assertThrows(IllegalArgumentException::class.java) {
            BencodeParser.parse(ByteArrayInputStream(payload))
        }
    }

    @Test
    fun bencodeParserRejectsExcessiveElementCount() {
        val payload = ("l" + "i0e".repeat(100_005) + "e").toByteArray(Charsets.US_ASCII)
        assertThrows(IllegalArgumentException::class.java) {
            BencodeParser.parse(ByteArrayInputStream(payload))
        }
    }

    @Test
    fun bencodeParserRejectsOverlongIntegerToken() {
        val payload = ("i" + "1".repeat(64) + "e").toByteArray(Charsets.US_ASCII)
        val ex = assertThrows(IllegalArgumentException::class.java) {
            BencodeParser.parse(ByteArrayInputStream(payload))
        }
        assertTrue(ex.message?.contains("too long") == true)
    }

    @Test
    fun lib17ModelsConstructCleanly() {
        val anime = SAnime.create().apply { title = "Hikaru" }
        val relation = AnimeRelation("Sequel", listOf(anime))
        val epUpdate = SAnimeEpisodeUpdate(anime, emptyList())
        val seasonUpdate = SAnimeSeasonUpdate(anime, listOf(anime))
        assertEquals("Sequel", relation.name)
        assertEquals(1, relation.animes.size)
        assertEquals("Hikaru", epUpdate.anime.title)
        assertEquals(1, seasonUpdate.seasons.size)
    }

    @Test
    fun animeEpisodeUpdateUsesOriginalAnimeWhenDetailsLacksUrl() = runBlocking {
        val original = SAnime.create().apply {
            url = "/anime/original"
            title = "Original Title"
            fetch_type = FetchType.Episodes
        }
        var receivedEpisodeUrl: String? = null
        val source = object : AnimeSource {
            override val id = 1L
            override val name = "Test"
            override suspend fun getAnimeDetails(anime: SAnime): SAnime {
                return SAnime.create().apply {
                    title = "Updated Title"
                    fetch_type = FetchType.Episodes
                }
            }
            override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
                receivedEpisodeUrl = anime.url
                return listOf(SEpisode.create().apply { url = "/ep/1"; name = "Ep 1" })
            }
        }
        val result = source.getAnimeEpisodeUpdate(
            anime = original,
            episodes = emptyList(),
            fetchDetails = true,
            fetchEpisodes = true,
        )
        assertEquals("/anime/original", receivedEpisodeUrl)
        assertEquals("Updated Title", result.anime.title)
        assertEquals(1, result.episodes.size)
    }

    @Test
    fun animeEpisodeUpdateDetectsInPlaceFetchTypeChange() = runBlocking {
        val original = SAnime.create().apply {
            url = "/anime/in-place"
            title = "In Place"
            fetch_type = FetchType.Episodes
        }
        var episodeListCalled = false
        val source = object : AnimeSource {
            override val id = 2L
            override val name = "TestInPlace"
            override suspend fun getAnimeDetails(anime: SAnime): SAnime {
                anime.fetch_type = FetchType.Seasons
                return anime
            }
            override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
                episodeListCalled = true
                return emptyList()
            }
        }
        val result = source.getAnimeEpisodeUpdate(
            anime = original,
            episodes = emptyList(),
            fetchDetails = true,
            fetchEpisodes = true,
        )
        assertFalse(episodeListCalled)
        assertEquals(FetchType.Seasons, result.anime.fetch_type)
    }
}
