package mihon.feature.announcements

import eu.kanade.tachiyomi.data.notification.HikaruNotificationStyler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnnouncementsAndNotificationFixesTest {

    @Test
    fun `adult classifier catches flags genres explicit tags and AnimeFesta studio markers`() {
        assertTrue(
            AnnouncementAdultClassifier.isAdult(
                isAdultFlag = true,
                genres = emptyList(),
                tags = emptyList(),
                studios = emptyList(),
            ),
        )
        assertTrue(
            AnnouncementAdultClassifier.isAdult(
                isAdultFlag = false,
                genres = listOf("Comedy", "Erotica"),
                tags = emptyList(),
                studios = emptyList(),
            ),
        )
        assertTrue(
            AnnouncementAdultClassifier.isAdult(
                isAdultFlag = false,
                genres = listOf("Romance"),
                tags = listOf(AnnouncementTag(name = "Sexual Content", rank = 55)),
                studios = emptyList(),
            ),
        )
        assertTrue(
            AnnouncementAdultClassifier.isAdult(
                isAdultFlag = false,
                genres = listOf("Ecchi"),
                tags = emptyList(),
                studios = listOf("Studio Houkiboshi"),
                durationMinutes = 7,
            ),
        )
        assertFalse(
            AnnouncementAdultClassifier.isAdult(
                isAdultFlag = false,
                genres = listOf("Action", "Adventure"),
                tags = listOf(AnnouncementTag(name = "Shounen", rank = 90)),
                studios = listOf("bones"),
                durationMinutes = 24,
            ),
        )
    }

    @Test
    fun `entry effective adult extension detects mislabelled adult entries`() {
        val entry = AnnouncementEntry(
            mediaId = 1,
            title = "Short Night Show",
            category = AnnouncementCategory.TV_SHORT,
            genres = listOf("Ecchi"),
            studios = listOf("Suiseisha"),
            duration = 6,
            isAdult = false,
        )
        assertTrue(entry.isEffectiveAdult())
    }

    @Test
    fun `library relation scanner matches sequel and subtitle via franchise keys`() {
        val libraryKeys = LibraryRelationScanner.extractFranchiseKeys("Solo Leveling: Arise from the Shadow")
        assertTrue(libraryKeys.contains("solo leveling"))

        val entry = AnnouncementEntry(
            mediaId = 999,
            title = "Solo Leveling Season 3",
            category = AnnouncementCategory.TV,
            relationKind = AnnouncementRelationKind.SEQUEL,
        )
        val matches = LibraryRelationScanner.matchEntries(
            entries = listOf(entry),
            libraryMediaIdToTitle = emptyMap(),
            libraryNormalizedTitleToTitle = mapOf("solo leveling" to "Solo Leveling"),
            reverseRelationsByLibraryMediaId = emptyMap(),
        )
        assertTrue(matches.containsKey(999))
        assertEquals("Solo Leveling", matches[999]?.libraryTitle)
    }

    @Test
    fun `collapsed notification eyebrow merges badge and subtitle cleanly`() {
        assertEquals(
            "EPISODE 8 AIRED · Devils' Crest",
            HikaruNotificationStyler.buildCollapsedEyebrow("EPISODE 8 AIRED", "Devils' Crest"),
        )
        assertEquals(
            "ANNOUNCEMENTS",
            HikaruNotificationStyler.buildCollapsedEyebrow("ANNOUNCEMENTS", "   "),
        )
        assertNull(HikaruNotificationStyler.buildCollapsedEyebrow("", ""))
    }

    @Test
    fun `isSequelEntry identifies sequels via relationKind or PREQUEL edge`() {
        val byKind = AnnouncementEntry(
            mediaId = 10,
            title = "Test S2",
            category = AnnouncementCategory.TV,
            relationKind = AnnouncementRelationKind.SEQUEL,
        )
        val byEdge = AnnouncementEntry(
            mediaId = 11,
            title = "Test Part 2",
            category = AnnouncementCategory.TV,
            relationKind = AnnouncementRelationKind.RELATED,
            relations = listOf(
                AnnouncementRelation(
                    mediaId = 1,
                    title = "Test",
                    relationType = "PREQUEL",
                ),
            ),
        )
        val original = AnnouncementEntry(
            mediaId = 12,
            title = "Brand New Anime",
            category = AnnouncementCategory.TV,
            relationKind = AnnouncementRelationKind.ORIGINAL,
        )
        assertTrue(byKind.isSequelEntry())
        assertTrue(byEdge.isSequelEntry())
        assertFalse(original.isSequelEntry())
    }

    @Test
    fun `buildCollapsedEyebrow removes redundant episode repetition`() {
        val result = eu.kanade.tachiyomi.data.notification.HikaruNotificationStyler.buildCollapsedEyebrow(
            badgeText = "EPISODE 13 AIRED",
            subtitle = "Episode 13 has aired!",
        )
        assertEquals("EPISODE 13 AIRED", result)
    }

    @Test
    fun `AppAnnouncementEngagement validates keyboard emoji and aggregates reactions`() {
        assertTrue(AppAnnouncementEngagement.isValidEmojiInput("🔥"))
        assertTrue(AppAnnouncementEngagement.isValidEmojiInput("❤️"))
        assertFalse(AppAnnouncementEngagement.isValidEmojiInput("hello"))
        assertFalse(AppAnnouncementEngagement.isValidEmojiInput("   "))

        val me = eu.kanade.tachiyomi.data.comments.model.CommentumIdentity(
            provider = eu.kanade.tachiyomi.data.comments.model.CommentumProvider.ANILIST,
            userId = "42",
            username = "HikaruFan",
        )
        val raw = listOf(
            eu.kanade.tachiyomi.data.comments.model.CommentItem(
                commentId = 1L,
                clientType = "anilist",
                userId = "42",
                content = AppAnnouncementEngagement.encodeReaction("🔥"),
            ),
            eu.kanade.tachiyomi.data.comments.model.CommentItem(
                commentId = 2L,
                clientType = "anilist",
                userId = "99",
                content = AppAnnouncementEngagement.encodeReaction("🔥"),
            ),
            eu.kanade.tachiyomi.data.comments.model.CommentItem(
                commentId = 3L,
                clientType = "anilist",
                userId = "99",
                content = "Awesome update!",
            ),
        )
        val snap = AppAnnouncementEngagement.aggregateThread(raw, me)
        assertEquals(1, snap.reactions.size)
        assertEquals("🔥", snap.reactions.first().emoji)
        assertEquals(2, snap.reactions.first().count)
        assertTrue(snap.reactions.first().reactedByMe)
        assertEquals(1, snap.totalReplyCount)
        assertEquals("Awesome update!", snap.replies.first().content)
    }

    @Test
    fun `LosslessCacheOptimizer compresses repetitive payloads losslessly without inflating small blobs`() {
        val repetitive = "Hikaru lossless cache entry! ".repeat(80).toByteArray(Charsets.UTF_8)
        val compressed = eu.kanade.tachiyomi.util.storage.LosslessCacheOptimizer.compressBytesIfSmaller(repetitive)
        assertTrue(eu.kanade.tachiyomi.util.storage.LosslessCacheOptimizer.isCompressedBlob(compressed))
        assertTrue(compressed.size < repetitive.size)
        val restored = eu.kanade.tachiyomi.util.storage.LosslessCacheOptimizer.decompressBytesIfNeeded(compressed)
        assertEquals(repetitive.decodeToString(), restored.decodeToString())

        val tiny = "abc".toByteArray(Charsets.UTF_8)
        assertEquals(tiny.decodeToString(), eu.kanade.tachiyomi.util.storage.LosslessCacheOptimizer.compressBytesIfSmaller(tiny).decodeToString())
    }

}
