package tachiyomi.core.common.storage

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class CompressedJsonCacheTest {

    @Serializable
    private data class SampleCachePayload(
        val items: List<String>,
        val count: Int,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun `writeCompressed and readCompressed preserve payload losslessly and shrink repetitive data`(
        @TempDir tempDir: Path,
    ) {
        val target = File(tempDir.toFile(), "entries.json.gz")
        val payload = SampleCachePayload(
            items = List(150) { index ->
                "Upcoming English Anime Title Number $index — Official Announcement Entry"
            },
            count = 150,
        )
        val rawSize = json.encodeToString(SampleCachePayload.serializer(), payload).encodeToByteArray().size

        assertTrue(CompressedJsonCache.writeCompressed(target, payload, json, SampleCachePayload.serializer()))
        assertTrue(target.exists())
        assertTrue(target.length() < rawSize)

        val decoded = CompressedJsonCache.readCompressed(target, json, SampleCachePayload.serializer())
        assertEquals(payload, decoded)
    }

    @Test
    fun `readCompressed supports legacy uncompressed json and migrates cleanly`(
        @TempDir tempDir: Path,
    ) {
        val gzFile = File(tempDir.toFile(), "data.json.gz")
        val legacyFile = File(tempDir.toFile(), "data.json")
        val payload = SampleCachePayload(items = listOf("Alpha", "Beta"), count = 2)
        legacyFile.writeText(json.encodeToString(SampleCachePayload.serializer(), payload))

        val loaded = CompressedJsonCache.readWithLegacyFallback(
            compressedFile = gzFile,
            legacyFile = legacyFile,
            json = json,
            serializer = SampleCachePayload.serializer(),
        )
        assertEquals(payload, loaded)
        assertTrue(gzFile.exists())
        assertTrue(!legacyFile.exists())
        assertNull(CompressedJsonCache.readCompressed(File(tempDir.toFile(), "missing.json.gz"), json, SampleCachePayload.serializer()))
    }
}
