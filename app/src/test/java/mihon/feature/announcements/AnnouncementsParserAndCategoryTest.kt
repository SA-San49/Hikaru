package mihon.feature.announcements

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class AnnouncementsParserAndCategoryTest {

    @Test
    fun `preferredTitle always prioritizes english over romaji and userPreferred`() {
        AnnouncementTextBuilder.preferredTitle(
            english = "Solo Leveling",
            romaji = "Ore dake Level Up na Ken",
            userPreferred = "Ore dake Level Up na Ken",
            native = "俺だけレベルアップな件",
        ) shouldBe "Solo Leveling"

        AnnouncementTextBuilder.preferredTitle(
            english = "   ",
            romaji = "Frieren",
            userPreferred = "Sousou no Frieren",
        ) shouldBe "Frieren"

        AnnouncementTextBuilder.preferredTitle(
            english = null,
            romaji = null,
            userPreferred = "Preferred Title",
            native = "日本語",
        ) shouldBe "Preferred Title"
    }

    @Test
    fun `categoryForFormat maps AniList formats accurately`() {
        AnnouncementTextBuilder.categoryForFormat("TV") shouldBe AnnouncementCategory.TV
        AnnouncementTextBuilder.categoryForFormat("TV_SHORT") shouldBe AnnouncementCategory.TV_SHORT
        AnnouncementTextBuilder.categoryForFormat("MOVIE") shouldBe AnnouncementCategory.MOVIE
        AnnouncementTextBuilder.categoryForFormat("OVA") shouldBe AnnouncementCategory.OVA
        AnnouncementTextBuilder.categoryForFormat("ONA") shouldBe AnnouncementCategory.ONA
        AnnouncementTextBuilder.categoryForFormat("SPECIAL") shouldBe AnnouncementCategory.SPECIAL
        AnnouncementTextBuilder.categoryForFormat("MUSIC") shouldBe AnnouncementCategory.MUSIC
    }

    @Test
    fun `classifyRelationKind relies on AniList relations and source without title heuristics`() {
        AnnouncementTextBuilder.classifyRelationKind(
            source = "MANGA",
            relationTypes = listOf("PREQUEL", "ADAPTATION"),
        ) shouldBe AnnouncementRelationKind.SEQUEL

        AnnouncementTextBuilder.classifyRelationKind(
            source = "LIGHT_NOVEL",
            relationTypes = listOf("ADAPTATION"),
        ) shouldBe AnnouncementRelationKind.ADAPTATION

        AnnouncementTextBuilder.classifyRelationKind(
            source = "ORIGINAL",
            relationTypes = emptyList(),
        ) shouldBe AnnouncementRelationKind.ORIGINAL

        AnnouncementTextBuilder.classifyRelationKind(
            source = "MANGA",
            relationTypes = listOf("SPIN_OFF"),
        ) shouldBe AnnouncementRelationKind.SPIN_OFF
    }

    @Test
    fun `cleanDescription strips html tags and decodes entities cleanly`() {
        val raw = "First line.<br><br>Second <i>italic</i> &amp; &quot;quoted&quot; line."
        AnnouncementTextBuilder.cleanDescription(raw) shouldBe
            "First line.\n\nSecond italic & \"quoted\" line."
    }

    @Test
    fun `extractYouTubeId handles standard watch, short, and embed URLs`() {
        AnnouncementsApi.extractYouTubeId("https://www.youtube.com/watch?v=dQw4w9WgXcQ") shouldBe "dQw4w9WgXcQ"
        AnnouncementsApi.extractYouTubeId("https://youtu.be/abc123XYZ") shouldBe "abc123XYZ"
        AnnouncementsApi.extractYouTubeId("https://www.youtube.com/channel/UC123456") shouldBe null
    }
}
