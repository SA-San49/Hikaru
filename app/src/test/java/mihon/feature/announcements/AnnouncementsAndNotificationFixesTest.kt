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
}
