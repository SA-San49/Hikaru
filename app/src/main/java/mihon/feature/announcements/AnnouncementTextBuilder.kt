package mihon.feature.announcements

object AnnouncementTextBuilder {

    fun preferredTitle(
        english: String?,
        romaji: String?,
        userPreferred: String?,
        native: String? = null,
    ): String? {
        return english?.trim()?.takeIf { it.isNotEmpty() }
            ?: romaji?.trim()?.takeIf { it.isNotEmpty() }
            ?: userPreferred?.trim()?.takeIf { it.isNotEmpty() }
            ?: native?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun sourceLabel(source: String?): String? = when (source?.uppercase()) {
        "MANGA" -> "Manga"
        "LIGHT_NOVEL" -> "Light Novel"
        "VISUAL_NOVEL" -> "Visual Novel"
        "GAME", "VIDEO_GAME" -> "Video Game"
        "WEB_NOVEL" -> "Web Novel"
        "NOVEL" -> "Novel"
        "ONE_SHOT" -> "One-shot"
        "WEB_MANGA" -> "Web Manga"
        "COMIC" -> "Comic"
        "DOUJINSHI" -> "Doujinshi"
        "PICTURE_BOOK" -> "Picture Book"
        "MULTIMEDIA_PROJECT" -> "Multimedia Project"
        "LIVE_ACTION" -> "Live Action"
        "OTHER" -> "Other Source"
        "ORIGINAL" -> null
        else -> null
    }

    fun formatLabel(format: String?): String = when (format?.uppercase()) {
        "TV" -> "TV"
        "TV_SHORT" -> "TV Short"
        "MOVIE" -> "Movie"
        "OVA" -> "OVA"
        "ONA" -> "ONA"
        "SPECIAL" -> "Special"
        "MUSIC" -> "Music"
        else -> "TV"
    }

    fun categoryForFormat(format: String?): AnnouncementCategory = when (format?.uppercase()) {
        "MOVIE" -> AnnouncementCategory.MOVIE
        "ONA" -> AnnouncementCategory.ONA
        "OVA" -> AnnouncementCategory.OVA
        "SPECIAL" -> AnnouncementCategory.SPECIAL
        "TV_SHORT" -> AnnouncementCategory.TV_SHORT
        "MUSIC" -> AnnouncementCategory.MUSIC
        else -> AnnouncementCategory.TV
    }

    fun relationLabel(relationType: String?): String = when (relationType?.uppercase()) {
        "ADAPTATION" -> "Adapted From"
        "PREQUEL" -> "Prequel"
        "SEQUEL" -> "Sequel"
        "PARENT" -> "Main Story"
        "SIDE_STORY" -> "Side Story"
        "SPIN_OFF" -> "Spin-off"
        "ALTERNATIVE" -> "Alternative"
        "REMAKE" -> "Remake"
        "SUMMARY" -> "Summary"
        "CHARACTER" -> "Shared Character"
        "COMPILATION" -> "Compilation"
        "CONTAINS" -> "Contains"
        else -> relationType?.lowercase()?.replace('_', ' ')?.replaceFirstChar(Char::uppercase) ?: "Related"
    }

    fun classifyRelationKind(
        source: String?,
        relationTypes: Collection<String>,
    ): AnnouncementRelationKind {
        val upper = relationTypes.map { it.uppercase() }.toSet()
        return when {
            "PREQUEL" in upper -> AnnouncementRelationKind.SEQUEL
            "SPIN_OFF" in upper || "SIDE_STORY" in upper -> AnnouncementRelationKind.SPIN_OFF
            "ALTERNATIVE" in upper || "REMAKE" in upper -> AnnouncementRelationKind.ALTERNATIVE
            "ADAPTATION" in upper || source in ADAPTABLE_SOURCES -> AnnouncementRelationKind.ADAPTATION
            source == "ORIGINAL" -> AnnouncementRelationKind.ORIGINAL
            else -> AnnouncementRelationKind.RELATED
        }
    }

    fun seasonLabel(season: String?, year: Int?): String? {
        val s = season?.lowercase()?.replaceFirstChar(Char::uppercase)
        return when {
            s != null && year != null -> "$s $year"
            year != null -> year.toString()
            else -> s
        }
    }

    fun cleanDescription(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw
            .replace(BR_REGEX, "\n")
            .replace(HTML_TAG_REGEX, "")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace(MULTI_NEWLINE_REGEX, "\n\n")
            .trim()
    }

    private val BR_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("""</?[a-zA-Z][^>]*>""")
    private val MULTI_NEWLINE_REGEX = Regex("""\n{3,}""")

    private val ADAPTABLE_SOURCES = setOf(
        "MANGA",
        "LIGHT_NOVEL",
        "VISUAL_NOVEL",
        "GAME",
        "VIDEO_GAME",
        "WEB_NOVEL",
        "NOVEL",
        "WEB_MANGA",
        "COMIC",
        "DOUJINSHI",
        "PICTURE_BOOK",
        "MULTIMEDIA_PROJECT",
        "LIVE_ACTION",
        "OTHER",
    )
}
