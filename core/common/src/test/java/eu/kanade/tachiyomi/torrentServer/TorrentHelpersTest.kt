package eu.kanade.tachiyomi.torrentServer

import eu.kanade.tachiyomi.torrentServer.model.FileStat
import eu.kanade.tachiyomi.torrentServer.model.Torrent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

class TorrentHelpersTest {
    @TestFactory
    fun testParseTorrentDetailsFromTorrentFileContent(): Collection<DynamicTest> {
        data class TestCase(val inputFile: String, val expected: Torrent)

        val testBody = { t: TestCase ->
            val actual = TorrentHelpers.parseTorrentDetailsFromTorrentFileContent(getTestResource(t.inputFile))
            assertEquals(t.expected, actual)
        }

        val testCases = listOf(
            TestCase(
                "test-torrent-file.torrent",
                Torrent(
                    title = "test-torrent-file",
                    hash = "104701de4b710ee9720ee249bf220384659e8c38",
                    torrent_size = 18,
                    file_stats = listOf(
                        FileStat(id = null, path = "test-torrent-file", length = 18),
                    ),
                    trackers = listOf(
                        "udp://tracker.opentrackr.org:1337/announce",
                    ),
                ),
            ),
            TestCase(
                "test-torrent-directory.torrent",
                Torrent(
                    title = "test-torrent-directory",
                    hash = "863eb76f1cd0643d9fd2eb4a7da866c3752991b5",
                    torrent_size = 12,
                    file_stats = listOf(
                        FileStat(id = 1, path = "3/3.1", length = 4),
                        FileStat(id = 2, path = "2", length = 2),
                        FileStat(id = 3, path = "1", length = 2),
                        FileStat(id = 4, path = "3/3.2", length = 4),
                    ),
                    trackers = listOf(
                        "udp://tracker.opentrackr.org:1337/announce",
                        "udp://tracker.opentrackr.org:1337/announce",
                        "https://tracker.tamersunion.org:443/announce",
                        "http://tracker.ipv6tracker.org:80/announce",
                        "udp://opentracker.io:6969/announce",
                        "udp://tracker.torrent.eu.org:451/announce",
                    ),
                ),
            ),
        )

        return testCases.map {
            dynamicTest(it.inputFile) { testBody(it) }
        }
    }

    @Test
    fun testUtf8OverridesPreferredOverLegacyBytes() {
        val out = ByteArrayOutputStream()
        fun writeRaw(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun writeBytes(bytes: ByteArray) {
            writeRaw("${bytes.size}:")
            out.write(bytes)
        }
        val invalidUtf8 = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val utf8Title = "アニメ".toByteArray(Charsets.UTF_8)
        val utf8Dir = "第1話".toByteArray(Charsets.UTF_8)
        val utf8File = "video.mkv".toByteArray(Charsets.UTF_8)

        writeRaw("d4:infod")
        writeRaw("5:filesld6:lengthi100e4:pathl")
        writeBytes(invalidUtf8)
        writeRaw("e10:path.utf-8l")
        writeBytes(utf8Dir)
        writeBytes(utf8File)
        writeRaw("eee4:name")
        writeBytes(invalidUtf8)
        writeRaw("10:name.utf-8")
        writeBytes(utf8Title)
        writeRaw("ee")

        val torrent = TorrentHelpers.parseTorrentDetailsFromTorrentFileContent(ByteArrayInputStream(out.toByteArray()))
        assertEquals("アニメ", torrent.title)
        assertEquals(100L, torrent.torrent_size)
        assertEquals(listOf(FileStat(id = 1, path = "第1話/video.mkv", length = 100L)), torrent.file_stats)
    }

    private fun getTestResource(relativeResourcePath: String): InputStream {
        return javaClass.classLoader!!.getResourceAsStream("eu/kanade/tachiyomi/torrentServer/$relativeResourcePath")!!
    }
}
